package com.lifeatlas.app

import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.sqrt

internal data class StarMapPoint(
    val day: LocalDate,
    val leftValue: BigDecimal?,
    val rightValue: BigDecimal?,
    val rightDay: LocalDate = day
)

internal data class StarMapCorrelationResult(
    val points: List<StarMapPoint>,
    val pairedDays: Int,
    val pearsonR: Double?,
    val summary: String,
    val lagDays: Int = 0
)

/**
 * 纯函数：按日期（支持同日或右轴滞后 N 天）对齐两条指标序列并精确计算皮尔逊相关系数 r（供 UI 与 JVM 单测共用）。
 */
internal fun computeStarMapCorrelation(
    leftByDay: Map<LocalDate, BigDecimal>,
    rightByDay: Map<LocalDate, BigDecimal>,
    rightLagDays: Int = 0
): StarMapCorrelationResult {
    val lag = rightLagDays.coerceIn(0, 7)
    val allDays = if (lag == 0) {
        (leftByDay.keys + rightByDay.keys).sorted()
    } else {
        (leftByDay.keys + rightByDay.keys.map { it.minusDays(lag.toLong()) }).distinct().sorted()
    }
    val points = allDays.map { d ->
        val rDay = if (lag == 0) d else d.plusDays(lag.toLong())
        StarMapPoint(d, leftByDay[d], rightByDay[rDay], rightDay = rDay)
    }
    val paired = points.mapNotNull { p ->
        val l = p.leftValue?.toDouble()?.takeIf(Double::isFinite) ?: return@mapNotNull null
        val r = p.rightValue?.toDouble()?.takeIf(Double::isFinite) ?: return@mapNotNull null
        l to r
    }
    val lagPrefix = if (lag == 1) "前日→次日 · " else if (lag > 1) "滞后 ${lag} 天 · " else ""
    if (paired.size < 3) {
        return StarMapCorrelationResult(
            points = points,
            pairedDays = paired.size,
            pearsonR = null,
            summary = if (paired.isEmpty()) "${lagPrefix}所选时段暂无可配对日期" else "${lagPrefix}有效配对仅 ${paired.size} 天（至少 3 天可计算相关系数）",
            lagDays = lag
        )
    }
    val meanX = paired.map { it.first }.average()
    val meanY = paired.map { it.second }.average()
    var cov = 0.0
    var varX = 0.0
    var varY = 0.0
    for ((x, y) in paired) {
        val dx = x - meanX
        val dy = y - meanY
        cov += dx * dy
        varX += dx * dx
        varY += dy * dy
    }
    val denom = sqrt(varX * varY)
    val r = if (denom > 1e-12 && denom.isFinite()) (cov / denom).coerceIn(-1.0, 1.0) else null
    val desc = when {
        r == null -> "其中一项在配对日期内数值无波动"
        r >= 0.65 -> "呈较强正相关（同升同降趋势明显）"
        r >= 0.30 -> "呈温和正相关"
        r <= -0.65 -> "呈较强负相关（此消彼长趋势明显）"
        r <= -0.30 -> "呈温和负相关"
        else -> "相关性较弱（两者变化相对独立）"
    }
    return StarMapCorrelationResult(points, paired.size, r, "$lagPrefix$desc", lag)
}

private data class DayPanoramaRecord(
    val id: String,
    val title: String,
    val valueText: String,
    val subtitle: String,
    val isNote: Boolean,
    val rawRow: JSONObject,
    val mediaPaths: List<String>
)

private fun loadDayPanorama(store: AtlasStore, day: LocalDate): List<DayPanoramaRecord> {
    val dayStr = day.toString()
    val rows = mutableListOf<DayPanoramaRecord>()
    val facts = store.query(
        """
        SELECT f.*, o.title AS metric_title, o.config AS metric_config, e.raw_input
        FROM atlas_facts f
        JOIN atlas_objects o ON o.id = f.metric_id
        LEFT JOIN atlas_events e ON e.id = f.event_id
        WHERE f.deleted = 0 AND f.local_date = ?
        ORDER BY COALESCE(f.occurred_at, f.created_at) DESC
        LIMIT 80
        """.trimIndent(),
        arrayOf(dayStr)
    )
    val mediaByEvent = store.query(
        """
        SELECT event_id, file_path FROM atlas_event_media
        WHERE deleted = 0 AND event_id IN (
            SELECT id FROM atlas_events WHERE local_date = ? AND deleted = 0
            UNION
            SELECT event_id FROM atlas_facts WHERE local_date = ? AND deleted = 0
        ) ORDER BY slot_index ASC
        """.trimIndent(),
        arrayOf(dayStr, dayStr)
    ).groupBy({ it.s("event_id") }, { it.s("file_path") })

    val seenEventIds = mutableSetOf<String>()
    for (fact in facts) {
        val eid = fact.s("event_id")
        if (eid.isNotBlank()) seenEventIds.add(eid)
        val valText = recordDisplayValue(fact)
        val time = timelineTime(fact, includeDate = false)
        val raw = fact.s("raw_input").takeIf { it.isNotBlank() && it != fact.s("metric_title") }.orEmpty()
        rows.add(
            DayPanoramaRecord(
                id = "fact-${fact.s("id")}",
                title = recordTitle(fact),
                valueText = valText,
                subtitle = listOf(time, raw).filter(String::isNotBlank).joinToString(" · "),
                isNote = false,
                rawRow = fact,
                mediaPaths = mediaByEvent[eid].orEmpty()
            )
        )
    }

    val notes = store.query(
        """
        SELECT e.*, 1 AS is_note FROM atlas_events e
        WHERE e.deleted = 0 AND e.local_date = ?
          AND NOT EXISTS (SELECT 1 FROM atlas_facts f WHERE f.event_id = e.id AND f.deleted = 0)
        ORDER BY COALESCE(e.occurred_at, e.created_at) DESC
        LIMIT 40
        """.trimIndent(),
        arrayOf(dayStr)
    )
    for (note in notes) {
        val eid = note.s("id")
        if (eid in seenEventIds) continue
        rows.add(
            DayPanoramaRecord(
                id = "note-$eid",
                title = eventTitle("text", note.s("raw_input"), "文字记录"),
                valueText = "文字",
                subtitle = timelineTime(note, includeDate = false),
                isNote = true,
                rawRow = note,
                mediaPaths = mediaByEvent[eid].orEmpty()
            )
        )
    }
    return rows
}

@Composable
internal fun StarMapCorrelationPanel(
    vm: AtlasModel,
    state: AtlasState,
    window: AnalysisWindow,
    period: String = "月",
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null,
    onFact: ((JSONObject) -> Unit)? = null,
    onPreviewImage: ((String) -> Unit)? = null,
    onContextChange: ((AnalyticsViewContext) -> Unit)? = null
) {
    val metrics = remember(state.objects) {
        state.objects.filter { it.s("type") == "METRIC" && it.optInt("archived") == 0 }
    }
    if (metrics.size < 2) {
        AtlasEmptyState(
            "至少需要两个指标即可绘制星图关联",
            "记录两项不同领域的数据（如睡眠与消费、运动与心情），即可叠加查看跨领域因果曲线。",
            AtlasSymbol.Star
        )
        return
    }
    var leftId by rememberSaveable(state.restoreGeneration) { mutableStateOf(metrics.first().s("id")) }
    var rightId by rememberSaveable(state.restoreGeneration) { mutableStateOf(metrics.getOrElse(1) { metrics.first() }.s("id")) }
    var userPicked by rememberSaveable(state.restoreGeneration) { mutableStateOf(false) }
    if (metrics.none { it.s("id") == leftId }) leftId = metrics.first().s("id")
    if (metrics.none { it.s("id") == rightId } || rightId == leftId) {
        rightId = metrics.firstOrNull { it.s("id") != leftId }?.s("id") ?: leftId
    }
    LaunchedEffect(metrics, window, state.datasetEpoch, userPicked) {
        if (userPicked || metrics.size < 2) return@LaunchedEffect
        val bestPair = withContext(Dispatchers.IO) {
            runCatching {
                val metricIds = metrics.take(16).map { it.s("id") }
                val daysByMetric = metricIds.associateWith { mid ->
                    vm.store.dailySeries(mid, window.from.toString(), window.to.toString())
                        .mapNotNull { it.s("date").takeIf(String::isNotBlank) }.toSet()
                }
                val titleById = metrics.associate { it.s("id") to it.s("title").trim() }
                var best: Triple<Int, Int, Pair<String, String>>? = null
                for (i in metricIds.indices) {
                    for (j in i + 1 until metricIds.size) {
                        val a = metricIds[i]
                        val b = metricIds[j]
                        if (titleById[a] == titleById[b]) continue
                        val da = daysByMetric[a].orEmpty()
                        val db = daysByMetric[b].orEmpty()
                        val shared = da.count { it in db }
                        val total = da.size + db.size
                        val candidate = Triple(shared, total, a to b)
                        if (best == null || candidate.first > best.first ||
                            (candidate.first == best.first && candidate.second > best.second)
                        ) {
                            best = candidate
                        }
                    }
                }
                best?.third
            }.getOrNull()
        }
        if (bestPair != null && !userPicked) {
            leftId = bestPair.first
            rightId = bestPair.second
        }
    }
    var pickingSide by remember { mutableStateOf<String?>(null) }
    var panoramaDay by remember { mutableStateOf<LocalDate?>(null) }
    var lagDays by rememberSaveable(state.restoreGeneration) { mutableIntStateOf(0) }

    val leftMetric = metrics.first { it.s("id") == leftId }
    val rightMetric = metrics.first { it.s("id") == rightId }
    val leftCfg = remember(leftMetric) { runCatching { JSONObject(leftMetric.s("config", "{}")) }.getOrDefault(JSONObject()) }
    val rightCfg = remember(rightMetric) { runCatching { JSONObject(rightMetric.s("config", "{}")) }.getOrDefault(JSONObject()) }
    val leftUnit = leftCfg.s("unit").let { if (it == "CNY") "元" else it }
    val rightUnit = rightCfg.s("unit").let { if (it == "CNY") "元" else it }

    val correlation by produceState<StarMapCorrelationResult?>(null, vm.store, leftId, rightId, window, lagDays, state.datasetEpoch, state.revision) {
        value = withContext(Dispatchers.IO) {
            try {
                val leftMap = vm.store.dailySeries(leftId, window.from.toString(), window.to.toString())
                    .mapNotNull { r ->
                        val d = runCatching { LocalDate.parse(r.s("date")) }.getOrNull() ?: return@mapNotNull null
                        val v = r.s("value").toBigDecimalOrNull() ?: return@mapNotNull null
                        d to v
                    }.toMap()
                val rightEnd = window.to.plusDays(lagDays.toLong())
                val rightMap = vm.store.dailySeries(rightId, window.from.toString(), rightEnd.toString())
                    .mapNotNull { r ->
                        val d = runCatching { LocalDate.parse(r.s("date")) }.getOrNull() ?: return@mapNotNull null
                        val v = r.s("value").toBigDecimalOrNull() ?: return@mapNotNull null
                        d to v
                    }.toMap()
                computeStarMapCorrelation(leftMap, rightMap, rightLagDays = lagDays)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                StarMapCorrelationResult(emptyList(), 0, null, "暂时无法计算星图关联", lagDays)
            }
        }
    }

    LaunchedEffect(leftMetric.s("title"), rightMetric.s("title"), window, period, lagDays, correlation?.pearsonR, onContextChange) {
        onContextChange?.invoke(
            AnalyticsViewContext(
                viewKey = "starmap",
                title = "星图关联",
                period = period,
                from = window.from,
                to = window.to,
                leftMetricTitle = leftMetric.s("title"),
                rightMetricTitle = rightMetric.s("title"),
                pearsonR = correlation?.pearsonR,
                lagDays = lagDays
            )
        )
    }

    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val haptics = rememberAtlasHaptics()
    val leftColor = colors.primary
    val rightColor = tokens.chartPalette.getOrElse(1) { colors.tertiary }
    val metricChoices = remember(metrics) { metrics.map { it.s("id") to it.s("title") } }

    OutlinedCard(
        Modifier
            .fillMaxWidth()
            .testTag("starmap-correlation-card")
            .atlasEntrance(key = "starmap-$leftId-$rightId"),
        border = BorderStroke(1.dp, tokens.controlBorder)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .constructivistFacetDecoration(intensity = 0.78f)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AtlasDualPillAccent(height = 16.dp)
                Column(Modifier.weight(1f)) {
                    Text("生活星图 · 双轴关联", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${window.from} – ${window.to}",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MetricAxisSelector(
                    label = if (lagDays > 0) "前日左轴" else "左轴指标",
                    title = leftMetric.s("title"),
                    accent = leftColor,
                    modifier = Modifier.weight(1f),
                    onClick = { pickingSide = "left" }
                )
                Surface(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .testTag("starmap-swap-axes")
                        .clickable(role = Role.Button) {
                            haptics()
                            userPicked = true
                            val tmp = leftId
                            leftId = rightId
                            rightId = tmp
                        },
                    shape = CircleShape,
                    color = colors.surfaceContainerLow,
                    border = BorderStroke(1.dp, tokens.controlBorder)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        AtlasGlyph(AtlasSymbol.Swap, colors.primary, size = 16.dp, contentDescription = "互换左右轴指标")
                    }
                }
                MetricAxisSelector(
                    label = if (lagDays > 0) "次日右轴" else "右轴指标",
                    title = rightMetric.s("title"),
                    accent = rightColor,
                    modifier = Modifier.weight(1f),
                    onClick = { pickingSide = "right" }
                )
            }

            Box(Modifier.testTag("starmap-lag-toggle")) {
                AtlasPeriodTabs(
                    options = listOf("同日对比", "前日 → 次日"),
                    selected = if (lagDays == 0) "同日对比" else "前日 → 次日",
                    onSelect = { lagDays = if (it == "同日对比") 0 else 1 }
                )
            }

            val res = correlation
            when {
                res == null -> AtlasOrbitalProgressBar()
                res.points.isEmpty() -> Text("当前时段两项指标均无数据，试着切换更长的日期范围。", color = colors.onSurfaceVariant)
                else -> {
                    // 相关系数构成主义结果摘要带
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .background(colors.surfaceContainerLow)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("相关系数 r", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                            Text(
                                res.pearsonR?.let { BigDecimal.valueOf(it).setScale(2, RoundingMode.HALF_UP).toPlainString() } ?: "—",
                                style = MaterialTheme.typography.headlineSmall,
                                color = colors.primary
                            )
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(res.summary, style = MaterialTheme.typography.bodySmall, color = colors.onSurface)
                            Text("共同有数据 ${res.pairedDays} 天 · 总跨度 ${res.points.size} 天", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                        }
                    }

                    DualAxisStarMapChart(
                        points = res.points,
                        leftTitle = leftMetric.s("title"),
                        leftUnit = leftUnit,
                        leftColor = leftColor,
                        rightTitle = rightMetric.s("title"),
                        rightUnit = rightUnit,
                        rightColor = rightColor,
                        onOpenDayPanorama = { panoramaDay = it },
                        onOpenDayRecords = onOpenRecords?.let { open ->
                            { day ->
                                open(AnalysisRecordsRequest(day, day, AnalysisRecordKind.ACTIVITY, label = "$day 全天记录"))
                            }
                        }
                    )
                }
            }
        }
    }

    if (pickingSide != null) {
        val currentId = if (pickingSide == "left") leftId else rightId
        ChoiceDialog(
            title = if (pickingSide == "left") "选择左轴指标" else "选择右轴指标",
            choices = metricChoices,
            selected = currentId,
            onDismiss = { pickingSide = null }
        ) { picked ->
            userPicked = true
            if (pickingSide == "left") {
                if (picked == rightId) rightId = leftId
                leftId = picked
            } else {
                if (picked == leftId) leftId = rightId
                rightId = picked
            }
            pickingSide = null
        }
    }

    panoramaDay?.let { targetDay ->
        DayPanoramaDialog(
            store = vm.store,
            day = targetDay,
            revision = state.revision,
            onDismiss = { panoramaDay = null },
            onFact = { row ->
                panoramaDay = null
                onFact?.invoke(row)
            },
            onPreviewImage = { path -> onPreviewImage?.invoke(path) }
        )
    }
}

@Composable
private fun MetricAxisSelector(
    label: String,
    title: String,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    Surface(
        modifier = modifier
            .heightIn(min = 52.dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable(role = Role.Button, onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, tokens.controlBorder)
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(Modifier.size(8.dp).background(accent, CircleShape))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            AtlasGlyph(AtlasSymbol.Down, colors.onSurfaceVariant, size = 14.dp)
        }
    }
}

private val starMapDateFmt = DateTimeFormatter.ofPattern("M/d")

internal fun compactStarMapTick(raw: String): String =
    raw.toDoubleOrNull()?.let(::compactStarMapTick) ?: raw

internal fun compactStarMapTick(value: Double): String {
    if (!value.isFinite()) return "0"
    val absVal = abs(value)
    val sign = if (value < 0) "-" else ""
    return when {
        absVal >= 100_000_000.0 -> {
            val scaled = BigDecimal.valueOf(absVal / 100_000_000.0).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
            "${sign}${scaled}亿"
        }
        absVal >= 10_000.0 -> {
            val scaled = BigDecimal.valueOf(absVal / 10_000.0).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
            "${sign}${scaled}万"
        }
        absVal >= 1_000.0 -> {
            BigDecimal.valueOf(value).setScale(0, RoundingMode.HALF_UP).toPlainString()
        }
        else -> {
            val bd = BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros()
            bd.toPlainString()
        }
    }
}

@Composable
private fun DualAxisStarMapChart(
    points: List<StarMapPoint>,
    leftTitle: String,
    leftUnit: String,
    leftColor: Color,
    rightTitle: String,
    rightUnit: String,
    rightColor: Color,
    onOpenDayPanorama: (LocalDate) -> Unit,
    onOpenDayRecords: ((LocalDate) -> Unit)?
) {
    if (points.isEmpty()) return
    var selectedIdx by rememberSaveable(points.first().day.toString(), points.last().day.toString(), points.size) {
        mutableIntStateOf(points.lastIndex)
    }
    val safeIdx = selectedIdx.coerceIn(0, points.lastIndex)
    val focus = points[safeIdx]
    val leftVals = remember(points) { points.mapNotNull { it.leftValue?.toDouble()?.takeIf(Double::isFinite) } }
    val rightVals = remember(points) { points.mapNotNull { it.rightValue?.toDouble()?.takeIf(Double::isFinite) } }
    val leftScale = remember(leftVals) { if (leftVals.isEmpty()) null else chartScale(leftVals) }
    val rightScale = remember(rightVals) { if (rightVals.isEmpty()) null else chartScale(rightVals) }
    val motionEnabled = rememberMotionEnabled()
    val haptics = rememberAtlasHaptics()
    val entrance = remember { ChartEntrance() }
    val reveal = remember(points) { Animatable(if (motionEnabled) 0f else 1f) }
    LaunchedEffect(reveal, entrance.visible, motionEnabled) {
        if (!motionEnabled) reveal.snapTo(1f)
        else if (entrance.visible) reveal.animateTo(1f, tween(600, easing = FastOutSlowInEasing))
    }

    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val textSize = with(density) { 10.sp.toPx() }
    val labelPaint = remember(colors.onSurfaceVariant, textSize) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = colors.onSurfaceVariant.toArgb(); this.textSize = textSize }
    }
    val leftPaint = remember(leftColor, textSize) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = leftColor.toArgb(); this.textSize = textSize }
    }
    val rightPaint = remember(rightColor, textSize) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = rightColor.toArgb(); this.textSize = textSize; textAlign = Paint.Align.RIGHT }
    }

    fun moveFocus(shift: Int): Boolean {
        val target = (safeIdx + shift).takeIf { it in points.indices } ?: return false
        selectedIdx = target
        haptics()
        return true
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Spacer(
            Modifier
                .fillMaxWidth()
                .height(216.dp)
                .testTag("starmap-dual-chart")
                .onGloballyPositioned(entrance::onLayout)
                .semantics {
                    contentDescription = "双轴星图关联 · $leftTitle 与 $rightTitle"
                    stateDescription = "${focus.day} $leftTitle ${focus.leftValue ?: "无"} $rightTitle ${focus.rightValue ?: "无"}"
                    customActions = buildList {
                        if (safeIdx > 0) add(CustomAccessibilityAction("上一天") { moveFocus(-1) })
                        if (safeIdx < points.lastIndex) add(CustomAccessibilityAction("下一天") { moveFocus(1) })
                    }
                }
                .pointerInput(points) {
                    detectTapGestures { tap ->
                        val padH = 54.dp.toPx()
                        val plotW = (size.width - padH * 2).coerceAtLeast(1f)
                        if (tap.x !in (padH - 12.dp.toPx())..(size.width - padH + 12.dp.toPx())) return@detectTapGestures
                        val fraction = ((tap.x - padH) / plotW).coerceIn(0f, 1f)
                        val idx = (fraction * points.lastIndex).toInt().coerceIn(0, points.lastIndex)
                        if (idx != selectedIdx) {
                            selectedIdx = idx
                            haptics()
                        }
                    }
                }
                .pointerInput(points) {
                    detectHorizontalDragGestures { change, _ ->
                        val padH = 54.dp.toPx()
                        val plotW = (size.width - padH * 2).coerceAtLeast(1f)
                        if (change.position.x !in (padH - 12.dp.toPx())..(size.width - padH + 12.dp.toPx())) return@detectHorizontalDragGestures
                        val fraction = ((change.position.x - padH) / plotW).coerceIn(0f, 1f)
                        val idx = (fraction * points.lastIndex).toInt().coerceIn(0, points.lastIndex)
                        if (idx != selectedIdx) {
                            selectedIdx = idx
                            haptics()
                        }
                    }
                }
                .drawWithCache {
                    val axisEdge = 46.dp.toPx()
                    val plotInset = 8.dp.toPx()
                    val topPad = 16.dp.toPx()
                    val bottomPad = 24.dp.toPx()
                    val gridLeft = axisEdge
                    val gridRight = (size.width - axisEdge).coerceAtLeast(gridLeft + 1f)
                    val left = gridLeft + plotInset
                    val right = (gridRight - plotInset).coerceAtLeast(left + 1f)
                    val top = topPad
                    val bottom = (size.height - bottomPad).coerceAtLeast(top + 1f)
                    val plotW = right - left
                    val plotH = bottom - top

                    fun xFor(index: Int): Float = if (points.size <= 1) (left + right) / 2f
                    else left + plotW * (index.toFloat() / points.lastIndex.toFloat())

                    fun yFor(value: Double, scale: ChartScale): Float {
                        val span = effectiveChartSpan(scale)
                        return bottom - ((value - scale.minimum) / span * plotH).toFloat()
                    }

                    val gridInk = colors.outlineVariant.copy(alpha = 0.65f)
                    val strokeMain = Stroke(2.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    val strokeRight = Stroke(2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    val guideDash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))

                    fun buildSeriesPath(isLeft: Boolean, scale: ChartScale?): Pair<Path, List<Pair<Int, Offset>>> {
                        val path = Path()
                        val coords = mutableListOf<Pair<Int, Offset>>()
                        if (scale == null) return path to coords
                        var started = false
                        points.forEachIndexed { idx, p ->
                            val raw = (if (isLeft) p.leftValue else p.rightValue)?.toDouble()?.takeIf(Double::isFinite)
                            if (raw != null) {
                                val pt = Offset(xFor(idx), yFor(raw, scale))
                                coords.add(idx to pt)
                                if (!started) {
                                    path.moveTo(pt.x, pt.y)
                                    started = true
                                } else {
                                    val prev = coords[coords.lastIndex - 1].second
                                    val midX = (prev.x + pt.x) / 2f
                                    path.cubicTo(midX, prev.y, midX, pt.y, pt.x, pt.y)
                                }
                            }
                        }
                        return path to coords
                    }

                    val (leftPath, leftCoords) = buildSeriesPath(true, leftScale)
                    val (rightPath, rightCoords) = buildSeriesPath(false, rightScale)
                    val leftByIndex = leftCoords.toMap()
                    val rightByIndex = rightCoords.toMap()
                    val maxTickW = (axisEdge - 4.dp.toPx()).coerceAtLeast(16f)
                    val leftTicks = leftScale?.ticks?.map {
                        TextUtils.ellipsize(compactStarMapTick(it), leftPaint, maxTickW, TextUtils.TruncateAt.END).toString()
                    }.orEmpty()
                    val rightTicks = rightScale?.ticks?.map {
                        TextUtils.ellipsize(compactStarMapTick(it), rightPaint, maxTickW, TextUtils.TruncateAt.END).toString()
                    }.orEmpty()
                    val bottomSlots = listOf(0, points.lastIndex / 2, points.lastIndex).distinct().map { idx ->
                        val lbl = points[idx].day.format(starMapDateFmt)
                        val half = labelPaint.measureText(lbl) / 2f
                        lbl to (xFor(idx) - half).coerceIn(gridLeft, (gridRight - half * 2f).coerceAtLeast(gridLeft))
                    }
                    val starRadius = 6.dp.toPx()
                    val starOriginPath = buildFourPointStarPath(Offset.Zero, starRadius, 0.28f)

                    onDrawBehind {
                        val motion = reveal.value
                        for (i in 0..2) {
                            val yy = bottom - plotH * i / 2f
                            drawLine(gridInk, Offset(gridLeft, yy), Offset(gridRight, yy), 0.8.dp.toPx())
                            leftTicks.getOrNull(i)?.let {
                                drawContext.canvas.nativeCanvas.drawText(it, 2f, yy + textSize / 3f, leftPaint)
                            }
                            rightTicks.getOrNull(i)?.let {
                                drawContext.canvas.nativeCanvas.drawText(it, size.width - 2f, yy + textSize / 3f, rightPaint)
                            }
                        }
                        val gx = xFor(safeIdx)
                        drawLine(
                            colors.primary.copy(alpha = 0.32f),
                            Offset(gx, top),
                            Offset(gx, bottom),
                            1.2.dp.toPx(),
                            pathEffect = guideDash
                        )
                        clipRect(right = left + plotW * motion + 6.dp.toPx()) {
                            if (leftCoords.size >= 2) drawPath(leftPath, leftColor, style = strokeMain)
                            if (rightCoords.size >= 2) drawPath(rightPath, rightColor, style = strokeRight)
                            leftCoords.forEach { (_, pt) -> drawCircle(leftColor, 2.5.dp.toPx(), pt) }
                            rightCoords.forEach { (_, pt) -> drawCircle(rightColor, 2.5.dp.toPx(), pt) }
                        }
                        leftByIndex[safeIdx]?.let { pt ->
                            drawCircle(leftColor.copy(alpha = 0.22f), starRadius * 1.55f, pt)
                            translate(pt.x, pt.y) { drawPath(starOriginPath, leftColor) }
                        }
                        rightByIndex[safeIdx]?.let { pt ->
                            drawCircle(rightColor.copy(alpha = 0.22f), starRadius * 1.55f, pt)
                            translate(pt.x, pt.y) { drawPath(starOriginPath, rightColor) }
                        }
                        bottomSlots.forEach { (lbl, dx) ->
                            drawContext.canvas.nativeCanvas.drawText(lbl, dx, size.height - textSize * 0.35f, labelPaint)
                        }
                    }
                }
        )

        // 选中日期对照明细 + 直达当日全景跨领域事件
        Row(
            Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .background(colors.surfaceContainerLow)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (points.size > 1) AtlasIconButton(AtlasSymbol.Back, "上一天", { moveFocus(-1) }, enabled = safeIdx > 0)
            AnimatedContent(
                targetState = focus,
                modifier = Modifier.weight(1f),
                transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(100)) },
                label = "starmap-focus"
            ) { pt ->
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    val isLagged = pt.rightDay != pt.day
                    Text(
                        if (isLagged) "${pt.day} → ${pt.rightDay.format(starMapDateFmt)}" else pt.day.toString(),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant
                    )
                    Text(
                        "${leftTitle}${if (isLagged) "（${pt.day.format(starMapDateFmt)}）" else ""}：${pt.leftValue?.let { "${displayDecimal(it)} $leftUnit".trim() } ?: "无记录"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = leftColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${rightTitle}${if (isLagged) "（${pt.rightDay.format(starMapDateFmt)}）" else ""}：${pt.rightValue?.let { "${displayDecimal(it)} $rightUnit".trim() } ?: "无记录"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = rightColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (points.size > 1) AtlasIconButton(AtlasSymbol.Next, "下一天", { moveFocus(1) }, enabled = safeIdx < points.lastIndex)
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { onOpenDayPanorama(focus.day) },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("starmap-open-panorama")
            ) {
                AtlasGlyph(AtlasSymbol.Star, colors.primary, size = 16.dp, accentFill = true)
                Spacer(Modifier.width(6.dp))
                Text("查看 ${focus.day.format(starMapDateFmt)} 全景事件")
            }
            if (onOpenDayRecords != null) {
                TextButton(
                    onClick = { onOpenDayRecords(focus.day) },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("原始明细")
                }
            }
        }
    }
}

@Composable
private fun DayPanoramaDialog(
    store: AtlasStore,
    day: LocalDate,
    revision: Int,
    onDismiss: () -> Unit,
    onFact: (JSONObject) -> Unit,
    onPreviewImage: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val records by produceState<List<DayPanoramaRecord>?>(null, store, day, revision) {
        value = withContext(Dispatchers.IO) {
            try {
                loadDayPanorama(store, day)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AtlasDualPillAccent(height = 13.dp)
                    Text("当日跨领域全景", style = MaterialTheme.typography.labelMedium, color = colors.primary)
                }
                Text(day.toString(), style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
            }
        },
        text = {
            val current = records
            when {
                current == null -> AtlasOrbitalProgressBar()
                current.isEmpty() -> Text("当天没有留下事件或记录。", color = colors.onSurfaceVariant)
                else -> LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(current, key = { _, item -> item.id }) { idx, item ->
                        if (idx > 0) HorizontalDivider(color = colors.outlineVariant)
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = LocalIndication.current,
                                    role = Role.Button
                                ) { onFact(item.rawRow) }
                                .padding(vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(item.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (item.valueText.isNotBlank()) {
                                    Text(item.valueText, style = MaterialTheme.typography.labelLarge, color = colors.primary)
                                }
                            }
                            if (item.subtitle.isNotBlank()) {
                                Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            if (item.mediaPaths.isNotEmpty()) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    item.mediaPaths.take(3).forEachIndexed { pIdx, path ->
                                        AssistChip(
                                            onClick = { onPreviewImage(path) },
                                            label = { Text("照片 ${pIdx + 1}") },
                                            leadingIcon = { AtlasGlyph(AtlasSymbol.Photo, colors.primary, size = 14.dp) }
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
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}
