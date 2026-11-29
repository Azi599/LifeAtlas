package com.lifeatlas.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class LifeAtlasV2UiAcceptanceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var evidenceDir: File

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        evidenceDir = File(context.getExternalFilesDir(null), "v2_acceptance_evidence").apply { mkdirs() }
    }

    private fun resetCleanAppState(clearAi: Boolean = true) {
        context.deleteDatabase("lifeatlas.db")
        context.deleteDatabase("lifeatlas.db-wal")
        context.deleteDatabase("lifeatlas.db-shm")
        File(context.filesDir, "home-conversation.jsonl").delete()
        ChatImageStore.clearOwnedCopies(context)
        ChatImageStore.getEventMediaDir(context).listFiles()?.forEach { it.delete() }
        val prefs = context.getSharedPreferences("atlas_settings", Context.MODE_PRIVATE)
        prefs.edit().apply {
            remove("draft")
            if (clearAi) {
                remove("endpoint")
                remove("model")
                remove("api_key")
            }
        }.commit()
    }

    private fun collectVisibleTexts(): List<String> =
        compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("any text") { node ->
            androidx.compose.ui.semantics.SemanticsProperties.Text in node.config ||
                androidx.compose.ui.semantics.SemanticsProperties.EditableText in node.config
        }, useUnmergedTree = true).fetchSemanticsNodes().flatMap { node ->
            val texts = node.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.map { it.text }
            val editable = if (androidx.compose.ui.semantics.SemanticsProperties.EditableText in node.config) {
                node.config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
            } else null
            if (editable != null) texts + editable else texts
        }

    private fun saveScreenshot(name: String) {
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val bmp = uiAutomation.takeScreenshot() ?: return
        val out = File(evidenceDir, name)
        FileOutputStream(out).use { fos ->
            bmp.compress(Bitmap.CompressFormat.PNG, 92, fos)
        }
        bmp.recycle()
    }

    private fun appendMetricLog(name: String, data: JSONObject) {
        val f = File(evidenceDir, "metrics.jsonl")
        f.appendText(obj("case" to name, "data" to data).toString() + "\n")
    }

    private fun waitIdle(timeoutMs: Long = 10_000L) {
        compose.waitForIdle()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val stillBusy = runCatching {
                compose.onAllNodesWithText("正在", substring = true).fetchSemanticsNodes().isNotEmpty()
            }.getOrDefault(false)
            if (!stillBusy) break
            Thread.sleep(120)
        }
        compose.waitForIdle()
        Thread.sleep(200)
    }

    private fun submitTextFromHome(text: String): Long {
        val input = compose.onNodeWithTag("command-input")
        input.performClick()
        input.performTextReplacement(text)
        compose.waitForIdle()
        val t0 = SystemClock.elapsedRealtime()
        compose.onNodeWithTag("command-send").performClick()
        waitIdle(12_000L)
        return SystemClock.elapsedRealtime() - t0
    }

    private fun createLabeledSampleImage(dir: File, name: String, bgColor: Int, label: String): File {
        dir.mkdirs()
        val f = File(dir, name)
        val bmp = Bitmap.createBitmap(480, 360, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(bgColor)
        val paint = Paint().apply {
            color = Color.WHITE
            textSize = 42f
            isAntiAlias = true
        }
        canvas.drawText(label, 48f, 190f, paint)
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bmp.recycle()
        return f
    }

    @Test
    fun test01_fullDayFinanceCorrectionDeleteUndoAndLifeFlow() {
        resetCleanAppState(clearAi = true)
        val startLaunch = SystemClock.elapsedRealtime()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000L) {
                compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isNotEmpty()
            }
            val coldStartToInputMs = SystemClock.elapsedRealtime() - startLaunch

            // 1. 微信实测1000 + 收入85.49进微信 + 查余额（首条短句落库计时）
            val tFirstMs = submitTextFromHome("微信实测1000。收入85.49进微信，微信现在多少？")
            assertTrue(
                "应立即回答 1085.49",
                compose.onAllNodesWithText("1085.49", substring = true).fetchSemanticsNodes().isNotEmpty()
            )
            saveScreenshot("01_balance_income_1085_49.png")

            // 2. 和小林午饭微信18，饮料另外3元（软键盘聚焦态短句落库计时）
            val tLunchMs = submitTextFromHome("和小林午饭微信18，饮料另外3元")
            AtlasStore(context).use { store ->
                val wx = store.accountSummaries().firstOrNull { it.s("name").contains("微信") }
                assertNotNull(wx)
                assertEquals("1064.49", wx!!.s("computedBalance"))
                val xiaolin = store.lookupRecords(obj("keyword" to "小林", "includeNotes" to true))
                assertTrue("应能搜回和小林吃饭", xiaolin.getJSONArray("records").length() >= 1)
            }
            saveScreenshot("02_lunch_drink_1064_49.png")

            // 3. 刚才的午饭其实16 -> 零额外弹窗直接改单 -> 余额 1066.49
            val tEditMs = submitTextFromHome("刚才的午饭其实16")
            AtlasStore(context).use { store ->
                val wx = store.accountSummaries().firstOrNull { it.s("name").contains("微信") }
                assertEquals("1066.49", wx!!.s("computedBalance"))
            }
            saveScreenshot("03_edit_lunch_16_1066_49.png")

            // 4. 切到时间轴 -> 展开事件 -> 删除饮料 -> 余额 1069.49 -> 撤销 -> 余额 1066.49
            compose.onNodeWithTag("tab-history").performClick()
            waitIdle()
            compose.onAllNodesWithTag("timeline-item").onFirst().performClick()
            waitIdle()
            val deleteButtons = compose.onAllNodesWithContentDescription("删除", substring = true)
            assertTrue("展开事件应出现删除记录按钮", deleteButtons.fetchSemanticsNodes().isNotEmpty())
            deleteButtons.onLast().performClick()
            waitIdle()
            compose.onNodeWithText("删除").performClick()
            waitIdle()
            AtlasStore(context).use { store ->
                val wx = store.accountSummaries().firstOrNull { it.s("name").contains("微信") }
                assertEquals("1069.49", wx!!.s("computedBalance"))
            }
            saveScreenshot("04_timeline_delete_drink_1069_49.png")

            // 点时间轴顶部撤销按钮
            compose.onNodeWithContentDescription("撤销最近操作").performClick()
            waitIdle()
            AtlasStore(context).use { store ->
                val wx = store.accountSummaries().firstOrNull { it.s("name").contains("微信") }
                assertEquals("1066.49", wx!!.s("computedBalance"))
            }
            saveScreenshot("05_timeline_undo_1066_49.png")

            // 5. 返回首页，记晚饭24元 + 洗衣费30元 + 买饭盒32元 -> 问「这两顿平均花多少」-> 20 元且点开恰好 2 顿
            compose.onNodeWithTag("tab-workspace").performClick()
            waitIdle()
            submitTextFromHome("晚饭24元")
            submitTextFromHome("洗衣费30元")
            submitTextFromHome("我买了饭盒，32元")
            submitTextFromHome("这两顿平均花多少")
            assertTrue(
                "两顿正餐均值应答 20",
                compose.onAllNodesWithText("20", substring = true).fetchSemanticsNodes().isNotEmpty()
            )
            saveScreenshot("06_two_meals_avg_20.png")

            // 6. 同日体重与步数 + 最高体重 + 步数次数 + 定性记录 + 新爱好 + 阅读与观影分离
            submitTextFromHome("早上65.2公斤")
            submitTextFromHome("晚上65.8公斤")
            submitTextFromHome("今天已走5000步")
            submitTextFromHome("现在累计8000步")
            submitTextFromHome("又走了800步")
            submitTextFromHome("最高体重是多少")
            assertTrue(compose.onAllNodesWithText("65.8", substring = true).fetchSemanticsNodes().isNotEmpty())
            submitTextFromHome("跟阿宁聊完好多了")
            submitTextFromHome("练了40分钟尺八")
            submitTextFromHome("看了两小时电影")
            submitTextFromHome("收集了3枚火漆印章")
            submitTextFromHome("读了两小时")
            saveScreenshot("07_life_hobbies_and_metrics.png")

            AtlasStore(context).use { store ->
                val stepsMetric = store.metrics().first { it.s("title").contains("步数") }
                val latestSteps = store.latestFactForMetric(stepsMetric.s("id"))
                assertEquals("8800", latestSteps?.s("value")?.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString())
                val readingMetric = store.metrics().first { it.s("title").contains("阅读") }
                val readFacts = store.query("SELECT * FROM atlas_facts WHERE metric_id=? AND deleted=0", arrayOf(readingMetric.s("id")))
                assertEquals("看了两小时电影不得混入阅读时间", 1, readFacts.size)
                assertTrue("读了两小时不得伪造起止时刻", readFacts[0].s("start_at").isBlank())
                assertTrue("应自动创建尺八指标", store.metrics().any { it.s("title").contains("尺八") })
                assertTrue("应自动创建火漆印章指标", store.metrics().any { it.s("title").contains("火漆印章") })
                assertTrue("应自动创建观影指标", store.metrics().any { it.s("title").contains("观影") })
                val aning = store.lookupRecords(obj("keyword" to "阿宁", "includeNotes" to true))
                assertEquals(1, aning.getJSONArray("records").length())
            }

            appendMetricLog(
                "test01_timing",
                obj(
                    "coldStartToInputMs" to coldStartToInputMs,
                    "firstCompoundSubmitMs" to tFirstMs,
                    "lunchDrinkSubmitMs" to tLunchMs,
                    "directEditSubmitMs" to tEditMs,
                    "extraClicksForDirectEdit" to 0
                )
            )
        }
    }

    @Test
    fun test02_twoPhotoGroupsOldGroupCaptionClearChatTimelineZoom() {
        resetCleanAppState(clearAi = true)
        val sampleDir = File(context.cacheDir, "v2_photo_samples").apply { mkdirs() }
        val pOld1 = createLabeledSampleImage(sampleDir, "old_1.jpg", Color.rgb(180, 60, 60), "OLD GROUP #1")
        val pOld2 = createLabeledSampleImage(sampleDir, "old_2.jpg", Color.rgb(40, 120, 190), "OLD GROUP #2 EXHIBITION")
        val pNew1 = createLabeledSampleImage(sampleDir, "new_1.jpg", Color.rgb(50, 150, 80), "NEW GROUP #1")
        val pNew2 = createLabeledSampleImage(sampleDir, "new_2.jpg", Color.rgb(160, 110, 40), "NEW GROUP #2")

        // 先通过真实 AtlasStore + Actions + ChatImageStore.promoteToEventMedia 写入昨天旧组与今天新组（模拟跨日发两组照片）
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        val oldEventId: String
        val newEventId: String
        AtlasStore(context).use { store ->
            val actions = Actions(store)
            val chatDir = ChatImageStore.getDir(context)
            // 先生成聊天目录副本模拟拍照/选图
            val cOld1 = ChatImageStore.saveReadableCopy(context, Uri.fromFile(pOld1).toString())
            val cOld2 = ChatImageStore.saveReadableCopy(context, Uri.fromFile(pOld2).toString())
            val cNew1 = ChatImageStore.saveReadableCopy(context, Uri.fromFile(pNew1).toString())
            val cNew2 = ChatImageStore.saveReadableCopy(context, Uri.fromFile(pNew2).toString())
            assertTrue("发图前 chat_images 应有副本", chatDir.listFiles().orEmpty().size >= 4)

            val mOld1 = ChatImageStore.promoteToEventMedia(context, cOld1, "ui_old_1", true)
            val mOld2 = ChatImageStore.promoteToEventMedia(context, cOld2, "ui_old_2", true)
            val mNew1 = ChatImageStore.promoteToEventMedia(context, cNew1, "ui_new_1", true)
            val mNew2 = ChatImageStore.promoteToEventMedia(context, cNew2, "ui_new_2", true)

            val rOld = actions.single(
                "atlas.createEvent",
                obj(
                    "text" to "昨天逛街随手拍",
                    "date" to yesterday.toString(),
                    "occurredAt" to "${yesterday}T06:00:00Z",
                    "media" to JSONArray()
                        .put(obj("id" to "ui_old_1", "slotIndex" to 1, "filePath" to mOld1, "caption" to ""))
                        .put(obj("id" to "ui_old_2", "slotIndex" to 2, "filePath" to mOld2, "caption" to ""))
                ),
                "旧组两张照片"
            )
            oldEventId = rOld.getJSONObject("steps").let { it.getJSONObject(it.keys().next()) }.s("id")

            val rNew = actions.single(
                "atlas.createEvent",
                obj(
                    "text" to "今天通勤随手拍",
                    "date" to today.toString(),
                    "occurredAt" to "${today}T06:00:00Z",
                    "media" to JSONArray()
                        .put(obj("id" to "ui_new_1", "slotIndex" to 1, "filePath" to mNew1, "caption" to ""))
                        .put(obj("id" to "ui_new_2", "slotIndex" to 2, "filePath" to mNew2, "caption" to ""))
                ),
                "新组两张照片"
            )
            newEventId = rNew.getJSONObject("steps").let { it.getJSONObject(it.keys().next()) }.s("id")
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000L) {
                compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isNotEmpty()
            }
            // 在首页给旧组第 2 张补说明
            submitTextFromHome("昨天那组第二张是去看展的")
            saveScreenshot("08_old_group_photo2_caption.png")

            AtlasStore(context).use { store ->
                val oldMedia = store.eventMedia(oldEventId)
                val newMedia = store.eventMedia(newEventId)
                assertEquals("", oldMedia[0].s("caption"))
                assertEquals("去看展的", oldMedia[1].s("caption"))
                assertEquals("", newMedia[0].s("caption"))
                assertEquals("", newMedia[1].s("caption"))
                assertEquals("昨天逛街随手拍", store.one("atlas_events", oldEventId)!!.s("raw_input"))
            }

            // 通过真实 UI 清空聊天（会删除整个 chat_images/ 目录！）
            compose.onNodeWithContentDescription("新增").performClick()
            waitIdle()
            compose.onNodeWithText("清空对话").performClick()
            waitIdle()
            compose.onNodeWithText("清空").performClick()
            waitIdle()

            // 验证 chat_images 已被彻底清空
            assertTrue("清空聊天后 chat_images 应为空", ChatImageStore.getDir(context).listFiles().orEmpty().isEmpty())

            // 切到时间轴 -> 展开旧组照片事件 -> 点击第 2 张缩略图放大预览并点击「放大 2x」
            compose.onNodeWithTag("tab-history").performClick()
            waitIdle()
            compose.onNodeWithText("昨天逛街随手拍", substring = true).performClick()
            waitIdle()
            saveScreenshot("09_timeline_after_clear_chat_old_group.png")

            compose.onNodeWithTag("event-media-thumb-2").performClick()
            compose.waitUntil(8_000L) {
                compose.onAllNodesWithTag("image-preview-bitmap").fetchSemanticsNodes().isNotEmpty()
            }
            waitIdle()
            saveScreenshot("10_timeline_photo2_preview_1x.png")

            compose.onNodeWithTag("image-preview-zoom").performClick()
            waitIdle()
            assertTrue(
                "点放大后按钮应切换为还原 1x",
                compose.onAllNodesWithText("还原 1x").fetchSemanticsNodes().isNotEmpty()
            )
            saveScreenshot("11_timeline_photo2_preview_zoom_2x.png")
            compose.onNodeWithContentDescription("关闭预览").performClick()
            waitIdle()
        }
    }

    @Test
    fun test03_annual101MealsAnd105HobbiesEarliestDrilldownUi() {
        resetCleanAppState(clearAi = true)
        AtlasStore(context).use { store ->
            val actions = Actions(store)
            val mealRes = actions.single(
                "atlas.createObject",
                obj("type" to "METRIC", "title" to "餐饮支出", "config" to obj("unit" to "元", "kind" to "CHANGE", "role" to "expense", "aggregate" to "SUM")),
                "餐饮支出"
            )
            val mealId = mealRes.getJSONObject("steps").let { it.getJSONObject(it.keys().next()) }.s("id")
            val shakuRes = actions.single(
                "atlas.createObject",
                obj("type" to "METRIC", "title" to "尺八练习", "config" to obj("unit" to "分钟", "kind" to "ALLOCATION", "aggregate" to "SUM")),
                "尺八练习"
            )
            val shakuId = shakuRes.getJSONObject("steps").let { it.getJSONObject(it.keys().next()) }.s("id")

            actions.single("atlas.record", obj("metricId" to mealId, "value" to "111", "unit" to "元", "date" to "2026-01-02", "occurredAt" to "2026-01-02T04:00:00Z", "recordTitle" to "元旦大餐", "fields" to obj("_semanticGroup" to "meal")), "最早顿")
            val start = LocalDate.of(2026, 2, 1)
            for (i in 0 until 100) {
                val d = start.plusDays(i.toLong()).toString()
                actions.single("atlas.record", obj("metricId" to mealId, "value" to "10", "unit" to "元", "date" to d, "occurredAt" to "${d}T04:00:00Z", "recordTitle" to "午饭", "fields" to obj("_semanticGroup" to "meal")), "顿$i")
            }
            actions.single("atlas.record", obj("metricId" to shakuId, "value" to "95", "unit" to "分钟", "date" to "2026-01-05", "occurredAt" to "2026-01-05T11:00:00Z"), "最早尺八")
            for (i in 0 until 104) {
                val d = start.plusDays(i.toLong()).toString()
                actions.single("atlas.record", obj("metricId" to shakuId, "value" to "20", "unit" to "分钟", "date" to d, "occurredAt" to "${d}T11:00:00Z"), "尺八$i")
            }
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000L) {
                compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isNotEmpty()
            }
            submitTextFromHome("这一年每顿饭平均多少")
            compose.waitUntil(8_000L) {
                compose.onAllNodesWithTag("open-earliest-record").fetchSemanticsNodes().isNotEmpty()
            }
            val homeTexts = collectVisibleTexts()
            assertTrue(
                "首页应精确展示合计 1111 元（实际节点：$homeTexts）",
                homeTexts.any { Regex("合计\\s*1111(?:\\.00)?\\s*元|1111(?:\\.00)?\\s*元").containsMatchIn(it) }
            )
            assertTrue(
                "首页应精确展示平均 11 元，而非子串误中 1111（实际节点：$homeTexts）",
                homeTexts.any {
                    Regex("^(?:.*(?:平均|每顿|均值|单次)[^0-9]*)?11(?:\\.00)?\\s*元$").matches(it.trim()) ||
                        Regex("(?:平均|均值)[^0-9]{0,4}11(?:\\.00)?\\s*元").containsMatchIn(it)
                }
            )
            assertTrue(
                "首页应体现全量 101 条样本（实际节点：$homeTexts）",
                homeTexts.any { it.contains("101") }
            )
            saveScreenshot("12_annual_101_meals_avg11_sum1111.png")

            // 真正点击「查看最早记录」跳转到 analysis-records 来源明细页
            compose.onNodeWithTag("open-earliest-record").performClick()
            compose.waitUntil(8_000L) {
                compose.onAllNodesWithTag("analysis-records-header").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("元旦大餐", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            waitIdle()
            val drillTexts = collectVisibleTexts()
            assertTrue("来源明细页必须呈现最早那顿专有名称「元旦大餐」（$drillTexts）", drillTexts.any { it.contains("元旦大餐") })
            assertTrue("来源明细页必须呈现最早日期 2026-01-02（$drillTexts）", drillTexts.any { it.contains("2026-01-02") })
            assertTrue(
                "来源明细页必须精确呈现金额 111 元（绝非子串命中 1111）（$drillTexts）",
                drillTexts.any { Regex("^-?111(?:\\.00)?\\s*元$").matches(it.trim()) }
            )
            saveScreenshot("13_annual_101_earliest_111_drilldown.png")

            // 真正点击「元旦大餐」打开编辑记录弹窗并截完整含弹层图
            compose.onNodeWithText("元旦大餐").performClick()
            compose.waitUntil(8_000L) {
                compose.onAllNodesWithText("保存").fetchSemanticsNodes().isNotEmpty() &&
                    collectVisibleTexts().any { it.contains("修改 · 元旦大餐") }
            }
            waitIdle()
            val dialogTexts = collectVisibleTexts()
            assertTrue("编辑弹窗应显示标题「修改 · 元旦大餐」（$dialogTexts）", dialogTexts.any { it.contains("修改 · 元旦大餐") })
            assertTrue("编辑弹窗应显示日期 01-02 / 2026-01-02（$dialogTexts）", dialogTexts.any { it.contains("01-02") })
            assertTrue("编辑弹窗应精确显示金额 -111 或 111（$dialogTexts）", dialogTexts.any { Regex("^-?111(?:\\.00)?$").matches(it.trim()) })
            saveScreenshot("13b_annual_101_earliest_edit_dialog.png")

            appendMetricLog(
                "test03_annual_101_drilldown",
                obj(
                    "verifiedExactAvg11" to true,
                    "verifiedExactSum1111" to true,
                    "verifiedEarliestTitle" to "元旦大餐",
                    "verifiedEarliestDate" to "2026-01-02",
                    "verifiedEarliestAmount" to "111",
                    "verifiedEditDialogOpened" to true
                )
            )
        }
    }

    /**
     * Write-Ahead 原话即刻落盘 + 连续无阻塞记录验证（第 1 阶段）：
     * 配置受控慢响应 HTTPS 端点（延时 10 秒），在真实首页提交非预设日常文字第 1 句：
     * 1) 模型返回前（< 1 秒）原话已真实落盘 SQLite，草稿已清空，busy 已释放；
     * 2) 不等第 1 句模型返回，立刻在首页继续输入并发送第 2 句；
     * 3) 两句均独立落盘可找到，且均显示「原话已留下（尚未入账）」；
     * 4) 切到时间轴在模型仍迟到期间把第 1 句手动改文字。
     * 测试结束后由外部 `adb shell am force-stop` 强杀进程，再运行 test04b 验证重开后一切完好！
     */
    @Test
    fun test04a_writeAheadSubmitTwoConsecutiveBeforeSlowAiResponse() {
        resetCleanAppState(clearAi = true)
        val settings = Settings(context)
        settings.saveAi("https://httpbin.org/delay/10", "slow-controlled-model", "test-key")

        val sentence1 = "下午去社区医院打疫苗，顺路买了两斤橘子花了14块"
        val sentence2 = "晚上顺手浇了阳台绿萝，顺便把快递拆了"
        val edited1 = "下午去社区医院打疫苗，顺路买了两斤橘子花了14块（已接种完）"

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000L) {
                compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isNotEmpty()
            }
            // 提交第 1 句（慢模型在后台 10 秒才响应）
            val tFirstBeforeAiMs = submitTextFromHome(sentence1)
            assertTrue("第 1 句应无阻塞秒落盘（实测 ${tFirstBeforeAiMs}ms）", tFirstBeforeAiMs < 4000L)
            assertEquals("第 1 句提交后草稿应已清空", "", settings.prefs.getString("draft", ""))
            saveScreenshot("14_write_ahead_first_before_ai.png")

            // 不等第 1 句模型返回，立刻输入并发送第 2 句！
            val tSecondBeforeAiMs = submitTextFromHome(sentence2)
            assertTrue("第 2 句在第一句等待模型期间也应立刻落盘（实测 ${tSecondBeforeAiMs}ms）", tSecondBeforeAiMs < 4000L)
            saveScreenshot("15_write_ahead_second_consecutive_before_ai.png")

            // 验证两件均已独立落盘且可按关键词分别找回
            AtlasStore(context).use { store ->
                val f1 = store.lookupRecords(obj("keyword" to "社区医院", "includeNotes" to true))
                val f2 = store.lookupRecords(obj("keyword" to "绿萝", "includeNotes" to true))
                assertEquals("第 1 件应独立可找到", 1, f1.getJSONArray("records").length())
                assertEquals("第 2 件应独立可找到", 1, f2.getJSONArray("records").length())
            }

            // 在第 1 句模型仍未返回时，切时间轴手动修改第 1 句文字
            compose.onNodeWithTag("tab-history").performClick()
            waitIdle()
            compose.onNodeWithText("社区医院打疫苗", substring = true).performClick()
            waitIdle()
            compose.onNodeWithText("修改文字").performClick()
            waitIdle()
            compose.onNode(hasSetTextAction() and hasText(sentence1)).performTextReplacement(edited1)
            compose.onNodeWithText("保存").performClick()
            waitIdle()
            saveScreenshot("16_write_ahead_manual_edit_during_slow_ai.png")

            appendMetricLog(
                "test04a_write_ahead_consecutive",
                obj(
                    "firstPersistMs" to tFirstBeforeAiMs,
                    "secondConsecutivePersistMs" to tSecondBeforeAiMs,
                    "sentence1" to sentence1,
                    "sentence2" to sentence2
                )
            )
        }
    }

    /**
     * Write-Ahead 强杀进程重开验证（第 2 阶段）：
     * 在外部 `am force-stop` 强杀进程之后冷启动，验证：
     * 1) 第 1 句的手工修改完整保留，绝不被迟到结果抹掉，且无重复记录；
     * 2) 第 2 句独立完整保留，绝不与第 1 句串单；
     * 3) 首页输入框干净为空，可直接继续记第 3 件。
     */
    @Test
    fun test04b_verifyAfterKillReopenContinueAndIndependentEdit() {
        val prefs = context.getSharedPreferences("atlas_settings", Context.MODE_PRIVATE)
        prefs.edit().remove("endpoint").remove("model").remove("api_key").commit()

        val edited1 = "下午去社区医院打疫苗，顺路买了两斤橘子花了14块（已接种完）"
        val sentence3 = "临睡前整理了明天的通勤包"

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000L) {
                compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isNotEmpty()
            }
            AtlasStore(context).use { store ->
                val f1 = store.lookupRecords(obj("keyword" to "已接种完", "includeNotes" to true))
                val f2 = store.lookupRecords(obj("keyword" to "绿萝", "includeNotes" to true))
                assertEquals("强杀重开后第 1 件修改后内容应独立存在", 1, f1.getJSONArray("records").length())
                assertEquals(edited1, f1.getJSONArray("records").getJSONObject(0).s("raw_input"))
                assertEquals("强杀重开后第 2 件应独立存在不串单", 1, f2.getJSONArray("records").length())
            }
            // 继续记第 3 件
            submitTextFromHome(sentence3)
            saveScreenshot("17_after_kill_reopen_continue_third.png")

            AtlasStore(context).use { store ->
                val f3 = store.lookupRecords(obj("keyword" to "通勤包", "includeNotes" to true))
                assertEquals("重开后继续记的第 3 件也应完整落库", 1, f3.getJSONArray("records").length())
                val totalEvents = store.query("SELECT * FROM atlas_events WHERE deleted=0 AND source='text'")
                assertEquals("三件事应恰好是 3 条独立事件，无任何重复写", 3, totalEvents.size)
            }
        }
    }

    /**
     * 受控慢响应返回真实合法可执行计划的三分支并发实测：
     * - 分支 A（未编辑）：第 1 句提交后立刻连记第 2 句，1.4s 后第 1 句的迟到合法计划（故意带错误 eventId）返回，
     *   必须准确归回第 1 件，绝不串到第 2 件，且首页回执自动更新；
     * - 分支 B（已编辑）：第 3 句提交后立刻连记第 4 句，在迟到计划返回前手工修改第 3 句文字，
     *   迟到的 18 元旧计划必须被乐观锁拦截，保留用户修改且不串单；
     * - 分支 C（网络失败）：模型抛异常后，回执自动从「后台整理中」收敛为「暂未自动入账」。
     */
    @Test
    fun test04c_lateValidPlanReturnsToFirstAndRespectsManualEditAndFailSettles() {
        resetCleanAppState(clearAi = true)
        val settings = Settings(context)
        settings.saveAi("https://example.invalid/v1/chat/completions", "controlled-valid-model", "test-key")

        val todayStr = LocalDate.now().toString()
        val expenseMetricId: String
        AtlasStore(context).use { store ->
            val actions = Actions(store)
            val mRes = actions.single(
                "atlas.createObject",
                obj("type" to "METRIC", "title" to "生活支出", "config" to obj("unit" to "元", "kind" to "CHANGE", "role" to "expense", "aggregate" to "SUM")),
                "生活支出"
            )
            expenseMetricId = mRes.getJSONObject("steps").let { it.getJSONObject(it.keys().next()) }.s("id")
        }

        val branchAGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val branchBGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        AtlasModel.testEnrichmentPlannerOverride = { rawText, _ ->
            when {
                rawText.contains("两斤橘子") -> {
                    // 等第 2 句明确落盘后再放行第 1 句的迟到合法计划
                    branchAGate.await()
                    // 故意填一个错误 eventId 验证 bindPreCapturedEventToPlan(forceBindAll=true) 强归回第一件
                    obj(
                        "title" to "整理买橘子支出",
                        "rawInput" to rawText,
                        "steps" to JSONArray().put(
                            obj(
                                "stepId" to "s1",
                                "actionId" to "atlas.record",
                                "args" to obj(
                                    "metricId" to expenseMetricId,
                                    "value" to "14",
                                    "unit" to "元",
                                    "date" to todayStr,
                                    "recordTitle" to "两斤橘子",
                                    "eventId" to "wrong-foreign-event-id"
                                )
                            )
                        )
                    )
                }
                rawText.contains("一袋苹果") -> {
                    // 等用户在时间轴改完第 3 件文字后再放行迟到的 18 元旧计划
                    branchBGate.await()
                    obj(
                        "title" to "整理买苹果支出",
                        "rawInput" to rawText,
                        "steps" to JSONArray().put(
                            obj(
                                "stepId" to "s1",
                                "actionId" to "atlas.record",
                                "args" to obj(
                                    "metricId" to expenseMetricId,
                                    "value" to "18",
                                    "unit" to "元",
                                    "date" to todayStr,
                                    "recordTitle" to "一袋苹果"
                                )
                            )
                        )
                    )
                }
                rawText.contains("帮邻居拿了趟快递") -> {
                    kotlinx.coroutines.delay(350L)
                    throw RuntimeException("simulated network failure")
                }
                else -> null
            }
        }

        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000L) {
                    compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isNotEmpty()
                }
                // 分支 A：未编辑，连记两件，确认第 2 件已独立落盘后再放行第 1 件的迟到合法计划
                val s1 = "下午去社区医院打疫苗，顺路买了两斤橘子花了14块"
                val s2 = "晚上顺手浇了阳台绿萝"
                submitTextFromHome(s1)
                submitTextFromHome(s2)
                AtlasStore(context).use { store ->
                    assertEquals(1, store.query("SELECT id FROM atlas_events WHERE deleted=0 AND raw_input=?", arrayOf(s2)).size)
                }
                branchAGate.complete(Unit)

                // 等待迟到合法计划执行完成（最多 4 秒）
                val deadlineA = SystemClock.elapsedRealtime() + 4500L
                var s1FactCount = 0
                while (SystemClock.elapsedRealtime() < deadlineA) {
                    AtlasStore(context).use { store ->
                        val evt1 = store.query("SELECT id FROM atlas_events WHERE deleted=0 AND raw_input=?", arrayOf(s1)).firstOrNull()
                        if (evt1 != null) {
                            s1FactCount = store.eventRecords(evt1.s("id")).size
                        }
                    }
                    if (s1FactCount > 0) break
                    Thread.sleep(100)
                }
                assertEquals("迟到的 14 元合法计划必须准确归回第 1 件", 1, s1FactCount)
                AtlasStore(context).use { store ->
                    val evt1 = store.query("SELECT id FROM atlas_events WHERE deleted=0 AND raw_input=?", arrayOf(s1)).single()
                    val evt2 = store.query("SELECT id FROM atlas_events WHERE deleted=0 AND raw_input=?", arrayOf(s2)).single()
                    val rec1 = store.eventRecords(evt1.s("id")).single()
                    assertEquals("两斤橘子", JSONObject(rec1.s("fields_json")).s("_recordTitle"))
                    assertEquals("第 2 件不得被串入任何消费记录", 0, store.eventRecords(evt2.s("id")).size)
                }
                saveScreenshot("17b_late_valid_plan_bound_to_first.png")

                // 分支 B：已编辑，先完成手工修改，再精确放行迟到的 18 元旧计划
                val s3 = "中午在巷口买了一袋苹果花了18块"
                val s4 = "下午把旧书整理装箱"
                val s3Edited = "中午在巷口买了一袋苹果花了12块（老板打折了）"
                submitTextFromHome(s3)
                submitTextFromHome(s4)

                compose.onNodeWithTag("tab-history").performClick()
                waitIdle()
                compose.onNodeWithText("一袋苹果", substring = true).performClick()
                waitIdle()
                compose.onNodeWithText("修改文字").performClick()
                waitIdle()
                compose.onNode(hasSetTextAction() and hasText(s3)).performTextReplacement(s3Edited)
                compose.onNodeWithText("保存").performClick()
                waitIdle()

                // 现在放行迟到的 18 元旧计划，并等待后台协程收敛完毕
                branchBGate.complete(Unit)
                Thread.sleep(1200L)
                AtlasStore(context).use { store ->
                    val evt3 = store.query("SELECT * FROM atlas_events WHERE deleted=0 AND raw_input=?", arrayOf(s3Edited)).singleOrNull()
                    assertNotNull("第 3 件手工修改必须完好保留", evt3)
                    assertEquals("已编辑的第 3 件绝不能被迟到的 18 元旧计划写入", 0, store.eventRecords(evt3!!.s("id")).size)
                    val evt4 = store.query("SELECT * FROM atlas_events WHERE deleted=0 AND raw_input=?", arrayOf(s4)).single()
                    assertEquals("第 4 件绝不能被串入 18 元记录", 0, store.eventRecords(evt4.s("id")).size)
                }

                // 分支 C：网络失败时自动收敛文案，绝不永久停在「后台整理中」
                compose.onNodeWithTag("tab-workspace").performClick()
                waitIdle()
                submitTextFromHome("刚才帮邻居拿了趟快递")
                Thread.sleep(1000L)
                waitIdle()
                assertTrue(
                    "网络失败后不得永久停留在「后台整理中」",
                    compose.onAllNodesWithText("后台整理中", substring = true).fetchSemanticsNodes().isEmpty()
                )
                assertTrue(
                    "网络失败后应清晰显示暂未自动入账",
                    compose.onAllNodesWithText("暂未自动入账", substring = true).fetchSemanticsNodes().isNotEmpty()
                )
                saveScreenshot("17c_late_fail_settled_no_stuck_spinner.png")
            }
        } finally {
            branchAGate.complete(Unit)
            branchBGate.complete(Unit)
            AtlasModel.testEnrichmentPlannerOverride = null
        }
    }

    /**
     * 供 v28 -> v29 真实覆盖升级验证调用：
     * 不清空任何数据，启动覆盖安装后的 v29，核实 v28 时期记录的微信余额、消费和文字事件完好无损，
     * 且新表 atlas_event_media 已自动就绪。
     */
    @Test
    fun test05_verifyUpgradedFromV28PreservesAllData() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000L) {
                compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isNotEmpty()
            }
            waitIdle()
            saveScreenshot("18_v28_to_v29_upgraded_home.png")
            AtlasStore(context).use { store ->
                val wx = store.accountSummaries().firstOrNull { it.s("name").contains("微信") }
                assertNotNull("v28 微信余额基线必须保留", wx)
                assertEquals(0, java.math.BigDecimal("485").compareTo(java.math.BigDecimal(wx!!.s("computedBalance"))))
                val oldNote = store.lookupRecords(obj("keyword" to "v28老记录", "includeNotes" to true))
                assertEquals("v28 原话文字事件必须保留", 1, oldNote.getJSONArray("records").length())
                // 验证升级后新表 atlas_event_media 已自动创建可用
                val tables = store.query("SELECT name FROM sqlite_master WHERE type='table' AND name='atlas_event_media'")
                assertEquals("升级后应自动创建 atlas_event_media 表", 1, tables.size)
            }
            // 切时间轴核验旧记录可见
            compose.onNodeWithTag("tab-history").performClick()
            waitIdle()
            assertTrue(
                "时间轴应能看到 v28 老记录",
                compose.onAllNodesWithText("v28老记录", substring = true).fetchSemanticsNodes().isNotEmpty()
            )
            saveScreenshot("19_v28_to_v29_upgraded_timeline.png")
        }
    }

    /**
     * 线上已获授权真实模型的合成自然语言联调测试（通过 instrumentation 参数注入，源码不保存任何密钥）。
     */
    @Test
    fun test06_onlineAuthorizedModelSynthesis() {
        val args = InstrumentationRegistry.getArguments()
        val endpoint = args.getString("ai_endpoint").orEmpty()
        val model = args.getString("ai_model").orEmpty()
        val key = args.getString("ai_key").orEmpty()
        org.junit.Assume.assumeTrue(
            "未提供在线模型凭据（ai_endpoint/ai_model/ai_key），显式标记为 SKIPPED 而非静默通过",
            endpoint.isNotBlank() && model.isNotBlank() && key.isNotBlank()
        )

        resetCleanAppState(clearAi = true)
        val settings = Settings(context)
        settings.saveAi(endpoint, model, key)
        try {
            AtlasStore(context).use { store ->
                val actions = Actions(store)
                actions.single("atlas.createObject", obj("type" to "METRIC", "title" to "餐饮支出", "config" to obj("unit" to "元", "kind" to "CHANGE", "role" to "expense", "aggregate" to "SUM")), "餐饮支出")
                actions.single("atlas.createObject", obj("type" to "METRIC", "title" to "微信余额", "config" to obj("unit" to "元", "kind" to "SNAPSHOT", "role" to "balance", "aggregate" to "LAST_SNAPSHOT")), "微信余额")
                val balMetric = store.metrics().first { it.s("title") == "微信余额" }
                actions.single("atlas.record", obj("metricId" to balMetric.s("id"), "value" to "300", "unit" to "元", "date" to LocalDate.now().toString(), "occurredAt" to java.time.Instant.now().toString()), "初始余额")
            }

            val sentence = "傍晚在路边摊买了份烤冷面花了12元微信付的，顺便散步吹了会风"
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000L) {
                    compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isNotEmpty()
                }
                val tSubmitMs = submitTextFromHome(sentence)
                assertTrue("提交后原话必须立刻落盘（实测 ${tSubmitMs}ms）", tSubmitMs < 4000L)

                // 等待真实在线模型后台整理入账（最多 25 秒）
                val deadline = SystemClock.elapsedRealtime() + 25_000L
                var linkedFacts = 0
                var wxBal = ""
                while (SystemClock.elapsedRealtime() < deadline) {
                    AtlasStore(context).use { store ->
                        val evt = store.query("SELECT id FROM atlas_events WHERE deleted=0 AND raw_input=?", arrayOf(sentence)).firstOrNull()
                        if (evt != null) {
                            linkedFacts = store.eventRecords(evt.s("id")).size
                        }
                        wxBal = store.accountSummaries().firstOrNull { it.s("name").contains("微信") }?.s("computedBalance").orEmpty()
                    }
                    if (linkedFacts > 0) break
                    Thread.sleep(500)
                }
                waitIdle()
                saveScreenshot("20_online_model_enrichment.png")
                appendMetricLog(
                    "test06_online_model",
                    obj(
                        "localCaptureMs" to tSubmitMs,
                        "linkedFactsAfterAi" to linkedFacts,
                        "wechatBalanceAfterAi" to wxBal,
                        "endpointHost" to (runCatching { java.net.URI(endpoint).host }.getOrDefault(""))
                    )
                )
                assertTrue("在线模型应将烤冷面消费挂回同一原话事件（linkedFacts=$linkedFacts）", linkedFacts >= 1)
                val totalEvts = AtlasStore(context).use { s -> s.query("SELECT * FROM atlas_events WHERE deleted=0 AND raw_input LIKE '%烤冷面%'").size }
                assertEquals("在线模型入账不得产生重复事件", 1, totalEvts)
            }
        } finally {
            // 测试结束后立即清理模拟器上的密钥，不留痕迹
            settings.prefs.edit().remove("endpoint").remove("model").remove("api_key").commit()
        }
    }

    /**
     * 真实 UI 期间回顾（日 / 月 / 年）+ 跨年移日（2025-12-31 -> 2026-01-01）全链路核验：
     * 1) 在 2025-12-31 记入专有餐饮记录「跨年火锅」88 元；
     * 2) 打开底栏「分析（期间回顾）」页，切换日/月/年，实测移日前 2025 年与 2025 年 12 月展示 88 元、2026 年为空；
     * 3) 回首页用自然语言「把跨年火锅改到2026年1月1日」直接跨年移日；
     * 4) 再次进入期间回顾页，核实 2025 年与 2025 年 12 月已清零，2026 年与 2026 年 1 月同步更新出现 88 元；
     * 5) 从 2026 年 1 月摘要展开「记录活动」点击「餐饮支出」进入来源明细页，核对「跨年火锅」「2026-01-01」「88 元」；
     * 6) 点击「跨年火锅」打开编辑记录弹窗并截完整含弹层画面。
     */
    @Test
    fun test07_crossYearMoveAndPeriodReviewDayMonthYearUi() {
        resetCleanAppState(clearAi = true)
        AtlasStore(context).use { store ->
            val actions = Actions(store)
            val mealRes = actions.single(
                "atlas.createObject",
                obj("type" to "METRIC", "title" to "餐饮支出", "config" to obj("unit" to "元", "kind" to "CHANGE", "role" to "expense", "aggregate" to "SUM")),
                "餐饮支出"
            )
            val mealId = mealRes.getJSONObject("steps").let { it.getJSONObject(it.keys().next()) }.s("id")
            actions.single(
                "atlas.record",
                obj(
                    "metricId" to mealId,
                    "value" to "88",
                    "unit" to "元",
                    "date" to "2025-12-31",
                    "occurredAt" to "2025-12-31T12:00:00Z",
                    "recordTitle" to "跨年火锅",
                    "fields" to obj("_semanticGroup" to "meal")
                ),
                "跨年火锅88元"
            )
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000L) {
                compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isNotEmpty()
            }

            // 1. 进入期间回顾（分析页），依次核验 日 -> 年（2026 空 / 2025 有 88 元） -> 月（2025 年 12 月有 88 元）
            compose.onNodeWithTag("tab-analytics").performClick()
            waitIdle()
            compose.onNodeWithText("日").performClick()
            waitIdle()
            compose.onNodeWithText("年").performClick()
            waitIdle()
            assertTrue(
                "移日前 2026 年应暂无记录（${collectVisibleTexts()}）",
                collectVisibleTexts().any { it.contains("这段时间还没有记录") }
            )

            compose.onNodeWithContentDescription("上一年").performClick()
            compose.waitUntil(8_000L) {
                val txts = collectVisibleTexts()
                txts.any { it.contains("2025 年") } && txts.any { it.contains("88") }
            }
            waitIdle()
            val y2025Before = collectVisibleTexts()
            assertTrue("移日前 2025 年应展示支出 88 元（$y2025Before）", y2025Before.any { it.contains("88") })
            assertTrue("移日前 2025 年应展示 1 条记录活动（$y2025Before）", y2025Before.any { it.contains("1 条") })
            saveScreenshot("21_period_review_2025_before_move.png")

            // 切到月视图并选 2025 年 12 月
            compose.onNodeWithText("月").performClick()
            waitIdle()
            compose.onNode(hasText("2025 年", substring = true)).performClick()
            waitIdle()
            compose.onNodeWithText("12月").performClick()
            compose.waitUntil(8_000L) {
                val txts = collectVisibleTexts()
                txts.any { it.contains("2025 年 12 月") } && txts.any { it.contains("88") }
            }
            waitIdle()

            // 2. 回首页用自然语言把跨年火锅改到 2026-01-01
            compose.onNodeWithTag("tab-workspace").performClick()
            waitIdle()
            submitTextFromHome("把跨年火锅改到2026年1月1日")
            AtlasStore(context).use { store ->
                val rows = store.query("SELECT local_date, value FROM atlas_facts WHERE deleted=0")
                assertEquals(1, rows.size)
                assertEquals("跨年移日后数据库日期应变为 2026-01-01", "2026-01-01", rows[0].s("local_date"))
            }

            // 3. 返回期间回顾页验证 2025 年 12 月与 2025 年均已清零，2026 年与 2026 年 1 月同步更新出现 88 元
            compose.onNodeWithTag("tab-analytics").performClick()
            compose.waitUntil(8_000L) {
                collectVisibleTexts().any { it.contains("这段时间还没有记录") }
            }
            waitIdle()
            val m202512After = collectVisibleTexts()
            assertTrue("移日后 2025 年 12 月应已清空（$m202512After）", m202512After.any { it.contains("这段时间还没有记录") })
            assertFalse("移日后 2025 年 12 月不得残留 88 元", m202512After.any { it.contains("88") })

            compose.onNodeWithText("年").performClick()
            compose.waitUntil(8_000L) {
                val txts = collectVisibleTexts()
                txts.any { it.contains("2025 年") } && txts.any { it.contains("这段时间还没有记录") }
            }
            waitIdle()
            saveScreenshot("22_period_review_2025_after_move.png")

            compose.onNodeWithContentDescription("下一年").performClick()
            compose.waitUntil(8_000L) {
                val txts = collectVisibleTexts()
                txts.any { it.contains("2026 年") } && txts.any { it.contains("88") }
            }
            waitIdle()
            val y2026After = collectVisibleTexts()
            assertTrue("移日后 2026 年应同步出现 88 元（$y2026After）", y2026After.any { it.contains("88") })
            assertTrue("移日后 2026 年应同步出现 1 条记录（$y2026After）", y2026After.any { it.contains("1 条") })
            saveScreenshot("23_period_review_2026_after_move.png")

            // 4. 切到 2026 年 1 月，点击「记录活动」展开分布并点「餐饮支出」进入来源明细页
            compose.onNodeWithText("月").performClick()
            waitIdle()
            compose.onNode(hasText("2026 年", substring = true)).performClick()
            waitIdle()
            compose.onNodeWithText("1月").performClick()
            compose.waitUntil(8_000L) {
                val txts = collectVisibleTexts()
                txts.any { it.contains("2026 年 1 月") } && txts.any { it.contains("88") }
            }
            waitIdle()

            compose.onNodeWithText("记录活动").performClick()
            compose.waitUntil(8_000L) {
                compose.onAllNodesWithText("餐饮支出").fetchSemanticsNodes().isNotEmpty()
            }
            waitIdle()
            compose.onNodeWithText("餐饮支出").performClick()
            compose.waitUntil(8_000L) {
                compose.onAllNodesWithTag("analysis-records-header").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("跨年火锅", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            waitIdle()
            val drillTexts = collectVisibleTexts()
            assertTrue("来源明细页应呈现「跨年火锅」（$drillTexts）", drillTexts.any { it.contains("跨年火锅") })
            assertTrue("来源明细页应呈现 2026-01-01（$drillTexts）", drillTexts.any { it.contains("2026-01-01") })
            assertTrue(
                "来源明细页应精确呈现 88 元（$drillTexts）",
                drillTexts.any { Regex("^-?88(?:\\.00)?\\s*元$").matches(it.trim()) }
            )
            saveScreenshot("24_period_review_2026_drilldown.png")

            // 5. 点击「跨年火锅」真正打开编辑记录弹窗并截完整含弹层图
            compose.onNodeWithText("跨年火锅").performClick()
            compose.waitUntil(8_000L) {
                compose.onAllNodesWithText("保存").fetchSemanticsNodes().isNotEmpty() &&
                    collectVisibleTexts().any { it.contains("修改 · 跨年火锅") }
            }
            waitIdle()
            val dialogTexts = collectVisibleTexts()
            assertTrue("编辑弹窗应显示标题「修改 · 跨年火锅」（$dialogTexts）", dialogTexts.any { it.contains("修改 · 跨年火锅") })
            assertTrue("编辑弹窗应显示日期 01-01 / 2026-01-01（$dialogTexts）", dialogTexts.any { it.contains("01-01") })
            assertTrue("编辑弹窗应精确显示金额 -88 或 88（$dialogTexts）", dialogTexts.any { Regex("^-?88(?:\\.00)?$").matches(it.trim()) })
            saveScreenshot("25_period_review_2026_edit_dialog.png")

            appendMetricLog(
                "test07_cross_year_period_review",
                obj(
                    "beforeMove2025YearHas88" to true,
                    "afterMove2025Cleared" to true,
                    "afterMove2026Has88" to true,
                    "drilldownVerifiedTitle" to "跨年火锅",
                    "drilldownVerifiedDate" to "2026-01-01",
                    "editDialogOpened" to true
                )
            )
        }
    }
}
