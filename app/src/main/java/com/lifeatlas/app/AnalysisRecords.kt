package com.lifeatlas.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.Serializable
import java.time.LocalDate
import java.time.YearMonth

enum class AnalysisRecordKind { ACTIVITY, NOTES, COUNT, VALUE, FIELD, UNLINKED_CASHFLOW }

data class AnalysisRecordsRequest(
    val from: LocalDate,
    val to: LocalDate,
    val kind: AnalysisRecordKind,
    val metricId: String = "",
    val label: String = "",
    val fieldId: String = "",
    val lookup: RecordFilter? = null,
    val initialOffset: Int = 0,
    val method: String = "",
    val exploration: String = "",
    val explorationCell: String = ""
) : Serializable

data class MetricAnalysisFocus(val metricId: String, val day: LocalDate, val token: String) : Serializable

internal fun JSONObject.metricAggregateRecords(label: String): AnalysisRecordsRequest? {
    if (optBoolean("derived") || optBoolean("isCompositeGroup") || s("projection").isNotBlank()) return null
    val id = s("metricId").takeIf(String::isNotBlank) ?: return null
    val from = s("from").takeIf(String::isNotBlank)?.let(LocalDate::parse) ?: return null
    val to = s("to").takeIf(String::isNotBlank)?.let(LocalDate::parse) ?: return null
    val method = s("method").takeIf(String::isNotBlank) ?: return null
    return AnalysisRecordsRequest(from, to, if (method == "COUNT") AnalysisRecordKind.COUNT else AnalysisRecordKind.VALUE,
        metricId = id, label = label, method = method)
}

internal fun AnalysisWindow.bucket(day: LocalDate, monthly: Boolean): AnalysisWindow =
    if (monthly) AnalysisWindow(maxOf(from, day.withDayOfMonth(1)), minOf(to, YearMonth.from(day).atEndOfMonth()))
    else AnalysisWindow(day, day)

internal const val AnalysisRecordsPageSize = 25

internal data class AnalysisRecordsPage(val rows: List<JSONObject>, val failed: Boolean = false)

@Composable
internal fun rememberAnalysisRecords(
    vm: AtlasModel, request: AnalysisRecordsRequest?, offset: Int, revision: Int
): AnalysisRecordsPage? {
    var result by remember(request, offset, revision) { mutableStateOf<AnalysisRecordsPage?>(null) }
    LaunchedEffect(request, offset, revision) {
        if (request == null) return@LaunchedEffect
        result = try {
            AnalysisRecordsPage(withContext(Dispatchers.IO) {
                vm.store.analysisRecords(request, offset, AnalysisRecordsPageSize + 1)
            })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            AnalysisRecordsPage(emptyList(), failed = true)
        }
    }
    return result
}

internal fun LazyListScope.analysisRecordItems(
    request: AnalysisRecordsRequest, page: AnalysisRecordsPage?, offset: Int, busy: Boolean,
    onPage: (Int) -> Unit, onEdit: (JSONObject) -> Unit
) {
    item("record-source") {
        val colors = MaterialTheme.colorScheme
        val range = request.lookup?.let { "${it.order.label} · ${it.rangeLabel()}" }
            ?: if (request.from == request.to) request.from.toString() else "${request.from} – ${request.to}"
        OutlinedCard(Modifier.fillMaxWidth().testTag("analysis-records-header")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (request.label.isNotBlank()) AtlasSectionTitle(request.label)
                Text(range, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                if (request.exploration.isNotBlank() || request.method == "UNION_DURATION") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (request.exploration.isNotBlank()) {
                            androidx.compose.material3.Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = colors.primaryContainer
                            ) {
                                Text(
                                    exploreMethodLabel(request.method),
                                    Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onPrimaryContainer
                                )
                            }
                        }
                        if (request.method == "UNION_DURATION") {
                            androidx.compose.material3.Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = colors.tertiaryContainer
                            ) {
                                Text(
                                    "重叠时段合并计算",
                                    Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onTertiaryContainer
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    val rows = page?.rows.orEmpty().take(AnalysisRecordsPageSize)
    if (rows.isEmpty()) item("record-source-status") {
        when {
            page == null -> AtlasOrbitalProgressBar()
            page.failed -> AtlasEmptyState("暂时读不到原始记录", "可以返回图表重新打开。", AtlasSymbol.Entry)
            request.exploration.isNotBlank() -> AtlasEmptyState("当前统计没有可核对的记录", "", AtlasSymbol.Entry)
            else -> AtlasEmptyState("这个范围内没有已保存的记录", "", AtlasSymbol.Entry)
        }
    }
    items(rows, key = { (if (it.isTimelineNote()) "note:" else "fact:") + it.s("id") }) { row ->
        OutlinedCard(Modifier.fillMaxWidth()) {
            Box(Modifier.padding(horizontal = 10.dp, vertical = 2.dp)) {
                if (row.isTimelineNote()) {
                    SourceNoteRow(row) { onEdit(row) }
                } else {
                    EventChildRow(row, details = analysisInputLabels(row)) {
                        onEdit(row)
                    }
                }
            }
        }
    }
    val hasMore = (page?.rows?.size ?: 0) > AnalysisRecordsPageSize
    if (offset > 0 || hasMore) item("record-source-pages") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            AtlasIconButton(AtlasSymbol.Back, "上一页记录", { onPage((offset - AnalysisRecordsPageSize).coerceAtLeast(0)) },
                enabled = offset > 0 && !busy)
            Text("第 ${offset / AnalysisRecordsPageSize + 1} 页", style = MaterialTheme.typography.labelLarge)
            AtlasIconButton(AtlasSymbol.Next, "下一页记录", { onPage(offset + AnalysisRecordsPageSize) },
                enabled = hasMore && !busy)
        }
    }
}

internal fun analysisInputLabels(row: JSONObject): List<String> =
    row.optJSONArray("analysis_inputs")?.objects().orEmpty().map { analysisInputLabel(it, row) }

private fun analysisInputLabel(input: JSONObject, row: JSONObject): String {
    val amount = analysisMeasurement(input.getString("value").toBigDecimal(), input.s("unit"))
    val field = input.s("fieldLabel").takeIf(String::isNotBlank)
    val side = input.optInt("comparisonSide").takeIf { it > 0 }?.let { "对照项 $it" }
    val weight = input.s("weight").takeIf(String::isNotBlank)?.let { "权重 $it" }
    val slices = input.getJSONArray("slices").objects()
    val dates = slices.map { it.getString("date") }
    val period = if (slices.size == 1) {
        val slice = slices.single()
        val start = slice.s("startAt")
        val end = slice.s("endAt")
        if (start.isNotBlank() && (start != row.s("start_at") || end != row.s("end_at"))) {
            "${formatInstant(start, input.s("zone"))}–${formatInstant(end, input.s("zone"))}"
        } else dates.single().takeIf { it != row.s("local_date") }
    } else {
        if (dates.size > 3) "${dates.size} 个日期" else dates.joinToString("、")
    }
    val value = if (input.s("method") == "UNION_DURATION") "纳入时段 $amount（重叠合并）" else "纳入统计 $amount"
    return listOfNotNull(side, field, value, weight, period).joinToString(" · ")
}

@Composable
private fun SourceNoteRow(row: JSONObject, onEdit: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onEdit)
        .padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        AtlasGlyph(AtlasSymbol.Entry, colors.onSurfaceVariant, size = 19.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(eventTitle("text", row.s("raw_input"), "文字事件"), style = MaterialTheme.typography.titleSmall,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            Text(timelineTime(row, includeDate = true).ifBlank { row.s("local_date") },
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        AtlasGlyph(AtlasSymbol.Pencil, colors.onSurfaceVariant, size = 18.dp)
    }
}
