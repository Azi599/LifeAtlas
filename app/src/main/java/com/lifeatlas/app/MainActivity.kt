package com.lifeatlas.app

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import org.json.JSONArray
import org.json.JSONObject
import java.time.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

data class SharedContentPayload(val token: Int, val text: String?, val imageUris: List<Uri>)
data class PlanPhotoProofPayload(val token: Int, val plan: AtlasPlan, val imageUris: List<Uri>)

class MainActivity:ComponentActivity() {
    private lateinit var vm:AtlasModel
    private var csv=false
    private var errorExport=false
    private var pendingCameraPath: String? = null
    private var pendingProofPlan: AtlasPlan? = null
    private var notificationToken = 0
    private var shareToken = 0
    private var proofToken = 0
    private var notificationDestination by mutableStateOf<String?>(null)
    private var widgetAction by mutableStateOf<String?>(null)
    private var sharedPayload by mutableStateOf<SharedContentPayload?>(null)
    private var planProofPayload by mutableStateOf<PlanPhotoProofPayload?>(null)
    private var csvUri by mutableStateOf<Uri?>(null)
    private val export=registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")){it?.let{if(errorExport)vm.exportErrors(it) else vm.export(it,csv)}}
    private val exportArchive=registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")){it?.let{vm.exportFullArchive(it)}}
    private val csvPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()){csvUri=it}
    private val restore=registerForActivityResult(ActivityResultContracts.OpenDocument()){it?.let{vm.restore(it)}}
    private val image = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { vm.addImages(it) }
    private val planProofImagePicker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        val plan = pendingProofPlan
        pendingProofPlan = null
        if (plan != null && uris.isNotEmpty()) {
            planProofPayload = PlanPhotoProofPayload(++proofToken, plan, uris)
        }
    }
    private val takePicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val path = pendingCameraPath
        val proofPlan = pendingProofPlan
        pendingCameraPath = null
        pendingProofPlan = null
        when (val outcome = CameraCaptureAdapter.resolveCameraResult(success, path)) {
            is CameraResultOutcome.Captured -> {
                if (proofPlan != null) {
                    planProofPayload = PlanPhotoProofPayload(++proofToken, proofPlan, listOf(Uri.fromFile(outcome.file)))
                } else {
                    vm.addCapturedPhoto(outcome.file)
                }
            }
            CameraResultOutcome.Cancelled -> Unit
            is CameraResultOutcome.Failed -> vm.reportNotice(outcome.reason)
        }
    }
    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) vm.addAttachments(uris)
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { vm.syncReminders() }

    private fun launchPlanPhotoProof(plan: AtlasPlan, useCamera: Boolean) {
        pendingProofPlan = plan
        if (useCamera) {
            launchCamera()
        } else {
            planProofImagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
    }

    private fun launchCamera() {
        when (val outcome = CameraCaptureAdapter.prepareCameraCapture(this)) {
            is CameraLaunchOutcome.Ready -> {
                pendingCameraPath = outcome.capture.filePath
                try {
                    takePicture.launch(outcome.capture.contentUri)
                } catch (_: Exception) {
                    pendingCameraPath = null
                    pendingProofPlan = null
                    runCatching { java.io.File(outcome.capture.filePath).delete() }
                    vm.reportNotice("暂时无法打开相机")
                }
            }
            is CameraLaunchOutcome.Unavailable -> {
                pendingProofPlan = null
                vm.reportNotice(outcome.reason)
            }
        }
    }

    private fun enableReminderNotifications(automatic: Boolean = false) {
        if (getSystemService(NotificationManager::class.java).areNotificationsEnabled()) return
        val asked = vm.settings.prefs.getBoolean("reminder_notifications_asked", false)
        if (Build.VERSION.SDK_INT >= 33 && !asked) {
            vm.settings.prefs.edit().putBoolean("reminder_notifications_asked", true).apply()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (!automatic) {
            startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
        }
    }

    override fun onResume() {
        super.onResume()
        if (::vm.isInitialized) {
            vm.refresh()
            vm.syncReminders()
            vm.syncDueRecurringRules()
            vm.syncPlanSettlements()
            vm.updater.onHostResume()
        }
    }
    private fun absorbShareIntent(incoming: Intent?) {
        if (incoming == null) return
        val action = incoming.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val subject = incoming.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
        val extraText = incoming.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        val combinedText = listOf(subject, extraText).filter(String::isNotBlank).distinct().joinToString("\n").ifBlank { null }
        val mime = incoming.type.orEmpty().lowercase()
        val mayCarryImages = mime.isBlank() || mime.startsWith("image/") || mime == "*/*"
        val seenUris = linkedSetOf<String>()
        val imageUris = mutableListOf<Uri>()
        fun addUniqueUri(uri: Uri?) {
            if (uri == null) return
            val key = uri.toString().trim()
            if (key.isNotBlank() && seenUris.add(key)) {
                imageUris.add(uri)
            }
        }
        if (action == Intent.ACTION_SEND && mayCarryImages) {
            val single = if (Build.VERSION.SDK_INT >= 33) {
                incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                incoming.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            }
            addUniqueUri(single)
        } else if (action == Intent.ACTION_SEND_MULTIPLE && mayCarryImages) {
            val list = if (Build.VERSION.SDK_INT >= 33) {
                incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                incoming.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            }
            list?.forEach(::addUniqueUri)
        }
        // 兼容微信与部分国产 ROM 将多图放在 clipData 中的情况（与 EXTRA_STREAM 合并去重）
        if (mayCarryImages) {
            val clip = incoming.clipData
            if (clip != null) {
                for (idx in 0 until clip.itemCount) {
                    val u = clip.getItemAt(idx)?.uri ?: continue
                    val uMime = runCatching { contentResolver.getType(u) }.getOrNull().orEmpty().lowercase()
                    if (mime.startsWith("image/") || uMime.startsWith("image/") || uMime.isBlank()) {
                        addUniqueUri(u)
                    }
                }
            }
        }
        if (combinedText != null || imageUris.isNotEmpty()) {
            sharedPayload = SharedContentPayload(++shareToken, combinedText, imageUris.toList())
        }
        incoming.action = null
    }

    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        notificationDestination = intent.getStringExtra("destination")
        intent.removeExtra("destination")
        widgetAction = intent.getStringExtra(AtlasQuickWidgetProvider.EXTRA_WIDGET_ACTION)
        intent.removeExtra(AtlasQuickWidgetProvider.EXTRA_WIDGET_ACTION)
        absorbShareIntent(intent)
        pendingCameraPath=savedInstanceState?.getString("pendingCameraPath")
        enableEdgeToEdge()
        vm=ViewModelProvider(this)[AtlasModel::class.java]
        vm.updater.checkSilentlyIfDue()
        setContent {
            // 根作用域仅订阅主题与通知权限计数，彻底避免键盘打字/流式吐字引发全树 AtlasTheme 重组与 requestApplyInsets 重布局
            val themeSpec by remember(vm) {
                vm.ui.map { Triple(it.theme, it.themeConfig, it.compact) }.distinctUntilChanged()
            }.collectAsState(initial = Triple(ThemeDefaults.MODE, ThemeDefaults.config().toString(), false))
            val notifReq by remember(vm) {
                vm.ui.map { it.notificationRequest }.distinctUntilChanged()
            }.collectAsState(initial = 0)
            LaunchedEffect(notifReq) {
                if (notifReq > notificationToken) {
                    notificationToken = notifReq
                    enableReminderNotifications(automatic = true)
                }
            }
            val dark = when (themeSpec.first) {
                "dark" -> true
                "light" -> false
                else -> androidx.compose.foundation.isSystemInDarkTheme()
            }
            val parsedThemeConfig = remember(themeSpec.second) { JSONObject(themeSpec.second) }
            AtlasTheme(parsedThemeConfig, dark, themeSpec.third) {
                val tokens = LocalAtlasTokens.current
                val statusBarLightIcons = onColor(tokens.statusBarBackdrop) == Color.Black
                val navBarLightIcons = onColor(tokens.navigationBarBackdrop) == Color.Black
                val barBackground = tokens.statusBarBackdrop
                val navigationBackground = tokens.navigationBarBackdrop
                LaunchedEffect(statusBarLightIcons, navBarLightIcons, barBackground, navigationBackground) {
                    val transparent = android.graphics.Color.TRANSPARENT
                    enableEdgeToEdge(
                        statusBarStyle = if (statusBarLightIcons) androidx.activity.SystemBarStyle.light(transparent, transparent)
                        else androidx.activity.SystemBarStyle.dark(transparent),
                        navigationBarStyle = if (navBarLightIcons) androidx.activity.SystemBarStyle.light(transparent, transparent)
                        else androidx.activity.SystemBarStyle.dark(transparent)
                    )
                    val status = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    val navigation = android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    val flags = (if (statusBarLightIcons) status else 0) or (if (navBarLightIcons) navigation else 0)
                    window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(barBackground.toArgb()))
                    @Suppress("DEPRECATION")
                    run {
                        window.statusBarColor = transparent
                        window.navigationBarColor = navigationBackground.toArgb()
                        window.isStatusBarContrastEnforced = false
                    }
                    androidx.core.view.ViewCompat.requestApplyInsets(window.decorView)
                    window.insetsController?.setSystemBarsAppearance(flags, status or navigation)
                }
                App(vm,
                    onExport={isCsv->errorExport=false;csv=isCsv;export.launch(if(isCsv) "LifeAtlas-records.csv" else "LifeAtlas-backup.jsonl")},
                    onExportArchive={exportArchive.launch("LifeAtlas-full-archive-${LocalDate.now()}.zip")},
                    onCsv={csvPicker.launch(arrayOf("text/*","application/csv","*/*"))},
                    onErrors={errorExport=true;export.launch("LifeAtlas-import-errors.csv")},
                    onRestore={restore.launch(arrayOf("*/*"))},
                    onTakePhoto=::launchCamera,
                    onImage={image.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))},
                    onPickFiles={filePicker.launch(arrayOf("*/*"))},
                    onReminderPermission={enableReminderNotifications()},
                    notificationDestination=notificationDestination,
                    onDestinationOpened={notificationDestination=null},
                    widgetAction=widgetAction,
                    onWidgetActionHandled={widgetAction=null},
                    sharedPayload=sharedPayload,
                    onSharedPayloadHandled={sharedPayload=null},
                    onVerifyPlanWithPhoto=::launchPlanPhotoProof,
                    planProofPayload=planProofPayload,
                    onPlanProofHandled={planProofPayload=null}
                )
                csvUri?.let{uri->val state by vm.ui.collectAsState();CsvImportDialog(state.objects,onDismiss={csvUri=null},onImport={metric,value,date->vm.importCsv(uri,metric,value,date);csvUri=null})}
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        notificationDestination = intent.getStringExtra("destination")
        intent.removeExtra("destination")
        widgetAction = intent.getStringExtra(AtlasQuickWidgetProvider.EXTRA_WIDGET_ACTION)
        intent.removeExtra(AtlasQuickWidgetProvider.EXTRA_WIDGET_ACTION)
        absorbShareIntent(intent)
        setIntent(intent)
    }
    override fun onSaveInstanceState(outState:Bundle) {
        outState.putString("pendingCameraPath",pendingCameraPath)
        super.onSaveInstanceState(outState)
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable fun App(vm:AtlasModel,onExport:(Boolean)->Unit,onExportArchive:()->Unit={},onCsv:()->Unit,onErrors:()->Unit,onRestore:()->Unit,
    onImage:()->Unit,onReminderPermission:()->Unit,
    notificationDestination:String?=null,onDestinationOpened:()->Unit={},onPickFiles:()->Unit={},onTakePhoto:()->Unit={},
    widgetAction: String? = null, onWidgetActionHandled: () -> Unit = {},
    sharedPayload: SharedContentPayload? = null, onSharedPayloadHandled: () -> Unit = {},
    onVerifyPlanWithPhoto: (AtlasPlan, Boolean) -> Unit = { _, _ -> },
    planProofPayload: PlanPhotoProofPayload? = null, onPlanProofHandled: () -> Unit = {}) {
    val state by vm.ui.collectAsState()
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    var settingsPanel by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableStateOf("workspace") }
    LaunchedEffect(page) { vm.setCurrentPage(page) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var aiOpenedFromQuestion by rememberSaveable { mutableStateOf(false) }
    var expandedEvent by rememberSaveable { mutableStateOf<String?>(null) }
    var analyzedEvent by rememberSaveable { mutableStateOf<String?>(null) }
    var analysisReturn by rememberSaveable { mutableStateOf("history") }
    var metricAnalysisFocus by rememberSaveable { mutableStateOf<MetricAnalysisFocus?>(null) }
    var analyticsContext by remember { mutableStateOf(AnalyticsViewContext()) }
    val clipboard = LocalClipboardManager.current
    var sourceRequest by rememberSaveable { mutableStateOf<AnalysisRecordsRequest?>(null) }
    var sourceReturn by rememberSaveable { mutableStateOf("analytics") }
    var sourceOffset by rememberSaveable { mutableIntStateOf(0) }
    var linkedRecordEvent by rememberSaveable { mutableStateOf<String?>(null) }
    var formError by remember { mutableStateOf("") }
    var reminderReturn by rememberSaveable { mutableStateOf("settings") }
    var reminderDialog by rememberSaveable { mutableStateOf<String?>(null) }
    var photoWallMode by rememberSaveable { mutableStateOf(false) }
    var focusedPhoto by remember { mutableStateOf<PhotoWallEntry?>(null) }
    val photoWallEntries by produceState<List<PhotoWallEntry>?>(
        initialValue = null,
        key1 = page == "history" && photoWallMode,
        key2 = state.datasetEpoch
    ) {
        if (page == "history" && photoWallMode) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                vm.store.queryPhotoWallEntries()
            }
        }
    }
    var activeReportId by rememberSaveable { mutableStateOf<String?>(null) }
    var activeReportName by rememberSaveable { mutableStateOf("") }
    var focusTimerId by rememberSaveable { mutableStateOf<String?>(null) }
    var planSubTab by rememberSaveable { mutableStateOf("今日计划") }
    var expandedPlanId by rememberSaveable { mutableStateOf<String?>(null) }
    var celebratingPlanId by remember { mutableStateOf<String?>(null) }
    var creatingPlan by rememberSaveable { mutableStateOf(false) }
    var editingPlan by remember { mutableStateOf<AtlasPlan?>(null) }
    var creatingReward by rememberSaveable { mutableStateOf(false) }
    var chatSearchOpen by rememberSaveable { mutableStateOf(false) }
    var chatSearchQuery by rememberSaveable { mutableStateOf("") }
    var chatStarredOnly by rememberSaveable { mutableStateOf(false) }
    var chatSearchResults by remember { mutableStateOf<List<HomeTurn>?>(null) }
    LaunchedEffect(chatSearchOpen, chatSearchQuery, chatStarredOnly, state.homeTurns) {
        if (!chatSearchOpen && chatSearchQuery.isBlank() && !chatStarredOnly) {
            chatSearchResults = null
        } else if (chatSearchQuery.isNotBlank() || chatStarredOnly) {
            chatSearchResults = vm.searchConversation(chatSearchQuery, chatStarredOnly)
        } else {
            chatSearchResults = null
        }
    }
    val settingsSubpage=settingsPanel.isNotEmpty()
    var showImageText by remember(state.homeRequest?.id) { mutableStateOf(false) }
    var quickActions by remember{mutableStateOf(false)}
    var quickPicker by rememberSaveable { mutableStateOf(false) }
    var quickConfigOpen by rememberSaveable { mutableStateOf(false) }
    var clearChat by rememberSaveable { mutableStateOf(false) }
    var previewImage by remember { mutableStateOf<String?>(null) }
    var spaceReturn by rememberSaveable{mutableStateOf("settings")}
    var create by remember{mutableStateOf(false)};var edit by remember{mutableStateOf<JSONObject?>(null)};var record by remember{mutableStateOf<JSONObject?>(null)};var editingFact by remember{mutableStateOf<JSONObject?>(null)};var restoreConfirm by remember{mutableStateOf(false)};var eventDialog by remember{mutableStateOf(false)};var financeDialog by remember{mutableStateOf<String?>(null)};var correlationDialog by remember{mutableStateOf(false)}
    val workspaceListState=rememberLazyListState()
    val plansListState=rememberLazyListState()
    val historyListState=rememberLazyListState()
    val analyticsListState=rememberLazyListState()
    val eventAnalysisListState = rememberLazyListState()
    val sourceListState = rememberLazyListState()
    val remindersListState = rememberLazyListState()
    val settingsListState=rememberLazyListState()
    val spacesListState=rememberLazyListState()
    val listState = when (page) {
        "workspace" -> workspaceListState
        "plans" -> plansListState
        "history" -> historyListState
        "analytics" -> analyticsListState
        "event-analysis" -> eventAnalysisListState
        "analysis-records" -> sourceListState
        "reminders" -> remindersListState
        "settings" -> settingsListState
        else -> spacesListState
    }
    val sourcePage = rememberAnalysisRecords(vm, sourceRequest.takeIf { page == "analysis-records" }, sourceOffset, state.revision)
    val notices=remember{SnackbarHostState()}
    val focusManager=LocalFocusManager.current
    val keyboardController=LocalSoftwareKeyboardController.current
    fun hideKeyboard() {
        keyboardController?.hide()
        focusManager.clearFocus()
    }
    fun closeSettingsPanel() {
        hideKeyboard()
        if (aiOpenedFromQuestion) page = "workspace"
        settingsPanel = ""
        aiOpenedFromQuestion = false
    }
    LaunchedEffect(state.status,state.busy,state.result,state.undoSnackbarToken,state.redoSnackbarToken) {
        if(!state.busy && state.status.isNotBlank() && (page!="workspace" || state.result?.optBoolean("notice")==true || state.status.startsWith("已删除") || state.status.startsWith("已撤销") || state.status.startsWith("已恢复"))) {
            if (page == "analytics" && state.error.isBlank() && state.status.startsWith("已切换为")) return@LaunchedEffect
            notices.currentSnackbarData?.dismiss()
            val canUndoHide = state.error.isBlank() && state.status == "隐藏分析图表完成"
            val isUndoAction = state.error.isBlank() && state.status.startsWith("已撤销") && state.canRedo
            val isReversibleWrite = state.error.isBlank() && state.canUndo && (canUndoHide || page != "workspace" || state.status.startsWith("已删除"))
            val actionText = when {
                isUndoAction -> "恢复"
                canUndoHide || isReversibleWrite -> "撤销"
                else -> null
            }
            val outcome = notices.showSnackbar(
                message = if (canUndoHide) "已隐藏分析图表" else state.status,
                actionLabel = actionText,
                duration = SnackbarDuration.Short
            )
            if (outcome == SnackbarResult.ActionPerformed) {
                if (isUndoAction) vm.undo(true) else if (canUndoHide || isReversibleWrite) vm.undo()
            }
        }
    }
    var lastSelectedSpace by rememberSaveable { mutableStateOf(selected) }
    LaunchedEffect(selected) {
        if (selected != lastSelectedSpace) {
            lastSelectedSpace = selected
            spacesListState.requestScrollToItem(0)
        }
    }
    val historyFilterSignature = "${state.historyOrder}|${state.historyOffset}|${state.historyMetric}|${state.historyFrom}|${state.historyTo}|${state.historyQuery}"
    var lastHistorySignature by rememberSaveable { mutableStateOf(historyFilterSignature) }
    LaunchedEffect(historyFilterSignature) {
        if (historyFilterSignature != lastHistorySignature) {
            lastHistorySignature = historyFilterSignature
            historyListState.requestScrollToItem(0)
        }
    }
    var lastSettingsPanel by rememberSaveable { mutableStateOf(settingsPanel) }
    LaunchedEffect(settingsPanel) {
        if (settingsPanel != lastSettingsPanel) {
            lastSettingsPanel = settingsPanel
            settingsListState.requestScrollToItem(0)
        }
    }
    LaunchedEffect(page) {
        notices.currentSnackbarData?.dismiss()
        quickActions=false
    }
    val scope=rememberCoroutineScope()
    fun saveForm(job: kotlinx.coroutines.Job, close: () -> Unit) {
        formError = ""
        scope.launch {
            job.join()
            val latest = vm.ui.value
            if (latest.error.isBlank()) close() else formError = latest.error
        }
    }
    fun editById(id: String) {
        scope.launch {
            val row = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                vm.store.query("""
                    SELECT f.*, o.title metric_title, o.config metric_config
                    FROM atlas_facts f JOIN atlas_objects o ON o.id=f.metric_id
                    WHERE f.id=? AND f.deleted=0
                """.trimIndent(), arrayOf(id)).firstOrNull()?.also { fact ->
                    val value = resolvedRecordValue(fact.s("value").toBigDecimalOrNull(),
                        JSONObject(fact.s("fields_json")), JSONObject(fact.s("metric_config")))
                    fact.put("value", value?.toPlainString() ?: JSONObject.NULL)
                }
            }
            if (row != null) editingFact = row else notices.showSnackbar("这条记录已移除")
        }
    }
    var recordPicker by remember { mutableStateOf(false) }
    var metricCreation by remember { mutableStateOf<MetricCreation?>(null) }
    var newRecordMetric by remember { mutableStateOf<JSONObject?>(null) }
    var editingEvent by remember { mutableStateOf<JSONObject?>(null) }
    var objectCache by remember{mutableStateOf<Map<String,JSONObject>>(emptyMap())}
    var spaceRows by remember{mutableStateOf<List<JSONObject>>(emptyList())};var spaceSearch by rememberSaveable{mutableStateOf("")};var spaceOffset by rememberSaveable{mutableIntStateOf(0)};var archived by rememberSaveable{mutableStateOf(false)}
    val objects=(state.objects+objectCache.values).distinctBy{it.s("id")}
    val allQuickChoices = remember(state.objects, state.timeline, state.homeTurns, state.activityDefinitions) {
        val eligible = state.objects.filter(::isQuickMetric)
        val recent = state.homeTurns.asReversed().flatMap { turn ->
            val steps = turn.result.optJSONObject("steps") ?: return@flatMap emptyList()
            steps.keys().asSequence().mapNotNull(steps::optJSONObject).map { it.s("metricId") }.toList()
        } + state.timeline.sortedByDescending { it.s("created_at") }.map { it.s("metric_id") }
        val ranks = recent.distinct().withIndex().associate { it.value to it.index }
        val names = eligible.groupingBy { it.s("title") }.eachCount()
        val parents = state.objects.associate { it.s("id") to it.s("title") }
        val nameWithParent = eligible.groupingBy { m ->
            m.s("title") to (parents[m.s("parent_id")] ?: "根空间")
        }.eachCount()
        val rawLabels = eligible.map { metric ->
            val title = metric.s("title")
            val parentLabel = parents[metric.s("parent_id")] ?: "根空间"
            val unit = runCatching { JSONObject(metric.s("config", "{}")).s("unit") }.getOrDefault("")
                .let { if (it == "CNY") "元" else it }
            when {
                names[title] == 1 -> title
                (nameWithParent[title to parentLabel] ?: 0) > 1 && unit.isNotBlank() -> "$title ($unit)"
                else -> "$title · $parentLabel"
            }
        }
        val labelCounts = rawLabels.groupingBy { it }.eachCount()

        val metricItems = eligible.mapIndexed { idx, metric ->
            val baseLabel = rawLabels[idx]
            val id = metric.s("id")
            val label = if ((labelCounts[baseLabel] ?: 0) > 1) "$baseLabel · ${id.take(4)}" else baseLabel
            val rank = ranks[id] ?: Int.MAX_VALUE
            Triple(id, label, rank)
        }

        val activityItems = state.activityDefinitions.mapNotNull { def ->
            val actName = def.s("activity").trim()
            val dims = parseActivityDimensions(def)
            if (actName.isBlank() || dims.isEmpty()) return@mapNotNull null
            val minDimRank = dims.mapNotNull { ranks[it.metricId] }.minOrNull()
            val rank = minDimRank ?: (ranks.size + 10)
            Triple("activity:$actName", actName, rank)
        }

        (activityItems + metricItems).sortedWith(
            compareBy<Triple<String, String, Int>> { it.third }
                .thenByDescending { it.first.startsWith("activity:") }
                .thenBy { it.second }
        ).map { it.first to it.second }
    }
    val balanceMetricIds = remember(state.objects) {
        state.objects.filter { obj ->
            obj.s("type") == "METRIC" &&
                runCatching { JSONObject(obj.s("config", "{}")) }.getOrNull()?.s("role") == "balance"
        }.map { it.s("id") }.toSet()
    }
    val quickChoices = remember(allQuickChoices, state.quickConfig, balanceMetricIds) {
        resolveQuickChoices(allQuickChoices, state.quickConfig, excludedAutoIds = balanceMetricIds)
    }
    val activeAccountNames = remember(state.accountBalances, state.objects) {
        val fromBalances = state.accountBalances.mapNotNull {
            it.s("name").ifBlank { it.s("title") }.trim().takeIf(String::isNotBlank)
        }
        val fromObjects = state.objects.filter { o ->
            o.s("type") == "METRIC" && o.optInt("archived") == 0 &&
                runCatching { JSONObject(o.s("config", "{}")) }.getOrNull()?.let { c ->
                    c.s("role") == "balance" && Units.currency(c.s("unit")) == "CNY"
                } == true
        }.map { normalizeAccountBaseName(it.s("title")) }
        (fromBalances + fromObjects).filter(String::isNotBlank).distinct()
    }
    val canOpenQuick = allQuickChoices.isNotEmpty() && state.pending == null && state.images.isEmpty() && state.attachments.isEmpty()
    val chosen=objects.firstOrNull{it.s("id")==selected}
    val analysisLayout=state.analysisLayout.associateBy{it.s("object_id")}
    fun setChartLayout(id:String,position:Int,hidden:Boolean) {
        vm.action("atlas.layout",obj("objectId" to id,"position" to position,"hidden" to hidden),
            if(hidden) "隐藏分析图表" else "更新分析图表位置")
    }
    LaunchedEffect(page,selected,spaceSearch,spaceOffset,archived,state.revision){
        if (page != "spaces") return@LaunchedEffect
        val rows=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){
            val args=mutableListOf<String>();val where=if(spaceSearch.isNotBlank()){args.add("%$spaceSearch%");"title LIKE ?"}else if(selected==null)"parent_id IS NULL" else {args.add(selected!!);"parent_id=?"}
            args.add(if(archived) "1" else "0");args.add(spaceOffset.toString());val rows=vm.store.query("SELECT * FROM atlas_objects WHERE $where AND archived=? ORDER BY type,title,id LIMIT 100 OFFSET ?",args.toTypedArray())
            val current=selected?.let{vm.store.one("atlas_objects",it)};rows to current
        }
        spaceRows=rows.first;objectCache=objectCache+(rows.first+listOfNotNull(rows.second)).associateBy{it.s("id")}
    }
    val linked=storeRelations(vm,selected,state.revision)
    fun open(id:String) {if(page!="spaces") spaceReturn=page;selected=id;spaceOffset=0;spaceSearch="";page="spaces";vm.settings.prefs.edit().putString("selected",id).apply()}
    fun navigateSpaceUp() {
        selected = chosen?.s("parent_id")?.ifEmpty { null }
        spaceSearch = ""
        spaceOffset = 0
    }
    fun showEventAnalysis(id: String) {
        hideKeyboard()
        if (page != "event-analysis") analysisReturn = page
        analyzedEvent = id
        page = "event-analysis"
        eventAnalysisListState.requestScrollToItem(0)
    }
    fun closeEventAnalysis() {
        page = analysisReturn
        analyzedEvent = null
    }
    fun showMetricAnalysis(metricId: String, date: LocalDate) {
        hideKeyboard()
        metricAnalysisFocus = MetricAnalysisFocus(metricId, date, uid())
        sourceRequest = null
        page = "analytics"
        analyticsListState.requestScrollToItem(0)
    }
    fun showOverview() {
        showMetricAnalysis("", LocalDate.now())
    }
    fun showRecordAnalysis(receipt: JSONObject) {
        scope.launch {
            val (record, metric) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val current = vm.store.one("atlas_facts", receipt.s("id"))?.takeIf { it.optInt("deleted") == 0 }
                current to current?.let { vm.store.one("atlas_objects", it.s("metric_id")) }
            }
            when {
                record == null || metric == null -> notices.showSnackbar("这条记录已移除")
                metric.optInt("archived") != 0 -> notices.showSnackbar("这个指标已归档")
                else -> showMetricAnalysis(metric.s("id"), LocalDate.parse(record.s("local_date")))
            }
        }
    }
    fun showAnalysisRecords(request: AnalysisRecordsRequest) {
        hideKeyboard()
        if (page != "analysis-records") sourceReturn = page
        sourceRequest = request
        sourceOffset = request.initialOffset
        sourceListState.requestScrollToItem(0)
        page = "analysis-records"
    }
    fun closeAnalysisRecords() {
        page = sourceReturn
        sourceRequest = null
        sourceOffset = 0
    }
    fun editTimelineRow(row: JSONObject) {
        if (row.isTimelineNote()) {
            scope.launch {
                val event = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    vm.store.one("atlas_events", row.s("id"))?.takeIf { it.optInt("deleted") == 0 }
                }
                if (event != null) editingEvent = event else notices.showSnackbar("这条记录已移除")
            }
        } else {
            editingFact = row
        }
    }
    fun startRecord(eventId: String? = null) {
        hideKeyboard()
        linkedRecordEvent = eventId
        formError = ""
        recordPicker = true
    }
    fun openReminders() {
        hideKeyboard()
        if (page != "reminders") reminderReturn = page
        page = "reminders"
    }
    LaunchedEffect(notificationDestination) {
        when (notificationDestination) {
            "reminders" -> openReminders()
            "analytics" -> showOverview()
            "history" -> { page = "history"; selected = null }
        }
        if (notificationDestination != null) onDestinationOpened()
    }
    LaunchedEffect(sharedPayload?.token) {
        val payload = sharedPayload ?: return@LaunchedEffect
        hideKeyboard()
        page = "workspace"
        selected = null
        settingsPanel = ""
        analyzedEvent = null
        sourceRequest = null
        vm.handleSharedContent(payload.text, payload.imageUris)
        onSharedPayloadHandled()
    }
    fun openAiSettingsFromChat() {
        hideKeyboard()
        page = "settings"
        settingsPanel = "ai"
        aiOpenedFromQuestion = false
    }
    fun askAiAboutCurrentView(prompt: String) {
        hideKeyboard()
        page = "workspace"
        selected = null
        settingsPanel = ""
        analyzedEvent = null
        sourceRequest = null
        vm.submit(prompt)
    }
    BackHandler(enabled = activeReportId != null || focusTimerId != null || chatSearchOpen || page != "workspace") {
        when {
            focusTimerId != null -> focusTimerId = null
            activeReportId != null -> activeReportId = null
            chatSearchOpen -> { chatSearchOpen = false; chatSearchQuery = ""; chatStarredOnly = false }
            page=="analysis-records" -> closeAnalysisRecords()
            page=="event-analysis" -> closeEventAnalysis()
            page=="reminders" -> page=reminderReturn
            page=="spaces" && selected!=null -> navigateSpaceUp()
            page=="spaces" -> page=spaceReturn
            page=="settings" && settingsPanel.isNotEmpty() -> closeSettingsPanel()
            else -> {page="workspace";selected=null}
        }
    }
    LaunchedEffect(state.pending){if(state.pending!=null){page="workspace";selected=null}}
    LaunchedEffect(state.result) {
        val steps = state.result?.optJSONObject("steps") ?: return@LaunchedEffect
        steps.keys().forEach { key ->
            val result = steps.optJSONObject(key)
            if (result != null && result.has("page")) {
                if (result.s("page") == "reminders") openReminders()
                else {
                    val destination = result.s("page")
                    val id = result.s("objectId")
                    val metricDay = if (destination == "analytics" && id.isNotEmpty()) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val metric = vm.store.one("atlas_objects", id)
                            if (metric?.s("type") == "METRIC" && metric.optInt("archived") == 0)
                                vm.store.latestMetricDay(id) ?: LocalDate.now()
                            else null
                        }
                    } else null
                    if (metricDay != null) showMetricAnalysis(id, metricDay)
                    else if (destination == "analytics") showOverview()
                    else {
                        page = destination
                        selected = id.ifEmpty { null }
                    }
                }
            }
        }
    }
    val tabPage = if (page == "analysis-records") sourceReturn else page
    val currentTab = when (tabPage) {
        "spaces" -> "settings"
        "event-analysis" -> analysisReturn
        "reminders" -> reminderReturn
        else -> tabPage
    }
    val heading = when {
        page == "workspace" -> "Life Atlas"
        page == "event-analysis" -> "事件分析"
        page == "analysis-records" -> "原始记录"
        page == "reminders" -> "提醒"
        page == "spaces" -> chosen?.s("title") ?: "空间管理"
        page == "settings" && settingsSubpage -> settingsPageTitle(settingsPanel)
        else -> atlasDestinationTitle(page)
    }
    val backAction: (() -> Unit)? = when {
        page == "spaces" -> ({ if (selected != null) navigateSpaceUp() else page = spaceReturn })
        page == "event-analysis" -> ::closeEventAnalysis
        page == "analysis-records" -> ::closeAnalysisRecords
        page == "reminders" -> ({ page = reminderReturn })
        page == "settings" && settingsSubpage -> ::closeSettingsPanel
        else -> null
    }
    val focusComposer = remember { FocusRequester() }
    LaunchedEffect(widgetAction, state.timers) {
        when (widgetAction) {
            AtlasQuickWidgetProvider.ACTION_QUICK_NOTE -> {
                page = "workspace"
                selected = null
                settingsPanel = ""
                activeReportId = null
                focusTimerId = null
                withFrameNanos { }
                runCatching { focusComposer.requestFocus() }
                keyboardController?.show()
                onWidgetActionHandled()
            }
            AtlasQuickWidgetProvider.ACTION_CAMERA_RECEIPT -> {
                page = "workspace"
                selected = null
                settingsPanel = ""
                activeReportId = null
                focusTimerId = null
                onTakePhoto()
                onWidgetActionHandled()
            }
            AtlasQuickWidgetProvider.ACTION_TIMER -> {
                val running = state.timers.firstOrNull { it.s("state") != "STOPPED" }
                if (running != null) {
                    focusTimerId = running.s("id")
                } else {
                    showOverview()
                    recordPicker = true
                }
                onWidgetActionHandled()
            }
        }
    }
    val isWorkspaceNearBottom by remember {
        derivedStateOf {
            val info = workspaceListState.layoutInfo
            val total = info.totalItemsCount
            if (total == 0) true
            else if (!workspaceListState.canScrollForward) true
            else {
                val lastVisible = info.visibleItemsInfo.lastOrNull()
                lastVisible != null && lastVisible.index >= total - 1 &&
                    (lastVisible.offset + lastVisible.size - info.viewportEndOffset) <= 180
            }
        }
    }
    var wasWorkspaceAtBottom by remember { mutableStateOf(true) }
    LaunchedEffect(planProofPayload?.token) {
        val payload = planProofPayload ?: return@LaunchedEffect
        hideKeyboard()
        page = "workspace"
        selected = null
        settingsPanel = ""
        analyzedEvent = null
        sourceRequest = null
        activeReportId = null
        focusTimerId = null
        wasWorkspaceAtBottom = true
        vm.submitPlanProofImages(payload.plan, payload.imageUris)
        onPlanProofHandled()
    }
    LaunchedEffect(page, isWorkspaceNearBottom, workspaceListState.isScrollInProgress, state.homeTurns.size) {
        if (page == "workspace" && (state.homeTurns.isNotEmpty() || state.homeRequest != null)) {
            if (workspaceListState.isScrollInProgress || isWorkspaceNearBottom) {
                wasWorkspaceAtBottom = isWorkspaceNearBottom
            }
        }
    }
    suspend fun scrollWorkspaceToBottom(animate: Boolean) {
        val total = workspaceListState.layoutInfo.totalItemsCount
        if (total <= 0) return
        val largeOffset = Int.MAX_VALUE / 4
        if (animate) {
            workspaceListState.animateScrollToItem(total - 1, largeOffset)
        } else {
            workspaceListState.scrollToItem(total - 1, largeOffset)
        }
        withFrameNanos { }
        val refreshedTotal = workspaceListState.layoutInfo.totalItemsCount
        if (refreshedTotal > 0) {
            workspaceListState.scrollToItem(refreshedTotal - 1, largeOffset)
        }
    }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, page) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME &&
                page == "workspace" && wasWorkspaceAtBottom && !keyboard &&
                (state.homeTurns.isNotEmpty() || state.homeRequest != null)
            ) {
                scope.launch {
                    withFrameNanos { }
                    withFrameNanos { }
                    scrollWorkspaceToBottom(animate = false)
                    kotlinx.coroutines.delay(200L)
                    if (page == "workspace" && wasWorkspaceAtBottom && !keyboard && !workspaceListState.isScrollInProgress) {
                        scrollWorkspaceToBottom(animate = false)
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(
        state.homeRequest?.id, state.homeRequest?.exchanges?.size, state.homeTurns.lastOrNull()?.request?.id,
        state.homeTurns.size, state.busy, state.pending, state.result, state.status,
        keyboard && state.pending?.has("steps") != true, page
    ) {
        if (page == "workspace" && (state.homeRequest != null || state.homeTurns.isNotEmpty() || state.result != null)) {
            withFrameNanos { }
            if (state.pending != null && !state.busy) {
                val promptIndex = state.homeTurns.size + (if (state.homeRequest == null) 0 else 1) +
                    (if (state.earlierTurns == null) 0 else 1)
                workspaceListState.requestScrollToItem(promptIndex)
            } else if (!keyboard && wasWorkspaceAtBottom) {
                scrollWorkspaceToBottom(animate = false)
                kotlinx.coroutines.delay(140L)
                if (page == "workspace" && wasWorkspaceAtBottom && !keyboard && !workspaceListState.isScrollInProgress) {
                    scrollWorkspaceToBottom(animate = false)
                }
                kotlinx.coroutines.delay(220L)
                if (page == "workspace" && wasWorkspaceAtBottom && !keyboard && !workspaceListState.isScrollInProgress) {
                    scrollWorkspaceToBottom(animate = false)
                }
            }
        }
    }
    LaunchedEffect(state.liveAnswer.length, state.liveReasoning.length, state.busy, page) {
        if (page == "workspace" && state.busy && isWorkspaceNearBottom && !keyboard) {
            val total = workspaceListState.layoutInfo.totalItemsCount
            if (total > 0) {
                workspaceListState.scrollToItem(total - 1, Int.MAX_VALUE / 4)
            }
        }
    }

    val motionEnabled = rememberMotionEnabled()
    val pageEntrance = remember { Animatable(1f) }
    val currentVisualRoute = "$page:$settingsPanel:${selected.orEmpty()}:${analyzedEvent.orEmpty()}"
    var lastVisualRoute by rememberSaveable { mutableStateOf(currentVisualRoute) }
    LaunchedEffect(currentVisualRoute, motionEnabled) {
        if (!motionEnabled) {
            lastVisualRoute = currentVisualRoute
            pageEntrance.snapTo(1f)
        } else if (currentVisualRoute != lastVisualRoute) {
            lastVisualRoute = currentVisualRoute
            pageEntrance.snapTo(0f)
            pageEntrance.animateTo(1f, androidx.compose.animation.core.tween(150, easing = androidx.compose.animation.core.FastOutSlowInEasing))
        }
    }

    AtlasBackdrop {
        Scaffold(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onBackground,
            snackbarHost = {
                SnackbarHost(notices) { data ->
                    val colors = MaterialTheme.colorScheme
                    Snackbar(
                        snackbarData = data,
                        shape = MaterialTheme.shapes.medium,
                        containerColor = colors.inverseSurface,
                        contentColor = colors.inverseOnSurface,
                        actionColor = colors.inversePrimary
                    )
                }
            },
            topBar = {
                val topBarBusy = if (page == "workspace") state.busy else state.localBusy
                AtlasPageBar(heading, topBarBusy, keyboard || state.compact, backAction) {
                    when (page) {
                        "workspace" -> {
                            if (state.homeTurns.isNotEmpty() || chatSearchOpen) {
                                AtlasIconButton(
                                    symbol = AtlasSymbol.Search,
                                    label = if (chatSearchOpen) "关闭对话搜索" else "搜索或筛选收藏对话",
                                    onClick = {
                                        chatSearchOpen = !chatSearchOpen
                                        if (!chatSearchOpen) {
                                            chatSearchQuery = ""
                                            chatStarredOnly = false
                                        }
                                    }
                                )
                            }
                            PageActions(
                                quickActions, { quickActions = it }, state.busy, label = "新增", symbol = AtlasSymbol.Plus,
                                actions = buildList {
                                    add("新增记录" to { startRecord() })
                                    if (canOpenQuick) add("快捷记录" to { quickPicker = true })
                                    add("记文字" to { hideKeyboard(); eventDialog = true })
                                    if (state.canUndo) add("撤销" to { vm.undo(); Unit })
                                    if (state.canRedo) add("恢复" to { vm.undo(true); Unit })
                                    if (state.homeTurns.isNotEmpty() || state.homeRequest != null)
                                        add("新对话" to { hideKeyboard(); clearChat = true })
                                },
                                dividerAt = (if (canOpenQuick) 3 else 2).takeIf {
                                    state.canUndo || state.canRedo || state.homeTurns.isNotEmpty() || state.homeRequest != null
                                }
                            )
                        }
                        "plans" -> {
                            AtlasIconButton(
                                symbol = AtlasSymbol.Plus,
                                label = "新建计划",
                                onClick = {
                                    if (planSubTab == "星辉兑换") creatingReward = true else creatingPlan = true
                                },
                                enabled = !state.localBusy,
                                modifier = Modifier.testTag("plans-create-btn")
                            )
                        }
                        "history" -> {
                            AtlasIconButton(AtlasSymbol.Undo, "撤销最近操作", { vm.undo() }, enabled = !state.localBusy && state.canUndo)
                            AtlasIconButton(AtlasSymbol.Redo, "恢复最近撤销", { vm.undo(true) }, enabled = !state.localBusy && state.canRedo)
                            AtlasIconButton(AtlasSymbol.Plus, "新增记录", { startRecord() }, enabled = !state.localBusy)
                        }
                        "reminders" -> AtlasIconButton(AtlasSymbol.Plus, "新建提醒", { reminderDialog = "" }, enabled = !state.localBusy)
                        "analytics" -> {
                            PageActions(
                                quickActions, { quickActions = it }, state.localBusy, label = "分析工具",
                                actions = listOf(
                                    "让 AI 解读当前视图" to {
                                        if (!state.busy) askAiAboutCurrentView(buildAnalyticsAiPrompt(analyticsContext))
                                    },
                                    "新建指标" to { formError = ""; metricCreation = MetricCreation.ONLY },
                                    "相关性分析" to { analyticsListState.requestScrollToItem(0); correlationDialog = true },
                                    "余额" to { analyticsListState.requestScrollToItem(0); financeDialog = "balance" },
                                    "转账" to { analyticsListState.requestScrollToItem(0); financeDialog = "transfer" }
                                ),
                                dividerAt = 1
                            )
                        }
                        "spaces" -> {
                            val chartLayout = selected?.let(analysisLayout::get)
                            val pinned = chartLayout != null && chartLayout.optInt("hidden") == 0
                            val spaceActions = buildList {
                                chosen?.let { item ->
                                    add("管理当前对象" to { edit = item })
                                    if (analysisComponents(item).isNotEmpty()) {
                                        add((if (pinned) "从分析隐藏" else "固定到分析") to {
                                            val next = (state.analysisLayout.maxOfOrNull { it.optInt("position") } ?: -1) + 1
                                            setChartLayout(item.s("id"), chartLayout?.optInt("position") ?: next, pinned)
                                        })
                                    }
                                }
                            }
                            if (spaceActions.isNotEmpty()) {
                                PageActions(quickActions, { quickActions = it }, state.localBusy, label = "空间操作", actions = spaceActions)
                            }
                        }
                    }
                }
            },
            bottomBar = {
                Column(Modifier.fillMaxWidth().imePadding()) {
                    if (page == "workspace") {
                        val reviewing = state.pending?.has("steps") == true
                        val reviewImages = reviewing && state.pending?.optBoolean("imageImport") == true
                        val hasComposer = !reviewing || reviewImages
                        if (hasComposer) Box(
                            Modifier.fillMaxWidth()
                                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                Modifier.widthIn(max = AtlasPageWidth).fillMaxWidth()
                                    .padding(horizontal = AtlasPageInset, vertical = 8.dp)
                            ) {
                                val replying = state.pending?.has("question") == true
                                if (reviewing) {
                                    if (state.pendingImages.isNotEmpty()) Card(Modifier.fillMaxWidth()) {
                                        ComposerAttachments(state.pendingImages, Modifier.fillMaxWidth().padding(7.dp))
                                    }
                                } else {
                                    val quick = state.quickMetricId.isNotBlank() && !replying && state.images.isEmpty() && state.attachments.isEmpty()
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (state.quickConfig.enabled && quickChoices.isNotEmpty() && !quick && !state.busy && !keyboard && state.draft.isBlank()) {
                                            HomeQuickMetrics(
                                                quickChoices,
                                                vm::startQuickRecord,
                                                onMore = { quickPicker = true },
                                                onManage = { quickConfigOpen = true },
                                                maxVisible = if (state.quickConfig.customized) quickChoices.size.coerceAtLeast(1) else 3
                                            )
                                        }
                                        HomeComposer(state, focusComposer,
                                            if (quick) vm::saveQuickDraft else if (replying) vm::saveReply else vm::saveDraft,
                                            onImage, vm::removeImage,
                                            onSendImages = { useDraft -> hideKeyboard(); vm.submitAttachments(useDraft) },
                                            onStopImage = vm::stopImageProcessing, onStopRequest = vm::stopRequest,
                                            onCloseQuickRecord = { hideKeyboard(); vm.closeQuickRecord() },
                                            onQuickFieldDraft = vm::saveQuickFieldDraft,
                                            quickAccountOptions = activeAccountNames,
                                            onQuickAccount = vm::saveQuickAccount,
                                            onTakePhoto = onTakePhoto,
                                            onPickFiles = onPickFiles,
                                            onRemoveAttachment = vm::removeAttachment,
                                            onPreviewImage = { previewImage = it }) {
                                            hideKeyboard()
                                            when {
                                                quick -> vm.submitQuickRecord()
                                                replying -> vm.submitReply()
                                                state.images.isNotEmpty() || state.attachments.isNotEmpty() ->
                                                    vm.submitAttachments(useDraft = state.draft.isNotBlank())
                                                else -> vm.submit(state.draft)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (!keyboard) AtlasNavigation(currentTab) { id ->
                        hideKeyboard()
                        if (id == "analytics") showOverview() else page = id
                        selected = null
                        settingsPanel = ""
                        analyzedEvent = null
                        sourceRequest = null
                        aiOpenedFromQuestion = false
                        quickActions = false
                    }
                }
            }
        ) { padding ->
            Box(
                Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
                contentAlignment = Alignment.TopCenter
            ) {
                LazyColumn(
                    Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .widthIn(max = AtlasPageWidth)
                        .fillMaxSize()
                        .graphicsLayer {
                            val p = pageEntrance.value.coerceIn(0f, 1f)
                            if (p < 0.999f) {
                                alpha = 0.65f + 0.35f * p
                                translationY = (1f - p) * 6.dp.toPx()
                            }
                        }
                        .testTag("atlas-list"),
                    state = listState,
                    contentPadding = PaddingValues(start = AtlasPageInset, end = AtlasPageInset,
                        top = 12.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(
                        when { page == "history" -> 0.dp; state.compact -> 10.dp; else -> 16.dp }
                    )
                ) {
            when(page) {
                "workspace" -> {
                    val reviewing = state.pending?.has("steps") == true
                    val asking = state.pending?.has("question") == true
                    val lastTurn = state.homeTurns.lastOrNull()
                    val shownInConversation = lastTurn != null && lastTurn.result === state.result
                    val hasRenderableResult = state.result?.let { r ->
                        if (r.s("answer").isNotBlank()) true
                        else {
                            val st = r.optJSONObject("steps")
                            st != null && st.keys().asSequence().mapNotNull(st::optJSONObject).any { item ->
                                item.has("savedEvent") || item.has("facts") || item.has("items") ||
                                    item.has("rows") || item.has("value") || item.has("r") ||
                                    item.has("workspaceFileId") || item.has("fileId") ||
                                    item.has("balance") || item.has("accounts") ||
                                    item.has("transferAmount") || item.has("reminders") ||
                                    item.optBoolean("createdView") || item.optBoolean("createdObject") ||
                                    (item.optJSONArray("touchedRecordIds")?.length() ?: 0) > 0
                            }
                        }
                    } == true
                    val showDawnWelcome = state.homeTurns.isEmpty() && state.homeRequest == null &&
                        state.pending == null && !hasRenderableResult && state.error.isBlank() &&
                        state.draft.isBlank() && state.reply.isBlank() &&
                        state.images.isEmpty() && state.attachments.isEmpty() &&
                        state.quickMetricId.isBlank() && !state.busy && !keyboard
                    if (showDawnWelcome && !chatSearchOpen) item("home-dawn-welcome") {
                        HomeDawnWelcome(compact = state.compact)
                    }
                    if (chatSearchOpen) item("home-chat-search") {
                        val colors = MaterialTheme.colorScheme
                        OutlinedCard(Modifier.fillMaxWidth().testTag("home-chat-search-card")) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = chatSearchQuery,
                                    onValueChange = { chatSearchQuery = it },
                                    label = { Text("搜索历史对话与结论") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth().testTag("home-chat-search-input"),
                                    trailingIcon = {
                                        if (chatSearchQuery.isNotBlank()) {
                                            AtlasIconButton(AtlasSymbol.Close, "清空搜索词", { chatSearchQuery = "" })
                                        }
                                    }
                                )
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    FilterChip(
                                        selected = chatStarredOnly,
                                        onClick = { chatStarredOnly = !chatStarredOnly },
                                        label = { Text("仅看星标收藏") },
                                        leadingIcon = { AtlasGlyph(AtlasSymbol.Star, colors.primary, size = 15.dp, accentFill = chatStarredOnly) },
                                        modifier = Modifier.testTag("home-chat-starred-filter")
                                    )
                                    Spacer(Modifier.weight(1f))
                                    TextButton(onClick = {
                                        chatSearchOpen = false
                                        chatSearchQuery = ""
                                        chatStarredOnly = false
                                    }) { Text("收起") }
                                }
                            }
                        }
                    }
                    val activeTurns = chatSearchResults ?: state.homeTurns
                    if (chatSearchResults != null && activeTurns.isEmpty()) item("home-chat-search-empty") {
                        AtlasEmptyState(
                            if (chatStarredOnly && chatSearchQuery.isBlank()) "还没有星标收藏的对话" else "没有匹配的对话记录",
                            "点击任意对话旁的四芒星即可收藏重要结论，方便随时回看。",
                            AtlasSymbol.Star
                        )
                    }
                    if (chatSearchResults == null && state.earlierTurns != null) item("earlier-conversation") {
                        TextButton(onClick = { vm.loadEarlierConversation() }, enabled = !state.busy) { Text("查看更早对话") }
                    }
                    items(activeTurns, key = { it.request.id }) { turn ->
                        val isLatestTurn = turn === lastTurn
                        val hasMutations = remember(turn.result) {
                            turn.result.optJSONObject("steps")?.let { steps ->
                                steps.keys().asSequence().mapNotNull(steps::optJSONObject).any {
                                    it.has("eventId") || it.has("savedEvent") || it.has("deletedEventId") ||
                                        it.has("transferAmount") || it.has("key") || it.has("title") ||
                                        it.has("activity") || it.optBoolean("deduplicatedViews") ||
                                        it.optBoolean("quickRecordUpdated") || it.optBoolean("layoutUpdated") ||
                                        it.optBoolean("updatedObject") || it.optBoolean("createdView") ||
                                        it.optBoolean("createdObject") || it.optBoolean("workflowSaved") ||
                                        it.has("workflowTitle") || it.s("message").isNotBlank() ||
                                        (it.optJSONArray("touchedRecordIds")?.length() ?: 0) > 0
                                }
                            } == true
                        }
                        val canQuickUndo = isLatestTurn && !state.busy && state.pending == null &&
                            hasMutations && state.canUndo && !state.status.startsWith("已撤销")
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            HomeRequestMessages(
                                request = turn.request,
                                onPreviewImage = { previewImage = it },
                                onCopyMessage = { vm.reportNotice("已复制到剪贴板") },
                                onEditResend = { rawText ->
                                    vm.saveDraft(rawText)
                                    scope.launch { focusComposer.requestFocus() }
                                },
                                starred = turn.starred,
                                onToggleStar = { vm.toggleTurnStar(turn.request.id) },
                                onDeleteTurn = if (!state.busy) ({ vm.deleteTurn(turn.request.id) }) else null
                            )
                            val hasNaturalAnswer = turn.result.s("answer").isNotBlank()
                            val isStoppedTurn = turn.message == "已停止"
                            val hasImageWarning = turn.message.contains("无法读取") || turn.message.contains("注：")
                            if (turn.message.isNotBlank() && (!hasNaturalAnswer || hasImageWarning)) {
                                val displayMsg = if (hasNaturalAnswer && hasImageWarning) {
                                    turn.message.substringAfter("注：", turn.message).trim()
                                } else turn.message
                                HomeFeedback(
                                    displayMsg,
                                    error = false,
                                    busy = false,
                                    onUndo = if (canQuickUndo && !hasNaturalAnswer) ({ vm.undo() }) else null,
                                    actionLabel = if (isStoppedTurn && !state.busy && state.pending == null && turn.request.input.isNotBlank()) "重发" else null,
                                    onAction = if (isStoppedTurn && !state.busy && state.pending == null && turn.request.input.isNotBlank()) ({
                                        hideKeyboard()
                                        vm.submit(turn.request.input)
                                    }) else null
                                )
                            }
                            ExecutionResults(turn.result, objects, onOpen = { open(it) },
                                onFact = { row -> if (row.isTimelineNote()) editTimelineRow(row) else editById(row.s("id")) },
                                onRetry = { vm.execute(it, true) }, onFactId = { editById(it) },
                                onAnalyze = ::showEventAnalysis, onReminders = ::openReminders,
                                onMetricAnalysis = ::showRecordAnalysis, onOpenRecords = ::showAnalysisRecords,
                                store = vm.store, revision = state.revision,
                                onPreviewImage = { previewImage = it },
                                onSaveInsight = vm::saveLiveInsight,
                                inlineSaveInsight = false,
                                onOpenReport = { fid, fname -> activeReportId = fid; activeReportName = fname },
                                onOpenAiSettings = ::openAiSettingsFromChat)
                            val answerText = turn.result.s("answer").trim()
                            val savableInsight = remember(turn.result, objects) {
                                extractSavableInsightCandidate(turn.result, objects)
                            }
                            val canRetryTurn = isLatestTurn && !state.busy && state.pending == null &&
                                turn.request.input.isNotBlank() && turn.request.images.isEmpty() && turn.request.attachments.isEmpty()
                            if (hasNaturalAnswer || savableInsight != null || turn.starred) {
                                val barColors = MaterialTheme.colorScheme
                                Row(
                                    Modifier.fillMaxWidth().padding(top = 2.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    TextButton(
                                        onClick = { vm.toggleTurnStar(turn.request.id) },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.heightIn(min = 32.dp).testTag("turn-star-${turn.request.id}"),
                                        colors = ButtonDefaults.textButtonColors(
                                            contentColor = if (turn.starred) barColors.primary else barColors.onSurfaceVariant
                                        )
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            AtlasGlyph(
                                                symbol = AtlasSymbol.Star,
                                                tint = if (turn.starred) barColors.primary else barColors.onSurfaceVariant,
                                                size = 13.dp,
                                                accentFill = turn.starred
                                            )
                                            if (turn.starred) {
                                                AtlasStarBurstCelebration(triggerKey = turn.request.id, size = 24.dp)
                                            }
                                        }
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            if (turn.starred) "已收藏" else "收藏",
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                    savableInsight?.let { (suggestedTitle, savableReq) ->
                                        SaveInsightTextAction(suggestedTitle = suggestedTitle) { finalTitle ->
                                            vm.saveLiveInsight(finalTitle, savableReq)
                                        }
                                    }
                                    if (hasNaturalAnswer) {
                                        TextButton(
                                            onClick = {
                                                clipboard.setText(AnnotatedString(answerText))
                                                vm.reportNotice("已复制回复")
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            modifier = Modifier.heightIn(min = 32.dp).testTag("turn-copy-${turn.request.id}"),
                                            colors = ButtonDefaults.textButtonColors(contentColor = barColors.onSurfaceVariant)
                                        ) {
                                            AtlasGlyph(AtlasSymbol.Copy, barColors.onSurfaceVariant, size = 13.dp)
                                            Spacer(Modifier.width(4.dp))
                                            Text("复制", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    if (canRetryTurn && hasNaturalAnswer) {
                                        TextButton(
                                            onClick = {
                                                hideKeyboard()
                                                vm.submit(turn.request.input)
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            modifier = Modifier.heightIn(min = 32.dp).testTag("turn-retry-${turn.request.id}"),
                                            colors = ButtonDefaults.textButtonColors(contentColor = barColors.onSurfaceVariant)
                                        ) {
                                            AtlasGlyph(AtlasSymbol.Refresh, barColors.onSurfaceVariant, size = 13.dp)
                                            Spacer(Modifier.width(4.dp))
                                            Text("重试", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    if (hasNaturalAnswer && canQuickUndo) {
                                        TextButton(
                                            onClick = { vm.undo() },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            modifier = Modifier.heightIn(min = 32.dp),
                                            colors = ButtonDefaults.textButtonColors(contentColor = barColors.onSurfaceVariant)
                                        ) {
                                            AtlasGlyph(AtlasSymbol.Undo, barColors.onSurfaceVariant, size = 13.dp)
                                            Spacer(Modifier.width(4.dp))
                                            Text("撤销", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    state.homeRequest?.let { request ->
                        item("request-${request.id}") {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                HomeRequestMessages(request, onPreviewImage = { previewImage = it })
                            }
                        }
                    }
                    val showLiveThinking = state.aiBusy && (
                        state.liveReasoning.isNotBlank() || state.liveAnswer.isNotBlank() ||
                            state.status.contains("思考") || state.status.contains("整理思路")
                        )
                    if (showLiveThinking) {
                        if (state.liveReasoning.isNotBlank() || state.status.contains("思考") || state.status.contains("整理思路")) {
                            item("home-live-thinking") {
                                LiveThinkingPanel(
                                    reasoning = state.liveReasoning,
                                    stage = state.status,
                                    thinkingDone = state.liveAnswer.isNotBlank()
                                )
                            }
                        }
                        if (state.liveAnswer.isNotBlank()) {
                            item("home-live-answer") {
                                LiveStreamingAnswerBlock(text = state.liveAnswer)
                            }
                        }
                    } else if (state.status.isNotBlank() && (state.busy || !reviewing && !asking) && !showDawnWelcome) {
                        val coveredByLastTurn = shownInConversation && !state.busy && state.error.isBlank() &&
                            (lastTurn?.message == state.status || lastTurn?.result?.s("answer")?.isNotBlank() == true)
                        if (!coveredByLastTurn) {
                            item("home-feedback") { HomeFeedback(state.status, state.error.isNotBlank(), state.busy) }
                        }
                    }
                    state.pending?.let { pending -> item("current-task") {
                        if(pending.has("question")) ClarificationCard(pending,state.busy,showOriginal=state.homeRequest==null,
                            onReply={ hideKeyboard();vm.submitReply(it) },
                            onChoose={ hideKeyboard();vm.execute(it,true,fromPending=true) },
                            onRetry={ hideKeyboard();vm.retryInput() },
                            onSettings={
                                hideKeyboard()
                                aiOpenedFromQuestion = true
                                page = "settings"
                                settingsPanel = "ai"
                            },
                            onCancel={ hideKeyboard();vm.clearPending() })
                        else PlanPreview(pending,objects=objects,busy=state.busy,error=state.error,onConfirm={
                            hideKeyboard()
                            vm.execute(it,true,fromPending=true)
                        },onCancel={ hideKeyboard(); vm.clearPending() },
                            sourceImages = state.pendingImages.map { it.localPath ?: it.uri },
                            onPreviewImage = { previewImage = it })
                    } }
                    val readPictures = state.pendingImages
                    if (readPictures.any { !it.reading?.text.isNullOrBlank() }) item("image-text") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { showImageText = !showImageText }) {
                                Text(if (showImageText) "收起图片文字" else "查看图片文字")
                            }
                            if (showImageText) SelectionContainer {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    readPictures.forEachIndexed { index, photo ->
                                        photo.reading?.text?.takeIf(String::isNotBlank)?.let { source ->
                                            Text("第 ${index + 1} 张", style = MaterialTheme.typography.labelMedium)
                                            Text(source, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    state.result?.takeUnless { shownInConversation || reviewing || asking }?.let { result ->
                        item("latest-result") {
                            ExecutionResults(result, objects, onOpen = { open(it) },
                                onFact = { row -> if (row.isTimelineNote()) editTimelineRow(row) else editById(row.s("id")) },
                                onRetry = { vm.execute(it, true, fromPending = state.homeRequest != null) },
                                onFactId = { editById(it) }, onAnalyze = ::showEventAnalysis, onReminders = ::openReminders,
                                onMetricAnalysis = ::showRecordAnalysis, onOpenRecords = ::showAnalysisRecords,
                                store = vm.store, revision = state.revision,
                                onPreviewImage = { previewImage = it },
                                onSaveInsight = vm::saveLiveInsight,
                                inlineSaveInsight = true,
                                onOpenReport = { fid, fname -> activeReportId = fid; activeReportName = fname },
                                onOpenAiSettings = ::openAiSettingsFromChat)
                        }
                    }
                }
                "spaces" -> {
                    if(chosen?.s("type")=="METRIC") {
                        item{MetricPanel(chosen,vm,state.revision,onRecord={record=chosen},showHeading=false,onOpenRecords=::showAnalysisRecords)}
                    } else if(chosen?.s("type")=="VIEW") {
                        val c=JSONObject(chosen.s("config"))
                        if(c.s("component")=="chart" && c.s("chart")=="list") item{
                            val history=obj("component" to "history","title" to chosen.s("title"),"metricId" to c.s("metricId"))
                            DynamicScreen(obj("components" to JSONArray().put(history)),state,vm,onRecord={record=it},onOpen={open(it)},onFact={editingFact=it})
                        }
                        else if(c.s("component")=="chart") item{val metric=resolvedObject(c.s("metricId"),state,vm);if(metric!=null)MetricPanel(metric,vm,state.revision,onRecord={record=metric},chartType=c.s("chart","line"),onOpenRecords=::showAnalysisRecords)}
                        else if(c.s("component")=="report") item{ReportPanel(c,state,vm)}
                        else if(c.s("component")=="schema") item{DynamicScreen(c,state,vm,onRecord={record=it},onOpen={open(it)},onFact={editingFact=it},onOpenRecords=::showAnalysisRecords)}
                    }
                    item("space-controls") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(spaceSearch, { spaceSearch = it; spaceOffset = 0 },
                                label = { Text("搜索对象") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                            Row(
                                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FilterChip(selected = archived, onClick = { archived = !archived; spaceOffset = 0 },
                                    label = { Text("已归档") })
                                Spacer(Modifier.weight(1f))
                                AtlasIconButton(AtlasSymbol.Plus, "新建对象", { create = true }, enabled = !state.localBusy)
                            }
                        }
                    }
                    val children=spaceRows
                    items(children,key={it.s("id")}){o->ObjectCard(o,onOpen={open(o.s("id"))},onEdit={edit=o})}
                    items(linked,key={"linked-${it.s("id")}"}){o->ObjectCard(o,onOpen={open(o.s("id"))},onEdit={edit=o})}
                    if (spaceOffset > 0 || children.size == 100) item("space-pages") {
                        ActionRow {
                            if (spaceOffset > 0) TextButton(onClick = { spaceOffset = (spaceOffset - 100).coerceAtLeast(0) }) { Text("上一页") }
                            if (children.size == 100) TextButton(onClick = { spaceOffset += 100 }) { Text("下一页") }
                        }
                    }
                    if (children.isEmpty() && linked.isEmpty() && chosen?.s("type") !in setOf("METRIC", "VIEW")) {
                        item("space-empty") {
                            AtlasEmptyState("暂无内容",
                                if (spaceSearch.isNotBlank() || archived) "可以调整搜索或查看未归档对象。" else "点加号添加项目或指标。",
                                AtlasSymbol.Folder)
                        }
                    }
                }
                "plans" -> planModeItems(
                    workspace = state.planWorkspace,
                    metrics = state.objects,
                    reminders = state.reminders,
                    subTab = planSubTab,
                    onSubTabChange = { planSubTab = it },
                    expandedPlanId = expandedPlanId,
                    onExpandPlan = { expandedPlanId = it },
                    celebratingPlanId = celebratingPlanId,
                    onTogglePlan = { pid ->
                        vm.toggleOrAdvancePlan(pid) { celebrated ->
                            celebratingPlanId = celebrated
                        }
                    },
                    onVerifyPlanWithPhoto = onVerifyPlanWithPhoto,
                    onFailPlan = { pid -> vm.markPlanFailed(pid) },
                    onMakeupFailed = { pid, pk ->
                        vm.makeupFailedPlan(pid, pk)
                        celebratingPlanId = pid
                    },
                    onExcuseFailed = { pid, pk -> vm.excuseFailedPlan(pid, pk) },
                    onFreezePlan = { pid, until -> vm.setPlanFrozenUntil(pid, until) },
                    onSetGlobalVacation = { until -> vm.setGlobalVacationUntil(until) },
                    onDismissCatchUp = { vm.dismissPlanCatchUpSummary() },
                    onEditPlan = { p -> editingPlan = p },
                    onToggleEnabled = { p, en -> vm.savePlan(p.copy(enabled = en)) },
                    onDeletePlan = { pid ->
                        if (expandedPlanId == pid) expandedPlanId = null
                        vm.deletePlan(pid)
                    },
                    onCreatePlan = { creatingPlan = true },
                    onCreateQuickTemplate = { title, kind, weeklyTarget, reward, penalty ->
                        vm.savePlan(
                            AtlasPlan(
                                id = uid(),
                                title = title,
                                kind = kind,
                                targetDate = LocalDate.now().toString(),
                                weeklyTarget = weeklyTarget,
                                rewardPoints = reward,
                                penaltyPoints = penalty
                            )
                        )
                    },
                    onCreateReward = { creatingReward = true },
                    onRedeemReward = { rid -> vm.redeemStarlightReward(rid) },
                    onDeleteReward = { rid -> vm.deleteStarlightReward(rid) },
                    busy = state.localBusy
                )
                "history" -> timelineItems(vm,state,onFact={editingFact=it},onEvent={editingEvent=it},
                    onRecord={ startRecord() }, expandedId=expandedEvent,
                    onExpand={ expandedEvent = it }, onAnalyze=::showEventAnalysis, onAdd={ startRecord(it) },
                    onDeleteFact={ fact ->
                        saveForm(vm.action("atlas.deleteRecord", obj("id" to fact.s("id")), "删除记录")) {
                            if (expandedEvent == fact.s("event_id")) expandedEvent = null
                        }
                    },
                    onDeleteEvent={ eventId, scope ->
                        saveForm(vm.action("atlas.deleteEvent", obj("id" to eventId, "scope" to scope), "删除事件")) {
                            if (expandedEvent == eventId) expandedEvent = null
                        }
                    },
                    onPreviewImage = { previewImage = it },
                    onUpdateMediaCaption = { eventId, slot, caption ->
                        saveForm(vm.action("atlas.updateEventMedia", obj("eventId" to eventId, "slotIndex" to slot, "caption" to caption), "补充照片说明")) {}
                    },
                    photoWallMode = photoWallMode,
                    onTogglePhotoWall = { photoWallMode = it },
                    photoWallEntries = photoWallEntries,
                    onFocusPhoto = { focusedPhoto = it })
                "event-analysis" -> analyzedEvent?.let { id ->
                    item("event-analysis-$id") {
                        EventAnalysis(vm, id, state.revision, onEdit = ::editTimelineRow, onAdd = { startRecord(it) },
                            onOpenRecords = ::showAnalysisRecords)
                    }
                }
                "analysis-records" -> sourceRequest?.let { request ->
                    analysisRecordItems(request, sourcePage, sourceOffset, state.busy,
                        onPage = { offset ->
                            sourceOffset = offset
                            sourceListState.requestScrollToItem(0)
                        },
                        onEdit = { row -> if (row.isTimelineNote()) editTimelineRow(row) else editById(row.s("id")) }
                    )
                }
                "reminders" -> reminderItems(
                    state, onPermission = onReminderPermission,
                    onEdit = { reminderDialog = it.s("id") },
                    onToggle = { item, enable -> vm.action("reminder.toggle", obj("id" to item.s("id"), "enabled" to enable), "更新提醒") },
                    onCreate = { reminderDialog = "" }
                )
                "analytics" -> {
                    val analyticsResult = state.result?.takeIf { result ->
                        result.optJSONObject("steps")?.let { steps ->
                            steps.keys().asSequence().mapNotNull(steps::optJSONObject).any {
                                it.has("pearson") || it.optBoolean("balanceProjection") || it.has("transferAmount")
                            }
                        } == true
                    }
                    if (analyticsResult != null) item("analysis-result") {
                        ExecutionResults(analyticsResult, objects, onOpen={open(it)},onFact={editingFact=it},
                            onRetry={vm.execute(it,true)},onFactId={editById(it)},
                            store = vm.store, revision = state.revision)
                    }
                    item("analysis") {
                        Analytics(vm, state, onRecord = { record = it }, focus = metricAnalysisFocus,
                            onOpenRecords = ::showAnalysisRecords,
                            onPinFirstView = { id ->
                                val top = state.analysisLayout.minOfOrNull { it.optInt("position") } ?: 0
                                setChartLayout(id, top - 1, false)
                            },
                            onHideView = { view ->
                                val id = view.s("id")
                                setChartLayout(id, analysisLayout[id]?.optInt("position") ?: 0, true)
                            },
                            onFact = { row -> if (row.isTimelineNote()) editTimelineRow(row) else editingFact = row },
                            onPreviewImage = { previewImage = it },
                            onContextChange = { analyticsContext = it },
                            onViewChanged = { analyticsListState.requestScrollToItem(0) })
                    }
                    if (state.timers.isNotEmpty()) item("timer-heading") { AtlasSectionTitle("计时") }
                    items(state.timers,key={it.s("id")}){TimerCard(it,objects,vm,onFocus={focusTimerId=it.s("id")})}
                }
                "settings" -> {
                    if(!settingsSubpage) item("space-entry") {
                        val aiSummary = remember(state.revision, page, settingsPanel) { vm.settings.aiSummaryLabel() }
                        SettingsHome(state, allQuickChoices = allQuickChoices,
                            excludedAutoQuickIds = balanceMetricIds,
                            aiSummary = aiSummary,
                            updater = vm.updater,
                            onSpace={selected=null;spaceSearch="";spaceOffset=0;archived=false;spaceReturn="settings";page="spaces"},
                            onPanelChange={ if (it == "reminders") openReminders() else settingsPanel=it })
                    }
                    if(settingsSubpage) item("settings-panel"){SettingsPanel(vm=vm,panel=settingsPanel,
                        onAiSaved=if(aiOpenedFromQuestion) ::closeSettingsPanel else null,
                        allQuickChoices = allQuickChoices,
                        excludedAutoQuickIds = balanceMetricIds,
                        activeAccountNames = activeAccountNames,
                        onExport=onExport,onExportArchive=onExportArchive,onCsv=onCsv,onErrors=onErrors,onRestore={restoreConfirm=true},
                        onNewWorkflow={},onOpenRecords=::showAnalysisRecords,
                        onOpenReport={ fid, fname -> activeReportId = fid; activeReportName = fname })}
                }
            }
                }
                val showScrollBottom = page == "workspace" && !isWorkspaceNearBottom &&
                    state.homeTurns.isNotEmpty() && !keyboard
                AnimatedVisibility(
                    visible = showScrollBottom,
                    enter = fadeIn() + scaleIn(initialScale = 0.85f),
                    exit = fadeOut() + scaleOut(targetScale = 0.85f),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .padding(end = 18.dp, bottom = 12.dp)
                ) {
                    val colors = MaterialTheme.colorScheme
                    val tokens = LocalAtlasTokens.current
                    Surface(
                        onClick = {
                            wasWorkspaceAtBottom = true
                            scope.launch { scrollWorkspaceToBottom(animate = true) }
                        },
                        shape = CircleShape,
                        color = colors.surface.copy(alpha = 0.92f),
                        shadowElevation = if (tokens.dark) 0.dp else 4.dp,
                        border = BorderStroke(1.dp, tokens.controlBorder),
                        modifier = Modifier.size(40.dp).testTag("chat-scroll-bottom")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            AtlasGlyph(AtlasSymbol.Down, colors.primary, size = 18.dp, contentDescription = "回到底部")
                        }
                    }
                }
            }
        }
        activeReportId?.let { reportId ->
            WorkspaceReportFullScreen(
                store = vm.store,
                fileId = reportId,
                fallbackName = activeReportName,
                epoch = state.datasetEpoch,
                onClose = { activeReportId = null },
                onOpenRecords = ::showAnalysisRecords,
                onDelete = {
                    vm.action("atlas.deleteFile", obj("id" to reportId), "删除文件")
                }
            )
        }
        focusTimerId?.let { tid ->
            val targetTimer = state.timers.firstOrNull { it.s("id") == tid }
            if (targetTimer != null) {
                val timerTitle = objects.firstOrNull { it.s("id") == targetTimer.s("metric_id") }?.s("title") ?: "活动"
                FocusTimerFullScreen(
                    timer = targetTimer,
                    title = timerTitle,
                    vm = vm,
                    onClose = { focusTimerId = null }
                )
            } else {
                LaunchedEffect(tid) { focusTimerId = null }
            }
        }
    }
    financeDialog?.let{mode->FinanceDialog(objects,balance=mode=="balance",onDismiss={financeDialog=null},onExecute={id,args->vm.action(id,args,if(mode=="balance") "计算余额" else "转账");financeDialog=null})}
    if(correlationDialog)CorrelationDialog(objects,onDismiss={correlationDialog=false},onExecute={vm.action("atlas.correlation",it,"相关性分析");correlationDialog=false})
    reminderDialog?.let { id ->
        val editing = state.reminders.firstOrNull { it.s("id") == id }
        ReminderDialog(editing, state.localBusy, onDismiss = { reminderDialog = null; formError = "" },
            onSave = { args ->
                formError = ""
                val job = vm.action("reminder.save", args, "保存提醒", confirmed = true)
                scope.launch {
                    job.join()
                    val latestErr = vm.ui.value.error
                    if (latestErr.isBlank()) reminderDialog = null else formError = latestErr
                }
            },
            onDelete = { reminderId ->
                formError = ""
                val job = vm.action("reminder.delete", obj("id" to reminderId), "删除提醒", confirmed = true)
                scope.launch { job.join(); if (vm.ui.value.error.isBlank()) reminderDialog = null }
            },
            metrics = objects,
            saveError = formError
        )
    }
    if (clearChat) AlertDialog(
        onDismissRequest = { clearChat = false },
        title = { Text("开启新对话") },
        text = { Text("立即切换到干净的新对话。系统会在后台静默把当前对话脉络交接给新对话（不显示在界面与文件里）；如需完全不保留上下文，可选择彻底清空。") },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { clearChat = false; vm.clearConversation() }) { Text("彻底清空") }
                Button(onClick = { clearChat = false; vm.startNewConversation() }) { Text("开启新对话") }
            }
        },
        dismissButton = { TextButton(onClick = { clearChat = false }) { Text("取消") } }
    )
    if (quickPicker) ChoiceDialog(
        "快捷记录",
        allQuickChoices,
        state.quickMetricId,
        onDismiss = { quickPicker = false },
        secondaryAction = "管理快捷项" to {
            quickPicker = false
            quickConfigOpen = true
        }
    ) { id ->
        quickPicker = false
        vm.startQuickRecord(id)
    }
    if (quickConfigOpen) QuickRecordDialog(
        config = state.quickConfig,
        allAvailable = allQuickChoices,
        excludedAutoIds = balanceMetricIds,
        onToggleEnabled = vm::setQuickRecordEnabled,
        onSaveSelected = vm::saveQuickRecordSelection,
        onResetRecommended = vm::resetQuickRecordSelection,
        onDismiss = { quickConfigOpen = false }
    )
    previewImage?.let { img -> ImagePreviewDialog(img) { previewImage = null } }
    focusedPhoto?.let { photo ->
        PhotoWallDetailDialog(
            photo = photo,
            onDismiss = { focusedPhoto = null },
            onOpenEvent = { eid ->
                photoWallMode = false
                expandedEvent = eid
            },
            onPreviewImage = { previewImage = it }
        )
    }
    if (recordPicker) {
        val metrics = remember(objects) { objects.filter { it.s("type") == "METRIC" && it.optInt("archived")==0 } }
        ChoiceDialog(if (linkedRecordEvent == null) "新增记录" else "添加关联记录",
            metrics.map { it.s("id") to it.s("title") }, "",
            onDismiss = { recordPicker = false; linkedRecordEvent = null },
            addAction = { recordPicker = false; metricCreation = MetricCreation.WITH_RECORD }) { id ->
            record = metrics.firstOrNull { it.s("id") == id }
            recordPicker = false
        }
    }
    metricCreation?.let { creation ->
        ObjectDialog(parent = null, objects = objects, metricOnly = true,
            firstRecord = creation == MetricCreation.WITH_RECORD, busy = state.localBusy, saveError = formError,
            onDismiss = {
                metricCreation = null
                formError = ""
                if (creation == MetricCreation.WITH_RECORD) recordPicker = true
            },
            onSave = { type, title, config ->
                if (creation == MetricCreation.WITH_RECORD) {
                    newRecordMetric = obj("id" to uid(), "title" to title, "config" to config.toString())
                    metricCreation = null
                } else {
                    saveForm(vm.action("atlas.createObject", obj("type" to type, "title" to title, "config" to config), "新建$title")) {
                        metricCreation = null
                    }
                }
            })
    }
    val eventToEdit = editingEvent
    if (eventDialog || eventToEdit != null) TextEventDialog(
        initial = eventToEdit, busy = state.localBusy, saveError = formError,
        onDismiss = { eventDialog = false; editingEvent = null; formError = "" },
        onSave = { text, date ->
            val args = obj("text" to text, "date" to date)
            val job = if (eventToEdit == null) vm.action("atlas.createEvent", args, "记录事件")
                else vm.action("atlas.editEvent", args.put("id", eventToEdit.s("id")), "修改事件")
            saveForm(job) { eventDialog = false; editingEvent = null }
        },
        onDelete = eventToEdit?.let { target ->
            {
                saveForm(vm.action("atlas.deleteEvent", obj("id" to target.s("id"), "scope" to "noteOnly"), "删除文字记录")) {
                    eventDialog = false
                    editingEvent = null
                }
            }
        }
    )
    if(create) ObjectDialog(parent=selected,objects=objects,onDismiss={create=false},onSave={type,title,config->vm.action("atlas.createObject",obj("type" to type,"title" to title,"parentId" to selected,"config" to config),"创建$title");create=false})
    edit?.let{o->ManageDialog(o,objects,vm,onDismiss={edit=null})}
    (newRecordMetric ?: record)?.let { m ->
        val linkedId = linkedRecordEvent
        val events by produceState<List<JSONObject>>(emptyList(), m.s("id"), linkedId) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (linkedId != null) listOfNotNull(vm.store.one("atlas_events", linkedId)?.takeIf { it.optInt("deleted") == 0 })
                else vm.store.query("""
                    SELECT id, raw_input, local_date FROM atlas_events
                    WHERE deleted = 0 AND raw_input != '' ORDER BY local_date DESC, id DESC LIMIT 50
                """.trimIndent())
            }
        }
        val linkedDate = if (linkedId == null) "" else events.firstOrNull()?.s("local_date").orEmpty()
        RecordDialog(m, events = events, pinnedEventId = linkedId, initialDate = linkedDate,
            busy = state.localBusy, saveError = formError,
            accountChoices = activeAccountNames, defaultAccount = state.defaultAccountName,
            onDismiss = { record = null; newRecordMetric = null; linkedRecordEvent = null; formError = "" },
            onSave = { args ->
                val title = "记录${m.s("title")}"
                val job = if (newRecordMetric == null) vm.action("atlas.record", args, title)
                else vm.execute(obj("requestId" to m.s("id"), "title" to title, "rawInput" to title,
                    "steps" to JSONArray()
                        .put(obj("stepId" to "metric", "actionId" to "atlas.createObject",
                            "args" to obj("type" to "METRIC", "title" to m.s("title"),
                                "config" to JSONObject(m.s("config")))))
                        .put(obj("stepId" to "record", "actionId" to "atlas.record",
                            "args" to args.put("metricId", obj("\$ref" to "metric.id"))))), confirmed = true)
                saveForm(job) {
                    record = null
                    newRecordMetric = null
                    linkedRecordEvent = null
                }
            }
        )
    }
    editingFact?.let { fact ->
        EditFactDialog(fact, metric = objects.firstOrNull { it.s("id") == fact.s("metric_id") },
            busy = state.localBusy, saveError = formError,
            accountChoices = activeAccountNames,
            onDismiss = { editingFact = null; formError = "" },
            onSave = { args -> saveForm(vm.action("atlas.editRecord", args, "修改记录")) { editingFact = null } },
            onDelete = {
                val args = obj("id" to fact.s("id"), "_expectedRevision" to fact.optLong("revision"))
                saveForm(vm.action("atlas.deleteRecord", args, "删除记录")) { editingFact = null }
            }
        )
    }
    if (creatingPlan || editingPlan != null) {
        PlanEditorDialog(
            initial = editingPlan,
            metrics = objects,
            reminders = state.reminders,
            onDismiss = { creatingPlan = false; editingPlan = null },
            onSave = { plan, reminderEnabled, reminderTime ->
                vm.savePlan(plan, reminderEnabled = reminderEnabled, reminderTime = reminderTime)
                creatingPlan = false
                editingPlan = null
            }
        )
    }
    if (creatingReward) {
        RewardEditorDialog(
            onDismiss = { creatingReward = false },
            onSave = { title, cost, note ->
                vm.addStarlightReward(title, cost, note)
                creatingReward = false
            }
        )
    }
    if(restoreConfirm) AlertDialog(onDismissRequest={restoreConfirm=false},title={Text("恢复备份")},text={Text("支持选择完整归档（.zip，含对话与照片）或轻量备份（.jsonl）。恢复将覆盖当前数据，并自动保存覆盖前的本地恢复点。")},confirmButton={TextButton(onClick={restoreConfirm=false;onRestore()}){Text("选择备份")}},dismissButton={TextButton(onClick={restoreConfirm=false}){Text("取消")}})
    AppUpdatePromptDialog(
        updater = vm.updater,
        onOpenUpdatePanel = {
            hideKeyboard()
            page = "settings"
            settingsPanel = "update"
        }
    )
}

private enum class MetricCreation { ONLY, WITH_RECORD }

@Composable
private fun HomeDawnWelcome(compact: Boolean) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = if (compact) 24.dp else 56.dp, bottom = 20.dp)
            .atlasEntrance(key = "home-dawn-welcome", offsetYDp = 10f),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        AtlasDawnEmblem(size = if (compact) 84.dp else 104.dp)
        Text(
            "记下发生的事",
            style = MaterialTheme.typography.titleLarge,
            color = colors.onBackground,
            textAlign = TextAlign.Center
        )
        Text(
            "在下方输入文字，或点左侧加号添加拍照、图片与文件",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 280.dp)
        )
    }
}

@Composable
internal fun PageActions(
    expanded: Boolean, onExpanded: (Boolean) -> Unit, busy: Boolean, label: String,
    actions: List<Pair<String, () -> Unit>>, dividerAt: Int? = null, symbol: AtlasSymbol = AtlasSymbol.More
) {
    val colors = MaterialTheme.colorScheme
    Box {
        AtlasIconButton(symbol, label, { onExpanded(true) }, enabled = !busy)
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpanded(false) },
            shape = MaterialTheme.shapes.medium,
            containerColor = colors.surface,
            border = BorderStroke(1.dp, colors.outlineVariant)
        ) {
            actions.forEachIndexed { index, (title, action) ->
                if (index == dividerAt) HorizontalDivider(color = colors.outlineVariant)
                DropdownMenuItem(text = { Text(title, style = MaterialTheme.typography.bodyMedium) }, onClick = {
                    onExpanded(false)
                    action()
                })
            }
        }
    }
}

@Composable fun storeRelations(vm:AtlasModel,id:String?,revision:Int):List<JSONObject> {
    var linked by remember{mutableStateOf<List<JSONObject>>(emptyList())}
    LaunchedEffect(id,revision){linked=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){if(id==null) emptyList() else vm.store.query("SELECT o.* FROM atlas_objects o JOIN atlas_relations r ON r.to_id=o.id WHERE r.from_id=? AND o.archived=0 LIMIT 100",arrayOf(id))}}
    return linked
}
@Composable
fun ObjectCard(o: JSONObject, onOpen: () -> Unit, onEdit: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val type = o.s("type")
    val visual = remember(o) { resolveObjectSemanticVisual(o) }
    val interactionSource = remember { MutableInteractionSource() }
    val subtitle = when (type) {
        "METRIC" -> {
            val cfg = remember(o) { runCatching { JSONObject(o.s("config", "{}")) }.getOrDefault(JSONObject()) }
            val unit = cfg.s("unit").let { if (it == "CNY") "元" else it }
            listOfNotNull(visual.categoryLabel.takeIf(String::isNotBlank), unit.takeIf(String::isNotBlank)).joinToString(" · ")
        }
        else -> visual.categoryLabel.ifBlank { typeName(type) }
    }
    OutlinedCard(
        Modifier
            .fillMaxWidth()
            .atlasPressScale(interactionSource, pressedScale = 0.985f)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .clickable(interactionSource = interactionSource, indication = LocalIndication.current, role = Role.Button, onClick = onOpen)
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (visual.symbol != null) {
                    AtlasIconBadge(
                        symbol = visual.symbol,
                        tint = colors.primary,
                        containerColor = colors.primaryContainer.copy(alpha = 0.85f),
                        size = 38.dp,
                        iconSize = 19.dp,
                        contentDescription = "${visual.contentDescription}：${o.s("title")}"
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(o.s("title"), style = MaterialTheme.typography.titleSmall)
                    if (subtitle.isNotBlank()) {
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
            }
            AtlasIconButton(AtlasSymbol.More, "管理${o.s("title")}", onEdit)
        }
    }
}
fun typeName(s:String)=mapOf("WORKSPACE" to "工作空间","FOLDER" to "目录","PROJECT" to "项目","METRIC" to "指标","VIEW" to "页面","DASHBOARD" to "仪表盘","WORKFLOW" to "工作流")[s] ?: s
fun kindName(s:String)=mapOf("SNAPSHOT" to "逐次测量","CHANGE" to "逐笔累计","ALLOCATION" to "计时")[s] ?: s
@Composable fun TimerCard(timer:JSONObject,objects:List<JSONObject>,vm:AtlasModel,onFocus:(()->Unit)?=null) {
    var seconds by remember{mutableLongStateOf(0)}
    var showStopAdjust by remember { mutableStateOf(false) }
    val running = timer.s("state") == "RUNNING"
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val timerTitle = objects.firstOrNull { it.s("id") == timer.s("metric_id") }?.s("title") ?: "活动"
    LaunchedEffect(timer.toString()){while(true){seconds=computeTimerDisplaySeconds(timer,vm.store.appContext);kotlinx.coroutines.delay(1000)}}
    OutlinedCard(Modifier.fillMaxWidth().atlasEntrance(key = "timer-${timer.s("id")}")) {
        Column(
            Modifier
                .fillMaxWidth()
                .constructivistFacetDecoration(intensity = if (running) 0.9f else 0.4f)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .size(9.dp)
                        .graphicsLayer {
                            alpha = if (running) (if (seconds % 2L == 0L) 1f else 0.55f) else 0.45f
                        }
                        .background(if (running) colors.tertiary else colors.onSurfaceVariant, CircleShape)
                )
                Text(
                    timerTitle,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    if (running) "进行中" else "已暂停",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (running) colors.primary else colors.onSurfaceVariant
                )
                if (onFocus != null) {
                    AtlasIconButton(AtlasSymbol.Fullscreen, "全屏专注计时", onFocus)
                }
            }
            Text(
                formatClockHms(seconds),
                style = MaterialTheme.typography.displaySmall,
                color = colors.primary
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    vm.action(if (running) "time.pause" else "time.resume", obj("timerId" to timer.s("id")), "更新计时")
                }) { Text(if (running) "暂停" else "恢复") }
                Button(onClick = { showStopAdjust = true }) { Text("结束并保存") }
            }
        }
    }
    if (showStopAdjust) {
        TimerStopAdjustDialog(
            title = timerTitle,
            elapsedSeconds = seconds,
            onDismiss = { showStopAdjust = false },
            onConfirmStop = { trimMinutes ->
                showStopAdjust = false
                vm.action("time.stop", obj("timerId" to timer.s("id"), "trimMinutes" to trimMinutes), "保存计时")
            }
        )
    }
}
fun actionName(id:String)=mapOf(
    "atlas.createObject" to "创建对象",
    "atlas.updateObject" to "修改对象",
    "atlas.record" to "记录数据",
    "atlas.editRecord" to "修改记录",
    "atlas.deleteRecord" to "删除记录",
    "atlas.restoreRecord" to "恢复记录",
    "atlas.deleteObject" to "归档",
    "atlas.query" to "查询记录",
    "atlas.aggregate" to "统计数据",
    "atlas.report" to "生成报告",
    "atlas.createView" to "创建页面",
    "atlas.layout" to "调整分析图表",
    "atlas.writeFile" to "写入文件",
    "atlas.deleteFile" to "删除文件",
    "finance.transfer" to "转账",
    "time.start" to "开始计时",
    "time.stop" to "结束计时",
    "reminder.save" to "保存提醒",
    "reminder.toggle" to "切换提醒",
    "reminder.delete" to "删除提醒",
    "plan.manage" to "计划管理",
    "recurring.manage" to "周期账单与预算"
)[id] ?: "执行操作"


fun formatInstant(value:String,zone:String=java.time.ZoneId.systemDefault().id):String=runCatching{java.time.Instant.parse(value).atZone(java.time.ZoneId.of(zone)).format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))}.getOrDefault(value)
