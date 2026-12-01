package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.MathContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal const val DEFAULT_ASSET_GROUP = "implicit:total"

internal data class ResolvedAccount(
    val name: String,
    val snapshotMetric: JSONObject?,
    val ledgerMetrics: List<JSONObject>,
    val duplicateSnapshotIds: List<String> = emptyList(),
    val isAmbiguous: Boolean = false,
    val unitMismatch: Boolean = false,
    val spaceTitle: String = "",
    val displayName: String = name,
    val hasDuplicateName: Boolean = false,
    val explicitLedgerLinked: Boolean = false
)

internal fun normalizeAccountBaseName(raw: String): String {
    var name = raw.trim()
    for (suffix in listOf("账户流水", "余额", "流水", "变动", "账户")) {
        if (name.length > suffix.length && name.endsWith(suffix)) {
            name = name.removeSuffix(suffix).trim()
        }
    }
    return name.ifBlank { raw.trim() }
}

/**
 * 从用户长期记忆（memory.*）中安全提取默认资金账户：
 * - 仅在记忆明确表达了默认账户/日常消费/入账账户归属，且未含否定词时生效；
 * - 仅匹配当前活跃的余额账户，优先精确匹配角色（收入 vs 支出）并按账户名长度降序命中。
 */
internal fun inferAccountFromMemoryEntries(
    memories: List<JSONObject>,
    balanceAccounts: List<Pair<String, String>>,
    role: String = ""
): String {
    if (memories.isEmpty() || balanceAccounts.isEmpty()) return ""
    val keyPattern = Regex("(?:default|daily|primary|expense|income|pay|spend).*(?:account|wallet|card)|(?:account).*(?:default|daily)", RegexOption.IGNORE_CASE)
    val intentPattern = Regex("默认|日常|平时|优先|都从|都走|自动计入|自动扣|扣款|入账|付款|支付")
    val negationPattern = Regex("不默认|不绑|不自动|取消默认|不要自动|无需绑")
    val incomeHint = Regex("收入|入账|红包|工资|转入|收款")
    val expenseHint = Regex("支出|消费|花销|花费|开销|扣款|付款|买")

    val normalizedCandidates = balanceAccounts.flatMap { (id, title) ->
        val base = normalizeAccountBaseName(title)
        listOf(title.trim(), base.trim()).distinct().filter { it.length >= 2 }.map { token ->
            Triple(id, base, token)
        }
    }.sortedByDescending { it.third.length }

    var generalMatch = ""
    for (mem in memories) {
        val key = mem.s("key").trim()
        val label = mem.s("label").trim()
        val value = mem.s("value").trim()
        val combined = "$label $value".trim()
        if (combined.isBlank() || negationPattern.containsMatchIn(combined)) continue
        if (!keyPattern.containsMatchIn(key) && !intentPattern.containsMatchIn(combined)) continue

        val hit = normalizedCandidates.firstOrNull { (_, _, token) ->
            combined.contains(token, ignoreCase = true)
        } ?: continue

        val mentionsIncome = incomeHint.containsMatchIn(combined) || key.contains("income", ignoreCase = true)
        val mentionsExpense = expenseHint.containsMatchIn(combined) || key.contains("expense", ignoreCase = true)
        val roleSpecificMatch = when (role) {
            "income" -> mentionsIncome
            "expense" -> mentionsExpense
            else -> true
        }
        val roleExclusiveMismatch = when (role) {
            "income" -> mentionsExpense && !mentionsIncome
            "expense" -> mentionsIncome && !mentionsExpense
            else -> false
        }
        if (roleSpecificMatch && !roleExclusiveMismatch) return hit.first
        if (generalMatch.isBlank()) generalMatch = hit.first
    }
    return generalMatch
}

private class AccountDirectory(
    objects: List<JSONObject>,
    private val explicitCarriers: Set<String>,
    relations: List<JSONObject>
) {
    private val metrics = objects.filter { it.s("type") == "METRIC" }
    private val metricsById = metrics.associateBy { it.s("id") }
    private val definitions = metrics.associate { metric ->
        metric.s("id") to (runCatching { JSONObject(metric.s("config", "{}")) }.getOrNull() ?: JSONObject())
    }
    private val spaceTitles = objects.filter { it.s("type") in setOf("FOLDER", "PROJECT") }
        .associate { it.s("id") to it.s("title").trim() }
    val cnyMetrics = metrics.filter {
        it.s("id") !in explicitCarriers && !isMetricCompositeCarrier(it) && Units.currency(definition(it).s("unit")) == "CNY"
    }
    private val cnyById = cnyMetrics.associateBy { it.s("id") }
    private val ledgersBySnap = relations.groupBy({ it.s("from_id") }, { it.s("to_id") })
    private val snapsByLedger = relations.groupBy({ it.s("to_id") }, { it.s("from_id") })
    private val resolved = mutableMapOf<String, ResolvedAccount>()

    fun definition(metric: JSONObject): JSONObject = definitions.getValue(metric.s("id"))

    fun metric(id: String): JSONObject = metricsById[id] ?: error("指标已归档或不存在")

    fun resolve(accountRef: String): ResolvedAccount {
        val key = accountRef.trim()
        return resolved.getOrPut(key) { lookup(key) }
    }

    fun visibleAccounts(): List<Pair<JSONObject, ResolvedAccount>> {
        val snapshots = cnyMetrics.filter { definition(it).s("role") == "balance" }
            .map { it to resolve(it.s("id")) }
        val snapshotIds = snapshots.map { it.first.s("id") }.toSet()
        val linkedLedgerIds = snapshots.flatMap { (_, account) -> account.ledgerMetrics.map { it.s("id") } }.toSet()
        val ledgerOnly = cnyMetrics.asSequence()
            .filter { definition(it).s("role") == "accountChange" && it.s("id") !in linkedLedgerIds }
            .map { it to resolve(it.s("id")) }
            .filter { (_, account) -> account.snapshotMetric?.s("id") !in snapshotIds }
            .toList()
        return snapshots + ledgerOnly
    }

    private fun metricMatchesAccountName(metric: JSONObject, targetBase: String, rawRef: String): Boolean {
        val aliases = definition(metric).optJSONArray("aliases")?.let { array ->
            (0 until array.length()).map(array::optString)
        }.orEmpty()
        val names = listOf(metric.s("title")) + aliases
        return names.any { name ->
            name.trim().equals(rawRef, ignoreCase = true) ||
                normalizeAccountBaseName(name).equals(targetBase, ignoreCase = true)
        }
    }

    private fun lookup(raw: String): ResolvedAccount {
        val byId = metricsById[raw]
        if (byId != null) {
            val byIdCfg = definition(byId)
            if (Units.currency(byIdCfg.s("unit")) != "CNY") {
                return ResolvedAccount(normalizeAccountBaseName(byId.s("title")), null, emptyList(), unitMismatch = true)
            }
        }
        val baseName = normalizeAccountBaseName(byId?.s("title") ?: raw)
        val nonCnyNameMatch = byId == null && metrics.any { m ->
            val cfg = definition(m)
            Units.currency(cfg.s("unit")) != "CNY" &&
                cfg.s("role") in setOf("balance", "accountChange") &&
                metricMatchesAccountName(m, baseName, raw)
        }
        val snapshotCandidates = cnyMetrics.filter { m ->
            val cfg = definition(m)
            (cfg.s("role") == "balance" || (cfg.s("kind") == "SNAPSHOT" && cfg.s("role").isBlank())) &&
                (m.s("id") == raw || metricMatchesAccountName(m, baseName, raw))
        }
        val ledgerCandidates = cnyMetrics.filter { m ->
            val cfg = definition(m)
            cfg.s("role") == "accountChange" && (m.s("id") == raw || metricMatchesAccountName(m, baseName, raw))
        }

        fun formatAccountDisplay(metric: JSONObject, cleanName: String, hasDuplicate: Boolean): Pair<String, String> {
            val sp = spaceTitles[metric.s("parent_id")].orEmpty()
            val display = when {
                !hasDuplicate -> cleanName
                sp.isNotBlank() -> "$sp · $cleanName"
                else -> "$cleanName (${metric.s("id").take(4)})"
            }
            return sp to display
        }

        if (byId != null) {
            val byIdCfg = definition(byId)
            val byIdIsSnapshot = byIdCfg.s("role") == "balance" || (byIdCfg.s("kind") == "SNAPSHOT" && byIdCfg.s("role").isBlank())
            val cleanName = normalizeAccountBaseName(byId.s("title"))
            val byIdExplicitCarrier = raw in explicitCarriers

            if (byIdIsSnapshot && !byIdExplicitCarrier) {
                val explicitLedgerIds = ledgersBySnap[byId.s("id")].orEmpty()
                val explicitLinkedLedgers = explicitLedgerIds.mapNotNull(cnyById::get)
                val sameBaseSnapshots = cnyMetrics.filter { m ->
                    val cfg = definition(m)
                    cfg.s("role") == "balance" && m.s("id") != byId.s("id") &&
                        normalizeAccountBaseName(m.s("title")).equals(cleanName, ignoreCase = true)
                }
                val hasDup = sameBaseSnapshots.isNotEmpty()
                val (sp, disp) = formatAccountDisplay(byId, cleanName, hasDup)

                val availableLedgers = ledgerCandidates.filter { snapsByLedger[it.s("id")].isNullOrEmpty() }
                val resolvedLedgers = if (explicitLedgerIds.isNotEmpty()) {
                    explicitLinkedLedgers
                } else {
                    val parentMatchedLedgers = byId.s("parent_id").takeIf(String::isNotBlank)?.let { pid ->
                        availableLedgers.filter { it.s("parent_id") == pid }
                    }.orEmpty()
                    when {
                        !hasDup -> availableLedgers
                        parentMatchedLedgers.isNotEmpty() -> parentMatchedLedgers
                        else -> emptyList()
                    }
                }
                val ambiguous = explicitLedgerIds.any { snapsByLedger[it].orEmpty().size > 1 } ||
                    explicitLedgerIds.isEmpty() && hasDup && availableLedgers.isNotEmpty() &&
                    resolvedLedgers.isEmpty() && byId.s("parent_id").isBlank()
                return ResolvedAccount(
                    name = cleanName,
                    snapshotMetric = byId,
                    ledgerMetrics = resolvedLedgers,
                    duplicateSnapshotIds = if (hasDup) (listOf(byId) + sameBaseSnapshots).map { it.s("id") } else emptyList(),
                    isAmbiguous = ambiguous,
                    spaceTitle = sp,
                    displayName = disp,
                    hasDuplicateName = hasDup,
                    explicitLedgerLinked = explicitLedgerIds.isNotEmpty()
                )
            }
            if (byIdCfg.s("role") == "accountChange" || !snapsByLedger[byId.s("id")].isNullOrEmpty()) {
                val explicitSnaps = snapsByLedger[byId.s("id")].orEmpty().mapNotNull(cnyById::get)
                val snap = when {
                    explicitSnaps.size == 1 -> explicitSnaps.single()
                    !snapsByLedger[byId.s("id")].isNullOrEmpty() -> null
                    else -> {
                        val parentMatchedSnap = byId.s("parent_id").takeIf(String::isNotBlank)?.let { pid ->
                            snapshotCandidates.filter { it.s("parent_id") == pid }
                        }.orEmpty()
                        when {
                            parentMatchedSnap.size == 1 -> parentMatchedSnap.single()
                            snapshotCandidates.size == 1 -> snapshotCandidates.single()
                            else -> null
                        }
                    }
                }
                if (snap != null) return resolve(snap.s("id"))
                val cleanAcc = cleanName
                val sameBaseCount = cnyMetrics.count { m ->
                    val cfg = definition(m)
                    cfg.s("role") in setOf("balance", "accountChange") &&
                        normalizeAccountBaseName(m.s("title")).equals(cleanAcc, ignoreCase = true)
                }
                val hasDup = sameBaseCount > 1
                val (sp, disp) = formatAccountDisplay(byId, cleanAcc, hasDup)
                val ambiguousSnap = explicitSnaps.size > 1 ||
                    explicitSnaps.isEmpty() && snapshotCandidates.size > 1
                return ResolvedAccount(
                    name = cleanAcc,
                    snapshotMetric = null,
                    ledgerMetrics = listOf(byId),
                    duplicateSnapshotIds = if (ambiguousSnap) snapshotCandidates.map { it.s("id") } else emptyList(),
                    isAmbiguous = ambiguousSnap,
                    spaceTitle = sp,
                    displayName = disp,
                    hasDuplicateName = hasDup,
                    explicitLedgerLinked = explicitSnaps.isNotEmpty()
                )
            }
        }
        if (snapshotCandidates.isEmpty() && ledgerCandidates.isEmpty() && nonCnyNameMatch) {
            return ResolvedAccount(baseName, null, emptyList(), unitMismatch = true)
        }
        val candidates = snapshotCandidates.ifEmpty { ledgerCandidates }
        val singleId = candidates.singleOrNull()?.s("id")
        if (singleId != null && singleId != raw) return resolve(singleId)
        val ambiguous = candidates.size > 1
        return ResolvedAccount(
            name = baseName,
            snapshotMetric = null,
            ledgerMetrics = emptyList(),
            duplicateSnapshotIds = if (ambiguous) candidates.map { it.s("id") } else emptyList(),
            isAmbiguous = ambiguous,
            hasDuplicateName = ambiguous
        )
    }
}

private fun AtlasStore.accountDirectory(): AccountDirectory = AccountDirectory(
    query("SELECT * FROM atlas_objects WHERE archived=0 ORDER BY title,id"),
    explicitCompositeCarrierIds(),
    query("SELECT from_id, to_id FROM atlas_relations WHERE kind=? ORDER BY rowid",
        arrayOf(DataLogicContracts.REL_ACCOUNT_LEDGER))
)

internal fun AtlasStore.resolveAccount(accountRef: String): ResolvedAccount = accountDirectory().resolve(accountRef)

internal fun AtlasStore.resolveAccounts(metricIds: List<String>): List<ResolvedAccount> =
    accountDirectory().let { directory -> metricIds.map(directory::resolve) }

internal fun AtlasStore.findOrCreateAccountSnapshotMetric(accountRef: String, putObject: (String, JSONObject) -> Unit): Pair<String, String> {
    val resolved = resolveAccount(accountRef)
    require(!resolved.isAmbiguous) { "存在多个同名「${resolved.name}」账户，请指定具体账户指标" }
    require(!resolved.unitMismatch) { "账户「${resolved.name}」单位不是人民币，不能按人民币余额计算" }
    val existing = resolved.snapshotMetric
    if (existing != null) return existing.s("id") to resolved.name
    val accountName = resolved.name.ifBlank { accountRef.trim() }
    val balanceTitle = if (accountName.endsWith("余额")) accountName else "${accountName}余额"
    val metrics = query("SELECT id,title,config FROM atlas_objects WHERE type='METRIC' AND archived=0 AND title=?", arrayOf(balanceTitle))
    val sameTitle = metrics.firstOrNull { m ->
        val cfg = JSONObject(m.s("config", "{}"))
        cfg.s("kind") == "SNAPSHOT" && Units.currency(cfg.s("unit")) == "CNY"
    }
    if (sameTitle != null) return sameTitle.s("id") to accountName
    val id = uid()
    val t = now()
    val cfg = obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT")
    putObject("atlas_objects", obj(
        "id" to id, "parent_id" to null, "type" to "METRIC", "title" to balanceTitle,
        "config" to cfg.toString(), "plugin_id" to null, "revision" to 1, "archived" to 0,
        "created_at" to t, "updated_at" to t
    ))
    resolved.ledgerMetrics.firstOrNull()?.let { ledger ->
        putObject("atlas_relations", obj(
            "id" to uid(), "from_id" to id, "to_id" to ledger.s("id"),
            "kind" to DataLogicContracts.REL_ACCOUNT_LEDGER
        ))
    }
    return id to accountName
}

internal fun AtlasStore.findOrCreateAccountLedgerMetric(accountRef: String, putObject: (String, JSONObject) -> Unit): Pair<String, String> {
    val resolved = resolveAccount(accountRef)
    require(!resolved.isAmbiguous) { "存在多个同名「${resolved.name}」账户，请指定具体账户指标" }
    require(!resolved.unitMismatch) { "账户「${resolved.name}」单位不是人民币，不能按人民币流水关联" }
    val existing = resolved.ledgerMetrics.firstOrNull()
    if (existing != null) return existing.s("id") to resolved.name
    val accountName = resolved.name.ifBlank { accountRef.trim() }
    val ledgerTitle = if (accountName.endsWith("流水")) accountName else "${accountName}流水"
    val metrics = query("SELECT id,title,config FROM atlas_objects WHERE type='METRIC' AND archived=0 AND title=?", arrayOf(ledgerTitle))
    val sameTitle = metrics.firstOrNull { m ->
        val cfg = JSONObject(m.s("config", "{}"))
        cfg.s("kind") == "CHANGE" && Units.currency(cfg.s("unit")) == "CNY"
    }
    if (sameTitle != null) return sameTitle.s("id") to accountName
    val id = uid()
    val t = now()
    val cfg = obj("kind" to "CHANGE", "unit" to "元", "role" to "accountChange", "aggregate" to "SUM")
    putObject("atlas_objects", obj(
        "id" to id, "parent_id" to resolved.snapshotMetric?.s("parent_id")?.ifBlank { null }, "type" to "METRIC", "title" to ledgerTitle,
        "config" to cfg.toString(), "plugin_id" to null, "revision" to 1, "archived" to 0,
        "created_at" to t, "updated_at" to t
    ))
    resolved.snapshotMetric?.let { snap ->
        putObject("atlas_relations", obj(
            "id" to uid(), "from_id" to snap.s("id"), "to_id" to id,
            "kind" to DataLogicContracts.REL_ACCOUNT_LEDGER
        ))
    }
    return id to accountName
}

private fun AtlasStore.resolveBalanceItemTitle(
    fields: JSONObject,
    linkedCatId: String,
    fallbackTitle: String
): String {
    val explicit = fields.s("_recordTitle")
    if (explicit.isNotBlank()) return explicit
    if (linkedCatId.isNotBlank()) {
        val linkedTitle = one("atlas_facts", linkedCatId)?.let { cat ->
            runCatching { JSONObject(cat.s("fields_json", "{}")) }.getOrNull()?.s("_recordTitle")?.takeIf(String::isNotBlank)
                ?: one("atlas_objects", cat.s("metric_id"))?.s("title")
        }
        if (!linkedTitle.isNullOrBlank()) return linkedTitle
    }
    if (fields.s("flow") == "transfer") return "转账"
    return fallbackTitle.ifBlank { "流水" }
}

private class BoundedIncludedChanges(private val max: Int = 30) {
    private data class Entry(val date: String, val sortKey: String, val rowId: Long, val item: JSONObject) : Comparable<Entry> {
        override fun compareTo(other: Entry): Int =
            compareValuesBy(this, other, { it.date }, { it.sortKey }, { it.rowId })
    }

    var totalCount: Int = 0
        private set
    private val items = ArrayList<Entry>(max + 1)

    inline fun record(date: String, sortKey: String, rowId: Long, buildItem: () -> JSONObject) {
        totalCount++
        if (items.size >= max) {
            val last = items.last()
            val cmp = compareValuesBy(Triple(date, sortKey, rowId), Triple(last.date, last.sortKey, last.rowId), { it.first }, { it.second }, { it.third })
            if (cmp >= 0) return
        }
        val entry = Entry(date, sortKey, rowId, buildItem())
        var pos = items.size
        while (pos > 0 && entry < items[pos - 1]) pos--
        items.add(pos, entry)
        if (items.size > max) items.removeAt(max)
    }

    fun jsonArray(): JSONArray = JSONArray(items.map { it.item })
    val truncated: Boolean get() = totalCount > max
}

private sealed class AmountParseResult {
    object Missing : AmountParseResult()
    data class Valid(val amount: BigDecimal) : AmountParseResult()
    data class Invalid(val reason: String) : AmountParseResult()
}

private fun parseCnyAmount(
    rawStr: String?,
    fields: JSONObject,
    config: JSONObject,
    targetUnit: String
): AmountParseResult {
    val rawDec = if (rawStr.isNullOrBlank()) {
        null
    } else {
        runCatching { decimal(rawStr) }.getOrNull()
            ?: return AmountParseResult.Invalid("金额格式无效：$rawStr")
    }
    val resolved = safeResolveRecordValue(rawDec, fields, config)
    if (resolved.invalid) {
        return AmountParseResult.Invalid(resolved.reason ?: "金额字段无效")
    }
    val value = resolved.value ?: return AmountParseResult.Missing
    val converted = runCatching { Units.convert(value, config.s("unit").ifBlank { targetUnit }, targetUnit) }
        .getOrElse { err -> return AmountParseResult.Invalid(err.message ?: "单位转换失败") }
    return AmountParseResult.Valid(converted)
}

internal fun AtlasStore.computeAccountBalance(
    snapshotMetricId: String?,
    changeMetricIds: List<String>,
    asOf: String,
    accountName: String = "",
    includeChangeDetails: Boolean = false,
    allowLegacyNameMatch: Boolean = true
): JSONObject = synchronized(this) {
    computeAccountBalanceImpl(snapshotMetricId, changeMetricIds, asOf, accountName, includeChangeDetails, allowLegacyNameMatch)
}

private fun AtlasStore.computeAccountBalanceImpl(
    snapshotMetricId: String?,
    changeMetricIds: List<String>,
    asOf: String,
    accountName: String = "",
    includeChangeDetails: Boolean = false,
    allowLegacyNameMatch: Boolean = true
): JSONObject {
    LocalDate.parse(asOf)
    val epoch = currentEpoch()
    val distinctChanges = changeMetricIds.filter(String::isNotBlank).distinct()
    val anchorMetric = snapshotMetricId?.takeIf(String::isNotBlank)?.let { one("atlas_objects", it) }
    val definition = anchorMetric?.let { JSONObject(it.s("config", "{}")) }
    if (anchorMetric != null && definition != null) {
        require(definition.s("kind") == "SNAPSHOT" && Units.currency(definition.s("unit")) == "CNY") { "请选择人民币余额" }
    }
    val targetUnit = definition?.s("unit")?.ifBlank { "元" } ?: "元"
    val resolvedAccountName = accountName.ifBlank {
        anchorMetric?.let { normalizeAccountBaseName(it.s("title")) }.orEmpty()
    }

    val anchor = anchorMetric?.let {
        val rawRequired = if (definition?.has("expression") == true) "" else "AND value IS NOT NULL"
        query("""
            SELECT rowid AS _rowid, * FROM atlas_facts
            WHERE metric_id=? AND deleted=0 $rawRequired AND local_date<=?
            ORDER BY local_date DESC, julianday(COALESCE(occurred_at,created_at)) DESC,
                     julianday(created_at) DESC, rowid DESC LIMIT 1
        """.trimIndent(), arrayOf(anchorMetric.s("id"), asOf)).firstOrNull()
    }

    if (anchor == null) {
        var ledgerTotal = BigDecimal.ZERO
        var missingCount = 0
        var invalidCount = 0
        var firstInvalidReason: String? = null
        val seenLinkedCats = HashSet<String>()
        val seenUnlinkedEvents = HashSet<String>()
        val boundedLedger = if (includeChangeDetails) BoundedIncludedChanges() else null
        for (id in distinctChanges) {
            val c = one("atlas_objects", id)?.let { runCatching { JSONObject(it.s("config", "{}")) }.getOrNull() } ?: continue
            require(c.s("kind") == "CHANGE" && Units.currency(c.s("unit")) == "CNY") { "账户变化必须为人民币变化指标" }
            readableDatabase.rawQuery(
                """
                SELECT f.rowid,f.value,f.fields_json,f.event_id,f.id,f.local_date,COALESCE(f.occurred_at,f.created_at,''),o.title
                FROM atlas_facts f JOIN atlas_objects o ON o.id=f.metric_id
                WHERE f.metric_id=? AND f.deleted=0 AND f.local_date<=?
                """.trimIndent(),
                arrayOf(id, asOf)
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val fields = runCatching { JSONObject(cursor.getString(2)) }.getOrDefault(JSONObject())
                    val linkedCatId = fields.s("_linkedCategoryRecordId")
                    val evId = cursor.getString(3).orEmpty()
                    if (linkedCatId.isNotBlank()) seenLinkedCats.add(linkedCatId)
                    else if (evId.isNotBlank() && fields.s("flow") == "transfer") seenUnlinkedEvents.add(evId)
                    val rawStr = if (cursor.isNull(1)) null else cursor.getString(1)
                    when (val parsed = parseCnyAmount(rawStr, fields, c, targetUnit)) {
                        is AmountParseResult.Missing -> {
                            missingCount++
                            continue
                        }
                        is AmountParseResult.Invalid -> {
                            invalidCount++
                            if (firstInvalidReason == null) firstInvalidReason = parsed.reason
                            continue
                        }
                        is AmountParseResult.Valid -> {
                            val v = parsed.amount
                            ledgerTotal += v
                            if (boundedLedger != null) {
                                val txDate = cursor.getString(5).orEmpty()
                                val sortKey = cursor.getString(6).orEmpty()
                                val txRowId = cursor.getLong(0)
                                val factId = cursor.getString(4)
                                val fallback = cursor.getString(7).orEmpty()
                                boundedLedger.record(txDate, sortKey, txRowId) {
                                    val itemTitle = resolveBalanceItemTitle(fields, linkedCatId, fallback)
                                    obj("id" to factId, "title" to itemTitle, "amount" to v.stripTrailingZeros().toPlainString(),
                                        "date" to txDate, "flow" to fields.s("flow").ifBlank { null })
                                }
                            }
                        }
                    }
                }
            }
        }
        if (resolvedAccountName.isNotBlank() || snapshotMetricId != null || distinctChanges.isNotEmpty()) {
            val categoryMetrics = query("SELECT id,config FROM atlas_objects WHERE type='METRIC' AND archived=0")
                .map { it.s("id") to JSONObject(it.s("config", "{}")) }
                .filter { (_, cfg) -> cfg.s("role") in setOf("income", "expense") && Units.currency(cfg.s("unit")) == "CNY" }
                .toMap()
            if (categoryMetrics.isNotEmpty()) {
                val placeholders = categoryMetrics.keys.joinToString(",") { "?" }
                val queryArgs = (categoryMetrics.keys.toList() + asOf).toTypedArray()
                readableDatabase.rawQuery(
                    """
                    SELECT f.rowid,f.id,f.metric_id,f.value,f.fields_json,f.event_id,f.local_date,COALESCE(f.occurred_at,f.created_at,''),o.title
                    FROM atlas_facts f JOIN atlas_objects o ON o.id=f.metric_id
                    WHERE f.metric_id IN ($placeholders) AND f.deleted=0 AND f.local_date<=?
                    """.trimIndent(),
                    queryArgs
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val catId = cursor.getString(1).orEmpty()
                        val evId = cursor.getString(5).orEmpty()
                        if (catId in seenLinkedCats || evId in seenUnlinkedEvents) continue
                        val fields = runCatching { JSONObject(cursor.getString(4)) }.getOrDefault(JSONObject())
                        if (fields.s("flow") == "transfer") continue
                        val taggedAccount = fields.s("account").ifBlank { fields.s("accountName") }
                        val taggedMetricId = fields.s("_accountMetricId").ifBlank { fields.s("accountId") }
                        val matchesAccount = when {
                            taggedMetricId.isNotBlank() -> taggedMetricId in distinctChanges || taggedMetricId == snapshotMetricId
                            allowLegacyNameMatch && taggedAccount.isNotBlank() && resolvedAccountName.isNotBlank() ->
                                normalizeAccountBaseName(taggedAccount).equals(resolvedAccountName, ignoreCase = true)
                            else -> false
                        }
                        if (!matchesAccount) continue
                        val c = categoryMetrics[cursor.getString(2)] ?: continue
                        val rawStr = if (cursor.isNull(3)) null else cursor.getString(3)
                        when (val parsed = parseCnyAmount(rawStr, fields, c, targetUnit)) {
                            is AmountParseResult.Missing -> {
                                missingCount++
                                continue
                            }
                            is AmountParseResult.Invalid -> {
                                invalidCount++
                                if (firstInvalidReason == null) firstInvalidReason = parsed.reason
                                continue
                            }
                            is AmountParseResult.Valid -> {
                                val v = parsed.amount
                                ledgerTotal += v
                                if (boundedLedger != null) {
                                    val txDate = cursor.getString(6).orEmpty()
                                    val sortKey = cursor.getString(7).orEmpty()
                                    val txRowId = cursor.getLong(0)
                                    val fallback = cursor.getString(8).orEmpty().ifBlank { "收支" }
                                    boundedLedger.record(txDate, sortKey, txRowId) {
                                        val itemTitle = resolveBalanceItemTitle(fields, "", fallback)
                                        obj("id" to catId, "title" to itemTitle, "amount" to v.stripTrailingZeros().toPlainString(),
                                            "date" to txDate, "flow" to fields.s("flow").ifBlank { null })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val status = if (invalidCount > 0) ReadStatus.ERROR.wire else ReadStatus.MISSING_ANCHOR.wire
        val reason = when {
            invalidCount > 0 -> "有 $invalidCount 条记录数值异常：${firstInvalidReason ?: "无法解析"}"
            distinctChanges.isEmpty() && ledgerTotal.signum() == 0 && missingCount == 0 -> "缺少实测余额"
            else -> "尚未记录${resolvedAccountName.ifBlank { "该账户" }}实测余额，已记录流水变动 ${ledgerTotal.stripTrailingZeros().toPlainString()} ${if (targetUnit == "CNY") "元" else targetUnit}"
        }
        return obj(
            "balanceProjection" to true,
            "hasAnchor" to false,
            "accountKey" to (snapshotMetricId?.ifBlank { null } ?: distinctChanges.firstOrNull() ?: resolvedAccountName),
            "account" to resolvedAccountName,
            "snapshotMetricId" to snapshotMetricId?.ifBlank { null },
            "asOf" to asOf,
            "epoch" to epoch,
            "source" to if (distinctChanges.isEmpty() && ledgerTotal.signum() == 0 && missingCount == 0 && invalidCount == 0) "none" else "ledger_only",
            "status" to status,
            "value" to null,
            "ledgerTotal" to ledgerTotal.takeIf { invalidCount == 0 }?.stripTrailingZeros()?.toPlainString(),
            "unit" to targetUnit,
            "missingCount" to missingCount,
            "invalidCount" to invalidCount,
            "reason" to reason
        ).apply {
            if (boundedLedger != null) {
                put("includedChangeCount", boundedLedger.totalCount)
                put("includedChangesTruncated", boundedLedger.truncated)
                put("includedChanges", boundedLedger.jsonArray())
            }
        }
    }

    val anchorDate = anchor.s("local_date")
    val anchorOccurred = anchor.s("occurred_at")
    val anchorCreated = anchor.s("created_at")
    val anchorRowId = anchor.optLong("_rowid", 0L)
    val anchorZone = runCatching { ZoneId.of(anchor.s("zone").ifBlank { ZoneId.systemDefault().id }) }.getOrDefault(ZoneId.systemDefault())
    val anchorEnteredLive = anchorCreated.isNotBlank() && runCatching {
        Instant.parse(anchorCreated).atZone(anchorZone).toLocalDate().toString() == anchorDate
    }.getOrDefault(false)

    val anchorFields = runCatching { JSONObject(anchor.s("fields_json")) }.getOrDefault(JSONObject())
    val anchorParsed = parseCnyAmount(anchor.s("value"), anchorFields, definition!!, targetUnit)
    if (anchorParsed !is AmountParseResult.Valid) {
        val reason = (anchorParsed as? AmountParseResult.Invalid)?.reason ?: "实测余额记录值无效"
        return obj(
            "balanceProjection" to true,
            "hasAnchor" to true,
            "accountKey" to anchorMetric.s("id"),
            "account" to resolvedAccountName,
            "snapshotMetricId" to anchorMetric.s("id"),
            "asOf" to asOf,
            "epoch" to epoch,
            "source" to "error",
            "status" to ReadStatus.ERROR.wire,
            "value" to null,
            "unit" to targetUnit,
            "anchorDate" to anchorDate,
            "anchorId" to anchor.s("id"),
            "invalidCount" to 1,
            "reason" to reason
        )
    }
    val measured = anchorParsed.amount
    var balance = measured
    var uncertain = BigDecimal.ZERO
    var uncertainCount = 0
    var missingCount = 0
    var invalidCount = 0
    var firstInvalidReason: String? = null
    val seenLinkedCategoryIds = HashSet<String>()
    val seenUnlinkedEventIds = HashSet<String>()
    val boundedIncluded = if (includeChangeDetails) BoundedIncludedChanges() else null
    var appliedCount = 0

    fun sameDayRelation(txOccurred: String, txCreated: String, txZoneStr: String, txRowId: Long): Int {
        if (anchorOccurred.isNotEmpty() && txOccurred.isNotEmpty()) {
            val cmp = Instant.parse(txOccurred).compareTo(Instant.parse(anchorOccurred))
            if (cmp != 0) return cmp
            val createdCmp = if (txCreated.isNotBlank() && anchorCreated.isNotBlank()) {
                runCatching { Instant.parse(txCreated).compareTo(Instant.parse(anchorCreated)) }
                    .getOrElse { txCreated.compareTo(anchorCreated) }
            } else 0
            return if (createdCmp != 0) createdCmp else txRowId.compareTo(anchorRowId)
        }
        val txZone = runCatching { ZoneId.of(txZoneStr.ifBlank { ZoneId.systemDefault().id }) }.getOrDefault(ZoneId.systemDefault())
        val txEnteredLive = txCreated.isNotBlank() && runCatching {
            Instant.parse(txCreated).atZone(txZone).toLocalDate().toString() == anchorDate
        }.getOrDefault(false)
        if (anchorEnteredLive && txEnteredLive && anchorCreated.isNotBlank() && txCreated.isNotBlank()) {
            val cmp = Instant.parse(txCreated).compareTo(Instant.parse(anchorCreated))
            return if (cmp != 0) cmp else txRowId.compareTo(anchorRowId)
        }
        return 0
    }

    for (id in distinctChanges) {
        val c = one("atlas_objects", id)?.let { runCatching { JSONObject(it.s("config", "{}")) }.getOrNull() } ?: continue
        require(c.s("kind") == "CHANGE" && Units.currency(c.s("unit")) == "CNY") { "账户变化必须为同币种的变化指标" }
        readableDatabase.rawQuery(
            """
            SELECT f.rowid,f.value,f.fields_json,f.local_date,f.occurred_at,f.created_at,f.zone,f.event_id,f.id,o.title
            FROM atlas_facts f JOIN atlas_objects o ON o.id=f.metric_id
            WHERE f.metric_id=? AND f.deleted=0 AND f.local_date BETWEEN ? AND ?
            """.trimIndent(),
            arrayOf(id, anchorDate, asOf)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val txDate = cursor.getString(3)
                val txRowId = cursor.getLong(0)
                val txOcc = cursor.getString(4).orEmpty()
                val txCreated = cursor.getString(5).orEmpty()
                val relation = if (txDate > anchorDate) 1
                else sameDayRelation(txOcc, txCreated, cursor.getString(6).orEmpty(), txRowId)
                if (relation < 0) continue
                val fields = runCatching { JSONObject(cursor.getString(2)) }.getOrDefault(JSONObject())
                val linkedCatId = fields.s("_linkedCategoryRecordId")
                val evId = cursor.getString(7).orEmpty()
                if (linkedCatId.isNotBlank()) seenLinkedCategoryIds.add(linkedCatId)
                else if (evId.isNotBlank() && fields.s("flow") == "transfer") seenUnlinkedEventIds.add(evId)
                val rawStr = if (cursor.isNull(1)) null else cursor.getString(1)
                val v = when (val parsed = parseCnyAmount(rawStr, fields, c, targetUnit)) {
                    is AmountParseResult.Missing -> {
                        missingCount++
                        continue
                    }
                    is AmountParseResult.Invalid -> {
                        invalidCount++
                        if (firstInvalidReason == null) firstInvalidReason = parsed.reason
                        continue
                    }
                    is AmountParseResult.Valid -> parsed.amount
                }
                if (relation > 0) {
                    balance += v
                    appliedCount++
                    if (boundedIncluded != null) {
                        val factId = cursor.getString(8)
                        val fallback = cursor.getString(9).orEmpty()
                        boundedIncluded.record(txDate, txOcc.ifBlank { txCreated }, txRowId) {
                            val itemTitle = resolveBalanceItemTitle(fields, linkedCatId, fallback)
                            obj("id" to factId, "title" to itemTitle, "amount" to v.stripTrailingZeros().toPlainString(),
                                "date" to txDate, "flow" to fields.s("flow").ifBlank { null })
                        }
                    }
                } else { uncertain += v; uncertainCount++ }
            }
        }
    }

    // Legacy compatibility: include unlinked income/expense records tagged with this account
    if (resolvedAccountName.isNotBlank() || distinctChanges.isNotEmpty()) {
        val categoryMetrics = query("SELECT id,config FROM atlas_objects WHERE type='METRIC' AND archived=0")
            .map { it.s("id") to JSONObject(it.s("config", "{}")) }
            .filter { (_, cfg) -> cfg.s("role") in setOf("income", "expense") && Units.currency(cfg.s("unit")) == "CNY" }
            .toMap()
        if (categoryMetrics.isNotEmpty()) {
            val placeholders = categoryMetrics.keys.joinToString(",") { "?" }
            val queryArgs = (categoryMetrics.keys.toList() + listOf(anchorDate, asOf)).toTypedArray()
            readableDatabase.rawQuery(
                """
                SELECT f.rowid,f.id,f.metric_id,f.value,f.fields_json,f.local_date,f.occurred_at,f.created_at,f.zone,f.event_id,o.title
                FROM atlas_facts f JOIN atlas_objects o ON o.id=f.metric_id
                WHERE f.metric_id IN ($placeholders) AND f.deleted=0 AND f.local_date BETWEEN ? AND ?
                """.trimIndent(),
                queryArgs
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val catId = cursor.getString(1).orEmpty()
                    val evId = cursor.getString(9).orEmpty()
                    if (catId in seenLinkedCategoryIds || evId in seenUnlinkedEventIds) continue
                    val fields = runCatching { JSONObject(cursor.getString(4)) }.getOrDefault(JSONObject())
                    if (fields.s("flow") == "transfer") continue
                    val taggedAccount = fields.s("account").ifBlank { fields.s("accountName") }
                    val taggedMetricId = fields.s("_accountMetricId").ifBlank { fields.s("accountId") }
                    val matchesAccount = when {
                        taggedMetricId.isNotBlank() -> taggedMetricId == anchorMetric.s("id") || taggedMetricId in distinctChanges
                        allowLegacyNameMatch && taggedAccount.isNotBlank() && resolvedAccountName.isNotBlank() ->
                            normalizeAccountBaseName(taggedAccount).equals(resolvedAccountName, ignoreCase = true)
                        else -> false
                    }
                    if (!matchesAccount) continue
                    val txDate = cursor.getString(5)
                    val txRowId = cursor.getLong(0)
                    val txOcc = cursor.getString(6).orEmpty()
                    val txCreated = cursor.getString(7).orEmpty()
                    val relation = if (txDate > anchorDate) 1
                    else sameDayRelation(txOcc, txCreated, cursor.getString(8).orEmpty(), txRowId)
                    if (relation < 0) continue
                    val c = categoryMetrics[cursor.getString(2)] ?: continue
                    val rawStr = if (cursor.isNull(3)) null else cursor.getString(3)
                    val v = when (val parsed = parseCnyAmount(rawStr, fields, c, targetUnit)) {
                        is AmountParseResult.Missing -> {
                            missingCount++
                            continue
                        }
                        is AmountParseResult.Invalid -> {
                            invalidCount++
                            if (firstInvalidReason == null) firstInvalidReason = parsed.reason
                            continue
                        }
                        is AmountParseResult.Valid -> parsed.amount
                    }
                    if (relation > 0) {
                        balance += v
                        appliedCount++
                        if (boundedIncluded != null) {
                            val fallback = cursor.getString(10).orEmpty().ifBlank { "收支" }
                            boundedIncluded.record(txDate, txOcc.ifBlank { txCreated }, txRowId) {
                                val itemTitle = resolveBalanceItemTitle(fields, "", fallback)
                                obj("id" to catId, "title" to itemTitle, "amount" to v.stripTrailingZeros().toPlainString(),
                                    "date" to txDate, "flow" to fields.s("flow").ifBlank { null })
                            }
                        }
                    } else { uncertain += v; uncertainCount++ }
                }
            }
        }
    }

    val complete = missingCount == 0 && uncertainCount == 0 && invalidCount == 0
    val status = when {
        invalidCount > 0 -> ReadStatus.ERROR.wire
        uncertainCount > 0 -> ReadStatus.UNCERTAIN_SAME_DAY.wire
        missingCount > 0 -> "missing_amount"
        else -> ReadStatus.OK.wire
    }
    val statusReason = when {
        invalidCount > 0 -> "$invalidCount 条流水金额异常：${firstInvalidReason ?: "无法解析"}"
        uncertainCount > 0 && missingCount > 0 -> "$uncertainCount 条同日流水先后待核对，$missingCount 条金额待补充"
        uncertainCount > 0 -> "$uncertainCount 条同日流水先后待核对"
        missingCount > 0 -> "$missingCount 条流水金额待补充"
        else -> null
    }
    val source = if (complete && appliedCount == 0) "snapshot" else "projection"
    return obj(
        "balanceProjection" to true,
        "hasAnchor" to true,
        "accountKey" to anchorMetric.s("id"),
        "account" to resolvedAccountName,
        "snapshotMetricId" to anchorMetric.s("id"),
        "asOf" to asOf,
        "epoch" to epoch,
        "source" to source,
        "status" to status,
        "negative" to (complete && balance.signum() < 0),
        "value" to balance.takeIf { complete }?.stripTrailingZeros()?.toPlainString(),
        "netDelta" to (balance - measured).takeIf { complete }?.stripTrailingZeros()?.toPlainString(),
        "confirmedDelta" to (balance - measured).stripTrailingZeros().toPlainString(),
        "confirmedPart" to balance.stripTrailingZeros().toPlainString(),
        "anchorValue" to measured.stripTrailingZeros().toPlainString(),
        "unit" to targetUnit,
        "anchorDate" to anchorDate,
        "anchorId" to anchor.s("id"),
        "appliedChangeCount" to appliedCount,
        "uncertainSameDayCount" to uncertainCount,
        "uncertainSameDayDelta" to uncertain.stripTrailingZeros().toPlainString(),
        "missingCount" to missingCount,
        "invalidCount" to invalidCount
    ).apply {
        if (boundedIncluded != null) {
            put("includedChangeCount", boundedIncluded.totalCount)
            put("includedChangesTruncated", boundedIncluded.truncated)
            put("includedChanges", boundedIncluded.jsonArray())
        }
        if (statusReason != null) put("reason", statusReason)
    }
}

internal data class AssetGroupSpec(
    val id: String,
    val title: String,
    val unit: String,
    val members: List<JSONObject>,
    val carrierMetrics: List<JSONObject>,
    val conflicts: List<String>,
    val spaceTitle: String,
    val isImplicit: Boolean = false
)

internal fun AtlasStore.compositeConflictReasons(): List<String> {
    val allObjects = query("SELECT id,parent_id,type,title,config FROM atlas_objects WHERE archived=0 ORDER BY title,id")
    val explicitCarriers = explicitCompositeCarrierIds()
    val groups = allObjects.filter { it.s("type") == DataLogicContracts.TYPE_ASSET_GROUP }
    val rels = query(
        "SELECT from_id, to_id, kind FROM atlas_relations WHERE kind IN (?,?) ORDER BY rowid",
        arrayOf(DataLogicContracts.REL_ASSET_MEMBER, DataLogicContracts.REL_COMPOSITE_CARRIER)
    )
    val claimedCarrierIds = rels.filter { it.s("kind") == DataLogicContracts.REL_COMPOSITE_CARRIER }
        .map { it.s("to_id") }
        .toMutableSet()
    groups.forEach { g ->
        val cfg = runCatching { JSONObject(g.s("config", "{}")) }.getOrNull() ?: return@forEach
        val cid = cfg.s("carrierMetricId")
        if (cid.isNotBlank()) claimedCarrierIds.add(cid)
    }
    val reasons = mutableListOf<String>()
    val unclaimedCarriers = allObjects.filter { m ->
        m.s("type") == "METRIC" &&
            m.s("id") !in claimedCarrierIds &&
            (isMetricCompositeCarrier(m, explicitCarriers) ||
                (isAmbiguousCompositeCandidateTitle(m.s("title")) &&
                    runCatching { JSONObject(m.s("config", "{}")) }.getOrNull()?.s("role") == "balance"))
    }
    if (groups.isNotEmpty() && unclaimedCarriers.isNotEmpty()) {
        reasons += "存在未绑定到资产组的候选总资产指标：${unclaimedCarriers.joinToString("、") { it.s("title") }}"
    } else if (groups.isEmpty() && unclaimedCarriers.size > 1) {
        reasons += "存在多个候选总资产指标，无法确认唯一口径：${unclaimedCarriers.joinToString("、") { it.s("title") }}"
    }
    return reasons
}

internal fun AtlasStore.assetGroups(): List<AssetGroupSpec> {
    val allObjects = query("SELECT * FROM atlas_objects WHERE archived=0 ORDER BY title,id")
    val objectsById = allObjects.associateBy { it.s("id") }
    val spaceTitles = allObjects.filter { it.s("type") in setOf("FOLDER", "PROJECT") }
        .associate { it.s("id") to it.s("title").trim() }
    val explicitCarriers = explicitCompositeCarrierIds()
    val rels = query(
        "SELECT from_id, to_id, kind FROM atlas_relations WHERE kind IN (?,?) ORDER BY rowid",
        arrayOf(DataLogicContracts.REL_ASSET_MEMBER, DataLogicContracts.REL_COMPOSITE_CARRIER)
    )
    val membersByGroup = rels.filter { it.s("kind") == DataLogicContracts.REL_ASSET_MEMBER }
        .groupBy({ it.s("from_id") }, { it.s("to_id") })
    val carriersByGroup = rels.filter { it.s("kind") == DataLogicContracts.REL_COMPOSITE_CARRIER }
        .groupBy({ it.s("from_id") }, { it.s("to_id") })

    val groupObjects = allObjects.filter { it.s("type") == DataLogicContracts.TYPE_ASSET_GROUP }
    return groupObjects.map { g ->
        val gid = g.s("id")
        val cfg = runCatching { JSONObject(g.s("config", "{}")) }.getOrNull() ?: JSONObject()
        val unit = cfg.s("unit").ifBlank { "元" }
        val relMemberIds = membersByGroup[gid].orEmpty()
        val cfgMemberIds = buildList {
            val arr = cfg.optJSONArray("memberMetricIds")
            if (arr != null) for (i in 0 until arr.length()) add(arr.optString(i))
        }
        val memberIds = (relMemberIds.ifEmpty { cfgMemberIds }).distinct()
        val relCarrierIds = carriersByGroup[gid].orEmpty()
        val cfgCarrierId = cfg.s("carrierMetricId").takeIf(String::isNotBlank)
        val carrierIds = relCarrierIds.ifEmpty { listOfNotNull(cfgCarrierId) }.distinct()

        val conflicts = mutableListOf<String>()
        val validMembers = mutableListOf<JSONObject>()
        for (mid in memberIds) {
            val obj = objectsById[mid]
            if (obj == null || obj.s("type") != "METRIC") {
                conflicts += "成员指标已归档或不存在（$mid）"
                continue
            }
            if (isMetricCompositeCarrier(obj, explicitCarriers) || mid in carrierIds) {
                conflicts += "成员「${obj.s("title")}」属于聚合载体，不能作为被累加成员"
                continue
            }
            val mCfg = runCatching { JSONObject(obj.s("config", "{}")) }.getOrNull() ?: JSONObject()
            if (Units.currency(mCfg.s("unit")) != Units.currency(unit)) {
                conflicts += "成员「${obj.s("title")}」单位（${mCfg.s("unit")}）与资产组（$unit）不一致"
                continue
            }
            validMembers += obj
        }
        if (validMembers.isEmpty() && memberIds.isEmpty()) {
            conflicts += "资产组「${g.s("title")}」尚未配置成员账户"
        }
        val carriers = carrierIds.mapNotNull { objectsById[it] }.filter { it.s("type") == "METRIC" }
        val spaceTitle = spaceTitles[g.s("parent_id")].orEmpty()
        AssetGroupSpec(
            id = gid,
            title = g.s("title").ifBlank { "总资产" },
            unit = unit,
            members = validMembers,
            carrierMetrics = carriers,
            conflicts = conflicts,
            spaceTitle = spaceTitle,
            isImplicit = false
        )
    }
}

internal fun AtlasStore.evaluateAssetGroup(
    groupRef: String? = null,
    asOf: String = LocalDate.now().toString()
): JSONObject = readDataset {
    evaluateAssetGroupImpl(groupRef, asOf)
}

private fun AtlasStore.evaluateAssetGroupImpl(
    groupRef: String? = null,
    asOf: String,
    valuations: AccountValuations = AccountValuations(this, asOf)
): JSONObject {
    LocalDate.parse(asOf)
    val epoch = currentEpoch()
    val groups = assetGroups()
    val explicitConflicts = compositeConflictReasons()

    val defaultGroup = groupRef.isNullOrBlank() || groupRef == DEFAULT_ASSET_GROUP
    val selected: AssetGroupSpec? = if (defaultGroup) {
        when {
            groups.size == 1 && explicitConflicts.isEmpty() -> groups.single()
            groups.size > 1 -> {
                val totalGroups = groups.filter { it.title == "总资产" }
                if (totalGroups.size == 1 && explicitConflicts.isEmpty()) totalGroups.single()
                else {
                    return obj(
                        "assetGroup" to true,
                        "isCompositeGroup" to true,
                        "balanceProjection" to true,
                        "asOf" to asOf,
                        "epoch" to epoch,
                        "status" to ReadStatus.AMBIGUOUS.wire,
                        "value" to null,
                        "unit" to "元",
                        "conflicts" to JSONArray((explicitConflicts + "存在 ${groups.size} 个资产组，请明确指定目标组").distinct()),
                        "candidateGroups" to JSONArray(groups.map { obj("id" to it.id, "title" to it.title) }),
                        "reason" to "存在多个资产组，无法确定默认汇总口径，请明确选择"
                    )
                }
            }
            groups.isEmpty() && explicitConflicts.isNotEmpty() -> {
                return obj(
                    "assetGroup" to true,
                    "isCompositeGroup" to true,
                    "balanceProjection" to true,
                    "asOf" to asOf,
                    "epoch" to epoch,
                    "status" to ReadStatus.AMBIGUOUS.wire,
                    "value" to null,
                    "unit" to "元",
                    "conflicts" to JSONArray(explicitConflicts),
                    "reason" to explicitConflicts.first()
                )
            }
            else -> null
        }
    } else {
        val raw = groupRef.orEmpty().trim()
        val exactByIdOrCarrier = groups.filter { g ->
            g.id == raw || g.carrierMetrics.any { it.s("id") == raw }
        }
        when {
            exactByIdOrCarrier.size == 1 -> exactByIdOrCarrier.single()
            exactByIdOrCarrier.size > 1 -> {
                return obj(
                    "assetGroup" to true,
                    "isCompositeGroup" to true,
                    "balanceProjection" to true,
                    "asOf" to asOf,
                    "epoch" to epoch,
                    "status" to ReadStatus.AMBIGUOUS.wire,
                    "value" to null,
                    "unit" to "元",
                    "conflicts" to JSONArray(listOf("标识符「$raw」命中了多个资产组")),
                    "reason" to "资产组关系存在冲突，命中了多个资产组"
                )
            }
            else -> {
                val cleanRef = normalizeAccountBaseName(raw)
                val byTitle = groups.filter { g ->
                    g.title.equals(raw, ignoreCase = true) ||
                        normalizeAccountBaseName(g.title).equals(cleanRef, ignoreCase = true)
                }
                when {
                    byTitle.size == 1 -> byTitle.single()
                    byTitle.size > 1 -> {
                        return obj(
                            "assetGroup" to true,
                            "isCompositeGroup" to true,
                            "balanceProjection" to true,
                            "asOf" to asOf,
                            "epoch" to epoch,
                            "status" to ReadStatus.AMBIGUOUS.wire,
                            "value" to null,
                            "unit" to "元",
                            "conflicts" to JSONArray(listOf("存在多个名为「$raw」的资产组")),
                            "candidateGroups" to JSONArray(byTitle.map { obj("id" to it.id, "title" to it.title) }),
                            "reason" to "存在多个同名资产组「$raw」，请明确选择"
                        )
                    }
                    else -> {
                        // 检查是否是尚未关联任何显式组的孤立载体指标（比如冲突跳过了迁移的老库载体）
                        val objMatch = one("atlas_objects", raw)
                        val explicitCarriers = explicitCompositeCarrierIds()
                        if (objMatch != null && objMatch.s("type") == "METRIC" && isMetricCompositeCarrier(objMatch, explicitCarriers)) {
                            return obj(
                                "assetGroup" to true,
                                "isCompositeGroup" to true,
                                "balanceProjection" to true,
                                "metricId" to raw,
                                "title" to objMatch.s("title"),
                                "asOf" to asOf,
                                "epoch" to epoch,
                                "status" to ReadStatus.AMBIGUOUS.wire,
                                "value" to null,
                                "unit" to "元",
                                "conflicts" to JSONArray(explicitConflicts.ifEmpty { listOf("载体指标「${objMatch.s("title")}」尚未绑定到唯一无冲突资产组") }),
                                "reason" to (explicitConflicts.firstOrNull() ?: "载体指标「${objMatch.s("title")}」尚未关联明确成员资产组，需人工确认口径")
                            )
                        }
                        null
                    }
                }
            }
        }
    }

    val effectiveSpec: AssetGroupSpec = selected ?: run {
        if (!defaultGroup && !groupRef.isNullOrBlank() && groupRef.trim() !in DataLogicContracts.COMPOSITE_TOTAL_KEYWORDS) {
            return obj(
                "assetGroup" to true,
                "isCompositeGroup" to true,
                "balanceProjection" to true,
                "asOf" to asOf,
                "epoch" to epoch,
                "status" to "empty",
                "value" to null,
                "unit" to "元",
                "reason" to "未找到名为「${groupRef.trim()}」的资产组"
            )
        }
        AssetGroupSpec(
            id = DEFAULT_ASSET_GROUP,
            title = "总资产",
            unit = "元",
            members = valuations.visibleAccounts.map { it.first },
            carrierMetrics = emptyList(),
            conflicts = explicitConflicts,
            spaceTitle = "",
            isImplicit = true
        )
    }

    return evaluateAssetMembers(effectiveSpec, valuations)
}

/** All account compositions use these values. A renderer never re-queries a member. */
internal fun AtlasStore.evaluateAssetMembers(effectiveSpec: AssetGroupSpec, asOf: String): JSONObject = readDataset {
    evaluateAssetMembers(effectiveSpec, AccountValuations(this, asOf))
}

private fun AtlasStore.evaluateAssetMembers(effectiveSpec: AssetGroupSpec, valuations: AccountValuations): JSONObject {
    val asOf = valuations.asOf
    val epoch = currentEpoch()
    val issues = mutableListOf<JSONObject>()
    effectiveSpec.conflicts.forEach { msg ->
        issues += obj("code" to "group_conflict", "message" to msg)
    }

    if (effectiveSpec.members.isEmpty()) {
        return obj(
            "assetGroup" to true,
            "isCompositeGroup" to true,
            "balanceProjection" to true,
            "groupId" to effectiveSpec.id,
            "title" to effectiveSpec.title,
            "isImplicit" to effectiveSpec.isImplicit,
            "asOf" to asOf,
            "epoch" to epoch,
            "status" to if (effectiveSpec.conflicts.isNotEmpty()) ReadStatus.AMBIGUOUS.wire else "empty",
            "value" to null,
            "unit" to effectiveSpec.unit,
            "memberCount" to 0,
            "completeMemberCount" to 0,
            "items" to JSONArray(),
            "conflicts" to JSONArray(effectiveSpec.conflicts),
            "issues" to JSONArray(issues),
            "reason" to (effectiveSpec.conflicts.firstOrNull() ?: "当前没有纳入统计的账户成员")
        )
    }

    var confirmedTotal = BigDecimal.ZERO
    var completeCount = 0
    val itemRows = mutableListOf<JSONObject>()
    val seenAccounts = linkedMapOf<String, String>()
    effectiveSpec.members.forEach { member ->
        val metricId = member.s("id")
        val proj = valuations.project(member)
        val accountKey = proj.s("accountKey").ifBlank { metricId }
        val displayTitle = proj.s("displayName").ifBlank { proj.s("account").ifBlank { member.s("title") } }
        val duplicate = seenAccounts.putIfAbsent(accountKey, displayTitle)
        fun converted(key: String) = proj.s(key).toBigDecimalOrNull()?.let {
            runCatching { Units.convert(it, proj.s("unit", "元"), effectiveSpec.unit) }.getOrNull()
        }
        val amount = if (duplicate == null && proj.s("status") == ReadStatus.OK.wire) converted("value") else null
        val st = when {
            duplicate != null -> "duplicate_account"
            proj.s("status") == ReadStatus.OK.wire && amount == null -> "unit_mismatch"
            else -> proj.s("status")
        }
        val reason = if (duplicate != null) "与「$duplicate」属于同一账户" else proj.s("reason").takeIf(String::isNotBlank)
        if (amount != null) {
            confirmedTotal += amount
            completeCount++
        } else {
            val msg = reason ?: "成员「$displayTitle」余额尚不确定（$st）"
            issues += obj("code" to st.ifBlank { "incomplete" }, "objectId" to member.s("id"), "message" to msg)
        }
        itemRows += obj(
            "metricId" to metricId,
            "accountKey" to accountKey,
            "title" to member.s("title"),
            "name" to displayTitle,
            "account" to proj.s("account"),
            "displayName" to displayTitle,
            "spaceTitle" to proj.s("spaceTitle"),
            "status" to st,
            "value" to amount?.stripTrailingZeros()?.toPlainString(),
            "unit" to effectiveSpec.unit,
            "reason" to reason, "asOf" to asOf,
            "anchorDate" to proj.opt("anchorDate"),
            "anchorValue" to converted("anchorValue")?.stripTrailingZeros()?.toPlainString(),
            "ledgerTotal" to converted("ledgerTotal")?.stripTrailingZeros()?.toPlainString(),
            "source" to proj.s("source"), "negative" to (amount?.signum() == -1),
            "uncertainSameDayCount" to proj.optInt("uncertainSameDayCount"),
            "missingCount" to proj.optInt("missingCount")
        )
    }

    val hasConflicts = effectiveSpec.conflicts.isNotEmpty()
    val allMembersOk = completeCount == effectiveSpec.members.size
    val overallComplete = !hasConflicts && allMembersOk
    val finalTotal = if (overallComplete) confirmedTotal else null

    val allowsShares = overallComplete && confirmedTotal.signum() > 0 && itemRows.none { it.optBoolean("negative") }
    itemRows.forEach { item ->
        val amount = item.s("value").toBigDecimalOrNull()
        val pct = if (allowsShares && amount != null) {
            amount.multiply(BigDecimal("100"))
                .divide(confirmedTotal, 2, java.math.RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString()
        } else null
        item.put("percentage", pct)
    }

    // 读取载体指标上最新的手工实测对照值（仅用于参照展示，绝不覆盖组合实算总额）
    var independentMeasurement: JSONObject? = null
    for (carrier in effectiveSpec.carrierMetrics) {
        val cid = carrier.s("id")
        val latestFact = query(
            """
            SELECT id, value, fields_json, local_date, occurred_at, created_at
            FROM atlas_facts
            WHERE metric_id=? AND deleted=0 AND value IS NOT NULL AND local_date<=?
            ORDER BY local_date DESC, COALESCE(occurred_at, created_at) DESC, created_at DESC, rowid DESC LIMIT 1
            """.trimIndent(),
            arrayOf(cid, asOf)
        ).firstOrNull() ?: continue
        val cCfg = runCatching { JSONObject(carrier.s("config", "{}")) }.getOrNull() ?: JSONObject()
        val cFields = runCatching { JSONObject(latestFact.s("fields_json", "{}")) }.getOrNull() ?: JSONObject()
        val parsed = parseCnyAmount(latestFact.s("value"), cFields, cCfg, effectiveSpec.unit)
        if (parsed is AmountParseResult.Valid) {
            val measVal = parsed.amount
            val diff = finalTotal?.let { measVal - it }
            val diffText = diff?.let {
                when {
                    it.signum() > 0 -> "手工录入高出 ${it.stripTrailingZeros().toPlainString()} ${effectiveSpec.unit}"
                    it.signum() < 0 -> "手工录入低于 ${it.abs().stripTrailingZeros().toPlainString()} ${effectiveSpec.unit}"
                    else -> "手工录入与实算完全一致"
                }
            }
            independentMeasurement = obj(
                "metricId" to cid,
                "title" to carrier.s("title"),
                "factId" to latestFact.s("id"),
                "value" to measVal.stripTrailingZeros().toPlainString(),
                "unit" to effectiveSpec.unit,
                "date" to latestFact.s("local_date"),
                "difference" to diff?.stripTrailingZeros()?.toPlainString(),
                "diffText" to diffText
            )
            break
        }
    }

    val overallStatus = when {
        hasConflicts -> ReadStatus.AMBIGUOUS.wire
        !allMembersOk -> ReadStatus.INCOMPLETE.wire
        else -> ReadStatus.OK.wire
    }
    val reason = when {
        hasConflicts -> effectiveSpec.conflicts.first()
        !allMembersOk -> "共有 ${effectiveSpec.members.size - completeCount} 个成员余额待确认，暂不合并为完整总额（已确认部分 ${confirmedTotal.stripTrailingZeros().toPlainString()} ${effectiveSpec.unit}）"
        else -> null
    }

    return obj(
        "assetGroup" to true,
        "isCompositeGroup" to true,
        "balanceProjection" to true,
        "groupId" to effectiveSpec.id,
        "title" to effectiveSpec.title,
        "spaceTitle" to effectiveSpec.spaceTitle,
        "isImplicit" to effectiveSpec.isImplicit,
        "asOf" to asOf,
        "epoch" to epoch,
        "source" to if (effectiveSpec.isImplicit) "implicit_group" else "asset_group",
        "status" to overallStatus,
        "value" to finalTotal?.stripTrailingZeros()?.toPlainString(),
        "total" to finalTotal?.stripTrailingZeros()?.toPlainString(),
        "confirmedTotal" to confirmedTotal.stripTrailingZeros().toPlainString(),
        "allowsShares" to allowsShares,
        "unit" to effectiveSpec.unit,
        "memberCount" to effectiveSpec.members.size,
        "completeMemberCount" to completeCount,
        "items" to JSONArray(itemRows),
        "conflicts" to JSONArray(effectiveSpec.conflicts),
        "issues" to JSONArray(issues),
        "independentMeasurement" to independentMeasurement,
        "carrierMetricIds" to JSONArray(effectiveSpec.carrierMetrics.map { it.s("id") }),
        "reason" to reason
    )
}

internal fun AtlasStore.assetGroupSummaries(asOf: String = LocalDate.now().toString()): List<JSONObject> = readDataset {
    assetGroupSummaries(AccountValuations(this, asOf))
}

private fun AtlasStore.assetGroupSummaries(valuations: AccountValuations): List<JSONObject> {
    val groups = assetGroups()
    if (groups.isNotEmpty()) {
        return groups.map { evaluateAssetMembers(it, valuations) }
    }
    if (valuations.visibleAccounts.size >= 2 || compositeConflictReasons().isNotEmpty()) {
        return listOf(evaluateAssetGroupImpl(null, valuations.asOf, valuations).apply {
            if (s("groupId").isBlank()) put("groupId", DEFAULT_ASSET_GROUP)
            if (s("title").isBlank()) put("title", "总资产")
        })
    }
    return emptyList()
}

private class AccountValuations(private val store: AtlasStore, val asOf: String) {
    init { LocalDate.parse(asOf) }

    private val directory = store.accountDirectory()
    private val byAccount = mutableMapOf<String, JSONObject>()
    val visibleAccounts by lazy(LazyThreadSafetyMode.NONE, directory::visibleAccounts)

    fun project(metricId: String, includeChangeDetails: Boolean = false): JSONObject =
        project(directory.metric(metricId), includeChangeDetails)

    fun project(metric: JSONObject, includeChangeDetails: Boolean = false): JSONObject {
        val resolved = directory.resolve(metric.s("id"))
        val account = resolved.snapshotMetric?.takeUnless { resolved.isAmbiguous } ?: metric
        val valuation = if (includeChangeDetails) {
            store.computeAccountPosition(account, directory.definition(account), resolved, asOf, true)
        } else {
            byAccount.getOrPut(account.s("id")) {
                store.computeAccountPosition(account, directory.definition(account), resolved, asOf, false)
            }
        }
        return valuation.copyJson().put("metricId", metric.s("id")).put("title", metric.s("title"))
    }
}

private fun AtlasStore.computeAccountPosition(
    metric: JSONObject, cfg: JSONObject, resolved: ResolvedAccount, asOf: String, includeChangeDetails: Boolean
): JSONObject {
    val metricId = metric.s("id")
    val unit = cfg.s("unit").ifBlank { "元" }
    if (Units.currency(unit) != "CNY") {
        return obj(
            "balanceProjection" to true,
            "hasAnchor" to false,
            "metricId" to metricId,
            "accountKey" to metricId,
            "account" to normalizeAccountBaseName(metric.s("title")),
            "displayName" to normalizeAccountBaseName(metric.s("title")),
            "spaceTitle" to "",
            "title" to metric.s("title"),
            "asOf" to asOf,
            "epoch" to currentEpoch(),
            "source" to "none",
            "status" to "unit_mismatch",
            "value" to null,
            "unit" to unit,
            "reason" to "币种或单位不是人民币（$unit）"
        )
    }
    if (resolved.isAmbiguous) {
        return obj(
            "balanceProjection" to true,
            "hasAnchor" to false,
            "metricId" to metricId,
            "accountKey" to metricId,
            "account" to resolved.name,
            "displayName" to resolved.displayName,
            "spaceTitle" to resolved.spaceTitle,
            "hasDuplicateName" to resolved.hasDuplicateName,
            "title" to metric.s("title"),
            "snapshotMetricId" to resolved.snapshotMetric?.s("id"),
            "asOf" to asOf,
            "epoch" to currentEpoch(),
            "source" to "duplicate",
            "status" to "duplicate_account",
            "duplicate" to true,
            "duplicateIds" to JSONArray(resolved.duplicateSnapshotIds),
            "value" to null,
            "unit" to unit,
            "reason" to "存在多个同名账户「${resolved.name}」，请重命名区分或单独指定"
        )
    }
    val allowLegacyName = !resolved.explicitLedgerLinked && !resolved.hasDuplicateName
    val projection = computeAccountBalance(
        snapshotMetricId = resolved.snapshotMetric?.s("id"),
        changeMetricIds = resolved.ledgerMetrics.map { it.s("id") },
        asOf = asOf,
        accountName = resolved.name.ifBlank { normalizeAccountBaseName(metric.s("title")) },
        includeChangeDetails = includeChangeDetails,
        allowLegacyNameMatch = allowLegacyName
    )
    return projection
        .put("spaceTitle", resolved.spaceTitle)
        .put("displayName", resolved.displayName.ifBlank { resolved.name })
        .put("hasDuplicateName", resolved.hasDuplicateName)
}

internal fun AtlasStore.projectAccountMetric(
    metricId: String, asOf: String = LocalDate.now().toString(), includeChangeDetails: Boolean = false
): JSONObject = readDataset {
    LocalDate.parse(asOf)
    val obj = one("atlas_objects", metricId)
    val explicitCarriers = explicitCompositeCarrierIds()
    val groups = assetGroups()
    val matchesGroup = obj?.s("type") == DataLogicContracts.TYPE_ASSET_GROUP ||
        groups.any { g -> g.id == metricId || g.carrierMetrics.any { it.s("id") == metricId } } ||
        (obj != null && isMetricCompositeCarrier(obj, explicitCarriers))
    if (matchesGroup) {
        return@readDataset evaluateAssetGroupImpl(metricId, asOf).put("metricId", metricId)
    }
    AccountValuations(this, asOf).project(metricId, includeChangeDetails)
}

internal fun AtlasStore.financialOverview(
    asOf: String = LocalDate.now().toString()
): Pair<List<JSONObject>, List<JSONObject>> = readDataset {
    val valuations = AccountValuations(this, asOf)
    accountSummaries(valuations) to assetGroupSummaries(valuations)
}

internal fun AtlasStore.accountSummaries(asOf: String = LocalDate.now().toString()): List<JSONObject> = readDataset {
    accountSummaries(AccountValuations(this, asOf))
}

private fun accountSummaries(valuations: AccountValuations): List<JSONObject> =
    valuations.visibleAccounts.map { (metric, account) ->
        val projection = valuations.project(metric)
        obj(
            "accountKey" to metric.s("id"),
            "name" to account.name,
            "displayName" to account.displayName.ifBlank { account.name },
            "spaceTitle" to account.spaceTitle,
            "hasDuplicateName" to account.hasDuplicateName,
            "title" to metric.s("title"),
            "snapshotMetricId" to account.snapshotMetric?.s("id"),
            "ledgerMetricIds" to JSONArray(account.ledgerMetrics.map { it.s("id") }),
            "asOf" to valuations.asOf,
            "epoch" to projection.optLong("epoch"),
            "source" to projection.s("source"),
            "status" to projection.s("status"),
            "duplicate" to account.isAmbiguous,
            "computedBalance" to projection.opt("value"),
            "anchorValue" to projection.opt("anchorValue"),
            "anchorDate" to projection.opt("anchorDate"),
            "netDelta" to projection.opt("netDelta"),
            "ledgerTotal" to projection.opt("ledgerTotal"),
            "unit" to projection.s("unit", "元"),
            "reason" to projection.opt("reason"),
            "uncertainSameDayCount" to projection.optInt("uncertainSameDayCount"),
            "missingCount" to projection.optInt("missingCount"),
            "invalidCount" to projection.optInt("invalidCount")
        )
    }

internal fun isBalanceSyncRequest(input: String): Boolean {
    val text = input.trim().trimEnd('。', '！', '!', '？', '?')
    if (Regex("^(?:以后)?(?:[，, ]*不要我说[，, ]*)?(?:请)?自动同步(?:余额)?$").matches(text)) return true
    return Regex("^(?:请|以后|自动|把|每次记账后|[，, ])*(?:[\\p{IsHan}a-zA-Z]{0,20})余额(?:现值|当前值)?(?:[，, ]*)?(?:也|自动|都|统一)?同步(?:一下)?(?:到)?(?:应用内|所有地方|各处|所有页面)?$").matches(text)
}

internal fun liveBalanceReceipt(account: JSONObject): JSONObject = obj(
    "balanceProjection" to true,
    "liveBalance" to true,
    "accountKey" to account.s("accountKey"),
    "account" to account.s("name"),
    "asOf" to account.s("asOf"),
    "value" to account.opt("computedBalance"),
    "unit" to account.s("unit", "元"),
    "balanceRequest" to obj("accountMetricId" to account.s("accountKey")),
    "netDelta" to account.opt("netDelta"),
    "anchorDate" to account.opt("anchorDate"),
    "reason" to account.opt("reason")
)

internal fun AtlasStore.dailySpending(from:String,to:String):JSONObject = synchronized(this) {
    val first=LocalDate.parse(from)
    val last=LocalDate.parse(to)
    val span=ChronoUnit.DAYS.between(first,last)
    require(span in 0..365){"请选择一年以内的日期范围"}
    val totals=mutableMapOf<String,BigDecimal>()
    val incomplete=mutableSetOf<String>()
    metrics().forEach { metric ->
        val config=JSONObject(metric.s("config"))
        val unit=config.s("unit")
        if(config.s("role")!="expense" || Units.currency(unit)!="CNY") return@forEach
        dailySeries(metric.s("id"),from,to,"SUM").forEach { point ->
            val date=point.s("date")
            if(point.optLong("missingCount")>0) incomplete.add(date)
            point.s("value").toBigDecimalOrNull()?.let{amount->
                totals[date]=totals.getOrDefault(date,BigDecimal.ZERO)-Units.convert(amount,unit,"元")
            }
        }
    }
    val points=JSONArray()
    var empty=0
    for(offset in 0..span) {
        val day=first.plusDays(offset).toString()
        val value=totals[day]
        if(value==null && day !in incomplete) empty++
        points.put(obj("date" to day,"value" to value?.takeUnless{day in incomplete}?.stripTrailingZeros()?.toPlainString()))
    }
    obj("points" to points,"chart" to "line","unit" to "元","from" to from,"to" to to,
        "dailySpending" to true,"emptyDays" to empty,"incompleteDays" to incomplete.size)
}

/**
 * 纯函数：将收支日聚合值按角色转为正方向走势金额（expense 底层存负数，取反为正净支出；income 保持原值）。
 */
internal fun signedCashflowTrendDelta(role: String, cnyAmount: BigDecimal): BigDecimal =
    if (role == "expense") cnyAmount.negate() else cnyAmount

/**
 * 为分析总览「收支」提供带完整日期轴的支出/收入趋势序列（自动按日或按月聚合，无 365 天限制，支出取正值直观展示）。
 */
internal fun AtlasStore.cashflowTrendSeries(
    window: AnalysisWindow,
    monthly: Boolean
): Pair<List<JSONObject>, List<JSONObject>> = synchronized(this) {
    val fromStr = window.from.toString()
    val toStr = window.to.toString()
    val expenseByDay = mutableMapOf<LocalDate, BigDecimal>()
    val incomeByDay = mutableMapOf<LocalDate, BigDecimal>()
    metrics().forEach { metric ->
        val config = JSONObject(metric.s("config", "{}"))
        val role = config.s("role")
        if (role !in setOf("expense", "income")) return@forEach
        val unit = config.s("unit")
        if (Units.currency(unit) != "CNY") return@forEach
        dailySeries(metric.s("id"), fromStr, toStr, "SUM").forEach { point ->
            val day = runCatching { LocalDate.parse(point.s("date")) }.getOrNull() ?: return@forEach
            val amount = point.s("value").toBigDecimalOrNull() ?: return@forEach
            val delta = signedCashflowTrendDelta(role, Units.convert(amount, unit, "元"))
            val target = if (role == "expense") expenseByDay else incomeByDay
            target[day] = (target[day] ?: BigDecimal.ZERO).add(delta)
        }
    }
    buildTimedSeriesPoints(expenseByDay, window, monthly) to buildTimedSeriesPoints(incomeByDay, window, monthly)
}

internal fun AtlasStore.cashflow(from: String,to: String,metricIds: Set<String> = emptySet()):List<JSONObject> {
    require(LocalDate.parse(from)<=LocalDate.parse(to)) {"日期范围有误"}
    val finance = query("SELECT id,title,config FROM atlas_objects WHERE type='METRIC' AND archived=0 ORDER BY title,id").filter { metricIds.isEmpty() || it.s("id") in metricIds }
        .map { it to JSONObject(it.s("config")) }
        .filter { (_, config) -> config.s("role") in setOf("income","expense") }
        .groupBy { (_, config) -> Units.currency(config.s("unit")) }
    return finance.mapNotNull { (currency,group) ->
        var income = BigDecimal.ZERO
        var expense = BigDecimal.ZERO
        var incomeCount = 0L
        var expenseCount = 0L
        var incomeMissing = 0L
        var expenseMissing = 0L
        val spending = JSONArray()
        group.forEach { (metric,config) ->
            val stats = aggregate(metric.s("id"),from,to,"SUM")
            val count = stats.optLong("recordCount")
            val missing = stats.optLong("missingCount")
            val raw = stats.s("value").toBigDecimalOrNull()
            val amount = raw?.let { if(currency=="CNY") Units.convert(it,config.s("unit"),"CNY") else it }
            if (config.s("role")=="income") {
                incomeCount += count
                incomeMissing += missing
                if(amount!=null) income += amount
            } else {
                expenseCount += count
                expenseMissing += missing
                if(amount!=null) {
                    expense -= amount
                    if (amount.signum()<0) spending.put(obj("title" to metric.s("title"),"value" to amount.negate().toPlainString()))
                }
            }
        }
        if(incomeCount+expenseCount==0L) return@mapNotNull null
        obj("unit" to if(currency=="CNY") "元" else currency,"from" to from,"to" to to,
            "income" to income.takeIf{incomeCount>incomeMissing}?.stripTrailingZeros()?.toPlainString(),
            "expense" to expense.takeIf{expenseCount>expenseMissing}?.stripTrailingZeros()?.toPlainString(),
            "net" to (income-expense).takeIf{
                incomeCount>0 && expenseCount>0 && incomeMissing+expenseMissing==0L
            }?.stripTrailingZeros()?.toPlainString(),
            "incomeCount" to incomeCount,"expenseCount" to expenseCount,
            "missingExpenseCount" to expenseMissing,
            "missingCount" to incomeMissing+expenseMissing,"spending" to spending)
    }
}

internal fun AtlasStore.spendingShare(from:String,to:String,metricIds:Set<String>):JSONObject {
    require(metricIds.isNotEmpty()){"请选择支出类别"}
    val total=cashflow(from,to).singleOrNull{it.s("unit")=="元"}
    val selected=cashflow(from,to,metricIds).singleOrNull{it.s("unit")=="元"}
    val denominator=total?.s("expense")?.toBigDecimalOrNull()
    val complete=total!=null && total.optLong("missingExpenseCount")==0L
    val amount=if(complete) selected?.s("expense")?.toBigDecimalOrNull() else null
    val percent=if(amount!=null && denominator!=null && denominator.signum()>0)
        amount.multiply(BigDecimal("100")).divide(denominator,MathContext.DECIMAL128).toPlainString()
        else null
    return obj("spendingShare" to true,"from" to from,"to" to to,"percentage" to percent,
        "selected" to amount?.stripTrailingZeros()?.toPlainString(),"total" to denominator?.stripTrailingZeros()?.toPlainString(),
        "reason" to when {
            total==null -> "所选日期没有支出记录"
            !complete -> "有支出金额待补充"
            selected==null -> "该类别在所选日期没有支出记录"
            amount==null -> "该类别的支出金额待补充"
            denominator==null || denominator.signum()<=0 -> "全部支出净额不大于零"
            else -> null
        })
}

internal fun AtlasStore.duplicateExpenseGroups(date:String):List<List<JSONObject>> {
    LocalDate.parse(date)
    val configs=metrics().map{it.s("id") to JSONObject(it.s("config"))}
        .filter{(_,config)->config.s("role")=="expense" && Units.currency(config.s("unit"))=="CNY"}
    val matching=mutableMapOf<BigDecimal,MutableList<JSONObject>>()
    for((id,config) in configs) {
        query("SELECT id,metric_id,value,fields_json FROM atlas_facts WHERE metric_id=? AND deleted=0 AND local_date=? AND value IS NOT NULL",
            arrayOf(id,date)).forEach { row ->
            val fields=JSONObject(row.s("fields_json"))
            if(fields.s("flow") !in setOf("transfer","refund")) {
                val value=resolvedRecordValue(decimal(row.s("value")),fields,config)
                if(value!=null) {
                    val amount=Units.convert(value,config.s("unit"),"元").abs().stripTrailingZeros()
                    matching.getOrPut(amount){mutableListOf()}.add(row.put("amount",amount.toPlainString()))
                }
            }
        }
    }
    return matching.values.filter{it.size>=2}
}

internal fun AtlasStore.recentTransferAudit():JSONObject {
    val latest=query("SELECT result FROM atlas_operations WHERE undone=0 AND patches!='[]' ORDER BY created_at DESC LIMIT 1")
        .firstOrNull()?.let{JSONObject(it.s("result")).optJSONObject("steps")}
    val receipt=latest?.let{steps->steps.keys().asSequence().mapNotNull(steps::optJSONObject).singleOrNull{it.has("transferAmount")}}
        ?: return obj("transferAudit" to true,"message" to "最近保存的操作没有单笔转账，请先在时间轴定位")
    val rows=query("SELECT metric_id,value,fields_json FROM atlas_facts WHERE event_id=? AND deleted=0",arrayOf(receipt.s("eventId")))
    if(rows.size!=2 || rows.any{JSONObject(it.s("fields_json")).s("flow")!="transfer"})
        return obj("transferAudit" to true,"message" to "转账的两条关联流水需要核对")
    val amounts=rows.map { row ->
        val config=config(row.s("metric_id"))
        val fields=JSONObject(row.s("fields_json"))
        val value=resolvedRecordValue(row.s("value").toBigDecimalOrNull(),fields,config)
        value?.let{Units.convert(it,config.s("unit"),receipt.s("unit"))}
    }
    val valid=amounts.all{it!=null} && MathEngine.sum(amounts.filterNotNull()).signum()==0
    return obj("transferAudit" to true,"message" to if(valid) "两条流水净额为 0，均排除在收入和支出统计之外"
        else "两条流水净额需要核对","date" to receipt.s("date"))
}

internal data class AccountHealthSummary(
    val unlinkedCount: Int,
    val unlinkedAmount: BigDecimal,
    val uncertainSameDayCount: Int,
    val from: LocalDate,
    val to: LocalDate
) {
    val hasIssues: Boolean get() = unlinkedCount > 0 || uncertainSameDayCount > 0
}

/**
 * 统计指定时间窗口内的账户对账健康度：
 * - 仅当用户已存在至少一个活跃人民币余额账户时，统计未关联资金账户的收支笔数与金额；
 * - 同时统计各账户同日实测与流水先后顺序待核对笔数，方便在分析页一瞥发现并一键下钻补绑。
 */
internal fun AtlasStore.accountHealthSummary(
    from: LocalDate,
    to: LocalDate,
    accountSummaries: List<JSONObject> = emptyList()
): AccountHealthSummary = readDataset {
    val hasBalanceAccount = if (accountSummaries.isNotEmpty()) true else {
        query("SELECT config FROM atlas_objects WHERE type='METRIC' AND archived=0").any { m ->
            val cfg = runCatching { JSONObject(m.s("config", "{}")) }.getOrNull()
            cfg?.s("role") == "balance" && Units.currency(cfg.s("unit")) == "CNY"
        }
    }
    val uncertainCount = accountSummaries.sumOf { it.optInt("uncertainSameDayCount", 0) }
    if (!hasBalanceAccount) {
        return@readDataset AccountHealthSummary(0, BigDecimal.ZERO, uncertainCount, from, to)
    }
    val rows = query(
        """
        SELECT f.id, f.value, f.fields_json, o.config metric_config
        FROM atlas_facts f
        JOIN atlas_objects o ON o.id = f.metric_id
        WHERE f.deleted = 0 AND o.archived = 0
          AND f.local_date BETWEEN ? AND ?
          AND (instr(o.config, '"role":"expense"') > 0 OR instr(o.config, '"role":"income"') > 0)
          AND NOT EXISTS(SELECT 1 FROM atlas_fields tf WHERE tf.id = f.id || ':flow' AND tf.value = 'transfer')
          AND NOT EXISTS(
              SELECT 1 FROM atlas_fields lf
              JOIN atlas_facts leg ON leg.id = lf.value
              WHERE lf.id = f.id || ':_linkedAccountRecordId' AND leg.deleted = 0
          )
        """.trimIndent(),
        arrayOf(from.toString(), to.toString())
    )
    var count = 0
    var amount = BigDecimal.ZERO
    for (row in rows) {
        val cfg = runCatching { JSONObject(row.s("metric_config", "{}")) }.getOrNull() ?: continue
        if (cfg.s("role") !in setOf("income", "expense") || Units.currency(cfg.s("unit")) != "CNY") continue
        val fields = runCatching { JSONObject(row.s("fields_json", "{}")) }.getOrDefault(JSONObject())
        if (fields.s("flow") == "transfer") continue
        val hasAccount = fields.s("account").isNotBlank() ||
            fields.s("accountName").isNotBlank() ||
            fields.s("_accountMetricId").isNotBlank() ||
            fields.s("accountId").isNotBlank()
        if (hasAccount) continue
        count++
        val resolved = safeResolveRecordValue(row.s("value").toBigDecimalOrNull(), fields, cfg).value
        if (resolved != null) {
            val cny = runCatching { Units.convert(resolved, cfg.s("unit"), "元") }.getOrDefault(resolved)
            amount = amount.add(cny.abs())
        }
    }
    AccountHealthSummary(count, amount, uncertainCount, from, to)
}
