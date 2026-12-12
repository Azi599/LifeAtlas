package com.lifeatlas.app

import androidx.compose.ui.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class ThemeAndDesignSystemUnitTest {

    @Test
    fun allPresetsPassRuntimeResolutionContrastBorderChartAndSystemBarGates() {
        val presets = ThemeDefaults.presets()
        assertTrue("至少保留默认与可选预设主题", presets.size >= 5)
        assertEquals(ThemeDefaults.ID, presets.first().s("id"))
        assertEquals(ThemeDefaults.TITLE, presets.first().s("title"))
        assertTrue("保留纯净白经典可选预设", presets.any { it.s("id") == "white" })

        for (preset in presets) {
            val id = preset.s("id")
            val cfg = JSONObject(preset.s("config"))
            ThemeDefaults.validate(cfg)
            for (dark in listOf(false, true)) {
                val modeName = if (dark) "dark" else "light"
                val resolved = resolveAtlasTheme(cfg, dark)
                val colors = resolved.scheme
                val tokens = resolved.tokens

                // 1. 正文、辅助文、主操作、按钮文字、错误提示对实际承载底色 ≥ 4.5:1
                assertTrue("$id/$modeName onSurface vs surface", effectiveContrastRatio(colors.onSurface, colors.surface) >= 4.5)
                assertTrue("$id/$modeName onSurfaceVariant vs surface", effectiveContrastRatio(colors.onSurfaceVariant, colors.surface) >= 4.5)
                assertTrue("$id/$modeName onSurfaceVariant vs surfaceContainerLow", effectiveContrastRatio(colors.onSurfaceVariant, colors.surfaceContainerLow) >= 4.5)
                assertTrue("$id/$modeName primary vs surface", effectiveContrastRatio(colors.primary, colors.surface) >= 4.5)
                assertTrue("$id/$modeName onPrimary vs primary", effectiveContrastRatio(colors.onPrimary, colors.primary) >= 4.5)
                assertTrue("$id/$modeName onPrimaryContainer vs primaryContainer", effectiveContrastRatio(colors.onPrimaryContainer, colors.primaryContainer) >= 4.5)
                assertTrue("$id/$modeName error vs surface", effectiveContrastRatio(colors.error, colors.surface) >= 4.5)
                assertTrue("$id/$modeName onError vs error", effectiveContrastRatio(colors.onError, colors.error) >= 4.5)

                // 2. 背景正文对纯底/渐变两端/中点/叠光晕最差底色 ≥ 4.5:1
                assertTrue("$id/$modeName worstBackdropColors 非空", resolved.worstBackdropColors.isNotEmpty())
                for (bg in resolved.worstBackdropColors) {
                    assertTrue(
                        "$id/$modeName onBackground vs worst bg (${effectiveContrastRatio(colors.onBackground, bg)})",
                        effectiveContrastRatio(colors.onBackground, bg) >= 4.5
                    )
                }

                // 3. 必要控件边界 ≥ 3.0:1（覆盖纯净白、深色等所有主题）
                assertTrue(
                    "$id/$modeName controlBorder vs surface (${effectiveContrastRatio(tokens.controlBorder, colors.surface)})",
                    effectiveContrastRatio(tokens.controlBorder, colors.surface) >= 3.0
                )
                assertTrue(
                    "$id/$modeName controlBorder vs surfaceContainerLow (${effectiveContrastRatio(tokens.controlBorder, colors.surfaceContainerLow)})",
                    effectiveContrastRatio(tokens.controlBorder, colors.surfaceContainerLow) >= 3.0
                )

                // 4. 图表调色板全部系列对表面 ≥ 3.0:1
                assertEquals("$id/$modeName chartPalette 应包含 6 色", 6, tokens.chartPalette.size)
                tokens.chartPalette.forEachIndexed { idx, seriesColor ->
                    assertTrue(
                        "$id/$modeName chartPalette[$idx] vs surface (${effectiveContrastRatio(seriesColor, colors.surface)})",
                        effectiveContrastRatio(seriesColor, colors.surface) >= 3.0
                    )
                }

                // 5. 状态栏与导航栏图标对真实合成背景 ≥ 4.5:1
                val statusIcon = onColor(tokens.statusBarBackdrop)
                val navIcon = onColor(tokens.navigationBarBackdrop)
                assertTrue("$id/$modeName status bar icon contrast", effectiveContrastRatio(statusIcon, tokens.statusBarBackdrop) >= 4.5)
                assertTrue("$id/$modeName nav bar icon contrast", effectiveContrastRatio(navIcon, tokens.navigationBarBackdrop) >= 4.5)
            }
        }
    }

    @Test
    fun pureWhiteThemeRemainsSolidWithoutAuroraOrGradient() {
        val white = ThemeDefaults.presets().first { it.s("id") == "white" }
        val cfg = JSONObject(white.s("config"))
        val lightResolved = resolveAtlasTheme(cfg, dark = false)
        assertTrue("纯净白不应启用渐变", lightResolved.tokens.gradient.isEmpty())
        assertFalse("纯净白不应启用光晕", lightResolved.tokens.auroraAtmosphere)
        assertEquals(Color.White, lightResolved.scheme.background)
        assertTrue(effectiveContrastRatio(lightResolved.tokens.controlBorder, Color.White) >= 3.0)
    }

    @Test
    fun extremeCustomConfigurationsMaintainSystemBarAndTextContrast() {
        // 1. DEF-013 精确反例：#404040 纯底 + #BABABA 文字
        val midGray = ThemeDefaults.config(gradient = false, aurora = false)
        midGray.getJSONObject("light")
            .put("background", "#404040")
            .put("surface", "#404040")
            .put("text", "#BABABA")
            .put("secondaryText", "#A8A8A8")
        val grayResolved = resolveAtlasTheme(midGray, dark = false)
        assertEquals("中深灰底必须选择白色状态栏图标", Color.White, onColor(grayResolved.tokens.statusBarBackdrop))
        assertTrue(effectiveContrastRatio(onColor(grayResolved.tokens.statusBarBackdrop), grayResolved.tokens.statusBarBackdrop) >= 4.5)
        assertTrue(effectiveContrastRatio(grayResolved.scheme.onSurface, grayResolved.scheme.surface) >= 4.5)

        // 2. 极低对比度浅色配置 + 极端黑白渐变
        val extremeGradient = ThemeDefaults.config(gradient = true, aurora = true)
        extremeGradient.getJSONObject("light")
            .put("primary", "#FFFEEE")
            .put("surface", "#FFFFFF")
            .put("text", "#EEEEEE")
            .put("secondaryText", "#F2F2F2")
            .put("stops", JSONArray().put(obj("color" to "#111111", "position" to 0.0)).put(obj("color" to "#FFFFFF", "position" to 1.0)))
        val gradResolved = resolveAtlasTheme(extremeGradient, dark = false)
        assertTrue(effectiveContrastRatio(gradResolved.scheme.primary, gradResolved.scheme.surface) >= 4.5)
        assertTrue(effectiveContrastRatio(gradResolved.scheme.onSurface, gradResolved.scheme.surface) >= 4.5)
        assertTrue(effectiveContrastRatio(gradResolved.tokens.controlBorder, gradResolved.scheme.surface) >= 3.0)
        assertTrue(effectiveContrastRatio(onColor(gradResolved.tokens.statusBarBackdrop), gradResolved.tokens.statusBarBackdrop) >= 4.5)
        assertTrue(effectiveContrastRatio(onColor(gradResolved.tokens.navigationBarBackdrop), gradResolved.tokens.navigationBarBackdrop) >= 4.5)
    }

    @Test
    fun alphaCompositeContrastAccuratelyDetectsLowContrastOverlay() {
        val paleOverWhite = Color(0xFF524C70).copy(alpha = 0.5f)
        val rawRatio = contrastRatio(paleOverWhite, Color.White)
        val compositedRatio = effectiveContrastRatio(paleOverWhite, Color.White)
        assertTrue("未合成比值偏高", rawRatio > compositedRatio)
        assertTrue("50% 透明灰叠白底真实对比度低于 4.5:1", compositedRatio < 4.5)
    }

    @Test
    fun compositionBarScaleMatchesTinyNonZeroNegativeAndZeroSamples() {
        // DEF-022 精确反例：0..1e-10
        val tinyScale = chartScale(listOf(0.0, 1e-10), includeZero = true)
        assertEquals(1e-10, effectiveChartSpan(tinyScale), 1e-18)
        assertEquals(1.0f, compositionBarHeightRatio(1e-10, tinyScale), 1e-4f)
        assertEquals(0.0f, compositionBarHeightRatio(0.0, tinyScale), 1e-4f)

        // 全零样本
        val zeroScale = chartScale(listOf(0.0, 0.0), includeZero = true)
        assertTrue(effectiveChartSpan(zeroScale) > 0.0)
        assertEquals(0.0f, compositionBarHeightRatio(0.0, zeroScale), 1e-4f)

        // 正负混合样本
        val mixedScale = chartScale(listOf(-50.0, 0.0, 150.0), includeZero = true)
        assertEquals(200.0, effectiveChartSpan(mixedScale), 1e-9)
        assertEquals(0.25f, compositionBarHeightRatio(-50.0, mixedScale), 1e-4f)
        assertEquals(0.75f, compositionBarHeightRatio(150.0, mixedScale), 1e-4f)
    }

    @Test
    fun workspacePagingPreservesAllTextAndNeverSplitsCitationsAcross32000Boundary() {
        val totalLen = 40_000
        val text = buildString(totalLen) {
            repeat(totalLen / 100) { line ->
                append("L").append(line.toString().padStart(4, '0')).append(" ".repeat(94)).append('\n')
            }
        }
        val req = AnalysisRecordsRequest(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 24), AnalysisRecordKind.VALUE)
        val citations = listOf(
            WorkspaceCitation(10, 26, req),          // 首段
            WorkspaceCitation(11_992, 12_015, req),  // 第 1 分页边界附近
            WorkspaceCitation(31_990, 32_018, req),  // 跨越旧 32,000 硬截断边界
            WorkspaceCitation(38_500, 38_520, req)   // 远超 32,000 之后的尾部依据
        )
        val pages = sliceWorkspacePages(text.length, citations, text = text, targetPageChars = 12_000)
        assertTrue("长文档应拆分为多页", pages.size >= 3)
        assertEquals(0, pages.first().first)
        assertEquals(text.length - 1, pages.last().last)
        // 页面连续无遗漏、无重叠
        pages.zipWithNext().forEach { (prev, next) ->
            assertEquals(prev.last + 1, next.first)
        }
        // 每条依据都完整落于某一单页内，零截断、零丢失
        for (c in citations) {
            val containing = pages.filter { c.start >= it.first && c.end <= it.last + 1 }
            assertEquals("依据 [${c.start}, ${c.end}) 应完整落于唯一页面", 1, containing.size)
        }
    }

    @Test
    fun auroraDefaultHasAtmosphereAndMultiStopSunriseGradient() {
        val cfg = ThemeDefaults.config()
        val light = cfg.getJSONObject("light")
        val dark = cfg.getJSONObject("dark")
        assertTrue(light.optBoolean("aurora"))
        assertTrue(light.optBoolean("gradient"))
        assertEquals(3, light.getJSONArray("stops").length())
        assertTrue(dark.optBoolean("aurora"))
        assertTrue(dark.optBoolean("gradient"))
        assertEquals(3, dark.getJSONArray("stops").length())
    }
}
