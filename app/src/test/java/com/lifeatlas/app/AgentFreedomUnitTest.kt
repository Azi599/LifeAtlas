package com.lifeatlas.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AgentFreedomUnitTest {

    @Test
    fun thinkingLevelMapsAcrossAllProvidersWithoutForcingOff() {
        // DeepSeek 开启高思考时发 thinking.type=enabled，且不注入旧 safety_check 或硬锁 temperature
        val dsHigh = obj("model" to "deepseek-chat")
        applyThinkingParameters(
            dsHigh,
            AiConfig(AiConfig.DEEPSEEK_ENDPOINT, "k", "deepseek-chat", ThinkingLevel.HIGH),
            "api.deepseek.com"
        )
        assertEquals("enabled", dsHigh.getJSONObject("thinking").s("type"))
        assertFalse(dsHigh.has("safety_check"))
        assertFalse(dsHigh.has("temperature"))

        // DeepSeek 关闭思考时发 thinking.type=disabled
        val dsOff = obj("model" to "deepseek-chat")
        applyThinkingParameters(
            dsOff,
            AiConfig(AiConfig.DEEPSEEK_ENDPOINT, "k", "deepseek-chat", ThinkingLevel.OFF),
            "api.deepseek.com"
        )
        assertEquals("disabled", dsOff.getJSONObject("thinking").s("type"))

        // OpenAI / Gemini OpenAI 兼容端点发 reasoning_effort，含超高 xhigh 及阶梯降级
        val oaiXhigh = obj("model" to "gpt-5")
        applyThinkingParameters(
            oaiXhigh,
            AiConfig(AiConfig.OPENAI_ENDPOINT, "k", "gpt-5", ThinkingLevel.XHIGH),
            "api.openai.com"
        )
        assertEquals("xhigh", oaiXhigh.s("reasoning_effort"))
        assertTrue(downgradeThinkingParameters(oaiXhigh))
        assertEquals("high", oaiXhigh.s("reasoning_effort"))
        assertFalse(downgradeThinkingParameters(oaiXhigh))

        val oaiMed = obj("model" to "gpt-5")
        applyThinkingParameters(
            oaiMed,
            AiConfig(AiConfig.OPENAI_ENDPOINT, "k", "gpt-5", ThinkingLevel.MEDIUM),
            "api.openai.com"
        )
        assertEquals("medium", oaiMed.s("reasoning_effort"))

        val gemHigh = obj("model" to "gemini-2.5-pro")
        applyThinkingParameters(
            gemHigh,
            AiConfig(AiConfig.GEMINI_OPENAI_ENDPOINT, "k", "gemini-2.5-pro", ThinkingLevel.HIGH),
            "generativelanguage.googleapis.com"
        )
        assertEquals("high", gemHigh.s("reasoning_effort"))

        // DashScope / 通义千问发 enable_thinking + thinking_budget（超高 32768 可阶梯降级至 16384）
        val qwenXhigh = obj("model" to "qwen3-max")
        applyThinkingParameters(
            qwenXhigh,
            AiConfig(AiConfig.DASHSCOPE_ENDPOINT, "k", "qwen3-max", ThinkingLevel.XHIGH),
            "dashscope.aliyuncs.com"
        )
        assertTrue(qwenXhigh.getBoolean("enable_thinking"))
        assertEquals(32768, qwenXhigh.getInt("thinking_budget"))
        assertTrue(downgradeThinkingParameters(qwenXhigh))
        assertEquals(16384, qwenXhigh.getInt("thinking_budget"))
        assertFalse(downgradeThinkingParameters(qwenXhigh))

        // DEFAULT 模式不强行覆盖服务商参数
        val defBody = obj("model" to "deepseek-chat")
        applyThinkingParameters(
            defBody,
            AiConfig(AiConfig.DEEPSEEK_ENDPOINT, "k", "deepseek-chat", ThinkingLevel.DEFAULT),
            "api.deepseek.com"
        )
        assertFalse(defBody.has("thinking"))
        assertFalse(defBody.has("reasoning_effort"))

        // stripThinkingParameters 剥离降级干净
        assertTrue(stripThinkingParameters(qwenXhigh))
        assertFalse(qwenXhigh.has("enable_thinking"))
        assertFalse(qwenXhigh.has("thinking_budget"))
        assertFalse(stripThinkingParameters(qwenXhigh))
    }

    @Test
    fun agentToolsDefinitionsAndNormalizationCoverPersonalDataCapabilities() {
        val defs = AgentTools.definitions()
        val names = (0 until defs.length()).map { defs.getJSONObject(it).getJSONObject("function").s("name") }.toSet()
        assertTrue(
            setOf(
                "query_records", "check_finance", "explore_data", "explore_sources",
                "analyze_data", "search_objects", "workspace_files", "check_utilities",
                "user_memory", "commit_plan", "ask_user"
            ).all { it in names }
        )
        assertEquals("finance.overview", AgentTools.resolveReadToolCall("check_finance", obj("mode" to "overview"))?.first)
        assertEquals("finance.overview", AgentTools.resolveReadToolCall("check_finance", obj("mode" to "balance"))?.first)
        assertEquals("finance.balance", AgentTools.resolveReadToolCall("check_finance", obj("mode" to "balance", "account" to "微信"))?.first)
        assertEquals("finance.cashflow", AgentTools.resolveReadToolCall("check_finance", obj("mode" to "cashflow"))?.first)
        assertEquals("atlas.readFile", AgentTools.resolveReadToolCall("workspace_files", obj("mode" to "read", "id" to "f1"))?.first)
        assertEquals("atlas.listFiles", AgentTools.resolveReadToolCall("workspace_files", obj("mode" to "list"))?.first)

        val normalized = AgentTools.normalizeCommitPlan(
            obj(
                "steps" to JSONArray().put(
                    obj("actionId" to "atlas.record", "args" to obj("metricId" to "m1", "value" to "6102.72"))
                )
            )
        )
        assertEquals("执行操作", normalized.s("title"))
        assertTrue(normalized.getBoolean("summarize"))
        assertEquals("s1", normalized.getJSONArray("steps").getJSONObject(0).s("stepId"))

        // 带直出 reply 时默认不再强制二次总结
        val withReply = AgentTools.normalizeCommitPlan(
            obj(
                "reply" to "已记好微信 702.07 元、银行存款 6102 元。",
                "steps" to JSONArray().put(obj("actionId" to "atlas.record", "args" to obj("metricId" to "m1", "value" to "6102")))
            )
        )
        assertFalse(withReply.getBoolean("summarize"))
    }

    @Test
    fun sseStreamParsesReasoningDeltasAndFragmentedToolCalls() {
        val sse = """
            data: {"choices":[{"delta":{"reasoning_content":"先算差额：6804.07 - 702.07 = 6102 元。\n"}}]}

            data: {"choices":[{"delta":{"reasoning_content":"库里已有微信存款，直接复用并记录。"}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_abc","type":"function","function":{"name":"commit_plan","arguments":"{\"title\":\"记录存款\","}}]}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"steps\":[]}"}}]}}]}

            data: [DONE]
        """.trimIndent()
        val deltas = mutableListOf<String>()
        val turn = sse.reader().buffered().use { reader ->
            parseSseStream(reader, onReasoningDelta = { deltas.add(it) })
        }
        assertTrue("应实时回调思考增量", deltas.isNotEmpty())
        assertTrue(turn.reasoning.contains("6804.07 - 702.07 = 6102"))
        assertTrue(turn.reasoning.contains("库里已有微信存款"))
        assertEquals(1, turn.toolCalls.size)
        assertEquals("call_abc", turn.toolCalls[0].id)
        assertEquals("commit_plan", turn.toolCalls[0].name)
        assertEquals("""{"title":"记录存款","steps":[]}""", turn.toolCalls[0].argumentsRaw)
        assertEquals(turn.reasoning, turn.rawMessage?.s("reasoning_content"))
    }

    @Test
    fun sseStreamEmitsNaturalContentDeltasAndFiltersRawJsonProtocol() {
        val naturalSse = """
            data: {"choices":[{"delta":{"reasoning_content":"整理本周财务结论\n"}}]}

            data: {"choices":[{"delta":{"content":"## 本周资产小结\n"}}]}

            data: {"choices":[{"delta":{"content":"- **总资产**：6804.07 元\n"}}]}

            data: {"choices":[{"delta":{"content":"- 微信占比约 10.3%"}}]}

            data: [DONE]
        """.trimIndent()
        val reasonDeltas = mutableListOf<String>()
        val contentDeltas = mutableListOf<String>()
        val naturalTurn = naturalSse.reader().buffered().use { reader ->
            parseSseStream(reader, onReasoningDelta = { reasonDeltas.add(it) }, onContentDelta = { contentDeltas.add(it) })
        }
        assertTrue("应实时回调思考流", reasonDeltas.isNotEmpty())
        assertTrue("自然中文回复应触发实时打字流", contentDeltas.size >= 2)
        assertTrue(contentDeltas.last().contains("微信占比约 10.3%"))
        assertTrue(naturalTurn.content.contains("本周资产小结"))

        // 原始 JSON 计划不应被当成自然正文流式打印给用户看
        val jsonSse = """
            data: {"choices":[{"delta":{"content":"{\"title\":\"记账\","}}]}

            data: {"choices":[{"delta":{"content":"\"steps\":[]}"}}]}

            data: [DONE]
        """.trimIndent()
        val jsonContentDeltas = mutableListOf<String>()
        val jsonTurn = jsonSse.reader().buffered().use { reader ->
            parseSseStream(reader, onContentDelta = { jsonContentDeltas.add(it) })
        }
        assertTrue("原始 JSON 协议块不得暴露到流式正文区", jsonContentDeltas.isEmpty())
        assertTrue(jsonTurn.content.startsWith("{"))
    }

    @Test
    fun chatMarkdownParserHandlesStructuredBlocksAndStreamingHalfOpenSyntax() {
        val md = """
            ## 资产核对结果
            > 按你偏好的简洁口径，仅记录具体资金账户。
            - **微信存款**：`702.07 元`
            - **银行存款**：`6102.00 元`

            1. 核对账本无重复项
            2. 差额已自动对齐

            | 账户 | 余额 |
            | --- | --- |
            | 微信存款 | 702.07 元 |
            | 银行存款 | 6102.00 元 |
        """.trimIndent()
        val blocks = parseChatMarkdownBlocks(md)
        assertTrue(blocks.any { it is ChatMdBlock.Heading && it.level == 2 && it.text == "资产核对结果" })
        assertTrue(blocks.any { it is ChatMdBlock.Quote })
        assertTrue(blocks.any { it is ChatMdBlock.BulletList && it.items.size == 2 })
        assertTrue(blocks.any { it is ChatMdBlock.OrderedList && it.items.size == 2 })
        val table = blocks.filterIsInstance<ChatMdBlock.Table>().single()
        assertEquals(listOf("账户", "余额"), table.headers)
        assertEquals(2, table.rows.size)

        // 流式未闭合粗体和代码块必须容错，绝不抛出异常
        val partial = parseChatMarkdownBlocks("正在整理 **未闭合加粗\n```kotlin\nval x = 1")
        assertTrue(partial.isNotEmpty())
        val inline = parseInlineMarkdown("含 **加粗**、`代码` 与 **半截")
        assertTrue(inline.text.contains("加粗"))
        assertTrue(inline.text.contains("代码"))
    }

    @Test
    fun stripHistoryImagesPreservesCurrentTurnImageAndAllText() {
        val histUserWithImg = obj(
            "role" to "user",
            "content" to JSONArray()
                .put(obj("type" to "text", "text" to "还有2.5元饮水"))
                .put(obj("type" to "text", "text" to "（上文附带的第 1 张图片）"))
                .put(obj("type" to "image_url", "image_url" to obj("url" to "data:image/jpeg;base64,OLD")))
        )
        val histAssistant = obj("role" to "assistant", "content" to "已记好饮水 2.5 元。")
        val curUserWithImg = obj(
            "role" to "user",
            "content" to JSONArray()
                .put(obj("type" to "text", "text" to "再看下这张新图"))
                .put(obj("type" to "image_url", "image_url" to obj("url" to "data:image/jpeg;base64,NEW")))
        )
        val body = obj(
            "messages" to JSONArray()
                .put(obj("role" to "system", "content" to "sys"))
                .put(histUserWithImg)
                .put(histAssistant)
                .put(curUserWithImg)
        )
        assertTrue(stripHistoryImagesFromBody(body))
        val msgs = body.getJSONArray("messages")
        val strippedHist = msgs.getJSONObject(1)
        assertTrue("历史消息图片应降级为纯文本标注", strippedHist.optJSONArray("content") == null)
        assertTrue(strippedHist.s("content").contains("还有2.5元饮水"))
        assertTrue(strippedHist.s("content").contains("1 张历史图片"))
        val keptCur = msgs.getJSONObject(3)
        assertNotNull("当前轮图片必须完整保留", keptCur.optJSONArray("content"))
        assertEquals("data:image/jpeg;base64,NEW", keptCur.getJSONArray("content").getJSONObject(1).getJSONObject("image_url").s("url"))
        assertFalse("二次调用不应再有历史图可剥离", stripHistoryImagesFromBody(body))
    }
}
