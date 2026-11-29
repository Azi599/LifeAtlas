package com.lifeatlas.app

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartSwitchTest {
    @Test
    fun normalizeAndResolveChartStylesForMultiMetricComposition() {
        val component = obj(
            "component" to "chart",
            "chart" to "ring",
            "metricIds" to JSONArray(listOf("cash", "wechat", "alipay")),
            "centerMetricId" to "total"
        )
        val supported = supportedChartStylesForComponent(component)
        assertEquals(listOf("ring", "bar"), supported)
        assertFalse("多指标构成图不应提供趋势折线图假选项", "line" in supported)
        assertFalse("多指标构成图不应提供日历热力图假选项", "heatmap" in supported)

        assertEquals("ring", normalizeChartStyle("pie"))
        assertEquals("ring", resolvedChartStyle("pie", supported))
        assertEquals("bar", resolvedChartStyle("bar", supported))
        // 历史脏数据如果存成 line，渲染阶段必须安全回退到可画的 ring
        assertEquals("ring", resolvedChartStyle("line", supported))
    }

    @Test
    fun snapshotMetricExcludesCompositionRingAndSupportsTrendBarHeatmap() {
        val component = obj("component" to "chart", "metricId" to "weight", "chart" to "line")
        val snapshotConfig = obj("kind" to "SNAPSHOT", "unit" to "kg", "aggregate" to "LAST_SNAPSHOT")
        val supported = supportedChartStylesForComponent(component, snapshotConfig)
        assertEquals(listOf("line", "bar", "heatmap"), supported)
        assertFalse("快照类指标不能跨天累加求占比", "ring" in supported)
        assertEquals("line", resolvedChartStyle("ring", supported))
    }

    @Test
    fun changeAndCategoricalFieldExposeOnlyMeaningfulStyles() {
        val changeComponent = obj("component" to "chart", "metricId" to "meals", "chart" to "bar")
        val changeConfig = obj("kind" to "CHANGE", "unit" to "元", "aggregate" to "SUM")
        assertEquals(listOf("line", "bar", "heatmap", "ring"), supportedChartStylesForComponent(changeComponent, changeConfig))

        val categoricalField = obj("id" to "mood", "title" to "心情", "type" to "choice")
        val fieldSupported = supportedChartStylesForComponent(changeComponent, changeConfig, categoricalField)
        assertEquals(listOf("ring", "bar"), fieldSupported)
        assertTrue(chartStyleLabel("bar") == "柱状图")
        assertTrue(chartStyleLabel("pie") == "占比图")
    }
}
