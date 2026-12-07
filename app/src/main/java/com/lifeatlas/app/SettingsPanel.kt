package com.lifeatlas.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun settingsPageTitle(id: String): String = when (id) {
    "space" -> "空间管理"
    "quick" -> "快捷记录"
    "recurring" -> "周期账单与预算"
    "appearance" -> "外观"
    "ai" -> "AI 与模型"
    "data" -> "数据管理"
    "files" -> "文件"
    "reminders" -> "提醒"
    "workflow" -> "工作流"
    "update" -> "检查更新"
    "help" -> "使用说明"
    else -> "我的"
}

@Composable
internal fun SettingsHome(
    state: AtlasState,
    allQuickChoices: List<Pair<String, String>> = emptyList(),
    excludedAutoQuickIds: Set<String> = emptySet(),
    aiSummary: String? = null,
    updater: AppUpdateManager? = null,
    onSpace: () -> Unit,
    onPanelChange: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val palette = tokens.chartPalette
    val updateState = updater?.state?.collectAsState()?.value ?: AppUpdateState.Idle
    val metricCount = remember(state.objects) {
        state.objects.count { it.s("type") == "METRIC" && it.optInt("archived") == 0 }
    }
    val activeReminders = remember(state.reminders) { state.reminders.count { it.optInt("enabled") == 1 } }
    val activeWorkflows = remember(state.workflows) { state.workflows.count { it.optInt("enabled") == 1 } }
    val summaryLine = listOfNotNull(
        "$metricCount 个指标",
        if (activeReminders > 0) "$activeReminders 项提醒" else null,
        if (activeWorkflows > 0) "$activeWorkflows 个工作流" else null
    ).joinToString(" · ")

    val supportItems = buildList {
        if (updater?.isSupportedChannel == true) {
            add("update" to AtlasSymbol.Refresh)
        }
        add("help" to AtlasSymbol.Help)
    }

    val groups = listOf(
        "常用" to listOf(
            "space" to AtlasSymbol.Folder,
            "quick" to AtlasSymbol.Entry,
            "recurring" to AtlasSymbol.Change,
            "workflow" to AtlasSymbol.Workflow,
            "ai" to AtlasSymbol.Ai,
            "appearance" to AtlasSymbol.Appearance,
            "reminders" to AtlasSymbol.Calendar
        ),
        "数据" to listOf("files" to AtlasSymbol.File, "data" to AtlasSymbol.Data),
        "关于与更新" to supportItems
    )

    fun badgeColor(id: String): Color = when (id) {
        "space" -> colors.primary
        "quick" -> palette.getOrElse(2) { colors.primary }
        "recurring" -> palette.getOrElse(1) { colors.primary }
        "workflow" -> palette.getOrElse(3) { colors.primary }
        "ai" -> colors.tertiary
        "appearance" -> palette.getOrElse(1) { colors.tertiary }
        "reminders" -> palette.getOrElse(4) { colors.primary }
        "files" -> colors.primary
        "data" -> palette.getOrElse(5) { colors.primary }
        "update" -> colors.primary
        else -> colors.onSurfaceVariant
    }

    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        // 品牌与当前图谱实时摘要卡
        OutlinedCard(Modifier.fillMaxWidth().atlasEntrance(key = "settings-brand-card")) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                colors.primary.copy(alpha = if (tokens.dark) 0.16f else 0.07f),
                                tokens.dawnGlow.copy(alpha = if (tokens.dark) 0.12f else 0.12f)
                            )
                        )
                    )
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                AtlasDawnEmblem(size = 56.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Life Atlas", style = MaterialTheme.typography.titleLarge)
                        Text(
                            "v${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.primary
                        )
                    }
                    Text(summaryLine, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }

        groups.forEach { (title, destinations) ->
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AtlasSectionTitle(title)
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        destinations.forEachIndexed { index, (id, icon) ->
                            if (index > 0) {
                                HorizontalDivider(
                                    Modifier.padding(start = 62.dp, end = 14.dp),
                                    color = colors.outlineVariant.copy(alpha = 0.7f)
                                )
                            }
                            SettingsRow(
                                title = settingsPageTitle(id),
                                icon = icon,
                                tint = badgeColor(id),
                                detail = when (id) {
                                    "quick" -> quickRecordSummary(state.quickConfig, allQuickChoices, excludedAutoQuickIds)
                                    "recurring" -> {
                                        val activeRules = state.recurringRules.count { it.enabled }
                                        val budgetLabel = state.monthlyBudgetCny?.let { "预算 ${displayDecimal(it, 0)} 元" }
                                        listOfNotNull(
                                            if (activeRules > 0) "$activeRules 项周期账单" else null,
                                            budgetLabel
                                        ).joinToString(" · ").ifBlank { null }
                                    }
                                    "workflow" -> if (state.workflows.isEmpty()) null else "$activeWorkflows 项已启用"
                                    "ai" -> aiSummary?.takeIf(String::isNotBlank)
                                    "appearance" -> when (state.theme) {
                                        "light" -> "浅色"
                                        "dark" -> "深色"
                                        else -> "跟随系统"
                                    }
                                    "data" -> state.integrityReport?.let { rep ->
                                        when {
                                            rep.failCount > 0 -> "发现 ${rep.failCount} 项口径异常，点击查看"
                                            rep.warnCount > 0 -> "发现 ${rep.warnCount} 项数据提醒"
                                            else -> "数据一致性自检正常"
                                        }
                                    }
                                    "update" -> when (updateState) {
                                        is AppUpdateState.Available -> "发现新版本 v${updateState.release.versionName}"
                                        is AppUpdateState.ReadyToInstall -> "新版本 v${updateState.release.versionName} 已就绪"
                                        is AppUpdateState.Downloading -> "正在下载更新…"
                                        else -> "当前 v${BuildConfig.VERSION_NAME}"
                                    }
                                    else -> null
                                },
                                onClick = { if (id == "space") onSpace() else onPanelChange(id) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsRow(
    title: String,
    icon: AtlasSymbol,
    detail: String? = null,
    tint: Color = MaterialTheme.colorScheme.primary,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .atlasPressScale(interactionSource, pressedScale = 0.985f)
            .clickable(interactionSource = interactionSource, indication = LocalIndication.current, role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        AtlasIconBadge(
            symbol = icon,
            tint = tint,
            containerColor = tint.copy(alpha = 0.12f),
            size = 36.dp,
            iconSize = 18.dp
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
        }
        AtlasGlyph(AtlasSymbol.Next, colors.onSurfaceVariant, size = 16.dp)
    }
}

@Composable
fun SettingsPanel(
    vm: AtlasModel, panel: String, onExport: (Boolean) -> Unit, onExportArchive: () -> Unit = {}, onCsv: () -> Unit,
    onErrors: () -> Unit, onRestore: () -> Unit, onAiSaved: (() -> Unit)? = null,
    allQuickChoices: List<Pair<String, String>> = emptyList(),
    excludedAutoQuickIds: Set<String> = emptySet(),
    activeAccountNames: List<String> = emptyList(),
    onNewWorkflow: () -> Unit = {},
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null,
    onOpenReport: ((fileId: String, fileName: String) -> Unit)? = null
) {
    val state by vm.ui.collectAsState()
    when (panel) {
        "quick" -> QuickRecordConfigContent(
            config = state.quickConfig,
            allAvailable = allQuickChoices,
            excludedAutoIds = excludedAutoQuickIds,
            onToggleEnabled = vm::setQuickRecordEnabled,
            onSaveSelected = vm::saveQuickRecordSelection,
            onResetRecommended = vm::resetQuickRecordSelection
        )
        "recurring" -> RecurringBudgetPanel(vm, activeAccountNames)
        "appearance" -> ThemeEditor(vm)
        "ai" -> AiSettings(vm, onAiSaved)
        "data" -> DataSettings(vm, state.integrityReport, onExport, onExportArchive, onCsv, onErrors, onRestore)
        "files" -> WorkspaceFilesPanel(vm, state.datasetEpoch, onOpenRecords, onOpenReport = onOpenReport)
        "workflow" -> {
            val colors = MaterialTheme.colorScheme
            val titleByMetricId = remember(state.objects) {
                state.objects.associate { it.s("id") to it.s("title") }
            }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "在首页直接告诉 AI（如「以后每次记咖啡支出时同步触发……」），即可自动创建与管理工作流。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
                if (state.workflows.isEmpty()) {
                    AtlasEmptyState("还没有工作流", "在首页直接告诉 AI 你的自动化需求即可创建。", AtlasSymbol.Workflow)
                } else {
                    state.workflows.forEach { w ->
                        val spec = remember(w.s("spec")) { runCatching { JSONObject(w.s("spec", "{}")) }.getOrNull() }
                        val triggerName = spec?.s("triggerMetricId")?.let { titleByMetricId[it] }.orEmpty()
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    AtlasIconBadge(
                                        symbol = AtlasSymbol.Workflow,
                                        tint = colors.primary,
                                        containerColor = colors.primaryContainer,
                                        size = 34.dp,
                                        iconSize = 17.dp,
                                        contentDescription = "工作流：${w.s("title")}"
                                    )
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(w.s("title"), style = MaterialTheme.typography.titleSmall)
                                        if (triggerName.isNotBlank()) {
                                            Text("触发指标：$triggerName", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                        }
                                    }
                                    Switch(
                                        checked = w.optInt("enabled") == 1,
                                        onCheckedChange = {
                                            vm.action("atlas.setWorkflowStatus", obj("id" to w.s("id"), "enabled" to it), "更新工作流")
                                        }
                                    )
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    TextButton(
                                        onClick = { vm.action("atlas.deleteWorkflow", obj("id" to w.s("id")), "删除工作流") },
                                        colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                                    ) { Text("删除") }
                                }
                            }
                        }
                    }
                }
            }
        }
        "help" -> {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                HelpSection("自然对话与自适应思考", "像聊天一样记账、推算差额、查历史、建文件或分析趋势。在「AI 与模型」可开启「自适应思考」（短句快记极速响应，分析/对账/多图自动切深度思考）或手动指定 6 档思考等级。")
                HelpSection("长期记忆与新对话交接", "对话中说「记住……」「以后不要……」会自动存入长期记忆。点击首页「新对话」瞬间切回干净页面，系统会在后台静默将上一段脉络交接给新对话。")
                HelpSection("星辉计划模式", "在底部「计划」页可创建单次、每日或每周计划：按期完成即获「星辉」积分晋升星阶并兑换自定义心愿奖励，逾期或未完成自动扣除星辉（支持补记返还）；也能直接在首页让 AI 创建与打卡计划。")
                HelpSection("周期账单、预算与账户对账", "在「我的 → 周期账单与预算」可配置房租/订阅每月到期自动入账与月度支出预算条；分析页会在有未关联账户的收支时自动提示并支持一键下钻补绑。")
                HelpSection("完整归档与无损迁移", "在「我的 → 数据管理」可导出完整 ZIP 归档（含主数据、全部对话历史与本地照片原图），换机或重装后一键恢复；也兼容轻量 JSONL 与 CSV。")
                HelpSection("应用内安全更新", "在「我的 → 检查更新」可随时从官方 GitHub Releases 拉取新版本，自动校验 SHA-256 与签名并无损覆盖升级。")
            }
        }
        "update" -> AppUpdatePanel(vm.updater)
    }
}

@Composable
private fun AiSettings(vm: AtlasModel, onSaved: (() -> Unit)?) {
    val state by vm.ui.collectAsState()
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val context = LocalContext.current
    val saved = remember { vm.settings.ai() }
    var endpoint by rememberSaveable { mutableStateOf(saved.endpoint) }
    var model by rememberSaveable { mutableStateOf(saved.model) }
    var key by remember { mutableStateOf(if (saved.authMode == AiAuthMode.API_KEY) saved.key else "") }
    var authModeId by rememberSaveable { mutableStateOf(saved.authMode.id) }
    var oauthAccount by rememberSaveable { mutableStateOf(saved.oauthAccount) }
    var oauthSigningIn by remember { mutableStateOf(false) }
    var oauthStage by remember { mutableStateOf("请在浏览器中完成授权…") }
    var oauthMessage by remember { mutableStateOf("") }
    var oauthError by remember { mutableStateOf(false) }
    var thinkingLevelId by rememberSaveable { mutableStateOf(saved.thinkingLevel.id) }
    var customHeadersText by rememberSaveable { mutableStateOf(formatCustomHeadersText(saved.customHeaders)) }
    var showCustomHeaders by rememberSaveable { mutableStateOf(saved.customHeaders.isNotEmpty()) }
    val authMode = AiAuthMode.fromId(authModeId)
    val thinkingLevel = ThinkingLevel.fromId(thinkingLevelId)
    val parsedCustomHeaders = remember(customHeadersText) { parseCustomHeadersText(customHeadersText) }
    val presets = remember {
        listOf(
            AiPreset("ChatGPT 官方登录 (Responses)", AiConfig.OPENAI_RESPONSES_ENDPOINT, AiConfig.OPENAI_RESPONSES_MODEL),
            AiPreset("DeepSeek", AiConfig.DEEPSEEK_ENDPOINT, AiConfig.DEEPSEEK_MODEL),
            AiPreset("OpenCode Go", AiConfig.OPENCODE_GO_ENDPOINT, AiConfig.OPENCODE_GO_DEFAULT_MODEL),
            AiPreset("OpenAI (API Key)", AiConfig.OPENAI_ENDPOINT, AiConfig.OPENAI_RESPONSES_MODEL),
            AiPreset("Gemini (AI Studio)", AiConfig.GEMINI_OPENAI_ENDPOINT, AiConfig.GEMINI_DEFAULT_MODEL),
            AiPreset("通义千问", AiConfig.DASHSCOPE_ENDPOINT, "")
        )
    }
    val address = aiEndpoint(endpoint)
    val provider = when {
        authMode == AiAuthMode.CHATGPT_OAUTH -> presets.first()
        else -> presets.drop(1).firstOrNull {
            val presetAddr = aiEndpoint(it.endpoint)
            presetAddr?.host == address?.host &&
                (!presetAddr?.host.equals("opencode.ai", ignoreCase = true) || isOpenCodeGoEndpoint(endpoint))
        }
    }
    val normalized = normalizedChatEndpoint(endpoint)
    var hasStoredOAuthSession by remember {
        mutableStateOf(saved.authMode == AiAuthMode.CHATGPT_OAUTH && saved.key.isNotBlank())
    }
    LaunchedEffect(authModeId, oauthAccount) {
        hasStoredOAuthSession = if (authModeId == AiAuthMode.CHATGPT_OAUTH.id) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                vm.settings.chatGptOAuth()?.isValid == true
            }
        } else false
    }
    val hasOAuthSession = authMode == AiAuthMode.CHATGPT_OAUTH && hasStoredOAuthSession
    val valid = address != null && model.isNotBlank() && (
        if (authMode == AiAuthMode.CHATGPT_OAUTH) hasOAuthSession
        else (provider == null || key.isNotBlank())
    )
    var testing by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf("") }
    var testFailed by remember { mutableStateOf(false) }
    var loadingModels by remember { mutableStateOf(false) }
    var availableModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var choosingModel by rememberSaveable { mutableStateOf(false) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    var memories by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var hasHandoff by remember { mutableStateOf(false) }
    var addingMemory by remember { mutableStateOf(false) }
    var newMemLabel by remember { mutableStateOf("") }
    var newMemContent by remember { mutableStateOf("") }
    LaunchedEffect(state.revision) {
        val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val memList = runCatching { vm.store.userMemories() }.getOrDefault(emptyList())
            val handoffPresent = runCatching { vm.store.sessionHandoff().isNotBlank() }.getOrDefault(false)
            memList to handoffPresent
        }
        memories = loaded.first
        hasHandoff = loaded.second
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
    // OpenAI 官方「使用 ChatGPT 登录」卡片（支持 Plus / Pro 订阅额度，免填 API Key）
    OutlinedCard(Modifier.fillMaxWidth().testTag("chatgpt-oauth-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AtlasDualPillAccent(height = 14.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("使用 ChatGPT 账号登录", style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
                    Text(
                        if (hasOAuthSession) {
                            listOf("已通过 OpenAI 官方 OAuth 授权", oauthAccount.takeIf(String::isNotBlank)).filterNotNull().joinToString(" · ")
                        } else {
                            "直接调用 ChatGPT Plus / Pro 订阅额度（Responses API），免填 API Key"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (hasOAuthSession) colors.primary else colors.onSurfaceVariant
                    )
                }
            }
            if (oauthMessage.isNotBlank()) {
                Text(
                    oauthMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (oauthError) colors.error else colors.primary
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (oauthSigningIn) {
                    AtlasThinkingOrb(size = 20.dp)
                    Text(oauthStage, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    TextButton(onClick = {
                        vm.cancelChatGptSignIn()
                        oauthSigningIn = false
                        oauthMessage = "已取消登录"
                        oauthError = false
                    }) { Text("取消") }
                } else {
                    Button(
                        enabled = !testing && !state.busy,
                        modifier = Modifier.testTag("chatgpt-oauth-login-btn"),
                        onClick = {
                            focus.clearFocus()
                            oauthSigningIn = true
                            oauthStage = "正在启动本地安全回调并打开浏览器…"
                            oauthMessage = ""
                            oauthError = false
                            scope.launch {
                                try {
                                    val session = vm.signInWithChatGpt(
                                        onStage = { stage -> oauthStage = stage }
                                    ) { authUrl ->
                                        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(authUrl))
                                        context.startActivity(intent)
                                    }
                                    authModeId = AiAuthMode.CHATGPT_OAUTH.id
                                    oauthAccount = session.accountLabel
                                    hasStoredOAuthSession = true
                                    endpoint = AiConfig.OPENAI_RESPONSES_ENDPOINT
                                    if (model.isBlank() || model.contains("deepseek", true) || model.contains("gemini", true) || model.contains("qwen", true)) {
                                        model = AiConfig.OPENAI_RESPONSES_MODEL
                                    }
                                    vm.settings.saveAi(endpoint, model.trim(), "", thinkingLevel, AiAuthMode.CHATGPT_OAUTH, customHeadersText)
                                    oauthMessage = "登录成功，已自动切换并保存为 OpenAI Responses 接口。"
                                    oauthError = false
                                    testMessage = ""
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    oauthMessage = e.message?.takeIf(String::isNotBlank) ?: "登录未完成，请确认网络可访问 OpenAI 后重试。"
                                    oauthError = true
                                } finally {
                                    oauthSigningIn = false
                                }
                            }
                        }
                    ) {
                        Text(if (hasOAuthSession) "重新授权" else "使用 ChatGPT 登录")
                    }
                    if (hasOAuthSession) {
                        OutlinedButton(
                            enabled = !testing && !state.busy,
                            onClick = {
                                vm.signOutChatGpt()
                                authModeId = AiAuthMode.API_KEY.id
                                oauthAccount = ""
                                hasStoredOAuthSession = false
                                oauthMessage = "已退出 ChatGPT 登录"
                                oauthError = false
                            }
                        ) { Text("退出登录") }
                    }
                }
            }
        }
    }

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            AtlasControl(provider?.name ?: "自定义接口", AtlasSymbol.Ai, onClick = { if (!testing && !oauthSigningIn) choosing = true })
            if (choosing) {
                val choices = presets.map { it.name to it.name } + ("" to "自定义接口")
                ChoiceDialog("选择服务商", choices, provider?.name.orEmpty(), onDismiss = { choosing = false }) { name ->
                    val chosen = presets.firstOrNull { it.name == name }
                    if (chosen != provider) {
                        endpoint = chosen?.endpoint.orEmpty()
                        model = chosen?.model.orEmpty()
                        if (chosen?.endpoint == AiConfig.OPENAI_RESPONSES_ENDPOINT) {
                            authModeId = AiAuthMode.CHATGPT_OAUTH.id
                        } else {
                            authModeId = AiAuthMode.API_KEY.id
                            key = ""
                        }
                        testMessage = ""
                    }
                    choosing = false
                }
            }
            if (address?.host?.contains("generativelanguage.googleapis.com") == true) {
                Text(
                    "提示：请使用 Google AI Studio 获取的 API Key（支持免费层及绑定的云赠金；消费级网页会员额度不向第三方登录开放）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            } else if (isOpenCodeGoEndpoint(normalized)) {
                Text(
                    "已自动适配 OpenCode Go（自动附带 x-opencode-session 会话头，可用模型如 glm-5.4 / kimi-k3 / deepseek-v4.1-flash）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    endpoint,
                    {
                        val nextHost = aiEndpoint(it)?.host
                        if (nextHost != null && nextHost != address?.host) {
                            key = ""
                            if (authMode == AiAuthMode.CHATGPT_OAUTH && !nextHost.equals("api.openai.com", true)) {
                                authModeId = AiAuthMode.API_KEY.id
                            }
                        }
                        endpoint = it
                        testMessage = ""
                    },
                    label = { Text("API 地址") },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !testing && !state.busy && !oauthSigningIn,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                )
                if (address != null && normalized != endpoint.trim()) Text(
                    "请求地址将使用 $normalized", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    model, { model = it; testMessage = "" }, label = { Text("模型名称") },
                    modifier = Modifier.fillMaxWidth(), enabled = !testing && !state.busy && !oauthSigningIn, singleLine = true,
                    trailingIcon = {
                        TextButton(
                            enabled = address != null && !loadingModels && !testing && !oauthSigningIn && (authMode != AiAuthMode.CHATGPT_OAUTH || hasOAuthSession),
                            onClick = {
                                focus.clearFocus()
                                loadingModels = true
                                testMessage = ""
                                val effectiveKey = if (authMode == AiAuthMode.CHATGPT_OAUTH) {
                                    vm.settings.chatGptOAuth()?.accessToken.orEmpty()
                                } else key.trim()
                                val cfg = AiConfig(
                                    endpoint = normalized,
                                    key = effectiveKey,
                                    model = model.trim().ifBlank { "default" },
                                    thinkingLevel = thinkingLevel,
                                    authMode = authMode,
                                    oauthAccount = oauthAccount,
                                    customHeaders = parsedCustomHeaders,
                                    openCodeSessionId = saved.openCodeSessionId
                                )
                                scope.launch {
                                    try {
                                        val list = vm.planner.fetchAvailableModels(cfg)
                                        if (list.isEmpty()) {
                                            testMessage = "接口未返回模型列表，请手动输入模型名称。"
                                            testFailed = true
                                        } else {
                                            availableModels = list
                                            choosingModel = true
                                        }
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        testMessage = e.message?.takeIf(String::isNotBlank) ?: "未能拉取可用模型列表。"
                                        testFailed = true
                                    } finally {
                                        loadingModels = false
                                    }
                                }
                            }
                        ) { Text(if (loadingModels) "拉取中…" else "查模型") }
                    }
                )
                if (choosingModel && availableModels.isNotEmpty()) {
                    ChoiceDialog(
                        title = "选择当前账号可用模型（${availableModels.size}）",
                        choices = availableModels.map { it to it },
                        selected = model,
                        onDismiss = { choosingModel = false }
                    ) { picked ->
                        model = picked
                        testMessage = ""
                        choosingModel = false
                    }
                }
                if (authMode == AiAuthMode.API_KEY) {
                    OutlinedTextField(
                        key, { key = it; testMessage = "" }, label = { Text("API 密钥") },
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                        singleLine = true, enabled = !testing && !state.busy, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !testing && !state.busy && !oauthSigningIn, role = Role.Button) {
                            showCustomHeaders = !showCustomHeaders
                        }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        if (parsedCustomHeaders.isNotEmpty()) "自定义请求头（已配置 ${parsedCustomHeaders.size} 项）" else "自定义请求头（可选）",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (parsedCustomHeaders.isNotEmpty()) colors.primary else colors.onSurfaceVariant
                    )
                    Text(
                        if (showCustomHeaders) "收起" else "展开",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.primary
                    )
                }
                if (showCustomHeaders) {
                    OutlinedTextField(
                        value = customHeadersText,
                        onValueChange = { customHeadersText = it; testMessage = "" },
                        label = { Text("自定义请求头（每行 Key: Value 或 JSON）") },
                        placeholder = { Text("x-opencode-session: my-session\nUser-Agent: opencode") },
                        modifier = Modifier.fillMaxWidth().testTag("ai-custom-headers-input"),
                        enabled = !testing && !state.busy && !oauthSigningIn,
                        minLines = 2,
                        maxLines = 5
                    )
                }
            }
            // 思考等级（Reasoning / Thinking）选择：顶行自适应推荐胶囊 + 2×3 规整手动等级矩阵
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AtlasDualPillAccent(height = 14.dp)
                    Text("思考等级", style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
                }
                val autoSelected = thinkingLevel == ThinkingLevel.AUTO
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clickable(enabled = !testing && !state.busy, role = Role.RadioButton) {
                            thinkingLevelId = ThinkingLevel.AUTO.id
                            testMessage = ""
                        },
                    shape = MaterialTheme.shapes.small,
                    color = if (autoSelected) colors.primaryContainer else colors.surfaceContainerLow,
                    border = androidx.compose.foundation.BorderStroke(
                        width = if (autoSelected) 1.5.dp else 1.dp,
                        color = if (autoSelected) colors.primary else tokens.controlBorder
                    )
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            ThinkingLevel.AUTO.label,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (autoSelected) colors.onPrimaryContainer else colors.onSurface
                        )
                        Text(
                            "快记省时 · 复杂深思",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (autoSelected) colors.primary else colors.onSurfaceVariant
                        )
                    }
                }
                val rows = remember { ThinkingLevel.entries.filterNot { it == ThinkingLevel.AUTO }.chunked(3) }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    rows.forEach { rowLevels ->
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            rowLevels.forEach { level ->
                                val selected = thinkingLevel == level
                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 42.dp)
                                        .clickable(enabled = !testing && !state.busy, role = Role.RadioButton) {
                                            thinkingLevelId = level.id
                                            testMessage = ""
                                        },
                                    shape = MaterialTheme.shapes.small,
                                    color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
                                    border = androidx.compose.foundation.BorderStroke(
                                        width = if (selected) 1.5.dp else 1.dp,
                                        color = if (selected) colors.primary else tokens.controlBorder
                                    )
                                ) {
                                    Box(
                                        Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            level.shortLabel,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Text(
                    "${thinkingLevel.label}：${thinkingLevel.description}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            if (testMessage.isNotBlank()) Text(
                testMessage, style = MaterialTheme.typography.bodyMedium,
                color = if (testFailed) colors.error else colors.primary
            )
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                ActionRow {
                    OutlinedButton(enabled = valid && !testing && !state.busy && !oauthSigningIn, onClick = {
                        focus.clearFocus()
                        testing = true
                        testMessage = ""
                        val effectiveKey = if (authMode == AiAuthMode.CHATGPT_OAUTH) {
                            vm.settings.chatGptOAuth()?.accessToken.orEmpty()
                        } else key.trim()
                        val config = AiConfig(
                            endpoint = normalized,
                            key = effectiveKey,
                            model = model.trim(),
                            thinkingLevel = thinkingLevel,
                            authMode = authMode,
                            oauthAccount = oauthAccount,
                            customHeaders = parsedCustomHeaders,
                            openCodeSessionId = saved.openCodeSessionId
                        )
                        scope.launch {
                            try {
                                vm.planner.checkConnection(config)
                                testMessage = "连接成功，可以保存。"
                                testFailed = false
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                testMessage = (e as? AiUnavailable)?.question ?: "连接没有完成，请检查服务地址和模型。"
                                testFailed = true
                            } finally {
                                testing = false
                            }
                        }
                    }) { Text(if (testing) "正在连接…" else "测试连接") }
                    Button(enabled = valid && !testing && !state.busy && !oauthSigningIn, onClick = {
                        val effectiveKey = if (authMode == AiAuthMode.CHATGPT_OAUTH) "" else key.trim()
                        val current = AiConfig(
                            endpoint = normalized,
                            key = effectiveKey,
                            model = model.trim(),
                            thinkingLevel = thinkingLevel,
                            authMode = authMode,
                            oauthAccount = oauthAccount,
                            customHeaders = parsedCustomHeaders,
                            openCodeSessionId = saved.openCodeSessionId
                        )
                        focus.clearFocus()
                        val job = vm.work("保存 AI 设置") {
                            vm.settings.saveAi(current.endpoint, current.model, current.key, current.thinkingLevel, current.authMode, customHeadersText)
                            obj("message" to "AI 设置已保存")
                        }
                        if (onSaved != null) scope.launch {
                            job.join()
                            if (vm.ui.value.status == "AI 设置已保存") onSaved()
                        }
                    }) { Text(if (onSaved == null) "保存" else "保存并返回") }
                }
            }
        }
    }

    // AI 长期记忆管理卡：跨会话自动生效，用户完全可见、可增、可删
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AtlasDualPillAccent(height = 14.dp)
                    Text("AI 长期记忆", style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
                }
                TextButton(
                    onClick = { addingMemory = true },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) { Text("新增") }
            }
            if (memories.isEmpty()) {
                Text(
                    "对话中说「记住……」「以后不要……」会自动存到这里，下次对话持续生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            } else {
                memories.forEachIndexed { index, item ->
                    if (index > 0) HorizontalDivider(color = tokens.controlBorder.copy(alpha = 0.5f))
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            val title = item.s("label").ifBlank { item.s("key").removePrefix("memory.") }
                            Text(title, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
                            Text(item.s("value"), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                        TextButton(
                            onClick = {
                                val k = item.s("key")
                                vm.action("atlas.deletePreference", obj("key" to k), "遗忘偏好")
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant)
                        ) { Text("移除") }
                    }
                }
            }
            if (hasHandoff) {
                HorizontalDivider(color = tokens.controlBorder.copy(alpha = 0.5f))
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "已静默保存上次新对话的隐藏交接上下文",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                    TextButton(
                        onClick = { vm.clearSessionHandoff() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant)
                    ) { Text("清除") }
                }
            }
        }
    }
    }

    if (addingMemory) {
        AlertDialog(
            onDismissRequest = { addingMemory = false },
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            title = { Text("添加 AI 长期记忆") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = newMemLabel,
                        onValueChange = { newMemLabel = it },
                        label = { Text("简短标题（如 账户命名习惯）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = newMemContent,
                        onValueChange = { newMemContent = it },
                        label = { Text("想让 AI 长期记住的规则或偏好") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = newMemContent.trim().isNotBlank(),
                    onClick = {
                        val content = newMemContent.trim()
                        val label = newMemLabel.trim().ifBlank { content.take(12) }
                        val key = "memory.${uid().take(8)}"
                        vm.action(
                            "atlas.setPreference",
                            obj("key" to key, "value" to content, "label" to label),
                            "记住偏好「$label」"
                        )
                        newMemLabel = ""
                        newMemContent = ""
                        addingMemory = false
                    }
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { addingMemory = false }) { Text("取消") }
            }
        )
    }
}

private data class AiPreset(val name: String, val endpoint: String, val model: String)

@Composable
private fun DataSettings(
    vm: AtlasModel,
    integrity: DataIntegrityReport?,
    onExport: (Boolean) -> Unit,
    onExportArchive: () -> Unit,
    onCsv: () -> Unit,
    onErrors: () -> Unit,
    onRestore: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    var showRecovery by rememberSaveable { mutableStateOf(false) }
    var recovery by rememberSaveable { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                AtlasSectionTitle("数据一致性自检")
                TextButton(
                    onClick = { vm.runDataIntegrityCheck(silent = false) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.heightIn(min = 34.dp)
                ) {
                    Text("立即自检")
                }
            }
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (integrity == null) {
                        Text("正在核对数据一致性…", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    } else {
                        val headerColor = when {
                            integrity.failCount > 0 -> colors.error
                            integrity.warnCount > 0 -> colors.tertiary
                            else -> colors.primary
                        }
                        Text(integrity.headline, style = MaterialTheme.typography.titleSmall, color = headerColor)
                        integrity.items.forEachIndexed { idx, item ->
                            if (idx > 0) HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
                            val itemColor = when (item.status) {
                                IntegrityCheckStatus.PASS -> if (tokens.dark) Color(0xFF5CE0A4) else Color(0xFF1B8A5A)
                                IntegrityCheckStatus.WARN -> colors.tertiary
                                IntegrityCheckStatus.FAIL -> colors.error
                            }
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    Modifier
                                        .size(7.dp)
                                        .background(itemColor, androidx.compose.foundation.shape.CircleShape)
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Text(item.title, style = MaterialTheme.typography.bodyMedium)
                                    Text(item.detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AtlasSectionTitle("备份")
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(vertical = 4.dp)) {
                    SettingsRow(
                        "导出完整归档（推荐）",
                        AtlasSymbol.Folder,
                        "ZIP 归档包（含主数据、全部对话历史与本地照片原图）",
                        tint = colors.primary,
                        onClick = onExportArchive
                    )
                    HorizontalDivider(Modifier.padding(start = 62.dp, end = 14.dp), color = colors.outlineVariant.copy(alpha = 0.7f))
                    SettingsRow("导出轻量数据备份", AtlasSymbol.Data, "JSONL 纯文本（仅主数据，不含对话与照片原图）", tint = paletteTint(tokens, colors), onClick = { onExport(false) })
                    HorizontalDivider(Modifier.padding(start = 62.dp, end = 14.dp), color = colors.outlineVariant.copy(alpha = 0.7f))
                    SettingsRow("恢复备份", AtlasSymbol.Update, "自动识别 .zip 完整归档与 .jsonl 备份", tint = colors.tertiary, onClick = onRestore)
                    HorizontalDivider(Modifier.padding(start = 62.dp, end = 14.dp), color = colors.outlineVariant.copy(alpha = 0.7f))
                    SettingsRow(if (showRecovery) "收起恢复点" else "查看恢复点", AtlasSymbol.History, tint = tokens.chartPalette.getOrElse(2) { colors.primary }, onClick = { showRecovery = !showRecovery })
                    if (showRecovery) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                            val files = remember {
                                vm.store.appContext.filesDir.listFiles().orEmpty()
                                    .filter { it.name.startsWith("before-") && it.extension == "jsonl" }
                                    .sortedByDescending { it.lastModified() }
                            }
                            if (files.isEmpty()) Text("暂无恢复点", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            files.forEach { file ->
                                val date = Instant.ofEpochMilli(file.lastModified()).atZone(ZoneId.systemDefault())
                                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                                TextButton(onClick = { recovery = file.name }) { Text(date) }
                            }
                        }
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AtlasSectionTitle("导入与导出")
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(vertical = 4.dp)) {
                    SettingsRow("导出记录 CSV", AtlasSymbol.Update, tint = tokens.chartPalette.getOrElse(5) { colors.primary }, onClick = { onExport(true) })
                    HorizontalDivider(Modifier.padding(start = 62.dp, end = 14.dp), color = colors.outlineVariant.copy(alpha = 0.7f))
                    SettingsRow("导入 CSV", AtlasSymbol.Data, tint = colors.primary, onClick = onCsv)
                }
            }
        }
    }
    recovery?.let { name ->
        AlertDialog(
            onDismissRequest = { recovery = null },
            shape = MaterialTheme.shapes.large,
            title = { Text("恢复此数据版本？") },
            confirmButton = { Button(onClick = { vm.restoreRecovery(name); recovery = null }) { Text("恢复") } },
            dismissButton = { TextButton(onClick = { recovery = null }) { Text("取消") } }
        )
    }
}

private fun paletteTint(tokens: AtlasTokens, colors: ColorScheme): Color =
    tokens.chartPalette.getOrElse(3) { colors.primary }

@Composable
private fun HelpSection(title: String, text: String) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            AtlasSectionTitle(title)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
