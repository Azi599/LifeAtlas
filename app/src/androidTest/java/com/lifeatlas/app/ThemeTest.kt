package com.lifeatlas.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ThemeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun arbitraryColorsKeepReadableControlsAndDynamicFields() {
        val config = ThemeDefaults.config()
        config.getJSONObject("light").put("primary", "#FFFEEE").put("surface", "#FFFFFF").put("text", "#EEEEEE")
        var foreground = Color.White
        var background = Color.White
        var action = Color.White
        var controlBorder = Color.White
        var statusBackdrop = Color.White
        var navBackdrop = Color.White
        rule.setContent {
            AtlasTheme(config, false) {
                val colors = MaterialTheme.colorScheme
                val tokens = LocalAtlasTokens.current
                SideEffect {
                    foreground = colors.onSurface
                    background = colors.surface
                    action = colors.primary
                    controlBorder = tokens.controlBorder
                    statusBackdrop = tokens.statusBarBackdrop
                    navBackdrop = tokens.navigationBarBackdrop
                }
                DynamicField(obj("id" to "hours", "title" to "独立生成的长字段名称：本次观测的持续时间", "type" to "decimal"), "12") {}
            }
        }
        rule.waitForIdle()
        assertTrue(effectiveContrastRatio(foreground, background) >= 4.5)
        assertTrue(effectiveContrastRatio(action, background) >= 4.5)
        assertTrue(effectiveContrastRatio(controlBorder, background) >= 3.0)
        assertTrue(effectiveContrastRatio(onColor(statusBackdrop), statusBackdrop) >= 4.5)
        assertTrue(effectiveContrastRatio(onColor(navBackdrop), navBackdrop) >= 4.5)
        rule.onNodeWithText("独立生成的长字段名称：本次观测的持续时间").assertExists()
        rule.onNodeWithText("12").assertExists()
    }

    @Test
    fun midGrayBackgroundWithLightGrayTextStillChoosesHighContrastSystemBarIcons() {
        val config = ThemeDefaults.config(gradient = false, aurora = false)
        config.getJSONObject("light")
            .put("background", "#404040")
            .put("surface", "#404040")
            .put("text", "#BABABA")
            .put("secondaryText", "#A8A8A8")
        var statusBackdrop = Color.White
        var navBackdrop = Color.White
        rule.setContent {
            AtlasTheme(config, false) {
                val tokens = LocalAtlasTokens.current
                SideEffect {
                    statusBackdrop = tokens.statusBarBackdrop
                    navBackdrop = tokens.navigationBarBackdrop
                }
            }
        }
        rule.waitForIdle()
        val statusIcon = onColor(statusBackdrop)
        val navIcon = onColor(navBackdrop)
        assertEquals("深灰底应选择白色状态栏图标而非黑色图标", Color.White, statusIcon)
        assertTrue(effectiveContrastRatio(statusIcon, statusBackdrop) >= 4.5)
        assertTrue(effectiveContrastRatio(navIcon, navBackdrop) >= 4.5)
    }
}
