package com.lifeatlas.app

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import java.io.StringWriter
import java.time.LocalDate
import android.database.sqlite.SQLiteDatabase

@RunWith(AndroidJUnit4::class)
class StorageTest {
    private val context=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db:AtlasStore;private lateinit var actions:Actions
    @Before fun setup(){context.deleteDatabase("tests.db");db=AtlasStore(context,"tests.db");actions=Actions(db)}
    @After fun cleanup(){db.close();context.deleteDatabase("tests.db")}
    private fun metric(kind:String="SNAPSHOT",aggregate:String="LAST_SNAPSHOT"):String {
        val r=actions.single("atlas.createObject",obj("type" to "METRIC","title" to "测试指标","config" to obj("kind" to kind,"unit" to if(kind=="ALLOCATION") "秒" else "次","aggregate" to aggregate)));return r.getJSONObject("steps").getJSONObject("result").getString("id")
    }
    @Test fun multiStepFailureRollsBackEverything(){val count=db.objects(all=true).size;try{actions.execute(obj("steps" to JSONArray().put(obj("actionId" to "atlas.createObject","stepId" to "a","args" to obj("type" to "PROJECT","title" to "不应留下"))).put(obj("actionId" to "invalid","stepId" to "b","args" to JSONObject()))));fail()}catch(_:IllegalStateException){};assertEquals(count,db.objects(all=true).size)}
    @Test fun dateOnlyAndMissingValuePreserved(){val id=metric();actions.single("atlas.record",obj("metricId" to id,"date" to "2026-11-04","fields" to obj("note" to "补记")));val row=db.facts(id).first();assertEquals("2026-11-04",row.s("local_date"));assertEquals("DATE",row.s("precision"));assertTrue(row.isNull("occurred_at"));assertTrue(row.isNull("value"));assertTrue(db.aggregate(id,"2026-11-01","2026-11-30").isNull("value"))}
    @Test fun undoRedoPersistsAndIdempotency(){val id=metric("CHANGE","SUM");val plan=obj("requestId" to "same-request","steps" to JSONArray().put(obj("stepId" to "r","actionId" to "atlas.record","args" to obj("metricId" to id,"value" to "3","date" to "2026-11-04"))));actions.execute(plan);actions.execute(plan);assertEquals(1,db.facts(id).size);db.undo();assertEquals(0,db.facts(id).size);db.undo(true);assertEquals(1,db.facts(id).size)}
    @Test fun referencesResolveToCreatedObject(){val result=actions.execute(obj("steps" to JSONArray().put(obj("stepId" to "p","actionId" to "atlas.createObject","args" to obj("type" to "PROJECT","title" to "阅读"))).put(obj("stepId" to "m","actionId" to "atlas.createObject","args" to obj("type" to "METRIC","title" to "页数","parentId" to obj("\$ref" to "p.id"),"config" to obj("kind" to "CHANGE","unit" to "页","aggregate" to "SUM"))))));val ids=result.getJSONObject("steps");assertEquals(ids.getJSONObject("p").s("id"),db.one("atlas_objects",ids.getJSONObject("m").s("id"))!!.s("parent_id"))}

    @Test fun timelineFiltersByLiveRecordAndDate() {
        val selected = metric()
        val other = metric()
        fun save(id: String, date: String): JSONObject = actions.single(
            "atlas.record", obj("metricId" to id, "value" to "4", "date" to date)
        ).getJSONObject("steps").getJSONObject("result")
        val expected = save(selected, "2026-11-05")
        save(other, "2026-11-05")
        val corrected = save(selected, "2026-10-05")
        actions.single("atlas.editRecord", obj("id" to corrected.s("id"), "date" to "2026-11-04"))
        val deleted = save(selected, "2026-11-06")
        actions.single("atlas.deleteRecord", obj("id" to deleted.s("id")))
        val events = db.timeline(selected, "2026-11-01", "2026-11-30", 0)
        assertEquals(listOf(expected.s("id"), corrected.s("id")), events.map { it.s("id") })
        assertEquals("2026-11-04", events.last().s("local_date"))
    }
    @Test fun timelineMergesTextAndFactsByOccurrence() {
        val metric = metric()
        val date = "2026-11-05"
        val zone = "Asia/Shanghai"
        val late = actions.single("atlas.record",obj("metricId" to metric,"date" to date,
            "occurredAt" to "2026-11-05T08:00:00Z","zone" to zone,"value" to "9"))
            .getJSONObject("steps").getJSONObject("result").s("id")
        val note = actions.single("atlas.createEvent",obj("text" to "文字记录","date" to date,
            "occurredAt" to "2026-11-05T06:00:00Z","zone" to zone))
            .getJSONObject("steps").getJSONObject("result").s("id")
        val early = actions.single("atlas.record",obj("metricId" to metric,"date" to date,
            "occurredAt" to "2026-11-05T05:00:00Z","zone" to zone,"value" to "2"))
            .getJSONObject("steps").getJSONObject("result").s("id")
        assertEquals(listOf(late,note,early),db.timeline(null,"","",0).map { it.s("id") })
        actions.single("atlas.editEvent",obj("id" to note,"text" to "改过的记录","date" to "2026-11-04"))
        val after = db.timeline(null,"","",0)
        assertEquals(listOf(late,early,note),after.map { it.s("id") })
        assertEquals("改过的记录",after.last().s("raw_input"))
        assertEquals("2026-11-04T06:00:00Z",after.last().s("occurred_at"))
        db.undo()
        assertEquals(listOf(late,note,early),db.timeline(null,"","",0).map { it.s("id") })
    }

    @Test fun cashflowSeparatesMissingAmountsAndTransfers() {
        val date="2026-10-13"
        fun account(title:String,role:String):String = actions.single("atlas.createObject",obj(
            "type" to "METRIC","title" to title,"config" to obj("kind" to "CHANGE","unit" to "元","role" to role,"aggregate" to "SUM")
        )).getJSONObject("steps").getJSONObject("result").s("id")
        val expense=account("测试支出","expense")
        val income=account("测试收入","income")
        fun save(metric:String,value:String?,flow:String=""){
            actions.single("atlas.record",obj("metricId" to metric,"date" to date,"value" to value,"fields" to obj("flow" to flow)))
        }
        save(expense,"20.25")
        save(expense,"2.50","refund")
        save(income,"40")
        save(income,"100","transfer")
        val complete=db.cashflow(date,date).single()
        assertEquals("40",complete.s("income"))
        assertEquals("17.75",complete.s("expense"))
        assertEquals("22.25",complete.s("net"))
        save(expense,null)
        val partial=db.cashflow(date,date).single()
        assertEquals(1L,partial.optLong("missingCount"))
        assertEquals("17.75",partial.s("expense"))
        assertTrue(partial.isNull("net"))
        assertTrue(db.cashflow("2026-10-12","2026-10-12").isEmpty())
    }

    @Test fun missingIncomeAndAbsentCategoryRemainUnknown() {
        val date="2026-10-14"
        fun create(title:String,role:String):String = actions.single("atlas.createObject",obj(
            "type" to "METRIC","title" to title,
            "config" to obj("kind" to "CHANGE","unit" to "元","role" to role,"aggregate" to "SUM")
        )).getJSONObject("steps").getJSONObject("result").s("id")
        val food=create("餐饮","expense")
        val transport=create("交通","expense")
        val income=create("收入","income")
        actions.single("atlas.record",obj("metricId" to food,"date" to date,"value" to "25.80"))
        val partial=db.cashflow(date,date).single()
        assertTrue(partial.isNull("income"))
        assertTrue(partial.isNull("net"))
        val share=db.spendingShare(date,date,setOf(transport))
        assertTrue(share.isNull("percentage"))
        assertTrue(share.s("reason").contains("没有支出记录"))
        actions.single("atlas.record",obj("metricId" to income,"date" to date,"value" to "0"))
        val complete=db.cashflow(date,date).single()
        assertEquals("0",complete.s("income"))
        assertEquals("-25.8",complete.s("net"))
    }

    @Test fun dailySpendingKeepsUnknownDaysSeparateFromZero(){
        fun create(title:String):String = actions.single("atlas.createObject",obj(
            "type" to "METRIC","title" to title,"config" to obj("kind" to "CHANGE","unit" to "元","role" to "expense")
        )).getJSONObject("steps").getJSONObject("result").s("id")
        val meals=create("餐费")
        val travel=create("出行费")
        fun save(metric:String,date:String,value:String?,flow:String=""){
            actions.single("atlas.record",obj("metricId" to metric,"date" to date,"value" to value,"fields" to obj("flow" to flow)))
        }
        save(meals,"2026-08-01","22.50")
        save(travel,"2026-08-01","8.60")
        save(travel,"2026-08-01","3.10","refund")
        save(meals,"2026-08-03","2")
        save(travel,"2026-08-03",null)
        save(travel,"2026-08-04","5")
        save(travel,"2026-08-04","5","refund")
        val summary=db.dailySpending("2026-08-01","2026-08-04")
        val days=summary.getJSONArray("points").objects()
        assertEquals("28",days[0].s("value"))
        assertTrue(days[1].isNull("value"))
        assertTrue(days[2].isNull("value"))
        assertEquals("0",days[3].s("value"))
        assertEquals(1,summary.getInt("emptyDays"))
        assertEquals(1,summary.getInt("incompleteDays"))
    }
    @Test fun matchingExpensesDeleteAndUndoAsOneOperation() {
        val id=actions.single("atlas.createObject",obj("type" to "METRIC","title" to "日用支出",
            "config" to obj("kind" to "CHANGE","unit" to "元","role" to "expense")))
            .getJSONObject("steps").getJSONObject("result").s("id")
        val date=LocalDate.now().toString()
        fun save(value:String,flow:String=""){
            actions.single("atlas.record",obj("metricId" to id,"date" to date,"value" to value,"fields" to obj("flow" to flow)))
        }
        save("15.50")
        save("15.5")
        save("15.50","refund")
        actions.single("finance.removeDuplicatePair",obj("date" to date))
        assertEquals("15.50",db.facts(id).single().s("value"))
        db.undo(expectedChange="delete")
        assertEquals(3,db.facts(id).size)
        save("8")
        save("8")
        actions.single("finance.removeDuplicatePair",obj("date" to date))
        assertEquals(5,db.facts(id).size)
    }

    @Test fun correlationUsesOnlyCompletePairedDays() {
        fun create(title:String):String = actions.single("atlas.createObject",obj(
            "type" to "METRIC","title" to title,"config" to obj("kind" to "CHANGE","unit" to "次","aggregate" to "SUM")
        )).getJSONObject("steps").getJSONObject("result").s("id")
        val a=create("观测甲")
        val b=create("观测乙")
        fun save(metric:String,date:String,value:String?){
            actions.single("atlas.record",obj("metricId" to metric,"date" to date,"value" to value))
        }
        val day=LocalDate.now()
        (0..3).forEach { offset ->
            val date=day.minusDays(offset.toLong()).toString()
            save(a,date,(offset+1).toString())
            save(b,date,(2*offset+2).toString())
            if(offset==3) save(a,date,null)
        }
        val result=actions.dispatch("atlas.correlation",obj("xMetricId" to a,"yMetricId" to b,"from" to day.minusDays(10).toString(),"to" to day.toString()))
        assertEquals(3,result.getInt("samplePairs"))
        assertEquals(1.0,result.getDouble("pearson"),1e-12)
    }

    @Test fun proposedEditCannotReuseAStaleReview() {
        val metricId = metric()
        val result = actions.single("atlas.record", obj("metricId" to metricId, "value" to "65.2", "date" to "2026-11-05"))
        val id = result.getJSONObject("steps").getJSONObject("result").s("id")
        val plan = obj("steps" to JSONArray().put(obj(
            "stepId" to "edit", "actionId" to "atlas.editRecord", "args" to obj("id" to id, "value" to "64.9")
        )))
        actions.validateProposedPlan(plan)
        assertEquals("65.2", plan.getJSONArray("steps").getJSONObject(0).getJSONObject("review").s("value"))
        actions.single("atlas.editRecord", obj("id" to id, "value" to "66"))
        try {
            actions.validateProposedPlan(plan)
            fail("Stale review must require a new review")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("记录已变化"))
        }
        assertEquals("66", db.facts(metricId).single().s("value"))
    }
    @Test fun backupRoundTripPreservesHistory(){val id=metric();actions.single("atlas.record",obj("metricId" to id,"value" to "65.5","date" to "2026-11-04"));val out=StringWriter();db.export(out);db.import(StringReader(out.toString()).buffered());assertEquals("65.5",db.facts(id).first().s("value"));assertTrue(db.query("SELECT * FROM atlas_operations").isNotEmpty())}
    @Test fun cacheInvalidatesAfterHistoricalCorrection(){
        val id=metric("CHANGE","SUM");val r=actions.single("atlas.record",obj("metricId" to id,"value" to "10","date" to "2026-11-01"));assertEquals("10",db.aggregate(id,"2026-11-01","2026-11-30").s("value"));val fact=r.getJSONObject("steps").getJSONObject("result").s("id")
        actions.single("atlas.editRecord",obj("id" to fact,"value" to "30"));assertEquals("30",db.aggregate(id,"2026-11-01","2026-11-30").s("value"));db.undo();assertEquals("10",db.aggregate(id,"2026-11-01","2026-11-30").s("value"))
    }
    @Test fun financeTransferAndAnchorRules(){
        fun currency(title:String,kind:String):String = actions.single("atlas.createObject",obj(
            "type" to "METRIC","title" to title,"config" to obj("kind" to kind,"unit" to "元")
        )).getJSONObject("steps").getJSONObject("result").s("id")
        val balance=currency("余额","SNAPSHOT")
        val flows=currency("流水甲","CHANGE")
        val other=currency("流水乙","CHANGE")
        actions.single("atlas.record",obj("metricId" to balance,"value" to "1000","date" to "2026-11-02"));actions.single("atlas.record",obj("metricId" to flows,"value" to "999","date" to "2026-11-01"));actions.single("atlas.record",obj("metricId" to flows,"value" to "25","date" to "2026-11-03"))
        val computed=actions.dispatch("finance.balance",obj("snapshotMetricId" to balance,"changeMetricIds" to JSONArray().put(flows),"asOf" to "2026-11-05"));assertEquals("1025",computed.s("value"))
        actions.single("finance.transfer",obj("fromMetricId" to flows,"toMetricId" to other,"amount" to "500","date" to "2026-11-04"));val rows=db.facts(flows)+db.facts(other);val transfers=rows.filter{JSONObject(it.s("fields_json")).s("flow")=="transfer"};assertEquals(2,transfers.size);assertEquals(transfers[0].s("event_id"),transfers[1].s("event_id"));assertEquals(0,transfers.map{it.s("value").toBigDecimal()}.reduce{a,b->a+b}.signum())
    }
    @Test fun financeRejectsNonMoneyMetrics() {
        val first=metric("CHANGE","SUM")
        val second=metric("CHANGE","SUM")
        assertThrows(IllegalArgumentException::class.java) {
            actions.single("finance.transfer",obj("fromMetricId" to first,"toMetricId" to second,
                "amount" to "2","date" to "2026-11-04"))
        }
        assertTrue(db.facts().isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            actions.single("atlas.createObject",obj("type" to "METRIC","title" to "错误收入",
                "config" to obj("kind" to "CHANGE","unit" to "次","role" to "income")))
        }
    }
    @Test fun midnightUnionClipsToRequestedDay(){
        val id=metric("ALLOCATION","UNION_DURATION");actions.single("atlas.record",obj("metricId" to id,"date" to "2026-11-04","value" to "7200","startAt" to "2026-11-04T23:00:00Z","endAt" to "2026-11-05T01:00:00Z","zone" to "UTC"))
        val previous=java.util.TimeZone.getDefault();try{java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));assertEquals("3600",db.aggregate(id,"2026-11-05","2026-11-05").s("value"))}finally{java.util.TimeZone.setDefault(previous)}
    }
    @Test fun csvImportRejectsBadRowsAndDeduplicates(){
        val id=metric("CHANGE","SUM");val source="value,local_date\n3,2026-11-01\nbad,2026-11-01\n";val errors=StringWriter();val result=CsvCodec.import(StringReader(source),actions,"test-csv",id,"value","local_date",errors)
        assertEquals(1,result.getInt("accepted"));assertEquals(1,result.getInt("rejected"));assertEquals(1,db.facts(id).size);assertTrue(errors.toString().contains("3,"));CsvCodec.import(StringReader(source),actions,"test-csv",id,"value","local_date",StringWriter());assertEquals(1,db.facts(id).size)
    }
    @Test fun timerPauseRestartResumePersists(){
        val id=metric("ALLOCATION","SUM");val started=actions.single("time.start",obj("metricId" to id));val timer=started.getJSONObject("steps").getJSONObject("result").s("id");Thread.sleep(1100);actions.single("time.pause",obj("timerId" to timer));db.close();db=AtlasStore(context,"tests.db");actions=Actions(db);assertEquals("PAUSED",db.one("atlas_timers",timer)!!.s("state"));actions.single("time.resume",obj("timerId" to timer));Thread.sleep(1100);actions.single("time.stop",obj("timerId" to timer));assertTrue(db.facts(id).map{it.s("value").toBigDecimal()}.reduce{a,b->a+b}>=java.math.BigDecimal("2"))
    }
    @LargeTest @Test fun millionRecordsMonthUsesIndexAndExactSum(){
        val id=metric("CHANGE","SUM");val sql=db.writableDatabase;val t=now();sql.execSQL("INSERT INTO atlas_events(id,raw_input,source,created_at,updated_at,zone) VALUES ('fixture','benchmark','fixture',?,?,?)",arrayOf(t,t,"Asia/Shanghai"))
        val dates=(0 until 3650).map{LocalDate.of(2017,1,1).plusDays(it.toLong()).toString()};val statement=sql.compileStatement("INSERT INTO atlas_facts(id,event_id,metric_id,kind,value,local_date,precision,zone,created_at,updated_at) VALUES (?,'fixture',?,'CHANGE','0.01',?,'DATE','Asia/Shanghai',?,?)")
        val started=System.nanoTime();sql.beginTransaction();try{repeat(1_000_000){i->statement.clearBindings();statement.bindString(1,"fixture-${i.toString().padStart(7,'0')}");statement.bindString(2,id);statement.bindString(3,dates[i%dates.size]);statement.bindString(4,t);statement.bindString(5,t);statement.executeInsert()};sql.setTransactionSuccessful()}finally{sql.endTransaction();statement.close()}
        val plan=db.query("EXPLAIN QUERY PLAN SELECT * FROM atlas_facts WHERE metric_id=? AND deleted=0 AND local_date BETWEEN '2024-01-01' AND '2024-01-31' LIMIT 50",arrayOf(id)).toString();assertTrue(plan.contains("fact_metric_date"))
        val durations=mutableListOf<Long>();repeat(5){val begin=System.nanoTime();assertEquals(50,db.facts(id,"2024-01-01","2024-01-31").size);durations.add((System.nanoTime()-begin)/1_000_000)}
        val stats=db.aggregate(id,"2024-01-01","2024-01-31","SUM");assertEquals(0,stats.s("value").toBigDecimal().compareTo(stats.getLong("count").toBigDecimal()*java.math.BigDecimal("0.01")))
        println("PERF million_insert_ms=${(System.nanoTime()-started)/1_000_000} month_query_ms=$durations exact_count=${stats.getLong("count")}")
        val file=java.io.File(context.cacheDir,"million-backup.jsonl");file.bufferedWriter().use(db::export)
        context.deleteDatabase("restored.db");val restored=AtlasStore(context,"restored.db")
        try{file.bufferedReader().use(restored::import);assertEquals(1_000_000L,restored.query("SELECT COUNT(*) n FROM atlas_facts").first().getLong("n"));assertEquals(stats.s("value"),restored.aggregate(id,"2024-01-01","2024-01-31","SUM").s("value"))}finally{restored.close();context.deleteDatabase("restored.db");file.delete()}
    }
    @Test fun themeSaveReopenUndoAndBackup() {
        val config=ThemeDefaults.config();config.getJSONObject("light").put("primary","#B894CB").put("gradient",true).put("angle",42)
        actions.single("atlas.saveTheme",obj("id" to "custom","title" to "我的渐变","config" to config));actions.single("atlas.setAppearance",obj("compact" to true,"mode" to "dark"))
        db.close();db=AtlasStore(context,"tests.db");actions=Actions(db)
        assertEquals("custom",ThemeRepository(db).current().s("id"));assertEquals("dark",ThemeRepository(db).appearance().s("mode"))
        assertEquals(1,ThemeRepository(db).appearance().optInt("compact"))
        val out=StringWriter();db.export(out);actions.single("atlas.resetTheme",JSONObject())
        assertEquals(ThemeDefaults.ID,ThemeRepository(db).current().s("id"))
        assertEquals(ThemeDefaults.MODE,ThemeRepository(db).appearance().s("mode"))
        assertEquals(0,ThemeRepository(db).appearance().optInt("compact"))
        db.undo();assertEquals("custom",ThemeRepository(db).current().s("id"))
        db.import(StringReader(out.toString()).buffered());assertEquals("custom",ThemeRepository(db).current().s("id"));assertEquals(42,JSONObject(ThemeRepository(db).current().s("config")).getJSONObject("light").getInt("angle"))
    }
    @Test fun themeCompatibilityRespectsPersistedDefaultLavenderAndWhite() {
        val repo = ThemeRepository(db)
        // 1. 纯净白预设保持原 ID 且不被改映射
        actions.single("atlas.setAppearance", obj("themeId" to "white", "mode" to "light", "compact" to false))
        assertEquals("white", repo.current().s("id"))

        // 2. 旧库未定制的 lavender 别名兼容映射到预设 lavender-tint
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO atlas_appearance(id, theme_id, mode, compact) VALUES ('global', 'lavender', 'light', 0)"
        )
        assertEquals("lavender-tint", repo.current().s("id"))

        // 3. 用户显式保存覆盖的 lavender 行优先被读取和选中
        val lavConfig = ThemeDefaults.config(primary = "#5A3BA8", gradient = false, aurora = false)
        actions.single("atlas.saveTheme", obj("id" to "lavender", "title" to "我的薰衣草覆盖", "config" to lavConfig))
        assertEquals("lavender", repo.current().s("id"))
        assertEquals("我的薰衣草覆盖", repo.current().s("title"))

        // 4. 用户自定义保存的 default 主题优先被读取、选中并在备份导入后保留
        val customDefault = ThemeDefaults.config(primary = "#2C6B5F", gradient = false, aurora = false)
        actions.single("atlas.saveTheme", obj("id" to "default", "title" to "我的自定义默认", "config" to customDefault))
        assertEquals("default", repo.current().s("id"))
        assertEquals("我的自定义默认", repo.current().s("title"))
        val backup = StringWriter()
        db.export(backup)
        actions.single("atlas.resetTheme", JSONObject())
        assertEquals(ThemeDefaults.ID, repo.current().s("id"))
        db.import(StringReader(backup.toString()).buffered())
        assertEquals("default", ThemeRepository(db).current().s("id"))
        assertEquals("我的自定义默认", ThemeRepository(db).current().s("title"))
    }
    @Test fun nonAtomicRetrySkipsCommittedSteps() {
        val request="partial";val bad=obj("requestId" to request,"atomic" to false,"steps" to JSONArray().put(obj("stepId" to "first","actionId" to "atlas.createObject","args" to obj("type" to "PROJECT","title" to "一次"))).put(obj("stepId" to "second","actionId" to "missing.operation","args" to JSONObject())))
        assertEquals("PARTIAL",actions.execute(bad).s("status"));bad.getJSONArray("steps").getJSONObject(1).put("actionId","atlas.createObject").put("args",obj("type" to "PROJECT","title" to "重试"));assertEquals("DONE",actions.execute(bad).s("status"));assertEquals(2,db.objects(all=true).size)
    }
    @Test fun crossMidnightSumAndSeriesAgree() {
        val previous=java.util.TimeZone.getDefault();try{java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));val id=metric("ALLOCATION","SUM");actions.single("atlas.record",obj("metricId" to id,"date" to "2026-11-04","startAt" to "2026-11-04T23:00:00Z","endAt" to "2026-11-05T01:00:00Z","zone" to "UTC"));assertEquals("3600",db.aggregate(id,"2026-11-05","2026-11-05").s("value"));val days=db.dailySeries(id,"2026-11-04","2026-11-05");assertEquals(2,days.size);assertTrue(days.all{it.s("value")=="3600"})}finally{java.util.TimeZone.setDefault(previous)}
    }
    @Test fun latestSnapshotAndChangeSumArePairedByDay() {
        val snapshot=metric();val change=metric("CHANGE","SUM")
        actions.single("atlas.record",obj("metricId" to snapshot,"date" to "2026-11-01","occurredAt" to "2026-11-01T00:00:00Z","zone" to "UTC","value" to "60"));actions.single("atlas.record",obj("metricId" to snapshot,"date" to "2026-11-01","occurredAt" to "2026-11-01T01:00:00Z","zone" to "UTC","value" to "62"))
        listOf("3","4").forEach{actions.single("atlas.record",obj("metricId" to change,"date" to "2026-11-01","value" to it))}
        assertEquals("62",db.dailySeries(snapshot,"2026-11-01","2026-11-01").first().s("value"));assertEquals("7",db.dailySeries(change,"2026-11-01","2026-11-01").first().s("value"))
    }
    @Test fun schemaFourMigratesWithoutLosingRecords() {
        val id=metric()
        actions.single("atlas.record",obj("metricId" to id,"value" to "65.5","date" to "2026-11-04"))
        val sql=db.writableDatabase
        sql.setForeignKeyConstraintsEnabled(false)
        sql.beginTransaction()
        try {
            sql.execSQL("DROP TABLE IF EXISTS atlas_versions")
            sql.execSQL("DROP TABLE IF EXISTS atlas_themes")
            sql.execSQL("DROP TABLE IF EXISTS atlas_appearance")
            sql.execSQL("DROP TABLE IF EXISTS atlas_reminders")
            sql.execSQL("DROP TABLE IF EXISTS atlas_preferences")
            sql.execSQL("DROP TABLE IF EXISTS atlas_event_media")
            sql.execSQL("DROP TABLE IF EXISTS $WORKSPACE_FILES")
            sql.execSQL("""CREATE TABLE atlas_timers_v4(
                id TEXT PRIMARY KEY,metric_id TEXT NOT NULL,state TEXT NOT NULL,periods TEXT NOT NULL,
                running_at TEXT,zone TEXT NOT NULL,created_at TEXT NOT NULL,elapsed_start INTEGER,boot_count INTEGER)""")
            sql.execSQL("INSERT INTO atlas_timers_v4 SELECT id,metric_id,state,periods,running_at,zone,created_at,elapsed_start,boot_count FROM atlas_timers")
            sql.execSQL("DROP TABLE atlas_timers")
            sql.execSQL("ALTER TABLE atlas_timers_v4 RENAME TO atlas_timers")
            sql.execSQL("""CREATE TABLE atlas_events_v4(
                id TEXT PRIMARY KEY,raw_input TEXT NOT NULL,source TEXT NOT NULL,
                created_at TEXT NOT NULL,updated_at TEXT NOT NULL,zone TEXT NOT NULL)""")
            sql.execSQL("INSERT INTO atlas_events_v4 SELECT id,raw_input,source,created_at,updated_at,zone FROM atlas_events")
            sql.execSQL("DROP TABLE atlas_events")
            sql.execSQL("ALTER TABLE atlas_events_v4 RENAME TO atlas_events")
            sql.version=4
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
            db.close()
        }
        db=AtlasStore(context,"tests.db")
        actions=Actions(db)
        assertEquals("65.5",db.facts(id).single().s("value"))
        assertEquals(12,db.readableDatabase.version)
        assertTrue(db.query("PRAGMA foreign_key_check").isEmpty())
        assertTrue(db.query("SELECT * FROM atlas_versions").isNotEmpty())
        assertEquals(ThemeDefaults.ID,ThemeRepository(db).current().s("id"))
    }

    @Test fun editingAndDeletingTransferMaintainsBothLegs() {
        fun account(title:String):String=actions.single("atlas.createObject",obj("type" to "METRIC","title" to title,
            "config" to obj("kind" to "CHANGE","unit" to "元","aggregate" to "SUM")))
            .getJSONObject("steps").getJSONObject("result").s("id")
        val from=account("转出流水")
        val to=account("转入流水")
        actions.single("finance.transfer",obj("fromMetricId" to from,"toMetricId" to to,"amount" to "500","date" to "2026-11-04"))
        val id=db.facts(from).first().s("id");actions.single("atlas.editRecord",obj("id" to id,"value" to "-300","date" to "2026-11-05"));assertEquals("300",db.facts(to).first().s("value"));assertEquals("2026-11-05",db.facts(to).first().s("local_date"));db.undo();assertEquals("500",db.facts(to).first().s("value"))
        actions.single("atlas.deleteRecord",obj("id" to id));assertTrue(db.facts(from).isEmpty() && db.facts(to).isEmpty());db.undo();assertEquals(1,db.facts(from).size);assertEquals(1,db.facts(to).size)
    }

    @Test fun compositionChartAndSetChartTypeRejectFakeStylesAndStayConsistent() {
        fun metric(title: String, kind: String = "SNAPSHOT", role: String = "balance"): String =
            actions.single("atlas.createObject", obj(
                "type" to "METRIC", "title" to title,
                "config" to obj("kind" to kind, "unit" to "元", "role" to role)
            )).getJSONObject("steps").getJSONObject("result").s("id")

        val cash = metric("现金余额")
        val wechat = metric("微信余额")
        val alipay = metric("支付宝余额")
        val total = metric("总资产")
        val weight = actions.single("atlas.createObject", obj(
            "type" to "METRIC", "title" to "体重",
            "config" to obj("kind" to "SNAPSHOT", "unit" to "kg", "aggregate" to "LAST_SNAPSHOT")
        )).getJSONObject("steps").getJSONObject("result").s("id")

        val day = "2026-11-16"
        actions.single("atlas.record", obj("metricId" to cash, "value" to "5000", "date" to day))
        actions.single("atlas.record", obj("metricId" to wechat, "value" to "8000", "date" to day))
        actions.single("atlas.record", obj("metricId" to alipay, "value" to "12000", "date" to day))
        actions.single("atlas.record", obj("metricId" to total, "value" to "25000", "date" to day))
        actions.single("atlas.record", obj("metricId" to weight, "value" to "65", "date" to day))

        val compositionView = actions.single("atlas.createView", obj(
            "title" to "总资产占比",
            "components" to JSONArray().put(obj(
                "component" to "chart", "chart" to "ring",
                "metricIds" to JSONArray(listOf(cash, wechat, alipay)),
                "centerMetricId" to total, "date" to day
            ))
        )).getJSONObject("steps").getJSONObject("result").s("id")

        val switched = actions.single("atlas.setChartType", obj("objectId" to compositionView, "chart" to "bar"))
            .getJSONObject("steps").getJSONObject("result")
        assertEquals("bar", switched.s("chart"))
        assertEquals("已切换为柱状图", switched.s("message"))
        val persisted = JSONObject(db.one("atlas_objects", compositionView)!!.s("config"))
        assertEquals("bar", persisted.getJSONArray("components").getJSONObject(0).s("chart"))

        val analyzed = actions.single("atlas.analyze", obj("objectId" to compositionView, "from" to day, "to" to day))
            .getJSONObject("steps").getJSONObject("result").getJSONObject("analysis")
        val chart = analyzed.getJSONArray("charts").getJSONObject(0)
        assertEquals("bar", chart.s("style"))
        assertEquals(3, chart.getJSONArray("slices").length())
        assertEquals("25000", chart.s("value"))

        assertThrows(IllegalArgumentException::class.java) {
            actions.single("atlas.setChartType", obj("objectId" to compositionView, "chart" to "line"))
        }
        val afterRejected = JSONObject(db.one("atlas_objects", compositionView)!!.s("config"))
        assertEquals("bar", afterRejected.getJSONArray("components").getJSONObject(0).s("chart"))

        val snapshotView = actions.single("atlas.createView", obj(
            "title" to "体重趋势",
            "components" to JSONArray().put(obj("component" to "chart", "chart" to "line", "metricId" to weight))
        )).getJSONObject("steps").getJSONObject("result").s("id")
        assertThrows(IllegalArgumentException::class.java) {
            actions.single("atlas.setChartType", obj("objectId" to snapshotView, "chart" to "ring"))
        }
    }

}
