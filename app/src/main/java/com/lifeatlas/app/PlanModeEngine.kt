package com.lifeatlas.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

internal const val PREF_PLAN_WORKSPACE = "atlas.plan_workspace_v1"

enum class PlanKind(val id: String, val label: String, val badge: String, val description: String) {
    ONCE("once", "单次计划", "单次", "设定截止日期，按期完成加星辉，逾期未完成自动扣星辉"),
    DAILY("daily", "每日计划", "每日", "每天打卡累积连胜，当日未完成次日自动扣星辉"),
    WEEKLY("weekly", "每周目标", "每周", "每周达成目标次数即加星辉，跨周未达标自动扣星辉");

    companion object {
        fun fromId(raw: String?): PlanKind =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: ONCE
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
) {
    val progress: Float
        get() {
            val next = nextPoints ?: return 1f
            val span = (next - minPoints).coerceAtLeast(1)
            return ((0f).coerceAtLeast(1f))
        }
}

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
    val completedPeriods: List<String> = emptyList(),
    val failedPeriods: List<String> = emptyList(),
    val weeklyProgress: Map<String, Int> = emptyMap(),
    val settledPeriods: List<String> = emptyList()
) {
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
        "completedPeriods" to JSONArray(completedPeriods),
        "failedPeriods" to JSONArray(failedPeriods),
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
                completedPeriods = strList("completedPeriods"),
                failedPeriods = strList("failedPeriods"),
                weeklyProgress = wp,
                settledPeriods = strList("settledPeriods")
            )
        }
    }
}

enum class StarlightReason(val id: String, val label: String) {
    COMPLETE("complete", "完成计划"),
    FAIL("fail", "未完成扣分"),
    EXPIRED("expired", "逾期自动扣分"),
    REVOKE("revoke", "取消打卡"),
    MAKEUP("makeup", "补记完成返还"),
    REDEEM("redeem", "心愿兑换"),
    ADJUST("adjust", "手动校准");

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

data class PlanWorkspaceData(
    val points: Int = 0,
    val plans: List<AtlasPlan> = emptyList(),
    val ledger: List<StarlightEntry> = emptyList(),
    val rewards: List<StarlightReward> = emptyList(),
    val lastSettledDate: String = ""
) {
    fun toJson(): JSONObject = obj(
        "points" to points,
        "plans" to JSONArray(plans.map { it.toJson() }),
        "ledger" to JSONArray(ledger.take(180).map { it.toJson() }),
        "rewards" to JSONArray(rewards.map { it.toJson() }),
        "lastSettledDate" to lastSettledDate
    )

    companion object {
        fun fromJson(raw: String?): PlanWorkspaceData {
            if (raw.isNullOrBlank()) return PlanWorkspaceData()
            val j = runCatching { JSONObject(raw) }.getOrNull() ?: return PlanWorkspaceData()
            return PlanWorkspaceData(
                points = j.optInt("points", 0),
                plans = j.optJSONArray("plans")?.objects()?.mapNotNull(AtlasPlan::fromJson).orEmpty(),
                ledger = j.optJSONArray("ledger")?.objects()?.mapNotNull(StarlightEntry::fromJson).orEmpty(),
                rewards = j.optJSONArray("rewards")?.objects()?.mapNotNull(StarlightReward::fromJson).orEmpty(),
                lastSettledDate = j.s("lastSettledDate").trim()
            )
        }
    }
}

internal data class PlanSettlementResult(
    val workspace: PlanWorkspaceData,
    val settledCount: Int,
    val totalDeducted: Int,
    val settledTitles: List<String>
)

internal data class PlanActionResult(
    val workspace: PlanWorkspaceData,
    val delta: Int,
    val message: String,
    val celebrated: Boolean = false
)

internal object PlanEngine {
    private const val MAX_DAILY_BACKFILL_DAYS = 14L
    private const val MAX_WEEKLY_BACKFILL_WEEKS = 4L

    fun weekStart(date: LocalDate): LocalDate =
        date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    fun periodKey(plan: AtlasPlan, date: LocalDate): String = when (plan.kind) {
        PlanKind.ONCE -> plan.targetDate
        PlanKind.DAILY -> date.toString()
        PlanKind.WEEKLY -> weekStart(date).toString()
    }

    fun isCompletedForDate(plan: AtlasPlan, date: LocalDate): Boolean {
        val key = periodKey(plan, date)
        return key in plan.completedPeriods
    }

    fun isFailedForDate(plan: AtlasPlan, date: LocalDate): Boolean {
        val key = periodKey(plan, date)
        return key in plan.failedPeriods
    }

    fun weeklyCountForDate(plan: AtlasPlan, date: LocalDate): Int {
        if (plan.kind != PlanKind.WEEKLY) return if (isCompletedForDate(plan, date)) 1 else 0
        val key = periodKey(plan, date)
        return plan.weeklyProgress[key] ?: if (key in plan.completedPeriods) plan.weeklyTarget else 0
    }

    /** 计算每日/每周计划截至 today 的当前连续达成次数。 */
    fun currentStreak(plan: AtlasPlan, today: LocalDate = LocalDate.now()): Int {
        return when (plan.kind) {
            PlanKind.ONCE -> if (plan.completedPeriods.isNotEmpty()) 1 else 0
            PlanKind.DAILY -> {
                val done = plan.completedPeriods.toSet()
                var cursor = if (today.toString() in done) today else today.minusDays(1)
                var count = 0
                while (cursor.toString() in done && count < 3650) {
                    count++
                    cursor = cursor.minusDays(1)
                }
                count
            }
            PlanKind.WEEKLY -> {
                val done = plan.completedPeriods.toSet()
                val thisWeek = weekStart(today)
                var cursor = if (thisWeek.toString() in done) thisWeek else thisWeek.minusWeeks(1)
                var count = 0
                while (cursor.toString() in done && count < 520) {
                    count++
                    cursor = cursor.minusWeeks(1)
                }
                count
            }
        }
    }

    /**
     * 幂等自动结算已过期的未完成计划（仅针对严格早于当前周期且从未结算过的周期键）：
     * - ONCE：targetDate < today 且未完成未结算 -> 扣除 penaltyPoints；
     * - DAILY：最多回溯 14 天内的未完成未结算日期（>= targetDate 且 < today）-> 逐日扣 penaltyPoints；
     * - WEEKLY：最多回溯 4 个已结束自然周（weekStart >= weekStart(targetDate) 且 weekEnd < today）-> 未达标扣 penaltyPoints。
     */
    fun settleExpiredPlans(
        workspace: PlanWorkspaceData,
        today: LocalDate = LocalDate.now()
    ): PlanSettlementResult {
        var balance = workspace.points
        val nextLedger = workspace.ledger.toMutableList()
        var settledCount = 0
        var totalDeducted = 0
        val settledTitles = mutableListOf<String>()

        val nextPlans = workspace.plans.map { plan ->
            if (!plan.enabled || plan.archived) return@map plan
            val startDate = runCatching { LocalDate.parse(plan.targetDate) }.getOrNull() ?: return@map plan
            val completed = plan.completedPeriods.toMutableList()
            val failed = plan.failedPeriods.toMutableList()
            val settled = plan.settledPeriods.toMutableList()
            var changed = false

            fun settleMiss(periodKey: String, labelSuffix: String) {
                if (periodKey in completed || periodKey in settled) return
                settled.add(periodKey)
                if (periodKey !in failed) failed.add(periodKey)
                val penalty = plan.penaltyPoints.coerceAtLeast(0)
                balance -= penalty
                totalDeducted += penalty
                settledCount++
                settledTitles.add(plan.title)
                if (penalty > 0) {
                    nextLedger.add(
                        0,
                        StarlightEntry(
                            id = "settle:${plan.id}:$periodKey",
                            planId = plan.id,
                            title = "${plan.title}（$labelSuffix）",
                            delta = -penalty,
                            balanceAfter = balance,
                            reason = StarlightReason.EXPIRED,
                            periodKey = periodKey,
                            createdAt = Instant.now().toString()
                        )
                    )
                }
                changed = true
            }

            when (plan.kind) {
                PlanKind.ONCE -> {
                    if (startDate.isBefore(today)) {
                        settleMiss(plan.targetDate, "逾期未完成")
                    }
                }
                PlanKind.DAILY -> {
                    val earliest = maxOf(startDate, today.minusDays(MAX_DAILY_BACKFILL_DAYS))
                    var cursor = earliest
                    while (cursor.isBefore(today)) {
                        val key = cursor.toString()
                        settleMiss(key, "$key 未打卡")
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
                            settleMiss(key, "$key 当周未达标 $count/${plan.weeklyTarget}")
                        }
                        cursorWeek = cursorWeek.plusWeeks(1)
                    }
                }
            }

            if (!changed) plan else plan.copy(
                completedPeriods = completed.distinct().takeLast(120),
                failedPeriods = failed.distinct().takeLast(60),
                settledPeriods = settled.distinct().takeLast(160)
            )
        }

        val updatedWorkspace = workspace.copy(
            points = balance,
            plans = nextPlans,
            ledger = nextLedger.take(180),
            lastSettledDate = today.toString()
        )
        return PlanSettlementResult(updatedWorkspace, settledCount, totalDeducted, settledTitles)
    }

    /**
     * 点击打卡 / 推进周进度 / 再次点击取消今日打卡：
     * - ONCE / DAILY：未完成 -> 完成并发放 +rewardPoints（若当期先前标为失败，一并返还扣分）；已完成 -> 撤销并原路退回 -rewardPoints；
     * - WEEKLY：未达标 -> 进度 +1，达到 weeklyTarget 瞬间发放 +rewardPoints；已达标再点 -> 进度 -1 并退回 -rewardPoints。
     */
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
        val settled = plan.settledPeriods.toMutableList()
        val wp = plan.weeklyProgress.toMutableMap()

        if (plan.kind == PlanKind.WEEKLY) {
            val curCount = wp[key] ?: if (key in completed) plan.weeklyTarget else 0
            return if (key in completed) {
                // 取消达标状态，进度退 1 并退回本次完成加分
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
                    this[idx] = plan.copy(
                        completedPeriods = completed,
                        settledPeriods = settled,
                        weeklyProgress = wp
                    )
                }
                PlanActionResult(
                    workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger.take(180)),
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
                    val refund = if (key in failed) plan.penaltyPoints else 0
                    failed.remove(key)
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
                        settledPeriods = settled.distinct(),
                        weeklyProgress = wp
                    )
                }
                PlanActionResult(
                    workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger.take(180)),
                    delta = delta,
                    message = msg,
                    celebrated = celebrated
                )
            }
        }

        // ONCE 或 DAILY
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
                workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger.take(180)),
                delta = delta,
                message = "已取消完成「${plan.title}」，退回 ${plan.rewardPoints} 星辉"
            )
        } else {
            val wasFailed = key in failed
            val refund = if (wasFailed) plan.penaltyPoints else 0
            failed.remove(key)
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
                    completedPeriods = completed.distinct().takeLast(120),
                    failedPeriods = failed,
                    settledPeriods = settled.distinct().takeLast(160)
                )
            }
            val msg = if (wasFailed) {
                "已改判完成「${plan.title}」，返还并奖励 +$delta 星辉"
            } else {
                "完成「${plan.title}」！+$delta 星辉"
            }
            PlanActionResult(
                workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger.take(180)),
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
        val settled = plan.settledPeriods.toMutableList()

        val revokeReward = if (key in completed) plan.rewardPoints else 0
        completed.remove(key)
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
                failedPeriods = failed.distinct().takeLast(60),
                settledPeriods = settled.distinct().takeLast(160)
            )
        }
        val msg = if (delta < 0) "已将「${plan.title}」记为未完成，${delta} 星辉" else "已将「${plan.title}」记为未完成"
        return PlanActionResult(
            workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger.take(180)),
            delta = delta,
            message = msg
        )
    }

    /** 对已自动扣分的逾期/漏卡周期执行「补记完成」（冲正扣分 + 发放完成奖励）。 */
    fun makeupFailedPeriod(
        workspace: PlanWorkspaceData,
        planId: String,
        periodKey: String
    ): PlanActionResult {
        val idx = workspace.plans.indexOfFirst { it.id == planId }
        require(idx >= 0) { "未找到该计划" }
        val plan = workspace.plans[idx]
        require(periodKey in plan.failedPeriods) { "该记录无需补记" }
        val failed = plan.failedPeriods.toMutableList().apply { remove(periodKey) }
        val completed = (plan.completedPeriods + periodKey).distinct().takeLast(120)
        val settled = (plan.settledPeriods + periodKey).distinct().takeLast(160)
        val wp = plan.weeklyProgress.toMutableMap().apply {
            if (plan.kind == PlanKind.WEEKLY) this[periodKey] = plan.weeklyTarget
        }
        val delta = plan.penaltyPoints + plan.rewardPoints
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
                settledPeriods = settled,
                weeklyProgress = wp
            )
        }
        return PlanActionResult(
            workspace = workspace.copy(points = balance, plans = nextPlans, ledger = nextLedger.take(180)),
            delta = delta,
            message = "已补记「${plan.title}」完成，返还并奖励 +$delta 星辉",
            celebrated = true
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
            workspace = workspace.copy(points = balance, rewards = nextRewards, ledger = nextLedger.take(180)),
            delta = -reward.costPoints,
            message = "已兑换「${reward.title}」，消耗 ${reward.costPoints} 星辉，好好犒劳自己！",
            celebrated = true
        )
    }
}

internal fun AtlasStore.planWorkspace(): PlanWorkspaceData =
    PlanWorkspaceData.fromJson(preference(PREF_PLAN_WORKSPACE))

internal fun AtlasStore.savePlanWorkspaceDirect(data: PlanWorkspaceData) = readDataset {
    val db = writableDatabase
    db.beginTransaction()
    try {
        val values = ContentValues().apply {
            put("id", PREF_PLAN_WORKSPACE)
            put("key", PREF_PLAN_WORKSPACE)
            put("value", data.toJson().toString())
            put("label", "计划与星辉积分")
            put("updated_at", now())
        }
        db.insertWithOnConflict("atlas_preferences", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        val nextEpoch = AtlasMigration.bumpPersistedEpoch(db, currentEpoch() + 1L)
        db.setTransactionSuccessful()
        publishCommit(CommittedChange(uid(), nextEpoch, receiptIds = null))
    } finally {
        db.endTransaction()
    }
}
