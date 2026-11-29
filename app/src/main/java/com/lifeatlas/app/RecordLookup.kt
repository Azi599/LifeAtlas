package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.Serializable
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class RecordFilter(
    val metricId: String? = null, val from: String = "", val to: String = "",
    val order: TimelineOrder = TimelineOrder.OCCURRENCE, val includeNotes: Boolean = metricId == null,
    val keyword: String = "", val recordId: String = "",
    val subjectFilter: String = "", val roleFilter: String = "", val targetUnit: String = "",
    val ascending: Boolean = false, val recentLimit: Int = 0, val recentPricedOnly: Boolean = false
) : Serializable {
    init {
        if (from.isNotBlank()) LocalDate.parse(from)
        if (to.isNotBlank()) LocalDate.parse(to)
        require(from.isBlank() || to.isBlank() || from <= to) { "开始日期晚于结束日期" }
    }

    fun toJson() = obj("metricId" to metricId, "from" to from, "to" to to, "includeNotes" to includeNotes,
        "order" to if (order == TimelineOrder.ENTRY) "entry" else "occurrence", "keyword" to keyword, "id" to recordId).apply {
        if (subjectFilter.isNotBlank()) put("subjectFilter", subjectFilter)
        if (roleFilter.isNotBlank()) put("roleFilter", roleFilter)
        if (targetUnit.isNotBlank()) put("targetUnit", targetUnit)
        if (ascending) put("ascending", true)
        if (recentLimit > 0) put("recentLimit", recentLimit)
        if (recentPricedOnly) put("recentPricedOnly", true)
    }

    fun rangeLabel(): String = when {
        from.isBlank() && to.isBlank() -> "全部日期"
        from == to -> from
        from.isBlank() -> "截至 $to"
        to.isBlank() -> "$from 起"
        else -> "$from – $to"
    }

    companion object {
        fun fromJson(args: JSONObject): RecordFilter {
            val metric = args.s("metricId").takeIf(String::isNotBlank)
            val subject = args.s("subjectFilter", args.s("categoryFilter")).trim()
            val role = args.s("roleFilter").trim()
            val unit = args.s("targetUnit").trim()
            val recent = args.optInt("recentLimit", args.optInt("maxRecords", 0)).coerceAtLeast(0)
            val pricedOnly = args.optBoolean("recentPricedOnly", false)
            return RecordFilter(
                metricId = metric,
                from = args.s("from"),
                to = args.s("to"),
                order = if (args.s("order") == "entry") TimelineOrder.ENTRY else TimelineOrder.OCCURRENCE,
                includeNotes = metric == null && subject.isBlank() && role.isBlank() && unit.isBlank() && !pricedOnly && args.optBoolean("includeNotes", true),
                keyword = args.s("keyword").trim(),
                recordId = args.s("id"),
                subjectFilter = subject,
                roleFilter = role,
                targetUnit = unit,
                ascending = args.optBoolean("ascending", false),
                recentLimit = recent,
                recentPricedOnly = pricedOnly
            )
        }
    }
}

internal fun AtlasStore.lookupRows(filter: RecordFilter, offset: Int, limit: Int): List<JSONObject> {
    if (filter.recentLimit > 0) {
        if (offset >= filter.recentLimit) return emptyList()
        val effectiveLimit = minOf(limit, filter.recentLimit - offset)
        return timeline(
            filter.metricId, filter.from, filter.to, offset, effectiveLimit, order = filter.order,
            includeNotes = filter.includeNotes, keyword = filter.keyword, recordId = filter.recordId,
            subjectFilter = filter.subjectFilter, roleFilter = filter.roleFilter, targetUnit = filter.targetUnit,
            ascending = filter.ascending, requireValue = filter.recentPricedOnly
        )
    }
    return timeline(
        filter.metricId, filter.from, filter.to, offset, limit, order = filter.order,
        includeNotes = filter.includeNotes, keyword = filter.keyword, recordId = filter.recordId,
        subjectFilter = filter.subjectFilter, roleFilter = filter.roleFilter, targetUnit = filter.targetUnit,
        ascending = filter.ascending, requireValue = filter.recentPricedOnly
    )
}

internal fun RecordFilter.recordsRequest(title: String, initialOffset: Int = 0) = AnalysisRecordsRequest(
    LocalDate.parse(from.ifBlank { "0001-01-01" }), LocalDate.parse(to.ifBlank { "9999-12-31" }),
    AnalysisRecordKind.ACTIVITY, label = title, lookup = this, initialOffset = initialOffset
)

internal fun AtlasStore.aggregateFiltered(
    filter: RecordFilter,
    method: String = "MEAN",
    findEarliest: Boolean = false
): JSONObject {
    require(method in aggregateMethods) { "未知统计方式" }
    val bounds = listOf(filter.from.ifBlank { "0001-01-01" }, filter.to.ifBlank { "9999-12-31" })
    val union = method == "UNION_DURATION"
    val rangeStart = LocalDate.parse(bounds.first())
    val rangeEnd = LocalDate.parse(bounds.last())
    val zone = ZoneId.systemDefault()
    val (factSql, factArgs) = factFilterClause(
        alias = "f",
        metricId = filter.metricId,
        subjectFilter = filter.subjectFilter,
        roleFilter = filter.roleFilter,
        targetUnit = filter.targetUnit,
        keyword = filter.keyword,
        recordId = filter.recordId,
        requireValue = filter.recentPricedOnly
    )
    val clipTimes = union && filter.order == TimelineOrder.OCCURRENCE
    val sqlArgs = (bounds + factArgs).toTypedArray()
    val dir = if (filter.ascending) "ASC" else "DESC"
    val dayCol = if (filter.order == TimelineOrder.ENTRY) "date(f.created_at, 'localtime')" else "f.local_date"
    val clockCol = if (filter.order == TimelineOrder.ENTRY) "julianday(f.created_at)" else "julianday(COALESCE(f.start_at, f.occurred_at))"
    val sql = """
        SELECT f.id, f.event_id, f.metric_id, f.value, f.local_date, f.occurred_at, f.start_at, f.end_at, f.zone, f.fields_json, f.created_at,
               o.title metric_title, o.config metric_config
        FROM atlas_facts f
        JOIN atlas_objects o ON o.id = f.metric_id
        WHERE o.archived = 0 AND f.deleted = 0 AND $dayCol BETWEEN ? AND ? $factSql
        ORDER BY $dayCol $dir, $clockCol $dir, julianday(f.created_at) $dir, f.id $dir
    """.trimIndent()

    var effectiveUnit = filter.targetUnit.trim()
    var effectiveRole = filter.roleFilter.trim()
    if (filter.metricId != null) {
        one("atlas_objects", filter.metricId)?.let { owner ->
            val cfg = JSONObject(owner.s("config", "{}"))
            if (effectiveUnit.isBlank()) effectiveUnit = cfg.s("unit")
            if (effectiveRole.isBlank()) effectiveRole = cfg.s("role")
        }
    }

    var recordCount = 0L
    var usedCount = 0L
    var missingCount = 0L
    var zeroCount = 0L
    var invalidWeights = 0L
    val bucket = MetricBucket(method)
    val durationUnit = filter.targetUnit.ifBlank { "秒" }
    if (union) Units.convert(java.math.BigDecimal.ZERO, "秒", durationUnit)
    var min: java.math.BigDecimal? = null
    var max: java.math.BigDecimal? = null
    var firstValue: java.math.BigDecimal? = null
    var lastValue: java.math.BigDecimal? = null
    var earliestSummary: JSONObject? = null
    var latestSummary: JSONObject? = null
    var minSummary: JSONObject? = null
    var maxSummary: JSONObject? = null
    val isAccountChangeTarget = filter.metricId != null && isAccountChangeMetric(filter.metricId)

    readableDatabase.rawQuery(sql, sqlArgs).use { cursor ->
        while (cursor.moveToNext()) {
            val id = cursor.getString(0)
            val rawValStr = if (cursor.isNull(3)) "" else cursor.getString(3)
            val localDate = if (cursor.isNull(4)) "" else cursor.getString(4)
            val fieldsStr = if (cursor.isNull(9)) "{}" else cursor.getString(9)
            val metricTitle = if (cursor.isNull(11)) "" else cursor.getString(11)
            val configStr = if (cursor.isNull(12)) "{}" else cursor.getString(12)

            val config = JSONObject(configStr)
            val fields = JSONObject(fieldsStr)
            if (!isAccountChangeTarget && fields.optBoolean("_accountAutoLeg")) continue
            val rowRole = config.s("role")
            if (rowRole in setOf("income", "expense") && fields.s("flow") == "transfer") continue
            if (!union && !matchesUnitDimension(config, effectiveUnit)) continue

            val rowUnit = config.s("unit")
            if (effectiveUnit.isBlank() && rowUnit.isNotBlank()) effectiveUnit = rowUnit
            if (effectiveRole.isBlank() && rowRole.isNotBlank()) effectiveRole = rowRole

            if (filter.recentLimit > 0 && recordCount >= filter.recentLimit) {
                break
            }

            val rawDec = rawValStr.takeIf(String::isNotBlank)?.let { runCatching { decimal(it) }.getOrNull() }
            val resolved = safeResolveRecordValue(rawDec, fields, config).value
            val span = if (union) recordedSpan(cursor.getString(6), cursor.getString(7)) else null
            val interval = if (clipTimes) span?.atDates(rangeStart, rangeEnd, zone) else span
            val signed = if (effectiveRole == "expense" && rowRole == "expense") resolved?.negate() else resolved
            val converted = if (union) interval?.seconds()?.let { Units.convert(it, "秒", durationUnit) }
                else signed?.let { value ->
                    if (rowUnit.isNotBlank() && effectiveUnit.isNotBlank() && rowUnit != effectiveUnit)
                        runCatching { Units.convert(value, rowUnit, effectiveUnit) }.getOrNull()
                    else value
                }
            recordCount++

            if (converted == null) {
                missingCount++
                continue
            }

            val weight = fields.s("weight").toBigDecimalOrNull()
            if (!usesMetricSample(method, converted, weight, interval)) {
                invalidWeights++
                continue
            }
            bucket.add(converted, weight, interval, fields.optLong("_schemaRevision", 1))

            usedCount++
            if (converted.compareTo(java.math.BigDecimal.ZERO) == 0) {
                zeroCount++
            }
            if (firstValue == null) firstValue = converted
            lastValue = converted

            val recTitle = fields.s("_recordTitle").ifBlank { metricTitle }
            val snap = obj(
                "id" to id,
                "date" to localDate,
                "title" to recTitle,
                "metricTitle" to metricTitle,
                "value" to converted.stripTrailingZeros().toPlainString(),
                "unit" to if (union) durationUnit else effectiveUnit
            )
            if (min == null || converted < min!!) {
                min = converted
                minSummary = snap
            }
            if (max == null || converted > max!!) {
                max = converted
                maxSummary = snap
            }

            if (filter.ascending) {
                if (earliestSummary == null) earliestSummary = snap
                latestSummary = snap
            } else {
                if (latestSummary == null) latestSummary = snap
                earliestSummary = snap
            }
        }
    }

    val sum = bucket.sum
    val mean = if (usedCount == 0L) null else sum.divide(usedCount.toBigDecimal(), java.math.MathContext.DECIMAL128)
    val bucketValue = bucket.value()
    val medianVal = bucketValue.takeIf { method == "MEDIAN" }
    val latestSnapshotVal = if (filter.ascending) lastValue else firstValue
    val aggregatedValue = when (method) {
        "COUNT" -> recordCount.toBigDecimal()
        "LAST_SNAPSHOT" -> latestSnapshotVal
        "UNION_DURATION" -> bucketValue?.let { Units.convert(it, "秒", durationUnit) }
        else -> bucketValue
    }
    val measurementUnit = when {
        union -> durationUnit
        effectiveUnit == "CNY" -> "元"
        else -> effectiveUnit
    }
    val itemClassifier = when {
        filter.subjectFilter in setOf("meal", "餐饮", "餐", "饭", "正餐", "餐费") -> "顿"
        method == "COUNT" -> "次"
        else -> "条"
    }
    val resultUnit = if (method == "COUNT") itemClassifier else measurementUnit
    val subjectLabel = when {
        filter.subjectFilter in setOf("meal", "餐饮", "餐", "饭", "正餐", "餐费") -> "餐饮"
        filter.subjectFilter.isNotBlank() -> filter.subjectFilter
        filter.metricId != null -> one("atlas_objects", filter.metricId)?.s("title").orEmpty()
        else -> ""
    }

    val summary = when {
        recordCount == 0L -> "所选范围内没有查到符合条件的${subjectLabel}记录（无记录）。"
        union -> if (aggregatedValue == null) "所选记录缺少明确的起止时段。" else
            "实际占用 ${analysisMeasurement(aggregatedValue, durationUnit)}（合并重叠时段，纳入 $usedCount 条记录）。"
        method == "WEIGHTED_MEAN" -> if (aggregatedValue == null) "没有同时具备数值和有效权重的记录。" else
            "加权均值 ${analysisMeasurement(aggregatedValue, measurementUnit)}（纳入 $usedCount 条，共 $recordCount 条，$invalidWeights 条无有效权重）。"
        method == "COUNT" -> buildString {
            append("共记录 $recordCount ${itemClassifier}${subjectLabel}记录")
            val details = mutableListOf<String>()
            if (usedCount > 0L) {
                val zeroNote = if (zeroCount > 0L) "，含 $zeroCount ${itemClassifier}明确记录为 0" else ""
                details += "$usedCount ${itemClassifier}已填数值$zeroNote"
            }
            if (missingCount > 0L) {
                details += "$missingCount ${itemClassifier}未填数值"
            }
            if (details.isNotEmpty()) append("（${details.joinToString("；")}）")
            append("。")
        }
        usedCount == 0L -> "共查到 $recordCount ${itemClassifier}${subjectLabel}记录，但数值均未填写，未计入分母。"
        else -> buildString {
            val zeroDetail = if (zeroCount > 0L) "（含 $zeroCount ${itemClassifier}明确记录为 0）" else ""
            if (missingCount > 0L) {
                append("共 $recordCount ${itemClassifier}${subjectLabel}记录，其中 $usedCount ${itemClassifier}有效数值参与计算$zeroDetail（分母为 $usedCount），")
            } else {
                append("共 $usedCount ${itemClassifier}${subjectLabel}记录参与计算$zeroDetail（分母为 $usedCount），")
            }
            when (method) {
                "MAX" -> {
                    val m = maxSummary
                    val at = m?.s("date")?.takeIf(String::isNotBlank)?.let { "（$it ${m.s("title")}）" }.orEmpty()
                    append("最高值为 ${displayDecimal(max!!)} $measurementUnit$at")
                }
                "MIN" -> {
                    val m = minSummary
                    val at = m?.s("date")?.takeIf(String::isNotBlank)?.let { "（$it ${m.s("title")}）" }.orEmpty()
                    append("最低值为 ${displayDecimal(min!!)} $measurementUnit$at")
                }
                "MEDIAN" -> {
                    append("中位数为 ${displayDecimal(medianVal!!)} $measurementUnit")
                }
                "LAST_SNAPSHOT" -> {
                    val explicitZero = if (latestSnapshotVal!!.compareTo(java.math.BigDecimal.ZERO) == 0) "（明确记录为 0）" else ""
                    append("最新值为 ${displayDecimal(latestSnapshotVal)} $measurementUnit$explicitZero")
                    if (usedCount > 1L && mean != null) {
                        append("，$usedCount 次平均为 ${displayDecimal(mean)} $measurementUnit")
                    }
                }
                "SUM" -> {
                    append("合计 ${displayDecimal(sum)} $measurementUnit")
                    if (usedCount > 1L && mean != null) {
                        append("，平均每${itemClassifier} ${displayDecimal(mean)} $measurementUnit")
                    }
                }
                else -> {
                    append("合计 ${displayDecimal(sum)} $measurementUnit，平均每${itemClassifier} ${displayDecimal(mean!!)} $measurementUnit")
                }
            }
            if (missingCount > 0L) {
                append("；另有 $missingCount ${itemClassifier}数值未填，未计入分母")
            }
            if (findEarliest && earliestSummary != null) {
                val e = earliestSummary!!
                append("；最早一条是 ${e.s("date")} 的「${e.s("title")}」${displayDecimal(e.s("value"))} $measurementUnit")
            }
            append("。")
        }
    }

    val effectiveLookupFilter = when {
        method == "MAX" && maxSummary != null && filter.recentLimit == 0 -> filter.copy(recordId = maxSummary!!.s("id"))
        method == "MIN" && minSummary != null && filter.recentLimit == 0 -> filter.copy(recordId = minSummary!!.s("id"))
        else -> filter
    }

    return obj(
        "metricId" to (filter.metricId ?: ""),
        "method" to method,
        "value" to aggregatedValue?.stripTrailingZeros()?.toPlainString(),
        "sum" to sum.stripTrailingZeros()?.toPlainString(),
        "mean" to mean?.let { displayDecimal(it) },
        "min" to min?.stripTrailingZeros()?.toPlainString(),
        "max" to max?.stripTrailingZeros()?.toPlainString(),
        "median" to medianVal?.stripTrailingZeros()?.toPlainString(),
        "latestValue" to latestSnapshotVal?.stripTrailingZeros()?.toPlainString(),
        "unit" to resultUnit,
        "measurementUnit" to measurementUnit,
        "count" to usedCount,
        "recordCount" to recordCount,
        "usedCount" to usedCount,
        "missingCount" to missingCount,
        "zeroCount" to zeroCount,
        "from" to filter.from,
        "to" to filter.to,
        "earliestRecord" to earliestSummary,
        "latestRecord" to latestSummary,
        "minRecord" to minSummary,
        "maxRecord" to maxSummary,
        "lookup" to effectiveLookupFilter.toJson(),
        "fullLookup" to filter.toJson(),
        "querySummary" to summary
    )
}

internal fun AtlasStore.lookupRecords(args: JSONObject): JSONObject {
    val filter = RecordFilter.fromJson(args)
    val offset = args.optInt("offset").coerceAtLeast(0)
    val requestedLimit = args.optInt("limit", 30).coerceIn(1, 100)
    val limit = if (filter.recentLimit in 1 until requestedLimit) filter.recentLimit else requestedLimit
    val rows = lookupRows(filter, offset, limit + 1)
    val more = rows.size > limit
    val records = rows.take(limit).map { row ->
        if (row.isTimelineNote() && filter.recordId.isBlank() && row.s("raw_input").length > 600) {
            row.copyJson().put("raw_input", row.s("raw_input").take(600))
                .put("note", row.s("note").take(600)).put("hasFullNote", true)
        } else row
    }
    val out = filter.toJson().put("lookup", filter.toJson()).put("records", JSONArray(records))
        .put("offset", offset).put("limit", limit).put("hasMore", more)
        .put("totalCount", records.size)
        .apply { if (more) put("nextOffset", offset.toLong() + limit) }
    val aggMethod = args.s("aggregateMethod").ifBlank {
        if (args.optBoolean("withSummary") || args.optBoolean("summarizeMeals")) "MEAN" else ""
    }
    if (aggMethod.isNotBlank()) {
        val agg = aggregateFiltered(filter, aggMethod, findEarliest = args.optBoolean("findEarliest") || args.optBoolean("findEarliestMeal"))
        val total = agg.optLong("recordCount")
        out.put("totalCount", total)
            .put("usedCount", agg.optLong("usedCount"))
            .put("missingCount", agg.optLong("missingCount"))
            .put("sum", agg.s("sum"))
            .put("mean", agg.s("mean"))
            .put("min", agg.s("min"))
            .put("max", agg.s("max"))
            .put("median", agg.s("median"))
            .put("latestValue", agg.s("latestValue"))
            .put("value", agg.s("value"))
            .put("unit", agg.s("unit"))
            .put("measurementUnit", agg.s("measurementUnit"))
            .put("zeroCount", agg.optLong("zeroCount"))
            .put("method", aggMethod)
            .put("earliestRecord", agg.optJSONObject("earliestRecord"))
            .put("latestRecord", agg.optJSONObject("latestRecord"))
            .put("minRecord", agg.optJSONObject("minRecord"))
            .put("maxRecord", agg.optJSONObject("maxRecord"))
            .put("fullLookup", agg.optJSONObject("fullLookup"))
            .put("querySummary", agg.s("querySummary"))
        val updatedLookup = agg.optJSONObject("lookup")
        if (updatedLookup != null) {
            val updatedFilter = RecordFilter.fromJson(updatedLookup)
            if (updatedFilter != filter) {
                val updatedRows = lookupRows(updatedFilter, offset, limit + 1)
                out.put("lookup", updatedLookup)
                out.put("records", JSONArray(updatedRows.take(limit)))
                out.put("hasMore", updatedRows.size > limit)
            }
        }
    }
    return out
}

internal val recordAbsenceClaim = Regex("没(?:有|能)?(?:找到|查到|看到|查出)|未(?:找到|查到|看到|查出|发现).{0,8}(?:记录|数据)|(?:没有|不存在|暂无|并无|零条|0条)(?:符合条件的|这条|相关|任何)?(?:记录|数据)")
private val earlierMention = Regex("之前|以前|更早|往前|早些|原来|(?:前|近|过去)几[天日]")
private val earlierInquiry = Regex("有[吗啊吧么？?]?$|看看|看一下|查查|查一下|也算|算上|加上|包括|补上|纳入")
private val recordInquiry = Regex("(?:查|找|看).{0,18}(?:记录|数据|历史)|(?:有|还在)(?:吗|么|没有|[？?])|有没有|(?:也有|不是有)|记录(?:在哪|还有)|(?:之前|以前|更早|历来|历史).{0,12}(?:记过|写过|买过|花过|收过|记录|数据|什么|哪些)")
private val mutationLead = Regex("^(?:请|帮我|给我|麻烦)*(?:记录|记(?:一下|下|一笔)|补记|修改|更正|删除|取消)")
private val calendarDay = Regex("\\d{4}-\\d{1,2}-\\d{1,2}|(?:\\d{4}年)?\\d{1,2}月\\d{1,2}(?:日|号)?|今天|昨天|前天|那天")

internal fun historyLookupIntent(input: String): Boolean {
    val text = compactHistoryInput(input)
    return !mutationLead.containsMatchIn(text) && (recordInquiry.containsMatchIn(text) ||
        earlierMention.containsMatchIn(text) && earlierInquiry.containsMatchIn(text))
}

internal fun compactHistoryInput(input: String) =
    Normalizer.normalize(input, Normalizer.Form.NFKC).filterNot(Char::isWhitespace).trimEnd('。', '!', '！', '?', '？')

internal fun explicitHistoryDate(text: String, today: LocalDate): Pair<MatchResult, LocalDate>? {
    val match = calendarDay.findAll(text).singleOrNull() ?: return null
    val value = match.value
    val day = when (value) {
        "今天" -> today
        "昨天" -> today.minusDays(1)
        "前天" -> today.minusDays(2)
        else -> runCatching {
            val parts = Regex("\\d+").findAll(value).map { it.value.toInt() }.toList()
            if (parts.size == 3) LocalDate.of(parts[0], parts[1], parts[2])
            else LocalDate.of(today.year, parts[0], parts[1])
        }.getOrNull()
    } ?: return null
    return match to day
}

internal fun AtlasStore.latestHistoryDay(metricIds: List<String>, through: LocalDate = LocalDate.of(9999, 12, 31)): LocalDate? {
    val end = through.toString()
    val facts = if (metricIds.isEmpty()) {
        query("SELECT MAX(local_date) day FROM atlas_facts WHERE deleted=0 AND local_date<=?", arrayOf(end))
    } else metricIds.map { id ->
        query("SELECT MAX(local_date) day FROM atlas_facts WHERE metric_id=? AND deleted=0 AND local_date<=?", arrayOf(id, end)).single()
    }
    val notes = if (metricIds.isEmpty()) {
        query("SELECT MAX(local_date) day FROM atlas_events WHERE source='text' AND deleted=0 AND local_date<=?", arrayOf(end))
    } else emptyList()
    return (facts + notes).mapNotNull { it.s("day").takeIf(String::isNotBlank)?.let(LocalDate::parse) }.maxOrNull()
}

internal fun historyQueryPlan(input: String, vararg operations: Pair<String, JSONObject>): JSONObject =
    obj("title" to "查询记录", "rawInput" to input, "requestId" to uid(), "local" to true,
        "steps" to JSONArray(operations.mapIndexed { index, (action, args) ->
            obj("stepId" to "s${index + 1}", "actionId" to action, "args" to args)
        }))

internal fun AtlasStore.historyFollowUp(
    input: String, original: String?, lastAnalysis: JSONObject?, today: LocalDate = LocalDate.now()
): JSONObject? {
    val text = compactHistoryInput(input)
    if (!historyLookupIntent(input) && (original == null || !historyLookupIntent(original))) return null
    val scope = lastAnalysis?.analysisScope()
    val ids = scope?.optJSONArray("metricIds")?.let { array ->
        (0 until array.length()).map(array::getString)
    }.orEmpty()
    val from = scope?.s("from")?.takeIf(String::isNotBlank)?.let(LocalDate::parse)
    val to = scope?.s("to")?.takeIf(String::isNotBlank)?.let(LocalDate::parse)
    val dated = explicitHistoryDate(text, today)
    if (dated == null && earlierMention.containsMatchIn(text) && earlierInquiry.containsMatchIn(text)) {
        val recentRecord = recentRecordOperations().firstOrNull()?.optJSONArray("records")?.objects()?.firstOrNull()
        val recentMetricId = recentRecord?.s("metric_id").orEmpty()
        val scope = lastAnalysis?.analysisScope()
        val analysisMetricIds = scope?.optJSONArray("metricIds")?.let { arr ->
            (0 until arr.length()).map(arr::getString)
        }.orEmpty()

        val shouldFollowRecent = recentRecord != null && recentMetricId.isNotBlank() &&
            (lastAnalysis == null || recentMetricId !in analysisMetricIds)

        if (shouldFollowRecent) {
            val zone = runCatching { ZoneId.of(recentRecord.s("zone")) }.getOrDefault(ZoneId.systemDefault())
            val recordDate = LocalDate.parse(recentRecord.s("local_date"))
            val recordEndDate = runCatching { Instant.parse(recentRecord.s("end_at")).atZone(zone).toLocalDate() }.getOrDefault(recordDate)
            val endDay = maxOf(today, recordEndDate, recordDate)
            val prior = latestHistoryDay(listOf(recentMetricId), recordDate.minusDays(1))
            if (prior != null && java.time.temporal.ChronoUnit.DAYS.between(prior, endDay) > 3660) {
                return historyQueryPlan(input, "atlas.query" to RecordFilter(
                    metricId = recentMetricId, to = recordDate.minusDays(1).toString()
                ).toJson())
            }
            val startDay = minOf(prior ?: endDay.minusDays(6), endDay.minusDays(6)).coerceAtLeast(endDay.minusDays(3660))
            val args = obj("metricId" to recentMetricId, "from" to startDay.toString(), "to" to endDay.toString())
            return historyQueryPlan(input, "atlas.analyze" to args)
        }

        val ids = analysisMetricIds
        val from = scope?.s("from")?.takeIf(String::isNotBlank)?.let(LocalDate::parse)
        val to = scope?.s("to")?.takeIf(String::isNotBlank)?.let(LocalDate::parse)
        if (from != null && to != null) {
            val prior = latestHistoryDay(ids, from.minusDays(1))
            if (prior != null && java.time.temporal.ChronoUnit.DAYS.between(prior, to) <= 3660) {
                val widened = scope.copyJson().put("from", minOf(prior, from.minusDays(6)).coerceAtLeast(to.minusDays(3660)).toString())
                return historyQueryPlan(input, "atlas.analyze" to widened)
            }
            return historyQueryPlan(input, "atlas.query" to RecordFilter(metricId = ids.singleOrNull(),
                to = from.minusDays(1).toString()).toJson())
        }
    }
    if (dated == null) return null

    val (mention, date) = dated
    val remaining = text.removeRange(mention.range)
    val referenceOnly = remaining.matches(Regex("(?:那|那天|当天|的|就|呢|也|还|不是|有|没|没有|吗|么|啊|吧|[，,？?]){0,14}"))
    if (!referenceOnly) return null
    val day = date.toString()
    val filter = RecordFilter(metricId = ids.singleOrNull(), from = day, to = day)
    val byOccurrence = lookupRows(filter, 0, 1).isNotEmpty()
    val byEntry = filter.copy(order = TimelineOrder.ENTRY)
    val broad = RecordFilter(from = day, to = day)
    val broadByEntry = broad.copy(order = TimelineOrder.ENTRY)
    val chosen = when {
        byOccurrence -> filter
        lookupRows(byEntry, 0, 1).isNotEmpty() -> byEntry
        filter.metricId != null && lookupRows(broad, 0, 1).isNotEmpty() -> broad
        filter.metricId != null && lookupRows(broadByEntry, 0, 1).isNotEmpty() -> broadByEntry
        lookupRows(broad, 0, 1).isNotEmpty() -> broad
        lookupRows(broadByEntry, 0, 1).isNotEmpty() -> broadByEntry
        else -> filter
    }
    return historyQueryPlan(input, "atlas.query" to chosen.toJson())
}
