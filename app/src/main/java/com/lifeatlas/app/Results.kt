package com.lifeatlas.app

import android.app.NotificationManager
import android.app.AlarmManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

@OptIn(ExperimentalLayoutApi::class)
@Composable fun ExecutionResults(result:JSONObject,objects:List<JSONObject>,onOpen:(String)->Unit,onFact:(JSONObject)->Unit,
    onRetry:(JSONObject)->Unit={},onFactId:(String)->Unit={},onAnalyze:((String)->Unit)?=null,onReminders:(()->Unit)?=null,
    onMetricAnalysis: ((JSONObject) -> Unit)? = null, onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null,
    store: AtlasStore? = null,
    revision: Int = 0,
    onPreviewImage: (String) -> Unit = {},
    onSaveInsight: ((title: String, request: JSONObject) -> Unit)? = null,
    inlineSaveInsight: Boolean = false,
    onOpenReport: ((fileId: String, fileName: String) -> Unit)? = null,
    onOpenAiSettings: (() -> Unit)? = null
) {
    val steps = result.optJSONObject("steps")
    val reasoningText = result.s("_reasoning").trim()
    val answerText = result.s("answer").trim()
    val hasNaturalAnswer = answerText.isNotBlank()
    val savedMemories = remember(result) {
        result.optJSONArray("_savedMemories")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf(String::isNotBlank) }
        }.orEmpty()
    }
    if (reasoningText.isNotBlank()) {
        ReasoningDisclosureBar(reasoning = reasoningText)
    }
    if (hasNaturalAnswer) {
        ChatMarkdownText(
            markdown = answerText,
            modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp)
        )
    }
    if (savedMemories.isNotEmpty()) {
        MemorySavedChips(labels = savedMemories, onOpenAiSettings = onOpenAiSettings)
    }
    if (steps == null) return
    val receipts = remember(result) {
        steps.keys().asSequence().mapNotNull(steps::optJSONObject)
            .filter { it.has("eventId") && it.has("metricId") && it.s("id").isNotEmpty() }.toList()
    }
    var expanded by remember(result) { mutableStateOf(false) }
    val openShortcuts = mutableListOf<Pair<String, String>>()
    Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
        if (receipts.isNotEmpty()) OutlinedCard(Modifier.fillMaxWidth()) {
            val shown = if (expanded) receipts else receipts.take(3)
            shown.forEachIndexed { index, row ->
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                SavedRecordRow(row, objects,
                    onAnalyze = onMetricAnalysis?.let { open -> { open(row) } }) { onFactId(row.s("id")) }
            }
            if (receipts.size > 3) TextButton(onClick = { expanded = !expanded }, modifier = Modifier.padding(horizontal = 4.dp)) {
                Text(if (expanded) "收起" else "展开其余 ${receipts.size - 3} 条")
            }
            val eventId = receipts.map { it.s("eventId") }.distinct().singleOrNull()
            if (onAnalyze != null && eventId != null && (receipts.size > 1 || onMetricAnalysis == null)) TextButton(
                onClick = { onAnalyze(eventId) }, modifier = Modifier.padding(horizontal = 4.dp)
            ) {
                AtlasGlyph(AtlasSymbol.Analysis, size = 17.dp)
                Spacer(Modifier.width(6.dp))
                Text("查看事件分析")
            }
        }
        if(result.has("retryPlan"))OutlinedButton(onClick={onRetry(result.getJSONObject("retryPlan"))}){Text("重试剩余操作")}

    val openedIds = mutableSetOf<String>()
        val retainedBalanceKeys = remember(result) { retainedBalanceProjectionKeys(steps) }
        steps.keys().forEach { key ->
            val saved = steps.optJSONObject(key) ?: return@forEach
            val value = if (store != null && LiveReadActions.requiresCurrentData(saved)) {
                val request = LiveReadActions.requestFor(saved)
                if (request == null) {
                    Text("这条旧结果缺少查询条件。重新查询即可查看最新数据。")
                    return@forEach
                }
                val loaded = rememberUpdatedResult(store, saved, revision) {
                    LiveReadActions.replay(store, request)
                } ?: return@forEach
                loaded.getOrNull() ?: run {
                    Text("暂时读不到这条结果。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    return@forEach
                }
            } else saved
            if (store != null) {
                val fileIds = listOf(value.s("workspaceFileId")) +
                    value.optJSONArray("files")?.objects().orEmpty().map { it.s("id") }
                fileIds.filter(String::isNotBlank).distinct().forEach { fileId ->
                    WorkspaceFileReceipt(store, fileId, revision.toLong(), onOpenRecords, onOpenReport = onOpenReport)
                }
            }
            val savableRequest = if (onSaveInsight != null) LiveReadActions.requestFor(saved) else null
            if (value.optBoolean("exploration")) ExplorationResult(value, onOpenRecords, collapsible = hasNaturalAnswer)
            value.optJSONObject("analysis")?.let { ChatAnalysisCard(it, onOpenRecords) }
            value.optJSONObject("savedEvent")?.let { event ->
                val title = eventTitle("text", event.s("raw_input"), "文字记录")
                val status = event.s("receiptStatus")
                val mediaList = event.optJSONArray("media")?.objects().orEmpty()
                val mediaHint = if (mediaList.isNotEmpty()) "${mediaList.size} 张照片" else null
                val time = listOfNotNull(
                    timelineTime(event, includeDate = true).ifBlank { event.s("local_date") }.takeIf(String::isNotBlank),
                    mediaHint,
                    status.ifBlank { "原话已留下" }.takeIf(String::isNotBlank)
                ).joinToString(" · ")
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                ResultRow(title, if (status == "已删除") "已删除" else "原话已留下", time, {
                                    if (status != "已删除") onFact(event)
                                })
                            }
                            if (onAnalyze != null && status != "已删除") {
                                AtlasIconButton(AtlasSymbol.Analysis, "查看事件分析", { onAnalyze(event.s("id")) })
                            }
                        }
                        if (mediaList.isNotEmpty() && status != "已删除") {
                            Box(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
                                EventMediaGallery(media = mediaList, onPreviewImage = onPreviewImage)
                            }
                        }
                    }
                }
            }
            value.optJSONObject("reminder")?.let { reminder ->
                ReminderReceipt(reminder, onReminders)
            }
            value.optJSONArray("reminders")?.objects()?.let { reminders ->
                if (reminders.isEmpty()) Text("还没有提醒。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                else OutlinedCard(Modifier.fillMaxWidth()) {
                    reminders.take(8).forEachIndexed { index, reminder ->
                        if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                        if (onReminders != null) ResultRow(reminder.s("title"), "", reminderSchedule(reminder), onReminders)
                        else Text(reminder.s("title") + " · " + reminderSchedule(reminder), Modifier.padding(12.dp))
                    }
                }
                if (onReminders != null) TextButton(onClick = onReminders) { Text("查看提醒") }
            }
            if(value.has("duration"))Text("有效时长 ${value.s("duration")} ${value.s("unit")}")
            if(value.has("update")){val release=value.getJSONObject("update");Text("可更新至 ${release.s("versionName",release.optLong("versionCode").toString())}")}
            if(value.has("points")){
                val points=value.getJSONArray("points").objects()
                val spending=value.optBoolean("dailySpending")
                if(spending) Text("每日支出净额",style=MaterialTheme.typography.titleMedium)
                if(points.none{!it.isNull("value")}) Text("所选时段没有可绘制的数值")
                else {
                    val metricId = value.s("metricId")
                    val metricTitle = objects.firstOrNull { it.s("id") == metricId }?.s("title").orEmpty()
                    val config = objects.firstOrNull { it.s("id") == metricId }?.let { JSONObject(it.s("config", "{}")) }
                    Trend(points, value.s("unit"), value.s("chart","line"), breakAtMissing = spending,
                        decimals = displayPlaces(config),
                        onOpenRecords = onOpenRecords?.takeIf { metricId.isNotBlank() }?.let { open -> { day ->
                            open(AnalysisRecordsRequest(day, day, AnalysisRecordKind.VALUE, metricId, metricTitle))
                        } })
                }
                if(spending) Text("无记录 ${value.optInt("emptyDays")} 天，金额待补充 ${value.optInt("incompleteDays")} 天。缺失日期留空。",
                    style=MaterialTheme.typography.bodySmall)
            }

            if(value.has("records")) {
                QueryRecords(value, objects, onFact, onOpenRecords, hideSummary = hasNaturalAnswer, collapsible = hasNaturalAnswer)
            }
            if(value.has("method") && (value.has("metricId") || value.has("querySummary")) && !value.has("records")) {
                val metric = objects.firstOrNull { it.s("id") == value.s("metricId") }
                val method = value.s("method")
                val places = if (method == "COUNT") null
                    else displayPlaces(metric?.let { JSONObject(it.s("config", "{}")) })
                val lookup = value.optJSONObject("lookup")?.let(RecordFilter::fromJson)
                val fullLookup = value.optJSONObject("fullLookup")?.let(RecordFilter::fromJson) ?: lookup
                val cardTitle = metric?.s("title") ?: "统计结果"
                val evidence = fullLookup?.recordsRequest(cardTitle) ?: value.metricAggregateRecords(cardTitle)
                val selectedId = lookup?.recordId.orEmpty().ifBlank {
                    when (method) {
                        "MIN" -> value.optJSONObject("minRecord")?.s("id").orEmpty()
                        "MAX" -> value.optJSONObject("maxRecord")?.s("id").orEmpty()
                        else -> ""
                    }
                }
                val openRecords = if (evidence != null && onOpenRecords != null && value.optLong("recordCount") > 0L)
                    ({ onOpenRecords(evidence) }) else null
                val clickAction: (() -> Unit)? = when {
                    selectedId.isNotBlank() -> ({ onFactId(selectedId) })
                    else -> openRecords
                }
                OutlinedCard(
                    modifier = (if (clickAction != null) Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = clickAction)
                    else Modifier.fillMaxWidth()).atlasEntrance(key = cardTitle + value.s("value"))
                ) {
                    val colors = MaterialTheme.colorScheme
                    val tokens = LocalAtlasTokens.current
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.linearGradient(
                                    listOf(
                                        colors.primary.copy(alpha = 0.08f),
                                        tokens.dawnGlow.copy(alpha = 0.08f),
                                        colors.surface
                                    )
                                )
                            )
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AtlasDualPillAccent(height = 14.dp)
                            Text(cardTitle, style = MaterialTheme.typography.titleSmall, color = colors.onSurfaceVariant)
                        }
                        val rawVal = value.s("value")
                        val headline = if (rawVal.isBlank() || value.isNull("value")) "暂无数据"
                            else "${displayDecimal(rawVal, places)} ${value.s("unit")}".trim()
                        Text(headline, style = MaterialTheme.typography.headlineMedium, color = colors.primary)
                        val usedCnt = value.optLong("usedCount", value.optLong("count"))
                        val recCnt = value.optLong("recordCount", usedCnt)
                        val missCnt = value.optLong("missingCount", (recCnt - usedCnt).coerceAtLeast(0L))
                        val zeroCnt = value.optLong("zeroCount", 0L)
                        val basisNotes = buildList {
                            add(methodName(method))
                            if (method == "MEAN") add("分母 $usedCnt 条")
                            else if (method == "COUNT") add("$recCnt 条记录")
                            else if (method in aggregateMethods) add("$usedCnt 条参与计算")
                            if (zeroCnt > 0L) add("含 $zeroCnt 条明确为 0")
                            if (missCnt > 0L) add("$missCnt 条未填数值")
                            if (method == "WEIGHTED_MEAN" && recCnt - usedCnt > missCnt) {
                                add("${recCnt - usedCnt - missCnt} 条无有效权重")
                            }
                            if (value.optBoolean("live")) add("含进行中的计时")
                        }.joinToString(" · ")
                        Text(basisNotes, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        if (value.s("querySummary").isNotBlank() && !hasNaturalAnswer) {
                            Text(value.s("querySummary"), style = MaterialTheme.typography.bodyMedium)
                        }
                        if (openRecords != null) {
                            val earliestId = value.optJSONObject("earliestRecord")?.s("id").orEmpty()
                            val openEarliest = if (fullLookup != null && onOpenRecords != null) {
                                { onOpenRecords(fullLookup.copy(ascending = true).recordsRequest("$cardTitle · 最早记录")) }
                            } else if (earliestId.isNotBlank()) {
                                { onFactId(earliestId) }
                            } else null
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                TextButton(
                                    onClick = openRecords,
                                    modifier = Modifier.testTag("open-all-records")
                                ) {
                                    Text("查看相关记录（$recCnt 条）")
                                }
                                if (recCnt > 1L && openEarliest != null) {
                                    TextButton(
                                        onClick = openEarliest,
                                        modifier = Modifier.testTag("open-earliest-record")
                                    ) {
                                        Text("查看最早记录")
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if(value.has("pearson"))OutlinedCard(Modifier.fillMaxWidth()){
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
                    val coefficient=value.s("pearson").toBigDecimalOrNull()?.setScale(3,java.math.RoundingMode.HALF_UP)
                    Text(coefficient?.let{"相关系数 ${it.toPlainString()}"} ?: "无法计算相关系数",style=MaterialTheme.typography.titleMedium)
                    Text("配对样本 ${value.optInt("samplePairs")} 天")
                    Text("${value.s("from")} — ${value.s("to")}",style=MaterialTheme.typography.bodySmall)
                    Text(value.s("definition"),style=MaterialTheme.typography.bodySmall)
                }
            }
            if(value.optBoolean("occupancy")) {
                OutlinedCard(Modifier.fillMaxWidth()){
                    Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
                        val rangeLabel = if (value.s("from").isNotBlank() && value.s("from") == value.s("to")) "${value.s("from")} · 已知时段占用" else "已知时段占用"
                        Text(rangeLabel, style=MaterialTheme.typography.titleMedium)
                        val headline = value.s("readableDuration").ifBlank {
                            value.s("minutes").takeIf { it.isNotBlank() }?.let { "$it 分钟" }.orEmpty()
                        }.ifBlank { "暂无可计算时段" }
                        Text(headline, style=MaterialTheme.typography.headlineSmall)
                        if (value.s("querySummary").isNotBlank()) {
                            Text(value.s("querySummary"), style=MaterialTheme.typography.bodyMedium)
                        }
                        if(value.optInt("untimed")>0) Text("${value.optInt("untimed")} 条缺少起止时间，无法判断是否重叠")
                    }
                }
            }
            if(value.has("cashflow")) {
                val flows=value.getJSONArray("cashflow").objects()
                val onlyExpense=value.optBoolean("onlyExpense")
                if(flows.isEmpty()) Text(if(onlyExpense) "所选日期没有支出记录" else "所选日期没有收支记录")
                flows.forEach { flow ->
                    val unit=flow.s("unit")
                    val spendingItems=flow.optJSONArray("spending")?.objects().orEmpty()
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            if(!onlyExpense) Text("收入 "+flow.s("income","暂无数值")+
                                if(flow.has("income") && !flow.isNull("income")) " $unit" else "")
                            Text("支出净额 "+flow.s("expense","暂无数值")+
                                if(flow.has("expense") && !flow.isNull("expense")) " $unit" else "")
                            if(spendingItems.isNotEmpty()) {
                                Text("分类明细",style=MaterialTheme.typography.labelMedium)
                                spendingItems.forEach { item ->
                                    Text("· ${item.s("title")}：${item.s("value")} $unit".trim())
                                }
                            }
                            if(!onlyExpense) Text("已记录净额 "+flow.s("net","待补充")+
                                if(flow.has("net") && !flow.isNull("net")) " $unit" else "")
                            if(flow.optLong("missingCount")>0 || value.optLong("missingCount")>0) {
                                Text("${maxOf(flow.optLong("missingCount"), value.optLong("missingCount"))} 笔金额待补充")
                            }
                            Text("${value.s("from")} — ${value.s("to")}",style=MaterialTheme.typography.bodySmall)
                            if(value.optBoolean("includeBasis")) Text("支出扣除退款，转账不计入",style=MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            if(value.has("transferAmount")) OutlinedCard(Modifier.fillMaxWidth()){
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
                    val from=objects.firstOrNull{it.s("id")==value.s("fromMetricId")}?.s("title") ?: "转出账户"
                    val to=objects.firstOrNull{it.s("id")==value.s("toMetricId")}?.s("title") ?: "转入账户"
                    val unit=value.s("unit").let{if(it=="CNY") "元" else it}
                    if (value.optBoolean("transferDeleted")) Text("转账已删除")
                    else {
                        Text("已记录转账 ${value.s("transferAmount")} $unit")
                        Text("$from → $to")
                        Text(value.s("date"),style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if(value.optBoolean("transferAudit") || value.optBoolean("duplicateRemoval")) {
                Text(value.s("message"),style=MaterialTheme.typography.titleMedium)
            }
            if(value.optBoolean("spendingShare")) OutlinedCard(Modifier.fillMaxWidth()){
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
                    val percentage=value.s("percentage").toBigDecimalOrNull()?.setScale(2,java.math.RoundingMode.HALF_UP)
                    Text(percentage?.let{"支出占比 ${it.stripTrailingZeros().toPlainString()}%"} ?: value.s("reason"),
                        style=MaterialTheme.typography.titleMedium)
                    if(percentage!=null) Text("${value.s("selected")} 元 / ${value.s("total")} 元")
                    Text("${value.s("from")} — ${value.s("to")}",style=MaterialTheme.typography.bodySmall)
                }
            }
            if(value.optBoolean("balanceProjection") && key in retainedBalanceKeys) OutlinedCard(Modifier.fillMaxWidth()){
                val colors = MaterialTheme.colorScheme
                val tokens = LocalAtlasTokens.current
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.horizontalGradient(listOf(colors.primary.copy(alpha = 0.08f), tokens.dawnGlow.copy(alpha = 0.09f)))
                        )
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ){
                    val unit = value.s("unit").let { if (it == "CNY") "元" else it }
                    val account = value.s("displayName").ifBlank { value.s("account", "账户") }
                    val isLiveBalance = value.optBoolean("liveBalance")
                    val heading = if (isLiveBalance) "$account · 当前实时余额" else "$account · ${value.s("asOf")} 余额"
                    Text(heading, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                    val amount = value.s("value")
                    Text(if (amount.isBlank()) value.s("reason", "余额待核对") else "$amount $unit",
                        style = MaterialTheme.typography.headlineSmall, color = colors.primary)
                    val anchorDate = value.s("anchorDate")
                    val subNote = when {
                        isLiveBalance && anchorDate.isNotBlank() -> "随最新流水自动更新 · 实测于 $anchorDate"
                        anchorDate.isNotBlank() -> "实测于 $anchorDate"
                        isLiveBalance -> "随最新流水自动更新"
                        else -> ""
                    }
                    if (subNote.isNotBlank()) {
                        Text(subNote, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
            }
            if(value.optBoolean("workflowSaved")) OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text("自动化工作流 · ${value.s("workflowTitle")}",style=MaterialTheme.typography.titleMedium)
                    Text(value.s("message","已启用，后续记录满足条件时将自动执行"),style=MaterialTheme.typography.bodySmall)
                }
            }
            val isPlanReceipt = value.s("message").isNotBlank() && (
                value.optBoolean("completed") || value.optBoolean("toggled") ||
                    value.optBoolean("created") || value.optBoolean("updated") ||
                    value.optBoolean("failed") || value.optBoolean("madeUp") ||
                    value.optBoolean("excused") || value.optBoolean("frozen") ||
                    value.optBoolean("globalVacation") || value.optBoolean("deleted") ||
                    value.optBoolean("createdReward") || value.optBoolean("redeemed") ||
                    value.optBoolean("deletedReward")
                ) && (value.has("planId") || value.has("plan") || value.has("starlightPoints") ||
                value.has("reward") || value.has("rewardId") || value.has("globalVacation"))
            if (isPlanReceipt) {
                val colors = MaterialTheme.colorScheme
                val delta = value.optInt("delta", 0)
                val starlight = if (value.has("starlightPoints")) value.optInt("starlightPoints") else null
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        AtlasIconBadge(
                            symbol = AtlasSymbol.Plan,
                            tint = colors.primary,
                            containerColor = colors.primaryContainer.copy(alpha = 0.65f),
                            size = 34.dp,
                            iconSize = 18.dp
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(value.s("message"), style = MaterialTheme.typography.titleSmall)
                            if (starlight != null) {
                                Text(
                                    "当前星辉 $starlight",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                        }
                        if (delta != 0) {
                            val badgeColor = if (delta > 0) colors.primary else colors.error
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = badgeColor.copy(alpha = 0.12f)
                            ) {
                                Text(
                                    text = if (delta > 0) "+$delta 星辉" else "$delta 星辉",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = badgeColor,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }
            val isRecurringReceipt = value.s("message").isNotBlank() && (
                value.optBoolean("savedBudget") || value.optBoolean("clearedBudget") ||
                    value.optBoolean("savedRule") || value.optBoolean("deletedRule")
                )
            if (isRecurringReceipt) {
                val colors = MaterialTheme.colorScheme
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        AtlasIconBadge(
                            symbol = AtlasSymbol.Change,
                            tint = colors.tertiary,
                            containerColor = colors.tertiary.copy(alpha = 0.14f),
                            size = 34.dp,
                            iconSize = 18.dp
                        )
                        Text(value.s("message"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    }
                }
            }
            if (inlineSaveInsight && savableRequest != null && onSaveInsight != null &&
                (value.optBoolean("exploration") || value.has("method") || value.has("cashflow") ||
                    value.has("pearson") || value.optBoolean("balanceProjection") || value.optBoolean("spendingShare"))) {
                val suggestedTitle = suggestInsightTitle(value, objects)
                SaveInsightActionBar(suggestedTitle = suggestedTitle) { finalTitle ->
                    onSaveInsight(finalTitle, savableRequest)
                }
            }
            val id = value.s("id")
            val target = objects.firstOrNull { it.s("id") == id }
            val objType = value.s("type").ifBlank { target?.s("type").orEmpty() }
            val isArchived = value.optBoolean("archived") || target?.optInt("archived") == 1
            val navigableContainer = objType in setOf("VIEW", "DASHBOARD", "WORKSPACE", "PROJECT", "FOLDER") || value.has("pluginId")
            if (id.isNotEmpty() && !isArchived && navigableContainer &&
                !value.has("workspaceFileId") && !value.optBoolean("workflowSaved") &&
                !value.has("workflowTitle") && openedIds.add(id)) {
                val label = target?.s("title")?.takeIf(String::isNotBlank) ?: value.s("title", "结果")
                openShortcuts += id to label
            }
        }
        if (openShortcuts.isNotEmpty()) {
            val colors = MaterialTheme.colorScheme
            val tokens = LocalAtlasTokens.current
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                openShortcuts.take(4).forEach { (targetId, label) ->
                    Surface(
                        onClick = { onOpen(targetId) },
                        shape = MaterialTheme.shapes.small,
                        color = colors.surfaceContainerLow,
                        border = androidx.compose.foundation.BorderStroke(1.dp, tokens.controlBorder)
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            AtlasGlyph(AtlasSymbol.Folder, colors.primary, size = 14.dp)
                            Text("查看 $label", style = MaterialTheme.typography.labelMedium, color = colors.onSurface)
                        }
                    }
                }
            }
        }
    }
}

/**
 * 已完成对话的极简可折叠思考过程条：默认克制折叠为单行，点击丝滑展开查看完整推理过程。
 */
@Composable
private fun ReasoningDisclosureBar(reasoning: String) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    var expanded by remember(reasoning) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Surface(
            onClick = { expanded = !expanded },
            modifier = Modifier.testTag("reasoning-toggle"),
            shape = RoundedCornerShape(12.dp),
            color = colors.surfaceContainerLow.copy(alpha = 0.78f),
            border = BorderStroke(1.dp, tokens.controlBorder.copy(alpha = 0.8f))
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AtlasGlyph(AtlasSymbol.Ai, colors.primary, size = 14.dp)
                Text(
                    if (expanded) "收起思考过程" else "已深度思考 · 查看过程",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant
                )
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(tween(180)) + expandVertically(tween(220)),
            exit = fadeOut(tween(150)) + shrinkVertically(tween(180))
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth().testTag("reasoning-content"),
                shape = RoundedCornerShape(14.dp),
                color = colors.surfaceContainerLow.copy(alpha = 0.65f),
                border = BorderStroke(1.dp, tokens.controlBorder.copy(alpha = 0.65f))
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        Modifier
                            .width(2.dp)
                            .heightIn(min = 24.dp)
                            .background(colors.primary.copy(alpha = 0.35f), RoundedCornerShape(2.dp))
                    )
                    ChatMarkdownText(
                        markdown = reasoning.trim(),
                        modifier = Modifier.weight(1f),
                        selectable = true,
                        compact = true,
                        muted = true
                    )
                }
            }
        }
    }
}

/**
 * 对同一轮执行步骤中的余额卡片按账户去重，按步骤自然序只保留最后一次（最新推算）的步骤键，
 * 避免同一轮回答下重复渲染两张相同的账户余额卡片。
 */
internal fun retainedBalanceProjectionKeys(steps: JSONObject): Set<String> {
    val stepKeyRegex = Regex("""^(.*?)(\d+)$""")
    val sortedKeys = steps.keys().asSequence().toList().sortedWith(
        compareBy<String>(
            { key -> stepKeyRegex.matchEntire(key)?.groupValues?.get(1) ?: key },
            { key -> stepKeyRegex.matchEntire(key)?.groupValues?.get(2)?.toLongOrNull() ?: Long.MIN_VALUE },
            { it }
        )
    )
    val lastKeyByAccount = linkedMapOf<String, String>()
    sortedKeys.forEach { key ->
        val step = steps.optJSONObject(key) ?: return@forEach
        if (!step.optBoolean("balanceProjection")) return@forEach
        val accountId = step.s("snapshotMetricId").trim().ifBlank {
            step.s("displayName").trim().ifBlank { step.s("account").trim() }.lowercase()
        }.ifBlank { key }
        val asOfTag = if (step.optBoolean("liveBalance")) "live" else step.s("asOf").trim()
        lastKeyByAccount["$accountId|$asOfTag"] = key
    }
    return lastKeyByAccount.values.toSet()
}

internal fun buildExplorationDisclosureLabel(result: JSONObject): String {
    val lines = result.s("querySummary").lineSequence().map(String::trim).filter(String::isNotBlank).toList()
    val highlight = lines.lastOrNull { line ->
        !line.matches(Regex("""\d{4}-\d{2}-\d{2}\s*[—–-]\s*\d{4}-\d{2}-\d{2}""")) &&
            line != "全部" && line != "汇总"
    }?.take(28).orEmpty()
    return if (highlight.isNotBlank()) "分析依据 · $highlight" else "查看分析依据"
}

internal fun buildQueryRecordsDisclosureLabel(result: JSONObject): String {
    val recordsCount = result.optJSONArray("records")?.length() ?: 0
    val totalCount = result.optLong("totalCount", recordsCount.toLong()).coerceAtLeast(recordsCount.toLong())
    return if (totalCount > recordsCount) {
        "依据记录 · 共 $totalCount 条"
    } else {
        "依据记录 · $recordsCount 条"
    }
}

@Composable
private fun EvidenceDisclosurePill(
    label: String,
    expanded: Boolean,
    tag: String,
    onToggle: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    Surface(
        onClick = onToggle,
        modifier = Modifier.testTag(tag),
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainerLow.copy(alpha = 0.78f),
        border = BorderStroke(1.dp, tokens.controlBorder.copy(alpha = 0.8f))
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            AtlasGlyph(AtlasSymbol.Analysis, colors.primary, size = 14.dp)
            Text(
                if (expanded) "收起 · $label" else "$label · 查看",
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ExplorationResult(
    result: JSONObject,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?,
    collapsible: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val summary = result.s("querySummary")
    val args = result.optJSONObject("_readRequest")?.optJSONObject("args")
    val cells = result.optJSONObject("cells")
    val linkBg = compositeOverBackground(colors.primaryContainer.copy(alpha = 0.42f), colors.surface)
    val linkColor = readableColor(colors.primary, linkBg)
    val linkStyles = TextLinkStyles(
        style = SpanStyle(
            color = linkColor,
            fontWeight = FontWeight.SemiBold,
            textDecoration = TextDecoration.Underline,
            background = colors.primaryContainer.copy(alpha = 0.42f)
        ),
        focusedStyle = SpanStyle(
            color = colors.onPrimary,
            fontWeight = FontWeight.Bold,
            textDecoration = TextDecoration.Underline,
            background = colors.primary
        ),
        hoveredStyle = SpanStyle(
            color = readableColor(colors.primary, colors.primaryContainer),
            fontWeight = FontWeight.SemiBold,
            textDecoration = TextDecoration.Underline,
            background = colors.primaryContainer
        ),
        pressedStyle = SpanStyle(
            color = colors.onPrimary,
            fontWeight = FontWeight.Bold,
            textDecoration = TextDecoration.Underline,
            background = colors.primary
        )
    )
    data class EvidenceEntry(val label: String, val snippet: String, val request: AnalysisRecordsRequest)
    val evidenceEntries = remember(result, summary, args, cells) {
        if (args == null || cells == null) emptyList()
        else buildList {
            result.optJSONArray("summaryLinks")?.objects()?.forEach { link ->
                val id = link.s("id")
                val cell = cells.optJSONObject(id) ?: return@forEach
                val start = link.optInt("start", -1)
                val end = link.optInt("end", -1)
                if (start in 0 until end && end <= summary.length) {
                    val req = explorationRequest(args, id, result.s("from"), result.s("to"), cell.s("label"), cell.s("method"))
                    add(EvidenceEntry(cell.s("label").ifBlank { "依据" }, summary.substring(start, end), req))
                }
            }
        }
    }
    val linked = buildAnnotatedString {
        append(summary)
        if (onOpenRecords != null && args != null && cells != null) {
            result.optJSONArray("summaryLinks")?.objects()?.forEach { link ->
                val id = link.s("id")
                val cell = cells.optJSONObject(id) ?: return@forEach
                val start = link.optInt("start", -1)
                val end = link.optInt("end", -1)
                if (start in 0 until end && end <= length) {
                    addLink(LinkAnnotation.Clickable(id, styles = linkStyles, linkInteractionListener = {
                        onOpenRecords(explorationRequest(args, id, result.s("from"), result.s("to"), cell.s("label"), cell.s("method")))
                    }), start, end)
                }
            }
        }
    }
    var showEvidenceSheet by remember(result) { mutableStateOf(false) }
    var cardExpanded by remember(result, collapsible) { mutableStateOf(!collapsible) }
    val disclosureLabel = remember(result) { buildExplorationDisclosureLabel(result) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (collapsible) {
            EvidenceDisclosurePill(
                label = disclosureLabel,
                expanded = cardExpanded,
                tag = "exploration-disclosure-toggle",
                onToggle = { cardExpanded = !cardExpanded }
            )
        }
        AnimatedVisibility(
            visible = cardExpanded,
            enter = fadeIn(tween(180)) + expandVertically(tween(220)),
            exit = fadeOut(tween(150)) + shrinkVertically(tween(180))
        ) {
            OutlinedCard(Modifier.fillMaxWidth().atlasEntrance(key = summary.hashCode())) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AtlasDualPillAccent(height = 14.dp)
                        Text("分析依据", style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
                    }
                    Text(linked, style = MaterialTheme.typography.bodyMedium)
                    val openEvidence = onOpenRecords
                    if (openEvidence != null && evidenceEntries.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                if (evidenceEntries.size == 1) openEvidence(evidenceEntries.single().request)
                                else showEvidenceSheet = true
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                            modifier = Modifier.heightIn(min = 36.dp).testTag("exploration-evidence-action")
                        ) {
                            Text(if (evidenceEntries.size == 1) "核对原始记录" else "核对全部依据（${evidenceEntries.size} 项）")
                        }
                    }
                }
            }
        }
    }
    if (showEvidenceSheet && onOpenRecords != null) {
        AlertDialog(
            onDismissRequest = { showEvidenceSheet = false },
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            title = { Text("选择依据查看原始记录") },
            text = {
                LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    itemsIndexed(evidenceEntries) { index, item ->
                        if (index > 0) HorizontalDivider()
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(role = Role.Button) {
                                    showEvidenceSheet = false
                                    onOpenRecords(item.request)
                                }
                                .padding(horizontal = 4.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(item.label, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(item.snippet, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            AtlasGlyph(AtlasSymbol.Next, colors.onSurfaceVariant, size = 15.dp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showEvidenceSheet = false }) { Text("关闭") }
            }
        )
    }
}

@Composable
private fun rememberUpdatedResult(store: AtlasStore, input: JSONObject, revision: Int, read: () -> JSONObject?): Result<JSONObject?>? =
    key(store, input, revision) {
        val result by produceState<Result<JSONObject?>?>(null) {
            value = withContext(Dispatchers.IO) {
                try {
                    Result.success(read())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }
        result
    }

@Composable
private fun ReminderReceipt(reminder: JSONObject, onReminders: (() -> Unit)?) {
    val context = LocalContext.current
    val notifications = context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
    val exact = context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    val status = when {
        !notifications -> "开启通知后可收到提醒"
        !exact -> "系统省电时提醒可能延后"
        else -> ""
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        if (onReminders != null) ResultRow(reminder.s("title"), "", reminderSchedule(reminder), onReminders)
        else Text(reminder.s("title") + " · " + reminderSchedule(reminder), Modifier.padding(14.dp))
        if (status.isNotBlank()) Text(status, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal fun resolveRecordFeedbackValue(row: JSONObject, objects: List<JSONObject>): String {
    val receiptDisplay = row.s("displayValue").trim()
    if (receiptDisplay.isNotBlank() && receiptDisplay != "待补数值") return receiptDisplay
    val metric = objects.firstOrNull { it.s("id") == row.s("metricId").ifBlank { row.s("metric_id") } }
    val config = JSONObject(metric?.s("config", "{}") ?: row.s("metric_config", "{}"))
    val rawUnit = row.s("unit").ifBlank { config.s("unit") }
    val startAt = row.s("startAt").ifBlank { row.s("start_at") }
    val endAt = row.s("endAt").ifBlank { row.s("end_at") }
    val numeric = row.s("value").toBigDecimalOrNull() ?: row.s("raw_value").toBigDecimalOrNull()
    val fields = row.optJSONObject("fields") ?: runCatching { JSONObject(row.s("fields_json", "{}")) }.getOrDefault(JSONObject())
    val formatted = formatDisplayValueWithFields(numeric, rawUnit, startAt, endAt, fields, config)
    if (formatted != "待补数值") return formatted
    val hasFilledDetails = extractDisplayFields(fields, config).isNotEmpty() || fields.s("_recordTitle").isNotBlank()
    val isCurrency = config.s("role") in setOf("expense", "income", "balance", "accountChange") ||
        Units.currency(rawUnit) == "CNY"
    return when {
        isCurrency -> "金额未填"
        hasFilledDetails -> "已记录"
        else -> "未填数值"
    }
}

@Composable
private fun SavedRecordRow(row: JSONObject, objects: List<JSONObject>, onAnalyze: (() -> Unit)?, onClick: () -> Unit) {
    val metric = objects.firstOrNull { it.s("id") == row.s("metricId") }
    val config = remember(metric, row) { JSONObject(metric?.s("config", "{}") ?: row.s("metric_config", "{}")) }
    val fields = remember(row) { row.optJSONObject("fields") ?: runCatching { JSONObject(row.s("fields_json", "{}")) }.getOrDefault(JSONObject()) }
    val metricTitle = row.s("metricTitle").ifBlank { metric?.s("title") ?: "记录" }
    val title = row.s("recordTitle").ifBlank { fields.s("_recordTitle") }.ifBlank { metricTitle }
    val receiptStatus = row.s("receiptStatus")
    val value = resolveRecordFeedbackValue(row, objects)
    val start = row.s("startAt").ifBlank { row.s("start_at") }
    val end = row.s("endAt").ifBlank { row.s("end_at") }
    val zone = row.s("zone", java.time.ZoneId.systemDefault().id)
    val numVal = row.s("value").toBigDecimalOrNull() ?: row.s("raw_value").toBigDecimalOrNull()
    val distinctSpan = if (hasDistinctStoredDuration(numVal, row.s("unit").ifBlank { config.s("unit") }, start, end, fields)) {
        intervalSpanSeconds(start, end)?.let { sec ->
            "区间 " + formatReadableDuration(java.math.BigDecimal(sec).divide(java.math.BigDecimal(3600), 6, java.math.RoundingMode.HALF_UP), "小时")
        }
    } else null
    val period = if (start.isNotBlank() && end.isNotBlank()) {
        formatInstant(start, zone) + " → " + formatInstant(end, zone)
    } else if (row.s("occurredAt").isNotBlank()) formatInstant(row.s("occurredAt"), zone) else row.s("date")
    val extraFields = row.optJSONArray("displayFields")?.objects().orEmpty().ifEmpty { extractDisplayFields(fields, config) }
        .take(2).joinToString(" · ") { "${it.s("title")} ${it.s("value")}" }.takeIf { numVal != null && it.isNotBlank() }
    val triggeredHint = row.optJSONArray("triggeredWorkflows")?.objects().orEmpty().flatMap { wf ->
        wf.optJSONArray("executed")?.objects().orEmpty().mapNotNull { ex ->
            val target = listOfNotNull(ex.s("metricTitle").takeIf(String::isNotBlank), ex.s("displayValue").takeIf(String::isNotBlank)).joinToString(" ")
            target.takeIf(String::isNotBlank)?.let { "已自动触发：$it" }
        }
    }.joinToString(" · ").takeIf(String::isNotBlank)
    val metricTitleClean = metricTitle.trim()
    val titleClean = title.trim()
    val redundantMetricSubtitle = metricTitleClean == titleClean ||
        titleClean.startsWith(metricTitleClean) ||
        metricTitleClean.startsWith(titleClean) ||
        titleClean.removeSuffix("余额").removeSuffix("存款") == metricTitleClean.removeSuffix("余额").removeSuffix("存款")
    val autoPlanHint = row.optJSONArray("autoCompletedPlans")?.objects().orEmpty().mapNotNull { ap ->
        val pTitle = ap.s("title").trim()
        if (pTitle.isBlank()) return@mapNotNull null
        val d = ap.optInt("delta", 0)
        val prog = ap.s("progress").trim()
        when {
            ap.optBoolean("completed") && d > 0 -> "已自动打卡「$pTitle」+$d 星辉"
            ap.optBoolean("completed") -> "已自动打卡「$pTitle」"
            prog.isNotBlank() -> "计划「$pTitle」本周进度 $prog"
            else -> null
        }
    }.joinToString(" · ").takeIf(String::isNotBlank)
    val detail = listOfNotNull(
        metricTitleClean.takeIf { it.isNotBlank() && !redundantMetricSubtitle },
        distinctSpan,
        period.takeIf(String::isNotBlank),
        extraFields,
        triggeredHint,
        autoPlanHint,
        receiptStatus.takeIf(String::isNotBlank)
    ).joinToString(" · ")
    val flowDirection = remember(row, config) { resolveRecordFlowDirection(row, config) }
    val flowColor = semanticFlowColor(flowDirection, LocalAtlasTokens.current, MaterialTheme.colorScheme)
    val formattedValue = remember(value, flowDirection, numVal) {
        when {
            flowDirection == RecordFlowDirection.INCOME && numVal != null && numVal.signum() > 0 && !value.startsWith("+") && !value.startsWith("-") -> "+$value"
            flowDirection == RecordFlowDirection.EXPENSE && numVal != null && numVal.signum() > 0 && !value.startsWith("-") && !value.startsWith("+") -> "-$value"
            else -> value
        }
    }
    val safeClick = if (receiptStatus == "已删除") ({}) else onClick
    if (onAnalyze == null || receiptStatus == "已删除") ResultRow(title, formattedValue, detail, safeClick, valueColor = flowColor)
    else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { ResultRow(title, formattedValue, detail, safeClick, valueColor = flowColor) }
        AtlasIconButton(AtlasSymbol.Analysis, "查看${metricTitle}分析", onAnalyze)
    }
}

@Composable
private fun QueryRecords(
    result: JSONObject,
    objects: List<JSONObject>,
    onFact: (JSONObject) -> Unit,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?,
    hideSummary: Boolean = false,
    collapsible: Boolean = false
) {
    val records = result.getJSONArray("records").objects()
    val lookup = result.optJSONObject("lookup")?.let(RecordFilter::fromJson)
    val fullLookup = result.optJSONObject("fullLookup")?.let(RecordFilter::fromJson) ?: lookup
    val more = result.optBoolean("hasMore")
    val totalCount = result.optLong("totalCount", records.size.toLong())
    val summary = result.s("querySummary")
    if (records.isEmpty()) {
        if (!hideSummary) {
            val basis = lookup?.let { "${it.order.label} · ${it.rangeLabel()}，" }.orEmpty()
            Text(summary.ifBlank { result.s("reason", "${basis}未查到符合条件的记录。") }, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    var expanded by remember(records) { mutableStateOf(false) }
    var cardExpanded by remember(result, collapsible) { mutableStateOf(!collapsible) }
    val evidence = fullLookup?.recordsRequest("查询记录") ?: result.metricAggregateRecords("查询记录")
    val disclosureLabel = remember(result) { buildQueryRecordsDisclosureLabel(result) }
    val metricConfigById = remember(objects) {
        objects.associate { obj -> obj.s("id") to runCatching { JSONObject(obj.s("config", "{}")) }.getOrDefault(JSONObject()) }
    }
    val tokens = LocalAtlasTokens.current
    val colors = MaterialTheme.colorScheme

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (collapsible) {
            EvidenceDisclosurePill(
                label = disclosureLabel,
                expanded = cardExpanded,
                tag = "query-records-disclosure-toggle",
                onToggle = { cardExpanded = !cardExpanded }
            )
        }
        AnimatedVisibility(
            visible = cardExpanded,
            enter = fadeIn(tween(180)) + expandVertically(tween(220)),
            exit = fadeOut(tween(150)) + shrinkVertically(tween(180))
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (summary.isNotBlank() && !hideSummary) {
                    Text(summary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("query-summary"))
                }
                if ((more || totalCount > records.size) && evidence != null && onOpenRecords != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(
                            onClick = { onOpenRecords(evidence) },
                            modifier = Modifier.testTag("open-all-records")
                        ) { Text("查看全部查询结果") }
                        if (fullLookup != null) {
                            TextButton(
                                onClick = { onOpenRecords(fullLookup.copy(ascending = true).recordsRequest("最早记录")) },
                                modifier = Modifier.testTag("open-earliest-record")
                            ) { Text("查看最早记录") }
                        }
                    }
                }
                val sectionHeader = when {
                    more && totalCount > records.size -> "已列出 ${records.size} 条记录（共 $totalCount 条）"
                    more -> "已列出 ${records.size} 条记录"
                    else -> "查到 ${records.size} 条记录"
                }
                AtlasSectionTitle(sectionHeader)
                lookup?.let {
                    Text("${it.order.label} · ${it.rangeLabel()}", color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium)
                }
                OutlinedCard(Modifier.fillMaxWidth()) {
                    val shown = if (expanded) records else records.take(6)
                    shown.forEachIndexed { index, row ->
                        if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                        val note = row.optInt("is_note") == 1
                        val title = if (note) eventTitle("text", row.s("raw_input"), "文字记录") else recordTitle(row)
                        val value = if (note) "" else recordDisplayValue(row)
                        val time = timelineTime(row, includeDate = true).ifBlank { row.s("local_date") }
                        val detail = (listOf(time) + analysisInputLabels(row)).filter(String::isNotBlank).joinToString("\n")
                        val rowConfig = if (note) null else {
                            metricConfigById[row.s("metric_id").ifBlank { row.s("metricId") }]
                                ?: runCatching { JSONObject(row.s("metric_config", "{}")) }.getOrNull()
                        }
                        val flowColor = if (note) androidx.compose.ui.graphics.Color.Unspecified else {
                            semanticFlowColor(resolveRecordFlowDirection(row, rowConfig), tokens, colors)
                        }
                        ResultRow(title, value, detail, { onFact(row) }, valueColor = flowColor)
                    }
                    if (records.size > 6) TextButton(onClick = { expanded = !expanded }, modifier = Modifier.padding(horizontal = 4.dp)) {
                        Text(if (expanded) "收起" else "展开其余 ${records.size - 6} 条")
                    }
                }
            }
        }
    }
}

internal fun suggestInsightTitle(value: JSONObject, objects: List<JSONObject>): String {
    val metricName = objects.firstOrNull { it.s("id") == value.s("metricId") }?.s("title").orEmpty()
    val summaryLine = value.s("querySummary").lineSequence().firstOrNull()?.trim().orEmpty()
    return when {
        metricName.isNotBlank() && value.has("method") -> "$metricName · ${methodName(value.s("method"))}"
        value.optBoolean("balanceProjection") -> "${value.s("displayName").ifBlank { value.s("account", "账户") }}余额"
        value.has("cashflow") -> "收支汇总洞察"
        value.has("pearson") -> "指标相关性洞察"
        summaryLine.isNotBlank() -> summaryLine.take(18)
        else -> "我的常用洞察"
    }
}

/** 从一条对话结果中提取首个可固定为「常用洞察」的动态查询条件与建议标题，用于收进底部轻操作行。 */
internal fun extractSavableInsightCandidate(
    result: JSONObject,
    objects: List<JSONObject>
): Pair<String, JSONObject>? {
    val steps = result.optJSONObject("steps") ?: return null
    steps.keys().forEach { key ->
        val saved = steps.optJSONObject(key) ?: return@forEach
        val savableRequest = LiveReadActions.requestFor(saved) ?: return@forEach
        if (saved.optBoolean("exploration") || saved.has("method") || saved.has("cashflow") ||
            saved.has("pearson") || saved.optBoolean("balanceProjection") || saved.optBoolean("spendingShare")
        ) {
            return suggestInsightTitle(saved, objects) to savableRequest
        }
    }
    return null
}

/** 收进对话底部轻操作行（「存为洞察 · 复制 · 重试 · 撤销」）的低调固定按钮。 */
@Composable
internal fun SaveInsightTextAction(
    suggestedTitle: String,
    onConfirmSave: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var dialogOpen by remember { mutableStateOf(false) }
    var savedCount by remember { mutableIntStateOf(0) }
    var draftTitle by remember(suggestedTitle) { mutableStateOf(suggestedTitle) }
    val haptics = rememberAtlasHaptics()

    TextButton(
        onClick = {
            draftTitle = suggestedTitle
            dialogOpen = true
        },
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
        modifier = Modifier.heightIn(min = 32.dp).testTag("save-insight-action"),
        colors = ButtonDefaults.textButtonColors(
            contentColor = if (savedCount > 0) colors.primary else colors.onSurfaceVariant
        )
    ) {
        AtlasGlyph(
            AtlasSymbol.Pin,
            if (savedCount > 0) colors.primary else colors.onSurfaceVariant,
            size = 13.dp,
            accentFill = savedCount > 0
        )
        Spacer(Modifier.width(4.dp))
        Text(
            if (savedCount > 0) "已存洞察" else "存为洞察",
            style = MaterialTheme.typography.labelSmall
        )
    }

    if (dialogOpen) {
        AlertDialog(
            onDismissRequest = { dialogOpen = false },
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            title = { Text("存为常用洞察卡片") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将此分析条件固定到分析页，之后每次打开都会按最新记录自动重算。", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    OutlinedTextField(
                        value = draftTitle,
                        onValueChange = { draftTitle = it },
                        label = { Text("洞察名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = draftTitle.trim().isNotEmpty(),
                    onClick = {
                        haptics()
                        dialogOpen = false
                        savedCount++
                        onConfirmSave(draftTitle.trim())
                    }
                ) { Text("固定到分析") }
            },
            dismissButton = {
                TextButton(onClick = { dialogOpen = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun SaveInsightActionBar(
    suggestedTitle: String,
    onConfirmSave: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var dialogOpen by remember { mutableStateOf(false) }
    var savedCount by remember { mutableIntStateOf(0) }
    var draftTitle by remember(suggestedTitle) { mutableStateOf(suggestedTitle) }
    val haptics = rememberAtlasHaptics()
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = {
                draftTitle = suggestedTitle
                dialogOpen = true
            },
            modifier = Modifier.heightIn(min = 44.dp).testTag("save-insight-action")
        ) {
            AtlasGlyph(AtlasSymbol.Pin, colors.primary, size = 15.dp, accentFill = savedCount > 0)
            Spacer(Modifier.width(6.dp))
            Text(if (savedCount > 0) "已存为常用洞察" else "存为常用洞察")
        }
        if (savedCount > 0) {
            AtlasStarBurstCelebration(triggerKey = savedCount, size = 28.dp)
        }
    }
    if (dialogOpen) {
        AlertDialog(
            onDismissRequest = { dialogOpen = false },
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            title = { Text("存为常用洞察卡片") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将此分析条件固定到分析页，之后每次打开都会按最新记录自动重算。", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    OutlinedTextField(
                        value = draftTitle,
                        onValueChange = { draftTitle = it },
                        label = { Text("洞察名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = draftTitle.trim().isNotEmpty(),
                    onClick = {
                        haptics()
                        dialogOpen = false
                        savedCount++
                        onConfirmSave(draftTitle.trim())
                    }
                ) { Text("固定到分析") }
            },
            dismissButton = {
                TextButton(onClick = { dialogOpen = false }) { Text("取消") }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemorySavedChips(
    labels: List<String>,
    onOpenAiSettings: (() -> Unit)?
) {
    val colors = MaterialTheme.colorScheme
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp).testTag("memory-saved-chips"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        labels.forEach { label ->
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = colors.primaryContainer.copy(alpha = 0.56f),
                border = BorderStroke(0.8.dp, colors.primary.copy(alpha = 0.26f)),
                modifier = Modifier.then(
                    if (onOpenAiSettings != null) Modifier.clickable(role = Role.Button, onClick = onOpenAiSettings)
                    else Modifier
                )
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    AtlasGlyph(AtlasSymbol.Ai, colors.primary, size = 12.dp)
                    Text(
                        "已记住：$label",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun ResultRow(
    title: String,
    value: String,
    detail: String,
    onClick: () -> Unit,
    valueColor: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (value.isNotBlank()) Text(
            value,
            Modifier.widthIn(max = 122.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (valueColor == androidx.compose.ui.graphics.Color.Unspecified) colors.onSurface else valueColor,
            textAlign = TextAlign.End
        )
        AtlasGlyph(AtlasSymbol.Next, colors.onSurfaceVariant, size = 15.dp)
    }
}
