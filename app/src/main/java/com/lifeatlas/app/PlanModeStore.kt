package com.lifeatlas.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

internal fun planTablesSchema(db: SQLiteDatabase) {
    db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS atlas_plans(
            id TEXT PRIMARY KEY,
            title TEXT NOT NULL,
            note TEXT NOT NULL DEFAULT '',
            kind TEXT NOT NULL DEFAULT 'once',
            target_date TEXT NOT NULL,
            weekly_target INTEGER NOT NULL DEFAULT 3,
            reward_points INTEGER NOT NULL DEFAULT 20,
            penalty_points INTEGER NOT NULL DEFAULT 15,
            enabled INTEGER NOT NULL DEFAULT 1,
            archived INTEGER NOT NULL DEFAULT 0,
            linked_metric_id TEXT NOT NULL DEFAULT '',
            auto_match_op TEXT NOT NULL DEFAULT '',
            auto_match_threshold TEXT NOT NULL DEFAULT '',
            reminder_id TEXT NOT NULL DEFAULT '',
            frozen_from TEXT NOT NULL DEFAULT '',
            frozen_until TEXT NOT NULL DEFAULT '',
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL
        )
        """.trimIndent()
    )
    db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS atlas_plan_logs(
            id TEXT PRIMARY KEY,
            plan_id TEXT NOT NULL,
            period_key TEXT NOT NULL,
            status TEXT NOT NULL DEFAULT 'IN_PROGRESS',
            progress INTEGER NOT NULL DEFAULT 0,
            settled INTEGER NOT NULL DEFAULT 0,
            auto_triggered INTEGER NOT NULL DEFAULT 0,
            note TEXT NOT NULL DEFAULT '',
            updated_at TEXT NOT NULL,
            UNIQUE(plan_id, period_key)
        )
        """.trimIndent()
    )
    db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS atlas_starlight_ledger(
            id TEXT PRIMARY KEY,
            plan_id TEXT NOT NULL DEFAULT '',
            title TEXT NOT NULL,
            delta INTEGER NOT NULL,
            balance_after INTEGER NOT NULL,
            reason TEXT NOT NULL,
            period_key TEXT NOT NULL DEFAULT '',
            created_at TEXT NOT NULL
        )
        """.trimIndent()
    )
    db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS atlas_starlight_rewards(
            id TEXT PRIMARY KEY,
            title TEXT NOT NULL,
            cost_points INTEGER NOT NULL,
            note TEXT NOT NULL DEFAULT '',
            redeemed_count INTEGER NOT NULL DEFAULT 0,
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL
        )
        """.trimIndent()
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS plan_logs_plan_period ON atlas_plan_logs(plan_id, period_key)")
    db.execSQL("CREATE INDEX IF NOT EXISTS plan_logs_status_period ON atlas_plan_logs(status, period_key)")
    db.execSQL("CREATE INDEX IF NOT EXISTS starlight_ledger_created ON atlas_starlight_ledger(created_at DESC, id)")
    db.execSQL("CREATE INDEX IF NOT EXISTS plans_metric_enabled ON atlas_plans(linked_metric_id, enabled, archived)")
}

internal fun migrateLegacyPlanWorkspaceIfNeeded(db: SQLiteDatabase) {
    val legacyRaw = db.rawQuery(
        "SELECT value FROM atlas_preferences WHERE key = ? LIMIT 1",
        arrayOf(PREF_PLAN_WORKSPACE)
    ).use { c -> if (c.moveToFirst()) c.getString(0) else null }

    if (legacyRaw.isNullOrBlank()) return

    val existingPlanCount = db.rawQuery("SELECT COUNT(*) FROM atlas_plans", null).use { c ->
        if (c.moveToFirst()) c.getInt(0) else 0
    }
    val existingLedgerCount = db.rawQuery("SELECT COUNT(*) FROM atlas_starlight_ledger", null).use { c ->
        if (c.moveToFirst()) c.getInt(0) else 0
    }
    val existingRewardCount = db.rawQuery("SELECT COUNT(*) FROM atlas_starlight_rewards", null).use { c ->
        if (c.moveToFirst()) c.getInt(0) else 0
    }
    if (existingPlanCount > 0 || existingLedgerCount > 0 || existingRewardCount > 0) {
        // 新表已有数据，标记清理旧键避免覆盖
        db.delete("atlas_preferences", "key = ?", arrayOf(PREF_PLAN_WORKSPACE))
        return
    }

    val legacy = PlanWorkspaceData.fromJson(legacyRaw)
    val t = now()
    legacy.plans.forEach { p ->
        upsertPlanRow(db, p, t)
        writePlanLogsFromModel(db, p, t)
    }
    legacy.rewards.forEach { r ->
        val rv = ContentValues().apply {
            put("id", r.id)
            put("title", r.title)
            put("cost_points", r.costPoints)
            put("note", r.note)
            put("redeemed_count", r.redeemedCount)
            put("created_at", r.createdAt.ifBlank { t })
            put("updated_at", t)
        }
        db.insertWithOnConflict("atlas_starlight_rewards", null, rv, SQLiteDatabase.CONFLICT_REPLACE)
    }
    // 旧流水在 JSON 中按倒序存放，写入表保留原时间戳
    var ledgerSum = 0
    legacy.ledger.asReversed().forEach { e ->
        ledgerSum += e.delta
        insertLedgerRow(db, e)
    }
    val carryDiff = legacy.points - ledgerSum
    if (carryDiff != 0) {
        insertLedgerRow(
            db,
            StarlightEntry(
                id = "migrate-carry-${uid()}",
                planId = "",
                title = "历史星辉结转（v0.4.5 迁移）",
                delta = carryDiff,
                balanceAfter = legacy.points,
                reason = StarlightReason.ADJUST,
                periodKey = "",
                createdAt = "2000-01-01T00:00:00Z"
            )
        )
    }
    savePlanMetaJson(
        db,
        obj(
            "lastSettledDate" to legacy.lastSettledDate,
            "vacationFromDate" to legacy.vacationFromDate,
            "vacationUntilDate" to legacy.vacationUntilDate,
            "catchUpSummary" to legacy.catchUpSummary?.toJson()
        ),
        t
    )
    val mark = ContentValues().apply {
        put("id", PREF_PLAN_MIGRATED_V2)
        put("key", PREF_PLAN_MIGRATED_V2)
        put("value", "1")
        put("label", "计划分表迁移标记")
        put("updated_at", t)
    }
    db.insertWithOnConflict("atlas_preferences", null, mark, SQLiteDatabase.CONFLICT_REPLACE)
    db.delete("atlas_preferences", "key = ?", arrayOf(PREF_PLAN_WORKSPACE))
}

private fun upsertPlanRow(db: SQLiteDatabase, p: AtlasPlan, timestamp: String = now()) {
    val cv = ContentValues().apply {
        put("id", p.id)
        put("title", p.title)
        put("note", p.note)
        put("kind", p.kind.id)
        put("target_date", p.targetDate)
        put("weekly_target", p.weeklyTarget.coerceIn(1, 7))
        put("reward_points", p.rewardPoints.coerceIn(1, 5000))
        put("penalty_points", p.penaltyPoints.coerceIn(0, 5000))
        put("enabled", if (p.enabled) 1 else 0)
        put("archived", if (p.archived) 1 else 0)
        put("linked_metric_id", p.linkedMetricId)
        put("auto_match_op", p.autoMatchOp.id)
        put("auto_match_threshold", p.autoMatchThreshold)
        put("reminder_id", p.reminderId)
        put("frozen_from", p.frozenFromDate)
        put("frozen_until", p.frozenUntilDate)
        put("created_at", p.createdAt.ifBlank { timestamp })
        put("updated_at", timestamp)
    }
    db.insertWithOnConflict("atlas_plans", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
}

private fun upsertPlanLogRow(
    db: SQLiteDatabase,
    planId: String,
    periodKey: String,
    status: PlanPeriodStatus,
    progress: Int,
    settled: Boolean,
    autoTriggered: Boolean = false,
    note: String = "",
    timestamp: String = now()
) {
    val cv = ContentValues().apply {
        put("id", "$planId:$periodKey")
        put("plan_id", planId)
        put("period_key", periodKey)
        put("status", status.id)
        put("progress", progress.coerceAtLeast(0))
        put("settled", if (settled) 1 else 0)
        put("auto_triggered", if (autoTriggered) 1 else 0)
        put("note", note)
        put("updated_at", timestamp)
    }
    db.insertWithOnConflict("atlas_plan_logs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
}

private fun writePlanLogsFromModel(db: SQLiteDatabase, p: AtlasPlan, timestamp: String = now()) {
    val allKeys = (p.completedPeriods + p.failedPeriods + p.excusedPeriods +
        p.graceWaivedPeriods + p.cappedWaivedPeriods + p.settledPeriods + p.weeklyProgress.keys).distinct()
    allKeys.forEach { pk ->
        val status = when {
            pk in p.completedPeriods -> PlanPeriodStatus.COMPLETED
            pk in p.failedPeriods -> PlanPeriodStatus.FAILED
            pk in p.excusedPeriods -> PlanPeriodStatus.EXCUSED
            pk in p.graceWaivedPeriods -> PlanPeriodStatus.GRACE_WAIVED
            pk in p.cappedWaivedPeriods -> PlanPeriodStatus.CAPPED_WAIVED
            else -> PlanPeriodStatus.IN_PROGRESS
        }
        val prog = p.weeklyProgress[pk] ?: if (status == PlanPeriodStatus.COMPLETED && p.kind == PlanKind.WEEKLY) p.weeklyTarget else 0
        upsertPlanLogRow(
            db = db,
            planId = p.id,
            periodKey = pk,
            status = status,
            progress = prog,
            settled = pk in p.settledPeriods || status != PlanPeriodStatus.IN_PROGRESS,
            timestamp = timestamp
        )
    }
}

private fun insertLedgerRow(db: SQLiteDatabase, e: StarlightEntry) {
    val cv = ContentValues().apply {
        put("id", e.id)
        put("plan_id", e.planId)
        put("title", e.title)
        put("delta", e.delta)
        put("balance_after", e.balanceAfter)
        put("reason", e.reason.id)
        put("period_key", e.periodKey)
        put("created_at", e.createdAt.ifBlank { now() })
    }
    db.insertWithOnConflict("atlas_starlight_ledger", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
}

private fun readPlanMetaJson(db: SQLiteDatabase): JSONObject {
    val raw = db.rawQuery(
        "SELECT value FROM atlas_preferences WHERE key = ? LIMIT 1",
        arrayOf(PREF_PLAN_META_V2)
    ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
    return runCatching { JSONObject(raw.orEmpty()) }.getOrDefault(JSONObject())
}

private fun savePlanMetaJson(db: SQLiteDatabase, meta: JSONObject, timestamp: String = now()) {
    val cv = ContentValues().apply {
        put("id", PREF_PLAN_META_V2)
        put("key", PREF_PLAN_META_V2)
        put("value", meta.toString())
        put("label", "计划模式全局状态")
        put("updated_at", timestamp)
    }
    db.insertWithOnConflict("atlas_preferences", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
}

private fun currentStarlightBalance(db: SQLiteDatabase): Int =
    db.rawQuery("SELECT COALESCE(SUM(delta), 0) FROM atlas_starlight_ledger", null).use { c ->
        if (c.moveToFirst()) c.getInt(0) else 0
    }

private fun loadPlanRow(db: SQLiteDatabase, planId: String): AtlasPlan? {
    val base = db.rawQuery(
        """
        SELECT id, title, note, kind, target_date, weekly_target, reward_points, penalty_points,
               enabled, archived, linked_metric_id, auto_match_op, auto_match_threshold,
               reminder_id, frozen_from, frozen_until, created_at
        FROM atlas_plans WHERE id = ? LIMIT 1
        """.trimIndent(),
        arrayOf(planId)
    ).use { c ->
        if (!c.moveToFirst()) null else AtlasPlan(
            id = c.getString(0),
            title = c.getString(1),
            note = c.getString(2),
            kind = PlanKind.fromId(c.getString(3)),
            targetDate = c.getString(4),
            weeklyTarget = c.getInt(5).coerceIn(1, 7),
            rewardPoints = c.getInt(6).coerceIn(1, 5000),
            penaltyPoints = c.getInt(7).coerceIn(0, 5000),
            enabled = c.getInt(8) != 0,
            archived = c.getInt(9) != 0,
            linkedMetricId = c.getString(10),
            autoMatchOp = PlanAutoMatchOp.fromId(c.getString(11)),
            autoMatchThreshold = c.getString(12),
            reminderId = c.getString(13),
            frozenFromDate = c.getString(14),
            frozenUntilDate = c.getString(15),
            createdAt = c.getString(16)
        )
    } ?: return null

    val completed = mutableListOf<String>()
    val failed = mutableListOf<String>()
    val excused = mutableListOf<String>()
    val grace = mutableListOf<String>()
    val capped = mutableListOf<String>()
    val settled = mutableListOf<String>()
    val wp = linkedMapOf<String, Int>()

    db.rawQuery(
        "SELECT period_key, status, progress, settled FROM atlas_plan_logs WHERE plan_id = ? ORDER BY period_key ASC",
        arrayOf(planId)
    ).use { c ->
        while (c.moveToNext()) {
            val pk = c.getString(0)
            val st = PlanPeriodStatus.fromId(c.getString(1))
            val prog = c.getInt(2)
            val isSettled = c.getInt(3) != 0
            when (st) {
                PlanPeriodStatus.COMPLETED -> completed.add(pk)
                PlanPeriodStatus.FAILED -> failed.add(pk)
                PlanPeriodStatus.EXCUSED -> excused.add(pk)
                PlanPeriodStatus.GRACE_WAIVED -> grace.add(pk)
                PlanPeriodStatus.CAPPED_WAIVED -> capped.add(pk)
                PlanPeriodStatus.IN_PROGRESS -> Unit
            }
            if (prog > 0) wp[pk] = prog
            if (isSettled) settled.add(pk)
        }
    }
    return base.copy(
        completedPeriods = completed,
        failedPeriods = failed,
        excusedPeriods = excused,
        graceWaivedPeriods = grace,
        cappedWaivedPeriods = capped,
        weeklyProgress = wp,
        settledPeriods = settled
    )
}

private fun actualPenaltyInDb(db: SQLiteDatabase, planId: String, periodKey: String, fallback: Int): Int =
    db.rawQuery(
        """
        SELECT delta FROM atlas_starlight_ledger
        WHERE plan_id = ? AND period_key = ? AND reason IN ('expired', 'fail') AND delta < 0
        ORDER BY created_at DESC, rowid DESC LIMIT 1
        """.trimIndent(),
        arrayOf(planId, periodKey)
    ).use { c -> if (c.moveToFirst()) (-c.getInt(0)).coerceAtLeast(0) else fallback.coerceAtLeast(0) }

internal fun AtlasStore.planWorkspace(ledgerLimit: Int = 200): PlanWorkspaceData = readDataset {
    val db = readableDatabase
    val balance = currentStarlightBalance(db)
    val ledgerTotal = db.rawQuery("SELECT COUNT(*) FROM atlas_starlight_ledger", null).use { c ->
        if (c.moveToFirst()) c.getInt(0) else 0
    }
    val logsByPlan = mutableMapOf<String, MutableList<Array<Any>>>()
    db.rawQuery(
        "SELECT plan_id, period_key, status, progress, settled FROM atlas_plan_logs ORDER BY period_key ASC",
        null
    ).use { c ->
        while (c.moveToNext()) {
            val pid = c.getString(0)
            logsByPlan.getOrPut(pid) { mutableListOf() }.add(
                arrayOf(c.getString(1), c.getString(2), c.getInt(3), c.getInt(4))
            )
        }
    }

    val plans = db.rawQuery(
        """
        SELECT id, title, note, kind, target_date, weekly_target, reward_points, penalty_points,
               enabled, archived, linked_metric_id, auto_match_op, auto_match_threshold,
               reminder_id, frozen_from, frozen_until, created_at
        FROM atlas_plans ORDER BY created_at DESC, id DESC
        """.trimIndent(),
        null
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                val pid = c.getString(0)
                val completed = mutableListOf<String>()
                val failed = mutableListOf<String>()
                val excused = mutableListOf<String>()
                val grace = mutableListOf<String>()
                val capped = mutableListOf<String>()
                val settled = mutableListOf<String>()
                val wp = linkedMapOf<String, Int>()
                logsByPlan[pid]?.forEach { row ->
                    val pk = row[0] as String
                    val st = PlanPeriodStatus.fromId(row[1] as String)
                    val prog = row[2] as Int
                    val isSettled = (row[3] as Int) != 0
                    when (st) {
                        PlanPeriodStatus.COMPLETED -> completed.add(pk)
                        PlanPeriodStatus.FAILED -> failed.add(pk)
                        PlanPeriodStatus.EXCUSED -> excused.add(pk)
                        PlanPeriodStatus.GRACE_WAIVED -> grace.add(pk)
                        PlanPeriodStatus.CAPPED_WAIVED -> capped.add(pk)
                        PlanPeriodStatus.IN_PROGRESS -> Unit
                    }
                    if (prog > 0) wp[pk] = prog
                    if (isSettled) settled.add(pk)
                }
                add(
                    AtlasPlan(
                        id = pid,
                        title = c.getString(1),
                        note = c.getString(2),
                        kind = PlanKind.fromId(c.getString(3)),
                        targetDate = c.getString(4),
                        weeklyTarget = c.getInt(5).coerceIn(1, 7),
                        rewardPoints = c.getInt(6).coerceIn(1, 5000),
                        penaltyPoints = c.getInt(7).coerceIn(0, 5000),
                        enabled = c.getInt(8) != 0,
                        archived = c.getInt(9) != 0,
                        linkedMetricId = c.getString(10),
                        autoMatchOp = PlanAutoMatchOp.fromId(c.getString(11)),
                        autoMatchThreshold = c.getString(12),
                        reminderId = c.getString(13),
                        frozenFromDate = c.getString(14),
                        frozenUntilDate = c.getString(15),
                        createdAt = c.getString(16),
                        completedPeriods = completed,
                        failedPeriods = failed,
                        excusedPeriods = excused,
                        graceWaivedPeriods = grace,
                        cappedWaivedPeriods = capped,
                        weeklyProgress = wp,
                        settledPeriods = settled
                    )
                )
            }
        }
    }

    val ledger = db.rawQuery(
        """
        SELECT id, plan_id, title, delta, balance_after, reason, period_key, created_at
        FROM atlas_starlight_ledger
        ORDER BY created_at DESC, rowid DESC
        LIMIT ?
        """.trimIndent(),
        arrayOf(ledgerLimit.coerceIn(1, 2000).toString())
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(
                    StarlightEntry(
                        id = c.getString(0),
                        planId = c.getString(1),
                        title = c.getString(2),
                        delta = c.getInt(3),
                        balanceAfter = c.getInt(4),
                        reason = StarlightReason.fromId(c.getString(5)),
                        periodKey = c.getString(6),
                        createdAt = c.getString(7)
                    )
                )
            }
        }
    }

    val rewards = db.rawQuery(
        """
        SELECT id, title, cost_points, note, redeemed_count, created_at
        FROM atlas_starlight_rewards
        ORDER BY created_at DESC, id DESC
        """.trimIndent(),
        null
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(
                    StarlightReward(
                        id = c.getString(0),
                        title = c.getString(1),
                        costPoints = c.getInt(2),
                        note = c.getString(3),
                        redeemedCount = c.getInt(4),
                        createdAt = c.getString(5)
                    )
                )
            }
        }
    }

    val graceMonths = db.rawQuery(
        "SELECT DISTINCT substr(period_key, 1, 7) FROM atlas_plan_logs WHERE status = 'GRACE_WAIVED' AND length(period_key) >= 7",
        null
    ).use { c ->
        buildSet {
            while (c.moveToNext()) c.getString(0)?.takeIf { it.length == 7 }?.let(::add)
        }
    }

    val meta = readPlanMetaJson(db)
    PlanWorkspaceData(
        points = balance,
        plans = plans,
        ledger = ledger,
        ledgerTotalCount = ledgerTotal,
        rewards = rewards,
        lastSettledDate = meta.s("lastSettledDate").trim(),
        vacationFromDate = meta.s("vacationFromDate").trim(),
        vacationUntilDate = meta.s("vacationUntilDate").trim(),
        graceUsedMonths = graceMonths,
        catchUpSummary = PlanCatchUpSummary.fromJson(meta.optJSONObject("catchUpSummary"))
    )
}

/** 原子写入/更新单条计划配置（绝不覆盖其他计划或现有周期打卡记录）。 */
internal fun AtlasStore.upsertPlanDirect(plan: AtlasPlan) = runPlanTx { db ->
    upsertPlanRow(db, plan)
}

/** 原子删除单条计划及其周期日志（保留历史星辉流水），返回原绑定提醒 ID 供调用方清理闹铃。 */
internal fun AtlasStore.deletePlanDirect(planId: String): Pair<String, String> = runPlanTx { db ->
    val existing = db.rawQuery(
        "SELECT title, reminder_id FROM atlas_plans WHERE id = ? LIMIT 1",
        arrayOf(planId)
    ).use { c -> if (c.moveToFirst()) c.getString(0) to c.getString(1) else "" to "" }
    db.delete("atlas_plan_logs", "plan_id = ?", arrayOf(planId))
    db.delete("atlas_plans", "id = ?", arrayOf(planId))
    existing
}

/** 设置或取消单个计划的请假/冻结区间。 */
internal fun AtlasStore.setPlanFrozenUntilDirect(planId: String, fromDate: String, untilDate: String) = runPlanTx { db ->
    val cv = ContentValues().apply {
        put("frozen_from", fromDate)
        put("frozen_until", untilDate)
        put("updated_at", now())
    }
    db.update("atlas_plans", cv, "id = ?", arrayOf(planId))
}

/** 设置或关闭全局休假/请假模式。 */
internal fun AtlasStore.setGlobalVacationUntilDirect(fromDate: String, untilDate: String) = runPlanTx { db ->
    val meta = readPlanMetaJson(db)
    meta.put("vacationFromDate", fromDate)
    meta.put("vacationUntilDate", untilDate)
    savePlanMetaJson(db, meta)
}

/** 收起顶部的「这几天小结」卡片。 */
internal fun AtlasStore.dismissCatchUpSummaryDirect() = runPlanTx { db ->
    val meta = readPlanMetaJson(db)
    val summary = meta.optJSONObject("catchUpSummary") ?: return@runPlanTx
    summary.put("dismissed", true)
    meta.put("catchUpSummary", summary)
    savePlanMetaJson(db, meta)
}

/** 原子打卡 / 推进周目标 / 取消今日打卡（可选记录 AI 语义核验依据）。 */
internal fun AtlasStore.toggleOrAdvancePlanDirect(
    planId: String,
    today: LocalDate = LocalDate.now(),
    evidenceNote: String = ""
): PlanActionResult = runPlanTx { db ->
    val plan = loadPlanRow(db, planId) ?: error("未找到该计划")
    val key = PlanEngine.periodKey(plan, today)
    val curBalance = currentStarlightBalance(db)
    val t = now()
    val cleanEvidence = evidenceNote.trim().take(80)
    val evSuffix = if (cleanEvidence.isNotBlank()) " · $cleanEvidence" else ""

    if (plan.kind == PlanKind.WEEKLY) {
        val curCount = plan.weeklyProgress[key] ?: if (key in plan.completedPeriods) plan.weeklyTarget else 0
        if (key in plan.completedPeriods) {
            val delta = -plan.rewardPoints
            val nextBalance = curBalance + delta
            val nextProg = (plan.weeklyTarget - 1).coerceAtLeast(0)
            upsertPlanLogRow(db, plan.id, key, PlanPeriodStatus.IN_PROGRESS, nextProg, settled = false, timestamp = t)
            insertLedgerRow(
                db,
                StarlightEntry(uid(), plan.id, "${plan.title}（取消本周达标）", delta, nextBalance, StarlightReason.REVOKE, key, t)
            )
            PlanActionResult(planWorkspace(), delta, "已取消本周达标，退回 ${plan.rewardPoints} 星辉", false)
        } else {
            val nextCount = (curCount + 1).coerceAtMost(plan.weeklyTarget)
            if (nextCount >= plan.weeklyTarget) {
                val wasFailed = key in plan.failedPeriods
                val refund = if (wasFailed) actualPenaltyInDb(db, plan.id, key, plan.penaltyPoints) else 0
                val delta = plan.rewardPoints + refund
                val nextBalance = curBalance + delta
                upsertPlanLogRow(
                    db, plan.id, key, PlanPeriodStatus.COMPLETED, nextCount,
                    settled = true, autoTriggered = cleanEvidence.isNotBlank(), note = cleanEvidence, timestamp = t
                )
                insertLedgerRow(
                    db,
                    StarlightEntry(
                        uid(), plan.id, "${plan.title}（本周达标 $nextCount/${plan.weeklyTarget}$evSuffix）",
                        delta, nextBalance,
                        if (refund > 0) StarlightReason.MAKEUP else if (cleanEvidence.isNotBlank()) StarlightReason.AUTO_COMPLETE else StarlightReason.COMPLETE,
                        key, t
                    )
                )
                PlanActionResult(planWorkspace(), delta, "本周目标「${plan.title}」已达标！+$delta 星辉", true)
            } else {
                upsertPlanLogRow(
                    db, plan.id, key, PlanPeriodStatus.IN_PROGRESS, nextCount,
                    settled = false, autoTriggered = cleanEvidence.isNotBlank(), note = cleanEvidence, timestamp = t
                )
                PlanActionResult(planWorkspace(), 0, "「${plan.title}」本周进度 $nextCount/${plan.weeklyTarget}", false)
            }
        }
    } else {
        if (key in plan.completedPeriods) {
            val delta = -plan.rewardPoints
            val nextBalance = curBalance + delta
            upsertPlanLogRow(db, plan.id, key, PlanPeriodStatus.IN_PROGRESS, 0, settled = false, timestamp = t)
            insertLedgerRow(
                db,
                StarlightEntry(uid(), plan.id, "${plan.title}（取消打卡）", delta, nextBalance, StarlightReason.REVOKE, key, t)
            )
            PlanActionResult(planWorkspace(), delta, "已取消完成「${plan.title}」，退回 ${plan.rewardPoints} 星辉", false)
        } else {
            val wasFailed = key in plan.failedPeriods
            val refund = if (wasFailed) actualPenaltyInDb(db, plan.id, key, plan.penaltyPoints) else 0
            val delta = plan.rewardPoints + refund
            val nextBalance = curBalance + delta
            upsertPlanLogRow(
                db, plan.id, key, PlanPeriodStatus.COMPLETED, 1,
                settled = true, autoTriggered = cleanEvidence.isNotBlank(), note = cleanEvidence, timestamp = t
            )
            val ledgerTitle = when {
                wasFailed -> "${plan.title}（改判完成并返还扣分$evSuffix）"
                cleanEvidence.isNotBlank() -> "${plan.title}（$cleanEvidence）"
                else -> plan.title
            }
            insertLedgerRow(
                db,
                StarlightEntry(
                    uid(), plan.id, ledgerTitle, delta, nextBalance,
                    if (wasFailed) StarlightReason.MAKEUP else if (cleanEvidence.isNotBlank()) StarlightReason.AUTO_COMPLETE else StarlightReason.COMPLETE,
                    key, t
                )
            )
            val msg = if (wasFailed) "已改判完成「${plan.title}」，返还并奖励 +$delta 星辉" else "完成「${plan.title}」！+$delta 星辉"
            PlanActionResult(planWorkspace(), delta, msg, true)
        }
    }
}

/** 原子标记当期未完成并结算扣分。 */
internal fun AtlasStore.markPlanFailedDirect(
    planId: String,
    today: LocalDate = LocalDate.now(),
    evidenceNote: String = ""
): PlanActionResult = runPlanTx { db ->
    val plan = loadPlanRow(db, planId) ?: error("未找到该计划")
    val key = PlanEngine.periodKey(plan, today)
    if (key in plan.failedPeriods) {
        return@runPlanTx PlanActionResult(planWorkspace(), 0, "「${plan.title}」本周期已记为未完成")
    }
    val curBalance = currentStarlightBalance(db)
    val revokeReward = if (key in plan.completedPeriods) plan.rewardPoints else 0
    val delta = -(plan.penaltyPoints + revokeReward)
    val nextBalance = curBalance + delta
    val t = now()
    val cleanEvidence = evidenceNote.trim().take(80)
    val suffix = if (cleanEvidence.isNotBlank()) " · $cleanEvidence" else ""
    upsertPlanLogRow(db, plan.id, key, PlanPeriodStatus.FAILED, 0, settled = true, note = cleanEvidence, timestamp = t)
    if (delta != 0) {
        insertLedgerRow(
            db,
            StarlightEntry(uid(), plan.id, "${plan.title}（未完成$suffix）", delta, nextBalance, StarlightReason.FAIL, key, t)
        )
    }
    val msg = if (delta < 0) "已将「${plan.title}」记为未完成，${delta} 星辉" else "已将「${plan.title}」记为未完成"
    PlanActionResult(planWorkspace(), delta, msg, false)
}

/** 原子补记历史逾期/漏卡为完成（按实际所扣返还 + 发完成奖励）。 */
internal fun AtlasStore.makeupFailedPlanDirect(planId: String, periodKey: String): PlanActionResult = runPlanTx { db ->
    val plan = loadPlanRow(db, planId) ?: error("未找到该计划")
    val wasFailed = periodKey in plan.failedPeriods
    val wasWaived = periodKey in plan.cappedWaivedPeriods || periodKey in plan.graceWaivedPeriods
    require(wasFailed || wasWaived) { "该记录无需补记" }
    val curBalance = currentStarlightBalance(db)
    val refund = if (wasFailed) actualPenaltyInDb(db, plan.id, periodKey, plan.penaltyPoints) else 0
    val delta = refund + plan.rewardPoints
    val nextBalance = curBalance + delta
    val t = now()
    val prog = if (plan.kind == PlanKind.WEEKLY) plan.weeklyTarget else 1
    upsertPlanLogRow(db, plan.id, periodKey, PlanPeriodStatus.COMPLETED, prog, settled = true, timestamp = t)
    insertLedgerRow(
        db,
        StarlightEntry(uid(), plan.id, "${plan.title}（补记 $periodKey 完成）", delta, nextBalance, StarlightReason.MAKEUP, periodKey, t)
    )
    removeCatchUpItemInMeta(db, planId, periodKey, t)
    PlanActionResult(planWorkspace(), delta, "已补记「${plan.title}」完成，+$delta 星辉", true)
}

/** 原子将某期漏卡改为「请假豁免」（退还所扣星辉、保住连胜）。 */
internal fun AtlasStore.excuseFailedPlanDirect(planId: String, periodKey: String): PlanActionResult = runPlanTx { db ->
    val plan = loadPlanRow(db, planId) ?: error("未找到该计划")
    val wasFailed = periodKey in plan.failedPeriods
    val curBalance = currentStarlightBalance(db)
    val refund = if (wasFailed) actualPenaltyInDb(db, plan.id, periodKey, plan.penaltyPoints) else 0
    val nextBalance = curBalance + refund
    val t = now()
    upsertPlanLogRow(db, plan.id, periodKey, PlanPeriodStatus.EXCUSED, 0, settled = true, timestamp = t)
    if (refund > 0) {
        insertLedgerRow(
            db,
            StarlightEntry(uid(), plan.id, "${plan.title}（$periodKey 请假返还）", refund, nextBalance, StarlightReason.EXCUSE_REFUND, periodKey, t)
        )
    }
    removeCatchUpItemInMeta(db, planId, periodKey, t)
    val msg = if (refund > 0) "已将「${plan.title}」($periodKey) 改为请假并返还 +$refund 星辉"
        else "已将「${plan.title}」($periodKey) 记为请假，保住连胜"
    PlanActionResult(planWorkspace(), refund, msg, false)
}

private fun removeCatchUpItemInMeta(db: SQLiteDatabase, planId: String, periodKey: String, timestamp: String) {
    val meta = readPlanMetaJson(db)
    val summary = PlanCatchUpSummary.fromJson(meta.optJSONObject("catchUpSummary")) ?: return
    val remaining = summary.items.filterNot { it.planId == planId && it.periodKey == periodKey }
    val updated = summary.copy(items = remaining, dismissed = summary.dismissed || remaining.isEmpty())
    meta.put("catchUpSummary", updated.toJson())
    savePlanMetaJson(db, meta, timestamp)
}

/** 原子执行过期柔和结算：只增量写入新增的周期日志与流水，绝不覆盖已有记录。 */
internal fun AtlasStore.settleExpiredPlansDirect(today: LocalDate = LocalDate.now()): PlanSettlementResult = runPlanTx { db ->
    val current = planWorkspace(ledgerLimit = 2000)
    val res = PlanEngine.settleExpiredPlans(current, today)
    val t = now()
    if (res.settledCount > 0) {
        val oldPlanMap = current.plans.associateBy { it.id }
        res.workspace.plans.forEach { nextPlan ->
            val prevPlan = oldPlanMap[nextPlan.id] ?: return@forEach
            val newFailed = nextPlan.failedPeriods.toSet() - prevPlan.failedPeriods.toSet()
            val newExcused = nextPlan.excusedPeriods.toSet() - prevPlan.excusedPeriods.toSet()
            val newGrace = nextPlan.graceWaivedPeriods.toSet() - prevPlan.graceWaivedPeriods.toSet()
            val newCapped = nextPlan.cappedWaivedPeriods.toSet() - prevPlan.cappedWaivedPeriods.toSet()
            newFailed.forEach { pk ->
                upsertPlanLogRow(db, nextPlan.id, pk, PlanPeriodStatus.FAILED, nextPlan.weeklyProgress[pk] ?: 0, settled = true, timestamp = t)
            }
            newExcused.forEach { pk ->
                upsertPlanLogRow(db, nextPlan.id, pk, PlanPeriodStatus.EXCUSED, nextPlan.weeklyProgress[pk] ?: 0, settled = true, timestamp = t)
            }
            newGrace.forEach { pk ->
                upsertPlanLogRow(db, nextPlan.id, pk, PlanPeriodStatus.GRACE_WAIVED, nextPlan.weeklyProgress[pk] ?: 0, settled = true, timestamp = t)
            }
            newCapped.forEach { pk ->
                upsertPlanLogRow(db, nextPlan.id, pk, PlanPeriodStatus.CAPPED_WAIVED, nextPlan.weeklyProgress[pk] ?: 0, settled = true, timestamp = t)
            }
        }
        val oldLedgerIds = current.ledger.map { it.id }.toSet()
        res.workspace.ledger.filterNot { it.id in oldLedgerIds }.asReversed().forEach { entry ->
            insertLedgerRow(db, entry)
        }
    }
    val meta = readPlanMetaJson(db)
    meta.put("lastSettledDate", today.toString())
    res.summary?.let { meta.put("catchUpSummary", it.toJson()) }
    savePlanMetaJson(db, meta, t)
    res.copy(workspace = planWorkspace())
}

/** 原子添加心愿奖励。 */
internal fun AtlasStore.addStarlightRewardDirect(title: String, costPoints: Int, note: String = ""): StarlightReward = runPlanTx { db ->
    val t = now()
    val reward = StarlightReward(id = uid(), title = title.trim(), costPoints = costPoints.coerceIn(1, 50000), note = note.trim(), createdAt = t)
    val cv = ContentValues().apply {
        put("id", reward.id)
        put("title", reward.title)
        put("cost_points", reward.costPoints)
        put("note", reward.note)
        put("redeemed_count", 0)
        put("created_at", t)
        put("updated_at", t)
    }
    db.insertWithOnConflict("atlas_starlight_rewards", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    reward
}

/** 原子删除心愿奖励。 */
internal fun AtlasStore.deleteStarlightRewardDirect(rewardId: String) = runPlanTx { db ->
    db.delete("atlas_starlight_rewards", "id = ?", arrayOf(rewardId))
}

/** 原子兑换星辉心愿。 */
internal fun AtlasStore.redeemStarlightRewardDirect(rewardId: String): PlanActionResult = runPlanTx { db ->
    val reward = db.rawQuery(
        "SELECT id, title, cost_points, note, redeemed_count, created_at FROM atlas_starlight_rewards WHERE id = ? LIMIT 1",
        arrayOf(rewardId)
    ).use { c ->
        if (!c.moveToFirst()) null else StarlightReward(
            c.getString(0), c.getString(1), c.getInt(2), c.getString(3), c.getInt(4), c.getString(5)
        )
    } ?: error("未找到该心愿奖励")
    val curBalance = currentStarlightBalance(db)
    require(curBalance >= reward.costPoints) {
        "星辉不足：还差 ${reward.costPoints - curBalance} 星辉即可兑换「${reward.title}」"
    }
    val nextBalance = curBalance - reward.costPoints
    val t = now()
    val cv = ContentValues().apply {
        put("redeemed_count", reward.redeemedCount + 1)
        put("updated_at", t)
    }
    db.update("atlas_starlight_rewards", cv, "id = ?", arrayOf(rewardId))
    insertLedgerRow(
        db,
        StarlightEntry(uid(), reward.id, "兑换心愿「${reward.title}」", -reward.costPoints, nextBalance, StarlightReason.REDEEM, "", t)
    )
    PlanActionResult(
        workspace = planWorkspace(),
        delta = -reward.costPoints,
        message = "已兑换「${reward.title}」，消耗 ${reward.costPoints} 星辉，好好犒劳自己！",
        celebrated = true
    )
}

/**
 * 记录落库自动联动计划打卡：
 * 当 `atlas.record` 成功写入某条记录后，自动检查所有绑定了该指标的活跃计划。
 * - 对于 CHANGE / ALLOCATION 指标：自动汇总该指标当日全部有效数值，累计达标也能自动打卡（例如分两次运动共 35 分钟 ≥ 30 分钟）；
 * - 对于 SNAPSHOT 指标：使用本次记录值比对；
 * - 周目标同一天至多自动推进 1 次，避免同日反复补充记录重复刷分。
 * 注意：此方法设计为可在 Actions 事务内直接调用，无嵌套 publishCommit 冲突。
 */
internal fun AtlasStore.autoCheckPlansForRecord(
    metricId: String,
    metricTitle: String,
    metricKind: String,
    metricUnit: String,
    factDate: String,
    factValue: BigDecimal?
): List<JSONObject> {
    if (metricId.isBlank()) return emptyList()
    val date = runCatching { LocalDate.parse(factDate) }.getOrNull() ?: return emptyList()
    val db = writableDatabase
    val candidateIds = db.rawQuery(
        "SELECT id FROM atlas_plans WHERE linked_metric_id = ? AND enabled = 1 AND archived = 0 AND auto_match_op != ''",
        arrayOf(metricId)
    ).use { c ->
        buildList { while (c.moveToNext()) add(c.getString(0)) }
    }
    if (candidateIds.isEmpty()) return emptyList()

    // 计算用于判定的有效数值：CHANGE / ALLOCATION 取当日合计（更符合「每天运动 ≥ 30 分钟」），SNAPSHOT 取本次值
    val effectiveValue: BigDecimal? = if (metricKind == "SNAPSHOT") {
        factValue
    } else {
        val cfg = runCatching { config(metricId) }.getOrDefault(JSONObject())
        var sum = BigDecimal.ZERO
        var anyVal = false
        db.rawQuery(
            "SELECT value, fields_json FROM atlas_facts WHERE metric_id = ? AND local_date = ? AND deleted = 0 AND value IS NOT NULL",
            arrayOf(metricId, factDate)
        ).use { c ->
            while (c.moveToNext()) {
                val raw = c.getString(0)?.toBigDecimalOrNull() ?: continue
                val fields = runCatching { JSONObject(c.getString(1)) }.getOrDefault(JSONObject())
                val resolved = safeResolveRecordValue(raw, fields, cfg).value ?: continue
                sum += resolved.abs()
                anyVal = true
            }
        }
        if (anyVal) sum else factValue?.abs()
    }

    val triggered = mutableListOf<JSONObject>()
    val cleanUnit = if (metricUnit == "CNY") "元" else metricUnit
    val valLabel = effectiveValue?.stripTrailingZeros()?.toPlainString()?.let { "$it $cleanUnit".trim() }.orEmpty()
    val t = now()

    candidateIds.forEach { pid ->
        val plan = loadPlanRow(db, pid) ?: return@forEach
        if (!PlanEngine.matchesAutoCondition(plan, effectiveValue)) return@forEach
        val key = PlanEngine.periodKey(plan, date)
        if (key in plan.completedPeriods) return@forEach
        if (plan.kind == PlanKind.ONCE) {
            val deadline = runCatching { LocalDate.parse(plan.targetDate) }.getOrNull()
            if (deadline != null && date.isAfter(deadline)) return@forEach
        }
        if (plan.kind == PlanKind.DAILY && factDate < plan.targetDate) return@forEach

        val curBalance = currentStarlightBalance(db)
        if (plan.kind == PlanKind.WEEKLY) {
            val logNote = db.rawQuery(
                "SELECT note FROM atlas_plan_logs WHERE plan_id = ? AND period_key = ? LIMIT 1",
                arrayOf(plan.id, key)
            ).use { c -> if (c.moveToFirst()) c.getString(0) else "" }
            val metaObj = runCatching { JSONObject(logNote) }.getOrDefault(JSONObject())
            val countedDates = metaObj.optJSONArray("autoDates")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }.toMutableSet()
            } ?: mutableSetOf()
            if (factDate in countedDates) return@forEach
            countedDates.add(factDate)
            metaObj.put("autoDates", JSONArray(countedDates.sorted()))

            val curProg = plan.weeklyProgress[key] ?: 0
            val nextProg = (curProg + 1).coerceAtMost(plan.weeklyTarget)
            if (nextProg >= plan.weeklyTarget) {
                val wasFailed = key in plan.failedPeriods
                val refund = if (wasFailed) actualPenaltyInDb(db, plan.id, key, plan.penaltyPoints) else 0
                val delta = plan.rewardPoints + refund
                val nextBalance = curBalance + delta
                upsertPlanLogRow(
                    db, plan.id, key, PlanPeriodStatus.COMPLETED, nextProg,
                    settled = true, autoTriggered = true, note = metaObj.toString(), timestamp = t
                )
                insertLedgerRow(
                    db,
                    StarlightEntry(
                        id = uid(),
                        planId = plan.id,
                        title = "${plan.title}（$metricTitle $valLabel 自动达标 $nextProg/${plan.weeklyTarget}）",
                        delta = delta,
                        balanceAfter = nextBalance,
                        reason = StarlightReason.AUTO_COMPLETE,
                        periodKey = key,
                        createdAt = t
                    )
                )
                triggered.add(
                    obj(
                        "planId" to plan.id,
                        "title" to plan.title,
                        "completed" to true,
                        "delta" to delta,
                        "progress" to "$nextProg/${plan.weeklyTarget}"
                    )
                )
            } else {
                upsertPlanLogRow(
                    db, plan.id, key, PlanPeriodStatus.IN_PROGRESS, nextProg,
                    settled = false, autoTriggered = true, note = metaObj.toString(), timestamp = t
                )
                triggered.add(
                    obj(
                        "planId" to plan.id,
                        "title" to plan.title,
                        "completed" to false,
                        "delta" to 0,
                        "progress" to "$nextProg/${plan.weeklyTarget}"
                    )
                )
            }
        } else {
            val wasFailed = key in plan.failedPeriods
            val refund = if (wasFailed) actualPenaltyInDb(db, plan.id, key, plan.penaltyPoints) else 0
            val delta = plan.rewardPoints + refund
            val nextBalance = curBalance + delta
            upsertPlanLogRow(
                db, plan.id, key, PlanPeriodStatus.COMPLETED, 1,
                settled = true, autoTriggered = true, note = valLabel, timestamp = t
            )
            insertLedgerRow(
                db,
                StarlightEntry(
                    id = uid(),
                    planId = plan.id,
                    title = "${plan.title}（$metricTitle ${valLabel.ifBlank { "已记录" }} 自动打卡）",
                    delta = delta,
                    balanceAfter = nextBalance,
                    reason = StarlightReason.AUTO_COMPLETE,
                    periodKey = key,
                    createdAt = t
                )
            )
            triggered.add(
                obj(
                    "planId" to plan.id,
                    "title" to plan.title,
                    "completed" to true,
                    "delta" to delta
                )
            )
        }
    }
    return triggered
}

/** 分析页 SQL 统计：查询指定时间窗口内的计划完成率、豁免数、自动打卡数与星辉净变动。 */
internal fun AtlasStore.queryPlanCompletionStats(from: LocalDate, to: LocalDate): PlanCompletionStats = readDataset {
    val db = readableDatabase
    val fromStr = from.toString()
    val toStr = to.toString()
    val activePlanCount = db.rawQuery(
        "SELECT COUNT(*) FROM atlas_plans WHERE enabled = 1 AND archived = 0",
        null
    ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    var completed = 0
    var failed = 0
    var excused = 0
    var grace = 0
    var autoChecked = 0
    db.rawQuery(
        """
        SELECT status, COUNT(*), SUM(auto_triggered)
        FROM atlas_plan_logs
        WHERE period_key >= ? AND period_key <= ?
        GROUP BY status
        """.trimIndent(),
        arrayOf(fromStr, toStr)
    ).use { c ->
        while (c.moveToNext()) {
            val cnt = c.getInt(1)
            val autoCnt = c.getInt(2)
            when (PlanPeriodStatus.fromId(c.getString(0))) {
                PlanPeriodStatus.COMPLETED -> {
                    completed += cnt
                    autoChecked += autoCnt
                }
                PlanPeriodStatus.FAILED -> failed += cnt
                PlanPeriodStatus.EXCUSED -> excused += cnt
                PlanPeriodStatus.GRACE_WAIVED -> grace += cnt
                else -> Unit
            }
        }
    }

    val netDelta = db.rawQuery(
        """
        SELECT COALESCE(SUM(delta), 0)
        FROM atlas_starlight_ledger
        WHERE substr(created_at, 1, 10) >= ? AND substr(created_at, 1, 10) <= ?
        """.trimIndent(),
        arrayOf(fromStr, toStr)
    ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    PlanCompletionStats(
        from = fromStr,
        to = toStr,
        activePlanCount = activePlanCount,
        completedCount = completed,
        failedCount = failed,
        excusedCount = excused,
        graceWaivedCount = grace,
        netStarlightDelta = netDelta,
        autoCheckedCount = autoChecked
    )
}

/** 兼容桥接（供测试或整库导入）：将整个 PlanWorkspaceData 原子写入 4 张正规表。 */
internal fun AtlasStore.savePlanWorkspaceDirect(data: PlanWorkspaceData) = runPlanTx { db ->
    val t = now()
    db.delete("atlas_plan_logs", null, null)
    db.delete("atlas_plans", null, null)
    db.delete("atlas_starlight_ledger", null, null)
    db.delete("atlas_starlight_rewards", null, null)
    data.plans.forEach { p ->
        upsertPlanRow(db, p, t)
        writePlanLogsFromModel(db, p, t)
    }
    data.rewards.forEach { r ->
        val cv = ContentValues().apply {
            put("id", r.id)
            put("title", r.title)
            put("cost_points", r.costPoints)
            put("note", r.note)
            put("redeemed_count", r.redeemedCount)
            put("created_at", r.createdAt.ifBlank { t })
            put("updated_at", t)
        }
        db.insertWithOnConflict("atlas_starlight_rewards", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }
    var sum = 0
    data.ledger.asReversed().forEach { e ->
        sum += e.delta
        insertLedgerRow(db, e)
    }
    if (data.points != sum) {
        insertLedgerRow(
            db,
            StarlightEntry(
                id = "sync-carry-${uid()}",
                title = "星辉初始结余",
                delta = data.points - sum,
                balanceAfter = data.points,
                reason = StarlightReason.ADJUST,
                createdAt = "2000-01-01T00:00:00Z"
            )
        )
    }
    savePlanMetaJson(
        db,
        obj(
            "lastSettledDate" to data.lastSettledDate,
            "vacationFromDate" to data.vacationFromDate,
            "vacationUntilDate" to data.vacationUntilDate,
            "catchUpSummary" to data.catchUpSummary?.toJson()
        ),
        t
    )
}

/** 为计划创建、更新或删除挂载到系统真闹铃（atlas_reminders）的提醒，返回最新的 reminderId（关闭时返回空串）。 */
internal fun AtlasStore.syncPlanReminderDirect(
    plan: AtlasPlan,
    reminderEnabled: Boolean,
    clockTime: String
): String = runPlanTx { db ->
    val existingId = plan.reminderId.trim()
    val cleanTime = clockTime.trim()
    if (!reminderEnabled || cleanTime.isBlank()) {
        if (existingId.isNotBlank()) {
            db.delete("atlas_reminders", "id = ?", arrayOf(existingId))
        }
        return@runPlanTx ""
    }
    val match = Regex("^(\\d{1,2}):(\\d{2})(?::\\d{2})?$").matchEntire(cleanTime)
        ?: error("提醒时间格式需为 HH:mm")
    val normalizedClock = "${match.groupValues[1].padStart(2, '0')}:${match.groupValues[2]}"
    val reminderId = existingId.ifBlank { "plan-rem-${plan.id}" }
    val t = now()
    val zone = java.time.ZoneId.systemDefault().id
    val localDate = when (plan.kind) {
        PlanKind.ONCE -> plan.targetDate.ifBlank { LocalDate.now().toString() }
        else -> LocalDate.now().toString()
    }
    val isDaily = plan.kind == PlanKind.DAILY || plan.kind == PlanKind.WEEKLY
    val cv = ContentValues().apply {
        put("id", reminderId)
        put("title", "计划提醒：${plan.title}")
        put("local_date", localDate)
        put("local_time", normalizedClock)
        put("zone", zone)
        put("daily", if (isDaily) 1 else 0)
        put("enabled", if (plan.enabled && !plan.archived) 1 else 0)
        put("repeat_rule", "")
        put("metric_id", plan.linkedMetricId)
        put("quick_value", "")
        put("alarm_mode", 1)
        put("created_at", t)
        put("updated_at", t)
    }
    db.insertWithOnConflict("atlas_reminders", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    reminderId
}

internal fun AtlasStore.deletePlanReminderIfExists(reminderId: String) {
    val rid = reminderId.trim()
    if (rid.isBlank()) return
    runPlanTx { db ->
        db.delete("atlas_reminders", "id = ?", arrayOf(rid))
    }
}

private inline fun <T> AtlasStore.runPlanTx(crossinline block: (SQLiteDatabase) -> T): T = readDataset {
    val db = writableDatabase
    val nested = inAtlasTransaction()
    db.beginTransaction()
    var result: T
    var nextEpoch: Long? = null
    try {
        result = block(db)
        if (nested) {
            notifyDirectMutationInTransaction()
        } else {
            nextEpoch = AtlasMigration.bumpPersistedEpoch(db, currentEpoch() + 1L)
        }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
    nextEpoch?.let { publishCommit(CommittedChange(uid(), it, receiptIds = null)) }
    result
}
