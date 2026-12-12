package com.lifeatlas.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.LocalDate

@Composable
fun MetricPanel(
    metric: JSONObject, vm: AtlasModel, revision: Int, onRecord: (() -> Unit)? = null,
    chartType: String = "line", chooseChart: Boolean = false, showHeading: Boolean = true,
    focus: MetricAnalysisFocus? = null, onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null,
    onContextChange: ((AnalyticsViewContext) -> Unit)? = null
) {
    val metricId = metric.s("id")
    val config = remember(metric) { JSONObject(metric.s("config", "{}")) }
    val calculated = !config.isNull("calculation")
    val fields = remember(config) { config.optJSONArray("fields")?.objects().orEmpty() }
    var period by rememberSaveable(metricId) { mutableStateOf("月") }
    var anchor by rememberSaveable(metricId) { mutableStateOf((focus?.day ?: LocalDate.now()).toString()) }
    var customFrom by rememberSaveable(metricId) { mutableStateOf(LocalDate.now().minusDays(6).toString()) }
    var customTo by rememberSaveable(metricId) { mutableStateOf(LocalDate.now().toString()) }
    var mode by rememberSaveable(metricId) { mutableStateOf("value") }
    var openedFocus by rememberSaveable(metricId) { mutableStateOf("") }
    var chosenChart by rememberSaveable(metricId) { mutableStateOf(chartType) }
    var selectingSeries by rememberSaveable(metricId) { mutableStateOf(false) }
    var timerDialog by rememberSaveable(metricId) { mutableStateOf(false) }
    val firstDay = LocalDate.parse(anchor)
    val window = if (period == CUSTOM_PERIOD) {
        val cf = runCatching { LocalDate.parse(customFrom) }.getOrDefault(firstDay.minusDays(6))
        val ct = runCatching { LocalDate.parse(customTo) }.getOrDefault(firstDay)
        if (cf <= ct) AnalysisWindow(cf, ct) else AnalysisWindow(ct, cf)
    } else analysisWindow(period, firstDay)
    val partialCurrent = remember(period, window) { isPartialCurrentWindow(period, window) }
    val field = fields.firstOrNull { "field:${it.s("id")}" == mode }
    val counts = mode == "count"
    val places = if (counts) null else displayPlaces(field ?: config)
    val isCategorical = field?.s("type") in setOf("choice", "boolean")
    val supportedStyles = remember(metricId, config, field, counts) {
        if (counts) listOf("line", "bar", "heatmap", "ring")
        else supportedChartStylesForComponent(obj("metricId" to metricId), config, field)
    }
    val type = resolvedChartStyle(if (chooseChart) chosenChart else chartType, supportedStyles)
    val windowDays = (window.to.toEpochDay() - window.from.toEpochDay() + 1L).coerceAtLeast(1L)
    val monthly = (period == "年" || (period == CUSTOM_PERIOD && windowDays > 95L)) && type != "heatmap"
    LaunchedEffect(focus?.token) {
        if (focus != null && focus.token != openedFocus) {
            openedFocus = focus.token
            anchor = focus.day.toString()
            mode = "value"
        }
    }
    val choices = remember(fields, calculated) {
        if (calculated) listOf("value" to "数值")
        else listOf("value" to "数值", "count" to "记录数量") + fields.map { "field:${it.s("id")}" to it.s("title") }
    }
    val methodTitle = choices.firstOrNull { it.first == mode }?.second ?: "数值"
    val state by vm.ui.collectAsState()
    val activeTimer = state.timers.firstOrNull { it.s("metric_id") == metricId }
    val running = activeTimer?.s("state") == "RUNNING" && LocalDate.now() in window.from..window.to && field == null && !counts
    val reminderMinutes by produceState<Int?>(null, metricId, revision) {
        if (config.s("kind") == "ALLOCATION" && onRecord != null) {
            value = withContext(Dispatchers.IO) { vm.store.timerReminderMinutes(metricId) }
        }
    }
    var data by remember(metricId, window, monthly, mode, state.datasetEpoch) { mutableStateOf<MetricAnalysisData?>(null) }
    var previousValue by remember(metricId, window, mode, state.datasetEpoch) { mutableStateOf<BigDecimal?>(null) }
    var compositeProjection by remember(metricId, window, state.datasetEpoch) { mutableStateOf<JSONObject?>(null) }
    var error by remember(metricId, window, monthly, mode, state.datasetEpoch) { mutableStateOf(false) }
    LaunchedEffect(metricId, metric.s("title"), period, window, onContextChange) {
        onContextChange?.invoke(
            AnalyticsViewContext(
                viewKey = "metric:$metricId",
                title = metric.s("title"),
                period = period,
                from = window.from,
                to = window.to
            )
        )
    }
    LaunchedEffect(metricId, config, period, window, monthly, mode, revision, state.datasetEpoch, running) {
        do {
            val expectedEpoch = vm.store.currentEpoch()
            try {
                val (nextData, nextPrev, nextComposite) = withContext(Dispatchers.IO) {
                    val mData = vm.store.metricAnalysisData(metricId, config, window, monthly, counts, field)
                    val prevVal = if (!calculated && !isCategorical && mData.value != null) {
                        val prevWin = previousAnalysisWindow(period, window)
                        runCatching {
                            val p = vm.store.metricAnalysisData(metricId, config, prevWin, monthly = false, showCount = counts, field = field)
                            if (p.records > 0L && p.countsWithoutValues == mData.countsWithoutValues) p.value else null
                        }.getOrNull()
                    } else null
                    val explicitCarriers = vm.store.explicitCompositeCarrierIds()
                    val isComposite = isMetricCompositeCarrier(metric, explicitCarriers) ||
                        vm.store.assetGroups().any { g -> g.id == metricId || g.carrierMetrics.any { it.s("id") == metricId } }
                    val compProj = if (isComposite) vm.store.projectAccountMetric(metricId, window.to.toString()) else null
                    Triple(mData, prevVal, compProj)
                }
                if (vm.store.currentEpoch() == expectedEpoch) {
                    data = nextData
                    previousValue = nextPrev
                    compositeProjection = nextComposite
                    error = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = true
                break
            }
            if (running) delay(5000)
        } while (running)
    }
    val colors = MaterialTheme.colorScheme
    val accent = if (config.s("kind") == "ALLOCATION" || counts) colors.tertiary else colors.primary
    val metricTitle = metric.s("title")
    val semanticVisual = remember(config) { resolveMetricSemanticVisual(config) }
    val caliberText = remember(config, counts, field) {
        when {
            calculated -> "关联计算"
            field != null -> "字段「${field.s("title")}」· ${if (field.s("type") == "decimal") "均值" else "分布"}"
            counts -> "记录条数统计"
            else -> {
                val defaultMethod = if (config.s("kind") == "SNAPSHOT") "LAST_SNAPSHOT" else "SUM"
                val method = config.s("aggregate", defaultMethod)
                val methodLabel = when {
                    config.s("role") == "expense" && method == "SUM" -> "净支出累计"
                    method == "LAST_SNAPSHOT" -> "最新当时值"
                    else -> methodName(method)
                }
                "${semanticVisual.categoryLabel} · $methodLabel"
            }
        }
    }
    var moreMenu by remember { mutableStateOf(false) }
    fun openSource(range: AnalysisWindow, kind: AnalysisRecordKind, fromChart: Boolean = false) {
        val label = listOfNotNull(metricTitle, field?.s("title")).joinToString(" · ")
        val method = if (fromChart) data?.seriesMethod else data?.summaryMethod
        onOpenRecords?.invoke(AnalysisRecordsRequest(range.from, range.to, kind, metricId, label, field?.s("id").orEmpty(),
            method = method.orEmpty()))
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (showHeading) AtlasSectionTitle(metric.s("title"))
        val groupProj = compositeProjection?.takeIf { it.optBoolean("isCompositeGroup") }
        if (groupProj != null && mode == "value") {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    AccountCompositionContent(accountCompositionChart(groupProj, window), style = "ring")
                }
            }
        }
        if (compositeProjection == null && (config.s("kind") != "SNAPSHOT" || window.to != LocalDate.now())) {
            state.accountBalances.firstOrNull { acc ->
                acc.s("snapshotMetricId") == metricId ||
                    acc.optJSONArray("ledgerMetricIds")?.let { arr ->
                        (0 until arr.length()).any { arr.optString(it) == metricId }
                    } == true
            }?.let { account ->
                val amount = account.s("computedBalance").toBigDecimalOrNull()
                val prefix = if (account.optBoolean("hasDuplicateName")) "${account.s("displayName")} · " else ""
                Text(
                    amount?.let { "${prefix}当前余额 ${analysisMeasurement(it, account.s("unit", "元"), 2)}" } ?: "${prefix}当前余额待核对",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primary
                )
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (semanticVisual.symbol != null) {
                AtlasGlyph(semanticVisual.symbol, accent, size = 18.dp, contentDescription = semanticVisual.contentDescription)
            }
            Text(caliberText, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (!calculated && onOpenRecords != null && (data?.records ?: 0L) > 0L) {
                TextButton(onClick = {
                    val rk = when {
                        field != null -> AnalysisRecordKind.FIELD
                        counts || data?.countsWithoutValues == true -> AnalysisRecordKind.COUNT
                        else -> AnalysisRecordKind.VALUE
                    }
                    openSource(window, rk)
                }) {
                    Text("原始记录")
                }
            }
            if (!calculated && onRecord != null || choices.size > 2 || (data?.records ?: 0L) > 0L) {
                Box {
                    AtlasIconButton(AtlasSymbol.More, "更多指标操作", { moreMenu = true })
                    androidx.compose.material3.DropdownMenu(
                        expanded = moreMenu,
                        onDismissRequest = { moreMenu = false },
                        containerColor = colors.surface
                    ) {
                        if (!calculated && onRecord != null) {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("新增记录") },
                                onClick = { moreMenu = false; onRecord() }
                            )
                            if (config.s("kind") == "ALLOCATION" && activeTimer == null && !state.busy) {
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text("开始计时") },
                                    onClick = { moreMenu = false; timerDialog = true }
                                )
                            }
                        }
                        if (choices.size > 1) {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("统计维度：$methodTitle") },
                                onClick = { moreMenu = false; selectingSeries = true }
                            )
                        }
                        if ((data?.records ?: 0L) > 0L && mode == "value") {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("保存报告页面") },
                                onClick = {
                                    moreMenu = false
                                    vm.action("atlas.report", obj("title" to "${metric.s("title")} · ${window.from} 报告",
                                        "metrics" to JSONArray().put(metricId), "from" to window.from.toString(), "to" to window.to.toString()), "生成报告")
                                }
                            )
                        }
                    }
                }
            }
        }
        AtlasPeriodTabs(analysisPeriods, period, onSelect = { period = it })
        TimeRangeControl(
            period = period,
            anchor = firstDay,
            from = window.from,
            to = window.to,
            onSelect = { anchor = it.toString() },
            onSelectCustomRange = { rf, rt ->
                period = CUSTOM_PERIOD
                customFrom = rf.toString()
                customTo = rt.toString()
                anchor = rt.toString()
            }
        )
        if (selectingSeries) ChoiceDialog("选择数据", choices, mode, onDismiss = { selectingSeries = false }) {
            mode = it
            selectingSeries = false
        }
        AnimatedContent(
            targetState = when { error -> "error"; data == null -> "loading"; else -> "ready" },
            transitionSpec = { fadeIn(tween(210)) togetherWith fadeOut(tween(120)) }, label = "metric-load"
        ) { phase ->
            when (phase) {
                "error" -> AtlasEmptyState("暂时读不到这个指标", "可以切换日期范围。", AtlasSymbol.Analysis)
                "loading" -> Box(Modifier.fillMaxWidth().height(150.dp), contentAlignment = Alignment.TopCenter) {
                    AtlasOrbitalProgressBar()
                }
                else -> data?.let { current ->
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val total = current.value?.let {
                            analysisMeasurement(it, current.summaryUnit, places.takeUnless { current.countsWithoutValues })
                        } ?: current.reason.ifBlank { "暂无数值" }
                        val summaryHeading = when {
                            calculated -> current.summary
                            config.s("kind") == "SNAPSHOT" && mode == "value" && !current.countsWithoutValues ->
                                if (window.to == LocalDate.now()) "当前值" else "截至 ${window.to}"
                            else -> current.summary
                        }
                        val periodDelta = remember(period, current.value, previousValue, current.summaryUnit, current.countsWithoutValues, counts, partialCurrent) {
                            val isDuration = !counts && !current.countsWithoutValues && current.summaryUnit in setOf("秒", "分钟", "小时")
                            val formatter: ((BigDecimal) -> String)? = if (isDuration) {
                                { diff ->
                                    val secs = Units.convert(diff, current.summaryUnit, "秒") ?: diff
                                    formatDuration(secs)
                                }
                            } else null
                            computePeriodDelta(period, current.value, previousValue, formatAbsolute = formatter, partialCurrent = partialCurrent)
                        }
                        if (compositeProjection == null || mode != "value") AnalysisHighlight(
                            label = summaryHeading,
                            value = total,
                            detail = listOfNotNull(
                                if (calculated) "${current.sources.size} 项来源" else "${current.records} 条${if (field == null) "记录" else "已填写"}",
                                "${current.missingValues} 条待补数值".takeIf { current.missingValues > 0 },
                                "计时中".takeIf { running }
                            ).joinToString(" · "),
                            accent = accent,
                            delta = periodDelta,
                            favorableDown = config.s("role") == "expense"
                        )
                        CalculationSources(current.sources, onOpenRecords)
                        if (current.slices.isNotEmpty()) {
                            var catStyle by rememberSaveable(metricId, mode) { mutableStateOf("ring") }
                            OutlinedCard(Modifier.fillMaxWidth().animateContentSize(tween(250))) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    if (onOpenRecords != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        AtlasIconButton(AtlasSymbol.Entry, "查看字段原始记录", { openSource(window, AnalysisRecordKind.FIELD) })
                                    }
                                    ChartStyleTabs(catStyle, supported = listOf("ring", "bar")) { catStyle = it }
                                    CompositionChart(current.slices, catStyle, { analysisMeasurement(it, "次") }, summary = "已填写")
                                }
                            }
                        } else if (current.points.any { it.s("value").isNotBlank() }) {
                            OutlinedCard(Modifier.fillMaxWidth().animateContentSize(tween(250))) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    if (chooseChart && !isCategorical) ChartStyleTabs(type, supported = supportedStyles) { chosenChart = it }
                                    val recordKind = when {
                                        field != null -> AnalysisRecordKind.FIELD
                                        counts || current.countsWithoutValues -> AnalysisRecordKind.COUNT
                                        else -> AnalysisRecordKind.VALUE
                                    }
                                    val requestedDay = focus?.day?.takeIf { it in window.from..window.to }
                                        ?.let { if (monthly) it.withDayOfMonth(1) else it }
                                    if (type in setOf("ring", "pie")) {
                                        val pointSlices = current.points.mapNotNull { pt ->
                                            val v = pt.s("value").toBigDecimalOrNull()
                                            if (v != null && v.signum() > 0) ChartSlice(pt.s("date"), v) else null
                                        }
                                        if (pointSlices.isNotEmpty()) {
                                            CompositionPie(pointSlices, { analysisMeasurement(it, current.unit, places) }, summary = current.summary)
                                        } else {
                                            Text("所选时间段暂无大于 0 的数值可计算占比", color = colors.onSurfaceVariant)
                                        }
                                    } else {
                                        Trend(current.points, current.unit, type, breakAtMissing = config.s("kind") != "SNAPSHOT" &&
                                            field?.s("type") != "decimal", from = window.from, to = window.to, monthly = monthly, accent = accent,
                                            initialDate = requestedDay, selectionToken = focus?.token,
                                            decimals = places.takeUnless { current.countsWithoutValues }, showStatistics = true,
                                            onOpenRecords = if (calculated) null else onOpenRecords?.let {
                                                { day -> openSource(window.bucket(day, monthly), recordKind, fromChart = true) }
                                            })
                                    }
                                }
                            }
                        } else {
                            val recent = current.lastRecord?.takeUnless { it in window.from..window.to }
                            AtlasEmptyState(
                                if (field == null) "这段时间还没有记录" else "这段时间未填写「${field.s("title")}」",
                                if (recent == null) "有新记录后，图表会自动更新。" else "最近的记录在 $recent。",
                                AtlasSymbol.Analysis
                            ) {
                                if (recent != null) TextButton(onClick = { anchor = recent.toString() }) { Text("查看最近记录") }
                            }
                        }
                    }
                }
            }
        }
    }
    if (timerDialog) TimerReminderDialog(vm, metric, reminderMinutes) { timerDialog = false }
}

@Composable
internal fun PeriodDeltaPill(
    delta: PeriodDelta,
    favorableDown: Boolean = false,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val positiveTint = tokens.chartPalette.getOrElse(5) { colors.primary }
    val baseTint = when {
        delta.direction == 0 -> colors.onSurfaceVariant
        favorableDown -> if (delta.direction < 0) positiveTint else colors.tertiary
        else -> if (delta.direction > 0) colors.primary else colors.tertiary
    }
    val container = if (delta.direction == 0) colors.surfaceContainerHighest.copy(alpha = 0.78f)
    else baseTint.copy(alpha = if (tokens.dark) 0.22f else 0.13f)
    val content = if (delta.direction == 0) colors.onSurfaceVariant
    else readableColor(baseTint, compositeOverBackground(container, colors.surface))
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(container)
            .padding(horizontal = 7.dp, vertical = 2.dp)
    ) {
        Text(
            delta.label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = content,
            maxLines = 1
        )
    }
}

@Composable
internal fun AnalysisHighlight(
    label: String,
    value: String,
    detail: String,
    accent: androidx.compose.ui.graphics.Color,
    delta: PeriodDelta? = null,
    favorableDown: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    OutlinedCard(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth()) {
            Spacer(
                Modifier
                    .matchParentSize()
                    .drawWithCache {
                        val bgBrush = Brush.linearGradient(
                            listOf(
                                accent.copy(alpha = if (tokens.dark) 0.22f else 0.12f),
                                tokens.dawnGlow.copy(alpha = if (tokens.dark) 0.12f else 0.13f),
                                Color.Transparent
                            )
                        )
                        val starPath = buildFourPointStarPath(Offset(size.width - 22.dp.toPx(), 20.dp.toPx()), 6.dp.toPx())
                        onDrawBehind {
                            drawRect(brush = bgBrush)
                            drawPath(starPath, color = accent, alpha = 0.24f)
                        }
                    }
            )
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(label, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                    if (delta != null) {
                        PeriodDeltaPill(delta = delta, favorableDown = favorableDown)
                    }
                }
                AnimatedAnalysisValue(value, color = colors.onSurface)
                if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun CalculationSources(sources: List<JSONObject>, onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?) {
    if (sources.isEmpty()) return
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("计算来源", style = MaterialTheme.typography.titleSmall)
            for (source in sources) {
                val amount = source.s("value").toBigDecimalOrNull()
                val line = listOf(source.s("title"), amount?.let { analysisMeasurement(it, source.s("unit")) }
                    ?: source.s("reason").ifBlank { "待补充" }).joinToString(" · ")
                if (onOpenRecords == null || source.s("method") == "CALCULATION" || amount == null) {
                    Text(line, style = MaterialTheme.typography.bodyMedium)
                } else TextButton(onClick = {
                    val kind = if (source.s("method") == "COUNT") AnalysisRecordKind.COUNT else AnalysisRecordKind.VALUE
                    onOpenRecords(AnalysisRecordsRequest(LocalDate.parse(source.s("from")), LocalDate.parse(source.s("to")),
                        kind, source.s("metricId"), source.s("title"), method = source.s("method")))
                }) { Text(line) }
            }
        }
    }
}

internal fun analysisMeasurement(value: BigDecimal, unit: String, places: Int? = null): String =
    listOf(displayDecimal(value, places), if (unit == "CNY") "元" else unit)
        .filter(String::isNotBlank).joinToString(" ")
