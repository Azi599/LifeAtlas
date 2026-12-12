package com.lifeatlas.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit

private data class FinanceOverview(
    val cash: List<JSONObject>,
    val spending: List<ChartSlice>
)

private fun financeOverview(store: AtlasStore, window: AnalysisWindow): FinanceOverview {
    val cash = store.cashflow(window.from.toString(), window.to.toString())
    val spending = cash.filter { it.s("unit") == "元" }.flatMap { group ->
        group.optJSONArray("spending")?.objects().orEmpty().map { ChartSlice(it.s("title"), it.s("value").toBigDecimal()) }
    }
    return FinanceOverview(cash, spending.sortedByDescending { it.value })
}

@Composable
fun Analytics(
    vm: AtlasModel, state: AtlasState, onRecord: ((JSONObject) -> Unit)? = null,
    focus: MetricAnalysisFocus? = null, onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null,
    onPinFirstView: ((String) -> Unit)? = null,
    onHideView: ((JSONObject) -> Unit)? = null,
    onFact: ((JSONObject) -> Unit)? = null,
    onPreviewImage: ((String) -> Unit)? = null,
    onContextChange: ((AnalyticsViewContext) -> Unit)? = null,
    onViewChanged: (() -> Unit)? = null
) {
    var selectedView by rememberSaveable(state.restoreGeneration) {
        mutableStateOf(focus?.takeIf { it.metricId.isNotBlank() }?.let { "metric:${it.metricId}" } ?: "")
    }
    var lastNotifiedView by remember { mutableStateOf(selectedView) }
    LaunchedEffect(selectedView) {
        if (selectedView != lastNotifiedView) {
            lastNotifiedView = selectedView
            onViewChanged?.invoke()
        }
    }
    var appliedFocus by rememberSaveable(state.restoreGeneration) { mutableStateOf("") }
    LaunchedEffect(focus?.token) {
        if (focus != null && focus.token != appliedFocus) {
            appliedFocus = focus.token
            selectedView = if (focus.metricId.isNotBlank()) "metric:${focus.metricId}" else ""
        }
    }
    val metrics = remember(state.objects) { state.objects.filter { it.s("type") == "METRIC" && it.optInt("archived") == 0 } }
    val pinnedViews = remember(state.analysisLayout, state.objects) {
        val visibleIds = state.analysisLayout.filter { it.optInt("hidden") == 0 }.map { it.s("object_id") }
        val viewsById = state.objects.filter {
            it.s("type") == "VIEW" && it.optInt("archived") == 0 && boardComponents(it).isNotEmpty()
        }.associateBy { it.s("id") }
        visibleIds.mapNotNull { viewsById[it] }
    }
    val allSavedViews = remember(state.objects, pinnedViews) {
        val pinnedSet = pinnedViews.map { it.s("id") }.toSet()
        val others = state.objects.filter {
            it.s("type") == "VIEW" && it.optInt("archived") == 0 &&
                it.s("id") !in pinnedSet && boardComponents(it).isNotEmpty()
        }
        pinnedViews + others
    }
    val assetGroups = state.assetGroups.filter { it.s("groupId").isNotBlank() }
    LaunchedEffect(state.objects, assetGroups, state.restoreGeneration) {
        val validView = when {
            selectedView.isBlank() || selectedView == "starmap" -> true
            selectedView.startsWith("view:") -> {
                val vid = selectedView.removePrefix("view:")
                allSavedViews.any { it.s("id") == vid } || state.objects.any { it.s("id") == vid && it.optInt("archived") == 0 }
            }
            selectedView.startsWith("metric:") -> {
                val mid = selectedView.removePrefix("metric:")
                metrics.any { it.s("id") == mid }
            }
            selectedView.startsWith("assets:") -> assetGroups.any { it.s("groupId") == selectedView.removePrefix("assets:") }
            else -> false
        }
        if (!validView) selectedView = ""
    }
    val sources = remember(state.objects) { state.objects.associateBy { it.s("id") } }
    val duplicates = remember(metrics) { metrics.groupingBy { it.s("title") }.eachCount() }
    val viewState = rememberSaveableStateHolder()

    fun viewDisplaySymbol(view: JSONObject?): AtlasSymbol {
        val chartComp = view?.let(::analysisComponents)?.firstOrNull { it.s("component") == "chart" }
        return chartStyleSymbol(chartComp?.s("chart", "bar") ?: "bar")
    }

    val (activeTitle, activeSymbol) = when {
        selectedView == "starmap" -> "星图关联" to AtlasSymbol.Star
        selectedView.startsWith("view:") -> {
            val vid = selectedView.removePrefix("view:")
            val v = allSavedViews.firstOrNull { it.s("id") == vid }
                ?: state.objects.firstOrNull { it.s("id") == vid }
            (v?.s("title") ?: "看板") to viewDisplaySymbol(v)
        }
        selectedView.startsWith("metric:") -> {
            val mid = selectedView.removePrefix("metric:")
            val m = metrics.firstOrNull { it.s("id") == mid }
            val sym = m?.let { resolveObjectSemanticVisual(it).symbol } ?: AtlasSymbol.Bars
            (m?.s("title") ?: "指标分析") to sym
        }
        selectedView.startsWith("assets:") -> (
            assetGroups.firstOrNull { it.s("groupId") == selectedView.removePrefix("assets:") }?.s("title") ?: "资产构成"
        ) to AtlasSymbol.Analysis
        else -> "概览" to AtlasSymbol.Analysis
    }

    fun hideBoard(view: JSONObject) {
        if (onHideView != null) onHideView(view)
        else vm.action("atlas.layout", obj("objectId" to view.s("id"), "hidden" to true), "隐藏分析图表")
    }

    fun pinFirst(viewId: String) {
        if (onPinFirstView != null) onPinFirstView(viewId)
        else vm.action("atlas.layout", obj("objectId" to viewId, "first" to true, "hidden" to false), "置顶分析图表")
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (metrics.isNotEmpty() || allSavedViews.isNotEmpty() || assetGroups.isNotEmpty()) {
            var choosing by rememberSaveable { mutableStateOf(false) }
            val choices = buildList {
                add("" to "概览")
                if (metrics.size >= 2) add("starmap" to "星图 · 双轴关联")
                assetGroups.forEach { group -> add("assets:${group.s("groupId")}" to group.s("title")) }
                allSavedViews.forEach { v ->
                    add("view:${v.s("id")}" to "看板 · ${v.s("title")}")
                }
                metrics.forEach { metric ->
                    val title = metric.s("title")
                    val location = sources[metric.s("parent_id")]?.s("title")
                    val label = if (duplicates[title] == 1) title else listOfNotNull(title, location ?: "根空间").joinToString(" · ")
                    add("metric:${metric.s("id")}" to label)
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (selectedView.isNotEmpty()) {
                    OutlinedButton(
                        onClick = { selectedView = "" },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("返回概览")
                    }
                }
                AtlasControl(
                    if (selectedView.isBlank()) "分析视图" else activeTitle,
                    activeSymbol,
                    onClick = { choosing = true },
                    modifier = Modifier.weight(1f).testTag("analysis-view-picker")
                )
            }
            if (choosing) ChoiceDialog("切换视图", choices, selectedView, onDismiss = { choosing = false }) {
                selectedView = it
                choosing = false
            }
        }
        AnimatedContent(
            targetState = selectedView,
            transitionSpec = {
                (fadeIn(tween(220, delayMillis = 35)) + scaleIn(tween(270), initialScale = .986f)) togetherWith fadeOut(tween(125))
            }, label = "analysis-view"
        ) { selected ->
            viewState.SaveableStateProvider(selected) {
                when {
                    selected == "starmap" -> {
                        var starPeriod by rememberSaveable { mutableStateOf("月") }
                        var starDate by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
                        var starCustomFrom by rememberSaveable { mutableStateOf(LocalDate.now().minusDays(6).toString()) }
                        var starCustomTo by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
                        val starAnchor = runCatching { LocalDate.parse(starDate) }.getOrDefault(LocalDate.now())
                        val starWindow = if (starPeriod == CUSTOM_PERIOD) {
                            val cf = runCatching { LocalDate.parse(starCustomFrom) }.getOrDefault(starAnchor.minusDays(6))
                            val ct = runCatching { LocalDate.parse(starCustomTo) }.getOrDefault(starAnchor)
                            if (cf <= ct) AnalysisWindow(cf, ct) else AnalysisWindow(ct, cf)
                        } else analysisWindow(starPeriod, starAnchor)
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            AtlasPeriodTabs(analysisPeriods, starPeriod, { starPeriod = it })
                            TimeRangeControl(
                                period = starPeriod,
                                anchor = starAnchor,
                                from = starWindow.from,
                                to = starWindow.to,
                                onSelect = { starDate = it.toString() },
                                onSelectCustomRange = { rf, rt ->
                                    starPeriod = CUSTOM_PERIOD
                                    starCustomFrom = rf.toString()
                                    starCustomTo = rt.toString()
                                    starDate = rt.toString()
                                }
                            )
                            StarMapCorrelationPanel(
                                vm = vm,
                                state = state,
                                window = starWindow,
                                period = starPeriod,
                                onOpenRecords = onOpenRecords,
                                onFact = onFact,
                                onPreviewImage = onPreviewImage,
                                onContextChange = onContextChange
                            )
                        }
                    }
                    selected.startsWith("assets:") -> {
                        val group = assetGroups.firstOrNull { it.s("groupId") == selected.removePrefix("assets:") }
                        if (group != null) {
                            LaunchedEffect(selected, group.s("title"), onContextChange) {
                                onContextChange?.invoke(AnalyticsViewContext(selected, group.s("title", "总资产")))
                            }
                            AssetGroupDetail(group, state, vm)
                        }
                    }
                    selected.startsWith("view:") -> {
                        val vid = selected.removePrefix("view:")
                        val currentView = allSavedViews.firstOrNull { it.s("id") == vid }
                            ?: state.objects.firstOrNull { it.s("id") == vid }
                        if (currentView != null) {
                            LaunchedEffect(selected, currentView.s("title"), onContextChange) {
                                onContextChange?.invoke(AnalyticsViewContext(selected, currentView.s("title", "看板")))
                            }
                            val firstId = pinnedViews.firstOrNull()?.s("id")
                            val isPinned = pinnedViews.any { it.s("id") == vid }
                            PinnedBoardCard(
                                view = currentView,
                                vm = vm,
                                revision = state.revision,
                                objects = state.objects,
                                showRangeControls = true,
                                showStatistics = true,
                                onPinFirst = if (!isPinned || vid != firstId) ({ pinFirst(vid) }) else null,
                                onHide = if (isPinned) ({
                                    hideBoard(currentView)
                                    selectedView = ""
                                }) else null,
                                onOpenRecords = onOpenRecords,
                                onRecord = onRecord
                            )
                        } else AnalyticsOverview(
                            vm, state, pinnedViews,
                            ::pinFirst, ::hideBoard, onOpenRecords,
                            onSelectView = { selectedView = it },
                            onRecord = onRecord,
                            onContextChange = onContextChange
                        )
                    }
                    selected.startsWith("metric:") -> {
                        val mid = selected.removePrefix("metric:")
                        val metric = metrics.firstOrNull { it.s("id") == mid }
                        if (metric != null) {
                            val kind = JSONObject(metric.s("config", "{}")).s("kind")
                            MetricPanel(metric, vm, state.revision, onRecord = onRecord?.let { add -> { add(metric) } },
                                chartType = if (kind == "SNAPSHOT") "line" else "bar",
                                chooseChart = true, showHeading = false, focus = focus?.takeIf { it.metricId == mid },
                                onOpenRecords = onOpenRecords,
                                onContextChange = onContextChange)
                        } else AnalyticsOverview(
                            vm, state, pinnedViews,
                            ::pinFirst, ::hideBoard, onOpenRecords,
                            onSelectView = { selectedView = it },
                            onRecord = onRecord,
                            onContextChange = onContextChange
                        )
                    }
                    else -> AnalyticsOverview(
                        vm, state, pinnedViews,
                        ::pinFirst, ::hideBoard, onOpenRecords,
                        onSelectView = { selectedView = it },
                        onRecord = onRecord,
                        onContextChange = onContextChange
                    )
                }
            }
        }
    }
}

@Composable
private fun AnalyticsOverview(
    vm: AtlasModel,
    state: AtlasState,
    pinnedViews: List<JSONObject>,
    onPinFirst: (String) -> Unit,
    onHideView: (JSONObject) -> Unit,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?,
    onSelectView: (String) -> Unit,
    onRecord: ((JSONObject) -> Unit)? = null,
    onContextChange: ((AnalyticsViewContext) -> Unit)? = null
) {
    var period by rememberSaveable { mutableStateOf("周") }
    var systemToday by remember { mutableStateOf(LocalDate.now()) }
    var date by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                val latestToday = LocalDate.now()
                if (latestToday != systemToday) {
                    if (date == systemToday.toString()) {
                        date = latestToday.toString()
                    }
                    systemToday = latestToday
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var wholePeriod by rememberSaveable { mutableStateOf(false) }
    var activityChart by rememberSaveable { mutableStateOf("bar") }
    var financeTrendChart by rememberSaveable { mutableStateOf("bar") }
    var financeTrendKind by rememberSaveable { mutableStateOf("expense") }
    var timeTrendChart by rememberSaveable { mutableStateOf("bar") }
    var timeChart by rememberSaveable { mutableStateOf("ring") }
    var spendingChart by rememberSaveable { mutableStateOf("ring") }
    var activeDetailChart by rememberSaveable { mutableStateOf("") }
    var showAllPinned by rememberSaveable { mutableStateOf(false) }
    var customFrom by rememberSaveable { mutableStateOf(LocalDate.now().minusDays(6).toString()) }
    var customTo by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
    val anchor = LocalDate.parse(date)
    val window = if (period == CUSTOM_PERIOD) {
        val cf = runCatching { LocalDate.parse(customFrom) }.getOrDefault(anchor.minusDays(6))
        val ct = runCatching { LocalDate.parse(customTo) }.getOrDefault(anchor)
        if (cf <= ct) AnalysisWindow(cf, ct) else AnalysisWindow(ct, cf)
    } else analysisWindow(period, anchor)
    val partialCurrent = remember(period, window, systemToday) {
        isPartialCurrentWindow(period, window, systemToday)
    }
    val prevWindow = remember(period, window, systemToday) {
        previousAnalysisWindow(period, window, systemToday)
    }
    val from = window.from
    val to = window.to
    LaunchedEffect(period, from, to, onContextChange) {
        onContextChange?.invoke(AnalyticsViewContext("", "概览", period, from, to))
    }
    var finance by remember(window, state.datasetEpoch) { mutableStateOf<FinanceOverview?>(null) }
    var financeSeries by remember(window, state.datasetEpoch) { mutableStateOf<Pair<List<JSONObject>, List<JSONObject>>>(emptyList<JSONObject>() to emptyList()) }
    var prevFinance by remember(prevWindow, state.datasetEpoch) { mutableStateOf<FinanceOverview?>(null) }
    var activity by remember(window, state.datasetEpoch) { mutableStateOf<RecordActivity?>(null) }
    var prevActivity by remember(prevWindow, state.datasetEpoch) { mutableStateOf<RecordActivity?>(null) }
    var time by remember(window, state.datasetEpoch) { mutableStateOf<TimeComposition?>(null) }
    var timeSeries by remember(window, state.datasetEpoch) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var prevTime by remember(prevWindow, state.datasetEpoch) { mutableStateOf<TimeComposition?>(null) }
    var accountHealth by remember(window, state.datasetEpoch) { mutableStateOf<AccountHealthSummary?>(null) }
    var planStats by remember(window, state.datasetEpoch) { mutableStateOf<PlanCompletionStats?>(null) }
    var currentMonthExpense by remember(state.datasetEpoch, systemToday) { mutableStateOf(BigDecimal.ZERO) }
    var cashFailure by remember(window, state.datasetEpoch) { mutableStateOf("") }
    var activityFailure by remember(window, state.datasetEpoch) { mutableStateOf("") }
    var timeFailure by remember(window, state.datasetEpoch) { mutableStateOf("") }

    LaunchedEffect(state.revision, state.datasetEpoch, window, prevWindow, state.accountBalances, systemToday) {
        val expectedEpoch = vm.store.currentEpoch()
        try {
            val (nextActivity, nextPrevActivity) = withContext(Dispatchers.IO) {
                vm.store.recordActivity(window) to runCatching { vm.store.recordActivity(prevWindow) }.getOrNull()
            }
            if (vm.store.currentEpoch() == expectedEpoch) {
                activity = nextActivity
                prevActivity = nextPrevActivity
                activityFailure = ""
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            activityFailure = "暂时读不到记录数量"
        }
        try {
            val (nextFinance, nextPrevFinance) = withContext(Dispatchers.IO) {
                financeOverview(vm.store, window) to
                    runCatching { financeOverview(vm.store, prevWindow) }.getOrNull()
            }
            val (nextHealth, nextMonthSpent, nextPlanStats) = withContext(Dispatchers.IO) {
                val healthFrom = minOf(window.from, systemToday.minusDays(29))
                val healthTo = maxOf(window.to, systemToday)
                val health = runCatching {
                    vm.store.accountHealthSummary(healthFrom, healthTo, state.accountBalances)
                }.getOrNull()
                val ym = YearMonth.from(systemToday)
                val monthSpent = runCatching {
                    vm.store.cashflow(ym.atDay(1).toString(), ym.atEndOfMonth().toString())
                        .firstOrNull { it.s("unit") == "元" }?.s("expense")?.toBigDecimalOrNull() ?: BigDecimal.ZERO
                }.getOrDefault(BigDecimal.ZERO)
                val pStats = runCatching {
                    vm.store.queryPlanCompletionStats(window.from, window.to)
                }.getOrNull()
                Triple(health, monthSpent, pStats)
            }
            if (vm.store.currentEpoch() == expectedEpoch) {
                finance = nextFinance
                prevFinance = nextPrevFinance
                accountHealth = nextHealth
                planStats = nextPlanStats
                currentMonthExpense = nextMonthSpent
                cashFailure = ""
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            cashFailure = e.message ?: "无法读取收支"
        }
    }

    val hasRunningTimer = state.timers.any { it.s("state") == "RUNNING" } && LocalDate.now() in from..to
    val financeMonthly = shouldUseMonthlyBuckets(period, window) && financeTrendChart != "heatmap"
    val timeMonthly = shouldUseMonthlyBuckets(period, window) && timeTrendChart != "heatmap"
    LaunchedEffect(state.revision, state.datasetEpoch, window, financeMonthly) {
        if (window.from < window.to) {
            val expectedEpoch = vm.store.currentEpoch()
            val refreshed = withContext(Dispatchers.IO) {
                runCatching { vm.store.cashflowTrendSeries(window, financeMonthly) }.getOrNull()
            }
            if (refreshed != null && vm.store.currentEpoch() == expectedEpoch) {
                financeSeries = refreshed
            }
        } else {
            financeSeries = emptyList<JSONObject>() to emptyList()
        }
    }
    LaunchedEffect(state.revision, state.datasetEpoch, from, to, prevWindow, hasRunningTimer, timeMonthly) {
        do {
            val expectedEpoch = vm.store.currentEpoch()
            try {
                val (nextTime, nextPrevTime, nextTimeSeries) = withContext(Dispatchers.IO) {
                    val cur = vm.store.timeComposition(from, to)
                    val prev = runCatching { vm.store.timeComposition(prevWindow.from, prevWindow.to) }.getOrNull()
                    val series = if (from < to) {
                        runCatching { vm.store.dailyTimeSeries(window, timeMonthly) }.getOrDefault(emptyList())
                    } else emptyList()
                    Triple(cur, prev, series)
                }
                if (vm.store.currentEpoch() == expectedEpoch) {
                    time = nextTime
                    prevTime = nextPrevTime
                    timeSeries = nextTimeSeries
                    timeFailure = ""
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                timeFailure = e.message ?: "无法读取时间分布"
                break
            }
            if (hasRunningTimer) kotlinx.coroutines.delay(5000)
        } while (hasRunningTimer)
    }

    val colors = MaterialTheme.colorScheme
    val currentGroupIds = state.assetGroups.map { it.s("groupId") }.filter(String::isNotBlank).toSet()
    val currentCarriers = state.assetGroups.flatMap { group ->
        group.optJSONArray("carrierMetricIds")?.let { ids -> (0 until ids.length()).map(ids::optString) }.orEmpty()
    }.toSet()
    val overviewBoards = pinnedViews.filterNot { board ->
        val chart = boardComponents(board).singleOrNull() ?: return@filterNot false
        val linked = chart.s("assetGroupId") in currentGroupIds ||
            chart.s("assetGroupId") == DEFAULT_ASSET_GROUP && currentGroupIds.isNotEmpty() ||
            chart.s("centerMetricId") in currentCarriers
        chart.s("component") == "chart" && linked && resolveComponentWindow(chart, isMultiMetric = true).isLiveCurrent
    }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (state.accountBalances.isNotEmpty() || state.assetGroups.isNotEmpty() || state.conflictReasons.isNotEmpty()) {
            CurrentBalances(
                assetGroups = state.assetGroups,
                accounts = state.accountBalances,
                conflicts = state.conflictReasons,
                onSelectView = onSelectView,
                today = systemToday,
                health = accountHealth,
                onOpenUnlinkedRecords = onOpenRecords?.let { open ->
                    { h ->
                        open(
                            AnalysisRecordsRequest(
                                from = h.from,
                                to = h.to,
                                kind = AnalysisRecordKind.UNLINKED_CASHFLOW,
                                label = "待关联账户的收支"
                            )
                        )
                    }
                }
            )
        }
        LocalBriefingCard(
            vm = vm,
            state = state,
            onOpenMetric = { mid -> onSelectView("metric:$mid") },
            onRecordMetric = { metric -> onRecord?.invoke(metric) },
            onOpenRecords = onOpenRecords
        )
        AtlasSectionTitle("时段概览")
        AtlasPeriodTabs(analysisPeriods, period, { period = it })
        TimeRangeControl(
            period = period,
            anchor = anchor,
            from = from,
            to = to,
            onSelect = { date = it.toString() },
            onSelectCustomRange = { rf, rt ->
                period = CUSTOM_PERIOD
                customFrom = rf.toString()
                customTo = rt.toString()
                date = rt.toString()
            }
        )

        if (activityFailure.isNotBlank()) Text(activityFailure, color = colors.error)
        if (timeFailure.isNotBlank()) Text(timeFailure, color = colors.error)
        if (cashFailure.isNotBlank()) Text(cashFailure, color = colors.error)

        val cash = finance?.cash.orEmpty()
        val primaryCash = cash.firstOrNull { it.s("unit") == "元" } ?: cash.firstOrNull()
        val recordedTime = time?.timed?.entries?.sortedByDescending { it.value }?.map { ChartSlice(it.key, it.value) }.orEmpty()
        val untimedTime = time?.untimed?.entries?.sortedByDescending { it.value }?.map { ChartSlice(it.key, it.value) }.orEmpty()
        val totalRecordedSeconds = remember(recordedTime) { MathEngine.sum(recordedTime.map { it.value }) }
        val totalUntimedSeconds = remember(untimedTime) { MathEngine.sum(untimedTime.map { it.value }) }
        val hasTimeData = recordedTime.isNotEmpty() || untimedTime.isNotEmpty()
        val hasActivityData = (activity?.total ?: 0L) > 0L
        val hasFinanceData = cash.isNotEmpty() || !finance?.spending.isNullOrEmpty()
        val hasPlanStats = planStats != null && (planStats!!.activePlanCount > 0 || planStats!!.evaluatedCount > 0 || planStats!!.netStarlightDelta != 0)

        if (!hasActivityData && !hasTimeData && !hasFinanceData && !hasPlanStats && time != null) {
            AtlasEmptyState("这段时间还没有记录", "可以切换日/周/月/年或查看其他日期。", AtlasSymbol.Analysis)
        } else {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (hasFinanceData && primaryCash != null) {
                        val unit = primaryCash.s("unit", "元")
                        val curExpVal = primaryCash.s("expense").toBigDecimalOrNull()
                        val prevPrimaryCash = prevFinance?.cash?.firstOrNull { it.s("unit") == unit }
                        val prevExpVal = prevPrimaryCash?.s("expense")?.toBigDecimalOrNull()
                        val financeDelta = remember(period, curExpVal, prevExpVal, partialCurrent) {
                            if (prevExpVal != null && prevExpVal.signum() > 0) {
                                computePeriodDelta(period, curExpVal, prevExpVal, partialCurrent = partialCurrent)
                            } else null
                        }
                        val exp = curExpVal?.let { "${displayDecimal(it, 2)} $unit" } ?: "0 $unit"
                        val inc = primaryCash.s("income").toBigDecimalOrNull()?.let { "收入 ${displayDecimal(it, 2)} $unit" }
                        val net = primaryCash.s("net").toBigDecimalOrNull()?.let { "净额 ${displayDecimal(it, 2)} $unit" }
                        val sub = listOfNotNull(inc, net, "${primaryCash.optLong("missingCount")} 笔待补".takeIf { primaryCash.optLong("missingCount") > 0 }).joinToString(" · ")
                        OverviewSummaryRow(
                            symbol = AtlasSymbol.Change,
                            title = "收支",
                            primaryValue = "支出 $exp",
                            subtitle = sub.ifBlank { "查看收支与支出构成" },
                            expanded = activeDetailChart == "finance",
                            delta = financeDelta,
                            favorableDown = true,
                            onClick = { activeDetailChart = if (activeDetailChart == "finance") "" else "finance" }
                        )
                    }
                    state.monthlyBudgetCny?.let { budgetVal ->
                        val budgetStatus = remember(currentMonthExpense, budgetVal, systemToday) {
                            computeMonthlyBudgetProgress(currentMonthExpense, budgetVal, systemToday, YearMonth.from(systemToday))
                        }
                        if (budgetStatus != null) {
                            MonthlyBudgetBar(
                                status = budgetStatus,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            )
                        }
                    }
                    if (hasTimeData) {
                        if (hasFinanceData) HorizontalDivider(color = colors.outlineVariant)
                        val curDurSec = if (recordedTime.isNotEmpty()) totalRecordedSeconds else totalUntimedSeconds
                        val prevDurSec = remember(prevTime, recordedTime.isNotEmpty()) {
                            val pt = prevTime ?: return@remember null
                            val map = if (recordedTime.isNotEmpty()) pt.timed else pt.untimed
                            if (map.isEmpty()) null else MathEngine.sum(map.values.toList())
                        }
                        val timeDelta = remember(period, curDurSec, prevDurSec, partialCurrent) {
                            computePeriodDelta(period, curDurSec, prevDurSec, formatAbsolute = ::formatDuration, partialCurrent = partialCurrent)
                        }
                        val mainDur = formatDuration(curDurSec)
                        val topItem = (recordedTime.firstOrNull() ?: untimedTime.firstOrNull())?.let { "最多：${it.name}" }.orEmpty()
                        OverviewSummaryRow(
                            symbol = AtlasSymbol.Duration,
                            title = "时间分配",
                            primaryValue = mainDur,
                            subtitle = topItem.ifBlank { "查看时间占比" },
                            expanded = activeDetailChart == "time",
                            delta = timeDelta,
                            onClick = { activeDetailChart = if (activeDetailChart == "time") "" else "time" }
                        )
                    }
                    if (hasActivityData) {
                        if (hasFinanceData || hasTimeData) HorizontalDivider(color = colors.outlineVariant)
                        val rec = activity!!
                        val prevTotal = prevActivity?.total?.takeIf { it > 0L }?.toBigDecimal()
                        val actDelta = remember(period, rec.total, prevTotal, partialCurrent) {
                            computePeriodDelta(period, rec.total.toBigDecimal(), prevTotal, partialCurrent = partialCurrent)
                        }
                        OverviewSummaryRow(
                            symbol = AtlasSymbol.Analysis,
                            title = "记录活动",
                            primaryValue = "${rec.total} 条",
                            subtitle = "${rec.days.size} 天有记录" + (if (rec.notes > 0) " · ${rec.notes} 条笔记" else ""),
                            expanded = activeDetailChart == "activity",
                            delta = actDelta,
                            onClick = {
                                activeDetailChart = if (activeDetailChart == "activity") "" else "activity"
                            }
                        )
                    }
                    if (hasPlanStats) {
                        val ps = planStats!!
                        if (hasFinanceData || hasTimeData || hasActivityData) HorizontalDivider(color = colors.outlineVariant)
                        val rateLabel = if (ps.evaluatedCount > 0) "${(ps.completionRate * 100f).toInt()}%" else "进行中"
                        val netLabel = when {
                            ps.netStarlightDelta > 0 -> "星辉 +${ps.netStarlightDelta}"
                            ps.netStarlightDelta < 0 -> "星辉 ${ps.netStarlightDelta}"
                            else -> null
                        }
                        val sub = listOfNotNull(
                            "完成 ${ps.completedCount}",
                            if (ps.failedCount > 0) "未完成 ${ps.failedCount}" else null,
                            if (ps.autoCheckedCount > 0) "自动打卡 ${ps.autoCheckedCount}" else null,
                            if (ps.excusedCount + ps.graceWaivedCount > 0) "请假/免扣 ${ps.excusedCount + ps.graceWaivedCount}" else null,
                            netLabel
                        ).joinToString(" · ")
                        OverviewSummaryRow(
                            symbol = AtlasSymbol.Plan,
                            title = "计划达成",
                            primaryValue = rateLabel,
                            subtitle = sub.ifBlank { "${ps.activePlanCount} 个活跃计划" },
                            expanded = false,
                            onClick = null
                        )
                    }
                    val metricCount = remember(state.objects) { state.objects.count { it.s("type") == "METRIC" && it.optInt("archived") == 0 } }
                    if (metricCount >= 2) {
                        if (hasFinanceData || hasTimeData || hasActivityData || hasPlanStats) HorizontalDivider(color = colors.outlineVariant)
                        OverviewSummaryRow(
                            symbol = AtlasSymbol.Star,
                            title = "星图双轴关联",
                            primaryValue = "跨领域叠加",
                            subtitle = "任选两项指标查看相关系数与当日全景事件",
                            expanded = false,
                            onClick = { onSelectView("starmap") }
                        )
                    }
                }
            }
        }

        // 按需展开的单一激活图表详情（带丝滑物理过渡，避免整屏未激活图表同时堆叠）
        AnimatedContent(
            targetState = activeDetailChart,
            transitionSpec = {
                (fadeIn(tween(220)) + expandVertically(AtlasSprings.FluidIntSize)) togetherWith
                    (fadeOut(tween(130)) + shrinkVertically(AtlasSprings.FluidIntSize))
            },
            label = "overview-detail-chart"
        ) { currentDetail ->
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (currentDetail) {
                    "finance" -> {
                        if (cash.isNotEmpty()) {
                            cash.forEach { CashflowSummary(it) }
                        }
                        val (expSeries, incSeries) = financeSeries
                        if (from < to && (expSeries.isNotEmpty() || incSeries.isNotEmpty())) {
                            val activeKind = when {
                                financeTrendKind == "income" && incSeries.isNotEmpty() -> "income"
                                expSeries.isNotEmpty() -> "expense"
                                else -> "income"
                            }
                            val activePoints = if (activeKind == "income") incSeries else expSeries
                            val activeHeading = if (activeKind == "income") {
                                if (financeMonthly) "每月收入" else "每日收入"
                            } else {
                                if (financeMonthly) "每月支出" else "每日支出"
                            }
                            OutlinedCard(Modifier.fillMaxWidth().animateContentSize(AtlasSprings.FluidIntSize)) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    if (expSeries.isNotEmpty() && incSeries.isNotEmpty()) {
                                        AtlasPeriodTabs(
                                            options = listOf("支出", "收入"),
                                            selected = if (activeKind == "income") "收入" else "支出",
                                            onSelect = { financeTrendKind = if (it == "收入") "income" else "expense" }
                                        )
                                    }
                                    ChartStyleTabs(financeTrendChart, supported = listOf("bar", "line", "heatmap")) { financeTrendChart = it }
                                    Trend(
                                        points = activePoints,
                                        unit = "元",
                                        type = financeTrendChart,
                                        breakAtMissing = true,
                                        from = from,
                                        to = to,
                                        monthly = financeMonthly,
                                        decimals = 2,
                                        showStatistics = true,
                                        heading = if (financeTrendChart == "heatmap") (if (activeKind == "income") "收入日历" else "支出日历") else activeHeading,
                                        onOpenRecords = onOpenRecords?.let { open ->
                                            { day ->
                                                val bucket = window.bucket(day, financeMonthly)
                                                open(AnalysisRecordsRequest(bucket.from, bucket.to, AnalysisRecordKind.ACTIVITY, label = activeHeading))
                                            }
                                        }
                                    )
                                }
                            }
                        }
                        // 仅当存在 ≥ 2 个支出分类时展示分类占比构成，避免单分类 100% 单色环/无日期单柱废图
                        finance?.spending?.takeIf { it.size >= 2 }?.let { spending ->
                            OutlinedCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("支出构成", style = MaterialTheme.typography.titleSmall)
                                    ChartStyleTabs(spendingChart, supported = listOf("ring", "bar")) { spendingChart = it }
                                    CompositionChart(spending, spendingChart, { analysisMeasurement(it, "元") })
                                }
                            }
                        }
                    }
                    "time" -> {
                        if (from < to && timeSeries.isNotEmpty()) {
                            OutlinedCard(Modifier.fillMaxWidth().animateContentSize(AtlasSprings.FluidIntSize)) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    ChartStyleTabs(timeTrendChart, supported = listOf("bar", "line", "heatmap")) { timeTrendChart = it }
                                    Trend(
                                        points = timeSeries,
                                        unit = "小时",
                                        type = timeTrendChart,
                                        breakAtMissing = true,
                                        from = from,
                                        to = to,
                                        monthly = timeMonthly,
                                        decimals = 2,
                                        showStatistics = true,
                                        heading = if (timeTrendChart == "heatmap") "时长日历" else if (timeMonthly) "每月时长" else "每日时长",
                                        onOpenRecords = onOpenRecords?.let { open ->
                                            { day ->
                                                val bucket = window.bucket(day, timeMonthly)
                                                open(AnalysisRecordsRequest(bucket.from, bucket.to, AnalysisRecordKind.ACTIVITY, label = "时间记录"))
                                            }
                                        }
                                    )
                                }
                            }
                        }
                        if (recordedTime.isNotEmpty()) {
                            val hasMultipleActivities = recordedTime.size >= 2
                            val effectiveWholePeriod = if (hasMultipleActivities) wholePeriod else true
                            OutlinedCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    AtlasSectionTitle(if (hasMultipleActivities) "时间占比" else "占全时段比例")
                                    if (hasMultipleActivities) {
                                        AtlasPeriodTabs(listOf("已记录", "整个时段"), if (wholePeriod) "整个时段" else "已记录",
                                            { wholePeriod = it == "整个时段" })
                                    }
                                    val fullRange = if (effectiveWholePeriod) {
                                        val zone = ZoneId.systemDefault()
                                        val beginning = from.atStartOfDay(zone).toInstant()
                                        val end = to.plusDays(1).atStartOfDay(zone).toInstant()
                                        val unrecorded = (secondsBetween(beginning, end) - totalRecordedSeconds)
                                            .coerceAtLeast(BigDecimal.ZERO)
                                        if (unrecorded.signum() > 0) recordedTime + ChartSlice("未记录", unrecorded, unrecorded = true) else recordedTime
                                    } else recordedTime
                                    ChartStyleTabs(timeChart, supported = listOf("ring", "bar")) { timeChart = it }
                                    CompositionChart(fullRange, timeChart, ::formatDuration, summary = if (effectiveWholePeriod) "所选时段" else "已记录")
                                }
                            }
                        }
                        if (untimedTime.size >= 2 || (untimedTime.isNotEmpty() && from == to)) OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("仅记录时长", style = MaterialTheme.typography.titleSmall)
                                CompositionPie(untimedTime, ::formatDuration)
                            }
                        }
                    }
                    "activity" -> {
                        val monthly = shouldUseMonthlyBuckets(period, window) && activityChart != "heatmap"
                        activity?.takeIf { it.total > 0 }?.let { records ->
                            OverviewRecordGroups(records.groups, window, onOpenRecords)
                            val series = remember(records, monthly) { records.series(monthly) }
                            OutlinedCard(Modifier.fillMaxWidth().animateContentSize(AtlasSprings.FluidIntSize)) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    ChartStyleTabs(activityChart, supported = listOf("line", "bar", "heatmap")) { activityChart = it }
                                    Trend(series, "条", activityChart, breakAtMissing = true, from = from, to = to, monthly = monthly, showStatistics = true,
                                        heading = if (activityChart == "heatmap") "记录日历" else if (monthly) "每月记录" else "每日记录",
                                        onOpenRecords = onOpenRecords?.let { open -> { day ->
                                            val bucket = window.bucket(day, monthly)
                                            open(AnalysisRecordsRequest(bucket.from, bucket.to, AnalysisRecordKind.ACTIVITY, label = "记录活动"))
                                        } })
                                }
                            }
                        }
                    }
                }
            }
        }

        // 1. 已固定看板：重要概览优先，首屏默认展开最多 2 张，更多可按需展开或直接点进单看板详情
        if (overviewBoards.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                AtlasSectionTitle("已固定")
                if (overviewBoards.size > 2) {
                    TextButton(onClick = { showAllPinned = !showAllPinned }) {
                        Text(if (showAllPinned) "收起其余" else "全部 ${overviewBoards.size} 项")
                    }
                }
            }
            val firstId = overviewBoards.first().s("id")
            val displayedPinned = if (showAllPinned) overviewBoards else overviewBoards.take(2)
            displayedPinned.forEach { view ->
                val vid = view.s("id")
                PinnedBoardCard(
                    view = view,
                    vm = vm,
                    revision = state.revision,
                    objects = state.objects,
                    showRangeControls = false,
                    onPinFirst = if (vid == firstId) null else ({ onPinFirst(vid) }),
                    onHide = { onHideView(view) },
                    onOpenDetail = { onSelectView("view:$vid") },
                    onOpenRecords = onOpenRecords,
                    onRecord = onRecord
                )
            }
        }


    }
}

@Composable
private fun CurrentBalances(
    assetGroups: List<JSONObject>,
    accounts: List<JSONObject>,
    conflicts: List<String>,
    onSelectView: (String) -> Unit,
    today: LocalDate = LocalDate.now(),
    health: AccountHealthSummary? = null,
    onOpenUnlinkedRecords: ((AccountHealthSummary) -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    var accountsOpenOverride by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val accountsOpen = accountsOpenOverride ?: (accounts.size <= 4)
    val palette = remember(tokens.chartPalette, colors.primary) {
        tokens.chartPalette.ifEmpty {
            listOf(colors.primary, Color(0xFFE06E8E), Color(0xFF478DC7), Color(0xFF8D75E6), Color(0xFFDE915E), Color(0xFF429686))
        }
    }
    val accountIndexByKey = remember(accounts) {
        accounts.mapIndexed { idx, acc -> acc.s("accountKey") to idx }.toMap()
    }
    val fallbackPositiveWeights = remember(accounts) {
        val pos = accounts.mapIndexedNotNull { idx, acc ->
            val v = acc.s("computedBalance").toBigDecimalOrNull()
            if (v != null && v.signum() > 0) idx to v.toDouble() else null
        }
        val total = pos.sumOf { it.second }
        if (pos.size >= 2 && total > 0.0) pos.map { (idx, v) -> idx to (v / total).toFloat() }
        else emptyList()
    }
    OutlinedCard(Modifier.fillMaxWidth().atlasEntrance(key = "current-balances")) {
        Box(Modifier.fillMaxWidth()) {
            // 源自应用图标的晨曦星图英雄卡氛围层（drawWithCache 缓存，零每帧分配）
            Spacer(
                Modifier
                    .matchParentSize()
                    .drawWithCache {
                        val bgBrush = Brush.linearGradient(
                            colors = listOf(
                                colors.primary.copy(alpha = if (tokens.dark) 0.16f else 0.08f),
                                Color.Transparent,
                                tokens.dawnGlow.copy(alpha = if (tokens.dark) 0.14f else 0.13f)
                            ),
                            start = Offset.Zero,
                            end = Offset(size.width, size.height)
                        )
                        val sunCenter = Offset(size.width * 0.88f, size.height * 0.20f)
                        val sunRadius = size.width * 0.42f
                        val sunBrush = Brush.radialGradient(
                            listOf(tokens.dawnGlow.copy(alpha = if (tokens.dark) 0.16f else 0.20f), Color.Transparent),
                            center = sunCenter,
                            radius = sunRadius
                        )
                        val orbitPivot = Offset(size.width * 0.72f, size.height * 0.35f)
                        val orbitTopLeft = Offset(size.width * 0.30f, size.height * 0.12f)
                        val orbitSize = Size(size.width * 0.82f, size.height * 0.65f)
                        val orbitStroke = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round)
                        val orbitColor = colors.primary.copy(alpha = 0.09f)
                        val starPath = buildFourPointStarPath(Offset(size.width - 22.dp.toPx(), 18.dp.toPx()), 6.dp.toPx())
                        val primaryColor = colors.primary
                        onDrawBehind {
                            drawRect(brush = bgBrush)
                            drawCircle(brush = sunBrush, radius = sunRadius, center = sunCenter)
                            rotate(-14f, pivot = orbitPivot) {
                                drawArc(
                                    color = orbitColor,
                                    startAngle = 15f,
                                    sweepAngle = 160f,
                                    useCenter = false,
                                    topLeft = orbitTopLeft,
                                    size = orbitSize,
                                    style = orbitStroke
                                )
                            }
                            drawPath(starPath, color = primaryColor, alpha = 0.22f)
                        }
                    }
            )
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                for (group in assetGroups) {
                    val id = group.s("groupId").ifBlank { DEFAULT_ASSET_GROUP }
                    val amount = group.s("value").toBigDecimalOrNull()
                    val members = group.optInt("memberCount")
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 76.dp)
                            .clickable(role = Role.Button) { onSelectView("assets:$id") }
                            .padding(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(group.s("title", "总资产"), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (members > 0) Text(
                                    "$members 个账户 · 查看构成",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            AtlasGlyph(AtlasSymbol.Next, colors.primary, size = 16.dp)
                        }
                        Text(
                            amount?.let { analysisMeasurement(it, group.s("unit", "元"), 2) } ?: "待核对",
                            style = MaterialTheme.typography.headlineMedium,
                            color = colors.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        val groupWeights = remember(group, accountIndexByKey, fallbackPositiveWeights) {
                            val items = group.optJSONArray("items")?.objects().orEmpty()
                            val pos = items.mapIndexedNotNull { localIdx, item ->
                                if (item.s("status", "ok") != "ok") return@mapIndexedNotNull null
                                val v = item.s("value").toBigDecimalOrNull()?.takeIf { it.signum() > 0 } ?: return@mapIndexedNotNull null
                                val colorIdx = accountIndexByKey[item.s("accountKey")] ?: localIdx
                                colorIdx to v.toDouble()
                            }
                            val sum = pos.sumOf { it.second }
                            if (pos.size >= 2 && sum > 0.0) pos.map { (ci, v) -> ci to (v / sum).toFloat() }
                            else if (items.isEmpty()) fallbackPositiveWeights
                            else emptyList()
                        }
                        if (groupWeights.isNotEmpty()) {
                            Spacer(
                                Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .padding(top = 1.dp)
                                    .testTag("asset-composition-bar")
                                    .drawWithCache {
                                        val gapPx = 2.dp.toPx()
                                        val r = CornerRadius(size.height / 2f)
                                        onDrawBehind {
                                            val totalGap = gapPx * (groupWeights.size - 1)
                                            val avail = (size.width - totalGap).coerceAtLeast(1f)
                                            var x = 0f
                                            groupWeights.forEach { (accountIdx, ratio) ->
                                                val w = (avail * ratio).coerceAtLeast(3.dp.toPx()).coerceAtMost((size.width - x).coerceAtLeast(0f))
                                                if (w > 0f) {
                                                    drawRoundRect(
                                                        color = palette[accountIdx % palette.size],
                                                        topLeft = Offset(x, 0f),
                                                        size = Size(w, size.height),
                                                        cornerRadius = r
                                                    )
                                                    x += w + gapPx
                                                }
                                            }
                                        }
                                    }
                            )
                        }
                    }
                }
                if (conflicts.isNotEmpty() && assetGroups.isEmpty()) {
                    Text(conflicts.first(), style = MaterialTheme.typography.bodySmall, color = colors.error)
                }
                if (accounts.isNotEmpty()) {
                    if (assetGroups.isNotEmpty()) HorizontalDivider(color = colors.outlineVariant)
                    val showAccounts = assetGroups.isEmpty() || accountsOpen
                    if (assetGroups.isNotEmpty()) {
                        TextButton(
                            onClick = { accountsOpenOverride = !accountsOpen },
                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)
                        ) {
                            Text(if (accountsOpen) "收起账户余额" else "查看账户余额（${accounts.size}）")
                        }
                    }
                    AnimatedVisibility(
                        visible = showAccounts,
                        enter = expandVertically(AtlasSprings.FluidIntSize) + fadeIn(),
                        exit = shrinkVertically(AtlasSprings.FluidIntSize) + fadeOut()
                    ) {
                        Column {
                            accounts.forEachIndexed { idx, account ->
                                val id = accountMetricId(account)
                                val anchorStr = account.s("anchorDate")
                                val recencyHint = remember(anchorStr, today) {
                                    val d = runCatching { LocalDate.parse(anchorStr) }.getOrNull() ?: return@remember ""
                                    val gap = ChronoUnit.DAYS.between(d, today)
                                    when {
                                        gap == 0L -> "实测今日"
                                        gap == 1L -> "实测昨日"
                                        gap in 2L..60L -> "实测 ${gap} 天前"
                                        gap > 60L -> "实测 $anchorStr"
                                        else -> "实测 $anchorStr"
                                    }
                                }
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .clickable(enabled = id.isNotBlank(), role = Role.Button) { onSelectView("metric:$id") },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Box(
                                        Modifier
                                            .size(8.dp)
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(palette[idx % palette.size])
                                    )
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        Text(
                                            account.s("displayName").ifBlank { account.s("name", "账户") },
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (recencyHint.isNotBlank()) {
                                            Text(
                                                recencyHint,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.onSurfaceVariant
                                            )
                                        }
                                    }
                                    val amount = account.s("computedBalance").toBigDecimalOrNull()
                                    Text(
                                        amount?.let { analysisMeasurement(it, account.s("unit", "元"), 2) } ?: "待核对",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = colors.onSurface
                                    )
                                    AtlasGlyph(AtlasSymbol.Next, colors.onSurfaceVariant, size = 15.dp)
                                }
                            }
                        }
                    }
                }
                if (health != null && health.hasIssues) {
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.7f))
                    val parts = buildList {
                        if (health.unlinkedCount > 0) {
                            val amtText = if (health.unlinkedAmount.signum() > 0) "（共 ${displayDecimal(health.unlinkedAmount, 2)} 元）" else ""
                            add("近期有 ${health.unlinkedCount} 笔收支未关联账户$amtText")
                        }
                        if (health.uncertainSameDayCount > 0) {
                            add("${health.uncertainSameDayCount} 笔同日流水先后待核对")
                        }
                    }
                    val canDrill = health.unlinkedCount > 0 && onOpenUnlinkedRecords != null
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .then(
                                if (canDrill) Modifier.clickable(role = Role.Button) { onOpenUnlinkedRecords?.invoke(health) }
                                else Modifier
                            )
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = parts.joinToString(" · ") + if (canDrill) " · 点击补绑" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.tertiary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (canDrill) {
                            AtlasGlyph(AtlasSymbol.Next, colors.tertiary, size = 14.dp)
                        }
                    }
                }
            }
        }
    }
}

private fun accountMetricId(account: JSONObject): String = account.s("snapshotMetricId").ifBlank {
    account.optJSONArray("ledgerMetricIds")?.optString(0).orEmpty()
}

@Composable
private fun AssetGroupDetail(group: JSONObject, state: AtlasState, vm: AtlasModel) {
    val id = group.s("groupId")
    val date = LocalDate.parse(group.s("asOf"))
    val chart = remember(group) { accountCompositionChart(group, AnalysisWindow(date, date)) }
    val accountOptions = state.accountBalances.filter { accountMetricId(it).isNotBlank() }
    var editing by rememberSaveable(id) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("截至 $date", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (accountOptions.isNotEmpty()) TextButton(onClick = { editing = true }) { Text("编辑构成") }
                }
                AccountCompositionContent(chart, style = "ring")
            }
        }
        if (state.error.isNotBlank()) Text(state.error, color = MaterialTheme.colorScheme.error)
    }
    if (editing) {
        val memberKeys = group.optJSONArray("items")?.objects().orEmpty().map { it.s("accountKey") }.toSet()
        var selected by remember(group.s("groupId")) {
            mutableStateOf(accountOptions.filter { it.s("accountKey") in memberKeys }.map(::accountMetricId).toSet())
        }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("选择计入的账户") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    for (account in accountOptions) {
                        val metric = accountMetricId(account)
                        val checked = metric in selected
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox) {
                                selected = if (it) selected + metric else selected - metric
                            },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Checkbox(checked, onCheckedChange = null)
                            Text(account.s("displayName").ifBlank { account.s("name") })
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = selected.isNotEmpty() && !state.localBusy, onClick = {
                    val args = obj("memberMetricIds" to JSONArray(selected.toList()))
                    if (id != DEFAULT_ASSET_GROUP) args.put("id", id)
                    vm.action("atlas.setAssetGroup", args, "正在保存资产构成")
                    editing = false
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun OverviewSummaryRow(
    symbol: AtlasSymbol,
    title: String,
    primaryValue: String,
    subtitle: String,
    expanded: Boolean,
    delta: PeriodDelta? = null,
    favorableDown: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val haptics = rememberAtlasHaptics()
    val badgeTint = when (symbol) {
        AtlasSymbol.Change -> colors.tertiary
        AtlasSymbol.Duration -> colors.primary
        else -> tokens.chartPalette.getOrElse(2) { colors.primary }
    }
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = AtlasSprings.SnappyFloat,
        label = "overview-row-arrow"
    )
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).then(
            if (onClick != null) Modifier.clickable(role = Role.Button) {
                haptics()
                onClick()
            } else Modifier
        ).padding(vertical = 6.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        AtlasIconBadge(
            symbol = symbol,
            tint = badgeTint,
            containerColor = badgeTint.copy(alpha = 0.13f),
            size = 38.dp,
            iconSize = 19.dp,
            contentDescription = title
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (subtitle.isNotBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Column(
            modifier = Modifier.widthIn(max = 148.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                primaryValue,
                style = MaterialTheme.typography.titleSmall,
                color = colors.primary,
                textAlign = TextAlign.End,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (delta != null) {
                PeriodDeltaPill(delta = delta, favorableDown = favorableDown)
            }
        }
        if (onClick != null) {
            Box(Modifier.rotate(arrowRotation)) {
                AtlasGlyph(AtlasSymbol.Next, colors.onSurfaceVariant, size = 16.dp)
            }
        }
    }
}

@Composable
private fun OverviewRecordGroups(
    groups: List<ActivityGroup>, window: AnalysisWindow, onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?
) {
    if (groups.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val top = groups.first().count
    OutlinedCard(Modifier.fillMaxWidth().animateContentSize(tween(240))) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            AtlasSectionTitle("记录分布")
            (if (expanded) groups else groups.take(4)).forEach { group ->
                val progress by animateFloatAsState((group.count.toDouble() / top).toFloat(), tween(380), label = "group-count")
                val open = onOpenRecords?.let { browse -> {
                    val kind = if (group.metricId.isBlank()) AnalysisRecordKind.NOTES else AnalysisRecordKind.COUNT
                    browse(AnalysisRecordsRequest(window.from, window.to, kind, group.metricId, group.title))
                } }
                Column(Modifier.fillMaxWidth().then(
                    if (open == null) Modifier else Modifier.clickable(role = Role.Button, onClick = open)
                ).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(group.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Text("${group.count} 条", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                        if (open != null) AtlasGlyph(AtlasSymbol.Next, colors.onSurfaceVariant, size = 15.dp)
                    }
                    LinearProgressIndicator(
                        progress = { progress }, modifier = Modifier.fillMaxWidth().height(4.dp),
                        color = colors.primary, trackColor = colors.surfaceContainerHigh
                    )
                }
            }
            if (groups.size > 4) TextButton(onClick = { expanded = !expanded }, modifier = Modifier.align(Alignment.End)) {
                Text(if (expanded) "收起" else "查看全部 ${groups.size} 项")
            }
        }
    }
}

@Composable
private fun CashflowSummary(cash: JSONObject) {
    val colors = MaterialTheme.colorScheme
    val unit = cash.s("unit")
    fun value(key: String) = cash.s(key).toBigDecimalOrNull()?.let { displayDecimal(it, 2) }
        ?.let { "$it $unit".trim() } ?: "待补充"
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("净额", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                AnimatedAnalysisValue(value("net"))
            }
            HorizontalDivider(color = colors.outlineVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("收入", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    AnimatedAnalysisValue(value("income"), small = true)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("支出净额", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    AnimatedAnalysisValue(value("expense"), small = true)
                }
            }
            if (cash.optLong("missingCount") > 0) {
                Text("${cash.optLong("missingCount")} 笔金额待补充",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun TimeRangeControl(
    period: String,
    anchor: LocalDate,
    from: LocalDate,
    to: LocalDate,
    onSelect: (LocalDate) -> Unit,
    onSelectCustomRange: ((LocalDate, LocalDate) -> Unit)? = null
) {
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var customRangeOpen by rememberSaveable { mutableStateOf(false) }
    val rangeDate = remember { java.time.format.DateTimeFormatter.ofPattern("M月d日") }
    val title = when (period) {
        CUSTOM_PERIOD -> {
            val days = (to.toEpochDay() - from.toEpochDay() + 1L).coerceAtLeast(1L)
            if (from == to) {
                if (from == LocalDate.now()) "今天 · ${from.format(rangeDate)}" else from.toString()
            } else {
                val left = if (from.year == to.year) from.format(rangeDate) else "${from.year}年${from.format(rangeDate)}"
                val right = if (from.year == to.year) to.format(rangeDate) else "${to.year}年${to.format(rangeDate)}"
                "$left – $right · ${days}天"
            }
        }
        "年" -> "${anchor.year} 年"
        "月" -> monthTitle(YearMonth.from(anchor))
        "周" -> {
            val left = if (from.year == to.year) from.format(rangeDate) else "${from.year} 年 ${from.format(rangeDate)}"
            "$left – ${to.format(rangeDate)}"
        }
        else -> if (anchor == LocalDate.now()) "今天 · ${anchor.format(rangeDate)}" else anchor.toString()
    }
    fun shift(direction: Long) {
        if (period == CUSTOM_PERIOD && onSelectCustomRange != null) {
            val shifted = shiftCustomWindow(from, to, direction)
            if (shifted.from.year in 1900..9999 && shifted.to.year in 1900..9999) {
                onSelectCustomRange(shifted.from, shifted.to)
            }
            return
        }
        val selected = when (period) {
            "年" -> anchor.plusYears(direction)
            "月" -> anchor.plusMonths(direction)
            "周" -> anchor.plusWeeks(direction)
            else -> anchor.plusDays(direction)
        }
        if (selected.year in 1900..9999) onSelect(selected)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        AtlasIconButton(AtlasSymbol.Back, if (period == CUSTOM_PERIOD) "上一时间段" else "上一$period", { shift(-1) })
        AtlasControl(
            title = title,
            icon = AtlasSymbol.Calendar,
            onClick = {
                if (period == CUSTOM_PERIOD && onSelectCustomRange != null) customRangeOpen = true
                else pickerOpen = true
            },
            modifier = Modifier.weight(1f).testTag("time-range-picker-$period")
        )
        AtlasIconButton(AtlasSymbol.Next, if (period == CUSTOM_PERIOD) "下一时间段" else "下一$period", { shift(1) })
    }
    val openCustom: (() -> Unit)? = onSelectCustomRange?.let {
        {
            pickerOpen = false
            customRangeOpen = true
        }
    }
    if (pickerOpen) {
        when (period) {
            "年" -> YearChoiceDialog(
                selectedYear = anchor.year,
                onDismiss = { pickerOpen = false },
                onSwitchCustomRange = openCustom,
                onSelect = { year ->
                    pickerOpen = false
                    onSelect(LocalDate.of(year, 1, 1))
                }
            )
            "月" -> MonthChoiceDialog(
                month = YearMonth.from(anchor),
                onDismiss = { pickerOpen = false },
                onSwitchCustomRange = openCustom,
                onSelect = { ym ->
                    pickerOpen = false
                    onSelect(ym.atDay(1))
                }
            )
            "周" -> WeekChoiceDialog(
                selectedAnchor = anchor,
                onDismiss = { pickerOpen = false },
                onSwitchCustomRange = openCustom,
                onSelect = { weekMonday ->
                    pickerOpen = false
                    onSelect(weekMonday)
                }
            )
            else -> DayChoiceDialog(
                selectedDate = anchor,
                onDismiss = { pickerOpen = false },
                onSwitchCustomRange = openCustom,
                onSelect = { day ->
                    pickerOpen = false
                    onSelect(day)
                }
            )
        }
    }
    if (customRangeOpen && onSelectCustomRange != null) {
        DateRangeChoiceDialog(
            initialFrom = from,
            initialTo = to,
            onDismiss = { customRangeOpen = false },
            onSelect = { pickedFrom, pickedTo ->
                customRangeOpen = false
                onSelectCustomRange(pickedFrom, pickedTo)
            }
        )
    }
}

internal fun formatDuration(seconds: BigDecimal): String {
    val minutes = seconds.divide(BigDecimal(60), 0, RoundingMode.HALF_UP).toLong()
    if (minutes == 0L) return "不足 1 分钟"
    val hours = minutes / 60
    val remainder = minutes % 60
    return when {
        hours == 0L -> "$remainder 分钟"
        remainder == 0L -> "$hours 小时"
        else -> "$hours 小时 $remainder 分钟"
    }
}

private fun monthTitle(month: YearMonth) = "${month.year} 年 ${month.monthValue} 月"

private val WEEKDAY_HEADERS = listOf("一", "二", "三", "四", "五", "六", "日")

@Composable
private fun PeriodDialogTitleRow(title: String, onSwitchCustomRange: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(title)
        if (onSwitchCustomRange != null) {
            TextButton(
                onClick = onSwitchCustomRange,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.heightIn(min = 32.dp).testTag("switch-custom-range")
            ) {
                Text("自选区间", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun DayChoiceDialog(
    selectedDate: LocalDate,
    onDismiss: () -> Unit,
    onSwitchCustomRange: (() -> Unit)? = null,
    onSelect: (LocalDate) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val today = remember { LocalDate.now() }
    var visibleMonth by remember(selectedDate) { mutableStateOf(YearMonth.from(selectedDate)) }
    val weeks = remember(visibleMonth) { weeksInMonthGrid(visibleMonth) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = { PeriodDialogTitleRow("选择日期", onSwitchCustomRange) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    AtlasIconButton(AtlasSymbol.Back, "上个月", { visibleMonth = visibleMonth.minusMonths(1) }, enabled = visibleMonth.year > 1900)
                    Text(monthTitle(visibleMonth), Modifier.weight(1f), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleSmall)
                    AtlasIconButton(AtlasSymbol.Next, "下个月", { visibleMonth = visibleMonth.plusMonths(1) }, enabled = visibleMonth.year < 9999)
                }
                Row(Modifier.fillMaxWidth()) {
                    WEEKDAY_HEADERS.forEach { wd ->
                        Text(
                            wd,
                            Modifier.weight(1f),
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    weeks.forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            row.forEach { day ->
                                val inMonth = YearMonth.from(day) == visibleMonth
                                val isSelected = day == selectedDate
                                val isToday = day == today
                                Surface(
                                    onClick = { onSelect(day) },
                                    modifier = Modifier.weight(1f).height(38.dp),
                                    shape = CircleShape,
                                    color = when {
                                        isSelected -> colors.primary
                                        isToday -> colors.primaryContainer.copy(alpha = 0.65f)
                                        else -> Color.Transparent
                                    }
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            day.dayOfMonth.toString(),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = when {
                                                isSelected -> colors.onPrimary
                                                isToday -> colors.primary
                                                inMonth -> colors.onSurface
                                                else -> colors.onSurfaceVariant.copy(alpha = 0.42f)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (selectedDate != today) {
                TextButton(onClick = { onSelect(today) }) { Text("回到今天") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun WeekChoiceDialog(
    selectedAnchor: LocalDate,
    onDismiss: () -> Unit,
    onSwitchCustomRange: (() -> Unit)? = null,
    onSelect: (LocalDate) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val today = remember { LocalDate.now() }
    val selectedWeek = remember(selectedAnchor) { analysisWindow("周", selectedAnchor) }
    val currentWeek = remember(today) { analysisWindow("周", today) }
    val fmt = remember { java.time.format.DateTimeFormatter.ofPattern("M/d") }
    var visibleMonth by remember(selectedWeek.from) { mutableStateOf(YearMonth.from(selectedAnchor)) }
    val weeks = remember(visibleMonth) { weeksInMonthGrid(visibleMonth) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = { PeriodDialogTitleRow("选择周", onSwitchCustomRange) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    AtlasIconButton(AtlasSymbol.Back, "上个月", { visibleMonth = visibleMonth.minusMonths(1) }, enabled = visibleMonth.year > 1900)
                    Text(monthTitle(visibleMonth), Modifier.weight(1f), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleSmall)
                    AtlasIconButton(AtlasSymbol.Next, "下个月", { visibleMonth = visibleMonth.plusMonths(1) }, enabled = visibleMonth.year < 9999)
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
                    WEEKDAY_HEADERS.forEach { wd ->
                        Text(
                            wd,
                            Modifier.weight(1f),
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    weeks.forEach { row ->
                        val monday = row.first()
                        val sunday = row.last()
                        val isSelectedWeek = monday == selectedWeek.from
                        val isThisWeek = monday == currentWeek.from
                        Surface(
                            onClick = { onSelect(monday) },
                            modifier = Modifier.fillMaxWidth().testTag("week-row-$monday"),
                            shape = RoundedCornerShape(14.dp),
                            color = when {
                                isSelectedWeek -> colors.primaryContainer
                                isThisWeek -> colors.surfaceContainerLow
                                else -> Color.Transparent
                            },
                            border = when {
                                isSelectedWeek -> BorderStroke(1.2.dp, colors.primary)
                                isThisWeek -> BorderStroke(1.dp, tokens.controlBorder)
                                else -> BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.45f))
                            }
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 7.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    row.forEach { day ->
                                        val inMonth = YearMonth.from(day) == visibleMonth
                                        val isToday = day == today
                                        Text(
                                            text = day.dayOfMonth.toString(),
                                            modifier = Modifier.weight(1f),
                                            textAlign = TextAlign.Center,
                                            style = if (isToday || isSelectedWeek) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodyMedium,
                                            color = when {
                                                isSelectedWeek && inMonth -> colors.onPrimaryContainer
                                                isSelectedWeek -> colors.onPrimaryContainer.copy(alpha = 0.65f)
                                                isToday -> colors.primary
                                                inMonth -> colors.onSurface
                                                else -> colors.onSurfaceVariant.copy(alpha = 0.45f)
                                            }
                                        )
                                    }
                                }
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "${monday.format(fmt)} – ${sunday.format(fmt)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isSelectedWeek) colors.primary else colors.onSurfaceVariant
                                    )
                                    if (isThisWeek) {
                                        Text("本周", style = MaterialTheme.typography.labelSmall, color = colors.primary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (selectedWeek != currentWeek) {
                TextButton(onClick = { onSelect(currentWeek.from) }) { Text("回到本周") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun MonthChoiceDialog(
    month: YearMonth,
    onDismiss: () -> Unit,
    onSwitchCustomRange: (() -> Unit)? = null,
    onSelect: (YearMonth) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val currentMonth = remember { YearMonth.now() }
    var year by rememberSaveable(month.year) { mutableIntStateOf(month.year) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = { PeriodDialogTitleRow("选择月份", onSwitchCustomRange) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    AtlasIconButton(AtlasSymbol.Back, "上一年", { year-- }, enabled = year > 1900)
                    Text("$year 年", Modifier.weight(1f), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleSmall)
                    AtlasIconButton(AtlasSymbol.Next, "下一年", { year++ }, enabled = year < 9999)
                }
                for (row in 0..3) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (column in 1..3) {
                            val number = row * 3 + column
                            val ym = YearMonth.of(year, number)
                            val selected = ym == month
                            val isCurrent = ym == currentMonth
                            Surface(
                                onClick = { onSelect(ym) },
                                modifier = Modifier.weight(1f).height(42.dp),
                                shape = RoundedCornerShape(12.dp),
                                color = when {
                                    selected -> colors.primaryContainer
                                    isCurrent -> colors.surfaceContainerLow
                                    else -> Color.Transparent
                                },
                                border = BorderStroke(
                                    width = if (selected) 1.2.dp else 1.dp,
                                    color = if (selected) colors.primary else tokens.controlBorder
                                )
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        "${number}月",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = when {
                                            selected -> colors.onPrimaryContainer
                                            isCurrent -> colors.primary
                                            else -> colors.onSurface
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (month != currentMonth) {
                TextButton(onClick = { onSelect(currentMonth) }) { Text("回到本月") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun YearChoiceDialog(
    selectedYear: Int,
    onDismiss: () -> Unit,
    onSwitchCustomRange: (() -> Unit)? = null,
    onSelect: (Int) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val currentYear = remember { LocalDate.now().year }
    var pageStart by rememberSaveable(selectedYear) { mutableIntStateOf(yearGridStart(selectedYear)) }
    val years = remember(pageStart) { yearGridFor(pageStart) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = { PeriodDialogTitleRow("选择年份", onSwitchCustomRange) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    AtlasIconButton(AtlasSymbol.Back, "前 12 年", { pageStart = (pageStart - 12).coerceAtLeast(1900) }, enabled = pageStart > 1900)
                    Text(
                        "${years.first()} – ${years.last()}",
                        Modifier.weight(1f),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.titleSmall
                    )
                    AtlasIconButton(AtlasSymbol.Next, "后 12 年", { pageStart = (pageStart + 12).coerceAtMost(9988) }, enabled = pageStart + 12 <= 9988)
                }
                years.chunked(3).forEach { rowYears ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        rowYears.forEach { y ->
                            val selected = y == selectedYear
                            val isCurrent = y == currentYear
                            Surface(
                                onClick = { onSelect(y) },
                                modifier = Modifier.weight(1f).height(42.dp).testTag("year-cell-$y"),
                                shape = RoundedCornerShape(12.dp),
                                color = when {
                                    selected -> colors.primaryContainer
                                    isCurrent -> colors.surfaceContainerLow
                                    else -> Color.Transparent
                                },
                                border = BorderStroke(
                                    width = if (selected) 1.2.dp else 1.dp,
                                    color = if (selected) colors.primary else tokens.controlBorder
                                )
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        "$y",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = when {
                                            selected -> colors.onPrimaryContainer
                                            isCurrent -> colors.primary
                                            else -> colors.onSurface
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (selectedYear != currentYear) {
                TextButton(onClick = { onSelect(currentYear) }) { Text("回到今年") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun DateRangeChoiceDialog(
    initialFrom: LocalDate,
    initialTo: LocalDate,
    onDismiss: () -> Unit,
    onSelect: (LocalDate, LocalDate) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val today = remember { LocalDate.now() }
    val fmt = remember { java.time.format.DateTimeFormatter.ofPattern("M月d日") }
    var startDate by remember(initialFrom, initialTo) { mutableStateOf<LocalDate?>(initialFrom) }
    var endDate by remember(initialFrom, initialTo) { mutableStateOf<LocalDate?>(initialTo) }
    var visibleMonth by remember(initialTo) { mutableStateOf(YearMonth.from(initialTo)) }
    val weeks = remember(visibleMonth) { weeksInMonthGrid(visibleMonth) }

    val rangeSummary = when {
        startDate != null && endDate != null -> {
            val f = minOf(startDate!!, endDate!!)
            val t = maxOf(startDate!!, endDate!!)
            val days = (t.toEpochDay() - f.toEpochDay() + 1L).coerceAtLeast(1L)
            if (f == t) "${f.format(fmt)} · 1 天" else "${f.format(fmt)} – ${t.format(fmt)} · 共 $days 天"
        }
        startDate != null -> "${startDate!!.format(fmt)} 起 · 再点一天确定结束"
        else -> "点击起止日期"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = { Text("自选时间段") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(7L to "近 7 天", 30L to "近 30 天", 90L to "近 90 天").forEach { (days, label) ->
                        Surface(
                            onClick = { onSelect(today.minusDays(days - 1L), today) },
                            modifier = Modifier.weight(1f).height(36.dp).testTag("custom-preset-$days"),
                            shape = RoundedCornerShape(10.dp),
                            color = colors.surfaceContainerLow,
                            border = BorderStroke(1.dp, tokens.controlBorder)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(label, style = MaterialTheme.typography.labelMedium, color = colors.primary)
                            }
                        }
                    }
                }
                Text(rangeSummary, style = MaterialTheme.typography.bodySmall, color = colors.primary)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    AtlasIconButton(AtlasSymbol.Back, "上个月", { visibleMonth = visibleMonth.minusMonths(1) }, enabled = visibleMonth.year > 1900)
                    Text(monthTitle(visibleMonth), Modifier.weight(1f), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleSmall)
                    AtlasIconButton(AtlasSymbol.Next, "下个月", { visibleMonth = visibleMonth.plusMonths(1) }, enabled = visibleMonth.year < 9999)
                }
                Row(Modifier.fillMaxWidth()) {
                    WEEKDAY_HEADERS.forEach { wd ->
                        Text(
                            wd,
                            Modifier.weight(1f),
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val rangeStart = if (startDate != null && endDate != null) minOf(startDate!!, endDate!!) else startDate
                    val rangeEnd = if (startDate != null && endDate != null) maxOf(startDate!!, endDate!!) else startDate
                    weeks.forEach { row ->
                        Row(Modifier.fillMaxWidth()) {
                            row.forEach { day ->
                                val inMonth = YearMonth.from(day) == visibleMonth
                                val isEdge = day == rangeStart || day == rangeEnd
                                val inRange = rangeStart != null && rangeEnd != null && !day.isBefore(rangeStart) && !day.isAfter(rangeEnd)
                                val isToday = day == today
                                val cellShape = when {
                                    isEdge -> CircleShape
                                    inRange -> RoundedCornerShape(6.dp)
                                    else -> CircleShape
                                }
                                Surface(
                                    onClick = {
                                        when {
                                            startDate == null || endDate != null -> {
                                                startDate = day
                                                endDate = null
                                            }
                                            day.isBefore(startDate) -> {
                                                endDate = startDate
                                                startDate = day
                                            }
                                            else -> {
                                                endDate = day
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f).height(38.dp),
                                    shape = cellShape,
                                    color = when {
                                        isEdge -> colors.primary
                                        inRange -> colors.primaryContainer.copy(alpha = 0.65f)
                                        isToday -> colors.surfaceContainerHigh
                                        else -> Color.Transparent
                                    }
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            day.dayOfMonth.toString(),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = when {
                                                isEdge -> colors.onPrimary
                                                inRange -> colors.onPrimaryContainer
                                                isToday -> colors.primary
                                                inMonth -> colors.onSurface
                                                else -> colors.onSurfaceVariant.copy(alpha = 0.42f)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = startDate != null,
                onClick = {
                    val s = startDate ?: return@Button
                    val e = endDate ?: s
                    onSelect(minOf(s, e), maxOf(s, e))
                }
            ) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
internal fun PinnedBoardCard(
    view: JSONObject,
    vm: AtlasModel,
    revision: Int,
    objects: List<JSONObject>,
    showRangeControls: Boolean = false,
    showStatistics: Boolean = showRangeControls,
    onPinFirst: (() -> Unit)? = null,
    onHide: (() -> Unit)? = null,
    onOpenDetail: (() -> Unit)? = null,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null,
    onRecord: ((JSONObject) -> Unit)? = null
) {
    val viewId = view.s("id")
    val title = view.s("title")
    val components = remember(view) { boardComponents(view) }
    val primaryComponent = components.firstOrNull { it.s("component") == "chart" }
        ?: components.firstOrNull { it.s("component") in setOf("summary", "history") }
        ?: components.firstOrNull()
        ?: JSONObject()
    val today = LocalDate.now()
    val primaryIsMulti = remember(primaryComponent) {
        val ids = primaryComponent.optJSONArray("metricIds")
        (ids != null && ids.length() > 1) ||
            (primaryComponent.s("metricId").isBlank() && (ids?.length() ?: 0) > 0) ||
            primaryComponent.s("centerMetricId").isNotBlank() ||
            primaryComponent.s("projection") == "ACCOUNT_BALANCE" || primaryComponent.s("assetGroupId").isNotBlank()
    }
    val primaryResolved = remember(primaryComponent, primaryIsMulti, today) {
        resolveComponentWindow(primaryComponent, isMultiMetric = primaryIsMulti, today = today)
    }
    val initialInteractivePeriod = remember(primaryResolved) {
        val days = java.time.temporal.ChronoUnit.DAYS.between(primaryResolved.window.from, primaryResolved.window.to)
        when {
            days == 0L -> "日"
            days <= 7L -> "周"
            days <= 35L -> "月"
            else -> "年"
        }
    }
    var period by rememberSaveable(viewId) { mutableStateOf(initialInteractivePeriod) }
    var anchor by rememberSaveable(viewId) { mutableStateOf(primaryResolved.window.to.toString()) }
    var customFrom by rememberSaveable(viewId) { mutableStateOf(primaryResolved.window.from.toString()) }
    var customTo by rememberSaveable(viewId) { mutableStateOf(primaryResolved.window.to.toString()) }
    var userPickedRange by rememberSaveable(viewId) { mutableStateOf(false) }
    var rangeExpanded by rememberSaveable(viewId) { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }
    val uiState by vm.ui.collectAsState()
    val anchorDate = runCatching { LocalDate.parse(anchor) }.getOrDefault(today)
    val interactiveWindow = if (userPickedRange) {
        if (period == CUSTOM_PERIOD) {
            val cf = runCatching { LocalDate.parse(customFrom) }.getOrDefault(anchorDate.minusDays(6))
            val ct = runCatching { LocalDate.parse(customTo) }.getOrDefault(anchorDate)
            if (cf <= ct) AnalysisWindow(cf, ct) else AnalysisWindow(ct, cf)
        } else analysisWindow(period, anchorDate)
    } else null
    val colors = MaterialTheme.colorScheme

    val headerSubtitle = remember(components, primaryResolved, interactiveWindow, userPickedRange) {
        when {
            interactiveWindow != null ->
                if (interactiveWindow.from == interactiveWindow.to) interactiveWindow.from.toString()
                else "${interactiveWindow.from} – ${interactiveWindow.to}"
            components.size > 1 -> "${components.size} 个图表组件"
            primaryResolved.isLiveCurrent && (primaryIsMulti || primaryComponent.s("projection") == "ACCOUNT_BALANCE") ->
                if (primaryResolved.window.to == LocalDate.now()) "推算至 ${primaryResolved.window.to}"
                else "截至 ${primaryResolved.window.to}"
            primaryResolved.window.from == primaryResolved.window.to -> primaryResolved.window.from.toString()
            else -> "${primaryResolved.window.from} – ${primaryResolved.window.to}"
        }
    }

    OutlinedCard(Modifier.fillMaxWidth().testTag("pinned-board-card-$viewId").animateContentSize(tween(240))) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(
                    Modifier.weight(1f).then(
                        if (onOpenDetail != null) Modifier.clickable(role = Role.Button, onClick = onOpenDetail) else Modifier
                    ),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(headerSubtitle, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
                if (onPinFirst != null || onHide != null || onOpenDetail != null || !showRangeControls) {
                    Box {
                        AtlasIconButton(AtlasSymbol.More, "管理${title}", { menuExpanded = true })
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                            containerColor = colors.surface
                        ) {
                            if (onOpenDetail != null) {
                                DropdownMenuItem(
                                    text = { Text("细看与调整日期") },
                                    onClick = { menuExpanded = false; onOpenDetail() }
                                )
                            } else if (!showRangeControls) {
                                DropdownMenuItem(
                                    text = { Text(if (rangeExpanded) "收起日期" else "调整日期") },
                                    onClick = { menuExpanded = false; rangeExpanded = !rangeExpanded }
                                )
                            }
                            if (onPinFirst != null) {
                                DropdownMenuItem(
                                    text = { Text("置顶到分析") },
                                    onClick = { menuExpanded = false; onPinFirst() }
                                )
                            }
                            if (onHide != null) {
                                DropdownMenuItem(
                                    text = { Text("隐藏") },
                                    onClick = { menuExpanded = false; onHide() }
                                )
                            }
                        }
                    }
                }
            }

            if (showRangeControls || rangeExpanded) {
                val displayedControlWindow = interactiveWindow ?: primaryResolved.window
                AtlasPeriodTabs(analysisPeriods, period, onSelect = { period = it; userPickedRange = true })
                TimeRangeControl(
                    period = period,
                    anchor = anchorDate,
                    from = displayedControlWindow.from,
                    to = displayedControlWindow.to,
                    onSelect = {
                        anchor = it.toString()
                        userPickedRange = true
                    },
                    onSelectCustomRange = { rf, rt ->
                        period = CUSTOM_PERIOD
                        customFrom = rf.toString()
                        customTo = rt.toString()
                        anchor = rt.toString()
                        userPickedRange = true
                    }
                )
                if (userPickedRange) {
                    TextButton(onClick = {
                        period = initialInteractivePeriod
                        anchor = primaryResolved.window.to.toString()
                        userPickedRange = false
                    }) {
                        Text(if (primaryResolved.isLiveCurrent && primaryIsMulti) "回到今天推算" else "恢复保存范围")
                    }
                }
            }

            if (components.isEmpty()) {
                Text("暂无可展示的图表组件", color = colors.onSurfaceVariant)
            } else {
                components.forEachIndexed { idx, component ->
                    if (idx > 0) HorizontalDivider(color = colors.outlineVariant)
                    when (component.s("component")) {
                        "summary" -> {
                            val metric = objects.firstOrNull { it.s("id") == component.s("metricId") }
                            if (metric != null) {
                                SummaryComponent(component, metric, uiState, vm, windowOverride = interactiveWindow)
                            }
                        }
                        "form" -> {
                            val metric = objects.firstOrNull { it.s("id") == component.s("metricId") }
                            if (metric != null) {
                                Button(
                                    onClick = { onRecord?.invoke(metric) },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(component.s("title").ifBlank { "记录" + metric.s("title") })
                                }
                            }
                        }
                        "history" -> {
                            val metric = objects.firstOrNull { it.s("id") == component.s("metricId") }
                            if (metric != null) {
                                HistoryComponent(component, metric, uiState, vm) { fact ->
                                    val day = runCatching { LocalDate.parse(fact.s("local_date")) }.getOrNull() ?: today
                                    onOpenRecords?.invoke(AnalysisRecordsRequest(day, day, AnalysisRecordKind.VALUE, metric.s("id"), metric.s("title")))
                                }
                            }
                        }
                        "text" -> {
                            val txt = component.s("text").ifBlank { component.s("title") }
                            if (txt.isNotBlank()) Text(txt, style = MaterialTheme.typography.bodyMedium)
                        }
                        "live_query" -> {
                            LiveQueryInsightComponent(
                                component = component,
                                state = uiState,
                                vm = vm,
                                onOpenRecords = onOpenRecords
                            )
                        }
                        "navigation" -> {
                            val targetId = component.s("objectId")
                            val targetTitle = objects.firstOrNull { it.s("id") == targetId }?.s("title").orEmpty()
                            OutlinedButton(
                                onClick = { if (targetId.isNotBlank()) onOpenDetail?.invoke() },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(component.s("title").ifBlank { if (targetTitle.isNotBlank()) "打开$targetTitle" else "打开" })
                            }
                        }
                        else -> {
                            PinnedBoardChartSection(
                                viewId = viewId,
                                boardTitle = title,
                                component = component,
                                showComponentHeader = components.size > 1,
                                showStatistics = showStatistics,
                                windowOverride = interactiveWindow,
                                vm = vm,
                                uiState = uiState,
                                revision = revision,
                                objects = objects,
                                onJumpToDate = { targetDay ->
                                    period = "月"
                                    anchor = targetDay.toString()
                                    userPickedRange = true
                                },
                                onOpenRecords = onOpenRecords
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PinnedBoardChartSection(
    viewId: String,
    boardTitle: String,
    component: JSONObject,
    showComponentHeader: Boolean,
    showStatistics: Boolean = false,
    windowOverride: AnalysisWindow?,
    vm: AtlasModel,
    uiState: AtlasState,
    revision: Int,
    objects: List<JSONObject>,
    onJumpToDate: (LocalDate) -> Unit,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?
) {
    val componentIndex = component.optInt("_componentIndex", 0)
    val rawMetricIds = remember(component) {
        val idsArr = component.optJSONArray("metricIds")
        if (idsArr != null && idsArr.length() > 0) (0 until idsArr.length()).map { idsArr.getString(it) }
        else listOfNotNull(component.s("metricId").takeIf(String::isNotBlank))
    }
    val centerMetricId = component.s("centerMetricId")
    val isMultiMetric = rawMetricIds.size > 1 ||
        (component.s("metricId").isBlank() && rawMetricIds.isNotEmpty()) ||
        centerMetricId.isNotBlank() ||
        component.s("projection") == "ACCOUNT_BALANCE" || component.s("assetGroupId").isNotBlank()
    val singleMetric = if (!isMultiMetric) rawMetricIds.firstOrNull()?.let { id -> objects.firstOrNull { it.s("id") == id } } else null
    val singleConfig = remember(singleMetric) { singleMetric?.let { JSONObject(it.s("config", "{}")) } }
    val supportedStyles = remember(component, singleConfig) {
        supportedChartStylesForComponent(component, singleConfig)
    }
    val rawSavedStyle = component.s("chart", if (isMultiMetric) "ring" else "line")
    val savedStyle = resolvedChartStyle(rawSavedStyle, supportedStyles)

    var pendingStyle by remember(viewId, componentIndex) { mutableStateOf<String?>(null) }
    LaunchedEffect(savedStyle) { pendingStyle = null }
    LaunchedEffect(uiState.busy, uiState.error) {
        if (!uiState.busy && uiState.error.isNotBlank()) pendingStyle = null
    }
    val activeStyle = pendingStyle?.takeIf { it in supportedStyles } ?: savedStyle

    val today = LocalDate.now()
    val resolvedWindow = remember(component, isMultiMetric, today) {
        resolveComponentWindow(component, isMultiMetric = isMultiMetric, today = today)
    }
    val window = windowOverride ?: resolvedWindow.window
    val monthly = !isMultiMetric && windowOverride != null &&
        java.time.temporal.ChronoUnit.DAYS.between(window.from, window.to) >= 90 && activeStyle != "heatmap"
    val colors = MaterialTheme.colorScheme
    val sectionTitle = component.s("title").ifBlank { singleMetric?.s("title") ?: boardTitle }

    var chartData by remember(viewId, componentIndex, component, window, monthly, uiState.datasetEpoch) { mutableStateOf<JSONObject?>(null) }
    var errorText by remember(viewId, componentIndex, window, monthly) { mutableStateOf("") }
    var loading by remember(viewId, componentIndex, window, monthly) { mutableStateOf(true) }

    LaunchedEffect(viewId, componentIndex, component, window, monthly, uiState.datasetEpoch) {
        if (chartData == null) loading = true
        errorText = ""
        val expectedEpoch = vm.store.currentEpoch()
        try {
            val chartObj = withContext(Dispatchers.IO) {
                if (isMultiMetric) {
                    vm.store.compositionChart(rawMetricIds, centerMetricId, window, places = 2, title = sectionTitle, style = savedStyle,
                        assetGroupRef = component.s("assetGroupId"), accountProjection = component.s("projection") == "ACCOUNT_BALANCE")
                } else {
                    val targetId = rawMetricIds.firstOrNull() ?: centerMetricId
                    if (targetId.isNotBlank()) {
                        val cfg = vm.store.config(targetId)
                        val mData = vm.store.metricAnalysisData(targetId, cfg, window, monthly = monthly)
                        obj(
                            "points" to JSONArray(mData.points),
                            "unit" to mData.unit,
                            "summary" to mData.summary,
                            "value" to mData.value?.toPlainString(),
                            "records" to mData.records,
                            "latest" to mData.lastRecord?.toString(),
                            "countsWithoutValues" to mData.countsWithoutValues
                        )
                    } else null
                }
            }
            if (vm.store.currentEpoch() == expectedEpoch) {
                chartData = chartObj
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            errorText = e.message ?: "读取图表数据失败"
        } finally {
            loading = false
        }
    }

    val sectionSubtitle = remember(chartData, window, isMultiMetric, resolvedWindow) {
        val targetDate = chartData?.s("targetDate").orEmpty()
        when {
            isMultiMetric && chartData?.optBoolean("accountComposition") == true && targetDate.isNotBlank() ->
                if (targetDate == LocalDate.now().toString()) "推算至 $targetDate" else "截至 $targetDate"
            isMultiMetric && targetDate.isNotBlank() -> targetDate
            window.from == window.to -> window.from.toString()
            else -> "${window.from} – ${window.to}"
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showComponentHeader) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(sectionTitle, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(sectionSubtitle, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
        }

        if (supportedStyles.size > 1) {
            ChartStyleTabs(activeStyle, supported = supportedStyles) { next ->
                if (next != activeStyle) {
                    pendingStyle = next
                    vm.action("atlas.setChartType", obj("objectId" to viewId, "chart" to next, "componentIndex" to componentIndex), "更改图表类型")
                }
            }
        }

        if (normalizeChartStyle(rawSavedStyle) !in supportedStyles && pendingStyle == null) {
            Text(
                "当前内容不支持${chartStyleLabel(rawSavedStyle)}，已显示${chartStyleLabel(activeStyle)}",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
        }

        when {
            loading && chartData == null -> AtlasOrbitalProgressBar()
            errorText.isNotBlank() -> Text(errorText, color = colors.error)
            chartData == null -> Text("暂无可展示的图表数据", color = colors.onSurfaceVariant)
            else -> chartData?.let { chart ->
                val unit = chart.s("unit")
                val latest = runCatching { LocalDate.parse(chart.s("latest")) }.getOrNull()
                    ?.takeUnless { it in window.from..window.to }
                if (isMultiMetric) {
                    if (chart.optBoolean("accountComposition")) {
                        val sliceObjects = chart.optJSONArray("slices")?.objects().orEmpty()
                        if (sliceObjects.isNotEmpty()) {
                            AccountCompositionContent(chart, activeStyle, digits = 2)
                        } else {
                            Text("所选范围暂无有效构成数值", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        }
                    } else {
                        val slices = chart.optJSONArray("slices")?.objects().orEmpty().mapNotNull { entry ->
                            entry.s("value").toBigDecimalOrNull()?.let { ChartSlice(entry.s("name"), it) }
                        }
                        val totalValue = chart.s("value").toBigDecimalOrNull()
                        val totalSummary = chart.s("summary").ifBlank { "总额" }
                        if (slices.isNotEmpty() && totalValue != null && totalValue > BigDecimal.ZERO) {
                            CompositionChart(
                                entries = slices,
                                style = activeStyle,
                                formatValue = { analysisMeasurement(it, unit, 2) },
                                summary = totalSummary,
                                totalOverride = totalValue
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("所选范围暂无有效构成数值", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                                if (latest != null) {
                                    TextButton(onClick = { onJumpToDate(latest) }) {
                                        Text("查看最近记录 ($latest)")
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val points = chart.optJSONArray("points")?.objects().orEmpty()
                    val countsWithoutValues = chart.optBoolean("countsWithoutValues")
                    val places = displayPlaces(singleConfig).takeUnless { countsWithoutValues }
                    val targetId = rawMetricIds.firstOrNull().orEmpty()
                    val metricTitle = singleMetric?.s("title") ?: sectionTitle
                    val recordKind = if (countsWithoutValues) AnalysisRecordKind.COUNT else AnalysisRecordKind.VALUE
                    if (activeStyle == "ring") {
                        val pointSlices = points.mapNotNull { pt ->
                            val v = pt.s("value").toBigDecimalOrNull()
                            if (v != null && v.signum() > 0) ChartSlice(pt.s("date"), v) else null
                        }
                        if (pointSlices.isNotEmpty()) {
                            CompositionPie(
                                pointSlices,
                                { analysisMeasurement(it, unit, places) },
                                summary = chart.s("summary").ifBlank { "合计" }
                            )
                        } else {
                            Text("所选时间段暂无大于 0 的数值可计算占比", color = colors.onSurfaceVariant)
                        }
                    } else if (points.any { it.s("value").isNotBlank() }) {
                        Trend(
                            points, unit, activeStyle,
                            breakAtMissing = singleConfig?.s("kind") != "SNAPSHOT",
                            from = window.from, to = window.to, monthly = monthly,
                            decimals = places, showStatistics = showStatistics,
                            onOpenRecords = onOpenRecords?.takeIf { targetId.isNotBlank() }?.let { open ->
                                { day ->
                                    val bucket = window.bucket(day, monthly)
                                    open(AnalysisRecordsRequest(bucket.from, bucket.to, recordKind, targetId, metricTitle))
                                }
                            }
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("所选时间段暂无数值", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                            if (latest != null) {
                                TextButton(onClick = { onJumpToDate(latest) }) {
                                    Text("查看最近记录 ($latest)")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
