package com.lifeatlas.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal

/**
 * 真实 SQLite (AtlasStore + Actions) 端到端集成测试：
 * 1) 不带 role="sleep" 的跨夜睡眠归入入睡日并保留净睡与起止区间（不按 0.92 小时错误切分）；
 * 2) 物理时间占比按自然日切分且携带透明口径标注，可与归属统计对账；
 * 3) 更正睡眠为 0 小时保留记录并显式显示 "0 小时"，不误删；
 * 4) 缺失主数值记录经 atlas.editRecord 补全后清除 _incomplete 并更新回执，不重记；
 * 5) 禁止 AI 对真实余额创建自动扣款工作流。
 */
@RunWith(AndroidJUnit4::class)
class CrossEntryStoreIntegrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var store: AtlasStore
    private lateinit var actions: Actions

    @Before
    fun setUp() {
        context.deleteDatabase("cross-entry-test.db")
        store = AtlasStore(context, "cross-entry-test.db")
        actions = Actions(store)
    }

    @After
    fun tearDown() {
        store.close()
        context.deleteDatabase("cross-entry-test.db")
    }

    @Test
    fun sleepWithoutRoleAttributesFullNetDurationToSleepDayWhileTimeOccupancySplitsMidnight() {
        val sleepRes = actions.single(
            "atlas.createObject",
            obj(
                "type" to "METRIC",
                "title" to "睡眠时长",
                "config" to obj("kind" to "ALLOCATION", "unit" to "小时", "aggregate" to "SUM")
            )
        )
        val sleepId = sleepRes.getJSONObject("steps").getJSONObject("result").s("id")

        // 2026-11-15 23:05 至 2026-11-16 06:54（区间 7h49m），设备净睡眠 7h37m (7.6167h)
        val recordRes = actions.single(
            "atlas.record",
            obj(
                "metricId" to sleepId,
                "date" to "2026-11-15",
                "zone" to "Asia/Shanghai",
                "startAt" to "2026-11-15T15:05:00Z",
                "endAt" to "2026-11-15T22:54:00Z",
                "value" to "7.6167",
                "allowDurationMismatch" to true,
                "fields" to obj("_durationMode" to "net")
            )
        ).getJSONObject("steps").getJSONObject("result")

        assertEquals("7 小时 37 分钟", recordRes.s("displayValue"))
        assertEquals(28140L, recordRes.optLong("intervalSpanSeconds"))

        // 归属汇总（15 日应拿到完整 7.6167，而非午夜前 55 分钟 = 0.92 小时）
        val agg15 = store.aggregate(sleepId, "2026-11-15", "2026-11-15")
        val agg16 = store.aggregate(sleepId, "2026-11-16", "2026-11-16")
        assertEquals(0, BigDecimal("7.6167").compareTo(BigDecimal(agg15.s("value"))))
        assertEquals(1L, agg15.optLong("recordCount"))
        assertTrue(agg16.isNull("value"))
        assertEquals(0L, agg16.optLong("recordCount"))

        val series = store.dailySeries(sleepId, "2026-11-15", "2026-11-16")
        assertEquals(1, series.size)
        assertEquals("2026-11-15", series[0].s("date"))
        assertEquals(0, BigDecimal("7.6167").compareTo(BigDecimal(series[0].s("value"))))

        // 物理时间占比按自然日切分：15 日午夜前为 55 分钟 = 3300 秒
        val occ15 = store.timeComposition(
            java.time.LocalDate.parse("2026-11-15"),
            java.time.LocalDate.parse("2026-11-15"),
            java.time.ZoneId.of("Asia/Shanghai")
        )
        assertEquals(0, BigDecimal(3300).compareTo(occ15.timed["睡眠时长"] ?: BigDecimal.ZERO))
        assertTrue(timeCompositionBasisNote().contains("自然日"))

        // 更正睡眠为 0 小时（保留归属，不删除记录）
        val zeroEdit = actions.single(
            "atlas.editRecord",
            obj(
                "id" to recordRes.s("id"),
                "value" to "0",
                "allowDurationMismatch" to true,
                "fields" to obj("_durationMode" to "net")
            )
        ).getJSONObject("steps").getJSONObject("result")
        assertEquals("0 小时", zeroEdit.s("displayValue"))
        val aggAfterZero = store.aggregate(sleepId, "2026-11-15", "2026-11-15")
        assertEquals(1L, aggAfterZero.optLong("recordCount"))
        assertEquals(0, BigDecimal.ZERO.compareTo(BigDecimal(aggAfterZero.s("value"))))
    }

    @Test
    fun completingIncompleteRecordClearsIncompleteAndBlocksBalanceWorkflowCreation() {
        val mealId = actions.single(
            "atlas.createObject",
            obj(
                "type" to "METRIC",
                "title" to "餐饮支出",
                "config" to obj(
                    "kind" to "CHANGE",
                    "unit" to "元",
                    "role" to "expense",
                    "aggregate" to "SUM",
                    "fields" to JSONArray().put(obj("id" to "meal_fee", "title" to "餐费", "type" to "decimal"))
                )
            )
        ).getJSONObject("steps").getJSONObject("result").s("id")

        val balanceId = actions.single(
            "atlas.createObject",
            obj(
                "type" to "METRIC",
                "title" to "微信余额",
                "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT")
            )
        ).getJSONObject("steps").getJSONObject("result").s("id")

        // 先保存一条待补主数值但带餐费字段的记录
        val created = actions.single(
            "atlas.record",
            obj(
                "metricId" to mealId,
                "date" to "2026-11-17",
                "recordTitle" to "午饭",
                "fields" to obj("meal_fee" to "16", "_incomplete" to true)
            )
        ).getJSONObject("steps").getJSONObject("result")
        assertTrue(created.optBoolean("incomplete"))
        assertEquals("餐费 16", created.s("displayValue"))

        // 补填主数值 16 后更新同一条记录并清除 _incomplete
        val updated = actions.single(
            "atlas.editRecord",
            obj("id" to created.s("id"), "value" to "16")
        ).getJSONObject("steps").getJSONObject("result")
        assertFalse(updated.optBoolean("incomplete"))
        assertEquals(1, store.facts(mealId).size)
        assertEquals("-16.00", store.one("atlas_facts", created.s("id"))!!.s("value"))

        // AI 计划不能给真实余额建自动扣款工作流
        val forgedWorkflow = obj(
            "steps" to JSONArray().put(
                obj(
                    "stepId" to "w1",
                    "actionId" to "atlas.workflow",
                    "args" to obj(
                        "title" to "自动扣微信余额",
                        "spec" to obj("triggerMetricId" to balanceId, "steps" to JSONArray().put(obj("actionId" to "atlas.record")))
                    )
                )
            )
        )
        try {
            actions.validateProposedPlan(forgedWorkflow)
            fail("不得对真实余额创建自动工作流")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun sourceImageIndexStripsFromDisplayFieldsAndWorkflowRecordVariablesSaveAndFire() {
        val mealId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "餐饮支出", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val studyId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "学习用品", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val mirrorCountId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "消费笔数镜面", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val alipayId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "支付宝流水", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "accountChange", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val wechatId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "微信流水", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "accountChange", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")

        // 1) 普通工作流：允许使用 {"$ref":"record.date"} 与 record.value 变量保存并在后续记账时真实触发
        val saveWf = actions.execute(
            obj(
                "title" to "创建消费镜像工作流",
                "steps" to JSONArray().put(
                    obj(
                        "stepId" to "wf1",
                        "actionId" to "atlas.workflow",
                        "args" to obj(
                            "title" to "餐饮同步统计",
                            "spec" to obj(
                                "triggerMetricId" to mealId,
                                "steps" to JSONArray().put(
                                    obj(
                                        "actionId" to "atlas.record",
                                        "args" to obj(
                                            "metricId" to mirrorCountId,
                                            "value" to obj("\$ref" to "record.value"),
                                            "date" to obj("\$ref" to "record.date"),
                                            "eventId" to obj("\$ref" to "record.eventId")
                                        )
                                    )
                                )
                            )
                        )
                    )
                )
            ),
            confirmed = true
        )
        assertEquals("DONE", saveWf.s("status"))
        assertEquals(1, store.query("SELECT id FROM atlas_workflows WHERE enabled=1").size)

        // 2) fields 中误传的 sourceImageIndex / sourceExcerpt 被规范化为私有 _sourceImageIndex，不污染 displayFields
        val recRes = actions.single(
            "atlas.record",
            obj(
                "metricId" to mealId,
                "date" to "2026-11-16",
                "value" to "35",
                "fields" to obj("sourceImageIndex" to 2, "sourceExcerpt" to "实付 35 元", "note" to "午饭")
            )
        ).getJSONObject("steps").getJSONObject("result")
        val savedFields = JSONObject(store.one("atlas_facts", recRes.s("id"))!!.s("fields_json"))
        assertEquals(2, savedFields.optInt("_sourceImageIndex"))
        assertFalse(savedFields.has("sourceImageIndex"))
        assertFalse(savedFields.has("sourceExcerpt"))
        assertTrue(recRes.optJSONArray("displayFields")?.objects().orEmpty().none { it.s("title").contains("sourceImageIndex") })
        // 上述 2026-11-16 35 元同时触发工作流同步记录到了 2026-11-16 的 mirrorCountId
        assertEquals(1, store.facts(mirrorCountId).size)
        assertEquals("2026-11-16", store.facts(mirrorCountId).first().s("local_date"))

        // 3) 区间支出汇总：期内 35+20=55，排除期外 99 与区间内转账 500，且 0 额外事实创建
        actions.single("atlas.record", obj("metricId" to studyId, "date" to "2026-11-17", "value" to "20"))
        actions.single("atlas.record", obj("metricId" to studyId, "date" to "2026-11-18", "value" to "99"))
        actions.single("finance.transfer", obj("fromMetricId" to alipayId, "toMetricId" to wechatId, "amount" to "500", "date" to "2026-11-17"))

        val factsBeforeQuery = store.query("SELECT COUNT(*) n FROM atlas_facts WHERE deleted=0").first().getLong("n")
        val cfRes = actions.single(
            "finance.cashflow",
            obj("from" to "2026-11-16", "to" to "2026-11-17", "onlyExpense" to true, "includeBasis" to true)
        ).getJSONObject("steps").getJSONObject("result")
        val factsAfterQuery = store.query("SELECT COUNT(*) n FROM atlas_facts WHERE deleted=0").first().getLong("n")
        assertEquals(factsBeforeQuery, factsAfterQuery)

        val cny = cfRes.getJSONArray("cashflow").objects().single { it.s("unit") == "元" }
        assertEquals(0, BigDecimal("55").compareTo(BigDecimal(cny.s("expense"))))
        val spendingByTitle = cny.getJSONArray("spending").objects().associate { it.s("title") to BigDecimal(it.s("value")) }
        assertEquals(0, BigDecimal("35").compareTo(spendingByTitle["餐饮支出"]))
        assertEquals(0, BigDecimal("20").compareTo(spendingByTitle["学习用品"]))

        // 4) 无日期文件默认今天写入后，后续通过 editRecord 更新为“昨天 + 支付宝”，原地更新不产生重复记录
        val coffeeId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "咖啡支出", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val fileRec = actions.single(
            "atlas.record",
            obj("metricId" to coffeeId, "date" to "2026-11-18", "value" to "22", "recordTitle" to "买咖啡")
        ).getJSONObject("steps").getJSONObject("result")
        actions.single(
            "atlas.editRecord",
            obj("id" to fileRec.s("id"), "date" to "2026-11-17", "account" to "支付宝")
        )
        val allCoffee = store.facts(coffeeId)
        assertEquals(1, allCoffee.size)
        assertEquals("2026-11-17", allCoffee[0].s("local_date"))
        assertEquals("支付宝", JSONObject(allCoffee[0].s("fields_json")).s("account"))
    }

    @Test
    fun dateOnlyEditShiftsInstantAndIntervalsConsistentlyAcrossAccountsTransfersAndUndo() {
        val mealId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "餐饮支出", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val studyId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "学习时间", "config" to obj("kind" to "ALLOCATION", "unit" to "分钟", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val sleepId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "睡眠时长", "config" to obj("kind" to "ALLOCATION", "unit" to "小时", "role" to "sleep", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val alipayId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "支付宝流水", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "accountChange", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val wechatId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "微信流水", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "accountChange", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")

        // 1) 同名多条（昨日 -35 与 今日 -28 均叫“午饭”，且今日午饭带点时刻 + 关联微信）
        val oldLunch = actions.single(
            "atlas.record",
            obj("metricId" to mealId, "date" to "2026-11-17", "value" to "35", "recordTitle" to "午饭")
        ).getJSONObject("steps").getJSONObject("result")
        val todayLunch = actions.single(
            "atlas.record",
            obj(
                "metricId" to mealId,
                "date" to "2026-11-18",
                "occurredAt" to "2026-11-18T12:29:31Z",
                "zone" to "GMT",
                "value" to "28",
                "account" to "微信",
                "recordTitle" to "午饭"
            )
        ).getJSONObject("steps").getJSONObject("result")

        // 仅传 date="2026-11-17" 修改今日午饭：ID 不变、updated_at 更新、occurred_at 同步平移为 2026-11-17T12:29:31Z，且不影响另一笔同名午饭
        val beforeRow = store.one("atlas_facts", todayLunch.s("id"))!!
        actions.single("atlas.editRecord", obj("id" to todayLunch.s("id"), "date" to "2026-11-17"))
        val afterRow = store.one("atlas_facts", todayLunch.s("id"))!!
        assertEquals(beforeRow.s("id"), afterRow.s("id"))
        assertEquals("2026-11-17", afterRow.s("local_date"))
        assertEquals("2026-11-17T12:29:31Z", afterRow.s("occurred_at"))
        assertEquals(2L, afterRow.optLong("revision"))
        assertEquals("2026-11-17", store.one("atlas_facts", oldLunch.s("id"))!!.s("local_date"))
        // 微信账户 11-17 净额同步包含 -28
        val cf17 = actions.single("finance.cashflow", obj("from" to "2026-11-17", "to" to "2026-11-17")).getJSONObject("steps").getJSONObject("result")
        assertEquals(0, BigDecimal("63").compareTo(BigDecimal(cf17.getJSONArray("cashflow").objects().single().s("expense"))))

        // 撤销后恢复回 2026-11-18T12:29:31Z，再重做恢复回 2026-11-17T12:29:31Z
        store.undoWithTouchedIds(false)
        val undoneRow = store.one("atlas_facts", todayLunch.s("id"))!!
        assertEquals("2026-11-18", undoneRow.s("local_date"))
        assertEquals("2026-11-18T12:29:31Z", undoneRow.s("occurred_at"))

        // 显式同时修改日期与新时刻 -> 显式时刻优先
        actions.single(
            "atlas.editRecord",
            obj("id" to todayLunch.s("id"), "date" to "2026-11-16", "occurredAt" to "2026-11-16T04:15:00Z", "zone" to "GMT")
        )
        val explicitRow = store.one("atlas_facts", todayLunch.s("id"))!!
        assertEquals("2026-11-16", explicitRow.s("local_date"))
        assertEquals("2026-11-16T04:15:00Z", explicitRow.s("occurred_at"))

        // 2) 普通 ALLOCATION 区间整体搬移日期（2026-11-18 22:00..23:30 -> 2026-11-15 22:00..23:30）
        val studyRec = actions.single(
            "atlas.record",
            obj("metricId" to studyId, "date" to "2026-11-18", "zone" to "Asia/Shanghai", "startAt" to "2026-11-18T14:00:00Z", "endAt" to "2026-11-18T15:30:00Z", "value" to "90")
        ).getJSONObject("steps").getJSONObject("result")
        actions.single("atlas.editRecord", obj("id" to studyRec.s("id"), "date" to "2026-11-15"))
        val movedStudy = store.one("atlas_facts", studyRec.s("id"))!!
        assertEquals("2026-11-15", movedStudy.s("local_date"))
        assertEquals("2026-11-15T14:00:00Z", movedStudy.s("start_at"))
        assertEquals("2026-11-15T15:30:00Z", movedStudy.s("end_at"))
        assertEquals(0, BigDecimal("90").compareTo(BigDecimal(movedStudy.s("value"))))

        // 3) 睡眠区间：合法跨午夜窗口内改归属日 -> 保留原时刻；迁移出窗口 -> 整体平移并保留净时长 _durationMode=net
        val sleepRec = actions.single(
            "atlas.record",
            obj(
                "metricId" to sleepId, "date" to "2026-11-18", "zone" to "Asia/Shanghai",
                "startAt" to "2026-11-17T15:05:00Z", "endAt" to "2026-11-17T22:54:00Z",
                "value" to "7.5", "allowDurationMismatch" to true, "fields" to obj("_durationMode" to "net")
            )
        ).getJSONObject("steps").getJSONObject("result")
        actions.single("atlas.editRecord", obj("id" to sleepRec.s("id"), "date" to "2026-11-17"))
        val attribSleep = store.one("atlas_facts", sleepRec.s("id"))!!
        assertEquals("2026-11-17", attribSleep.s("local_date"))
        assertEquals("2026-11-17T15:05:00Z", attribSleep.s("start_at"))
        assertEquals("2026-11-17T22:54:00Z", attribSleep.s("end_at"))

        actions.single("atlas.editRecord", obj("id" to sleepRec.s("id"), "date" to "2026-11-10"))
        val shiftedSleep = store.one("atlas_facts", sleepRec.s("id"))!!
        assertEquals("2026-11-10", shiftedSleep.s("local_date"))
        assertEquals("2026-11-10T15:05:00Z", shiftedSleep.s("start_at"))
        assertEquals("2026-11-10T22:54:00Z", shiftedSleep.s("end_at"))
        assertEquals(0, BigDecimal("7.5").compareTo(BigDecimal(shiftedSleep.s("value"))))

        // 4) 转账（带 occurredAt）修改单腿日期 -> 双腿 local_date 与 occurred_at 同事务同步、撤销同回滚
        val tx = actions.single(
            "finance.transfer",
            obj("fromMetricId" to alipayId, "toMetricId" to wechatId, "amount" to "500", "date" to "2026-11-18", "occurredAt" to "2026-11-18T10:00:00Z", "zone" to "GMT")
        ).getJSONObject("steps").getJSONObject("result")
        val txLegs = store.query("SELECT id, metric_id FROM atlas_facts WHERE event_id=? AND deleted=0", arrayOf(tx.s("eventId")))
        assertEquals(2, txLegs.size)
        val fromId = txLegs.first { it.s("metric_id") == alipayId }.s("id")
        val toId = txLegs.first { it.s("metric_id") == wechatId }.s("id")
        actions.single("atlas.editRecord", obj("id" to fromId, "date" to "2026-11-17"))
        assertEquals("2026-11-17", store.one("atlas_facts", fromId)!!.s("local_date"))
        assertEquals("2026-11-17T10:00:00Z", store.one("atlas_facts", fromId)!!.s("occurred_at"))
        assertEquals("2026-11-17", store.one("atlas_facts", toId)!!.s("local_date"))
        assertEquals("2026-11-17T10:00:00Z", store.one("atlas_facts", toId)!!.s("occurred_at"))
        store.undoWithTouchedIds(false)
        assertEquals("2026-11-18", store.one("atlas_facts", fromId)!!.s("local_date"))
        assertEquals("2026-11-18T10:00:00Z", store.one("atlas_facts", fromId)!!.s("occurred_at"))
        assertEquals("2026-11-18", store.one("atlas_facts", toId)!!.s("local_date"))

        // 5) 文字事件 atlas.editEvent 改日期：正常日保持本地时刻；DST 无唯一 offset 时抛出可恢复异常并保留旧事件不被写成 "null"
        val noteEvt = actions.single(
            "atlas.createEvent",
            obj("text" to "晨间随笔", "date" to "2026-03-07", "occurredAt" to "2026-03-07T07:30:00Z", "zone" to "America/New_York")
        ).getJSONObject("steps").getJSONObject("result").s("id")
        // 正常平移到 2026-03-06（均为 EST -05:00）-> 本地 02:30 保持不变
        actions.single("atlas.editEvent", obj("id" to noteEvt, "text" to "晨间随笔", "date" to "2026-03-06"))
        val shiftedEvt = store.one("atlas_events", noteEvt)!!
        assertEquals("2026-03-06", shiftedEvt.s("local_date"))
        assertEquals("2026-03-06T07:30:00Z", shiftedEvt.s("occurred_at"))
        assertEquals("INSTANT", shiftedEvt.s("precision"))

        // 迁往 2026-03-08（America/New_York 春夏跳变，02:30 不存在）-> 抛出可恢复异常且旧记录原封保留
        try {
            actions.single("atlas.editEvent", obj("id" to noteEvt, "text" to "晨间随笔改日", "date" to "2026-03-08"))
            fail("DST 无唯一 offset 时不得将 occurred_at 写成字面字符串 null")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        val intactEvt = store.one("atlas_events", noteEvt)!!
        assertEquals("晨间随笔", intactEvt.s("raw_input"))
        assertEquals("2026-03-06", intactEvt.s("local_date"))
        assertEquals("2026-03-06T07:30:00Z", intactEvt.s("occurred_at"))
        assertEquals("INSTANT", intactEvt.s("precision"))

        // 撤销前一步正常改日期 -> 恢复回 2026-03-07T07:30:00Z
        store.undoWithTouchedIds(false)
        val undoneEvt = store.one("atlas_events", noteEvt)!!
        assertEquals("2026-03-07", undoneEvt.s("local_date"))
        assertEquals("2026-03-07T07:30:00Z", undoneEvt.s("occurred_at"))
    }

    @Test
    fun persistentAutomationWorkflowTriggersIdempotentlyTogglesAndRespectsBalanceGuard() {
        val runDistId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "跑步距离", "config" to obj("kind" to "CHANGE", "unit" to "公里", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val balanceId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "微信余额", "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT"))
        ).getJSONObject("steps").getJSONObject("result").s("id")

        // 1) AI 误将“以后每次记录跑步距离时，自动记 1 杯咖啡”交成 atlas.setActivityDefinition 必须被拦截
        val misroutedActivityPlan = obj(
            "ai" to true,
            "rawInput" to "以后每次记录跑步距离时，自动记 1 杯咖啡",
            "steps" to JSONArray().put(
                obj("stepId" to "s1", "actionId" to "atlas.setActivityDefinition", "args" to obj("activity" to "跑步", "definition" to obj("activity" to "跑步", "dimensions" to JSONArray())))
            )
        )
        try {
            actions.validateProposedPlan(misroutedActivityPlan)
            fail("自动触发规则不得被替代存成 atlas.setActivityDefinition")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // 2) 同计划先建“咖啡”指标再存 atlas.workflow，真实落库并出现在 workflows 可观察列表
        val savePlan = obj(
            "title" to "设置跑步自动记咖啡",
            "steps" to JSONArray()
                .put(obj("stepId" to "s1", "actionId" to "atlas.createObject", "args" to obj("type" to "METRIC", "title" to "咖啡", "reuseMetric" to true, "config" to obj("kind" to "CHANGE", "unit" to "杯", "aggregate" to "SUM"))))
                .put(
                    obj(
                        "stepId" to "s2",
                        "actionId" to "atlas.workflow",
                        "args" to obj(
                            "title" to "跑步自动记咖啡",
                            "spec" to obj(
                                "triggerMetricId" to runDistId,
                                "steps" to JSONArray().put(
                                    obj("actionId" to "atlas.record", "args" to obj("metricId" to obj("\$ref" to "s1.id"), "value" to "1", "unit" to "杯", "date" to obj("\$ref" to "record.date")))
                                )
                            )
                        )
                    )
                )
        )
        actions.validateProposedPlan(savePlan)
        val saveRes = actions.execute(savePlan, confirmed = true)
        assertEquals("DONE", saveRes.s("status"))
        val coffeeId = saveRes.getJSONObject("steps").getJSONObject("s1").s("id")
        val wfId = saveRes.getJSONObject("steps").getJSONObject("s2").s("id")
        assertTrue(saveRes.getJSONObject("steps").getJSONObject("s2").optBoolean("workflowSaved"))
        assertEquals(1, store.query("SELECT * FROM atlas_workflows WHERE id=? AND enabled=1", arrayOf(wfId)).size)

        // 3) 随后记“跑步距离 3 公里”（含同 requestId 重复重试保护）-> 同事务真实触发 1 杯咖啡与可解释回执
        val triggerPlan = obj(
            "requestId" to "req-run-once-001",
            "title" to "记录跑步距离",
            "steps" to JSONArray().put(
                obj("stepId" to "s1", "actionId" to "atlas.record", "args" to obj("metricId" to runDistId, "date" to "2026-11-18", "value" to "3", "unit" to "公里"))
            )
        )
        val firstRun = actions.execute(triggerPlan, confirmed = true)
        val retryRun = actions.execute(triggerPlan, confirmed = true)
        assertEquals(1, store.facts(coffeeId).size)
        assertEquals(firstRun.toString(), retryRun.toString())
        val recReceipt = firstRun.getJSONObject("steps").getJSONObject("s1")
        assertEquals(1, recReceipt.getJSONArray("triggeredWorkflows").length())

        // 4) 停用工作流后记跑步不触发；重新启用后再记跑步恢复触发
        actions.single("atlas.setWorkflowStatus", obj("id" to wfId, "enabled" to false))
        val disabledRun = actions.single("atlas.record", obj("metricId" to runDistId, "date" to "2026-11-18", "value" to "2", "unit" to "公里"))
            .getJSONObject("steps").getJSONObject("result")
        assertFalse(disabledRun.has("triggeredWorkflows"))
        assertEquals(1, store.facts(coffeeId).size)

        actions.single("atlas.setWorkflowStatus", obj("id" to wfId, "enabled" to true))
        val reopenedRun = actions.single("atlas.record", obj("metricId" to runDistId, "date" to "2026-11-19", "value" to "4", "unit" to "公里"))
            .getJSONObject("steps").getJSONObject("result")
        assertEquals(1, reopenedRun.getJSONArray("triggeredWorkflows").length())
        assertEquals(2, store.facts(coffeeId).size)
        assertEquals("2026-11-19", store.facts(coffeeId).first().s("local_date"))

        // 5) 撤销最后一次跑步 -> 同事务触发的第 2 杯咖啡同步回滚
        store.undoWithTouchedIds(false)
        assertEquals(1, store.facts(coffeeId).size)

        // 6) 余额目标在 workflow.steps 中设 flow="snapshot" 企图绕过平衡保护 -> 必须被拒绝
        val disguisedBalanceWf = obj(
            "steps" to JSONArray().put(
                obj(
                    "stepId" to "w_bad",
                    "actionId" to "atlas.workflow",
                    "args" to obj(
                        "title" to "伪装余额自动化",
                        "spec" to obj(
                            "triggerMetricId" to runDistId,
                            "steps" to JSONArray().put(obj("actionId" to "atlas.record", "args" to obj("metricId" to balanceId, "value" to "500", "flow" to "snapshot")))
                        )
                    )
                )
            )
        )
        try {
            actions.validateProposedPlan(disguisedBalanceWf)
            fail("工作流步骤目标或 flow 不得触碰实测余额")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun crossEntryTimelineAnalyticsBalanceSyncAndIncompleteReceiptRefillSameFact() {
        val mealId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "餐饮支出", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val balanceId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "微信余额", "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val weightId = actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "体重", "config" to obj("kind" to "SNAPSHOT", "unit" to "公斤", "aggregate" to "LAST_SNAPSHOT"))
        ).getJSONObject("steps").getJSONObject("result").s("id")

        // 1) 微信实测余额 1000（04:00）+ 午饭 -28（12:30）-> 推算余额 972；改午饭到昨天 11-17 后跨时间轴/分析/余额联动，撤销恢复
        actions.single(
            "atlas.record",
            obj("metricId" to balanceId, "date" to "2026-11-18", "occurredAt" to "2026-11-18T04:00:00Z", "zone" to "GMT", "value" to "1000", "account" to "微信")
        )
        val lunchRes = actions.single(
            "atlas.record",
            obj("metricId" to mealId, "date" to "2026-11-18", "occurredAt" to "2026-11-18T12:30:00Z", "zone" to "GMT", "value" to "28", "account" to "微信", "recordTitle" to "午饭")
        ).getJSONObject("steps").getJSONObject("result")
        val lunchId = lunchRes.s("id")

        assertEquals("972", actions.single("finance.balance", obj("account" to "微信")).getJSONObject("steps").getJSONObject("result").s("value"))
        assertEquals(1, store.timeline(mealId, "2026-11-18", "2026-11-18", 0).size)

        actions.single("atlas.editRecord", obj("id" to lunchId, "date" to "2026-11-17"))
        assertEquals(0, store.timeline(mealId, "2026-11-18", "2026-11-18", 0).size)
        val movedTimeline = store.timeline(mealId, "2026-11-17", "2026-11-17", 0)
        assertEquals(1, movedTimeline.size)
        assertEquals(lunchId, movedTimeline.first().s("id"))
        assertEquals("2026-11-17T12:30:00Z", movedTimeline.first().s("occurred_at"))
        assertEquals("-28", store.aggregate(mealId, "2026-11-17", "2026-11-17").s("value"))
        // 移到 04:00 锚点之前，2026-11-18 微信余额自动回到 1000
        assertEquals("1000", actions.single("finance.balance", obj("account" to "微信")).getJSONObject("steps").getJSONObject("result").s("value"))

        store.undoWithTouchedIds(false)
        assertEquals("972", actions.single("finance.balance", obj("account" to "微信")).getJSONObject("steps").getJSONObject("result").s("value"))
        assertEquals(1, store.timeline(mealId, "2026-11-18", "2026-11-18", 0).size)

        // 2) 缺金额记录先落 _incomplete=true -> 补填 22 后原地清除 _incomplete 且不重复新建
        val incExec = actions.single(
            "atlas.record",
            obj("metricId" to mealId, "date" to "2026-11-17", "recordTitle" to "瑞幸咖啡", "allowIncomplete" to true)
        )
        val incRec = incExec.getJSONObject("steps").getJSONObject("result")
        assertTrue(incRec.optBoolean("incomplete"))
        val incId = incRec.s("id")
        val countBeforeFill = store.facts(mealId).size

        val filled = actions.single("atlas.editRecord", obj("id" to incId, "value" to "22")).getJSONObject("steps").getJSONObject("result")
        assertFalse(filled.optBoolean("incomplete"))
        assertEquals(countBeforeFill, store.facts(mealId).size)
        assertEquals("-22.00", store.one("atlas_facts", incId)!!.s("value"))

        // 3) 批量支出 + 体重记录落库后在时间轴与现金流分析中核对
        actions.single("atlas.record", obj("metricId" to mealId, "value" to "58.20", "date" to "2026-11-15", "recordTitle" to "永辉超市"))
        actions.single("atlas.record", obj("metricId" to mealId, "value" to "18.00", "date" to "2026-11-16", "recordTitle" to "瑞幸咖啡"))
        actions.single("atlas.record", obj("metricId" to weightId, "value" to "65.2", "date" to "2026-11-18"))
        assertEquals(1, store.timeline(weightId, "2026-11-18", "2026-11-18", 0).size)
        assertEquals(0, BigDecimal("65.2").compareTo(BigDecimal(store.timeline(weightId, "2026-11-18", "2026-11-18", 0).first().s("value"))))
        val cfMix = actions.single("finance.cashflow", obj("from" to "2026-11-15", "to" to "2026-11-16")).getJSONObject("steps").getJSONObject("result")
        assertEquals(0, BigDecimal("76.2").compareTo(BigDecimal(cfMix.getJSONArray("cashflow").objects().single().s("expense"))))
    }
}
