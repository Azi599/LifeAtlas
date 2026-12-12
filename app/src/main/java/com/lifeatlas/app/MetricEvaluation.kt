package com.lifeatlas.app

import org.json.JSONObject
import java.math.BigDecimal
import java.math.MathContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

internal data class RecordedSpan(val start: Instant, val end: Instant) {
    fun clip(lower: Instant?, upper: Instant?): RecordedSpan? {
        val first = lower?.let { maxOf(it, start) } ?: start
        val last = upper?.let { minOf(it, end) } ?: end
        return if (first < last) RecordedSpan(first, last) else null
    }

    fun atDates(from: LocalDate?, to: LocalDate?, zone: ZoneId): RecordedSpan? =
        clip(from?.atStartOfDay(zone)?.toInstant(), to?.plusDays(1)?.atStartOfDay(zone)?.toInstant())

    fun seconds(): BigDecimal = secondsBetween(start, end)
}

internal fun recordedSpan(start: String?, end: String?): RecordedSpan? {
    if (start.isNullOrBlank() || end.isNullOrBlank()) return null
    val first = runCatching { Instant.parse(start) }.getOrNull() ?: return null
    val last = runCatching { Instant.parse(end) }.getOrNull() ?: return null
    return if (first < last) RecordedSpan(first, last) else null
}

internal fun allocationUsesCalendarSlices(title: String, config: JSONObject, method: String): Boolean =
    method == "UNION_DURATION" ||
        config.s("kind") == "ALLOCATION" && method != "COUNT" && !isSleepMetric(title, config)

internal fun unionSeconds(intervals: List<RecordedSpan>): BigDecimal? {
    val sorted = intervals.sortedBy { it.start }
    val first = sorted.firstOrNull() ?: return null
    var active = first
    var total = BigDecimal.ZERO
    for (next in sorted.drop(1)) {
        if (next.start > active.end) {
            total += active.seconds()
            active = next
        } else if (next.end > active.end) {
            active = RecordedSpan(active.start, next.end)
        }
    }
    return total + active.seconds()
}

internal fun usesMetricSample(method: String, value: BigDecimal?, weight: BigDecimal?, span: RecordedSpan?): Boolean =
    when (method) {
        "COUNT" -> true
        "UNION_DURATION" -> span != null
        "WEIGHTED_MEAN" -> value != null && weight != null && weight.signum() > 0
        else -> value != null
    }

internal fun metricResultUnit(method: String, unit: String): String = when (method) {
    "COUNT" -> "条"
    "UNION_DURATION" -> "秒"
    else -> unit
}

internal class MetricBucket(private val method: String) {
    var records = 0L
        private set
    var known = 0L
        private set
    var used = 0L
        private set
    var sum = BigDecimal.ZERO
        private set
    var weightedSum = BigDecimal.ZERO
        private set
    var weightSum = BigDecimal.ZERO
        private set
    private var liveSum: BigDecimal? = null
    private var last: BigDecimal? = null
    private var min: BigDecimal? = null
    private var max: BigDecimal? = null
    private val distribution = arrayListOf<BigDecimal>()
    private val intervals = arrayListOf<RecordedSpan>()
    val intervalCount get() = intervals.size
    val versions = linkedMapOf<String, Long>()

    fun add(value: BigDecimal?, weight: BigDecimal?, span: RecordedSpan?, version: Long) {
        records++
        val included = usesMetricSample(method, value, weight, span)
        if (included) used++
        versions.merge(version.toString(), 1L, Long::plus)
        if (span != null) addInterval(span)
        if (value == null) return
        known++
        sum += value
        last = value
        min = min?.min(value) ?: value
        max = max?.max(value) ?: value
        if (method == "MEDIAN") distribution.add(value)
        if (method == "WEIGHTED_MEAN" && included && weight != null) {
            weightSum += weight
            weightedSum += value * weight
        }
    }

    fun addTimer(value: BigDecimal) { liveSum = (liveSum ?: BigDecimal.ZERO) + value }
    fun addInterval(span: RecordedSpan) { if (method == "UNION_DURATION") intervals.add(span) }

    fun value(): BigDecimal? = when (method) {
        "SUM" -> if (known > 0 || liveSum != null) sum + (liveSum ?: BigDecimal.ZERO) else null
        "COUNT" -> records.toBigDecimal()
        "LAST_SNAPSHOT" -> last
        "UNION_DURATION" -> unionSeconds(intervals)
        "MEAN" -> if (known == 0L) null else sum.divide(known.toBigDecimal(), MathContext.DECIMAL128)
        "WEIGHTED_MEAN" -> if (weightSum.signum() == 0) null else weightedSum.divide(weightSum, MathContext.DECIMAL128)
        "MEDIAN" -> MathEngine.median(distribution)
        "MIN" -> min
        "MAX" -> max
        else -> error("未知统计方式")
    }
}

internal data class EvaluatedMetric(val summary: JSONObject, val days: List<JSONObject>)

internal data class MetricFact(
    val id: String,
    val date: LocalDate,
    val fields: JSONObject,
    val value: BigDecimal?,
    val span: RecordedSpan?,
    val zone: ZoneId,
    val revision: Long,
    val metricTitle: String
) {
    val weight get() = fields.s("weight").toBigDecimalOrNull()
    val schemaVersion get() = fields.optLong("_schemaRevision", 1)

    fun valueFor(method: String, unit: String, interval: RecordedSpan? = span): BigDecimal? =
        if (method == "UNION_DURATION") interval?.seconds()
        else if (interval == null) value
        else Units.convert(interval.seconds(), "s", unit)

    fun daySlices(): List<Pair<LocalDate, RecordedSpan?>> = span?.let {
        splitInstantByCalendarDate(it.start, it.end, zone).map { (day, first, last) -> day to RecordedSpan(first, last) }
    } ?: listOf(date to null)
}

private class MetricSourceBounds {
    private data class Sample(val fact: MetricFact, val value: BigDecimal) {
        fun toJson(unit: String) = obj(
            "id" to fact.id, "date" to fact.date.toString(),
            "title" to fact.fields.s("_recordTitle").ifBlank { fact.metricTitle },
            "metricTitle" to fact.metricTitle, "value" to value.stripTrailingZeros().toPlainString(), "unit" to unit
        )
    }

    private var earliest: Sample? = null
    private var latest: Sample? = null
    private var lowest: Sample? = null
    private var highest: Sample? = null
    private var zeroCount = 0L

    fun add(fact: MetricFact, value: BigDecimal) {
        val sample = Sample(fact, value)
        if (earliest == null) earliest = sample
        latest = sample
        if (lowest?.let { value >= it.value } != true) lowest = sample
        if (highest?.let { value <= it.value } != true) highest = sample
        if (value.signum() == 0) zeroCount++
    }

    fun attach(result: JSONObject, unit: String) {
        result.put("earliestRecord", earliest?.toJson(unit) ?: JSONObject.NULL)
            .put("latestRecord", latest?.toJson(unit) ?: JSONObject.NULL)
            .put("minRecord", lowest?.toJson(unit) ?: JSONObject.NULL)
            .put("maxRecord", highest?.toJson(unit) ?: JSONObject.NULL)
            .put("zeroCount", zeroCount)
    }
}

/**
 * Shared read of the original facts. The same date attribution, ledger rules and
 * quantity conversion are used by the metric panel and composable analysis.
 */
internal fun AtlasStore.scanMetricFacts(
    owner: JSONObject, first: LocalDate, last: LocalDate, method: String, consume: (MetricFact) -> Unit
) {
    val config = JSONObject(owner.s("config", "{}"))
    val unit = config.s("unit")
    val ledger = config.s("role") == "accountChange"
    val financialCategory = config.s("role") in setOf("income", "expense")
    val union = method == "UNION_DURATION"
    val split = allocationUsesCalendarSlices(owner.s("title"), config, method)
    val queryZone = ZoneId.systemDefault()
    val (metricWhere, metricArgs) = metricFactsSql("f", owner.s("id"))
    val dateWhere = if (split)
        "(f.local_date BETWEEN ? AND ? OR (f.start_at IS NOT NULL AND f.start_at<? AND f.end_at>?))"
    else "f.local_date BETWEEN ? AND ?"
    val dates = listOf(first.toString(), last.toString()) + if (split) listOf(
        last.plusDays(2).atStartOfDay(ZoneOffset.UTC).toInstant().toString(),
        first.minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toString()
    ) else emptyList()
    readableDatabase.rawQuery(
        """
        SELECT f.local_date,f.value,f.fields_json,f.start_at,f.end_at,f.zone,src.config,f.id,f.revision,src.title
        FROM atlas_facts f JOIN atlas_objects src ON src.id=f.metric_id
        WHERE $metricWhere AND f.deleted=0 AND $dateWhere
        ORDER BY f.local_date,julianday(COALESCE(f.occurred_at,f.start_at,f.created_at)),
                 julianday(f.created_at),f.rowid
        """.trimIndent(), (metricArgs + dates).toTypedArray()
    ).use { c ->
        while (c.moveToNext()) {
            val date = LocalDate.parse(c.getString(0))
            val fields = JSONObject(c.getString(2))
            if (financialCategory && fields.s("flow") == "transfer") continue
            val sourceConfig = if (ledger) JSONObject(c.getString(6)) else config
            val raw = safeResolveRecordValue(c.getString(1)?.toBigDecimalOrNull(), fields, sourceConfig).value
            val rawUnit = sourceConfig.s("unit")
            val value = if (raw != null && ledger && rawUnit != unit && rawUnit.isNotBlank() && unit.isNotBlank())
                runCatching { Units.convert(raw, rawUnit, unit) }.getOrNull() else raw
            val span = recordedSpan(c.getString(3), c.getString(4))
            val zone = if (union) queryZone else runCatching { ZoneId.of(c.getString(5)) }.getOrDefault(queryZone)
            val durationAsRecorded = fields.s("_durationMode") in setOf("net", "manual")
            val calendarSpan = union || split && !durationAsRecorded
            val interval = if (calendarSpan && span != null) span.atDates(first, last, zone) ?: continue
                else if (date in first..last) null else continue
            consume(MetricFact(c.getString(7), date, fields, value, interval, zone, c.getLong(8), c.getString(9)))
        }
    }
}

internal fun AtlasStore.evaluateMetric(
    metric: String, owner: JSONObject, from: String, to: String, method: String, includeDays: Boolean
): EvaluatedMetric {
    val first = LocalDate.parse(from)
    val last = LocalDate.parse(to)
    require(first <= last && (!includeDays || ChronoUnit.DAYS.between(first, last) <= 36600)) { "日期范围无效" }
    require(method in aggregateMethods) { "未知统计方式" }
    val config = JSONObject(owner.s("config", "{}"))
    val unit = config.s("unit")
    val allocation = config.s("kind") == "ALLOCATION"
    val union = method == "UNION_DURATION"
    val queryZone = ZoneId.systemDefault()
    val periodTotal = MetricBucket(method)
    val sourceBounds = if (includeDays) null else MetricSourceBounds()
    val days = sortedMapOf<String, MetricBucket>()
    fun day(date: String) = days.getOrPut(date) { MetricBucket(method) }
    scanMetricFacts(owner, first, last, method) { sample ->
        val value = sample.valueFor(method, unit)
        periodTotal.add(value, sample.weight, sample.span, sample.schemaVersion)
        if (sourceBounds != null && value != null && usesMetricSample(method, value, sample.weight, sample.span)) {
            sourceBounds.add(sample, value)
        }
        if (includeDays) sample.daySlices().forEach { (date, span) ->
            day(date.toString()).add(sample.valueFor(method, unit, span), sample.weight, span, sample.schemaVersion)
        }
    }
    val timers = if (allocation && (method == "SUM" || union))
        query("SELECT * FROM atlas_timers WHERE metric_id=? AND state!='STOPPED'", arrayOf(metric)) else emptyList()
    timers.forEach { timer ->
        if (union) {
            timerIntervals(timer, appContext).forEach interval@{ (start, end) ->
                val clipped = RecordedSpan(start, end).atDates(first, last, queryZone) ?: return@interval
                periodTotal.addInterval(clipped)
                if (includeDays) splitInstantByCalendarDate(clipped.start, clipped.end, queryZone).forEach { (d, a, b) ->
                    day(d.toString()).addInterval(RecordedSpan(a, b))
                }
            }
        } else {
            timerDaily(timer, config, appContext, owner.s("title")).forEach { (date, amount) ->
                if (date in from..to) {
                    periodTotal.addTimer(amount)
                    if (includeDays) day(date).addTimer(amount)
                }
            }
        }
    }
    fun BigDecimal.wire() = stripTrailingZeros().toPlainString()
    val report = obj(
        "metricId" to metric, "method" to method, "value" to periodTotal.value()?.wire(),
        "count" to periodTotal.known, "recordCount" to periodTotal.records,
        "missingCount" to periodTotal.records - periodTotal.known,
        "live" to timers.isNotEmpty(), "intervalCount" to periodTotal.intervalCount,
        "definitionVersions" to JSONObject(periodTotal.versions),
        "usedCount" to periodTotal.used,
        "sum" to periodTotal.sum.toPlainString(), "weightSum" to periodTotal.weightSum.toPlainString(),
        "weightedSum" to periodTotal.weightedSum.toPlainString(), "from" to from, "to" to to,
        "unit" to metricResultUnit(method, unit),
        "missing" to "缺失值不计入样本；时段并集只计算明确起止区间"
    )
    sourceBounds?.attach(report, if (union) "秒" else unit)
    return EvaluatedMetric(report, days.map { (date, bucket) ->
        val value = bucket.value()?.let { if (union) Units.convert(it, "s", unit) else it }
        obj("date" to date, "value" to value?.wire(), "count" to bucket.known, "usedCount" to bucket.used,
            "unit" to if (union) unit else metricResultUnit(method, unit),
            "missingCount" to bucket.records - bucket.known, "method" to method)
    })
}
