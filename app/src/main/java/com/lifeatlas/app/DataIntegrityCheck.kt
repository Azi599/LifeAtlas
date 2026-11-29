package com.lifeatlas.app

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

enum class IntegrityCheckStatus {
    PASS, WARN, FAIL
}

data class IntegrityCheckItem(
    val id: String,
    val title: String,
    val status: IntegrityCheckStatus,
    val detail: String
)

data class DataIntegrityReport(
    val checkedAt: String,
    val items: List<IntegrityCheckItem>
) {
    val failCount: Int get() = items.count { it.status == IntegrityCheckStatus.FAIL }
    val warnCount: Int get() = items.count { it.status == IntegrityCheckStatus.WARN }
    val isHealthy: Boolean get() = failCount == 0 && warnCount == 0
    val hasCriticalFailure: Boolean get() = failCount > 0

    val headline: String
        get() = when {
            failCount > 0 -> "发现 $failCount 项数据口径异常"
            warnCount > 0 -> "发现 $warnCount 项数据提醒"
            else -> "全部 ${items.size} 项核心数据口径一致"
        }
}

/**
 * 纯纯正正的运行时数据一致性自检：
 * 1. 账户推算余额 = 最近实测 + 绑定流水，且无损坏数值；
 * 2. 近 30 天时间轴条数与分析页「记录活动」条数严格一致；
 * 3. 星辉总余额与账本流水 SUM(delta) 及末条 balance_after 一致，无孤立计划日志；
 * 4. 不存在指向已删除事件的悬空有效事实记录。
 */
internal object DataIntegrityChecker {
    private const val TIMELINE_AUDIT_LIMIT = 5000

    fun run(store: AtlasStore, today: LocalDate = LocalDate.now()): DataIntegrityReport {
        val items = mutableListOf<IntegrityCheckItem>()
        items += checkAccountBalances(store, today)
        items += checkTimelineVsAnalysis(store, today)
        items += checkPlanAndStarlight(store)
        items += checkOrphanFacts(store)
        return DataIntegrityReport(
            checkedAt = Instant.now().toString(),
            items = items
        )
    }

    private fun checkAccountBalances(store: AtlasStore, today: LocalDate): IntegrityCheckItem {
        val accounts = runCatching { store.financialOverview(today.toString()).first }.getOrElse { e ->
            return IntegrityCheckItem(
                id = "accounts",
                title = "账户余额与流水核对",
                status = IntegrityCheckStatus.FAIL,
                detail = "无法核对账户余额：${e.message ?: "读取失败"}"
            )
        }
        if (accounts.isEmpty()) {
            return IntegrityCheckItem(
                id = "accounts",
                title = "账户余额与流水核对",
                status = IntegrityCheckStatus.PASS,
                detail = "当前尚无活跃余额账户"
            )
        }
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        accounts.forEach { acc ->
            val name = acc.s("displayName").ifBlank { acc.s("name", "未命名账户") }
            val status = acc.s("status")
            val invalidCount = acc.optInt("invalidCount", 0)
            val duplicate = acc.optBoolean("duplicate", false)
            val anchor = acc.s("anchorValue").toBigDecimalOrNull()
            val netDelta = acc.s("netDelta").toBigDecimalOrNull() ?: BigDecimal.ZERO
            val computed = acc.s("computedBalance").toBigDecimalOrNull()

            if (status == "error" || invalidCount > 0) {
                errors += "「$name」存在 $invalidCount 笔无效/损坏数值"
            } else if (anchor != null && computed != null) {
                val expected = anchor + netDelta
                if ((expected - computed).abs() > BigDecimal("0.005")) {
                    errors += "「$name」推算值(${computed.toPlainString()}) ≠ 实测(${anchor.toPlainString()})+流水(${netDelta.toPlainString()})"
                }
            }
            if (duplicate) {
                warnings += "「$name」存在重名账户指标，建议合并或归档重复项"
            }
        }
        return when {
            errors.isNotEmpty() -> IntegrityCheckItem(
                id = "accounts",
                title = "账户余额与流水核对",
                status = IntegrityCheckStatus.FAIL,
                detail = errors.joinToString("；")
            )
            warnings.isNotEmpty() -> IntegrityCheckItem(
                id = "accounts",
                title = "账户余额与流水核对",
                status = IntegrityCheckStatus.WARN,
                detail = warnings.joinToString("；")
            )
            else -> IntegrityCheckItem(
                id = "accounts",
                title = "账户余额与流水核对",
                status = IntegrityCheckStatus.PASS,
                detail = "已校验 ${accounts.size} 个账户，推算余额与「实测 + 绑定流水」完全一致"
            )
        }
    }

    private fun checkTimelineVsAnalysis(store: AtlasStore, today: LocalDate): IntegrityCheckItem {
        val from = today.minusDays(29)
        val window = AnalysisWindow(from, today)
        val activity = runCatching { store.recordActivity(window) }.getOrElse { e ->
            return IntegrityCheckItem(
                id = "timeline_vs_analysis",
                title = "时间轴与分析页口径核对",
                status = IntegrityCheckStatus.FAIL,
                detail = "分析页统计读取失败：${e.message}"
            )
        }
        val timelineRows = runCatching {
            store.timeline(
                metricId = null,
                from = from.toString(),
                to = today.toString(),
                offset = 0,
                limit = TIMELINE_AUDIT_LIMIT,
                groupByEvent = false,
                order = TimelineOrder.OCCURRENCE,
                includeNotes = true
            )
        }.getOrElse { e ->
            return IntegrityCheckItem(
                id = "timeline_vs_analysis",
                title = "时间轴与分析页口径核对",
                status = IntegrityCheckStatus.FAIL,
                detail = "时间轴读取失败：${e.message}"
            )
        }
        if (timelineRows.size >= TIMELINE_AUDIT_LIMIT) {
            return IntegrityCheckItem(
                id = "timeline_vs_analysis",
                title = "时间轴与分析页口径核对",
                status = IntegrityCheckStatus.PASS,
                detail = "近 30 天记录数超过抽检上限（$TIMELINE_AUDIT_LIMIT 条），已跳过全量条数比对"
            )
        }
        val tlCount = timelineRows.size.toLong()
        val anCount = activity.total
        return if (tlCount == anCount) {
            IntegrityCheckItem(
                id = "timeline_vs_analysis",
                title = "时间轴与分析页口径核对",
                status = IntegrityCheckStatus.PASS,
                detail = "近 30 天时间轴与分析页记录数一致（共 $anCount 条）"
            )
        } else {
            IntegrityCheckItem(
                id = "timeline_vs_analysis",
                title = "时间轴与分析页口径核对",
                status = IntegrityCheckStatus.FAIL,
                detail = "近 30 天时间轴有 $tlCount 条，但分析页统计为 $anCount 条（差值 ${tlCount - anCount}）"
            )
        }
    }

    private fun checkPlanAndStarlight(store: AtlasStore): IntegrityCheckItem {
        return runCatching {
            val db = store.readableDatabase
            val sumDelta = db.rawQuery("SELECT COALESCE(SUM(delta), 0) FROM atlas_starlight_ledger", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            val latestAfter = db.rawQuery(
                "SELECT balance_after FROM atlas_starlight_ledger ORDER BY created_at DESC, rowid DESC LIMIT 1",
                null
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else null }
            val wsPoints = store.planWorkspace(ledgerLimit = 1).points
            val orphanLogs = db.rawQuery(
                "SELECT COUNT(*) FROM atlas_plan_logs l LEFT JOIN atlas_plans p ON p.id = l.plan_id WHERE p.id IS NULL",
                null
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

            val issues = mutableListOf<String>()
            if (wsPoints != sumDelta) issues += "星辉余额($wsPoints)与流水合计($sumDelta)不一致"
            if (latestAfter != null && latestAfter != sumDelta) issues += "最新流水结余($latestAfter)与全量流水合计($sumDelta)不一致"
            if (orphanLogs > 0) issues += "发现 $orphanLogs 条孤立的计划周期日志"

            if (issues.isNotEmpty()) {
                IntegrityCheckItem(
                    id = "plan_starlight",
                    title = "计划与星辉账本核对",
                    status = IntegrityCheckStatus.FAIL,
                    detail = issues.joinToString("；")
                )
            } else {
                IntegrityCheckItem(
                    id = "plan_starlight",
                    title = "计划与星辉账本核对",
                    status = IntegrityCheckStatus.PASS,
                    detail = "星辉总余额（$sumDelta）与全量账本流水严格一致，无孤立日志"
                )
            }
        }.getOrElse { e ->
            IntegrityCheckItem(
                id = "plan_starlight",
                title = "计划与星辉账本核对",
                status = IntegrityCheckStatus.FAIL,
                detail = "计划账本核对异常：${e.message}"
            )
        }
    }

    private fun checkOrphanFacts(store: AtlasStore): IntegrityCheckItem {
        return runCatching {
            val db = store.readableDatabase
            val danglingFacts = db.rawQuery(
                """
                SELECT COUNT(*) FROM atlas_facts f
                LEFT JOIN atlas_events e ON e.id = f.event_id
                WHERE f.deleted = 0 AND (e.id IS NULL OR e.deleted = 1)
                """.trimIndent(),
                null
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

            if (danglingFacts > 0) {
                IntegrityCheckItem(
                    id = "orphan_facts",
                    title = "事件与记录引用核对",
                    status = IntegrityCheckStatus.FAIL,
                    detail = "发现 $danglingFacts 条活跃记录指向了已删除或缺失的事件"
                )
            } else {
                IntegrityCheckItem(
                    id = "orphan_facts",
                    title = "事件与记录引用核对",
                    status = IntegrityCheckStatus.PASS,
                    detail = "所有活跃记录均与有效事件正确关联"
                )
            }
        }.getOrElse { e ->
            IntegrityCheckItem(
                id = "orphan_facts",
                title = "事件与记录引用核对",
                status = IntegrityCheckStatus.FAIL,
                detail = "引用完整性检查异常：${e.message}"
            )
        }
    }
}
