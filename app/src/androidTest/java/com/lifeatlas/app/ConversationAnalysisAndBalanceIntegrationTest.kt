package com.lifeatlas.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class ConversationAnalysisAndBalanceIntegrationTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun withTempStore(block: (AtlasStore, Actions) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "lifeatlas-conv-it-${uid()}.db"
        val store = AtlasStore(context, dbName)
        try {
            block(store, Actions(store))
        } finally {
            store.close()
            context.deleteDatabase(dbName)
        }
    }

    private fun createMetric(
        actions: Actions,
        title: String,
        kind: String,
        unit: String,
        role: String = "",
        aggregate: String = "SUM"
    ): String {
        val res = actions.single(
            "atlas.createObject",
            obj(
                "type" to "METRIC",
                "title" to title,
                "config" to obj("kind" to kind, "unit" to unit, "role" to role, "aggregate" to aggregate)
            )
        )
        return res.getJSONObject("steps").getJSONObject("result").s("id")
    }

    @Test
    fun conversationAnalysisRendersEachSavedViewComponentWithOwnWindowStyleAndProjection() = withTempStore { store, actions ->
        val today = LocalDate.now()
        val fixedFrom = today.minusDays(15).toString()
        val fixedTo = today.minusDays(8).toString()
        val rollingHitDay = today.minusDays(1).toString()
        val fixedHitDay = today.minusDays(10).toString()
        val outsideDay = today.minusDays(40).toString()

        val mMeal = createMetric(actions, "餐饮支出", "CHANGE", "元", role = "expense")
        val mWechat = createMetric(actions, "微信余额", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val mAlipay = createMetric(actions, "支付宝余额", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val mTotal = createMetric(actions, "总资产", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")

        // 同指标不同区间 + 范围外一条明显非零 (999)
        actions.single("atlas.record", obj("metricId" to mMeal, "value" to "999", "date" to outsideDay))
        actions.single("atlas.record", obj("metricId" to mMeal, "value" to "25", "date" to fixedHitDay))
        actions.single("atlas.record", obj("metricId" to mMeal, "value" to "15", "date" to rollingHitDay))

        // 1. 同一已保存视图包含两个同指标不同区间/样式组件（固定区间柱状 + 滚动 7 日折线）
        val dualViewId = actions.single(
            "atlas.createView",
            obj(
                "title" to "餐饮双视角看板",
                "components" to JSONArray()
                    .put(
                        obj(
                            "component" to "chart",
                            "title" to "固定区间柱状图",
                            "metricId" to mMeal,
                            "chart" to "bar",
                            "from" to fixedFrom,
                            "to" to fixedTo
                        )
                    )
                    .put(
                        obj(
                            "component" to "chart",
                            "title" to "最近7日实时趋势",
                            "metricId" to mMeal,
                            "chart" to "line",
                            "dateMode" to "CURRENT",
                            "days" to 7
                        )
                    )
            )
        ).getJSONObject("steps").getJSONObject("result").s("id")

        val dualAnalysis = store.conversationAnalysis(obj("objectId" to dualViewId)).getJSONObject("analysis")
        val dualCharts = dualAnalysis.getJSONArray("charts").objects()
        assertEquals("对话打开同指标双组件视图不得被去重成一张", 2, dualCharts.size)

        // 顶部图（index 0）：固定区间柱状图，只包含 25，不包含范围外 999 与近7日 15
        val topChart = dualCharts[0]
        assertEquals("固定区间柱状图", topChart.s("title"))
        assertEquals("bar", topChart.s("style"))
        assertEquals(fixedFrom, topChart.s("from"))
        assertEquals(fixedTo, topChart.s("to"))
        assertEquals(0, BigDecimal("25").compareTo(BigDecimal(topChart.s("value"))))

        // 第二图（index 1）：滚动 7 日折线图，只包含 15，不包含范围外 999 与固定区间 25
        val secondChart = dualCharts[1]
        assertEquals("最近7日实时趋势", secondChart.s("title"))
        assertEquals("line", secondChart.s("style"))
        assertEquals(today.minusDays(6).toString(), secondChart.s("from"))
        assertEquals(today.toString(), secondChart.s("to"))
        assertEquals(0, BigDecimal("15").compareTo(BigDecimal(secondChart.s("value"))))

        // 用户显式覆盖日期与样式语义仍然保留
        val overridden = store.conversationAnalysis(
            obj("objectId" to dualViewId, "from" to outsideDay, "to" to outsideDay, "chart" to "bar")
        ).getJSONObject("analysis").getJSONArray("charts").objects()
        assertEquals(2, overridden.size)
        assertEquals(outsideDay, overridden[0].s("from"))
        assertEquals("bar", overridden[1].s("style"))
        assertEquals(0, BigDecimal("999").compareTo(BigDecimal(overridden[0].s("value"))))

        // 无 viewId 普通分析仍然正常工作
        val plainAnalyze = store.conversationAnalysis(
            obj("metricId" to mMeal, "from" to fixedFrom, "to" to fixedTo)
        ).getJSONObject("analysis").getJSONArray("charts").objects()
        assertEquals(1, plainAnalyze.size)
        assertEquals(0, BigDecimal("25").compareTo(BigDecimal(plainAnalyze[0].s("value"))))

        // 2. 混合视图：账户占比合计 + 实时波动折线
        actions.single("atlas.record", obj("metricId" to mWechat, "value" to "1000", "date" to today.minusDays(2).toString()))
        actions.single("atlas.record", obj("metricId" to mWechat, "value" to "885", "date" to today.toString()))
        actions.single("atlas.record", obj("metricId" to mAlipay, "value" to "500", "date" to today.toString()))

        val mixedViewId = actions.single(
            "atlas.createView",
            obj(
                "title" to "资产与实时波动",
                "components" to JSONArray()
                    .put(
                        obj(
                            "component" to "chart",
                            "title" to "账户占比",
                            "metricIds" to JSONArray().put(mWechat).put(mAlipay),
                            "centerMetricId" to mTotal,
                            "chart" to "ring",
                            "dateMode" to "CURRENT",
                            "projection" to "ACCOUNT_BALANCE"
                        )
                    )
                    .put(
                        obj(
                            "component" to "chart",
                            "title" to "微信实时波动",
                            "metricId" to mWechat,
                            "chart" to "line",
                            "dateMode" to "CURRENT",
                            "days" to 7
                        )
                    )
            )
        ).getJSONObject("steps").getJSONObject("result").s("id")

        val mixedCharts = store.conversationAnalysis(obj("objectId" to mixedViewId))
            .getJSONObject("analysis").getJSONArray("charts").objects()
        assertEquals(2, mixedCharts.size)
        val compChart = mixedCharts[0]
        assertTrue(compChart.optBoolean("accountComposition"))
        assertEquals("ring", compChart.s("style"))
        assertEquals(0, BigDecimal("1385").compareTo(BigDecimal(compChart.s("value"))))
        assertEquals(2, compChart.getJSONArray("slices").length())

        val waveChart = mixedCharts[1]
        assertFalse(waveChart.optBoolean("accountComposition"))
        assertEquals("line", waveChart.s("style"))
        assertEquals(today.minusDays(6).toString(), waveChart.s("from"))
        assertEquals(today.toString(), waveChart.s("to"))
        assertEquals(2, waveChart.getJSONArray("points").length())

        // 3. 定点反例：账户环 + 睡眠折线（单位 小时），请求显式补 centerMetricId/projection 时，睡眠折线绝不能进 compositionChart
        val mSleep = createMetric(actions, "睡眠时长", "ALLOCATION", "小时", role = "sleep")
        actions.single("atlas.record", obj("metricId" to mSleep, "value" to "7.5", "date" to today.toString()))
        val sleepMixedViewId = actions.single(
            "atlas.createView",
            obj(
                "title" to "账户环与睡眠折线",
                "components" to JSONArray()
                    .put(
                        obj(
                            "component" to "chart",
                            "title" to "账户环",
                            "metricIds" to JSONArray().put(mWechat).put(mAlipay),
                            "chart" to "ring",
                            "dateMode" to "CURRENT",
                            "projection" to "ACCOUNT_BALANCE"
                        )
                    )
                    .put(
                        obj(
                            "component" to "chart",
                            "title" to "睡眠折线",
                            "metricId" to mSleep,
                            "chart" to "line",
                            "dateMode" to "CURRENT",
                            "days" to 7
                        )
                    )
            )
        ).getJSONObject("steps").getJSONObject("result").s("id")

        val sleepMixedWithOverride = store.conversationAnalysis(
            obj("objectId" to sleepMixedViewId, "centerMetricId" to mTotal, "projection" to "ACCOUNT_BALANCE")
        ).getJSONObject("analysis").getJSONArray("charts").objects()
        assertEquals(2, sleepMixedWithOverride.size)
        assertTrue(sleepMixedWithOverride[0].optBoolean("accountComposition"))
        assertEquals(mTotal, sleepMixedWithOverride[0].s("centerMetricId"))
        assertFalse("睡眠折线不得被请求级 centerMetricId/projection 拖入 compositionChart", sleepMixedWithOverride[1].optBoolean("accountComposition"))
        assertEquals("line", sleepMixedWithOverride[1].s("style"))
        assertEquals("小时", sleepMixedWithOverride[1].s("unit"))

        // 单 ID 数组与旧定义兼容：metricIds=[mWechat] 无 metricId 时按构成图，单 metricId 走普通趋势图
        val singleArrayViewId = actions.single(
            "atlas.createView",
            obj(
                "title" to "单ID数组兼容",
                "components" to JSONArray()
                    .put(obj("component" to "chart", "metricIds" to JSONArray().put(mWechat), "chart" to "ring", "dateMode" to "CURRENT"))
                    .put(obj("component" to "chart", "metricId" to mSleep, "chart" to "line"))
            )
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val singleArrayCharts = store.conversationAnalysis(obj("objectId" to singleArrayViewId))
            .getJSONObject("analysis").getJSONArray("charts").objects()
        assertEquals(2, singleArrayCharts.size)
        assertTrue(singleArrayCharts[0].optBoolean("accountComposition"))
        assertFalse(singleArrayCharts[1].optBoolean("accountComposition"))
    }

    @Test
    fun historicalLookupHandlesOldRecordsAndMultiPageQueriesWithoutFalseEmpty() = withTempStore { store, actions ->
        val today = LocalDate.now()
        val mWalk = createMetric(actions, "散步里程", "CHANGE", "公里")
        for (i in 1..35) {
            actions.single("atlas.record", obj("metricId" to mWalk, "value" to "1", "date" to today.minusDays((i % 20).toLong()).toString()))
        }

        // 超过单页 (30) 的分页验证
        val page1 = store.lookupRecords(obj("metricId" to mWalk, "limit" to 30, "offset" to 0))
        assertEquals(30, page1.getJSONArray("records").length())
        assertTrue(page1.optBoolean("hasMore"))
        assertEquals(30, page1.optInt("nextOffset"))

        val page2 = store.lookupRecords(obj("metricId" to mWalk, "limit" to 30, "offset" to 30))
        assertEquals(5, page2.getJSONArray("records").length())
        assertFalse(page2.optBoolean("hasMore"))

        // 旧记录（60 天前 > 29 天）historyFollowUp 不再被截断成近 30 天
        val mRun = createMetric(actions, "跑步里程", "CHANGE", "公里")
        val oldDay = today.minusDays(60).toString()
        actions.single("atlas.record", obj("metricId" to mRun, "value" to "5", "date" to oldDay))
        actions.single("atlas.record", obj("metricId" to mRun, "value" to "3", "date" to today.toString()))

        val followPlan = store.historyFollowUp("把前几天也算上看看", null, null, today)!!
        val followArgs = followPlan.getJSONArray("steps").getJSONObject(0).getJSONObject("args")
        assertEquals("atlas.analyze", followPlan.getJSONArray("steps").getJSONObject(0).s("actionId"))
        assertTrue("startDay 必须包含 60 天前的旧记录", followArgs.s("from") <= oldDay)

        // Planner：提问“我之前记过什么”不得跳过查库把近期对话当全部记录
        val planner = Planner(actions)
        val cfg = AiConfig("https://api.openai.com/v1/chat/completions", "test-key", "gpt-test")
        var turn = 0
        planner.chatTransport = { _, _, _ ->
            turn++
            when (turn) {
                // 第 1 次试图不查库直接基于近期对话回答
                1 -> obj("answer" to "你之前只记过昨天那条。").toString()
                // 被宿主拦下后查库
                2 -> obj("tools" to JSONArray().put(obj("actionId" to "atlas.query", "args" to obj("metricId" to "m2")))).toString()
                else -> obj("answer" to "已查询历史记录，共查到多条跑步记录（含 $oldDay 的 5 公里）。").toString()
            }
        }
        val ctx = obj("objects" to JSONArray(store.objects(all = true)))
        val res = runBlocking { planner.plan(cfg, "我之前记过什么", ctx) }
        assertTrue("未查库直接回答必须被拦截并重新触发工具查库", turn >= 3)
        assertTrue(res.s("answer").contains("已查询"))
    }

    @Test
    fun storedReadsRecalculateDifferentMetricsAfterEditAndUndo() = withTempStore { store, actions ->
        val day = LocalDate.now().toString()
        val weight = createMetric(actions, "体重", "SNAPSHOT", "kg", aggregate = "LAST_SNAPSHOT")
        val cups = createMetric(actions, "咖啡杯数", "CHANGE", "杯")
        fun record(metric: String, value: String): String =
            actions.single("atlas.record", obj("metricId" to metric, "value" to value, "date" to day))
                .getJSONObject("steps").getJSONObject("result").s("id")
        val weightId = record(weight, "65")
        val coffeeId = record(cups, "2")
        val query = actions.dispatch("atlas.query", obj("metricId" to weight, "from" to day, "to" to day))
        val total = actions.dispatch("atlas.aggregate", obj("metricId" to cups, "from" to day, "to" to day, "method" to "SUM"))
        fun latest(saved: JSONObject): JSONObject = LiveReadActions.replay(store, LiveReadActions.requestFor(saved)!!)!!
        actions.single("atlas.editRecord", obj("id" to weightId, "value" to "66"))
        actions.single("atlas.editRecord", obj("id" to coffeeId, "value" to "3"))
        assertEquals(0, latest(query).getJSONArray("records").getJSONObject(0).s("value").toBigDecimal().compareTo("66".toBigDecimal()))
        assertEquals(0, latest(total).s("value").toBigDecimal().compareTo("3".toBigDecimal()))
        actions.single("atlas.deleteRecord", obj("id" to weightId))
        assertEquals(0, latest(query).getJSONArray("records").length())
        store.undo()
        assertEquals(1, latest(query).getJSONArray("records").length())
        store.undo()
        assertEquals(0, latest(total).s("value").toBigDecimal().compareTo("2".toBigDecimal()))
        assertEquals(null, LiveReadActions.replay(store, obj("action" to "atlas.deleteRecord", "args" to obj("id" to coffeeId))))
    }

    @Test
    fun currentBalanceSnapshotFollowsLedgerEditDeleteAndUndo() = withTempStore { store, actions ->
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        val balance = createMetric(actions, "微信余额", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val expense = createMetric(actions, "餐饮", "CHANGE", "元", role = "expense")
        val syncedId = "auto-balance:$balance"
        actions.single("atlas.record", obj("metricId" to balance, "value" to "1000", "date" to yesterday.toString()))
        val spend = actions.single("atlas.record", obj("metricId" to expense, "value" to "15",
            "date" to today.toString(), "account" to "微信")).getJSONObject("steps").getJSONObject("result").s("id")

        fun checkBalance(expected: String) {
            assertEquals(expected, store.projectAccountMetric(balance).s("value"))
            assertEquals(expected, store.accountSummaries().single { it.s("accountKey") == balance }.s("computedBalance"))
            assertNull("派生余额禁止回写污染 atlas_facts", store.one("atlas_facts", syncedId))
            assertNull("派生事件禁止回写污染 atlas_events", store.one("atlas_events", syncedId))
            assertEquals(expected, store.aggregate(balance, today.toString(), today.toString()).s("value"))
            assertEquals("1000", store.projectAccountMetric(balance, yesterday.toString()).s("value"))
        }
        checkBalance("985")
        assertEquals("1000", store.projectAccountMetric(balance).s("anchorValue"))
        actions.single("atlas.editRecord", obj("id" to spend, "value" to "20"))
        checkBalance("980")
        actions.single("atlas.deleteRecord", obj("id" to spend))
        checkBalance("1000")
        store.undo()
        checkBalance("980")
        store.undo()
        checkBalance("985")
        store.undo(redo = true)
        checkBalance("980")
        checkBalance("980")
    }

    @Test
    fun balanceReceiptAndUiGroundBothPlannerAnswerAndSummarizationAcrossAnchorAndTransfer() = withTempStore { store, actions ->
        val today = LocalDate.now()
        val zone = ZoneId.systemDefault()
        val anchorInstant = today.atTime(18, 0).atZone(zone).toInstant()
        val beforeInstant = today.atTime(9, 0).atZone(zone).toInstant()
        val afterInstant = today.atTime(19, 0).atZone(zone).toInstant()

        val mWechatBal = createMetric(actions, "微信余额", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val mAlipayBal = createMetric(actions, "支付宝余额", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val mWechatLedger = createMetric(actions, "微信流水", "CHANGE", "元", role = "accountChange")
        val mAlipayLedger = createMetric(actions, "支付宝流水", "CHANGE", "元", role = "accountChange")
        val mExpense = createMetric(actions, "日常支出", "CHANGE", "元", role = "expense")

        // 锚点前地铁 6 元（09:00）
        actions.single("atlas.record", obj(
            "metricId" to mExpense, "value" to "6", "date" to today.toString(),
            "occurredAt" to beforeInstant.toString(), "zone" to zone.id, "account" to "微信", "recordTitle" to "地铁"
        ))
        // 18:00 实测余额（微信 1000 元、支付宝 500 元）
        actions.single("atlas.record", obj(
            "metricId" to mWechatBal, "value" to "1000", "date" to today.toString(),
            "occurredAt" to anchorInstant.toString(), "zone" to zone.id
        ))
        actions.single("atlas.record", obj(
            "metricId" to mAlipayBal, "value" to "500", "date" to today.toString(),
            "occurredAt" to anchorInstant.toString(), "zone" to zone.id
        ))
        // 锚点后咖啡 15 元（19:00）
        actions.single("atlas.record", obj(
            "metricId" to mExpense, "value" to "15", "date" to today.toString(),
            "occurredAt" to afterInstant.toString(), "zone" to zone.id, "account" to "微信", "recordTitle" to "咖啡"
        ))
        // 锚点后转账 100 元（微信 -> 支付宝）
        Thread.sleep(10)
        actions.single("finance.transfer", obj(
            "fromMetricId" to mWechatLedger, "toMetricId" to mAlipayLedger,
            "amount" to "100", "date" to today.toString()
        ))

        val balanceObj = actions.single("finance.balance", obj("account" to "微信"))
            .getJSONObject("steps").getJSONObject("result")
        assertEquals("1000", balanceObj.s("anchorValue"))
        assertEquals("-115", balanceObj.s("netDelta"))
        assertEquals("885", balanceObj.s("value"))
        val includedTitles = balanceObj.getJSONArray("includedChanges").objects().map { it.s("title") }
        assertEquals(2, includedTitles.size)
        assertEquals(setOf("咖啡", "转账"), includedTitles.toSet())

        val planner = Planner(actions)
        val cfg = AiConfig("https://api.openai.com/v1/chat/completions", "test-key", "gpt-test")

        // 出口 1：Planner 直接 answer 幻觉枚举“咖啡15、地铁6、转账100，共减少115” -> 必须被兜底修正为与卡一致的真实余额正文
        var step = 0
        planner.chatTransport = { _, _, _ ->
            step++
            if (step == 1) obj("tools" to JSONArray().put(obj("actionId" to "finance.balance", "args" to obj("account" to "微信")))).toString()
            else obj("answer" to "微信当前余额 885 元，扣除咖啡 15、地铁 6、转账 100，共减少 115 元。").toString()
        }
        val exit1Res = runBlocking { planner.plan(cfg, "微信现在多少了", obj("objects" to JSONArray(store.objects(all = true)))) }
        val exit1Answer = exit1Res.s("answer")
        assertTrue(exit1Answer.contains("885 元"))
        assertTrue(exit1Answer.contains("1000 元"))
        assertTrue(exit1Answer.contains("-115 元"))
        assertFalse("不得出现实测前地铁或错算121", exit1Answer.contains("地铁") || exit1Answer.contains("121"))

        // 出口 1 明细问法：只列举咖啡 -15 与转账 -100
        step = 0
        val exit1Detail = runBlocking { planner.plan(cfg, "微信现在多少了，明细有哪些", obj("objects" to JSONArray(store.objects(all = true)))) }
        assertTrue(exit1Detail.s("answer").contains("咖啡 -15 元"))
        assertTrue(exit1Detail.s("answer").contains("转账 -100 元"))
        assertFalse(exit1Detail.s("answer").contains("地铁"))

        // 出口 2：已提交步骤 summarization 幻觉枚举 -> 必须回退到同一余额卡事实
        planner.chatTransport = { _, _, _ ->
            obj("answer" to "微信余额 885 元（咖啡 15、地铁 6、转账 100，共减少 115 元）。").toString()
        }
        val executedRes = obj("status" to "DONE", "steps" to obj("s1" to balanceObj))
        val exit2Answer = runBlocking { planner.summarizeExecution(cfg, "微信现在多少了", executedRes) }
        assertTrue(exit2Answer.contains("885 元"))
        assertTrue(exit2Answer.contains("1000 元"))
        assertTrue(exit2Answer.contains("-115 元"))
        assertFalse(exit2Answer.contains("地铁"))

        // 回归：双账户 + 跨领域查询（“微信和支付宝现在多少、以前喝了几杯咖啡”）
        val mCoffee = createMetric(actions, "喝咖啡", "CHANGE", "杯")
        actions.single("atlas.record", obj("metricId" to mCoffee, "value" to "1", "date" to today.minusDays(5).toString()))
        actions.single("atlas.record", obj("metricId" to mCoffee, "value" to "1", "date" to today.minusDays(3).toString()))

        var dualTurn = 0
        planner.chatTransport = { _, _, _ ->
            dualTurn++
            if (dualTurn == 1) {
                obj("tools" to JSONArray()
                    .put(obj("actionId" to "finance.balance", "args" to obj("account" to "微信")))
                    .put(obj("actionId" to "finance.balance", "args" to obj("account" to "支付宝")))
                    .put(obj("actionId" to "atlas.query", "args" to obj("metricId" to mCoffee)))
                ).toString()
            } else {
                obj("answer" to "以前一共喝了 2 杯咖啡。微信余额 885 元（含地铁 6），支付宝 600 元。").toString()
            }
        }
        val dualCrossRes = runBlocking {
            planner.plan(cfg, "微信和支付宝现在多少、以前喝了几杯咖啡", obj("objects" to JSONArray(store.objects(all = true))))
        }
        val dualCrossAns = dualCrossRes.s("answer")
        assertTrue("跨领域 2 杯咖啡不得被吞掉", dualCrossAns.contains("2 杯咖啡"))
        assertTrue(dualCrossAns.contains("微信当前推算余额为 885 元"))
        assertTrue(dualCrossAns.contains("支付宝当前推算余额为 600 元"))
        assertFalse(dualCrossAns.contains("地铁"))

        // 回归：混合写后查 summarization（记一条 + 查微信余额）
        val writeReceipt = obj("id" to "r-new", "metricId" to mExpense, "metricTitle" to "日常支出", "recordTitle" to "晚饭", "displayValue" to "-20 元", "fields" to obj("account" to "微信"))
        planner.chatTransport = { _, _, _ ->
            obj("answer" to "已记入晚饭支出 20 元（微信）。").toString()
        }
        val mixedWriteSummary = runBlocking {
            planner.summarizeExecution(cfg, "晚饭花20，微信还剩多少", obj("status" to "DONE", "steps" to obj("s1" to writeReceipt, "s2" to balanceObj)))
        }
        assertTrue(mixedWriteSummary.contains("已记入晚饭支出 20 元"))
        assertTrue(mixedWriteSummary.contains("微信当前推算余额为 885 元"))

        // 点 3：accountSummaries 不携带多余逐笔明细；超过 30 笔时 includedChanges 保持上限 30 且准确标记 truncated
        val summaries = store.accountSummaries()
        assertTrue(summaries.isNotEmpty())
        assertTrue(summaries.none { it.has("includedChanges") })
        for (i in 1..35) {
            actions.single("atlas.record", obj(
                "metricId" to mExpense, "value" to "1", "date" to today.plusDays(1).toString(),
                "account" to "微信", "recordTitle" to "流水$i"
            ))
        }
        val boundedBal = actions.single("finance.balance", obj("account" to "微信", "asOf" to today.plusDays(1).toString()))
            .getJSONObject("steps").getJSONObject("result")
        assertEquals(30, boundedBal.getJSONArray("includedChanges").length())
        assertEquals(37, boundedBal.optInt("includedChangeCount"))
        assertTrue(boundedBal.optBoolean("includedChangesTruncated"))

        // UI 以实时余额卡展示事实，历史模型正文不再重复旧数字。
        val uiPayload = exit1Res.copyJson().put("answer", exit1Answer)
        composeRule.setContent {
            ExecutionResults(
                result = uiPayload,
                objects = store.objects(all = true),
                onOpen = {},
                onFact = {},
                store = store
            )
        }
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("885 元").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText("微信 · 当前余额").assertIsDisplayed()
        composeRule.onNodeWithText("885 元").assertIsDisplayed()
        composeRule.onNodeWithText(exit1Answer).assertDoesNotExist()
    }
}
