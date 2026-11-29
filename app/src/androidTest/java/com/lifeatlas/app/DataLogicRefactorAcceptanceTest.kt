package com.lifeatlas.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.StringReader
import java.io.StringWriter
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 重构后全应用数据逻辑跨入口核心验收测试：
 * 1. 财务与资产组一致性（三账户 + 旧手工总资产对照 + 改写/改归属/转账/改名/撤销重做 + 同名双账户 + 冲突检测 + UI 实测）；
 * 2. 非财务领域跨入口闭环（睡眠与跨午夜活动单事实切分 + 体重真零与空值 + 多维活动/自定义字段 + 单删/整删与回执更新）；
 * 3. 旧库原地升级、备份恢复切库无残留、事务失败回滚与 datasetEpoch 并发防过期。
 */
@RunWith(AndroidJUnit4::class)
class DataLogicRefactorAcceptanceTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val syncTablesToReset = listOf(
        "atlas_aggregates", "atlas_revisions",
        "atlas_activity_definitions", "atlas_fields", "atlas_facts", "atlas_events",
        "atlas_layout", "atlas_timers", "atlas_reminders", "atlas_workflows",
        "atlas_relations", "atlas_versions", "atlas_objects", "atlas_preferences", "atlas_operations"
    )

    private fun withTempStore(block: (AtlasStore, Actions) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "lifeatlas-acc-${uid()}.db"
        val store = AtlasStore(context, dbName)
        try {
            block(store, Actions(store))
        } finally {
            store.close()
            context.deleteDatabase(dbName)
        }
    }

    private fun resetMainStore(vm: AtlasModel, block: () -> Unit) {
        runBlocking {
            vm.work("Acceptance_Reset") {
                val res = vm.store.transact("Acceptance_Reset", "reset_${System.currentTimeMillis()}") {
                    vm.store.writableDatabase.execSQL("PRAGMA defer_foreign_keys=ON")
                    syncTablesToReset.forEach { tbl -> vm.store.writableDatabase.delete(tbl, null, null) }
                    block()
                    AtlasMigration.runV10Maintenance(vm.store.writableDatabase)
                    obj("ok" to true)
                }
                res
            }.join()
            vm.refresh().join()
        }
        rule.waitForIdle()
    }

    @Test
    fun acceptance1_financeAndAssetGroupEndToEndConsistency() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        val tsToday = "${today}T01:00:00Z"
        val tsYest = "${yesterday}T01:00:00Z"
        val zone = "Asia/Shanghai"

        resetMainStore(vm) {
            fun mkMetric(id: String, title: String, kind: String, role: String) {
                vm.store.put("atlas_objects", obj(
                    "id" to id, "parent_id" to null, "type" to "METRIC", "title" to title,
                    "config" to obj("kind" to kind, "unit" to "元", "role" to role).toString(),
                    "revision" to 1, "archived" to 0, "created_at" to tsYest, "updated_at" to tsYest
                ))
            }
            mkMetric("m_wx", "微信", "SNAPSHOT", "balance")
            mkMetric("m_bank", "银行卡", "SNAPSHOT", "balance")
            mkMetric("m_ali", "支付宝", "SNAPSHOT", "balance")
            mkMetric("m_total", "总资产", "SNAPSHOT", "balance")
            mkMetric("m_food", "餐饮支出", "CHANGE", "expense")

            fun mkFact(eid: String, fid: String, mid: String, valStr: String, day: String, occ: String) {
                vm.store.put("atlas_events", obj(
                    "id" to eid, "raw_input" to "init", "source" to "manual",
                    "created_at" to occ, "updated_at" to occ, "zone" to zone,
                    "local_date" to day, "occurred_at" to occ, "precision" to "INSTANT", "deleted" to 0
                ))
                vm.store.put("atlas_facts", obj(
                    "id" to fid, "event_id" to eid, "metric_id" to mid, "kind" to "SNAPSHOT",
                    "value" to valStr, "local_date" to day, "occurred_at" to occ,
                    "precision" to "INSTANT", "zone" to zone, "fields_json" to "{}",
                    "deleted" to 0, "revision" to 1, "created_at" to occ, "updated_at" to occ
                ))
            }
            // 昨日三账户合计 = 5000
            mkFact("e_wx1", "f_wx1", "m_wx", "1000", yesterday.toString(), tsYest)
            mkFact("e_bk1", "f_bk1", "m_bank", "1500", yesterday.toString(), tsYest)
            mkFact("e_al1", "f_al1", "m_ali", "2500", yesterday.toString(), tsYest)
            // 今日三账户合计 = 6000
            mkFact("e_bk2", "f_bk2", "m_bank", "2000", today.toString(), tsToday)
            mkFact("e_al2", "f_al2", "m_ali", "3000", today.toString(), tsToday)
            // 旧手工总资产 9999（必须保持为对照参考，绝不覆盖实算 6000）
            mkFact("e_tot", "f_tot", "m_total", "9999", yesterday.toString(), tsYest)
        }

        // 1) 校验全应用读数同源为 6000，分账户不含总资产，fact/event 零 auto-balance: 污染
        val summaries = vm.store.accountSummaries(today.toString())
        assertEquals("分账户应只有 3 个（不含总资产载体）", 3, summaries.size)
        assertTrue(summaries.none { it.s("accountKey") == "m_total" || it.s("name") == "总资产" })

        val groups = vm.store.assetGroupSummaries(today.toString())
        assertEquals(1, groups.size)
        val g0 = groups.single()
        assertEquals(ReadStatus.OK.wire, g0.s("status"))
        assertEquals(0, g0.s("value").toBigDecimal().compareTo("6000".toBigDecimal()))
        val ind = g0.optJSONObject("independentMeasurement")
        assertNotNull(ind)
        assertEquals(0, ind!!.s("value").toBigDecimal().compareTo("9999".toBigDecimal()))

        assertEquals(0, vm.store.projectAccountMetric("m_total", today.toString()).s("value").toBigDecimal().compareTo("6000".toBigDecimal()))
        assertEquals(0, vm.store.aggregate("m_total", yesterday.toString(), today.toString()).s("value").toBigDecimal().compareTo("6000".toBigDecimal()))
        val chart = vm.store.compositionChart(listOf("m_wx", "m_bank", "m_ali"), "m_total", AnalysisWindow(today, today), 2)
        assertEquals(0, chart.s("value").toBigDecimal().compareTo("6000".toBigDecimal()))

        // AS_OF 昨日历史时点 = 5000
        assertEquals(0, vm.store.evaluateAssetGroup(asOf = yesterday.toString()).s("value").toBigDecimal().compareTo("5000".toBigDecimal()))
        assertTrue(vm.store.query("SELECT id FROM atlas_facts WHERE id LIKE 'auto-balance:%'").isEmpty())
        assertTrue(vm.store.query("SELECT id FROM atlas_events WHERE id LIKE 'auto-balance:%'").isEmpty())
        assertEquals(0, vm.store.projectAccountMetric("m_bank").s("value").toBigDecimal().compareTo("2000".toBigDecimal()))

        // 2) 记支出 -> 改金额 -> 改归属 -> 组内转账 -> 改名 -> 撤销与重做
        val spendStep = vm.actions.single("atlas.record", obj(
            "metricId" to "m_food", "value" to "100", "date" to today.toString(),
            "occurredAt" to "${today}T02:00:00Z", "zone" to zone, "account" to "微信"
        )).getJSONObject("steps").getJSONObject("result")
        val spendId = spendStep.s("id")
        assertEquals(0, vm.store.projectAccountMetric("m_wx").s("value").toBigDecimal().compareTo("900".toBigDecimal()))
        assertEquals(0, vm.store.evaluateAssetGroup().s("value").toBigDecimal().compareTo("5900".toBigDecimal()))

        vm.actions.single("atlas.editRecord", obj("id" to spendId, "value" to "200"))
        assertEquals(0, vm.store.projectAccountMetric("m_wx").s("value").toBigDecimal().compareTo("800".toBigDecimal()))
        assertEquals(0, vm.store.evaluateAssetGroup().s("value").toBigDecimal().compareTo("5800".toBigDecimal()))

        vm.actions.single("atlas.editRecord", obj("id" to spendId, "account" to "支付宝"))
        assertEquals(0, vm.store.projectAccountMetric("m_wx").s("value").toBigDecimal().compareTo("1000".toBigDecimal()))
        assertEquals(0, vm.store.projectAccountMetric("m_ali").s("value").toBigDecimal().compareTo("2800".toBigDecimal()))
        assertEquals(0, vm.store.evaluateAssetGroup().s("value").toBigDecimal().compareTo("5800".toBigDecimal()))

        vm.actions.single("finance.transfer", obj(
            "fromAccount" to "支付宝", "toAccount" to "银行卡",
            "amount" to "500", "date" to today.toString(), "occurredAt" to "${today}T03:00:00Z", "zone" to zone
        ))
        assertEquals(0, vm.store.projectAccountMetric("m_ali").s("value").toBigDecimal().compareTo("2300".toBigDecimal()))
        assertEquals(0, vm.store.projectAccountMetric("m_bank").s("value").toBigDecimal().compareTo("2500".toBigDecimal()))
        assertEquals(0, vm.store.evaluateAssetGroup().s("value").toBigDecimal().compareTo("5800".toBigDecimal()))

        // 改名后关系由 ID 维持，数值完全不变
        vm.actions.single("atlas.updateObject", obj("id" to "m_bank", "title" to "主力银行卡"))
        assertEquals(0, vm.store.projectAccountMetric("m_bank").s("value").toBigDecimal().compareTo("2500".toBigDecimal()))
        assertEquals(0, vm.store.evaluateAssetGroup().s("value").toBigDecimal().compareTo("5800".toBigDecimal()))

        // Undo 改名与转账并 Redo 回 5800
        vm.store.undo()
        assertEquals("银行卡", vm.store.one("atlas_objects", "m_bank")?.s("title"))
        vm.store.undo()
        assertEquals(0, vm.store.projectAccountMetric("m_ali").s("value").toBigDecimal().compareTo("2800".toBigDecimal()))
        assertEquals(0, vm.store.projectAccountMetric("m_bank").s("value").toBigDecimal().compareTo("2000".toBigDecimal()))
        vm.store.undo(redo = true)
        assertEquals(0, vm.store.projectAccountMetric("m_ali").s("value").toBigDecimal().compareTo("2300".toBigDecimal()))
        assertEquals(0, vm.store.projectAccountMetric("m_bank").s("value").toBigDecimal().compareTo("2500".toBigDecimal()))
        assertEquals(0, vm.store.evaluateAssetGroup().s("value").toBigDecimal().compareTo("5800".toBigDecimal()))

        runBlocking { vm.refresh().join() }
        rule.waitForIdle()

        // 3) 概览与构成详情共用同一总额，旧的手工合计留在记录层。
        rule.onNodeWithTag("tab-analytics").performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithText("5800.00", substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onAllNodesWithText("总资产", substring = true).onFirst().assertIsDisplayed()
        rule.onAllNodesWithText("5800.00", substring = true).onFirst().performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithText("编辑构成").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("5800.00 元").assertIsDisplayed()
        rule.onNodeWithText("9999", substring = true).assertDoesNotExist()
        rule.onNodeWithText("编辑构成").performClick()
        rule.onNode(hasText("支付宝") and hasAnyAncestor(isDialog())).performClick()
        rule.onNode(hasText("保存") and hasAnyAncestor(isDialog())).performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithText("3500.00 元").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("3500", vm.store.evaluateAssetGroup().s("value"))
        runBlocking { vm.undo().join() }
        rule.waitUntil(10000) { rule.onAllNodesWithText("5800.00 元").fetchSemanticsNodes().isNotEmpty() }

        // 4) 独立临时库校验：同名双卡区分 + 多总资产冲突绝不强合 + 高精度 -88.0002 不崩
        withTempStore { store, actions ->
            val sp1 = actions.single("atlas.createObject", obj("type" to "FOLDER", "title" to "日常")).getJSONObject("steps").getJSONObject("result").s("id")
            val sp2 = actions.single("atlas.createObject", obj("type" to "FOLDER", "title" to "旅行")).getJSONObject("steps").getJSONObject("result").s("id")
            val card1 = actions.single("atlas.createObject", obj("type" to "METRIC", "parentId" to sp1, "title" to "储蓄卡",
                "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance"))).getJSONObject("steps").getJSONObject("result").s("id")
            val card2 = actions.single("atlas.createObject", obj("type" to "METRIC", "parentId" to sp2, "title" to "储蓄卡",
                "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance"))).getJSONObject("steps").getJSONObject("result").s("id")
            val card1Chg = actions.single("atlas.createObject", obj("type" to "METRIC", "parentId" to sp1, "title" to "储蓄卡流水",
                "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "accountChange"))).getJSONObject("steps").getJSONObject("result").s("id")
            actions.single("atlas.linkAccountLedger", obj("snapshotMetricId" to card1, "ledgerMetricId" to card1Chg))
            actions.single("atlas.record", obj("metricId" to card1, "value" to "1000", "date" to yesterday.toString()))
            actions.single("atlas.record", obj("metricId" to card2, "value" to "2500", "date" to yesterday.toString()))
            // 插入 -88.0002 精确小数记录，确保读算与投影绝不触发 UNNECESSARY ArithmeticException 闪退
            actions.single("atlas.record", obj("metricId" to card1Chg, "value" to "-88.0002", "date" to today.toString()))

            val dupSummaries = store.accountSummaries(today.toString())
            assertEquals(2, dupSummaries.size)
            assertTrue(dupSummaries.any { it.s("displayName").contains("日常") && it.s("displayName").contains("储蓄卡") })
            assertTrue(dupSummaries.any { it.s("displayName").contains("旅行") && it.s("displayName").contains("储蓄卡") })
            val card1Proj = store.projectAccountMetric(card1, today.toString())
            assertEquals(0, card1Proj.s("value").toBigDecimal().compareTo("911.9998".toBigDecimal()))

            // 两个互斥候选总资产指标存在时，不得强行任选一个
            actions.single("atlas.createObject", obj("type" to "METRIC", "title" to "总资产",
                "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance")))
            actions.single("atlas.createObject", obj("type" to "METRIC", "title" to "资产总计",
                "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance")))
            val conflictEval = store.evaluateAssetGroup(asOf = today.toString())
            assertEquals(ReadStatus.AMBIGUOUS.wire, conflictEval.s("status"))
            assertTrue(conflictEval.isNull("value"))
        }
    }

    @Test
    fun acceptance2_nonFinanceSleepTimeHealthCustomFieldsAndReceipts() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val zoneId = ZoneId.systemDefault()
        val day1 = LocalDate.now().minusDays(2)
        val day2 = LocalDate.now().minusDays(1)
        resetMainStore(vm) {}

        // --- 闭环 A：睡眠与跨午夜普通活动 ---
        val studyId = vm.actions.single("atlas.createObject", obj(
            "type" to "METRIC", "title" to "学习",
            "config" to obj("kind" to "ALLOCATION", "unit" to "小时", "aggregate" to "UNION_DURATION")
        )).getJSONObject("steps").getJSONObject("result").s("id")
        val sleepId = vm.actions.single("atlas.createObject", obj(
            "type" to "METRIC", "title" to "睡眠",
            "config" to obj("kind" to "ALLOCATION", "unit" to "小时", "role" to "sleep", "aggregate" to "SUM")
        )).getJSONObject("steps").getJSONObject("result").s("id")

        // 模拟跨午夜计时停止（time.stop 必须只保留单条 ALLOCATION 完整区间，不得物理拆多条）
        val sStart = day1.atTime(23, 0).atZone(zoneId).toInstant()
        val sEnd = day2.atTime(1, 30).atZone(zoneId).toInstant()
        vm.store.transact("SeedTimer", "seed_timer_${uid()}") {
            vm.store.put("atlas_timers", obj(
                "id" to "timer_cross", "metric_id" to studyId, "state" to "PAUSED",
                "periods" to JSONArray().put(obj("start" to sStart.toString(), "end" to sEnd.toString())).toString(),
                "running_at" to JSONObject.NULL, "zone" to zoneId.id, "created_at" to sStart.toString(),
                "elapsed_start" to JSONObject.NULL, "reminder_minutes" to 0, "boot_count" to 0
            ))
            obj("ok" to true)
        }
        vm.actions.single("time.stop", obj("timerId" to "timer_cross"))
        val studyFacts = vm.store.query("SELECT * FROM atlas_facts WHERE metric_id=? AND deleted=0", arrayOf(studyId))
        assertEquals("跨午夜普通活动结束计时必须保留单条事实记录", 1, studyFacts.size)
        assertEquals(sStart.toString(), studyFacts.single().s("start_at"))
        assertEquals(sEnd.toString(), studyFacts.single().s("end_at"))

        // 读侧自然日切分：day1 占 1 小时、day2 占 1.5 小时，两日合占 150 分钟
        val studySeries = vm.store.dailySeries(studyId, day1.toString(), day2.toString())
        assertEquals(0, studySeries.first { it.s("date") == day1.toString() }.s("value").toBigDecimal().compareTo("1".toBigDecimal()))
        assertEquals(0, studySeries.first { it.s("date") == day2.toString() }.s("value").toBigDecimal().compareTo("1.5".toBigDecimal()))
        val timeCompDay1 = vm.store.timeComposition(day1, day1, zoneId)
        assertEquals(0, timeCompDay1.timed["学习"]!!.compareTo("3600".toBigDecimal()))
        val occTotal = vm.store.occupancy(obj("metricIds" to JSONArray(listOf(studyId)), "from" to day1.toString(), "to" to day2.toString()))
        assertEquals(0, occTotal.s("minutes").toBigDecimal().compareTo("150".toBigDecimal()))

        // 跨夜睡眠 23:30-07:00 记作入睡日 day1（净睡 7 小时不按午夜切分）
        val slpStart = day1.atTime(23, 30).atZone(zoneId).toInstant()
        val slpEnd = day2.atTime(7, 0).atZone(zoneId).toInstant()
        val slpFactId = vm.actions.single("atlas.record", obj(
            "metricId" to sleepId, "date" to day1.toString(),
            "startAt" to slpStart.toString(), "endAt" to slpEnd.toString(),
            "value" to "7", "unit" to "小时", "zone" to zoneId.id, "allowDurationMismatch" to true
        )).getJSONObject("steps").getJSONObject("result").s("id")
        assertEquals(0, vm.store.aggregate(sleepId, day1.toString(), day1.toString()).s("value").toBigDecimal().compareTo("7".toBigDecimal()))
        assertNull(vm.store.aggregate(sleepId, day2.toString(), day2.toString()).opt("value")?.takeIf { it != JSONObject.NULL })

        // 更正一次跨夜睡眠净时长 -> 全分析、日统计同步刷新
        vm.actions.single("atlas.editRecord", obj("id" to slpFactId, "value" to "7.5", "allowDurationMismatch" to true))
        assertEquals(0, vm.store.aggregate(sleepId, day1.toString(), day2.toString(), "MEAN").s("value").toBigDecimal().compareTo("7.5".toBigDecimal()))
        val studyIdFact = studyFacts.single().s("id")
        vm.actions.single("atlas.editRecord", obj("id" to studyIdFact, "endAt" to day2.atTime(2, 0).atZone(zoneId).toInstant().toString()))
        val studySeriesUpdated = vm.store.dailySeries(studyId, day1.toString(), day2.toString())
        assertEquals(0, studySeriesUpdated.first { it.s("date") == day2.toString() }.s("value").toBigDecimal().compareTo("2".toBigDecimal()))

        // --- 闭环 B：健康/体重（真零 vs 缺失）+ 多维自定义字段 + 同事件部分删与回执 ---
        val habitMetric = vm.actions.single("atlas.createObject", obj(
            "type" to "METRIC", "title" to "专注积分",
            "config" to obj("kind" to "CHANGE", "unit" to "分", "aggregate" to "MEAN")
        )).getJSONObject("steps").getJSONObject("result").s("id")
        val distMetric = vm.actions.single("atlas.createObject", obj(
            "type" to "METRIC", "title" to "跑步距离",
            "config" to obj(
                "kind" to "CHANGE", "unit" to "km", "aggregate" to "SUM",
                "fields" to JSONArray().put(obj("id" to "pace", "title" to "配速", "type" to "text"))
            )
        )).getJSONObject("steps").getJSONObject("result").s("id")
        val weightMetric = vm.actions.single("atlas.createObject", obj(
            "type" to "METRIC", "title" to "体重",
            "config" to obj("kind" to "SNAPSHOT", "unit" to "kg", "aggregate" to "MEAN")
        )).getJSONObject("steps").getJSONObject("result").s("id")

        // 真零计入样本，null 不计入分子或分母（与 "10" 均值 = 5，而非 (0+10+0)/3）
        vm.actions.single("atlas.record", obj("metricId" to habitMetric, "value" to "0", "date" to day1.toString()))
        vm.actions.single("atlas.record", obj("metricId" to habitMetric, "value" to "10", "date" to day2.toString()))
        vm.actions.single("atlas.record", obj("metricId" to habitMetric, "date" to day2.toString(), "allowIncomplete" to true))
        val habitMean = vm.store.aggregate(habitMetric, day1.toString(), day2.toString(), "MEAN")
        assertEquals(0, habitMean.s("value").toBigDecimal().compareTo("5".toBigDecimal()))
        assertEquals(2L, habitMean.optLong("count"))
        assertEquals(1L, habitMean.optLong("missingCount"))

        // 同事件记录跑步距离 + 体重，单删体重不影响同事件跑步与配速自定义字段
        val evtId = vm.actions.single("atlas.createEvent", obj("text" to "夜跑并称重", "date" to day2.toString()))
            .getJSONObject("steps").getJSONObject("result").s("id")
        val runFactId = vm.actions.single("atlas.record", obj(
            "metricId" to distMetric, "eventId" to evtId, "value" to "5", "date" to day2.toString(),
            "fields" to obj("pace" to "5'30\"")
        )).getJSONObject("steps").getJSONObject("result").s("id")
        val weightFactId = vm.actions.single("atlas.record", obj(
            "metricId" to weightMetric, "eventId" to evtId, "value" to "65", "date" to day2.toString()
        )).getJSONObject("steps").getJSONObject("result").s("id")

        vm.actions.single("atlas.editRecord", obj("id" to runFactId, "value" to "6", "fields" to obj("pace" to "5'15\"")))
        vm.actions.single("atlas.deleteRecord", obj("id" to weightFactId))
        val liveRunQuery = LiveReadActions.replay(vm.store, obj("action" to "atlas.query", "args" to obj("metricId" to distMetric)))!!
        val runRows = liveRunQuery.getJSONArray("records").objects()
        assertEquals(1, runRows.size)
        assertEquals(0, runRows.single().s("value").toBigDecimal().compareTo("6".toBigDecimal()))
        assertEquals("5'15\"", JSONObject(runRows.single().s("fields_json")).s("pace"))
        assertNull(vm.store.aggregate(weightMetric, day2.toString(), day2.toString()).opt("value")?.takeIf { it != JSONObject.NULL })

        // 撤销后恢复体重，整删事件全隔离清理，再撤销全部还原
        vm.store.undo()
        assertEquals(0, vm.store.aggregate(weightMetric, day2.toString(), day2.toString()).s("value").toBigDecimal().compareTo("65".toBigDecimal()))
        vm.actions.single("atlas.deleteEvent", obj("id" to evtId, "scope" to "wholeEvent"))
        assertEquals(0L, vm.store.aggregate(distMetric, day2.toString(), day2.toString()).optLong("recordCount"))
        vm.store.undo()
        assertEquals(1L, vm.store.aggregate(distMetric, day2.toString(), day2.toString()).optLong("recordCount"))
    }

    @Test
    fun acceptance3_legacyMigrationBackupRestoreRollbackAndEpochGuard() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val today = LocalDate.now().toString()

        // 1) 独立老格式数据升级（含 auto-balance: 废行 + _accountAutoLeg 折叠 + 单个总资产升格）
        withTempStore { store, _ ->
            val db = store.writableDatabase
            store.transact("SeedLegacyV9", "seed_v9_${uid()}") {
                store.put("atlas_objects", obj(
                    "id" to "old_wx", "type" to "METRIC", "title" to "微信",
                    "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance").toString(),
                    "revision" to 1, "archived" to 0, "created_at" to "${today}T00:00:00Z", "updated_at" to "${today}T00:00:00Z"
                ))
                store.put("atlas_objects", obj(
                    "id" to "old_wx_chg", "type" to "METRIC", "title" to "微信流水",
                    "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "accountChange").toString(),
                    "revision" to 1, "archived" to 0, "created_at" to "${today}T00:00:00Z", "updated_at" to "${today}T00:00:00Z"
                ))
                store.put("atlas_objects", obj(
                    "id" to "old_food", "type" to "METRIC", "title" to "餐饮",
                    "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense").toString(),
                    "revision" to 1, "archived" to 0, "created_at" to "${today}T00:00:00Z", "updated_at" to "${today}T00:00:00Z"
                ))
                store.put("atlas_objects", obj(
                    "id" to "old_tot", "type" to "METRIC", "title" to "总资产",
                    "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance").toString(),
                    "revision" to 1, "archived" to 0, "created_at" to "${today}T00:00:00Z", "updated_at" to "${today}T00:00:00Z"
                ))
                store.put("atlas_events", obj(
                    "id" to "auto-balance:old_wx", "raw_input" to "derived", "source" to "auto",
                    "created_at" to "${today}T01:00:00Z", "updated_at" to "${today}T01:00:00Z", "zone" to "Asia/Shanghai", "deleted" to 0
                ))
                store.put("atlas_facts", obj(
                    "id" to "auto-balance:old_wx", "event_id" to "auto-balance:old_wx", "metric_id" to "old_wx",
                    "kind" to "SNAPSHOT", "value" to "888", "local_date" to today, "precision" to "DATE",
                    "zone" to "Asia/Shanghai", "fields_json" to "{}", "deleted" to 0, "revision" to 1,
                    "created_at" to "${today}T01:00:00Z", "updated_at" to "${today}T01:00:00Z"
                ))
                store.put("atlas_events", obj(
                    "id" to "e_legacy", "raw_input" to "legacy exp", "source" to "manual",
                    "created_at" to "${today}T02:00:00Z", "updated_at" to "${today}T02:00:00Z", "zone" to "Asia/Shanghai", "deleted" to 0
                ))
                store.put("atlas_facts", obj(
                    "id" to "f_cat_legacy", "event_id" to "e_legacy", "metric_id" to "old_food", "kind" to "CHANGE",
                    "value" to "-88", "local_date" to today, "precision" to "DATE", "zone" to "Asia/Shanghai",
                    "fields_json" to obj("_accountMetricId" to "old_wx_chg", "account" to "微信").toString(),
                    "deleted" to 0, "revision" to 1, "created_at" to "${today}T02:00:00Z", "updated_at" to "${today}T02:00:00Z"
                ))
                store.put("atlas_facts", obj(
                    "id" to "f_leg_legacy", "event_id" to "e_legacy", "metric_id" to "old_wx_chg", "kind" to "CHANGE",
                    "value" to "-88.00", "local_date" to today, "precision" to "DATE", "zone" to "Asia/Shanghai",
                    "fields_json" to obj("_accountAutoLeg" to true, "_linkedCategoryRecordId" to "f_cat_legacy").toString(),
                    "deleted" to 0, "revision" to 1, "created_at" to "${today}T02:00:00Z", "updated_at" to "${today}T02:00:00Z"
                ))
                store.put("atlas_events", obj(
                    "id" to "e_legacy_anchor", "raw_input" to "anchor", "source" to "manual",
                    "created_at" to "${today}T00:30:00Z", "updated_at" to "${today}T00:30:00Z", "zone" to "Asia/Shanghai", "deleted" to 0
                ))
                store.put("atlas_facts", obj(
                    "id" to "f_anchor_legacy", "event_id" to "e_legacy_anchor", "metric_id" to "old_wx", "kind" to "SNAPSHOT",
                    "value" to "1000", "local_date" to LocalDate.now().minusDays(1).toString(), "precision" to "DATE",
                    "zone" to "Asia/Shanghai", "fields_json" to "{}",
                    "deleted" to 0, "revision" to 1, "created_at" to "${today}T00:30:00Z", "updated_at" to "${today}T00:30:00Z"
                ))
                obj("ok" to true)
            }
            AtlasMigration.runV10Maintenance(db)
            assertNull("auto-balance 必须从 facts 清理", store.one("atlas_facts", "auto-balance:old_wx"))
            assertNull("auto-balance 必须从 events 清理", store.one("atlas_events", "auto-balance:old_wx"))
            val foldField = store.one("atlas_fields", "f_leg_legacy:_autoLegFolded")
            assertEquals("exact", foldField?.s("value"))
            assertTrue("主记录 f_cat_legacy 必须完好保存", store.one("atlas_facts", "f_cat_legacy") != null)
            assertEquals(0, store.projectAccountMetric("old_wx", today).s("value").toBigDecimal().compareTo("912".toBigDecimal()))
            assertTrue("单对关系必须自动写入 ACCOUNT_LEDGER", store.query("SELECT id FROM atlas_relations WHERE kind=? AND from_id='old_wx' AND to_id='old_wx_chg'", arrayOf(DataLogicContracts.REL_ACCOUNT_LEDGER)).isNotEmpty())
        }

        // 2) 跨库 JSONL 导出/恢复后不重启 UI 必须清掉旧指标界面，绝不出现半截残留
        val a2Dump = StringWriter()
        withTempStore { storeA2, actionsA2 ->
            val a2Metric = actionsA2.single("atlas.createObject", obj(
                "type" to "METRIC", "title" to "新库专属现金",
                "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance")
            )).getJSONObject("steps").getJSONObject("result").s("id")
            actionsA2.single("atlas.record", obj("metricId" to a2Metric, "value" to "777", "date" to today))
            storeA2.export(a2Dump)
        }
        resetMainStore(vm) {
            vm.store.put("atlas_objects", obj(
                "id" to "a1_bank", "type" to "METRIC", "title" to "旧库专属银行卡",
                "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance").toString(),
                "revision" to 1, "archived" to 0, "created_at" to "${today}T00:00:00Z", "updated_at" to "${today}T00:00:00Z"
            ))
            vm.store.put("atlas_events", obj(
                "id" to "a1_ev", "raw_input" to "a1", "source" to "manual",
                "created_at" to "${today}T01:00:00Z", "updated_at" to "${today}T01:00:00Z", "zone" to "Asia/Shanghai", "deleted" to 0
            ))
            vm.store.put("atlas_facts", obj(
                "id" to "a1_f", "event_id" to "a1_ev", "metric_id" to "a1_bank", "kind" to "SNAPSHOT",
                "value" to "2000", "local_date" to today, "precision" to "DATE", "zone" to "Asia/Shanghai",
                "fields_json" to "{}", "deleted" to 0, "revision" to 1,
                "created_at" to "${today}T01:00:00Z", "updated_at" to "${today}T01:00:00Z"
            ))
        }
        rule.onNodeWithTag("tab-analytics").performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithText("旧库专属银行卡", substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onAllNodesWithText("旧库专属银行卡", substring = true).onFirst().performClick()
        rule.waitForIdle()

        // 模拟不重启从恢复点 / 备份文件覆盖恢复 A2
        val recFile = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "before-test-${System.currentTimeMillis()}.jsonl")
        try {
            recFile.writeText(a2Dump.toString())
            vm.restoreRecovery(recFile.name).let { runBlocking { it.join() } }
        } finally {
            recFile.delete()
        }
        rule.waitUntil(10000) { rule.onAllNodesWithText("新库专属现金", substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onAllNodesWithText("旧库专属银行卡", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("2000.00", substring = true).assertCountEquals(0)

        // 3) 事务中途失败全回滚（facts 与 epoch 不变）
        val beforeEpoch = vm.store.currentEpoch()
        val beforeCount = vm.store.query("SELECT COUNT(*) c FROM atlas_facts WHERE deleted=0").single().optInt("c")
        val failed = runCatching {
            vm.store.transact("AbortTx", "abort_${uid()}") {
                vm.store.put("atlas_events", obj(
                    "id" to "abort_ev", "raw_input" to "abort", "source" to "manual",
                    "created_at" to "${today}T03:00:00Z", "updated_at" to "${today}T03:00:00Z", "zone" to "Asia/Shanghai", "deleted" to 0
                ))
                error("模拟中途事务故障")
            }
        }
        assertTrue(failed.isFailure)
        assertEquals("失败事务不得递增 datasetEpoch", beforeEpoch, vm.store.currentEpoch())
        assertNull("失败事务写入必须回滚", vm.store.one("atlas_events", "abort_ev"))
        assertEquals(beforeCount, vm.store.query("SELECT COUNT(*) c FROM atlas_facts WHERE deleted=0").single().optInt("c"))
    }
}
