package com.lifeatlas.app

import org.json.JSONObject
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TreeMap

internal data class TimeComposition(
    val timed: Map<String, BigDecimal>,
    val untimed: Map<String, BigDecimal>
)

internal fun timeCompositionBasisNote(): String =
    "按自然日分段计算实际占用。重叠时间只计一次，睡眠指标按入睡日计整段。"

private data class AllocationInput(
    val metricId: String,
    val title: String,
    val parentTitle: String,
    val span: RecordedSpan?,
    val declaredSeconds: BigDecimal? = null,
    val localDate: LocalDate? = null
)

private fun AtlasStore.allocationInputs(
    from: LocalDate?, to: LocalDate?, zone: ZoneId,
    metricIds: List<String> = emptyList(), recordIds: List<String> = emptyList()
): List<AllocationInput> {
    val lower = from?.atStartOfDay(zone)?.toInstant()
    val upper = to?.plusDays(1)?.atStartOfDay(zone)?.toInstant()
    val startDate = from?.toString() ?: "0001-01-01"
    val endDate = to?.toString() ?: "9999-12-31"
    val filters = mutableListOf("f.deleted=0", "f.kind='ALLOCATION'", "o.archived=0")
    val args = mutableListOf<String>()
    fun filter(column: String, ids: List<String>) {
        if (ids.isEmpty()) return
        filters += "$column IN (${ids.joinToString(",") { "?" }})"
        args += ids
    }
    filter("f.id", recordIds)
    filter("f.metric_id", metricIds)
    if (lower != null && upper != null) {
        filters += "(f.local_date BETWEEN ? AND ? OR (f.start_at<? AND f.end_at>?))"
        args += listOf(startDate, endDate, upper.plusSeconds(86400).toString(), lower.minusSeconds(86400).toString())
    }
    val rows = query("""
        SELECT f.metric_id, o.title, p.title parent_title, o.config, f.value, f.fields_json,
               f.local_date, f.start_at, f.end_at
        FROM atlas_facts f JOIN atlas_objects o ON o.id=f.metric_id
        LEFT JOIN atlas_objects p ON p.id=o.parent_id
        WHERE ${filters.joinToString(" AND ")}
    """.trimIndent(), args.toTypedArray())
    return buildList {
        for (row in rows) {
            val id = row.s("metric_id")
            val title = row.s("title")
            val parent = row.s("parent_title")
            val rowDay = runCatching { LocalDate.parse(row.s("local_date")) }.getOrNull()
            val span = recordedSpan(row.s("start_at"), row.s("end_at"))
            if (span != null) {
                span.clip(lower, upper)?.let { add(AllocationInput(id, title, parent, it, localDate = rowDay)) }
            } else if (row.s("local_date") in startDate..endDate) {
                val config = JSONObject(row.s("config"))
                val value = safeResolveRecordValue(row.s("value").toBigDecimalOrNull(),
                    JSONObject(row.s("fields_json")), config).value
                val unit = config.s("unit")
                val duration = value?.takeIf { it.signum() >= 0 && Units.isTime(unit) }
                    ?.let { Units.convert(it, unit, "秒") }
                add(AllocationInput(id, title, parent, null, duration, localDate = rowDay))
            }
        }
        if (recordIds.isEmpty()) {
            val selected = if (metricIds.isEmpty()) "" else "AND t.metric_id IN (${metricIds.joinToString(",") { "?" }})"
            val timers = query("""
                SELECT t.*, o.title, p.title parent_title
                FROM atlas_timers t JOIN atlas_objects o ON o.id=t.metric_id
                LEFT JOIN atlas_objects p ON p.id=o.parent_id
                WHERE t.state!='STOPPED' AND o.archived=0 $selected
            """.trimIndent(), metricIds.toTypedArray())
            for (timer in timers) {
                for ((start, end) in timerIntervals(timer, appContext)) {
                    RecordedSpan(start, end).clip(lower, upper)?.let { span ->
                        add(AllocationInput(timer.s("metric_id"), timer.s("title"), timer.s("parent_title"), span))
                    }
                }
            }
        }
    }
}

internal fun AtlasStore.timeComposition(from: LocalDate, to: LocalDate, zone: ZoneId = ZoneId.systemDefault()): TimeComposition =
    synchronized(this) {
        require(from <= to) { "日期范围无效" }
        val input = allocationInputs(from, to, zone)
        val definitions = input.distinctBy { it.metricId }
        val duplicates = definitions.groupingBy { it.title }.eachCount()
        val candidateLabels = definitions.associate { row ->
            row.metricId to if (duplicates.getValue(row.title) > 1 && row.parentTitle.isNotBlank())
                "${row.parentTitle} · ${row.title}" else row.title
        }
        val labelCounts = candidateLabels.values.groupingBy { it }.eachCount()
        val labels = candidateLabels.mapValues { (id, title) ->
            if (labelCounts.getValue(title) > 1 || title == "重叠活动") "$title (${id.take(6)})" else title
        }
        val boundaries = TreeMap<Instant, MutableMap<String, Int>>()
        val untimed = linkedMapOf<String, BigDecimal>()
        for (row in input) {
            val span = row.span
            if (span != null) {
                boundaries.getOrPut(span.start) { mutableMapOf() }.merge(row.metricId, 1, Int::plus)
                boundaries.getOrPut(span.end) { mutableMapOf() }.merge(row.metricId, -1, Int::plus)
            } else if (row.declaredSeconds != null) {
                untimed.merge(labels.getValue(row.metricId), row.declaredSeconds, BigDecimal::add)
            }
        }
        val active = mutableMapOf<String, Int>()
        val timed = linkedMapOf<String, BigDecimal>()
        var previous = from.atStartOfDay(zone).toInstant()
        for ((instant, changes) in boundaries) {
            if (active.isNotEmpty() && instant > previous) {
                val label = active.keys.singleOrNull()?.let(labels::getValue) ?: "重叠活动"
                timed.merge(label, secondsBetween(previous, instant), BigDecimal::add)
            }
            for ((id, change) in changes) {
                val count = (active[id] ?: 0) + change
                if (count == 0) active.remove(id) else active[id] = count
            }
            previous = instant
        }
        TimeComposition(timed, untimed)
    }

/**
 * 纯函数：将一个已裁剪的起止时间段按自然日切分，保证跨午夜区间准确归入各自自然日。
 */
internal fun splitSpanByLocalDate(span: RecordedSpan, zone: ZoneId): List<Pair<LocalDate, RecordedSpan>> {
    if (!span.end.isAfter(span.start)) return emptyList()
    val out = mutableListOf<Pair<LocalDate, RecordedSpan>>()
    var cursor = span.start
    while (cursor.isBefore(span.end)) {
        val day = cursor.atZone(zone).toLocalDate()
        val nextMidnight = day.plusDays(1).atStartOfDay(zone).toInstant()
        val segEnd = if (span.end.isBefore(nextMidnight)) span.end else nextMidnight
        if (segEnd.isAfter(cursor)) {
            out.add(day to RecordedSpan(cursor, segEnd))
        }
        cursor = segEnd
    }
    return out
}

/**
 * 为分析总览「时间分配」提供带完整日期轴的每日/每月总时长序列（单位：小时），
 * 对有起止时间的记录按自然日切分并合并重叠段（与占用口径一致），同时累加纯时长记录。
 */
internal fun AtlasStore.dailyTimeSeries(
    window: AnalysisWindow,
    monthly: Boolean,
    zone: ZoneId = ZoneId.systemDefault()
): List<JSONObject> = synchronized(this) {
    val inputs = allocationInputs(window.from, window.to, zone)
    if (inputs.isEmpty()) return@synchronized emptyList()
    val spansByDay = mutableMapOf<LocalDate, MutableList<RecordedSpan>>()
    val declaredByDay = mutableMapOf<LocalDate, BigDecimal>()
    inputs.forEach { item ->
        val span = item.span
        if (span != null) {
            splitSpanByLocalDate(span, zone).forEach { (day, seg) ->
                spansByDay.getOrPut(day) { mutableListOf() }.add(seg)
            }
        } else {
            val day = item.localDate ?: return@forEach
            val secs = item.declaredSeconds ?: return@forEach
            if (secs.signum() > 0) {
                declaredByDay[day] = (declaredByDay[day] ?: BigDecimal.ZERO).add(secs)
            }
        }
    }
    val allDays = spansByDay.keys + declaredByDay.keys
    val hoursByDay = mutableMapOf<LocalDate, BigDecimal>()
    allDays.forEach { day ->
        val timedSecs = spansByDay[day]?.let(::unionSeconds) ?: BigDecimal.ZERO
        val untimedSecs = declaredByDay[day] ?: BigDecimal.ZERO
        val totalSecs = timedSecs.add(untimedSecs)
        if (totalSecs.signum() > 0) {
            hoursByDay[day] = totalSecs.divide(BigDecimal(3600), 2, java.math.RoundingMode.HALF_UP)
        }
    }
    buildTimedSeriesPoints(hoursByDay, window, monthly)
}

internal fun AtlasStore.occupancy(args: JSONObject): JSONObject = synchronized(this) {
    fun ids(key: String): List<String> = args.optJSONArray(key)?.let { array ->
        require(array.length() in 1..60) { "请选择 1 至 60 项" }
        (0 until array.length()).map { array.getString(it) }.distinct()
    }.orEmpty()
    val recordIds = ids("recordIds")
    val metricIds = ids("metricIds")
    val from = args.s("from")
    val to = args.s("to")
    val fromDate = from.takeIf(String::isNotBlank)?.let(LocalDate::parse)
    val toDate = to.takeIf(String::isNotBlank)?.let(LocalDate::parse)
    require(fromDate == null || toDate == null || fromDate <= toDate) { "日期范围无效" }
    require(recordIds.isNotEmpty() || metricIds.isNotEmpty() && fromDate != null && toDate != null) {
        "请选择有效日期与时长指标"
    }
    val rows = allocationInputs(fromDate, toDate, ZoneId.systemDefault(), metricIds, recordIds)
    val intervals = rows.mapNotNull { it.span }
    val untimed = rows.count { it.span == null && it.declaredSeconds != null }
    val missing = rows.count { it.span == null && it.declaredSeconds == null }
    val known = unionSeconds(intervals)
    val mins = known?.let { Units.convert(it, "秒", "分钟").stripTrailingZeros().toPlainString() }
    val readable = known?.let { formatReadableDuration(it, "秒") }
    val summary = when {
        known == null -> "暂无已知起止时段占用"
        from.isNotBlank() && from == to -> "$from 当天占用 $readable（$mins 分钟）"
        from.isNotBlank() && to.isNotBlank() -> "$from 至 $to 占用 $readable（$mins 分钟）"
        else -> "时段占用 $readable（$mins 分钟）"
    } + if (untimed > 0) "（另有 $untimed 条纯时长记录）" else ""
    obj("occupancy" to true, "minutes" to mins, "readableDuration" to readable, "querySummary" to summary,
        "knownIntervals" to intervals.size, "untimed" to untimed, "missing" to missing, "from" to from, "to" to to)
}
