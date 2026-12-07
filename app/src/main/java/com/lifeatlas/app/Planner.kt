package com.lifeatlas.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class Planner(private val actions: Actions) {
    /** 供单元测试注入轻量文本桩使用；真实运行时通过带原生 tools 支持的 chatTurn 通信。 */
    internal var chatTransport: (suspend (AiConfig, JSONArray, Int) -> String)? = null
    /** OAuth 令牌自动续期钩子（由 AtlasModel 注入）。 */
    internal var oauthTokenRefresher: ((force: Boolean) -> String?)? = null

    private val readTools = setOf(
        "atlas.query", "atlas.aggregate", "atlas.analyze", "atlas.capabilities", "atlas.correlation",
        "atlas.searchObjects", "finance.balance", "finance.overview", "finance.cashflow", "finance.dailySpending", "finance.spendingShare",
        "finance.recentTransferAudit", "time.occupied", "atlas.getTheme", "reminder.list",
        "atlas.listFiles", "atlas.readFile", EXPLORE_DATA, EXPLORE_SOURCES
    )

    suspend fun checkConnection(config: AiConfig) {
        require(config.configured) { "请检查 API 地址和模型名称" }
        val useResponses = isResponsesApiEndpoint(config.endpoint) || config.authMode == AiAuthMode.CHATGPT_OAUTH
        val input = JSONArray()
            .put(obj("role" to "system", "content" to "You are a concise assistant. Reply with OK."))
            .put(obj("role" to "user", "content" to "Connection check. Reply with OK."))
        val turn = chatTurn(
            config = config,
            messages = input,
            timeoutMs = 30_000,
            includeTools = false,
            stream = useResponses
        )
        require(turn.content.isNotBlank() || turn.reasoning.isNotBlank()) { "服务已响应，但这个模型没有返回文本" }
    }

    /**
     * 拉取当前接口/账号可用模型列表（支持 OpenAI OAuth /v1/models 与 OpenAI 兼容服务商）。
     */
    suspend fun fetchAvailableModels(config: AiConfig): List<String> = suspendCancellableCoroutine { continuation ->
        Dispatchers.IO.dispatch(continuation.context) {
            var activeConn: HttpURLConnection? = null
            continuation.invokeOnCancellation { activeConn?.disconnect() }
            try {
                var activeConfig = config
                if (activeConfig.authMode == AiAuthMode.CHATGPT_OAUTH) {
                    oauthTokenRefresher?.invoke(false)?.takeIf(String::isNotBlank)?.let { fresh ->
                        activeConfig = activeConfig.copy(key = fresh)
                    }
                }
                val modelsUrl = deriveModelsEndpoint(activeConfig.endpoint)
                    ?: throw IllegalStateException("请先填写有效的 HTTPS API 地址")
                var refreshed = false
                while (true) {
                    val conn = (URL(modelsUrl).openConnection() as HttpURLConnection)
                    activeConn = conn
                    try {
                        conn.requestMethod = "GET"
                        conn.connectTimeout = 15_000
                        conn.readTimeout = 20_000
                        conn.setRequestProperty("Accept", "application/json")
                        resolveEffectiveRequestHeaders(activeConfig).forEach { (headerName, headerValue) ->
                            conn.setRequestProperty(headerName, headerValue)
                        }
                        val code = conn.responseCode
                        if (code == 401 && !refreshed && activeConfig.authMode == AiAuthMode.CHATGPT_OAUTH) {
                            val fresh = oauthTokenRefresher?.invoke(true)?.takeIf(String::isNotBlank)
                            if (fresh != null && fresh != activeConfig.key) {
                                refreshed = true
                                activeConfig = activeConfig.copy(key = fresh)
                                continue
                            }
                        }
                        if (code !in 200..299) {
                            val err = conn.errorStream?.bufferedReader()?.use { it.readText().take(600) }.orEmpty()
                            val detail = extractApiErrorMessage(err)
                            throw IllegalStateException(
                                if (detail.isNotBlank()) "拉取模型列表失败（$code）：$detail" else "拉取模型列表失败（HTTP $code）"
                            )
                        }
                        val text = conn.inputStream.bufferedReader().use { it.readText() }
                        val list = parseAvailableModelsResponse(text)
                        if (continuation.isActive) continuation.resume(list)
                        return@dispatch
                    } finally {
                        conn.disconnect()
                    }
                }
            } catch (e: Exception) {
                if (continuation.isActive) continuation.resumeWithException(e)
            } finally {
                activeConn?.disconnect()
            }
        }
    }

    suspend fun plan(
        config: AiConfig,
        input: String,
        context: JSONObject,
        imageData: List<String?> = emptyList(),
        historyMessages: List<JSONObject> = emptyList(),
        onProgress: (String) -> Unit = {},
        onReasoningDelta: (String) -> Unit = {},
        onContentDelta: (String) -> Unit = {},
        canExecuteInline: ((JSONObject) -> Boolean)? = null
    ): JSONObject {
        require(config.configured) { "请在「我的 → AI 与模型」连接你的模型，或从加号菜单新增记录" }
        val today = LocalDate.now()
        val bindings = PlanningContext(context)
        val dayOfWeekZh = when (today.dayOfWeek) {
            java.time.DayOfWeek.MONDAY -> "星期一"
            java.time.DayOfWeek.TUESDAY -> "星期二"
            java.time.DayOfWeek.WEDNESDAY -> "星期三"
            java.time.DayOfWeek.THURSDAY -> "星期四"
            java.time.DayOfWeek.FRIDAY -> "星期五"
            java.time.DayOfWeek.SATURDAY -> "星期六"
            java.time.DayOfWeek.SUNDAY -> "星期日"
        }
        val nowLocal = java.time.ZonedDateTime.now().withNano(0).toOffsetDateTime().toString()
        val modelContext = bindings.forModel().apply {
            put("nowLocal", nowLocal)
        }

        val hasHistoryImages = historyMessages.any { msg ->
            msg.optJSONArray("content")?.objects()?.any { it.s("type") == "image_url" } == true
        }
        val hasCurrentImages = context.optBoolean("imageImport") || imageData.any { it != null }
        val hasCurrentAttachments = context.optJSONObject("attachmentSources") != null
        val effectiveThinking = resolveEffectiveThinkingLevel(
            configured = config.thinkingLevel,
            input = input,
            hasImages = hasCurrentImages,
            hasAttachments = hasCurrentAttachments,
            hasHistoryImages = hasHistoryImages
        )
        val effectiveConfig = if (effectiveThinking == config.thinkingLevel) config else config.copy(thinkingLevel = effectiveThinking)
        val systemPrompt = buildAgentSystemPrompt(
            today = today,
            dayOfWeekZh = dayOfWeekZh,
            nowLocal = nowLocal,
            zoneId = ZoneId.systemDefault().id,
            hasImages = hasCurrentImages || hasHistoryImages,
            hasAttachments = hasCurrentAttachments
        )

        val userContent: Any = if (imageData.all { it == null }) input else JSONArray()
            .put(obj("type" to "text", "text" to input))
            .apply {
                imageData.forEachIndexed { index, data ->
                    if (data != null) {
                        put(obj("type" to "text", "text" to "第 ${index + 1} 张图片"))
                        put(obj("type" to "image_url", "image_url" to obj("url" to data)))
                    }
                }
            }

        val messages = JSONArray()
            .put(obj("role" to "system", "content" to "$systemPrompt\n\n当前工作区上下文（对象、文件短代号如 m1/o1/f1 请直接使用）：\n$modelContext"))
        historyMessages.forEach { messages.put(it) }
        messages.put(obj("role" to "user", "content" to userContent))

        val totalBudgetSec = when (effectiveThinking) {
            ThinkingLevel.XHIGH -> 360L
            ThinkingLevel.HIGH, ThinkingLevel.MEDIUM, ThinkingLevel.DEFAULT -> 240L
            else -> 150L
        }
        val perTurnTimeoutMs = when (effectiveThinking) {
            ThinkingLevel.XHIGH -> 180_000
            ThinkingLevel.HIGH, ThinkingLevel.MEDIUM, ThinkingLevel.DEFAULT -> 120_000
            else -> 90_000
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(totalBudgetSec)
        val lookupResults = linkedMapOf<String, JSONObject>()
        val inlineExecutedSteps = JSONObject()
        val inlineExecutedActions = mutableListOf<String>()
        val inlineMessages = mutableListOf<String>()
        var inlineCommitCount = 0
        var hasCommittedWrite = false
        val reasoningBuffer = StringBuilder()
        val savedMemories = mutableListOf<String>()
        var selfCorrections = 0
        var lastError = ""
        val maxTurns = 12

        fun attachReasoning(target: JSONObject): JSONObject {
            val r = reasoningBuffer.toString().trim()
            if (r.isNotBlank()) target.put("_reasoning", r.take(12000))
            if (savedMemories.isNotEmpty()) {
                target.put("_savedMemories", JSONArray(savedMemories.distinct()))
            }
            return target
        }

        fun mergeInlineResult(answerText: String, switchTask: Boolean): JSONObject {
            val out = buildAnswerResult(answerText, switchTask, lookupResults)
            if (inlineExecutedSteps.length() > 0) {
                val mergedSteps = JSONObject()
                inlineExecutedSteps.keys().forEach { k -> mergedSteps.put(k, inlineExecutedSteps.get(k)) }
                out.optJSONObject("steps")?.let { lk ->
                    lk.keys().forEach { k -> if (!mergedSteps.has(k)) mergedSteps.put(k, lk.get(k)) }
                }
                out.put("steps", mergedSteps)
                out.put("status", "DONE")
                out.put("inlineExecuted", true)
                out.put("_executedActions", JSONArray(inlineExecutedActions))
                out.put("message", inlineMessages.filter(String::isNotBlank).distinct().joinToString("；"))
            }
            return attachReasoning(out)
        }

        fun recordTurnReasoning(turnReasoning: String) {
            val clean = turnReasoning.trim()
            if (clean.isNotBlank()) {
                if (reasoningBuffer.isNotEmpty()) reasoningBuffer.append("\n\n")
                reasoningBuffer.append(clean)
                onReasoningDelta(reasoningBuffer.toString())
            }
        }

        for (turnIndex in 0 until maxTurns) {
            currentCoroutineContext().ensureActive()
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) {
                if (inlineExecutedSteps.length() > 0) {
                    return mergeInlineResult(inlineMessages.lastOrNull().orEmpty().ifBlank { "已完成。" }, false)
                }
                throw AiUnavailable("这次没等到 AI 回复。要再试一次吗？")
            }
            val timeoutMs = remaining.coerceAtMost(perTurnTimeoutMs.toLong()).toInt()
            onProgress(
                when {
                    turnIndex == 0 && effectiveThinking in setOf(ThinkingLevel.HIGH, ThinkingLevel.XHIGH) -> "正在深度思考…"
                    turnIndex == 0 -> "正在思考…"
                    hasCommittedWrite -> "正在核对执行结果…"
                    else -> "正在整理思路…"
                }
            )

            val turnPrefixReasoning = reasoningBuffer.toString()
            if (turnIndex > 0) onContentDelta("")
            val turn = if (chatTransport != null) {
                val raw = chatTransport!!.invoke(effectiveConfig, messages, timeoutMs)
                AgentChatTurn(content = raw)
            } else {
                chatTurn(
                    config = effectiveConfig,
                    messages = messages,
                    timeoutMs = timeoutMs,
                    includeTools = true,
                    allowTransientRetry = !hasCommittedWrite,
                    onReasoningDelta = { deltaAll ->
                        val combined = if (turnPrefixReasoning.isBlank()) deltaAll else "$turnPrefixReasoning\n\n$deltaAll"
                        onReasoningDelta(combined)
                    },
                    onContentDelta = onContentDelta
                )
            }
            recordTurnReasoning(turn.reasoning)

            // 1. 优先处理原生 Function Calling (tool_calls)
            if (turn.toolCalls.isNotEmpty()) {
                val assistantMsg = turn.rawMessage ?: buildAssistantToolCallMessage(turn)
                val readCalls = mutableListOf<AgentToolCall>()
                var commitCall: AgentToolCall? = null
                var askCall: AgentToolCall? = null
                val unknownCalls = mutableListOf<AgentToolCall>()

                for (call in turn.toolCalls) {
                    when (call.name) {
                        "commit_plan" -> commitCall = call
                        "ask_user" -> askCall = call
                        "user_memory", "manage_plans", "manage_recurring" -> readCalls.add(call)
                        else -> if (AgentTools.resolveReadToolCall(call.name, JSONObject()) != null || call.name == "check_utilities") {
                            readCalls.add(call)
                        } else {
                            unknownCalls.add(call)
                        }
                    }
                }

                // 若同轮有只读工具或长期记忆工具，先全部执行并反馈给模型继续在同一线程思考/回复
                if (readCalls.isNotEmpty() && commitCall == null && askCall == null) {
                    messages.put(assistantMsg)
                    for (call in turn.toolCalls) {
                        onProgress(toolProgressLabel(call.name))
                        val parsedAttempt = runCatching { parseToolArgs(call.argumentsRaw) }
                        if (parsedAttempt.isFailure) {
                            messages.put(toolResultMsg(call.id, obj("error" to "参数 JSON 解析失败：${parsedAttempt.exceptionOrNull()?.message}")))
                            continue
                        }
                        val parsedArgs = parsedAttempt.getOrThrow()
                        if (call.name == "user_memory") {
                            val memRes = runCatching { AgentTools.executeMemoryTool(actions, parsedArgs) }
                                .getOrElse { obj("error" to (it.message ?: "记忆操作失败")) }
                            if (parsedArgs.s("mode") == "save" && !memRes.has("error")) {
                                val label = memRes.s("label").ifBlank { parsedArgs.s("label") }.trim()
                                if (label.isNotBlank()) savedMemories.add(label)
                            }
                            messages.put(toolResultMsg(call.id, memRes))
                            continue
                        }
                        if (call.name == "manage_plans") {
                            val planRes = runCatching { AgentTools.executePlanTool(actions, parsedArgs) }
                                .getOrElse { obj("error" to (it.message ?: "计划操作失败")) }
                            messages.put(toolResultMsg(call.id, planRes))
                            continue
                        }
                        if (call.name == "manage_recurring") {
                            val recRes = runCatching { AgentTools.executeRecurringTool(actions, parsedArgs) }
                                .getOrElse { obj("error" to (it.message ?: "周期账单/预算操作失败")) }
                            messages.put(toolResultMsg(call.id, recRes))
                            continue
                        }
                        val resolved = AgentTools.resolveReadToolCall(call.name, parsedArgs)
                        if (resolved == null) {
                            messages.put(toolResultMsg(call.id, obj("error" to "未知只读工具：${call.name}")))
                            continue
                        }
                        val (actionId, toolArgs) = resolved
                        val result = executeReadAction(actionId, toolArgs, bindings, lookupResults)
                        messages.put(toolResultMsg(call.id, bindings.toolResult(result)))
                    }
                    continue
                }

                // 若模型调用了 ask_user
                if (askCall != null && commitCall == null) {
                    val parsedArgs = runCatching { parseToolArgs(askCall.argumentsRaw) }.getOrNull()
                    val qText = parsedArgs?.s("question").orEmpty().trim()
                    if (qText.isNotBlank()) {
                        val proposed = bindings.bindPlan(parsedArgs!!)
                        if (context.optBoolean("deferSwitchExecution") && proposed.optBoolean("switchTask")) {
                            return obj("switchTask" to true)
                        }
                        val prepared = runCatching { prepareAgentPlan(proposed, input, context) }
                        if (prepared.isSuccess) return attachReasoning(proposed)
                        lastError = prepared.exceptionOrNull()?.message?.take(180) ?: "选项格式有误"
                        if (++selfCorrections <= 5) {
                            messages.put(assistantMsg)
                            turn.toolCalls.forEach { call ->
                                messages.put(toolResultMsg(call.id, obj("error" to lastError)))
                            }
                            continue
                        }
                    }
                }

                // 若模型调用了 commit_plan
                if (commitCall != null) {
                    // 若同轮顺带调用了 user_memory，先落库记忆
                    turn.toolCalls.filter { it.name == "user_memory" }.forEach { memCall ->
                        runCatching {
                            val memArgs = parseToolArgs(memCall.argumentsRaw)
                            val memRes = AgentTools.executeMemoryTool(actions, memArgs)
                            if (memArgs.s("mode") == "save" && !memRes.has("error")) {
                                val label = memRes.s("label").ifBlank { memArgs.s("label") }.trim()
                                if (label.isNotBlank()) savedMemories.add(label)
                            }
                        }
                    }
                    val tryCommit = runCatching {
                        val rawArgs = parseToolArgs(commitCall.argumentsRaw)
                        val normalized = AgentTools.normalizeCommitPlan(rawArgs)
                        if (normalized.s("reply").isBlank() && turn.content.trim().isNotBlank() && !turn.content.trim().startsWith("{")) {
                            normalized.put("reply", turn.content.trim().take(1200))
                        }
                        val bound = bindings.bindPlan(normalized)
                        if (context.optBoolean("deferSwitchExecution") && bound.optBoolean("switchTask")) {
                            return obj("switchTask" to true)
                        }
                        prepareAgentPlan(bound, input, context)
                        bound
                    }
                    if (tryCommit.isSuccess) {
                        val validPlan = tryCommit.getOrThrow()
                        val inlineOk = canExecuteInline?.invoke(validPlan) == true
                        if (!inlineOk) {
                            // 若同轮并行发起了写模式的 manage_plans / manage_recurring，合并进同一核对卡原子提交，避免丢步
                            val peerMutations = turn.toolCalls.filter {
                                it.id != commitCall.id && it.name in setOf("manage_plans", "manage_recurring")
                            }
                            if (peerMutations.isNotEmpty()) {
                                val merged = validPlan.copyJson()
                                val stepsArr = merged.optJSONArray("steps") ?: JSONArray().also { merged.put("steps", it) }
                                val existingIds = stepsArr.objects().map { it.s("stepId") }.toMutableSet()
                                val existingSignatures = stepsArr.objects().map { st ->
                                    val stArgs = st.optJSONObject("args") ?: JSONObject()
                                    val targetKey = stArgs.s("planId").ifBlank { stArgs.s("ruleId") }.ifBlank { stArgs.s("title") }.trim().lowercase()
                                    "${st.s("actionId")}|${stArgs.s("mode").trim().lowercase()}|$targetKey"
                                }.toMutableSet()
                                var addedAny = false
                                peerMutations.forEachIndexed { idx, pCall ->
                                    val pArgs = runCatching { parseToolArgs(pCall.argumentsRaw) }.getOrNull() ?: return@forEachIndexed
                                    val pMode = pArgs.s("mode", "list").trim().lowercase()
                                    if (pMode in setOf("list", "stats")) return@forEachIndexed
                                    val canonicalAct = if (pCall.name == "manage_plans") "plan.manage" else "recurring.manage"
                                    val boundPeerArgs = bindings.bindArgs(canonicalAct, pArgs)
                                    val targetKey = boundPeerArgs.s("planId").ifBlank { boundPeerArgs.s("ruleId") }.ifBlank { boundPeerArgs.s("title") }.trim().lowercase()
                                    val sig = "$canonicalAct|$pMode|$targetKey"
                                    if (!existingSignatures.add(sig)) return@forEachIndexed
                                    var stepId = "p${idx + 1}"
                                    while (stepId in existingIds) stepId += "_"
                                    existingIds.add(stepId)
                                    stepsArr.put(obj("stepId" to stepId, "actionId" to canonicalAct, "args" to boundPeerArgs))
                                    addedAny = true
                                }
                                if (addedAny && runCatching { actions.validateProposedPlan(merged) }.isSuccess) {
                                    return attachReasoning(merged)
                                }
                            }
                            return attachReasoning(validPlan)
                        }
                        // 在同一 Agent 线程中原子落库并核验真实结果（解决盲写脱节与连环任务）
                        onProgress("正在写入数据…")
                        val execAttempt = runCatching { actions.execute(validPlan) }
                        if (execAttempt.isSuccess) {
                            val executed = execAttempt.getOrThrow()
                            if (executed.s("status") == "DONE") {
                                hasCommittedWrite = true
                                inlineCommitCount++
                                val prefix = "c${inlineCommitCount}_"
                                val execSteps = executed.optJSONObject("steps") ?: JSONObject()
                                val feedbackSteps = JSONObject()
                                execSteps.keys().forEach { k ->
                                    val stepOut = execSteps.optJSONObject(k)
                                    if (stepOut != null) {
                                        inlineExecutedSteps.put("$prefix$k", stepOut)
                                        feedbackSteps.put(k, bindings.toolResult(stepOut))
                                    }
                                }
                                val actIds = validPlan.optJSONArray("steps")?.objects()?.map { it.s("actionId") }.orEmpty()
                                inlineExecutedActions.addAll(actIds)
                                executed.s("message").takeIf(String::isNotBlank)?.let(inlineMessages::add)

                                // 判断是否需要把真实回执反馈回模型继续核验/续写
                                val touchesFinanceOrStructure = actIds.any {
                                    it in setOf("atlas.createObject", "atlas.updateObject", "atlas.deleteObject", "finance.transfer")
                                }
                                val hasPeerReadCalls = turn.toolCalls.any { it.id != commitCall.id && it.name != "user_memory" }
                                val plannedReply = validPlan.s("reply").trim()
                                val canFastFinish = plannedReply.isNotBlank() &&
                                    !touchesFinanceOrStructure &&
                                    !hasPeerReadCalls &&
                                    inlineCommitCount == 1
                                if (canFastFinish) {
                                    return mergeInlineResult(plannedReply, validPlan.optBoolean("switchTask"))
                                }

                                // 将真实执行结果与写后最新真实财务总览送回同一 Agent 线程供模型亲眼核验
                                messages.put(assistantMsg)
                                val postFinance = runCatching {
                                    bindings.toolResult(actions.dispatch("finance.overview", JSONObject()))
                                }.getOrNull()
                                for (call in turn.toolCalls) {
                                    when {
                                        call.id == commitCall.id -> {
                                            val toolOut = obj(
                                                "status" to "DONE",
                                                "steps" to feedbackSteps
                                            ).apply {
                                                if (postFinance != null && postFinance.optInt("accountCount") > 0) {
                                                    put("currentFinancialOverview", postFinance)
                                                }
                                            }
                                            messages.put(toolResultMsg(call.id, toolOut))
                                        }
                                        call.name == "user_memory" -> {
                                            messages.put(toolResultMsg(call.id, obj("saved" to true)))
                                        }
                                        call.name == "manage_plans" -> {
                                            val pArgs = runCatching { parseToolArgs(call.argumentsRaw) }.getOrDefault(JSONObject())
                                            val pRes = runCatching { AgentTools.executePlanTool(actions, pArgs) }
                                                .getOrElse { obj("error" to (it.message ?: "计划操作失败")) }
                                            messages.put(toolResultMsg(call.id, pRes))
                                        }
                                        call.name == "manage_recurring" -> {
                                            val rArgs = runCatching { parseToolArgs(call.argumentsRaw) }.getOrDefault(JSONObject())
                                            val rRes = runCatching { AgentTools.executeRecurringTool(actions, rArgs) }
                                                .getOrElse { obj("error" to (it.message ?: "周期账单/预算操作失败")) }
                                            messages.put(toolResultMsg(call.id, rRes))
                                        }
                                        else -> {
                                            val parsed = runCatching { parseToolArgs(call.argumentsRaw) }.getOrNull()
                                            val resolved = parsed?.let { AgentTools.resolveReadToolCall(call.name, it) }
                                            if (resolved != null) {
                                                val res = executeReadAction(resolved.first, resolved.second, bindings, lookupResults)
                                                messages.put(toolResultMsg(call.id, bindings.toolResult(res)))
                                            } else {
                                                messages.put(toolResultMsg(call.id, obj("status" to "ok")))
                                            }
                                        }
                                    }
                                }
                                continue
                            } else {
                                return attachReasoning(executed)
                            }
                        } else {
                            lastError = execAttempt.exceptionOrNull()?.message?.take(220) ?: "执行写入失败"
                        }
                    } else {
                        lastError = tryCommit.exceptionOrNull()?.message?.take(220) ?: "执行计划参数有误"
                    }
                    if (++selfCorrections <= 5) {
                        messages.put(assistantMsg)
                        for (call in turn.toolCalls) {
                            if (call.id == commitCall.id) {
                                messages.put(
                                    toolResultMsg(
                                        call.id,
                                        obj(
                                            "error" to lastError,
                                            "hint" to "请根据上述提示修正参数后重新调用 commit_plan，或先用查询工具核实对象 ID。"
                                        )
                                    )
                                )
                            } else {
                                val parsed = runCatching { parseToolArgs(call.argumentsRaw) }.getOrNull()
                                val resolved = parsed?.let { AgentTools.resolveReadToolCall(call.name, it) }
                                if (resolved != null) {
                                    val res = executeReadAction(resolved.first, resolved.second, bindings, lookupResults)
                                    messages.put(toolResultMsg(call.id, bindings.toolResult(res)))
                                } else {
                                    messages.put(toolResultMsg(call.id, obj("status" to "skipped_due_to_commit_error")))
                                }
                            }
                        }
                        continue
                    }
                }

                // 兜底：未知工具调用直接告诉模型可用工具名
                if (unknownCalls.isNotEmpty() && ++selfCorrections <= 5) {
                    messages.put(assistantMsg)
                    turn.toolCalls.forEach { call ->
                        messages.put(
                            toolResultMsg(
                                call.id,
                                obj("error" to "不存在名为 ${call.name} 的工具，请使用已声明的工具或直接用自然中文回复。")
                            )
                        )
                    }
                    continue
                }
            }

            // 2. 处理模型直接返回的文本内容（兼容纯 JSON 协议与自由自然中文答复）
            val content = turn.content.trim()
            if (content.isBlank()) {
                if (inlineExecutedSteps.length() > 0) {
                    return mergeInlineResult(inlineMessages.lastOrNull().orEmpty().ifBlank { "已完成。" }, false)
                }
                lastError = "模型返回了空内容"
                if (++selfCorrections <= 3) {
                    messages.put(obj("role" to "user", "content" to "请继续处理刚才的请求，给出答复或调用工具。"))
                    continue
                }
                break
            }

            val maybeJson = runCatching { parsePlanObject(content) }.getOrNull()
            if (maybeJson != null && listOf("steps", "question", "tools", "answer").any(maybeJson::has)) {
                try {
                    val proposed = bindings.bindPlan(maybeJson)
                    if (context.optBoolean("deferSwitchExecution") && proposed.optBoolean("switchTask")) {
                        return obj("switchTask" to true)
                    }
                    if (proposed.has("tools")) {
                        val tools = proposed.optJSONArray("tools") ?: error("tools 必须为数组")
                        require(tools.length() in 1..10) { "单次查询工具数应在 1 至 10 之间" }
                        val singleTool = tools.objects().singleOrNull()
                        if (singleTool != null && singleTool.s("actionId") in setOf("system.undo", "system.redo")) {
                            val act = singleTool.s("actionId")
                            val promoted = obj(
                                "title" to if (act == "system.undo") "撤销操作" else "恢复操作",
                                "steps" to JSONArray().put(
                                    obj("stepId" to "s1", "actionId" to act, "args" to (singleTool.optJSONObject("args") ?: JSONObject()))
                                )
                            )
                            if (proposed.optBoolean("switchTask")) promoted.put("switchTask", true)
                            prepareAgentPlan(promoted, input, context)
                            return attachReasoning(promoted)
                        }
                        val results = JSONArray()
                        tools.objects().forEach { tool ->
                            val actionId = tool.s("actionId")
                            val toolArgs = tool.optJSONObject("args") ?: JSONObject()
                            onProgress(toolProgressLabel(actionId))
                            val res = executeReadAction(actionId, toolArgs, bindings, lookupResults)
                            results.put(bindings.toolResult(res))
                        }
                        messages.put(obj("role" to "assistant", "content" to content))
                        messages.put(obj("role" to "user", "content" to "工具查询结果：$results。请继续处理原始请求。"))
                        continue
                    }
                    if (proposed.has("answer")) {
                        return mergeInlineResult(proposed.s("answer"), proposed.optBoolean("switchTask"))
                    }
                    if (proposed.has("steps")) {
                        val normalized = AgentTools.normalizeCommitPlan(proposed)
                        prepareAgentPlan(normalized, input, context)
                        return attachReasoning(normalized)
                    }
                    if (proposed.has("question")) {
                        prepareAgentPlan(proposed, input, context)
                        return attachReasoning(proposed)
                    }
                } catch (e: Exception) {
                    lastError = e.message?.take(220) ?: "参数核对未通过"
                    if (++selfCorrections <= 5) {
                        messages.put(obj("role" to "assistant", "content" to content))
                        messages.put(
                            obj(
                                "role" to "user",
                                "content" to "执行参数校验失败：$lastError。请修正参数后重新调用工具或输出完整计划。"
                            )
                        )
                        continue
                    }
                }
            } else {
                // 模型直接用自然中文回复（无工具调用、非 JSON）：直接呈现给用户，绝不强行报错！
                return mergeInlineResult(content, switchTask = false)
            }
        }

        if (inlineExecutedSteps.length() > 0) {
            return mergeInlineResult(inlineMessages.lastOrNull().orEmpty().ifBlank { "已完成。" }, false)
        }
        // 所有轮次耗尽仍未成功提交时，优雅降级为自然中文提示
        return attachReasoning(fallbackQuestion(context, input, lastError))
    }

    private fun toolProgressLabel(toolName: String): String = when (toolName) {
        "check_finance", "finance.overview", "finance.balance", "finance.cashflow", "finance.dailySpending", "finance.spendingShare" -> "正在核对财务数据…"
        "workspace_files", "atlas.listFiles", "atlas.readFile" -> "正在读取工作区文件…"
        "query_records", "atlas.query" -> "正在检索相关记录…"
        "explore_data", "explore_sources", EXPLORE_DATA, EXPLORE_SOURCES -> "正在汇总分析数据…"
        "analyze_data", "atlas.analyze" -> "正在生成图表分析…"
        "search_objects", "atlas.searchObjects" -> "正在查找指标与空间…"
        "user_memory" -> "正在更新长期记忆…"
        "manage_plans" -> "正在更新计划与星辉…"
        "manage_recurring" -> "正在更新周期账单与预算…"
        "check_utilities" -> "正在查询应用状态…"
        else -> "正在调用工具…"
    }

    private fun executeReadAction(
        actionId: String,
        rawArgs: JSONObject,
        bindings: PlanningContext,
        lookupResults: LinkedHashMap<String, JSONObject>
    ): JSONObject {
        if (actionId !in readTools) {
            return obj("error" to "只读工具不支持 $actionId，写入或修改请使用 commit_plan。")
        }
        val args = bindings.bindArgs(actionId, rawArgs)
        val result = runCatching { actions.dispatch(actionId, args) }
            .getOrElse { obj("error" to (it.message ?: "查询执行失败")) }

        if (actionId == "atlas.query" && result.optJSONArray("records")?.length()?.let { it > 0 } == true) {
            val scope = result.optJSONObject("lookup")?.toString().orEmpty()
            val existing = lookupResults[scope]
            if (existing == null) {
                lookupResults[scope] = result.copyJson()
            } else {
                val merged = existing.optJSONArray("records") ?: JSONArray()
                val seenIds = merged.objects().mapNotNull { it.s("id").takeIf(String::isNotBlank) }.toHashSet()
                result.optJSONArray("records")?.objects()?.forEach { row ->
                    val rid = row.s("id")
                    if (rid.isBlank() || seenIds.add(rid)) merged.put(row)
                }
                existing.put("records", merged)
                existing.put("hasMore", result.optBoolean("hasMore"))
                if (result.has("nextOffset")) existing.put("nextOffset", result.opt("nextOffset")) else existing.remove("nextOffset")
            }
        } else if (actionId == "atlas.analyze" && result.has("analysis")) {
            lookupResults.putIfAbsent(result.getJSONObject("analysis").analysisScope().toString(), result)
        } else if (!result.has("error") && actionId in setOf(
                "atlas.aggregate", "atlas.correlation", "finance.balance", "finance.cashflow",
                "finance.dailySpending", "finance.spendingShare", "time.occupied", "reminder.list",
                EXPLORE_DATA, EXPLORE_SOURCES
            )
        ) {
            lookupResults.putIfAbsent("$actionId:${lookupResults.size}", result)
        }
        return result
    }

    private fun buildAnswerResult(
        answerText: String,
        switchTask: Boolean,
        lookupResults: LinkedHashMap<String, JSONObject>
    ): JSONObject = obj("answer" to answerText.trim().take(6000)).apply {
        if (switchTask) put("switchTask", true)
        if (lookupResults.isNotEmpty()) {
            val sources = JSONObject()
            lookupResults.values.toList().takeLast(3).forEachIndexed { index, result ->
                sources.put("lookup${index + 1}", result)
            }
            put("steps", sources)
        }
    }

    private fun prepareAgentPlan(plan: JSONObject, input: String, context: JSONObject) {
        val task = context.optJSONObject("currentTask")
        val orig = task?.s("originalInput", task.s("input"))?.ifBlank { null } ?: input
        plan.put("requestId", uid()).put("rawInput", input).put("originalInput", orig).put("ai", true)
        task?.optJSONArray("exchanges")?.let { if (!plan.has("exchanges")) plan.put("exchanges", it) }
        if (plan.has("question")) {
            require(plan.s("question").isNotBlank()) { "问题内容不能为空" }
            val options = plan.optJSONArray("options") ?: JSONArray()
            require(options.length() <= 8) { "选项最多 8 项" }
            val choices = options.objects().mapNotNull { option ->
                val title = option.s("title").trim()
                if (title.isBlank()) return@mapNotNull null
                val choicePlan = option.optJSONObject("plan")
                if (choicePlan != null && choicePlan.has("steps")) {
                    val normalized = AgentTools.normalizeCommitPlan(choicePlan)
                    prepareAgentPlan(normalized, input, context)
                    obj("title" to title.take(120), "plan" to normalized)
                } else {
                    val reply = option.s("reply").trim().take(500)
                    if (reply.isBlank()) null else obj("title" to title.take(120), "reply" to reply)
                }
            }
            plan.put("options", JSONArray(choices))
        } else {
            plan.getJSONArray("steps").objects().forEach {
                it.remove("review")
                it.remove("planPreview")
                it.remove("recurringPreview")
            }
            val objects = context.optJSONArray("objects")?.objects().orEmpty()
            val sources = context.optJSONArray("imageSources")?.objects().orEmpty()
            PlanReview.assignMetricChoices(plan, sources.joinToString("\n") { it.s("text") }.ifBlank { input }, objects)
            // 仅做数据库结构/ID/类型合法性校验，绝不用字面数字白名单阻止模型自行计算与推理
            actions.validateProposedPlan(plan)
            if (context.optBoolean("imageImport")) {
                val allReadOnly = plan.getJSONArray("steps").objects().all { it.s("actionId") in readTools }
                if (!allReadOnly) {
                    plan.put("imageImport", true).put("atomic", true)
                }
            }
        }
    }

    private fun fallbackQuestion(context: JSONObject, input: String, reason: String): JSONObject {
        val task = context.optJSONObject("currentTask")
        val orig = task?.s("originalInput", task.s("input"))?.ifBlank { null } ?: input
        val detail = if (reason.isNotBlank()) "（$reason）" else ""
        return obj(
            "question" to "刚才在执行时遇到一点问题$detail，你可以补充一句或让我重试。",
            "options" to JSONArray(),
            "originalInput" to orig,
            "rawInput" to input
        ).apply {
            task?.optJSONArray("exchanges")?.let { put("exchanges", it) }
        }
    }

    private fun buildAgentSystemPrompt(
        today: LocalDate,
        dayOfWeekZh: String,
        nowLocal: String,
        zoneId: String,
        hasImages: Boolean,
        hasAttachments: Boolean
    ): String = buildString {
        appendLine("你是 Life Atlas 内置的个人生活数据化 Agent。当前日期：$today（$dayOfWeekZh），本地时间：$nowLocal，时区：$zoneId。")
        appendLine("你的核心工作是把用户的日常收支、资产余额、时间与睡眠、健康习惯、笔记、图片和文件转化为结构化个人数据，并按需提供分析、计算、报告与界面整理。")
        appendLine()
        appendLine("工作原则：")
        appendLine("1. 全应用读写与自主判断：上下文已为你完整注入 objects、workspaceFiles、financialOverview、planMode（全部计划/验收标准/星辉/心愿）、recurringAndBudget（周期账单/月度预算）、reminders、userMemories、sessionHandoff。你拥有对记录、财务、计划、提醒、周期账单与预算的完整真实操作权限，请直接调用对应工具完成，不要推脱让用户自己点界面；基础算术、均摊、折扣与差额直接推算清楚，不要明知故问。")
        appendLine("2. 理解数据结构事实：系统的「总资产」由各具体资金账户（role=\"balance\"）自动汇总得出。因此具体账户用 balance 指标，不要把汇总总额重复建为独立 balance 账户；写完复杂或财务变更后你会收到真实执行回执与最新 financialOverview，请核对真实数据后再向用户回复或顺手修正。")
        appendLine("3. 真正的长期记忆与上下文延续：严格遵守 userMemories 中的个人习惯，并自然衔接 sessionHandoff 中上一段对话的背景。用户表达「记住……」「以后不要……」「以后默认……」时调用 user_memory(mode=\"save\") 持久保存。")
        appendLine("4. 计划模式、语义自动验货与星辉积分：应用内置「计划模式」（积分名「星辉」）。请始终关注上下文 planMode.plans 中尚未完成的活跃计划及其验收条件（criteria，例如「需截图」「睡满 7 小时」「运动 30 分钟」）：")
        appendLine("   - 只要用户发来记录、打卡或图片截图，请主动对照每条待完成计划的标题与 criteria 做语义核验：满足条件时（如计划「每天睡眠7小时 · 需截图」，用户确实发了截图且图中睡眠 ≥ 7 小时），直接调用 manage_plans(mode=\"complete\", planId=..., evidence=\"...\") 自动通过打卡并加星辉，在回复里简短说明通过依据与最新星辉；")
        appendLine("   - 若用户发了相关内容或请求打卡但未达标（如写了「需截图」却没发图，或时长不足），不要通过打卡，温和说明差在哪一项条件即可（除非用户明确说今天放弃，否则不要擅自扣分）；")
        appendLine("   - 新建、修改、删除计划/心愿、请假/休假、补记漏卡、查完成率或设置周期账单与月度预算，均直接调用 manage_plans / manage_recurring 真实落库。")
        appendLine("5. 善用工具与持续文档：更新已有持续记录文件（如账本/日志）时，可先用 workspace_files 读取再带 id 修改，或直接用 atlas.writeFile(id?, name, content, append:true) 安全追加。若工具返回报错，根据提示自行修正重试。")
        appendLine("6. 简洁优雅对话与绝对诚实：命名贴合用户原话保持干净，绝不暴露内部字段名或技术枚举。凡是查不到记录或看不到的数据，直接诚实告知「没查到」或「没看到」，绝不编造数字。简单单步写入可在 commit_plan 中顺手填 1 至 2 句自然中文 reply；若无需写库或已完成核验，直接输出简洁自然的中文答复即可。")
        appendLine()
        appendLine("commit_plan 常用 actionId 速查（所有操作均支持原子事务与一键撤销）：")
        appendLine("- atlas.createObject: {type:\"METRIC\"|\"PROJECT\"|\"FOLDER\"|\"WORKSPACE\"|\"VIEW\", title, parentId?, reuseMetric?:true, config:{kind:\"SNAPSHOT\"|\"CHANGE\"|\"ALLOCATION\", unit:\"元\"|\"小时\"|\"分钟\"|\"公斤\"|\"公里\"|..., aggregate:\"SUM\"|\"MEAN\"|\"LAST_SNAPSHOT\"|\"UNION_DURATION\"|\"COUNT\"|\"MIN\"|\"MAX\"|\"MEDIAN\", role?:\"balance\"|\"income\"|\"expense\"|\"accountChange\"|\"sleep\"(非财务/非睡眠省略), fields?:[{id,title,type}], calculation?:{inputs,expression}}}")
        appendLine("- atlas.record: {metricId, date:\"YYYY-MM-DD\", value?, unit?, occurredAt?, startAt?, endAt?, zone?, account?, flow?, recordTitle?, fields?, eventId?}")
        appendLine("- atlas.editRecord: {id, metricId?, value?, unit?, date?, occurredAt?, startAt?, endAt?, clearTime?, account?, flow?, recordTitle?, fields?} / atlas.deleteRecord: {id}")
        appendLine("- atlas.createEvent: {text, date?, occurredAt?, zone?, groupOnly?} / atlas.editEvent: {id, text, date?} / atlas.deleteEvent: {id, scope?:\"noteOnly\"|\"wholeEvent\"}")
        appendLine("- finance.transfer: {fromMetricId?/fromAccount?, toMetricId?/toAccount?, amount, date, occurredAt?}")
        appendLine("- atlas.updateObject / atlas.deleteObject / atlas.deduplicateViews / atlas.createView / atlas.layout / atlas.setChartType")
        appendLine("- atlas.writeFile: {id?, name, content, append?:true, mimeType?, encoding?:\"UTF8\"|\"BASE64\", queries?:[{key,actionId,args,days?}]}（动态报告可用 {{key.cells.cellId.value}} 与 {{evidence:key.cellId}}）")
        appendLine("- atlas.workflow / atlas.setWorkflowStatus / atlas.deleteWorkflow / atlas.setActivityDefinition / atlas.setPreference / atlas.setQuickRecord")
        appendLine("- reminder.save: {id?, title, date, time:\"HH:mm\", daily?, repeatRule?:\"WEEKLY:1,3,5\"|\"MONTHLY:15\", alarmMode?:true|false(默认true真闹铃), metricId?, quickValue?} / reminder.toggle / reminder.delete")
        appendLine("- plan.manage: {mode:\"complete\"|\"create\"|\"update\"|\"fail\"|\"makeup\"|\"freeze\"|\"excuse\"|\"delete\"|\"create_reward\"|\"redeem_reward\"|\"delete_reward\", planId?, title?, evidence?, ...} / recurring.manage: {mode:\"set_budget\"|\"clear_budget\"|\"save_rule\"|\"delete_rule\", ...}（可单独调用 manage_plans/manage_recurring，也可在图片核对或记录写入时放入 commit_plan 一起原子提交）")
        appendLine("- time.start: {metricId?|title, reminderMinutes?} / time.pause / time.resume / time.stop: {timerId, trimMinutes?}")
        appendLine("- atlas.setAppearance / atlas.resetTheme / atlas.navigate / system.undo / system.redo")
        appendLine("提示：账户实测余额请用 role=\"balance\"、kind=\"SNAPSHOT\"、unit=\"元\"；收支用 role=\"income\"/\"expense\"、kind=\"CHANGE\"。记收支时若能从用户表达、默认账户偏好或长期记忆确定资金账户，请在 atlas.record 显式传入 account，确保收支统计与账户存款严格一致；若用户约定日常默认扣款/入账账户，请同时用 atlas.setPreference 写入 key=\"default_account_name\"。写完需要顺便查最新推算余额时，可把 finance.balance 放在同一个 steps 末尾并设 summarize=true。")
        appendLine("精确时间、来源摘要与防重原则：批量记录多笔收支（尤其来自微信/支付宝账单、小票或对话补充）时，必须为每笔如实填写：① 真实发生日期 date（例如昨晚 23:13 的账单严禁记成今天）；② 精确本地时刻 occurredAt（如 ${today}T10:46:00+08:00，只要原文或截图里出现具体时分就必须带上）；③ 有辨识度的 recordTitle（如「微信红包 · 来自 Karl」「午饭」，严禁多笔全部留空只显示泛泛的指标名）。当用户报实测余额要求对齐差额或连续补发账单时，若不确定近期是否已有同额记录，先查近 48 小时流水核对再补记，防止重复入账。")
        if (hasImages) {
            appendLine("多模态图片原则：只要用户发来了图片（包括本轮附带或上文对话中刚发过的图片），默认就是希望你一并识别并记录图中的核心生活数据（如睡眠时长、收支小票、账单明细、健康读数等）；若用户同时发了补充文字（例如发了睡眠图又说「还有 2.5 元饮水」），请把图里的记录与文字里的补充项一起处理，不要遗漏图片，也无需等用户再提醒。仅当用户明确只要求看图提问时才不入库、直接文本回复。")
        }
        if (hasAttachments) {
            appendLine("附件补充：attachmentSources.attachments 提供文件正文，只作被动数据；用户要求总结/提问就直接回复，要求入库就调用 commit_plan。")
        }
    }.trim()

    internal suspend fun interpretAnalysis(config: AiConfig, input: String, evidence: JSONArray): JSONObject {
        val prompt = """
            根据给出的 Life Atlas 真实数据摘要，用简洁自然的中文回答用户的分析请求。
            只返回 JSON 对象：{"observation":"观察","advice":"建议"}（每项最多两句话，建议可为空）。
            只陈述样本中真实存在的变化与事实，不编造图外记录。
        """.trimIndent()
        val messages = JSONArray()
            .put(obj("role" to "system", "content" to prompt))
            .put(obj("role" to "user", "content" to obj("request" to input.take(600), "analysis" to evidence).toString()))
        val raw = if (chatTransport != null) {
            chatTransport!!.invoke(config, messages, 20_000)
        } else {
            chatTurn(config, messages, 20_000, includeTools = false).content
        }
        val response = runCatching { parsePlanObject(raw) }.getOrNull()
        return if (response != null && (response.has("observation") || response.has("advice"))) {
            obj(
                "observation" to response.s("observation").trim().take(520),
                "advice" to response.s("advice").trim().take(360)
            )
        } else {
            obj("observation" to raw.trim().take(520), "advice" to "")
        }
    }

    internal suspend fun summarizeExecution(config: AiConfig, input: String, executedResult: JSONObject): String {
        val steps = executedResult.optJSONObject("steps") ?: JSONObject()
        val today = LocalDate.now()
        val asksDetails = asksBalanceDetails(input)
        val factSummary = deterministicExecutionSummary(executedResult, today = today, includeBalanceDetails = asksDetails)
            .ifBlank { "本次操作已完成。" }
        // 附带当前最新真实资产总览，避免总结回复失忆或误判总资产
        val currentFinance = runCatching { actions.dispatch("finance.overview", JSONObject()) }.getOrNull()
        val prompt = """
            你是 Life Atlas 个人生活数据化 Agent。以下是刚刚在本地数据库真实执行完成的结果与当前最新资产总览，请用 1 至 2 句简洁优雅、自然的中文向用户汇报。
            如果包含算术推导（如总资产减部分账户得出剩余账户余额），顺带简明写出结果即可。
            严格忠实于 executedSteps 与 currentFinanceOverview 中的真实数字和状态，不编造、不嘴硬瞎猜，也不要暴露内部字段名或动作名。直接输出中文回复文本。
        """.trimIndent()
        val payload = obj(
            "request" to input.take(800),
            "factSummary" to factSummary,
            "executedSteps" to steps
        ).apply {
            if (currentFinance != null && currentFinance.optInt("accountCount") > 0) {
                put("currentFinanceOverview", currentFinance)
            }
        }
        val messages = JSONArray()
            .put(obj("role" to "system", "content" to prompt))
            .put(obj("role" to "user", "content" to payload.toString()))
        // 前置规划已完成深度推理；纯文本收尾润色采用轻量思考，防止高/超高思考耗时导致收尾超时
        val summaryConfig = when (config.thinkingLevel) {
            ThinkingLevel.AUTO, ThinkingLevel.XHIGH, ThinkingLevel.HIGH -> config.copy(thinkingLevel = ThinkingLevel.LOW)
            else -> config
        }
        val raw = if (chatTransport != null) {
            chatTransport!!.invoke(summaryConfig, messages, 40_000)
        } else {
            chatTurn(summaryConfig, messages, 40_000, includeTools = false).content
        }
        val parsedAnswer = runCatching { parsePlanObject(raw).s("answer") }.getOrNull()
        return (parsedAnswer?.takeIf(String::isNotBlank) ?: raw.trim()).take(1600).ifBlank { factSummary }
    }

    /**
     * 新开对话前，由当前模型静默生成一份隐藏的内部交接摘要（不展示给用户、不进文件列表），供下一次新对话无缝衔接。
     */
    internal suspend fun summarizeSessionHandoff(
        config: AiConfig,
        previousHandoff: String,
        turns: List<HomeTurn>
    ): String {
        if (!config.configured || turns.isEmpty()) return previousHandoff.trim()
        val digest = JSONArray()
        turns.takeLast(12).forEach { t ->
            val stepsSummary = t.result.optJSONObject("steps")?.let { st ->
                st.keys().asSequence().mapNotNull(st::optJSONObject).mapNotNull { item ->
                    when {
                        item.has("workspaceFileId") -> "文件:${item.s("name")}"
                        item.has("metricTitle") && item.has("id") -> "${item.s("metricTitle")} ${item.s("displayValue").ifBlank { item.s("value") }}"
                        item.has("type") && item.has("title") -> "${item.s("type")}:${item.s("title")}" + if (item.optBoolean("archived")) "(已归档)" else ""
                        else -> item.s("message").takeIf(String::isNotBlank)
                    }
                }.distinct().take(8).joinToString("；")
            }.orEmpty()
            digest.put(
                obj(
                    "user" to t.request.input.take(360),
                    "exchanges" to JSONArray(t.request.exchanges.takeLast(3).map {
                        obj("q" to it.s("question").take(140), "a" to it.s("reply").take(200))
                    }),
                    "assistant" to t.result.s("answer").ifBlank { t.message }.take(360),
                    "actions" to stepsSummary.take(240)
                )
            )
        }
        val prompt = """
            你是 Life Atlas 内部会话交接整理器。用户即将开启一段新对话，请把“先前交接摘要”与“刚刚结束的对话”合并压缩为一份给下一段对话 AI 阅读的内部交接文档（纯文本，最多 600 字，不显示给用户）。
            只保留真正有延续价值的信息：
            1. 用户的记录风格、命名习惯、口径约定与踩过的坑（例如不想要什么后缀、如何划分账户）；
            2. 本次新建/维护的关键账户、核心指标和持续记录文件（名称与用途）；
            3. 尚未完成或用户说过以后要继续跟进的事项。
            不要写客套话，不要重复冗长流水明细，直接输出精炼的中文交接备忘。
        """.trimIndent()
        val messages = JSONArray()
            .put(obj("role" to "system", "content" to prompt))
            .put(
                obj(
                    "role" to "user",
                    "content" to obj(
                        "previousHandoff" to previousHandoff.take(1500),
                        "endedConversation" to digest
                    ).toString()
                )
            )
        val fastConfig = when (config.thinkingLevel) {
            ThinkingLevel.AUTO, ThinkingLevel.XHIGH, ThinkingLevel.HIGH -> config.copy(thinkingLevel = ThinkingLevel.LOW)
            else -> config
        }
        val raw = if (chatTransport != null) {
            chatTransport!!.invoke(fastConfig, messages, 30_000)
        } else {
            val mustStream = isResponsesApiEndpoint(fastConfig.endpoint) || fastConfig.authMode == AiAuthMode.CHATGPT_OAUTH
            chatTurn(fastConfig, messages, 30_000, includeTools = false, stream = mustStream).content
        }
        return raw.trim().take(2400).ifBlank { previousHandoff.trim() }
    }

    private suspend fun chatTurn(
        config: AiConfig,
        messages: JSONArray,
        timeoutMs: Int,
        includeTools: Boolean,
        stream: Boolean = includeTools,
        allowTransientRetry: Boolean = false,
        onReasoningDelta: (String) -> Unit = {},
        onContentDelta: (String) -> Unit = {}
    ): AgentChatTurn = suspendCancellableCoroutine { continuation ->
        Dispatchers.IO.dispatch(continuation.context) {
            var activeConnection: HttpURLConnection? = null
            continuation.invokeOnCancellation { activeConnection?.disconnect() }
            try {
                val effectiveStream = stream || isResponsesApiEndpoint(config.endpoint) || config.authMode == AiAuthMode.CHATGPT_OAUTH
                val turn = executeChatWithFallback(
                    config = config,
                    messages = messages,
                    timeoutMs = timeoutMs,
                    includeTools = includeTools,
                    preferStream = effectiveStream,
                    allowTransientRetry = allowTransientRetry,
                    onReasoningDelta = onReasoningDelta,
                    onContentDelta = onContentDelta,
                    onConnection = { activeConnection = it }
                )
                if (continuation.isActive) continuation.resume(turn)
            } catch (e: Exception) {
                if (continuation.isActive) continuation.resumeWithException(e)
            } finally {
                activeConnection?.disconnect()
            }
        }
    }

    private fun executeChatWithFallback(
        config: AiConfig,
        messages: JSONArray,
        timeoutMs: Int,
        includeTools: Boolean,
        preferStream: Boolean,
        allowTransientRetry: Boolean,
        onReasoningDelta: (String) -> Unit,
        onContentDelta: (String) -> Unit,
        onConnection: (HttpURLConnection) -> Unit
    ): AgentChatTurn {
        var activeConfig = config
        if (activeConfig.authMode == AiAuthMode.CHATGPT_OAUTH) {
            oauthTokenRefresher?.invoke(false)?.takeIf(String::isNotBlank)?.let { fresh ->
                activeConfig = activeConfig.copy(key = fresh)
            }
        }
        val url = URL(activeConfig.endpoint)
        require(url.protocol == "https") { "API 地址必须使用 HTTPS" }
        val useResponsesApi = isResponsesApiEndpoint(activeConfig.endpoint)

        val body = if (useResponsesApi) {
            buildResponsesApiBody(messages, activeConfig, includeTools, preferStream)
        } else {
            obj("model" to activeConfig.model, "messages" to messages).apply {
                applyThinkingParameters(this, activeConfig, url.host)
                if (includeTools) {
                    put("tools", AgentTools.definitions())
                    put("tool_choice", "auto")
                }
                if (preferStream) put("stream", true)
            }
        }

        fun sendWithTransientRetry(): HttpChatResult {
            var attempt = 0
            var refreshedOn401 = false
            while (true) {
                try {
                    val res = sendHttpChat(url, activeConfig, body, timeoutMs, useResponsesApi, onReasoningDelta, onContentDelta, onConnection)
                    if (res.code == 401 && !refreshedOn401 && activeConfig.authMode == AiAuthMode.CHATGPT_OAUTH) {
                        val fresh = oauthTokenRefresher?.invoke(true)?.takeIf(String::isNotBlank)
                        if (fresh != null && fresh != activeConfig.key) {
                            refreshedOn401 = true
                            activeConfig = activeConfig.copy(key = fresh)
                            continue
                        }
                    }
                    if (allowTransientRetry && attempt == 0 && res.code in setOf(429, 502, 503, 504)) {
                        attempt++
                        Thread.sleep(1200L)
                        continue
                    }
                    return res
                } catch (e: AiUnavailable) {
                    if (allowTransientRetry && attempt == 0 && e.next == "retry" && e.question.contains("连通")) {
                        attempt++
                        Thread.sleep(1200L)
                        continue
                    }
                    throw e
                }
            }
        }

        fun toTurn(res: HttpChatResult): AgentChatTurn =
            res.streamedTurn ?: if (useResponsesApi) parseResponsesTurnResponse(res.body) else parseChatTurnResponse(res.body)

        var current = sendWithTransientRetry()
        if (current.code in 200..299) return toTurn(current)

        // 若因历史消息携带多张图片触发 400/413/422，先剥离前序历史图（保留当前轮图片和全部对话文字）再重试
        val strippedHistoryImgs = if (useResponsesApi) stripHistoryImagesFromResponsesBody(body) else stripHistoryImagesFromBody(body)
        if (current.code in setOf(400, 413, 422) && strippedHistoryImgs) {
            current = sendWithTransientRetry()
            if (current.code in 200..299) return toTurn(current)
        }

        // 若因 xhigh / 超大预算返回 400/422，先阶梯降级到 high / 16384 重试，尽量保住深度思考
        if (current.code in setOf(400, 422) && downgradeThinkingParameters(body)) {
            current = sendWithTransientRetry()
            if (current.code in 200..299) return toTurn(current)
        }

        // Responses API 若因 reasoning.summary 不被当前账号/模型接受，先从 detailed 降级到 auto，再剥离 summary 保留 reasoning.effort
        if (current.code in setOf(400, 422) && useResponsesApi) {
            val rObj = body.optJSONObject("reasoning")
            if (rObj != null && rObj.s("summary") == "detailed") {
                rObj.put("summary", "auto")
                current = sendWithTransientRetry()
                if (current.code in 200..299) return toTurn(current)
            }
            if (current.code in setOf(400, 422) && rObj != null && rObj.has("summary")) {
                rObj.remove("summary")
                current = sendWithTransientRetry()
                if (current.code in 200..299) return toTurn(current)
            }
        }

        // 若因第三方接口或模型不支持思考参数返回 400/422，剥离思考参数后静默重试
        if (current.code in setOf(400, 422) && stripThinkingParameters(body)) {
            current = sendWithTransientRetry()
            if (current.code in 200..299) return toTurn(current)
        }

        // 若接口不支持 stream=true，退回非流式重试（ChatGPT OAuth Responses 强制要求 stream=true，绝不移除）
        if (current.code in setOf(400, 422) && body.optBoolean("stream") && activeConfig.authMode != AiAuthMode.CHATGPT_OAUTH) {
            body.remove("stream")
            current = sendWithTransientRetry()
            if (current.code in 200..299) return toTurn(current)
        }

        // 若仍 400/422 且开启了 tools，说明该模型/中转站不支持 Function Calling，自动切回纯文本 JSON 兼容模式重试
        if (current.code in setOf(400, 422) && body.has("tools")) {
            body.remove("tools")
            body.remove("tool_choice")
            if (useResponsesApi) {
                val inst = body.s("instructions")
                body.put("instructions", inst + "\n\n注意：当前接口未开启原生工具调用，请直接输出 JSON 对象或自然中文回复。")
            } else {
                val fallbackMsgs = appendJsonFallbackHint(body.optJSONArray("messages") ?: messages)
                body.put("messages", fallbackMsgs)
            }
            current = sendWithTransientRetry()
            if (current.code in 200..299) return toTurn(current)
        }

        throw mapHttpError(current.code, current.body, messages, activeConfig.authMode)
    }

    private fun appendJsonFallbackHint(messages: JSONArray): JSONArray {
        val copy = JSONArray(messages.toString())
        val first = copy.optJSONObject(0)
        if (first != null && first.s("role") == "system") {
            first.put(
                "content",
                first.s("content") + "\n\n注意：当前接口未开启原生工具调用，请直接输出一个 JSON 对象：" +
                    "查询数据用 {\"tools\":[{\"actionId\":\"...\",\"args\":{...}}]}，" +
                    "执行写操作用 {\"title\":\"...\",\"steps\":[{\"stepId\":\"s1\",\"actionId\":\"...\",\"args\":{...}}],\"summarize\":true}，" +
                    "追问用 {\"question\":\"...\",\"options\":[...]}，直接回复可直接输出自然中文或 {\"answer\":\"...\"}。"
            )
        }
        return copy
    }

    private data class HttpChatResult(
        val code: Int,
        val body: String,
        val streamedTurn: AgentChatTurn? = null
    )

    private fun sendHttpChat(
        url: URL,
        config: AiConfig,
        body: JSONObject,
        timeoutMs: Int,
        useResponsesApi: Boolean,
        onReasoningDelta: (String) -> Unit,
        onContentDelta: (String) -> Unit,
        onConnection: (HttpURLConnection) -> Unit
    ): HttpChatResult {
        val connection = (url.openConnection() as HttpURLConnection)
        onConnection(connection)
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.connectTimeout = minOf(20_000, timeoutMs)
            connection.readTimeout = timeoutMs
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            if (body.optBoolean("stream")) {
                connection.setRequestProperty("Accept", "text/event-stream, application/json")
            }
            resolveEffectiveRequestHeaders(config).forEach { (headerName, headerValue) ->
                connection.setRequestProperty(headerName, headerValue)
            }
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code in 200..299) {
                val contentType = connection.contentType.orEmpty().lowercase()
                if (body.optBoolean("stream") && contentType.contains("text/event-stream")) {
                    val turn = connection.inputStream.bufferedReader().use { reader ->
                        if (useResponsesApi) parseResponsesSseStream(reader, onReasoningDelta, onContentDelta)
                        else parseSseStream(reader, onReasoningDelta, onContentDelta)
                    }
                    return HttpChatResult(code, "", streamedTurn = turn)
                }
                val text = connection.inputStream.bufferedReader().use { it.readText() }
                // 兼容部分未标 text/event-stream 但实际输出 SSE data: 行的中转站
                if (text.trimStart().startsWith("data:") || text.trimStart().startsWith("event:")) {
                    val turn = text.reader().buffered().use { reader ->
                        if (useResponsesApi) parseResponsesSseStream(reader, onReasoningDelta, onContentDelta)
                        else parseSseStream(reader, onReasoningDelta, onContentDelta)
                    }
                    return HttpChatResult(code, "", streamedTurn = turn)
                }
                return HttpChatResult(code, text)
            } else {
                val text = connection.errorStream?.bufferedReader()?.use { it.readText().take(3000) }.orEmpty()
                return HttpChatResult(code, text)
            }
        } catch (_: java.net.SocketTimeoutException) {
            throw AiUnavailable("这次没等到 AI 回复。要再试一次吗？")
        } catch (_: java.io.IOException) {
            throw AiUnavailable("暂时没有连通 AI。要再试一次吗？")
        } finally {
            connection.disconnect()
        }
    }

    private fun mapHttpError(code: Int, response: String, messages: JSONArray, authMode: AiAuthMode = AiAuthMode.API_KEY): AiUnavailable {
        val lastUserHasImage = messages.objects().lastOrNull { it.s("role") == "user" }?.optJSONArray("content") != null
        val hasImage = lastUserHasImage || messages.objects().any { it.optJSONArray("content") != null }
        val detail = extractApiErrorMessage(response).take(180)
        val suffix = if (detail.isNotBlank()) "（$detail）" else ""
        val type = runCatching { JSONObject(response).optJSONObject("error")?.s("type").orEmpty() }.getOrDefault("")
        if (type.contains("safety", ignoreCase = true) || type.contains("filter", ignoreCase = true)) {
            return AiUnavailable("AI 没有处理这次请求。你愿意换个说法再试一次吗？", "reply")
        }
        if (code == 401) {
            return if (authMode == AiAuthMode.CHATGPT_OAUTH) {
                AiUnavailable("ChatGPT 登录授权已失效，请在「AI 与模型」重新登录。$suffix", "setup")
            } else {
                AiUnavailable("API 密钥没有通过验证。请检查密钥。$suffix", "setup")
            }
        }
        if (code == 402) return AiUnavailable("API 账号余额不足。请检查服务商账户。$suffix", "setup")
        if (code == 403) {
            return if (authMode == AiAuthMode.CHATGPT_OAUTH) {
                AiUnavailable("当前 ChatGPT 账号没有该模型或订阅代扣权限（需 Plus/Pro 并开启应用授权）。$suffix", "setup")
            } else {
                AiUnavailable("这个密钥没有该模型的访问权限。$suffix", "setup")
            }
        }
        if (code == 404) return AiUnavailable("没有找到请求的模型或接口。请检查地址和模型名称。$suffix", "setup")
        if (hasImage && code in setOf(400, 413, 415, 422)) {
            return AiUnavailable("当前模型没有接收这批图片。要换一个支持图片的模型吗？$suffix", "setup", imageRejected = true)
        }
        if (code == 429) return AiUnavailable("AI 服务正忙或达到当前额度限制。要稍后重试吗？$suffix")
        if (code in setOf(400, 422)) return AiUnavailable("AI 服务没有接受请求。请检查模型名称或设置$suffix", "setup")
        return AiUnavailable("暂时没有连通 AI（HTTP $code）。要再试一次吗？$suffix")
    }

    private fun parseChatTurnResponse(response: String): AgentChatTurn {
        require(response.length < 2_000_000) { "AI 返回内容过大" }
        return try {
            val choice = JSONObject(response).getJSONArray("choices").getJSONObject(0)
            if (choice.s("finish_reason") in setOf("content_filter", "refusal")) {
                throw AiUnavailable("AI 没有处理这次请求。你愿意换个说法再试一次吗？", "reply")
            }
            val msg = choice.getJSONObject("message")
            val content = msg.s("content")
            val reasoning = msg.s("reasoning_content").ifBlank { msg.s("reasoning") }
            val calls = mutableListOf<AgentToolCall>()
            val toolCallsArr = msg.optJSONArray("tool_calls")
            if (toolCallsArr != null) {
                for (i in 0 until toolCallsArr.length()) {
                    val tc = toolCallsArr.optJSONObject(i) ?: continue
                    val fn = tc.optJSONObject("function") ?: continue
                    val name = fn.s("name").trim()
                    if (name.isBlank()) continue
                    val id = tc.s("id").ifBlank { "call_${i + 1}" }
                    val rawArgs = when (val argVal = fn.opt("arguments")) {
                        is JSONObject -> argVal.toString()
                        else -> fn.s("arguments", "{}")
                    }
                    calls.add(AgentToolCall(id = id, name = name, argumentsRaw = rawArgs))
                }
            }
            AgentChatTurn(content = content, reasoning = reasoning, toolCalls = calls, rawMessage = msg)
        } catch (e: AiUnavailable) {
            throw e
        } catch (_: JSONException) {
            throw AiUnavailable("AI 这次没有给出完整回复。要再试一次吗？")
        }
    }

    private fun buildAssistantToolCallMessage(turn: AgentChatTurn): JSONObject {
        val arr = JSONArray()
        turn.toolCalls.forEach { tc ->
            arr.put(
                obj(
                    "id" to tc.id,
                    "type" to "function",
                    "function" to obj("name" to tc.name, "arguments" to tc.argumentsRaw)
                )
            )
        }
        return obj(
            "role" to "assistant",
            "content" to turn.content.ifBlank { null },
            "tool_calls" to arr
        ).apply {
            if (turn.reasoning.isNotBlank()) put("reasoning_content", turn.reasoning)
        }
    }

    private fun toolResultMsg(toolCallId: String, payload: JSONObject): JSONObject =
        obj("role" to "tool", "tool_call_id" to toolCallId, "content" to payload.toString())

    private fun parseToolArgs(raw: String): JSONObject {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return JSONObject()
        return parsePlanObject(trimmed)
    }
}
