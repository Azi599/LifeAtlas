package com.lifeatlas.app

import org.json.JSONObject
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.TemporalAdjusters
import kotlin.math.abs
import kotlin.math.roundToInt

internal val analysisPeriods = listOf("日", "周", "月", "年")
internal const val CUSTOM_PERIOD = "自定义"

internal data class AnalysisWindow(val from: LocalDate, val to: LocalDate) {
    fun months(): List<AnalysisWindow> =
        generateSequence(YearMonth.from(from)) { it.plusMonths(1) }
            .takeWhile { it.atDay(1) <= to }
            .map { AnalysisWindow(maxOf(from, it.atDay(1)), minOf(to, it.atEndOfMonth())) }.toList()
}

internal fun analysisWindow(period: String, anchor: LocalDate): AnalysisWindow {
    val from = when (period) {
        "周" -> anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        "月" -> anchor.withDayOfMonth(1)
        "年" -> anchor.withDayOfYear(1)
        else -> anchor
    }
    val to = when (period) {
        "周" -> from.plusDays(6)
        "月" -> YearMonth.from(from).atEndOfMonth()
        "年" -> anchor.withDayOfYear(anchor.lengthOfYear())
        else -> from
    }
    return AnalysisWindow(from, to)
}

/** 按自定义区间的自然天数等步长向前/向后翻页。 */
internal fun shiftCustomWindow(from: LocalDate, to: LocalDate, direction: Long): AnalysisWindow {
    val orderedFrom = if (from <= to) from else to
    val orderedTo = if (from <= to) to else from
    val spanDays = (orderedTo.toEpochDay() - orderedFrom.toEpochDay() + 1L).coerceAtLeast(1L)
    val delta = spanDays * direction
    return AnalysisWindow(orderedFrom.plusDays(delta), orderedTo.plusDays(delta))
}

/**
 * 将按自然日汇总的数值映射转换为可供 Trend 渲染的有序时间序列（按日或按月聚合，保持完整日期键）。
 * 仅保留有真实记录的桶，不伪造 0 值点；monthly=true 时使用每月 1 日作为桶日期键。
 */
internal fun buildTimedSeriesPoints(
    dailyTotals: Map<LocalDate, BigDecimal>,
    window: AnalysisWindow,
    monthly: Boolean
): List<JSONObject> {
    if (dailyTotals.isEmpty()) return emptyList()
    val filtered = dailyTotals.entries
        .filter { (d, _) -> !d.isBefore(window.from) && !d.isAfter(window.to) }
    if (filtered.isEmpty()) return emptyList()
    val grouped = if (monthly) {
        val byMonth = linkedMapOf<LocalDate, BigDecimal>()
        filtered.sortedBy { it.key }.forEach { (d, v) ->
            val bucket = d.withDayOfMonth(1)
            byMonth[bucket] = (byMonth[bucket] ?: BigDecimal.ZERO).add(v)
        }
        byMonth.entries.sortedBy { it.key }
    } else {
        filtered.sortedBy { it.key }
    }
    return grouped.map { (bucketDate, value) ->
        obj(
            "date" to bucketDate.toString(),
            "value" to value.stripTrailingZeros().toPlainString()
        )
    }
}

internal fun shouldUseMonthlyBuckets(period: String, window: AnalysisWindow): Boolean {
    val days = (window.to.toEpochDay() - window.from.toEpochDay() + 1L).coerceAtLeast(1L)
    return period == "年" || days > 95L
}

/**
 * 判断当前分析窗口是否为「尚未走完的当期」（例如周一查看本周、每月 1 号查看本月、年中查看今年）。
 * 此类窗口若直接与上一完整周期（7 天 / 30 天 / 365 天）对比会严重失真，应改为同期对比（To-Date）。
 */
internal fun isPartialCurrentWindow(
    period: String,
    window: AnalysisWindow,
    today: LocalDate = LocalDate.now()
): Boolean = period in setOf("周", "月", "年") && !today.isBefore(window.from) && today.isBefore(window.to)

/**
 * 生成某月按自然周（周一至周日）切分的日历行，用于「选择日期」与「整行选择周」弹窗。
 * 每一行严格包含 7 天（周一..周日），完整覆盖该月 1 日至月末。
 */
internal fun weeksInMonthGrid(month: YearMonth): List<List<LocalDate>> {
    val firstMonday = month.atDay(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val lastSunday = month.atEndOfMonth().with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
    val rows = mutableListOf<List<LocalDate>>()
    var cursor = firstMonday
    while (!cursor.isAfter(lastSunday)) {
        rows.add((0L..6L).map { cursor.plusDays(it) })
        cursor = cursor.plusWeeks(1)
    }
    return rows
}

/**
 * 生成规整的 12 年一页网格（如 2012..2023、2024..2035），用于「年」视图直接点选年份。
 */
internal fun yearGridStart(year: Int): Int {
    val aligned = Math.floorDiv(year - 2000, 12) * 12 + 2000
    return aligned.coerceIn(1900, 9988)
}

internal fun yearGridFor(pageStartYear: Int): List<Int> {
    val safeStart = pageStartYear.coerceIn(1900, 9988)
    return (0 until 12).map { safeStart + it }.filter { it <= 9999 }
}

internal fun isCurrentAnalysisPeriod(
    period: String,
    anchor: LocalDate,
    today: LocalDate = LocalDate.now()
): Boolean = analysisWindow(period, anchor) == analysisWindow(period, today)

internal fun previousAnalysisWindow(
    period: String,
    window: AnalysisWindow,
    today: LocalDate = LocalDate.now()
): AnalysisWindow {
    if (isPartialCurrentWindow(period, window, today)) {
        val elapsedDays = (today.toEpochDay() - window.from.toEpochDay()).coerceAtLeast(0L)
        return when (period) {
            "周" -> {
                val prevFrom = window.from.minusWeeks(1)
                AnalysisWindow(prevFrom, prevFrom.plusDays(elapsedDays))
            }
            "月" -> {
                val prevMonth = YearMonth.from(window.from).minusMonths(1)
                val prevFrom = prevMonth.atDay(1)
                val prevTo = prevFrom.plusDays(elapsedDays).coerceAtMost(prevMonth.atEndOfMonth())
                AnalysisWindow(prevFrom, prevTo)
            }
            "年" -> {
                val prevYearStart = window.from.minusYears(1).withDayOfYear(1)
                val prevYearEnd = prevYearStart.withDayOfYear(prevYearStart.lengthOfYear())
                val prevTo = prevYearStart.plusDays(elapsedDays).coerceAtMost(prevYearEnd)
                AnalysisWindow(prevYearStart, prevTo)
            }
            else -> {
                val days = (window.to.toEpochDay() - window.from.toEpochDay() + 1L).coerceAtLeast(1L)
                AnalysisWindow(window.from.minusDays(days), window.from.minusDays(1))
            }
        }
    }
    return when (period) {
        "日" -> AnalysisWindow(window.from.minusDays(1), window.to.minusDays(1))
        "周" -> AnalysisWindow(window.from.minusWeeks(1), window.to.minusWeeks(1))
        "月" -> {
            val prevMonth = YearMonth.from(window.from).minusMonths(1)
            AnalysisWindow(prevMonth.atDay(1), prevMonth.atEndOfMonth())
        }
        "年" -> {
            val prevYear = window.from.minusYears(1)
            AnalysisWindow(prevYear.withDayOfYear(1), prevYear.withDayOfYear(prevYear.lengthOfYear()))
        }
        else -> {
            val days = (window.to.toEpochDay() - window.from.toEpochDay() + 1L).coerceAtLeast(1L)
            AnalysisWindow(window.from.minusDays(days), window.from.minusDays(1))
        }
    }
}

internal fun periodComparisonPrefix(period: String, partialCurrent: Boolean = false): String = when (period) {
    "日" -> "较昨日"
    "周" -> if (partialCurrent) "较上周同期" else "较上周"
    "月" -> if (partialCurrent) "较上月同期" else "较上月"
    "年" -> if (partialCurrent) "较去年同期" else "较去年"
    CUSTOM_PERIOD -> "较前同期"
    else -> "较上期"
}

internal data class PeriodDelta(
    val label: String,
    val direction: Int
)

internal fun computePeriodDelta(
    period: String,
    current: BigDecimal?,
    previous: BigDecimal?,
    partialCurrent: Boolean = false,
    formatAbsolute: ((BigDecimal) -> String)? = null
): PeriodDelta? {
    if (current == null || previous == null) return null
    val prefix = periodComparisonPrefix(period, partialCurrent)
    val diff = current.subtract(previous)
    val eps = BigDecimal("0.0001")
    if (diff.abs() < eps) return PeriodDelta("$prefix 持平", 0)
    val dir = if (diff.signum() > 0) 1 else -1
    if (formatAbsolute != null) {
        val sign = if (dir > 0) "+" else "-"
        return PeriodDelta("$prefix $sign${formatAbsolute(diff.abs())}", dir)
    }
    val base = previous.abs()
    if (base < eps) {
        return PeriodDelta(if (dir > 0) "$prefix 新增" else "$prefix 减少", dir)
    }
    val pct = diff.divide(base, 4, RoundingMode.HALF_UP).toDouble() * 100.0
    if (!pct.isFinite()) return null
    val absPct = abs(pct)
    if (absPct < 0.5) return PeriodDelta("$prefix 持平", 0)
    val arrow = if (dir > 0) "↑" else "↓"
    val pctText = if (absPct > 999.0) ">999%" else "${absPct.roundToInt()}%"
    return PeriodDelta("$prefix $arrow$pctText", dir)
}

internal data class WeekdayRhythm(
    val weekdayMean: BigDecimal,
    val weekendMean: BigDecimal,
    val weekdayCount: Int,
    val weekendCount: Int,
    val summaryText: String,
    val badgeText: String
)

internal fun computeWeekdayRhythm(
    points: List<Pair<LocalDate, BigDecimal>>,
    formatValue: (BigDecimal) -> String
): WeekdayRhythm? {
    if (points.size < 5) return null
    val weekdays = mutableListOf<BigDecimal>()
    val weekends = mutableListOf<BigDecimal>()
    for ((day, value) in points) {
        if (day.dayOfWeek == DayOfWeek.SATURDAY || day.dayOfWeek == DayOfWeek.SUNDAY) {
            weekends.add(value)
        } else {
            weekdays.add(value)
        }
    }
    if (weekdays.isEmpty() || weekends.isEmpty()) return null
    if (weekdays.size < 2 && weekends.size < 2) return null
    val wdMean = MathEngine.mean(weekdays) ?: return null
    val weMean = MathEngine.mean(weekends) ?: return null
    val summary = "工作日均 ${formatValue(wdMean)} · 周末均 ${formatValue(weMean)}"
    val base = wdMean.abs()
    val badge = if (base >= BigDecimal("0.0001")) {
        val ratio = weMean.subtract(wdMean).divide(base, 4, RoundingMode.HALF_UP).toDouble() * 100.0
        when {
            !ratio.isFinite() || abs(ratio) < 5.0 -> "节律平稳"
            ratio > 0.0 -> "周末 +${abs(ratio).roundToInt().coerceAtMost(999)}%"
            else -> "工作日高 ${abs(ratio).roundToInt().coerceAtMost(999)}%"
        }
    } else "工作日 / 周末"
    return WeekdayRhythm(wdMean, weMean, weekdays.size, weekends.size, summary, badge)
}

data class AnalyticsViewContext(
    val viewKey: String = "",
    val title: String = "概览",
    val period: String = "周",
    val from: LocalDate? = null,
    val to: LocalDate? = null,
    val leftMetricTitle: String = "",
    val rightMetricTitle: String = "",
    val pearsonR: Double? = null,
    val lagDays: Int = 0
)

internal fun buildAnalyticsAiPrompt(ctx: AnalyticsViewContext): String {
    val range = if (ctx.from != null && ctx.to != null) {
        if (ctx.from == ctx.to) "${ctx.from}" else "${ctx.from} 至 ${ctx.to}"
    } else "近期"
    return when {
        ctx.viewKey == "starmap" && ctx.leftMetricTitle.isNotBlank() && ctx.rightMetricTitle.isNotBlank() -> {
            val alignNote = if (ctx.lagDays > 0) "（左轴提前 ${ctx.lagDays} 天对齐右轴次日）" else "（同日对齐）"
            val rNote = ctx.pearsonR?.let {
                "当前皮尔逊相关系数 r = ${BigDecimal.valueOf(it).setScale(2, RoundingMode.HALF_UP).toPlainString()}，"
            }.orEmpty()
            "我正在星图双轴关联中查看 ${range}「${ctx.leftMetricTitle}」与「${ctx.rightMetricTitle}」${alignNote}，${rNote}请结合这段时间的原始事件和我的个人长期记忆，帮我深度分析两者的真实关联原因、关键异常日期，并给出简洁实用的生活建议。"
        }
        ctx.viewKey.startsWith("metric:") && ctx.title.isNotBlank() -> {
            "我正在分析页查看 ${range}（按${ctx.period}视图）的「${ctx.title}」，请结合历史趋势、上期对比和我的个人偏好，深度解读这段时间的变化趋势、节律特点与具体可执行的优化建议。"
        }
        ctx.viewKey.startsWith("assets:") && ctx.title.isNotBlank() -> {
            "我正在分析页查看「${ctx.title}」资产构成与各账户余额，请结合我的财务记录与长期记忆，帮我复盘当前资金结构是否健康、近期主要变动原因，并给出简洁建议。"
        }
        ctx.viewKey.startsWith("view:") && ctx.title.isNotBlank() -> {
            "我正在分析页查看自定义看板「${ctx.title}」（${range}），请帮我深度解读其中的关键变化趋势，提炼最值得关注的 3 个发现与可执行建议。"
        }
        else -> {
            "我正在分析总览查看 ${range}（按${ctx.period}视图）的收支、时间分配与记录活动，请结合我的历史基线和个人长期记忆，帮我深度解读这一周期的关键变化，提炼最值得关注的 3 个发现与可执行建议。"
        }
    }
}

internal data class ChartSlice(val name: String, val value: BigDecimal, val unrecorded: Boolean = false)
internal data class ActivityGroup(val metricId: String, val title: String, val count: Long)
internal data class RecordActivity(
    val days: Map<LocalDate, Long>, val noteDays: Map<LocalDate, Long>, val groups: List<ActivityGroup>
) {
    val total get() = days.values.sum()
    val notes get() = noteDays.values.sum()
    fun series(monthly: Boolean, notesOnly: Boolean = false): List<JSONObject> {
        val source = if (notesOnly) noteDays else days
        val values = if (!monthly) source else source.entries.groupingBy { it.key.withDayOfMonth(1) }
            .fold(0L) { count, entry -> count + entry.value }
        return values.entries.sortedBy { it.key }.map { point(it.key, it.value.toBigDecimal()) }
    }
}

internal fun AtlasStore.recordActivity(window: AnalysisWindow, metricId: String? = null): RecordActivity {
    val dates = listOf(window.from.toString(), window.to.toString())
    val (metricWhere, metricArgs) = if (metricId == null) nonFoldedAutoLegSql("f") to emptyList()
        else metricFactsSql("f", metricId)
    val facts = query("""
        SELECT f.local_date day, f.metric_id, o.title, COUNT(*) total
        FROM atlas_facts f JOIN atlas_objects o ON o.id=f.metric_id
        WHERE f.deleted=0 AND o.archived=0 AND f.local_date BETWEEN ? AND ? AND $metricWhere
        GROUP BY f.local_date, f.metric_id
    """.trimIndent(), (dates + metricArgs).toTypedArray())
    val notes = if (metricId == null) query("""
        SELECT local_date day, COUNT(*) total FROM atlas_events
        WHERE source='text' AND deleted=0 AND local_date BETWEEN ? AND ? GROUP BY local_date
    """.trimIndent(), dates.toTypedArray()) else emptyList()
    val days = sortedMapOf<LocalDate, Long>()
    (facts + notes).forEach { row ->
        val day = LocalDate.parse(row.s("day"))
        days[day] = (days[day] ?: 0L) + row.optLong("total")
    }
    val noteDays = notes.associate { LocalDate.parse(it.s("day")) to it.optLong("total") }
    val groups = facts.groupBy { it.s("metric_id") }.map { (id, rows) ->
        ActivityGroup(id, rows.first().s("title"), rows.sumOf { it.optLong("total") })
    } + listOfNotNull(noteDays.values.sum().takeIf { it > 0 }?.let { ActivityGroup("", "文字记录", it) })
    return RecordActivity(days, noteDays, groups.sortedWith(compareByDescending<ActivityGroup> { it.count }.thenBy { it.title }))
}

internal fun AtlasStore.latestMetricDay(metricId: String, until: LocalDate? = null): LocalDate? {
    val (metricWhere, metricArgs) = metricFactsSql("f", metricId)
    val sql = if (until == null) {
        "SELECT f.local_date FROM atlas_facts f WHERE $metricWhere AND f.deleted=0 ORDER BY f.local_date DESC LIMIT 1"
    } else {
        "SELECT f.local_date FROM atlas_facts f WHERE $metricWhere AND f.deleted=0 AND f.local_date<=? ORDER BY f.local_date DESC LIMIT 1"
    }
    val args = if (until == null) metricArgs.toTypedArray() else (metricArgs + until.toString()).toTypedArray()
    return query(sql, args).firstOrNull()?.s("local_date")?.let(LocalDate::parse)
}

internal data class MetricAnalysisData(
    val value: BigDecimal?,
    val unit: String,
    val summary: String,
    val records: Long,
    val points: List<JSONObject> = emptyList(),
    val slices: List<ChartSlice> = emptyList(),
    val lastRecord: LocalDate? = null,
    val missingValues: Long = 0,
    val summaryUnit: String = unit,
    val countsWithoutValues: Boolean = false,
    val summaryMethod: String = "",
    val seriesMethod: String = "",
    val reason: String = "",
    val sources: List<JSONObject> = emptyList()
)

internal fun AtlasStore.metricAnalysisData(
    metricId: String, config: JSONObject, window: AnalysisWindow, monthly: Boolean,
    showCount: Boolean = false, field: JSONObject? = null
): MetricAnalysisData = synchronized(this) {
    if (field != null) return@synchronized fieldAnalysis(metricId, field, window, monthly).let {
        if (it.records == 0L) it.copy(lastRecord = latestMetricDay(metricId)) else it
    }
    if (showCount) {
        val activity = recordActivity(window, metricId)
        return@synchronized MetricAnalysisData(
            activity.total.toBigDecimal(), "条", "记录数量", activity.total, activity.series(monthly),
            lastRecord = if (activity.total == 0L) latestMetricDay(metricId) else null
        )
    }
    val defaultMethod = if (config.s("kind") == "SNAPSHOT") "LAST_SNAPSHOT" else "SUM"
    val method = config.s("aggregate", defaultMethod).takeIf { it in aggregateMethods } ?: defaultMethod
    val dailyMethod = config.s("dailyAggregate", if (config.s("kind") == "SNAPSHOT") defaultMethod else method)
        .takeIf { it in aggregateMethods } ?: defaultMethod
    val from = window.from.toString()
    val to = window.to.toString()
    val summary = aggregate(metricId, from, to, method)
    val definitionUnit = config.s("unit")
    val calculated = summary.optBoolean("derived")
    val negate = config.s("role") == "expense" && method !in setOf("COUNT", "UNION_DURATION")
    fun displayValue(value: BigDecimal?, aggregateMethod: String, inSeconds: Boolean = false): BigDecimal? {
        if (value == null) return null
        if (calculated) return value
        if (aggregateMethod == "COUNT") return value
        if (aggregateMethod == "UNION_DURATION" && inSeconds) return Units.convert(value, "秒", definitionUnit)
        return if (config.s("role") == "expense") value.negate() else value
    }
    val points = if (monthly) window.months().mapNotNull { range ->
        val bucket = aggregate(metricId, range.from.toString(), range.to.toString(), dailyMethod)
        val count = bucket.optLong("recordCount")
        val value = displayValue(bucket.s("value").toBigDecimalOrNull(), dailyMethod, inSeconds = true)
        if (value == null || count == 0L && dailyMethod == "COUNT") null else point(range.from, value, count)
    } else dailySeries(metricId, from, to, dailyMethod).map { row ->
        row.copyJson().put("value", displayValue(row.s("value").toBigDecimalOrNull(), dailyMethod)
            ?.stripTrailingZeros()?.toPlainString() ?: JSONObject.NULL)
    }
    val count = summary.optLong("recordCount")
    val missing = summary.optLong("missingCount")
    val unit = if (!calculated && dailyMethod == "COUNT") "条" else definitionUnit
    if (!calculated && points.none { it.s("value").isNotBlank() } && dailyMethod != "COUNT" && summary.s("projection") != "BALANCE") {
        val activity = recordActivity(window, metricId)
        if (activity.total > 0) return@synchronized MetricAnalysisData(activity.total.toBigDecimal(), "条", "记录数量",
            activity.total, activity.series(monthly), missingValues = missing, countsWithoutValues = true)
    }
    val label = when {
        calculated -> "关联计算"
        negate && method == "SUM" -> "净支出"
        method == "LAST_SNAPSHOT" -> "最新数值"
        else -> methodName(method)
    }
    MetricAnalysisData(
        displayValue(summary.s("value").toBigDecimalOrNull(), method, inSeconds = true),
        unit, label, count, points, lastRecord = if (count == 0L) latestMetricDay(metricId) else null,
        missingValues = missing, summaryUnit = if (!calculated && method == "COUNT") "条" else definitionUnit,
        summaryMethod = method, seriesMethod = dailyMethod, reason = summary.s("reason"),
        sources = summary.optJSONArray("sources")?.objects().orEmpty()
    )
}

private data class FieldAverage(var sum: BigDecimal = BigDecimal.ZERO, var count: Long = 0L) {
    fun add(value: BigDecimal) {
        sum += value
        count++
    }
    fun mean() = if (count == 0L) null else sum.divide(count.toBigDecimal(), MathContext.DECIMAL128)
}

private fun AtlasStore.fieldAnalysis(
    metricId: String, field: JSONObject, window: AnalysisWindow, monthly: Boolean
): MetricAnalysisData {
    val args = arrayOf(metricId, field.s("id"), window.from.toString(), window.to.toString())
    val base = """
        FROM atlas_facts f JOIN atlas_fields v ON v.fact_id=f.id
        WHERE f.metric_id=? AND v.field_id=? AND f.deleted=0
          AND f.local_date BETWEEN ? AND ? AND v.value!=''
    """.trimIndent()
    if (field.s("type") == "choice" || field.s("type") == "boolean") {
        val slices = query("SELECT v.value label, COUNT(*) total $base GROUP BY v.value ORDER BY total DESC,label", args)
            .map { category ->
                val raw = category.s("label")
                val title = if (field.s("type") != "boolean") raw else if (raw == "true") "是" else "否"
                ChartSlice(title, category.optLong("total").toBigDecimal())
            }
        val total = MathEngine.sum(slices.map { it.value })
        return MetricAnalysisData(total, "次", "字段分布", total.toLong(), slices = slices)
    }
    if (field.s("type") != "decimal") {
        val date = if (monthly) "substr(f.local_date,1,7)||'-01'" else "f.local_date"
        val counts = query("SELECT $date day, COUNT(*) total $base GROUP BY day ORDER BY day", args)
        val total = counts.sumOf { it.optLong("total") }
        return MetricAnalysisData(total.toBigDecimal(), "次", "填写次数", total, counts.map {
            point(LocalDate.parse(it.s("day")), it.optLong("total").toBigDecimal())
        })
    }
    val buckets = sortedMapOf<LocalDate, FieldAverage>()
    val total = FieldAverage()
    readableDatabase.rawQuery("SELECT f.local_date,v.value $base", args).use { cursor ->
        while (cursor.moveToNext()) {
            val value = cursor.getString(1).toBigDecimalOrNull() ?: continue
            val day = LocalDate.parse(cursor.getString(0)).let { if (monthly) it.withDayOfMonth(1) else it }
            buckets.getOrPut(day) { FieldAverage() }.add(value)
            total.add(value)
        }
    }
    return MetricAnalysisData(total.mean(), field.s("unit"), "平均值", total.count,
        buckets.mapNotNull { (date, values) -> values.mean()?.let { point(date, it, values.count) } })
}

private fun point(date: LocalDate, value: BigDecimal, count: Long? = null) =
    obj("date" to date.toString(), "value" to value.stripTrailingZeros().toPlainString(), "count" to count)
