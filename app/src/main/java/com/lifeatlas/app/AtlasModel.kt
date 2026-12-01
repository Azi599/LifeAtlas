package com.lifeatlas.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.*
import com.lifeatlas.app.attachment.*

private const val CLARIFICATION_LIMIT = 3

data class HomeRequest(val id: String, val input: String, val exchanges: List<JSONObject>, val imageCount: Int = 0, val images: List<String> = emptyList(), val attachments: List<ChatAttachment> = emptyList())
data class HomeTurn(val request: HomeRequest, val result: JSONObject, val message: String, val starred: Boolean = false)
data class DraftImage(val uri: String, val reading: ImageReading? = null, val forReply: Boolean = false, val localPath: String? = null)

internal fun JSONObject.imageUris(): List<String> = optJSONArray("imageAttachments")?.let { items ->
    (0 until items.length()).map(items::getString)
}.orEmpty()

internal fun jsonArrayAttachments(items: JSONArray?): List<ChatAttachment> = items?.let { arr ->
    (0 until arr.length()).mapNotNull { idx ->
        arr.optJSONObject(idx)?.let(ChatAttachment::fromJson)
    }
}.orEmpty()

internal fun exchangeAttachments(exchange: JSONObject): List<ChatAttachment> =
    jsonArrayAttachments(exchange.optJSONArray("attachments"))

/**
 * 统一解析附件分类：凡来自图片选择器、拍照或图片分享的 URI（forceImage=true），
 * 一律强制归类为 IMAGE，避免 Android 14+ Photo Picker 返回无扩展名或空 MIME URI 时误判为 UNSUPPORTED 而丢图。
 */
internal fun resolveAttachmentCategoryForInput(
    ext: String,
    mime: String?,
    forceImage: Boolean
): AttachmentCategory = if (forceImage) AttachmentCategory.IMAGE else AttachmentCategory.fromExtension(ext, mime)

/**
 * 合并草稿图片与附件列表中的所有图片 URI（按出现顺序去重），
 * 防止两者短暂不同步时在多图发送中丢失第二张或后续图片。
 */
internal fun collectDraftImageUris(
    images: List<DraftImage>,
    attachments: List<ChatAttachment>
): List<String> {
    val ordered = linkedSetOf<String>()
    images.forEach { img -> if (img.uri.isNotBlank()) ordered.add(img.uri) }
    attachments.filter { it.isImage }.forEach { att -> if (att.uri.isNotBlank()) ordered.add(att.uri) }
    return ordered.toList()
}

internal data class AttachmentDispatchPartition(
    val usableAttachments: List<ChatAttachment>,
    val failedDocs: List<ChatAttachment>,
    val failureNotice: String?,
    val blockSubmission: Boolean
)

private fun attachmentStatusRank(status: ReadingStatus): Int = when (status) {
    ReadingStatus.SUCCESS -> 3
    ReadingStatus.FAILED, ReadingStatus.UNSUPPORTED -> 2
    ReadingStatus.READING -> 1
    ReadingStatus.PENDING -> 0
}

internal fun mergeAttachmentCopy(existing: ChatAttachment, candidate: ChatAttachment): ChatAttachment {
    val existingRank = attachmentStatusRank(existing.readingStatus)
    val candidateRank = attachmentStatusRank(candidate.readingStatus)
    val existingLen = existing.extractedText?.length ?: 0
    val candidateLen = candidate.extractedText?.length ?: 0
    val preferCandidate = candidateRank > existingRank ||
        (candidateRank == existingRank && (
            candidateLen > existingLen ||
                (candidateLen == existingLen && candidate.timestamp >= existing.timestamp)
            ))
    val base = if (preferCandidate) candidate else existing
    return base.copy(
        localPath = candidate.localPath?.takeIf(String::isNotBlank) ?: existing.localPath,
        sizeBytes = if (candidate.sizeBytes > 0) candidate.sizeBytes else existing.sizeBytes,
        // 保持最初轮次的归属标签，避免重读覆盖初始/追问身份
        forReply = existing.forReply
    )
}

internal fun collectTurnAttachments(
    prior: HomeRequest?,
    pending: JSONObject?,
    currentRound: List<ChatAttachment>,
    includePrior: Boolean
): List<ChatAttachment> {
    val merged = linkedMapOf<String, ChatAttachment>()
    fun absorb(items: List<ChatAttachment>) {
        items.forEach { item ->
            val existing = merged[item.id]
            merged[item.id] = if (existing == null) item else mergeAttachmentCopy(existing, item)
        }
    }
    if (includePrior) {
        absorb(prior?.attachments.orEmpty())
        absorb(prior?.exchanges.orEmpty().flatMap(::exchangeAttachments))
        if (prior == null) {
            absorb(jsonArrayAttachments(pending?.optJSONArray("retryAttachments")))
        }
    }
    absorb(currentRound)
    return merged.values.toList()
}

internal fun composeUserSpeechEvidence(original: String, exchanges: List<JSONObject>): String =
    (listOf(original) + exchanges.map { it.s("reply") })
        .map(String::trim)
        .filter(String::isNotBlank)
        .distinct()
        .joinToString("\n")

internal fun isAttachmentOnlyCommand(userText: String): Boolean {
    val clean = userText.trim().replace(Regex("[\\s，。、；;！!？?\"'“”]"), "")
    if (clean.isEmpty()) return true
    if (Regex("\\d").containsMatchIn(clean)) return false
    if (clean in setOf(
            "导入", "导入文件", "导入附件", "导入这个文件", "导入这份文件",
            "记一下", "帮我记一下", "记录", "记录文件", "记录附件", "记图", "记图片", "记录图片", "记录这张图", "记录这几张图",
            "识别", "识别图片", "识别这张图", "识别这几张图", "提取", "看图", "看看图", "整理图片", "分别整理各张图片中的记录供我确认",
            "用我刚发的图片补充回答继续当前请求",
            "整理", "整理一下", "整理文件", "整理附件", "整理这个文件", "整理这份文件",
            "读取", "读取文件", "读取附件", "读一下", "看看", "帮我看看", "看看这个", "查看", "分析这个文件"
        )
    ) return true
    return Regex("^(?:请|帮我)*(?:导入|记录|记下|整理|识别|读取|查看|看看|解析|分析|提取)(?:一下)?(?:这|那|该)?(?:张|份|个|批)?(?:文件|附件|文档|表格|账单|单据|发票|小票|收据|图片|照片|截图)+(?:内容|明细|记录)?[吧吗啊呢]?$")
        .matches(clean)
}

/**
 * 仅对有明确个人发生时间/生活场景锚点或显式记事前缀的纯生活事实返回 true，用于本地快速原话落盘；
 * 任何未判明的自由表达、依赖上下文的指代、查询、应用修改或混合指令一律返回 false（绝无“未知统统当日记”兜底），
 * 交由拥有完整上下文与全领域动作能力的规划器理解执行。
 */
internal fun shouldPreCaptureRawEvent(userText: String): Boolean {
    val trimmed = java.text.Normalizer.normalize(userText.trim(), java.text.Normalizer.Form.NFKC)
    if (trimmed.length < 2 || trimmed.startsWith("{") || trimmed.endsWith("?") || trimmed.endsWith("？")) return false
    if (isAttachmentOnlyCommand(trimmed)) return false
    val compact = trimmed.replace(Regex("\\s+"), "").trimEnd('。', '！', '!')
    val explicitDiaryPrefix = Regex("^(?:记条文字|记录文字|记一条文字|记一句日记|记一条日记|在备注原样保存这句话|记录一件事|记一件事|记下这件事)[:：,，]\\s*.+")
    if (explicitDiaryPrefix.matches(compact)) return true
    val personalTimeAnchor = Regex("^(?:今天|今日|昨天|昨日|前天|今早|昨晚|早上|上午|中午|下午|傍晚|晚上|刚才|刚刚|临睡前|早起|睡前)")
    if (!personalTimeAnchor.containsMatchIn(compact)) return false
    if (Regex("(?:生成|创建|导出|写成|做成|存为|保存为).{0,24}(?:文件|报告|表格|清单|CSV|JSON|Markdown)",
            RegexOption.IGNORE_CASE).containsMatchIn(compact)) return false
    val clauses = compact.split(Regex("[，,；;。！!\n]+")).map(String::trim).filter(String::isNotBlank)
    // 祈使请求语气、空间/指代定位词、疑问句式或应用结构宾语一律不作前置生活事实猜测，交由正式规划器决定
    val imperativeOrDeicticMood = Regex(
        "(?:^(?:请|帮我|给我|麻烦)|(?:一下|吧|就行|就好|就够|就够了|看看|试试|吗|呢)$|" +
            "(?:这个|那个|这些|那些|这项|那项|这两|那两|这几|那几|刚才那|上一条|最近一条|" +
            "最上|最下|最前|最后|底下|上方|下方|左边|右边|第一项|第二项|前两项|后两项|" +
            "怎么|为什么|多少|哪一|哪个|哪些|是否|能不能|可不可以|" +
            "收起来|关掉|关闭|开启|打开|置顶|隐藏|改名|改成|改为|删掉|删除|撤销|重做|" +
            "看板|视图|页面|图表|卡片|字段|快捷|主题|深色|浅色|默认|工作流|提醒|计时))"
    )
    if (clauses.any { imperativeOrDeicticMood.containsMatchIn(it) }) return false
    return true
}

/**
 * 将已提前落盘的原话事件 ID 绑定到 AI 规划出的写操作中：
 * - 结构化记录（atlas.record）复用同一 eventId，时间轴折叠成同一件事，避免重复建事件；
 * - 若 AI 另建文字事件（atlas.createEvent 且非 groupOnly），原地转为 atlas.editEvent 更新同一事件，绝不产生重复事件。
 */
internal fun bindPreCapturedEventToPlan(
    plan: JSONObject,
    capturedEventId: String,
    store: AtlasStore,
    forceBindAll: Boolean = false
) {
    if (capturedEventId.isBlank()) return
    val existing = store.one("atlas_events", capturedEventId) ?: return
    if (existing.optInt("deleted") != 0) return
    val steps = plan.optJSONArray("steps") ?: return
    val replacedCreateStepIds = mutableSetOf<String>()
    val filteredSteps = JSONArray()
    var reusedEventStep = false
    for (i in 0 until steps.length()) {
        val step = steps.optJSONObject(i) ?: continue
        val actionId = step.s("actionId")
        val args = step.optJSONObject("args") ?: continue
        when (actionId) {
            "atlas.createEvent" -> {
                val sid = step.s("stepId")
                if (args.optBoolean("groupOnly")) {
                    // 禁止新建孤立分组事件，后续引用该步的记录统一归并到 capturedEventId
                    if (sid.isNotBlank()) replacedCreateStepIds.add(sid)
                    continue
                }
                if (!reusedEventStep) {
                    reusedEventStep = true
                    step.put("actionId", "atlas.editEvent")
                    args.put("id", capturedEventId)
                    if (args.s("text").isBlank()) args.put("text", existing.s("raw_input"))
                    if (sid.isNotBlank()) replacedCreateStepIds.add(sid)
                    filteredSteps.put(step)
                } else {
                    if (sid.isNotBlank()) replacedCreateStepIds.add(sid)
                }
            }
            "atlas.record" -> {
                val refTarget = args.optJSONObject("eventId")?.s("\$ref").orEmpty()
                val refStepId = refTarget.substringBefore(".")
                val existingEventId = args.s("eventId")
                if (forceBindAll ||
                    (existingEventId.isBlank() && refTarget.isBlank()) ||
                    (refStepId.isNotBlank() && refStepId in replacedCreateStepIds)
                ) {
                    args.put("eventId", capturedEventId)
                }
                filteredSteps.put(step)
            }
            else -> filteredSteps.put(step)
        }
    }
    plan.put("steps", filteredSteps)
    plan.put("_capturedEventId", capturedEventId)
}

internal fun partitionTurnAttachments(
    attachments: List<ChatAttachment>,
    hasPictures: Boolean,
    userText: String,
    hasReply: Boolean = false
): AttachmentDispatchPartition {
    val usable = mutableListOf<ChatAttachment>()
    val failed = mutableListOf<ChatAttachment>()
    attachments.forEach { att ->
        when {
            att.isImage -> usable.add(att)
            att.readingStatus == ReadingStatus.SUCCESS && !att.extractedText.isNullOrBlank() -> usable.add(att)
            att.readingStatus == ReadingStatus.PENDING || att.readingStatus == ReadingStatus.READING -> usable.add(att)
            else -> failed.add(att)
        }
    }
    val notice = if (failed.isEmpty()) null else {
        val details = failed.joinToString("；") { att ->
            val reason = att.errorMessage?.takeIf(String::isNotBlank)
                ?: att.extractedSummary?.takeIf(String::isNotBlank)
                ?: "未提取到有效内容"
            "${att.name}（$reason）"
        }
        "以下附件无法读取：$details"
    }
    val usableDocsCount = usable.count { !it.isImage }
    val block = failed.isNotEmpty() && !hasPictures && usableDocsCount == 0 &&
        (isAttachmentOnlyCommand(userText) || (hasReply && userText.isBlank()))
    return AttachmentDispatchPartition(
        usableAttachments = usable,
        failedDocs = failed,
        failureNotice = notice,
        blockSubmission = block
    )
}

internal fun buildFailedAttachmentMessage(
    attachments: List<ChatAttachment>,
    hasPictures: Boolean = false,
    newlySubmitted: List<ChatAttachment> = attachments
): String? {
    val allNotice = partitionTurnAttachments(attachments, hasPictures, userText = "").failureNotice
    if (allNotice != null) return allNotice
    return partitionTurnAttachments(newlySubmitted, hasPictures, userText = "").failureNotice
}

data class ActivityDimension(
    val role: String,
    val label: String,
    val metricId: String,
    val metricTitle: String,
    val unit: String
)

internal fun parseActivityDimensions(def: JSONObject): List<ActivityDimension> {
    val spec = runCatching { JSONObject(def.s("spec", "{}")) }.getOrNull() ?: return emptyList()
    val dims = spec.optJSONArray("dimensions") ?: return emptyList()
    return dims.objects().mapNotNull { d ->
        val role = d.s("role").ifBlank { d.s("metricId") }
        val label = d.s("label").ifBlank { d.s("metricTitle") }
        val metricId = d.s("metricId")
        val metricTitle = d.s("metricTitle")
        val unit = d.s("unit")
        if (metricId.isNotBlank() && role.isNotBlank()) ActivityDimension(role, label, metricId, metricTitle, unit) else null
    }
}

enum class TimelineOrder(val label: String) {
    OCCURRENCE("发生时间"), ENTRY("录入时间")
}

data class AtlasState(
    val busy:Boolean=false,val status:String="",val theme:String=ThemeDefaults.MODE,val compact:Boolean=false,val themeConfig:String=ThemeDefaults.config().toString(),val themeId:String=ThemeDefaults.ID,val objects:List<JSONObject> = emptyList(),val timeline:List<JSONObject> = emptyList(),
    val timers:List<JSONObject> = emptyList(),
    val historyMetric:String="",val historyFrom:String="",val historyTo:String="",val historyQuery:String="",val historyOffset:Int=0,val analysisLayout:List<JSONObject> = emptyList(),val workflows:List<JSONObject> = emptyList(),
    val pending:JSONObject?=null,val result:JSONObject?=null,val revision:Int=0,val images:List<DraftImage> = emptyList(),val attachments:List<ChatAttachment> = emptyList(),val error:String="",val draft:String="",
    val processingImage:Boolean=false,val reply:String="", val canStopRequest: Boolean = false,
    val liveReasoning: String = "",
    val liveAnswer: String = "",
    val homeRequest: HomeRequest? = null, val homeTurns: List<HomeTurn> = emptyList(), val earlierTurns: Long? = null,
    val reminders: List<JSONObject> = emptyList(), val notificationRequest: Int = 0,
    val accountBalances: List<JSONObject> = emptyList(),
    val assetGroups: List<JSONObject> = emptyList(),
    val conflictReasons: List<String> = emptyList(),
    val datasetEpoch: Long = 0L,
    val restoreGeneration: Int = 0,
    val historyOrder: TimelineOrder = TimelineOrder.OCCURRENCE,
    val quickMetricId: String = "", val quickDraft: String = "", val quickError: String = "",
    val quickAccount: String = "",
    val defaultAccountName: String = "",
    val quickFieldDrafts: Map<String, String> = emptyMap(),
    val quickFocusedRole: String = "",
    val activityDefinitions: List<JSONObject> = emptyList(),
    val quickConfig: QuickRecordConfig = QuickRecordConfig(),
    val aiBusy: Boolean = false,
    val localBusy: Boolean = false,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val undoSnackbarToken: Int = 0,
    val redoSnackbarToken: Int = 0,
    val recurringRules: List<RecurringRule> = emptyList(),
    val monthlyBudgetCny: java.math.BigDecimal? = null,
    val planWorkspace: PlanWorkspaceData = PlanWorkspaceData(),
    val integrityReport: DataIntegrityReport? = null
) {
    val replyImages: List<DraftImage> get() {
        val sent = pending?.imageUris().orEmpty()
        return images.filter { it.forReply && it.uri !in sent }
    }
    val pendingImages: List<DraftImage> get() =
        pending?.imageUris().orEmpty().mapNotNull { uri -> images.firstOrNull { it.uri == uri } }
    val replyAttachments: List<ChatAttachment> get() {
        val sent = pending?.imageUris().orEmpty().toSet()
        return attachments.filter { it.forReply && it.uri !in sent }
    }
    val pendingAttachments: List<ChatAttachment> get() =
        attachments.filter { it.forReply }
}
class AtlasModel(app:Application):AndroidViewModel(app) {
    companion object {
        @Volatile
        internal var testEnrichmentPlannerOverride: (suspend (String, JSONObject) -> JSONObject?)? = null
    }
    val store=AtlasStore(app);val settings=Settings(app);val actions=Actions(store);val planner=Planner(actions)
    val updater = AppUpdateManager(app, viewModelScope)
    private val conversation = HomeConversation(app)
    private val reminderAlarms = ReminderAlarms(store)
    private val quickRecordStore = QuickRecordStore(app)
    private val commandMutex=Mutex()
    private val localMutex=Mutex()
    private val loadMutex=Mutex()
    private val submitting = java.util.concurrent.atomic.AtomicBoolean(false)
    private val actionGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val backgroundEnrichmentJobs = java.util.Collections.synchronizedList(mutableListOf<Job>())
    private val attachmentPrepJobs = java.util.concurrent.ConcurrentHashMap<String, Deferred<ChatAttachment>>()
    @Volatile private var lastSubmittedKey: String = ""
    @Volatile private var lastSubmittedAtMs: Long = 0L
    @Volatile private var imageJob: Job? = null
    @Volatile private var requestJob: Job? = null
    @Volatile private var handoffJob: Job? = null
    @Volatile private var currentPage: String = "workspace"
    private val state = MutableStateFlow(
        AtlasState(
            draft = settings.prefs.getString("draft", "").orEmpty(),
            quickConfig = quickRecordStore.loadFromAtlasStore(store)
        )
    )
    val ui = state.asStateFlow()
    private var historyMetric:String?=null
    private var historyFrom=""
    private var historyTo=""
    private var historyQuery=""
    private var historyOffset=0
    private var historyOrder = TimelineOrder.OCCURRENCE
    val draft: String get() = state.value.draft
    fun setCurrentPage(page: String) {
        if (page.isNotBlank()) currentPage = page
    }
    init {
        viewModelScope.launch(Dispatchers.IO) {
            loadMutex.withLock {
                val history = conversation.read()
                val settledTurns = history.turns.map { t ->
                    val ans = t.result.s("answer")
                    if (ans.contains("后台整理中") || t.message.contains("后台整理中")) {
                        val settledMsg = "原话已留下（尚未自动入账），可在时间轴查看或补充。"
                        t.copy(
                            result = t.result.copyJson().put("answer", settledMsg),
                            message = "原话已留下"
                        )
                    } else t
                }
                update { it.copy(homeTurns = settledTurns, earlierTurns = history.before) }
                store.readDataset {
                    refreshHomeTurnReceipts(receiptTargets(settledTurns))
                    load()
                }
            }
            store.commits.collect {
                loadMutex.withLock {
                    runCatching { refreshCommittedState() }.onFailure {
                        android.util.Log.w("AtlasModel", "Could not refresh committed data", it)
                    }
                }
            }
        }
        planner.oauthTokenRefresher = { force ->
            OpenAiOAuth.refreshIfNeeded(settings, force)?.accessToken
        }
        syncReminders()
        syncDueRecurringRules()
        syncPlanSettlements()
        runDataIntegrityCheck(silent = true)
    }
    private var activeOAuthCancel: (() -> Unit)? = null
    suspend fun signInWithChatGpt(
        onStage: (String) -> Unit = {},
        onOpenBrowser: (String) -> Unit
    ): ChatGptOAuthSession {
        val app = getApplication<Application>()
        OAuthKeepAliveService.start(app)
        return try {
            OpenAiOAuth.signInInteractive(
                settings = settings,
                onOpenBrowser = onOpenBrowser,
                onStage = onStage,
                onRegisterCancel = { activeOAuthCancel = it }
            )
        } finally {
            OAuthKeepAliveService.stop(app)
        }
    }
    fun cancelChatGptSignIn() {
        activeOAuthCancel?.invoke()
        activeOAuthCancel = null
        OAuthKeepAliveService.stop(getApplication())
    }
    fun signOutChatGpt() {
        settings.clearChatGptOAuth()
    }
    private fun update(block:(AtlasState)->AtlasState) {state.update(block)}
    @Synchronized
    fun saveDraft(text: String) {
        update { it.copy(draft = text) }
        settings.prefs.edit().putString("draft", text).apply()
    }
    fun saveReply(text:String) {update{it.copy(reply=text)}}

    @Synchronized
    private fun clearSubmittedDraft(input: String) {
        if (draft == input) saveDraft("")
    }
    @Volatile private var lastLoadedDate: LocalDate = LocalDate.now()
    fun refresh(force: Boolean = false) = viewModelScope.launch(Dispatchers.IO) {
        loadMutex.withLock {
            val today = LocalDate.now()
            val cur = state.value
            if (!force && cur.revision > 0 && store.currentEpoch() == cur.datasetEpoch && today == lastLoadedDate) {
                return@withLock
            }
            runCatching { load() }
        }
    }
    private fun load() = store.readDataset {
            val themes = ThemeRepository(store)
            val appearance = themes.appearance()
            val theme = themes.current(appearance)
            val (canUndoNow, canRedoNow) = store.undoAvailability()
            val objects = store.objects(all = true)
            val timeline = store.timeline(
                historyMetric, historyFrom, historyTo, historyOffset,
                groupByEvent = true, order = historyOrder, keyword = historyQuery
            )
            val layout = store.query("SELECT * FROM atlas_layout ORDER BY position,id")
            val timers = store.query("SELECT * FROM atlas_timers WHERE state!='STOPPED'")
            val reminders = store.reminders()
            val (balances, groups) = store.financialOverview()
            val conflicts = store.compositeConflictReasons()
            val workflows = store.query("SELECT * FROM atlas_workflows")
            val activities = store.allActivityDefinitions()
            val quickCfg = quickRecordStore.loadFromAtlasStore(store)
            val defaultAcc = runCatching { store.inferDefaultAccountForUi() }.getOrDefault("")
            val recurringList = runCatching { store.recurringRules() }.getOrDefault(emptyList())
            val monthlyBudget = runCatching { store.monthlyBudgetCny() }.getOrNull()
            val plansData = runCatching { store.planWorkspace() }.getOrDefault(PlanWorkspaceData())
            lastLoadedDate = LocalDate.now()
            val actualEpoch = store.currentEpoch()
            update { cur ->
                if (actualEpoch < cur.datasetEpoch) {
                    cur
                } else {
                    cur.copy(
                        theme = appearance.s("mode", ThemeDefaults.MODE),
                        compact = appearance.optInt("compact") == 1,
                        themeConfig = theme.s("config"),
                        themeId = theme.s("id"),
                        objects = objects,
                        historyMetric = historyMetric.orEmpty(),
                        historyFrom = historyFrom,
                        historyTo = historyTo,
                        historyQuery = historyQuery,
                        historyOffset = historyOffset,
                        historyOrder = historyOrder,
                        timeline = timeline,
                        analysisLayout = layout,
                        timers = timers,
                        reminders = reminders,
                        accountBalances = balances,
                        assetGroups = groups,
                        conflictReasons = conflicts,
                        datasetEpoch = actualEpoch,
                        workflows = workflows,
                        activityDefinitions = activities,
                        quickConfig = quickCfg,
                        defaultAccountName = defaultAcc,
                        quickMetricId = if (quickCfg.enabled) cur.quickMetricId else "",
                        quickDraft = if (quickCfg.enabled) cur.quickDraft else "",
                        quickAccount = if (quickCfg.enabled) cur.quickAccount else "",
                        quickFieldDrafts = if (quickCfg.enabled) cur.quickFieldDrafts else emptyMap(),
                        quickError = if (quickCfg.enabled) cur.quickError else "",
                        quickFocusedRole = if (quickCfg.enabled) cur.quickFocusedRole else "",
                        canUndo = canUndoNow,
                        canRedo = canRedoNow,
                        recurringRules = recurringList,
                        monthlyBudgetCny = monthlyBudget,
                        planWorkspace = plansData,
                        revision = cur.revision + 1
                    )
                }
            }
    }

    private fun refreshCommittedState(): Boolean {
        val previous = state.value
        val refreshed = store.readDataset {
            val change = store.commits.value
            if (change == null || previous.datasetEpoch >= change.datasetEpoch) return@readDataset false
            val affected = change.receiptIds?.takeIf { change.datasetEpoch == previous.datasetEpoch + 1L }
                ?: receiptTargets(previous.homeTurns)
            refreshHomeTurnReceipts(affected)
            load()
            true
        }
        if (refreshed) {
            val current = state.value
            if (current.timers.map(JSONObject::toString) != previous.timers.map(JSONObject::toString) ||
                current.reminders.map(JSONObject::toString) != previous.reminders.map(JSONObject::toString)) {
                syncReminderAlarms()
            }
        }
        return refreshed
    }
    fun work(title: String, block: suspend () -> JSONObject) = launchLocalWork(title, block)

    /**
     * 本地快速操作（表单记账、编辑、删除、撤销、提醒开关、备份等）走独立 localMutex，
     * 不再被首页 AI 长耗时思考阻塞，也不覆盖首页正在流式输出的思考与回复状态。
     */
    private fun launchLocalWork(
        title: String,
        block: suspend () -> JSONObject
    ) = viewModelScope.launch(Dispatchers.IO) {
        localMutex.withLock {
            update { it.copy(localBusy = true, busy = true, status = if (it.aiBusy) it.status else title, error = "") }
            try {
                val result = block()
                ensureActive()
                val defaultMessage = if (result.s("status") == "PREVIEW") "请确认操作" else "已完成"
                val response = result.s("message", defaultMessage)
                val outcomes = result.optJSONObject("steps")?.let { steps ->
                    steps.keys().asSequence().mapNotNull(steps::optJSONObject).toList()
                }.orEmpty()
                val reminderScheduled = outcomes.any { it.has("reminder") }
                val timerStarted = outcomes.firstOrNull { it.optBoolean("timerStarted") }
                val alertsEnabled = outcomes.any { it.optBoolean("reminderEnabled") }
                val isFailureResult = result.s("status") == "FAILED"
                val baseMessage = when {
                    isFailureResult -> result.s("error", result.s("message", "操作失败"))
                    reminderScheduled -> "提醒已保存"
                    timerStarted != null -> "计时已开始"
                    outcomes.size == 1 && outcomes.first().s("message").isNotBlank() -> outcomes.first().s("message")
                    response == "已完成 1 项操作" && !title.startsWith("正在") -> "${title}完成"
                    else -> response
                }
                val pending = (if (result.s("status") == "PREVIEW") result.getJSONObject("plan") else result.optJSONObject("question"))
                update { previous ->
                    previous.copy(
                        result = if (isFailureResult || previous.aiBusy) previous.result else result,
                        error = if (isFailureResult) baseMessage else "",
                        pending = pending ?: previous.pending,
                        status = if (previous.aiBusy && !isFailureResult) previous.status else baseMessage,
                        notificationRequest = if (reminderScheduled || alertsEnabled || (timerStarted?.optInt("minutes") ?: 0) > 0) {
                            previous.notificationRequest + 1
                        } else previous.notificationRequest
                    )
                }
                if (loadMutex.withLock { refreshCommittedState() }) {
                    val isUndoNotice = title == "正在撤销" || baseMessage.startsWith("已撤销：")
                    update { cur ->
                        cur.copy(
                            undoSnackbarToken = if (!isUndoNotice && cur.canUndo) cur.undoSnackbarToken + 1 else cur.undoSnackbarToken,
                            redoSnackbarToken = if (isUndoNotice && cur.canRedo) cur.redoSnackbarToken + 1 else cur.redoSnackbarToken
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                update { it.copy(status = "操作失败：" + (e.message?.take(160) ?: "请重试"), error = e.message?.take(300) ?: "操作失败") }
            } finally {
                runCatching { loadMutex.withLock { refreshCommittedState() } }.onFailure {
                    android.util.Log.w("AtlasModel", "Could not refresh committed data", it)
                }
                update { cur -> cur.copy(localBusy = false, busy = cur.aiBusy) }
            }
        }
    }

    private fun launchWork(
        title: String, imageWork: Boolean, finishesHome: Boolean = false,
        relatedHomeId: String? = null, isSubmission: Boolean = false, isAiWork: Boolean = true,
        block: suspend () -> JSONObject
    ) = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        val generationAtStart = actionGeneration.get()
        commandMutex.withLock {
            if ((isSubmission || imageWork) && actionGeneration.get() != generationAtStart) {
                return@withLock
            }
            update {
                it.copy(
                    aiBusy = if (isAiWork) true else it.aiBusy,
                    localBusy = if (!isAiWork) true else it.localBusy,
                    busy = true,
                    processingImage = imageWork,
                    status = title,
                    error = "",
                    liveReasoning = if (isAiWork) "" else it.liveReasoning,
                    liveAnswer = if (isAiWork) "" else it.liveAnswer
                )
            }
            try {
                val completed = block()
                if ((isSubmission || imageWork) && actionGeneration.get() != generationAtStart) {
                    throw CancellationException("stale result after undo/cancel")
                }
                val result = if (finishesHome) finalizeHomeResult(completed) else completed
                ensureActive()
                val defaultMessage = if (result.s("status") == "PREVIEW") "请确认操作" else "已完成"
                val response = result.s("message", defaultMessage)
                val outcomes = result.optJSONObject("steps")?.let { steps ->
                    steps.keys().asSequence().mapNotNull(steps::optJSONObject).toList()
                }.orEmpty()
                val reminderScheduled = outcomes.any { it.has("reminder") }
                val timerStarted = outcomes.firstOrNull { it.optBoolean("timerStarted") }
                val alertsEnabled = outcomes.any { it.optBoolean("reminderEnabled") }
                val isFailureResult = result.s("status") == "FAILED"
                val partialWarning = result.s("_partialWarning").also { result.remove("_partialWarning") }
                val baseMessage = when {
                    isFailureResult -> result.s("error", result.s("message", "附件读取失败"))
                    reminderScheduled -> "提醒已保存"
                    timerStarted != null -> "计时已开始"
                    outcomes.size == 1 && outcomes.first().s("message").isNotBlank() -> outcomes.first().s("message")
                    response == "已完成 1 项操作" && !title.startsWith("正在") -> "${title}完成"
                    else -> response
                }
                val message = if (partialWarning.isNotBlank() && !isFailureResult) {
                    if (baseMessage.isBlank()) partialWarning else "$baseMessage\n注：$partialWarning"
                } else baseMessage
                val pending = (if (result.s("status") == "PREVIEW") result.getJSONObject("plan") else result.optJSONObject("question"))?.apply {
                    val req = state.value.homeRequest
                    if (req != null) {
                        if (!has("originalInput") || s("originalInput").isBlank()) put("originalInput", req.input)
                        if (!has("exchanges") && req.exchanges.isNotEmpty()) put("exchanges", org.json.JSONArray(req.exchanges))
                    }
                }
                val request = state.value.homeRequest
                val completesRequest = finishesHome && (relatedHomeId == null || request?.id == relatedHomeId)
                val turn = request?.takeIf { completesRequest && pending == null && result.s("status") == "DONE" }
                    ?.let { HomeTurn(it, result, message) }
                turn?.let(conversation::append)
                update { previous ->
                    previous.copy(
                        result = if (isFailureResult) null else result,
                        error = if (isFailureResult) message else "",
                        pending = pending ?: if (isFailureResult) previous.pending else previous.pending.takeUnless { completesRequest },
                        status = message,
                        homeRequest = if (isFailureResult) previous.homeRequest else previous.homeRequest.takeUnless { turn != null || pending != null && !completesRequest },
                        homeTurns = turn?.let { previous.homeTurns + it } ?: previous.homeTurns,
                        images = if (turn == null) previous.images else previous.images.map { it.copy(forReply = false) },
                        notificationRequest = if (reminderScheduled || alertsEnabled || (timerStarted?.optInt("minutes") ?: 0) > 0) {
                            previous.notificationRequest + 1
                        } else previous.notificationRequest
                    )
                }
                if (loadMutex.withLock { refreshCommittedState() }) {
                    val isUndoNotice = title == "正在撤销" || message.startsWith("已撤销：")
                    update { cur ->
                        cur.copy(
                            undoSnackbarToken = if (!isUndoNotice && cur.canUndo) cur.undoSnackbarToken + 1 else cur.undoSnackbarToken,
                            redoSnackbarToken = if (isUndoNotice && cur.canRedo) cur.redoSnackbarToken + 1 else cur.redoSnackbarToken
                        )
                    }
                }
            } catch(e:CancellationException) {
                throw e
            } catch(e:Exception) {
                ensureActive()
                update{it.copy(status="操作失败："+(e.message?.take(160) ?: "请重试"),error=e.message?.take(300) ?: "操作失败")}
            } finally {
                runCatching { loadMutex.withLock { refreshCommittedState() } }.onFailure {
                    android.util.Log.w("AtlasModel", "Could not refresh committed data", it)
                }
                update { cur ->
                    val nextAi = if (isAiWork) false else cur.aiBusy
                    val nextLocal = if (!isAiWork) false else cur.localBusy
                    cur.copy(
                        aiBusy = nextAi,
                        localBusy = nextLocal,
                        busy = nextAi || nextLocal,
                        processingImage = if (imageWork) false else cur.processingImage,
                        canStopRequest = if (isAiWork) false else cur.canStopRequest,
                        liveReasoning = if (isAiWork) "" else cur.liveReasoning,
                        liveAnswer = if (isAiWork) "" else cur.liveAnswer
                    )
                }
            }
        }
    }.also { job ->
        if (imageWork) imageJob = job
        if (isSubmission) requestJob = job
        job.start()
    }
    fun action(id:String,args:JSONObject,title:String=id,confirmed:Boolean=false)=work(title){actions.single(id,args,title,confirmed)}

    fun syncReminders() = viewModelScope.launch(Dispatchers.IO) { syncReminderAlarms() }

    fun saveRecurringRule(rule: RecurringRule) = work("保存周期账单") {
        val current = store.recurringRules().toMutableList()
        val idx = current.indexOfFirst { it.id == rule.id }
        if (idx >= 0) current[idx] = rule else current.add(rule)
        store.saveRecurringRulesDirect(current)
        obj("message" to "已保存周期账单「${rule.title}」")
    }

    fun deleteRecurringRule(ruleId: String) = work("删除周期账单") {
        val next = store.recurringRules().filterNot { it.id == ruleId }
        store.saveRecurringRulesDirect(next)
        obj("message" to "已删除周期账单")
    }

    fun saveMonthlyBudget(amount: java.math.BigDecimal?) = work("保存月度预算") {
        store.saveMonthlyBudgetDirect(amount)
        val msg = if (amount != null && amount.signum() > 0) {
            "已设置月度支出预算 ${displayDecimal(amount, 0)} 元"
        } else {
            "已清除月度支出预算"
        }
        obj("message" to msg)
    }

    fun postRecurringRuleNow(ruleId: String) = work("记入周期账单") {
        val today = LocalDate.now()
        val ymKey = YearMonth.from(today).toString()
        val rules = store.recurringRules().toMutableList()
        val idx = rules.indexOfFirst { it.id == ruleId }
        require(idx >= 0) { "未找到该周期账单" }
        val rule = rules[idx]
        require(rule.lastPostedMonth != ymKey) { "该周期账单本月已入账" }
        val metric = store.one("atlas_objects", rule.metricId)
            ?.takeIf { it.optInt("archived") == 0 }
            ?: error("关联收支指标已归档或不存在")
        val cfg = JSONObject(metric.s("config", "{}"))
        val dueDay = effectiveDueDayOfMonth(rule.dayOfMonth, YearMonth.from(today))
        val targetDate = YearMonth.from(today).atDay(minOf(dueDay, today.dayOfMonth)).toString()
        val recordArgs = obj(
            "metricId" to rule.metricId,
            "value" to rule.amount,
            "unit" to cfg.s("unit", "元").ifBlank { "元" },
            "date" to targetDate,
            "recordTitle" to rule.title.ifBlank { metric.s("title") },
            "zone" to ZoneId.systemDefault().id
        ).apply {
            if (rule.account.isNotBlank()) put("account", rule.account) else put("noDefaultAccount", true)
        }
        val plan = obj(
            "requestId" to "recurring:${rule.id}:$ymKey",
            "title" to "周期账单：${rule.title}",
            "rawInput" to "周期账单 ${rule.title} ${rule.amount} 元",
            "steps" to JSONArray().put(
                obj("stepId" to "s1", "actionId" to "atlas.record", "args" to recordArgs)
            )
        )
        val res = actions.execute(plan, confirmed = true)
        if (res.s("status") == "DONE") {
            rules[idx] = rule.copy(lastPostedMonth = ymKey)
            store.saveRecurringRulesDirect(rules)
        }
        res.put("message", "已记入本月周期账单「${rule.title}」 ${rule.amount} 元")
    }

    /** 启动与回到前台时静默检查并自动入账开启了 autoPost 的到期周期账单（按月幂等绝不重复扣账）。 */
    fun syncDueRecurringRules() = viewModelScope.launch(Dispatchers.IO) {
        localMutex.withLock {
            runCatching {
                val today = LocalDate.now()
                val ym = YearMonth.from(today)
                val ymKey = ym.toString()
                val rules = store.recurringRules().toMutableList()
                val due = evaluateDueRecurringRules(rules, today, autoOnly = true)
                if (due.isEmpty()) return@runCatching
                var postedCount = 0
                for (rule in due) {
                    val metric = store.one("atlas_objects", rule.metricId)
                        ?.takeIf { it.optInt("archived") == 0 } ?: continue
                    val cfg = runCatching { JSONObject(metric.s("config", "{}")) }.getOrDefault(JSONObject())
                    val dueDay = effectiveDueDayOfMonth(rule.dayOfMonth, ym)
                    val recordArgs = obj(
                        "metricId" to rule.metricId,
                        "value" to rule.amount,
                        "unit" to cfg.s("unit", "元").ifBlank { "元" },
                        "date" to ym.atDay(dueDay).toString(),
                        "recordTitle" to rule.title.ifBlank { metric.s("title") },
                        "zone" to ZoneId.systemDefault().id
                    ).apply {
                        if (rule.account.isNotBlank()) put("account", rule.account) else put("noDefaultAccount", true)
                    }
                    val plan = obj(
                        "requestId" to "recurring:${rule.id}:$ymKey",
                        "title" to "自动记入周期账单：${rule.title}",
                        "rawInput" to "周期账单 ${rule.title} ${rule.amount} 元",
                        "steps" to JSONArray().put(
                            obj("stepId" to "s1", "actionId" to "atlas.record", "args" to recordArgs)
                        )
                    )
                    val executed = runCatching { actions.execute(plan, confirmed = true) }.getOrNull()
                    if (executed?.s("status") == "DONE") {
                        val idx = rules.indexOfFirst { it.id == rule.id }
                        if (idx >= 0) rules[idx] = rule.copy(lastPostedMonth = ymKey)
                        postedCount++
                    }
                }
                if (postedCount > 0) {
                    store.saveRecurringRulesDirect(rules)
                    loadMutex.withLock { refreshCommittedState() }
                }
            }
        }
    }

    fun syncPlanSettlements() = viewModelScope.launch(Dispatchers.IO) {
        localMutex.withLock {
            runCatching {
                val today = LocalDate.now()
                val current = store.planWorkspace(ledgerLimit = 1)
                if (current.plans.isEmpty()) return@runCatching
                val settled = store.settleExpiredPlansDirect(today)
                if (settled.settledCount > 0 || current.lastSettledDate != today.toString()) {
                    loadMutex.withLock { refreshCommittedState() }
                }
            }
        }
    }

    fun savePlan(plan: AtlasPlan, reminderEnabled: Boolean? = null, reminderTime: String = "") = work("保存计划") {
        val finalReminderId = if (reminderEnabled != null) {
            store.syncPlanReminderDirect(plan, reminderEnabled, reminderTime)
        } else {
            plan.reminderId
        }
        val saved = plan.copy(reminderId = finalReminderId)
        store.upsertPlanDirect(saved)
        if (reminderEnabled != null) syncReminderAlarms()
        val msg = if (finalReminderId.isNotBlank() && reminderEnabled == true) {
            "已保存计划「${saved.title}」并开启 $reminderTime 闹铃"
        } else {
            "已保存计划「${saved.title}」"
        }
        obj("message" to msg)
    }

    fun deletePlan(planId: String) = work("删除计划") {
        val (title, reminderId) = store.deletePlanDirect(planId)
        if (reminderId.isNotBlank()) {
            store.deletePlanReminderIfExists(reminderId)
            syncReminderAlarms()
        }
        obj("message" to if (title.isNotBlank()) "已删除计划「$title」" else "已删除计划")
    }

    fun toggleOrAdvancePlan(planId: String, onCelebrated: ((String) -> Unit)? = null) = work("更新计划") {
        val res = store.toggleOrAdvancePlanDirect(planId, LocalDate.now())
        if (res.celebrated) onCelebrated?.invoke(planId)
        obj("message" to res.message, "notice" to true)
    }

    fun markPlanFailed(planId: String) = work("结算未完成") {
        val res = store.markPlanFailedDirect(planId, LocalDate.now())
        obj("message" to res.message, "notice" to true)
    }

    fun makeupFailedPlan(planId: String, periodKey: String) = work("补记完成") {
        val res = store.makeupFailedPlanDirect(planId, periodKey)
        obj("message" to res.message, "notice" to true)
    }

    fun excuseFailedPlan(planId: String, periodKey: String) = work("转为请假") {
        val res = store.excuseFailedPlanDirect(planId, periodKey)
        obj("message" to res.message, "notice" to true)
    }

    fun setPlanFrozenUntil(planId: String, untilDate: String) = work("请假设置") {
        val clean = untilDate.trim()
        val from = if (clean.isBlank()) "" else LocalDate.now().toString()
        store.setPlanFrozenUntilDirect(planId, from, clean)
        val msg = if (clean.isNotBlank()) "已请假冻结至 $clean（期间免扣分、保连胜）" else "已恢复该计划正常打卡"
        obj("message" to msg, "notice" to true)
    }

    fun setGlobalVacationUntil(untilDate: String) = work("休假模式") {
        val clean = untilDate.trim()
        val from = if (clean.isBlank()) "" else LocalDate.now().toString()
        store.setGlobalVacationUntilDirect(from, clean)
        val msg = if (clean.isNotBlank()) "已开启全局休假模式至 $clean（所有计划免扣分、保连胜）" else "已结束全局休假模式"
        obj("message" to msg, "notice" to true)
    }

    fun dismissPlanCatchUpSummary() = viewModelScope.launch(Dispatchers.IO) {
        localMutex.withLock {
            runCatching {
                store.dismissCatchUpSummaryDirect()
                loadMutex.withLock { refreshCommittedState() }
            }
        }
    }

    /**
     * 后台异步执行运行时数据一致性自检：
     * - silent = true（启动自检）：健康时完全零打扰；发现口径异常时提示用户前往「我的 → 数据管理」查看；
     * - silent = false（手动自检）：将最新结果写入状态并弹出反馈。
     */
    fun runDataIntegrityCheck(silent: Boolean = false) = viewModelScope.launch(Dispatchers.IO) {
        val report = runCatching { DataIntegrityChecker.run(store) }.getOrNull() ?: return@launch
        update { it.copy(integrityReport = report) }
        if (!silent) {
            reportNotice(report.headline)
        } else if (report.hasCriticalFailure) {
            reportNotice("${report.headline}，请在「我的 → 数据管理」查看详情")
        }
    }

    fun addStarlightReward(title: String, costPoints: Int, note: String = "") = work("添加心愿") {
        val reward = store.addStarlightRewardDirect(title, costPoints, note)
        obj("message" to "已添加星辉心愿「${reward.title}」（${reward.costPoints} 星辉）")
    }

    fun deleteStarlightReward(rewardId: String) = work("删除心愿") {
        store.deleteStarlightRewardDirect(rewardId)
        obj("message" to "已删除心愿奖励")
    }

    fun redeemStarlightReward(rewardId: String) = work("兑换心愿") {
        val res = store.redeemStarlightRewardDirect(rewardId)
        obj("message" to res.message, "notice" to true)
    }

    private fun syncReminderAlarms() {
        runCatching { reminderAlarms.sync() }.onFailure { android.util.Log.w("AtlasReminders", "Could not schedule", it) }
        runCatching { TimerNotificationController.sync(getApplication(), store) }
        runCatching { AtlasQuickWidgetProvider.updateAll(getApplication()) }
    }

    fun toggleTurnStar(turnId: String) {
        var nextStarred: Boolean? = null
        update { prev ->
            prev.copy(homeTurns = prev.homeTurns.map { turn ->
                if (turn.request.id == turnId) {
                    val toggled = !turn.starred
                    nextStarred = toggled
                    turn.copy(starred = toggled)
                } else turn
            })
        }
        val targetState = nextStarred ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { conversation.setStarred(turnId, targetState) }
        }
    }

    suspend fun searchConversation(keyword: String, starredOnly: Boolean): List<HomeTurn> =
        withContext(Dispatchers.IO) {
            runCatching { conversation.search(keyword, starredOnly) }.getOrDefault(emptyList())
        }

    fun saveLiveInsight(title: String, request: JSONObject) {
        val cleanTitle = title.trim().ifBlank { "我的常用洞察" }
        val components = JSONArray().put(
            obj(
                "component" to "live_query",
                "title" to cleanTitle,
                "request" to request.copyJson()
            )
        )
        action(
            "atlas.createView",
            obj("title" to cleanTitle, "pinned" to true, "first" to true, "components" to components),
            "固定常用洞察「$cleanTitle」"
        )
    }
    fun execute(plan: JSONObject, confirmed: Boolean = false, fromPending: Boolean = false): Job {
        val current = state.value.homeRequest
        val requestId = current?.id?.takeIf { fromPending }
        val expectedPending = state.value.pending
        return launchWork("正在保存", false, finishesHome = fromPending, relatedHomeId = requestId) {
            if (fromPending && (state.value.pending !== expectedPending || state.value.homeRequest?.id != requestId)) {
                return@launchWork obj("message" to "")
            }
            val command = plan.copyJson().apply {
                if (!optBoolean("imageImport") && s("rawInput").isEmpty()) put("rawInput", draft)
            }
            if (command.optBoolean("ai") || command.optBoolean("review")) actions.validateProposedPlan(command)
            val fromChoice = command.optBoolean("fromChoice")
            command.remove("fromChoice")
            val choiceTitle = command.s("choiceTitle")
            command.remove("choiceTitle")
            if (fromChoice && choiceTitle.isNotBlank() && expectedPending?.has("question") == true) {
                update {
                    val request = it.homeRequest ?: HomeRequest(uid(), expectedPending.s("rawInput"), emptyList())
                    it.copy(homeRequest = request.copy(exchanges = request.exchanges +
                        obj("question" to expectedPending.s("question"), "reply" to choiceTitle)))
                }
            }
            homeQuestion(command)?.let { return@launchWork localResult(it) }
            if (fromChoice && requiresReview(command)) {
                return@launchWork obj("status" to "PREVIEW", "plan" to command, "message" to "请核对后保存")
            }
            require(command.optJSONArray("steps")?.objects().orEmpty().none(PlanReview::metricSelectionPending)) {
                "请选择每笔记录的归属"
            }
            val preCapturedId = command.s("_capturedEventId")
            if (preCapturedId.isNotBlank()) {
                val alive = store.one("atlas_events", preCapturedId)?.optInt("deleted") == 0
                require(alive) { "对应原话记录已被撤销或删除，已取消重复写入" }
                bindPreCapturedEventToPlan(command, preCapturedId, store)
            }
            val result = actions.execute(command, confirmed && !fromChoice)
            if (result.s("status") == "DONE") {
                val executedActionIds = command.optJSONArray("steps")?.objects()?.map { it.s("actionId") }.orEmpty()
                if (executedActionIds.any { it == "plan.manage" || it.startsWith("reminder.") }) {
                    syncReminderAlarms()
                }
                val plannedReply = command.s("reply").trim()
                if (plannedReply.isNotBlank() && result.s("answer").isBlank()) {
                    result.put("answer", plannedReply)
                } else if (command.optBoolean("summarize")) {
                    result.put("summarize", true)
                }
                if (command.optBoolean("ai") || command.optBoolean("local")) {
                    val attIds = command.optJSONArray("attachmentIds")?.let { arr ->
                        (0 until arr.length()).map(arr::getString).toSet()
                    }.orEmpty()
                    if (command.optBoolean("imageImport") || attIds.isNotEmpty()) {
                        finishAttachments(command.imageUris(), attIds, command.s("imageDescription").ifBlank { command.s("submittedDraft") })
                    } else {
                        clearSubmittedDraft(command.s("submittedDraft").ifBlank { command.s("rawInput") })
                    }
                    saveReply("")
                }
            }
            result
        }
    }
    private fun matchDirectHistoryAction(input: String): JSONObject? {
        val cleaned = input.trim().trimEnd('。', '！', '!', '？', '?', ' ')
        if (cleaned.isBlank()) return null
        val isUndo = Regex("^(?:请|帮我)?(?:撤销|撤回)(?:(?:刚才|刚刚|最近|上一条|上一步|这笔|那笔)?(?:的)?(?:修改|更改|改动|编辑|操作|记录|删除))?$").matches(cleaned)
        val isRedo = Regex("^(?:请|帮我)?(?:重做|取消撤销|恢复刚才(?:撤销|撤回)的(?:修改|操作|记录)?)$").matches(cleaned)
        val actionId = when {
            isUndo -> "system.undo"
            isRedo -> "system.redo"
            else -> return null
        }
        return obj(
            "title" to if (isUndo) "撤销操作" else "恢复操作",
            "rawInput" to input,
            "ai" to true,
            "steps" to JSONArray().put(obj("stepId" to "s1", "actionId" to actionId, "args" to JSONObject()))
        )
    }

    private fun lastAnalysis(): JSONObject? =
        state.value.homeTurns.asReversed().firstNotNullOfOrNull { it.result.analysisBlocks().lastOrNull() }

    private fun buildFullPlanningContext(
        evidence: String,
        task: JSONObject? = null,
        deferSwitchExecution: Boolean = false,
        imagesInReply: Boolean = false
    ): Pair<List<JSONObject>, JSONObject> {
        val statsByMetric = store.metricLatestStats()
        val available = store.objects(all = true).map { objRow ->
            if (objRow.s("type") != "METRIC") objRow
            else {
                val copy = objRow.copyJson()
                val stat = statsByMetric[objRow.s("id")]
                if (stat != null) {
                    copy.put("recordCount", stat.optLong("cnt"))
                    copy.put("latestDate", stat.s("latest_date"))
                    val cfg = runCatching { JSONObject(objRow.s("config", "{}")) }.getOrNull()
                    if (cfg?.s("kind") == "SNAPSHOT") {
                        store.latestFactForMetric(objRow.s("id"))?.opt("value")?.let { copy.put("latestValue", it) }
                    }
                } else {
                    copy.put("recordCount", 0L)
                }
                copy
            }
        }
        val recentConversation = state.value.homeTurns.takeLast(6).map { turn ->
            val touchedObjects = JSONArray()
            val executedSteps = turn.result.optJSONObject("steps")?.let { steps ->
                steps.keys().asSequence().mapNotNull(steps::optJSONObject).mapNotNull { step ->
                    if (step.has("type") && step.has("id") && step.s("id").isNotBlank()) {
                        touchedObjects.put(obj("id" to step.s("id"), "type" to step.s("type"), "title" to step.s("title")))
                    } else if (step.has("keptId") && step.s("keptId").isNotBlank()) {
                        touchedObjects.put(obj("id" to step.s("keptId"), "type" to "VIEW", "title" to step.s("keptTitle")))
                    } else if (step.has("object_id") && step.s("object_id").isNotBlank()) {
                        val targetObj = available.firstOrNull { it.s("id") == step.s("object_id") }
                        touchedObjects.put(obj("id" to step.s("object_id"), "type" to (targetObj?.s("type") ?: "VIEW"), "title" to (targetObj?.s("title") ?: "")))
                    } else if (step.optJSONObject("analysis")?.s("objectId").orEmpty().isNotBlank()) {
                        val aObj = step.getJSONObject("analysis")
                        touchedObjects.put(obj("id" to aObj.s("objectId"), "type" to "VIEW", "title" to aObj.s("title")))
                    }
                    when {
                        step.has("metricTitle") && step.has("id") -> {
                            val acc = step.optJSONObject("fields")?.s("account").orEmpty()
                            val v = step.s("displayValue").ifBlank { step.s("value") }
                            val t = step.s("recordTitle").ifBlank { step.s("metricTitle") }
                            listOfNotNull(t, v.takeIf(String::isNotBlank), step.s("date").takeIf(String::isNotBlank),
                                acc.takeIf(String::isNotBlank)).joinToString(" ")
                        }
                        step.optBoolean("balanceProjection") -> {
                            val acc = step.s("account").ifBlank { "账户" }
                            val v = step.s("value")
                            if (v.isNotBlank()) "$acc 余额 $v" else step.s("reason")
                        }
                        step.has("key") -> "${step.s("key")}=${step.s("value")}"
                        step.has("type") && step.has("title") -> "${step.s("type")}:${step.s("title")} ${step.s("message")}".trim()
                        step.s("message").isNotBlank() -> step.s("message")
                        else -> null
                    }
                }.joinToString("；")
            }.orEmpty()
            val turnImageCount = maxOf(
                turn.request.imageCount,
                turn.request.images.size,
                turn.request.attachments.count { it.isImage }
            )
            obj(
                "input" to turn.request.input.take(400),
                "imageCount" to turnImageCount,
                "exchanges" to JSONArray(turn.request.exchanges.takeLast(4).map { ex ->
                    obj("question" to ex.s("question").take(150), "reply" to ex.s("reply").take(250))
                }),
                "lastReply" to turn.request.exchanges.lastOrNull()?.s("reply")?.take(250),
                "response" to turn.result.s("answer").ifBlank { turn.message }.take(400),
                "executed" to executedSteps.take(400),
                "touchedObjects" to touchedObjects
            )
        }
        val quickCfg = quickRecordStore.loadFromAtlasStore(store)
        val (accounts, groups) = store.financialOverview()
        val financeOverview = runCatching { actions.dispatch("finance.overview", JSONObject()) }.getOrNull()
        val workspaceFiles = runCatching { store.workspaceFiles().take(60) }.getOrDefault(emptyList())
        val handoff = runCatching { store.sessionHandoff() }.getOrDefault("")
        val planWs = runCatching { store.planWorkspace() }.getOrDefault(PlanWorkspaceData())
        val todayPlanDate = LocalDate.now()
        val reminderClockById = store.reminders().associate { it.s("id") to it.s("local_time").take(5) }
        val planSummaryObj = obj(
            "starlightPoints" to planWs.points,
            "rank" to resolveStarlightRank(planWs.points).first.title,
            "monthlyGraceAvailable" to planWs.hasMonthlyGraceAvailable(todayPlanDate),
            "vacationUntilDate" to planWs.vacationUntilDate.ifBlank { null },
            "plans" to JSONArray(planWs.plans.filterNot { it.archived }.take(30).map { p ->
                obj(
                    "id" to p.id,
                    "title" to p.title,
                    "criteria" to p.note.ifBlank { null },
                    "kind" to p.kind.id,
                    "targetDate" to p.targetDate,
                    "weeklyTarget" to if (p.kind == PlanKind.WEEKLY) p.weeklyTarget else null,
                    "enabled" to p.enabled,
                    "reward" to p.rewardPoints,
                    "penalty" to p.penaltyPoints,
                    "doneToday" to PlanEngine.isCompletedForDate(p, todayPlanDate),
                    "failedToday" to PlanEngine.isFailedForDate(p, todayPlanDate),
                    "frozenToday" to PlanEngine.isProtectedForDate(p, planWs, todayPlanDate),
                    "streak" to PlanEngine.currentStreak(p, todayPlanDate),
                    "weeklyProgress" to if (p.kind == PlanKind.WEEKLY) "${PlanEngine.weeklyCountForDate(p, todayPlanDate)}/${p.weeklyTarget}" else null,
                    "reminderTime" to reminderClockById[p.reminderId]?.takeIf(String::isNotBlank)
                )
            }),
            "rewards" to JSONArray(planWs.rewards.take(20).map { r ->
                obj("id" to r.id, "title" to r.title, "costPoints" to r.costPoints, "redeemedCount" to r.redeemedCount)
            })
        )
        val recurringObj = obj(
            "monthlyBudgetCny" to runCatching { store.monthlyBudgetCny()?.stripTrailingZeros()?.toPlainString() }.getOrNull(),
            "rules" to JSONArray(runCatching { store.recurringRules() }.getOrDefault(emptyList()).map { it.toJson() })
        )
        val context = obj(
            "appearance" to ThemeRepository(store).appearance(),
            "objects" to JSONArray(available.take(200)),
            "objectsTruncated" to (available.size > 200),
            "workspaceFiles" to JSONArray(workspaceFiles),
            "financialOverview" to financeOverview,
            "planMode" to planSummaryObj,
            "recurringAndBudget" to recurringObj,
            "sessionHandoff" to handoff.ifBlank { null },
            "selectedObjectId" to settings.prefs.getString("selected", ""),
            "currentPage" to currentPage,
            "quickRecord" to obj(
                "enabled" to quickCfg.enabled,
                "customized" to quickCfg.customized,
                "selectedIds" to JSONArray(quickCfg.selectedIds)
            ),
            "accounts" to JSONArray(accounts),
            "assetGroups" to JSONArray(groups),
            "preferences" to JSONArray(store.preferences()),
            "activityDefinitions" to JSONArray(store.allActivityDefinitions()),
            "workflows" to JSONArray(store.query("SELECT * FROM atlas_workflows")),
            "activeTimers" to JSONArray(state.value.timers.map { t ->
                val title = available.firstOrNull { it.s("id") == t.s("metric_id") }?.s("title").orEmpty()
                t.copyJson().put("title", title)
            }),
            "reminders" to JSONArray(store.reminders()),
            "recentConversation" to JSONArray(recentConversation),
            "analysisLayout" to JSONArray(store.query("SELECT * FROM atlas_layout ORDER BY position,id")),
            "currentTask" to task,
            "deferSwitchExecution" to deferSwitchExecution,
            "userEvidence" to evidence,
            "lastAnalysis" to lastAnalysis()?.analysisScope(),
            "imagesInReply" to imagesInReply,
            "recentOperations" to JSONArray(store.recentRecordOperations())
        )
        return available to context
    }

    /**
     * 将本会话最近几轮对话构建为标准 OpenAI 多轮 messages（user / assistant 交替），
     * 并按需为相关历史轮次附带本地压缩原图：
     * - 日常纯文字记账不再重复上传几轮前的旧大图，大幅降低带宽与首字延迟；
     * - 只要用户提及上文/图片/补记，或上一轮发了图尚未落库，立即附带历史原图供视觉复核。
     */
    private fun buildHistoryMessagesForModel(turns: List<HomeTurn>, currentInput: String = ""): List<JSONObject> {
        val recent = turns.takeLast(6)
        if (recent.isEmpty()) return emptyList()

        fun turnImageRefs(req: HomeRequest): List<Pair<String, String?>> {
            val refs = linkedMapOf<String, String?>()
            req.attachments.filter { it.isImage }.forEach { att ->
                val key = att.localPath?.takeIf(String::isNotBlank) ?: att.uri
                if (key.isNotBlank()) refs.putIfAbsent(key, att.localPath)
            }
            req.images.forEach { path ->
                if (path.isNotBlank() && path !in refs) refs[path] = path
            }
            return refs.entries.map { it.key to it.value }
        }

        fun turnHadCommittedWrite(turn: HomeTurn): Boolean {
            val steps = turn.result.optJSONObject("steps") ?: return false
            return steps.keys().asSequence().mapNotNull(steps::optJSONObject).any { step ->
                step.has("metricTitle") || step.has("savedEvent") || step.has("transferAmount") || step.has("workspaceFileId")
            }
        }

        // 按需挑选最多 2 轮、总计最多 3 张相关历史图片随对话传给模型
        val encodedByTurnIndex = mutableMapOf<Int, List<String>>()
        var remainingImages = 3
        var remainingTurnsWithImages = 2
        for (idx in recent.indices.reversed()) {
            if (remainingImages <= 0 || remainingTurnsWithImages <= 0) break
            val turnsAgo = recent.size - idx
            if (!shouldInlineHistoryImages(currentInput, turnsAgo, turnHadCommittedWrite(recent[idx]))) {
                continue
            }
            val refs = turnImageRefs(recent[idx].request)
            if (refs.isEmpty()) continue
            val encoded = mutableListOf<String>()
            for ((uriStr, localPath) in refs) {
                if (remainingImages <= 0) break
                val resolved = ChatImageStore.resolveReadableUri(uriStr, localPath)
                val url = runCatching { ImageText.dataUrl(getApplication(), resolved, maxSide = 1024) }.getOrNull()
                if (url != null) {
                    encoded.add(url)
                    remainingImages--
                }
            }
            if (encoded.isNotEmpty()) {
                encodedByTurnIndex[idx] = encoded
                remainingTurnsWithImages--
            }
        }

        val out = mutableListOf<JSONObject>()
        recent.forEachIndexed { idx, turn ->
            val req = turn.request
            val encodedImgs = encodedByTurnIndex[idx].orEmpty()
            val declaredImgCount = maxOf(req.imageCount, req.images.size, req.attachments.count { it.isImage })
            val userText = req.input.trim().take(1200)
            if (encodedImgs.isNotEmpty()) {
                val contentArr = JSONArray()
                val leadText = userText.ifBlank { "（发送了 ${encodedImgs.size} 张图片）" }
                contentArr.put(obj("type" to "text", "text" to leadText))
                encodedImgs.forEachIndexed { i, url ->
                    contentArr.put(obj("type" to "text", "text" to "（上文附带的第 ${i + 1} 张图片）"))
                    contentArr.put(obj("type" to "image_url", "image_url" to obj("url" to url)))
                }
                out.add(obj("role" to "user", "content" to contentArr))
            } else {
                val imgHint = if (declaredImgCount > 0) "（附带了 $declaredImgCount 张图片）" else ""
                val textBody = listOf(userText, imgHint).filter(String::isNotBlank).joinToString(" ")
                if (textBody.isNotBlank()) out.add(obj("role" to "user", "content" to textBody))
            }

            req.exchanges.takeLast(3).forEach { ex ->
                val q = ex.s("question").trim().take(400)
                val r = ex.s("reply").trim().take(600)
                if (q.isNotBlank()) out.add(obj("role" to "assistant", "content" to q))
                if (r.isNotBlank()) out.add(obj("role" to "user", "content" to r))
            }

            val assistantReply = turn.result.s("answer").trim().ifBlank { turn.message.trim() }.take(1200)
            if (assistantReply.isNotBlank()) {
                out.add(obj("role" to "assistant", "content" to assistantReply))
            }
        }
        return out
    }

    private suspend fun planInput(
        input: String,
        images: List<DraftImage>,
        task: JSONObject? = null,
        evidence: String = input,
        attachments: List<ChatAttachment> = emptyList(),
        deferSwitchExecution: Boolean = (task != null),
        capturedEventId: String = ""
    ): JSONObject {
        // 若刚点过「新对话」且后台隐藏交接文档仍在收尾，轻量等待最多 6 秒以保证新对话开局即拿到交接脉络
        val pendingHandoff = handoffJob
        if (pendingHandoff != null && pendingHandoff.isActive) {
            withTimeoutOrNull(6_000) { pendingHandoff.join() }
        }
        val (available, context) = buildFullPlanningContext(
            evidence = evidence,
            task = task,
            deferSwitchExecution = deferSwitchExecution,
            imagesInReply = (task != null && images.isNotEmpty())
        )
        val config=settings.ai()
        if(!config.configured) throw AiUnavailable("这条还需要 AI 帮忙理解。要连接一个模型吗？","setup")
        var imageData = images.map { image ->
            currentCoroutineContext().ensureActive()
            val readableUri = ChatImageStore.resolveReadableUri(image.uri, image.localPath)
            runCatching { ImageText.dataUrl(getApplication(), readableUri) }.getOrNull()
        }
        val nonImageAttachments = attachments.filter { !it.isImage }
        val usableImageIndices = images.indices.filter { idx ->
            imageData[idx] != null || !images[idx].reading?.text.isNullOrBlank()
        }
        val failedImageIndices = images.indices.filterNot { it in usableImageIndices }.toMutableList()
        if (images.isNotEmpty() && usableImageIndices.isEmpty() && nonImageAttachments.isEmpty() && isAttachmentOnlyCommand(evidence)) {
            val failedSummary = failedImageIndices.joinToString("、") { "第 ${it + 1} 张图片" }
            val failMsg = "${failedSummary}暂时无法读取，请移除或重新添加后再试。"
            return obj(
                "status" to "FAILED",
                "message" to failMsg,
                "error" to failMsg,
                "_failedImageUris" to JSONArray(failedImageIndices.map { images[it].uri })
            )
        }
        // Keep 1-based positions aligned with original image slots so Planner's "第 N 张图片" matches imageSources[].index
        var activeImageData: List<String?> = images.indices.map { idx ->
            if (idx in usableImageIndices) imageData[idx] else null
        }
        fun buildImageSourcesList(indices: List<Int>, includeVisual: Boolean): List<JSONObject> = indices.map { origIdx ->
            val img = images[origIdx]
            obj(
                "index" to origIdx + 1,
                "uri" to img.uri,
                "visual" to (includeVisual && imageData[origIdx] != null)
            )
        }
        fun putContextImageSources(sourcesList: List<JSONObject>) {
            val sanitized = sourcesList.map { it.copyJson().apply { remove("uri") } }
            context.put("imageImport", true).put("imageSources", JSONArray(sanitized))
        }
        var currentImageSources = buildImageSourcesList(usableImageIndices, includeVisual = true)
        if (currentImageSources.isNotEmpty()) {
            putContextImageSources(currentImageSources)
        }
        if (nonImageAttachments.isNotEmpty()) {
            context.put("attachmentSources", ChatAttachmentSanitizer.formatAttachmentsForAiContext(nonImageAttachments))
        }
        fun attachImageFailureMetadata(out: JSONObject): JSONObject {
            if (failedImageIndices.isEmpty()) return out
            val failedUris = failedImageIndices.map { images[it].uri }
            val failedLabels = failedImageIndices.joinToString("、") { origIdx ->
                val name = state.value.attachments.firstOrNull { a -> a.uri == images[origIdx].uri }?.name
                if (!name.isNullOrBlank()) "第 ${origIdx + 1} 张（$name）" else "第 ${origIdx + 1} 张图片"
            }
            val warn = "以下图片无法读取并已跳过：$failedLabels，可移除或重选后再试；以上仅就可读内容处理"
            out.put("_failedImageUris", JSONArray(failedUris))
            val existingWarn = out.s("_partialWarning")
            out.put("_partialWarning", if (existingWarn.isBlank()) warn else "$existingWarn；$warn")
            return out
        }

        val planGeneration = actionGeneration.get()
        var attempt=0
        val inlineGuard: (JSONObject) -> Boolean = { candidate ->
            !requiresReview(candidate) && homeQuestion(candidate) == null && capturedEventId.isBlank()
        }
        val progressUpdater: (String) -> Unit = { stage ->
            if (stage.isNotBlank()) update { it.copy(status = stage) }
        }
        val reasoningUpdater: (String) -> Unit = { r ->
            if (r.isNotBlank()) update { it.copy(liveReasoning = r) }
        }
        val contentUpdater: (String) -> Unit = { c ->
            update { it.copy(liveAnswer = c) }
        }
        val historyMessages = buildHistoryMessagesForModel(state.value.homeTurns, input)
        while(true) {
            val rawPlan = try {
                planner.plan(
                    config = config,
                    input = input,
                    context = context,
                    imageData = activeImageData,
                    historyMessages = historyMessages,
                    onProgress = progressUpdater,
                    onReasoningDelta = reasoningUpdater,
                    onContentDelta = contentUpdater,
                    canExecuteInline = inlineGuard
                )
            } catch (e: AiUnavailable) {
                if (!e.imageRejected) throw e
                val hasFallbackContent = nonImageAttachments.isNotEmpty() || !isAttachmentOnlyCommand(evidence)
                if (!hasFallbackContent) throw e
                usableImageIndices.forEach { if (it !in failedImageIndices) failedImageIndices.add(it) }
                activeImageData = emptyList()
                currentImageSources = emptyList()
                context.remove("imageImport")
                context.remove("imageSources")
                update { it.copy(status = "正在整理文字与可用附件", liveReasoning = "", liveAnswer = "") }
                planner.plan(
                    config = config,
                    input = input,
                    context = context,
                    historyMessages = historyMessages.map { stripImagePartsFromMessage(it) },
                    onProgress = progressUpdater,
                    onReasoningDelta = reasoningUpdater,
                    onContentDelta = contentUpdater,
                    canExecuteInline = inlineGuard
                )
            }
            currentCoroutineContext().ensureActive()
            val switched = rawPlan.optBoolean("switchTask")
            if (switched && deferSwitchExecution) {
                // 先在提交层切开旧任务与旧附件来源，禁止用旧上下文提前执行或预览新计划
                return obj("switchTask" to true, "_deferredSwitch" to true)
            }
            if (rawPlan.optBoolean("inlineExecuted")) {
                if (switched) rawPlan.put("switchTask", true)
                return attachImageFailureMetadata(rawPlan)
            }
            val plan = rawPlan
            if (plan.has("question")) {
                if (capturedEventId.isNotBlank()) plan.put("_capturedEventId", capturedEventId)
                return attachImageFailureMetadata(obj("message" to plan.getString("question"), "question" to plan, "switchTask" to switched))
            }
            if (capturedEventId.isNotBlank() && !switched) {
                bindPreCapturedEventToPlan(plan, capturedEventId, store)
            }
            homeQuestion(plan)?.let { return attachImageFailureMetadata(localResult(it).apply { if (switched) put("switchTask", true) }) }
            if (plan.has("answer")) return attachImageFailureMetadata(plan.put("status", "DONE").put("message", ""))
            if (requiresReview(plan)) {
                return attachImageFailureMetadata(obj("status" to "PREVIEW", "plan" to plan, "switchTask" to switched,
                    "message" to if (usableImageIndices.isNotEmpty()) "识别完成，请核对后保存" else "请核对后保存"))
            }
            try {
                synchronized(this) {
                    update { it.copy(status = "正在执行", canStopRequest = false, processingImage = false) }
                }
                currentCoroutineContext().ensureActive()
                if (actionGeneration.get() != planGeneration) {
                    throw CancellationException("stale AI plan discarded after undo/stop")
                }
                if (capturedEventId.isNotBlank() && !switched) {
                    val stillAlive = store.one("atlas_events", capturedEventId)?.optInt("deleted") == 0
                    if (!stillAlive) {
                        throw CancellationException("pre-captured event was undone or deleted before AI response")
                    }
                }
                val executed = actions.execute(plan)
                val planReasoning = plan.s("_reasoning")
                if (planReasoning.isNotBlank()) executed.put("_reasoning", planReasoning)
                plan.optJSONArray("_savedMemories")?.takeIf { it.length() > 0 }?.let {
                    executed.put("_savedMemories", it)
                }
                if (executed.s("status") == "DONE") {
                    val plannedReply = plan.s("reply").trim()
                    if (plannedReply.isNotBlank() && executed.s("answer").isBlank()) {
                        executed.put("answer", plannedReply)
                    } else if (plan.optBoolean("summarize")) {
                        executed.put("summarize", true)
                    }
                }
                executed.put("_executedActions", JSONArray(plan.optJSONArray("steps")?.objects()?.map { it.s("actionId") }.orEmpty()))
                if (switched) executed.put("switchTask", true)
                return attachImageFailureMetadata(executed)
            } catch(missing:CapabilityMissing) {
                require(++attempt<=2){"还需要补充这项操作的细节"}
                context.put("missingAction",missing.action)
                update { it.copy(status = "正在思考…", canStopRequest = true) }
            }
        }
    }
    private fun requiresReview(plan: JSONObject): Boolean {
        if (plan.optBoolean("imageImport") || plan.optBoolean("review")) return true
        val steps = plan.optJSONArray("steps")?.objects().orEmpty()
        val deleteCount = steps.count { it.s("actionId") in setOf("atlas.deleteRecord", "atlas.deleteEvent") }
        if (deleteCount > 1) return true
        val deleteObjCount = steps.count { it.s("actionId") == "atlas.deleteObject" }
        if (deleteObjCount > 10) return true
        return steps.any { step ->
            val action = step.s("actionId")
            PlanReview.metricSelectionPending(step) ||
                (action == "atlas.deleteEvent" && step.optJSONObject("args")?.s("scope") == "wholeEvent") ||
                action in setOf(
                    "reminder.delete", "finance.removeDuplicatePair"
                )
        }
    }

    fun submit(input:String) {
        if (state.value.pending == null) submitInput(input, null)
    }

    fun submitImages(useDraft: Boolean = false): Job? = submitAttachments(useDraft)

    fun submitAttachments(useDraft: Boolean = true): Job? {
        val current = state.value
        if ((current.images.isEmpty() && current.attachments.isEmpty()) || current.pending != null) return null
        val description = current.draft.takeIf { useDraft }.orEmpty()
        val picUris = collectDraftImageUris(current.images.filterNot { it.forReply }, current.attachments.filterNot { it.forReply })
        return submitInput(description, null, picUris, description)
    }

    /**
     * 计划页「一键发图/拍照交给 AI 验货打卡」直达发送：
     * - 空闲时直接将选中的 1~N 张截图连同语义验货指令提交给 AI，不误清空、不混入首页未发送的草稿与附件；
     * - 若当前 AI 正在忙或处于追问待回复状态，则先安全放进首页草稿并提示用户，绝不丢图。
     */
    fun submitPlanProofImages(plan: AtlasPlan, uris: List<Uri>): Job? {
        val uniqueUris = uris.map { it.toString().trim() }.filter(String::isNotBlank).distinct()
        if (uniqueUris.isEmpty()) return null
        val prompt = buildPlanProofPrompt(plan)
        val current = state.value
        if (current.busy || current.pending != null) {
            addAttachments(uris, forceImage = true)
            if (current.pending == null && current.draft.isBlank()) {
                saveDraft(prompt)
            }
            reportNotice("已带入「${plan.title}」验货图片，当前回复完成后点击发送即可")
            return null
        }
        val directAttachments = uniqueUris.map { uriStr ->
            val parsed = ChatAttachmentStore.parseUri(uriStr)
            val rawName = parsed.lastPathSegment?.substringAfterLast('/')?.takeIf(String::isNotBlank)
                ?: "验货截图_${(uriStr.hashCode() and 0xFFFF)}.jpg"
            val safeName = ChatAttachmentStore.sanitizeFileName(rawName)
            val ext = safeName.substringAfterLast('.', "").ifBlank { "jpg" }
            ChatAttachment(
                uri = uriStr,
                name = safeName,
                extension = ext,
                mimeType = "image/jpeg",
                category = AttachmentCategory.IMAGE,
                forReply = false
            )
        }
        return submitInput(
            input = prompt,
            task = null,
            pictureUris = uniqueUris,
            imageDescription = prompt,
            explicitAttachments = directAttachments
        )
    }

    fun setQuickRecordEnabled(enabled: Boolean) {
        actions.single(
            "atlas.setQuickRecord",
            obj("enabled" to enabled),
            if (enabled) "开启快捷记录" else "关闭快捷记录"
        )
        val updated = quickRecordStore.loadFromAtlasStore(store)
        val (canUndoNow, canRedoNow) = store.undoAvailability()
        update {
            it.copy(
                quickConfig = updated,
                canUndo = canUndoNow,
                canRedo = canRedoNow,
                quickMetricId = if (enabled) it.quickMetricId else "",
                quickDraft = if (enabled) it.quickDraft else "",
                quickFieldDrafts = if (enabled) it.quickFieldDrafts else emptyMap(),
                quickError = if (enabled) it.quickError else "",
                quickFocusedRole = if (enabled) it.quickFocusedRole else ""
            )
        }
    }

    fun saveQuickRecordSelection(selectedIds: List<String>) {
        actions.single(
            "atlas.setQuickRecord",
            obj("selectedIds" to JSONArray(selectedIds)),
            if (selectedIds.isEmpty()) "清空快捷记录" else "调整快捷记录"
        )
        val updated = quickRecordStore.loadFromAtlasStore(store)
        val (canUndoNow, canRedoNow) = store.undoAvailability()
        update { it.copy(quickConfig = updated, canUndo = canUndoNow, canRedo = canRedoNow) }
    }

    fun resetQuickRecordSelection() {
        actions.single(
            "atlas.setQuickRecord",
            obj("resetRecommended" to true),
            "恢复推荐快捷记录"
        )
        val updated = quickRecordStore.loadFromAtlasStore(store)
        val (canUndoNow, canRedoNow) = store.undoAvailability()
        update { it.copy(quickConfig = updated, canUndo = canUndoNow, canRedo = canRedoNow) }
    }

    fun reportNotice(message: String, isError: Boolean = false) {
        update { it.copy(status = message, error = if (isError) message else "") }
    }

    fun startQuickRecord(targetId: String) {
        update { cur ->
            if (cur.busy || cur.pending != null || cur.images.isNotEmpty() || cur.attachments.isNotEmpty()) cur
            else {
                val metric = cur.objects.firstOrNull { it.s("id") == targetId }
                val cfg = metric?.let { runCatching { JSONObject(it.s("config", "{}")) }.getOrNull() }
                val isCnyCashflow = cfg != null &&
                    cfg.s("role") in setOf("expense", "income") &&
                    Units.currency(cfg.s("unit")) == "CNY"
                val preselectedAccount = if (isCnyCashflow) cur.defaultAccountName else ""
                cur.copy(
                    quickMetricId = targetId,
                    quickDraft = "",
                    quickAccount = preselectedAccount,
                    quickFieldDrafts = emptyMap(),
                    quickError = "",
                    quickFocusedRole = ""
                )
            }
        }
    }

    fun saveQuickDraft(text: String) = update { it.copy(quickDraft = text, quickError = "") }

    fun saveQuickAccount(account: String) = update { it.copy(quickAccount = account.trim(), quickError = "") }

    fun saveQuickFieldDraft(role: String, text: String) = update {
        it.copy(quickFieldDrafts = it.quickFieldDrafts + (role to text), quickError = "")
    }

    fun closeQuickRecord() = update {
        if (it.busy) it else it.copy(
            quickMetricId = "",
            quickDraft = "",
            quickAccount = "",
            quickFieldDrafts = emptyMap(),
            quickError = "",
            quickFocusedRole = ""
        )
    }

    fun submitQuickRecord() {
        val current = state.value
        val targetId = current.quickMetricId
        if (targetId.isBlank() || current.busy || current.pending != null) return

        if (targetId.startsWith("activity:")) {
            val activityName = targetId.removePrefix("activity:")
            val def = store.activityDefinition(activityName)
            if (def == null) {
                update { it.copy(quickError = "未找到活动定义") }
                return
            }
            val dims = parseActivityDimensions(def)
            if (dims.isEmpty()) {
                update { it.copy(quickError = "活动定义不完整") }
                return
            }

            val parsedValues = mutableListOf<JSONObject>()
            for (dim in dims) {
                val text = current.quickFieldDrafts[dim.role]?.trim().orEmpty()
                if (text.isEmpty()) {
                    update { it.copy(quickError = "请输入${dim.label}", quickFocusedRole = dim.role) }
                    return
                }
                val normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
                val dec = runCatching { decimal(normalized) }.getOrNull()
                if (dec == null) {
                    update { it.copy(quickError = "请在${dim.label}输入有效数字", quickFocusedRole = dim.role) }
                    return
                }
                parsedValues.add(obj(
                    "metricId" to dim.metricId,
                    "value" to dec.toPlainString(),
                    "unit" to dim.unit,
                    "role" to dim.role,
                    "label" to dim.label
                ))
            }

            if (!submitting.compareAndSet(false, true)) return
            val job = launchWork("正在保存", false, finishesHome = true, isSubmission = true) {
                try {
                    val whenEntered = ZonedDateTime.now()
                    val dateStr = whenEntered.toLocalDate().toString()
                    val occurredAt = whenEntered.toInstant().toString()
                    val zone = whenEntered.zone.id

                    val rawInput = "$activityName " + parsedValues.joinToString(" ") { "${it.s("value")} ${it.s("unit")}" }
                    val request = "$activityName · " + parsedValues.joinToString(" · ") { "${it.s("value")}${it.s("unit")}" }

                    update { it.copy(homeRequest = HomeRequest(uid(), request, emptyList()), result = null) }

                    val plan = Offline.buildActivityRecordPlan(
                        rawInput, activityName, dateStr, parsedValues,
                        occurredAt = occurredAt, zone = zone
                    )
                    val result = actions.execute(plan, confirmed = true)
                    update { it.copy(
                        quickMetricId = "",
                        quickDraft = "",
                        quickFieldDrafts = emptyMap(),
                        quickError = "",
                        quickFocusedRole = ""
                    ) }
                    result
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    update { it.copy(quickError = e.message?.take(180) ?: "保存失败", homeRequest = null) }
                    obj("message" to "")
                }
            }
            job.invokeOnCompletion {
                if (requestJob === job) requestJob = null
                submitting.set(false)
            }
            return
        }

        val metricId = current.quickMetricId
        val text = java.text.Normalizer.normalize(current.quickDraft.trim(), java.text.Normalizer.Form.NFKC)
        val value = runCatching { decimal(text) }.getOrNull()
        if (value == null) {
            update { it.copy(quickError = "请输入数字") }
            return
        }
        if (!submitting.compareAndSet(false, true)) return
        val job = launchWork("正在保存", false, finishesHome = true, isSubmission = true, isAiWork = false) {
            try {
                val metric = store.one("atlas_objects", metricId)
                require(metric != null && isQuickMetric(metric)) { "这个指标需要完整录入" }
                val config = JSONObject(metric.s("config"))
                val whenEntered = ZonedDateTime.now()
                val unit = config.s("unit")
                val title = metric.s("title")
                val role = config.s("role")
                val isCnyCashflow = role in setOf("income", "expense") && Units.currency(unit) == "CNY"
                val chosenAccount = current.quickAccount.trim()
                val request = "${title} · ${analysisMeasurement(value, unit, displayPlaces(config))}"
                update { it.copy(homeRequest = HomeRequest(uid(), request, emptyList()), result = null) }
                val args = obj("metricId" to metricId, "value" to value.toPlainString(), "unit" to unit,
                    "date" to whenEntered.toLocalDate().toString(), "zone" to whenEntered.zone.id,
                    "occurredAt" to whenEntered.toInstant().toString().takeUnless { config.s("kind") == "ALLOCATION" })
                if (isCnyCashflow) {
                    if (chosenAccount.isNotBlank()) args.put("account", chosenAccount)
                    else args.put("noDefaultAccount", true)
                }
                val result = actions.single("atlas.record", args, request)
                update { it.copy(
                    quickMetricId = "",
                    quickDraft = "",
                    quickAccount = "",
                    quickFieldDrafts = emptyMap(),
                    quickError = "",
                    quickFocusedRole = ""
                ) }
                result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                update { it.copy(quickError = e.message?.take(180) ?: "请核对数值", homeRequest = null) }
                obj("message" to "")
            }
        }
        job.invokeOnCompletion {
            if (requestJob === job) requestJob = null
            submitting.set(false)
        }
    }

    /**
     * 开启干净的新对话：立即清空当前聊天界面，同时在后台静默让当前模型总结一份隐藏交接文档，
     * 不在界面或文件列表中展示，仅在下一次新对话启动时悄悄递给模型无缝衔接。
     */
    fun startNewConversation() = launchWork("正在开启新对话", false, isAiWork = false) {
        val endingTurns = state.value.homeTurns.toList()
        actionGeneration.incrementAndGet()
        cancelBackgroundEnrichments()
        conversation.clear()
        ChatImageStore.clearOwnedCopies(getApplication())
        ChatAttachmentStore.clearOwnedCopies(getApplication())
        ChatThumbnailCache.clear()
        saveDraft("")
        update { it.copy(homeTurns = emptyList(), earlierTurns = null, homeRequest = null, pending = null, reply = "",
            liveReasoning = "", liveAnswer = "", images = emptyList(), attachments = emptyList(), quickMetricId = "", quickDraft = "",
            quickFieldDrafts = emptyMap(), quickError = "", quickFocusedRole = "") }
        val config = settings.ai()
        if (config.configured && endingTurns.isNotEmpty()) {
            handoffJob?.cancel()
            handoffJob = viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    val previous = store.sessionHandoff()
                    val summary = planner.summarizeSessionHandoff(config, previous, endingTurns)
                    if (summary.isNotBlank()) store.saveSessionHandoff(summary)
                }
            }
        }
        obj("message" to "")
    }

    fun clearSessionHandoff() = viewModelScope.launch(Dispatchers.IO) {
        handoffJob?.cancel()
        runCatching { store.clearSessionHandoff() }
        update { it.copy(revision = it.revision + 1) }
    }

    fun deleteTurn(turnId: String) = viewModelScope.launch(Dispatchers.IO) {
        if (turnId.isBlank() || state.value.busy) return@launch
        commandMutex.withLock {
            val target = state.value.homeTurns.firstOrNull { it.request.id == turnId } ?: return@withLock
            conversation.delete(turnId)
            update { cur ->
                val remaining = cur.homeTurns.filterNot { it.request.id == turnId }
                cur.copy(
                    homeTurns = remaining,
                    result = if (cur.result === target.result) null else cur.result,
                    status = "已删除该轮对话"
                )
            }
        }
    }

    fun handleSharedContent(text: String?, imageUris: List<Uri>) {
        val cleanText = text?.trim().orEmpty()
        if (cleanText.isBlank() && imageUris.isEmpty()) return
        if (!state.value.busy && state.value.pending == null && state.value.quickMetricId.isNotBlank()) {
            closeQuickRecord()
        }
        if (cleanText.isNotBlank()) {
            val existing = state.value.draft.trim()
            val merged = when {
                existing.isBlank() || existing == cleanText -> cleanText
                else -> "$existing\n$cleanText"
            }
            saveDraft(merged)
        }
        if (imageUris.isNotEmpty()) {
            addAttachments(imageUris, forceImage = true)
        }
        val notice = when {
            cleanText.isNotBlank() && imageUris.isNotEmpty() -> "已带入分享的文字与 ${imageUris.size} 张图片，发送即可整理"
            imageUris.isNotEmpty() -> "已带入分享的 ${imageUris.size} 张图片，可直接发送或补充说明"
            else -> "已带入分享内容，发送即可记录或分析"
        }
        reportNotice(notice)
    }

    fun clearConversation() = launchWork("正在清空对话", false, isAiWork = false) {
        handoffJob?.cancel()
        actionGeneration.incrementAndGet()
        cancelBackgroundEnrichments()
        conversation.clear()
        runCatching { store.clearSessionHandoff() }
        ChatImageStore.clearOwnedCopies(getApplication())
        ChatAttachmentStore.clearOwnedCopies(getApplication())
        ChatThumbnailCache.clear()
        saveDraft("")
        update { it.copy(homeTurns = emptyList(), earlierTurns = null, homeRequest = null, pending = null, reply = "",
            liveReasoning = "", liveAnswer = "", images = emptyList(), attachments = emptyList(), quickMetricId = "", quickDraft = "",
            quickFieldDrafts = emptyMap(), quickError = "", quickFocusedRole = "") }
        obj("message" to "")
    }

    fun loadEarlierConversation() = viewModelScope.launch(Dispatchers.IO) {
        val before = state.value.earlierTurns ?: return@launch
        loadMutex.withLock {
            if (before != state.value.earlierTurns) return@withLock
            val earlier = conversation.read(before)
            update { it.copy(homeTurns = earlier.turns + it.homeTurns, earlierTurns = earlier.before) }
            refreshHomeTurnReceipts(receiptTargets(earlier.turns))
        }
    }

    fun submitReply(input:String = state.value.reply) {
        submitReplyJob(input)
    }

    internal fun submitReplyJob(input: String = state.value.reply): kotlinx.coroutines.Job? {
        val current = state.value
        val task = current.pending?.takeIf { it.has("question") } ?: return null
        val added = collectDraftImageUris(current.replyImages, current.replyAttachments)
        return submitInput(input, task, task.imageUris() + added, replyImageCount = added.size)
    }

    fun retryInput() {
        val pending=state.value.pending ?: return
        val pendingTask = pending.optJSONObject("retryTask")
        val pendingAttachmentIds = pending.optJSONArray("retryAttachmentIds")?.let { arr ->
            (0 until arr.length()).map(arr::getString).toSet()
        }.orEmpty()
        submitInput(pending.s("retryInput"), pendingTask,
            pending.imageUris(), pending.s("imageDescription"), pending.optInt("retryImageCount"),
            retrying = true, retryAttachmentIds = pendingAttachmentIds)
    }

    private fun submitInput(
        input:String, task:JSONObject?, pictureUris: List<String> = task?.imageUris().orEmpty(),
        imageDescription: String = task?.s("imageDescription").orEmpty(), replyImageCount: Int = 0,
        retrying: Boolean = false, retryAttachmentIds: Set<String> = emptySet(),
        explicitAttachments: List<ChatAttachment>? = null
    ): Job? {
        val includePrior = task != null || retrying
        val priorPending = task ?: state.value.pending.takeIf { retrying }
        val currentDraftAttachments = if (explicitAttachments != null) {
            explicitAttachments
        } else if (retrying && retryAttachmentIds.isNotEmpty()) {
            val fromState = state.value.attachments.filter { it.id in retryAttachmentIds }
            val fromPending = jsonArrayAttachments(priorPending?.optJSONArray("retryAttachments"))
                .filter { it.id in retryAttachmentIds }
            val byId = linkedMapOf<String, ChatAttachment>()
            (fromPending + fromState).forEach { item ->
                byId[item.id] = byId[item.id]?.let { mergeAttachmentCopy(it, item) } ?: item
            }
            byId.values.toList()
        } else if (task == null) {
            state.value.attachments
        } else {
            state.value.replyAttachments
        }
        val priorAttachmentHints = if (includePrior) {
            collectTurnAttachments(
                state.value.homeRequest,
                priorPending,
                currentDraftAttachments,
                includePrior = true
            )
        } else currentDraftAttachments
        val attached = pictureUris.isNotEmpty() || priorAttachmentHints.isNotEmpty()
        if (state.value.busy || input.isBlank() && (!attached || task != null && replyImageCount == 0 && currentDraftAttachments.isEmpty())) return null
        if (task != null && input.trim().trimEnd('。', '！', '!') in setOf("取消", "不记了", "算了")) {
            actionGeneration.incrementAndGet()
            return retainInterruptedTurn("已取消", input)
        }
        val nowMs = System.currentTimeMillis()
        val dedupKey = if (task == null && !attached && !retrying) input.trim() else ""
        if (dedupKey.isNotEmpty() && dedupKey == lastSubmittedKey && nowMs - lastSubmittedAtMs < 1200L) {
            return null
        }
        if (!submitting.compareAndSet(false, true)) return null
        if (dedupKey.isNotEmpty()) {
            lastSubmittedKey = dedupKey
            lastSubmittedAtMs = nowMs
        }
        val snapshotImages = if (explicitAttachments != null) {
            explicitAttachments.filter { it.isImage }.map { DraftImage(it.uri, localPath = it.localPath) }
        } else state.value.images
        val snapshotAttachments = explicitAttachments ?: state.value.attachments
        val submittedUriSet = pictureUris.toSet()
        val submittedAttIds = currentDraftAttachments.map { it.id }.toSet()
        // 发送瞬间立即清空底部输入框的文字、图片与附件（直达显式提交不触碰首页原有草稿）
        if (explicitAttachments != null) {
            // 保留首页原本未发完的文字草稿和附件，零副作用
        } else if (task != null) {
            update { prev ->
                prev.copy(
                    reply = "",
                    images = prev.images.filterNot { it.forReply || it.uri in submittedUriSet },
                    attachments = prev.attachments.filterNot { it.forReply || it.id in submittedAttIds || it.uri in submittedUriSet }
                )
            }
        } else {
            val shouldClearMainDraft = input.isNotBlank() || submittedUriSet.isNotEmpty() || submittedAttIds.isNotEmpty()
            update { prev ->
                prev.copy(
                    draft = if (shouldClearMainDraft && (prev.draft == input || submittedUriSet.isNotEmpty() || submittedAttIds.isNotEmpty())) "" else prev.draft,
                    images = prev.images.filterNot { !it.forReply && (it.uri in submittedUriSet || submittedAttIds.isNotEmpty()) },
                    attachments = prev.attachments.filterNot { !it.forReply && (it.id in submittedAttIds || it.uri in submittedUriSet) }
                )
            }
            if (shouldClearMainDraft) {
                settings.prefs.edit().putString("draft", "").apply()
            }
        }
        val job = launchWork(if(attached) (if(priorAttachmentHints.any{!it.isImage}) "正在读取附件" else "正在识别图片") else "正在理解需求",attached, finishesHome = true, isSubmission = true) {
            val processedAttachments = currentDraftAttachments.map { rawAtt ->
                // 若 addAttachments 的后台并发落盘协程正在处理该附件，先等待其结果，避免双协程并发争抢同一 content:// 流
                val att = attachmentPrepJobs[rawAtt.id]?.let { pendingJob ->
                    runCatching { pendingJob.await() }.getOrNull()
                } ?: rawAtt
                val hasValidLocal = att.localPath?.let { p -> java.io.File(p).let { f -> f.exists() && f.length() > 0L } } == true
                val withCopy = if (hasValidLocal) att else {
                    if (att.isImage) {
                        runCatching {
                            val copyPath = ChatImageStore.saveReadableCopy(getApplication(), att.uri)
                            val copyFile = java.io.File(copyPath)
                            if (copyFile.exists() && copyFile.length() > 0L && ChatImageStore.isLocalOwnedCopy(getApplication(), copyPath)) {
                                att.copy(localPath = copyPath, sizeBytes = copyFile.length(), readingStatus = ReadingStatus.SUCCESS, errorMessage = null)
                            } else att
                        }.getOrDefault(att)
                    } else {
                        runCatching {
                            val (p, sz) = ChatAttachmentStore.saveAttachmentCopy(getApplication(), att.uri)
                            att.copy(localPath = p, sizeBytes = if (att.sizeBytes <= 0) sz else att.sizeBytes)
                        }.getOrDefault(att)
                    }
                }
                if (withCopy.category.readable && withCopy.readingStatus != ReadingStatus.SUCCESS && !withCopy.isImage) {
                    ChatAttachmentExtractor.extract(getApplication(), withCopy)
                } else withCopy
            }
            val prior = state.value.homeRequest.takeIf { includePrior }
            val original = prior?.input ?: priorPending?.s("originalInput", priorPending.s("rawInput")) ?: input
            val priorExchanges = prior?.exchanges ?: priorPending?.optJSONArray("exchanges")?.objects().orEmpty()
            val priorInitialAttachments = when {
                task == null && !retrying -> processedAttachments
                prior != null -> prior.attachments
                task == null -> processedAttachments
                else -> jsonArrayAttachments(priorPending?.optJSONArray("retryInitialAttachments"))
            }
            val activeAttachments = collectTurnAttachments(
                prior,
                priorPending,
                processedAttachments,
                includePrior = includePrior
            )
            val activeById = activeAttachments.associateBy { it.id }
            val syncedInitialAttachments = priorInitialAttachments.map { activeById[it.id] ?: it }
            val syncedPriorExchanges = priorExchanges.map { ex ->
                val rawArr = ex.optJSONArray("attachments") ?: return@map ex
                val updatedArr = JSONArray()
                for (i in 0 until rawArr.length()) {
                    val o = rawArr.optJSONObject(i) ?: continue
                    val parsed = ChatAttachment.fromJson(o)
                    updatedArr.put((parsed?.let { activeById[it.id] ?: it }?.toJson()) ?: o)
                }
                ex.copyJson().put("attachments", updatedArr)
            }
            val activePartition = partitionTurnAttachments(
                attachments = activeAttachments,
                hasPictures = pictureUris.isNotEmpty(),
                userText = input,
                hasReply = task != null
            )
            if (activePartition.blockSubmission) {
                // 全部文件不可读且无其它可用输入：恢复草稿文字与坏文件入口，允许直接移除或更换重试
                val failMsg = activePartition.failureNotice ?: "附件无法读取，请移除或更换有效文件后重试"
                update { prev ->
                    prev.copy(
                        draft = if (task == null && prev.draft.isBlank()) input else prev.draft,
                        reply = if (task != null && prev.reply.isBlank()) input else prev.reply,
                        attachments = (prev.attachments + processedAttachments).distinctBy { it.id },
                        images = (prev.images + snapshotImages.filter { it.uri in submittedUriSet }).distinctBy { it.uri }
                    )
                }
                if (task == null && input.isNotBlank()) settings.prefs.edit().putString("draft", input).apply()
                return@launchWork obj("status" to "FAILED", "message" to failMsg, "error" to failMsg)
            }
            val processedByUri = processedAttachments.associateBy { it.uri }
            val localCopies = pictureUris.map { uri ->
                val existingLocal = processedByUri[uri]?.localPath
                    ?: snapshotImages.firstOrNull { it.uri == uri }?.localPath
                    ?: snapshotAttachments.firstOrNull { it.uri == uri }?.localPath
                    ?: state.value.images.firstOrNull { it.uri == uri }?.localPath
                    ?: state.value.attachments.firstOrNull { it.uri == uri }?.localPath
                val validLocal = existingLocal?.takeIf { java.io.File(it).let { f -> f.exists() && f.length() > 0 } }
                validLocal ?: ChatImageStore.saveReadableCopy(getApplication(), uri)
            }
            val initialImages = if (task == null) {
                prior?.images?.takeIf { retrying && it.isNotEmpty() } ?: localCopies
            } else prior?.images.orEmpty()
            val replyImages = if (task != null && !retrying && replyImageCount > 0) localCopies.takeLast(replyImageCount) else emptyList()
            val replyAttJson = if (task != null && !retrying && processedAttachments.isNotEmpty()) {
                JSONArray(processedAttachments.map { (activeById[it.id] ?: it).toJson() })
            } else null
            val updated = when {
                retrying -> state.value.pending?.s("question")?.takeIf(String::isNotBlank)?.let {
                    syncedPriorExchanges + obj("question" to it)
                } ?: syncedPriorExchanges
                task == null -> syncedPriorExchanges
                else -> syncedPriorExchanges + obj("question" to task.s("question"), "reply" to input,
                    "imageCount" to replyImageCount, "images" to JSONArray(replyImages),
                    "attachments" to replyAttJson)
            }
            val activeUsableAttachments = activePartition.usableAttachments
            val activeAttached = pictureUris.isNotEmpty() || activeUsableAttachments.isNotEmpty()
            val request = HomeRequest(prior?.id ?: uid(), original, updated,
                prior?.imageCount ?: (pictureUris.size - replyImageCount),
                initialImages,
                attachments = syncedInitialAttachments)
            val submittedDraft = imageDescription.ifBlank { original.takeIf { prior?.imageCount == 0 }.orEmpty() }
            update { it.copy(homeRequest = request, result = null) }
            val evidence = composeUserSpeechEvidence(original, updated)
            val images = readImages(pictureUris, localCopies, snapshotImages)
            fun question(message:String,next:String="reply") = obj("question" to obj("question" to message,
                "next" to next,"retryInput" to input,"retryTask" to task, "retryImageCount" to replyImageCount,
                "retryInitialAttachments" to JSONArray(syncedInitialAttachments.map { it.toJson() }),
                "retryAttachmentIds" to JSONArray(activeAttachments.map { it.id }),
                "retryAttachments" to JSONArray(activeAttachments.map { it.toJson() }),
                "originalInput" to original,"rawInput" to evidence,"exchanges" to JSONArray(updated)))
            fun buildPhotoEventPlan(note: String, pics: List<DraftImage>): JSONObject {
                val nowZdt = ZonedDateTime.now()
                val cleanedNote = note.trim().takeUnless { isAttachmentOnlyCommand(it) }.orEmpty()
                val textBody = cleanedNote.ifBlank { "照片记录（${pics.size} 张）" }
                val date = Offline.parseExplicitDate(cleanedNote) ?: nowZdt.toLocalDate()
                val keepLocal = settings.keepEventMediaLocal()
                val retentionMode = if (keepLocal) "LOCAL_COPY" else "SOURCE_URI"
                val mediaItems = JSONArray()
                pics.forEachIndexed { idx, img ->
                    val mediaId = uid()
                    val sourceCandidate = img.localPath?.takeIf(String::isNotBlank) ?: img.uri
                    val persistentPath = ChatImageStore.promoteToEventMedia(
                        context = getApplication(),
                        sourcePathOrUri = sourceCandidate,
                        mediaId = mediaId,
                        keepLocalCopy = keepLocal,
                        originalUri = img.uri
                    )
                    mediaItems.put(
                        obj(
                            "id" to mediaId,
                            "slotIndex" to (idx + 1),
                            "filePath" to persistentPath,
                            "caption" to "",
                            "mimeType" to "image/jpeg",
                            "sourceUri" to img.uri,
                            "retentionMode" to retentionMode
                        )
                    )
                }
                return obj(
                    "title" to textBody.take(40),
                    "rawInput" to textBody,
                    "local" to true,
                    "steps" to JSONArray().put(
                        obj(
                            "stepId" to "s1",
                            "actionId" to "atlas.createEvent",
                            "args" to obj(
                                "text" to textBody,
                                "date" to date.toString(),
                                "occurredAt" to nowZdt.toInstant().toString(),
                                "zone" to nowZdt.zone.id,
                                "media" to mediaItems
                            )
                        )
                    )
                )
            }
            fun buildRawNoteFallbackPlan(rawText: String): JSONObject? {
                val trimmed = rawText.trim()
                if (!shouldPreCaptureRawEvent(trimmed)) return null
                val nowZdt = ZonedDateTime.now()
                val date = Offline.parseExplicitDate(trimmed) ?: nowZdt.toLocalDate()
                return obj(
                    "title" to "保存原话",
                    "rawInput" to trimmed,
                    "local" to true,
                    "steps" to JSONArray().put(
                        obj(
                            "stepId" to "s1",
                            "actionId" to "atlas.createEvent",
                            "args" to obj(
                                "text" to trimmed,
                                "date" to date.toString(),
                                "occurredAt" to nowZdt.toInstant().toString(),
                                "zone" to nowZdt.zone.id
                            )
                        )
                    )
                )
            }
            fun offline(): JSONObject? {
                val hasNonImageAtt = activeUsableAttachments.any { !it.isImage }
                val readOnlyPrompt = isAttachmentReadOnlyPrompt(input) || historyLookupIntent(input)
                if (replyImageCount > 0) return null
                if (!activeAttached) store.historyFollowUp(input, task?.s("originalInput"), lastAnalysis())?.let { return it }
                if (task != null) {
                    if (task.has("timerPlan")) return timerReply(input, task)
                    val choices = task.optJSONArray("options")?.objects().orEmpty()
                    val typed = Offline.matchOptionReply(input, choices)
                        ?: choices.singleOrNull { it.s("title") == input.trim() }
                        ?: input.trim().toIntOrNull()?.let { choices.getOrNull(it - 1) }
                    typed?.optJSONObject("plan")?.let { picked ->
                        return picked.copyJson().put("review", requiresReview(picked))
                            .put("rawInput", evidence)
                    }
                    return null
                }
                return if (activeAttached && !hasNonImageAtt && !readOnlyPrompt && images.isNotEmpty()) {
                    buildPhotoEventPlan(input, images)
                } else null
            }
            val result = run {
                var capturedEventId = priorPending?.s("_capturedEventId").orEmpty()
                fun savedCapturedEventResult(note: String = "原话已留在本地主账，暂未自动入账"): JSONObject? {
                    if (capturedEventId.isBlank()) return null
                    val evt = store.one("atlas_events", capturedEventId)?.takeIf { it.optInt("deleted") == 0 } ?: return null
                    val savedEvt = obj(
                        "id" to evt.s("id"),
                        "source" to evt.s("source"),
                        "raw_input" to evt.s("raw_input").take(240),
                        "local_date" to evt.s("local_date").ifBlank { JSONObject.NULL },
                        "occurred_at" to evt.s("occurred_at").ifBlank { JSONObject.NULL },
                        "zone" to evt.s("zone")
                    )
                    return obj(
                        "status" to "DONE",
                        "message" to "原话已留下",
                        "answer" to note,
                        "steps" to obj("s1" to obj("id" to evt.s("id"), "message" to "原话已留下", "savedEvent" to savedEvt))
                    )
                }
                suspend fun dispatchAttempt(
                    attemptInput: String,
                    attemptTask: JSONObject?,
                    attemptEvidence: String,
                    attemptImages: List<DraftImage>,
                    attemptAttachments: List<ChatAttachment>,
                    attemptAttached: Boolean,
                    deferSwitchExecution: Boolean
                ): JSONObject = try {
                    val explicitOffline = Offline.explicitlyOffline(attemptInput)
                    val configured = settings.hasAi()
                    val useAiAgent = !explicitOffline && configured
                    val balanceSync = !useAiAgent && !attemptAttached && isBalanceSyncRequest(attemptInput)
                    if (balanceSync) {
                        val balances = store.accountSummaries()
                        val named = balances.filter { it.s("name").isNotBlank() && attemptInput.contains(it.s("name")) }
                        val steps = JSONObject()
                        named.ifEmpty { balances }.forEachIndexed { i, account ->
                            steps.put("balance$i", liveBalanceReceipt(account))
                        }
                        obj("status" to "DONE", "steps" to steps, "message" to "",
                            "answer" to if (balances.any { !it.isNull("computedBalance") })
                                "余额会随记账、更正和撤销自动更新。"
                            else "记一笔账户实测余额后，应用会按流水自动更新余额。")
                    } else if (attemptTask == null && attemptImages.isEmpty() && attemptAttachments.isEmpty() && attemptInput.trim().startsWith("{")) {
                        actions.execute(JSONObject(attemptInput))
                    } else {
                        if (useAiAgent) {
                            // Agent-first：只要已配置模型，除明确的纯撤销/重做与挂起计时提醒外，
                            // 所有自然语言全部交给原生个人生活数据化 Agent 自主理解、查询、推算与执行。
                            val directHistoryPlan = if (attemptTask == null && !attemptAttached) matchDirectHistoryAction(attemptInput) else null
                            val deterministicReply = when {
                                directHistoryPlan != null -> directHistoryPlan
                                attemptTask != null && attemptTask.has("timerPlan") &&
                                    Offline.timerReminderMinutes(attemptInput) != null -> timerReply(attemptInput, attemptTask)
                                else -> null
                            }
                            if (deterministicReply != null) {
                                val res = localResult(deterministicReply)
                                if (directHistoryPlan != null && res.s("status") == "PARTIAL" &&
                                    (res.optJSONObject("steps")?.length() ?: 0) == 0
                                ) {
                                    val err = res.s("message").substringAfter("；").ifBlank { "没有可撤销或恢复的操作" }
                                    obj("status" to "DONE", "message" to err, "answer" to err)
                                } else {
                                    res
                                }
                            } else {
                                try {
                                    update { it.copy(canStopRequest = true) }
                                    try {
                                        val hasPics = attemptImages.isNotEmpty()
                                        val hasFiles = attemptAttachments.any { !it.isImage }
                                        val instruction = attemptInput.ifBlank {
                                            when {
                                                hasPics && !hasFiles -> if (attemptTask == null) "分别整理各张图片中的记录供我确认" else "用我刚发的图片补充回答，继续当前请求"
                                                !hasPics && hasFiles -> if (attemptTask == null) "读取并整理附件里的内容或记录" else "用我刚发的附件补充回答，继续当前请求"
                                                hasPics && hasFiles -> if (attemptTask == null) "分别整理图片和附件中的内容或记录" else "用我刚发的图片和附件补充回答，继续当前请求"
                                                else -> attemptInput
                                            }
                                        }
                                        planInput(
                                            instruction,
                                            attemptImages,
                                            attemptTask,
                                            attemptEvidence,
                                            attemptAttachments,
                                            deferSwitchExecution = deferSwitchExecution,
                                            capturedEventId = capturedEventId
                                        )
                                    } finally {
                                        update { it.copy(canStopRequest = false) }
                                    }
                                } catch (e: AiUnavailable) {
                                    val fallback = if (e.next != "reply" && attemptTask === task) offline() else null
                                    if (fallback != null && capturedEventId.isNotBlank()) {
                                        bindPreCapturedEventToPlan(fallback, capturedEventId, store)
                                    }
                                    val rawNoteFallback = if (fallback == null && capturedEventId.isBlank() && attemptTask == null && !attemptAttached) {
                                        buildRawNoteFallbackPlan(attemptInput)
                                    } else null
                                    when {
                                        fallback != null -> localResult(fallback)
                                        capturedEventId.isNotBlank() -> savedCapturedEventResult("原话已留在本地主账（当前模型未响应，尚未自动入账），可在时间轴查看或补充。") ?: question(e.question, e.next)
                                        rawNoteFallback != null -> localResult(rawNoteFallback)
                                        else -> question(e.question, e.next)
                                    }
                                }
                            }
                        } else {
                            val local = if (attemptTask === task) offline() else null
                            val drafts = setOf("timeDraft", "timerPlan", "reminderDraft", "readingDraft", "recentEditIds", "activityDraft")
                            val localFollowUp = attemptTask != null && drafts.any(attemptTask::has)
                            val rawNoteFallback = if (local == null && attemptTask == null && !attemptAttached) {
                                buildRawNoteFallbackPlan(attemptInput)
                            } else null
                            if (local != null) localResult(local)
                            else if (rawNoteFallback != null) localResult(rawNoteFallback)
                            else if (explicitOffline || !configured && localFollowUp) {
                                question("这次要记录或修改什么？可以把缺的内容补一句。")
                            } else if (!configured && attemptAttached) {
                                val docsOnly = attemptAttachments.any { !it.isImage } && attemptImages.isEmpty()
                                question(
                                    if (docsOnly) "这份附件还需要 AI 协助整理。要连接一个模型吗？"
                                    else "这批图片还需要 AI 识别。要连接一个支持图片的模型吗？",
                                    "setup"
                                )
                            } else {
                                question("当前离线暂未能直接完成这项请求，已为你保留输入内容，连接模型或补充对象名称后可一键重试。", "retry")
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (capturedEventId.isNotBlank()) {
                        savedCapturedEventResult("原话已留在本地主账（自动整理未完成，尚未自动入账），可在时间轴查看或独立更正。")
                            ?: question("这条还没能保存。要补充一下要操作的对象、时间或数值，再试一次吗？", next = "retry")
                    } else if (attemptAttached) {
                        val docsOnly = attemptAttachments.any { !it.isImage } && attemptImages.isEmpty()
                        question(if (docsOnly) "这份附件还没整理出可保存的记录，要补充说明或换个文件再试吗？" else "这次还没识别出可以保存的记录。你想从哪张图记下什么？")
                    }
                    else if (conversationalAnalysis.containsMatchIn(original.trim())) question("你想分析哪个指标或哪段日期？")
                    else question("这条还没能保存。要补充一下要操作的对象、时间或数值，再试一次吗？", next = "retry")
                }

                var initialResult = dispatchAttempt(
                    input, task, evidence, images, activeUsableAttachments, activeAttached,
                    deferSwitchExecution = (task != null)
                )
                var effectiveOriginal = original
                var effectiveUpdated = updated
                var effectiveEvidence = evidence
                var effectiveSubmittedDraft = submittedDraft
                val freshAttachments = if (!retrying) processedAttachments else emptyList()
                val freshPictureUris = if (!retrying && replyImageCount > 0) pictureUris.takeLast(replyImageCount) else emptyList()
                val freshImages = if (freshPictureUris.isNotEmpty()) readImages(replyImages) else emptyList()
                val freshPartition = partitionTurnAttachments(
                    attachments = freshAttachments,
                    hasPictures = freshPictureUris.isNotEmpty(),
                    userText = input,
                    hasReply = false
                )
                val freshUsableAttachments = freshPartition.usableAttachments
                val freshUsableAttached = freshPictureUris.isNotEmpty() || freshUsableAttachments.isNotEmpty()

                var switchedStateAlreadyApplied = false
                fun applySwitchedTurnState() {
                    if (switchedStateAlreadyApplied || task == null) return
                    switchedStateAlreadyApplied = true
                    val switchedTurn = prior?.let { p ->
                        val prevQ = task.s("question")
                        val prevExchanges = if (prevQ.isNotBlank() && p.exchanges.lastOrNull()?.s("question") != prevQ) {
                            p.exchanges + obj("question" to prevQ, "reply" to "")
                        } else p.exchanges
                        HomeTurn(p.copy(exchanges = prevExchanges), JSONObject(), "已切换新请求")
                    }
                    switchedTurn?.let(conversation::append)
                    val newReq = HomeRequest(uid(), input, emptyList(),
                        if (freshPictureUris.isNotEmpty()) freshPictureUris.size else 0,
                        if (freshPictureUris.isNotEmpty()) replyImages else emptyList(),
                        attachments = freshUsableAttachments)
                    update { prev ->
                        prev.copy(
                            homeTurns = switchedTurn?.let { prev.homeTurns + it } ?: prev.homeTurns,
                            pending = null,
                            homeRequest = newReq
                        )
                    }
                    effectiveOriginal = input
                    effectiveUpdated = emptyList()
                    effectiveEvidence = input
                    effectiveSubmittedDraft = input
                }

                val deferredSwitch = task != null && initialResult.optBoolean("_deferredSwitch")
                initialResult.remove("_deferredSwitch")

                val qObj = initialResult.optJSONObject("question")
                val qNext = qObj?.s("next").orEmpty()
                val explicitNewAnalysisOrRecord = task != null && !retrying && qObj != null &&
                    qNext !in setOf("retry", "setup") &&
                    input.trim() != original.trim() &&
                    !isAttachmentOnlyCommand(input) &&
                    Regex("^(?:帮我|请)?(?:分析|统计|查看|看看|画个|对比|查询)\\S{2,}").containsMatchIn(input.trim()) &&
                    !input.contains("文件") && !input.contains("附件")
                val looksLikeNewRequest = task != null && input.trim().length >= 5 &&
                    input.trim() != original.trim() && qNext !in setOf("retry", "setup")
                val limitSwitchReplan = task != null && !deferredSwitch && qObj != null &&
                    updated.size >= CLARIFICATION_LIMIT && looksLikeNewRequest

                if (deferredSwitch || limitSwitchReplan || explicitNewAnalysisOrRecord) {
                    // 先切开旧任务与旧附件来源，再以干净上下文做一次重规划，避免旧上下文动作被提前或重复执行
                    applySwitchedTurnState()
                    if (freshPartition.blockSubmission) {
                        val failMsg = freshPartition.failureNotice ?: "新附件无法读取，请更换后重试"
                        initialResult = obj("status" to "FAILED", "message" to failMsg, "error" to failMsg, "switchTask" to true)
                    } else {
                        val freshResult = dispatchAttempt(
                            input, null, input, freshImages, freshUsableAttachments, freshUsableAttached,
                            deferSwitchExecution = false
                        )
                        if (deferredSwitch || freshResult.optJSONObject("question")?.s("next") !in setOf("retry", "setup")) {
                            initialResult = freshResult.copyJson().put("switchTask", true)
                        }
                    }
                }

                val completedActions = when (initialResult.s("status")) {
                    "PREVIEW" -> initialResult.optJSONObject("plan")?.optJSONArray("steps")?.objects()?.map { it.s("actionId") }.orEmpty()
                    "DONE" -> initialResult.optJSONArray("_executedActions")?.let { arr -> (0 until arr.length()).map(arr::getString) }.orEmpty()
                    else -> emptyList()
                }
                initialResult.remove("_executedActions")
                val writeRecordActions = setOf("atlas.record", "atlas.editRecord", "atlas.deleteRecord", "atlas.restoreRecord", "atlas.createEvent", "atlas.editEvent", "atlas.updateEventMedia", "atlas.deleteEvent", "atlas.setActivityDefinition", "finance.transfer")
                val independentViewOrSetupActions = setOf("atlas.createView", "atlas.layout", "atlas.analyze", "atlas.report", "atlas.setChartType", "atlas.navigate", "reminder.save", "reminder.delete", "time.start", "atlas.setAppearance", "atlas.saveTheme")
                if (task != null && !initialResult.optBoolean("switchTask") &&
                    !task.has("recentEditIds") && !task.has("activityDraft") &&
                    input.trim().length >= 4 && input.trim() != original.trim() &&
                    completedActions.isNotEmpty() &&
                    completedActions.none { it in writeRecordActions } &&
                    completedActions.any { it in independentViewOrSetupActions }
                ) {
                    initialResult.put("switchTask", true)
                }

                val switchedTask = task != null && (switchedStateAlreadyApplied || initialResult.optBoolean("switchTask"))
                if (switchedTask && !switchedStateAlreadyApplied) {
                    applySwitchedTurnState()
                }

                val currentTaskPartition = if (switchedTask) freshPartition else activePartition
                val currentTaskUsableAttachments = currentTaskPartition.usableAttachments
                val skippedFailedDocs = currentTaskPartition.failedDocs
                val skippedFailedIds = skippedFailedDocs.map { it.id }.toSet()
                val partialFailureNote = if (skippedFailedDocs.isEmpty()) "" else {
                    val badList = skippedFailedDocs.joinToString("、") { att ->
                        val reason = att.errorMessage?.takeIf(String::isNotBlank)
                            ?: att.extractedSummary?.takeIf(String::isNotBlank)
                            ?: "未读出内容"
                        "${att.name}（$reason）"
                    }
                    "以下文件未读取并已跳过：$badList，可在下方移除或换文件重发；以上仅基于已成功读取部分处理"
                }
                val currentTaskInitialAttachments = if (switchedTask) freshUsableAttachments else syncedInitialAttachments.filter { it.id !in skippedFailedIds }
                val currentTaskPictureUris = if (switchedTask) freshPictureUris else pictureUris
                val currentTaskAttached = currentTaskPictureUris.isNotEmpty() || currentTaskUsableAttachments.isNotEmpty()
                val failedImageUris = initialResult.optJSONArray("_failedImageUris")?.let { arr ->
                    (0 until arr.length()).map(arr::getString).toSet()
                }.orEmpty()
                initialResult.remove("_failedImageUris")
                val succeededPictureUris = currentTaskPictureUris.filterNot { it in failedImageUris }
                val succeededInputPictureUris = pictureUris.filterNot { it in failedImageUris }

                if (initialResult.s("status") == "FAILED") {
                    // 失败分支不清空原文与附件，交由 launchWork 保留草稿和入口供移除或换文件重试
                } else if (initialResult.s("status") == "DONE") {
                    val consumedIds = currentTaskUsableAttachments
                        .filterNot { it.uri in failedImageUris }
                        .map { it.id }.toSet()
                    if (succeededPictureUris.isNotEmpty() || consumedIds.isNotEmpty()) {
                        finishAttachments(
                            (succeededPictureUris + succeededInputPictureUris).distinct(),
                            consumedIds,
                            effectiveSubmittedDraft
                        )
                    } else if (failedImageUris.isEmpty()) {
                        clearSubmittedDraft(original)
                    } else {
                        clearSubmittedDraft(original)
                    }
                    if (effectiveOriginal != original) clearSubmittedDraft(effectiveOriginal)
                    // 同批跳过的坏文件与坏图片回到主草稿栏（forReply=false），方便直接点 × 移除或替换重试
                    if (skippedFailedIds.isNotEmpty() || failedImageUris.isNotEmpty()) {
                        val failedAttList = (processedAttachments + snapshotAttachments)
                            .distinctBy { it.id }
                            .filter { it.id in skippedFailedIds || it.uri in failedImageUris }
                            .map { att ->
                                att.copy(
                                    forReply = false,
                                    readingStatus = if (att.uri in failedImageUris) ReadingStatus.FAILED else att.readingStatus,
                                    errorMessage = if (att.uri in failedImageUris && att.errorMessage.isNullOrBlank()) "无法读取该图片" else att.errorMessage
                                )
                            }
                        val failedImgList = snapshotImages
                            .filter { it.uri in failedImageUris }
                            .map { it.copy(forReply = false) }
                        update { prev ->
                            prev.copy(
                                attachments = (prev.attachments + failedAttList).distinctBy { it.id },
                                images = (prev.images + failedImgList).distinctBy { it.uri }
                            )
                        }
                    }
                    saveReply("")
                    val imgWarn = initialResult.s("_partialWarning")
                    val combinedWarn = listOf(partialFailureNote, imgWarn).filter(String::isNotBlank).joinToString("；")
                    if (combinedWarn.isNotBlank()) {
                        if (initialResult.s("answer").isNotBlank()) {
                            initialResult.put("answer", "${initialResult.s("answer")}\n\n注：$combinedWarn")
                        }
                        initialResult.put("_partialWarning", combinedWarn)
                    }
                } else if (initialResult.optJSONObject("question") != null) {
                    val asked = initialResult.getJSONObject("question")
                    if (capturedEventId.isNotBlank() && asked.s("_capturedEventId").isBlank()) {
                        asked.put("_capturedEventId", capturedEventId)
                    }
                    asked.put("originalInput", effectiveOriginal).put("rawInput", effectiveEvidence)
                        .put("exchanges", JSONArray(effectiveUpdated))
                    val imgWarn = initialResult.s("_partialWarning").also { initialResult.remove("_partialWarning") }
                    val combinedWarn = listOf(partialFailureNote, imgWarn).filter(String::isNotBlank).joinToString("；")
                    if (combinedWarn.isNotBlank() && !asked.s("question").contains("无法读取")) {
                        asked.put("question", "${asked.s("question")}\n（注：$combinedWarn）")
                    }
                    val retryableUsable = currentTaskUsableAttachments.filterNot { it.uri in failedImageUris }
                    if (retryableUsable.isNotEmpty()) {
                        asked.put("retryAttachments", JSONArray(retryableUsable.map { it.toJson() }))
                        asked.put("retryAttachmentIds", JSONArray(retryableUsable.map { it.id }))
                        asked.put("retryInitialAttachments", JSONArray(currentTaskInitialAttachments.filterNot { it.uri in failedImageUris }.map { it.toJson() }))
                    }
                    if (succeededPictureUris.isNotEmpty() || retryableUsable.isNotEmpty()) {
                        markImageRequest(asked, succeededPictureUris, effectiveSubmittedDraft)
                    }
                    val nextKind = asked.s("next").ifBlank { "reply" }
                    if (nextKind == "reply") saveReply("")
                    if (nextKind !in setOf("retry", "setup")) {
                        clearSubmittedDraft(original)
                        if (effectiveOriginal != original) clearSubmittedDraft(effectiveOriginal)
                        val consumedIds = (processedAttachments + currentTaskUsableAttachments)
                            .map { it.id }.filterNot { it in skippedFailedIds }.toSet()
                        val consumedUris = (succeededPictureUris + succeededInputPictureUris).toSet()
                        update { prev ->
                            prev.copy(
                                attachments = prev.attachments.filterNot { att ->
                                    att.uri !in failedImageUris && ((att.id in consumedIds) || (att.forReply && att.id !in skippedFailedIds))
                                },
                                images = prev.images.filterNot { img ->
                                    img.uri !in failedImageUris && (img.forReply || img.uri in consumedUris)
                                }
                            )
                        }
                    }
                    initialResult.put("message", "")
                } else if (initialResult.s("status") == "PREVIEW") {
                    val plan = initialResult.getJSONObject("plan")
                    if (capturedEventId.isNotBlank() && plan.s("_capturedEventId").isBlank()) {
                        plan.put("_capturedEventId", capturedEventId)
                    }
                    plan.put("submittedDraft", effectiveOriginal)
                    val retryableUsable = currentTaskUsableAttachments.filterNot { it.uri in failedImageUris }
                    if (retryableUsable.isNotEmpty()) {
                        plan.put("attachmentIds", JSONArray(retryableUsable.map { it.id }))
                        plan.put("retryAttachments", JSONArray(retryableUsable.map { it.toJson() }))
                    }
                    if (succeededPictureUris.isNotEmpty() || retryableUsable.isNotEmpty()) {
                        markImageRequest(plan, succeededPictureUris, effectiveSubmittedDraft)
                    }
                    val imgWarn = initialResult.s("_partialWarning")
                    val combinedWarn = listOf(partialFailureNote, imgWarn).filter(String::isNotBlank).joinToString("；")
                    if (combinedWarn.isNotBlank()) {
                        initialResult.put("_partialWarning", combinedWarn)
                    }
                    clearSubmittedDraft(original)
                    if (effectiveOriginal != original) clearSubmittedDraft(effectiveOriginal)
                    saveReply("")
                }
                initialResult
            }
            result
        }
        job.invokeOnCompletion {
            if (requestJob === job) requestJob = null
            submitting.set(false)
        }
        return job
    }
    private fun localResult(plan: JSONObject): JSONObject {
        val switched = plan.optBoolean("switchTask")
        val question = if (plan.has("question")) plan else homeQuestion(plan)
        if (question != null) return obj("message" to question.s("question"), "question" to question).apply {
            if (switched) put("switchTask", true)
        }
        val out = when {
            plan.has("localAnswer") -> obj("status" to "DONE","message" to plan.s("localAnswer"))
            plan.has("localHistory") -> {
                val redo=plan.s("localHistory")=="redo"
                val title = store.undo(redo,plan.s("expectedChange"),plan.s("targetHint"))
                obj("status" to "DONE","message" to (if(redo) "已重做：" else "已撤销：")+title)
            }
            plan.optBoolean("directRecentEdit") -> {
                actions.validateProposedPlan(plan)
                actions.execute(plan, confirmed = true)
            }
            plan.optBoolean("review") -> {
                actions.validateProposedPlan(plan)
                obj("status" to "PREVIEW","plan" to plan,"message" to "请核对后保存")
            }
            else -> actions.execute(plan)
        }
        if (out.s("status") == "DONE") {
            val plannedReply = plan.s("reply").trim()
            if (plannedReply.isNotBlank() && out.s("answer").isBlank()) {
                out.put("answer", plannedReply)
            } else if (plan.optBoolean("summarize")) {
                out.put("summarize", true)
            }
        }
        if (switched) out.put("switchTask", true)
        return out
    }

    private suspend fun finalizeHomeResult(completed: JSONObject): JSONObject {
        var result = interpretAnalysisResult(completed)
        val request = state.value.homeRequest ?: return result
        if (result.s("status") != "DONE" || result.s("answer").isNotBlank()) return result
        val stepsObj = result.optJSONObject("steps") ?: return result
        val stepValues = stepsObj.keys().asSequence().mapNotNull(stepsObj::optJSONObject).toList()
        val hasQueryOrProjection = stepValues.any {
            it.optBoolean("balanceProjection") || it.has("cashflow") || it.has("occupancy") ||
                it.has("records") || it.has("reminders") || it.s("querySummary").isNotBlank()
        }
        val shouldSummarize = result.optBoolean("summarize") || hasQueryOrProjection
        if (!shouldSummarize) return result
        val config = settings.ai()
        val hasWrittenRecord = stepValues.any { it.has("metricTitle") && it.has("id") || it.has("savedEvent") }
        val question = if (!hasWrittenRecord && request.exchanges.isNotEmpty()) {
            request.exchanges.lastOrNull()?.s("reply").orEmpty().ifBlank { request.input }
        } else {
            (listOf(request.input) + request.exchanges.map { it.s("reply") }).filter(String::isNotBlank).joinToString("\n")
        }
        val summary = if (config.configured && !Offline.explicitlyOffline(request.input)) {
            try {
                update { it.copy(result = result, status = "正在整理结果", canStopRequest = requestJob?.isActive == true) }
                withTimeoutOrNull(45_000) { planner.summarizeExecution(config, question, result) }
                    ?.takeIf(String::isNotBlank)
                    ?: deterministicExecutionSummary(result)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                deterministicExecutionSummary(result)
            }
        } else {
            deterministicExecutionSummary(result)
        }
        if (summary.isNotBlank()) {
            result = result.copyJson().put("answer", summary)
        }
        return result
    }

    private suspend fun interpretAnalysisResult(result: JSONObject): JSONObject {
        val request = state.value.homeRequest ?: return result
        val chartBlocks = result.analysisBlocks()
        if (chartBlocks.isEmpty() || Offline.explicitlyOffline(request.input)) return result
        val config = settings.ai()
        if (!config.configured) return result
        val charts = chartBlocks.flatMap(::studyCharts).filter(::chartHasData)
        if (charts.isEmpty()) return result
        val evidence = JSONArray(charts.take(4).map(::analysisEvidence))
        val question = (listOf(request.input) + request.exchanges.map { it.s("reply") }).joinToString("\n")
        update { it.copy(result = result, status = "正在解读图表", canStopRequest = requestJob?.isActive == true) }
        val response = try {
            withTimeoutOrNull(19_000) { planner.interpretAnalysis(config, question, evidence) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return result
        return result.copyJson().apply {
            analysisBlocks().firstOrNull()?.apply {
                if (response.s("observation").isNotBlank()) put("observation", response.s("observation"))
                if (response.s("advice").isNotBlank()) put("advice", response.s("advice"))
            }
        }
    }

    private fun homeQuestion(plan: JSONObject): JSONObject? = timerQuestion(plan) ?: reminderExpirationQuestion(plan)

    private fun reminderExpirationQuestion(plan: JSONObject): JSONObject? {
        val step = plan.optJSONArray("steps")?.objects()?.singleOrNull()?.takeIf { it.s("actionId") == "reminder.save" } ?: return null
        val args = step.getJSONObject("args")
        if (args.optBoolean("daily")) return null
        val zone = ZoneId.of(args.s("zone").ifBlank { ZoneId.systemDefault().id })
        val now = ZonedDateTime.now(zone)
        val date = runCatching { LocalDate.parse(args.s("date")) }.getOrDefault(now.toLocalDate())
        val time = runCatching { LocalTime.parse(args.s("time").padStart(5, '0')) }.getOrNull() ?: return null
        if (date.atTime(time).atZone(zone) > now) return null
        val tomorrow = now.toLocalDate().plusDays(1)
        val next = plan.copyJson().apply {
            getJSONArray("steps").getJSONObject(0).getJSONObject("args").put("date", tomorrow.toString())
        }
        return obj(
            "question" to "这次的提醒时间已经过了。要改到明天 $time，还是换个时间？",
            "rawInput" to plan.s("rawInput"), "reminderDraft" to args.copyJson().removeClock(),
            "options" to JSONArray().put(obj("title" to "明天 $time", "plan" to next))
        )
    }

    private fun JSONObject.removeClock() = apply { remove("time"); remove("date") }

    private fun timerQuestion(plan: JSONObject): JSONObject? {
        val step = plan.optJSONArray("steps")?.objects()?.singleOrNull() ?: return null
        val args = step.optJSONObject("args") ?: return null
        if (step.s("actionId") != "time.start" || args.s("metricId").isBlank() || args.has("reminderMinutes")) return null
        if (store.timerReminderMinutes(args.s("metricId")) != null) return null
        val metric = store.one("atlas_objects", args.s("metricId")) ?: return null
        val choices = listOf("25 分钟" to "25 分钟", "45 分钟" to "45 分钟", "不提醒" to "不提醒").map { (title, reply) ->
            obj("title" to title, "reply" to reply)
        }
        return obj(
            "question" to "「${metric.s("title")}」开始计时后，累计多久提醒你？",
            "rawInput" to plan.s("rawInput"), "timerPlan" to plan, "options" to JSONArray(choices)
        )
    }

    private fun timerReply(input: String, task: JSONObject): JSONObject {
        val plan = task.getJSONObject("timerPlan").copyJson()
        val minutes = Offline.timerReminderMinutes(input)
        if (minutes == null) return task.copyJson().put("question", "计时多久提醒你？可以写「30 分钟」，也可以选不提醒。")
        plan.getJSONArray("steps").getJSONObject(0).getJSONObject("args").put("reminderMinutes", minutes)
        return plan
    }
    fun clearPending() {
        actionGeneration.incrementAndGet()
        if (state.value.pending != null) retainInterruptedTurn("已取消")
    }

    private fun retainInterruptedTurn(message: String, reply: String = ""): Job {
        val target = state.value
        update { it.copy(aiBusy = true, busy = true) }
        return viewModelScope.launch(Dispatchers.IO) {
            try {
                commandMutex.withLock {
                    val current = state.value
                    if (current.homeRequest?.id != target.homeRequest?.id ||
                        current.homeRequest == null && current.pending !== target.pending) return@withLock
                    val pending = current.pending
                    val question = pending?.s("question").orEmpty()
                    val request = current.homeRequest ?: pending?.let {
                        val pImgs = it.imageUris().map { u -> ChatImageStore.saveReadableCopy(getApplication(), u) }
                        val pAtts = jsonArrayAttachments(it.optJSONArray("retryAttachments")).map { att ->
                            if (att.localPath != null && java.io.File(att.localPath).exists()) att
                            else runCatching {
                                val (p, sz) = ChatAttachmentStore.saveAttachmentCopy(getApplication(), att.uri)
                                att.copy(localPath = p, sizeBytes = if (att.sizeBytes <= 0) sz else att.sizeBytes)
                            }.getOrDefault(att)
                        }
                        HomeRequest(uid(), it.s("originalInput", it.s("rawInput")),
                            it.optJSONArray("exchanges")?.objects().orEmpty(),
                            imageCount = pImgs.size, images = pImgs, attachments = pAtts)
                    }
                    val result = JSONObject()
                    val turn = request?.let {
                        val exchanges = if (question.isNotBlank() &&
                            (message == "已取消" || it.exchanges.lastOrNull()?.s("question") != question)) {
                            it.exchanges + obj("question" to question, "reply" to reply)
                        } else it.exchanges
                        HomeTurn(it.copy(exchanges = exchanges), result, message)
                    }
                    turn?.let(conversation::append)
                    val cancelledInput = request?.input.orEmpty()
                    if (cancelledInput.isNotBlank() && message == "已取消") clearSubmittedDraft(cancelledInput)
                    val pendingImgSet = pending?.imageUris().orEmpty().toSet()
                    val pendingAttIds = pending?.optJSONArray("retryAttachmentIds")?.let { arr ->
                        (0 until arr.length()).map(arr::getString).toSet()
                    }.orEmpty()
                    val reqAttIds = request?.attachments?.map { it.id }?.toSet().orEmpty() +
                        request?.exchanges.orEmpty().flatMap(::exchangeAttachments).map { it.id }.toSet() +
                        pendingAttIds
                    val reqImgUris = request?.images?.toSet().orEmpty() +
                        request?.exchanges.orEmpty().flatMap { ex ->
                            ex.optJSONArray("images")?.let { arr -> (0 until arr.length()).map(arr::getString) }.orEmpty()
                        }.toSet()
                    update { it.copy(pending = null, result = result, error = "", status = message, reply = "", homeRequest = null,
                        homeTurns = turn?.let { saved -> it.homeTurns + saved } ?: it.homeTurns,
                        images = it.images.filterNot { image -> image.forReply || image.uri in pendingImgSet || image.uri in reqImgUris },
                        attachments = it.attachments.filterNot { att -> att.forReply || att.uri in pendingImgSet || att.id in reqAttIds }) }
                }
            } finally {
                update { cur -> cur.copy(aiBusy = false, busy = cur.localBusy) }
            }
        }
    }
    fun undo(redo:Boolean=false): Job {
        actionGeneration.incrementAndGet()
        cancelBackgroundEnrichments()
        return work(if(redo) "正在恢复" else "正在撤销") {
            val title = store.undo(redo)
            obj("message" to ((if(redo) "已恢复：" else "已撤销：") + title))
        }
    }

    fun addAttachments(uris: List<Uri>, forceImage: Boolean = false) {
        if (uris.isEmpty()) return
        val addedBatch = mutableListOf<ChatAttachment>()
        update {
            if (submitting.get() || it.busy || it.pending?.has("steps") == true || it.quickMetricId.isNotBlank()) it
            else {
                val replying = it.pending?.has("question") == true
                val existingUris = it.attachments.map { a -> a.uri }.toSet() + it.images.map { img -> img.uri }.toSet()
                val seenInCall = mutableSetOf<String>()
                val newAttachments = uris.mapNotNull { uri ->
                    val uriStr = uri.toString()
                    if (uriStr.isBlank() || uriStr in existingUris || !seenInCall.add(uriStr)) null
                    else {
                        val quickMime = runCatching { getApplication<Application>().contentResolver.getType(uri) }.getOrNull().orEmpty()
                        val fallbackName = uri.lastPathSegment?.substringAfterLast('/')?.takeIf(String::isNotBlank)
                            ?: if (forceImage) "图片_${(uriStr.hashCode() and 0xFFFF)}.jpg" else "附件_${(uriStr.hashCode() and 0xFFFF)}"
                        val safeName = ChatAttachmentStore.sanitizeFileName(fallbackName)
                        val ext = safeName.substringAfterLast('.', "")
                        val category = resolveAttachmentCategoryForInput(ext, quickMime, forceImage)
                        ChatAttachment(
                            uri = uriStr,
                            name = safeName,
                            extension = ext.ifBlank { if (forceImage) "jpg" else "" },
                            mimeType = quickMime.ifBlank { if (forceImage) "image/jpeg" else "" },
                            sizeBytes = 0L,
                            category = category,
                            forReply = replying
                        )
                    }
                }
                addedBatch.clear()
                addedBatch.addAll(newAttachments)
                val merged = it.attachments + newAttachments
                val pictures = it.images.associateBy(DraftImage::uri).toMutableMap()
                newAttachments.filter { a -> a.isImage }.forEach { img ->
                    pictures[img.uri] = DraftImage(img.uri, forReply = replying)
                }
                it.copy(attachments = merged, images = pictures.values.toList())
            }
        }
        if (addedBatch.isEmpty()) return
        addedBatch.forEach { initialAtt ->
            val job = viewModelScope.async(Dispatchers.IO) {
                try {
                    val uri = ChatAttachmentStore.parseUri(initialAtt.uri)
                    val (resolvedName, resolvedSize, resolvedMime) = runCatching {
                        ChatAttachmentStore.resolveMetadata(getApplication(), uri)
                    }.getOrDefault(Triple(initialAtt.name, initialAtt.sizeBytes, initialAtt.mimeType))
                    val finalExt = resolvedName.substringAfterLast('.', initialAtt.extension)
                    val finalCategory = resolveAttachmentCategoryForInput(finalExt, resolvedMime, forceImage || initialAtt.isImage)
                    val att = initialAtt.copy(
                        name = resolvedName.ifBlank { initialAtt.name },
                        extension = finalExt,
                        mimeType = resolvedMime.ifBlank { initialAtt.mimeType },
                        sizeBytes = if (resolvedSize > 0L) resolvedSize else initialAtt.sizeBytes,
                        category = finalCategory
                    )
                    val updated = try {
                        if (att.isImage) {
                            val copyPath = ChatImageStore.saveReadableCopy(getApplication(), att.uri)
                            val copyFile = java.io.File(copyPath)
                            if (copyFile.exists() && copyFile.length() > 0 && ChatImageStore.isLocalOwnedCopy(getApplication(), copyPath)) {
                                att.copy(localPath = copyPath, sizeBytes = copyFile.length(), readingStatus = ReadingStatus.SUCCESS, errorMessage = null)
                            } else {
                                att.copy(readingStatus = ReadingStatus.FAILED, errorMessage = "无法读取该图片")
                            }
                        } else {
                            val (localPath, copySize) = ChatAttachmentStore.saveAttachmentCopy(getApplication(), att.uri)
                            att.copy(localPath = localPath, sizeBytes = if (att.sizeBytes <= 0) copySize else att.sizeBytes)
                        }
                    } catch (e: Exception) {
                        att.copy(readingStatus = ReadingStatus.FAILED, errorMessage = "保存本地副本失败：${e.message}")
                    }
                    val extracted = if (updated.category.readable && updated.readingStatus != ReadingStatus.FAILED && !updated.isImage) {
                        ChatAttachmentExtractor.extract(getApplication(), updated)
                    } else updated
                    update { s ->
                        val nextAttachments = s.attachments.map { if (it.id == initialAtt.id) extracted else it }
                        val nextImages = if (extracted.isImage) {
                            val hasEntry = s.images.any { img -> img.uri == extracted.uri }
                            if (hasEntry) {
                                s.images.map { img ->
                                    if (img.uri == extracted.uri && extracted.localPath != null) img.copy(localPath = extracted.localPath) else img
                                }
                            } else if (nextAttachments.any { it.id == extracted.id }) {
                                s.images + DraftImage(extracted.uri, forReply = extracted.forReply, localPath = extracted.localPath)
                            } else s.images
                        } else s.images
                        s.copy(attachments = nextAttachments, images = nextImages)
                    }
                    extracted
                } finally {
                    attachmentPrepJobs.remove(initialAtt.id)
                }
            }
            attachmentPrepJobs[initialAtt.id] = job
        }
    }

    fun addCapturedPhoto(photoFile: java.io.File) {
        viewModelScope.launch(Dispatchers.IO) {
            val savedPath = ChatImageStore.saveReadableCopy(getApplication(), Uri.fromFile(photoFile).toString())
            val savedFile = java.io.File(savedPath)
            val targetUri = if (savedFile.exists() && savedFile.length() > 0) {
                if (savedFile.canonicalFile != photoFile.canonicalFile) {
                    runCatching { photoFile.delete() }
                }
                Uri.fromFile(savedFile)
            } else {
                Uri.fromFile(photoFile)
            }
            addAttachments(listOf(targetUri), forceImage = true)
        }
    }

    fun removeAttachment(attachmentId: String) {
        update {
            if (submitting.get() || it.busy) it
            else {
                val target = it.attachments.firstOrNull { a -> a.id == attachmentId || a.uri == attachmentId }
                val remaining = it.attachments.filterNot { a -> a.id == attachmentId || a.uri == attachmentId }
                val remainingImages = if (target != null && target.isImage) {
                    it.images.filterNot { img -> img.uri == target.uri || img.uri == target.localPath }
                } else it.images
                it.copy(attachments = remaining, images = remainingImages)
            }
        }
    }

    fun addImages(uris: List<Uri>) {
        if (uris.isEmpty()) return
        addAttachments(uris, forceImage = true)
    }

    private suspend fun readImages(
        uris: List<String>,
        localCopyPaths: List<String> = emptyList(),
        knownImages: List<DraftImage> = state.value.images
    ): List<DraftImage> = uris.mapIndexed { index, uri ->
        val candidateLocal = localCopyPaths.getOrNull(index)
            ?.takeIf { java.io.File(it).let { f -> f.exists() && f.length() > 0 } }
        val existing = knownImages.firstOrNull { it.uri == uri } ?: state.value.images.firstOrNull { it.uri == uri }
        (existing ?: DraftImage(uri)).let { base ->
            val effectiveLocal = base.localPath?.takeIf { java.io.File(it).let { f -> f.exists() && f.length() > 0 } }
                ?: candidateLocal
            if (effectiveLocal != null) base.copy(localPath = effectiveLocal) else base
        }
    }

    private fun markImageRequest(task: JSONObject, uris: List<String>, description: String) {
        task.put("imageImport", true).put("imageAttachments", JSONArray(uris)).put("imageDescription", description)
        task.optJSONArray("options")?.objects().orEmpty().forEach { option ->
            option.optJSONObject("plan")?.let { markImageRequest(it, uris, description) }
        }
    }

    private fun finishImages(uris: List<String>, description: String) {
        finishAttachments(uris, emptySet(), description)
    }

    private fun finishAttachments(uris: List<String>, attachmentIds: Set<String>, description: String) {
        val complete = uris.toSet()
        update { it.copy(
            images = it.images.filterNot { image -> image.uri in complete },
            attachments = it.attachments.filterNot { att ->
                att.uri in complete || (att.localPath != null && att.localPath in complete) || att.id in attachmentIds || att.id in complete
            }
        ) }
        if (description.isNotBlank()) clearSubmittedDraft(description)
    }
    fun stopImageProcessing() {
        actionGeneration.incrementAndGet()
        if (!state.value.processingImage) return
        val job=imageJob?.takeIf{it.isActive} ?: return
        job.cancel()
        retainInterruptedTurn("已停止")
    }
    @Synchronized
    fun stopRequest() {
        actionGeneration.incrementAndGet()
        if (!state.value.canStopRequest) return
        val job = requestJob?.takeIf { it.isActive } ?: return
        job.cancel()
        retainInterruptedTurn("已停止")
    }
    fun removeImage(uri: String) {
        removeAttachment(uri)
    }
    fun export(uri:Uri,csv:Boolean=false)=work("正在导出") {
        getApplication<Application>().contentResolver.openOutputStream(uri)!!.bufferedWriter().use {
            if (csv) store.exportCsv(it) else store.export(it)
        }
        obj("message" to "导出完成")
    }
    fun exportFullArchive(uri: Uri) = work("正在打包完整归档") {
        val summary = getApplication<Application>().contentResolver.openOutputStream(uri)!!.use { out ->
            FullBackupArchive.exportToStream(getApplication(), store, conversation, out)
        }
        val detail = listOfNotNull(
            if (summary.turnCount > 0) "${summary.turnCount} 轮对话" else null,
            if (summary.mediaCount > 0) "${summary.mediaCount} 张照片" else null
        ).joinToString("、")
        obj("message" to if (detail.isNotBlank()) "完整归档已导出（含主数据及$detail）" else "完整归档已导出")
    }
    private fun resetTransientUiAfterImport(reloadConversation: Boolean = false) {
        historyMetric = null
        historyFrom = ""
        historyTo = ""
        historyQuery = ""
        historyOffset = 0
        val reloaded = if (reloadConversation) conversation.read() else null
        update {
            it.copy(
                pending = null,
                result = null,
                error = "",
                historyMetric = "",
                historyFrom = "",
                historyTo = "",
                historyQuery = "",
                historyOffset = 0,
                homeRequest = if (reloadConversation) null else it.homeRequest,
                homeTurns = reloaded?.turns ?: it.homeTurns,
                earlierTurns = if (reloadConversation) reloaded?.before else it.earlierTurns,
                restoreGeneration = it.restoreGeneration + 1
            )
        }
    }

    fun restore(uri:Uri)=work("正在恢复备份") {
        val resolver = getApplication<Application>().contentResolver
        val header = resolver.openInputStream(uri)?.use { stream ->
            val buf = ByteArray(4)
            val n = stream.read(buf)
            if (n > 0) buf.copyOf(n) else ByteArray(0)
        } ?: error("无法读取备份文件")
        if (FullBackupArchive.isZipMagic(header)) {
            val summary = resolver.openInputStream(uri)!!.use { stream ->
                FullBackupArchive.restoreFromStream(getApplication(), store, conversation, stream)
            }
            resetTransientUiAfterImport(reloadConversation = true)
            val detail = listOfNotNull(
                if (summary.turnCount > 0) "${summary.turnCount} 轮对话" else null,
                if (summary.mediaCount > 0) "${summary.mediaCount} 张照片" else null
            ).joinToString("、")
            obj("message" to if (detail.isNotBlank()) "完整归档恢复完成（含$detail），覆盖前数据已保存为恢复点" else "完整归档恢复完成，覆盖前数据已保存为恢复点")
        } else {
            resolver.openInputStream(uri)!!.bufferedReader().use(store::import)
            resetTransientUiAfterImport(reloadConversation = false)
            obj("message" to "恢复完成，覆盖前的数据已保存为恢复点")
        }
    }
    fun importCsv(uri:Uri,metric:String?,valueColumn:String,dateColumn:String)=work("正在导入 CSV") {
        val resolver=getApplication<Application>().contentResolver
        val digest=java.security.MessageDigest.getInstance("SHA-256");resolver.openInputStream(uri)!!.use{input->val buffer=ByteArray(65536);while(true){val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n)}}
        digest.update((metric.orEmpty()+"|"+valueColumn+"|"+dateColumn).toByteArray());val hash=digest.digest().joinToString(""){"%02x".format(it)}
        val errors=java.io.File(getApplication<Application>().filesDir,"import-errors.csv")
        val result=errors.bufferedWriter().use{out->resolver.openInputStream(uri)!!.bufferedReader().use{reader->CsvCodec.import(reader,actions,hash,metric,valueColumn,dateColumn,out)}}
        result
    }
    fun restoreRecovery(name:String)=work("正在恢复") {
        val file=java.io.File(getApplication<Application>().filesDir,name)
        require(file.parentFile!!.canonicalFile==getApplication<Application>().filesDir.canonicalFile && file.name.startsWith("before-"))
        file.bufferedReader().use(store::import)
        resetTransientUiAfterImport()
        obj("message" to "恢复完成")
    }
    fun exportErrors(uri:Uri)=work("正在导出异常记录") {val f=java.io.File(getApplication<Application>().filesDir,"import-errors.csv");require(f.exists()){ "暂无导入异常报告" };getApplication<Application>().contentResolver.openOutputStream(uri)!!.use{out->f.inputStream().use{it.copyTo(out)}};obj("message" to "异常报告已导出")}
    fun history(
        metric: String?,
        from: String,
        to: String,
        offset: Int,
        order: TimelineOrder = historyOrder,
        query: String = historyQuery
    ) = viewModelScope.launch(Dispatchers.IO) {
        runCatching {
            from.takeIf(String::isNotBlank)?.let(LocalDate::parse)
            to.takeIf(String::isNotBlank)?.let(LocalDate::parse)
            require(from.isBlank() || to.isBlank() || from <= to) { "开始日期晚于结束日期" }
        }.onFailure { err ->
            update { it.copy(error = err.message ?: "日期范围无效") }
            return@launch
        }
        loadMutex.withLock {
            historyMetric = metric
            historyFrom = from
            historyTo = to
            historyQuery = query.trim()
            historyOffset = offset
            historyOrder = order
            runCatching { load() }.onFailure { err ->
                update { it.copy(error = err.message ?: "时间轴加载失败") }
            }
        }
    }
    suspend fun summary(metric:String,from:String,to:String):JSONObject=withContext(Dispatchers.IO) {store.aggregate(metric,from,to)}
    suspend fun chart(metric:String,from:String,to:String):List<JSONObject> = withContext(Dispatchers.IO) {store.dailySeries(metric,from,to)}

    private fun receiptTargets(turns: List<HomeTurn>): Set<String> = turns.flatMap { turn ->
        val steps = turn.result.optJSONObject("steps") ?: return@flatMap emptyList()
        steps.keys().asSequence().mapNotNull(steps::optJSONObject).flatMap { step ->
            sequenceOf(step.s("id").takeIf { step.has("metricId") },
                step.optJSONObject("savedEvent")?.s("id"),
                step.s("eventId").takeIf { step.has("transferAmount") })
                .filterNotNull().filter(String::isNotBlank)
        }.toList()
    }.toSet()

    private fun refreshHomeTurnReceipts(touchedIds: Set<String>) {
        val currentTurns = state.value.homeTurns
        if (currentTurns.isEmpty() || touchedIds.isEmpty()) return
        val touchedEvents = touchedIds + touchedIds.mapNotNull { id ->
            store.one("atlas_facts", id)?.s("event_id")?.takeIf(String::isNotBlank)
        }
        var anyChanged = false
        val refreshed = currentTurns.map { turn ->
            val steps = turn.result.optJSONObject("steps") ?: return@map turn
            val keys = steps.keys().asSequence().toList()
            val matchesTurn = keys.any { key ->
                val step = steps.optJSONObject(key) ?: return@any false
                step.s("id") in touchedIds ||
                    step.optJSONObject("savedEvent")?.s("id") in touchedEvents ||
                    step.s("eventId") in touchedEvents
            }
            if (!matchesTurn) return@map turn
            val updatedResult = turn.result.copyJson()
            val updatedSteps = updatedResult.getJSONObject("steps")
            var turnChanged = false
            for (key in keys) {
                val step = updatedSteps.optJSONObject(key) ?: continue
                val savedEvt = step.optJSONObject("savedEvent")
                if (savedEvt != null && savedEvt.s("id") in touchedEvents) {
                    val event = store.one("atlas_events", savedEvt.s("id"))
                    val nextEvt = savedEvt.copyJson()
                    if (event == null || event.optInt("deleted") != 0 || event.s("source") != "text") {
                        nextEvt.put("receiptStatus", "已删除")
                    } else {
                        val latestMedia = store.eventMedia(event.s("id"))
                        nextEvt.put("raw_input", event.s("raw_input").take(240))
                            .put("local_date", event.s("local_date").ifBlank { JSONObject.NULL })
                            .put("occurred_at", event.s("occurred_at").ifBlank { JSONObject.NULL })
                            .remove("receiptStatus")
                        if (latestMedia.isNotEmpty()) nextEvt.put("media", JSONArray(latestMedia))
                        else nextEvt.remove("media")
                        if (listOf("raw_input", "local_date", "occurred_at").any { nextEvt.s(it) != savedEvt.s(it) } ||
                            savedEvt.s("receiptStatus") == "已更正") nextEvt.put("receiptStatus", "已更正")
                    }
                    updatedSteps.put(key, step.copyJson().put("savedEvent", nextEvt))
                    turnChanged = turnChanged || nextEvt.toString() != savedEvt.toString()
                    continue
                }
                if (step.has("transferAmount") && (step.s("eventId") in touchedEvents || step.s("id") in touchedIds)) {
                    val activeTransferFacts = store.query(
                        "SELECT * FROM atlas_facts WHERE event_id=? AND deleted=0",
                        arrayOf(step.s("eventId"))
                    )
                    val nextStep = step.copyJson()
                    val outgoing = activeTransferFacts.firstOrNull { it.s("metric_id") == step.s("fromMetricId") }
                    if (outgoing == null) nextStep.put("transferDeleted", true).put("message", "转账已删除")
                    else {
                        nextStep.remove("transferDeleted")
                        nextStep.put("message", "已完成转账")
                        nextStep.put("transferAmount", outgoing.s("value").toBigDecimalOrNull()?.abs()?.stripTrailingZeros()?.toPlainString())
                        nextStep.put("date", outgoing.s("local_date"))
                        if (listOf("transferAmount", "date").any { nextStep.s(it) != step.s(it) }) nextStep.put("transferCorrected", true)
                    }
                    updatedSteps.put(key, nextStep)
                    turnChanged = turnChanged || nextStep.toString() != step.toString()
                    continue
                }
                val id = step.s("id")
                if (id !in touchedIds || !step.has("metricId")) continue
                val fact = store.one("atlas_facts", id)
                val replacement = if (fact == null || fact.optInt("deleted") != 0) {
                    step.copyJson()
                        .put("deleted", true)
                        .put("incomplete", false)
                        .put("receiptStatus", "已删除")
                        .put("displayValue", "已删除")
                } else {
                    val metric = store.one("atlas_objects", fact.s("metric_id"))
                    val config = JSONObject(metric?.s("config") ?: "{}")
                    val fields = runCatching { JSONObject(fact.s("fields_json", "{}")) }.getOrDefault(JSONObject())
                    val numVal = safeResolveRecordValue(fact.s("value").toBigDecimalOrNull(), fields, config).value
                    buildRecordOutputReceipt(
                        id = fact.s("id"),
                        eventId = fact.s("event_id"),
                        metricId = fact.s("metric_id"),
                        metricTitle = metric?.s("title").orEmpty(),
                        value = numVal,
                        config = config,
                        date = fact.s("local_date"),
                        fields = fields,
                        startAt = fact.s("start_at").ifBlank { null },
                        endAt = fact.s("end_at").ifBlank { null },
                        zone = fact.s("zone"),
                        occurredAt = fact.s("occurred_at").ifBlank { null },
                        message = step.s("message").ifBlank { null },
                        updatedRecord = true
                    ).apply {
                        val changed = listOf("metricId", "displayValue", "date", "occurredAt", "startAt", "endAt")
                            .any { s(it) != step.s(it) } ||
                            optJSONObject("fields")?.toString() != step.optJSONObject("fields")?.toString()
                        if (changed || step.s("receiptStatus") == "已更正") put("receiptStatus", "已更正")
                    }
                }
                replacement.remove("_historicalDisplayValue")
                updatedSteps.put(key, replacement)
                turnChanged = turnChanged || replacement.toString() != step.toString()
            }
            if (!turnChanged) turn
            else {
                anyChanged = true
                turn.copy(result = updatedResult).also(conversation::append)
            }
        }
        if (anyChanged) update { previous ->
            val currentIndex = currentTurns.indexOfFirst { it.result === previous.result }
            previous.copy(homeTurns = refreshed, result = refreshed.getOrNull(currentIndex)?.result ?: previous.result)
        }
    }

    private fun cancelBackgroundEnrichments() {
        synchronized(backgroundEnrichmentJobs) {
            backgroundEnrichmentJobs.forEach { it.cancel() }
            backgroundEnrichmentJobs.clear()
        }
    }

    /**
     * 无锁后台 AI 整理：不占 commandMutex、不置 busy，用户可立刻在首页连续记第二件、第三件。
     * 迟到的模型结果回到主锁前做四重校验：
     * 1) actionGeneration 未因撤销/清空改变；
     * 2) 原话事件仍在库中且未软删；
     * 3) updated_at 与 raw_input 未被用户期间手工修改（绝不抹掉用户的修改）；
     * 4) 所有写入严格绑定到 capturedEventId，禁止触碰其它事件（绝不串到第二件）。
     */
    private fun settleBackgroundTurnAsRawOnly(turnRequestId: String, note: String = "原话已留下（暂未自动入账），可在时间轴查看或补充。") {
        var settledTurn: HomeTurn? = null
        update { prev ->
            val nextTurns = prev.homeTurns.map { t ->
                if (t.request.id == turnRequestId && (t.result.s("answer").contains("后台整理中") || t.message.contains("后台整理中"))) {
                    val updatedRes = t.result.copyJson().put("answer", note)
                    t.copy(result = updatedRes, message = "原话已留下").also { settledTurn = it }
                } else t
            }
            val nextResult = if (prev.result?.s("answer")?.contains("后台整理中") == true && settledTurn != null) {
                settledTurn!!.result
            } else prev.result
            prev.copy(homeTurns = nextTurns, result = nextResult)
        }
        settledTurn?.let(conversation::append)
    }

    private fun launchBackgroundEnrichment(
        capturedEventId: String,
        rawText: String,
        baselineUpdatedAt: String,
        baselineGen: Long,
        turnRequestId: String
    ) {
        val config = settings.ai()
        val testOverride = testEnrichmentPlannerOverride
        if (!config.configured && testOverride == null) return
        val job = viewModelScope.launch(Dispatchers.IO) {
            var enriched = false
            try {
                // 在无锁 IO 线程准备完整上下文并请求模型（全程不阻塞前台输入和发送）
                val (_, context) = buildFullPlanningContext(evidence = rawText)
                val rawPlan = try {
                    if (testOverride != null) testOverride(rawText, context)
                    else planner.plan(config, rawText, context)
                } catch (e: Exception) {
                    android.util.Log.w("AtlasBgEnrich", "plan failed: ${e.javaClass.simpleName}: ${e.message}")
                    null
                } ?: return@launch

                ensureActive()
                if (rawPlan.has("question") || rawPlan.optBoolean("review")) {
                    android.util.Log.d("AtlasBgEnrich", "skipped non-direct plan: q=${rawPlan.has("question")} rev=${rawPlan.optBoolean("review")}")
                    return@launch
                }

                commandMutex.withLock {
                    ensureActive()
                    if (actionGeneration.get() != baselineGen) return@withLock
                    val currentEvent = store.one("atlas_events", capturedEventId) ?: return@withLock
                    if (currentEvent.optInt("deleted") != 0) return@withLock
                    if (currentEvent.s("updated_at") != baselineUpdatedAt || currentEvent.s("raw_input") != rawText) {
                        // 用户在模型迟到期间已经修改了第一件事，严格保留用户修改，绝不覆盖！
                        return@withLock
                    }

                    fun removePreCapturedRawEventIfUntouched() {
                        val topOp = store.query(
                            "SELECT id, patches FROM atlas_operations WHERE undone=0 AND patches!='[]' ORDER BY created_at DESC, rowid DESC LIMIT 1"
                        ).firstOrNull()
                        val topPatches = topOp?.let { runCatching { JSONArray(it.s("patches")).objects() }.getOrNull() }.orEmpty()
                        if (topPatches.size == 1 && topPatches[0].s("table") == "atlas_events" && topPatches[0].s("id") == capturedEventId) {
                            runCatching { store.undo() }
                        } else {
                            actions.single("atlas.deleteEvent", obj("id" to capturedEventId, "scope" to "noteOnly"), "清理临时原话")
                        }
                    }

                    if (rawPlan.has("answer")) {
                        removePreCapturedRawEventIfUntouched()
                        enriched = true
                        val ans = rawPlan.s("answer")
                        val ansResult = rawPlan.copyJson().put("status", "DONE").put("message", ans)
                        var updatedTurn: HomeTurn? = null
                        update { prev ->
                            val nextTurns = prev.homeTurns.map { t ->
                                if (t.request.id == turnRequestId) {
                                    t.copy(result = ansResult, message = ans).also { updatedTurn = it }
                                } else t
                            }
                            val nextResult = if (prev.result?.s("answer")?.contains("后台整理中") == true && updatedTurn != null) {
                                ansResult
                            } else prev.result
                            prev.copy(homeTurns = nextTurns, result = nextResult)
                        }
                        updatedTurn?.let(conversation::append)
                        refreshCommittedState()
                        return@withLock
                    }

                    val rawSteps = rawPlan.optJSONArray("steps")?.objects().orEmpty()
                    if (rawSteps.isEmpty()) return@withLock
                    // 仅允许修改 capturedEventId 本身，禁止编辑其它事件
                    if (rawSteps.any { it.s("actionId") == "atlas.editEvent" && it.optJSONObject("args")?.s("id").orEmpty().let { id -> id.isNotBlank() && id != capturedEventId } }) {
                        return@withLock
                    }

                    val lifeEventActions = setOf("atlas.record", "atlas.createEvent", "atlas.editEvent", "finance.transfer")
                    val hasLifeSteps = rawSteps.any { it.s("actionId") in lifeEventActions }

                    val plan = rawPlan.copyJson()
                    if (hasLifeSteps) {
                        // 强制所有结构化记录归回 capturedEventId，即使模型擅自填了其它 eventId 也绝不串到第二件
                        bindPreCapturedEventToPlan(plan, capturedEventId, store, forceBindAll = true)
                        val boundSteps = plan.optJSONArray("steps")?.objects().orEmpty()
                        val hasNonEventSteps = boundSteps.any { it.s("actionId") != "atlas.editEvent" }
                        if (!hasNonEventSteps) {
                            // 纯文字生活事件，模型确认无需拆出结构化指标，直接标记为已记入时间轴
                            enriched = true
                            settleBackgroundTurnAsRawOnly(turnRequestId, "已记入时间轴：$rawText")
                            return@withLock
                        }
                    } else {
                        // 模型结合上下文判定该句为纯应用管理/修改操作（不含生活事实记录）：移除临时预写事件并真实执行领域修改
                        removePreCapturedRawEventIfUntouched()
                    }

                    actions.validateProposedPlan(plan)
                    val executed = actions.execute(plan, confirmed = true)
                    if (executed.s("status") == "DONE") {
                        enriched = true
                        val summary = deterministicExecutionSummary(executed).ifBlank { "已完成" }
                        executed.put("answer", summary)
                        // 原地更新对应 turnRequestId 的首页回执（不串到用户随后记的第二件）
                        var updatedTurn: HomeTurn? = null
                        update { prev ->
                            val nextTurns = prev.homeTurns.map { t ->
                                if (t.request.id == turnRequestId) {
                                    t.copy(result = executed, message = summary).also { updatedTurn = it }
                                } else t
                            }
                            val nextResult = if (prev.result?.s("answer")?.contains("后台整理中") == true && updatedTurn != null) {
                                executed
                            } else prev.result
                            prev.copy(homeTurns = nextTurns, result = nextResult)
                        }
                        updatedTurn?.let(conversation::append)
                        refreshCommittedState()
                    }
                }
            } catch (_: CancellationException) {
                // 正常取消
            } catch (e: Exception) {
                android.util.Log.w("AtlasBgEnrich", "execute failed: ${e.javaClass.simpleName}: ${e.message}")
                // 后台整理异常不影响已落盘的原话
            } finally {
                if (!enriched) {
                    withContext(NonCancellable) {
                        commandMutex.withLock {
                            settleBackgroundTurnAsRawOnly(turnRequestId)
                        }
                    }
                }
            }
        }
        backgroundEnrichmentJobs.add(job)
        job.invokeOnCompletion { backgroundEnrichmentJobs.remove(job) }
    }

    override fun onCleared(){
        cancelBackgroundEnrichments()
        store.close()
    }
}
