package com.lifeatlas.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class QueryCaliberAndTimelineDeleteIntegrationTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun withTempStore(block: (AtlasStore, Actions) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "lifeatlas-it-${uid()}.db"
        val store = AtlasStore(context, dbName)
        try {
            block(store, Actions(store))
        } finally {
            store.close()
            context.deleteDatabase(dbName)
        }
    }

    private fun createMetric(actions: Actions, title: String, kind: String, unit: String, role: String = "", aggregate: String = "SUM"): String {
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

    private fun metricRevision(store: AtlasStore, metricId: String): Long =
        store.query("SELECT revision FROM atlas_revisions WHERE id=?", arrayOf(metricId))
            .firstOrNull()?.optLong("revision", 0L) ?: 0L

    private fun cachedAggregateRevision(store: AtlasStore, metricId: String): Long =
        store.query("SELECT revision FROM atlas_aggregates WHERE metric_id=? ORDER BY revision DESC LIMIT 1", arrayOf(metricId))
            .firstOrNull()?.optLong("revision", 0L) ?: 0L

    @Test
    fun factReclassificationIncrementsOldAndNewMetricAggregateRevision() = withTempStore { store, actions ->
        val mExpense = createMetric(actions, "日用消费", "CHANGE", "元", role = "expense")
        val mIncome = createMetric(actions, "意外退款", "CHANGE", "元", role = "income")
        val today = LocalDate.now().toString()

        val recRes = actions.single("atlas.record", obj("metricId" to mExpense, "value" to "88", "date" to today))
        val factId = recRes.getJSONObject("steps").getJSONObject("result").s("id")
        store.aggregate(mExpense, today, today)
        store.aggregate(mIncome, today, today)
        val revOldBefore = metricRevision(store, mExpense)
        val revNewBefore = metricRevision(store, mIncome)
        val cachedOldBefore = cachedAggregateRevision(store, mExpense)

        actions.single("atlas.editRecord", obj("id" to factId, "metricId" to mIncome))
        val revOldAfter = metricRevision(store, mExpense)
        val revNewAfter = metricRevision(store, mIncome)

        assertTrue("Reclassification must invalidate OLD metric_id revision", revOldAfter > revOldBefore)
        assertTrue("Reclassification must invalidate NEW metric_id revision", revNewAfter > revNewBefore)
        assertTrue("Aggregate cache revision before reclassification must be superseded", revOldAfter > cachedOldBefore)
        val aggOldAfter = store.aggregate(mExpense, today, today)
        val aggNewAfter = store.aggregate(mIncome, today, today)
        assertEquals(0L, aggOldAfter.optLong("recordCount"))
        assertEquals(1L, aggNewAfter.optLong("recordCount"))
    }

    @Test
    fun accountCompositionUnifiedCaliberHandlesLiveAsOfNegativeUnitAndIndependentMeasurement() = withTempStore { store, actions ->
        val day1 = "2026-11-10"
        val day2 = "2026-11-12"
        val mTotal = createMetric(actions, "总资产", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val mBank = createMetric(actions, "合成银行余额", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val mWallet = createMetric(actions, "合成钱包余额", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val mExpense = createMetric(actions, "日常餐饮", "CHANGE", "元", role = "expense", aggregate = "SUM")

        // Initial measured balances on day1
        actions.single("atlas.record", obj("metricId" to mBank, "value" to "1000", "date" to day1, "occurredAt" to "${day1}T09:00:00Z"))
        actions.single("atlas.record", obj("metricId" to mWallet, "value" to "50", "date" to day1, "occurredAt" to "${day1}T09:00:00Z"))
        // Outdated manual measurement of total asset = 9999
        actions.single("atlas.record", obj("metricId" to mTotal, "value" to "9999", "date" to day1))

        // Day2 spend from bank (-200) and overspend from wallet (-150 => net -100)
        actions.single("atlas.record", obj("metricId" to mExpense, "value" to "200", "date" to day2, "occurredAt" to "${day2}T10:00:00Z", "account" to "合成银行"))
        actions.single("atlas.record", obj("metricId" to mExpense, "value" to "150", "date" to day2, "occurredAt" to "${day2}T11:00:00Z", "account" to "合成钱包"))

        // 1) Historical AS_OF day1 query -> 1000 + 50 = 1050 (not polluted by day2 spend)
        val asOfDay1 = store.conversationAnalysis(
            obj(
                "metricIds" to JSONArray().put(mBank).put(mWallet),
                "centerMetricId" to mTotal,
                "chart" to "ring",
                "dateMode" to "AS_OF",
                "date" to day1,
                "projection" to "ACCOUNT_BALANCE"
            )
        ).getJSONObject("analysis")
        val chartDay1 = asOfDay1.getJSONArray("charts").getJSONObject(0)
        assertEquals(0, BigDecimal("1050").compareTo(BigDecimal(chartDay1.s("total"))))

        // 2) Live CURRENT query -> bank 800, wallet -100 (negative NOT dropped/zeroed!), center = 700, independentMeasurement preserved!
        val currentRes = store.conversationAnalysis(
            obj(
                "metricIds" to JSONArray().put(mBank).put(mWallet),
                "centerMetricId" to mTotal,
                "chart" to "ring",
                "dateMode" to "CURRENT",
                "projection" to "ACCOUNT_BALANCE"
            )
        ).getJSONObject("analysis")
        val compCurrent = currentRes.getJSONArray("charts").getJSONObject(0)
        assertTrue(compCurrent.optBoolean("accountComposition"))
        assertEquals(0, BigDecimal("700").compareTo(BigDecimal(compCurrent.s("total"))))
        val slices = compCurrent.getJSONArray("slices").objects()
        assertEquals(2, slices.size)
        val walletSlice = slices.first { it.s("metricId") == mWallet }
        assertTrue(walletSlice.optBoolean("negative"))
        assertEquals(0, BigDecimal("-100").compareTo(BigDecimal(walletSlice.s("value"))))
        val indep = compCurrent.optJSONObject("independentMeasurement")
        assertNotNull("Independent saved total measurement must be surfaced without overriding slice total", indep)
        assertEquals(0, BigDecimal("9999").compareTo(BigDecimal(indep!!.s("value"))))
    }

    @Test
    fun deleteRecordAndDeleteEventRespectMultiRecordIsolationPairedLegsGhostCleanupAndUndoRedo() = withTempStore { store, actions ->
        val day = LocalDate.now().toString()
        val mExpense = createMetric(actions, "日用开销", "CHANGE", "元", role = "expense")
        val mWater = createMetric(actions, "喝水记录", "CHANGE", "毫升", aggregate = "SUM")

        // Create text event + two unrelated child facts (account ownership attaches to canonical expense fact without mirror row)
        val evtRes = actions.single("atlas.createEvent", obj("text" to "中午出门办事", "date" to day))
        val evtId = evtRes.getJSONObject("steps").getJSONObject("result").s("id")
        val expenseRes = actions.single("atlas.record", obj("metricId" to mExpense, "value" to "45", "date" to day, "eventId" to evtId, "account" to "合成零钱"))
        val expenseId = expenseRes.getJSONObject("steps").getJSONObject("result").s("id")
        val waterRes = actions.single("atlas.record", obj("metricId" to mWater, "value" to "300", "date" to day, "eventId" to evtId))
        val waterId = waterRes.getJSONObject("steps").getJSONObject("result").s("id")
        val expenseFields = JSONObject(store.one("atlas_facts", expenseId)!!.s("fields_json"))
        val ledgerMetricId = expenseFields.s("_accountMetricId")
        assertTrue(ledgerMetricId.isNotBlank())
        assertTrue(expenseFields.s("_linkedAccountRecordId").isBlank())
        assertEquals(2, store.query("SELECT id FROM atlas_facts WHERE event_id=? AND deleted=0", arrayOf(evtId)).size)

        // Explicit accountChange filter MUST still surface the canonical linked expense
        val explicitLedgerTimeline = store.timeline(ledgerMetricId, "", "", 0)
        assertEquals(listOf(expenseId), explicitLedgerTimeline.map { it.s("id") })

        // Delete expense -> canonical expense deleted, unrelated water record + text event stay intact!
        actions.single("atlas.deleteRecord", obj("id" to expenseId))
        assertEquals(1, store.one("atlas_facts", expenseId)!!.optInt("deleted"))
        assertEquals(0, store.one("atlas_facts", waterId)!!.optInt("deleted"))
        assertEquals(0, store.one("atlas_events", evtId)!!.optInt("deleted"))

        // Delete only the text note -> event converts to "group" and water fact stays intact!
        actions.single("atlas.deleteEvent", obj("id" to evtId, "scope" to "noteOnly"))
        assertEquals("group", store.one("atlas_events", evtId)!!.s("source"))
        assertEquals(0, store.one("atlas_facts", waterId)!!.optInt("deleted"))

        // Undo restores note source="text"
        store.undoWithTouchedIds(redo = false)
        assertEquals("text", store.one("atlas_events", evtId)!!.s("source"))

        // Delete the non-text wrapper event scenario -> deleting last remaining fact hides ghost event
        val soloEvt = actions.single("atlas.record", obj("metricId" to mWater, "value" to "200", "date" to day)).getJSONObject("steps").getJSONObject("result")
        val soloFactId = soloEvt.s("id")
        val soloEventId = soloEvt.s("eventId")
        actions.single("atlas.deleteRecord", obj("id" to soloFactId))
        assertEquals(1, store.one("atlas_events", soloEventId)!!.optInt("deleted"))

        // Undo & Redo roundtrip
        store.undoWithTouchedIds(redo = false)
        assertEquals(0, store.one("atlas_facts", soloFactId)!!.optInt("deleted"))
        assertEquals(0, store.one("atlas_events", soloEventId)!!.optInt("deleted"))
        store.undoWithTouchedIds(redo = true)
        assertEquals(1, store.one("atlas_facts", soloFactId)!!.optInt("deleted"))
        assertEquals(1, store.one("atlas_events", soloEventId)!!.optInt("deleted"))
    }

    @Test
    fun defaultAccountRuleIsForwardOnlyAndExplicitAccountOrOptOutOverrides() = withTempStore { store, actions ->
        val day = LocalDate.now().toString()
        val mExpense = createMetric(actions, "交通消费", "CHANGE", "元", role = "expense")

        // Record before default account exists -> remains accountless
        val oldId = actions.single("atlas.record", obj("metricId" to mExpense, "value" to "12", "date" to day))
            .getJSONObject("steps").getJSONObject("result").s("id")
        assertTrue(JSONObject(store.one("atlas_facts", oldId)!!.s("fields_json")).s("account").isBlank())

        // Enable forward-only default account
        actions.single("atlas.setPreference", obj("key" to "finance.default_account", "value" to "合成微信"))

        // Old record MUST remain accountless
        assertTrue(JSONObject(store.one("atlas_facts", oldId)!!.s("fields_json")).s("account").isBlank())

        // New record without explicit account uses default
        val defaultId = actions.single("atlas.record", obj("metricId" to mExpense, "value" to "18", "date" to day))
            .getJSONObject("steps").getJSONObject("result").s("id")
        assertEquals("合成微信", JSONObject(store.one("atlas_facts", defaultId)!!.s("fields_json")).s("account"))

        // Explicit account overrides default
        val overrideId = actions.single("atlas.record", obj("metricId" to mExpense, "value" to "30", "date" to day, "account" to "合成支付宝"))
            .getJSONObject("steps").getJSONObject("result").s("id")
        assertEquals("合成支付宝", JSONObject(store.one("atlas_facts", overrideId)!!.s("fields_json")).s("account"))

        // Explicit opt-out skips default
        val optOutId = actions.single("atlas.record", obj("metricId" to mExpense, "value" to "5", "date" to day, "account" to ""))
            .getJSONObject("steps").getJSONObject("result").s("id")
        assertTrue(JSONObject(store.one("atlas_facts", optOutId)!!.s("fields_json")).s("account").isBlank())
    }

    @Test
    fun legacyMirrorAutoLegDeduplicatesSharedViewsSyncsBidirectionallyAndPreservesEdgeCases() = withTempStore { store, actions ->
        val day = LocalDate.now().toString()
        val mExpense = createMetric(actions, "餐饮支出", "CHANGE", "元", role = "expense")
        val mWechatLedger = createMetric(actions, "合成微信流水", "CHANGE", "元", role = "accountChange")
        val mWechatBalance = createMetric(actions, "合成微信余额", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        actions.single("atlas.record", obj("metricId" to mWechatBalance, "value" to "1000", "date" to day, "occurredAt" to "${day}T08:00:00Z"))

        // Seed legacy mirrored pair (category + _accountAutoLeg) inside one transaction
        val pairedCatId = uid()
        val pairedLegId = uid()
        val independentLegId = uid()
        val orphanLegId = uid()
        val sameAmountTwoId = uid()
        val eventId = uid()
        store.transact("legacy-seed") {
            val t = now()
            store.put("atlas_events", obj("id" to eventId, "raw_input" to "微信花35吃午饭", "source" to "workspace", "created_at" to t, "updated_at" to t, "zone" to "UTC", "local_date" to day, "occurred_at" to "${day}T12:00:00Z", "precision" to "INSTANT"))
            val catFields = obj("account" to "合成微信", "_accountMetricId" to mWechatLedger, "_linkedAccountRecordId" to pairedLegId)
            val legFields = obj("flow" to "expense", "account" to "合成微信", "_linkedCategoryRecordId" to pairedCatId, "_accountAutoLeg" to true)
            fun putFact(id: String, metricId: String, valStr: String, fJson: JSONObject, occ: String) {
                store.put("atlas_facts", obj("id" to id, "event_id" to eventId, "metric_id" to metricId, "kind" to "CHANGE", "value" to valStr, "local_date" to day, "occurred_at" to occ, "start_at" to JSONObject.NULL, "end_at" to JSONObject.NULL, "precision" to "INSTANT", "zone" to "UTC", "fields_json" to fJson.toString(), "deleted" to 0, "revision" to 1, "created_at" to t, "updated_at" to t))
                fJson.keys().forEach { k -> store.put("atlas_fields", obj("id" to "$id:$k", "fact_id" to id, "field_id" to k, "value" to fJson.s(k), "type" to "text")) }
            }
            putFact(pairedCatId, mExpense, "-35.00", catFields, "${day}T12:00:00Z")
            putFact(pairedLegId, mWechatLedger, "-35.00", legFields, "${day}T12:00:00Z")
            // True second expense with same amount (-35) must NOT be hidden
            putFact(sameAmountTwoId, mExpense, "-35.00", obj(), "${day}T12:05:00Z")
            // Independent ledger entry must NOT be hidden
            putFact(independentLegId, mWechatLedger, "-10.00", obj("flow" to "expense"), "${day}T12:10:00Z")
            // Orphaned auto leg (no primary category row) must NOT be hidden
            putFact(orphanLegId, mWechatLedger, "-20.00", obj("flow" to "expense", "_linkedCategoryRecordId" to "missing-cat", "_accountAutoLeg" to true), "${day}T12:15:00Z")
            obj("ok" to true)
        }

        val todayWin = AnalysisWindow(LocalDate.parse(day), LocalDate.parse(day))
        // Shared ungrouped timeline / activity counts MUST fold pairedLegId ONLY, keeping sameAmountTwoId, independentLegId, orphanLegId!
        val ungroupedIds = store.timeline(null, day, day, 0, groupByEvent = false).map { it.s("id") }.toSet()
        assertTrue(pairedCatId in ungroupedIds)
        assertTrue(sameAmountTwoId in ungroupedIds)
        assertTrue(independentLegId in ungroupedIds)
        assertTrue(orphanLegId in ungroupedIds)
        assertFalse("Paired mirror leg must be hidden in shared feed", pairedLegId in ungroupedIds)

        val actTotal = store.recordActivity(todayWin, null).total
        // 1 balance + pairedCatId + sameAmountTwoId + independentLegId + orphanLegId = 5 (NOT 6!)
        assertEquals(5L, actTotal)

        // Explicit accountChange filter MUST still see pairedLegId + independentLegId + orphanLegId!
        val explicitLedgerIds = store.timeline(mWechatLedger, day, day, 0, groupByEvent = false).map { it.s("id") }.toSet()
        assertTrue(pairedLegId in explicitLedgerIds)
        assertTrue(independentLegId in explicitLedgerIds)
        assertTrue(orphanLegId in explicitLedgerIds)

        // Editing the legacy mirror leg (-35 -> -40) MUST sync pairedCatId to -40.00 in the same transaction!
        actions.single("atlas.editRecord", obj("id" to pairedLegId, "value" to "-40"))
        assertEquals(0, BigDecimal("-40").compareTo(BigDecimal(store.one("atlas_facts", pairedLegId)!!.s("value"))))
        assertEquals(0, BigDecimal("-40").compareTo(BigDecimal(store.one("atlas_facts", pairedCatId)!!.s("value"))))

        val projected = store.computeAccountBalance(mWechatBalance, listOf(mWechatLedger), day, "合成微信")
        // 1000 - 40 - 10 - 20 = 930 (no double deduction of pairedCatId!)
        assertEquals(0, BigDecimal("930").compareTo(BigDecimal(projected.s("value"))))
    }

    @Test
    fun pinnedViewResolvesFixedAndRollingWindowsWithoutForcingFullMonth() = withTempStore { _, actions ->
        val mMeal = createMetric(actions, "餐饮支出", "CHANGE", "元", role = "expense")
        val viewRes = actions.single("atlas.createView", obj(
            "title" to "餐饮双视角看板",
            "components" to JSONArray()
                .put(obj("component" to "chart", "title" to "双十一区间柱状图", "metricId" to mMeal, "chart" to "bar", "from" to "2026-11-10", "to" to "2026-11-17"))
                .put(obj("component" to "chart", "title" to "最近7日实时趋势", "metricId" to mMeal, "chart" to "line", "dateMode" to "CURRENT", "days" to 7))
        ))
        val viewId = viewRes.getJSONObject("steps").getJSONObject("result").s("id")
        val viewObj = actions.store.one("atlas_objects", viewId)!!
        val comps = analysisComponents(viewObj)
        assertEquals(2, comps.size)

        val simToday = LocalDate.parse("2026-11-18")
        val w0 = resolveComponentWindow(comps[0], isMultiMetric = false, today = simToday)
        assertEquals(LocalDate.parse("2026-11-10"), w0.window.from)
        assertEquals(LocalDate.parse("2026-11-17"), w0.window.to)
        assertFalse(w0.isRolling)

        val w1 = resolveComponentWindow(comps[1], isMultiMetric = false, today = simToday)
        assertEquals(LocalDate.parse("2026-11-12"), w1.window.from)
        assertEquals(LocalDate.parse("2026-11-18"), w1.window.to)
        assertTrue(w1.isRolling)

        // Switch chart style ONLY on second component (index 1)
        actions.single("atlas.setChartType", obj("objectId" to viewId, "chart" to "bar", "componentIndex" to 1))
        val updatedComps = analysisComponents(actions.store.one("atlas_objects", viewId)!!)
        assertEquals("bar", updatedComps[0].s("chart"))
        assertEquals("bar", updatedComps[1].s("chart"))
    }

    @Test
    fun composeTextEventDialogExposesDeleteButtonAndConfirms() {
        var deletedEvent = false
        val sampleEvent = obj("id" to "e-ui", "raw_input" to "合成测试文字事件", "local_date" to "2026-11-18")
        composeRule.setContent {
            TextEventDialog(
                initial = sampleEvent,
                onDismiss = {},
                onSave = { _, _ -> },
                onDelete = { deletedEvent = true }
            )
        }
        composeRule.onNodeWithText("删除此记录").performClick()
        composeRule.onNodeWithText("删除").performClick()
        composeRule.waitForIdle()
        assertTrue(deletedEvent)
    }

    @Test
    fun composeEventChildRowExposesDeleteButton() {
        var deletedFact = false
        val sampleFact = obj(
            "id" to "f-ui", "metric_title" to "午餐支出", "value" to "25", "unit" to "元",
            "local_date" to "2026-11-18", "fields_json" to "{}", "metric_config" to "{\"unit\":\"元\",\"role\":\"expense\"}"
        )
        composeRule.setContent {
            EventChildRow(row = sampleFact, onDelete = { deletedFact = true }, onEdit = {})
        }
        composeRule.onNodeWithContentDescription("删除午餐支出").performClick()
        composeRule.waitForIdle()
        assertTrue(deletedFact)
    }

    @Test
    fun duplicateAccountsMissingAnchorAndNonFinancialCompositionAreNotSilentlySwallowed() = withTempStore { store, actions ->
        val day = "2026-11-12"
        val dup1 = createMetric(actions, "合成同卡余额", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val dup2 = createMetric(actions, "合成同卡余额", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val noAnchorLedger = createMetric(actions, "无锚点钱包流水", "CHANGE", "元", role = "accountChange")
        val usdBalance = createMetric(actions, "美元账户余额", "SNAPSHOT", "美元", role = "", aggregate = "LAST_SNAPSHOT")
        val studyA = createMetric(actions, "阅读A", "CHANGE", "分钟")
        val studyB = createMetric(actions, "锻炼B", "CHANGE", "分钟")

        actions.single("atlas.record", obj("metricId" to dup1, "value" to "100", "date" to day))
        actions.single("atlas.record", obj("metricId" to dup2, "value" to "250", "date" to day))
        actions.single("atlas.record", obj("metricId" to noAnchorLedger, "value" to "-40", "date" to day, "flow" to "expense"))
        actions.single("atlas.record", obj("metricId" to usdBalance, "value" to "50", "date" to day))
        actions.single("atlas.record", obj("metricId" to studyA, "value" to "30", "date" to day))
        actions.single("atlas.record", obj("metricId" to studyB, "value" to "45", "date" to day))

        val finChart = store.conversationAnalysis(
            obj(
                "metricIds" to JSONArray().put(dup1).put(dup2).put(noAnchorLedger).put(usdBalance),
                "chart" to "ring",
                "dateMode" to "CURRENT",
                "projection" to "ACCOUNT_BALANCE"
            )
        ).getJSONObject("analysis").getJSONArray("charts").getJSONObject(0)
        assertTrue("Duplicate accounts or warnings must be surfaced", finChart.optJSONArray("warnings")?.length()?.let { it > 0 } == true)
        val nonCnySlice = finChart.getJSONArray("slices").objects().first { it.s("metricId") == usdBalance }
        assertEquals("unit_mismatch", nonCnySlice.s("status"))
        val missingAnchorSlice = finChart.getJSONArray("slices").objects().first { it.s("metricId") == noAnchorLedger }
        assertEquals("missing_anchor", missingAnchorSlice.s("status"))

        val nonFinChart = store.conversationAnalysis(
            obj("metricIds" to JSONArray().put(studyA).put(studyB), "chart" to "ring", "from" to day, "to" to day)
        ).getJSONObject("analysis").getJSONArray("charts").getJSONObject(0)
        assertFalse("Non-financial composition must stay unaffected", nonFinChart.optBoolean("accountComposition"))
        assertEquals(0, BigDecimal("75").compareTo(BigDecimal(nonFinChart.s("total"))))
    }

    @Test
    fun bodyWeightRejectsZeroAndNegativeAndExpenseReclassifiedToIncomePreservesRoleFlowAndAccount() = withTempStore { store, actions ->
        val today = LocalDate.now().toString()
        // 1. 体重 0 和 -65 在 record 与 editRecord 公共路径均被拦截
        val weightId = createMetric(actions, "体重", "SNAPSHOT", "kg")
        assertThrows(IllegalArgumentException::class.java) {
            actions.single("atlas.record", obj("metricId" to weightId, "value" to "0", "date" to today))
        }
        assertTrue(store.facts(weightId).isEmpty())

        actions.single("atlas.record", obj("metricId" to weightId, "value" to "65", "date" to today))
        val factId = store.facts(weightId).single().s("id")
        assertThrows(IllegalArgumentException::class.java) {
            actions.single("atlas.editRecord", obj("id" to factId, "value" to "-65"))
        }
        assertEquals("65", store.facts(weightId).single().s("value"))

        // 2. W-D3: 微信支出 250 -> 同车建"奖金收入"并改记，role/flow/_minorUnits/_accountMetricId 完整联动与撤销重做一致
        val expId = createMetric(actions, "日常支出", "CHANGE", "元", role = "expense")
        actions.single("atlas.record", obj("metricId" to expId, "value" to "250", "date" to today, "account" to "微信"))
        val origFact = store.facts(expId).single()
        val origFields = JSONObject(origFact.s("fields_json"))
        val origAccountId = origFields.s("_accountMetricId")
        assertTrue(origAccountId.isNotBlank())
        assertEquals("-25000", origFields.s("_minorUnits"))
        assertEquals("expense", origFields.s("flow"))

        val reclassPlan = obj(
            "title" to "改记奖金收入",
            "rawInput" to "不对，那 250 元其实是发奖金收入，改记成收入",
            "ai" to true,
            "steps" to JSONArray()
                .put(
                    obj(
                        "stepId" to "s1",
                        "actionId" to "atlas.createObject",
                        "args" to obj(
                            "type" to "METRIC",
                            "title" to "奖金收入",
                            "config" to obj("kind" to "CHANGE", "unit" to "元", "aggregate" to "SUM")
                        )
                    )
                )
                .put(
                    obj(
                        "stepId" to "s2",
                        "actionId" to "atlas.editRecord",
                        "args" to obj("id" to origFact.s("id"), "metricId" to obj("\$ref" to "s1.id"))
                    )
                )
        )
        actions.validateProposedPlan(reclassPlan)
        actions.execute(reclassPlan, confirmed = true)

        val bonusMetric = store.query("SELECT * FROM atlas_objects WHERE title='奖金收入' AND archived=0").single()
        assertEquals("income", JSONObject(bonusMetric.s("config")).s("role"))

        val updatedFact = store.one("atlas_facts", origFact.s("id"))!!
        assertEquals(bonusMetric.s("id"), updatedFact.s("metric_id"))
        assertEquals("250.00", updatedFact.s("value"))
        val updatedFields = JSONObject(updatedFact.s("fields_json"))
        assertEquals("income", updatedFields.s("flow"))
        assertEquals("25000", updatedFields.s("_minorUnits"))
        assertEquals(origAccountId, updatedFields.s("_accountMetricId"))
        assertEquals("微信", updatedFields.s("account"))

        // 撤销回到原微信支出 -250，重做回到奖金收入 +250
        store.undo(false)
        val afterUndo = store.one("atlas_facts", origFact.s("id"))!!
        assertEquals(expId, afterUndo.s("metric_id"))
        assertEquals("-250.00", afterUndo.s("value"))
        assertEquals("expense", JSONObject(afterUndo.s("fields_json")).s("flow"))

        store.undo(true)
        val afterRedo = store.one("atlas_facts", origFact.s("id"))!!
        assertEquals(bonusMetric.s("id"), afterRedo.s("metric_id"))
        assertEquals("250.00", afterRedo.s("value"))
        assertEquals("income", JSONObject(afterRedo.s("fields_json")).s("flow"))
        assertEquals("25000", JSONObject(afterRedo.s("fields_json")).s("_minorUnits"))
        assertEquals(origAccountId, JSONObject(afterRedo.s("fields_json")).s("_accountMetricId"))

        // 3. 实时转账支持 occurredAt 且补录不硬猜
        val ledgers = store.transact("初始化测试账户", includeInUndo = false) {
            obj(
                "wx" to store.findOrCreateAccountLedgerMetric("微信") { t, r -> store.put(t, r) }.first,
                "ali" to store.findOrCreateAccountLedgerMetric("支付宝") { t, r -> store.put(t, r) }.first
            )
        }
        val wxLedger = ledgers.s("wx")
        val aliLedger = ledgers.s("ali")
        val nowInst = java.time.Instant.now().toString()
        val liveTransfer = actions.single(
            "finance.transfer",
            obj("fromMetricId" to wxLedger, "toMetricId" to aliLedger, "amount" to "50", "date" to today, "occurredAt" to nowInst),
            confirmed = true
        ).getJSONObject("steps").getJSONObject("result")
        assertEquals(nowInst, liveTransfer.s("occurredAt"))
    }
}
