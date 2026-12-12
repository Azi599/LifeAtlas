package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class ConversationAnalysisAndBalanceReceiptUnitTest {
    private val today = LocalDate.of(2026, 11, 18)

    @Test
    fun resolveComponentWindowPrefersExplicitAsOfAndFixedRangeOverStaleDaysWhileKeepingValidRolling() {
        // 1. 合法滚动定义：dateMode=CURRENT + days=7
        val validRolling = resolveComponentWindow(
            obj("component" to "chart", "metricId" to "m1", "dateMode" to "CURRENT", "days" to 7),
            isMultiMetric = false,
            today = today
        )
        assertTrue(validRolling.isRolling)
        assertTrue(validRolling.isLiveCurrent)
        assertEquals(LocalDate.of(2026, 11, 12), validRolling.window.from)
        assertEquals(today, validRolling.window.to)

        // 2. 合法滚动定义（省略 dateMode，仅传 days=7）
        val rollingDaysOnly = resolveComponentWindow(
            obj("component" to "chart", "metricId" to "m1", "days" to 7),
            isMultiMetric = false,
            today = today
        )
        assertTrue(rollingDaysOnly.isRolling)
        assertEquals(LocalDate.of(2026, 11, 12), rollingDaysOnly.window.from)
        assertEquals(today, rollingDaysOnly.window.to)

        // 3. 残留旧 days + 明确 dateMode=AS_OF + date：必须优先取 AS_OF 历史日期
        val staleDaysWithAsOf = resolveComponentWindow(
            obj("component" to "chart", "metricId" to "m1", "dateMode" to "AS_OF", "date" to "2026-11-10", "days" to 7),
            isMultiMetric = false,
            today = today
        )
        assertFalse(staleDaysWithAsOf.isRolling)
        assertTrue(staleDaysWithAsOf.explicitAsOfDate)
        assertEquals(LocalDate.of(2026, 11, 10), staleDaysWithAsOf.window.from)
        assertEquals(LocalDate.of(2026, 11, 10), staleDaysWithAsOf.window.to)

        // 4. 残留旧 days + 明确固定 from/to（无 dateMode=CURRENT）：必须优先取固定区间
        val staleDaysWithFixedRange = resolveComponentWindow(
            obj("component" to "chart", "metricId" to "m1", "from" to "2026-11-01", "to" to "2026-11-08", "days" to 7),
            isMultiMetric = false,
            today = today
        )
        assertFalse(staleDaysWithFixedRange.isRolling)
        assertTrue(staleDaysWithFixedRange.hasFixedRange)
        assertEquals(LocalDate.of(2026, 11, 1), staleDaysWithFixedRange.window.from)
        assertEquals(LocalDate.of(2026, 11, 8), staleDaysWithFixedRange.window.to)

        // 5. 账户投影 + dateMode=CURRENT + 残留 days=7：实时截至今日
        val liveAccountWithStaleDays = resolveComponentWindow(
            obj(
                "component" to "chart",
                "metricIds" to JSONArray().put("m1").put("m2"),
                "dateMode" to "CURRENT",
                "projection" to "ACCOUNT_BALANCE",
                "days" to 7
            ),
            isMultiMetric = true,
            today = today
        )
        assertTrue(liveAccountWithStaleDays.isLiveCurrent)
        assertFalse(liveAccountWithStaleDays.isRolling)
        assertEquals(today, liveAccountWithStaleDays.window.from)
        assertEquals(today, liveAccountWithStaleDays.window.to)
    }

    @Test
    fun balanceProjectionSummaryFormatsUncertainNoAnchorAndHistoricalStates() {
        val wechatProj = obj(
            "balanceProjection" to true,
            "hasAnchor" to true,
            "account" to "微信",
            "asOf" to today.toString(),
            "status" to "ok",
            "anchorDate" to today.toString(),
            "anchorValue" to "1000",
            "netDelta" to "-115",
            "confirmedDelta" to "-115",
            "confirmedPart" to "885",
            "value" to "885",
            "unit" to "元",
            "uncertainSameDayCount" to 0,
            "missingCount" to 0
        )
        val uncertainProj = obj(
            "balanceProjection" to true,
            "hasAnchor" to true,
            "account" to "微信",
            "asOf" to today.toString(),
            "status" to "uncertain_same_day",
            "anchorDate" to today.toString(),
            "anchorValue" to "1000",
            "confirmedDelta" to "-100",
            "confirmedPart" to "900",
            "value" to JSONObject.NULL,
            "unit" to "元",
            "uncertainSameDayCount" to 1,
            "missingCount" to 0
        )
        val uncertainOut = formatBalanceProjectionSummary(uncertainProj, today = today)
        assertTrue(uncertainOut.contains("待核对"))
        assertFalse(uncertainOut.contains("推算余额为 900"))

        val noAnchorProj = obj(
            "balanceProjection" to true,
            "hasAnchor" to false,
            "account" to "微信",
            "asOf" to today.toString(),
            "status" to "missing_anchor",
            "value" to JSONObject.NULL,
            "ledgerTotal" to "-115",
            "unit" to "元",
            "reason" to "尚未记录微信实测余额，已记录流水变动 -115 元"
        )
        val noAnchorOut = formatBalanceProjectionSummary(noAnchorProj, today = today)
        assertTrue(noAnchorOut.contains("尚未记录微信实测余额"))

        val historicalProj = wechatProj.copyJson().put("asOf", "2026-11-10")
        val historicalOut = formatBalanceProjectionSummary(historicalProj, today = today)
        assertTrue(historicalOut.startsWith("截至 2026-11-10"))
    }
}
