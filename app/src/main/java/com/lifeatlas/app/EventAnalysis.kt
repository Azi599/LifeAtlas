package com.lifeatlas.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val chartDayLabel = DateTimeFormatter.ofPattern("M月d日")
private val chartClockLabel = DateTimeFormatter.ofPattern("M月d日 HH:mm")
private val eventDateLabel = DateTimeFormatter.ofPattern("yyyy年M月d日")

@Composable
internal fun EventAnalysis(
    vm: AtlasModel, eventId: String, revision: Int, onEdit: (JSONObject) -> Unit, onAdd: (String) -> Unit,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null
) {
    var bundle by remember(eventId) { mutableStateOf<EventBundle?>(null) }
    var loading by remember(eventId) { mutableStateOf(true) }
    var failed by remember(eventId) { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(eventId, revision, reload) {
        try {
            bundle = withContext(Dispatchers.IO) { vm.store.eventBundle(eventId) }
            failed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    if (bundle == null) {
        when {
            loading -> AtlasOrbitalProgressBar()
            failed -> AtlasEmptyState("暂时读不到事件", "可以重新加载这条事件。", AtlasSymbol.Analysis) {
                TextButton(onClick = { reload++ }) { Text("重新加载") }
            }
            else -> AtlasEmptyState("找不到这条事件", "返回时间轴查看其他记录。", AtlasSymbol.Analysis)
        }
        return
    }
    val current = bundle!!
    val event = current.event
    val records = current.records
    val fallback = records.map(::recordTitle).filter(String::isNotBlank)
        .distinct().take(2).joinToString(" · ").ifBlank { "记录详情" }
    val title = eventTitle(event.s("source"), event.s("raw_input"), fallback, records.size > 1)
    val date = parseEventDay(event.s("local_date")) ?: records.firstNotNullOfOrNull { parseEventDay(it.s("local_date")) }
    val colors = MaterialTheme.colorScheme
    val metricRecords = remember(records) { records.groupBy { it.s("metric_id") }.filterKeys(String::isNotBlank) }
    var pickedMetric by rememberSaveable(eventId) { mutableStateOf("") }
    var choosingMetric by rememberSaveable(eventId) { mutableStateOf(false) }
    val metricId = pickedMetric.takeIf { it in metricRecords } ?: metricRecords.keys.firstOrNull()
    val seriesAnchor = metricId?.let { key ->
        metricRecords[key]?.firstNotNullOfOrNull { parseEventDay(it.s("local_date")) }
    } ?: date
    val metric = metricId?.let { metricRecords[it]?.firstOrNull() }

    Column(verticalArrangement = Arrangement.spacedBy(22.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            date?.let { Text(it.format(eventDateLabel), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge) }
            Text(title, style = MaterialTheme.typography.headlineMedium)
        }
        EventMoments(records, event)
        if (metric != null && seriesAnchor != null) {
            val metricTitle = metric.s("metric_title", "指标")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AtlasSectionTitle("指标趋势")
                val options = metricRecords.map { (id, facts) -> id to facts.first().s("metric_title", "指标") }
                if (options.size > 1) {
                    AtlasControl(metricTitle, AtlasSymbol.Analysis, onClick = { choosingMetric = true })
                    if (choosingMetric) ChoiceDialog("选择指标", options, metricId, onDismiss = { choosingMetric = false }) {
                        pickedMetric = it
                        choosingMetric = false
                    }
                }
                EventMetricTrend(vm, metric, seriesAnchor, revision, onOpenRecords)
            }
        } else if (event.s("source") == "text") {
            EventMetricTrend(vm, null, date ?: LocalDate.now(), revision, onOpenRecords)
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AtlasSectionTitle("关联记录", Modifier.weight(1f))
                AtlasIconButton(AtlasSymbol.Plus, "添加关联记录", { onAdd(eventId) })
            }
            if (records.isEmpty()) Text("这条事件还没有关联记录。", color = colors.onSurfaceVariant)
            else OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 12.dp)) {
                    records.forEachIndexed { index, row ->
                        if (index > 0) HorizontalDivider(color = colors.outlineVariant)
                        EventChildRow(row) { onEdit(row) }
                    }
                }
            }
        }
    }
}

private data class EventMoment(val id: String, val title: String, val start: Instant, val end: Instant)

@Composable
private fun EventMoments(records: List<JSONObject>, event: JSONObject) {
    val colors = MaterialTheme.colorScheme
    val moments = remember(records, event) {
        val recorded = records.mapNotNull { row ->
            val start = eventInstant(row.s("start_at")) ?: eventInstant(row.s("occurred_at")) ?: return@mapNotNull null
            val end = eventInstant(row.s("end_at"))?.coerceAtLeast(start) ?: start
            EventMoment(row.s("id"), recordTitle(row), start, end)
        }.sortedBy { it.start }
        recorded.ifEmpty {
            val instant = eventInstant(event.s("occurred_at"))
            if (instant == null) emptyList() else listOf(EventMoment(event.s("id"), "发生时刻", instant, instant))
        }
    }
    if (moments.isEmpty()) return
    val zone = runCatching { ZoneId.of(event.s("zone")) }.getOrDefault(ZoneId.systemDefault())
    val whenStarted = moments.minOf { it.start }
    val whenEnded = moments.maxOf { it.end }
    val from = whenStarted.atZone(zone).toLocalDate()
    val through = whenEnded.atZone(zone).toLocalDate()
    val domainStart = from.atStartOfDay(zone).toInstant().toEpochMilli()
    val domainEnd = through.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val duration = MathEngine.union(moments.filter { it.end > it.start }.map { it.start.toEpochMilli() to it.end.toEpochMilli() })
    val shown = moments.take(8)
    var selectedId by rememberSaveable(event.s("id")) { mutableStateOf("") }
    val selected = shown.firstOrNull { it.id == selectedId } ?: shown.first()
    val focus = shown.map { moment ->
        animateFloatAsState(if (moment.id == selected.id) 1f else 0f, AtlasSprings.SnappyFloat, label = "event-lane-focus")
    }
    val motionEnabled = rememberMotionEnabled()
    val haptics = rememberAtlasHaptics()
    val tokens = LocalAtlasTokens.current
    val progress = remember(shown) { Animatable(if (motionEnabled) 0f else 1f) }
    LaunchedEffect(shown, motionEnabled) {
        if (!motionEnabled) progress.snapTo(1f)
        else progress.animateTo(1f, tween(620, easing = FastOutSlowInEasing))
    }
    val statistics = if (duration > 0) {
        val span = Duration.ofMillis(duration)
        eventDuration(span)
    } else "${moments.size} 个时刻"

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AtlasSectionTitle("发生时段")
            AnimatedAnalysisValue(statistics)
            Text(
                if (duration > 0) "已记录时长，重叠只算一次" else
                    "${from.format(chartDayLabel)}${if (from != through) " – ${through.format(chartDayLabel)}" else ""}",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant
            )
            val count = shown.size
            val selectedIndex = shown.indexOfFirst { it.id == selected.id }.coerceAtLeast(0)
            Canvas(
                Modifier.fillMaxWidth().height((34 + 19 * count).dp).testTag("event-time-chart")
                    .semantics {
                        contentDescription = "发生时段图，共 ${moments.size} 个有时刻的记录。当前 ${selected.title}"
                        customActions = buildList {
                            if (selectedIndex > 0) add(CustomAccessibilityAction("上一时段") {
                                selectedId = shown[selectedIndex - 1].id
                                true
                            })
                            if (selectedIndex < shown.lastIndex) add(CustomAccessibilityAction("下一时段") {
                                selectedId = shown[selectedIndex + 1].id
                                true
                            })
                        }
                    }
                    .pointerInput(shown) {
                        detectTapGestures { location ->
                            val index = ((location.y - 14.dp.toPx()) / 19.dp.toPx()).toInt().coerceIn(0, shown.lastIndex)
                            haptics()
                            selectedId = shown[index].id
                        }
                    }
            ) {
                val inset = 6.dp.toPx()
                val usable = size.width - inset * 2
                fun x(instant: Instant) = inset + ((instant.toEpochMilli() - domainStart).toDouble() /
                    (domainEnd - domainStart) * usable).toFloat()
                for (division in 0..4) {
                    val gridX = inset + usable * division / 4f
                    drawLine(colors.outlineVariant, Offset(gridX, 5.dp.toPx()), Offset(gridX, size.height - 8.dp.toPx()), 1.dp.toPx())
                }
                shown.forEachIndexed { index, moment ->
                    val y = (19 + index * 19).dp.toPx()
                    val start = x(moment.start)
                    val end = x(moment.end)
                    val emphasis = focus[index].value
                    val baseColor = tokens.chartPalette.getOrElse(index % tokens.chartPalette.size) { colors.primary }
                    val tone = baseColor.copy(alpha = .48f + .52f * emphasis)
                    val wave = ((progress.value - index * .035f) / .75f).coerceIn(0f, 1f)
                    drawLine(colors.surfaceContainerHigh, Offset(inset, y), Offset(size.width - inset, y), 3.dp.toPx(), StrokeCap.Round)
                    if (end - start > 1.dp.toPx()) {
                        drawLine(tone, Offset(start, y), Offset(start + (end - start) * wave, y),
                            (6 + 3.5f * emphasis).dp.toPx(), StrokeCap.Round)
                    } else drawCircle(tone, (4.2f + emphasis * 2.2f).dp.toPx() * wave, Offset(start, y))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val labels = if (from == through) listOf("00:00", "中午", "24:00")
                else listOf(from.format(chartDayLabel), through.format(chartDayLabel))
                labels.forEach { Text(it, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall) }
            }
            val detail = if (selected.start == selected.end) selected.start.atZone(zone).format(chartClockLabel)
                else selected.start.atZone(zone).format(chartClockLabel) + " – " + selected.end.atZone(zone).format(chartClockLabel)
            EventChartSelection(selected.title, detail)
            if (moments.size > shown.size) Text("图中显示前 ${shown.size} 条有时刻的记录。",
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun EventMetricTrend(
    vm: AtlasModel, metric: JSONObject?, anchor: LocalDate, revision: Int,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?
) {
    val colors = MaterialTheme.colorScheme
    val metricId = metric?.s("metric_id").orEmpty()
    val config = remember(metric) { JSONObject(metric?.s("metric_config", "{}") ?: "{}") }
    var span by rememberSaveable { mutableStateOf("7 天") }
    val from = anchor.minusDays(if (span == "7 天") 6 else 29)
    var data by remember(metricId, from, anchor) { mutableStateOf<MetricAnalysisData?>(null) }
    var failed by remember(metricId, from, anchor) { mutableStateOf(false) }
    LaunchedEffect(metricId, from, anchor, revision) {
        try {
            data = withContext(Dispatchers.IO) {
                val window = AnalysisWindow(from, anchor)
                if (metricId.isNotBlank()) vm.store.metricAnalysisData(metricId, config, window, monthly = false)
                else {
                    val records = vm.store.recordActivity(window)
                    MetricAnalysisData(records.notes.toBigDecimal(), "条", "文字记录频次", records.notes,
                        records.series(monthly = false, notesOnly = true))
                }
            }
            failed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(metric?.s("metric_title") ?: "文字记录频次", style = MaterialTheme.typography.titleMedium)
            Text("${from.format(chartDayLabel)} – ${anchor.format(chartDayLabel)}",
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            AtlasPeriodTabs(listOf("7 天", "30 天"), span, { span = it })
            when {
                failed -> Text("暂时读不到这个指标的趋势。", color = colors.onSurfaceVariant)
                data == null -> AtlasOrbitalProgressBar()
                else -> data?.let { current ->
                    if (current.points.none { it.s("value").isNotBlank() }) Text("这段时间还没有可绘制的数据。", color = colors.onSurfaceVariant)
                    else {
                        val kind = when {
                            metric == null -> AnalysisRecordKind.NOTES
                            current.countsWithoutValues -> AnalysisRecordKind.COUNT
                            else -> AnalysisRecordKind.VALUE
                        }
                        Trend(current.points, current.unit,
                            if (config.s("kind") == "SNAPSHOT" && !current.countsWithoutValues) "line" else "bar",
                            from = from, to = anchor, initialDate = anchor,
                            decimals = displayPlaces(config).takeUnless { current.countsWithoutValues },
                            onOpenRecords = onOpenRecords?.let { open -> { day ->
                                open(AnalysisRecordsRequest(day, day, kind, metricId, metric?.s("metric_title") ?: "文字记录"))
                            } })
                    }
                }
            }
        }
    }
}

@Composable
private fun EventChartSelection(value: String, detail: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(colors.surfaceContainerLow, MaterialTheme.shapes.medium)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top
    ) {
        Box(Modifier.padding(top = 7.dp).size(7.dp).background(colors.primary, CircleShape))
        AnimatedContent(targetState = value to detail, modifier = Modifier.weight(1f),
            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(100)) }, label = "event-readout") { (title, time) ->
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(time, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun eventInstant(value: String): Instant? = runCatching { Instant.parse(value) }.getOrNull()
private fun parseEventDay(value: String): LocalDate? = runCatching { LocalDate.parse(value) }.getOrNull()

private fun eventDuration(value: Duration): String {
    val hours = value.toHours()
    val minutes = value.toMinutes() % 60
    return when {
        hours == 0L && minutes == 0L -> "${value.seconds.coerceAtLeast(1)} 秒"
        hours == 0L -> "$minutes 分钟"
        minutes == 0L -> "$hours 小时"
        else -> "$hours 小时 $minutes 分钟"
    }
}
