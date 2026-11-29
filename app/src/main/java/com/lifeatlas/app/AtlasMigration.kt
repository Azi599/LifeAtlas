package com.lifeatlas.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/**
 * Schema v10 幂等迁移与数据洁净工具：
 * 1. 剥离历史上混入 facts/events 的 auto-balance:* 派生快照；
 * 2. 以精确 BigDecimal 判定并标记历史 _accountAutoLeg 镜像折叠态（消除 SQL REAL 浮点比较）；
 * 3. 为无冲突的单对账户与流水建立显式 ACCOUNT_LEDGER 关系；
 * 4. 为无冲突的总资产指标 / 资产构成视图建立显式 ASSET_GROUP + ASSET_MEMBER + COMPOSITE_CARRIER 关系，
 *    存在同名或多组冲突时保守保留独立范围并显式标注歧义。
 */
internal object AtlasMigration {

    fun ensureMetadataSchema(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS atlas_meta(
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    fun readPersistedEpoch(db: SQLiteDatabase): Long {
        db.rawQuery("SELECT value FROM atlas_meta WHERE key='dataset_epoch'", null).use { c ->
            if (c.moveToFirst()) return c.getString(0).toLongOrNull() ?: 1L
        }
        return 1L
    }

    fun writePersistedEpoch(db: SQLiteDatabase, epoch: Long) {
        val cv = ContentValues().apply {
            put("key", "dataset_epoch")
            put("value", epoch.toString())
        }
        db.insertWithOnConflict("atlas_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun bumpPersistedEpoch(db: SQLiteDatabase, minNext: Long = 0L): Long {
        val next = maxOf(readPersistedEpoch(db) + 1L, minNext)
        writePersistedEpoch(db, next)
        return next
    }

    fun runV10Maintenance(db: SQLiteDatabase) {
        ensureMetadataSchema(db)
        stripDerivedAutoBalanceFacts(db)
        recomputeExactAutoLegFolding(db)
        migrateExplicitAccountLedgers(db)
        migrateExplicitAssetGroups(db)
    }

    private fun stripDerivedAutoBalanceFacts(db: SQLiteDatabase) {
        db.execSQL("DELETE FROM atlas_fields WHERE fact_id LIKE 'auto-balance:%'")
        db.execSQL("DELETE FROM atlas_facts WHERE id LIKE 'auto-balance:%'")
        db.execSQL("""
            DELETE FROM atlas_events
            WHERE (id LIKE 'auto-balance:%' OR source='balance_sync')
              AND NOT EXISTS (SELECT 1 FROM atlas_facts WHERE event_id=atlas_events.id)
              AND NOT EXISTS (SELECT 1 FROM atlas_event_media WHERE event_id=atlas_events.id)
        """.trimIndent())
    }

    internal fun recomputeExactAutoLegFolding(db: SQLiteDatabase, targetFactId: String? = null) {
        val legCondition = """
            (EXISTS(SELECT 1 FROM atlas_fields al WHERE al.id=f.id||':_accountAutoLeg' AND al.value='true')
             OR f.fields_json LIKE '%"_accountAutoLeg":true%')
        """.trimIndent()
        val where = if (targetFactId == null) {
            "f.deleted=0 AND $legCondition"
        } else {
            "f.id=? AND $legCondition"
        }
        val args = if (targetFactId == null) null else arrayOf(targetFactId)
        val candidates = mutableListOf<Triple<String, String?, String>>()
        db.rawQuery(
            """
            SELECT f.id, f.value, f.local_date, f.fields_json,
                   (SELECT lc.value FROM atlas_fields lc WHERE lc.id=f.id||':_linkedCategoryRecordId' LIMIT 1) AS cat_id
            FROM atlas_facts f
            WHERE $where
            """.trimIndent(),
            args
        ).use { c ->
            while (c.moveToNext()) {
                val indexedCat = if (c.isNull(4)) "" else c.getString(4).orEmpty()
                val jsonCat = if (indexedCat.isNotBlank()) indexedCat else runCatching {
                    JSONObject(if (c.isNull(3)) "{}" else c.getString(3)).s("_linkedCategoryRecordId")
                }.getOrDefault("")
                candidates.add(
                    Triple(
                        c.getString(0),
                        if (c.isNull(1)) null else c.getString(1),
                        "${c.getString(2)}|$jsonCat"
                    )
                )
            }
        }
        for ((legId, legVal, packed) in candidates) {
            val parts = packed.split('|', limit = 2)
            val legDate = parts.getOrNull(0).orEmpty()
            val catId = parts.getOrNull(1).orEmpty()
            var exactFold = false
            if (catId.isNotBlank()) {
                db.rawQuery(
                    """
                    SELECT cat.value, cat.local_date, cat.deleted, co.archived
                    FROM atlas_facts cat JOIN atlas_objects co ON co.id=cat.metric_id
                    WHERE cat.id=?
                    """.trimIndent(),
                    arrayOf(catId)
                ).use { cc ->
                    if (cc.moveToFirst()) {
                        val catVal = if (cc.isNull(0)) null else cc.getString(0)
                        val catDate = cc.getString(1).orEmpty()
                        val catDel = cc.getInt(2)
                        val coArch = cc.getInt(3)
                        exactFold = catDel == 0 && coArch == 0 && catDate == legDate &&
                            isExactDecimalEqual(catVal, legVal)
                    }
                }
            }
            val fieldRowId = "$legId:_autoLegFolded"
            if (exactFold) {
                val cv = ContentValues().apply {
                    put("id", fieldRowId)
                    put("fact_id", legId)
                    put("field_id", "_autoLegFolded")
                    put("value", "exact")
                    put("type", "TEXT")
                }
                db.insertWithOnConflict("atlas_fields", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            } else {
                db.delete("atlas_fields", "id=?", arrayOf(fieldRowId))
            }
        }
    }

    private fun migrateExplicitAccountLedgers(db: SQLiteDatabase) {
        val snapshots = mutableListOf<Pair<String, String>>()
        val ledgers = mutableListOf<Pair<String, String>>()
        db.rawQuery("SELECT id, title, config FROM atlas_objects WHERE type='METRIC' AND archived=0", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val title = c.getString(1)
                val cfg = runCatching { JSONObject(c.getString(2)) }.getOrNull() ?: continue
                if (Units.currency(cfg.s("unit")) != "CNY") continue
                when (cfg.s("role")) {
                    "balance" -> if (cfg.s("kind") == "SNAPSHOT" && !isAmbiguousCompositeCandidateTitle(title)) {
                        snapshots.add(id to normalizeAccountBaseName(title))
                    }
                    "accountChange" -> if (cfg.s("kind") == "CHANGE") {
                        ledgers.add(id to normalizeAccountBaseName(title))
                    }
                }
            }
        }
        if (snapshots.isEmpty() || ledgers.isEmpty()) return
        val snapshotsByBase = snapshots.groupBy { it.second.lowercase() }
        val ledgersByBase = ledgers.groupBy { it.second.lowercase() }
        val existingLinks = hashSetOf<String>()
        db.rawQuery("SELECT from_id, to_id FROM atlas_relations WHERE kind=?", arrayOf(DataLogicContracts.REL_ACCOUNT_LEDGER)).use { c ->
            while (c.moveToNext()) existingLinks.add("${c.getString(0)}->${c.getString(1)}")
        }
        for ((base, snapList) in snapshotsByBase) {
            if (base.isBlank() || snapList.size != 1) continue
            val ledgerList = ledgersByBase[base].orEmpty()
            if (ledgerList.size != 1) continue
            val snapId = snapList.single().first
            val ledgerId = ledgerList.single().first
            if ("$snapId->$ledgerId" in existingLinks) continue
            insertRelationIgnore(db, snapId, ledgerId, DataLogicContracts.REL_ACCOUNT_LEDGER)
        }
    }

    private fun migrateExplicitAssetGroups(db: SQLiteDatabase) {
        // 如果已有显式资产组，不覆写用户结构
        var hasExplicitGroup = false
        db.rawQuery("SELECT 1 FROM atlas_objects WHERE type=? AND archived=0 LIMIT 1", arrayOf(DataLogicContracts.TYPE_ASSET_GROUP)).use { c ->
            if (c.moveToFirst()) hasExplicitGroup = true
        }
        if (hasExplicitGroup) return

        val metrics = mutableListOf<JSONObject>()
        val views = mutableListOf<JSONObject>()
        db.rawQuery("SELECT id, parent_id, type, title, config, revision FROM atlas_objects WHERE archived=0", null).use { c ->
            while (c.moveToNext()) {
                val objRow = JSONObject().apply {
                    put("id", c.getString(0))
                    put("parent_id", if (c.isNull(1)) JSONObject.NULL else c.getString(1))
                    put("type", c.getString(2))
                    put("title", c.getString(3))
                    put("config", c.getString(4))
                    put("revision", c.getLong(5))
                }
                when (c.getString(2)) {
                    "METRIC" -> metrics.add(objRow)
                    "VIEW" -> views.add(objRow)
                }
            }
        }
        if (metrics.isEmpty()) return

        val cnyBalanceMetrics = metrics.filter { m ->
            val cfg = runCatching { JSONObject(m.s("config", "{}")) }.getOrNull() ?: return@filter false
            Units.currency(cfg.s("unit")) == "CNY" && cfg.s("role") == "balance" && cfg.s("kind") == "SNAPSHOT"
        }
        val cnyAccountMetrics = metrics.filter { m ->
            val cfg = runCatching { JSONObject(m.s("config", "{}")) }.getOrNull() ?: return@filter false
            Units.currency(cfg.s("unit")) == "CNY" && cfg.s("role") in setOf("balance", "accountChange")
        }

        // 查找已绑定 ACCOUNT_BALANCE 的 VIEW
        val balanceViews = mutableListOf<Pair<JSONObject, JSONObject>>()
        for (v in views) {
            val vcfg = runCatching { JSONObject(v.s("config", "{}")) }.getOrNull() ?: continue
            val comps = vcfg.optJSONArray("components")?.objects().orEmpty()
            comps.firstOrNull { comp ->
                comp.s("component") == "chart" &&
                    (comp.s("projection") == "ACCOUNT_BALANCE" || comp.s("centerMetricId").isNotBlank()) &&
                    (comp.optJSONArray("metricIds")?.length() ?: 0) > 0
            }?.let { comp ->
                balanceViews.add(v to comp)
            }
        }

        val compositeCandidates = cnyBalanceMetrics.filter { isAmbiguousCompositeCandidateTitle(it.s("title")) }
        val nonCompositeAccounts = cnyAccountMetrics.filterNot { isAmbiguousCompositeCandidateTitle(it.s("title")) }

        // 检查是否存在成员名称冲突或视角冲突
        val duplicateTitleConflict = nonCompositeAccounts
            .filter { runCatching { JSONObject(it.s("config", "{}")) }.getOrNull()?.s("role") == "balance" }
            .groupBy { normalizeAccountBaseName(it.s("title")).lowercase() }
            .any { it.key.isNotBlank() && it.value.size > 1 }

        val viewSets = balanceViews.mapNotNull { (_, comp) ->
            val arr = comp.optJSONArray("metricIds") ?: return@mapNotNull null
            (0 until arr.length()).map { arr.getString(it) }.filter(String::isNotBlank).toSet().takeIf { it.isNotEmpty() }
        }.distinct()

        // 多视图冲突、多总额指标冲突、或者既无视图又有同名冲突时：绝不自动合并猜测
        val multiViewConflict = viewSets.size > 1
        val multiCompositeConflict = compositeCandidates.size > 1
        if (multiViewConflict || multiCompositeConflict) return
        if (balanceViews.isEmpty() && duplicateTitleConflict) return

        val carrierMetric = when {
            balanceViews.isNotEmpty() -> {
                val centerIds = balanceViews.mapNotNull { (_, comp) ->
                    comp.s("centerMetricId").takeIf(String::isNotBlank)
                }.distinct()
                if (centerIds.size > 1) return
                val cid = centerIds.singleOrNull()
                if (cid != null) metrics.firstOrNull { it.s("id") == cid }
                else compositeCandidates.singleOrNull()
            }
            compositeCandidates.size == 1 -> compositeCandidates.single()
            else -> null
        }

        // 无构成视图且无明确唯一总额指标时，不凭空伪造总资产组
        if (carrierMetric == null && balanceViews.isEmpty()) return

        val resolvedMemberIds = if (viewSets.size == 1) {
            val validIds = cnyAccountMetrics.map { it.s("id") }.toSet()
            viewSets.single().filter { it in validIds && it != carrierMetric?.s("id") }
        } else {
            val balByBase = nonCompositeAccounts
                .filter { runCatching { JSONObject(it.s("config", "{}")) }.getOrNull()?.s("role") == "balance" }
            val coveredBases = balByBase.map { normalizeAccountBaseName(it.s("title")).lowercase() }.toSet()
            val extraLedgers = nonCompositeAccounts
                .filter { runCatching { JSONObject(it.s("config", "{}")) }.getOrNull()?.s("role") == "accountChange" }
                .filter { normalizeAccountBaseName(it.s("title")).lowercase() !in coveredBases }
            (balByBase + extraLedgers).map { it.s("id") }.distinct()
        }

        if (resolvedMemberIds.isEmpty()) return

        val ts = now()
        val groupId = if (carrierMetric != null) "group_${carrierMetric.s("id")}" else "group_assets_default"
        val groupTitle = carrierMetric?.s("title").orEmpty().ifBlank { "总资产" }
        val groupConfig = obj(
            "unit" to "元",
            "memberIds" to JSONArray(resolvedMemberIds),
            "carrierMetricId" to (carrierMetric?.s("id") ?: ""),
            "ambiguous" to false
        )
        val groupCv = ContentValues().apply {
            put("id", groupId)
            val pid = carrierMetric?.s("parent_id").orEmpty()
            if (pid.isBlank()) putNull("parent_id") else put("parent_id", pid)
            put("type", DataLogicContracts.TYPE_ASSET_GROUP)
            put("title", groupTitle)
            put("config", groupConfig.toString())
            putNull("plugin_id")
            put("revision", 1)
            put("archived", 0)
            put("created_at", ts)
            put("updated_at", ts)
        }
        db.insertWithOnConflict("atlas_objects", null, groupCv, SQLiteDatabase.CONFLICT_IGNORE)
        seedVersionRow(db, groupId, 1, groupTitle, groupConfig.toString(), ts)

        for (memberId in resolvedMemberIds) {
            insertRelationIgnore(db, groupId, memberId, DataLogicContracts.REL_ASSET_MEMBER)
        }

        if (carrierMetric != null) {
            insertRelationIgnore(db, groupId, carrierMetric.s("id"), DataLogicContracts.REL_COMPOSITE_CARRIER)
            val oldCfg = runCatching { JSONObject(carrierMetric.s("config", "{}")) }.getOrDefault(JSONObject())
            if (oldCfg.s("compositeGroupId") != groupId) {
                oldCfg.put("compositeGroupId", groupId)
                val nextRev = carrierMetric.optLong("revision", 1L) + 1L
                val upd = ContentValues().apply {
                    put("config", oldCfg.toString())
                    put("revision", nextRev)
                    put("updated_at", ts)
                }
                db.update("atlas_objects", upd, "id=?", arrayOf(carrierMetric.s("id")))
                seedVersionRow(db, carrierMetric.s("id"), nextRev, carrierMetric.s("title"), oldCfg.toString(), ts)
            }
        }

        for ((viewObj, _) in balanceViews) {
            val vcfg = runCatching { JSONObject(viewObj.s("config", "{}")) }.getOrNull() ?: continue
            val comps = vcfg.optJSONArray("components") ?: continue
            var updated = false
            for (i in 0 until comps.length()) {
                val c = comps.optJSONObject(i) ?: continue
                if (c.s("component") == "chart" &&
                    (c.s("projection") == "ACCOUNT_BALANCE" || c.s("centerMetricId").isNotBlank()) &&
                    c.s("assetGroupId").isBlank()
                ) {
                    c.put("assetGroupId", groupId)
                    updated = true
                }
            }
            if (updated) {
                val nextRev = viewObj.optLong("revision", 1L) + 1L
                val upd = ContentValues().apply {
                    put("config", vcfg.toString())
                    put("revision", nextRev)
                    put("updated_at", ts)
                }
                db.update("atlas_objects", upd, "id=?", arrayOf(viewObj.s("id")))
            }
        }
    }

    private fun seedVersionRow(
        db: SQLiteDatabase,
        objectId: String,
        revision: Long,
        title: String,
        config: String,
        ts: String
    ) {
        val snap = obj("id" to objectId, "title" to title, "config" to config, "revision" to revision)
        val cv = ContentValues().apply {
            put("id", "$objectId@$revision")
            put("object_id", objectId)
            put("revision", revision)
            put("snapshot", snap.toString())
            put("created_at", ts)
        }
        db.insertWithOnConflict("atlas_versions", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    private fun insertRelationIgnore(db: SQLiteDatabase, fromId: String, toId: String, kind: String) {
        val cv = ContentValues().apply {
            put("id", uid())
            put("from_id", fromId)
            put("to_id", toId)
            put("kind", kind)
        }
        db.insertWithOnConflict("atlas_relations", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }
}
