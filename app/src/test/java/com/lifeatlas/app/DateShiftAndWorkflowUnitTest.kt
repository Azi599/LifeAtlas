package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class DateShiftAndWorkflowUnitTest {
    private val today = LocalDate.parse("2026-11-18")
    private val shanghai = ZoneId.of("Asia/Shanghai")

    @Test
    fun shiftInstantPreservesWallClockAcrossMonthYearAndDstSemantics() {
        // 1) 跨月边界：2026-03-01 -> 2026-02-28 保持本地 20:29:31 Asia/Shanghai
        val mar1 = Instant.parse("2026-03-01T12:29:31Z")
        val feb28 = shiftInstantPreserveLocalTime(mar1.toString(), -1L, shanghai)!!
        val zFeb28 = feb28.atZone(shanghai)
        assertEquals(LocalDate.parse("2026-02-28"), zFeb28.toLocalDate())
        assertEquals(20, zFeb28.hour)
        assertEquals(29, zFeb28.minute)
        assertEquals(31, zFeb28.second)

        // 2) 跨年边界：2026-01-01 -> 2025-12-31
        val jan1 = Instant.parse("2026-01-01T00:15:00Z")
        val dec31 = shiftInstantPreserveLocalTime(jan1.toString(), -1L, ZoneId.of("GMT"))!!
        val zDec31 = dec31.atZone(ZoneId.of("GMT"))
        assertEquals(LocalDate.parse("2025-12-31"), zDec31.toLocalDate())
        assertEquals(0, zDec31.hour)
        assertEquals(15, zDec31.minute)

        // 3) DST 春夏跳变空洞时刻不静默偏移（America/New_York 2026-03-08 02:30 不存在 -> 返回 null）
        val ny = ZoneId.of("America/New_York")
        val preDst = "2026-03-07T07:30:00Z" // 02:30 EST
        assertNull(shiftInstantPreserveLocalTime(preDst, 1L, ny))
        val nonGap = shiftInstantPreserveLocalTime("2026-03-07T15:00:00Z", 1L, ny)!! // 10:00 -> next day 10:00 EDT
        assertEquals(10, nonGap.atZone(ny).hour)
    }

    @Test
    fun planningContextBindsRecordR2AliasAndExposesObservableWorkflows() {
        val realMetricId = "11111111-1111-1111-1111-111111111111"
        val realRecordId = "42377ce8-bc4b-400d-9d36-8d4bb93af333"
        val realEventId = "28dc9f9e-efe0-4b95-ac6f-aa645ba02384"
        val realWorkflowId = "wf-real-uuid-123"
        val context = obj(
            "objects" to JSONArray().put(
                obj("id" to realMetricId, "type" to "METRIC", "title" to "餐饮支出", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense").toString())
            ),
            "workflows" to JSONArray().put(
                obj(
                    "id" to realWorkflowId,
                    "title" to "自动联动",
                    "enabled" to 1,
                    "spec" to obj(
                        "triggerMetricId" to realMetricId,
                        "steps" to JSONArray().put(obj("actionId" to "atlas.record", "args" to obj("metricId" to realMetricId, "value" to "1")))
                    ).toString()
                )
            ),
            "recentOperations" to JSONArray().put(
                obj(
                    "title" to "记录午饭支出",
                    "at" to "2026-11-18T12:29:35Z",
                    "affectedCount" to 1,
                    "records" to JSONArray().put(
                        obj(
                            "id" to realRecordId,
                            "event_id" to realEventId,
                            "metric_id" to realMetricId,
                            "metric_title" to "餐饮支出",
                            "record_title" to "午饭",
                            "unit" to "元",
                            "value" to "-28.00",
                            "local_date" to "2026-11-18",
                            "zone" to "GMT",
                            "occurred_at" to "2026-11-18T12:29:31Z",
                            "fields_json" to "{}"
                        )
                    )
                )
            )
        )
        val bindings = PlanningContext(context)
        val modelCtx = bindings.forModel()
        val recAlias = modelCtx.getJSONArray("recentOperations").getJSONObject(0).getJSONArray("records").getJSONObject(0).s("id")
        assertTrue(recAlias.startsWith("r"))
        val wfList = modelCtx.getJSONArray("workflows")
        assertEquals(1, wfList.length())
        val wfAlias = wfList.getJSONObject(0).s("id")
        assertTrue(wfAlias.startsWith("w"))
        assertTrue(wfList.getJSONObject(0).optBoolean("enabled"))

        // 还原 record 短别名 (r*) 和 atlas.setWorkflowStatus(id=wfAlias) 为真实 UUID
        val boundEdit = bindings.bindArgs("atlas.editRecord", obj("id" to recAlias, "date" to "2026-11-17"))
        assertEquals(realRecordId, boundEdit.s("id"))
        val boundToggle = bindings.bindArgs("atlas.setWorkflowStatus", obj("id" to wfAlias, "enabled" to false))
        assertEquals(realWorkflowId, boundToggle.s("id"))
    }

    @Test
    fun executionSummaryReportsTriggeredWorkflows() {
        // 可解释的触发回执摘要：真实触发显示工作流名称与产物
        val triggeredReceipt = obj(
            "steps" to obj(
                "s1" to obj(
                    "id" to "rec-1",
                    "metricTitle" to "跑步距离",
                    "recordTitle" to "跑步",
                    "displayValue" to "3 公里",
                    "triggeredWorkflows" to JSONArray().put(
                        obj(
                            "workflowId" to "wf1",
                            "workflowTitle" to "跑步自动记咖啡",
                            "executed" to JSONArray().put(
                                obj("actionId" to "atlas.record", "recordId" to "rec-2", "metricTitle" to "咖啡", "displayValue" to "1 杯", "date" to "2026-11-18")
                            )
                        )
                    )
                )
            )
        )
        val summary = deterministicExecutionSummary(triggeredReceipt)
        assertTrue(summary.contains("跑步 3 公里"))
        assertTrue(summary.contains("跑步自动记咖啡"))
        assertTrue(summary.contains("咖啡 1 杯"))
    }
}
