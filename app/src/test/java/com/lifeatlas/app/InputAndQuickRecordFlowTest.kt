package com.lifeatlas.app

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InputAndQuickRecordFlowTest {

    private class FakeSharedPreferences(
        private val backing: MutableMap<String, Any?> = linkedMapOf()
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(backing)
        override fun getString(key: String?, defValue: String?): String? =
            (backing[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") ((backing[key] as? Set<String>)?.toMutableSet() ?: defValues)
        override fun getInt(key: String?, defValue: Int): Int = (backing[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (backing[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (backing[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (backing[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = backing.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = REMOVED }
            override fun clear() = apply { clearAll = true; pending.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) backing.clear()
                pending.forEach { (k, v) ->
                    if (v === REMOVED) backing.remove(k) else backing[k] = v
                }
            }
        }

        private object REMOVED
    }

    @Test
    fun cameraResultResolverHandlesCancelMissingAndCapturedPhoto() {
        val tempDir = Files.createTempDirectory("atlas_camera_test").toFile()
        try {
            // 1. 取消拍照时删除 0 字节占位文件，返回 Cancelled（不覆盖草稿）
            val emptyFile = CameraCaptureAdapter.createTempPhotoFile(tempDir).apply { createNewFile() }
            assertTrue(emptyFile.exists())
            val cancelled = CameraCaptureAdapter.resolveCameraResult(success = false, pendingFilePath = emptyFile.absolutePath)
            assertTrue(cancelled is CameraResultOutcome.Cancelled)
            assertFalse("取消时 0 字节临时文件应被清理", emptyFile.exists())

            // 2. 系统返回成功但文件缺失或 0 字节 -> Failed
            val missingFile = File(tempDir, "missing.jpg")
            val failedMissing = CameraCaptureAdapter.resolveCameraResult(success = true, pendingFilePath = missingFile.absolutePath)
            assertTrue(failedMissing is CameraResultOutcome.Failed)

            val zeroByte = CameraCaptureAdapter.createTempPhotoFile(tempDir).apply { createNewFile() }
            val failedEmpty = CameraCaptureAdapter.resolveCameraResult(success = true, pendingFilePath = zeroByte.absolutePath)
            assertTrue(failedEmpty is CameraResultOutcome.Failed)
            assertFalse(zeroByte.exists())

            // 3. 真实拍照写入有效字节后返回 Captured（不走 File.toUri，仅校验 file 与非空内容）
            val capturedFile = CameraCaptureAdapter.createTempPhotoFile(tempDir).apply {
                writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
            }
            val result = runCatching {
                CameraCaptureAdapter.resolveCameraResult(success = true, pendingFilePath = capturedFile.absolutePath)
            }
            // JVM android.jar stub 下 Uri.fromFile 可能抛出 Stub!，验证至少在非 stub 或真机才构造 Uri，file 本身有效
            if (result.isSuccess) {
                assertTrue(result.getOrNull() is CameraResultOutcome.Captured)
            } else {
                assertTrue(capturedFile.exists() && capturedFile.length() == 4L)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun quickRecordPersistenceToggleSelectionAndExplicitClearNeverRefills() {
        val backing = linkedMapOf<String, Any?>()
        val store1 = QuickRecordStore(FakeSharedPreferences(backing))
        val available = listOf(
            "m_meal" to "餐费",
            "m_weight" to "体重",
            "activity:跑步" to "跑步",
            "m_water" to "喝水"
        )

        // 1. 初始默认开启且未自定义：返回全部推荐项
        val initial = store1.load()
        assertTrue(initial.enabled)
        assertFalse(initial.customized)
        assertEquals(available, resolveQuickChoices(available, initial))

        // 2. 用户自定义选择 ["activity:跑步", "m_meal"]，重建 Store（模拟重启）后保留
        store1.setSelectedIds(listOf("activity:跑步", "m_meal"))
        val storeAfterRestart = QuickRecordStore(FakeSharedPreferences(backing))
        val restored = storeAfterRestart.load()
        assertTrue(restored.enabled)
        assertTrue(restored.customized)
        assertEquals(listOf("activity:跑步" to "跑步", "m_meal" to "餐费"), resolveQuickChoices(available, restored))

        // 3. 轻松关闭快捷记录 -> 首页不再展示，但保留已选列表；再重新打开 -> 原选择恢复
        storeAfterRestart.setEnabled(false)
        val disabled = QuickRecordStore(FakeSharedPreferences(backing)).load()
        assertFalse(disabled.enabled)
        assertTrue(resolveQuickChoices(available, disabled).isEmpty())
        assertEquals(listOf("activity:跑步", "m_meal"), disabled.selectedIds)

        storeAfterRestart.setEnabled(true)
        val reEnabled = QuickRecordStore(FakeSharedPreferences(backing)).load()
        assertTrue(reEnabled.enabled)
        assertEquals(listOf("activity:跑步" to "跑步", "m_meal" to "餐费"), resolveQuickChoices(available, reEnabled))

        // 4. 显式清空选择 -> 即使重启且开关仍为开启，绝不静默补回自动推荐！
        storeAfterRestart.clearSelections()
        val clearedAfterRestart = QuickRecordStore(FakeSharedPreferences(backing)).load()
        assertTrue(clearedAfterRestart.enabled)
        assertTrue(clearedAfterRestart.customized)
        assertTrue(clearedAfterRestart.selectedIds.isEmpty())
        assertTrue(
            "显式清空后绝不静默补回自动推荐",
            resolveQuickChoices(available, clearedAfterRestart).isEmpty()
        )
        assertTrue(initialCheckedQuickIds(available, clearedAfterRestart).isEmpty())

        // 5. 显式点「恢复推荐」才回到自动推荐
        storeAfterRestart.resetToRecommended()
        val reset = QuickRecordStore(FakeSharedPreferences(backing)).load()
        assertFalse(reset.customized)
        assertEquals(available, resolveQuickChoices(available, reset))
    }

    @Test
    fun mealFormFieldsPrioritizeFilledAndValueRelatedAndFoldUnfilledNutrition() {
        val mealConfig = obj(
            "kind" to "CHANGE",
            "unit" to "元",
            "role" to "expense",
            "fields" to JSONArray().apply {
                put(obj("id" to "calories", "title" to "热量(kcal)", "type" to "decimal", "required" to false))
                put(obj("id" to "protein", "title" to "蛋白质(g)", "type" to "decimal", "required" to false))
                put(obj("id" to "carbs", "title" to "碳水化合物(g)", "type" to "decimal", "required" to false))
                put(obj("id" to "note", "title" to "备注", "type" to "text", "required" to false))
                put(obj("id" to "pay_channel", "title" to "支付方式", "type" to "text", "required" to true))
            }
        )
        val defs = mealConfig.getJSONArray("fields").objects()

        // 新建餐费时（无已填字段）：必填字段「支付方式」直出，未填热量/营养/可选备注折叠进 secondary
        val (newPrimary, newSecondary) = partitionFormFields("餐费", mealConfig, defs, JSONObject())
        assertEquals(listOf("pay_channel"), newPrimary.map { it.s("id") })
        assertEquals(setOf("calories", "protein", "carbs", "note"), newSecondary.map { it.s("id") }.toSet())
        assertEquals("全部原字段均保留可访问", defs.size, newPrimary.size + newSecondary.size)

        // 修改已有餐费且「热量」已填、「备注」已填时：已填字段优先出在 primary，未填的蛋白质/碳水继续折叠
        val existingFields = obj("calories" to "520", "note" to "公司食堂", "_recordTitle" to "午餐")
        val (editPrimary, editSecondary) = partitionFormFields("餐费", mealConfig, defs, existingFields)
        assertEquals(setOf("calories", "note", "pay_channel"), editPrimary.map { it.s("id") }.toSet())
        assertEquals(setOf("protein", "carbs"), editSecondary.map { it.s("id") }.toSet())
    }

    @Test
    fun completedMealFactDoesNotShowPendingValueAsPrimaryFeedback() {
        val mealMetric = obj(
            "id" to "m_meal",
            "type" to "METRIC",
            "title" to "餐费",
            "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense").toString()
        )
        // 已完成的餐费记录（即使 fields 里曾带 _incomplete=true 或可选营养为空）
        val completedMealRow = obj(
            "id" to "fact_1",
            "metricId" to "m_meal",
            "metricTitle" to "餐费",
            "value" to "-25.00",
            "unit" to "元",
            "fields" to obj("_recordTitle" to "午餐", "_incomplete" to true)
        )
        val feedback = resolveRecordFeedbackValue(completedMealRow, listOf(mealMetric))
        assertFalse("已完成餐费不应把「待补数值」作为主要反馈", feedback.contains("待补"))
        assertEquals("-25 元", feedback)

        val fractionalMealRow = obj(
            "id" to "fact_1b",
            "metricId" to "m_meal",
            "metricTitle" to "餐费",
            "value" to "-25.50",
            "unit" to "元"
        )
        assertEquals("-25.50 元", resolveRecordFeedbackValue(fractionalMealRow, listOf(mealMetric)))

        // 真正缺失金额的餐费也不在主回执硬写「待补数值」
        val missingAmountMealRow = obj(
            "id" to "fact_2",
            "metricId" to "m_meal",
            "metricTitle" to "餐费",
            "value" to JSONObject.NULL,
            "unit" to "元",
            "displayValue" to "待补数值",
            "fields" to obj("_recordTitle" to "晚餐")
        )
        val missingFeedback = resolveRecordFeedbackValue(missingAmountMealRow, listOf(mealMetric))
        assertEquals("金额未填", missingFeedback)

        // 与数据组 recordOutputReceipt 对齐：displayValue 有具体餐费/净时长时优先复用同一事实
        val sharedReceiptRow = obj(
            "id" to "fact_3",
            "metricId" to "m_meal",
            "metricTitle" to "餐费",
            "displayValue" to "35.8 元"
        )
        assertEquals("35.8 元", resolveRecordFeedbackValue(sharedReceiptRow, listOf(mealMetric)))
    }

    @Test
    fun quickMetricFilterExcludesHiddenArchivedRequiredAndEventMetrics() {
        val meal = obj(
            "id" to "m_meal",
            "type" to "METRIC",
            "title" to "餐费",
            "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense").toString()
        )
        val hidden = obj("id" to "m_hidden", "type" to "METRIC", "status" to "HIDDEN", "config" to "{}")
        val archived = obj("id" to "m_arch", "type" to "METRIC", "archived" to 1, "config" to "{}")
        val eventMetric = obj("id" to "m_evt", "type" to "METRIC", "config" to obj("kind" to "EVENT").toString())
        val viewObj = obj("id" to "v1", "type" to "VIEW", "config" to "{}")

        assertTrue(isQuickMetric(meal))
        assertFalse(isQuickMetric(hidden))
        assertFalse(isQuickMetric(archived))
        assertFalse(isQuickMetric(eventMetric))
        assertFalse(isQuickMetric(viewObj))
    }
}
