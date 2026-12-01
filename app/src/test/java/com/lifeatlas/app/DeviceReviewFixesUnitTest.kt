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
}
