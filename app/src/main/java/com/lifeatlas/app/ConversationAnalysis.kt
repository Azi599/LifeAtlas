package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.LocalDate
import java.time.temporal.ChronoUnit

internal val conversationalAnalysis = Regex("^(?:能不能|请|帮我|给我|我想)*\\s*(?:分析|解读|点评)(?!页|功能)")
private val chartTypes = setOf("line", "bar", "heatmap", "ring", "pie")

private data class ConversationChartSpec(
    val id: String,
    val title: String = "",
    val style: String = "",
    val field: String = "",
    val window: AnalysisWindow? = null
)

internal fun AtlasStore.conversationAnalysis(request: JSONObject): JSONObject = synchronized(this) {
    val viewId = request.s("objectId")
    val view = viewId.takeIf(String::isNotBlank)?.let { id ->
        one("atlas_objects", id)?.takeIf { it.optInt("archived") == 0 }
            ?: error("没有找到可用的分析视图")
    }
    val components = view?.let(::analysisComponents).orEmpty()
    val today = LocalDate.now()
    val mode = request.s("mode", "overview")
    require(mode in setOf("overview", "time", "finance", "activity")) { "请选择分析内容" }
    val chartType = request.s("chart").takeIf { it in chartTypes }?.let(::normalizeChartStyle)
    val places = request.optInt("decimals", -1).takeIf { it in 0..8 }
    val reqFromStr = request.s("from")
    val reqToStr = request.s("to")
    if (reqFromStr.isNotBlank() && reqToStr.isNotBlank()) {
        val rf = LocalDate.parse(reqFromStr)
        val rt = LocalDate.parse(reqToStr)
        require(rf <= rt && ChronoUnit.DAYS.between(rf, rt) <= 3660) { "请选择十年以内的有效日期范围" }
    }
    val hasExplicitDateOverride = reqFromStr.isNotBlank() || reqToStr.isNotBlank() ||
        request.s("dateMode").isNotBlank() || request.s("date").isNotBlank() ||
        parseRelativeWindowDays(request) != null

    val assetGroupId = request.s("assetGroupId").takeIf(String::isNotBlank)
    val explicitGroup = assetGroupId?.let { gid -> assetGroups().firstOrNull { it.id == gid } }
    val ids = request.optJSONArray("metricIds") ?: JSONArray()
    val rawSpecified = (listOf(request.s("metricId")) + (0 until ids.length()).map(ids::optString))
        .filter(String::isNotBlank).distinct()
    val specified = if (rawSpecified.isEmpty() && explicitGroup != null) {
        explicitGroup.members.map { it.s("id") }
    } else {
        rawSpecified
    }

    val charts: List<JSONObject>
    val metricIds: List<String>
    val from: LocalDate
    val to: LocalDate

    if (view != null) {
        val chartComponents = components.filter { it.s("component") == "chart" }
        val chartMetricIds = chartComponents.mapNotNull { it.s("metricId").takeIf(String::isNotBlank) }.toSet()
        val viewComponents = if (chartComponents.isNotEmpty()) {
            components.filter { comp ->
                comp.s("component") == "chart" ||
                    (comp.s("component") == "summary" && comp.s("metricId") !in chartMetricIds)
            }
        } else {
            components
        }.take(8)
        require(viewComponents.isNotEmpty()) { "请选择带有指标图表的分析视图" }

        val componentEntries = viewComponents.map { comp ->
            val compRawIds = comp.optJSONArray("metricIds")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
            }.orEmpty()
            val compSingleId = comp.s("metricId").takeIf(String::isNotBlank)
            val compSavedCenterId = comp.s("centerMetricId").takeIf(String::isNotBlank)
            val compSavedProjection = comp.s("projection").trim()
            val compIsComposition = compRawIds.size > 1 ||
                (compSingleId == null && compRawIds.isNotEmpty()) ||
                compSavedCenterId != null ||
                compSavedProjection == "ACCOUNT_BALANCE" || comp.s("assetGroupId").isNotBlank()
            Triple(comp, compIsComposition, (compRawIds + listOfNotNull(compSingleId)).distinct())
        }

        val allComposition = componentEntries.all { it.second }
        if (allComposition && chartType != null) {
            require(chartType in setOf("ring", "bar")) { "当前构成图仅支持占比图或柱状图" }
        }
        val singleMetricCount = componentEntries.count { !it.second }
        val reqMetricId = request.s("metricId")
        val reqFieldId = request.s("fieldId")

        val rawCharts = componentEntries.map { (comp, compIsComposition, compMetricIds) ->
            val compWindow = if (!hasExplicitDateOverride) {
                resolveComponentWindow(comp, isMultiMetric = compIsComposition, today = today).window
            } else {
                resolveRequestOverrideWindow(request, comp, isMultiMetric = compIsComposition, today = today)
            }
            if (compIsComposition) {
                val compCenterId = request.s("centerMetricId").ifBlank { comp.s("centerMetricId") }.takeIf(String::isNotBlank)
                val saved = comp.s("chart").takeIf(String::isNotBlank)
                val style = normalizeChartStyle(
                    chartType?.takeIf { it in setOf("ring", "bar") } ?: saved ?: "ring"
                ).takeIf { it in setOf("ring", "bar") } ?: "ring"
                val compTitle = comp.s("title").ifBlank { request.s("title") }.ifBlank { view.s("title") }
                compositionChart(compMetricIds, compCenterId, compWindow, places, compTitle, style = style,
                    assetGroupRef = comp.s("assetGroupId"), accountProjection = comp.s("projection") == "ACCOUNT_BALANCE")
            } else {
                val targetId = compMetricIds.firstOrNull().orEmpty()
                val applyReqField = reqFieldId.isNotBlank() && (singleMetricCount == 1 || reqMetricId == targetId)
                val fieldId = if (applyReqField) reqFieldId else comp.s("fieldId")
                val compConfig = one("atlas_objects", targetId)?.let { JSONObject(it.s("config", "{}")) }
                val supported = supportedChartStylesForComponent(comp, compConfig)
                val preferredStyle = chartType?.takeIf { singleMetricCount == 1 || it in supported }
                val spec = ConversationChartSpec(
                    id = targetId,
                    title = comp.s("title"),
                    style = normalizeChartStyle(comp.s("chart")),
                    field = fieldId,
                    window = compWindow
                )
                metricChart(spec, compWindow, preferredStyle, places)
            }
        }
        val titleCounts = rawCharts.groupingBy { it.s("title") }.eachCount()
        charts = rawCharts.map { chart ->
            val cTitle = chart.s("title")
            if ((titleCounts[cTitle] ?: 0) > 1) {
                val cFrom = chart.s("from")
                val cTo = chart.s("to")
                val suffix = if (cFrom == cTo) cFrom else "$cFrom–$cTo"
                chart.copyJson().put("title", "$cTitle（$suffix）")
            } else chart
        }
        metricIds = componentEntries.flatMap { it.third }.filter(String::isNotBlank).distinct()
        val chartFroms = charts.mapNotNull { runCatching { LocalDate.parse(it.s("from")) }.getOrNull() }
        val chartTos = charts.mapNotNull { runCatching { LocalDate.parse(it.s("to")) }.getOrNull() }
        from = chartFroms.minOrNull() ?: today
        to = chartTos.maxOrNull() ?: today
    } else {
        val centerId = request.s("centerMetricId").ifBlank {
            explicitGroup?.carrierMetrics?.firstOrNull()?.s("id") ?: explicitGroup?.id.orEmpty()
        }
        val specs = specified.map { ConversationChartSpec(it, field = request.s("fieldId")) }.take(8)
        metricIds = specified
        val explicitCarriers = explicitCompositeCarrierIds()
        val allAccountMetrics = metricIds.isNotEmpty() && metricIds.all { id ->
            val obj = one("atlas_objects", id)
            val cfg = runCatching { JSONObject(obj?.s("config", "{}") ?: "{}") }.getOrNull()
            obj?.s("type") == DataLogicContracts.TYPE_ASSET_GROUP ||
                (cfg != null && Units.currency(cfg.s("unit")) == "CNY" &&
                    (cfg.s("role") in setOf("balance", "accountChange") || isMetricCompositeCarrier(obj!!, explicitCarriers)))
        }
        val isComposition = assetGroupId != null ||
            (metricIds.size > 1 && (
                chartType in setOf("ring", "bar") ||
                    centerId.isNotBlank() ||
                    allAccountMetrics ||
                    request.s("projection") == "ACCOUNT_BALANCE"
                )) ||
            (metricIds.size == 1 && (
                centerId.isNotBlank() ||
                    request.s("projection") == "ACCOUNT_BALANCE" ||
                    one("atlas_objects", metricIds.single())?.let {
                        it.s("type") == DataLogicContracts.TYPE_ASSET_GROUP || isMetricCompositeCarrier(it, explicitCarriers)
                    } == true
                ))
        if (isComposition && chartType != null) {
            require(chartType in setOf("ring", "bar")) { "当前构成图仅支持占比图或柱状图" }
        }
        val window = if (hasExplicitDateOverride) {
            resolveRequestOverrideWindow(request, null, isMultiMetric = isComposition, today = today)
        } else {
            val isLive = request.s("dateMode") == "CURRENT" || isComposition || allAccountMetrics
            val lastDay = if (metricIds.isNotEmpty() && !allAccountMetrics && !isLive) latestHistoryDay(metricIds, today) else null
            val end = lastDay?.takeIf { it < today.minusDays(29) } ?: today
            val start = if (isLive) end else end.minusDays(29)
            AnalysisWindow(start, end)
        }
        from = window.from
        to = window.to
        val compositionStyle = if (isComposition) {
            normalizeChartStyle(chartType ?: "ring").takeIf { it in setOf("ring", "bar") } ?: "ring"
        } else "ring"
        charts = when {
            isComposition -> listOf(
                compositionChart(
                    metricIds, centerId.ifBlank { null }, window, places,
                    request.s("title").ifBlank { explicitGroup?.title.orEmpty() },
                    style = compositionStyle, assetGroupRef = assetGroupId,
                    accountProjection = request.s("projection") == "ACCOUNT_BALANCE"
                )
            )
            specs.isNotEmpty() -> specs.take(4).map { metricChart(it, window, chartType, places) }
            else -> overviewCharts(window, mode, chartType, places)
        }
    }

    val title = request.s("title").takeIf(String::isNotBlank)
        ?: view?.s("title") ?: charts.singleOrNull()?.s("title") ?: when (mode) {
        "time" -> "活动时间"
        "finance" -> "收支分析"
        "activity" -> "记录活动"
        else -> "生活总览"
    }
    val earlier = latestHistoryDay(metricIds, from.minusDays(1))
    val scope = obj("mode" to mode, "metricIds" to JSONArray(metricIds), "objectId" to viewId,
        "assetGroupId" to (assetGroupId ?: charts.singleOrNull()?.s("assetGroupId")),
        "fieldId" to request.s("fieldId"), "chart" to chartType, "decimals" to places,
        "from" to from.toString(), "to" to to.toString(), "previousRecordDay" to earlier?.toString(), "title" to title)
    val observation = if (earlier != null && charts.none(::chartHasData)) "这段日期内暂无数据。可以查看更早的记录。"
        else localObservation(charts)
    val analysis = obj("title" to title, "from" to from.toString(), "to" to to.toString(),
        "charts" to JSONArray(charts), "observation" to observation, "viewId" to viewId, "scope" to scope,
        "request" to request.copyJson())
    obj("analysis" to analysis)
}

private fun resolveRequestOverrideWindow(
    request: JSONObject,
    component: JSONObject?,
    isMultiMetric: Boolean,
    today: LocalDate
): AnalysisWindow {
    val reqFromStr = request.s("from")
    val reqToStr = request.s("to")
    if (reqFromStr.isNotBlank() && reqToStr.isNotBlank()) {
        val from = LocalDate.parse(reqFromStr)
        val to = LocalDate.parse(reqToStr)
        require(from <= to && ChronoUnit.DAYS.between(from, to) <= 3660) { "请选择十年以内的有效日期范围" }
        return AnalysisWindow(from, to)
    }
    if (reqFromStr.isNotBlank()) {
        val from = LocalDate.parse(reqFromStr)
        val to = maxOf(from, today)
        require(ChronoUnit.DAYS.between(from, to) <= 3660) { "请选择十年以内的有效日期范围" }
        return AnalysisWindow(from, to)
    }
    if (reqToStr.isNotBlank()) {
        val to = LocalDate.parse(reqToStr)
        val isLive = isMultiMetric || component?.s("dateMode") == "CURRENT" || request.s("dateMode") == "CURRENT"
        val from = if (isLive) to else to.minusDays(29)
        return AnalysisWindow(from, to)
    }
    val probe = request.copyJson().apply {
        if (component != null) {
            if (s("projection").isBlank() && component.s("projection").isNotBlank()) put("projection", component.s("projection"))
            if (s("centerMetricId").isBlank() && component.s("centerMetricId").isNotBlank()) put("centerMetricId", component.s("centerMetricId"))
            if (optJSONArray("metricIds") == null && component.optJSONArray("metricIds") != null) put("metricIds", component.optJSONArray("metricIds"))
        }
    }
    val resolved = resolveComponentWindow(probe, isMultiMetric = isMultiMetric, today = today).window
    require(resolved.from <= resolved.to && ChronoUnit.DAYS.between(resolved.from, resolved.to) <= 3660) { "请选择十年以内的有效日期范围" }
    return resolved
}

private fun AtlasStore.metricChart(
    spec: ConversationChartSpec, window: AnalysisWindow, preferred: String?, places: Int?
): JSONObject {
    val metric = one("atlas_objects", spec.id)
    require(metric != null && metric.s("type") == "METRIC" && metric.optInt("archived") == 0) { "请选择可用的指标" }
    val config = JSONObject(metric.s("config", "{}"))
    val field = spec.field.takeIf(String::isNotBlank)?.let { id ->
        config.optJSONArray("fields")?.objects()?.firstOrNull { it.s("id") == id } ?: error("没有找到需要分析的字段")
    }
    val style = preferred ?: spec.style.takeIf { it in chartTypes } ?: if (config.s("kind") == "SNAPSHOT") "line" else "bar"
    val monthly = style != "heatmap" && ChronoUnit.DAYS.between(window.from, window.to) >= 90
    val data = metricAnalysisData(spec.id, config, window, monthly, field = field)
    val source = when {
        data.sources.isNotEmpty() -> null
        field != null -> AnalysisRecordKind.FIELD
        data.countsWithoutValues -> AnalysisRecordKind.COUNT
        else -> AnalysisRecordKind.VALUE
    }
    val precision = places ?: displayPlaces(field ?: config).takeUnless { data.countsWithoutValues }
    val values = data.points.mapNotNull { it.s("value").toBigDecimalOrNull() }
    val title = spec.title.ifBlank { metric.s("title") } + (field?.s("title")?.let { " · $it" } ?: "")
    val mean = values.takeIf { it.isNotEmpty() && !monthly && !data.countsWithoutValues }?.let(MathEngine::mean)
    val sleep = isSleepMetric(metric.s("title"), config)
    val preferMean = sleep && mean != null && field == null
    return analysisChart(window, title, style, monthly, source,
        label = if (preferMean) "每个有记录日的平均时长" else data.summary,
        value = if (preferMean) mean else data.value, unit = data.unit,
        points = data.points, slices = data.slices, places = precision).apply {
        put("metricId", spec.id)
        put("fieldId", spec.field)
        put("recordMethod", data.seriesMethod)
        put("reason", data.reason)
        if (data.sources.isNotEmpty()) put("calculationSources", JSONArray(data.sources))
        put("summaryUnit", if (preferMean) data.unit else data.summaryUnit)
        put("records", data.records)
        put("missing", data.missingValues)
        put("sleep", sleep)
        put("low", values.minOrNull()?.toPlainString())
        put("high", values.maxOrNull()?.toPlainString())
        put("mean", mean?.toPlainString())
        put("latest", data.lastRecord?.toString())
    }
}

internal fun AtlasStore.compositionChart(
    metricIds: List<String>, centerMetricId: String?, window: AnalysisWindow,
    places: Int?, title: String = "", style: String = "ring",
    assetGroupRef: String? = null, accountProjection: Boolean = false
): JSONObject = synchronized(this) {
    val resolvedStyle = normalizeChartStyle(style).takeIf { it in setOf("ring", "bar") } ?: "ring"
    val requested = metricIds.distinct()
    val objects = requested.mapNotNull { id -> one("atlas_objects", id)?.takeIf { it.optInt("archived") == 0 } }
    val metrics = objects.filter { it.s("type") == "METRIC" }
    val center = centerMetricId?.takeIf(String::isNotBlank)?.let {
        one("atlas_objects", it)?.takeIf { row -> row.optInt("archived") == 0 }
    }
    val groups = assetGroups()
    val carriers = explicitCompositeCarrierIds()
    val directGroup = objects.singleOrNull()?.takeIf {
        it.s("type") == DataLogicContracts.TYPE_ASSET_GROUP || isMetricCompositeCarrier(it, carriers)
    }?.s("id")
    val boundByCenter = groups.singleOrNull { spec ->
        spec.id == centerMetricId || spec.carrierMetrics.any { it.s("id") == centerMetricId }
    }?.id
    val groupRef = assetGroupRef?.takeIf(String::isNotBlank) ?: directGroup ?: boundByCenter
    val configs = metrics.map { JSONObject(it.s("config", "{}")) }
    val centerConfig = center?.let { JSONObject(it.s("config", "{}")) }
    val finance = groupRef != null || accountProjection || configs.none { it.s("role") in setOf("income", "expense") } &&
        (configs.any { it.s("role") in setOf("balance", "accountChange") } ||
            centerConfig != null && Units.currency(centerConfig.s("unit")) == "CNY" &&
            configs.isNotEmpty() && configs.all { it.s("kind") == "SNAPSHOT" })

    if (finance) {
        val asOf = window.to.toString()
        val valuation = if (groupRef != null) evaluateAssetGroup(groupRef, asOf) else {
            val issues = mutableListOf<String>()
            if (requested.size != metricIds.size) issues += "同一指标重复出现在构成中"
            if (metrics.size != requested.size) issues += "有成员已归档或不存在"
            val members = metrics.filter { row ->
                val config = JSONObject(row.s("config", "{}"))
                val valid = !isMetricCompositeCarrier(row, carriers) &&
                    (config.s("kind") == "SNAPSHOT" && config.s("role") in setOf("", "balance") ||
                        config.s("kind") == "CHANGE" && config.s("role") == "accountChange")
                if (!valid) issues += "「${row.s("title")}」不是可合并的账户余额"
                valid
            }
            evaluateAssetMembers(AssetGroupSpec("", center?.s("title") ?: "总额", "元",
                members, listOfNotNull(center?.takeIf { it.s("type") == "METRIC" }),
                issues, ""), asOf)
        }
        return@synchronized accountCompositionChart(valuation, window, title, resolvedStyle, places).apply {
            centerMetricId?.let { put("centerMetricId", it) }
            put("caliber", if (groupRef == null) "account_projection" else "asset_group")
        }
    }

    require(metrics.isNotEmpty()) { "请选择可用的指标" }
    val unit = configs.first().s("unit")
    val slices = metrics.zip(configs).mapNotNull { (metric, cfg) ->
        val inputUnit = cfg.s("unit")
        require(inputUnit == unit || Units.isTime(inputUnit) && Units.isTime(unit) ||
            Units.currency(inputUnit) == "CNY" && Units.currency(unit) == "CNY") { "构成图要求分项单位一致" }
        val method = cfg.s("aggregate", if (cfg.s("kind") == "SNAPSHOT") "LAST_SNAPSHOT" else "SUM")
        val rollup = aggregate(metric.s("id"), window.from.toString(), window.to.toString(), method)
        val amount = rollup.s("value").toBigDecimalOrNull() ?: return@mapNotNull null
        val display = if (cfg.s("role") == "expense" && method != "COUNT") amount.negate() else amount
        val value = Units.convert(display, rollup.s("unit", inputUnit), unit)
        value.takeIf { it.signum() >= 0 }?.let { ChartSlice(metric.s("title"), it) }
    }
    val complete = slices.size == requested.size
    val total = MathEngine.sum(slices.map { it.value })
    val centerLabel = center?.s("title") ?: "总额"
    analysisChart(window, title.ifBlank { if (center != null) "${centerLabel}构成" else "构成" },
        resolvedStyle, false, null, label = if (complete) centerLabel else "已知小计",
        value = total.takeIf { slices.isNotEmpty() }, unit = unit, slices = slices, places = places
    ).apply {
        put("metricIds", JSONArray(requested))
        put("total", if (complete) total.stripTrailingZeros().toPlainString() else JSONObject.NULL)
        put("complete", complete)
        put("targetDate", window.to.toString())
        put("records", slices.size)
        put("samples", slices.size)
    }
}

internal fun accountCompositionChart(
    valuation: JSONObject, window: AnalysisWindow, title: String = "", style: String = "ring", places: Int? = 2
): JSONObject {
    val items = valuation.optJSONArray("items")?.objects().orEmpty()
    val label = valuation.s("title").ifBlank { "总资产" }
    val known = valuation.s("value").toBigDecimalOrNull()
    val reason = valuation.s("reason")
    val count = items.count { !it.isNull("value") }
    return analysisChart(window, title.ifBlank { "${label}构成" }, style, false, null,
        label = label, value = known, unit = valuation.s("unit", "元"), places = places).apply {
        put("slices", JSONArray(items))
        put("metricIds", JSONArray(items.map { it.s("metricId") }))
        valuation.s("groupId").takeIf(String::isNotBlank)?.let { put("assetGroupId", it) }
        put("targetDate", window.to.toString())
        put("asOf", window.to.toString())
        put("epoch", valuation.optLong("epoch"))
        put("accountComposition", true)
        put("status", valuation.s("status"))
        put("complete", known != null)
        put("allowsShares", valuation.optBoolean("allowsShares"))
        put("unknownCount", items.size - count)
        put("confirmedTotal", if (count > 0) valuation.opt("confirmedTotal") else JSONObject.NULL)
        put("total", known?.stripTrailingZeros()?.toPlainString() ?: JSONObject.NULL)
        if (reason.isNotBlank()) put("reason", reason)
        valuation.optJSONArray("conflicts")?.takeIf { it.length() > 0 }?.let { put("conflicts", it) }
        val warnings = valuation.optJSONArray("issues")?.objects().orEmpty().map { it.s("message") }.distinct()
        if (warnings.isNotEmpty()) put("warnings", JSONArray(warnings))
        valuation.optJSONObject("independentMeasurement")?.let { put("independentMeasurement", it) }
        put("records", count)
        put("samples", items.size)
    }
}

private fun AtlasStore.overviewCharts(
    window: AnalysisWindow, mode: String, requestedStyle: String?, places: Int?
): List<JSONObject> = buildList {
    val style = requestedStyle ?: "bar"
    val monthly = style != "heatmap" && ChronoUnit.DAYS.between(window.from, window.to) >= 90
    if (mode in setOf("overview", "activity")) {
        val activity = recordActivity(window)
        add(analysisChart(window, "记录活动", style, monthly, AnalysisRecordKind.ACTIVITY,
            label = "记录数量", value = activity.total.toBigDecimal(), unit = "条", points = activity.series(monthly),
            places = null).put("records", activity.total).put("notes", activity.notes))
    }
    if (mode in setOf("overview", "time")) {
        val time = timeComposition(window.from, window.to)
        for ((label, items) in listOf("时间占比" to time.timed, "仅填写时长" to time.untimed)) {
            if (items.isEmpty()) continue
            val slices = items.entries.sortedByDescending { it.value }.map { ChartSlice(it.key, it.value) }
            add(analysisChart(window, label, "ring", false, null, label,
                MathEngine.sum(slices.map { it.value }), "秒", slices = slices, places = places).apply {
                if (label == "时间占比") put("basis", timeCompositionBasisNote())
            })
        }
    }
    if (mode in setOf("overview", "finance")) {
        for (cash in cashflow(window.from.toString(), window.to.toString())) {
            val slices = cash.optJSONArray("spending")?.objects().orEmpty().mapNotNull { entry ->
                entry.s("value").toBigDecimalOrNull()?.takeIf { it.signum() > 0 }?.let { ChartSlice(entry.s("title"), it) }
            }.sortedByDescending { it.value }
            add(analysisChart(window, "收支", "ring", false, null, "净额", cash.s("net").toBigDecimalOrNull(),
                cash.s("unit"), slices = slices, places = places).put("cash", obj("income" to cash.opt("income"),
                "expense" to cash.opt("expense"), "missing" to cash.opt("missingCount"))))
        }
    }
}

private fun analysisChart(
    window: AnalysisWindow, title: String, style: String, monthly: Boolean, source: AnalysisRecordKind?,
    label: String, value: BigDecimal?, unit: String, points: List<JSONObject> = emptyList(),
    slices: List<ChartSlice> = emptyList(), places: Int? = null
): JSONObject = obj(
    "title" to title, "from" to window.from.toString(), "to" to window.to.toString(),
    "style" to style, "monthly" to monthly, "source" to source?.name, "summary" to label,
    "value" to value?.stripTrailingZeros()?.toPlainString(), "unit" to unit, "decimals" to places,
    "samples" to points.count { it.s("value").isNotBlank() },
    "points" to JSONArray(points.map { obj("date" to it.s("date"), "value" to it.opt("value"), "count" to it.opt("count")) }),
    "slices" to JSONArray(slices.map { obj("name" to it.name, "value" to it.value.stripTrailingZeros().toPlainString()) })
)

internal fun studyCharts(analysis: JSONObject): List<JSONObject> = analysis.optJSONArray("charts")?.objects().orEmpty()

internal fun JSONObject.analysisScope(): JSONObject = optJSONObject("scope")?.copyJson() ?: run {
    val charts = studyCharts(this)
    val first = charts.firstOrNull()
    val mode = when (s("title")) {
        "活动时间" -> "time"
        "收支分析" -> "finance"
        "记录活动" -> "activity"
        else -> "overview"
    }
    obj("from" to s("from"), "to" to s("to"), "objectId" to s("viewId"), "title" to s("title"), "mode" to mode,
        "metricIds" to JSONArray(charts.map { it.s("metricId") }.filter(String::isNotBlank).distinct()),
        "fieldId" to first?.s("fieldId"), "chart" to first?.s("style")?.takeIf { it in chartTypes },
        "decimals" to first?.optInt("decimals")?.takeIf { first.has("decimals") && !first.isNull("decimals") })
}

internal fun chartHasData(chart: JSONObject): Boolean = chart.optInt("samples") > 0 ||
    (chart.optJSONArray("slices")?.length() ?: 0) > 0 || chart.optJSONObject("cash") != null

internal fun JSONObject.analysisBlocks(): List<JSONObject> {
    val results = optJSONObject("steps") ?: return emptyList()
    return results.keys().asSequence().mapNotNull { results.optJSONObject(it)?.optJSONObject("analysis") }.toList()
}

internal fun analysisEvidence(chart: JSONObject): JSONObject {
    val points = chart.optJSONArray("points")?.objects().orEmpty().filter { it.s("value").isNotBlank() }
    val recent = points.takeLast(35)
    return obj("title" to chart.s("title").take(100), "from" to chart.s("from"), "to" to chart.s("to"),
        "bucket" to if (chart.optBoolean("monthly")) "month" else "day",
        "statistic" to chart.s("summary"), "value" to chart.opt("value"), "unit" to chart.s("unit"),
        "summaryUnit" to chart.opt("summaryUnit"), "samples" to chart.optInt("samples"),
        "missingValues" to chart.optLong("missing"), "records" to chart.optLong("records"),
        "minimum" to chart.opt("low"), "maximum" to chart.opt("high"), "dailyAverage" to chart.opt("mean"),
        "recentPoints" to JSONArray(recent), "pointsOmitted" to (points.size - recent.size),
        "slices" to JSONArray(chart.optJSONArray("slices")?.objects().orEmpty()
            .sortedByDescending { it.s("value").toBigDecimalOrNull() ?: BigDecimal.ZERO }.take(8)),
        "cash" to chart.optJSONObject("cash")).apply {
        if (chart.optBoolean("accountComposition")) {
            put("asOf", chart.s("asOf"))
            put("caliber", chart.s("caliber"))
            put("complete", chart.optBoolean("complete"))
            put("unknownCount", chart.optInt("unknownCount"))
            put("confirmedTotal", chart.s("confirmedTotal"))
            chart.optJSONObject("independentMeasurement")?.let { put("independentMeasurement", it) }
        }
        if (chart.optBoolean("sleep")) put("attributionBasis", "按记录归属日期汇总（跨夜睡眠不按午夜拆分）")
        else chart.s("basis").takeIf(String::isNotBlank)?.let { put("attributionBasis", it) }
    }
}

private fun localObservation(charts: List<JSONObject>): String {
    val actual = charts.filter(::chartHasData)
    if (actual.isEmpty()) return "这段时间还没有足够的数据。可以切换日期，或者先补记这段时间的记录。"
    val chart = actual.singleOrNull() ?: return ""
    if ((chart.optJSONArray("slices")?.length() ?: 0) > 0 || chart.s("style") in setOf("ring", "pie")) {
        val count = chart.optJSONArray("slices")?.length() ?: 0
        val sum = chart.s("value")
        val unit = chart.s("unit").let { if (it == "CNY") "元" else it }
        val label = chart.s("summary", "总额")
        if (chart.optBoolean("accountComposition")) {
            val asOf = chart.s("asOf")
            val firstConflict = chart.optJSONArray("conflicts")?.optString(0)?.takeIf(String::isNotBlank)
            if (firstConflict != null) {
                return "截至 $asOf，口径尚需确认：$firstConflict"
            }
            return if (!chart.optBoolean("complete")) {
                "截至 $asOf，共 $count 项，其中 ${chart.optInt("unknownCount")} 项待核对（已知分项合计 ${chart.s("confirmedTotal")} $unit）。"
            } else if (sum.isNotBlank()) {
                "截至 $asOf，共 $count 项构成，${label}为 $sum $unit。"
            } else ""
        }
        return if (count > 0 && sum.isNotBlank()) "共 $count 项构成，${label}为 $sum $unit。" else ""
    }
    if (chart.s("source") in setOf("ACTIVITY", "COUNT")) return ""
    val samples = chart.optInt("samples")
    val bin = if (chart.optBoolean("monthly")) "个月" else "天"
    if (samples == 1) return if (chart.optBoolean("sleep"))
        "这一段只有一天带睡眠数值，暂时看不出作息变化。"
    else "这一段只有一个时间点带数值。可以查看这笔记录，积累更多样本后再比较变化。"
    val low = chart.s("low")
    val high = chart.s("high")
    val precision = chart.optInt("decimals", -1).takeIf { it in 0..8 }
    val unit = chart.s("unit").let { if (it == "CNY") "元" else it }
    return if (samples > 1 && low.isNotBlank() && high.isNotBlank())
        "有 $samples ${bin}带数值，记录范围是 ${displayDecimal(low, precision)} 到 ${displayDecimal(high, precision)} $unit。".trim()
    else ""
}
