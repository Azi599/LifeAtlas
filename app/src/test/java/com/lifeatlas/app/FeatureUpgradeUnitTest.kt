package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class FeatureUpgradeUnitTest {

    @Test
    fun localBriefingStreakAndWeeklyShiftRulesAreAccurate() {
        val today = LocalDate.of(2026, 11, 24)
        // 连续 4 天截至昨天仍算连续
        val days = listOf(
            today.minusDays(4),
            today.minusDays(3),
            today.minusDays(2),
            today.minusDays(1)
        )
        assertEquals(4, computeStreakDays(days, today))
        // 断更 2 天后归零
        assertEquals(0, computeStreakDays(listOf(today.minusDays(3), today.minusDays(2)), today))

        // 周波动：前 4 周合计 400（周均 100），近 7 天 160 -> +60%
        val shift = computeWeeklyShiftRatio(BigDecimal("160"), BigDecimal("400"), priorActiveWeeks = 3)
        assertNotNull(shift)
        assertEquals(0.60, shift!!, 0.01)

        // 冷启动仅 1 周数据不触发误报
        assertNull(computeWeeklyShiftRatio(BigDecimal("160"), BigDecimal("400"), priorActiveWeeks = 1))
    }

    @Test
    fun starMapCorrelationComputesExactPearsonAndHandlesSparseOverlap() {
        val d1 = LocalDate.of(2026, 11, 1)
        val left = mapOf(
            d1 to BigDecimal("10"),
            d1.plusDays(1) to BigDecimal("20"),
            d1.plusDays(2) to BigDecimal("30"),
            d1.plusDays(3) to BigDecimal("40")
        )
        val rightPos = mapOf(
            d1 to BigDecimal("2"),
            d1.plusDays(1) to BigDecimal("4"),
            d1.plusDays(2) to BigDecimal("6"),
            d1.plusDays(3) to BigDecimal("8")
        )
        val resPos = computeStarMapCorrelation(left, rightPos)
        assertEquals(4, resPos.pairedDays)
        assertNotNull(resPos.pearsonR)
        assertEquals(1.0, resPos.pearsonR!!, 1e-6)

        val rightNeg = mapOf(
            d1 to BigDecimal("80"),
            d1.plusDays(1) to BigDecimal("60"),
            d1.plusDays(2) to BigDecimal("40"),
            d1.plusDays(3) to BigDecimal("20")
        )
        val resNeg = computeStarMapCorrelation(left, rightNeg)
        assertEquals(-1.0, resNeg.pearsonR!!, 1e-6)

        // 少于 3 天共同日期不给虚高相关系数
        val sparse = computeStarMapCorrelation(left, mapOf(d1 to BigDecimal("1"), d1.plusDays(1) to BigDecimal("2")))
        assertNull(sparse.pearsonR)
    }

    @Test
    fun markdownReportParserHandlesHeadingsQuotesBulletsTablesAndExactOffsets() {
        val md = """
            # 月度生活总览
            > 核心结论：查看依据
            - 餐饮支出 420 元
            | 项目 | 金额 |
            | --- | --- |
            | 午餐 | 32 |
            | 咖啡 | 18 |
            普通段落结束
        """.trimIndent()
        val blocks = parseReportMarkdownBlocks(md, baseOffset = 0)
        assertTrue(blocks.any { it is ReportMarkdownBlock.Heading && it.level == 1 && it.text == "月度生活总览" })
        val quote = blocks.filterIsInstance<ReportMarkdownBlock.Quote>().single()
        assertEquals("核心结论：查看依据", md.substring(quote.startOffset, quote.endOffset))
        val bullet = blocks.filterIsInstance<ReportMarkdownBlock.Bullet>().single()
        assertEquals("餐饮支出 420 元", md.substring(bullet.startOffset, bullet.endOffset))
        val table = blocks.filterIsInstance<ReportMarkdownBlock.Table>().single()
        assertEquals(listOf("项目", "金额"), table.headers)
        assertEquals(2, table.rows.size)
        assertEquals(listOf("咖啡", "18"), table.rows[1])
    }

    @Test
    fun receiptBatchDateMetricAndRowRemovalStayConsistent() {
        val plan = obj(
            "title" to "小票核对",
            "steps" to JSONArray()
                .put(obj("stepId" to "s1", "actionId" to "atlas.record", "args" to obj("metricId" to "m1", "value" to "18.5", "date" to "2026-11-20")))
                .put(obj("stepId" to "s2", "actionId" to "atlas.record", "args" to obj("metricId" to "m1", "value" to "32.0", "date" to "2026-11-21")))
                .put(obj("stepId" to "s3", "actionId" to "atlas.record", "args" to obj("metricId" to "m2", "value" to "99.0", "date" to "2026-11-21")))
        )
        val dated = batchUpdateRecordDate(plan, "2026-11-24")
        val datedSteps = dated.getJSONArray("steps").objects()
        assertTrue(datedSteps.all { it.getJSONObject("args").s("date") == "2026-11-24" })

        val reassigned = batchUpdateRecordMetric(dated, "m9")
        val metricSteps = reassigned.getJSONArray("steps").objects()
        assertTrue(metricSteps.all { it.getJSONObject("args").s("metricId") == "m9" && it.optBoolean("metricConfirmed") })

        val trimmed = removeRecordStepAt(reassigned, 2)
        assertEquals(2, trimmed.getJSONArray("steps").length())
        // 仅剩 1 条时不可再删空
        val oneLeft = removeRecordStepAt(trimmed, 1)
        assertEquals(1, oneLeft.getJSONArray("steps").length())
        val stillOne = removeRecordStepAt(oneLeft, 0)
        assertEquals(1, stillOne.getJSONArray("steps").length())
    }

    @Test
    fun flexibleReminderScheduleHandlesWeeklyAndEndOfMonthMonthlyRules() {
        val zone = ZoneId.of("Asia/Shanghai")
        // 2026-11-24 是周二（dayOfWeek = 2），规则 WEEKLY:1,3,5 08:00 -> 下次应为周三 2026-11-25 08:00
        val afterTue = LocalDate.of(2026, 11, 24).atTime(9, 0).atZone(zone).toInstant()
        val nextWeekly = reminderNextMoment(
            date = LocalDate.of(2026, 11, 1),
            time = LocalTime.of(8, 0),
            zone = zone,
            daily = false,
            repeatRule = "WEEKLY:1,3,5",
            after = afterTue
        )
        assertEquals(LocalDate.of(2026, 11, 25), nextWeekly.atZone(zone).toLocalDate())
        assertEquals(LocalTime.of(8, 0), nextWeekly.atZone(zone).toLocalTime())

        // 每月 31 日在 2027-02（平年 28 天）自动收敛到 2027-02-28
        val afterFeb1 = LocalDate.of(2027, 2, 1).atTime(10, 0).atZone(zone).toInstant()
        val nextMonthly = reminderNextMoment(
            date = LocalDate.of(2027, 1, 1),
            time = LocalTime.of(9, 30),
            zone = zone,
            daily = false,
            repeatRule = "MONTHLY:31",
            after = afterFeb1
        )
        assertEquals(LocalDate.of(2027, 2, 28), nextMonthly.atZone(zone).toLocalDate())
        assertEquals("每周一、三、五", formatRepeatRule(false, "WEEKLY:1,3,5"))
        assertEquals("每月 31 日", formatRepeatRule(false, "MONTHLY:31"))
        assertEquals("4.3万", compactStarMapTick(42680.0))
        assertEquals("1.5亿", compactStarMapTick(150_000_000.0))
        assertEquals("-28.5", compactStarMapTick(-28.5))
    }

    @Test
    fun timerBacktrackTrimDeductsAcrossMultiplePeriodsAndPreservesMinimumOneSecond() {
        val t0 = Instant.parse("2026-11-24T01:00:00Z")
        // 两段：第一段 20 分钟，第二段 15 分钟，总计 35 分钟
        val periods = listOf(
            t0 to t0.plusSeconds(20 * 60L),
            t0.plusSeconds(30 * 60L) to t0.plusSeconds(45 * 60L)
        )
        // 回溯扣除 20 分钟 -> 应删掉整段第二段（15m）并截短第一段 5m，剩第一段 15m
        val trimmed = trimTimerPeriods(periods, 20 * 60L)
        assertEquals(1, trimmed.size)
        assertEquals(t0, trimmed.single().first)
        assertEquals(t0.plusSeconds(15 * 60L), trimmed.single().second)

        // 超过总时长的回溯仍保留至少 1 秒有效记录
        val extreme = trimTimerPeriods(periods, 999 * 60L)
        assertEquals(1, extreme.size)
        assertEquals(t0.plusSeconds(1L), extreme.single().second)
    }

    @Test
    fun periodDeltaAndPreviousWindowComputeAccurately() {
        val anchor = LocalDate.of(2026, 3, 18) // Wednesday
        val week = analysisWindow("周", anchor)
        val prevWeek = previousAnalysisWindow("周", week)
        assertEquals(LocalDate.of(2026, 3, 9), prevWeek.from)
        assertEquals(LocalDate.of(2026, 3, 15), prevWeek.to)

        val mar = analysisWindow("月", anchor)
        val feb = previousAnalysisWindow("月", mar)
        assertEquals(LocalDate.of(2026, 2, 1), feb.from)
        assertEquals(LocalDate.of(2026, 2, 28), feb.to)

        val down = computePeriodDelta("周", BigDecimal("86"), BigDecimal("100"))
        assertNotNull(down)
        assertEquals("较上周 ↓14%", down!!.label)
        assertEquals(-1, down.direction)

        val flat = computePeriodDelta("月", BigDecimal("100.2"), BigDecimal("100"))
        assertNotNull(flat)
        assertEquals("较上月 持平", flat!!.label)
        assertEquals(0, flat.direction)

        val durUp = computePeriodDelta("周", BigDecimal("430"), BigDecimal("400")) { d -> "${d.toInt()} 分钟" }
        assertNotNull(durUp)
        assertEquals("较上周 +30 分钟", durUp!!.label)
        assertEquals(1, durUp.direction)

        assertNull(computePeriodDelta("周", BigDecimal("10"), null))
    }

    @Test
    fun weekdayRhythmAndDailyAverageShiftAndLagCorrelationWorkAccurately() {
        // 1. 工作日 vs 周末节律
        val points = listOf(
            LocalDate.of(2026, 11, 16) to BigDecimal("40"), // 周一
            LocalDate.of(2026, 11, 17) to BigDecimal("42"), // 周二
            LocalDate.of(2026, 11, 18) to BigDecimal("38"), // 周三
            LocalDate.of(2026, 11, 19) to BigDecimal("40"), // 周四
            LocalDate.of(2026, 11, 21) to BigDecimal("80"), // 周六
            LocalDate.of(2026, 11, 22) to BigDecimal("80")  // 周日
        )
        val rhythm = computeWeekdayRhythm(points) { "${it.stripTrailingZeros().toPlainString()} 元" }
        assertNotNull(rhythm)
        assertEquals("工作日均 40 元 · 周末均 80 元", rhythm!!.summaryText)
        assertEquals("周末 +100%", rhythm.badgeText)

        // 2. 日均波动（如睡眠时长近 7 天较前 4 周下降 20%）
        val dailyShift = computeDailyAverageShiftRatio(
            recentDayTotals = listOf(BigDecimal("360"), BigDecimal("360"), BigDecimal("360")),
            priorDayTotals = listOf(BigDecimal("450"), BigDecimal("450"), BigDecimal("450"), BigDecimal("450"), BigDecimal("450"))
        )
        assertNotNull(dailyShift)
        assertEquals(-0.20, dailyShift!!, 0.01)
        assertNull(computeDailyAverageShiftRatio(listOf(BigDecimal("360"), BigDecimal("360")), listOf(BigDecimal("450"))))

        // 3. 星图前日→次日滞后 1 天完美负相关
        val d1 = LocalDate.of(2026, 11, 1)
        val sleepByDay = mapOf(
            d1 to BigDecimal("480"),
            d1.plusDays(1) to BigDecimal("420"),
            d1.plusDays(2) to BigDecimal("360"),
            d1.plusDays(3) to BigDecimal("300")
        )
        // 次日花销：d1+1 .. d1+4 随前晚睡眠下降而上升
        val nextDaySpend = mapOf(
            d1.plusDays(1) to BigDecimal("20"),
            d1.plusDays(2) to BigDecimal("40"),
            d1.plusDays(3) to BigDecimal("60"),
            d1.plusDays(4) to BigDecimal("80")
        )
        val lagged = computeStarMapCorrelation(sleepByDay, nextDaySpend, rightLagDays = 1)
        assertEquals(4, lagged.pairedDays)
        assertEquals(1, lagged.lagDays)
        assertEquals(-1.0, lagged.pearsonR!!, 1e-6)
        assertTrue(lagged.summary.contains("前日→次日"))
        assertEquals(d1.plusDays(1), lagged.points.first().rightDay)

        // 4. 分析上下文提示词精准带入视图详情
        val starPrompt = buildAnalyticsAiPrompt(
            AnalyticsViewContext(
                viewKey = "starmap",
                title = "星图关联",
                period = "月",
                from = LocalDate.of(2026, 11, 1),
                to = LocalDate.of(2026, 11, 30),
                leftMetricTitle = "睡眠",
                rightMetricTitle = "日常花销",
                pearsonR = -0.82,
                lagDays = 1
            )
        )
        assertTrue(starPrompt.contains("睡眠") && starPrompt.contains("日常花销") && starPrompt.contains("提前 1 天") && starPrompt.contains("-0.82"))

        val metricPrompt = buildAnalyticsAiPrompt(
            AnalyticsViewContext(
                viewKey = "metric:m1",
                title = "睡眠",
                period = "周",
                from = LocalDate.of(2026, 11, 23),
                to = LocalDate.of(2026, 11, 29)
            )
        )
        assertTrue(metricPrompt.contains("睡眠") && metricPrompt.contains("2026-11-23 至 2026-11-29"))
    }

    @Test
    fun openAiOAuthPkceAuthorizeUrlAndJwtExtractionWork() {
        val (verifier, challenge) = OpenAiOAuth.generatePkcePair()
        assertTrue(verifier.length >= 43)
        assertFalse(verifier.contains("="))
        assertFalse(challenge.contains("="))
        val expectedDigest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        val expectedChallenge = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(expectedDigest)
        assertEquals(expectedChallenge, challenge)

        val dynamicUrl = OpenAiOAuth.buildAuthorizeUrl(
            clientId = OpenAiOAuth.DYNAMIC_CLIENT_ID,
            redirectUri = "http://127.0.0.1:1455/auth/callback",
            codeChallenge = challenge,
            state = "st_123",
            nonce = "nn_456",
            extAgentHostId = "urn:uuid:11111111-2222-3333-4444-555555555555"
        )
        assertTrue(dynamicUrl.startsWith(OpenAiOAuth.AUTHORIZE_ENDPOINT + "?"))
        val dynamicParams = OpenAiOAuth.parseQueryParams(dynamicUrl.substringAfter('?'))
        assertEquals("code", dynamicParams["response_type"])
        assertEquals("dynamic_agent_client", dynamicParams["client_id"])
        assertEquals("LifeAtlas", dynamicParams["agent_name_hint"])
        assertEquals("urn:uuid:11111111-2222-3333-4444-555555555555", dynamicParams["ext_agent_host_id"])
        assertEquals("S256", dynamicParams["code_challenge_method"])
        assertEquals(OpenAiOAuth.RESOURCE, dynamicParams["resource"])
        assertTrue(dynamicParams["scope"].orEmpty().contains("chatgpt.tokens.use.direct"))

        val reusedUrl = OpenAiOAuth.buildAuthorizeUrl(
            clientId = "oaiapp_existing_999",
            redirectUri = "http://127.0.0.1:1455/auth/callback",
            codeChallenge = challenge,
            state = "st_123",
            nonce = "nn_456",
            extAgentHostId = "urn:uuid:ignored"
        )
        val reusedParams = OpenAiOAuth.parseQueryParams(reusedUrl.substringAfter('?'))
        assertEquals("oaiapp_existing_999", reusedParams["client_id"])
        assertNull(reusedParams["agent_name_hint"])
        assertNull(reusedParams["ext_agent_host_id"])

        val header = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"RS256"}""".toByteArray())
        val payload = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"email":"atlas@example.com","name":"Atlas User"}""".toByteArray())
        assertEquals("atlas@example.com", OpenAiOAuth.extractAccountLabel("$header.$payload.sig"))
        assertEquals("", OpenAiOAuth.extractAccountLabel("not-a-jwt"))
    }

    @Test
    fun responsesApiEndpointNormalizationAndBodyConversionWork() {
        assertEquals(
            "https://api.openai.com/v1/responses",
            normalizedChatEndpoint("https://api.openai.com/v1/responses")
        )
        assertTrue(isResponsesApiEndpoint("https://api.openai.com/v1/responses"))
        assertFalse(isResponsesApiEndpoint("https://api.openai.com/v1/chat/completions"))

        val messages = JSONArray()
            .put(obj("role" to "system", "content" to "你是 Life Atlas 助理"))
            .put(
                obj(
                    "role" to "user",
                    "content" to JSONArray()
                        .put(obj("type" to "text", "text" to "上一张小票"))
                        .put(obj("type" to "image_url", "image_url" to obj("url" to "data:image/jpeg;base64,OLD")))
                )
            )
            .put(
                obj(
                    "role" to "assistant",
                    "content" to "正在查询",
                    "tool_calls" to JSONArray().put(
                        obj(
                            "id" to "call_1",
                            "type" to "function",
                            "function" to obj("name" to "query_records", "arguments" to """{"limit":5}""")
                        )
                    )
                )
            )
            .put(obj("role" to "tool", "tool_call_id" to "call_1", "content" to """{"count":1}"""))
            .put(
                obj(
                    "role" to "user",
                    "content" to JSONArray()
                        .put(obj("type" to "text", "text" to "这张新的"))
                        .put(obj("type" to "image_url", "image_url" to obj("url" to "data:image/jpeg;base64,NEW")))
                )
            )

        val cfg = AiConfig(
            endpoint = AiConfig.OPENAI_RESPONSES_ENDPOINT,
            key = "tok",
            model = AiConfig.OPENAI_RESPONSES_MODEL,
            thinkingLevel = ThinkingLevel.XHIGH,
            authMode = AiAuthMode.CHATGPT_OAUTH
        )
        val body = buildResponsesApiBody(messages, cfg, includeTools = true, stream = true)
        assertEquals("你是 Life Atlas 助理", body.s("instructions"))
        assertEquals(AiConfig.OPENAI_RESPONSES_MODEL, body.s("model"))
        assertEquals(false, body.optBoolean("store", true))
        assertEquals(true, body.optBoolean("stream"))
        assertEquals("xhigh", body.optJSONObject("reasoning")?.s("effort"))
        assertEquals("detailed", body.optJSONObject("reasoning")?.s("summary"))
        assertTrue((body.optJSONArray("tools")?.length() ?: 0) > 0)
        assertEquals("function", body.optJSONArray("tools")?.optJSONObject(0)?.s("type"))

        val inputs = body.getJSONArray("input")
        assertEquals("function_call", inputs.optJSONObject(2)?.s("type"))
        assertEquals("call_1", inputs.optJSONObject(2)?.s("call_id"))
        assertEquals("function_call_output", inputs.optJSONObject(3)?.s("type"))

        assertTrue(stripHistoryImagesFromResponsesBody(body))
        // 第一条历史用户消息的图片被替换为文字占位，最新一条用户消息图片仍完整保留
        val firstUserContent = inputs.getJSONObject(0).getJSONArray("content")
        assertTrue((0 until firstUserContent.length()).none { firstUserContent.getJSONObject(it).s("type") == "input_image" })
        val lastUserContent = inputs.getJSONObject(4).getJSONArray("content")
        assertTrue((0 until lastUserContent.length()).any {
            lastUserContent.getJSONObject(it).s("type") == "input_image" &&
                lastUserContent.getJSONObject(it).s("image_url") == "data:image/jpeg;base64,NEW"
        })

        // 无 system 消息且 stream=false 时，ChatGPT OAuth Responses 必须自动补齐非空 instructions 并强制 stream=true
        val minBody = buildResponsesApiBody(
            messages = JSONArray().put(obj("role" to "user", "content" to "OK")),
            config = cfg,
            includeTools = false,
            stream = false
        )
        assertTrue(minBody.s("instructions").isNotBlank())
        assertTrue(minBody.optBoolean("stream"))
        assertEquals("https://api.openai.com/v1/models", deriveModelsEndpoint("https://api.openai.com/v1/responses"))
        assertEquals(
            listOf("gpt-6.2-luna", "gpt-5.4"),
            parseAvailableModelsResponse("""{"data":[{"id":"gpt-6.2-luna","visibility":"list"},{"id":"hidden-x","visibility":"hide"},{"id":"gpt-5.4"}]}""")
        )
    }

    @Test
    fun responsesApiSseAndTurnParsingHandleReasoningTextAndToolCalls() {
        val sse = """
            event: response.reasoning_summary_text.delta
            data: {"type":"response.reasoning_summary_text.delta","delta":"先核对账户余额，再扣减今日咖啡消费。"}

            event: response.output_text.delta
            data: {"type":"response.output_text.delta","delta":"已为你记好 "}

            event: response.output_text.delta
            data: {"type":"response.output_text.delta","delta":"拿铁 18 元。"}

            event: response.output_item.added
            data: {"type":"response.output_item.added","output_index":2,"item":{"id":"fc_1","type":"function_call","call_id":"call_abc","name":"query_records","arguments":""}}

            event: response.function_call_arguments.delta
            data: {"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"{\"limit\":3}"}

            event: response.output_item.done
            data: {"type":"response.output_item.done","output_index":2,"item":{"id":"fc_1","type":"function_call","call_id":"call_abc","name":"query_records","arguments":"{\"limit\":3}"}}

            data: [DONE]
        """.trimIndent()
        val seenReasoning = mutableListOf<String>()
        val seenContent = mutableListOf<String>()
        val turn = parseResponsesSseStream(
            reader = java.io.BufferedReader(java.io.StringReader(sse)),
            onReasoningDelta = { seenReasoning.add(it) },
            onContentDelta = { seenContent.add(it) }
        )
        assertTrue(turn.reasoning.contains("先核对账户余额"))
        assertEquals("已为你记好 拿铁 18 元。", turn.content)
        assertEquals(1, turn.toolCalls.size)
        assertEquals("call_abc", turn.toolCalls.single().id)
        assertEquals("query_records", turn.toolCalls.single().name)
        assertEquals("""{"limit":3}""", turn.toolCalls.single().argumentsRaw)
        assertTrue(seenReasoning.isNotEmpty())
        assertTrue(seenContent.isNotEmpty())

        val syncJson = """
            {
              "output": [
                {"type":"reasoning","summary":[{"type":"summary_text","text":"已完成复核"}]},
                {"type":"message","content":[{"type":"output_text","text":"同步返回正常"}]},
                {"type":"function_call","call_id":"c_9","name":"user_memory","arguments":"{\"mode\":\"list\"}"}
              ]
            }
        """.trimIndent()
        val syncTurn = parseResponsesTurnResponse(syncJson)
        assertEquals("已完成复核", syncTurn.reasoning)
        assertEquals("同步返回正常", syncTurn.content)
        assertEquals("user_memory", syncTurn.toolCalls.single().name)
    }

    @Test
    fun reminderAlarmModeDefaultAndScheduleLabelWork() {
        val legacyRow = obj(
            "title" to "早睡提醒",
            "local_date" to "2026-11-26",
            "local_time" to "22:30:00",
            "daily" to 1,
            "repeat_rule" to "",
            "zone" to ZoneId.systemDefault().id
        )
        assertTrue(isReminderAlarmMode(legacyRow))
        val legacyLabel = reminderSchedule(legacyRow)
        assertTrue(legacyLabel.contains("每天 22:30"))
        assertTrue(legacyLabel.contains("闹铃"))
        assertFalse(legacyLabel.contains("22:30:00"))

        val notifyRow = obj(
            "title" to "喝水",
            "local_date" to "2026-11-26",
            "local_time" to "15:00",
            "daily" to 0,
            "repeat_rule" to "WEEKLY:1,3,5",
            "alarm_mode" to 0,
            "zone" to ZoneId.systemDefault().id
        )
        assertFalse(isReminderAlarmMode(notifyRow))
        val notifyLabel = reminderSchedule(notifyRow)
        assertTrue(notifyLabel.contains("每周一、三、五 15:00"))
        assertTrue(notifyLabel.contains("普通通知"))
    }

    @Test
    fun loopbackOAuthCallbackIgnoresIdlePreconnectAndReadsFullHeaders() = kotlinx.coroutines.runBlocking {
        val server = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        // 模拟 Chromium/vivo 浏览器：先连一条 0 字节预热空连接挂着，再从第二条连接发带多行请求头的真实回调
        val idlePreconnect = java.net.Socket("127.0.0.1", port)
        val callbackThread = Thread {
            Thread.sleep(80)
            java.net.Socket("127.0.0.1", port).use { real ->
                val req = buildString {
                    append("GET /auth/callback?code=auth_code_999&state=st_ok&client_id=oaiapp_real HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:$port\r\n")
                    append("User-Agent: VivoBrowser/Test\r\n")
                    append("Accept: text/html\r\n\r\n")
                }
                real.getOutputStream().write(req.toByteArray(Charsets.UTF_8))
                real.getOutputStream().flush()
                val resp = real.getInputStream().bufferedReader().readText()
                assertTrue(resp.contains("200 OK"))
                assertTrue(resp.contains("ChatGPT 授权成功"))
            }
        }
        callbackThread.start()
        try {
            val params = OpenAiOAuth.awaitLoopbackCallback(server, timeoutMs = 5_000L)
            assertEquals("auth_code_999", params["code"])
            assertEquals("st_ok", params["state"])
            assertEquals("oaiapp_real", params["client_id"])
            callbackThread.join(3_000)
        } finally {
            runCatching { idlePreconnect.close() }
            runCatching { server.close() }
        }
    }

    @Test
    fun quickRecordSingleSourceOfTruthAndExcludesAccountChange() {
        val expense = obj("id" to "m_exp", "type" to "METRIC", "title" to "日常花销",
            "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense").toString())
        val balance = obj("id" to "m_bal", "type" to "METRIC", "title" to "微信存款",
            "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance").toString())
        val ledger = obj("id" to "m_led", "type" to "METRIC", "title" to "微信存款流水",
            "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "accountChange").toString())
        val sleep = obj("id" to "m_slp", "type" to "METRIC", "title" to "睡眠",
            "config" to obj("kind" to "ALLOCATION", "unit" to "小时", "role" to "sleep").toString())
        val income = obj("id" to "m_inc", "type" to "METRIC", "title" to "红包收入",
            "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "income").toString())

        assertTrue(isQuickMetric(expense))
        assertTrue(isQuickMetric(balance))
        assertFalse("内部账户流水副指标不应出现在快捷项中", isQuickMetric(ledger))
        assertTrue(isQuickMetric(sleep))
        assertTrue(isQuickMetric(income))

        val allAvailable = listOf(
            "m_exp" to "日常花销",
            "m_bal" to "微信存款",
            "m_slp" to "睡眠",
            "m_inc" to "红包收入"
        )
        val balanceIds = setOf("m_bal")
        val autoConfig = QuickRecordConfig(enabled = true, customized = false)

        val homeVisible = resolveQuickChoices(allAvailable, autoConfig, excludedAutoIds = balanceIds)
            .take(3).map { it.first }
        val dialogChecked = initialCheckedQuickIds(allAvailable, autoConfig, autoLimit = 3, excludedAutoIds = balanceIds)
        assertEquals("首页自动推荐与管理弹窗初始勾选必须 100% 一致", homeVisible, dialogChecked)
        assertFalse("自动推荐与初始勾选都不应误含余额快照", "m_bal" in dialogChecked)
        assertEquals(listOf("m_exp", "m_slp", "m_inc"), dialogChecked)

        // 用户手动勾选包含已归档死 ID 时，展示与摘要自动清理死 ID
        val customWithDead = QuickRecordConfig(enabled = true, customized = true, selectedIds = listOf("m_inc", "m_archived_dead"))
        assertEquals(listOf("m_inc" to "红包收入"), resolveQuickChoices(allAvailable, customWithDead, excludedAutoIds = balanceIds))
        assertEquals("已选 1 项", quickRecordSummary(customWithDead, allAvailable, excludedAutoIds = balanceIds))
    }

    @Test
    fun memoryDefaultAccountInferenceRespectsRoleAndNegation() {
        val accounts = listOf("acc_wx" to "微信存款", "acc_bank" to "银行卡")
        assertEquals("", inferAccountFromMemoryEntries(emptyList(), accounts, "expense"))

        val singleDailyMem = listOf(
            obj("key" to "memory.daily_expense_account", "label" to "日常消费账户", "value" to "日常花销默认走微信存款")
        )
        assertEquals("acc_wx", inferAccountFromMemoryEntries(singleDailyMem, accounts, "expense"))
        assertEquals("acc_wx", inferAccountFromMemoryEntries(singleDailyMem, accounts, "income"))

        val splitMems = listOf(
            obj("key" to "memory.daily_expense_account", "label" to "消费账户", "value" to "日常支出默认扣微信存款"),
            obj("key" to "memory.income_account", "label" to "工资入账", "value" to "工资收入默认入账到银行卡")
        )
        assertEquals("acc_wx", inferAccountFromMemoryEntries(splitMems, accounts, "expense"))
        assertEquals("acc_bank", inferAccountFromMemoryEntries(splitMems, accounts, "income"))

        val negatedMem = listOf(
            obj("key" to "memory.daily_expense_account", "label" to "账户规则", "value" to "以后不要自动默认扣微信存款")
        )
        assertEquals("", inferAccountFromMemoryEntries(negatedMem, accounts, "expense"))
    }

    @Test
    fun gptResponsesReasoningSummaryPartsAndHeadlineAndDualKeyTools() {
        val cfg = AiConfig(
            endpoint = AiConfig.OPENAI_RESPONSES_ENDPOINT,
            key = "oauth-tok",
            model = "gpt-6-luna",
            thinkingLevel = ThinkingLevel.XHIGH,
            authMode = AiAuthMode.CHATGPT_OAUTH
        )
        val body = buildResponsesApiBody(
            JSONArray().put(obj("role" to "user", "content" to "核对存款")),
            cfg,
            includeTools = true,
            stream = true
        )
        assertEquals("detailed", body.getJSONObject("reasoning").s("summary"))
        assertEquals("xhigh", body.getJSONObject("reasoning").s("effort"))

        // 测试多段思考摘要自动补双换行、reasoning_text.delta、reasoning_summary_text.done 兜底，以及仅带 output_index 的并发工具流
        val sse = buildString {
            appendLine("""data: {"type":"response.reasoning_summary_part.added","summary_index":0}""")
            appendLine("""data: {"type":"response.reasoning_summary_text.delta","delta":"**核对微信存款**\n先查看昨日实测 660.28 元。"}""")
            appendLine("""data: {"type":"response.reasoning_summary_part.added","summary_index":1}""")
            appendLine("""data: {"type":"response.reasoning_summary_text.delta","delta":"**核对今日收支**\n加上 7 元与 10 元红包。"}""")
            appendLine("""data: {"type":"response.reasoning_summary_part.added","summary_index":2}""")
            appendLine("""data: {"type":"response.reasoning_summary_text.done","text":"**确认最终余额**\n总计 677.28 元。"}""")
            appendLine("""data: {"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","id":"fc_a","call_id":"call_a","name":"check_finance","arguments":""}}""")
            appendLine("""data: {"type":"response.function_call_arguments.delta","output_index":1,"delta":"{\"mode\":\"overview\"}"}""")
            appendLine("""data: {"type":"response.output_item.done","output_index":1,"item":{"type":"function_call","id":"fc_a","call_id":"call_a","name":"check_finance","arguments":""}}""")
            appendLine("data: [DONE]")
        }
        val reasoningUpdates = mutableListOf<String>()
        val turn = parseResponsesSseStream(
            java.io.BufferedReader(java.io.StringReader(sse)),
            onReasoningDelta = { reasoningUpdates.add(it) }
        )
        assertTrue("多段摘要之间必须有空行分隔", turn.reasoning.contains("660.28 元。\n\n**核对今日收支**"))
        assertTrue("仅有 done 事件的摘要段不应丢失", turn.reasoning.contains("10 元红包。\n\n**确认最终余额**"))
        assertEquals("确认最终余额", extractLatestThinkingHeadline(turn.reasoning))
        assertEquals("核对微信存款", extractLatestThinkingHeadline("**核对微信存款**\n先检查余额"))
        assertEquals("汇总账目", extractLatestThinkingHeadline("### 汇总账目：\n准备输出"))
        assertEquals(1, turn.toolCalls.size)
        assertEquals("call_a", turn.toolCalls[0].id)
        assertEquals("{\"mode\":\"overview\"}", turn.toolCalls[0].argumentsRaw)

        // 同步/completed 响应也应以双换行连接多段摘要
        val completedJson = obj(
            "output" to JSONArray()
                .put(obj(
                    "type" to "reasoning",
                    "summary" to JSONArray()
                        .put(obj("type" to "summary_text", "text" to "**第一步**\n检查收入"))
                        .put(obj("type" to "summary_text", "text" to "**第二步**\n更新余额"))
                ))
                .put(obj(
                    "type" to "message",
                    "content" to JSONArray().put(obj("type" to "output_text", "text" to "已完成核对"))
                ))
        ).toString()
        val parsed = parseResponsesTurnResponse(completedJson)
        assertEquals("**第一步**\n检查收入\n\n**第二步**\n更新余额", parsed.reasoning)
        assertEquals("已完成核对", parsed.content)
    }

    @Test
    fun appUpdateParserValidatesGithubReleaseManifestShaAndSecurity() {
        val validSha = "208e8f4fcb6c77f4c4f49df791b43dfa553c03dcdbb35588e0afe0666134c5f3"
        val releaseJson = obj(
            "tag_name" to "v0.4.4-c36",
            "name" to "Life Atlas v0.4.4",
            "draft" to false,
            "prerelease" to false,
            "html_url" to "https://github.com/Azi599/LifeAtlas/releases/tag/v0.4.4-c36",
            "published_at" to "2026-11-27T02:00:00Z",
            "body" to "### 更新内容\n- 新增应用内一键更新\n\n<!-- lifeatlas-ota: {\"versionCode\":36,\"versionName\":\"0.4.4\",\"sha256\":\"$validSha\",\"sizeBytes\":29392249} -->",
            "assets" to JSONArray()
                .put(obj(
                    "name" to "LifeAtlas-v0.4.4-c36.apk",
                    "size" to 29392249L,
                    "digest" to "sha256:$validSha",
                    "browser_download_url" to "https://github.com/Azi599/LifeAtlas/releases/download/v0.4.4-c36/LifeAtlas-v0.4.4-c36.apk"
                ))
        ).toString()

        // 1. 远端 versionCode(36) > 当前(35)：识别为可用更新，剥离隐藏注释保留干净 Markdown 日志
        val available = AppUpdateParser.parseLatestRelease(releaseJson, null, currentVersionCode = 35L, currentVersionName = "0.4.3")
        assertNotNull(available)
        assertEquals(36L, available!!.versionCode)
        assertEquals("0.4.4", available.versionName)
        assertEquals(validSha, available.sha256)
        assertEquals(29392249L, available.sizeBytes)
        assertTrue(available.notes.contains("新增应用内一键更新"))
        assertFalse("隐藏元数据注释不应暴露给用户界面", available.notes.contains("lifeatlas-ota"))

        // 2. 当前版本已等于或高于远端版本：返回 null（不误报更新、防降级）
        assertNull(AppUpdateParser.parseLatestRelease(releaseJson, null, currentVersionCode = 36L, currentVersionName = "0.4.4"))
        assertNull(AppUpdateParser.parseLatestRelease(releaseJson, null, currentVersionCode = 37L, currentVersionName = "0.4.5"))

        // 3. 安全拦截：非 HTTPS 明文链接一律拒绝
        val insecureJson = JSONObject(releaseJson).apply {
            getJSONArray("assets").getJSONObject(0).put("browser_download_url", "http://example.com/evil.apk")
        }.toString()
        assertFalse(AppUpdateParser.isAllowedUpdateUrl("http://example.com/evil.apk"))
        assertNull(AppUpdateParser.parseLatestRelease(insecureJson, null, currentVersionCode = 35L, currentVersionName = "0.4.3"))

        // 4. 手工上传无注释 Release（仅凭 tag + GitHub 原生 digest）同样兼容解析
        val manualReleaseJson = obj(
            "tag_name" to "v0.5.0",
            "name" to "Life Atlas 0.5.0",
            "draft" to false,
            "prerelease" to false,
            "body" to "支持手动上传 Release",
            "assets" to JSONArray().put(obj(
                "name" to "LifeAtlas-v0.5.0-c40.apk",
                "size" to 29500000L,
                "digest" to "sha256:$validSha",
                "browser_download_url" to "https://github.com/Azi599/LifeAtlas/releases/download/v0.5.0/LifeAtlas-v0.5.0-c40.apk"
            ))
        ).toString()
        val manualParsed = AppUpdateParser.parseLatestRelease(manualReleaseJson, null, currentVersionCode = 35L, currentVersionName = "0.4.3")
        assertNotNull(manualParsed)
        assertEquals(40L, manualParsed!!.versionCode)
        assertEquals("0.5.0", manualParsed.versionName)
        assertEquals(validSha, manualParsed.sha256)
    }

    @Test
    fun adaptiveThinkingLevelRoutesShortRecordsVsDeepAnalysisAndImages() {
        // 手动指定档位必须 100% 尊重，不被覆盖
        assertEquals(ThinkingLevel.XHIGH, resolveEffectiveThinkingLevel(ThinkingLevel.XHIGH, "午饭 15 元"))
        assertEquals(ThinkingLevel.OFF, resolveEffectiveThinkingLevel(ThinkingLevel.OFF, "帮我做一份本月深度消费分析报告"))

        // 自适应档位：简短记录走 LOW 极速响应
        assertEquals(ThinkingLevel.LOW, resolveEffectiveThinkingLevel(ThinkingLevel.AUTO, "午饭 18 元"))
        assertEquals(ThinkingLevel.LOW, resolveEffectiveThinkingLevel(ThinkingLevel.AUTO, "今天微信红包 7 元"))
        assertEquals(ThinkingLevel.LOW, resolveEffectiveThinkingLevel(ThinkingLevel.AUTO, "体重 62.4"))

        // 自适应档位：分析/对账/带图/带附件/长句自动升 HIGH
        assertEquals(ThinkingLevel.HIGH, resolveEffectiveThinkingLevel(ThinkingLevel.AUTO, "分析一下本周消费趋势并给点建议"))
        assertEquals(ThinkingLevel.HIGH, resolveEffectiveThinkingLevel(ThinkingLevel.AUTO, "帮我核对微信存款为什么对不上"))
        assertEquals(ThinkingLevel.HIGH, resolveEffectiveThinkingLevel(ThinkingLevel.AUTO, "记一下", hasImages = true))
        assertEquals(ThinkingLevel.HIGH, resolveEffectiveThinkingLevel(ThinkingLevel.AUTO, "整理这份文件", hasAttachments = true))

        // 自适应档位：一般短问句走 MEDIUM
        assertEquals(ThinkingLevel.MEDIUM, resolveEffectiveThinkingLevel(ThinkingLevel.AUTO, "今天花了多少？"))

        // 历史图片按需内联策略
        assertFalse("上一轮图片已成功入账，新开普通记账不应重复上传历史大图", shouldInlineHistoryImages("晚饭 15 元", turnsAgo = 1, turnHadCommittedWrite = true))
        assertTrue("上一轮图片尚未落库，紧接着追问必须内联原图", shouldInlineHistoryImages("怎么没记", turnsAgo = 1, turnHadCommittedWrite = false))
        assertTrue("用户显式提及上文图片或补记时必须内联原图", shouldInlineHistoryImages("还有 2.5 元饮水，把上面图里的睡眠也记一下", turnsAgo = 2, turnHadCommittedWrite = true))
        assertFalse("超过 4 轮的久远历史图不再重复内联", shouldInlineHistoryImages("看上面那张图", turnsAgo = 5, turnHadCommittedWrite = true))
    }

    @Test
    fun fullBackupArchiveRoundTripAndZipSlipDefense() {
        // 1. Zip Slip 路径穿越与非法条目拦截
        assertEquals("manifest.json", FullBackupArchive.sanitizeEntryName("manifest.json"))
        assertEquals("media/evt_01.jpg", FullBackupArchive.sanitizeEntryName("media/evt_01.jpg"))
        assertNull(FullBackupArchive.sanitizeEntryName("../evil.txt"))
        assertNull(FullBackupArchive.sanitizeEntryName("media/../../etc/passwd"))
        assertNull(FullBackupArchive.sanitizeEntryName("/abs/path.jpg"))
        assertNull(FullBackupArchive.sanitizeEntryName("media/sub/nested.jpg"))
        assertNull(FullBackupArchive.sanitizeEntryName("other/file.bin"))

        // 2. 完整打包 -> 解包往返校验
        val out = java.io.ByteArrayOutputStream()
        val sampleJsonl = "{\"format\":\"lifeatlas-jsonl\",\"version\":2,\"schemaVersion\":12}\n"
        val sampleTurns = listOf(
            obj("id" to "turn_1", "input" to "午饭 18 元", "message" to "已记入 18 元", "starred" to true),
            obj("id" to "turn_2", "input" to "睡眠 7 小时", "message" to "已记入 7 小时", "starred" to false)
        )
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val mediaRow = obj(
            "id" to "med_1",
            "event_id" to "evt_1",
            "slot_index" to 1,
            "file_path" to "/data/user/0/old.pkg/files/event_media/evt_1.jpg",
            "caption" to "午餐小票"
        )
        val exportSummary = FullBackupArchive.writeArchive(
            output = out,
            schemaVersion = 12,
            dataJsonl = sampleJsonl,
            conversationRows = sampleTurns,
            mediaEntries = listOf(mediaRow to fakeJpeg)
        )
        assertEquals(2, exportSummary.turnCount)
        assertEquals(1, exportSummary.mediaCount)

        val zipBytes = out.toByteArray()
        assertTrue("应识别 ZIP 文件魔数", FullBackupArchive.isZipMagic(zipBytes.copyOf(4)))
        assertFalse("JSONL 文本不应误判为 ZIP", FullBackupArchive.isZipMagic(sampleJsonl.toByteArray().copyOf(4)))

        val parsed = FullBackupArchive.readArchive(java.io.ByteArrayInputStream(zipBytes), currentSchemaVersion = 12)
        assertEquals(12, parsed.manifest.schemaVersion)
        assertEquals(sampleJsonl, parsed.dataJsonl)
        assertEquals(2, parsed.conversationRows.size)
        assertTrue(parsed.conversationRows[0].optBoolean("starred"))
        assertEquals(1, parsed.mediaIndexRows.size)
        val entryName = parsed.mediaIndexRows[0].s("archive_entry")
        assertEquals("media/evt_1.jpg", entryName)
        assertTrue(fakeJpeg.contentEquals(parsed.mediaBytesByEntry[entryName]!!))

        // 3. 高版本 schema 归档应拒绝在旧版 App 上盲目导入
        var rejectedHigherSchema = false
        try {
            FullBackupArchive.readArchive(java.io.ByteArrayInputStream(zipBytes), currentSchemaVersion = 10)
        } catch (_: IllegalArgumentException) {
            rejectedHigherSchema = true
        }
        assertTrue("高于当前数据库版本的归档必须被拒绝", rejectedHigherSchema)
    }

    @Test
    fun recurringRulesEvaluateDueDayClampingAndMonthlyIdempotency() {
        // 月底日期钳制：31 号在 2026-02 平年落 28 号，2028-02 闰年落 29 号，4 月落 30 号
        assertEquals(28, effectiveDueDayOfMonth(31, java.time.YearMonth.of(2026, 2)))
        assertEquals(29, effectiveDueDayOfMonth(31, java.time.YearMonth.of(2028, 2)))
        assertEquals(30, effectiveDueDayOfMonth(31, java.time.YearMonth.of(2026, 4)))
        assertEquals(15, effectiveDueDayOfMonth(15, java.time.YearMonth.of(2026, 11)))

        val rules = listOf(
            RecurringRule("r_rent", "房租", "m_exp", "2000", dayOfMonth = 1, account = "银行卡", autoPost = true, enabled = true, lastPostedMonth = ""),
            RecurringRule("r_done", "话费", "m_exp", "58", dayOfMonth = 5, account = "微信存款", autoPost = true, enabled = true, lastPostedMonth = "2026-11"),
            RecurringRule("r_manual", "云盘会员", "m_exp", "18", dayOfMonth = 10, account = "微信存款", autoPost = false, enabled = true, lastPostedMonth = ""),
            RecurringRule("r_future", "月底账单", "m_exp", "100", dayOfMonth = 30, account = "银行卡", autoPost = true, enabled = true, lastPostedMonth = ""),
            RecurringRule("r_off", "停用订阅", "m_exp", "25", dayOfMonth = 1, account = "", autoPost = true, enabled = false, lastPostedMonth = "")
        )
        val today = java.time.LocalDate.of(2026, 11, 27)
        val autoDue = evaluateDueRecurringRules(rules, today, autoOnly = true)
        assertEquals(listOf("r_rent"), autoDue.map { it.id })

        val allDue = evaluateDueRecurringRules(rules, today, autoOnly = false)
        assertEquals(listOf("r_rent", "r_manual"), allDue.map { it.id })
    }

    @Test
    fun monthlyBudgetProgressComputesRatioDailyAllowanceAndExceedance() {
        val today = java.time.LocalDate.of(2026, 11, 21) // 11 月共 30 天，剩余含今天 10 天
        val ym = java.time.YearMonth.of(2026, 11)

        val ok = computeMonthlyBudgetProgress(java.math.BigDecimal("1200"), java.math.BigDecimal("3000"), today, ym)!!
        assertEquals(40, ok.percent)
        assertFalse(ok.exceeded)
        assertEquals(java.math.BigDecimal("1800"), ok.remaining)
        assertEquals(java.math.BigDecimal("180.00"), ok.dailyAllowance)

        val over = computeMonthlyBudgetProgress(java.math.BigDecimal("3450.50"), java.math.BigDecimal("3000"), today, ym)!!
        assertEquals(115, over.percent)
        assertTrue(over.exceeded)
        assertEquals(java.math.BigDecimal("-450.50"), over.remaining)
        assertNull(over.dailyAllowance)

        assertNull(computeMonthlyBudgetProgress(java.math.BigDecimal("100"), java.math.BigDecimal.ZERO, today, ym))
    }

    @Test
    fun planModeCompletesRevokesFailsMakesUpAndSettlesIdempotently() {
        val d1 = java.time.LocalDate.of(2026, 11, 27)
        val d2 = java.time.LocalDate.of(2026, 11, 28)
        val d3 = java.time.LocalDate.of(2026, 11, 29)
        val nextWeekDay = java.time.LocalDate.of(2026, 12, 1) // 下周二

        val oncePlan = AtlasPlan("p_once", "交周报", kind = PlanKind.ONCE, targetDate = d1.toString(), rewardPoints = 30, penaltyPoints = 20)
        val dailyPlan = AtlasPlan("p_daily", "早睡 23:00", kind = PlanKind.DAILY, targetDate = d1.toString(), rewardPoints = 20, penaltyPoints = 15)
        val weeklyPlan = AtlasPlan("p_week", "运动", kind = PlanKind.WEEKLY, targetDate = d1.toString(), weeklyTarget = 2, rewardPoints = 40, penaltyPoints = 25)
        val reward = StarlightReward("rw_1", "精品手冲咖啡", costPoints = 50)

        var ws = PlanWorkspaceData(points = 0, plans = listOf(oncePlan, dailyPlan, weeklyPlan), rewards = listOf(reward))

        // 1. 完成每日计划 -> +20 星辉；再次点击 -> 撤销退回 -20 星辉；再完成一次 -> +20
        val r1 = PlanEngine.toggleOrAdvancePlan(ws, "p_daily", d1)
        assertEquals(20, r1.delta)
        assertEquals(20, r1.workspace.points)
        assertTrue(r1.celebrated)

        val rRevoke = PlanEngine.toggleOrAdvancePlan(r1.workspace, "p_daily", d1)
        assertEquals(-20, rRevoke.delta)
        assertEquals(0, rRevoke.workspace.points)

        ws = PlanEngine.toggleOrAdvancePlan(rRevoke.workspace, "p_daily", d1).workspace
        assertEquals(20, ws.points)

        // 2. 周目标需要 2 次：第 1 次仅推进 1/2 不加分；第 2 次达标立刻 +40 星辉
        val w1 = PlanEngine.toggleOrAdvancePlan(ws, "p_week", d1)
        assertEquals(0, w1.delta)
        assertEquals(1, PlanEngine.weeklyCountForDate(w1.workspace.plans.first { it.id == "p_week" }, d1))
        val w2 = PlanEngine.toggleOrAdvancePlan(w1.workspace, "p_week", d1)
        assertEquals(40, w2.delta)
        assertEquals(60, w2.workspace.points)
        ws = w2.workspace

        // 3. 兑换 50 星辉心愿成功 -> 结余 10 星辉；余额不足再兑应抛异常
        val redeemed = PlanEngine.redeemReward(ws, "rw_1")
        assertEquals(-50, redeemed.delta)
        assertEquals(10, redeemed.workspace.points)
        assertEquals(1, redeemed.workspace.rewards.single().redeemedCount)
        ws = redeemed.workspace
        var insufficientThrown = false
        try {
            PlanEngine.redeemReward(ws, "rw_1")
        } catch (_: IllegalArgumentException) {
            insufficientThrown = true
        }
        assertTrue("星辉不足必须拦截兑换", insufficientThrown)

        // 4. 跨到 d3 (2026-11-29)：oncePlan(11-27 逾期) 命中 11 月「月度星盾」免扣 1 次，dailyPlan(11-28 漏卡) 扣 15 -> 结余 -5（暗夜蓄光）
        val s1 = PlanEngine.settleExpiredPlans(ws, d3)
        assertEquals(2, s1.settledCount)
        assertEquals(1, s1.graceWaivedCount)
        assertEquals(15, s1.totalDeducted)
        assertEquals(-5, s1.workspace.points)
        assertEquals("暗夜蓄光", resolveStarlightRank(s1.workspace.points).first.title)

        // 5. 同日重复跑自动结算必须 100% 幂等，0 重复扣分
        val s2 = PlanEngine.settleExpiredPlans(s1.workspace, d3)
        assertEquals(0, s2.settledCount)
        assertEquals(-5, s2.workspace.points)

        // 6. 对 11-28 漏卡执行「补记完成」：冲正 -15 扣分并加 +20 完成奖励 = 净 +35，结余回到 +30 且连胜恢复为 2 天
        val makeup = PlanEngine.makeupFailedPeriod(s2.workspace, "p_daily", d2.toString())
        assertEquals(35, makeup.delta)
        assertEquals(30, makeup.workspace.points)
        val dailyAfterMakeup = makeup.workspace.plans.first { it.id == "p_daily" }
        assertEquals(2, PlanEngine.currentStreak(dailyAfterMakeup, d2))

        // 7. 主动记为未完成：在 d3 主动放弃今日每日计划 -> 扣 15，结余 15
        val failToday = PlanEngine.markPlanFailed(makeup.workspace, "p_daily", d3)
        assertEquals(-15, failToday.delta)
        assertEquals(15, failToday.workspace.points)

        // 8. 跨到下周（12-01）：上周 weeklyPlan 已达标 2/2 绝不扣分
        val nextWeekSettle = PlanEngine.settleExpiredPlans(failToday.workspace, nextWeekDay)
        val weekAfter = nextWeekSettle.workspace.plans.first { it.id == "p_week" }
        assertTrue("上周已达标的周计划不应被记为未完成", weekAfter.failedPeriods.isEmpty())

        // 9. JSON 序列化往返完整保真
        val roundTrip = PlanWorkspaceData.fromJson(nextWeekSettle.workspace.toJson().toString())
        assertEquals(nextWeekSettle.workspace.points, roundTrip.points)
        assertEquals(nextWeekSettle.workspace.plans.size, roundTrip.plans.size)
        assertEquals(nextWeekSettle.workspace.rewards.size, roundTrip.rewards.size)
    }
}
