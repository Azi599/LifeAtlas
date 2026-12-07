package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

enum class ThinkingLevel(
    val id: String,
    val label: String,
    val shortLabel: String,
    val description: String
) {
    AUTO("auto", "自适应思考（推荐）", "自适应", "短句快记自动极速响应，分析/对账/多图/附件自动切换深度思考"),
    OFF("off", "关闭思考", "关闭", "关闭深度推理，响应速度最快"),
    LOW("low", "低思考", "低", "轻量推理，适合简单记账与快速查询"),
    MEDIUM("medium", "中思考", "中", "均衡思考与速度，日常稳定"),
    HIGH("high", "高思考", "高", "深度推理，适合复杂账务推算与跨领域分析"),
    XHIGH("xhigh", "超高思考", "超高", "极致深度推理，适合复杂多步规划与深度洞察"),
    DEFAULT("default", "模型默认", "默认", "不额外覆盖服务商与模型的默认推理行为");

    companion object {
        fun fromId(raw: String?): ThinkingLevel =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: DEFAULT
    }
}

enum class AiAuthMode(val id: String) {
    API_KEY("api_key"),
    CHATGPT_OAUTH("chatgpt_oauth");

    companion object {
        fun fromId(raw: String?): AiAuthMode =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: API_KEY
    }
}

data class AiConfig(
    val endpoint: String,
    val key: String,
    val model: String,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.DEFAULT,
    val authMode: AiAuthMode = AiAuthMode.API_KEY,
    val oauthAccount: String = "",
    val customHeaders: Map<String, String> = emptyMap(),
    val openCodeSessionId: String = ""
) {
    val configured get() = aiEndpoint(endpoint) != null && model.isNotBlank() &&
        (authMode != AiAuthMode.CHATGPT_OAUTH || key.isNotBlank())

    companion object {
        const val DEEPSEEK_ENDPOINT = "https://api.deepseek.com/chat/completions"
        const val DEEPSEEK_MODEL = "deepseek-chat"
        const val OPENAI_ENDPOINT = "https://api.openai.com/v1/chat/completions"
        const val OPENAI_RESPONSES_ENDPOINT = "https://api.openai.com/v1/responses"
        const val OPENAI_RESPONSES_MODEL = "gpt-5.4"
        const val GEMINI_OPENAI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
        const val GEMINI_DEFAULT_MODEL = "gemini-2.5-flash"
        const val DASHSCOPE_ENDPOINT = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"
        const val OPENCODE_GO_ENDPOINT = "https://opencode.ai/zen/go/v1/chat/completions"
        const val OPENCODE_GO_DEFAULT_MODEL = "deepseek-v4.1-flash"
    }
}

private val HTTP_HEADER_NAME_REGEX = Regex("^[!#\$%&'*+\\-.^_`|~0-9A-Za-z]+$")
private val RESERVED_TRANSPORT_HEADERS = setOf("content-type", "host", "content-length", "connection", "transfer-encoding")

/**
 * 纯函数：解析用户输入的自定义请求头（支持多行 `Key: Value` 或 JSON 对象 `{"Key":"Value"}`），
 * 自动清理换行注入、过滤非法名称及底层传输保留头。
 */
internal fun parseCustomHeadersText(raw: String): Map<String, String> {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) return emptyMap()
    val parsed = linkedMapOf<String, String>()
    val lowerKeyIndex = mutableMapOf<String, String>()
    fun putSafe(rawName: String, rawValue: String) {
        val name = rawName.replace(Regex("[\\r\\n]"), "").trim()
        val value = rawValue.replace(Regex("[\\r\\n]"), " ").trim()
        if (name.isBlank() || !HTTP_HEADER_NAME_REGEX.matches(name)) return
        val lower = name.lowercase()
        if (lower in RESERVED_TRANSPORT_HEADERS) return
        lowerKeyIndex[lower]?.let { existing -> parsed.remove(existing) }
        lowerKeyIndex[lower] = name
        parsed[name] = value
    }
    if (trimmed.startsWith("{")) {
        val json = runCatching { JSONObject(trimmed) }.getOrNull()
        if (json != null) {
            json.keys().forEach { k ->
                val v = json.opt(k)
                if (v != null && v != JSONObject.NULL) putSafe(k, v.toString())
            }
            return parsed
        }
    }
    trimmed.lineSequence().forEach { line ->
        val clean = line.trim()
        if (clean.isBlank() || clean.startsWith("#") || clean.startsWith("//")) return@forEach
        val colon = clean.indexOf(':')
        if (colon <= 0) return@forEach
        putSafe(clean.substring(0, colon), clean.substring(colon + 1))
    }
    return parsed
}

internal fun formatCustomHeadersText(headers: Map<String, String>): String =
    headers.entries.joinToString("\n") { (k, v) -> "$k: $v" }

internal fun isOpenCodeGoEndpoint(endpoint: String): Boolean {
    val u = aiEndpoint(endpoint) ?: return false
    val host = u.host.orEmpty().lowercase()
    val path = u.path.orEmpty().lowercase()
    return (host == "opencode.ai" || host.endsWith(".opencode.ai")) &&
        (path == "/zen/go" || path.startsWith("/zen/go/") || path == "/inference/go" || path.startsWith("/inference/go/"))
}

/**
 * 纯函数：生成最终下发给服务端点的 HTTP 请求头（处理 Bearer 鉴权、OpenCode Go 必填的 `x-opencode-session` 以及用户自定义头覆盖）。
 */
internal fun resolveEffectiveRequestHeaders(config: AiConfig): Map<String, String> {
    val out = linkedMapOf<String, String>()
    val lowerIndex = mutableMapOf<String, String>()
    fun setHeader(name: String, value: String) {
        val lower = name.lowercase()
        if (lower in RESERVED_TRANSPORT_HEADERS) return
        lowerIndex[lower]?.let { out.remove(it) }
        lowerIndex[lower] = name
        out[name] = value
    }
    if (config.key.isNotBlank()) {
        setHeader("Authorization", "Bearer ${config.key}")
    }
    if (isOpenCodeGoEndpoint(config.endpoint)) {
        val sid = config.openCodeSessionId.trim().ifBlank { java.util.UUID.randomUUID().toString() }
        setHeader("x-opencode-session", sid)
    }
    config.customHeaders.forEach { (k, v) ->
        val cleanK = k.replace(Regex("[\\r\\n]"), "").trim()
        val cleanV = v.replace(Regex("[\\r\\n]"), " ").trim()
        if (cleanK.isNotBlank() && HTTP_HEADER_NAME_REGEX.matches(cleanK)) {
            setHeader(cleanK, cleanV)
        }
    }
    return out
}

internal class AiUnavailable(val question: String, val next: String = "retry", val imageRejected: Boolean = false) : Exception(question)

internal data class AgentToolCall(
    val id: String,
    val name: String,
    val argumentsRaw: String
)

internal data class AgentChatTurn(
    val content: String,
    val reasoning: String = "",
    val toolCalls: List<AgentToolCall> = emptyList(),
    val rawMessage: JSONObject? = null
)

private val DEEP_THINKING_INTENT = Regex(
    "分析|对比|趋势|报告|复盘|总结|归纳|关联|相关|建议|规划|诊断|排查|核对|对账|平账|推算|差额|不对|对不上|" +
        "为什么|怎么算|原因|占比|结构|预算|健康|整理|合并|去重|批量|重建|工作流|看板|仪表盘|生成.*文件|" +
        "这周|本周|上周|这个月|本月|上月|今年|最近[0-9一二三四五六七八九十两半]+[天周月年]"
)

private val QUICK_SIMPLE_RECORD = Regex(
    "^(?:今天|今日|昨天|昨晚|刚才|刚刚|早上|上午|中午|下午|晚上)?[\\p{IsHan}a-zA-Z0-9\\s·.,:：\\-+¥￥元块小时分钟公斤斤步次杯个笔()（）]{1,28}$"
)

/**
 * 自适应思考档位路由：
 * - 若用户显式选择了固定档位（OFF/LOW/MEDIUM/HIGH/XHIGH/DEFAULT），原样尊重绝不覆盖；
 * - 若选择了 AUTO，则按本轮输入复杂度动态决定档位：
 *   * 含图片/附件、深度分析/对账/报告/复杂多句 → HIGH
 *   * 简短单笔记录/简单单句 → LOW
 *   * 其余一般对话与查询 → MEDIUM
 */
internal fun resolveEffectiveThinkingLevel(
    configured: ThinkingLevel,
    input: String,
    hasImages: Boolean = false,
    hasAttachments: Boolean = false,
    hasHistoryImages: Boolean = false
): ThinkingLevel {
    if (configured != ThinkingLevel.AUTO) return configured
    val trimmed = input.trim()
    if (hasImages || hasAttachments || hasHistoryImages) return ThinkingLevel.HIGH
    if (trimmed.length >= 56) return ThinkingLevel.HIGH
    if (DEEP_THINKING_INTENT.containsMatchIn(trimmed)) return ThinkingLevel.HIGH
    val clauseCount = trimmed.split(Regex("[，,。；;！!？?\n]+")).count { it.trim().isNotEmpty() }
    if (clauseCount >= 3) return ThinkingLevel.HIGH
    val hasQuestion = trimmed.endsWith("?") || trimmed.endsWith("？") ||
        Regex("多少|几|哪|吗$|呢$|查一下|看看").containsMatchIn(trimmed)
    if (!hasQuestion && trimmed.length <= 28 && QUICK_SIMPLE_RECORD.matches(trimmed)) {
        return ThinkingLevel.LOW
    }
    return ThinkingLevel.MEDIUM
}

private val HISTORY_IMAGE_RECALL_HINT = Regex(
    "图|照片|截图|相片|相册|上面|刚才|上一|上轮|那张|这张|几张|补记|也记|一起记|漏了|漏记|没记|看错|重看|再看|识别|小票|收据|账单"
)

/**
 * 判断是否需要把某条历史对话中的图片以 Base64 内联给模型：
 * - 避免日常纯文字快记反复上传几轮前的旧大图；
 * - 只要用户当前输入提及上文/图片/补记，或紧邻上一轮发了图且尚未产生写入回执，则立即内联原图供视觉复核。
 */
internal fun shouldInlineHistoryImages(
    currentInput: String,
    turnsAgo: Int,
    turnHadCommittedWrite: Boolean
): Boolean {
    if (turnsAgo <= 0 || turnsAgo > 4) return false
    val clean = currentInput.trim()
    if (HISTORY_IMAGE_RECALL_HINT.containsMatchIn(clean)) return true
    if (turnsAgo == 1 && !turnHadCommittedWrite) return true
    return false
}

/**
 * 按服务商与模型协议应用用户选择的思考等级参数。
 * 不再硬编码关闭 DeepSeek 思考或强制锁死低 temperature。
 */
internal fun applyThinkingParameters(body: JSONObject, config: AiConfig, host: String) {
    val level = if (config.thinkingLevel == ThinkingLevel.AUTO) ThinkingLevel.MEDIUM else config.thinkingLevel
    val cleanHost = host.lowercase()
    val cleanModel = config.model.lowercase()
    val isOpenCode = cleanHost == "opencode.ai" || cleanHost.endsWith(".opencode.ai")
    val isDeepSeek = !isOpenCode && (cleanHost.contains("deepseek.com") || cleanModel.contains("deepseek"))
    val isDashScope = !isOpenCode && (cleanHost.contains("dashscope.aliyuncs.com") || cleanModel.contains("qwen"))

    when (level) {
        ThinkingLevel.DEFAULT -> {
            // 尊重模型与服务商默认行为，不强行覆盖 thinking / reasoning_effort / temperature
        }
        ThinkingLevel.OFF -> {
            when {
                isDeepSeek -> body.put("thinking", obj("type" to "disabled"))
                isDashScope -> body.put("enable_thinking", false)
                else -> body.put("reasoning_effort", "none")
            }
        }
        ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.XHIGH -> {
            when {
                isOpenCode -> {
                    val effort = when (level) {
                        ThinkingLevel.XHIGH -> "max"
                        else -> level.id
                    }
                    body.put("reasoning_effort", effort)
                }
                isDeepSeek -> body.put("thinking", obj("type" to "enabled"))
                isDashScope -> {
                    val budget = when (level) {
                        ThinkingLevel.LOW -> 1024
                        ThinkingLevel.MEDIUM -> 4096
                        ThinkingLevel.HIGH -> 16384
                        ThinkingLevel.XHIGH -> 32768
                        else -> 4096
                    }
                    body.put("enable_thinking", true).put("thinking_budget", budget)
                }
                else -> body.put("reasoning_effort", level.id)
            }
        }
        ThinkingLevel.AUTO -> Unit
    }
}

/**
 * 超高档位（xhigh / 32768）被只支持到 high 的模型或中转站拒收时，先阶梯降级到 high 再试，尽量保留深度思考。
 */
internal fun downgradeThinkingParameters(body: JSONObject): Boolean {
    if (body.s("reasoning_effort").equals("xhigh", ignoreCase = true)) {
        body.put("reasoning_effort", "high")
        return true
    }
    val reasoningObj = body.optJSONObject("reasoning")
    if (reasoningObj != null && reasoningObj.s("effort").equals("xhigh", ignoreCase = true)) {
        reasoningObj.put("effort", "high")
        return true
    }
    if (body.has("thinking_budget") && body.optInt("thinking_budget", 0) > 16384) {
        body.put("thinking_budget", 16384)
        return true
    }
    return false
}

/**
 * 当中转站或旧模型不支持思考扩展字段时，剥离相关字段以便透明重试。
 */
internal fun stripThinkingParameters(body: JSONObject): Boolean {
    val keys = listOf("thinking", "reasoning_effort", "reasoning", "enable_thinking", "thinking_budget")
    var removed = false
    keys.forEach { k ->
        if (body.has(k)) {
            body.remove(k)
            removed = true
        }
    }
    return removed
}

internal fun isResponsesApiEndpoint(endpoint: String): Boolean {
    val path = aiEndpoint(endpoint)?.path?.trimEnd('/').orEmpty()
    return path.endsWith("/responses", ignoreCase = true)
}

/**
 * 将单条多模态消息中的 image_url 剥离为纯文本占位，供接口不支持历史多图时无损降级。
 */
internal fun stripImagePartsFromMessage(msg: JSONObject): JSONObject {
    val arr = msg.optJSONArray("content") ?: return msg
    var removedImage = 0
    val texts = mutableListOf<String>()
    arr.objects().forEach { part ->
        when (part.s("type")) {
            "image_url" -> removedImage++
            "text" -> part.s("text").trim().takeIf {
                it.isNotBlank() && !it.startsWith("（上文附带的第 ")
            }?.let(texts::add)
        }
    }
    if (removedImage == 0) return msg
    val joined = (texts + "（附带了 $removedImage 张历史图片）").joinToString(" ")
    return msg.copyJson().put("content", joined)
}

internal fun stripHistoryImagesFromBody(body: JSONObject): Boolean {
    val msgs = body.optJSONArray("messages") ?: return false
    val lastUserIdx = (msgs.length() - 1 downTo 0).firstOrNull { msgs.optJSONObject(it)?.s("role") == "user" } ?: -1
    var changed = false
    val next = JSONArray()
    for (i in 0 until msgs.length()) {
        val item = msgs.optJSONObject(i) ?: continue
        if (i < lastUserIdx && item.s("role") == "user" && item.optJSONArray("content") != null) {
            val stripped = stripImagePartsFromMessage(item)
            if (stripped !== item) changed = true
            next.put(stripped)
        } else {
            next.put(item)
        }
    }
    if (changed) body.put("messages", next)
    return changed
}

/**
 * 将标准 Chat Completions 消息序列转为 OpenAI 官方 Responses API（/v1/responses）请求体，
 * 完整保留 system 指令、多轮文本与图片（input_image）、工具调用与返回结果以及思考等级配置。
 */
internal fun buildResponsesApiBody(
    messages: JSONArray,
    config: AiConfig,
    includeTools: Boolean,
    stream: Boolean
): JSONObject {
    val instructionsParts = mutableListOf<String>()
    val inputItems = JSONArray()
    for (i in 0 until messages.length()) {
        val msg = messages.optJSONObject(i) ?: continue
        when (msg.s("role")) {
            "system" -> {
                val txt = msg.s("content").trim()
                if (txt.isNotBlank()) instructionsParts.add(txt)
            }
            "user" -> {
                val contentArr = msg.optJSONArray("content")
                if (contentArr != null) {
                    val parts = JSONArray()
                    for (j in 0 until contentArr.length()) {
                        val part = contentArr.optJSONObject(j) ?: continue
                        when (part.s("type")) {
                            "text" -> {
                                val t = part.s("text")
                                if (t.isNotBlank()) parts.put(obj("type" to "input_text", "text" to t))
                            }
                            "image_url" -> {
                                val u = part.optJSONObject("image_url")?.s("url").orEmpty()
                                if (u.isNotBlank()) parts.put(obj("type" to "input_image", "image_url" to u))
                            }
                        }
                    }
                    if (parts.length() > 0) {
                        inputItems.put(obj("role" to "user", "content" to parts))
                    }
                } else {
                    val t = msg.s("content")
                    if (t.isNotBlank()) {
                        inputItems.put(
                            obj("role" to "user", "content" to JSONArray().put(obj("type" to "input_text", "text" to t)))
                        )
                    }
                }
            }
            "assistant" -> {
                val txt = msg.s("content")
                if (txt.isNotBlank()) {
                    inputItems.put(
                        obj("role" to "assistant", "content" to JSONArray().put(obj("type" to "output_text", "text" to txt)))
                    )
                }
                val toolCalls = msg.optJSONArray("tool_calls")
                if (toolCalls != null) {
                    for (j in 0 until toolCalls.length()) {
                        val tc = toolCalls.optJSONObject(j) ?: continue
                        val fn = tc.optJSONObject("function") ?: continue
                        val name = fn.s("name").trim()
                        if (name.isBlank()) continue
                        val callId = tc.s("id").ifBlank { "call_${i}_${j + 1}" }
                        val argsStr = when (val raw = fn.opt("arguments")) {
                            is JSONObject -> raw.toString()
                            else -> fn.s("arguments", "{}")
                        }
                        inputItems.put(
                            obj("type" to "function_call", "call_id" to callId, "name" to name, "arguments" to argsStr)
                        )
                    }
                }
            }
            "tool" -> {
                val callId = msg.s("tool_call_id").ifBlank { "call_$i" }
                inputItems.put(
                    obj("type" to "function_call_output", "call_id" to callId, "output" to msg.s("content"))
                )
            }
        }
    }

    val body = obj(
        "model" to config.model,
        "input" to inputItems,
        "store" to false
    )
    val effectiveInstructions = if (instructionsParts.isNotEmpty()) {
        instructionsParts.joinToString("\n\n")
    } else {
        "You are Life Atlas, a helpful and concise personal data assistant."
    }
    body.put("instructions", effectiveInstructions)
    val effectiveLevel = if (config.thinkingLevel == ThinkingLevel.AUTO) ThinkingLevel.MEDIUM else config.thinkingLevel
    when (effectiveLevel) {
        ThinkingLevel.DEFAULT -> Unit
        ThinkingLevel.OFF -> body.put("reasoning", obj("effort" to "none"))
        ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.XHIGH -> {
            body.put("reasoning", obj("effort" to effectiveLevel.id, "summary" to "detailed"))
        }
        ThinkingLevel.AUTO -> Unit
    }
    if (includeTools) {
        val flatTools = JSONArray()
        AgentTools.definitions().objects().forEach { tool ->
            val fn = tool.optJSONObject("function") ?: return@forEach
            flatTools.put(
                obj(
                    "type" to "function",
                    "name" to fn.s("name"),
                    "description" to fn.s("description"),
                    "parameters" to (fn.optJSONObject("parameters") ?: obj("type" to "object", "properties" to JSONObject()))
                )
            )
        }
        body.put("tools", flatTools)
        body.put("tool_choice", "auto")
    }
    if (stream || config.authMode == AiAuthMode.CHATGPT_OAUTH) {
        body.put("stream", true)
    }
    return body
}

internal fun extractApiErrorMessage(raw: String): String {
    if (raw.isBlank()) return ""
    return runCatching {
        val j = JSONObject(raw)
        j.optJSONObject("error")?.s("message").orEmpty()
            .ifBlank { j.s("detail") }
            .ifBlank { j.s("message") }
    }.getOrDefault("").trim()
}

internal fun deriveModelsEndpoint(endpoint: String): String? {
    val normalized = normalizedChatEndpoint(endpoint)
    val u = aiEndpoint(normalized) ?: return null
    val path = u.path.trimEnd('/')
    val base = when {
        path.endsWith("/chat/completions", ignoreCase = true) -> path.dropLast("/chat/completions".length)
        path.endsWith("/responses", ignoreCase = true) -> path.dropLast("/responses".length)
        path.endsWith("/v1", ignoreCase = true) -> path
        path.isBlank() -> "/v1"
        else -> path
    }
    val portPart = if (u.port > 0) ":${u.port}" else ""
    return "${u.scheme}://${u.host}$portPart$base/models"
}

internal fun parseAvailableModelsResponse(raw: String): List<String> {
    val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
    val ids = linkedSetOf<String>()
    root.optJSONArray("data")?.objects().orEmpty().forEach { item ->
        val vis = item.s("visibility")
        if (vis.isNotBlank() && vis != "list") return@forEach
        val id = item.s("id").ifBlank { item.s("slug") }.trim()
        if (id.isNotBlank()) ids.add(id)
    }
    root.optJSONArray("models")?.objects().orEmpty().forEach { item ->
        val vis = item.s("visibility")
        if (vis.isNotBlank() && vis != "list") return@forEach
        val id = item.s("slug").ifBlank { item.s("id") }.trim()
        if (id.isNotBlank()) ids.add(id)
    }
    return ids.toList()
}

internal fun stripHistoryImagesFromResponsesBody(body: JSONObject): Boolean {
    val inputs = body.optJSONArray("input") ?: return false
    val lastUserIdx = (inputs.length() - 1 downTo 0).firstOrNull { inputs.optJSONObject(it)?.s("role") == "user" } ?: -1
    var changed = false
    for (i in 0 until inputs.length()) {
        val item = inputs.optJSONObject(i) ?: continue
        if (i < lastUserIdx && item.s("role") == "user") {
            val content = item.optJSONArray("content") ?: continue
            val nextParts = JSONArray()
            var removed = 0
            for (j in 0 until content.length()) {
                val part = content.optJSONObject(j) ?: continue
                if (part.s("type") == "input_image") {
                    removed++
                } else {
                    nextParts.put(part)
                }
            }
            if (removed > 0) {
                nextParts.put(obj("type" to "input_text", "text" to "（附带了 $removed 张历史图片）"))
                item.put("content", nextParts)
                changed = true
            }
        }
    }
    return changed
}

internal fun parseResponsesTurnResponse(response: String): AgentChatTurn {
    require(response.length < 2_000_000) { "AI 返回内容过大" }
    return try {
        val root = JSONObject(response)
        val output = root.optJSONArray("output") ?: JSONArray()
        val contentBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        val calls = mutableListOf<AgentToolCall>()
        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: continue
            when (item.s("type")) {
                "message" -> {
                    val parts = item.optJSONArray("content") ?: continue
                    for (j in 0 until parts.length()) {
                        val p = parts.optJSONObject(j) ?: continue
                        if (p.s("type") == "refusal") {
                            throw AiUnavailable("AI 没有处理这次请求。你愿意换个说法再试一次吗？", "reply")
                        }
                        val txt = p.s("text")
                        if (txt.isNotEmpty()) contentBuf.append(txt)
                    }
                }
                "reasoning" -> {
                    val summaries = item.optJSONArray("summary")
                    var addedSummary = false
                    if (summaries != null) {
                        for (j in 0 until summaries.length()) {
                            val s = summaries.optJSONObject(j)?.s("text").orEmpty().trim()
                            if (s.isNotBlank()) {
                                if (reasoningBuf.isNotEmpty()) reasoningBuf.append("\n\n")
                                reasoningBuf.append(s)
                                addedSummary = true
                            }
                        }
                    }
                    if (!addedSummary) {
                        val contentParts = item.optJSONArray("content")
                        if (contentParts != null) {
                            for (j in 0 until contentParts.length()) {
                                val s = contentParts.optJSONObject(j)?.s("text").orEmpty().trim()
                                if (s.isNotBlank()) {
                                    if (reasoningBuf.isNotEmpty()) reasoningBuf.append("\n\n")
                                    reasoningBuf.append(s)
                                }
                            }
                        }
                    }
                }
                "function_call" -> {
                    val name = item.s("name").trim()
                    if (name.isNotBlank()) {
                        val cid = item.s("call_id").ifBlank { item.s("id").ifBlank { "call_${calls.size + 1}" } }
                        val args = item.s("arguments", "{}")
                        calls.add(AgentToolCall(id = cid, name = name, argumentsRaw = args))
                    }
                }
            }
        }
        val finalContent = contentBuf.toString().ifBlank { root.s("output_text") }
        AgentChatTurn(content = finalContent, reasoning = reasoningBuf.toString(), toolCalls = calls)
    } catch (e: AiUnavailable) {
        throw e
    } catch (_: JSONException) {
        throw AiUnavailable("AI 这次没有给出完整回复。要再试一次吗？")
    }
}

/**
 * 解析 OpenAI 官方 Responses API（/v1/responses）语义化 SSE 流：
 * 支持多段思考摘要流（reasoning_summary_part.added/done、reasoning_summary_text.delta/done、reasoning_text.delta）、
 * 正文流（response.output_text.delta）与多工具并发调用流（item_id + output_index 双键映射）。
 */
internal fun parseResponsesSseStream(
    reader: java.io.BufferedReader,
    onReasoningDelta: (String) -> Unit = {},
    onContentDelta: (String) -> Unit = {}
): AgentChatTurn {
    val contentBuf = StringBuilder()
    val reasoningBuf = StringBuilder()
    var lastReasoningEmit = 0
    var lastContentEmit = 0
    var currentSummaryPartHadDelta = false
    val callBuilders = linkedMapOf<String, Triple<String, String, StringBuilder>>()
    val outputIndexToKey = mutableMapOf<Int, String>()
    val callOrder = mutableListOf<String>()
    var completedFallback: AgentChatTurn? = null

    fun ensureReasoningParagraphBreak() {
        if (reasoningBuf.isEmpty()) return
        val tail = reasoningBuf.toString()
        when {
            tail.endsWith("\n\n") -> Unit
            tail.endsWith("\n") -> reasoningBuf.append('\n')
            else -> reasoningBuf.append("\n\n")
        }
    }

    fun appendReasoningChunk(delta: String, forceEmit: Boolean = false) {
        if (delta.isEmpty() || reasoningBuf.length >= 16_000) return
        reasoningBuf.append(delta)
        if (forceEmit || reasoningBuf.length - lastReasoningEmit >= 12 || delta.contains('\n') || delta.contains("**")) {
            lastReasoningEmit = reasoningBuf.length
            onReasoningDelta(reasoningBuf.toString())
        }
    }

    fun shouldStreamContent(text: String): Boolean {
        val s = text.trimStart()
        if (s.isEmpty()) return false
        if (s.startsWith("{") || s.startsWith("```json")) return false
        return callBuilders.isEmpty()
    }

    while (true) {
        val line = reader.readLine() ?: break
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith(":") || trimmed.startsWith("event:")) continue
        if (!trimmed.startsWith("data:")) continue
        val payload = trimmed.removePrefix("data:").trim()
        if (payload == "[DONE]") break
        val evt = runCatching { JSONObject(payload) }.getOrNull() ?: continue
        when (evt.s("type")) {
            "response.reasoning_summary_part.added" -> {
                ensureReasoningParagraphBreak()
                currentSummaryPartHadDelta = false
            }
            "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                val delta = evt.s("delta")
                if (delta.isNotEmpty()) {
                    currentSummaryPartHadDelta = true
                    appendReasoningChunk(delta)
                }
            }
            "response.reasoning_summary_text.done" -> {
                val fullText = evt.s("text").trim()
                if (!currentSummaryPartHadDelta && fullText.isNotBlank()) {
                    ensureReasoningParagraphBreak()
                    appendReasoningChunk(fullText, forceEmit = true)
                }
                currentSummaryPartHadDelta = false
            }
            "response.reasoning_summary_part.done" -> {
                val fullText = evt.optJSONObject("part")?.s("text").orEmpty().trim()
                if (!currentSummaryPartHadDelta && fullText.isNotBlank()) {
                    ensureReasoningParagraphBreak()
                    appendReasoningChunk(fullText, forceEmit = true)
                }
                currentSummaryPartHadDelta = false
            }
            "response.output_text.delta" -> {
                val delta = evt.s("delta")
                if (delta.isNotEmpty() && contentBuf.length < 1_500_000) {
                    contentBuf.append(delta)
                    val snap = contentBuf.toString()
                    if (shouldStreamContent(snap) && (contentBuf.length - lastContentEmit >= 10 || delta.contains('\n'))) {
                        lastContentEmit = contentBuf.length
                        onContentDelta(snap)
                    }
                }
            }
            "response.output_item.added" -> {
                val item = evt.optJSONObject("item") ?: continue
                if (item.s("type") == "function_call") {
                    val outIdx = evt.optInt("output_index", -1)
                    val key = item.s("id").ifBlank { item.s("call_id").ifBlank { "idx_$outIdx" } }
                    val callId = item.s("call_id").ifBlank { key }
                    val name = item.s("name").trim()
                    if (outIdx >= 0) outputIndexToKey[outIdx] = key
                    if (key !in callBuilders) callOrder.add(key)
                    callBuilders[key] = Triple(callId, name, StringBuilder(item.s("arguments")))
                }
            }
            "response.function_call_arguments.delta" -> {
                val itemId = evt.s("item_id")
                val outIdx = evt.optInt("output_index", -1)
                val key = when {
                    itemId.isNotBlank() && itemId in callBuilders -> itemId
                    outIdx >= 0 && outIdx in outputIndexToKey -> outputIndexToKey.getValue(outIdx)
                    itemId.isNotBlank() -> itemId
                    else -> "idx_$outIdx"
                }
                val delta = evt.s("delta")
                val existing = callBuilders[key]
                if (existing != null && delta.isNotEmpty()) {
                    existing.third.append(delta)
                }
            }
            "response.output_item.done" -> {
                val item = evt.optJSONObject("item") ?: continue
                if (item.s("type") == "function_call") {
                    val outIdx = evt.optInt("output_index", -1)
                    val key = item.s("id").ifBlank {
                        if (outIdx >= 0) outputIndexToKey[outIdx].orEmpty() else ""
                    }.ifBlank { item.s("call_id").ifBlank { "idx_$outIdx" } }
                    val callId = item.s("call_id").ifBlank { key }
                    val name = item.s("name").trim()
                    val fullArgs = item.s("arguments")
                    if (outIdx >= 0) outputIndexToKey[outIdx] = key
                    if (key !in callBuilders) callOrder.add(key)
                    val prev = callBuilders[key]
                    val argsBuf = if (fullArgs.isNotBlank()) StringBuilder(fullArgs) else (prev?.third ?: StringBuilder())
                    callBuilders[key] = Triple(callId, name.ifBlank { prev?.second.orEmpty() }, argsBuf)
                }
            }
            "response.refusal.delta" -> {
                throw AiUnavailable("AI 没有处理这次请求。你愿意换个说法再试一次吗？", "reply")
            }
            "response.failed" -> {
                val msg = evt.optJSONObject("response")?.optJSONObject("error")?.s("message").orEmpty()
                throw AiUnavailable(if (msg.isNotBlank()) "AI 返回错误：$msg" else "AI 这次未能完成响应，请重试。")
            }
            "response.completed" -> {
                evt.optJSONObject("response")?.let { resp ->
                    completedFallback = runCatching { parseResponsesTurnResponse(resp.toString()) }.getOrNull()
                }
            }
        }
    }

    val streamedCalls = callOrder.mapNotNull { key ->
        val (cid, name, args) = callBuilders[key] ?: return@mapNotNull null
        if (name.isBlank()) null else AgentToolCall(id = cid, name = name, argumentsRaw = args.toString().ifBlank { "{}" })
    }
    val finalReasoning = reasoningBuf.toString().trim().ifBlank { completedFallback?.reasoning.orEmpty().trim() }
    if (finalReasoning.isNotEmpty() && finalReasoning.length != lastReasoningEmit) {
        onReasoningDelta(finalReasoning)
    }
    val finalContent = contentBuf.toString().ifBlank { completedFallback?.content.orEmpty() }
    val finalCalls = streamedCalls.ifEmpty { completedFallback?.toolCalls.orEmpty() }
    if (finalContent.isNotEmpty() && finalContent.length != lastContentEmit && finalCalls.isEmpty() && shouldStreamContent(finalContent)) {
        onContentDelta(finalContent)
    }
    return AgentChatTurn(content = finalContent, reasoning = finalReasoning, toolCalls = finalCalls)
}

/**
 * 解析 OpenAI 兼容 SSE 流式响应：实时回调思考过程（reasoning_content / reasoning）
 * 以及面向用户的自然语言回复正文（跳过原始工具协议 JSON 片段），
 * 同时完整拼接 content 与分片 tool_calls，并保留 reasoning_content 兼容多轮思考协议。
 */
internal fun parseSseStream(
    reader: java.io.BufferedReader,
    onReasoningDelta: (String) -> Unit = {},
    onContentDelta: (String) -> Unit = {}
): AgentChatTurn {
    val contentBuf = StringBuilder()
    val reasoningBuf = StringBuilder()
    var lastEmittedLen = 0
    var lastContentEmittedLen = 0
    val callBuilders = linkedMapOf<Int, Triple<StringBuilder, StringBuilder, StringBuilder>>()
    var finishReason = ""

    fun shouldStreamContent(text: String): Boolean {
        val s = text.trimStart()
        if (s.isEmpty()) return false
        if (s.startsWith("{") || s.startsWith("```json")) return false
        return callBuilders.isEmpty()
    }

    while (true) {
        val line = reader.readLine() ?: break
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith(":")) continue
        if (!trimmed.startsWith("data:")) continue
        val payload = trimmed.removePrefix("data:").trim()
        if (payload == "[DONE]") break
        val chunk = runCatching { JSONObject(payload) }.getOrNull() ?: continue
        val choices = chunk.optJSONArray("choices") ?: continue
        if (choices.length() == 0) continue
        val choice = choices.optJSONObject(0) ?: continue
        choice.s("finish_reason").takeIf(String::isNotBlank)?.let { finishReason = it }
        if (finishReason in setOf("content_filter", "refusal")) {
            throw AiUnavailable("AI 没有处理这次请求。你愿意换个说法再试一次吗？", "reply")
        }
        val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message") ?: continue
        val rPart = delta.s("reasoning_content").ifBlank { delta.s("reasoning") }
        if (rPart.isNotEmpty() && reasoningBuf.length < 16_000) {
            reasoningBuf.append(rPart)
            if (reasoningBuf.length - lastEmittedLen >= 24 || rPart.contains('\n')) {
                lastEmittedLen = reasoningBuf.length
                onReasoningDelta(reasoningBuf.toString())
            }
        }
        val cPart = delta.s("content")
        if (cPart.isNotEmpty() && contentBuf.length < 1_500_000) {
            contentBuf.append(cPart)
            val snapshot = contentBuf.toString()
            if (shouldStreamContent(snapshot) && (contentBuf.length - lastContentEmittedLen >= 10 || cPart.contains('\n'))) {
                lastContentEmittedLen = contentBuf.length
                onContentDelta(snapshot)
            }
        }
        val tcArr = delta.optJSONArray("tool_calls")
        if (tcArr != null) {
            for (i in 0 until tcArr.length()) {
                val tc = tcArr.optJSONObject(i) ?: continue
                val idx = tc.optInt("index", i)
                val triple = callBuilders.getOrPut(idx) { Triple(StringBuilder(), StringBuilder(), StringBuilder()) }
                tc.s("id").takeIf(String::isNotBlank)?.let {
                    if (triple.first.isEmpty()) triple.first.append(it)
                }
                tc.optJSONObject("function")?.let { fn ->
                    fn.s("name").takeIf(String::isNotBlank)?.let { triple.second.append(it) }
                    val rawArgs = fn.opt("arguments")
                    when (rawArgs) {
                        is String -> if (rawArgs.isNotEmpty()) triple.third.append(rawArgs)
                        is JSONObject -> triple.third.append(rawArgs.toString())
                    }
                }
            }
        }
    }

    val finalReasoning = reasoningBuf.toString()
    if (finalReasoning.isNotEmpty() && finalReasoning.length != lastEmittedLen) {
        onReasoningDelta(finalReasoning)
    }
    val finalContent = contentBuf.toString()
    if (finalContent.isNotEmpty() && finalContent.length != lastContentEmittedLen && shouldStreamContent(finalContent)) {
        onContentDelta(finalContent)
    }
    val calls = callBuilders.entries.sortedBy { it.key }.mapIndexedNotNull { pos, (_, triple) ->
        val name = triple.second.toString().trim()
        if (name.isBlank()) null
        else AgentToolCall(
            id = triple.first.toString().ifBlank { "call_${pos + 1}" },
            name = name,
            argumentsRaw = triple.third.toString().ifBlank { "{}" }
        )
    }
    val rawMessage = obj("role" to "assistant", "content" to contentBuf.toString().ifBlank { null }).apply {
        if (finalReasoning.isNotBlank()) put("reasoning_content", finalReasoning)
        if (calls.isNotEmpty()) {
            val arr = JSONArray()
            calls.forEach { tc ->
                arr.put(
                    obj(
                        "id" to tc.id,
                        "type" to "function",
                        "function" to obj("name" to tc.name, "arguments" to tc.argumentsRaw)
                    )
                )
            }
            put("tool_calls", arr)
        }
    }
    return AgentChatTurn(
        content = contentBuf.toString(),
        reasoning = finalReasoning,
        toolCalls = calls,
        rawMessage = rawMessage
    )
}
