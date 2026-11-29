package com.lifeatlas.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.StringReader
import java.io.StringWriter
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class LifeAtlasV2InstrumentedTest {
    private lateinit var context: Context
    private lateinit var store: AtlasStore
    private lateinit var actions: Actions
    private val dbName = "lifeatlas_v2_accept_test.db"

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(dbName)
        store = AtlasStore(context, dbName)
        actions = Actions(store)
    }

    @After
    fun tearDown() {
        store.close()
        context.deleteDatabase(dbName)
    }

    private fun firstStep(res: JSONObject): JSONObject {
        val steps = res.getJSONObject("steps")
        val key = steps.keys().next()
        return steps.getJSONObject(key)
    }

    private fun createMetric(title: String, unit: String, kind: String = "CHANGE", role: String = ""): String {
        val res = actions.single(
            "atlas.createObject",
            obj(
                "type" to "METRIC",
                "title" to title,
                "config" to obj(
                    "unit" to unit,
                    "kind" to kind,
                    "role" to role,
                    "aggregate" to if (kind == "SNAPSHOT") "LAST_SNAPSHOT" else "SUM"
                )
            ),
            "新建$title"
        )
        return firstStep(res).s("id")
    }

    private fun writeSampleJpeg(dir: File, name: String, color: Int): File {
        dir.mkdirs()
        val f = File(dir, name)
        val bmp = Bitmap.createBitmap(240, 180, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(color)
        FileOutputStream(f).use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        }
        bmp.recycle()
        return f
    }

    @Test
    fun recentWindowMissingValueVsPricedOnlyAndMealSemanticFiltering() {
        val mealId = createMetric("餐饮支出", "元", "CHANGE", "expense")
        val lifeId = createMetric("生活支出", "元", "CHANGE", "expense")

        // 3 顿饭按时间先后：100 元 -> 金额没记 -> 20 元（第 3 顿用商家名“沙县小吃”记在餐饮指标下）
        actions.single("atlas.record", obj("metricId" to mealId, "value" to "100", "unit" to "元", "date" to "2026-11-18", "occurredAt" to "2026-11-18T04:00:00Z", "recordTitle" to "午饭", "fields" to obj("_semanticGroup" to "meal")), "顿1")
        actions.single("atlas.record", obj("metricId" to mealId, "date" to "2026-11-19", "occurredAt" to "2026-11-19T04:00:00Z", "recordTitle" to "午饭", "fields" to obj("_semanticGroup" to "meal")), "顿2缺金额")
        actions.single("atlas.record", obj("metricId" to mealId, "value" to "20", "unit" to "元", "date" to "2026-11-20", "occurredAt" to "2026-11-20T04:00:00Z", "recordTitle" to "沙县小吃"), "顿3商家名")
        // 反例：买饭盒 32 元记在生活支出（不应算餐食）与饮料 3 元（标为 drink，不应算正餐）
        actions.single("atlas.record", obj("metricId" to lifeId, "value" to "32", "unit" to "元", "date" to "2026-11-20", "occurredAt" to "2026-11-20T05:00:00Z", "recordTitle" to "买饭盒"), "买饭盒")
        actions.single("atlas.record", obj("metricId" to mealId, "value" to "3", "unit" to "元", "date" to "2026-11-20", "occurredAt" to "2026-11-20T06:00:00Z", "recordTitle" to "饮料", "fields" to obj("_semanticGroup" to "drink")), "饮料")

        // 问「最近两顿平均多少钱」：按总匹配餐数划窗 = 后两顿（顿2缺金额 + 顿3 20元），不拉入 100 元
        val recentTwo = store.aggregateFiltered(
            RecordFilter(from = "2026-11-01", to = "2026-11-30", subjectFilter = "餐", roleFilter = "expense", recentLimit = 2, recentPricedOnly = false),
            method = "MEAN"
        )
        assertEquals(2, recentTwo.optInt("recordCount"))
        assertEquals(1, recentTwo.optInt("usedCount"))
        assertEquals(1, recentTwo.optInt("missingCount"))
        assertEquals("20", recentTwo.s("value"))

        // 问「最近两顿有价格的平均多少钱」：SQL 过滤非空值，命中 100 与 20 -> 均值 60
        val recentTwoPriced = store.aggregateFiltered(
            RecordFilter(from = "2026-11-01", to = "2026-11-30", subjectFilter = "餐", roleFilter = "expense", recentLimit = 2, recentPricedOnly = true),
            method = "MEAN"
        )
        assertEquals(2, recentTwoPriced.optInt("recordCount"))
        assertEquals(2, recentTwoPriced.optInt("usedCount"))
        assertEquals("60", recentTwoPriced.s("value"))

        // 全量餐食：3 顿（含商家名沙县小吃），不含买饭盒 32 元和饮料 3 元
        val allMeals = store.aggregateFiltered(
            RecordFilter(from = "2026-11-01", to = "2026-11-30", subjectFilter = "餐", roleFilter = "expense"),
            method = "SUM"
        )
        assertEquals(3, allMeals.optInt("recordCount"))
        assertEquals("120", allMeals.s("value"))
    }

    @Test
    fun annual101MealsAnd105NonFinanceRecordsStreamWithoutTruncationAndFindEarliest() {
        val mealId = createMetric("餐饮支出", "元", "CHANGE", "expense")
        val shakuId = createMetric("尺八练习", "分钟", "ALLOCATION", "")

        // 101 顿饭：最早 111 元（2026-01-02），后 100 顿各 10 元
        actions.single("atlas.record", obj("metricId" to mealId, "value" to "111", "unit" to "元", "date" to "2026-01-02", "occurredAt" to "2026-01-02T04:00:00Z", "recordTitle" to "元旦聚餐", "fields" to obj("_semanticGroup" to "meal")), "最早顿")
        val baseDay = LocalDate.of(2026, 2, 1)
        for (i in 0 until 100) {
            val d = baseDay.plusDays(i.toLong()).toString()
            actions.single("atlas.record", obj("metricId" to mealId, "value" to "10", "unit" to "元", "date" to d, "occurredAt" to "${d}T04:00:00Z", "recordTitle" to "午饭", "fields" to obj("_semanticGroup" to "meal")), "日常顿$i")
        }

        val mealMean = store.aggregateFiltered(
            RecordFilter(from = "2026-01-01", to = "2026-12-31", subjectFilter = "餐", roleFilter = "expense"),
            method = "MEAN"
        )
        assertEquals(101, mealMean.optInt("recordCount"))
        assertEquals("1111", mealMean.s("sum"))
        assertEquals("11", mealMean.s("value"))
        val earliestMeal = store.lookupRecords(
            obj("from" to "2026-01-01", "to" to "2026-12-31", "subjectFilter" to "餐", "roleFilter" to "expense", "ascending" to true, "limit" to 5)
        )
        assertEquals("2026-01-02", earliestMeal.getJSONArray("records").getJSONObject(0).s("local_date"))
        assertEquals(0, java.math.BigDecimal("-111").compareTo(java.math.BigDecimal(earliestMeal.getJSONArray("records").getJSONObject(0).s("value"))))

        // 非财务主题：105 条尺八练习，最早 1 条 95 分钟（2026-01-05），后 104 条各 20 分钟
        actions.single("atlas.record", obj("metricId" to shakuId, "value" to "95", "unit" to "分钟", "date" to "2026-01-05", "occurredAt" to "2026-01-05T11:00:00Z"), "最早尺八")
        for (i in 0 until 104) {
            val d = baseDay.plusDays(i.toLong()).toString()
            actions.single("atlas.record", obj("metricId" to shakuId, "value" to "20", "unit" to "分钟", "date" to d, "occurredAt" to "${d}T11:00:00Z"), "尺八$i")
        }
        val shakuSum = store.aggregateFiltered(
            RecordFilter(metricId = shakuId, from = "2026-01-01", to = "2026-12-31"),
            method = "SUM"
        )
        assertEquals(105, shakuSum.optInt("recordCount"))
        assertEquals("2175", shakuSum.s("value"))
        val earliestShaku = store.lookupRecords(
            obj("metricId" to shakuId, "from" to "2026-01-01", "to" to "2026-12-31", "ascending" to true, "limit" to 3)
        )
        assertEquals("2026-01-05", earliestShaku.getJSONArray("records").getJSONObject(0).s("local_date"))
        assertEquals("95", earliestShaku.getJSONArray("records").getJSONObject(0).s("value"))
    }

    @Test
    fun apostropheNameQueryMaxMinCountZeroVsMissingAndSleepAndCrossYearMove() {
        val weightId = createMetric("体重", "kg", "SNAPSHOT")
        val stepsId = createMetric("步数", "步", "SNAPSHOT")
        val sleepId = createMetric("睡眠时长", "小时", "ALLOCATION", "sleep")
        val mealId = createMetric("餐饮支出", "元", "CHANGE", "expense")

        // 含撇号人名 O'Neil
        actions.single("atlas.createEvent", obj("text" to "跟O'Neil喝咖啡聊了很久，状态好多了", "date" to "2026-11-20"), "撇号人名")
        val apostropheFound = store.lookupRecords(obj("keyword" to "O'Neil", "includeNotes" to true))
        assertEquals(1, apostropheFound.getJSONArray("records").length())

        // 体重与步数（明确 0 步 vs 无记录）
        actions.single("atlas.record", obj("metricId" to weightId, "value" to "65.2", "unit" to "kg", "date" to "2026-11-18", "occurredAt" to "2026-11-18T00:00:00Z"), "早体重")
        actions.single("atlas.record", obj("metricId" to weightId, "value" to "65.8", "unit" to "kg", "date" to "2026-11-18", "occurredAt" to "2026-11-18T13:00:00Z"), "晚体重")
        val maxWeight = store.aggregateFiltered(RecordFilter(metricId = weightId, from = "2026-11-01", to = "2026-11-30"), "MAX")
        assertEquals("65.8", maxWeight.s("value"))
        assertTrue(maxWeight.s("querySummary").contains("最高"))

        actions.single("atlas.record", obj("metricId" to stepsId, "value" to "5000", "unit" to "步", "date" to "2026-11-18", "occurredAt" to "2026-11-18T04:00:00Z"), "5000步")
        actions.single("atlas.record", obj("metricId" to stepsId, "value" to "8000", "unit" to "步", "date" to "2026-11-18", "occurredAt" to "2026-11-18T10:00:00Z"), "8000步")
        actions.single("atlas.record", obj("metricId" to stepsId, "value" to "0", "unit" to "步", "date" to "2026-11-19", "occurredAt" to "2026-11-19T10:00:00Z"), "0步")
        val day2Zero = store.aggregateFiltered(RecordFilter(metricId = stepsId, from = "2026-11-19", to = "2026-11-19"), "LAST_SNAPSHOT")
        val day3None = store.aggregateFiltered(RecordFilter(metricId = stepsId, from = "2026-11-20", to = "2026-11-20"), "LAST_SNAPSHOT")
        assertEquals("0", day2Zero.s("value"))
        assertEquals(1, day2Zero.optInt("zeroCount"))
        assertEquals(0, day3None.optInt("recordCount"))
        assertTrue(day3None.isNull("value") || day3None.s("value").isBlank())

        // 跨午夜睡眠 11-30 23:05 至 12-01 06:54（Asia/Shanghai）+ 11-30 不重叠的 30 分钟阅读（20:00-20:30）
        val readId = createMetric("阅读时间", "分钟", "ALLOCATION", "")
        actions.single(
            "atlas.record",
            obj(
                "metricId" to sleepId,
                "startAt" to "2026-11-30T15:05:00Z",
                "endAt" to "2026-11-30T22:54:00Z",
                "date" to "2026-11-30",
                "zone" to "Asia/Shanghai"
            ),
            "跨夜睡眠"
        )
        actions.single(
            "atlas.record",
            obj(
                "metricId" to readId,
                "startAt" to "2026-11-30T12:00:00Z",
                "endAt" to "2026-11-30T12:30:00Z",
                "date" to "2026-11-30",
                "zone" to "Asia/Shanghai"
            ),
            "不重叠半小时阅读"
        )
        val occNov30Sleep = store.occupancy(obj("from" to "2026-11-30", "to" to "2026-11-30", "metricIds" to JSONArray().put(sleepId)))
        assertEquals("55 分钟", occNov30Sleep.s("readableDuration"))

        val occNov30All = store.occupancy(obj("from" to "2026-11-30", "to" to "2026-11-30"))
        assertEquals("1 小时 25 分钟", occNov30All.s("readableDuration"))

        val occDec01 = store.occupancy(obj("from" to "2026-12-01", "to" to "2026-12-01", "metricIds" to JSONArray().put(sleepId)))
        assertEquals("6 小时 54 分钟", occDec01.s("readableDuration"))

        val missingLastNightOut = store.aggregateFiltered(RecordFilter(metricId = sleepId, from = "2026-12-07", to = "2026-12-08"), "SUM")
        assertEquals(0, missingLastNightOut.optInt("recordCount"))

        // 跨年移日：2025-12-31 晚饭 88 元 -> 2026-01-01
        val created = actions.single("atlas.record", obj("metricId" to mealId, "value" to "88", "unit" to "元", "date" to "2025-12-31", "occurredAt" to "2025-12-31T11:30:00Z", "recordTitle" to "跨年晚饭"), "跨年晚饭")
        val recId = firstStep(created).s("id")
        assertEquals("88", store.aggregateFiltered(RecordFilter(metricId = mealId, from = "2025-01-01", to = "2025-12-31"), "SUM").s("value"))
        actions.single("atlas.editRecord", obj("id" to recId, "date" to "2026-01-01"), "挪到次年")
        assertEquals(0, store.aggregateFiltered(RecordFilter(metricId = mealId, from = "2025-01-01", to = "2025-12-31"), "SUM").optInt("recordCount"))
        assertEquals("88", store.aggregateFiltered(RecordFilter(metricId = mealId, from = "2026-01-01", to = "2026-12-31"), "SUM").s("value"))
    }

    @Test
    fun twoPhotoGroupsOldGroupCaptionSurvivesClearChatAndExportBoundary() {
        val chatDir = ChatImageStore.getDir(context)
        val g1p1Chat = writeSampleJpeg(chatDir, "chat_g1_1.jpg", Color.RED)
        val g1p2Chat = writeSampleJpeg(chatDir, "chat_g1_2.jpg", Color.GREEN)
        val g2p1Chat = writeSampleJpeg(chatDir, "chat_g2_1.jpg", Color.BLUE)
        val g2p2Chat = writeSampleJpeg(chatDir, "chat_g2_2.jpg", Color.YELLOW)

        val g1p1Persisted = ChatImageStore.promoteToEventMedia(context, g1p1Chat.absolutePath, "g1p1", keepLocalCopy = true)
        val g1p2Persisted = ChatImageStore.promoteToEventMedia(context, g1p2Chat.absolutePath, "g1p2", keepLocalCopy = true)
        val g2p1Persisted = ChatImageStore.promoteToEventMedia(context, g2p1Chat.absolutePath, "g2p1", keepLocalCopy = true)
        val g2p2Persisted = ChatImageStore.promoteToEventMedia(context, g2p2Chat.absolutePath, "g2p2", keepLocalCopy = true)

        // 旧组（昨天）与新组（今天）
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        val resOld = actions.single(
            "atlas.createEvent",
            obj(
                "text" to "周末出门拍了两张",
                "date" to yesterday.toString(),
                "occurredAt" to "${yesterday}T06:00:00Z",
                "media" to JSONArray()
                    .put(obj("id" to "m_old_1", "slotIndex" to 1, "filePath" to g1p1Persisted, "caption" to ""))
                    .put(obj("id" to "m_old_2", "slotIndex" to 2, "filePath" to g1p2Persisted, "caption" to ""))
            ),
            "旧组照片"
        )
        val oldEventId = firstStep(resOld).s("id")

        val resNew = actions.single(
            "atlas.createEvent",
            obj(
                "text" to "今天路过拍了两张",
                "date" to today.toString(),
                "occurredAt" to "${today}T06:00:00Z",
                "media" to JSONArray()
                    .put(obj("id" to "m_new_1", "slotIndex" to 1, "filePath" to g2p1Persisted, "caption" to ""))
                    .put(obj("id" to "m_new_2", "slotIndex" to 2, "filePath" to g2p2Persisted, "caption" to ""))
            ),
            "新组照片"
        )
        val newEventId = firstStep(resNew).s("id")

        // 1. 正文必须只保留人话，绝不含路径或内部标记
        val oldRaw = store.one("atlas_events", oldEventId)!!.s("raw_input")
        assertEquals("周末出门拍了两张", oldRaw)
        assertFalse(oldRaw.contains("/"))
        assertFalse(oldRaw.contains("[第1张]"))

        // 2. 通过 atlas.updateEventMedia 精准更新旧组第 2 张说明，不影响新组
        actions.single("atlas.updateEventMedia", obj("eventId" to oldEventId, "slotIndex" to 2, "caption" to "去看展的"), "补充照片说明")

        val oldMedia = store.eventMedia(oldEventId)
        val newMedia = store.eventMedia(newEventId)
        assertEquals("", oldMedia[0].s("caption"))
        assertEquals("去看展的", oldMedia[1].s("caption"))
        assertEquals("", newMedia[0].s("caption"))
        assertEquals("", newMedia[1].s("caption"))

        // 按「看展」能搜回旧组事件
        val searchRes = store.lookupRecords(obj("keyword" to "看展", "includeNotes" to true))
        assertEquals(1, searchRes.getJSONArray("records").length())
        assertEquals(oldEventId, searchRes.getJSONArray("records").getJSONObject(0).s("id"))

        // 4. 清空聊天临时图片目录后，主账图片依然完整存在且可解码放大
        ChatImageStore.clearOwnedCopies(context)
        assertTrue("chat_images 应已被清空", chatDir.listFiles().orEmpty().isEmpty())
        val persistedFile = File(oldMedia[1].s("file_path"))
        assertTrue("主账照片文件必须在 event_media 中保留", persistedFile.exists() && persistedFile.length() > 0)
        val decoded = ChatImageStore.decodeFull(context, persistedFile.absolutePath, 1600)
        assertNotNull("清空聊天后主账大图必须仍可清晰解码", decoded)
        assertTrue(decoded!!.width > 0 && decoded.height > 0)
        decoded.recycle()

        // 5. 普通 JSONL 备份边界：不导出 atlas_event_media 与本机文件路径，不承诺恢复图片原文件
        val exported = StringWriter()
        store.export(exported)
        val dump = exported.toString()
        assertFalse("JSONL 备份不应导出 atlas_event_media 表行", dump.contains("\"table\":\"atlas_event_media\""))
        assertFalse("JSONL 备份不应泄露 event_media 本机路径", dump.contains("event_media"))

        // 备份可正常恢复，文字事件完好且不会留下打不开的孤儿媒体路径
        store.import(BufferedReader(StringReader(dump)))
        assertEquals("周末出门拍了两张", store.one("atlas_events", oldEventId)!!.s("raw_input"))
        assertTrue(store.eventMedia(oldEventId).isEmpty())
    }

    @Test
    fun writeAheadRawEventAndIdempotentAiPromotionAvoidDuplicates() {
        assertTrue(shouldPreCaptureRawEvent("下午去社区医院打疫苗，顺路买了两斤橘子花了14块"))
        assertTrue(shouldPreCaptureRawEvent("今天把阳台多肉全换了盆，顺便给老妈寄了盒茶叶"))
        assertFalse(shouldPreCaptureRawEvent("微信现在多少？"))
        assertFalse(shouldPreCaptureRawEvent("撤销刚才的操作"))
        assertFalse(shouldPreCaptureRawEvent("把刚才的午饭改成16"))

        val expenseId = createMetric("生活支出", "元", "CHANGE", "expense")
        val preId = "evt-write-ahead-1"
        val rawSentence = "下午去社区医院打疫苗，顺路买了两斤橘子花了14块"
        actions.single(
            "atlas.createEvent",
            obj("id" to preId, "text" to rawSentence, "date" to "2026-11-21", "occurredAt" to "2026-11-21T07:00:00Z", "zone" to "Asia/Shanghai"),
            "原话已留下"
        )
        assertEquals(1, store.query("SELECT * FROM atlas_events WHERE deleted=0 AND source='text'").size)

        // 模拟 AI 迟些返回：同时包含建文字事件和记支出，经 bindPreCapturedEventToPlan 绑定后不重复新建事件
        val aiPlan = obj(
            "title" to "整理橘子消费与事件",
            "rawInput" to rawSentence,
            "steps" to JSONArray()
                .put(obj("stepId" to "s1", "actionId" to "atlas.createEvent", "args" to obj("text" to rawSentence, "date" to "2026-11-21")))
                .put(obj("stepId" to "s2", "actionId" to "atlas.record", "args" to obj("metricId" to expenseId, "value" to "14", "unit" to "元", "date" to "2026-11-21", "recordTitle" to "两斤橘子")))
        )
        bindPreCapturedEventToPlan(aiPlan, preId, store)
        actions.execute(aiPlan)

        // 验证：全库仍只有 1 个事件（preId），且该支出事实挂在同一个 event_id 下，时间轴按事件折叠仅显示 1 项
        val allEvents = store.query("SELECT * FROM atlas_events WHERE deleted=0")
        assertEquals(1, allEvents.size)
        assertEquals(preId, allEvents[0].s("id"))
        val linkedFacts = store.eventRecords(preId)
        assertEquals(1, linkedFacts.size)
        assertEquals("两斤橘子", JSONObject(linkedFacts[0].s("fields_json")).s("_recordTitle"))
        val timelineItems = store.timeline(null, "2026-11-21", "2026-11-21", 0, groupByEvent = true)
        assertEquals(1, timelineItems.size)
    }
}
