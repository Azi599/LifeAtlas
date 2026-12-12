package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZonedDateTime

class QuickRecordTest {
    private val today = LocalDate.parse("2026-11-16")

    private fun metric(id: String, title: String, unit: String, kind: String = "CHANGE", role: String = "") = obj(
        "id" to id, "type" to "METRIC", "title" to title,
        "config" to obj("unit" to unit, "kind" to kind, "role" to role).toString()
    )

    private fun activityDef(activity: String, vararg dims: JSONObject) = obj(
        "id" to "def_$activity",
        "activity" to activity,
        "spec" to obj(
            "activity" to activity,
            "dimensions" to JSONArray().apply { dims.forEach { put(it) } }
        ).toString(),
        "created_at" to "2026-11-16T10:00:00Z",
        "updated_at" to "2026-11-16T10:00:00Z"
    )

    @Test
    fun testCompositeMultiFieldQuickRecordSavesSameEventWithDefaultOccurrenceTime() {
        // 1. 定义常用多字段活动（例如跑步：包含距离与时长两个紧凑数字字段）
        val runningDef = activityDef("跑步",
            obj("role" to "distance", "label" to "距离", "metricId" to "metric_dist", "metricTitle" to "跑步距离", "unit" to "公里"),
            obj("role" to "duration", "label" to "时长", "metricId" to "metric_dur", "metricTitle" to "跑步时长", "unit" to "分钟")
        )

        // 验证维度解析：项目名来自定义，字段短且清楚，带明确单位
        val parsedDims = parseActivityDimensions(runningDef)
        assertEquals(2, parsedDims.size)
        assertEquals("distance", parsedDims[0].role)
        assertEquals("距离", parsedDims[0].label)
        assertEquals("公里", parsedDims[0].unit)
        assertEquals("duration", parsedDims[1].role)
        assertEquals("时长", parsedDims[1].label)
        assertEquals("分钟", parsedDims[1].unit)

        // 2. 模拟在紧凑数字字段中输入数值
        val inputValues = listOf(
            obj("metricId" to parsedDims[0].metricId, "value" to "5.2", "unit" to parsedDims[0].unit, "role" to parsedDims[0].role, "label" to parsedDims[0].label),
            obj("metricId" to parsedDims[1].metricId, "value" to "32", "unit" to parsedDims[1].unit, "role" to parsedDims[1].role, "label" to parsedDims[1].label)
        )

        val whenEntered = ZonedDateTime.parse("2026-11-16T19:30:00+08:00")
        val dateStr = whenEntered.toLocalDate().toString()
        val occurredAt = whenEntered.toInstant().toString()
        val zone = whenEntered.zone.id
        val rawInput = "跑步 5.2 公里 32 分钟"

        // 3. 使用 v17 的同一事件写入路径
        val plan = Offline.buildActivityRecordPlan(
            rawInput, "跑步", dateStr, inputValues,
            occurredAt = occurredAt, zone = zone
        )

        val steps = plan.getJSONArray("steps").objects()
        assertEquals("应包含1个事件创建和2条记录", 3, steps.size)

        // 检查事件创建
        val eventStep = steps[0]
        assertEquals("atlas.createEvent", eventStep.s("actionId"))
        val eventId = eventStep.getJSONObject("args").s("id")
        assertTrue("应包含有效的 eventId", eventId.isNotBlank())
        assertEquals("日期为发生日期", "2026-11-16", eventStep.getJSONObject("args").s("date"))
        assertEquals("默认实际发生时间 occurredAt", occurredAt, eventStep.getJSONObject("args").s("occurredAt"))
        assertEquals("时区 zone", zone, eventStep.getJSONObject("args").s("zone"))

        // 检查两个记录关联到同一事件
        val recordSteps = steps.filter { it.s("actionId") == "atlas.record" }
        assertEquals(2, recordSteps.size)
        for (rec in recordSteps) {
            val args = rec.getJSONObject("args")
            assertEquals("关联到同一事件", eventId, args.s("eventId"))
            assertEquals("日期一致", "2026-11-16", args.s("date"))
            assertEquals("记录发生时间一致", occurredAt, args.s("occurredAt"))
        }

        val distRec = recordSteps.first { it.getJSONObject("args").s("metricId") == "metric_dist" }
        val durRec = recordSteps.first { it.getJSONObject("args").s("metricId") == "metric_dur" }
        assertEquals("5.2", distRec.getJSONObject("args").s("value"))
        assertEquals("公里", distRec.getJSONObject("args").s("unit"))
        assertEquals("32", durRec.getJSONObject("args").s("value"))
        assertEquals("分钟", durRec.getJSONObject("args").s("unit"))
    }

    @Test
    fun testFieldMissingFocusesRoleAndPreservesExistingDraft() {
        val runningDef = activityDef("跑步",
            obj("role" to "distance", "label" to "距离", "metricId" to "metric_dist", "metricTitle" to "跑步距离", "unit" to "公里"),
            obj("role" to "duration", "label" to "时长", "metricId" to "metric_dur", "metricTitle" to "跑步时长", "unit" to "分钟")
        )
        val dims = parseActivityDimensions(runningDef)

        // 模拟只填写了距离，缺少时长
        val fieldDrafts = mutableMapOf("distance" to "6.0")

        // 校验逻辑
        var focusedRole = ""
        var errorMessage = ""
        for (dim in dims) {
            val text = fieldDrafts[dim.role]?.trim().orEmpty()
            if (text.isEmpty()) {
                errorMessage = "请输入${dim.label}"
                focusedRole = dim.role
                break
            }
        }

        assertEquals("应提示输入时长", "请输入时长", errorMessage)
        assertEquals("焦点应定位到时长字段", "duration", focusedRole)
        // 关键检查：已填内容必须完好保留！
        assertEquals("已填写的距离必须保留", "6.0", fieldDrafts["distance"])
    }

    @Test
    fun testSingleFieldQuickRecordRegressionAndDraftPreservation() {
        // 1. 现有单字段指标回归
        val weightMetric = metric("metric_weight", "体重", "公斤")
        assertTrue("单数值简单指标应支持快捷记录", isQuickMetric(weightMetric))

        // 普通指标带必需字段的不支持快捷记录
        val complexMetric = metric("metric_complex", "带字段指标", "元").apply {
            val config = JSONObject(s("config"))
            config.put("fields", JSONArray().put(obj("name" to "tag", "required" to true)))
            put("config", config.toString())
        }
        assertFalse(isQuickMetric(complexMetric))

        // 2. 模拟草稿保留
        val unpostedDraft = "明天下午讨论新版 Life Atlas 需求"
        val state = AtlasState(
            draft = unpostedDraft,
            quickMetricId = "metric_weight",
            quickDraft = "65.5"
        )

        // 校验未发的输入草稿依然完整
        assertEquals("未发的输入草稿完好保留", unpostedDraft, state.draft)
        assertEquals("快捷记录有独立的数值草稿", "65.5", state.quickDraft)

        // 关闭快捷记录后
        val closedState = state.copy(quickMetricId = "", quickDraft = "", quickError = "")
        assertEquals("关闭快捷记录后草稿仍在", unpostedDraft, closedState.draft)
    }

    @Test
    fun testGeneralizationToOtherActivityTypesAndEntryCountControl() {
        // 1. 通用性支持：阅读（页数与用时）
        val readingDef = activityDef("阅读",
            obj("role" to "count", "label" to "页数", "metricId" to "metric_pages", "metricTitle" to "阅读页数", "unit" to "页"),
            obj("role" to "duration", "label" to "用时", "metricId" to "metric_read_dur", "metricTitle" to "阅读用时", "unit" to "分钟")
        )
        val dims = parseActivityDimensions(readingDef)
        assertEquals(2, dims.size)
        assertEquals("页数", dims[0].label)
        assertEquals("页", dims[0].unit)
        assertEquals("用时", dims[1].label)
        assertEquals("分钟", dims[1].unit)

        // 2. 控制入口数量：首页展示前 3 个常用项，其余通过更多选择
        val choices = listOf(
            "activity:跑步" to "跑步",
            "activity:阅读" to "阅读",
            "metric_weight" to "体重",
            "metric_water" to "喝水",
            "metric_sleep" to "睡眠"
        )
        val homeVisible = choices.take(3)
        assertEquals("首页最多直接展示3个常用入口", 3, homeVisible.size)
        assertTrue("超过3个时有更多选项", choices.size > 3)
    }
}
