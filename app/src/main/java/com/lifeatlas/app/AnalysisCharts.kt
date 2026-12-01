package com.lifeatlas.app

import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor

private val pointDate = DateTimeFormatter.ofPattern("M月d日")
internal val analysisChartStyles = linkedMapOf(
    "趋势" to ("line" to AtlasSymbol.Analysis),
    "柱状" to ("bar" to AtlasSymbol.Bars),
    "占比" to ("ring" to AtlasSymbol.Pie),
    "日历" to ("heatmap" to AtlasSymbol.Heatmap)
)

internal fun normalizeChartStyle(style: String): String = when (style) {
    "pie" -> "ring"
    else -> style
}

internal fun chartStyleLabel(style: String): String = when (normalizeChartStyle(style)) {
    "line" -> "折线图"
    "bar" -> "柱状图"
    "ring" -> "占比图"
    "heatmap" -> "热力图"
    else -> "图表"
}

internal fun chartStyleSymbol(style: String): AtlasSymbol = when (normalizeChartStyle(style)) {
    "ring" -> AtlasSymbol.Pie
    "bar" -> AtlasSymbol.Bars
    "heatmap" -> AtlasSymbol.Heatmap
    else -> AtlasSymbol.Analysis
}

internal fun supportedChartStylesForComponent(
    component: JSONObject,
    metricConfig: JSONObject? = null,
    fieldConfig: JSONObject? = null
): List<String> {
    if (fieldConfig?.s("type") in setOf("choice", "boolean")) return listOf("ring", "bar")
    val ids = component.optJSONArray("metricIds")
    val multiMetric = (ids?.length() ?: 0) > 1 ||
        (component.s("metricId").isBlank() && (ids?.length() ?: 0) > 0) ||
        component.s("centerMetricId").isNotBlank() ||
        component.s("projection") == "ACCOUNT_BALANCE" || component.s("assetGroupId").isNotBlank()
    if (multiMetric) return listOf("ring", "bar")
    val isSnapshot = metricConfig?.s("kind") == "SNAPSHOT" || metricConfig?.s("aggregate") == "LAST_SNAPSHOT"
    return if (isSnapshot) listOf("line", "bar", "heatmap") else listOf("line", "bar", "heatmap", "ring")
}

internal fun resolvedChartStyle(requested: String, supported: List<String>): String {
    val normalized = normalizeChartStyle(requested)
    return normalized.takeIf { it in supported } ?: supported.first()
}

@Composable
internal fun ChartStyleTabs(
    type: String,
    supported: List<String> = listOf("line", "bar", "ring"),
    onSelect: (String) -> Unit
) {
    val normalizedType = normalizeChartStyle(type)
    val filtered = analysisChartStyles.filter { it.value.first in supported }
    if (filtered.size <= 1) return
    val activeKey = filtered.entries.firstOrNull { it.value.first == normalizedType }?.key ?: filtered.keys.firstOrNull().orEmpty()
    AtlasPeriodTabs(
        filtered.keys.toList(), activeKey,
        { onSelect(filtered.getValue(it).first) },
        symbols = filtered.mapValues { it.value.second }
    )
}

@Composable
internal fun AnimatedAnalysisValue(text: String, small: Boolean = false, color: Color = MaterialTheme.colorScheme.onSurface) {
    AnimatedContent(
        targetState = text, label = "analysis-value",
        transitionSpec = {
            (fadeIn(tween(210)) + slideInVertically(tween(230)) { it / 5 }) togetherWith fadeOut(tween(120))
        }
    ) { value ->
        Text(value, style = if (small) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineMedium,
            color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

internal class ChartEntrance {
    var visible by mutableStateOf(false)
        private set

    fun onLayout(coordinates: LayoutCoordinates) {
        if (!visible && coordinates.isAttached && coordinates.boundsInWindow().height >= coordinates.size.height * .2f) visible = true
    }
}

internal fun trendFilterStart(start: LocalDate, monthly: Boolean, heat: Boolean): LocalDate =
    if (monthly && !heat) start.withDayOfMonth(1) else start

private data class PlotPoint(val day: LocalDate, val value: BigDecimal, val scalar: Double, val count: Long?)

private data class PlotDomain(val start: LocalDate, val end: LocalDate, val monthly: Boolean) {
    private val monthAnchor: LocalDate = start.withDayOfMonth(1)
    fun slot(day: LocalDate): Long = if (monthly) (day.year - monthAnchor.year) * 12L + day.monthValue - monthAnchor.monthValue
        else day.toEpochDay() - start.toEpochDay()
    val length = (slot(end) + 1).coerceAtLeast(1)
    fun position(day: LocalDate): Float = ((slot(day) + .5) / length).toFloat()
    fun dateAt(slot: Long): LocalDate = if (monthly) monthAnchor.plusMonths(slot) else start.plusDays(slot)
    fun label(day: LocalDate): String = if (monthly) "${day.monthValue}月" else day.format(pointDate)
}

private data class PlotFrame(val left: Float, val top: Float, val width: Float, val height: Float) {
    val bottom get() = top + height
    val right get() = left + width
    fun x(position: Float) = left + width * position
}

private data class HeatGrid(val start: Long, val left: Float, val top: Float, val cell: Float, val rows: Float) {
    fun position(day: Long): Offset {
        val index = day - start
        return Offset(left + (index / 7) * cell, top + (index % 7) * rows)
    }
    fun dayAt(point: Offset): Long {
        val row = floor((point.y - top) / rows).toInt()
        val column = floor((point.x - left) / cell).toInt()
        return if (row in 0..6 && column >= 0) start + column * 7L + row else Long.MIN_VALUE
    }
}

@Composable
fun Trend(
    points: List<JSONObject>, unit: String, type: String = "line", breakAtMissing: Boolean = false,
    from: LocalDate? = null, to: LocalDate? = null, monthly: Boolean = false,
    initialDate: LocalDate? = null, heading: String? = null,
    accent: Color = MaterialTheme.colorScheme.primary, selectionToken: String? = null,
    decimals: Int? = null, showStatistics: Boolean = false,
    onOpenRecords: ((LocalDate) -> Unit)? = null
) {
    val all = remember(points) {
        points.mapNotNull { row ->
            val day = runCatching { LocalDate.parse(row.s("date")) }.getOrNull() ?: return@mapNotNull null
            val value = row.s("value").toBigDecimalOrNull() ?: return@mapNotNull null
            val scalar = value.toDouble().takeIf(Double::isFinite) ?: return@mapNotNull null
            PlotPoint(day, value, scalar, row.optLong("count").takeIf { row.has("count") })
        }.sortedBy { it.day }.distinctBy { it.day }
    }
    if (all.isEmpty()) return
    val heat = type == "heatmap"
    val bars = type == "bar"
    val end = to ?: all.last().day
    val start = (from ?: all.first().day).let { if (heat) maxOf(it, end.minusDays(365)) else it }
    if (start > end) return
    val filterStart = trendFilterStart(start, monthly, heat)
    val data = remember(all, filterStart, end) { all.filter { it.day in filterStart..end } }
    if (data.isEmpty()) {
        Text("图表范围内暂无数值", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val domain = remember(start, end, monthly, heat) { PlotDomain(start, end, monthly && !heat) }
    val values = remember(data) { data.map { it.value } }
    val mean = remember(values, showStatistics) { if (showStatistics) MathEngine.mean(values) else null }
    val scale = remember(data, bars) { chartScale(data.map { it.scalar }, includeZero = bars) }
    val days = remember(data) { data.map { it.day } }
    val byDay = remember(data) { data.associateBy { it.day.toEpochDay() } }
    val groups = remember(data, domain, breakAtMissing) {
        val groups = mutableListOf<MutableList<PlotPoint>>()
        for (point in data) {
            val tail = groups.lastOrNull()
            if (tail == null || breakAtMissing && domain.slot(point.day) - domain.slot(tail.last().day) > 1)
                groups.add(mutableListOf(point))
            else tail.add(point)
        }
        groups
    }
    var selected by rememberSaveable(start.toString(), end.toString(), initialDate?.toString(), selectionToken) {
        mutableStateOf(initialDate?.toString().orEmpty())
    }
    val focus = data.firstOrNull { it.day.toString() == selected } ?: data.last()
    val selectedIndex = data.indexOf(focus)
    val guide by animateFloatAsState(domain.position(focus.day), AtlasSprings.SnappyFloat, label = "plot-guide")
    val motionEnabled = rememberMotionEnabled()
    val haptics = rememberAtlasHaptics()
    val tokens = LocalAtlasTokens.current
    val entrance = remember { ChartEntrance() }
    val reveal = remember(start, end, type, days) { Animatable(if (motionEnabled) 0f else 1f) }
    LaunchedEffect(reveal, entrance.visible, motionEnabled) {
        if (!motionEnabled) reveal.snapTo(1f)
        else if (entrance.visible) reveal.animateTo(1f, tween(if (heat) 620 else 540, easing = FastOutSlowInEasing))
    }
    val unitLabel = if (unit == "CNY") "元" else unit
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val labelColor = colors.onSurfaceVariant.toArgb()
    val textSize = with(density) { 10.sp.toPx() }
    val paint = remember(labelColor, textSize) { TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = labelColor; this.textSize = textSize } }
    val tickLabels = remember(scale, decimals) {
        val formatted = scale.ticks.map { displayDecimal(it, decimals) }
        formatted.takeIf { it.distinct().size == scale.ticks.distinct().size } ?: scale.ticks
    }
    val tickWidth = remember(tickLabels, paint) { tickLabels.maxOf(paint::measureText) }
    val margin = with(density) { 9.dp.toPx() }
    val chartTop = with(density) { 15.dp.toPx() }
    val labelHeight = textSize * 1.8f
    val maxCell = with(density) { 24.dp.toPx() }
    fun frame(w: Float, h: Float): PlotFrame {
        val left = (if (heat) margin else tickWidth + margin).coerceAtMost(w * .36f)
        return PlotFrame(left, chartTop, (w - left - margin).coerceAtLeast(1f), (h - chartTop - labelHeight).coerceAtLeast(1f))
    }
    fun heatGrid(frame: PlotFrame): HeatGrid {
        val firstMonday = start.toEpochDay() - (start.dayOfWeek.value - 1)
        val weeks = (end.toEpochDay() - firstMonday) / 7 + 1
        val cell = (frame.width / weeks).coerceAtMost(maxCell)
        val left = frame.left + (frame.width - cell * weeks) / 2
        return HeatGrid(firstMonday, left, frame.top, cell, (frame.height / 7).coerceAtMost(maxCell))
    }
    fun selectAt(location: Offset, w: Float, h: Float) {
        val frame = frame(w, h)
        if (location.x !in frame.left..frame.right || location.y !in frame.top..frame.bottom) return
        val point = if (heat) byDay[heatGrid(frame).dayAt(location)] else {
            val fraction = ((location.x - frame.left) / frame.width).coerceIn(0f, 1f)
            data.minByOrNull { abs(domain.position(it.day) - fraction) }
        }
        point?.let {
            val next = it.day.toString()
            if (next != selected) {
                haptics()
                selected = next
            }
        }
    }
    fun moveFocus(shift: Int): Boolean {
        val target = data.getOrNull(selectedIndex + shift) ?: return false
        haptics()
        selected = target.day.toString()
        return true
    }
    val title = heading ?: when {
        heat -> "日历热力图"
        domain.monthly && bars -> "每月柱状图"
        domain.monthly -> "月趋势"
        bars -> "每日柱状图"
        else -> "日趋势"
    }
    val detail = remember(focus, unitLabel, decimals) {
        listOf(displayDecimal(focus.value, decimals), unitLabel).filter(String::isNotBlank).joinToString(" ")
    }
    val rangeLabel = if (domain.monthly) "${focus.day.year}年${focus.day.monthValue}月" else focus.day.toString()
    val caption = focus.count?.takeIf { it > 0 && unitLabel != "条" }?.let { "$rangeLabel · $it 个样本" } ?: rangeLabel
    val openRecords = onOpenRecords?.let { open -> { open(focus.day) } }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (unitLabel.isNotBlank()) Text(unitLabel, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            if (openRecords != null) AtlasIconButton(AtlasSymbol.Entry, "查看原始记录", openRecords)
        }
        if (scale.offset != 0.0 && !heat) {
            Text("纵轴基准 ${BigDecimal.valueOf(scale.offset).stripTrailingZeros().toPlainString()}",
                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
        Spacer(Modifier.fillMaxWidth().height(if (heat) 188.dp else 226.dp).testTag("trend-chart")
            .onGloballyPositioned(entrance::onLayout)
            .semantics {
                contentDescription = "${chartStyleLabel(type)} · $title"
                stateDescription = "$rangeLabel $detail"
                customActions = buildList {
                    if (selectedIndex > 0) add(CustomAccessibilityAction("上一个数据点") { moveFocus(-1) })
                    if (selectedIndex < data.lastIndex) add(CustomAccessibilityAction("下一个数据点") { moveFocus(1) })
                    if (openRecords != null) add(CustomAccessibilityAction("查看原始记录") { openRecords(); true })
                }
            }
            .pointerInput(data, domain, heat) { detectTapGestures { selectAt(it, size.width.toFloat(), size.height.toFloat()) } }
            .pointerInput(data, domain, heat) {
                detectHorizontalDragGestures { change, _ ->
                    selectAt(change.position, size.width.toFloat(), size.height.toFloat())
                }
            }
        .drawWithCache {
            val frame = frame(size.width, size.height)
            val span = scale.maximum - scale.minimum
            fun y(value: Double): Float = frame.bottom - ((value - scale.minimum) / span * frame.height).toFloat()
            val gridInk = colors.outlineVariant.copy(alpha = .66f)
            val wash = Brush.verticalGradient(
                listOf(
                    accent.copy(alpha = .28f),
                    tokens.dawnGlow.copy(alpha = .11f),
                    accent.copy(alpha = .0f)
                ),
                startY = frame.top,
                endY = frame.bottom
            )
            val lineBrush = Brush.horizontalGradient(
                listOf(accent, tokens.irisAccent, tokens.dawnGlow),
                startX = frame.left,
                endX = frame.right
            )
            val lineInk = Stroke(2.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val guideDashes = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
            val meanY = mean?.takeIf { !heat && values.size > 1 }?.let { y(it.toDouble()) }
            val meanDashes = meanY?.let { PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())) }
            val meanTagText = mean?.takeIf { !heat && values.size > 1 }?.let { m ->
                val shortUnit = if (unitLabel.length <= 2) unitLabel else ""
                "均 ${displayDecimal(m, decimals)}$shortUnit"
            }
            val meanTagWidth = meanTagText?.let { paint.measureText(it) } ?: 0f
            val meanTagPadH = 5.dp.toPx()
            val meanTagH = textSize * 1.45f
            val meanPillBg = colors.surface.copy(alpha = 0.88f)
            val meanPillCorner = CornerRadius(4.dp.toPx())
            val barInk = Brush.verticalGradient(
                listOf(accent, tokens.irisAccent.copy(alpha = .76f), tokens.dawnGlow.copy(alpha = .56f)),
                startY = frame.top,
                endY = frame.bottom
            )
            val paths = if (bars || heat) emptyList() else groups.filter { it.size >= 2 }.map { run ->
                val first = run.first()
                val last = run.last()
                val path = Path().apply {
                    moveTo(frame.x(domain.position(first.day)), y(first.scalar))
                    for (index in 1..run.lastIndex) {
                        val before = run[index - 1]
                        val point = run[index]
                        val mid = frame.x((domain.position(before.day) + domain.position(point.day)) / 2)
                        cubicTo(mid, y(before.scalar), mid, y(point.scalar), frame.x(domain.position(point.day)), y(point.scalar))
                    }
                }
                val fill = Path().apply {
                    addPath(path)
                    lineTo(frame.x(domain.position(last.day)), frame.bottom)
                    lineTo(frame.x(domain.position(first.day)), frame.bottom)
                    close()
                }
                path to fill
            }
            val labelSlots = (if (domain.length < 4) listOf(0L, domain.length - 1)
                else listOf(0L, domain.length / 2, domain.length - 1)).distinct()
            val maxTickW = (frame.left - 4.dp.toPx()).coerceAtLeast(12f)
            val fittedTicks = tickLabels.map {
                TextUtils.ellipsize(it, paint, maxTickW, TextUtils.TruncateAt.END).toString()
            }
            val fittedBottomLabels = labelSlots.mapIndexed { index, slot ->
                val label = domain.label(domain.dateAt(slot))
                val half = paint.measureText(label) / 2f
                val x = if (!heat) frame.x(domain.position(domain.dateAt(slot))) else when (index) {
                    0 -> if (domain.length == 1L) size.width / 2f else frame.left + half
                    labelSlots.lastIndex -> frame.right - half
                    else -> size.width / 2f
                }
                label to (x - half).coerceIn(0f, (size.width - half * 2f).coerceAtLeast(0f))
            }
            onDrawBehind {
            val motion = reveal.value
            if (heat) {
                val grid = heatGrid(frame)
                val first = start.toEpochDay()
                val last = end.toEpochDay()
                val spacing = minOf(2.dp.toPx(), grid.cell * .22f)
                val tile = Size((grid.cell - spacing).coerceAtLeast(.5f), grid.rows - spacing)
                val radius = CornerRadius(minOf(tile.width, tile.height) * .3f)
                for (date in first..last) {
                    val spot = grid.position(date)
                    val point = byDay[date]
                    drawRoundRect(colors.surfaceContainerHigh, spot, tile, radius)
                    if (point != null) {
                        val delay = ((date - first).toFloat() / (last - first).coerceAtLeast(1)) * .34f
                        val progress = ((motion - delay) / .66f).coerceIn(0f, 1f)
                        val intensity = if (data.size == 1) .9f else
                            (.27 + .7 * (point.scalar - scale.minimum) / span).toFloat().coerceIn(.27f, 1f)
                        drawRoundRect(accent.copy(alpha = progress * intensity), spot, tile, radius)
                    }
                    if (point?.day == focus.day) {
                        drawRoundRect(accent, spot, tile, radius, style = Stroke(minOf(1.5.dp.toPx(), tile.width / 3)))
                    }
                }
            } else {
                fittedTicks.forEachIndexed { index, label ->
                    val yy = frame.bottom - frame.height * index / 2f
                    drawLine(gridInk, Offset(frame.left, yy), Offset(frame.right, yy), .8.dp.toPx())
                    drawContext.canvas.nativeCanvas.drawText(label, 0f, yy + textSize / 3, paint)
                }
                val guideX = frame.x(guide)
                drawLine(
                    accent.copy(alpha = .32f * motion),
                    Offset(guideX, frame.top),
                    Offset(guideX, frame.bottom),
                    1.2.dp.toPx(),
                    pathEffect = guideDashes
                )
                if (bars) {
                    val baseline = y(0.0)
                    val barWidth = (frame.width / domain.length * .60f).coerceIn(1f, 34.dp.toPx())
                    data.forEach { point ->
                        val fraction = domain.position(point.day)
                        val progress = ((motion - fraction * .25f) / .75f).coerceIn(0f, 1f)
                        val xx = frame.x(fraction)
                        val yy = baseline + (y(point.scalar) - baseline) * progress
                        val height = abs(yy - baseline)
                        val focused = point.day == focus.day
                        val alpha = if (focused) 1f else .70f
                        if (height > .5f) {
                            val top = minOf(yy, baseline)
                            if (focused) {
                                drawRoundRect(
                                    tokens.dawnGlow.copy(alpha = 0.24f),
                                    Offset(xx - barWidth / 2 - 2.dp.toPx(), top - 2.dp.toPx()),
                                    Size(barWidth + 4.dp.toPx(), height + 2.dp.toPx()),
                                    CornerRadius(minOf(barWidth / 2 + 2.dp.toPx(), 8.dp.toPx()))
                                )
                            }
                            drawRoundRect(
                                barInk,
                                Offset(xx - barWidth / 2, top),
                                Size(barWidth, height),
                                CornerRadius(minOf(barWidth / 2, 7.dp.toPx())),
                                alpha = alpha
                            )
                        } else if (point.scalar == 0.0 && motion > .55f) {
                            drawLine(accent.copy(alpha = alpha), Offset(xx - barWidth / 2, baseline),
                                Offset(xx + barWidth / 2, baseline), 2.dp.toPx(), StrokeCap.Round)
                        }
                    }
                } else {
                    clipRect(right = frame.left + frame.width * motion + 4.dp.toPx()) {
                        for ((path, fill) in paths) {
                            drawPath(fill, wash)
                            drawPath(path, lineBrush, style = lineInk)
                        }
                        if (data.size <= 40 || breakAtMissing) data.forEach { point ->
                            drawCircle(accent, 2.5.dp.toPx(), Offset(frame.x(domain.position(point.day)), y(point.scalar)))
                        }
                    }
                    if (motion >= domain.position(focus.day)) {
                        val center = Offset(frame.x(domain.position(focus.day)), y(focus.scalar))
                        drawCircle(tokens.dawnGlow.copy(alpha = .28f), 13.dp.toPx(), center)
                        drawCircle(accent.copy(alpha = .16f), 9.dp.toPx(), center)
                        drawCircle(colors.surface, 5.5.dp.toPx(), center)
                        drawCircle(accent, 3.6.dp.toPx(), center)
                    }
                }
                if (meanY != null) {
                    drawLine(colors.onSurfaceVariant.copy(alpha = .55f * motion), Offset(frame.left, meanY),
                        Offset(frame.right, meanY), 1.dp.toPx(), pathEffect = meanDashes)
                    if (meanTagText != null && motion > 0.72f) {
                        val tagAlpha = ((motion - 0.72f) / 0.28f).coerceIn(0f, 1f)
                        val pillW = meanTagWidth + meanTagPadH * 2f
                        val pillLeft = (frame.right - pillW).coerceAtLeast(frame.left)
                        val pillTop = (meanY - meanTagH - 2.dp.toPx()).coerceIn(frame.top, (frame.bottom - meanTagH).coerceAtLeast(frame.top))
                        drawRoundRect(
                            color = meanPillBg.copy(alpha = 0.90f * tagAlpha),
                            topLeft = Offset(pillLeft, pillTop),
                            size = Size(pillW, meanTagH),
                            cornerRadius = meanPillCorner
                        )
                        drawContext.canvas.nativeCanvas.drawText(
                            meanTagText,
                            pillLeft + meanTagPadH,
                            pillTop + meanTagH * 0.74f,
                            paint
                        )
                    }
                }
            }
            fittedBottomLabels.forEach { (label, drawX) ->
                drawContext.canvas.nativeCanvas.drawText(label, drawX, size.height - textSize * .3f, paint)
            }
            }
        })
        Row(
            Modifier.fillMaxWidth().background(colors.surfaceContainerLow, MaterialTheme.shapes.medium).padding(horizontal = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (data.size > 1) AtlasIconButton(AtlasSymbol.Back, "上一个数据点", { moveFocus(-1) }, enabled = selectedIndex > 0)
            AnimatedContent(
                targetState = caption to detail,
                modifier = Modifier.weight(1f).then(if (openRecords == null) Modifier else
                    Modifier.clickable(role = Role.Button, onClickLabel = "查看原始记录", onClick = openRecords)
                ).padding(horizontal = 7.dp, vertical = 8.dp),
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(115)) }, label = "plot-selection"
            ) { (date, value) ->
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(date, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Text(value, style = MaterialTheme.typography.titleMedium, color = accent, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (data.size > 1) AtlasIconButton(AtlasSymbol.Next, "下一个数据点", { moveFocus(1) }, enabled = selectedIndex < data.lastIndex)
        }
        if (mean != null) {
            val stats = remember(values, mean) { listOf(mean, values.min(), values.max()) }
            val labels = listOf(if (domain.monthly) "月均值" else "日均值", "最低", "最高")
            val weekdayRhythm = remember(data, unit, decimals, domain.monthly, heat) {
                if (domain.monthly || heat) null
                else computeWeekdayRhythm(data.map { it.day to it.value }) { analysisMeasurement(it, unit, decimals) }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("按 ${data.size} 个有数据的${if (domain.monthly) "月份" else "日期"}统计",
                    style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    labels.zip(stats).forEach { (label, value) ->
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                            AnimatedAnalysisValue(analysisMeasurement(value, unit, decimals), small = true)
                        }
                    }
                }
                if (weekdayRhythm != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.surfaceContainerLow)
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                            .testTag("weekday-rhythm-strip"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AtlasDualPillAccent(height = 12.dp)
                        Text(
                            weekdayRhythm.summaryText,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            weekdayRhythm.badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.primary,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

private data class PreparedComposition(
    val slices: List<ChartSlice>,
    val total: BigDecimal,
    val palette: List<Color>,
    val neutral: Color
)

@Composable
private fun rememberPreparedComposition(
    entries: List<ChartSlice>, allowNonPositive: Boolean = false, combineOverflow: Boolean = true
): PreparedComposition? {
    if (entries.isEmpty()) return null
    val slices = remember(entries, allowNonPositive, combineOverflow) {
        if (entries.size <= 6 || allowNonPositive || !combineOverflow) entries
        else {
            val named = entries.filterNot { it.unrecorded }
            val keep = if (entries.any { it.unrecorded }) 4 else 5
            named.take(keep) + ChartSlice("其他", MathEngine.sum(named.drop(keep).map { it.value })) +
                entries.filter { it.unrecorded }
        }
    }
    val total = MathEngine.sum(slices.map { it.value })
    if (!allowNonPositive && total.signum() <= 0) return null
    val theme = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val light = theme.surface.luminance() > .45f
    val basePalette = tokens.chartPalette.ifEmpty {
        listOf(
            theme.primary,
            if (light) Color(0xFFE06E8E) else Color(0xFFFFA5BE),
            if (light) Color(0xFF478DC7) else Color(0xFF83C2F0),
            if (light) Color(0xFF8D75E6) else Color(0xFFC5B1FF),
            if (light) Color(0xFFDE915E) else Color(0xFFF2B588),
            if (light) Color(0xFF429686) else Color(0xFF7FD1BE)
        )
    }
    val palette = List(slices.size) { index -> basePalette[index % basePalette.size] }
    val neutral = if (light) Color(0xFFE2DDF0) else Color(0xFF3E3A5A)
    return PreparedComposition(slices, total, palette, neutral)
}

@Composable
internal fun AccountCompositionContent(
    chart: JSONObject,
    style: String,
    digits: Int? = 2
) {
    val theme = MaterialTheme.colorScheme
    val unit = chart.s("unit", "元")
    val formatValue: (BigDecimal) -> String = { analysisMeasurement(it, unit, digits) }
    val sliceObjects = remember(chart) { chart.optJSONArray("slices")?.objects().orEmpty() }
    val complete = chart.optBoolean("complete", true)
    val totalValue = chart.s("value").toBigDecimalOrNull()
    val confirmedTotal = chart.s("confirmedTotal").toBigDecimalOrNull()
    val summary = chart.s("summary").ifBlank { "总额" }
    val asOf = chart.s("asOf").ifBlank { chart.s("targetDate") }

    val knownEntries = remember(sliceObjects) {
        sliceObjects.mapNotNull { entry ->
            if (entry.s("status", "ok") != "ok") return@mapNotNull null
            entry.s("value").toBigDecimalOrNull()?.let { entry to it }
        }
    }
    val positiveSlices = remember(knownEntries) {
        knownEntries.filter { it.second.signum() > 0 }.map { (entry, v) ->
            ChartSlice(entry.s("displayName").ifBlank { entry.s("name") }, v)
        }
    }
    val allowsShares = chart.optBoolean("allowsShares")
    val hasNegative = knownEntries.any { it.second.signum() < 0 }
    val conflicts = remember(chart) {
        chart.optJSONArray("conflicts")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }.orEmpty()
    }

    val normalizedStyle = normalizeChartStyle(style)
    val usesBar = normalizedStyle == "bar" || !allowsShares
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!complete) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("$summary · 待核对", style = MaterialTheme.typography.labelLarge, color = theme.error)
                if (confirmedTotal != null) {
                    Text(
                        "已知 ${formatValue(confirmedTotal)}",
                        style = MaterialTheme.typography.titleMedium,
                        color = theme.onSurfaceVariant
                    )
                }
            }
            val details = conflicts.ifEmpty {
                listOf(chart.s("reason")).filter { sliceObjects.isEmpty() && it.isNotBlank() }
            }
            details.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = theme.onSurfaceVariant) }
        }
        when {
            usesBar && knownEntries.isNotEmpty() -> {
                if (normalizedStyle != "bar" && hasNegative) {
                    Text("含负余额，按金额展示", style = MaterialTheme.typography.bodySmall, color = theme.onSurfaceVariant)
                }
                val barSlices = knownEntries.map { (entry, v) ->
                    ChartSlice(entry.s("displayName").ifBlank { entry.s("name") }, v)
                }
                CompositionBar(
                    entries = barSlices,
                    formatValue = formatValue,
                    summary = if (complete) summary else "已知小计",
                    totalOverride = totalValue,
                    showLegend = false, showSummary = complete, showFocusShare = false
                )
            }
            positiveSlices.isNotEmpty() -> {
                CompositionPie(
                    entries = positiveSlices,
                    formatValue = formatValue,
                    summary = summary, totalOverride = totalValue, showLegend = false
                )
            }
            knownEntries.isNotEmpty() -> {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(summary, style = MaterialTheme.typography.labelMedium, color = theme.onSurfaceVariant)
                    Text(totalValue?.let(formatValue) ?: "待核对", style = MaterialTheme.typography.titleMedium)
                }
            }
        }

        val tokens = LocalAtlasTokens.current
        val palette = tokens.chartPalette.ifEmpty {
            listOf(theme.primary, Color(0xFFE06E8E), Color(0xFF478DC7), Color(0xFF8D75E6), Color(0xFFDE915E), Color(0xFF429686))
        }
        val plotted = if (usesBar) knownEntries else knownEntries.filter { it.second.signum() > 0 }
        sliceObjects.forEach { entry ->
            val name = entry.s("displayName").ifBlank { entry.s("name") }
            val status = entry.s("status", "ok")
            val v = entry.s("value").toBigDecimalOrNull()
            val anchorDate = entry.s("anchorDate")
            val source = entry.s("source")
            val reason = entry.s("reason")
            val tone = if (status != "ok" || v == null) theme.error
                else if (v.signum() < 0) theme.error
                else {
                    val index = plotted.indexOfFirst { it.first === entry }
                    if (index < 0) theme.outline else palette[index % palette.size]
                }
            val subline = buildList {
                if (v != null && status == "ok") add(formatValue(v))
                if (anchorDate.isNotBlank()) {
                    add(if (source == "snapshot") "实测 $anchorDate" else "实测 $anchorDate · 推算至 $asOf")
                }
                if (status != "ok" && reason.isNotBlank()) add(reason)
            }.joinToString(" · ")
            val badge = when {
                status != "ok" || v == null -> "待核对"
                v.signum() < 0 -> "负余额"
                allowsShares && entry.s("percentage").isNotBlank() -> "${entry.s("percentage")}%"
                else -> ""
            }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(Modifier.size(9.dp).background(tone, MaterialTheme.shapes.extraSmall))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (subline.isNotBlank()) {
                        Text(
                            subline,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (status != "ok" || (v != null && v.signum() < 0)) theme.error else theme.onSurfaceVariant
                        )
                    }
                }
                if (badge.isNotBlank()) {
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (status != "ok" || (v != null && v.signum() < 0)) theme.error else theme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
internal fun CompositionChart(
    entries: List<ChartSlice>,
    style: String,
    formatValue: (BigDecimal) -> String,
    summary: String = "合计",
    totalOverride: BigDecimal? = null
) {
    when (normalizeChartStyle(style)) {
        "bar" -> CompositionBar(entries, formatValue, summary, totalOverride)
        else -> CompositionPie(entries, formatValue, summary, totalOverride)
    }
}

internal fun effectiveChartSpan(scale: ChartScale): Double =
    (scale.maximum - scale.minimum).takeIf { it > 0.0 && it.isFinite() } ?: 1.0

internal fun compositionBarHeightRatio(value: Double, scale: ChartScale): Float {
    val span = effectiveChartSpan(scale)
    return (abs(value - 0.0) / span).toFloat().coerceIn(0f, 1f)
}

private data class PieSegmentGeometry(
    val index: Int,
    val startDeg: Float,
    val sweepDeg: Float,
    val gapDeg: Float
) {
    val hitStartDeg: Float get() = startDeg + gapDeg / 2f
    val hitEndDeg: Float get() = startDeg + sweepDeg - gapDeg / 2f
}

private fun computePieSegments(fractions: List<Float>): List<PieSegmentGeometry> {
    if (fractions.isEmpty()) return emptyList()
    val full = fractions.sumOf { it.toDouble() }.toFloat().coerceAtLeast(0.001f)
    var cursor = 0f
    return fractions.mapIndexed { index, raw ->
        val sweep = if (index == fractions.lastIndex) (360f - cursor).coerceAtLeast(0f)
        else (raw / full * 360f).coerceIn(0f, (360f - cursor).coerceAtLeast(0f))
        val gap = if (fractions.size > 1) minOf(sweep * 0.18f, 2.8f) else 0f
        PieSegmentGeometry(index, cursor, sweep, gap).also { cursor += sweep }
    }
}

@Composable
internal fun CompositionPie(
    entries: List<ChartSlice>,
    formatValue: (BigDecimal) -> String,
    summary: String = "合计",
    totalOverride: BigDecimal? = null,
    showLegend: Boolean = true,
    centerOverrideText: String? = null
) {
    val prepared = rememberPreparedComposition(entries, combineOverflow = showLegend)
    if (prepared == null) {
        Text("暂无大于 0 的有效构成数值", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val slices = prepared.slices
    val total = prepared.total
    val displayTotal = totalOverride?.takeIf { it.signum() > 0 } ?: total
    val theme = MaterialTheme.colorScheme
    val palette = prepared.palette
    val neutral = prepared.neutral
    var active by remember(slices.map { it.name to it.unrecorded }) { mutableStateOf<Int?>(null) }
    val fractions = remember(slices, total) {
        slices.map { slice -> slice.value.divide(total, MathContext.DECIMAL64).toFloat() }
    }
    val animatedFractions = fractions.mapIndexed { index, fraction ->
        key(slices[index].name, slices[index].unrecorded, index) {
            animateFloatAsState(fraction, tween(420, easing = FastOutSlowInEasing), label = "share-size")
        }
    }
    val haptics = rememberAtlasHaptics()
    val motionEnabled = rememberMotionEnabled()
    val selectedScale = slices.mapIndexed { index, _ ->
        animateFloatAsState(if (active == index) 1f else 0f, AtlasSprings.BouncyFloat, label = "share-focus")
    }
    val entrance = remember { ChartEntrance() }
    val reveal = remember(slices.map { it.name }, summary) { Animatable(if (motionEnabled) 0f else 1f) }
    LaunchedEffect(reveal, entrance.visible, motionEnabled) {
        if (!motionEnabled) reveal.snapTo(1f)
        else if (entrance.visible) reveal.animateTo(1f, tween(640, easing = FastOutSlowInEasing))
    }
    val selected = active?.let { slices.getOrNull(it) }
    val density = LocalDensity.current
    val strokeWidthPx = with(density) { 18.dp.toPx() }
    val insetPx = with(density) { 15.dp.toPx() }
    val hitTolerancePx = with(density) { 4.dp.toPx() }

    fun stepSelection(delta: Int): Boolean {
        if (slices.isEmpty()) return false
        val next = when (val cur = active) {
            null -> if (delta > 0) 0 else slices.lastIndex
            else -> (cur + delta + slices.size) % slices.size
        }
        active = next
        haptics()
        return true
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val ringSize = maxWidth.coerceAtMost(212.dp)
            Box(Modifier.size(ringSize), contentAlignment = Alignment.Center) {
                Spacer(Modifier.matchParentSize().testTag("composition-pie")
                    .onGloballyPositioned(entrance::onLayout)
                    .semantics {
                        contentDescription = "占比图 · $summary ${centerOverrideText ?: formatValue(displayTotal)}"
                        stateDescription = selected?.let { "${it.name} ${formatValue(it.value)}" } ?: "${slices.size} 项"
                        customActions = buildList {
                            if (slices.isNotEmpty()) {
                                add(CustomAccessibilityAction("上一项") { stepSelection(-1) })
                                add(CustomAccessibilityAction("下一项") { stepSelection(1) })
                            }
                            if (active != null) {
                                add(CustomAccessibilityAction("查看全部合计") {
                                    active = null
                                    haptics()
                                    true
                                })
                            }
                        }
                    }
                    .pointerInput(slices) {
                        detectTapGestures { tap ->
                            val minDim = minOf(size.width, size.height).toFloat()
                            val centerRadius = (minDim / 2f - insetPx).coerceAtLeast(1f)
                            val innerHit = (centerRadius - strokeWidthPx / 2f - hitTolerancePx).coerceAtLeast(0f)
                            val outerHit = (centerRadius + strokeWidthPx / 2f + hitTolerancePx).coerceAtMost(minDim / 2f)
                            val vector = tap - Offset(size.width / 2f, size.height / 2f)
                            val distance = vector.getDistance()
                            if (distance < innerHit) {
                                if (active != null) {
                                    active = null
                                    haptics()
                                }
                            } else if (distance in innerHit..outerHit) {
                                val touch = (atan2(vector.y, vector.x) * 180 / PI + 450).toFloat() % 360f
                                val revealedDeg = 360f * reveal.value
                                if (touch > revealedDeg) return@detectTapGestures
                                val segments = computePieSegments(animatedFractions.map { it.value })
                                val hit = segments.firstOrNull { seg ->
                                    val visibleEnd = minOf(seg.hitEndDeg, revealedDeg)
                                    visibleEnd > seg.hitStartDeg && touch in seg.hitStartDeg..visibleEnd
                                }?.index
                                if (hit != null) {
                                    active = hit.takeUnless { it == active }
                                    haptics()
                                }
                            }
                        }
                    }
                    .drawWithCache {
                        val arcSize = Size((size.width - insetPx * 2).coerceAtLeast(1f), (size.height - insetPx * 2).coerceAtLeast(1f))
                        val arcTopLeft = Offset(insetPx, insetPx)
                        val trackColor = theme.surfaceContainerHighest.copy(alpha = 0.72f)
                        val baseStroke = Stroke(strokeWidthPx)
                        val maxFocusExtra = 8.dp.toPx()
                        val maxGlowExtra = 15.dp.toPx()
                        onDrawBehind {
                            drawArc(trackColor, 0f, 360f, false, topLeft = arcTopLeft, size = arcSize, style = baseStroke)
                            val segments = computePieSegments(animatedFractions.map { it.value })
                            val revealedDeg = 360f * reveal.value
                            segments.forEach { seg ->
                                val index = seg.index
                                val slice = slices[index]
                                val base = if (slice.unrecorded) neutral else palette[index]
                                val focus = selectedScale[index].value
                                val ink = if (active == null) base else base.copy(alpha = .34f + .66f * focus)
                                val visible = (revealedDeg - seg.startDeg).coerceIn(0f, seg.sweepDeg)
                                val arcSpan = (visible - seg.gapDeg).coerceAtLeast(0f)
                                if (arcSpan <= 0f) return@forEach
                                val startAngle = -90f + seg.startDeg + seg.gapDeg / 2f
                                if (focus > 0.05f && arcSpan > 0.5f) {
                                    drawArc(
                                        base.copy(alpha = 0.22f * focus),
                                        startAngle,
                                        arcSpan,
                                        false,
                                        topLeft = arcTopLeft,
                                        size = arcSize,
                                        style = Stroke(strokeWidthPx + maxGlowExtra * focus, cap = StrokeCap.Butt)
                                    )
                                }
                                val stroke = if (focus <= 0.01f) baseStroke else Stroke(strokeWidthPx + maxFocusExtra * focus)
                                drawArc(
                                    ink,
                                    startAngle,
                                    arcSpan,
                                    false,
                                    topLeft = arcTopLeft,
                                    size = arcSize,
                                    style = stroke
                                )
                            }
                        }
                    }
                )
                Column(
                    Modifier.fillMaxWidth(.64f), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    AnimatedAnalysisValue(selected?.let { formatValue(it.value) } ?: centerOverrideText ?: formatValue(displayTotal), small = true)
                    AnimatedContent(targetState = selected?.name ?: summary,
                        transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(100)) }, label = "share-name") { name ->
                        Text(name, style = MaterialTheme.typography.bodySmall, color = theme.onSurfaceVariant,
                            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (showLegend) {
            CompositionLegendRows(
                slices = slices,
                total = total,
                active = active,
                palette = palette,
                neutral = neutral,
                formatValue = formatValue,
                animatedFractions = animatedFractions,
                revealProvider = { reveal.value },
                showPercentage = true
            ) { index ->
                active = index.takeUnless { it == active }
                haptics()
            }
        }
    }
}

@Composable
internal fun CompositionBar(
    entries: List<ChartSlice>,
    formatValue: (BigDecimal) -> String,
    summary: String = "合计",
    totalOverride: BigDecimal? = null,
    showLegend: Boolean = true,
    showSummary: Boolean = true,
    showFocusShare: Boolean = true
) {
    val prepared = rememberPreparedComposition(entries, allowNonPositive = true)
    if (prepared == null) {
        Text("暂无有效对比数值", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val slices = prepared.slices
    val total = prepared.total
    val absMax = remember(slices) {
        slices.maxOfOrNull { it.value.abs() }?.takeIf { it.signum() > 0 } ?: BigDecimal.ONE
    }
    val allNonNegativeAndPositiveSum = total.signum() > 0 && slices.all { it.value.signum() >= 0 }
    val displayTotal = totalOverride ?: total
    val theme = MaterialTheme.colorScheme
    val palette = prepared.palette
    val neutral = prepared.neutral
    val scale = remember(slices) { chartScale(slices.map { it.value.toDouble() }, includeZero = true) }
    var active by remember(slices.map { it.name to it.unrecorded }) { mutableStateOf<Int?>(null) }
    val selectedIndex = active ?: 0
    val focus = slices.getOrNull(selectedIndex) ?: slices.first()
    val focusPercent = if (showFocusShare && allNonNegativeAndPositiveSum) {
        "${displayDecimal(focus.value.multiply(BigDecimal(100)).divide(total, 1, RoundingMode.HALF_UP), 1)}%"
    } else ""
    val fractions = remember(slices, total, absMax, allNonNegativeAndPositiveSum) {
        val denom = if (allNonNegativeAndPositiveSum) total else absMax
        slices.map { slice -> slice.value.abs().divide(denom, MathContext.DECIMAL64).toFloat() }
    }
    val animatedFractions = fractions.mapIndexed { index, fraction ->
        key(slices[index].name, slices[index].unrecorded, index) {
            animateFloatAsState(fraction, tween(420, easing = FastOutSlowInEasing), label = "bar-share")
        }
    }
    val haptics = rememberAtlasHaptics()
    val motionEnabled = rememberMotionEnabled()
    val entrance = remember { ChartEntrance() }
    val reveal = remember(slices.map { it.name }, summary) { Animatable(if (motionEnabled) 0f else 1f) }
    LaunchedEffect(reveal, entrance.visible, motionEnabled) {
        if (!motionEnabled) reveal.snapTo(1f)
        else if (entrance.visible) reveal.animateTo(1f, tween(560, easing = FastOutSlowInEasing))
    }

    val density = LocalDensity.current
    val labelColor = theme.onSurfaceVariant.toArgb()
    val textSize = with(density) { 10.sp.toPx() }
    val paint = remember(labelColor, textSize) { TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = labelColor; this.textSize = textSize } }
    val tickLabels = remember(scale) {
        val formatted = scale.ticks.map { displayDecimal(it) }
        formatted.takeIf { it.distinct().size == scale.ticks.distinct().size } ?: scale.ticks
    }
    val tickWidth = remember(tickLabels, paint) { tickLabels.maxOf(paint::measureText) }
    val margin = with(density) { 9.dp.toPx() }
    val chartTop = with(density) { 14.dp.toPx() }
    val labelHeight = textSize * 1.9f

    fun frame(w: Float, h: Float): PlotFrame {
        val left = (tickWidth + margin).coerceAtMost(w * .34f)
        return PlotFrame(left, chartTop, (w - left - margin).coerceAtLeast(1f), (h - chartTop - labelHeight).coerceAtLeast(1f))
    }

    fun selectAt(location: Offset, w: Float, h: Float, toggleSame: Boolean) {
        val f = frame(w, h)
        if (location.x !in f.left..f.right || location.y !in f.top..f.bottom) return
        val slotW = f.width / slices.size
        val index = floor((location.x - f.left) / slotW).toInt().coerceIn(0, slices.lastIndex)
        if (toggleSame) {
            active = index.takeUnless { it == active }
            haptics()
        } else if (index != active) {
            active = index
            haptics()
        }
    }

    fun moveFocus(shift: Int): Boolean {
        val target = (selectedIndex + shift).takeIf { it in slices.indices } ?: return false
        active = target
        haptics()
        return true
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (showSummary) Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(summary, style = MaterialTheme.typography.labelMedium, color = theme.onSurfaceVariant)
            Text(formatValue(displayTotal), style = MaterialTheme.typography.titleMedium)
        }
        Spacer(
            Modifier.fillMaxWidth().height(196.dp).testTag("composition-bar")
                .onGloballyPositioned(entrance::onLayout)
                .semantics {
                    contentDescription = "柱状图 · $summary ${formatValue(displayTotal)}"
                    stateDescription = listOf(focus.name, formatValue(focus.value), focusPercent).filter(String::isNotBlank).joinToString(" ")
                    customActions = buildList {
                        if (selectedIndex > 0) add(CustomAccessibilityAction("上一项") { moveFocus(-1) })
                        if (selectedIndex < slices.lastIndex) add(CustomAccessibilityAction("下一项") { moveFocus(1) })
                    }
                }
                .pointerInput(slices) {
                    detectTapGestures { selectAt(it, size.width.toFloat(), size.height.toFloat(), toggleSame = true) }
                }
                .pointerInput(slices) {
                    detectHorizontalDragGestures { change, _ ->
                        selectAt(change.position, size.width.toFloat(), size.height.toFloat(), toggleSame = false)
                    }
                }
                .drawWithCache {
                    val f = frame(size.width, size.height)
                    val span = effectiveChartSpan(scale)
                    fun y(v: Double): Float = f.bottom - ((v - scale.minimum) / span * f.height).toFloat()
                    val gridInk = theme.outlineVariant.copy(alpha = .74f)
                    val zeroAxisInk = theme.onSurfaceVariant.copy(alpha = .52f)
                    val slotW = f.width / slices.size
                    val barW = (slotW * .56f).coerceIn(12.dp.toPx(), 42.dp.toPx())
                    val baseline = y(0.0).coerceIn(f.top, f.bottom)
                    val maxTickW = (f.left - 4.dp.toPx()).coerceAtLeast(12f)
                    val fittedTicks = tickLabels.map {
                        TextUtils.ellipsize(it, paint, maxTickW, TextUtils.TruncateAt.END).toString()
                    }
                    val maxLabelW = (slotW - 4.dp.toPx()).coerceAtLeast(16f)
                    val barCorner = CornerRadius(minOf(barW / 2, 8.dp.toPx()))
                    val focusCorner = CornerRadius(minOf(barW / 2 + 2.dp.toPx(), 9.dp.toPx()))
                    val zeroMarkerStroke = 2.8.dp.toPx()
                    val barSpecs = slices.mapIndexed { index, slice ->
                        val cx = f.left + slotW * (index + .5f)
                        val targetY = y(slice.value.toDouble()).coerceIn(f.top, f.bottom)
                        val baseColor = if (slice.unrecorded) neutral
                        else if (slice.value.signum() < 0) theme.error
                        else palette[index]
                        val gradTop = minOf(targetY, baseline)
                        val gradBottom = maxOf(targetY, baseline).coerceAtLeast(gradTop + 1f)
                        val barBrush = Brush.verticalGradient(
                            colors = if (slice.value.signum() >= 0) listOf(baseColor, baseColor.copy(alpha = 0.72f))
                            else listOf(baseColor.copy(alpha = 0.72f), baseColor),
                            startY = gradTop,
                            endY = gradBottom
                        )
                        val label = TextUtils.ellipsize(slice.name, paint, maxLabelW, TextUtils.TruncateAt.END).toString()
                        val tw = paint.measureText(label)
                        val labelX = (cx - tw / 2f).coerceIn(f.left, (f.right - tw).coerceAtLeast(f.left))
                        Triple(Triple(cx, targetY, baseColor), barBrush, label to labelX)
                    }
                    onDrawBehind {
                        val motion = reveal.value
                        fittedTicks.forEachIndexed { index, label ->
                            val yy = f.bottom - f.height * index / 2f
                            drawLine(gridInk, Offset(f.left, yy), Offset(f.right, yy), .8.dp.toPx())
                            drawContext.canvas.nativeCanvas.drawText(label, 0f, yy + textSize / 3, paint)
                        }
                        if (scale.minimum <= 0.0 && scale.maximum >= 0.0) {
                            drawLine(zeroAxisInk, Offset(f.left, baseline), Offset(f.right, baseline), 1.1.dp.toPx())
                        }
                        barSpecs.forEachIndexed { index, (geom, barBrush, labelPair) ->
                            val (cx, targetY, base) = geom
                            val (label, labelX) = labelPair
                            val slice = slices[index]
                            val delay = (index.toFloat() / slices.size.coerceAtLeast(1)) * .20f
                            val localMotion = ((motion - delay) / .80f).coerceIn(0f, 1f)
                            val curY = baseline + (targetY - baseline) * localMotion
                            val height = abs(curY - baseline)
                            val top = minOf(curY, baseline)
                            val isSelected = active == index
                            val alpha = if (active == null) .92f else if (isSelected) 1f else .38f
                            if (height > .5f) {
                                if (isSelected) {
                                    drawRoundRect(
                                        base.copy(alpha = 0.22f),
                                        Offset(cx - barW / 2 - 2.5.dp.toPx(), top - 2.dp.toPx()),
                                        Size(barW + 5.dp.toPx(), height + 2.dp.toPx()),
                                        focusCorner
                                    )
                                }
                                drawRoundRect(
                                    brush = barBrush,
                                    topLeft = Offset(cx - barW / 2, top),
                                    size = Size(barW, height),
                                    cornerRadius = barCorner,
                                    alpha = alpha
                                )
                            } else if (localMotion > .35f) {
                                // 零值或极接近零的柱体绘制清晰的圆头基线标记，避免数据在视觉上消失
                                if (isSelected) {
                                    drawRoundRect(
                                        base.copy(alpha = 0.22f),
                                        Offset(cx - barW / 2 - 2.5.dp.toPx(), baseline - 4.dp.toPx()),
                                        Size(barW + 5.dp.toPx(), 8.dp.toPx()),
                                        focusCorner
                                    )
                                }
                                drawLine(
                                    color = base.copy(alpha = alpha),
                                    start = Offset(cx - barW / 2, baseline),
                                    end = Offset(cx + barW / 2, baseline),
                                    strokeWidth = zeroMarkerStroke,
                                    cap = StrokeCap.Round
                                )
                            }
                            drawContext.canvas.nativeCanvas.drawText(label, labelX, size.height - textSize * .3f, paint)
                        }
                    }
                }
        )
        if (showLegend) {
            CompositionLegendRows(
                slices = slices,
                total = total,
                active = active,
                palette = palette,
                neutral = neutral,
                formatValue = formatValue,
                animatedFractions = animatedFractions,
                revealProvider = { reveal.value },
                showPercentage = allNonNegativeAndPositiveSum
            ) { index ->
                active = index.takeUnless { it == active }
                haptics()
            }
        }
    }
}

@Composable
private fun CompositionLegendRows(
    slices: List<ChartSlice>,
    total: BigDecimal,
    active: Int?,
    palette: List<Color>,
    neutral: Color,
    formatValue: (BigDecimal) -> String,
    animatedFractions: List<State<Float>>,
    revealProvider: () -> Float,
    showPercentage: Boolean,
    onToggle: (Int) -> Unit
) {
    val theme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        slices.forEachIndexed { index, slice ->
            val percent = if (showPercentage && total.signum() > 0) {
                slice.value.multiply(BigDecimal(100)).divide(total, 2, RoundingMode.HALF_UP)
            } else null
            val tone = if (slice.unrecorded) neutral else if (slice.value.signum() < 0) theme.error else palette[index]
            val selected = active == index
            val rowColor by animateColorAsState(
                if (selected) theme.surfaceContainer else Color.Transparent,
                tween(210), label = "share-row"
            )
            val trailingText = when {
                percent != null -> "${displayDecimal(percent)}%"
                slice.value.signum() < 0 -> "负值"
                slice.value.signum() == 0 -> "0"
                else -> ""
            }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).background(rowColor, MaterialTheme.shapes.small)
                    .selectable(selected = selected, role = Role.RadioButton, onClick = { onToggle(index) })
                    .semantics {
                        stateDescription = if (selected) "已选中 · ${formatValue(slice.value)}" else formatValue(slice.value)
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(Modifier.size(9.dp).background(tone, MaterialTheme.shapes.extraSmall))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(slice.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        formatValue(slice.value),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (slice.value.signum() < 0) theme.error else theme.onSurfaceVariant
                    )
                    Spacer(
                        Modifier.fillMaxWidth().height(3.dp).drawWithCache {
                            val radius = CornerRadius(size.height / 2f)
                            val track = theme.surfaceContainerHigh
                            onDrawBehind {
                                drawRoundRect(track, cornerRadius = radius)
                                val ratio = animatedFractions[index].value.coerceIn(0f, 1f) * revealProvider()
                                if (ratio > 0f) {
                                    drawRoundRect(tone, size = Size(size.width * ratio, size.height), cornerRadius = radius)
                                }
                            }
                        }
                    )
                }
                if (trailingText.isNotBlank()) {
                    Text(
                        trailingText,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (slice.value.signum() < 0) theme.error else theme.onSurface
                    )
                }
            }
        }
    }
}
