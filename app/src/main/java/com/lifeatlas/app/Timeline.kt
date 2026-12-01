package com.lifeatlas.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val shortDate = DateTimeFormatter.ofPattern("M 月 d 日")
private val timeOnly = DateTimeFormatter.ofPattern("HH:mm")
private val datedTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

fun LazyListScope.timelineItems(
    vm: AtlasModel, state: AtlasState, onFact: (JSONObject) -> Unit,
    onEvent: (JSONObject) -> Unit, onRecord: () -> Unit,
    expandedId: String?, onExpand: (String?) -> Unit, onAnalyze: (String) -> Unit, onAdd: (String) -> Unit,
    onDeleteFact: ((JSONObject) -> Unit)? = null,
    onDeleteEvent: ((String, String) -> Unit)? = null,
    onPreviewImage: (String) -> Unit = {},
    onUpdateMediaCaption: ((String, Int, String) -> Unit)? = null,
    photoWallMode: Boolean = false,
    onTogglePhotoWall: ((Boolean) -> Unit)? = null,
    photoWallEntries: List<PhotoWallEntry>? = null,
    onFocusPhoto: ((PhotoWallEntry) -> Unit)? = null
) {
    item("timeline-filter") {
        TimelineFilter(vm, state, photoWallMode = photoWallMode, onTogglePhotoWall = onTogglePhotoWall)
    }
    if (photoWallMode) {
        if (onFocusPhoto != null) {
            timelinePhotoWallLazyItems(
                entries = photoWallEntries,
                onFocusPhoto = onFocusPhoto
            )
        } else {
            item("timeline-photo-wall") {
                TimelinePhotoWallSection(
                    vm = vm,
                    revision = state.revision,
                    onPreviewImage = onPreviewImage,
                    onOpenEvent = { eventId ->
                        onTogglePhotoWall?.invoke(false)
                        onExpand(eventId)
                    }
                )
            }
        }
        return
    }
    val rows = state.timeline.take(50)
    val today = LocalDate.now()
    rows.forEachIndexed { index, row ->
        val date = row.s("timeline_day")
        val eventId = row.s("linked_event_id", row.s("id"))
        if (index == 0 || rows[index - 1].s("timeline_day") != date) {
            item("day-$date") {
                val day = runCatching { LocalDate.parse(date) }.getOrNull()
                val title = when (day) {
                    today -> "今天"
                    today.minusDays(1) -> "昨天"
                    null -> "日期未指定"
                    else -> if (day.year == today.year) day.format(shortDate) else date
                }
                val supplementaryDate = day?.takeIf { it == today || it == today.minusDays(1) }?.format(shortDate)
                TimelineDay(title, supplementaryDate, isToday = day == today)
            }
        }
        val firstForDay = index == 0 || rows[index - 1].s("timeline_day") != date
        val lastForDay = rows.getOrNull(index + 1)?.s("timeline_day") != date
        item("event-$eventId") {
            TimelineEvent(
                row, vm, state.revision, state.historyOrder, firstForDay, lastForDay, expandedId == eventId,
                onExpand = { onExpand(if (expandedId == eventId) null else eventId) },
                onFact = onFact, onEvent = onEvent, onAnalyze = { onAnalyze(eventId) }, onAdd = { onAdd(eventId) },
                onDeleteFact = onDeleteFact,
                onDeleteEvent = onDeleteEvent?.let { fn -> { scope -> fn(eventId, scope) } },
                onPreviewImage = onPreviewImage,
                onUpdateMediaCaption = onUpdateMediaCaption
            )
        }
    }
    if (rows.isEmpty() && state.revision > 0) item("timeline-empty") {
        val filtered = state.historyMetric.isNotBlank() || state.historyFrom.isNotBlank() ||
            state.historyTo.isNotBlank() || state.historyQuery.isNotBlank()
        Box(Modifier.padding(top = 12.dp)) {
            when {
                state.historyOffset > 0 -> AtlasEmptyState("已经到最早的记录", "返回上一页查看较新的记录。", AtlasSymbol.History)
                filtered -> AtlasEmptyState("这个范围没有记录", "可以换一个关键词、指标或日期范围。", AtlasSymbol.Filter) {
                    TextButton(enabled = !state.busy, onClick = { vm.history(null, "", "", 0, query = "") }) { Text("清除筛选") }
                }
                else -> AtlasEmptyState("还没有记录", "记下第一件事，就会出现在这里。", AtlasSymbol.History) {
                    TextButton(onClick = onRecord) { Text("新增记录") }
                }
            }
        }
    }
    if (state.historyOffset > 0 || state.timeline.size > 50) item("timeline-pages") {
        Box(Modifier.padding(top = 16.dp)) {
            ActionRow {
                if (state.historyOffset > 0) OutlinedButton(enabled = !state.busy, onClick = {
                    vm.history(state.historyMetric.ifBlank { null }, state.historyFrom, state.historyTo, state.historyOffset - 50, query = state.historyQuery)
                }) { Text("较新记录") }
                if (state.timeline.size > 50) OutlinedButton(enabled = !state.busy, onClick = {
                    vm.history(state.historyMetric.ifBlank { null }, state.historyFrom, state.historyTo, state.historyOffset + 50, query = state.historyQuery)
                }) { Text("较早记录") }
            }
        }
    }
}

@Composable
private fun TimelineDay(title: String, date: String?, isToday: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 20.dp, bottom = 10.dp)
            .semantics { heading() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 晨曦星轨时间节点标记
        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .size(16.dp)
                    .background(
                        if (isToday) tokens.dawnGlow.copy(alpha = 0.34f) else colors.primary.copy(alpha = 0.14f),
                        CircleShape
                    )
            )
            Box(
                Modifier
                    .size(7.dp)
                    .background(if (isToday) colors.primary else tokens.irisAccent, CircleShape)
            )
        }
        Text(
            title,
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            color = if (isToday) colors.primary else colors.onSurface
        )
        date?.let {
            androidx.compose.material3.Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = colors.primaryContainer.copy(alpha = 0.72f)
            ) {
                Text(
                    it,
                    Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onPrimaryContainer
                )
            }
        }
    }
}

@Composable
private fun TimelineFilter(
    vm: AtlasModel,
    state: AtlasState,
    photoWallMode: Boolean = false,
    onTogglePhotoWall: ((Boolean) -> Unit)? = null
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val filtered = state.historyMetric.isNotBlank() || state.historyFrom.isNotBlank() ||
        state.historyTo.isNotBlank() || state.historyQuery.isNotBlank()
    val title = state.objects.firstOrNull { it.s("id") == state.historyMetric }?.s("title")
        ?: if (state.historyMetric.isNotBlank()) "所选指标"
        else if (state.historyQuery.isNotBlank()) "含「${state.historyQuery}」"
        else "全部记录"
    val range = listOfNotNull(
        state.historyQuery.takeIf { it.isNotBlank() && state.historyMetric.isNotBlank() }?.let { "含「$it」" },
        when {
            state.historyFrom.isNotBlank() && state.historyTo.isNotBlank() -> "${state.historyFrom} 至 ${state.historyTo}"
            state.historyFrom.isNotBlank() -> "${state.historyFrom} 起"
            state.historyTo.isNotBlank() -> "截至 ${state.historyTo}"
            else -> null
        }
    ).joinToString(" · ")
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onTogglePhotoWall != null) {
            AtlasPeriodTabs(
                options = listOf("星轨时间轴", "照片墙"),
                selected = if (photoWallMode) "照片墙" else "星轨时间轴",
                onSelect = { onTogglePhotoWall(it == "照片墙") },
                symbols = mapOf("星轨时间轴" to AtlasSymbol.History, "照片墙" to AtlasSymbol.Photo)
            )
        }
        if (!photoWallMode) {
            val tokens = LocalAtlasTokens.current
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = colors.surfaceContainerLow,
                    border = BorderStroke(1.dp, tokens.controlBorder)
                ) {
                    Row(Modifier.padding(3.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        TimelineOrder.entries.forEach { order ->
                            val selected = state.historyOrder == order
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = if (selected) colors.surface else androidx.compose.ui.graphics.Color.Transparent,
                                border = if (selected) BorderStroke(1.dp, tokens.controlBorder) else null,
                                modifier = Modifier
                                    .heightIn(min = 38.dp)
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable(enabled = !state.busy, role = Role.Tab) {
                                        if (order != state.historyOrder) {
                                            vm.history(state.historyMetric.ifBlank { null }, state.historyFrom, state.historyTo, 0, order)
                                        }
                                    }
                            ) {
                                Box(Modifier.padding(horizontal = 11.dp, vertical = 7.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        order.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (selected) colors.primary else colors.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                        .clip(MaterialTheme.shapes.medium)
                        .clickable(enabled = !state.busy, role = Role.Button) { open = true },
                    shape = MaterialTheme.shapes.medium,
                    color = if (filtered) colors.primaryContainer.copy(alpha = 0.55f) else colors.surfaceContainerLow,
                    border = BorderStroke(1.dp, if (filtered) colors.primary.copy(alpha = 0.45f) else tokens.controlBorder)
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (filtered) Box(Modifier.size(7.dp).background(colors.primary, CircleShape))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                title,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (filtered) colors.primary else colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (range.isNotBlank()) Text(
                                range,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        AtlasGlyph(AtlasSymbol.Filter, if (filtered) colors.primary else colors.onSurfaceVariant, size = 16.dp, contentDescription = "筛选记录")
                    }
                }
            }
        }
    }

    if (open) {
        var metric by rememberSaveable { mutableStateOf(state.historyMetric) }
        var from by rememberSaveable { mutableStateOf(state.historyFrom) }
        var to by rememberSaveable { mutableStateOf(state.historyTo) }
        var keyword by rememberSaveable { mutableStateOf(state.historyQuery) }
        val valid = from.isBlank() || to.isBlank() || from <= to
        AlertDialog(
            onDismissRequest = { open = false },
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            title = { Text("筛选记录") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = keyword,
                        onValueChange = { keyword = it },
                        label = { Text("关键词（备注 / 原话 / 名称）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("timeline-keyword-input"),
                        trailingIcon = {
                            if (keyword.isNotBlank()) {
                                AtlasIconButton(AtlasSymbol.Close, "清空关键词", { keyword = "" })
                            }
                        }
                    )
                    val metrics = state.objects.filter { it.s("type") == "METRIC" }.map { it.s("id") to it.s("title") }
                    Pick("指标", listOf("" to "全部指标") + metrics, metric) { metric = it }
                    FilterDate("开始日期", from) { from = it }
                    FilterDate("结束日期", to) { to = it }
                    if (!valid) Text("开始日期不能晚于结束日期。", color = colors.error)
                    if (filtered || metric.isNotBlank() || from.isNotBlank() || to.isNotBlank() || keyword.isNotBlank()) {
                        TextButton(onClick = {
                            if (filtered) {
                                vm.history(null, "", "", 0, query = "")
                                open = false
                            } else {
                                metric = ""
                                from = ""
                                to = ""
                                keyword = ""
                            }
                        }) { Text("清除筛选") }
                    }
                }
            },
            confirmButton = {
                Button(enabled = valid, onClick = {
                    vm.history(metric.ifBlank { null }, from, to, 0, query = keyword.trim())
                    open = false
                }) { Text("应用") }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun FilterDate(label: String, date: String, onSelect: (String) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        AtlasControl(
            "$label · ${date.ifBlank { "不限" }}",
            AtlasSymbol.Calendar,
            onClick = { picking = true },
            modifier = Modifier.weight(1f)
        )
        if (date.isNotBlank()) AtlasIconButton(AtlasSymbol.Close, "清除$label", { onSelect("") })
    }
    if (picking) {
        val initial = runCatching { LocalDate.parse(date) }.getOrDefault(LocalDate.now())
        DayChoiceDialog(
            selectedDate = initial,
            onDismiss = { picking = false },
            onSelect = { picked ->
                picking = false
                onSelect(picked.toString())
            }
        )
    }
}

internal fun JSONObject.isTimelineNote() = optInt("is_note") == 1 || s("source") == "text" && !has("metric_id")

internal fun eventTitle(source: String, text: String, fallback: String, grouped: Boolean = false): String {
    val compactText = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    if (source in setOf("text", "group") && compactText.isNotBlank()) return compactText
    if (grouped && compactText.isNotBlank() &&
        !compactText.startsWith("{") && !compactText.startsWith("/")) return compactText
    return fallback
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimelineEvent(
    row: JSONObject, vm: AtlasModel, revision: Int, order: TimelineOrder, firstForDay: Boolean, lastForDay: Boolean, expanded: Boolean,
    onExpand: () -> Unit, onFact: (JSONObject) -> Unit, onEvent: (JSONObject) -> Unit,
    onAnalyze: () -> Unit, onAdd: () -> Unit,
    onDeleteFact: ((JSONObject) -> Unit)? = null,
    onDeleteEvent: ((String) -> Unit)? = null,
    onPreviewImage: (String) -> Unit = {},
    onUpdateMediaCaption: ((String, Int, String) -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val haptics = rememberAtlasHaptics()
    val note = row.isTimelineNote()
    val eventId = row.s("linked_event_id", row.s("id"))
    val count = row.optInt("linked_count")
    val mediaCount = row.optInt("media_count")
    val mediaSummary = row.s("media_summary")
    val grouped = count > 1 || row.s("event_source") == "group" || note && count > 0
    val title = remember(row, note, grouped) {
        val fallback = if (note) "文字记录" else recordTitle(row)
        if (note || grouped) eventTitle(row.s("event_source"), row.s("note"), fallback, grouped) else fallback
    }
    val displayValue = remember(row, grouped, note) {
        if (!grouped && !note) recordDisplayValue(row) else ""
    }
    val time = remember(row, order) { if (order == TimelineOrder.ENTRY) entryTime(row) else timelineTime(row) }
    val visual = remember(row, grouped) { resolveRecordRowSemanticVisual(row, grouped) }
    val details = remember(visual.categoryLabel, grouped, note, time, count, mediaCount, mediaSummary) {
        listOfNotNull(
            visual.categoryLabel.takeIf { it.isNotBlank() && !grouped && !note },
            time.takeIf(String::isNotBlank),
            if (grouped) "$count 条关联记录" else null,
            if (mediaCount > 0) "${mediaCount} 张照片" else null,
            mediaSummary.takeIf(String::isNotBlank)
        ).joinToString(" · ")
    }
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = AtlasSprings.SnappyFloat,
        label = "event-expand"
    )
    var pendingDeleteFact by remember(eventId, revision) { mutableStateOf<JSONObject?>(null) }
    var pendingDeleteScope by remember(eventId, revision) { mutableStateOf<String?>(null) }
    var pendingDeleteCount by remember(eventId, revision) { mutableStateOf(0) }
    var editingMedia by remember(eventId, revision) { mutableStateOf<JSONObject?>(null) }
    var mediaCaptionDraft by remember(editingMedia) { mutableStateOf(editingMedia?.s("caption").orEmpty()) }
    val interactionSource = remember { MutableInteractionSource() }

    val railPrimary = colors.primary
    val railDawn = tokens.dawnGlow
    val railIris = tokens.irisAccent
    var headerCenterY by remember { mutableFloatStateOf(-1f) }

    Box(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                val railX = 8.dp.toPx()
                val dotY = (if (headerCenterY > 0f) headerCenterY else 30.dp.toPx()).coerceIn(12.dp.toPx(), size.height)
                val lineStroke = 1.6.dp.toPx()
                val railColor = railPrimary.copy(alpha = 0.28f)
                if (!firstForDay && dotY > 0f) {
                    drawLine(
                        color = railColor,
                        start = Offset(railX, 0f),
                        end = Offset(railX, dotY),
                        strokeWidth = lineStroke,
                        cap = StrokeCap.Butt
                    )
                }
                if (!lastForDay && size.height > dotY) {
                    drawLine(
                        color = railColor,
                        start = Offset(railX, dotY),
                        end = Offset(railX, size.height),
                        strokeWidth = lineStroke,
                        cap = StrokeCap.Butt
                    )
                }
                if (expanded) {
                    drawCircle(railDawn.copy(alpha = 0.34f), radius = 7.5.dp.toPx(), center = Offset(railX, dotY))
                }
                drawCircle(
                    color = if (expanded) railPrimary else railIris.copy(alpha = 0.80f),
                    radius = (if (expanded) 4.5f else 3.25f).dp.toPx(),
                    center = Offset(railX, dotY)
                )
            }
            .padding(start = 26.dp, bottom = if (lastForDay) 4.dp else 8.dp)
            .testTag("timeline-item")
    ) {
        val canSwipeDelete = (!grouped && !note && onDeleteFact != null) || (onDeleteEvent != null)
        val swipeState = rememberSwipeToDismissBoxState(
            confirmValueChange = { value ->
                when (value) {
                    SwipeToDismissBoxValue.StartToEnd -> {
                        haptics()
                        when {
                            grouped -> onExpand()
                            note -> onEvent(row)
                            else -> onFact(row)
                        }
                        false
                    }
                    SwipeToDismissBoxValue.EndToStart -> {
                        haptics()
                        when {
                            grouped -> {
                                pendingDeleteCount = count.coerceAtLeast(1)
                                pendingDeleteScope = "wholeEvent"
                            }
                            note -> onDeleteEvent?.invoke("noteOnly")
                            else -> onDeleteFact?.invoke(row)
                        }
                        false
                    }
                    SwipeToDismissBoxValue.Settled -> true
                }
            },
            positionalThreshold = { totalDistance -> totalDistance * 0.36f }
        )
        // 右侧通透事件卡片（未展开时支持单手右滑编辑 / 左滑删除并支持底部撤销）
        SwipeToDismissBox(
            state = swipeState,
            enableDismissFromStartToEnd = !expanded,
            enableDismissFromEndToStart = !expanded && canSwipeDelete,
            backgroundContent = {
                val dir = swipeState.dismissDirection
                val isEdit = dir == SwipeToDismissBoxValue.StartToEnd
                val isDelete = dir == SwipeToDismissBoxValue.EndToStart
                val bgColor = when {
                    isEdit -> colors.primaryContainer.copy(alpha = 0.85f)
                    isDelete -> colors.errorContainer.copy(alpha = 0.88f)
                    else -> androidx.compose.ui.graphics.Color.Transparent
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .clip(MaterialTheme.shapes.medium)
                        .background(bgColor)
                        .padding(horizontal = 18.dp),
                    contentAlignment = if (isEdit) Alignment.CenterStart else Alignment.CenterEnd
                ) {
                    if (isEdit) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            AtlasGlyph(AtlasSymbol.Pencil, colors.onPrimaryContainer, size = 16.dp)
                            Text(
                                if (grouped) "展开" else "编辑",
                                style = MaterialTheme.typography.labelLarge,
                                color = colors.onPrimaryContainer
                            )
                        }
                    } else if (isDelete) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                if (grouped) "删除整组" else "删除",
                                style = MaterialTheme.typography.labelLarge,
                                color = colors.onErrorContainer
                            )
                            AtlasGlyph(AtlasSymbol.Delete, colors.onErrorContainer, size = 16.dp)
                        }
                    }
                }
            }
        ) {
            OutlinedCard(
                Modifier
                    .fillMaxWidth()
                    .atlasPressScale(interactionSource, pressedScale = 0.985f)
            ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 60.dp)
                        .onSizeChanged { headerCenterY = it.height / 2f }
                        .clickable(
                            interactionSource = interactionSource,
                            indication = LocalIndication.current,
                            role = Role.Button,
                            onClick = {
                                haptics()
                                onExpand()
                            }
                        )
                        .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val flowDirection = remember(row, grouped, note) {
                        if (grouped || note) RecordFlowDirection.NEUTRAL else resolveRecordFlowDirection(row)
                    }
                    val flowColor = semanticFlowColor(flowDirection, tokens, colors)
                    if (visual.symbol != null) {
                        val badgeTint = when (visual.symbol) {
                            AtlasSymbol.Income, AtlasSymbol.Expense, AtlasSymbol.Swap -> flowColor
                            AtlasSymbol.Change -> colors.tertiary
                            AtlasSymbol.Duration -> tokens.chartPalette.getOrElse(2) { colors.primary }
                            else -> colors.primary
                        }
                        AtlasIconBadge(
                            symbol = visual.symbol,
                            tint = badgeTint,
                            containerColor = badgeTint.copy(alpha = 0.12f),
                            size = 34.dp,
                            iconSize = 17.dp,
                            contentDescription = "${visual.contentDescription}：$title"
                        )
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (details.isNotBlank()) Text(details, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    if (!grouped && !note) {
                        Text(
                            displayValue,
                            Modifier.widthIn(max = 112.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = flowColor,
                            textAlign = TextAlign.End
                        )
                    }
                    Box(Modifier.rotate(rotation)) { AtlasGlyph(AtlasSymbol.Down, colors.onSurfaceVariant, size = 16.dp) }
                }

                AnimatedVisibility(
                    visible = expanded,
                    enter = expandVertically(AtlasSprings.FluidIntSize) + fadeIn(),
                    exit = shrinkVertically(AtlasSprings.FluidIntSize) + fadeOut()
                ) {
                    val bundle by produceState<EventBundle?>(null, eventId, revision) {
                        value = withContext(Dispatchers.IO) { vm.store.eventBundle(eventId) }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 10.dp, end = 10.dp, bottom = 10.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(colors.surfaceContainerLow)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val opened = bundle
                        if (opened == null) {
                            if (!note) EventChildRow(
                                row,
                                showEntryTime = order == TimelineOrder.ENTRY,
                                onEdit = { onFact(row) },
                                onDelete = onDeleteFact?.let { { pendingDeleteFact = row } }
                            )
                            else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { onEvent(row) }) { Text("修改文字") }
                                if (onDeleteEvent != null) {
                                    TextButton(
                                        onClick = { pendingDeleteScope = "noteOnly"; pendingDeleteCount = 0 },
                                        colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                                    ) { Text("删除文字") }
                                }
                            }
                        } else {
                            if (note) {
                                val actual = timelineTime(row, includeDate = true).ifBlank { row.s("local_date") }
                                if (order == TimelineOrder.ENTRY && actual.isNotBlank()) {
                                    Text(
                                        "发生于 $actual",
                                        Modifier.padding(horizontal = 4.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(onClick = { onEvent(opened.event) }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                                        Text("修改文字")
                                    }
                                    if (onDeleteEvent != null) {
                                        TextButton(
                                            onClick = { pendingDeleteScope = "noteOnly"; pendingDeleteCount = opened.records.size },
                                            contentPadding = PaddingValues(horizontal = 4.dp),
                                            colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                                        ) {
                                            Text(if (opened.records.isNotEmpty()) "只删文字" else "删除文字")
                                        }
                                    }
                                }
                            }
                            if (opened.media.isNotEmpty()) {
                                EventMediaGallery(
                                    media = opened.media,
                                    onPreviewImage = onPreviewImage,
                                    onEditCaption = onUpdateMediaCaption?.let { { m -> editingMedia = m } }
                                )
                            }
                            opened.records.forEachIndexed { index, fact ->
                                if (index > 0) HorizontalDivider(color = colors.outlineVariant)
                                EventChildRow(
                                    fact,
                                    showEntryTime = order == TimelineOrder.ENTRY,
                                    onEdit = { onFact(fact) },
                                    onDelete = onDeleteFact?.let { { pendingDeleteFact = fact } }
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (onDeleteEvent != null && opened.records.size > 1) {
                                    TextButton(
                                        onClick = { pendingDeleteScope = "wholeEvent"; pendingDeleteCount = opened.records.size },
                                        contentPadding = PaddingValues(horizontal = 4.dp),
                                        colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                                    ) {
                                        Text("删除整组（${opened.records.size} 条）")
                                    }
                                } else {
                                    Spacer(Modifier.width(1.dp))
                                }
                                ActionRow {
                                    AtlasIconButton(AtlasSymbol.Plus, "添加关联记录", onAdd)
                                    if (opened.records.isNotEmpty() || note) {
                                        AtlasIconButton(AtlasSymbol.Analysis, "查看分析", onAnalyze)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        }
    }

    pendingDeleteFact?.let { fact ->
        val fields = remember(fact) { runCatching { JSONObject(fact.s("fields_json", "{}")) }.getOrNull() }
        val hasLinkedLeg = fields != null && (
            fields.s("_linkedAccountRecordId").isNotBlank() ||
                fields.s("_linkedCategoryRecordId").isNotBlank() ||
                fields.s("flow") == "transfer"
            )
        val factTitle = "${recordTitle(fact)}（${recordDisplayValue(fact)}）"
        val hint = if (hasLinkedLeg) "确定删除「$factTitle」吗？对应关联账户流水或转账腿会同步撤销/删除，事件内其它独立记录会保留。"
        else "确定删除「$factTitle」吗？事件内其它记录不受影响，可在删除后立即撤销。"
        AlertDialog(
            onDismissRequest = { pendingDeleteFact = null },
            shape = MaterialTheme.shapes.large,
            title = { Text("删除记录") },
            text = { Text(hint) },
            confirmButton = {
                TextButton(
                    onClick = { val target = fact; pendingDeleteFact = null; onDeleteFact?.invoke(target) },
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                ) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteFact = null }) { Text("取消") } }
        )
    }
    pendingDeleteScope?.let { scope ->
        val titleText = if (scope == "wholeEvent") "删除整组记录" else "删除文字记录"
        val msgText = when {
            scope == "wholeEvent" -> "确定删除该事件下的全部 $pendingDeleteCount 条记录${if (note) "及文字说明" else ""}吗？删除后可立即撤销。"
            pendingDeleteCount > 0 -> "仅删除文字说明，保留已关联的 $pendingDeleteCount 条记录。删除后可立即撤销。"
            else -> "确定要删除这条文字记录吗？删除后可立即撤销。"
        }
        AlertDialog(
            onDismissRequest = { pendingDeleteScope = null },
            shape = MaterialTheme.shapes.large,
            title = { Text(titleText) },
            text = { Text(msgText) },
            confirmButton = {
                TextButton(
                    onClick = { val targetScope = scope; pendingDeleteScope = null; onDeleteEvent?.invoke(targetScope) },
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                ) { Text(if (scope == "wholeEvent") "删除整组" else "删除") }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteScope = null }) { Text("取消") } }
        )
    }
    editingMedia?.let { mediaItem ->
        val slot = mediaItem.optInt("slot_index", 1)
        AlertDialog(
            onDismissRequest = { editingMedia = null },
            shape = MaterialTheme.shapes.large,
            title = { Text("第 ${slot} 张照片说明") },
            text = {
                OutlinedTextField(
                    value = mediaCaptionDraft,
                    onValueChange = { mediaCaptionDraft = it },
                    label = { Text("说明") },
                    placeholder = { Text("例如：去看展的") },
                    singleLine = false,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = mediaCaptionDraft.trim().isNotBlank(),
                    onClick = {
                        val captionText = mediaCaptionDraft.trim()
                        editingMedia = null
                        onUpdateMediaCaption?.invoke(eventId, slot, captionText)
                    }
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editingMedia = null }) { Text("取消") }
            }
        )
    }
}

@Composable
internal fun EventChildRow(
    row: JSONObject,
    showEntryTime: Boolean = false,
    onDelete: (() -> Unit)? = null,
    details: List<String> = emptyList(),
    onEdit: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val time = remember(row) { timelineTime(row, includeDate = true) }
    val config = remember(row) { JSONObject(row.s("metric_config", "{}")) }
    val fields = remember(row) { JSONObject(row.s("fields_json", "{}")) }
    val visual = remember(row) { resolveRecordRowSemanticVisual(row, grouped = false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = 52.dp)
                .clickable(role = Role.Button, onClick = onEdit)
                .padding(horizontal = 4.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            val childFlow = remember(row) { resolveRecordFlowDirection(row) }
            val childFlowColor = semanticFlowColor(childFlow, LocalAtlasTokens.current, colors)
            if (visual.symbol != null) {
                AtlasGlyph(
                    visual.symbol,
                    childFlowColor,
                    size = 17.dp,
                    contentDescription = "${visual.contentDescription}：${recordTitle(row)}"
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val title = recordTitle(row)
                val metric = row.s("metric_title")
                Text(title, style = MaterialTheme.typography.titleSmall)
                val detail = time.ifBlank { row.s("local_date") }
                val description = listOfNotNull(
                    visual.categoryLabel.takeIf(String::isNotBlank),
                    metric.takeIf { it.isNotBlank() && it != title },
                    detail.takeIf(String::isNotBlank)
                ).joinToString(" · ")
                if (description.isNotBlank()) Text(description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                details.forEach {
                    androidx.compose.material3.Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = colors.primaryContainer.copy(alpha = 0.55f)
                    ) {
                        Text(
                            it,
                            Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onPrimaryContainer
                        )
                    }
                }
                if (showEntryTime) entryTime(row, includeDate = true).takeIf(String::isNotBlank)?.let {
                    Text("录入于 $it", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                config.optJSONArray("fields")?.objects()?.forEach { field ->
                    val raw = fields.s(field.s("id"))
                    if (raw.isNotBlank()) {
                        val display = if (field.s("type") == "boolean") if (raw == "true") "是" else "否" else raw
                        Text(
                            field.s("title") + " · " + display,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            }
            Text(
                recordDisplayValue(row),
                Modifier.widthIn(max = 112.dp),
                style = MaterialTheme.typography.labelLarge,
                color = childFlowColor,
                textAlign = TextAlign.End
            )
        }
        AtlasIconButton(AtlasSymbol.Pencil, "修改${recordTitle(row)}", onEdit)
        if (onDelete != null) {
            AtlasIconButton(AtlasSymbol.Delete, "删除${recordTitle(row)}", onDelete)
        }
    }
}

internal fun recordDisplayValue(row: JSONObject): String {
    val config = JSONObject(row.s("metric_config", "{}"))
    val rawUnit = row.s("unit").ifBlank { config.s("unit") }
    val numeric = row.s("value").toBigDecimalOrNull() ?: row.s("raw_value").toBigDecimalOrNull()
    val fields = runCatching { JSONObject(row.s("fields_json", "{}")) }.getOrDefault(JSONObject())
    val display = formatDisplayValueWithFields(
        numeric, rawUnit, row.s("start_at"), row.s("end_at"), fields, config
    )
    if (display != "待补数值") {
        val dir = resolveRecordFlowDirection(row, config)
        return when {
            dir == RecordFlowDirection.INCOME && numeric != null && numeric.signum() > 0 && !display.startsWith("+") && !display.startsWith("-") -> "+$display"
            dir == RecordFlowDirection.EXPENSE && numeric != null && numeric.signum() > 0 && !display.startsWith("-") && !display.startsWith("+") -> "-$display"
            else -> display
        }
    }
    val hasFilledDetails = extractDisplayFields(fields, config).isNotEmpty() || fields.s("_recordTitle").isNotBlank()
    val isCurrency = config.s("role") in setOf("expense", "income", "balance", "accountChange") ||
        Units.currency(rawUnit) == "CNY"
    return when {
        isCurrency -> "金额未填"
        hasFilledDetails -> "已记录"
        else -> "未填数值"
    }
}

internal fun recordTitle(row: JSONObject): String {
    val fields = runCatching { JSONObject(row.s("fields_json", "{}")) }.getOrNull()
    return fields?.s("_recordTitle").orEmpty().ifBlank { row.s("metric_title", "记录") }
}

internal data class EventBundle(val event: JSONObject, val records: List<JSONObject>, val media: List<JSONObject> = emptyList())

internal fun AtlasStore.eventBundle(eventId: String): EventBundle? {
    val event = one("atlas_events", eventId)?.takeIf { it.optInt("deleted") == 0 } ?: return null
    return EventBundle(event, eventRecords(eventId), eventMedia(eventId))
}

private fun entryTime(row: JSONObject, includeDate: Boolean = false): String = runCatching {
    Instant.parse(row.s("created_at")).atZone(ZoneId.systemDefault()).format(if (includeDate) datedTime else timeOnly)
}.getOrDefault("")

internal fun timelineTime(row: JSONObject, includeDate: Boolean = false): String {
    val zone = runCatching { ZoneId.of(row.s("zone")) }.getOrDefault(ZoneId.systemDefault())
    fun local(value: String) = runCatching { Instant.parse(value).atZone(zone) }.getOrNull()
    val start = local(row.s("start_at"))
    val end = local(row.s("end_at"))
    val startFormat = if (includeDate) datedTime else timeOnly
    if (start != null && end != null) {
        val endFormat = if (start.toLocalDate() == end.toLocalDate()) timeOnly else datedTime
        return start.format(startFormat) + " – " + end.format(endFormat)
    }
    return local(row.s("occurred_at"))?.format(startFormat).orEmpty()
}

data class PhotoWallEntry(
    val id: String,
    val eventId: String,
    val filePath: String,
    val caption: String,
    val day: String,
    val eventSummary: String
)

internal fun AtlasStore.queryPhotoWallEntries(limit: Int = 180): List<PhotoWallEntry> =
    runCatching {
        query(
            """
            SELECT m.id, m.event_id, m.file_path, m.caption,
                   COALESCE(e.local_date, substr(m.created_at, 1, 10)) AS photo_day,
                   COALESCE(e.raw_input, '') AS raw_input
            FROM atlas_event_media m
            LEFT JOIN atlas_events e ON e.id = m.event_id
            WHERE m.deleted = 0 AND (e.deleted IS NULL OR e.deleted = 0)
            ORDER BY photo_day DESC, m.created_at DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.coerceIn(1, 300).toString())
        ).map { row ->
            PhotoWallEntry(
                id = row.s("id"),
                eventId = row.s("event_id"),
                filePath = row.s("file_path"),
                caption = row.s("caption"),
                day = row.s("photo_day").ifBlank { "未知日期" },
                eventSummary = row.s("raw_input").take(40)
            )
        }
    }.getOrDefault(emptyList())

private fun LazyListScope.timelinePhotoWallLazyItems(
    entries: List<PhotoWallEntry>?,
    onFocusPhoto: (PhotoWallEntry) -> Unit
) {
    when {
        entries == null -> item("photo-wall-loading") { AtlasOrbitalProgressBar() }
        entries.isEmpty() -> item("photo-wall-empty") {
            AtlasEmptyState("还没有保存的照片", "拍照记账或发图记录后，所有生活照片与小票都会汇聚在此。", AtlasSymbol.Photo)
        }
        else -> {
            val grouped = entries.groupBy { it.day }
            grouped.forEach { (day, photos) ->
                item("photo-day-$day") {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AtlasDualPillAccent(height = 14.dp)
                        Text(day, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        Text("${photos.size} 张", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                val rows = photos.chunked(3)
                rows.forEachIndexed { rowIdx, rowPhotos ->
                    item("photo-row-$day-$rowIdx") {
                        PhotoWallRow(rowPhotos = rowPhotos, onFocusPhoto = onFocusPhoto)
                    }
                }
            }
        }
    }
}

@Composable
private fun PhotoWallRow(
    rowPhotos: List<PhotoWallEntry>,
    onFocusPhoto: (PhotoWallEntry) -> Unit
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        rowPhotos.forEach { photo ->
            val thumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
                initialValue = ChatThumbnailCache.get(photo.filePath),
                key1 = photo.filePath,
                key2 = context
            ) {
                if (value == null) {
                    value = withContext(Dispatchers.IO) {
                        ChatThumbnailCache.get(photo.filePath)
                            ?: ChatImageStore.decodeThumbnail(context, photo.filePath, 260)?.asImageBitmap()
                                ?.also { ChatThumbnailCache.put(photo.filePath, it) }
                    }
                }
            }
            Box(
                Modifier
                    .weight(1f)
                    .aspectRatio(1f)
                    .clip(MaterialTheme.shapes.medium)
                    .background(colors.surfaceContainerHigh)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = LocalIndication.current,
                        role = Role.Button
                    ) { onFocusPhoto(photo) },
                contentAlignment = Alignment.Center
            ) {
                val img = thumb
                if (img != null) {
                    Image(
                        bitmap = img,
                        contentDescription = photo.caption.ifBlank { "${photo.day} 照片" },
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    AtlasGlyph(AtlasSymbol.Photo, colors.onSurfaceVariant, size = 22.dp)
                }
            }
        }
        repeat(3 - rowPhotos.size) {
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
internal fun PhotoWallDetailDialog(
    photo: PhotoWallEntry,
    onDismiss: () -> Unit,
    onOpenEvent: (String) -> Unit,
    onPreviewImage: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = { Text(photo.day) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (photo.caption.isNotBlank()) Text(photo.caption, style = MaterialTheme.typography.titleSmall)
                if (photo.eventSummary.isNotBlank()) Text(photo.eventSummary, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (photo.caption.isBlank() && photo.eventSummary.isBlank()) {
                    Text("此照片关联于一条生活记录，可放大查看原图或直接跳回时间轴核对。", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (photo.eventId.isNotBlank()) {
                    OutlinedButton(onClick = {
                        val eid = photo.eventId
                        onDismiss()
                        onOpenEvent(eid)
                    }) { Text("看关联记录") }
                }
                Button(onClick = {
                    val path = photo.filePath
                    onDismiss()
                    onPreviewImage(path)
                }) { Text("放大原图") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

@Composable
private fun TimelinePhotoWallSection(
    vm: AtlasModel,
    revision: Int,
    onPreviewImage: (String) -> Unit,
    onOpenEvent: (String) -> Unit
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val entries by produceState<List<PhotoWallEntry>?>(null, vm.store, revision) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                vm.store.query(
                    """
                    SELECT m.id, m.event_id, m.file_path, m.caption,
                           COALESCE(e.local_date, substr(m.created_at, 1, 10)) AS photo_day,
                           COALESCE(e.raw_input, '') AS raw_input
                    FROM atlas_event_media m
                    LEFT JOIN atlas_events e ON e.id = m.event_id
                    WHERE m.deleted = 0 AND (e.deleted IS NULL OR e.deleted = 0)
                    ORDER BY photo_day DESC, m.created_at DESC
                    LIMIT 120
                    """.trimIndent()
                ).map { row ->
                    PhotoWallEntry(
                        id = row.s("id"),
                        eventId = row.s("event_id"),
                        filePath = row.s("file_path"),
                        caption = row.s("caption"),
                        day = row.s("photo_day").ifBlank { "未知日期" },
                        eventSummary = row.s("raw_input").take(40)
                    )
                }
            }.getOrDefault(emptyList())
        }
    }
    var focusedPhoto by remember { mutableStateOf<PhotoWallEntry?>(null) }
    val current = entries
    Column(Modifier.fillMaxWidth().testTag("timeline-photo-wall"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when {
            current == null -> AtlasOrbitalProgressBar()
            current.isEmpty() -> AtlasEmptyState("还没有保存的照片", "拍照记账或发图记录后，所有生活照片与小票都会汇聚在此。", AtlasSymbol.Photo)
            else -> {
                val grouped = remember(current) { current.groupBy { it.day } }
                grouped.forEach { (day, photos) ->
                    Row(
                        Modifier.fillMaxWidth().padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AtlasDualPillAccent(height = 14.dp)
                        Text(day, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        Text("${photos.size} 张", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                    photos.chunked(3).forEach { rowPhotos ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            rowPhotos.forEach { photo ->
                                val thumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
                                    initialValue = ChatThumbnailCache.get(photo.filePath),
                                    key1 = photo.filePath,
                                    key2 = context
                                ) {
                                    if (value == null) {
                                        value = withContext(Dispatchers.IO) {
                                            ChatThumbnailCache.get(photo.filePath)
                                                ?: ChatImageStore.decodeThumbnail(context, photo.filePath, 260)?.asImageBitmap()
                                                    ?.also { ChatThumbnailCache.put(photo.filePath, it) }
                                        }
                                    }
                                }
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .aspectRatio(1f)
                                        .clip(MaterialTheme.shapes.medium)
                                        .background(colors.surfaceContainerHigh)
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = LocalIndication.current,
                                            role = Role.Button
                                        ) { focusedPhoto = photo },
                                    contentAlignment = Alignment.Center
                                ) {
                                    val img = thumb
                                    if (img != null) {
                                        Image(
                                            bitmap = img,
                                            contentDescription = photo.caption.ifBlank { "${photo.day} 照片" },
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    } else {
                                        AtlasGlyph(AtlasSymbol.Photo, colors.onSurfaceVariant, size = 22.dp)
                                    }
                                }
                            }
                            repeat(3 - rowPhotos.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
    focusedPhoto?.let { photo ->
        AlertDialog(
            onDismissRequest = { focusedPhoto = null },
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            title = { Text(photo.day) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (photo.caption.isNotBlank()) Text(photo.caption, style = MaterialTheme.typography.titleSmall)
                    if (photo.eventSummary.isNotBlank()) Text(photo.eventSummary, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    if (photo.caption.isBlank() && photo.eventSummary.isBlank()) {
                        Text("此照片关联于一条生活记录，可放大查看原图或直接跳回时间轴核对。", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (photo.eventId.isNotBlank()) {
                        OutlinedButton(onClick = {
                            val eid = photo.eventId
                            focusedPhoto = null
                            onOpenEvent(eid)
                        }) { Text("看关联记录") }
                    }
                    Button(onClick = {
                        val path = photo.filePath
                        focusedPhoto = null
                        onPreviewImage(path)
                    }) { Text("放大原图") }
                }
            },
            dismissButton = {
                TextButton(onClick = { focusedPhoto = null }) { Text("关闭") }
            }
        )
    }
}
