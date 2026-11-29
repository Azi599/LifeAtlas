package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class QueryCaliberAndTimelineDeleteUnitTest {
    private fun metric(id: String, title: String, unit: String, kind: String, role: String = "") = obj(
        "id" to id,
        "title" to title,
        "type" to "METRIC",
        "config" to obj("unit" to unit, "kind" to kind, "role" to role).toString()
    )

    @Test
    fun planningContextExposesViewCaliberAndUnaliasesCenterMetricId() {
        val viewConfig = obj(
            "component" to "schema",
            "components" to JSONArray().put(obj(
                "component" to "chart",
                "chart" to "ring",
                "metricIds" to JSONArray().put("metric-a").put("metric-b"),
                "centerMetricId" to "metric-total",
                "dateMode" to "CURRENT",
                "projection" to "ACCOUNT_BALANCE"
            ))
        )
        val ctx = obj(
            "objects" to JSONArray()
                .put(metric("metric-total", "总资产", "元", "SNAPSHOT", "balance"))
                .put(metric("metric-a", "账户甲余额", "元", "SNAPSHOT", "balance"))
                .put(metric("metric-b", "账户乙余额", "元", "SNAPSHOT", "balance"))
                .put(obj("id" to "view-1", "type" to "VIEW", "title" to "总资产构成", "config" to viewConfig.toString()))
        )
        val bindings = PlanningContext(ctx)
        val modelCtx = bindings.forModel()
        val viewObj = modelCtx.getJSONArray("objects").objects().first { it.s("title") == "总资产构成" }
        val comp = viewObj.getJSONArray("components").getJSONObject(0)
        val centerAlias = comp.s("centerMetricId")
        assertTrue(centerAlias.startsWith("m"))
        assertEquals("CURRENT", comp.s("dateMode"))
        assertEquals("ACCOUNT_BALANCE", comp.s("projection"))
        assertEquals(2, comp.getJSONArray("metricIds").length())

        val boundArgs = bindings.bindArgs("atlas.analyze", obj("centerMetricId" to centerAlias))
        assertEquals("metric-total", boundArgs.s("centerMetricId"))
    }
}
