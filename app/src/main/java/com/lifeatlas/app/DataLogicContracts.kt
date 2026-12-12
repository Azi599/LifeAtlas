package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 全应用统一数据逻辑契约与纯计算辅助：
 * - 显式资产组与账本归属常量；
 * - 提交后的数据版本与回执更新范围；
 * - 统一查询状态 ReadStatus 与防过期结果守卫；
 * - 安全数值解析与精确 BigDecimal 对比；
 * - 跨日时间拆分纯函数。
 */
internal object DataLogicContracts {
    const val TYPE_ASSET_GROUP = "ASSET_GROUP"

    const val REL_ASSET_MEMBER = "ASSET_MEMBER"
    const val REL_ACCOUNT_LEDGER = "ACCOUNT_LEDGER"
    const val REL_COMPOSITE_CARRIER = "COMPOSITE_CARRIER"

    const val PREF_DEFAULT_ACCOUNT_ID = "finance.default_account_id"
    const val PREF_DEFAULT_ACCOUNT_NAME = "finance.default_account"

    const val PREF_QUICK_RECORD_ENABLED = "quick_record.enabled"
    const val PREF_QUICK_RECORD_CUSTOMIZED = "quick_record.customized"
    const val PREF_QUICK_RECORD_SELECTED_IDS = "quick_record.selected_ids"

    val COMPOSITE_TOTAL_KEYWORDS = setOf("总资产", "总额", "资产总计", "总净资产", "净资产")
}

internal enum class ReadStatus(val wire: String) {
    OK("ok"),
    INCOMPLETE("incomplete"),
    UNCERTAIN_SAME_DAY("uncertain_same_day"),
    MISSING_ANCHOR("missing_anchor"),
    AMBIGUOUS("ambiguous"),
    ERROR("error")
}

internal data class ReadIssue(
    val code: String,
    val message: String,
    val objectId: String? = null,
    val factId: String? = null
)

/** A null receipt scope invalidates all receipts, as on import or a definition change. */
internal data class CommittedChange(val operationId: String, val datasetEpoch: Long, val receiptIds: Set<String>?)

internal data class ResolvedNumber(
    val value: BigDecimal?,
    val invalid: Boolean = false,
    val reason: String? = null
)

/**
 * 安全解析事实数值，防止单个损坏记录或缺失字段在汇总/余额计算时引发应用崩溃。
 */
internal fun safeResolveRecordValue(
    raw: BigDecimal?,
    fields: JSONObject,
    config: JSONObject
): ResolvedNumber {
    if (raw == null && !config.has("expression")) {
        return ResolvedNumber(null, invalid = false, reason = null)
    }
    return runCatching {
        val resolved = resolvedRecordValue(raw, fields, config)
        if (resolved == null) {
            ResolvedNumber(null, invalid = true, reason = "计算所需字段缺失或无效")
        } else {
            ResolvedNumber(resolved, invalid = false, reason = null)
        }
    }.getOrElse { err ->
        ResolvedNumber(null, invalid = true, reason = err.message ?: "数值解析失败")
    }
}

/**
 * 精确十进制金额等价对比，替代 SQL 中的 REAL 浮点乘法舍入比较。
 */
internal fun isExactDecimalEqual(left: String?, right: String?): Boolean {
    if (left.isNullOrBlank() && right.isNullOrBlank()) return true
    val a = left?.trim()?.toBigDecimalOrNull() ?: return false
    val b = right?.trim()?.toBigDecimalOrNull() ?: return false
    return a.compareTo(b) == 0
}

internal fun isMetricCompositeCarrier(metric: JSONObject, explicitCarrierIds: Set<String> = emptySet()): Boolean {
    val id = metric.s("id")
    if (id in explicitCarrierIds) return true
    val cfg = runCatching { JSONObject(metric.s("config", "{}")) }.getOrNull() ?: return false
    if (cfg.s("compositeGroupId").isNotBlank()) return true
    return cfg.optBoolean("isCompositeGroup")
}

internal fun isAmbiguousCompositeCandidateTitle(title: String): Boolean {
    val normalized = title.trim()
    return normalized in DataLogicContracts.COMPOSITE_TOTAL_KEYWORDS ||
        normalized.endsWith("总资产") ||
        normalized.endsWith("资产总计")
}

internal enum class TimeCaliber(val wire: String) {
    FULL_INTERVAL("full_interval"),
    SLEEP_START_DAY("sleep_start_day"),
    CALENDAR_DAY_SPLIT("calendar_day_split"),
    CALENDAR_DAY_UNION("calendar_day_union"),
    DECLARED_DURATION_ONLY("declared_duration_only")
}

/**
 * 将明确的起止时刻按指定时区的自然日边界精确切分（仅在起止时间完整合法时切分；纯时长不得猜测拆分）。
 */
internal fun splitInstantByCalendarDate(
    start: Instant,
    end: Instant,
    zone: ZoneId
): List<Triple<LocalDate, Instant, Instant>> {
    if (!end.isAfter(start)) return emptyList()
    val result = mutableListOf<Triple<LocalDate, Instant, Instant>>()
    var cursor = start
    while (cursor.isBefore(end)) {
        val day = cursor.atZone(zone).toLocalDate()
        val nextMidnight = day.plusDays(1).atStartOfDay(zone).toInstant()
        val sliceEnd = if (end.isBefore(nextMidnight)) end else nextMidnight
        if (sliceEnd.isAfter(cursor)) {
            result.add(Triple(day, cursor, sliceEnd))
        }
        cursor = sliceEnd
    }
    return result
}

internal fun intervalDurationSeconds(start: Instant, end: Instant): Long =
    Duration.between(start, end).seconds.coerceAtLeast(0L)
