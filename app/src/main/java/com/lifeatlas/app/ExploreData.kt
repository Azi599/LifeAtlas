package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

internal const val EXPLORE_DATA = "atlas.explore"
internal const val EXPLORE_SOURCES = "atlas.exploreSources"

private enum class Period { ALL, DAY, WEEK, MONTH, YEAR, WEEKDAY, WEEK_PART }
private enum class Predicate { EQ, NE, GT, GE, LT, LE, CONTAINS, PRESENT, MISSING }
private enum class Comparison { PEARSON, DIFFERENCE }

private val queryKey = Regex("[A-Za-z][A-Za-z0-9_]{0,39}")
private val weekdays = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

private data class FactCondition(val field: String, val op: Predicate, val expected: String, val numeric: Boolean) {
    private val expectedNumber = if (numeric) expected.toBigDecimalOrNull() else null

    fun matches(fact: MetricFact): Boolean {
        val seen = if (field == "value") fact.value?.stripTrailingZeros()?.toPlainString().orEmpty() else fact.fields.s(field)
        if (op == Predicate.PRESENT) return seen.isNotBlank()
        if (op == Predicate.MISSING) return seen.isBlank()
        if (seen.isBlank()) return false
        val cmp = expectedNumber?.let { seen.toBigDecimalOrNull()?.compareTo(it) }
        return when (op) {
            Predicate.EQ -> if (cmp == null) seen == expected else cmp == 0
            Predicate.NE -> if (cmp == null) seen != expected else cmp != 0
            Predicate.GT -> cmp != null && cmp > 0
            Predicate.GE -> cmp != null && cmp >= 0
            Predicate.LT -> cmp != null && cmp < 0
            Predicate.LE -> cmp != null && cmp <= 0
            Predicate.CONTAINS -> seen.contains(expected, ignoreCase = true)
            else -> false
        }
    }
}

private fun JSONObject.objectList(key: String): List<JSONObject> {
    if (isNull(key)) return emptyList()
    val array = getJSONArray(key)
    return (0 until array.length()).map(array::getJSONObject)
}

private fun conditions(args: JSONObject, fields: Map<String, String>): List<FactCondition> =
    args.objectList("where").also {
        require(it.size <= 16) { "单项查询最多使用 16 个筛选条件" }
    }.map { condition ->
        val field = condition.getString("field")
        require(field == "value" || field in fields) { "请使用指标定义中的筛选字段" }
        val op = Predicate.valueOf(condition.getString("op").uppercase())
        val value = condition.s("value")
        val numeric = field == "value" || fields[field] == "decimal"
        require(op in setOf(Predicate.PRESENT, Predicate.MISSING) || value.isNotBlank()) { "请补充筛选值" }
        require(op !in setOf(Predicate.GT, Predicate.GE, Predicate.LT, Predicate.LE) ||
            numeric && value.toBigDecimalOrNull() != null) {
            "数值比较需要数字字段与数字值"
        }
        FactCondition(field, op, value, numeric)
    }

private data class ExploreSeries(
    val key: String, val title: String, val groupField: String, val owner: JSONObject? = null,
    val method: String = "", val valueField: String = "", val valueLabel: String = "",
    val recordedUnit: String = "", val unit: String = "", val where: List<FactCondition> = emptyList(),
    val unavailable: String? = null
) {
    fun inResultUnit(value: BigDecimal): BigDecimal = Units.convert(value, metricResultUnit(method, recordedUnit), unit)
}

private data class ExploreComparison(val key: String, val left: String, val right: String, val method: Comparison)
private data class GroupKey(val period: String, val field: String?) {
    fun label() = listOfNotNull(period.takeIf(String::isNotBlank), field?.ifBlank { "字段未填写" }).joinToString(" · ").ifBlank { "全部" }
}

private data class ExploreQuery(
    val first: LocalDate, val last: LocalDate, val period: Period, val series: List<ExploreSeries>,
    val comparisons: List<ExploreComparison>, val excluded: Set<LocalDate>, val offset: Int, val limit: Int
) {
    fun group(day: LocalDate, field: String?): GroupKey = GroupKey(when (period) {
        Period.ALL -> ""
        Period.DAY -> day.toString()
        Period.WEEK -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toString()
        Period.MONTH -> day.toString().take(7)
        Period.YEAR -> day.year.toString()
        Period.WEEKDAY -> weekdays[day.dayOfWeek.value - 1]
        Period.WEEK_PART -> if (day.dayOfWeek.value <= 5) "周一至周五" else "周末"
    }, field)
}

private fun defineSeries(
    base: ExploreSeries, owner: JSONObject, input: JSONObject, compositeIds: Set<String>
): ExploreSeries {
    val config = JSONObject(owner.s("config", "{}"))
    require(config.isNull("calculation") && !isMetricCompositeCarrier(owner, compositeIds)) {
        "组合筛选需要以记录为来源。关联计算和资产组合可通过普通统计读取"
    }
    val field = input.s("valueField")
    val fields = config.objectList("fields").associateBy { it.s("id") }
    val numericField = fields[field]
    if (field.isNotBlank()) require(numericField?.s("type") == "decimal") { "所选数值字段不存在或已改为非数字字段" }
    val method = input.s("method", if (field.isNotBlank()) "MEAN" else config.s("aggregate",
        if (config.s("kind") == "SNAPSHOT") "LAST_SNAPSHOT" else "SUM")).uppercase()
    require(method in aggregateMethods) { "未知统计方式" }
    require(method != "UNION_DURATION" || field.isBlank() && config.s("kind") == "ALLOCATION") { "实际占用只适用于有时间范围的记录" }
    val storedUnit = numericField?.s("unit") ?: config.s("unit")
    val unit = if (method == "COUNT") "条" else input.s("unit").ifBlank { storedUnit }
    Units.convert(BigDecimal.ZERO, metricResultUnit(method, storedUnit), unit)
    require(base.groupField.isBlank() || base.groupField in fields) { "所选分组字段不存在" }
    return base.copy(owner = owner, method = method, valueField = field, valueLabel = numericField?.s("title").orEmpty().ifBlank { field },
        recordedUnit = storedUnit, unit = unit, where = conditions(input, fields.mapValues { it.value.s("type") }))
}

private fun AtlasStore.exploreQuery(args: JSONObject): ExploreQuery {
    val today = LocalDate.now()
    val last = args.s("to").takeIf(String::isNotBlank)?.let(LocalDate::parse) ?: today
    val from = args.s("from")
    val days = args.optInt("days", 30)
    require(from.isNotBlank() || days in 1..3660) { "请选择有效的查询天数" }
    val first = from.takeIf(String::isNotBlank)?.let(LocalDate::parse) ?: last.minusDays(days.toLong() - 1)
    require(first <= last) { "开始日期晚于结束日期" }
    val period = Period.valueOf(args.s("period", "ALL").uppercase())
    val definitions = args.getJSONArray("series")
    require(definitions.length() in 1..8) { "请选择 1 到 8 项数据" }
    val keys = mutableSetOf<String>()
    val compositeIds by lazy { explicitCompositeCarrierIds() }
    val series = definitions.objects().map { input ->
        val key = input.getString("key")
        require(queryKey.matches(key) && keys.add(key)) { "每项数据需要唯一的名称" }
        val owner = one("atlas_objects", input.getString("metricId"))
        val base = ExploreSeries(key, owner?.s("title").orEmpty().ifBlank { key },
            input.s("groupField").ifBlank { args.s("groupField") }, method = input.s("method").uppercase())
        if (owner == null || owner.s("type") != "METRIC") {
            base.copy(unavailable = "查询指标已不存在")
        } else if (owner.optInt("archived") != 0) {
            base.copy(unavailable = "查询指标已归档")
        } else {
            val carriers = compositeIds
            try {
                defineSeries(base, owner, input, carriers)
            } catch (failure: IllegalArgumentException) {
                base.copy(unavailable = failure.message ?: "数据项的查询定义已失效")
            } catch (failure: IllegalStateException) {
                base.copy(unavailable = failure.message ?: "数据项的查询定义已失效")
            } catch (_: JSONException) {
                base.copy(unavailable = "数据项的查询定义格式无效")
            }
        }
    }
    require(series.size == definitions.length()) { "数据项格式错误" }
    val comparisons = args.objectList("compare").also {
        require(it.size <= 8) { "最多对照 8 组数据" }
    }.map { item ->
        val key = item.getString("key")
        val left = item.getString("left")
        val right = item.getString("right")
        require(queryKey.matches(key) && left != right && left in keys && right in keys &&
            series.none { it.key == key }) { "请选择有效的对照项" }
        ExploreComparison(key, left, right, Comparison.valueOf(item.getString("method").uppercase()))
    }
    require(comparisons.map { it.key }.distinct().size == comparisons.size) { "对照项名称不能重复" }
    val excluded = mutableSetOf<LocalDate>()
    if (!args.isNull("excludeDates")) args.getJSONArray("excludeDates").let { dates ->
        for (index in 0 until dates.length()) excluded.add(LocalDate.parse(dates.getString(index)))
    }
    val excludedDays = args.objectList("excludeDays")
    require(excludedDays.size <= 8) { "最多使用 8 项日期排除条件" }
    for (rule in excludedDays) {
        val metricId = rule.s("metricId")
        val keyword = rule.s("noteKeyword").trim()
        require(metricId.isNotBlank() != keyword.isNotBlank()) { "请选择按指标记录或日记原话排除日期" }
        if (metricId.isNotBlank()) {
            val owner = one("atlas_objects", metricId)
            require(owner != null && owner.s("type") == "METRIC" && owner.optInt("archived") == 0) { "排除条件中的指标不可用" }
            val config = JSONObject(owner.s("config", "{}"))
            val where = conditions(rule, config.objectList("fields").associate { it.s("id") to it.s("type") })
            scanMetricFacts(owner, first, last, "COUNT") { fact ->
                if (where.all { it.matches(fact) }) excluded.add(fact.date)
            }
        } else {
            require(rule.isNull("where")) { "日记排除条件使用关键词" }
            query("""
                SELECT DISTINCT local_date FROM atlas_events
                WHERE deleted=0 AND source='text' AND local_date BETWEEN ? AND ?
                  AND instr(lower(raw_input),lower(?))>0
            """.trimIndent(), arrayOf(first.toString(), last.toString(), keyword))
                .forEach { row -> excluded.add(LocalDate.parse(row.s("local_date"))) }
        }
    }
    return ExploreQuery(first, last, period, series, comparisons, excluded,
        args.optInt("offset").coerceAtLeast(0), args.optInt("limit", 20).coerceIn(1, 50))
}

private data class ExploreSample(
    val series: ExploreSeries, val fact: MetricFact, val slices: List<Pair<LocalDate, RecordedSpan?>>
) {
    private fun duration(seconds: BigDecimal): BigDecimal =
        if (series.method == "UNION_DURATION") seconds else Units.convert(seconds, "秒", series.recordedUnit)

    fun quantity(span: RecordedSpan?): BigDecimal? {
        if (span != null) return duration(span.seconds())
        if (series.method == "UNION_DURATION") return null
        return if (series.valueField.isBlank()) fact.value else fact.fields.s(series.valueField).toBigDecimalOrNull()
    }

    fun quantity(): BigDecimal? {
        if (slices.size == 1) return quantity(slices.single().second)
        return duration(MathEngine.sum(slices.mapNotNull { it.second?.seconds() }))
    }

    fun evidence(amount: BigDecimal?, comparisonSide: Int?): JSONObject {
        val value = if (series.method == "COUNT") BigDecimal.ONE else amount?.let(series::inResultUnit)
        val inputs = slices.map { (day, span) ->
            val dailyValue = when {
                comparisonSide == null -> null
                series.method == "COUNT" -> BigDecimal.ONE
                else -> quantity(span)?.let(series::inResultUnit)
            }
            obj("date" to day.toString(), "startAt" to span?.start?.toString(), "endAt" to span?.end?.toString(),
                "value" to dailyValue?.stripTrailingZeros()?.toPlainString())
        }
        return obj("series" to series.key, "label" to series.title, "method" to series.method,
            "comparisonSide" to comparisonSide,
            "field" to series.valueField.ifBlank { null }, "fieldLabel" to series.valueLabel.ifBlank { null },
            "value" to value?.stripTrailingZeros()?.toPlainString(), "unit" to series.unit,
            "weight" to fact.weight?.takeIf { series.method == "WEIGHTED_MEAN" }?.stripTrailingZeros()?.toPlainString(),
            "zone" to fact.zone.id, "slices" to JSONArray(inputs))
    }
}

private fun AtlasStore.visitExploreRows(spec: ExploreQuery, series: ExploreSeries, visit: (GroupKey, ExploreSample) -> Unit) {
    val owner = series.owner ?: return
    val sampleMethod = if (series.valueField.isBlank()) series.method else "COUNT"
    val splitDays = spec.period != Period.ALL || spec.excluded.isNotEmpty() || spec.comparisons.isNotEmpty()
    scanMetricFacts(owner, spec.first, spec.last, sampleMethod) { fact ->
        if (!series.where.all { it.matches(fact) }) return@scanMetricFacts
        val field = series.groupField.takeIf(String::isNotBlank)?.let(fact.fields::s)
        val firstDay = fact.span?.start?.atZone(fact.zone)?.toLocalDate() ?: fact.date
        val parts = if (splitDays) fact.daySlices() else listOf(firstDay to fact.span)
        val slices = parts.filterNot { (day, _) -> day in spec.excluded }
            .groupBy { (day, _) -> spec.group(day, field) }
        for ((group, days) in slices) visit(group, ExploreSample(series, fact, days))
    }
}

private fun MessageDigest.put(text: String) {
    val bytes = text.toByteArray(Charsets.UTF_8)
    update(bytes.size.toString().toByteArray(Charsets.UTF_8))
    update(0)
    update(bytes)
}

private fun MessageDigest.hash(): String = digest().joinToString("") { "%02x".format(it.toInt() and 255) }

private fun MessageDigest.putSample(sample: ExploreSample, parts: List<Pair<LocalDate, RecordedSpan?>>, amount: BigDecimal?) {
    put(sample.fact.id)
    put(sample.fact.revision.toString())
    put(amount?.stripTrailingZeros()?.toPlainString().orEmpty())
    put(parts.size.toString())
    for ((date, span) in parts) {
        put(date.toString())
        put(span?.start?.toString().orEmpty())
        put(span?.end?.toString().orEmpty())
    }
}

private fun GroupKey.cellId(key: String): String {
    val hash = MessageDigest.getInstance("SHA-256")
    listOf(period, if (field == null) "0" else "1$field", key).forEach(hash::put)
    return "c" + hash.hash().take(24)
}

private class ExploreBucket(private val series: ExploreSeries, compare: Boolean) {
    val whole = MetricBucket(series.method)
    private val digest = MessageDigest.getInstance("SHA-256")
    private val daily = if (compare) sortedMapOf<LocalDate, MetricBucket>() else null
    private val dailyDigests = if (compare) sortedMapOf<LocalDate, MessageDigest>() else null

    fun add(sample: ExploreSample) {
        val fact = sample.fact
        val amount = sample.quantity()
        val intervals = sample.slices.mapNotNull { it.second }
        val span = intervals.firstOrNull()
        whole.add(amount, fact.weight, span, fact.schemaVersion)
        intervals.drop(1).forEach(whole::addInterval)
        if (usesMetricSample(series.method, amount, fact.weight, span)) digest.putSample(sample, sample.slices, amount)
        daily?.let { byDate ->
            for (part in sample.slices) {
                val (day, interval) = part
                val value = sample.quantity(interval)
                byDate.getOrPut(day) { MetricBucket(series.method) }.add(value, fact.weight, interval, fact.schemaVersion)
                if (usesMetricSample(series.method, value, fact.weight, interval)) {
                    dailyDigests?.getOrPut(day) { MessageDigest.getInstance("SHA-256") }?.putSample(sample, listOf(part), value)
                }
            }
        }
    }

    fun value(): BigDecimal? = whole.value()?.let(series::inResultUnit)
    fun dayValues(): Map<LocalDate, BigDecimal> = daily.orEmpty().mapNotNull { (day, bucket) ->
        bucket.value()?.let { day to series.inResultUnit(it) }
    }.toMap()

    val fingerprint by lazy { digest.hash() }
    val dateFingerprints by lazy { dailyDigests.orEmpty().mapValues { it.value.hash() } }
}

private data class ExploreCell(
    val group: GroupKey, val key: String, val label: String, val unit: String, val method: String, val value: BigDecimal?,
    val rows: Long, val missing: Long, val seriesKeys: List<String>, val pairedDates: Set<LocalDate>?, val fingerprint: String,
    val reason: String? = null, val used: Long = rows - missing
) {
    val id = group.cellId(key)
    fun toJson() = obj("id" to id, "key" to key, "label" to label, "method" to method, "unit" to unit,
        "value" to value?.stripTrailingZeros()?.toPlainString(), "rows" to rows, "missing" to missing, "usedCount" to used,
        "pairedDays" to pairedDates?.size, "reason" to reason, "fingerprint" to fingerprint)
}

private fun AtlasStore.exploreCells(spec: ExploreQuery): Map<GroupKey, List<ExploreCell>> {
    val compareByKey = spec.comparisons.flatMap { listOf(it.left, it.right) }.toSet()
    val groups = linkedMapOf<GroupKey, MutableMap<String, ExploreBucket>>()
    if (spec.period == Period.ALL && spec.series.any { it.groupField.isBlank() }) groups[GroupKey("", null)] = linkedMapOf()
    for (series in spec.series) {
        visitExploreRows(spec, series) { group, sample ->
            val members = groups.getOrPut(group) {
                require(groups.size < 5000) { "分组过多，请缩小日期范围或调整分组字段" }
                linkedMapOf()
            }
            members.getOrPut(series.key) { ExploreBucket(series, series.key in compareByKey) }.add(sample)
        }
    }
    val catalog = spec.series.associateBy { it.key }
    val order = compareBy<Map.Entry<GroupKey, MutableMap<String, ExploreBucket>>>(
        { if (spec.period == Period.WEEKDAY) weekdays.indexOf(it.key.period) else 0 },
        { it.key.period }, { it.key.field.orEmpty() })
    return groups.entries.sortedWith(order).associate { (group, members) ->
        val cells = spec.series.map { series ->
            val bucket = members[series.key]
            val unavailable = series.unavailable ?: "该数据项使用其他分组".takeIf {
                series.groupField.isBlank() != (group.field == null)
            }
            val value = if (unavailable != null) null else bucket?.value() ?: BigDecimal.ZERO.takeIf { series.method == "COUNT" }
            ExploreCell(group, series.key, series.title, series.unit, series.method, value, bucket?.whole?.records ?: 0L,
                bucket?.let { it.whole.records - it.whole.known } ?: 0L, listOf(series.key), null, bucket?.fingerprint.orEmpty(),
                reason = unavailable ?: "暂无可计算记录".takeIf { value == null }, used = bucket?.whole?.used ?: 0L)
        }
        val comparisons = spec.comparisons.map { comparison ->
            val left = members[comparison.left]
            val right = members[comparison.right]
            val leftSeries = catalog.getValue(comparison.left)
            val rightSeries = catalog.getValue(comparison.right)
            val x = left?.dayValues().orEmpty()
            val y = right?.dayValues().orEmpty()
            val matched = x.keys.intersect(y.keys).toSortedSet()
            val value = when (comparison.method) {
                Comparison.PEARSON -> MathEngine.pearson(matched.map { x.getValue(it).toDouble() to y.getValue(it).toDouble() })?.toBigDecimal()
                Comparison.DIFFERENCE -> try {
                    MathEngine.mean(matched.map { date ->
                        x.getValue(date) - Units.convert(y.getValue(date), rightSeries.unit, leftSeries.unit)
                    })
                } catch (_: IllegalArgumentException) {
                    null
                } catch (_: IllegalStateException) {
                    null
                }
            }
            val hash = MessageDigest.getInstance("SHA-256")
            matched.forEach { day ->
                hash.put(day.toString())
                hash.put(left?.dateFingerprints?.get(day).orEmpty())
                hash.put(right?.dateFingerprints?.get(day).orEmpty())
            }
            val why = when {
                value != null -> null
                leftSeries.unavailable != null -> "${leftSeries.title}：${leftSeries.unavailable}"
                rightSeries.unavailable != null -> "${rightSeries.title}：${rightSeries.unavailable}"
                leftSeries.groupField.isBlank() != rightSeries.groupField.isBlank() -> "两项的分组范围不一致"
                comparison.method == Comparison.PEARSON && matched.size < 3 -> "至少需要三个两项都有数值的日期"
                comparison.method == Comparison.PEARSON -> "共同日期内的数据无法计算相关系数"
                matched.isEmpty() -> "暂无两项都有数值的日期"
                else -> "两项的单位无法换算"
            }
            ExploreCell(group, comparison.key, "${leftSeries.title} / ${rightSeries.title}",
                if (comparison.method == Comparison.PEARSON) "" else leftSeries.unit,
                comparison.method.name, value, matched.size.toLong(), 0L, listOf(comparison.left, comparison.right), matched, hash.hash(), why)
        }
        group to (cells + comparisons)
    }
}

internal fun exploreMethodLabel(method: String): String = when (method) {
    "PEARSON" -> "皮尔逊相关系数"
    "DIFFERENCE" -> "共同日期的平均差"
    else -> methodName(method)
}

internal fun AtlasStore.explore(args: JSONObject): JSONObject = readDataset {
    val spec = exploreQuery(args)
    val all = exploreCells(spec)
    val page = all.entries.drop(spec.offset).take(spec.limit)
    val included = args.optJSONArray("includeCells")?.let { list ->
        require(list.length() <= 120) { "请求的结果引用过多" }
        (0 until list.length()).map(list::getString).toSet()
    }.orEmpty()
    val cells = JSONObject()
    val groups = JSONArray()
    for ((group, members) in page) {
        members.forEach { cells.put(it.id, it.toJson()) }
        groups.put(obj("label" to group.label(), "cellIds" to JSONArray(members.map { it.id })))
    }
    if (included.isNotEmpty()) {
        all.values.asSequence().flatten().filter { it.id in included }.forEach { cells.put(it.id, it.toJson()) }
    }
    val unavailable = spec.series.mapNotNull { series ->
        series.unavailable?.let { obj("key" to series.key, "label" to series.title, "reason" to it) }
    }
    val summaryLinks = JSONArray()
    val summary = buildString {
        append("${spec.first} – ${spec.last}")
        for ((group, members) in page.take(8)) {
            append("\n${group.label()}\n")
            members.forEachIndexed { index, cell ->
                if (index > 0) append(" · ")
                val start = length
                val value = cell.value?.let { analysisMeasurement(it, cell.unit) } ?: cell.reason.orEmpty()
                append(listOf(cell.label, exploreMethodLabel(cell.method), value).filter(String::isNotBlank).joinToString(" "))
                if (cell.used > 0) summaryLinks.put(obj("id" to cell.id, "start" to start, "end" to length))
            }
        }
        if (page.isEmpty()) unavailable.forEach { append("\n${it.s("label")} · ${it.s("reason")}") }
        if (all.isEmpty()) append("\n这段时间暂无可显示的分组。")
        if (page.size > 8) append("\n本页显示前 8 组。")
    }
    obj("exploration" to true, "from" to spec.first.toString(), "to" to spec.last.toString(), "groups" to groups,
        "cells" to cells, "excludedDays" to JSONArray(spec.excluded.sorted().map { it.toString() }),
        "unavailableSeries" to JSONArray(unavailable),
        "totalGroups" to all.size, "offset" to spec.offset, "limit" to spec.limit,
        "hasMore" to (spec.offset.toLong() + page.size < all.size), "querySummary" to summary, "summaryLinks" to summaryLinks)
}

private data class ExploreEvidencePage(
    val first: LocalDate, val last: LocalDate, val cell: ExploreCell?, val rows: List<JSONObject>
)

private fun AtlasStore.readExploreEvidence(args: JSONObject, cellId: String, offset: Int, limit: Int): ExploreEvidencePage = readDataset {
    val spec = exploreQuery(args)
    val target = exploreCells(spec).values.asSequence().flatten().firstOrNull { it.id == cellId }
        ?: return@readDataset ExploreEvidencePage(spec.first, spec.last, null, emptyList())
    val skipped = hashSetOf<String>()
    val selected = linkedMapOf<String, MutableList<JSONObject>>()
    val pairedDates = target.pairedDates
    for (series in spec.series.filter { it.key in target.seriesKeys }) {
        val side = pairedDates?.let { target.seriesKeys.indexOf(series.key) + 1 }
        visitExploreRows(spec, series) { group, sample ->
            val id = sample.fact.id
            if (group != target.group || id in skipped || selected.size >= limit && id !in selected) return@visitExploreRows
            val input = if (pairedDates == null) sample else sample.copy(slices = sample.slices.filter { it.first in pairedDates })
            if (input.slices.isEmpty()) return@visitExploreRows
            val quantity = input.quantity()
            if (!usesMetricSample(series.method, quantity, input.fact.weight, input.slices.first().second)) return@visitExploreRows
            if (skipped.size < offset) {
                skipped.add(id)
            } else {
                selected.getOrPut(id) { mutableListOf() }.add(input.evidence(quantity, side))
            }
        }
    }
    val page = selected.keys.toList()
    if (page.isEmpty()) return@readDataset ExploreEvidencePage(spec.first, spec.last, target, emptyList())
    val slots = page.joinToString(",") { "?" }
    val rows = query("""
        SELECT f.*, o.title metric_title, o.config metric_config
        FROM atlas_facts f JOIN atlas_objects o ON o.id=f.metric_id
        WHERE f.id IN ($slots) AND f.deleted=0
    """.trimIndent(), page.toTypedArray()).associateBy { it.s("id") }
    val found = page.mapNotNull { id ->
        rows[id]?.apply {
            val config = JSONObject(s("metric_config", "{}"))
            val fields = JSONObject(s("fields_json", "{}"))
            put("value", safeResolveRecordValue(s("value").toBigDecimalOrNull(), fields, config).value?.toPlainString() ?: JSONObject.NULL)
            put("analysis_inputs", JSONArray(selected.getValue(id)))
        }
    }
    ExploreEvidencePage(spec.first, spec.last, target, found)
}

internal fun AtlasStore.exploreSourceRows(args: JSONObject, cellId: String, offset: Int, limit: Int): List<JSONObject> =
    readExploreEvidence(args, cellId, offset, limit).rows

internal fun AtlasStore.exploreSources(request: JSONObject): JSONObject {
    val args = request.getJSONObject("query")
    val offset = request.optInt("offset").coerceAtLeast(0)
    val limit = request.optInt("limit", 30).coerceIn(1, 100)
    val page = readExploreEvidence(args, request.getString("cellId"), offset, limit + 1)
    val result = page.cell
    return obj("records" to JSONArray(page.rows.take(limit)), "offset" to offset, "limit" to limit,
        "hasMore" to (page.rows.size > limit), "from" to page.first.toString(), "to" to page.last.toString(),
        "method" to result?.method, "selectedGroup" to result?.group?.label(), "pairedDays" to result?.pairedDates?.size,
        "value" to result?.value?.stripTrailingZeros()?.toPlainString(), "unit" to result?.unit,
        "reason" to (result?.reason ?: "当前数据中已没有这一组".takeIf { result == null }),
        "querySummary" to result?.let {
            val value = it.value?.let { number -> analysisMeasurement(number, it.unit) } ?: it.reason.orEmpty()
            "${it.label} · ${it.group.label()} · ${page.first} – ${page.last}\n${exploreMethodLabel(it.method)} $value".trimEnd()
        })
}

internal fun explorationRequest(args: JSONObject, cellId: String, from: String, to: String, title: String, method: String) =
    AnalysisRecordsRequest(LocalDate.parse(from), LocalDate.parse(to), AnalysisRecordKind.VALUE,
        label = title, method = method, exploration = args.atExploreRange(from, to).toString(), explorationCell = cellId)

internal fun JSONObject.atExploreRange(from: String, to: String): JSONObject = copyJson().put("from", from).put("to", to)
