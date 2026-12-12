package com.lifeatlas.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.time.LocalDate

@Composable
internal fun ChatAnalysisCard(analysis: JSONObject, onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    val charts = remember(analysis) { studyCharts(analysis) }
    var selected by rememberSaveable(analysis.s("title"), analysis.s("from"), analysis.s("to")) { mutableIntStateOf(0) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    val range = if (analysis.s("from") == analysis.s("to")) analysis.s("from")
        else "${analysis.s("from")} – ${analysis.s("to")}"
    OutlinedCard(Modifier.fillMaxWidth().atlasEntrance(key = analysis.s("title") + range)) {
        val tokens = LocalAtlasTokens.current
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AtlasIconBadge(
                    symbol = AtlasSymbol.Analysis,
                    tint = colors.primary,
                    containerColor = colors.primaryContainer,
                    size = 42.dp,
                    iconSize = 21.dp
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(analysis.s("title", "记录分析"), style = MaterialTheme.typography.titleLarge)
                    Text(range, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            val activeIndex = selected.coerceIn(0, (charts.size - 1).coerceAtLeast(0))
            if (charts.size > 1) {
                val selectedChart = charts.getOrNull(activeIndex) ?: charts.first()
                AtlasControl(selectedChart.s("title"), AtlasSymbol.Filter, onClick = { choosing = true })
                if (choosing) ChoiceDialog("查看图表", charts.mapIndexed { i, chart -> i.toString() to chart.s("title") },
                    activeIndex.toString(), onDismiss = { choosing = false }) {
                    selected = it.toInt()
                    choosing = false
                }
            }
            AnimatedContent(
                targetState = activeIndex, label = "chat-analysis-chart",
                transitionSpec = { fadeIn(tween(240)) togetherWith fadeOut(tween(115)) }
            ) { index ->
                charts.getOrNull(index)?.let { chart ->
                    val showOwnRange = charts.size > 1 &&
                        (chart.s("from") != analysis.s("from") || chart.s("to") != analysis.s("to"))
                    ChatAnalysisChart(chart, onOpenRecords, showOwnRange = showOwnRange)
                }
            }
            val source = analysis.optJSONObject("scope")
            if (onOpenRecords != null && source?.s("previousRecordDay")?.isNotBlank() == true) {
                val ids = source.optJSONArray("metricIds")
                val metricId = ids?.takeIf { it.length() == 1 }?.getString(0)
                TextButton(onClick = {
                    val until = LocalDate.parse(analysis.s("from")).minusDays(1)
                    onOpenRecords(RecordFilter(metricId = metricId, to = until.toString()).recordsRequest("更早记录"))
                }) {
                    AtlasGlyph(AtlasSymbol.History, size = 16.dp)
                    Spacer(Modifier.width(6.dp))
                    Text("查看更早记录")
                }
            }
            val observation = analysis.s("observation").takeUnless {
                charts.isNotEmpty() && charts.all { it.optBoolean("accountComposition") }
            }.orEmpty()
            val advice = analysis.s("advice")
            if (observation.isNotBlank() || advice.isNotBlank()) {
                HorizontalDivider(color = colors.outlineVariant)
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (observation.isNotBlank()) Text(observation, style = MaterialTheme.typography.bodyMedium)
                        if (advice.isNotBlank()) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .background(
                                        androidx.compose.ui.graphics.Brush.horizontalGradient(
                                            listOf(colors.primaryContainer.copy(alpha = 0.65f), tokens.dawnGlow.copy(alpha = 0.14f))
                                        ),
                                        MaterialTheme.shapes.medium
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    AtlasGlyph(AtlasSymbol.Ai, colors.primary, size = 15.dp, accentFill = true)
                                    Text("可以试试", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                                }
                                Text(advice, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatAnalysisChart(
    chart: JSONObject,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?,
    showOwnRange: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val unit = chart.s("unit")
    val digits = chart.optInt("decimals", -1).takeIf { it in 0..8 }
    val style = normalizeChartStyle(chart.s("style", "line"))
    val monthly = chart.optBoolean("monthly")
    val slices = remember(chart) { chart.optJSONArray("slices")?.objects().orEmpty().mapNotNull { entry ->
        entry.s("value").toBigDecimalOrNull()?.let { ChartSlice(entry.s("name"), it) }
    } }
    val points = remember(chart) { chart.optJSONArray("points")?.objects().orEmpty() }
    val from = LocalDate.parse(chart.s("from"))
    val to = LocalDate.parse(chart.s("to"))
    val kind = runCatching { AnalysisRecordKind.valueOf(chart.s("source")) }.getOrNull()
    val samples = chart.optInt("samples")
    val missing = chart.optLong("missing")
    val title = chart.s("title")
    var sliceStyle by rememberSaveable(title, chart.s("from"), chart.s("to"), style) {
        mutableStateOf(resolvedChartStyle(style, listOf("ring", "bar")))
    }
    val figure = chart.s("value").toBigDecimalOrNull()?.let {
        if (slices.isNotEmpty() && unit == "秒") formatDuration(it)
        else analysisMeasurement(it, chart.s("summaryUnit", unit), digits)
    }
    val detail = when {
        samples > 0 -> if (monthly) "$samples 个月有记录" else "$samples 天有记录"
        chart.optLong("records") > 0 -> "${chart.optLong("records")} 条记录"
        else -> ""
    }
    fun open(bucket: AnalysisWindow) {
        if (kind != null) onOpenRecords?.invoke(AnalysisRecordsRequest(bucket.from, bucket.to, kind,
            chart.s("metricId"), title, chart.s("fieldId"), method = chart.s("recordMethod")))
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (showOwnRange && !chart.optBoolean("accountComposition")) {
            val ownRange = if (from == to) from.toString() else "$from – $to"
            Text(ownRange, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (figure != null && slices.isEmpty() && !chart.optBoolean("accountComposition")) AnalysisHighlight(
            chart.s("summary"), figure,
            listOfNotNull(detail.takeIf(String::isNotBlank), "$missing 条待补数值".takeIf { missing > 0 }).joinToString(" · "),
            colors.primary
        )
        chart.optJSONArray("calculationSources")?.objects()?.let { CalculationSources(it, onOpenRecords) }
        chart.optJSONObject("cash")?.let { money ->
            val actual = listOf("收入" to "income", "支出" to "expense").mapNotNull { (label, key) ->
                money.s(key).toBigDecimalOrNull()?.let { "$label ${analysisMeasurement(it, unit, digits)}" }
            }
            if (actual.isNotEmpty()) Text(actual.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
        }
        when {
            chart.optBoolean("accountComposition") -> {
                if (chart.optBoolean("allowsShares")) {
                    ChartStyleTabs(sliceStyle, supported = listOf("ring", "bar")) { sliceStyle = it }
                }
                AccountCompositionContent(chart, sliceStyle, digits = digits ?: 2)
            }
            slices.isNotEmpty() -> {
                if (kind == AnalysisRecordKind.FIELD && onOpenRecords != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        AtlasIconButton(AtlasSymbol.Entry, "查看原始记录", { open(AnalysisWindow(from, to)) })
                    }
                }
                val targetDate = chart.s("targetDate")
                if (targetDate.isNotBlank()) {
                    Text("按 $targetDate 构成", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                ChartStyleTabs(sliceStyle, supported = listOf("ring", "bar")) { sliceStyle = it }
                CompositionChart(
                    slices, sliceStyle,
                    { if (unit == "秒") formatDuration(it) else analysisMeasurement(it, unit, digits) },
                    summary = chart.s("summary").ifBlank { "总额" },
                    totalOverride = chart.s("value").toBigDecimalOrNull()
                )
            }
            samples > 0 -> Trend(points, unit, style, breakAtMissing = true, from = from, to = to,
                monthly = monthly, decimals = digits, showStatistics = true, onOpenRecords = if (kind == null || onOpenRecords == null) null
                    else { day -> open(AnalysisWindow(from, to).bucket(day, monthly)) })
            figure == null -> Text(chart.s("reason").ifBlank { "这段时间还没有可绘制的数据。" }, style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant)
        }
    }
}
