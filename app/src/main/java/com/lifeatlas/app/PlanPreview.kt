package com.lifeatlas.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val reviewClockFormat = DateTimeFormatter.ofPattern("HH:mm")
private val reviewPlanSaver = Saver<JSONObject,String>(save={it.toString()},restore={JSONObject(it)})

internal fun formatRecordedInterval(args:JSONObject):String? = runCatching {
    val span=java.time.Duration.between(Instant.parse(args.s("startAt")),Instant.parse(args.s("endAt")))
    if(span.isNegative || span.seconds < 60) return@runCatching null
    val hours=span.toHours()
    val minutes=span.toMinutes()%60
    (if(hours>0) "${hours} 小时" else "")+
        (if(minutes>0) (if(hours>0) " " else "")+"${minutes} 分钟" else "")
}.getOrNull()

@Composable
internal fun ClarificationCard(plan:JSONObject,busy:Boolean,showOriginal:Boolean,onReply:(String)->Unit,onChoose:(JSONObject)->Unit,
    onRetry:()->Unit,onSettings:()->Unit,onCancel:()->Unit) {
    val colors=MaterialTheme.colorScheme
    val original=plan.s("originalInput").ifBlank { plan.s("rawInput") }
    Column(Modifier.fillMaxWidth().testTag("clarification").atlasEntrance(key = plan.s("question").hashCode()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        if(showOriginal && original.isNotBlank()) HomeMessage(original)
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    AtlasIconBadge(
                        symbol = AtlasSymbol.Ai,
                        tint = colors.primary,
                        containerColor = colors.primaryContainer,
                        size = 34.dp,
                        iconSize = 18.dp
                    )
                    Text(plan.s("question"),style=MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                }
                plan.optJSONArray("options")?.objects().orEmpty().forEach { choice ->
                    val next=choice.optJSONObject("plan")
                    val interaction = remember { MutableInteractionSource() }
                    FilledTonalButton(
                        enabled=!busy,
                        interactionSource = interaction,
                        modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).atlasPressScale(interaction, 0.97f),
                        shape=MaterialTheme.shapes.medium,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.surfaceContainerLow,
                            contentColor = colors.onSurface
                        ),
                        border = BorderStroke(1.dp, colors.outlineVariant),
                        onClick={
                            if(next!=null) onChoose(next.copyJson().put("fromChoice",true).put("submittedDraft",original)
                                .put("choiceTitle", choice.s("title")))
                            else onReply(choice.s("reply"))
                        }
                    ){Text(choice.s("title"),Modifier.weight(1f));AtlasGlyph(AtlasSymbol.Next, colors.primary, size=16.dp)}
                }
                ActionRow {
                    if(plan.s("next")=="setup") {
                        Button(enabled=!busy,onClick=onSettings){Text("AI 设置")}
                        OutlinedButton(enabled=!busy,onClick=onRetry){Text("重试")}
                    }
                    if(plan.s("next")=="retry") Button(enabled=!busy,onClick=onRetry){Text("重试")}
                    TextButton(enabled=!busy,onClick=onCancel){Text("取消")}
                }
            }
        }
    }
}

/**
 * 纯函数：批量将待核对计划中的所有 atlas.record 统一修改发生日期（并尽量保留原始时分）。
 */
internal fun batchUpdateRecordDate(plan: JSONObject, newDate: String): JSONObject {
    val copy = plan.copyJson()
    val parsedDate = runCatching { LocalDate.parse(newDate) }.getOrNull() ?: return copy
    val steps = copy.optJSONArray("steps") ?: return copy
    for (i in 0 until steps.length()) {
        val step = steps.optJSONObject(i) ?: continue
        if (step.s("actionId") != "atlas.record") continue
        val args = step.optJSONObject("args") ?: continue
        if (args.s("startAt").isNotBlank() && args.s("endAt").isNotBlank()) continue
        args.put("date", newDate)
        val occRaw = args.s("occurredAt")
        if (occRaw.isNotBlank()) {
            val zone = runCatching { ZoneId.of(args.s("zone")) }.getOrDefault(ZoneId.systemDefault())
            val oldTime = runCatching { Instant.parse(occRaw).atZone(zone).toLocalTime() }.getOrNull()
            val offset = oldTime?.atDate(parsedDate)?.let { zone.rules.getValidOffsets(it).singleOrNull() }
            if (oldTime != null && offset != null) {
                args.put("occurredAt", oldTime.atDate(parsedDate).toInstant(offset).toString())
            } else {
                args.remove("occurredAt")
            }
        }
    }
    return copy
}

/**
 * 纯函数：批量将待核对计划中的所有 atlas.record 归入同一指标。
 */
internal fun batchUpdateRecordMetric(plan: JSONObject, metricId: String): JSONObject {
    val copy = plan.copyJson()
    if (metricId.isBlank()) return copy
    val steps = copy.optJSONArray("steps") ?: return copy
    for (i in 0 until steps.length()) {
        val step = steps.optJSONObject(i) ?: continue
        if (step.s("actionId") != "atlas.record") continue
        step.put("metricConfirmed", true)
        step.optJSONObject("args")?.put("metricId", metricId)
    }
    return copy
}

/**
 * 纯函数：将 plan.manage / recurring.manage 步骤格式化为清晰的中文预览主标题与副详情行。
 */
internal fun formatPlanOrRecurringStepPreview(
    actionId: String,
    args: JSONObject,
    previewMeta: JSONObject? = null
): Pair<String, List<String>> {
    val (canonical, a) = normalizeCommitActionAndArgs(actionId, args)
    val mode = a.s("mode", "list").trim().lowercase()
    if (canonical == "plan.manage") {
        val targetTitle = previewMeta?.s("title").orEmpty().ifBlank { a.s("title").trim() }
        val details = mutableListOf<String>()
        val header = when (mode) {
            "complete", "done", "checkin", "check_in" -> {
                a.s("evidence").trim().takeIf(String::isNotBlank)?.let { details.add("核验依据：$it") }
                a.s("targetDate").trim().takeIf(String::isNotBlank)?.let { details.add("日期：$it") }
                val rp = previewMeta?.optInt("rewardPoints", 0) ?: 0
                if (rp > 0) details.add("预计奖励 +$rp 星辉")
                if (targetTitle.isNotBlank()) "计划打卡 · $targetTitle" else "计划打卡"
            }
            "toggle", "uncomplete", "revoke", "undo_complete" -> {
                a.s("targetDate").trim().takeIf(String::isNotBlank)?.let { details.add("日期：$it") }
                if (targetTitle.isNotBlank()) "调整打卡状态 · $targetTitle" else "调整计划打卡状态"
            }
            "create", "add" -> {
                val kind = PlanKind.fromId(a.s("kind", "once"))
                val rp = a.optInt("rewardPoints", 20).coerceIn(1, 5000)
                val pp = a.optInt("penaltyPoints", 15).coerceIn(0, 5000)
                details.add("完成 +$rp 星辉 · 未完成 -$pp 星辉")
                a.s("criteria").ifBlank { a.s("note") }.trim().takeIf(String::isNotBlank)?.let {
                    details.add("验收标准：$it")
                }
                a.s("reminderTime").trim().takeIf(String::isNotBlank)?.let { details.add("提醒时间：$it") }
                if (targetTitle.isNotBlank()) "新建${kind.label} · $targetTitle" else "新建${kind.label}"
            }
            "update", "edit" -> {
                a.s("newTitle").trim().takeIf(String::isNotBlank)?.let { details.add("新名称：$it") }
                a.s("criteria").ifBlank { a.s("note") }.trim().takeIf(String::isNotBlank)?.let {
                    details.add("验收标准：$it")
                }
                if (a.has("reminderTime")) {
                    val rt = a.s("reminderTime").trim()
                    details.add(if (rt.isNotBlank()) "提醒时间：$rt" else "关闭计划提醒")
                }
                if (targetTitle.isNotBlank()) "修改计划 · $targetTitle" else "修改计划"
            }
            "fail", "miss", "give_up" -> {
                a.s("evidence").trim().takeIf(String::isNotBlank)?.let { details.add("说明：$it") }
                val pp = previewMeta?.optInt("penaltyPoints", 0) ?: 0
                if (pp > 0) details.add("将扣除 $pp 星辉")
                if (targetTitle.isNotBlank()) "记为未完成 · $targetTitle" else "记为未完成"
            }
            "makeup" -> {
                a.s("targetDate").trim().takeIf(String::isNotBlank)?.let { details.add("补记期次：$it") }
                if (targetTitle.isNotBlank()) "补记漏卡 · $targetTitle" else "补记历史漏卡"
            }
            "excuse", "refund_leave" -> {
                a.s("targetDate").trim().takeIf(String::isNotBlank)?.let { details.add("请假期次：$it") }
                if (targetTitle.isNotBlank()) "漏卡转请假 · $targetTitle" else "漏卡转请假"
            }
            "freeze", "vacation", "leave" -> {
                val until = a.s("untilDate").trim()
                details.add(if (until.isNotBlank()) "冻结至 $until（期间免扣分、保连胜）" else "恢复正常打卡")
                if (targetTitle.isNotBlank()) "计划请假 · $targetTitle" else "全局休假模式"
            }
            "delete", "remove" -> {
                if (targetTitle.isNotBlank()) "删除计划 · $targetTitle" else "删除计划"
            }
            "create_reward" -> {
                val cost = a.optInt("costPoints", 0)
                if (cost > 0) details.add("兑换需 $cost 星辉")
                if (targetTitle.isNotBlank()) "新增星辉心愿 · $targetTitle" else "新增星辉心愿"
            }
            "redeem_reward" -> {
                val cost = previewMeta?.optInt("costPoints", 0) ?: 0
                if (cost > 0) details.add("消耗 $cost 星辉")
                if (targetTitle.isNotBlank()) "兑换星辉心愿 · $targetTitle" else "兑换星辉心愿"
            }
            "delete_reward" -> {
                if (targetTitle.isNotBlank()) "删除星辉心愿 · $targetTitle" else "删除星辉心愿"
            }
            else -> if (targetTitle.isNotBlank()) "计划管理 · $targetTitle" else "计划管理"
        }
        return header to details
    }
    if (canonical == "recurring.manage") {
        val ruleTitle = previewMeta?.s("title").orEmpty().ifBlank { a.s("title").trim() }
        val details = mutableListOf<String>()
        val header = when (mode) {
            "set_budget" -> {
                a.s("budgetCny").trim().takeIf(String::isNotBlank)?.let { details.add("每月 $it 元") }
                "设置月度支出预算"
            }
            "clear_budget" -> "清除月度支出预算"
            "save_rule", "create", "update" -> {
                val day = previewMeta?.optInt("dayOfMonth", 0)?.takeIf { it > 0 } ?: a.optInt("dayOfMonth", 1)
                val amt = previewMeta?.s("amount").orEmpty().ifBlank { a.s("amount").trim() }
                if (amt.isNotBlank()) details.add("每月 $day 日 · $amt 元")
                a.s("account").trim().takeIf(String::isNotBlank)?.let { details.add("账户：$it") }
                if (ruleTitle.isNotBlank()) "保存周期账单 · $ruleTitle" else "保存周期账单"
            }
            "delete_rule", "delete" -> {
                if (ruleTitle.isNotBlank()) "删除周期账单 · $ruleTitle" else "删除周期账单"
            }
            else -> if (ruleTitle.isNotBlank()) "周期账单与预算 · $ruleTitle" else "周期账单与预算"
        }
        return header to details
    }
    return actionName(canonical) to emptyList()
}

/**
 * 纯函数：移除指定索引的一条待核对记录（用于剔除 OCR 误识别行，至少保留 1 条记录）。
 */
internal fun removeRecordStepAt(plan: JSONObject, stepIndex: Int): JSONObject {
    val copy = plan.copyJson()
    val steps = copy.optJSONArray("steps") ?: return copy
    val totalRecords = steps.objects().count { it.s("actionId") == "atlas.record" }
    if (totalRecords <= 1 || stepIndex !in 0 until steps.length()) return copy
    val next = JSONArray()
    for (i in 0 until steps.length()) {
        if (i != stepIndex) next.put(steps.get(i))
    }
    copy.put("steps", next)
    return copy
}

@Composable
private fun ZoomableReceiptPreview(
    images: List<String>,
    onOpenFullImage: ((String) -> Unit)? = null
) {
    if (images.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val context = LocalContext.current
    var selectedIdx by remember(images) { mutableIntStateOf(0) }
    val activeUri = images[selectedIdx.coerceIn(0, images.lastIndex)]
    var scale by remember(activeUri) { mutableFloatStateOf(1f) }
    var offset by remember(activeUri) { mutableStateOf(Offset.Zero) }
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, activeUri, context) {
        value = withContext(Dispatchers.IO) {
            ChatImageStore.decodeThumbnail(context, activeUri, 1280)?.asImageBitmap()
        }
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, tokens.controlBorder),
        modifier = Modifier.fillMaxWidth().testTag("plan-receipt-zoom")
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AtlasGlyph(AtlasSymbol.Photo, colors.primary, size = 16.dp, accentFill = true)
                Text(
                    if (images.size > 1) "对照原图 ${selectedIdx + 1}/${images.size}（双指缩放）" else "对照原图（双指缩放看数字）",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary,
                    modifier = Modifier.weight(1f)
                )
                if (scale > 1.05f) {
                    TextButton(onClick = { scale = 1f; offset = Offset.Zero }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                        Text("还原")
                    }
                }
                if (onOpenFullImage != null) {
                    AtlasIconButton(AtlasSymbol.Fullscreen, "全屏查看原图", { onOpenFullImage(activeUri) })
                }
            }
            if (images.size > 1) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    images.indices.forEach { idx ->
                        FilterChip(
                            selected = idx == selectedIdx,
                            onClick = { selectedIdx = idx },
                            label = { Text("图 ${idx + 1}") }
                        )
                    }
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(210.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(colors.surfaceContainerHighest)
                    .pointerInput(activeUri) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val nextScale = (scale * zoom).coerceIn(1f, 4f)
                            scale = nextScale
                            offset = if (nextScale <= 1.02f) Offset.Zero else Offset(
                                (offset.x + pan.x).coerceIn(-size.width * (nextScale - 1f) / 2f, size.width * (nextScale - 1f) / 2f),
                                (offset.y + pan.y).coerceIn(-size.height * (nextScale - 1f) / 2f, size.height * (nextScale - 1f) / 2f)
                            )
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                val bmp = bitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = "核对对照原图",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            }
                    )
                } else {
                    Text("加载原图中…", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable fun PlanPreview(
    plan:JSONObject,
    objects:List<JSONObject> = emptyList(),
    busy:Boolean=false,
    error:String="",
    onConfirm:(JSONObject)->Unit,
    onCancel:()->Unit,
    sourceImages: List<String> = emptyList(),
    onPreviewImage: ((String) -> Unit)? = null
) {
    var edited by rememberSaveable(plan.toString(),stateSaver=reviewPlanSaver){mutableStateOf(plan.copyJson())}
    var editing by rememberSaveable(plan.toString()){mutableStateOf("")}
    var historyMode by rememberSaveable(plan.toString()){mutableStateOf("")}
    var validation by remember{mutableStateOf("")}
    var showSourceImage by rememberSaveable(plan.toString()) { mutableStateOf(false) }
    var batchMetricDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val steps=(edited.optJSONArray("steps") ?: JSONArray()).objects()
    val needsMetricSelection = steps.any(PlanReview::metricSelectionPending)
    val recordCount = steps.count { it.s("actionId") == "atlas.record" }
    val hasRecords = recordCount > 0
    val effectiveImages = remember(sourceImages, edited) {
        (sourceImages + edited.imageUris()).filter(String::isNotBlank).distinct()
    }
    val metricList = remember(objects) {
        objects.filter { it.s("type") == "METRIC" && it.optInt("archived") == 0 }
            .map { it.s("id") to it.s("title") }
    }
    val needsHistory=(plan.optJSONArray("impact") ?: JSONArray()).objects().any{it.optBoolean("expressionChanged") && it.optLong("count")>0}
    fun editRecord(index:Int,update:(JSONObject)->Unit) {
        val copy = edited.copyJson()
        update(copy.getJSONArray("steps").getJSONObject(index).getJSONObject("args"))
        edited = copy
        validation = ""
    }
    val colors = MaterialTheme.colorScheme
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val title = when {
                recordCount == 1 -> "核对记录"
                recordCount > 1 -> "核对 $recordCount 条记录"
                else -> plan.s("title", "核对操作")
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { AtlasSectionTitle(title) }
                if (effectiveImages.isNotEmpty()) {
                    FilterChip(
                        selected = showSourceImage,
                        onClick = { showSourceImage = !showSourceImage },
                        label = { Text(if (showSourceImage) "收起原图" else "对照原图") },
                        leadingIcon = { AtlasGlyph(AtlasSymbol.Photo, colors.primary, size = 15.dp) },
                        modifier = Modifier.testTag("plan-toggle-source-image")
                    )
                }
            }
            AnimatedVisibility(
                visible = showSourceImage && effectiveImages.isNotEmpty(),
                enter = expandVertically(AtlasSprings.FluidIntSize) + fadeIn(),
                exit = shrinkVertically(AtlasSprings.FluidIntSize) + fadeOut()
            ) {
                ZoomableReceiptPreview(effectiveImages, onOpenFullImage = onPreviewImage)
            }
            if (recordCount >= 2 && !busy) {
                var batchDateDialog by remember { mutableStateOf(false) }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val sampleDate = steps.firstOrNull { it.s("actionId") == "atlas.record" }
                        ?.optJSONObject("args")?.s("date")?.ifBlank { LocalDate.now().toString() }
                        ?: LocalDate.now().toString()
                    OutlinedButton(
                        onClick = { batchDateDialog = true },
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp).testTag("plan-batch-date")
                    ) {
                        AtlasGlyph(AtlasSymbol.Calendar, colors.primary, size = 15.dp)
                        Spacer(Modifier.width(5.dp))
                        Text("批量改日期")
                    }
                    if (batchDateDialog) {
                        val initial = runCatching { LocalDate.parse(sampleDate) }.getOrDefault(LocalDate.now())
                        DayChoiceDialog(
                            selectedDate = initial,
                            onDismiss = { batchDateDialog = false },
                            onSelect = { picked ->
                                batchDateDialog = false
                                edited = batchUpdateRecordDate(edited, picked.toString())
                                validation = ""
                            }
                        )
                    }
                    if (metricList.isNotEmpty()) {
                        OutlinedButton(
                            onClick = { batchMetricDialog = true },
                            modifier = Modifier.weight(1f).heightIn(min = 44.dp).testTag("plan-batch-metric")
                        ) {
                            AtlasGlyph(AtlasSymbol.Filter, colors.primary, size = 15.dp)
                            Spacer(Modifier.width(5.dp))
                            Text("批量改归属")
                        }
                    }
                }
            }
            if (batchMetricDialog) {
                ChoiceDialog("将全部 $recordCount 条记录归属到", metricList, "", onDismiss = { batchMetricDialog = false }) { mid ->
                    edited = batchUpdateRecordMetric(edited, mid)
                    validation = ""
                    batchMetricDialog = false
                }
            }
            steps.forEachIndexed{index,step->
                val a=step.optJSONObject("args") ?: JSONObject()
                if(step.s("actionId")=="atlas.record") {
                    val metric=PlanReview.metric(edited,a,objects);val config=JSONObject(metric.s("config","{}"));val fields=a.optJSONObject("fields") ?: JSONObject()
                    val choices = PlanReview.metricChoices(step).mapNotNull { id ->
                        objects.firstOrNull { it.s("id") == id }?.let { candidate ->
                            val parent = objects.firstOrNull { it.s("id") == candidate.s("parent_id") }
                            id to listOfNotNull(candidate.s("title"), parent?.s("title")).joinToString(" · ")
                        }
                    }
                    val awaitingMetric = PlanReview.metricSelectionPending(step)
                    val isReceiptAmount = edited.optBoolean("imageImport") && Units.currency(PlanReview.unit(metric))=="CNY"
                    val recordValue = PlanReview.value(metric,a)
                    val zone = runCatching { ZoneId.of(a.s("zone")) }.getOrDefault(ZoneId.systemDefault())
                    fun localTime(key: String) = runCatching { Instant.parse(a.s(key)).atZone(zone) }.getOrNull()
                    val occurred = localTime("occurredAt")
                    val intervalStart = localTime("startAt")
                    val intervalEnd = localTime("endAt")
                    val hasInterval = intervalStart != null && intervalEnd != null
                    val isSleep = isSleepMetric(metric.s("title"), config)
                    val numericRecordValue = recordValue.toBigDecimalOrNull()
                    val distinctDuration = numericRecordValue != null && hasDistinctStoredDuration(
                        numericRecordValue, config.s("unit"), a.s("startAt"), a.s("endAt"), fields
                    )
                    val valueTitle = when {
                        distinctDuration ->
                            formatReadableDuration(numericRecordValue!!, config.s("unit"), displayPlaces(config))
                        else -> formatRecordedInterval(a) ?: when {
                            isReceiptAmount && recordValue == "待补数值" -> "金额待补"
                            numericRecordValue != null ->
                                "${displayDecimal(recordValue, displayPlaces(config))} ${PlanReview.unit(metric)}".trimEnd()
                            else -> recordValue
                        }
                    }
                        val description = a.s("recordTitle").ifBlank { metric.s("title") }
                    Column(Modifier.fillMaxWidth().testTag("plan-record-$index"),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                            Text(description, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                            Text(valueTitle, Modifier.widthIn(max = 144.dp), style = MaterialTheme.typography.titleSmall,
                                textAlign = TextAlign.End, color = colors.primary)
                        }
                        val spanLabel = if (distinctDuration) formatRecordedInterval(a)?.let { "区间 $it" } else null
                        val timeLabel = if (hasInterval) {
                            listOfNotNull(
                                formatInstant(a.s("startAt"), zone.id) + " → " + formatInstant(a.s("endAt"), zone.id),
                                spanLabel,
                                a.s("date").takeIf { isSleep && it.isNotBlank() }?.let { "归属 $it" }
                            ).joinToString(" · ")
                        } else a.s("date").ifBlank { "待补日期" } + (occurred?.format(reviewClockFormat)?.let { " · $it" } ?: "")
                        if (description != metric.s("title")) Text(metric.s("title"),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        val sourceImage = a.optInt("sourceImageIndex")
                        Text(
                            if (sourceImage > 0 && edited.optJSONArray("imageAttachments")?.length()?.let { it > 1 } == true)
                                "第 ${sourceImage} 张图片 · $timeLabel" else timeLabel,
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant
                        )
                        if (choices.isNotEmpty() && !busy) {
                            Pick("记到",choices,if(awaitingMetric) "" else a.s("metricId")) { id ->
                                val copy = edited.copyJson()
                                val updated = copy.getJSONArray("steps").getJSONObject(index)
                                updated.put("metricConfirmed", true).getJSONObject("args").put("metricId",id)
                                edited = copy
                                validation = ""
                            }
                        }
                        val fieldDefinitions = config.optJSONArray("fields")?.objects().orEmpty()
                        fieldDefinitions.forEach { field ->
                            fields.s(field.s("id")).takeIf(String::isNotBlank)?.let { data ->
                                Text("${field.s("title")} · $data", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                        }
                        if(a.s("sourceExcerpt").isNotBlank())Text(a.s("sourceExcerpt"),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        if(a.s("sourceTimeExcerpt").isNotBlank())Text(a.s("sourceTimeExcerpt"),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(enabled=!busy,onClick={editing=if(editing==index.toString())"" else index.toString()},
                                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 6.dp)) {
                                Text(if(editing==index.toString())"收起" else if(isReceiptAmount && recordValue=="待补数值") "补填金额" else "修改这条")
                            }
                            if (recordCount > 1 && !busy) {
                                TextButton(
                                    onClick = {
                                        if (editing == index.toString()) editing = ""
                                        edited = removeRecordStepAt(edited, index)
                                        validation = ""
                                    },
                                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                                ) { Text("移除此条") }
                            }
                        }
                        AnimatedVisibility(
                            visible = editing == index.toString(),
                            enter = expandVertically(AtlasSprings.FluidIntSize) + fadeIn(),
                            exit = shrinkVertically(AtlasSprings.FluidIntSize) + fadeOut()
                        ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val valueLabel = if (isReceiptAmount || config.s("role") == "expense") "金额" else "数值"
                            if (isReceiptAmount || config.s("role") == "expense" || a.has("recordTitle")) OutlinedTextField(
                                a.s("recordTitle"), { title -> editRecord(index) { it.put("recordTitle", title) } },
                                modifier = Modifier.fillMaxWidth(), label = { Text("商户或事项") }, singleLine = true,
                                enabled = !busy
                            )
                            if (!hasInterval && !config.has("expression")) {
                                var inputValue by rememberSaveable(plan.toString(), index) {
                                    mutableStateOf(displayDecimal(a.s("value"), displayPlaces(config)))
                                }
                                OutlinedTextField(
                                value=inputValue,
                                onValueChange={value->inputValue=value;editRecord(index){it.put("value",value)}},
                                label={Text(listOf(valueLabel,a.s("unit",PlanReview.unit(metric))).filter{it.isNotBlank()}.distinct().joinToString(" · "))},
                                modifier=Modifier.fillMaxWidth(),
                                enabled=!busy,
                                singleLine=true,
                                keyboardOptions=androidx.compose.foundation.text.KeyboardOptions(keyboardType=androidx.compose.ui.text.input.KeyboardType.Decimal)
                                )
                            }
                            if (!busy && hasInterval) {
                                for ((key, label) in listOf("startAt" to "开始", "endAt" to "结束")) {
                                    val selected = if (key == "startAt") intervalStart!! else intervalEnd!!
                                    AtlasControl("$label · ${formatInstant(selected.toInstant().toString(), zone.id)}", AtlasSymbol.Calendar,
                                        onClick = {
                                            chooseInstant(context, selected.toLocalDate().toString(), zone.id, selected.toLocalTime()) { instant ->
                                                val changed = Instant.parse(instant)
                                                if (key == "startAt" && changed > intervalEnd!!.toInstant() ||
                                                    key == "endAt" && changed < intervalStart!!.toInstant()) {
                                                    validation = "结束时间需要晚于开始时间。"
                                                } else editRecord(index) { args ->
                                                    args.put(key, instant).remove("value")
                                                    if (key == "startAt") args.put("date", changed.atZone(zone).toLocalDate().toString())
                                                }
                                            }
                                        })
                                }
                            }
                            if (!busy && !hasInterval) {
                                DateInput("发生日期",a.s("date")) { date ->
                                    val local = occurred?.toLocalTime()?.atDate(LocalDate.parse(date))
                                    val offset = local?.let { zone.rules.getValidOffsets(it).singleOrNull() }
                                    if (local!=null && offset==null) {
                                        validation = "这一天的原时刻无法直接保留，请通过「发生时刻」选择日期和时间"
                                    } else {
                                        editRecord(index) { args ->
                                            args.put("date",date)
                                            if (local!=null && offset!=null) args.put("occurredAt",local.toInstant(offset).toString())
                                        }
                                    }
                                }
                                if (config.s("kind")!="ALLOCATION") {
                                    OutlinedButton(modifier=Modifier.fillMaxWidth(),enabled=runCatching{LocalDate.parse(a.s("date"))}.isSuccess,onClick={
                                        chooseInstant(context,a.s("date"),zone.id,occurred?.toLocalTime()) { instant ->
                                            editRecord(index) {
                                                it.put("date",Instant.parse(instant).atZone(zone).toLocalDate().toString())
                                                it.put("occurredAt",instant)
                                            }
                                        }
                                    }) { Text(occurred?.format(reviewClockFormat)?.let { "发生时刻：$it" } ?: "添加发生时刻") }
                                    if (occurred!=null) OutlinedButton(onClick={editRecord(index){it.remove("occurredAt")}}) { Text("仅保留日期") }
                                }
                            }
                            fieldDefinitions.forEach { field ->
                                val id = field.s("id")
                                DynamicField(field, fields.s(id)) { value ->
                                    editRecord(index) { args ->
                                        val next = fields.copyJson()
                                        if (value.isBlank()) next.remove(id) else next.put(id, value)
                                        args.put("fields", next)
                                    }
                                }
                            }
                        }
                        }
                        if (index != steps.lastIndex) HorizontalDivider(color = colors.outlineVariant)
                    }
                } else if (step.s("actionId") == "reminder.save") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(a.s("title"), style = MaterialTheme.typography.titleMedium)
                        val schedule = if (a.optBoolean("daily")) "每天 ${a.s("time")}" else "${a.s("date")} · ${a.s("time")}"
                        Text(schedule, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        if (index != steps.lastIndex) HorizontalDivider(color = colors.outlineVariant)
                    }
                } else if (step.s("actionId") in setOf("plan.manage", "recurring.manage") ||
                    normalizeCommitActionAndArgs(step.s("actionId"), a).first in setOf("plan.manage", "recurring.manage")
                ) {
                    val previewMeta = step.optJSONObject("planPreview") ?: step.optJSONObject("recurringPreview")
                    val (header, details) = formatPlanOrRecurringStepPreview(step.s("actionId"), a, previewMeta)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(header, style = MaterialTheme.typography.titleSmall)
                        details.forEach { line ->
                            val isRewardLine = line.startsWith("预计奖励")
                            Text(
                                line,
                                style = if (isRewardLine) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodySmall,
                                color = if (isRewardLine) colors.primary else colors.onSurfaceVariant
                            )
                        }
                        if (index != steps.lastIndex) HorizontalDivider(color = colors.outlineVariant)
                    }
                } else if(step.s("actionId")=="finance.transfer") {
                    val from=objects.firstOrNull{it.s("id")==a.s("fromMetricId")}
                    val to=objects.firstOrNull{it.s("id")==a.s("toMetricId")}
                    val unit=JSONObject(from?.s("config","{}") ?: "{}").s("unit").let{if(it=="CNY") "元" else it}
                    Text("转账 · ${a.s("amount")} $unit",style=MaterialTheme.typography.titleSmall)
                    Text("${from?.s("title") ?: "转出账户"} → ${to?.s("title") ?: "转入账户"}")
                    Text(a.s("date"))
                    if (index != steps.lastIndex) HorizontalDivider(color = colors.outlineVariant)
                } else if(step.has("review")) {
                    val review=step.getJSONObject("review")
                    Text(actionName(step.s("actionId"))+" · "+review.s("title"),style=MaterialTheme.typography.titleSmall)
                    val unit=review.s("unit").let{if(it=="CNY")"元" else it}
                    val value=review.s("value","待补数值")
                    Text(if(a.has("value")) "$value → ${review.s("proposedValue","待补数值")} $unit" else "$value $unit")
                    Text(if(a.s("date").isNotBlank() && a.s("date")!=review.s("date")) "${review.s("date")} → ${a.s("date")}" else review.s("date"))
                    val zone=a.s("zone",review.s("zone"))
                    if(a.optBoolean("clearTime"))Text("移除具体时刻")
                    for((key,label) in listOf("occurredAt" to "发生时刻","startAt" to "开始","endAt" to "结束")) {
                        if(a.s(key).isNotBlank())Text("$label ${formatInstant(a.s(key),zone)}")
                    }
                    a.optJSONObject("fields")?.let{changed->
                        changed.keys().forEach{field->Text("$field：${review.optJSONObject("fields")?.s(field,"空") ?: "空"} → ${changed.s(field,"空")}")}
                    }
                    if (index != steps.lastIndex) HorizontalDivider(color = colors.outlineVariant)
                } else {
                    val label = when {
                        edited.optBoolean("imageImport") && step.s("actionId")=="atlas.createObject" && a.s("type")=="METRIC" ->
                            "保存到新建的「${a.s("title")}」"
                        else -> "${actionName(step.s("actionId"))} ${a.s("title")}".trim()
                    }
                    Text(label)
                    if (index != steps.lastIndex) HorizontalDivider(color = colors.outlineVariant)
                }
            }
            if(!needsMetricSelection) {
                val totals = PlanReview.totals(edited,objects)
                if (totals.isNotEmpty()) {
                    val tokens = LocalAtlasTokens.current
                    val leftBg = compositeOverBackground(colors.primaryContainer.copy(alpha = 0.72f), colors.surface)
                    val rightBg = compositeOverBackground(tokens.dawnGlow.copy(alpha = 0.16f), colors.surface)
                    val totalInk = readableAgainstAll(colors.onPrimaryContainer, listOf(leftBg, rightBg))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.horizontalGradient(listOf(colors.primaryContainer.copy(alpha = 0.72f), tokens.dawnGlow.copy(alpha = 0.16f))),
                                MaterialTheme.shapes.medium
                            )
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        AtlasDualPillAccent(height = 18.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            totals.forEach { Text(it, style = MaterialTheme.typography.titleMedium, color = totalInk) }
                        }
                    }
                }
            }
            val missingAmounts = if (edited.optBoolean("imageImport")) {
                steps.count { step ->
                    val args = step.optJSONObject("args") ?: return@count false
                    step.s("actionId")=="atlas.record" && args.s("value").isBlank() &&
                        Units.currency(PlanReview.unit(PlanReview.metric(edited,args,objects)))=="CNY"
                }
            } else 0
            if (missingAmounts>0) Text("$missingAmounts 笔金额待补，直接保存将保留空值。",style=MaterialTheme.typography.bodyMedium)
            (plan.optJSONArray("impact") ?: JSONArray()).objects().forEach { impact ->
                Text(impact.s("title")+" · "+impact.optLong("count")+" 条记录")
                if(impact.s("oldUnit")!=impact.s("newUnit"))Text(impact.s("oldUnit")+" → "+impact.s("newUnit")+" × "+impact.s("factor"))
                for((key,label) in listOf("addedFields" to "新增字段","removedFields" to "表单移除字段","newRequiredFields" to "新增必填")) {
                    val fields=impact.optJSONArray(key) ?: continue
                    if(fields.length()>0) Text("$label · "+(0 until fields.length()).joinToString("、"){fields.getString(it)})
                }
            }
            if(needsHistory)Pick("历史记录",listOf("recalculate" to "按新规则重算","preserve" to "保留原计算结果"),historyMode){historyMode=it}
            if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error,modifier=Modifier.testTag("plan-error"))
            if(validation.isNotBlank())Text(validation,color=MaterialTheme.colorScheme.error)
            HorizontalDivider(color = colors.outlineVariant)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                ActionRow {
                TextButton(enabled=!busy,onClick=onCancel){Text("取消")}
                Button(
                    modifier = Modifier.testTag("plan-confirm"),
                    enabled=!busy && !needsMetricSelection && (!needsHistory || historyMode.isNotBlank()),
                    onClick={
                    val invalid=steps.filter{it.s("actionId")=="atlas.record"}.firstOrNull{val a=it.optJSONObject("args") ?: JSONObject();runCatching{LocalDate.parse(a.s("date"))}.isFailure || (a.s("value").isNotBlank() && a.s("value").toBigDecimalOrNull()==null)}
                    if(invalid!=null)validation="请检查记录的数值和发生日期" else {val confirmed=edited.copyJson();if(historyMode.isNotBlank())confirmed.getJSONArray("steps").objects().forEach{it.optJSONObject("args")?.optJSONObject("manifest")?.put("historyMode",historyMode)};onConfirm(confirmed)}
                }){Text(if(busy)"正在保存…" else if(error.isNotBlank())"重试保存" else if(missingAmounts>0)"保留空值并保存" else if(hasRecords || steps.any { it.s("actionId") in setOf("reminder.save", "atlas.editRecord", "plan.manage", "recurring.manage") })"确认保存" else "确认执行")}
                }
            }
        }
    }
}
