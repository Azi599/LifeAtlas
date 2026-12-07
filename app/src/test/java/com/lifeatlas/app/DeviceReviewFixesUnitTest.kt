package com.lifeatlas.app

import com.lifeatlas.app.attachment.AttachmentCategory
import com.lifeatlas.app.attachment.ChatAttachment
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖 2026-12-01 真机巡检（v0.4.8 / c40）发现的全部高频痛点与回归防线：
 * 1. 多图选择时无扩展名/空 MIME Photo Picker URI 强制归类为图片，避免第二张图丢失；
 * 2. 草稿 images 与 attachments 并集合并有序去重，防止短时不同步漏传图片；
 * 3. 缩略图 2 的幂次采样系数安全稳定；
 * 4. 同一轮回复下重复账户余额卡片去重仅保留最新推算项；
 * 5. 自然语言回复下的查询记录与组合分析折叠摘要标签简洁可读；
 * 6. 多模态账单导入系统提示词包含精确日期/时刻、来源摘要与防重规范。
 */
class DeviceReviewFixesUnitTest {

    @Test
    fun forceImageOverridesMissingExtensionAndOctetStreamMime() {
        assertEquals(
            AttachmentCategory.UNSUPPORTED,
            resolveAttachmentCategoryForInput(ext = "", mime = "", forceImage = false)
        )
        assertEquals(
            AttachmentCategory.IMAGE,
            resolveAttachmentCategoryForInput(ext = "", mime = "", forceImage = true)
        )
        assertEquals(
            AttachmentCategory.IMAGE,
            resolveAttachmentCategoryForInput(ext = "", mime = "application/octet-stream", forceImage = true)
        )
        assertEquals(
            AttachmentCategory.PDF_DOCUMENT,
            resolveAttachmentCategoryForInput(ext = "pdf", mime = "application/pdf", forceImage = false)
        )
    }

    @Test
    fun collectDraftImageUrisMergesAndDeduplicatesWithoutDroppingSecondPhoto() {
        val uri1 = "content://media/picker_get_content/0/media/100001"
        val uri2 = "content://media/picker_get_content/0/media/100002"
        val docUri = "content://docs/report.pdf"

        val images = listOf(DraftImage(uri = uri1))
        val attachments = listOf(
            ChatAttachment(uri = uri1, name = "100001", category = AttachmentCategory.IMAGE),
            ChatAttachment(uri = uri2, name = "100002", category = AttachmentCategory.IMAGE),
            ChatAttachment(uri = docUri, name = "report.pdf", category = AttachmentCategory.PDF_DOCUMENT)
        )

        val collected = collectDraftImageUris(images, attachments)
        assertEquals(listOf(uri1, uri2), collected)
    }

    @Test
    fun computePowerOfTwoSampleSizeIsAlwaysValidPowerOfTwo() {
        assertEquals(1, ChatImageStore.computePowerOfTwoSampleSize(1080, 2400, 1200, 2400))
        assertEquals(4, ChatImageStore.computePowerOfTwoSampleSize(1080, 2400, 220, 220))
        assertEquals(8, ChatImageStore.computePowerOfTwoSampleSize(1080, 2400, 132, 132))
        assertEquals(1, ChatImageStore.computePowerOfTwoSampleSize(0, 0, 132, 132))
    }

    @Test
    fun retainedBalanceProjectionKeysDeduplicatesSameAccountAndKeepsDistinctAccounts() {
        val steps = JSONObject().apply {
            put("s1", JSONObject().apply {
                put("balanceProjection", true)
                put("snapshotMetricId", "m_wechat")
                put("displayName", "微信存款")
                put("liveBalance", true)
                put("value", "706.48")
            })
            put("s2", JSONObject().apply {
                put("balanceProjection", true)
                put("snapshotMetricId", "m_bank")
                put("displayName", "银行卡")
                put("liveBalance", true)
                put("value", "6136.02")
            })
            put("s3", JSONObject().apply {
                put("balanceProjection", true)
                put("snapshotMetricId", "m_wechat")
                put("displayName", "微信存款")
                put("liveBalance", true)
                put("value", "707.36")
            })
            put("s4", JSONObject().apply {
                put("balanceProjection", true)
                put("snapshotMetricId", "m_wechat")
                put("displayName", "微信存款")
                put("liveBalance", false)
                put("asOf", "2026-11-30")
                put("value", "680.00")
            })
            put("s5", JSONObject().apply {
                put("message", "普通文本步骤")
            })
        }

        val retained = retainedBalanceProjectionKeys(steps)
        assertFalse("同一账户的旧实时余额卡应去重", "s1" in retained)
        assertTrue("不同账户银行卡应保留", "s2" in retained)
        assertTrue("同一账户最后一次实时余额卡应保留", "s3" in retained)
        assertTrue("历史日期快照余额卡应独立保留", "s4" in retained)
        assertFalse("非余额步骤不应包含在余额集合中", "s5" in retained)
    }

    @Test
    fun disclosureLabelsSummarizeExplorationAndQueryRecordsCleanly() {
        val exploration = JSONObject().apply {
            put("exploration", true)
            put("querySummary", "2026-11-02 — 2026-12-01\n全部\n红包收入 累计 252.23 元")
        }
        assertEquals("分析依据 · 红包收入 累计 252.23 元", buildExplorationDisclosureLabel(exploration))

        val queryExact = JSONObject().apply {
            put("records", JSONArray().put(JSONObject()).put(JSONObject()))
            put("totalCount", 2)
        }
        assertEquals("依据记录 · 2 条", buildQueryRecordsDisclosureLabel(queryExact))

        val queryMore = JSONObject().apply {
            put("records", JSONArray().put(JSONObject()).put(JSONObject()))
            put("totalCount", 25)
        }
        assertEquals("依据记录 · 共 25 条", buildQueryRecordsDisclosureLabel(queryMore))
    }

    @Test
    fun planPhotoProofDetectionAndPromptCoverCriteriaAndPlainPlans() {
        val screenshotPlan = AtlasPlan(
            id = "p_sleep",
            title = "每天睡眠7小时",
            note = "需截图",
            kind = PlanKind.DAILY
        )
        val photoTitlePlan = AtlasPlan(
            id = "p_meal",
            title = "晚饭拍照打卡",
            note = "",
            kind = PlanKind.DAILY
        )
        val plainPlan = AtlasPlan(
            id = "p_walk",
            title = "每天散步 20 分钟",
            note = "饭后走走即可",
            kind = PlanKind.DAILY
        )

        assertTrue(planRequiresPhotoProof(screenshotPlan))
        assertTrue(planRequiresPhotoProof(photoTitlePlan))
        assertFalse(planRequiresPhotoProof(plainPlan))

        val promptWithCriteria = buildPlanProofPrompt(screenshotPlan)
        assertTrue(promptWithCriteria.contains("每天睡眠7小时"))
        assertTrue(promptWithCriteria.contains("验收条件：需截图"))
        assertTrue(promptWithCriteria.contains("打卡加星辉"))

        val promptPlain = buildPlanProofPrompt(plainPlan)
        assertTrue(promptPlain.contains("每天散步 20 分钟"))
        assertTrue(promptPlain.contains("验收条件：饭后走走即可"))

        val promptNoNote = buildPlanProofPrompt(photoTitlePlan)
        assertTrue(promptNoNote.contains("晚饭拍照打卡"))
        assertFalse(promptNoNote.contains("验收条件："))
    }

    @Test
    fun periodPickerGridsCoverFullWeeksYearsAndCurrentPeriodDetection() {
        val dec2026 = java.time.YearMonth.of(2026, 12)
        val weeks = weeksInMonthGrid(dec2026)
        assertTrue(weeks.size in 4..6)
        weeks.forEach { row ->
            assertEquals(7, row.size)
            assertEquals(java.time.DayOfWeek.MONDAY, row.first().dayOfWeek)
            assertEquals(java.time.DayOfWeek.SUNDAY, row.last().dayOfWeek)
        }
        val flat = weeks.flatten()
        assertTrue(dec2026.atDay(1) in flat)
        assertTrue(dec2026.atEndOfMonth() in flat)

        assertEquals(2024, yearGridStart(2026))
        assertEquals(2012, yearGridStart(2023))
        val grid2026 = yearGridFor(yearGridStart(2026))
        assertEquals(12, grid2026.size)
        assertEquals(2024, grid2026.first())
        assertEquals(2035, grid2026.last())

        val today = java.time.LocalDate.of(2026, 12, 1)
        assertTrue(isCurrentAnalysisPeriod("周", java.time.LocalDate.of(2026, 12, 5), today))
        assertFalse(isCurrentAnalysisPeriod("周", java.time.LocalDate.of(2026, 11, 29), today))
        assertTrue(isCurrentAnalysisPeriod("月", java.time.LocalDate.of(2026, 12, 20), today))
        assertTrue(isCurrentAnalysisPeriod("年", java.time.LocalDate.of(2026, 1, 1), today))
        assertFalse(isCurrentAnalysisPeriod("年", java.time.LocalDate.of(2025, 12, 31), today))
    }

    @Test
    fun partialCurrentWindowUsesFairToDateComparisonAndCustomRangeShiftsCleanly() {
        // 2026-12-01 是星期二（2026-11-30 是星期一）；拿 2026-11-30 星期一测试「本周只有周一」场景
        val monday = java.time.LocalDate.of(2026, 11, 30)
        val thisWeek = analysisWindow("周", monday) // 11-30 .. 12-06
        assertTrue(isPartialCurrentWindow("周", thisWeek, monday))
        val prevWeekToDate = previousAnalysisWindow("周", thisWeek, monday)
        assertEquals(java.time.LocalDate.of(2026, 11, 23), prevWeekToDate.from)
        assertEquals(java.time.LocalDate.of(2026, 11, 23), prevWeekToDate.to)
        assertEquals("较上周同期", periodComparisonPrefix("周", partialCurrent = true))

        // 历史完整周（上周）应与上上周完整 7 天对比
        val lastWeek = analysisWindow("周", java.time.LocalDate.of(2026, 11, 25))
        assertFalse(isPartialCurrentWindow("周", lastWeek, monday))
        val prevFullWeek = previousAnalysisWindow("周", lastWeek, monday)
        assertEquals(java.time.LocalDate.of(2026, 11, 16), prevFullWeek.from)
        assertEquals(java.time.LocalDate.of(2026, 11, 22), prevFullWeek.to)
        assertEquals("较上周", periodComparisonPrefix("周", partialCurrent = false))

        // 月初 12 月 1 号应与上月 11 月 1 号（1 天）同期对比，绝不拿 1 天对比整月 30 天
        val dec1 = java.time.LocalDate.of(2026, 12, 1)
        val decMonth = analysisWindow("月", dec1)
        assertTrue(isPartialCurrentWindow("月", decMonth, dec1))
        val prevMonthToDate = previousAnalysisWindow("月", decMonth, dec1)
        assertEquals(java.time.LocalDate.of(2026, 11, 1), prevMonthToDate.from)
        assertEquals(java.time.LocalDate.of(2026, 11, 1), prevMonthToDate.to)
        assertEquals("较上月同期", periodComparisonPrefix("月", partialCurrent = true))

        // 3 月 30 日对比 2 月同期自动钳制至 2 月末（2 月 28 日）
        val mar30 = java.time.LocalDate.of(2026, 3, 30)
        val marMonth = analysisWindow("月", mar30)
        val febToDate = previousAnalysisWindow("月", marMonth, mar30)
        assertEquals(java.time.LocalDate.of(2026, 2, 1), febToDate.from)
        assertEquals(java.time.LocalDate.of(2026, 2, 28), febToDate.to)

        // 自定义近 7 天窗口平移与对比前 7 天
        val custom7 = AnalysisWindow(java.time.LocalDate.of(2026, 11, 25), java.time.LocalDate.of(2026, 12, 1))
        val prev7 = previousAnalysisWindow(CUSTOM_PERIOD, custom7, dec1)
        assertEquals(java.time.LocalDate.of(2026, 11, 18), prev7.from)
        assertEquals(java.time.LocalDate.of(2026, 11, 24), prev7.to)
        assertEquals("较前同期", periodComparisonPrefix(CUSTOM_PERIOD))
        val shiftedBack = shiftCustomWindow(custom7.from, custom7.to, -1)
        assertEquals(prev7, shiftedBack)
    }

    @Test
    fun timedSeriesPointsBuildDailyAndMonthlyBucketsWithDates() {
        val window = AnalysisWindow(java.time.LocalDate.of(2026, 11, 25), java.time.LocalDate.of(2026, 12, 1))
        val dailyMap = mapOf(
            java.time.LocalDate.of(2026, 11, 20) to java.math.BigDecimal("99"), // 窗口外应过滤
            java.time.LocalDate.of(2026, 11, 28) to java.math.BigDecimal("35.50"),
            java.time.LocalDate.of(2026, 11, 30) to java.math.BigDecimal("12"),
            java.time.LocalDate.of(2026, 12, 1) to java.math.BigDecimal("18.50")
        )

        val dailyPoints = buildTimedSeriesPoints(dailyMap, window, monthly = false)
        assertEquals(3, dailyPoints.size)
        assertEquals("2026-11-28", dailyPoints[0].getString("date"))
        assertEquals("35.5", dailyPoints[0].getString("value"))
        assertEquals("2026-12-01", dailyPoints[2].getString("date"))
        assertEquals("18.5", dailyPoints[2].getString("value"))

        val monthlyPoints = buildTimedSeriesPoints(dailyMap, window, monthly = true)
        assertEquals(2, monthlyPoints.size)
        assertEquals("2026-11-01", monthlyPoints[0].getString("date"))
        assertEquals("47.5", monthlyPoints[0].getString("value"))
        assertEquals("2026-12-01", monthlyPoints[1].getString("date"))
        assertEquals("18.5", monthlyPoints[1].getString("value"))

        assertFalse(shouldUseMonthlyBuckets(CUSTOM_PERIOD, window))
        val longCustom = AnalysisWindow(java.time.LocalDate.of(2026, 1, 1), java.time.LocalDate.of(2026, 6, 1))
        assertTrue(shouldUseMonthlyBuckets(CUSTOM_PERIOD, longCustom))
    }

    @Test
    fun commitActionNormalizationMapsPlanAndRecurringAliases() {
        val (act1, args1) = normalizeCommitActionAndArgs(
            "plan.complete",
            JSONObject().put("planId", "p1").put("evidence", "今日睡眠 424 分钟达标")
        )
        assertEquals("plan.manage", act1)
        assertEquals("complete", args1.getString("mode"))
        assertEquals("p1", args1.getString("planId"))

        val (act2, args2) = normalizeCommitActionAndArgs(
            "manage_plans",
            JSONObject().put("mode", "create").put("title", "每日阅读")
        )
        assertEquals("plan.manage", act2)
        assertEquals("create", args2.getString("mode"))

        val (act3, args3) = normalizeCommitActionAndArgs(
            "plan.createReward",
            JSONObject().put("title", "买一束花").put("costPoints", 100)
        )
        assertEquals("plan.manage", act3)
        assertEquals("create_reward", args3.getString("mode"))

        val (act4, args4) = normalizeCommitActionAndArgs(
            "budget.set",
            JSONObject().put("amount", "2500")
        )
        assertEquals("recurring.manage", act4)
        assertEquals("set_budget", args4.getString("mode"))
        assertEquals("2500", args4.getString("budgetCny"))

        val (act5, args5) = normalizeCommitActionAndArgs(
            "manage_recurring",
            JSONObject().put("mode", "save_rule").put("title", "房租").put("amount", "1800")
        )
        assertEquals("recurring.manage", act5)
        assertEquals("save_rule", args5.getString("mode"))

        // 模拟真机截图场景：commit_plan 中混入 atlas.editRecord + plan.complete，应自动归一化
        val rawCommit = JSONObject()
            .put("title", "更新今日睡眠总时长并通过睡眠打卡")
            .put(
                "steps",
                JSONArray()
                    .put(JSONObject().put("actionId", "atlas.editRecord").put("args", JSONObject().put("id", "r1").put("value", "424")))
                    .put(JSONObject().put("actionId", "plan.complete").put("args", JSONObject().put("planId", "p_sleep").put("evidence", "补觉后共424分钟")))
            )
        val normalizedPlan = AgentTools.normalizeCommitPlan(rawCommit)
        val normSteps = normalizedPlan.getJSONArray("steps")
        assertEquals("s1", normSteps.getJSONObject(0).getString("stepId"))
        assertEquals("atlas.editRecord", normSteps.getJSONObject(0).getString("actionId"))
        assertEquals("s2", normSteps.getJSONObject(1).getString("stepId"))
        assertEquals("plan.manage", normSteps.getJSONObject(1).getString("actionId"))
        assertEquals("complete", normSteps.getJSONObject(1).getJSONObject("args").getString("mode"))
    }

    @Test
    fun planAndRecurringStepPreviewShowsClearChineseSummary() {
        val (title1, details1) = formatPlanOrRecurringStepPreview(
            actionId = "plan.manage",
            args = JSONObject().put("mode", "complete").put("planId", "p_sleep").put("evidence", "午休补觉后共 424 分钟达标"),
            previewMeta = JSONObject().put("title", "每天睡眠7小时").put("rewardPoints", 20)
        )
        assertEquals("计划打卡 · 每天睡眠7小时", title1)
        assertTrue(details1.any { it.contains("午休补觉后共 424 分钟达标") })
        assertTrue(details1.any { it.contains("+20 星辉") })

        val (title2, details2) = formatPlanOrRecurringStepPreview(
            actionId = "plan.create",
            args = JSONObject().put("title", "每天喝水2L").put("kind", "daily").put("rewardPoints", 15).put("penaltyPoints", 10).put("criteria", "需截图")
        )
        assertEquals("新建每日计划 · 每天喝水2L", title2)
        assertTrue(details2.any { it.contains("+15 星辉") && it.contains("-10 星辉") })
        assertTrue(details2.any { it.contains("验收标准：需截图") })

        val (title3, details3) = formatPlanOrRecurringStepPreview(
            actionId = "recurring.manage",
            args = JSONObject().put("mode", "set_budget").put("budgetCny", "3000")
        )
        assertEquals("设置月度支出预算", title3)
        assertEquals(listOf("每月 3000 元"), details3)

        assertEquals("计划管理", actionName("plan.manage"))
        assertEquals("周期账单与预算", actionName("recurring.manage"))
    }

    @Test
    fun cashflowTrendSignMonthlyFilterAndOvernightSplitAreConsistent() {
        // 支出底层存负数，走势图需取反为正净支出；退款正数冲减净支出；收入保持正数
        assertEquals(java.math.BigDecimal("35.50"), signedCashflowTrendDelta("expense", java.math.BigDecimal("-35.50")))
        assertEquals(java.math.BigDecimal("-5.00"), signedCashflowTrendDelta("expense", java.math.BigDecimal("5.00")))
        assertEquals(java.math.BigDecimal("120.00"), signedCashflowTrendDelta("income", java.math.BigDecimal("120.00")))

        // 自选跨月超 95 天（月中起始）按月展示时，过滤起点应对齐月初 1 日避免首月数据丢失
        val midMonthStart = java.time.LocalDate.of(2026, 8, 15)
        assertEquals(java.time.LocalDate.of(2026, 8, 1), trendFilterStart(midMonthStart, monthly = true, heat = false))
        assertEquals(midMonthStart, trendFilterStart(midMonthStart, monthly = true, heat = true))
        assertEquals(midMonthStart, trendFilterStart(midMonthStart, monthly = false, heat = false))

        // 跨午夜计时按自然日切分，且重叠时段经 unionSeconds 不重复累加
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val s1 = java.time.LocalDateTime.of(2026, 11, 30, 23, 0).atZone(zone).toInstant()
        val e1 = java.time.LocalDateTime.of(2026, 12, 1, 1, 30).atZone(zone).toInstant()
        val parts = splitSpanByLocalDate(RecordedSpan(s1, e1), zone)
        assertEquals(2, parts.size)
        assertEquals(java.time.LocalDate.of(2026, 11, 30), parts[0].first)
        assertEquals(0, secondsBetween(parts[0].second.start, parts[0].second.end).compareTo(java.math.BigDecimal("3600")))
        assertEquals(java.time.LocalDate.of(2026, 12, 1), parts[1].first)
        assertEquals(0, secondsBetween(parts[1].second.start, parts[1].second.end).compareTo(java.math.BigDecimal("5400")))

        val overlapStart = java.time.LocalDateTime.of(2026, 12, 1, 0, 30).atZone(zone).toInstant()
        val overlapEnd = java.time.LocalDateTime.of(2026, 12, 1, 2, 0).atZone(zone).toInstant()
        val mergedSecs = unionSeconds(listOf(parts[1].second, RecordedSpan(overlapStart, overlapEnd)))
        assertEquals(0, mergedSecs!!.compareTo(java.math.BigDecimal("7200")))
    }

    @Test
    fun customHeadersAndOpenCodeGoEndpointWorkAsExpected() {
        // 1. 多行 Key: Value 解析 + 过滤保留头 + 大小写去重
        val parsedLines = parseCustomHeadersText(
            """
            # 注释行应忽略
            User-Agent: opencode-custom/1.0
            Content-Type: text/plain
            x-opencode-session: sess-123
            X-OpenCode-Session: sess-456
            """.trimIndent()
        )
        assertEquals(2, parsedLines.size)
        assertEquals("opencode-custom/1.0", parsedLines["User-Agent"])
        assertEquals("sess-456", parsedLines["X-OpenCode-Session"])
        assertFalse(parsedLines.keys.any { it.equals("Content-Type", ignoreCase = true) })

        // 2. JSON 格式兼容
        val parsedJson = parseCustomHeadersText("""{"HTTP-Referer":"https://lifeatlas.app","X-Title":"LifeAtlas"}""")
        assertEquals("https://lifeatlas.app", parsedJson["HTTP-Referer"])
        assertEquals("LifeAtlas", parsedJson["X-Title"])

        // 3. OpenCode Go 端点归一化与 /models 推导
        assertTrue(isOpenCodeGoEndpoint("https://opencode.ai/zen/go"))
        assertTrue(isOpenCodeGoEndpoint(AiConfig.OPENCODE_GO_ENDPOINT))
        assertFalse(isOpenCodeGoEndpoint(AiConfig.DEEPSEEK_ENDPOINT))
        assertEquals(
            "https://opencode.ai/zen/go/v1/chat/completions",
            normalizedChatEndpoint("https://opencode.ai/zen/go")
        )
        assertEquals(
            "https://opencode.ai/zen/go/v1/models",
            deriveModelsEndpoint("https://opencode.ai/zen/go")
        )

        // 4. OpenCode Go 自动注入 x-opencode-session，且允许自定义头覆盖
        val autoCfg = AiConfig(
            endpoint = AiConfig.OPENCODE_GO_ENDPOINT,
            key = "sk-test",
            model = AiConfig.OPENCODE_GO_DEFAULT_MODEL,
            openCodeSessionId = "auto-uuid-001"
        )
        val autoHeaders = resolveEffectiveRequestHeaders(autoCfg)
        assertEquals("Bearer sk-test", autoHeaders["Authorization"])
        assertEquals("auto-uuid-001", autoHeaders["x-opencode-session"])

        val overrideCfg = autoCfg.copy(
            customHeaders = mapOf("X-OpenCode-Session" to "manual-sid", "X-Custom" to "val")
        )
        val overrideHeaders = resolveEffectiveRequestHeaders(overrideCfg)
        assertEquals("Bearer sk-test", overrideHeaders["Authorization"])
        assertEquals("manual-sid", overrideHeaders["X-OpenCode-Session"])
        assertFalse(overrideHeaders.containsKey("x-opencode-session"))
        assertEquals("val", overrideHeaders["X-Custom"])
    }
}
