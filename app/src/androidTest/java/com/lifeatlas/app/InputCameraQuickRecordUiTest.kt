package com.lifeatlas.app

import android.content.Intent
import android.provider.MediaStore
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class InputCameraQuickRecordUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    @Test
    fun plusMenuShowsPhotoCameraFileInNormalAndClarificationModes() {
        // 1. 正常输入页加号入口
        rule.onNodeWithContentDescription("添加拍照、图片或文件").performClick()
        rule.onNodeWithText("拍照").assertIsDisplayed()
        rule.onNodeWithText("图片").assertIsDisplayed()
        rule.onNodeWithText("文件").assertIsDisplayed()
        rule.onNodeWithText("添加图片 / 拍照").assertDoesNotExist()
        rule.onNodeWithText("添加文件（表格 / 文档）").assertDoesNotExist()

        // 切回输入框（关闭菜单）
        rule.onNodeWithTag("command-input").performClick()
        rule.waitForIdle()

        // 2. 追问状态下的加号入口行为一致
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val questionResult = obj(
            "message" to "请补充图片或说明",
            "question" to obj(
                "question" to "请补充图片或说明",
                "originalInput" to "记录刚才的消费",
                "rawInput" to "记录刚才的消费",
                "next" to "reply",
                "options" to JSONArray()
            )
        )
        runBlocking { vm.work("追问测试") { questionResult }.join() }
        rule.waitForIdle()

        rule.onNodeWithContentDescription("添加拍照、图片或文件").performClick()
        rule.onNodeWithText("拍照").assertIsDisplayed()
        rule.onNodeWithText("图片").assertIsDisplayed()
        rule.onNodeWithText("文件").assertIsDisplayed()

        // 取消追问
        rule.onNodeWithText("取消").performClick()
        rule.waitForIdle()
    }

    @Test
    fun cameraIntentAndFileProviderUriAndDraftPreservationOnCancel() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val authority = "${context.packageName}.updates"

        // 1. 校验 FileProvider 路径配置（camera/ 目录可正常生成 content:// URI）
        val tempFile = CameraCaptureAdapter.createTempPhotoFile(context.cacheDir)
        val contentUri = FileProvider.getUriForFile(context, authority, tempFile)
        assertEquals("content", contentUri.scheme)
        assertTrue(contentUri.toString().contains(authority))

        // 2. 校验无相机分支不会伪装成图库且保留草稿
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        vm.saveDraft("午餐小票草稿")
        rule.waitForIdle()
        val unavailable = CameraCaptureAdapter.prepareCameraCapture(
            context = context,
            authority = authority,
            cameraAvailable = false
        )
        assertTrue(unavailable is CameraLaunchOutcome.Unavailable)
        assertEquals("午餐小票草稿", vm.ui.value.draft)

        // 3. 校验真实相机 Intent 动作符合 Android 规范，且拍照返回照片能进入草稿预览并发送
        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, CameraCaptureAdapter.cameraIntent().action)
        val bitmap = android.graphics.Bitmap.createBitmap(120, 120, android.graphics.Bitmap.Config.ARGB_8888)
        tempFile.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()

        val outcome = CameraCaptureAdapter.resolveCameraResult(true, tempFile.absolutePath)
        assertTrue(outcome is CameraResultOutcome.Captured)
        vm.addCapturedPhoto((outcome as CameraResultOutcome.Captured).file)
        rule.waitUntil(5000) { vm.ui.value.attachments.isNotEmpty() }
        assertEquals("午餐小票草稿", vm.ui.value.draft)
        rule.onNodeWithContentDescription("移除附件：${vm.ui.value.attachments.first().name}").assertExists()

        // 清理测试附件与草稿
        vm.removeAttachment(vm.ui.value.attachments.first().id)
        vm.saveDraft("")
    }

    @Test
    fun quickRecordToggleCustomSelectionClearAndRestartPersistence() {
        var vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val suffix = System.currentTimeMillis()
        val mealId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "餐费$suffix", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val waterId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "饮水$suffix", "config" to obj("kind" to "CHANGE", "unit" to "杯"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        vm.resetQuickRecordSelection()
        vm.setQuickRecordEnabled(true)
        runBlocking { vm.refresh().join() }
        rule.waitForIdle()

        // 1. 打开管理快捷记录，自定义仅选「餐费」，并验证首页显示且重启后保留
        rule.onNodeWithContentDescription("管理快捷记录").performClick()
        rule.onNodeWithText("清空").performClick()
        rule.onNodeWithText("餐费$suffix").performClick()
        rule.onNodeWithText("完成").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("餐费$suffix").assertIsDisplayed()
        rule.onNodeWithText("饮水$suffix").assertDoesNotExist()

        rule.activityRule.scenario.recreate()
        vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        runBlocking { vm.refresh().join() }
        rule.waitForIdle()
        rule.onNodeWithText("餐费$suffix").assertIsDisplayed()

        // 2. 轻松关闭快捷记录 -> 输入页隐藏 -> 从「我的」找回开关
        rule.onNodeWithContentDescription("管理快捷记录").performClick()
        rule.onNodeWithTag("quick-record-switch").performClick()
        rule.onNodeWithText("完成").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("餐费$suffix").assertDoesNotExist()

        rule.onNodeWithTag("tab-settings").performClick()
        rule.onNodeWithText("快捷记录").performClick()
        rule.onNodeWithText("已关闭").assertIsDisplayed()
        rule.onNodeWithTag("quick-record-switch").performClick()
        rule.waitForIdle()
        assertTrue(vm.ui.value.quickConfig.enabled)

        // 3. 显式清空并切回输入页，重启后绝不静默补回自动推荐
        rule.onNodeWithText("清空").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("tab-workspace").performClick()
        rule.activityRule.scenario.recreate()
        vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        runBlocking { vm.refresh().join() }
        rule.waitForIdle()
        assertTrue(vm.ui.value.quickConfig.customized)
        assertTrue(vm.ui.value.quickConfig.selectedIds.isEmpty())
        rule.onNodeWithText("餐费$suffix").assertDoesNotExist()
        rule.onNodeWithText("饮水$suffix").assertDoesNotExist()

        // 恢复默认状态
        vm.resetQuickRecordSelection()
        vm.setQuickRecordEnabled(true)
    }

    @Test
    fun mealFormHidesUnfilledNutritionBehindExpandableMoreAndReceiptNeverShowsPending() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val fields = JSONArray()
            .put(obj("id" to "calories", "title" to "热量(kcal)", "type" to "decimal", "required" to false))
            .put(obj("id" to "protein", "title" to "蛋白质(g)", "type" to "decimal", "required" to false))
        val mealId = vm.actions.single(
            "atlas.createObject",
            obj(
                "type" to "METRIC",
                "title" to "餐费",
                "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense", "fields" to fields)
            )
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val plan = obj(
            "requestId" to uid(),
            "title" to "记录餐费",
            "steps" to JSONArray().put(
                obj(
                    "stepId" to "r1",
                    "actionId" to "atlas.record",
                    "args" to obj(
                        "metricId" to mealId,
                        "value" to "25",
                        "unit" to "元",
                        "recordTitle" to "午餐",
                        "date" to java.time.LocalDate.now().toString()
                    )
                )
            )
        )
        runBlocking { vm.execute(plan, confirmed = true).join() }
        runBlocking { vm.refresh().join() }
        rule.waitForIdle()

        // 已完成餐费结果中不出现「待补数值」，显示实际金额
        rule.onAllNodesWithText("待补数值").assertCountEquals(0)
        rule.onNodeWithText("-25 元").performScrollTo().assertIsDisplayed()

        // 点击该记录进入详情/修改表单：优先显示金额与商户，未填的热量/蛋白质折叠在「更多字段（2）」中，且展开可访问
        rule.onNodeWithText("午餐").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("热量(kcal)").assertDoesNotExist()
        rule.onNodeWithText("更多字段（2）").performScrollTo().performClick()
        rule.onNodeWithText("热量(kcal)").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("蛋白质(g)").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("取消").performClick()
    }

    @Test
    fun singleAndMultiDimQuickChips_focusAndCloseSafelyWithoutCrash() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val distId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "跑步距离", "config" to obj("kind" to "CHANGE", "unit" to "公里"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val durId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "跑步时长", "config" to obj("kind" to "ALLOCATION", "unit" to "分钟"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        vm.actions.single(
            "atlas.setActivityDefinition",
            obj(
                "activity" to "跑步",
                "dimensions" to JSONArray()
                    .put(obj("role" to "distance", "label" to "距离", "metricId" to distId, "metricTitle" to "跑步距离", "unit" to "公里"))
                    .put(obj("role" to "duration", "label" to "时长", "metricId" to durId, "metricTitle" to "跑步时长", "unit" to "分钟"))
            )
        )
        runBlocking { vm.refresh().join() }
        rule.waitForIdle()

        // 1. 打开单值快捷并快速切换关闭，无异常
        rule.runOnUiThread { vm.startQuickRecord(distId) }
        rule.waitForIdle()
        rule.onNodeWithTag("command-input").performTextInput("5")
        rule.runOnUiThread { vm.closeQuickRecord() }
        rule.waitForIdle()

        // 2. 打开多维快捷（未挂载单值 focusComposer，不会崩溃）并可正常输入与关闭
        rule.runOnUiThread { vm.startQuickRecord("activity:跑步") }
        rule.waitForIdle()
        rule.onNodeWithTag("quick-field-distance").performTextInput("3.2")
        rule.onNodeWithTag("quick-field-duration").performTextInput("25")
        rule.runOnUiThread { vm.closeQuickRecord() }
        rule.waitForIdle()
    }
}
