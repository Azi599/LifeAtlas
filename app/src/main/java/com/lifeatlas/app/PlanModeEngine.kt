package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.TemporalAdjusters

internal const val PREF_PLAN_WORKSPACE = "atlas.plan_workspace_v1"
internal const val PREF_PLAN_META_V2 = "atlas.plan_meta_v2"
internal const val PREF_PLAN_MIGRATED_V2 = "atlas.plan_migrated_v2"

enum class PlanKind(val id: String, val label: String, val badge: String, val description: String) {
    ONCE("once", "单次计划", "单次", "设定截止日期，按期完成加星辉，逾期未完成柔和结算"),
    DAILY("daily", "每日计划", "每日", "每天打卡累积连胜，支持请假保连胜与月度免扣盾"),
    WEEKLY("weekly", "每周目标", "每周", "每周达成目标次数即加星辉，可绑定指标记录自动推进");

    companion object {
        fun fromId(raw: String?): PlanKind =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: ONCE
    }
}

enum class PlanAutoMatchOp(val id: String, val label: String, val symbol: String) {
    NONE("", "仅手动打卡", ""),
    ANY("any", "只要有记录即自动完成", "有记录"),
    GTE(">=", "不少于 (≥)", "≥"),
    GT(">", "大于 (>)", ">"),
    LTE("<=", "不超过 (≤)", "≤"),
    LT("<", "小于 (<)", "<");

    companion object {
        fun fromId(raw: String?): PlanAutoMatchOp {
            val clean = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.id == clean } ?: when (clean) {
                "gte" -> GTE
                "gt" -> GT
                "lte" -> LTE
                "lt" -> LT
                else -> NONE
            }
        }
    }
}

enum class PlanPeriodStatus(val id: String, val label: String) {
    IN_PROGRESS("IN_PROGRESS", "进行中"),
    COMPLETED("COMPLETED", "已完成"),
    FAILED("FAILED", "未完成"),
    EXCUSED("EXCUSED", "请假豁免"),
    GRACE_WAIVED("GRACE_WAIVED", "月度星盾免扣"),
    CAPPED_WAIVED("CAPPED_WAIVED", "温和封顶免扣");

    companion object {
        fun fromId(raw: String?): PlanPeriodStatus =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: IN_PROGRESS
    }
}

enum class PlanDifficulty(
    val id: String,
    val label: String,
    val reward: Int,
    val penalty: Int
) {
    LIGHT("light", "轻量", 10, 5),
    STANDARD("standard", "常规", 20, 15),
    CHALLENGE("challenge", "挑战", 40, 30),
    MAJOR("major", "重磅", 60, 45);
}

data class StarlightRank(
    val title: String,
    val subtitle: String,
    val minPoints: Int,
    val nextPoints: Int?,
    val nextTitle: String?
)

internal fun resolveStarlightRank(points: Int): Pair<StarlightRank, Float> {
    val ranks = listOf(
        StarlightRank("微光启程", "每一笔兑现都在点亮星图", 0, 100, "晨星初现"),
        StarlightRank("晨星初现", "自律已成微光，稳步前行", 100, 300, "星轨行者"),
        StarlightRank("星轨行者", "行稳致远，轨道清晰可见", 300, 700, "织星匠人"),
        StarlightRank("织星匠人", "日拱一卒，亲手编织秩序", 700, 1500, "晨曦领航"),
        StarlightRank("晨曦领航", "星辰大海尽在掌握", 1500, null, null)
    )
    if (points < 0) {
        val rank = StarlightRank("暗夜蓄光", "暂处负分，完成下一个计划就能重燃星辉", -100, 0, "微光启程")
        val p = ((points + 100).toFloat() / 100f).coerceIn(0f, 0.99f)
        return rank to p
    }
    val current = ranks.lastOrNull { points >= it.minPoints } ?: ranks.first()
    val next = current.nextPoints
    val ratio = if (next == null) 1f else {
        ((points - current.minPoints).toFloat() / (next - current.minPoints).coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
    }
    return current to ratio
}

data class AtlasPlan(
    val id: String,
    val title: String,
    val note: String = "",
    val kind: PlanKind = PlanKind.ONCE,
    val targetDate: String = LocalDate.now().toString(),
    val weeklyTarget: Int = 3,
    val rewardPoints: Int = 20,
    val penaltyPoints: Int = 15,
    val enabled: Boolean = true,
    val archived: Boolean = false,
    val createdAt: String = Instant.now().toString(),
    val linkedMetricId: String = "",
    val autoMatchOp: PlanAutoMatchOp = PlanAutoMatchOp.NONE,
    val autoMatchThreshold: String = "",
    val reminderId: String = "",
    val frozenFromDate: String = "",
    val frozenUntilDate: String = "",
    val completedPeriods: List<String> = emptyList(),
    val failedPeriods: List<String> = emptyList(),
    val excusedPeriods: List<String> = emptyList(),
    val graceWaivedPeriods: List<String> = emptyList(),
    val cappedWaivedPeriods: List<String> = emptyList(),
    val weeklyProgress: Map<String, Int> = emptyMap(),
    val settledPeriods: List<String> = emptyList()
) {
    val hasMetricLink: Boolean get() = linkedMetricId.isNotBlank() && autoMatchOp != PlanAutoMatchOp.NONE

    fun isFrozenOn(date: LocalDate): Boolean {
        if (frozenUntilDate.isBlank()) return false
        val until = runCatching { LocalDate.parse(frozenUntilDate) }.getOrNull() ?: return false
        val from = runCatching { LocalDate.parse(frozenFromDate) }.getOrNull() ?: LocalDate.MIN
        return !date.isBefore(from) && !date.isAfter(until)
    }

    fun autoRuleLabel(metricTitle: String, metricUnit: String = ""): String {
        if (!hasMetricLink) return ""
        val cleanTitle = metricTitle.ifBlank { "关联指标" }
        val cleanUnit = if (metricUnit == "CNY") "元" else metricUnit
        return when (autoMatchOp) {
            PlanAutoMatchOp.NONE -> ""
            PlanAutoMatchOp.ANY -> "$cleanTitle 有记录自动打卡"
            else -> "$cleanTitle ${autoMatchOp.symbol} ${autoMatchThreshold.trim()} $cleanUnit 自动打卡".trim()
        }
    }

    fun toJson(): JSONObject = obj(
        "id" to id,
        "title" to title,
        "note" to note,
        "kind" to kind.id,
        "targetDate" to targetDate,
        "weeklyTarget" to weeklyTarget.coerceIn(1, 7),
        "rewardPoints" to rewardPoints.coerceIn(1, 5000),
        "penaltyPoints" to penaltyPoints.coerceIn(0, 5000),
        "enabled" to enabled,
        "archived" to archived,
        "createdAt" to createdAt,
        "linkedMetricId" to linkedMetricId,
        "autoMatchOp" to autoMatchOp.id,
        "autoMatchThreshold" to autoMatchThreshold,
        "reminderId" to reminderId,
        "frozenFromDate" to frozenFromDate,
        "frozenUntilDate" to frozenUntilDate,
        "completedPeriods" to JSONArray(completedPeriods),
        "failedPeriods" to JSONArray(failedPeriods),
        "excusedPeriods" to JSONArray(excusedPeriods),
        "graceWaivedPeriods" to JSONArray(graceWaivedPeriods),
        "cappedWaivedPeriods" to JSONArray(cappedWaivedPeriods),
        "weeklyProgress" to JSONObject().apply {
            weeklyProgress.forEach { (k, v) -> put(k, v) }
        },
        "settledPeriods" to JSONArray(settledPeriods)
    )

    companion object {
        fun fromJson(j: JSONObject): AtlasPlan? {
            val id = j.s("id").trim()
            val title = j.s("title").trim()
            if (id.isBlank() || title.isBlank()) return null
            val wp = linkedMapOf<String, Int>()
            j.optJSONObject("weeklyProgress")?.let { mapObj ->
                mapObj.keys().forEach { k -> wp[k] = mapObj.optInt(k, 0).coerceAtLeast(0) }
            }
            fun strList(key: String): List<String> =
                j.optJSONArray(key)?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf(String::isNotBlank) }.distinct()
                }.orEmpty()
            return AtlasPlan(
                id = id,
                title = title,
                note = j.s("note").trim(),
                kind = PlanKind.fromId(j.s("kind")),
                targetDate = j.s("targetDate").trim().ifBlank { LocalDate.now().toString() },
                weeklyTarget = j.optInt("weeklyTarget", 3).coerceIn(1, 7),
                rewardPoints = j.optInt("rewardPoints", 20).coerceIn(1, 5000),
                penaltyPoints = j.optInt("penaltyPoints", 15).coerceIn(0, 5000),
                enabled = j.optBoolean("enabled", true),
                archived = j.optBoolean("archived", false),
                createdAt = j.s("createdAt").ifBlank { Instant.now().toString() },
                linkedMetricId = j.s("linkedMetricId").trim(),
                autoMatchOp = PlanAutoMatchOp.fromId(j.s("autoMatchOp")),
                autoMatchThreshold = j.s("autoMatchThreshold").trim(),
                reminderId = j.s("reminderId").trim(),
                frozenFromDate = j.s("frozenFromDate").trim(),
                frozenUntilDate = j.s("frozenUntilDate").trim(),
                completedPeriods = strList("completedPeriods"),
                failedPeriods = strList("failedPeriods"),
                excusedPeriods = strList("excusedPeriods"),
                graceWaivedPeriods = strList("graceWaivedPeriods"),
                cappedWaivedPeriods = strList("cappedWaivedPeriods"),
                weeklyProgress = wp,
                settledPeriods = strList("settledPeriods")
            )
        }
    }
}

enum class StarlightReason(val id: String, val label: String) {
    COMPLETE("complete", "完成计划"),
    AUTO_COMPLETE("auto_complete", "记录自动打卡"),
    FAIL("fail", "未完成扣分"),
    EXPIRED("expired", "逾期柔和结算"),
    REVOKE("revoke", "取消打卡"),
    MAKEUP("makeup", "补记完成返还"),
    EXCUSE_REFUND("excuse_refund", "请假返还扣分"),
    GRACE_WAIVED("grace_waived", "月度星盾免扣"),
    REDEEM("redeem", "心愿兑换"),
    ADJUST("adjust", "结转校准");

    companion object {
        fun fromId(raw: String?): StarlightReason =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: ADJUST
    }
}

data class StarlightEntry(
    val id: String,
    val planId: String = "",
    val title: String,
    val delta: Int,
    val balanceAfter: Int,
    val reason: StarlightReason,
    val periodKey: String = "",
    val createdAt: String = Instant.now().toString()
) {
    fun toJson(): JSONObject = obj(
        "id" to id,
        "planId" to planId,
        "title" to title,
        "delta" to delta,
        "balanceAfter" to balanceAfter,
        "reason" to reason.id,
        "periodKey" to periodKey,
        "createdAt" to createdAt
    )

    companion object {
        fun fromJson(j: JSONObject): StarlightEntry? {
            val id = j.s("id").trim()
            val title = j.s("title").trim()
            if (id.isBlank() || title.isBlank()) return null
            return StarlightEntry(
                id = id,
                planId = j.s("planId").trim(),
                title = title,
                delta = j.optInt("delta", 0),
                balanceAfter = j.optInt("balanceAfter", 0),
                reason = StarlightReason.fromId(j.s("reason")),
                periodKey = j.s("periodKey").trim(),
                createdAt = j.s("createdAt").ifBlank { Instant.now().toString() }
            )
        }
    }
}

data class StarlightReward(
    val id: String,
    val title: String,
    val costPoints: Int,
    val note: String = "",
    val redeemedCount: Int = 0,
    val createdAt: String = Instant.now().toString()
) {
    fun toJson(): JSONObject = obj(
        "id" to id,
        "title" to title,
        "costPoints" to costPoints.coerceIn(1, 50000),
        "note" to note,
        "redeemedCount" to redeemedCount.coerceAtLeast(0),
        "createdAt" to createdAt
    )

    companion object {
        fun fromJson(j: JSONObject): StarlightReward? {
            val id = j.s("id").trim()
            val title = j.s("title").trim()
            val cost = j.optInt("costPoints", 0)
            if (id.isBlank() || title.isBlank() || cost <= 0) return null
            return StarlightReward(
                id = id,
                title = title,
                costPoints = cost.coerceIn(1, 50000),
                note = j.s("note").trim(),
                redeemedCount = j.optInt("redeemedCount", 0).coerceAtLeast(0),
                createdAt = j.s("createdAt").ifBlank { Instant.now().toString() }
            )
        }
    }
}

data class PlanCatchUpItem(
    val planId: String,
    val planTitle: String,
    val periodKey: String,
    val status: PlanPeriodStatus,
    val deductedPoints: Int
) {
    fun toJson(): JSONObject = obj(
        "planId" to planId,
        "planTitle" to planTitle,
        "periodKey" to periodKey,
        "status" to status.id,
        "deductedPoints" to deductedPoints
    )

    companion object {
        fun fromJson(j: JSONObject): PlanCatchUpItem? {
            val pid = j.s("planId").trim()
            val pk = j.s("periodKey").trim()
            if (pid.isBlank() || pk.isBlank()) return null
            return PlanCatchUpItem(
                planId = pid,
                planTitle = j.s("planTitle").trim(),
                periodKey = pk,
                status = PlanPeriodStatus.fromId(j.s("status")),
                deductedPoints = j.optInt("deductedPoints", 0).coerceAtLeast(0)
            )
        }
    }
}

data class PlanCatchUpSummary(
    val generatedDate: String,
    val missedTotal: Int,
    val deductedTotal: Int,
    val graceWaivedCount: Int,
    val cappedWaivedCount: Int,
    val excusedCount: Int,
    val items: List<PlanCatchUpItem> = emptyList(),
    val dismissed: Boolean = false
) {
    val hasVisibleContent: Boolean
        get() = !dismissed && (deductedTotal > 0 || graceWaivedCount > 0 || cappedWaivedCount > 0)

    fun toJson(): JSONObject = obj(
        "generatedDate" to generatedDate,
        "missedTotal" to missedTotal,
        "deductedTotal" to deductedTotal,
        "graceWaivedCount" to graceWaivedCount,
        "cappedWaivedCount" to cappedWaivedCount,
        "excusedCount" to excusedCount,
        "dismissed" to dismissed,
        "items" to JSONArray(items.map { it.toJson() })
    )

    companion object {
        fun fromJson(j: JSONObject?): PlanCatchUpSummary? {
            if (j == null || j.s("generatedDate").isBlank()) return null
            return PlanCatchUpSummary(
                generatedDate = j.s("generatedDate"),
                missedTotal = j.optInt("missedTotal", 0),
                deductedTotal = j.optInt("deductedTotal", 0),
                graceWaivedCount = j.optInt("graceWaivedCount", 0),
                cappedWaivedCount = j.optInt("cappedWaivedCount", 0),
                excusedCount = j.optInt("excusedCount", 0),
                items = j.optJSONArray("items")?.objects()?.mapNotNull(PlanCatchUpItem::fromJson).orEmpty(),
                dismissed = j.optBoolean("dismissed", false)
            )
        }
    }
}

data class PlanWorkspaceData(
    val points: Int = 0,
    val plans: List<AtlasPlan> = emptyList(),
    val ledger: List<StarlightEntry> = emptyList(),
    val ledgerTotalCount: Int = ledger.size,
    val rewards: List<StarlightReward> = emptyList(),
    val lastSettledDate: String = "",
    val vacationFromDate: String = "",
    val vacationUntilDate: String = "",
    val graceUsedMonths: Set<String> = emptySet(),
    val catchUpSummary: PlanCatchUpSummary? = null
) {
    fun isVacationActive(today: LocalDate = LocalDate.now()): Boolean {
        if (vacationUntilDate.isBlank()) return false
        val until = runCatching { LocalDate.parse(vacationUntilDate) }.getOrNull() ?: return false
        val from = runCatching { LocalDate.parse(vacationFromDate) }.getOrNull() ?: LocalDate.MIN
        return !today.isBefore(from) && !today.isAfter(until)
    }

    fun hasMonthlyGraceAvailable(today: LocalDate = LocalDate.now()): Boolean =
        YearMonth.from(today).toString() !in graceUsedMonths

    fun toJson(): JSONObject = obj(
        "points" to points,
        "plans" to JSONArray(plans.map { it.toJson() }),
        "ledger" to JSONArray(ledger.map { it.toJson() }),
        "rewards" to JSONArray(rewards.map { it.toJson() }),
        "lastSettledDate" to lastSettledDate,
        "vacationFromDate" to vacationFromDate,
        "vacationUntilDate" to vacationUntilDate,
        "graceUsedMonths" to JSONArray(graceUsedMonths.sorted()),
        "catchUpSummary" to catchUpSummary?.toJson()
    )

    companion object {
        fun fromJson(raw: String?): PlanWorkspaceData {
            if (raw.isNullOrBlank()) return PlanWorkspaceData()
            val j = runCatching { JSONObject(raw) }.getOrNull() ?: return PlanWorkspaceData()
            val ledgerList = j.optJSONArray("ledger")?.objects()?.mapNotNull(StarlightEntry::fromJson).orEmpty()
            val graceMonths = j.optJSONArray("graceUsedMonths")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf(String::isNotBlank) }.toSet()
            }.orEmpty()
            return PlanWorkspaceData(
                points = j.optInt("points", 0),
                plans = j.optJSONArray("plans")?.objects()?.mapNotNull(AtlasPlan::fromJson).orEmpty(),
                ledger = ledgerList,
                ledgerTotalCount = ledgerList.size,
                rewards = j.optJSONArray("rewards")?.objects()?.mapNotNull(StarlightReward::fromJson).orEmpty(),
                lastSettledDate = j.s("lastSettledDate").trim(),
                vacationFromDate = j.s("vacationFromDate").trim(),
                vacationUntilDate = j.s("vacationUntilDate").trim(),
                graceUsedMonths = graceMonths,
                catchUpSummary = PlanCatchUpSummary.fromJson(j.optJSONObject("catchUpSummary"))
            )
        }
    }
}

internal data class PlanCompletionStats(
    val from: String,
    val to: String,
    val activePlanCount: Int,
    val completedCount: Int,
    val failedCount: Int,
    val excusedCount: Int,
    val graceWaivedCount: Int,
    val netStarlightDelta: Int,
    val autoCheckedCount: Int
) {
    val evaluatedCount: Int get() = completedCount + failedCount
    val completionRate: Float
        get() = if (evaluatedCount <= 0) 0f else (completedCount.toFloat() / evaluatedCount.toFloat()).coerceIn(0f, 1f)
}

internal data class PlanSettlementResult(
    val workspace: PlanWorkspaceData,
    val settledCount: Int,
    val totalDeducted: Int,
    val graceWaivedCount: Int,
    val cappedWaivedCount: Int,
    val excusedCount: Int,
    val settledTitles: List<String>,
    val summary: PlanCatchUpSummary?
)

internal data class PlanActionResult(
    val workspace: PlanWorkspaceData,
    val delta: Int,
    val message: String,
    val celebrated: Boolean = false
)

internal object PlanEngine {
    const val MAX_DAILY_BACKFILL_DAYS = 14L
    const val MAX_WEEKLY_BACKFILL_WEEKS = 4L
    const val MAX_PER_PLAN_PENALTIES_PER_SETTLE = 2
    const val MAX_TOTAL_PENALTY_PER_SETTLE = 60

    fun weekStart(date: LocalDate): LocalDate =
        date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    fun periodKey(plan: AtlasPlan, date: LocalDate): String = when (plan.kind) {
        PlanKind.ONCE -> plan.targetDate
        PlanKind.DAILY -> date.toString()
        PlanKind.WEEKLY -> weekStart(date).toString()
    }

    fun isCompletedForDate(plan: AtlasPlan, date: LocalDate): Boolean =
        periodKey(plan, date) in plan.completedPeriods

    fun isFailedForDate(plan: AtlasPlan, date: LocalDate): Boolean =
        periodKey(plan, date) in plan.failedPeriods

    fun isProtectedForDate(plan: AtlasPlan, workspace: PlanWorkspaceData, date: LocalDate): Boolean {
        val key = periodKey(plan, date)
        return key in plan.excusedPeriods ||
            key in plan.graceWaivedPeriods ||
            plan.isFrozenOn(date) ||
            workspace.isVacationActive(date)
    }

    fun weeklyCountForDate(plan: AtlasPlan, date: LocalDate): Int {
        if (plan.kind != PlanKind.WEEKLY) return if (isCompletedForDate(plan, date)) 1 else 0
        val key = periodKey(plan, date)
        return plan.weeklyProgress[key] ?: if (key in plan.completedPeriods) plan.weeklyTarget else 0
    }

    /** 校验某指标的数值是否满足计划绑定的自动打卡条件。 */
    fun matchesAutoCondition(
        plan: AtlasPlan,
        value: BigDecimal?
    ): Boolean {
        if (!plan.hasMetricLink) return false
        if (plan.autoMatchOp == PlanAutoMatchOp.ANY) return true
        if (value == null) return false
        val threshold = plan.autoMatchThreshold.trim().toBigDecimalOrNull() ?: return false
        val cmp = value.compareTo(threshold)
        return when (plan.autoMatchOp) {
            PlanAutoMatchOp.NONE -> false
            PlanAutoMatchOp.ANY -> true
            PlanAutoMatchOp.GTE -> cmp >= 0
            PlanAutoMatchOp.GT -> cmp > 0
            PlanAutoMatchOp.LTE -> cmp <= 0
            PlanAutoMatchOp.LT -> cmp < 0
        }
    }

    /**
     * 计算每日/每周计划截至 today 的当前连续达成次数。
     * 请假（excusedPeriods）与月度星盾（graceWaivedPeriods）视为保护日，跳过而不中断连胜，同时不虚增连胜数。
     */
    fun currentStreak(plan: AtlasPlan, today: LocalDate = LocalDate.now()): Int {
        val protectedSet = (plan.excusedPeriods + plan.graceWaivedPeriods).toSet()
        return when (plan.kind) {
            PlanKind.ONCE -> if (plan.completedPeriods.isNotEmpty()) 1 else 0
            PlanKind.DAILY -> {
                val done = plan.completedPeriods.toSet()
                var cursor = if (today.toString() in done) today else today.minusDays(1)
                var count = 0
                var guard = 0
                while (guard < 3650) {
                    val key = cursor.toString()
                    when {
                        key in done -> count++
                        key in protectedSet || plan.isFrozenOn(cursor) -> Unit
                        else -> break
                    }
                    cursor = cursor.minusDays(1)
                    guard++
                }
                count
            }
            PlanKind.WEEKLY -> {
                val done = plan.completedPeriods.toSet()
                val thisWeek = weekStart(today)
                var cursor = if (thisWeek.toString() in done) thisWeek else thisWeek.minusWeeks(1)
                var count = 0
                var guard = 0
                while (guard < 520) {
                    val key = cursor.toString()
                    when {
                        key in done -> count++
                        key in protectedSet || plan.isFrozenOn(cursor) -> Unit
                        else -> break
                    }
                    cursor = cursor.minusWeeks(1)
                    guard++
                }
                count
            }
        }
    }

    /**
     * 幂等且人性化的过期计划结算引擎：
     * 1. 若命中全局休假或单计划冻结期 -> 记为 EXCUSED（0 扣分，保连胜）；
     * 2. 每月首次自然漏卡 -> 自动触发「月度星盾」记为 GRACE_WAIVED（0 扣分，保连胜）；
     * 3. 连续多日未打开时，单计划本次最多扣 2 次且全应用本次总扣分封顶 60 星辉，超额记为 CAPPED_WAIVED（温和免罚）；
     * 4. 生成一份温和的「这几天小结」PlanCatchUpSummary，方便用户一键请假返还或补记完成。
     */
    fun settleExpiredPlans(
        workspace: PlanWorkspaceData,
        today: LocalDate = LocalDate.now()
    ): PlanSettlementResult {
        var balance = workspace.points
        val nextLedger = workspace.ledger.toMutableList()
        val nextGraceMonths = workspace.graceUsedMonths.toMutableSet()
        var settledCount = 0
        var totalDeducted = 0
        var graceWaivedCount = 0
        var cappedWaivedCount = 0
        var excusedCount = 0
        val settledTitles = mutableListOf<String>()
        val catchUpItems = mutableListOf<PlanCatchUpItem>()

        val nextPlans = workspace.plans.map { plan ->
            if (!plan.enabled || plan.archived) return@map plan
            val startDate = runCatching { LocalDate.parse(plan.targetDate) }.getOrNull() ?: return@map plan
            val completed = plan.completedPeriods.toMutableList()
            val failed = plan.failedPeriods.toMutableList()
            val excused = plan.excusedPeriods.toMutableList()
            val graceWaived = plan.graceWaivedPeriods.toMutableList()
            val cappedWaived = plan.cappedWaivedPeriods.toMutableList()
            val settled = plan.settledPeriods.toMutableList()
            var planPenaltiesThisRun = 0
            var changed = false

            fun isPeriodOnVacationOrFrozen(periodDate: LocalDate): Boolean {
                if (workspace.isVacationActive(periodDate) || plan.isFrozenOn(periodDate)) return true
                if (plan.kind == PlanKind.WEEKLY) {
                    // 周目标中只要该周内任意一天处于休假/请假，保护该周不扣分
                    for (offset in 0L..6L) {
                        val d = periodDate.plusDays(offset)
                        if (workspace.isVacationActive(d) || plan.isFrozenOn(d)) return true
                    }
                }
                return false
            }

            fun settleMiss(periodKey: String, periodDate: LocalDate, labelSuffix: String) {
                if (periodKey in completed || periodKey in settled || periodKey in excused ||
                    periodKey in graceWaived || periodKey in cappedWaived
                ) return
                settled.add(periodKey)
                changed = true

                // 1) 请假 / 冻结保护
                if (isPeriodOnVacationOrFrozen(periodDate)) {
                    if (periodKey !in excused) excused.add(periodKey)
                    excusedCount++
                    settledCount++
                    return
                }

                // 2) 每月首次漏卡免扣（月度星盾）
                val ymKey = periodKey.take(7)
                if (ymKey.length == 7 && ymKey !in nextGraceMonths) {
                    nextGraceMonths.add(ymKey)
                    if (periodKey !in graceWaived) graceWaived.add(periodKey)
                    graceWaivedCount++
                    settledCount++
                    settledTitles.add(plan.title)
                    nextLedger.add(
                        0,
                        StarlightEntry(
                            id = "grace:${plan.id}:$periodKey",
                            planId = plan.id,
                            title = "${plan.title}（月度星盾免扣 · $periodKey）",
                            delta = 0,
                            balanceAfter = balance,
                            reason = StarlightReason.GRACE_WAIVED,
                            periodKey = periodKey,
                            createdAt = Instant.now().toString()
                        )
                    )
                    catchUpItems.add(
                        PlanCatchUpItem(plan.id, plan.title, periodKey, PlanPeriodStatus.GRACE_WAIVED, 0)
                    )
                    return
                }

                // 3) 温和封顶：单计划本次最多扣 2 次，全局本次总扣分封顶 60 星辉
                val rawPenalty = plan.penaltyPoints.coerceAtLeast(0)
                val remainingCap = (MAX_TOTAL_PENALTY_PER_SETTLE - totalDeducted).coerceAtLeast(0)
                val hitPlanCap = planPenaltiesThisRun >= MAX_PER_PLAN_PENALTIES_PER_SETTLE
                val hitGlobalCap = rawPenalty > 0 && remainingCap <= 0
                if (hitPlanCap || hitGlobalCap) {
                    if (periodKey !in cappedWaived) cappedWaived.add(periodKey)
                    cappedWaivedCount++
                    settledCount++
                    catchUpItems.add(
                        PlanCatchUpItem(plan.id, plan.title, periodKey, PlanPeriodStatus.CAPPED_WAIVED, 0)
                    )
                    return
                }

                // 4) 常规柔和扣分（受剩余全局封顶约束）
                val appliedPenalty = if (rawPenalty > 0) minOf(rawPenalty, remainingCap) else 0
                if (periodKey !in failed) failed.add(periodKey)
                balance -= appliedPenalty
                totalDeducted += appliedPenalty
                planPenaltiesThisRun++
                settledCount++
                settledTitles.add(plan.title)
                if (appliedPenalty > 0) {
                    nextLedger.add(
                        0,
                        StarlightEntry(
                            id = "settle:${plan.id}:$periodKey",
                            planId = plan.id,
                            title = "${plan.title}（$labelSuffix）",
                            delta = -appliedPenalty,
                            balanceAfter = balance,
                            reason = StarlightReason.EXPIRED,
                            periodKey = periodKey,
                            createdAt = Instant.now().toString()
                        )
                    )
                }
                catchUpItems.add(
                    PlanCatchUpItem(plan.id, plan.title, periodKey, PlanPeriodStatus.FAILED, appliedPenalty)
                )
            }

            when (plan.kind) {
                PlanKind.ONCE -> {
                    if (startDate.isBefore(today)) {
                        settleMiss(plan.targetDate, startDate, "逾期未完成")
                    }
                }
                PlanKind.DAILY -> {
                    val earliest = maxOf(startDate, today.minusDays(MAX_DAILY_BACKFILL_DAYS))
                    var cursor = earliest
                    while (cursor.isBefore(today)) {
                        val key = cursor.toString()
                        settleMiss(key, cursor, "$key 未打卡")
                        cursor = cursor.plusDays(1)
                    }
                }
                PlanKind.WEEKLY -> {
                    val planFirstWeek = weekStart(startDate)
                    val currentWeek = weekStart(today)
                    val earliestWeek = maxOf(planFirstWeek, currentWeek.minusWeeks(MAX_WEEKLY_BACKFILL_WEEKS))
                    var cursorWeek = earliestWeek
                    while (cursorWeek.isBefore(currentWeek)) {
                        val key = cursorWeek.toString()
                        val count = plan.weeklyProgress[key] ?: 0
                        if (count < plan.weeklyTarget) {
                            settleMiss(key, cursorWeek, "$key 当周未达标 $count/${plan.weeklyTarget}")
                        }
                        cursorWeek = cursorWeek.plusWeeks(1)
                    }
                }
            }

            if (!changed) plan else plan.copy(
                completedPeriods = completed.distinct(),
                failedPeriods = failed.distinct(),
                excusedPeriods = excused.distinct(),
                graceWaivedPeriods = graceWaived.distinct(),
                cappedWaivedPeriods = cappedWaived.distinct(),
                settledPeriods = settled.distinct()
            )
        }

        val summary = if (totalDeducted > 0 || graceWaivedCount > 0 || cappedWaivedCount > 0) {
            PlanCatchUpSummary(
                generatedDate = today.toString(),
                missedTotal = catchUpItems.size,
                deductedTotal = totalDeducted,
                graceWaivedCount = graceWaivedCount,
                cappedWaivedCount = cappedWaivedCount,
                excusedCount = excusedCount,
                items = catchUpItems.sortedWith(
                    compareBy<PlanCatchUpItem> { it.status != PlanPeriodStatus.FAILED }
                        .thenByDescending { it.periodKey }
                ).take(12),
                dismissed = false
            )
        } else workspace.catchUpSummary

        val updatedWorkspace = workspace.copy(
            points = balance,
            plans = nextPlans,
            ledger = nextLedger,
            ledgerTotalCount = nextLedger.size,
            lastSettledDate = today.toString(),
            graceUsedMonths = nextGraceMonths,
            catchUpSummary = summary
        )
        return PlanSettlementResult(
            workspace = updatedWorkspace,
            settledCount = settledCount,
            totalDeducted = totalDeducted,
            graceWaivedCount = graceWaivedCount,
            cappedWaivedCount = cappedWaivedCount,
            excusedCount = excusedCount,
            settledTitles = settledTitles,
            summary = summary
        )
    }

    /** 点击打卡 / 推进周进度 / 再次点击取消今日打卡（不再截断历史流水）。 */
    fun toggleOrAdvancePlan(
        workspace: PlanWorkspaceData,
        planId: String,
        today: LocalDate = LocalDate.now()
    ): PlanActionResult {
        val idx = workspace.plans.indexOfFirst { it.id == planId }
        require(idx >= 0) { "未找到该计划" }
        val plan = workspace.plans[idx]
        val key = periodKey(plan, today)
        var balance = workspace.points
        val nextLedger = workspace.ledger.toMutableList()
        val completed = plan.completedPeriods.toMutableList()
        val failed = plan.failedPeriods.toMutableList()
        val excused = plan.excusedPeriods.toMutableList()
        val settled = plan.settledPeriods.toMutableList()
        val wp = plan.weeklyProgress.toMutableMap()

        if (plan.kind == PlanKind.WEEKLY) {
            val curCount = wp[key] ?: if (key in completed) plan.weeklyTarget else 0
            return if (key in completed) {
                completed.remove(key)
                settled.remove(key)
                wp[key] = (plan.weeklyTarget - 1).coerceAtLeast(0)
                val delta = -plan.rewardPoints
                balance += delta
                nextLedger.add(
                    0,
                    StarlightEntry(
                        id = uid(),
                        planId = plan.id,
                        title = "${plan.title}（取消本周达标）",
                        delta = delta,
                        balanceAfter = balance,
                        reason = StarlightReason.REVOKE,
                        periodKey = key
                    )
                )
                val nextPlans = workspace.plans.toMutableList().apply {
                    this[idx] = plan.copy(completedPeriods = completed, settledPeriods = settled, weeklyProgress = wp)
                }
                PlanActionResult(
                    workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger, ledgerTotalCount = nextLedger.size),
                    delta = delta,
                    message = "已取消本周达标，退回 ${plan.rewardPoints} 星辉"
                )
            } else {
                val nextCount = (curCount + 1).coerceAtMost(plan.weeklyTarget)
                wp[key] = nextCount
                var delta = 0
                var celebrated = false
                val msg: String
                if (nextCount >= plan.weeklyTarget) {
                    val refund = if (key in failed) actualPenaltyForPeriod(workspace.ledger, plan.id, key, plan.penaltyPoints) else 0
                    failed.remove(key)
                    excused.remove(key)
                    if (key !in completed) completed.add(key)
                    if (key !in settled) settled.add(key)
                    delta = plan.rewardPoints + refund
                    balance += delta
                    celebrated = true
                    nextLedger.add(
                        0,
                        StarlightEntry(
                            id = uid(),
                            planId = plan.id,
                            title = "${plan.title}（本周达标 $nextCount/${plan.weeklyTarget}）",
                            delta = delta,
                            balanceAfter = balance,
                            reason = if (refund > 0) StarlightReason.MAKEUP else StarlightReason.COMPLETE,
                            periodKey = key
                        )
                    )
                    msg = "本周目标「${plan.title}」已达标！+$delta 星辉"
                } else {
                    msg = "「${plan.title}」本周进度 $nextCount/${plan.weeklyTarget}"
                }
                val nextPlans = workspace.plans.toMutableList().apply {
                    this[idx] = plan.copy(
                        completedPeriods = completed.distinct(),
                        failedPeriods = failed,
                        excusedPeriods = excused,
                        settledPeriods = settled.distinct(),
                        weeklyProgress = wp
                    )
                }
                PlanActionResult(
                    workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger, ledgerTotalCount = nextLedger.size),
                    delta = delta,
                    message = msg,
                    celebrated = celebrated
                )
            }
        }

        return if (key in completed) {
            completed.remove(key)
            settled.remove(key)
            val delta = -plan.rewardPoints
            balance += delta
            nextLedger.add(
                0,
                StarlightEntry(
                    id = uid(),
                    planId = plan.id,
                    title = "${plan.title}（取消打卡）",
                    delta = delta,
                    balanceAfter = balance,
                    reason = StarlightReason.REVOKE,
                    periodKey = key
                )
            )
            val nextPlans = workspace.plans.toMutableList().apply {
                this[idx] = plan.copy(completedPeriods = completed, settledPeriods = settled)
            }
            PlanActionResult(
                workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger, ledgerTotalCount = nextLedger.size),
                delta = delta,
                message = "已取消完成「${plan.title}」，退回 ${plan.rewardPoints} 星辉"
            )
        } else {
            val wasFailed = key in failed
            val refund = if (wasFailed) actualPenaltyForPeriod(workspace.ledger, plan.id, key, plan.penaltyPoints) else 0
            failed.remove(key)
            excused.remove(key)
            completed.add(key)
            if (key !in settled) settled.add(key)
            val delta = plan.rewardPoints + refund
            balance += delta
            nextLedger.add(
                0,
                StarlightEntry(
                    id = uid(),
                    planId = plan.id,
                    title = if (wasFailed) "${plan.title}（改判完成并返还扣分）" else plan.title,
                    delta = delta,
                    balanceAfter = balance,
                    reason = if (wasFailed) StarlightReason.MAKEUP else StarlightReason.COMPLETE,
                    periodKey = key
                )
            )
            val nextPlans = workspace.plans.toMutableList().apply {
                this[idx] = plan.copy(
                    completedPeriods = completed.distinct(),
                    failedPeriods = failed,
                    excusedPeriods = excused,
                    settledPeriods = settled.distinct()
                )
            }
            val msg = if (wasFailed) {
                "已改判完成「${plan.title}」，返还并奖励 +$delta 星辉"
            } else {
                "完成「${plan.title}」！+$delta 星辉"
            }
            PlanActionResult(
                workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger, ledgerTotalCount = nextLedger.size),
                delta = delta,
                message = msg,
                celebrated = true
            )
        }
    }

    /** 主动标记当前周期未完成 / 放弃，立即结算扣分。 */
    fun markPlanFailed(
        workspace: PlanWorkspaceData,
        planId: String,
        today: LocalDate = LocalDate.now()
    ): PlanActionResult {
        val idx = workspace.plans.indexOfFirst { it.id == planId }
        require(idx >= 0) { "未找到该计划" }
        val plan = workspace.plans[idx]
        val key = periodKey(plan, today)
        if (key in plan.failedPeriods) {
            return PlanActionResult(workspace, 0, "「${plan.title}」本周期已记为未完成")
        }
        var balance = workspace.points
        val nextLedger = workspace.ledger.toMutableList()
        val completed = plan.completedPeriods.toMutableList()
        val failed = plan.failedPeriods.toMutableList()
        val excused = plan.excusedPeriods.toMutableList()
        val settled = plan.settledPeriods.toMutableList()

        val revokeReward = if (key in completed) plan.rewardPoints else 0
        completed.remove(key)
        excused.remove(key)
        failed.add(key)
        if (key !in settled) settled.add(key)
        val delta = -(plan.penaltyPoints + revokeReward)
        balance += delta
        if (delta != 0) {
            nextLedger.add(
                0,
                StarlightEntry(
                    id = uid(),
                    planId = plan.id,
                    title = "${plan.title}（未完成）",
                    delta = delta,
                    balanceAfter = balance,
                    reason = StarlightReason.FAIL,
                    periodKey = key
                )
            )
        }
        val nextPlans = workspace.plans.toMutableList().apply {
            this[idx] = plan.copy(
                completedPeriods = completed,
                failedPeriods = failed.distinct(),
                excusedPeriods = excused,
                settledPeriods = settled.distinct()
            )
        }
        val msg = if (delta < 0) "已将「${plan.title}」记为未完成，${delta} 星辉" else "已将「${plan.title}」记为未完成"
        return PlanActionResult(
            workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger, ledgerTotalCount = nextLedger.size),
            delta = delta,
            message = msg
        )
    }

    /** 对已扣分的逾期/漏卡周期执行「补记完成」（按实际所扣返还 + 发放完成奖励）。 */
    fun makeupFailedPeriod(
        workspace: PlanWorkspaceData,
        planId: String,
        periodKey: String
    ): PlanActionResult {
        val idx = workspace.plans.indexOfFirst { it.id == planId }
        require(idx >= 0) { "未找到该计划" }
        val plan = workspace.plans[idx]
        val wasFailed = periodKey in plan.failedPeriods
        val wasWaived = periodKey in plan.cappedWaivedPeriods || periodKey in plan.graceWaivedPeriods
        require(wasFailed || wasWaived) { "该记录无需补记" }
        val refund = if (wasFailed) actualPenaltyForPeriod(workspace.ledger, plan.id, periodKey, plan.penaltyPoints) else 0
        val failed = plan.failedPeriods.toMutableList().apply { remove(periodKey) }
        val capped = plan.cappedWaivedPeriods.toMutableList().apply { remove(periodKey) }
        val completed = (plan.completedPeriods + periodKey).distinct()
        val settled = (plan.settledPeriods + periodKey).distinct()
        val wp = plan.weeklyProgress.toMutableMap().apply {
            if (plan.kind == PlanKind.WEEKLY) this[periodKey] = plan.weeklyTarget
        }
        val delta = refund + plan.rewardPoints
        val balance = workspace.points + delta
        val nextLedger = workspace.ledger.toMutableList().apply {
            add(
                0,
                StarlightEntry(
                    id = uid(),
                    planId = plan.id,
                    title = "${plan.title}（补记 $periodKey 完成）",
                    delta = delta,
                    balanceAfter = balance,
                    reason = StarlightReason.MAKEUP,
                    periodKey = periodKey
                )
            )
        }
        val nextPlans = workspace.plans.toMutableList().apply {
            this[idx] = plan.copy(
                completedPeriods = completed,
                failedPeriods = failed,
                cappedWaivedPeriods = capped,
                settledPeriods = settled,
                weeklyProgress = wp
            )
        }
        return PlanActionResult(
            workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger, ledgerTotalCount = nextLedger.size),
            delta = delta,
            message = "已补记「${plan.title}」完成，+$delta 星辉",
            celebrated = true
        )
    }

    /** 将指定逾期/漏卡周期转为「请假豁免」（退还所扣星辉、保住连胜）。 */
    fun excuseFailedPeriod(
        workspace: PlanWorkspaceData,
        planId: String,
        periodKey: String
    ): PlanActionResult {
        val idx = workspace.plans.indexOfFirst { it.id == planId }
        require(idx >= 0) { "未找到该计划" }
        val plan = workspace.plans[idx]
        val wasFailed = periodKey in plan.failedPeriods
        val refund = if (wasFailed) actualPenaltyForPeriod(workspace.ledger, plan.id, periodKey, plan.penaltyPoints) else 0
        val failed = plan.failedPeriods.toMutableList().apply { remove(periodKey) }
        val capped = plan.cappedWaivedPeriods.toMutableList().apply { remove(periodKey) }
        val excused = (plan.excusedPeriods + periodKey).distinct()
        val settled = (plan.settledPeriods + periodKey).distinct()
        val balance = workspace.points + refund
        val nextLedger = workspace.ledger.toMutableList()
        if (refund > 0) {
            nextLedger.add(
                0,
                StarlightEntry(
                    id = uid(),
                    planId = plan.id,
                    title = "${plan.title}（$periodKey 请假返还）",
                    delta = refund,
                    balanceAfter = balance,
                    reason = StarlightReason.EXCUSE_REFUND,
                    periodKey = periodKey
                )
            )
        }
        val nextPlans = workspace.plans.toMutableList().apply {
            this[idx] = plan.copy(
                failedPeriods = failed,
                cappedWaivedPeriods = capped,
                excusedPeriods = excused,
                settledPeriods = settled
            )
        }
        val msg = if (refund > 0) "已将「${plan.title}」($periodKey) 改为请假并返还 +$refund 星辉"
            else "已将「${plan.title}」($periodKey) 记为请假，保住连胜"
        return PlanActionResult(
            workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger, ledgerTotalCount = nextLedger.size),
            delta = refund,
            message = msg
        )
    }

    /** 用星辉兑换一个用户自定义心愿奖励。 */
    fun redeemReward(
        workspace: PlanWorkspaceData,
        rewardId: String
    ): PlanActionResult {
        val idx = workspace.rewards.indexOfFirst { it.id == rewardId }
        require(idx >= 0) { "未找到该心愿奖励" }
        val reward = workspace.rewards[idx]
        require(workspace.points >= reward.costPoints) {
            "星辉不足：还差 ${reward.costPoints - workspace.points} 星辉即可兑换「${reward.title}」"
        }
        val balance = workspace.points - reward.costPoints
        val nextRewards = workspace.rewards.toMutableList().apply {
            this[idx] = reward.copy(redeemedCount = reward.redeemedCount + 1)
        }
        val nextLedger = workspace.ledger.toMutableList().apply {
            add(
                0,
                StarlightEntry(
                    id = uid(),
                    planId = reward.id,
                    title = "兑换心愿「${reward.title}」",
                    delta = -reward.costPoints,
                    balanceAfter = balance,
                    reason = StarlightReason.REDEEM
                )
            )
        }
        return PlanActionResult(
            workspace = workspace.copy(points = balance, rewards = nextRewards, ledger = nextLedger, ledgerTotalCount = nextLedger.size),
            delta = -reward.costPoints,
            message = "已兑换「${reward.title}」，消耗 ${reward.costPoints} 星辉，好好犒劳自己！",
            celebrated = true
        )
    }

    internal fun actualPenaltyForPeriod(
        ledger: List<StarlightEntry>,
        planId: String,
        periodKey: String,
        fallbackPenalty: Int
    ): Int {
        val recorded = ledger.firstOrNull {
            it.planId == planId && it.periodKey == periodKey &&
                it.reason in setOf(StarlightReason.EXPIRED, StarlightReason.FAIL) && it.delta < 0
        }
        return recorded?.let { -it.delta } ?: fallbackPenalty.coerceAtLeast(0)
    }
}

private val PHOTO_PROOF_KEYWORDS = listOf(
    "截图", "截屏", "照片", "拍照", "图片", "传图", "晒图", "发图", "凭证", "screenshot", "photo"
)

/**
 * 判断计划验收条件或标题是否明确需要图片/截图凭证，
 * 用于在计划页点击圆圈时提供「选图/拍照交给 AI 验货打卡」一键直达快道。
 */
internal fun planRequiresPhotoProof(plan: AtlasPlan): Boolean {
    val combined = "${plan.note} ${plan.title}".lowercase()
    return PHOTO_PROOF_KEYWORDS.any { combined.contains(it) }
}

/**
 * 构造发送给 AI 验货打卡的自然中文指令：明确指明目标计划、验收条件，
 * 并提醒如截图内包含其他生活数据（如睡眠、收支）一并落库。
 */
internal fun buildPlanProofPrompt(plan: AtlasPlan): String {
    val title = plan.title.trim()
    val criteria = plan.note.trim()
    return if (criteria.isNotBlank()) {
        "请根据截图核验我今天的计划「$title」（验收条件：$criteria），如已达标请直接帮我打卡加星辉；如果截图里还有其他生活数据也请一并记录。"
    } else {
        "请根据截图核验我今天的计划「$title」，如已达标请直接帮我打卡加星辉；如果截图里还有其他生活数据也请一并记录。"
    }
}
