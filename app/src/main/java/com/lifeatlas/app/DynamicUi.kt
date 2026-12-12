package com.lifeatlas.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth

internal data class ResolvedComponentWindow(
    val window: AnalysisWindow,
    val isLiveCurrent: Boolean,
    val isRolling: Boolean,
    val hasFixedRange: Boolean,
    val explicitAsOfDate: Boolean = false
)

internal fun parseRelativeWindowDays(component: JSONObject): Int? {
    for (key in listOf("days", "windowDays", "relativeDays")) {
        val raw = component.optInt(key, 0)
        if (raw in 1..3660) return raw
    }
    val rel = component.s("relativeRange").ifBlank { component.s("range") }.trim().lowercase()
    if (rel.isBlank()) return null
    if (rel in setOf("today", "1d", "current")) return 1
    Regex("(?:last_|recent_?)?(\\d{1,4})d(?:ays)?|last_(\\d{1,4})_days").matchEntire(rel)?.let { m ->
        val n = (m.groupValues[1].ifBlank { m.groupValues[2] }).toIntOrNull()
        if (n != null && n in 1..3660) return n
    }
    return null
}

internal fun resolveComponentWindow(
    component: JSONObject,
    isMultiMetric: Boolean = false,
    today: LocalDate = LocalDate.now()
): ResolvedComponentWindow {
    val dateMode = component.s("dateMode").trim()
    val projection = component.s("projection").trim()
    val isAccountProjection = projection == "ACCOUNT_BALANCE" ||
        component.s("assetGroupId").isNotBlank() || component.s("centerMetricId").isNotBlank()
    val explicitFrom = runCatching { LocalDate.parse(component.s("from")) }.getOrNull()
    val explicitTo = runCatching { LocalDate.parse(component.s("to")) }.getOrNull()
    val explicitDate = runCatching { LocalDate.parse(component.s("date")) }.getOrNull()
    val rollingDays = parseRelativeWindowDays(component)

    if (dateMode == "CURRENT") {
        if (isAccountProjection) {
            return ResolvedComponentWindow(
                window = AnalysisWindow(today, today),
                isLiveCurrent = true,
                isRolling = false,
                hasFixedRange = false
            )
        }
        if (rollingDays != null) {
            val start = today.minusDays((rollingDays - 1).toLong())
            return ResolvedComponentWindow(
                window = AnalysisWindow(start, today),
                isLiveCurrent = true,
                isRolling = true,
                hasFixedRange = false
            )
        }
    }

    if (explicitFrom != null && explicitTo != null) {
        val orderedFrom = minOf(explicitFrom, explicitTo)
        val orderedTo = maxOf(explicitFrom, explicitTo)
        if (!isAccountProjection && dateMode == "CURRENT") {
            val span = java.time.temporal.ChronoUnit.DAYS.between(orderedFrom, orderedTo).coerceIn(0L, 3660L)
            return ResolvedComponentWindow(
                window = AnalysisWindow(today.minusDays(span), today),
                isLiveCurrent = true,
                isRolling = true,
                hasFixedRange = false
            )
        }
        return ResolvedComponentWindow(
            window = AnalysisWindow(orderedFrom, orderedTo),
            isLiveCurrent = false,
            isRolling = false,
            hasFixedRange = true
        )
    }

    if (explicitFrom != null) {
        val end = maxOf(explicitFrom, today)
        return ResolvedComponentWindow(
            window = AnalysisWindow(explicitFrom, end),
            isLiveCurrent = dateMode == "CURRENT",
            isRolling = dateMode == "CURRENT",
            hasFixedRange = dateMode != "CURRENT"
        )
    }

    if (explicitTo != null) {
        val start = if (isAccountProjection) explicitTo else explicitTo.withDayOfMonth(1)
        return ResolvedComponentWindow(
            window = AnalysisWindow(start, explicitTo),
            isLiveCurrent = false,
            isRolling = false,
            hasFixedRange = true,
            explicitAsOfDate = isAccountProjection
        )
    }

    if (explicitDate != null && dateMode != "CURRENT") {
        return ResolvedComponentWindow(
            window = AnalysisWindow(explicitDate, explicitDate),
            isLiveCurrent = false,
            isRolling = false,
            hasFixedRange = true,
            explicitAsOfDate = true
        )
    }

    if (rollingDays != null && dateMode != "AS_OF") {
        val start = today.minusDays((rollingDays - 1).toLong())
        return ResolvedComponentWindow(
            window = AnalysisWindow(start, today),
            isLiveCurrent = true,
            isRolling = true,
            hasFixedRange = false
        )
    }

    if (dateMode == "CURRENT" || (isAccountProjection && dateMode != "AS_OF")) {
        val window = if (isAccountProjection) AnalysisWindow(today, today) else AnalysisWindow(today.minusDays(6), today)
        return ResolvedComponentWindow(
            window = window,
            isLiveCurrent = true,
            isRolling = !isAccountProjection,
            hasFixedRange = false
        )
    }

    if (dateMode == "AS_OF") {
        return ResolvedComponentWindow(
            window = AnalysisWindow(today, today),
            isLiveCurrent = false,
            isRolling = false,
            hasFixedRange = true,
            explicitAsOfDate = true
        )
    }

    val month = YearMonth.from(today)
    return ResolvedComponentWindow(
        window = AnalysisWindow(month.atDay(1), month.atEndOfMonth()),
        isLiveCurrent = false,
        isRolling = false,
        hasFixedRange = false
    )
}

fun componentRange(component: JSONObject): Pair<String, String> {
    val resolved = resolveComponentWindow(component)
    return resolved.window.from.toString() to resolved.window.to.toString()
}

internal fun analysisComponents(view: JSONObject): List<JSONObject> {
    if (view.s("type") != "VIEW") return emptyList()
    val config = JSONObject(view.s("config", "{}"))
    return when (config.s("component")) {
        "chart" -> if (config.s("chart") == "list") emptyList()
            else listOf(config.copyJson().put("title", view.s("title")).put("_componentIndex", 0))
        "schema" -> config.optJSONArray("components")?.objects().orEmpty().mapIndexedNotNull { index, item ->
            if (item.s("component") in setOf("chart", "summary", "live_query")) item.copyJson().put("_componentIndex", index) else null
        }
        else -> emptyList()
    }
}

internal fun boardComponents(view: JSONObject): List<JSONObject> {
    if (view.s("type") != "VIEW") return emptyList()
    val config = JSONObject(view.s("config", "{}"))
    return when (config.s("component")) {
        "chart" -> if (config.s("chart") == "list") {
            listOf(obj("component" to "history", "title" to view.s("title"), "metricId" to config.s("metricId"), "_componentIndex" to 0))
        } else {
            listOf(config.copyJson().put("title", view.s("title")).put("_componentIndex", 0))
        }
        "schema" -> config.optJSONArray("components")?.objects().orEmpty().mapIndexed { index, item ->
            item.copyJson().put("_componentIndex", index)
        }
        else -> emptyList()
    }
}

@Composable
internal fun PinnedAnalysisCard(
    view: JSONObject, state: AtlasState, vm: AtlasModel, onPinFirst: (() -> Unit)?, onHide: () -> Unit,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null
) {
    PinnedBoardCard(
        view = view,
        vm = vm,
        revision = state.revision,
        objects = state.objects,
        showRangeControls = false,
        onPinFirst = onPinFirst,
        onHide = onHide,
        onOpenRecords = onOpenRecords
    )
}

@Composable fun DynamicScreen(
    config:JSONObject,state:AtlasState,vm:AtlasModel,onRecord:(JSONObject)->Unit,onOpen:(String)->Unit,onFact:(JSONObject)->Unit={},
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null
) {
    Column(verticalArrangement=Arrangement.spacedBy(20.dp)) {
        (config.optJSONArray("components") ?: JSONArray()).objects().forEach{component->
            val metric=resolvedObject(component.s("metricId"),state,vm)
            when(component.s("component")) {
                "text"->Text(component.s("text"))
                "navigation"->OutlinedButton(modifier=Modifier.fillMaxWidth(),onClick={onOpen(component.s("objectId"))}){Text(component.s("title").ifBlank{"打开"})}
                "form"->if(metric!=null)Button(onClick={onRecord(metric)}){Text(component.s("title").ifBlank{"记录"+metric.s("title")})}
                "summary"->if(metric!=null)SummaryComponent(component,metric,state,vm)
                "chart"-> {
                    if (component.s("assetGroupId").isNotBlank() || (component.optJSONArray("metricIds")?.length() ?: 0) > 0)
                        MultiMetricChartComponent(component, state, vm, onOpenRecords)
                    else if (metric != null) ChartComponent(component, metric, state, vm, onOpenRecords)
                }
                "history"->if(metric!=null)HistoryComponent(component,metric,state,vm,onFact)
                "live_query"->LiveQueryInsightComponent(component, state, vm, onOpenRecords, onFact = onFact, onOpen = onOpen)
            }
        }
    }
}

@Composable
internal fun LiveQueryInsightComponent(
    component: JSONObject,
    state: AtlasState,
    vm: AtlasModel,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null,
    onFact: ((JSONObject) -> Unit)? = null,
    onOpen: ((String) -> Unit)? = null
) {
    val request = remember(component) { component.optJSONObject("request") }
    var outcome by remember(component, state.datasetEpoch, state.revision) { mutableStateOf<Result<JSONObject?>?>(null) }
    var retryNonce by remember(component) { mutableIntStateOf(0) }
    LaunchedEffect(request, state.datasetEpoch, state.revision, retryNonce) {
        if (request == null) {
            outcome = Result.failure(IllegalArgumentException("缺少保存的查询条件"))
            return@LaunchedEffect
        }
        outcome = null
        outcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                Result.success(LiveReadActions.replay(vm.store, request))
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val current = outcome
        when {
            current == null -> AtlasOrbitalProgressBar()
            current.isFailure -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    current.exceptionOrNull()?.message ?: "暂时无法重算这条洞察",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.error
                )
                OutlinedButton(onClick = { retryNonce++ }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("重试计算")
                }
            }
            else -> {
                val data = current.getOrNull()
                if (data == null) {
                    Text("当前条件下暂无结果", color = colors.onSurfaceVariant)
                } else {
                    val synthetic = remember(data) { obj("steps" to obj("insight" to data)) }
                    ExecutionResults(
                        result = synthetic,
                        objects = state.objects,
                        onOpen = { id -> onOpen?.invoke(id) },
                        onFact = { row -> onFact?.invoke(row) },
                        onOpenRecords = onOpenRecords,
                        store = vm.store,
                        revision = state.revision
                    )
                }
            }
        }
    }
}

@Composable
private fun MultiMetricChartComponent(
    component: JSONObject, state: AtlasState, vm: AtlasModel,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?
) {
    val ids = component.optJSONArray("metricIds")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } }.orEmpty()
    val centerId = component.s("centerMetricId")
    val style = resolvedChartStyle(component.s("chart", "ring"), listOf("ring", "bar"))
    val resolved = resolveComponentWindow(component, isMultiMetric = true)
    val window = resolved.window
    var data by remember(component, window, state.datasetEpoch) { mutableStateOf<JSONObject?>(null) }
    var loading by remember(component, window, state.datasetEpoch) { mutableStateOf(true) }
    var error by remember(component, window, state.datasetEpoch) { mutableStateOf("") }
    var retryToken by remember(component, window, state.datasetEpoch) { mutableIntStateOf(0) }
    LaunchedEffect(component, window, state.datasetEpoch, retryToken) {
        loading = true
        error = ""
        try {
            data = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                vm.store.compositionChart(ids, centerId, window, 2, component.s("title"), style = style,
                    assetGroupRef = component.s("assetGroupId"), accountProjection = component.s("projection") == "ACCOUNT_BALANCE")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            data = null
            error = e.message?.takeIf(String::isNotBlank) ?: "暂时读不到构成图数据"
        } finally {
            loading = false
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val heading = component.s("title").ifBlank { data?.s("title").orEmpty() }
        if (heading.isNotBlank()) Text(heading, style = MaterialTheme.typography.titleMedium)
        when {
            loading && data == null -> AtlasOrbitalProgressBar()
            error.isNotBlank() -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { retryToken++ }) { Text("重试") }
            }
            data == null -> Text("暂无构成数据", color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> {
                val chart = data!!
                val unit = chart.s("unit")
                val totalOverride = chart.s("value").toBigDecimalOrNull()
                if (chart.optBoolean("accountComposition")) {
                    AccountCompositionContent(chart, style, digits = 2)
                } else {
                    val slices = chart.optJSONArray("slices")?.objects().orEmpty().mapNotNull { entry ->
                        entry.s("value").toBigDecimalOrNull()?.let { ChartSlice(entry.s("name"), it) }
                    }
                    if (slices.isNotEmpty()) {
                        CompositionChart(
                            slices, style,
                            { analysisMeasurement(it, unit, 2) },
                            summary = chart.s("summary", "总额"),
                            totalOverride = totalOverride
                        )
                    } else {
                        Text("暂无构成数据", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
@Composable internal fun SummaryComponent(component:JSONObject,metric:JSONObject,state:AtlasState,vm:AtlasModel,windowOverride:AnalysisWindow?=null) {
    var result by remember{mutableStateOf<JSONObject?>(null)};var error by remember{mutableStateOf("")};val running=state.timers.any{it.s("metric_id")==metric.s("id") && it.s("state")=="RUNNING"}
    LaunchedEffect(component.toString(),metric.s("id"),windowOverride,state.revision,running){do {try{val range=windowOverride?.let{it.from.toString() to it.to.toString()} ?: componentRange(component);result=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){vm.store.aggregate(metric.s("id"),range.first,range.second,component.s("method",vm.store.config(metric.s("id")).s("aggregate","SUM")))};error=""}catch(e:Exception){if(e is kotlinx.coroutines.CancellationException)throw e;error=e.message.orEmpty();break};if(running)kotlinx.coroutines.delay(1000)}while(running)}
    Column(verticalArrangement=Arrangement.spacedBy(6.dp)){Text(component.s("title").ifBlank{metric.s("title")},style=MaterialTheme.typography.titleMedium);result?.let{r->Text(r.s("value","暂无数据")+" "+r.s("unit"),style=MaterialTheme.typography.headlineMedium);Text(methodName(r.s("method"))+" · "+r.optLong("usedCount",r.optLong("count"))+" 条",style=MaterialTheme.typography.bodySmall)};if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)}
}
@Composable private fun ChartComponent(
    component:JSONObject,metric:JSONObject,state:AtlasState,vm:AtlasModel,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?
) {
    val metricId = metric.s("id")
    val range = componentRange(component)
    val dates = remember(range) { runCatching { LocalDate.parse(range.first) to LocalDate.parse(range.second) }.getOrNull() }
    var points by remember(metricId, range) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var loading by remember(metricId, range) { mutableStateOf(true) }
    var error by remember(metricId, range) { mutableStateOf("") }
    val running = state.timers.any { it.s("metric_id") == metricId && it.s("state") == "RUNNING" }
    LaunchedEffect(metricId, range, state.revision, running) {
        do {
            try {
                points = vm.chart(metricId, range.first, range.second)
                error = ""
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "暂时读不到图表"
                break
            } finally {
                loading = false
            }
            if (running) kotlinx.coroutines.delay(1000)
        } while (running)
    }
    val metricConfig = remember(metric) { JSONObject(metric.s("config", "{}")) }
    val chartStyle = resolvedChartStyle(
        component.s("chart", "line"),
        supportedChartStylesForComponent(component, metricConfig)
    )
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(component.s("title").ifBlank { metric.s("title") }, style = MaterialTheme.typography.titleMedium)
        Text("${metric.s("title")} · ${range.first} — ${range.second}",style=MaterialTheme.typography.bodySmall)
        when {
            loading -> AtlasOrbitalProgressBar()
            error.isNotBlank() -> Text(error, color = MaterialTheme.colorScheme.error)
            points.none { it.s("value").isNotBlank() } -> Text("该范围暂无数值")
            chartStyle == "ring" -> {
                val pointSlices = points.mapNotNull { pt ->
                    val v = pt.s("value").toBigDecimalOrNull()
                    if (v != null && v.signum() > 0) ChartSlice(pt.s("date"), v) else null
                }
                CompositionPie(pointSlices, { analysisMeasurement(it, metricConfig.s("unit"), displayPlaces(metricConfig)) }, summary = "合计")
            }
            else -> Trend(points, metricConfig.s("unit"), chartStyle,
                from = dates?.first, to = dates?.second,
                decimals = displayPlaces(metricConfig),
                onOpenRecords = onOpenRecords?.let { open -> { day ->
                    open(AnalysisRecordsRequest(day, day, AnalysisRecordKind.VALUE, metricId, metric.s("title")))
                } })
        }
    }
}
@Composable internal fun HistoryComponent(component:JSONObject,metric:JSONObject,state:AtlasState,vm:AtlasModel,onFact:(JSONObject)->Unit) {
    var facts by remember{mutableStateOf<List<JSONObject>>(emptyList())};var offset by remember(component.toString()){mutableIntStateOf(0)};var error by remember{mutableStateOf("")}
    LaunchedEffect(component.toString(),state.revision,metric.s("id"),offset){try{val range=componentRange(component);facts=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){vm.store.facts(metric.s("id"),range.first,range.second,offset,30)};error=""}catch(e:Exception){if(e is kotlinx.coroutines.CancellationException)throw e;error=e.message.orEmpty()}}
    val metricConfig=JSONObject(metric.s("config"))
    val definitions=metricConfig.optJSONArray("fields")?.objects().orEmpty()
    Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Text(component.s("title").ifBlank{metric.s("title")},style=MaterialTheme.typography.titleMedium)
        facts.forEach { fact ->
            Column(Modifier.fillMaxWidth().clickable { onFact(fact) }.padding(vertical=10.dp)) {
                val fields=JSONObject(fact.s("fields_json"))
                val displayVal = safeResolveRecordValue(fact.s("value").toBigDecimalOrNull(), fields, metricConfig)
                    .value?.stripTrailingZeros()?.toPlainString() ?: "未填写"
                Row(Modifier.fillMaxWidth()) {
                    Text(fact.s("local_date"),Modifier.weight(1f))
                    Text(if (displayVal == "未填写") displayVal else "$displayVal ${metricConfig.s("unit")}")
                }
                definitions.forEach { field ->
                    val value=fields.s(field.s("id"))
                    if(value.isNotBlank()) {
                        val display=if(field.s("type")=="boolean") if(value=="true") "是" else "否" else value
                        Text(field.s("title")+"："+display,style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
            HorizontalDivider()
        }
        if(facts.isEmpty())Text("暂无记录")
        if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
        ActionRow {
            TextButton(enabled=offset>0,onClick={offset=(offset-30).coerceAtLeast(0)}){Text("上一页")}
            TextButton(enabled=facts.size==30,onClick={offset+=30}){Text("下一页")}
        }
    }
}
@Composable fun ReportPanel(config:JSONObject,state:AtlasState,vm:AtlasModel) {
    var reports by remember(config.toString(), state.datasetEpoch) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var error by remember(config.toString(), state.datasetEpoch) { mutableStateOf("") }
    LaunchedEffect(state.revision, state.datasetEpoch, config.toString()) {
        val expectedEpoch = vm.store.currentEpoch()
        runCatching {
            val ids = config.optJSONArray("metrics")
            if (ids != null) (0 until ids.length()).map { vm.summary(ids.getString(it), config.s("from"), config.s("to")) }
            else emptyList()
        }.onSuccess { loaded ->
            if (vm.store.currentEpoch() == expectedEpoch) {
                reports = loaded
                error = ""
            }
        }.onFailure { error = it.message ?: "读取失败" }
    }
    Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
        if (error.isNotEmpty()) Text(error)
        if (reports.isEmpty() && error.isEmpty()) Text("暂无统计指标", color = MaterialTheme.colorScheme.onSurfaceVariant)
        reports.forEach { r ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(state.objects.firstOrNull { it.s("id") == r.s("metricId") }?.s("title") ?: "指标")
                    Text("${r.s("value", "暂无数据")} ${r.s("unit")}", style = MaterialTheme.typography.headlineSmall)
                    Text("${methodName(r.s("method"))} · ${r.optLong("count")} 条")
                    Text("${r.s("from")} — ${r.s("to")}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable fun resolvedObject(id:String,state:AtlasState,vm:AtlasModel):JSONObject? {
    val known=state.objects.firstOrNull{it.s("id")==id}
    var loaded by remember(id,state.revision){mutableStateOf<JSONObject?>(known)}
    LaunchedEffect(id,state.revision){if(known==null && id.isNotEmpty())loaded=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){vm.store.one("atlas_objects",id)}}
    return known ?: loaded
}
