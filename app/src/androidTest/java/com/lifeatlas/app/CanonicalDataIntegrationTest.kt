package com.lifeatlas.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class CanonicalDataIntegrationTest {
    private fun withStore(test: (AtlasStore, Actions) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "lifeatlas-canonical-${uid()}.db"
        try {
            AtlasStore(context, name).use { test(it, Actions(it)) }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun Actions.run(action: String, args: JSONObject): JSONObject =
        single(action, args).getJSONObject("steps").getJSONObject("result")

    private fun Actions.metric(id: String, title: String, kind: String, unit: String, role: String = "") {
        run("atlas.createObject", obj("id" to id, "title" to title, "type" to "METRIC",
            "config" to obj("kind" to kind, "unit" to unit, "role" to role,
                "aggregate" to if (kind == "SNAPSHOT") "LAST_SNAPSHOT" else "SUM")))
    }

    private fun expectNumber(expected: String, actual: String) {
        assertEquals("$expected vs $actual", 0, expected.toBigDecimal().compareTo(actual.toBigDecimal()))
    }

    @Test
    fun groupMembershipAndCorrectedMeasurementsReachTheSameReaders() = withStore { store, actions ->
        val day = LocalDate.now().minusDays(3)
        val end = day.plusDays(1)
        val after = end.plusDays(1)
        actions.metric("wx", "微信余额", "SNAPSHOT", "元", "balance")
        actions.metric("wx-ledger", "微信流水", "CHANGE", "元", "accountChange")
        actions.metric("bank", "银行余额", "SNAPSHOT", "元", "balance")
        actions.metric("cash", "现金余额", "SNAPSHOT", "元", "balance")
        actions.metric("carrier", "总资产", "SNAPSHOT", "元", "balance")
        fun record(id: String, value: String, date: LocalDate): String =
            actions.run("atlas.record", obj("metricId" to id, "value" to value, "date" to date.toString())).s("id")
        record("wx", "1000", day)
        record("bank", "2000", day)
        record("cash", "3000", day)
        record("carrier", "9999", day)
        actions.run("atlas.linkAccountLedger", obj("snapshotMetricId" to "wx", "ledgerMetricId" to "wx-ledger"))
        actions.run("atlas.setAssetGroup", obj("id" to "assets", "carrierMetricId" to "carrier",
            "memberMetricIds" to JSONArray(listOf("wx", "bank", "cash"))))
        val board = actions.run("atlas.createView", obj("title" to "资产观察", "components" to JSONArray().put(
            obj("component" to "chart", "chart" to "ring", "assetGroupId" to "assets", "projection" to "ACCOUNT_BALANCE",
                "dateMode" to "AS_OF", "date" to after.toString())
        ))).s("id")
        val saved = actions.run("atlas.analyze", obj("objectId" to board))
        val read = LiveReadActions.requestFor(saved)!!
        fun check(total: String) {
            val chart = studyCharts(LiveReadActions.replay(store, read)!!.getJSONObject("analysis")).single()
            expectNumber(total, chart.s("value"))
            expectNumber(total, store.evaluateAssetGroup("assets", after.toString()).s("value"))
            expectNumber(total, store.aggregate("carrier", day.toString(), after.toString()).s("value"))
            expectNumber(total, store.dailySeries("carrier", day.toString(), after.toString()).last().s("value"))
            assertEquals(after.toString(), chart.s("targetDate"))
        }
        check("6000")
        val charge = record("wx-ledger", "-100", end)
        check("5900")
        val corrected = record("wx", "830", after)
        check("5830")
        actions.run("atlas.editRecord", obj("id" to corrected, "value" to "850"))
        check("5850")
        expectNumber("850", actions.run("finance.balance", obj("accountMetricId" to "wx-ledger", "asOf" to after.toString())).s("value"))
        actions.run("atlas.editRecord", obj("id" to charge, "value" to "-250"))
        check("5850")
        expectNumber("5750", store.evaluateAssetGroup("assets", end.toString()).s("value"))
        actions.run("atlas.setAssetGroup", obj("id" to "assets", "memberMetricIds" to JSONArray(listOf("wx", "bank"))))
        check("2850")
        store.undo()
        check("5850")
        assertEquals(0, store.query("SELECT id FROM atlas_facts WHERE id LIKE 'auto-balance:%'").size)
    }

    @Test
    fun actualOccupancyAndRecordDrillDownAgreeAcrossMidnightAndEdits() = withStore { store, actions ->
        val zone = ZoneId.systemDefault()
        val date = LocalDate.now().minusDays(4)
        val next = date.plusDays(1)
        actions.metric("exercise", "运动", "ALLOCATION", "分钟")
        actions.metric("reading", "阅读", "ALLOCATION", "分钟")
        fun time(day: LocalDate, hour: Int, minute: Int) = day.atTime(hour, minute).atZone(zone).toInstant().toString()
        val exercise = actions.run("atlas.record", obj("metricId" to "exercise", "date" to date.toString(), "zone" to zone.id,
            "startAt" to time(date, 23, 30), "endAt" to time(next, 1, 30))).s("id")
        actions.run("atlas.record", obj("metricId" to "reading", "date" to next.toString(), "zone" to zone.id,
            "startAt" to time(next, 0, 30), "endAt" to time(next, 2, 0)))
        val d = next.toString()
        fun check(exerciseMinutes: String, occupancyMinutes: String) {
            val query = store.occupancy(obj("metricIds" to JSONArray(listOf("exercise", "reading")), "from" to d, "to" to d))
            expectNumber(occupancyMinutes, query.s("minutes"))
            val overview = store.timeComposition(next, next)
            expectNumber((occupancyMinutes.toBigDecimal() * 60.toBigDecimal()).toPlainString(),
                MathEngine.sum(overview.timed.values.toList()).toPlainString())
            expectNumber(exerciseMinutes, store.aggregate("exercise", d, d).s("value"))
            expectNumber(exerciseMinutes, store.dailySeries("exercise", d, d).single().s("value"))
            val drill = store.analysisRecords(AnalysisRecordsRequest(next, next, AnalysisRecordKind.VALUE, "exercise"), 0, 20)
            assertEquals(exercise, drill.single().s("id"))
            expectNumber(exerciseMinutes, drill.single().s("value"))
            assertTrue(store.analysisRecords(AnalysisRecordsRequest(next, next, AnalysisRecordKind.COUNT, "exercise"), 0, 20).isEmpty())
        }
        check("90", "120")
        actions.run("atlas.editRecord", obj("id" to exercise, "endAt" to time(next, 0, 15)))
        check("15", "105")
        store.undo()
        check("90", "120")
    }

    @Test
    fun rollbackDoesNotPublishAndUpgradeRemovesOnlyTheRedundantCache() = withStore { store, actions ->
        actions.metric("health", "饮水", "CHANGE", "杯")
        val day = LocalDate.now().toString()
        val before = store.currentEpoch()
        val initialChange = store.commits.value
        assertTrue(runCatching {
            store.transact("合成回滚") {
                assertEquals(before, store.currentEpoch())
                actions.dispatch("atlas.record", obj("metricId" to "health", "value" to "7", "date" to day))
                error("合成回滚")
            }
        }.isFailure)
        assertEquals(initialChange, store.commits.value)
        assertEquals(before, store.currentEpoch())
        assertEquals(0, store.aggregate("health", day, day).optInt("recordCount"))
        AtlasStore(store.appContext, store.databaseName).use { writer ->
            Actions(writer).run("atlas.record", obj("metricId" to "health", "value" to "2", "date" to day))
            assertEquals(writer.commits.value, store.commits.value)
            assertTrue(writer.currentEpoch() > before)
        }
        val savedEpoch = store.currentEpoch()
        assertTrue(savedEpoch > before)
        assertEquals(savedEpoch, store.commits.value?.datasetEpoch)
        store.writableDatabase.execSQL("CREATE TABLE atlas_balance_projections (metric_id TEXT PRIMARY KEY, value TEXT)")
        store.writableDatabase.execSQL("INSERT INTO atlas_balance_projections VALUES ('health','999')")
        store.writableDatabase.version = 10
        store.close()
        assertEquals(12, store.writableDatabase.version)
        assertEquals(savedEpoch, store.currentEpoch())
        assertTrue(store.query("SELECT name FROM sqlite_master WHERE name='atlas_balance_projections'").isEmpty())
        expectNumber("2", store.aggregate("health", day, day).s("value"))
    }
}
