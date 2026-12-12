package com.lifeatlas.app

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.lang.ref.WeakReference
import java.math.BigDecimal
import java.time.*

private class DatabaseCommits {
    @Volatile var epoch = 1L
    val changes = MutableStateFlow<CommittedChange?>(null)
}

private val databases = mutableMapOf<String, WeakReference<DatabaseCommits>>()

private fun databaseCommits(path: String): DatabaseCommits = synchronized(databases) {
    databases.entries.removeAll { it.value.get() == null }
    databases[path]?.get() ?: DatabaseCommits().also { databases[path] = WeakReference(it) }
}

class AtlasStore(val appContext:Context, name:String="lifeatlas.db") : SQLiteOpenHelper(appContext,name,null,13) {
    val tables=listOf("atlas_objects","atlas_themes","atlas_appearance","atlas_versions","atlas_relations","atlas_events","atlas_event_media","atlas_facts","atlas_fields","atlas_plugins","atlas_layout","atlas_timers","atlas_reminders","atlas_workflows","atlas_builds","atlas_operations","atlas_activity_definitions","atlas_preferences",WORKSPACE_FILES,"atlas_plans","atlas_plan_logs","atlas_starlight_ledger","atlas_starlight_rewards")
    private var journal:JSONArray?=null
    private val databaseCommits = databaseCommits(appContext.getDatabasePath(name).absolutePath)
    internal val commits = databaseCommits.changes.asStateFlow()
    override fun onConfigure(db:SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true);db.enableWriteAheadLogging() }
    override fun onCreate(db:SQLiteDatabase) { schema(db) }
    override fun onOpen(db:SQLiteDatabase) {
        super.onOpen(db)
        activityDefinitionSchema(db)
        preferenceSchema(db)
        eventDeletedSchema(db)
        eventMediaSchema(db)
        reminderExtendedSchema(db)
        reclassifyTriggerSchema(db)
        planTablesSchema(db)
        AtlasMigration.ensureMetadataSchema(db)
        if (!db.isReadOnly) {
            runCatching { QuickRecordStore(appContext).ensureMigratedToDatabase(db) }
            runCatching { migrateLegacyPlanWorkspaceIfNeeded(db) }
        }
        val persistedEpoch = AtlasMigration.readPersistedEpoch(db)
        if (persistedEpoch > currentEpoch()) synchronized(databaseCommits) {
            databaseCommits.epoch = maxOf(databaseCommits.epoch, persistedEpoch)
        }
    }
    private fun schema(db:SQLiteDatabase) {
        listOf(
            "CREATE TABLE atlas_objects(id TEXT PRIMARY KEY,parent_id TEXT REFERENCES atlas_objects(id) DEFERRABLE INITIALLY DEFERRED,type TEXT NOT NULL,title TEXT NOT NULL,config TEXT NOT NULL DEFAULT '{}',plugin_id TEXT,revision INTEGER NOT NULL DEFAULT 1,archived INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT NULL,updated_at TEXT NOT NULL)",
            "CREATE INDEX object_parent ON atlas_objects(parent_id,type,archived)",
            "CREATE TABLE atlas_relations(id TEXT PRIMARY KEY,from_id TEXT NOT NULL,to_id TEXT NOT NULL,kind TEXT NOT NULL,UNIQUE(from_id,to_id,kind))",
            "CREATE TABLE atlas_events(id TEXT PRIMARY KEY,raw_input TEXT NOT NULL,source TEXT NOT NULL,created_at TEXT NOT NULL,updated_at TEXT NOT NULL,zone TEXT NOT NULL,local_date TEXT,occurred_at TEXT,precision TEXT NOT NULL DEFAULT 'UNKNOWN',deleted INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE atlas_facts(id TEXT PRIMARY KEY,event_id TEXT NOT NULL REFERENCES atlas_events(id),metric_id TEXT NOT NULL REFERENCES atlas_objects(id),kind TEXT NOT NULL CHECK(kind IN ('SNAPSHOT','CHANGE','ALLOCATION')),value TEXT,local_date TEXT NOT NULL,occurred_at TEXT,start_at TEXT,end_at TEXT,precision TEXT NOT NULL,zone TEXT NOT NULL,fields_json TEXT NOT NULL DEFAULT '{}',deleted INTEGER NOT NULL DEFAULT 0,revision INTEGER NOT NULL DEFAULT 1,created_at TEXT NOT NULL,updated_at TEXT NOT NULL)",
            "CREATE INDEX fact_metric_date ON atlas_facts(metric_id,deleted,local_date,occurred_at,id)",
            "CREATE INDEX fact_date ON atlas_facts(deleted,local_date,id)",
            "CREATE INDEX fact_event ON atlas_facts(event_id)",
            "CREATE TABLE atlas_fields(id TEXT PRIMARY KEY,fact_id TEXT NOT NULL REFERENCES atlas_facts(id),field_id TEXT NOT NULL,value TEXT,type TEXT NOT NULL)",
            "CREATE INDEX field_search ON atlas_fields(field_id,value,fact_id)",
            "CREATE TABLE atlas_plugins(id TEXT PRIMARY KEY,plugin_id TEXT NOT NULL,version INTEGER NOT NULL,manifest TEXT NOT NULL,status TEXT NOT NULL,created_at TEXT NOT NULL,UNIQUE(plugin_id,version))",
            "CREATE TABLE atlas_layout(id TEXT PRIMARY KEY,object_id TEXT NOT NULL,position INTEGER NOT NULL,hidden INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE atlas_timers(id TEXT PRIMARY KEY,metric_id TEXT NOT NULL,state TEXT NOT NULL,periods TEXT NOT NULL,running_at TEXT,zone TEXT NOT NULL,created_at TEXT NOT NULL,elapsed_start INTEGER,boot_count INTEGER,reminder_minutes INTEGER)",
            "CREATE TABLE atlas_workflows(id TEXT PRIMARY KEY,title TEXT NOT NULL,spec TEXT NOT NULL,enabled INTEGER NOT NULL DEFAULT 1)",
            "CREATE TABLE atlas_builds(id TEXT PRIMARY KEY,request TEXT NOT NULL,status TEXT NOT NULL,remote_id TEXT,artifact_url TEXT,detail TEXT,created_at TEXT NOT NULL,updated_at TEXT NOT NULL)",
            "CREATE TABLE atlas_operations(id TEXT PRIMARY KEY,title TEXT NOT NULL,patches TEXT NOT NULL,result TEXT NOT NULL,undone INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT NULL)"
        ).forEach(db::execSQL)
        revisionSchema(db)
        versionSchema(db)
        themeSchema(db)
        reminderSchema(db)
        activityDefinitionSchema(db)
        preferenceSchema(db)
        eventMediaSchema(db)
        planTablesSchema(db)
        AtlasMigration.ensureMetadataSchema(db)
        AtlasMigration.writePersistedEpoch(db, 1L)
        createWorkspaceFilesSchema(db)
    }
    private fun eventMediaSchema(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS atlas_event_media(
                id TEXT PRIMARY KEY,
                event_id TEXT NOT NULL REFERENCES atlas_events(id) DEFERRABLE INITIALLY DEFERRED,
                slot_index INTEGER NOT NULL,
                file_path TEXT NOT NULL,
                caption TEXT NOT NULL DEFAULT '',
                mime_type TEXT NOT NULL DEFAULT 'image/jpeg',
                source_uri TEXT NOT NULL DEFAULT '',
                retention_mode TEXT NOT NULL DEFAULT 'LOCAL_COPY',
                deleted INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS event_media_event ON atlas_event_media(event_id, deleted, slot_index)")
    }
    private fun preferenceSchema(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS atlas_preferences(
                id TEXT PRIMARY KEY, key TEXT NOT NULL UNIQUE, value TEXT NOT NULL,
                label TEXT NOT NULL DEFAULT '', updated_at TEXT NOT NULL
            )
        """.trimIndent())
    }
    private fun eventDeletedSchema(db: SQLiteDatabase) {
        val hasDeleted = db.rawQuery("PRAGMA table_info(atlas_events)", null).use { c ->
            var found = false
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0 && c.getString(nameIdx) == "deleted") {
                    found = true
                    break
                }
            }
            found
        }
        if (!hasDeleted) {
            db.execSQL("ALTER TABLE atlas_events ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0")
        }
    }
    private fun reclassifyTriggerSchema(db: SQLiteDatabase) {
        db.execSQL("CREATE TRIGGER IF NOT EXISTS fact_revision_reclassify AFTER UPDATE OF metric_id ON atlas_facts WHEN OLD.metric_id != NEW.metric_id BEGIN INSERT INTO atlas_revisions VALUES (OLD.metric_id,1) ON CONFLICT(id) DO UPDATE SET revision=revision+1; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS metric_archive_revision AFTER UPDATE OF archived ON atlas_objects WHEN NEW.type='METRIC' BEGIN INSERT INTO atlas_revisions VALUES(NEW.id,1) ON CONFLICT(id) DO UPDATE SET revision=revision+1; END")
    }
    private fun activityDefinitionSchema(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS atlas_activity_definitions(
                id TEXT PRIMARY KEY, activity TEXT NOT NULL UNIQUE, spec TEXT NOT NULL,
                created_at TEXT NOT NULL, updated_at TEXT NOT NULL
            )
        """.trimIndent())
    }
    private fun reminderSchema(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS atlas_reminders(
                id TEXT PRIMARY KEY, title TEXT NOT NULL, local_date TEXT NOT NULL, local_time TEXT NOT NULL,
                zone TEXT NOT NULL, daily INTEGER NOT NULL DEFAULT 0, enabled INTEGER NOT NULL DEFAULT 1,
                repeat_rule TEXT NOT NULL DEFAULT '', metric_id TEXT NOT NULL DEFAULT '', quick_value TEXT NOT NULL DEFAULT '',
                alarm_mode INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL, updated_at TEXT NOT NULL
            )
        """.trimIndent())
    }
    private fun reminderExtendedSchema(db: SQLiteDatabase) {
        val cols = db.rawQuery("PRAGMA table_info(atlas_reminders)", null).use { c ->
            val names = mutableSetOf<String>()
            val idx = c.getColumnIndex("name")
            while (c.moveToNext()) if (idx >= 0) names.add(c.getString(idx))
            names
        }
        if (cols.isEmpty()) return
        if ("repeat_rule" !in cols) db.execSQL("ALTER TABLE atlas_reminders ADD COLUMN repeat_rule TEXT NOT NULL DEFAULT ''")
        if ("metric_id" !in cols) db.execSQL("ALTER TABLE atlas_reminders ADD COLUMN metric_id TEXT NOT NULL DEFAULT ''")
        if ("quick_value" !in cols) db.execSQL("ALTER TABLE atlas_reminders ADD COLUMN quick_value TEXT NOT NULL DEFAULT ''")
        if ("alarm_mode" !in cols) db.execSQL("ALTER TABLE atlas_reminders ADD COLUMN alarm_mode INTEGER NOT NULL DEFAULT 1")
    }
    private fun themeSchema(db:SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS fact_interval ON atlas_facts(metric_id,deleted,start_at,end_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS event_date ON atlas_events(local_date,id)")
        db.execSQL("CREATE TABLE atlas_themes(id TEXT PRIMARY KEY,title TEXT NOT NULL,config TEXT NOT NULL,created_at TEXT NOT NULL,updated_at TEXT NOT NULL)")
        db.execSQL("CREATE TABLE atlas_appearance(id TEXT PRIMARY KEY,theme_id TEXT NOT NULL,mode TEXT NOT NULL,compact INTEGER NOT NULL DEFAULT 0)")
    }
    private fun versionSchema(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE atlas_versions(id TEXT PRIMARY KEY,object_id TEXT NOT NULL REFERENCES atlas_objects(id) DEFERRABLE INITIALLY DEFERRED,revision INTEGER NOT NULL,snapshot TEXT NOT NULL,created_at TEXT NOT NULL,UNIQUE(object_id,revision))")
    }
    private fun seedVersions(db:SQLiteDatabase) {
        db.rawQuery("SELECT * FROM atlas_objects",null).use{c->while(c.moveToNext()){val r=row(c);db.insertWithOnConflict("atlas_versions",null,cv(obj("id" to "${r.s("id")}@${r.optLong("revision",1)}","object_id" to r.s("id"),"revision" to r.optLong("revision",1),"snapshot" to r.toString(),"created_at" to r.s("updated_at"))),SQLiteDatabase.CONFLICT_IGNORE)}}
    }
    private fun revisionSchema(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE atlas_revisions(id TEXT PRIMARY KEY,revision INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE atlas_aggregates(id TEXT PRIMARY KEY,metric_id TEXT NOT NULL,revision INTEGER NOT NULL,result TEXT NOT NULL)")
        listOf("INSERT" to "NEW", "UPDATE" to "NEW", "DELETE" to "OLD").forEach{(event,row)->db.execSQL("CREATE TRIGGER fact_revision_${event.lowercase()} AFTER $event ON atlas_facts BEGIN INSERT INTO atlas_revisions VALUES ($row.metric_id,1) ON CONFLICT(id) DO UPDATE SET revision=revision+1; END")}
        db.execSQL("CREATE TRIGGER metric_revision AFTER UPDATE OF config ON atlas_objects WHEN NEW.type='METRIC' BEGIN INSERT INTO atlas_revisions VALUES(NEW.id,1) ON CONFLICT(id) DO UPDATE SET revision=revision+1; END")
        reclassifyTriggerSchema(db)
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) {
        if(oldVersion==1) {
            schema(db)
            db.execSQL("INSERT INTO atlas_objects(id,type,title,created_at,updated_at) SELECT id,'PROJECT',title,created_at,created_at FROM projects")
            db.rawQuery("SELECT id,project_id,title,kind,unit FROM metrics",null).use { c->while(c.moveToNext()) {
                val t=now();db.insertOrThrow("atlas_objects",null,cv(obj("id" to c.getString(0),"parent_id" to c.getString(1),"type" to "METRIC","title" to c.getString(2),"config" to obj("kind" to c.getString(3),"unit" to c.getString(4),"aggregate" to if(c.getString(3)=="SNAPSHOT") "LAST_SNAPSHOT" else "SUM").toString(),"created_at" to t,"updated_at" to t)))
            } }
            db.execSQL("INSERT INTO atlas_events(id,raw_input,source,created_at,updated_at,zone) SELECT id,'','legacy',recorded_at,recorded_at,zone FROM events")
            db.execSQL("INSERT INTO atlas_facts(id,event_id,metric_id,kind,value,local_date,precision,zone,created_at,updated_at) SELECT id,event_id,metric_id,kind,value,local_date,'DATE',zone,created_at,updated_at FROM records")
        } else {
            require(oldVersion in 2..12) { "缺少数据库迁移：$oldVersion → $newVersion" }
            if (oldVersion == 2) revisionSchema(db)
            if (oldVersion <= 3) {
                db.execSQL("ALTER TABLE atlas_timers ADD COLUMN elapsed_start INTEGER")
                db.execSQL("ALTER TABLE atlas_timers ADD COLUMN boot_count INTEGER")
            }
            if (oldVersion <= 4) {
                db.execSQL("ALTER TABLE atlas_events ADD COLUMN local_date TEXT")
                db.execSQL("ALTER TABLE atlas_events ADD COLUMN occurred_at TEXT")
                db.execSQL("ALTER TABLE atlas_events ADD COLUMN precision TEXT NOT NULL DEFAULT 'UNKNOWN'")
            }
            if (oldVersion <= 5) versionSchema(db)
            if (oldVersion <= 6) themeSchema(db)
            if (oldVersion <= 7) {
                db.execSQL("ALTER TABLE atlas_timers ADD COLUMN reminder_minutes INTEGER")
                reminderSchema(db)
            }
            if (oldVersion <= 8) {
                preferenceSchema(db)
            }
        }
        if (oldVersion <= 9) {
            eventMediaSchema(db)
            AtlasMigration.runV10Maintenance(db)
        }
        db.execSQL("DROP TABLE IF EXISTS atlas_balance_projections")
        db.delete("atlas_aggregates", null, null)
        createWorkspaceFilesSchema(db)
        planTablesSchema(db)
        migrateLegacyPlanWorkspaceIfNeeded(db)
        seedVersions(db)
    }
    private fun cv(j:JSONObject)=ContentValues().apply { j.keys().forEach { k-> val v=j.get(k);when {v==JSONObject.NULL->putNull(k);v is Int->put(k,v);v is Long->put(k,v);else->put(k,v.toString())} } }
    private fun row(c:Cursor):JSONObject=JSONObject().apply {c.columnNames.forEachIndexed {i,k-> put(k,if(c.isNull(i)) JSONObject.NULL else when(c.getType(i)){Cursor.FIELD_TYPE_INTEGER->c.getLong(i);Cursor.FIELD_TYPE_FLOAT->c.getDouble(i);else->c.getString(i)})} }
    fun query(sql:String,args:Array<String>?=null):List<JSONObject> = readableDatabase.rawQuery(sql,args).use {c->buildList {while(c.moveToNext()) add(row(c))} }
    fun one(table:String,id:String):JSONObject? {require(table in tables);return query("SELECT * FROM $table WHERE id=?",arrayOf(id)).firstOrNull()}
    fun objects(parent:String?=null,all:Boolean=false):List<JSONObject> = if(all) query("SELECT * FROM atlas_objects WHERE archived=0 ORDER BY title LIMIT 500") else query("SELECT * FROM atlas_objects WHERE archived=0 AND ${if(parent==null) "parent_id IS NULL" else "parent_id=?"} ORDER BY type,title LIMIT 200",parent?.let{arrayOf(it)})
    fun metrics()=query("SELECT * FROM atlas_objects WHERE type='METRIC' AND archived=0 ORDER BY title,id")
    fun activityDefinition(activity: String): JSONObject? =
        query("SELECT * FROM atlas_activity_definitions WHERE activity=?", arrayOf(activity)).firstOrNull()
    fun allActivityDefinitions(): List<JSONObject> =
        query("SELECT * FROM atlas_activity_definitions ORDER BY updated_at DESC")
    fun saveActivityDefinition(activity: String, spec: JSONObject): JSONObject {
        val existing = activityDefinition(activity)
        val id = existing?.s("id") ?: uid()
        val t = now()
        val row = obj("id" to id, "activity" to activity, "spec" to spec.toString(), "created_at" to (existing?.s("created_at") ?: t), "updated_at" to t)
        put("atlas_activity_definitions", row)
        return row
    }
    fun updateActivityDefinitionMetricTitle(metricId: String, newTitle: String) {
        val all = allActivityDefinitions()
        for (row in all) {
            val spec = JSONObject(row.s("spec", "{}"))
            val dims = spec.optJSONArray("dimensions") ?: continue
            var changed = false
            for (i in 0 until dims.length()) {
                val dim = dims.getJSONObject(i)
                if (dim.s("metricId") == metricId) {
                    dim.put("metricTitle", newTitle)
                    changed = true
                }
            }
            if (changed) {
                row.put("spec", spec.toString())
                row.put("updated_at", now())
                put("atlas_activity_definitions", row)
            }
        }
    }
    fun reminders() = query("SELECT * FROM atlas_reminders ORDER BY enabled DESC, local_date, local_time, id")
    fun preferences(): List<JSONObject> = query("SELECT key, value, label, updated_at FROM atlas_preferences ORDER BY updated_at DESC, key")
    fun userMemories(): List<JSONObject> =
        query("SELECT key, value, label, updated_at FROM atlas_preferences WHERE key LIKE ? ORDER BY updated_at DESC, key", arrayOf("memory.%"))
    fun sessionHandoff(): String = preference("internal.session_handoff").orEmpty()
    fun saveSessionHandoff(summary: String) = synchronized(this) {
        val clean = summary.trim().take(4000)
        if (clean.isBlank()) {
            writableDatabase.delete("atlas_preferences", "key=?", arrayOf("internal.session_handoff"))
            return@synchronized
        }
        val cv = android.content.ContentValues().apply {
            put("id", "internal.session_handoff")
            put("key", "internal.session_handoff")
            put("value", clean)
            put("label", "内部会话交接")
            put("updated_at", now())
        }
        writableDatabase.insertWithOnConflict("atlas_preferences", null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
    }
    fun clearSessionHandoff() = synchronized(this) {
        writableDatabase.delete("atlas_preferences", "key=?", arrayOf("internal.session_handoff"))
    }
    fun preference(key: String): String? =
        query("SELECT value FROM atlas_preferences WHERE key=?", arrayOf(key)).firstOrNull()?.s("value")

    /**
     * 解析收支默认关联账户（优先系统偏好 default_account_id / default_account_name，
     * 其次匹配用户明确通过长期记忆保存的默认账户规则如 memory.daily_expense_account）。
     */
    internal fun resolveConfiguredDefaultAccountRef(role: String = ""): String {
        val prefId = preference(DataLogicContracts.PREF_DEFAULT_ACCOUNT_ID).orEmpty().trim()
        val validPrefId = prefId.takeIf { pid ->
            pid.isNotBlank() && one("atlas_objects", pid)?.let {
                it.s("type") == "METRIC" && it.optInt("archived") == 0
            } == true
        }.orEmpty()
        if (validPrefId.isNotBlank()) return validPrefId
        val prefName = preference(DataLogicContracts.PREF_DEFAULT_ACCOUNT_NAME).orEmpty().trim()
        if (prefName.isNotBlank()) return prefName
        val balanceAccounts = query("SELECT id, title, config FROM atlas_objects WHERE type='METRIC' AND archived=0")
            .mapNotNull { m ->
                val cfg = runCatching { JSONObject(m.s("config", "{}")) }.getOrNull() ?: return@mapNotNull null
                if (cfg.s("role") == "balance" && Units.currency(cfg.s("unit")) == "CNY") {
                    m.s("id") to m.s("title")
                } else null
            }
        if (balanceAccounts.isEmpty()) return ""
        return inferAccountFromMemoryEntries(userMemories(), balanceAccounts, role)
    }

    /**
     * 为快捷记录与手工表单预选默认账户（清晰可见且可随时点选切换或取消绑定）：
     * 1) 已配置系统默认账户或长期记忆默认账户；
     * 2) 仅存在唯一活跃余额账户时自动预选；
     * 3) 依据最近 20 笔收支最常/最近关联的活跃余额账户。
     */
    internal fun inferDefaultAccountForUi(role: String = ""): String {
        val balanceAccounts = query("SELECT id, title, config FROM atlas_objects WHERE type='METRIC' AND archived=0 ORDER BY title, id")
            .mapNotNull { m ->
                val cfg = runCatching { JSONObject(m.s("config", "{}")) }.getOrNull() ?: return@mapNotNull null
                if (cfg.s("role") == "balance" && Units.currency(cfg.s("unit")) == "CNY") {
                    m.s("id") to m.s("title")
                } else null
            }
        if (balanceAccounts.isEmpty()) return ""
        val configured = resolveConfiguredDefaultAccountRef(role)
        if (configured.isNotBlank()) {
            val byId = balanceAccounts.firstOrNull { it.first == configured }?.second
            if (!byId.isNullOrBlank()) return normalizeAccountBaseName(byId)
            val normConfigured = normalizeAccountBaseName(configured)
            val byName = balanceAccounts.firstOrNull {
                it.second.equals(configured, ignoreCase = true) ||
                    normalizeAccountBaseName(it.second).equals(normConfigured, ignoreCase = true)
            }?.second
            if (!byName.isNullOrBlank()) return normalizeAccountBaseName(byName)
        }
        if (balanceAccounts.size == 1) return normalizeAccountBaseName(balanceAccounts.single().second)
        val validNames = balanceAccounts.associate { normalizeAccountBaseName(it.second).lowercase() to normalizeAccountBaseName(it.second) }
        val recentFacts = query(
            """
            SELECT f.fields_json FROM atlas_facts f
            JOIN atlas_objects o ON o.id = f.metric_id
            WHERE f.deleted = 0 AND o.archived = 0
            ORDER BY f.created_at DESC, f.rowid DESC LIMIT 40
            """.trimIndent()
        )
        val counts = linkedMapOf<String, Int>()
        for (row in recentFacts) {
            val fields = runCatching { JSONObject(row.s("fields_json", "{}")) }.getOrNull() ?: continue
            val acc = fields.s("account").ifBlank { fields.s("accountName") }.trim()
            if (acc.isBlank()) continue
            val matched = validNames[normalizeAccountBaseName(acc).lowercase()] ?: continue
            counts[matched] = (counts[matched] ?: 0) + 1
        }
        return counts.maxByOrNull { it.value }?.key.orEmpty()
    }
    fun metricLatestStats(): Map<String, JSONObject> = query("""
        SELECT metric_id, COUNT(*) cnt, MAX(local_date) latest_date
        FROM atlas_facts WHERE deleted=0 GROUP BY metric_id
    """.trimIndent()).associateBy { it.s("metric_id") }
    fun latestFactForMetric(metricId: String): JSONObject? = query("""
        SELECT value, local_date, occurred_at, start_at, end_at, fields_json
        FROM atlas_facts WHERE metric_id=? AND deleted=0 AND value IS NOT NULL
        ORDER BY local_date DESC, COALESCE(occurred_at, start_at, created_at) DESC, created_at DESC, rowid DESC LIMIT 1
    """.trimIndent(), arrayOf(metricId)).firstOrNull()
    fun timerReminderMinutes(metricId: String): Int? = query("""
        SELECT reminder_minutes FROM atlas_timers WHERE metric_id = ? AND reminder_minutes IS NOT NULL
        ORDER BY created_at DESC, id DESC LIMIT 1
    """.trimIndent(), arrayOf(metricId)).firstOrNull()?.optInt("reminder_minutes")
    fun config(id:String)=JSONObject(one("atlas_objects",id)?.s("config") ?: error("对象不存在"))
    fun put(table:String,row:JSONObject) {
        require(table in tables && table!="atlas_operations");val j=journal ?: error("写入必须经过操作事务");val id=row.getString("id");val before=one(table,id)
        if(table=="atlas_objects" && before!=null && row.optLong("revision",1)<=before.optLong("revision",1))row.put("revision",before.optLong("revision",1)+1)
        j.put(obj("table" to table,"id" to id,"before" to before,"after" to row))
        if(before==null) writableDatabase.insertOrThrow(table,null,cv(row)) else writableDatabase.update(table,cv(row),"id=?",arrayOf(id))
        if(table=="atlas_objects")put("atlas_versions",obj("id" to "$id@${row.optLong("revision",1)}","object_id" to id,"revision" to row.optLong("revision",1),"snapshot" to row.toString(),"created_at" to row.s("updated_at",now())))
    }
    fun remove(table:String,id:String) {
        require(table in tables && table!="atlas_operations");val j=journal ?: error("写入必须经过操作事务");val before=one(table,id) ?: return
        j.put(obj("table" to table,"id" to id,"before" to before,"after" to null));writableDatabase.delete(table,"id=?",arrayOf(id))
    }
    fun <T> savepoint(block:()->T):T {
        val j=journal ?: error("需要操作事务");val length=j.length();writableDatabase.execSQL("SAVEPOINT import_row")
        try{val result=block();writableDatabase.execSQL("RELEASE SAVEPOINT import_row");return result}catch(e:Exception){writableDatabase.execSQL("ROLLBACK TO SAVEPOINT import_row");writableDatabase.execSQL("RELEASE SAVEPOINT import_row");while(j.length()>length)j.remove(j.length()-1);throw e}
    }
    private fun restore(table:String,id:String,row:JSONObject?) { if(row==null) writableDatabase.delete(table,"id=?",arrayOf(id)) else {val existing=one(table,id);if(existing==null) writableDatabase.insertOrThrow(table,null,cv(row)) else writableDatabase.update(table,cv(row),"id=?",arrayOf(id))} }

    internal fun explicitCompositeCarrierIds(): Set<String> {
        val ids = hashSetOf<String>()
        query("SELECT to_id FROM atlas_relations WHERE kind=?", arrayOf(DataLogicContracts.REL_COMPOSITE_CARRIER))
            .forEach { ids.add(it.s("to_id")) }
        query("SELECT id, config FROM atlas_objects WHERE type='METRIC' AND archived=0").forEach { row ->
            val cfg = runCatching { JSONObject(row.s("config", "{}")) }.getOrNull()
            if (cfg != null && (cfg.s("compositeGroupId").isNotBlank() || cfg.optBoolean("isCompositeGroup"))) {
                ids.add(row.s("id"))
            }
        }
        return ids
    }

    internal fun currentEpoch(): Long = databaseCommits.epoch

    private var directMutationInTx: Boolean = false

    internal fun inAtlasTransaction(): Boolean = journal != null

    internal fun notifyDirectMutationInTransaction() {
        if (journal != null) directMutationInTx = true
    }

    internal fun <T> readDataset(block: () -> T): T =
        synchronized(this) { synchronized(databaseCommits, block) }

    internal fun publishCommit(change: CommittedChange) {
        databaseCommits.epoch = change.datasetEpoch
        databaseCommits.changes.value = change
    }

    private fun touchedReceiptIds(patches: List<JSONObject>): Set<String> = buildSet {
        for (patch in patches) {
            when (patch.s("table")) {
                "atlas_facts", "atlas_events" -> add(patch.s("id"))
                "atlas_event_media" -> {
                    val row = patch.optJSONObject("after") ?: patch.optJSONObject("before")
                    row?.s("event_id")?.takeIf(String::isNotBlank)?.let(::add)
                }
            }
        }
    }

    private fun committedChange(
        requestId: String,
        nextEpoch: Long,
        patches: List<JSONObject>,
        forceFullRefresh: Boolean = false
    ): CommittedChange =
        CommittedChange(requestId, nextEpoch, touchedReceiptIds(patches).takeUnless {
            forceFullRefresh || patches.any { patch -> patch.s("table") == "atlas_objects" }
        })

    fun transact(title:String,requestId:String=uid(),includeInUndo:Boolean=true,block:()->JSONObject):JSONObject = readDataset {
        one("atlas_operations",requestId)?.let { return@readDataset JSONObject(it.s("result")) }
        require(journal==null);val db=writableDatabase;db.beginTransaction();journal=JSONArray();directMutationInTx=false
        var change: CommittedChange? = null
        val result = try {
            val output=block();val patches=journal!!
            val patchList = patches.objects()
            require(patchList.filter { it.s("table") == WORKSPACE_FILES }.sumOf { it.toString().length } <= 900_000) {
                "文件变更过大，请分次保存"
            }
            val hasFactsPatch = patchList.any { it.s("table") in setOf("atlas_facts", "atlas_fields") }
            if (hasFactsPatch) {
                AtlasMigration.recomputeExactAutoLegFolding(db)
            }
            val hadDirectMutation = directMutationInTx
            if (patchList.isNotEmpty() || hadDirectMutation) {
                val nextEpoch = AtlasMigration.bumpPersistedEpoch(db, currentEpoch() + 1L)
                change = committedChange(requestId, nextEpoch, patchList, forceFullRefresh = hadDirectMutation)
            }
            if (output.has("steps") && output.s("status") == "DONE") {
                output.put("datasetEpoch", change?.datasetEpoch ?: currentEpoch())
            }
            // Preserve redo only until the next actual mutation.
            if(includeInUndo && patches.length()>0) db.execSQL("UPDATE atlas_operations SET undone=2 WHERE undone=1")
            db.insertOrThrow("atlas_operations",null,cv(obj("id" to requestId,"title" to title,
                "patches" to if (includeInUndo) patches.toString() else "[]","result" to output.toString(),"undone" to 0,"created_at" to now())))
            db.setTransactionSuccessful()
            output
        } finally {directMutationInTx=false;journal=null;db.endTransaction()}
        change?.let(::publishCommit)
        result
    }
    @Synchronized fun undo(redo:Boolean=false,expectedChange:String="",targetHint:String=""):String {
        return undoWithTouchedIds(redo, expectedChange, targetHint).first
    }

    @Synchronized fun undoAvailability(): Pair<Boolean, Boolean> {
        val canUndo = query("SELECT 1 FROM atlas_operations WHERE undone=0 AND patches!='[]' LIMIT 1").isNotEmpty()
        val canRedo = query("SELECT 1 FROM atlas_operations WHERE undone=1 AND patches!='[]' LIMIT 1").isNotEmpty()
        return canUndo to canRedo
    }

    fun undoWithTouchedIds(redo:Boolean=false,expectedChange:String="",targetHint:String=""):Pair<String, Set<String>> = readDataset {
        val op=query("SELECT * FROM atlas_operations WHERE undone=? AND patches!='[]' ORDER BY created_at ${if(redo) "ASC" else "DESC"}, rowid ${if(redo) "ASC" else "DESC"} LIMIT 1",arrayOf(if(redo) "1" else "0")).firstOrNull() ?: error(if(redo) "没有可恢复操作" else "没有可撤销操作")
        val patches=JSONArray(op.s("patches")).objects()
        if(expectedChange.isNotBlank()) {
            val records = patches.filter { it.s("table")=="atlas_facts" }
            val events = patches.filter { it.s("table")=="atlas_events" }
            val factMatches = records.isNotEmpty() && (expectedChange!="edit" || records.size==1) &&
                patches.all{it.s("table") in setOf("atlas_facts","atlas_fields","atlas_events")} &&
                records.all { patch ->
                    val before=patch.optJSONObject("before") ?: return@all false
                    val after=patch.optJSONObject("after") ?: return@all false
                    when(expectedChange) {
                        "delete" -> before.optInt("deleted")==0 && after.optInt("deleted")==1
                        "edit" -> before.optInt("deleted")==0 && after.optInt("deleted")==0 &&
                            before.optLong("revision")!=after.optLong("revision")
                        else -> false
                    }
                }
            val eventMatches = expectedChange == "delete" && records.isEmpty() && events.isNotEmpty() &&
                patches.all { it.s("table") == "atlas_events" } &&
                events.all { patch ->
                    val before = patch.optJSONObject("before") ?: return@all false
                    val after = patch.optJSONObject("after") ?: return@all false
                    (before.optInt("deleted") == 0 && after.optInt("deleted") == 1) ||
                        (before.s("source") == "text" && after.s("source") == "group")
                }
            require((factMatches || eventMatches) &&
                (targetHint.isBlank() || op.s("title").contains(targetHint))) {"最近的操作与这条撤销请求不一致"}
        }
        val changes=if(redo) patches else patches.reversed()
        val db=writableDatabase;db.beginTransaction()
        val change = try {
            val side = if (redo) "after" else "before"
            changes.forEach { p ->
                val table = p.getString("table")
                val id = p.getString("id")
                require(table in tables)
                val target = p.optJSONObject(side)
                restore(table, id, target)
            }
            if (patches.any { it.s("table") in setOf("atlas_facts", "atlas_fields") }) {
                AtlasMigration.recomputeExactAutoLegFolding(db)
            }
            val nextEpoch = AtlasMigration.bumpPersistedEpoch(db, currentEpoch() + 1L)
            db.execSQL("UPDATE atlas_operations SET undone=? WHERE id=?",arrayOf(if(redo) 0 else 1,op.getString("id")))
            val change = committedChange(op.s("id"), nextEpoch, patches)
            db.setTransactionSuccessful()
            change
        } finally { db.endTransaction() }
        publishCommit(change)
        op.s("title") to (change.receiptIds ?: touchedReceiptIds(patches))
    }
    internal fun isAccountChangeMetric(metricId: String): Boolean {
        if (metricId.isBlank()) return false
        val row = one("atlas_objects", metricId) ?: return false
        return runCatching { JSONObject(row.s("config", "{}")) }.getOrNull()?.s("role") == "accountChange"
    }

    /** Hides legacy mirror _accountAutoLeg rows whose exact BigDecimal value matches a live primary fact on date. */
    internal fun nonFoldedAutoLegSql(alias: String): String = """
        NOT (
            EXISTS(SELECT 1 FROM atlas_fields al WHERE al.id=$alias.id||':_accountAutoLeg' AND al.value='true')
            AND EXISTS(SELECT 1 FROM atlas_fields af WHERE af.id=$alias.id||':_autoLegFolded' AND af.value='exact')
        )
    """.trimIndent()

    /** Matches facts directly recorded on metricId, plus canonical income/expense facts linked to an accountChange metric without an active mirror leg. */
    internal fun metricFactsSql(alias: String, metricId: String): Pair<String, List<String>> {
        if (!isAccountChangeMetric(metricId)) return "$alias.metric_id=?" to listOf(metricId)
        val sql = """
            ($alias.metric_id=? OR (
                EXISTS(SELECT 1 FROM atlas_fields am WHERE am.id=$alias.id||':_accountMetricId' AND am.value=?)
                AND NOT EXISTS(SELECT 1 FROM atlas_fields flow WHERE flow.id=$alias.id||':flow' AND flow.value='transfer')
                AND NOT EXISTS(
                    SELECT 1 FROM atlas_fields lar
                    JOIN atlas_facts leg ON leg.id=lar.value
                    WHERE lar.id=$alias.id||':_linkedAccountRecordId' AND leg.metric_id=? AND leg.deleted=0
                )
            ))
        """.trimIndent()
        return sql to listOf(metricId, metricId, metricId)
    }

    fun facts(metric:String?=null,from:String="0001-01-01",to:String="9999-12-31",offset:Int=0,limit:Int=50,includeDeleted:Boolean=false):List<JSONObject> {
        val (metricWhere, metricArgs) = if (metric == null) nonFoldedAutoLegSql("f") to emptyList()
            else metricFactsSql("f", metric)
        val sql="SELECT f.*,o.title metric_title FROM atlas_facts f JOIN atlas_objects o ON o.id=f.metric_id WHERE ${if(includeDeleted) "1=1" else "f.deleted=0"} AND f.local_date>=? AND f.local_date<=? AND $metricWhere ORDER BY f.local_date DESC,f.id DESC LIMIT ? OFFSET ?"
        val args=(listOf(from,to)+metricArgs+listOf(limit.coerceIn(1,500).toString(),offset.coerceAtLeast(0).toString())).toTypedArray()
        return query(sql,args).map{r->val raw=r.s("value").takeIf{it.isNotEmpty()}?.let(::decimal);val value=resolvedRecordValue(raw,JSONObject(r.s("fields_json")),config(r.s("metric_id")));r.put("raw_value",raw?.toPlainString() ?: JSONObject.NULL);r.put("value",value?.toPlainString() ?: JSONObject.NULL);if(raw!=null && value==null)r.put("calculationError",true);r}

    }

    internal fun recentRecordOperations():List<JSONObject> {
        val operations=query("""
            SELECT title, created_at, patches FROM atlas_operations
            WHERE undone=0 AND patches LIKE '%"table":"atlas_facts"%'
            ORDER BY created_at DESC, rowid DESC LIMIT 12
        """.trimIndent())
        return operations.mapNotNull { operation ->
            val touched=JSONArray(operation.s("patches")).objects()
                .filter{it.s("table")=="atlas_facts"}.map{it.s("id")}.distinct()
            if(touched.isEmpty()) return@mapNotNull null
            val ids=touched.take(12)
            val marks=ids.joinToString(","){"?"}
            val rows=query("""
                SELECT f.*, o.title metric_title, o.config metric_config, e.raw_input event_input
                FROM atlas_facts f
                JOIN atlas_objects o ON o.id=f.metric_id
                LEFT JOIN atlas_events e ON e.id=f.event_id
                WHERE f.id IN ($marks) AND f.deleted=0 AND o.archived=0 AND ${nonFoldedAutoLegSql("f")}
            """.trimIndent(),ids.toTypedArray()).associateBy{it.s("id")}
            val records=ids.mapNotNull{rows[it]}.map { row ->
                val config=JSONObject(row.s("metric_config"))
                val fields=JSONObject(row.s("fields_json"))
                val value=resolvedRecordValue(row.s("value").toBigDecimalOrNull(),fields,config)
                row.put("value",value?.stripTrailingZeros()?.toPlainString() ?: JSONObject.NULL)
                row.put("unit",config.s("unit"))
                row.put("incomplete", value == null || fields.optBoolean("_incomplete"))
            }
            if (records.isEmpty()) return@mapNotNull null
            obj("title" to operation.s("title"),"at" to operation.s("created_at"),
                "affectedCount" to touched.size,"records" to JSONArray(records))
        }.take(8)
    }
    internal fun subjectFilterSql(
        alias: String,
        subjectFilter: String,
        roleFilter: String,
        targetUnit: String = ""
    ): Pair<String, List<String>> {
        val cleanSubject = subjectFilter.trim()
        val cleanRole = roleFilter.trim()
        val cleanUnit = targetUnit.trim()
        if (cleanSubject.isEmpty() && cleanRole.isEmpty() && cleanUnit.isEmpty()) return "" to emptyList()
        val clauses = mutableListOf<String>()
        val sqlArgs = mutableListOf<String>()
        if (cleanRole.isNotBlank()) {
            clauses += """instr(subj_obj.config, '"role":"' || ? || '"') > 0"""
            sqlArgs += cleanRole
            if (cleanRole in setOf("income", "expense")) {
                clauses += "NOT EXISTS (SELECT 1 FROM atlas_fields tf WHERE tf.id = $alias.id || ':flow' AND tf.value = 'transfer')"
            }
        }
        if (cleanUnit.isNotBlank()) {
            val units = Units.sameDimensionUnits(cleanUnit).toList()
            if (units.isNotEmpty()) {
                val unitChecks = units.joinToString(" OR ") { """instr(subj_obj.config, '"unit":"' || ? || '"') > 0""" }
                clauses += "($unitChecks)"
                sqlArgs += units
            }
        }
        when (cleanSubject) {
            "" -> Unit
            "meal", "餐饮", "餐", "饭", "正餐", "餐费" -> {
                clauses += """
                    (
                        EXISTS (
                            SELECT 1 FROM atlas_fields sg
                            WHERE sg.id = $alias.id || ':_semanticGroup' AND sg.value = 'meal'
                        )
                        OR (
                            NOT EXISTS (
                                SELECT 1 FROM atlas_fields sg2
                                WHERE sg2.id = $alias.id || ':_semanticGroup' AND sg2.value != '' AND sg2.value != 'meal'
                            )
                            AND (
                                subj_obj.title IN ('餐饮', '餐饮支出', '伙食费', '餐费', '饮食热量')
                                OR EXISTS (
                                    SELECT 1 FROM atlas_fields rt
                                    WHERE rt.id = $alias.id || ':_recordTitle'
                                      AND rt.value IN ('早餐', '早饭', '午餐', '午饭', '中饭', '中午饭', '晚餐', '晚饭', '夜宵', '吃饭', '聚餐', '用餐')
                                )
                            )
                        )
                    )
                """.trimIndent()
            }
            else -> {
                clauses += """
                    (
                        instr(lower(subj_obj.title), lower(?)) > 0
                        OR EXISTS (
                            SELECT 1 FROM atlas_fields rt
                            WHERE rt.id = $alias.id || ':_recordTitle' AND instr(lower(rt.value), lower(?)) > 0
                        )
                    )
                """.trimIndent()
                sqlArgs += cleanSubject
                sqlArgs += cleanSubject
            }
        }
        val sql = """
            AND EXISTS (
                SELECT 1 FROM atlas_objects subj_obj
                WHERE subj_obj.id = $alias.metric_id AND subj_obj.archived = 0
                  AND ${clauses.joinToString(" AND ")}
            )
        """.trimIndent().prependIndent(" ")
        return sql to sqlArgs
    }

    internal fun matchesUnitDimension(metricConfig: JSONObject, targetUnit: String): Boolean {
        val cleanTarget = targetUnit.trim()
        if (cleanTarget.isEmpty()) return true
        val metricUnit = metricConfig.s("unit").trim()
        if (metricUnit.isEmpty()) return false
        if (metricUnit == cleanTarget) return true
        val targetCurr = Units.currency(cleanTarget)
        val metricCurr = Units.currency(metricUnit)
        if (targetCurr == "CNY" || metricCurr == "CNY") return targetCurr == metricCurr
        val targetDim = Units.dimension(cleanTarget)
        val metricDim = Units.dimension(metricUnit)
        return targetDim != null && targetDim == metricDim
    }

    internal fun factFilterClause(
        alias: String,
        metricId: String?,
        subjectFilter: String = "",
        roleFilter: String = "",
        targetUnit: String = "",
        keyword: String = "",
        recordId: String = "",
        requireValue: Boolean = false
    ): Pair<String, List<String>> {
        val (metricPredicate, metricArgs) = if (metricId == null) nonFoldedAutoLegSql(alias) to emptyList()
            else metricFactsSql(alias, metricId)
        val (subjectSql, subjectArgs) = subjectFilterSql(alias, subjectFilter, roleFilter, targetUnit)
        val companionDiningPerson = Regex("^(?:和|跟|与|同)?(.+?)(?:一起)?(?:吃饭|用餐|聚餐|早饭|午饭|晚饭|早餐|午餐|晚餐|夜宵)$")
            .matchEntire(keyword.trim())?.groupValues?.get(1)?.trim().orEmpty()
        val sqlArgs = mutableListOf<String>()
        sqlArgs += metricArgs
        sqlArgs += subjectArgs
        val sql = buildString {
            append(" AND ").append(metricPredicate)
            if (requireValue) append(" AND $alias.value IS NOT NULL AND $alias.value != ''")
            if (subjectSql.isNotBlank()) append("\n").append(subjectSql)
            if (recordId.isNotBlank()) {
                append(" AND $alias.id = ?")
                sqlArgs += recordId
            }
            if (keyword.isNotBlank()) {
                if (companionDiningPerson.isNotBlank()) {
                    append("""
                        AND EXISTS (SELECT 1 FROM atlas_objects searched
                            LEFT JOIN atlas_events described ON described.id = $alias.event_id
                            WHERE searched.id = $alias.metric_id AND (
                                instr(lower(searched.title || char(10) || COALESCE(described.raw_input, '') || char(10) || $alias.fields_json), lower(?)) > 0
                                OR (
                                    instr(lower(COALESCE(described.raw_input, '') || char(10) || $alias.fields_json), lower(?)) > 0
                                    AND (instr(searched.title || $alias.fields_json || COALESCE(described.raw_input, ''), '饭') > 0
                                         OR instr(searched.title || $alias.fields_json || COALESCE(described.raw_input, ''), '餐') > 0)
                                )
                            ))
                    """.trimIndent().prependIndent(" "))
                    sqlArgs += keyword
                    sqlArgs += companionDiningPerson
                } else {
                    append("""
                        AND (
                            EXISTS (SELECT 1 FROM atlas_objects searched
                                LEFT JOIN atlas_events described ON described.id = $alias.event_id
                                WHERE searched.id = $alias.metric_id AND instr(lower(searched.title || char(10)
                                    || COALESCE(described.raw_input, '') || char(10) || $alias.fields_json),lower(?)) > 0)
                            OR EXISTS (SELECT 1 FROM atlas_event_media m
                                WHERE m.event_id = $alias.event_id AND m.deleted = 0 AND instr(lower(m.caption), lower(?)) > 0)
                        )
                    """.trimIndent().prependIndent(" "))
                    sqlArgs += keyword
                    sqlArgs += keyword
                }
            }
        }
        return sql to sqlArgs
    }

    internal fun noteFilterClause(
        alias: String,
        keyword: String = "",
        recordId: String = ""
    ): Pair<String, List<String>> {
        val companionDiningPerson = Regex("^(?:和|跟|与|同)?(.+?)(?:一起)?(?:吃饭|用餐|聚餐|早饭|午饭|晚饭|早餐|午餐|晚餐|夜宵)$")
            .matchEntire(keyword.trim())?.groupValues?.get(1)?.trim().orEmpty()
        val sqlArgs = mutableListOf<String>()
        val sql = buildString {
            if (recordId.isNotBlank()) {
                append(" AND $alias.id = ?")
                sqlArgs += recordId
            }
            if (keyword.isNotBlank()) {
                val mediaMatch = "EXISTS (SELECT 1 FROM atlas_event_media m WHERE m.event_id = $alias.id AND m.deleted = 0 AND instr(lower(m.caption), lower(?)) > 0)"
                if (companionDiningPerson.isNotBlank()) {
                    append(" AND (instr(lower($alias.raw_input),lower(?)) > 0 OR instr(lower($alias.raw_input),lower(?)) > 0 OR $mediaMatch)")
                    sqlArgs += keyword
                    sqlArgs += companionDiningPerson
                    sqlArgs += keyword
                } else {
                    append(" AND (instr(lower($alias.raw_input),lower(?)) > 0 OR $mediaMatch)")
                    sqlArgs += keyword
                    sqlArgs += keyword
                }
            }
        }
        return sql to sqlArgs
    }

    fun timeline(
        metricId: String?, from: String, to: String, offset: Int, limit: Int = 51,
        groupByEvent: Boolean = false, order: TimelineOrder = TimelineOrder.OCCURRENCE,
        includeNotes: Boolean = metricId == null, keyword: String = "", recordId: String = "",
        subjectFilter: String = "", roleFilter: String = "", targetUnit: String = "",
        ascending: Boolean = false, requireValue: Boolean = false
    ): List<JSONObject> {
        val effectiveIncludeNotes = includeNotes && subjectFilter.isBlank() && roleFilter.isBlank() && targetUnit.isBlank() && !requireValue
        val bounds = listOf(from.ifBlank { "0001-01-01" }, to.ifBlank { "9999-12-31" })
        fun day(alias: String) =
            if (order == TimelineOrder.ENTRY) "date($alias.created_at, 'localtime')" else "$alias.local_date"
        fun clock(alias: String, fact: Boolean) = when {
            order == TimelineOrder.ENTRY -> "julianday($alias.created_at)"
            fact -> "julianday(COALESCE($alias.start_at, $alias.occurred_at, CASE WHEN date($alias.created_at, 'localtime') = $alias.local_date THEN $alias.created_at END))"
            else -> "julianday(COALESCE($alias.occurred_at, CASE WHEN date($alias.created_at, 'localtime') = $alias.local_date THEN $alias.created_at END))"
        }
        fun noteRange(alias: String): String {
            val day = day(alias)
            val undated = if (from.isBlank() && to.isBlank()) "OR $day IS NULL" else ""
            return "($day BETWEEN ? AND ? $undated)"
        }
        val (factSqlF, factClauseArgsF) = factFilterClause("f", metricId, subjectFilter, roleFilter, targetUnit, keyword, recordId, requireValue)
        val (factSqlPeer, factClauseArgsPeer) = factFilterClause("peer", metricId, subjectFilter, roleFilter, targetUnit, keyword, recordId, requireValue)
        val (noteSqlE, noteClauseArgsE) = noteFilterClause("e", keyword, recordId)
        val (noteSqlNoted, noteClauseArgsNoted) = noteFilterClause("noted", keyword, recordId)
        val notes = if (!effectiveIncludeNotes) "" else """
            UNION ALL
            SELECT e.id, e.id, 1, ${day("e")}, ${clock("e", false)}, julianday(e.created_at)
            FROM atlas_events e
            WHERE ${noteRange("e")} AND e.source = 'text' AND e.deleted = 0 $noteSqlE
        """.trimIndent()
        val factArgs = bounds + factClauseArgsF
        val peerFactArgs = bounds + factClauseArgsPeer
        val args = factArgs + if (effectiveIncludeNotes) bounds + noteClauseArgsE else emptyList()
        val dir = if (ascending) "ASC" else "DESC"
        val ordering = "day $dir, clock $dir, added $dir, id $dir, is_note"
        val representatives = if (groupByEvent) """
            SELECT c.* FROM candidates c
            WHERE NOT EXISTS (
                SELECT 1 FROM atlas_facts peer
                WHERE peer.event_id = c.event_id AND peer.deleted = 0
                    AND ${day("peer")} BETWEEN ? AND ?
                    $factSqlPeer
                    AND (
                        ${day("peer")}, COALESCE(${clock("peer", true)}, -1.0),
                        julianday(peer.created_at), peer.id, 0
                    ) > (c.sort_day, c.sort_clock, c.added, c.id, c.is_note * -1)
            )
            ${if (!effectiveIncludeNotes) "" else """
                AND (c.is_note = 1 OR NOT EXISTS (
                    SELECT 1 FROM atlas_events noted
                    WHERE noted.id = c.event_id AND noted.source = 'text' AND noted.deleted = 0
                        AND ${noteRange("noted")} $noteSqlNoted
                        AND (COALESCE(${day("noted")}, ''), COALESCE(${clock("noted", false)}, -1.0), julianday(noted.created_at), noted.id)
                            > (c.sort_day, c.sort_clock, c.added, c.id)
                ))
            """.trimIndent()}
        """.trimIndent() else "SELECT * FROM candidates"
        val representativeArgs = if (groupByEvent) (peerFactArgs + if (effectiveIncludeNotes) bounds + noteClauseArgsNoted else emptyList()) else emptyList()
        val rows = query("""
            WITH raw_candidates AS (
                SELECT f.id, f.event_id, 0 is_note, ${day("f")} day,
                    ${clock("f", true)} clock, julianday(f.created_at) added
                FROM atlas_facts f
                WHERE f.deleted = 0 AND ${day("f")} BETWEEN ? AND ? $factSqlF
                $notes
            ), candidates AS (
                SELECT *, COALESCE(day, '') sort_day, COALESCE(clock, -1.0) sort_clock
                FROM raw_candidates
            ), feed AS (
                $representatives ORDER BY $ordering LIMIT ? OFFSET ?
            )
            SELECT f.*, o.title metric_title, o.config metric_config, feed.day timeline_day, feed.is_note,
                feed.id item_id, e.raw_input note, e.occurred_at note_time, e.zone note_zone,
                e.local_date note_day, e.created_at note_added,
                e.source event_source, COALESCE(f.event_id, e.id) linked_event_id,
                (SELECT COUNT(*) FROM atlas_facts related
                    WHERE related.event_id = feed.event_id AND related.deleted = 0 AND ${nonFoldedAutoLegSql("related")}) linked_count,
                (SELECT COUNT(*) FROM atlas_event_media m
                    WHERE m.event_id = feed.event_id AND m.deleted = 0) media_count
            FROM feed
            LEFT JOIN atlas_facts f ON feed.is_note = 0 AND f.id = feed.id
            LEFT JOIN atlas_objects o ON o.id = f.metric_id
            LEFT JOIN atlas_events e ON e.id = feed.event_id
            ORDER BY feed.day $dir, feed.clock $dir, feed.added $dir, feed.id $dir, feed.is_note
        """.trimIndent(), (args + representativeArgs + listOf(limit.coerceIn(1, 101).toString(), offset.coerceAtLeast(0).toString())).toTypedArray())
        return rows.map { row ->
            val mediaCount = row.optInt("media_count")
            val mediaItems = if (mediaCount > 0) eventMedia(row.s("linked_event_id")) else emptyList()
            val mediaSummary = mediaItems.mapNotNull { m ->
                val cap = m.s("caption").trim()
                if (cap.isBlank()) null else "第${m.optInt("slot_index")}张：$cap"
            }.joinToString("，")
            if (row.optInt("is_note") == 1) {
                obj("id" to row.s("item_id"), "is_note" to 1, "raw_input" to row.s("note"),
                    "local_date" to row.opt("note_day"), "occurred_at" to row.opt("note_time"), "zone" to row.s("note_zone"),
                    "timeline_day" to row.opt("timeline_day"), "created_at" to row.s("note_added"),
                    "note" to row.s("note"), "event_source" to row.s("event_source"),
                    "linked_event_id" to row.s("linked_event_id"), "linked_count" to row.optInt("linked_count"),
                    "media_count" to mediaCount, "media_summary" to mediaSummary,
                    "media" to JSONArray(mediaItems))
            } else {
                val config = JSONObject(row.s("metric_config"))
                val raw = row.s("value").takeIf { it.isNotEmpty() }?.let(::decimal)
                val value = resolvedRecordValue(raw, JSONObject(row.s("fields_json")), config)
                row.put("raw_value", raw?.toPlainString() ?: JSONObject.NULL)
                    .put("value", value?.toPlainString() ?: JSONObject.NULL)
                    .put("unit", config.s("unit"))
                    .put("media_count", mediaCount)
                    .put("media_summary", mediaSummary)
            }
        }
    }

    internal fun eventMedia(eventId: String): List<JSONObject> = query(
        "SELECT * FROM atlas_event_media WHERE event_id=? AND deleted=0 ORDER BY slot_index ASC, created_at ASC",
        arrayOf(eventId)
    )

    internal fun exportEventMediaRows(): List<JSONObject> = query(
        "SELECT * FROM atlas_event_media WHERE deleted=0 ORDER BY event_id ASC, slot_index ASC, id ASC"
    )

    internal fun restoreEventMediaRows(rows: List<JSONObject>): Int = readDataset {
        if (rows.isEmpty()) return@readDataset 0
        val db = writableDatabase
        var inserted = 0
        db.beginTransaction()
        try {
            for (r in rows) {
                val id = r.s("id").trim()
                val eventId = r.s("event_id").trim()
                if (id.isBlank() || eventId.isBlank()) continue
                val eventExists = query("SELECT 1 FROM atlas_events WHERE id=? LIMIT 1", arrayOf(eventId)).isNotEmpty()
                if (!eventExists) continue
                db.insertWithOnConflict("atlas_event_media", null, cv(r), SQLiteDatabase.CONFLICT_REPLACE)
                inserted++
            }
            if (inserted > 0) {
                val nextEpoch = AtlasMigration.bumpPersistedEpoch(db, currentEpoch() + 1L)
                db.setTransactionSuccessful()
                publishCommit(CommittedChange(uid(), nextEpoch, receiptIds = null))
            } else {
                db.setTransactionSuccessful()
            }
        } finally {
            db.endTransaction()
        }
        inserted
    }

    internal fun photoEventGroups(limit: Int = 30): List<JSONObject> {
        val events = query("""
            SELECT e.*, COUNT(m.id) media_count
            FROM atlas_events e
            JOIN atlas_event_media m ON m.event_id = e.id AND m.deleted = 0
            WHERE e.deleted = 0
            GROUP BY e.id
            ORDER BY COALESCE(e.local_date, '') DESC, julianday(COALESCE(e.occurred_at, e.created_at)) DESC, e.created_at DESC
            LIMIT ?
        """.trimIndent(), arrayOf(limit.coerceIn(1, 100).toString()))
        return events.map { evt ->
            val media = eventMedia(evt.s("id"))
            evt.copyJson().put("media", JSONArray(media))
        }
    }

    internal fun eventRecords(eventId: String): List<JSONObject> = query("""
        SELECT f.*, o.title metric_title, o.config metric_config
        FROM atlas_facts f JOIN atlas_objects o ON o.id = f.metric_id
        WHERE f.event_id = ? AND f.deleted = 0 AND ${nonFoldedAutoLegSql("f")}
        ORDER BY f.local_date, julianday(COALESCE(f.start_at, f.occurred_at)), f.created_at, f.id
    """.trimIndent(), arrayOf(eventId)).map { row ->
        val config = JSONObject(row.s("metric_config"))
        val value = resolvedRecordValue(row.s("value").toBigDecimalOrNull(), JSONObject(row.s("fields_json")), config)
        row.put("value", value?.toPlainString() ?: JSONObject.NULL)
    }

    internal fun analysisRecords(request: AnalysisRecordsRequest, offset: Int, limit: Int): List<JSONObject> {
        if (request.exploration.isNotBlank()) {
            return exploreSourceRows(JSONObject(request.exploration), request.explorationCell, offset, limit)
        }
        request.lookup?.let { return lookupRows(it, offset, limit) }
        val kind = request.kind
        if (kind == AnalysisRecordKind.UNLINKED_CASHFLOW) {
            val rows = query(
                """
                SELECT f.*, o.title metric_title, o.config metric_config
                FROM atlas_facts f JOIN atlas_objects o ON o.id = f.metric_id
                WHERE f.deleted = 0 AND o.archived = 0
                  AND f.local_date BETWEEN ? AND ?
                  AND (instr(o.config, '"role":"expense"') > 0 OR instr(o.config, '"role":"income"') > 0)
                  AND NOT EXISTS(SELECT 1 FROM atlas_fields tf WHERE tf.id = f.id || ':flow' AND tf.value = 'transfer')
                  AND NOT EXISTS(
                      SELECT 1 FROM atlas_fields lf
                      JOIN atlas_facts leg ON leg.id = lf.value
                      WHERE lf.id = f.id || ':_linkedAccountRecordId' AND leg.deleted = 0
                  )
                ORDER BY f.local_date DESC,
                    julianday(COALESCE(f.start_at, f.occurred_at, CASE WHEN date(f.created_at,'localtime')=f.local_date THEN f.created_at END)) DESC,
                    julianday(f.created_at) DESC, f.id DESC
                """.trimIndent(),
                arrayOf(request.from.toString(), request.to.toString())
            ).filter { r ->
                val cfg = runCatching { JSONObject(r.s("metric_config", "{}")) }.getOrNull() ?: return@filter false
                if (cfg.s("role") !in setOf("income", "expense") || Units.currency(cfg.s("unit")) != "CNY") return@filter false
                val fields = runCatching { JSONObject(r.s("fields_json", "{}")) }.getOrDefault(JSONObject())
                fields.s("flow") != "transfer" &&
                    fields.s("account").isBlank() &&
                    fields.s("accountName").isBlank() &&
                    fields.s("_accountMetricId").isBlank() &&
                    fields.s("accountId").isBlank()
            }
            return rows.drop(offset.coerceAtLeast(0)).take(limit.coerceAtLeast(1)).map { r ->
                val cfg = JSONObject(r.s("metric_config"))
                val fields = JSONObject(r.s("fields_json"))
                val value = safeResolveRecordValue(r.s("value").toBigDecimalOrNull(), fields, cfg).value
                r.put("value", value?.toPlainString() ?: JSONObject.NULL)
            }
        }
        val includeNotes = kind == AnalysisRecordKind.NOTES || kind == AnalysisRecordKind.ACTIVITY
        val metricObj = if (kind == AnalysisRecordKind.VALUE || kind == AnalysisRecordKind.COUNT) {
            request.metricId.takeIf(String::isNotBlank)?.let { one("atlas_objects", it) }
        } else null
        val definition = metricObj?.let { JSONObject(it.s("config", "{}")) } ?: JSONObject()
        val method = request.method.ifBlank { definition.s("aggregate", "SUM") }
        val union = method == "UNION_DURATION"
        val splitIntervals = kind == AnalysisRecordKind.VALUE &&
            allocationUsesCalendarSlices(metricObj?.s("title").orEmpty(), definition, method)
        val dateBounds = listOf(request.from.toString(), request.to.toString())
        val sources = mutableListOf<String>()
        val arguments = mutableListOf<String>()
        if (kind != AnalysisRecordKind.NOTES) {
            val conditions = mutableListOf("f.deleted=0")
            if (kind in setOf(AnalysisRecordKind.ACTIVITY, AnalysisRecordKind.COUNT)) conditions += "o.archived=0"
            conditions += if (splitIntervals) "(f.local_date BETWEEN ? AND ? OR (f.start_at < ? AND f.end_at > ?))"
                else "f.local_date BETWEEN ? AND ?"
            arguments += dateBounds
            if (splitIntervals) {
                arguments += request.to.plusDays(2).atStartOfDay(ZoneOffset.UTC).toInstant().toString()
                arguments += request.from.minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toString()
            }
            if (request.metricId.isNotBlank()) {
                val (metricWhere, metricArgs) = metricFactsSql("f", request.metricId)
                conditions += metricWhere
                arguments += metricArgs
            } else {
                conditions += nonFoldedAutoLegSql("f")
            }
            if (definition.s("role") in setOf("income", "expense")) {
                conditions += "NOT EXISTS(SELECT 1 FROM atlas_fields flow WHERE flow.id=f.id||':flow' AND flow.value='transfer')"
            }
            if (kind == AnalysisRecordKind.FIELD) {
                conditions += "EXISTS(SELECT 1 FROM atlas_fields field WHERE field.id=f.id||':'||? AND field.value!='')"
                arguments += request.fieldId
            }
            sources += """
                SELECT f.id, 0 is_note, f.local_date day,
                    julianday(COALESCE(f.start_at,f.occurred_at,CASE WHEN date(f.created_at,'localtime')=f.local_date THEN f.created_at END)) clock,
                    julianday(f.created_at) added
                FROM atlas_facts f JOIN atlas_objects o ON o.id=f.metric_id
                WHERE ${conditions.joinToString(" AND ")}
            """.trimIndent()
        }
        if (includeNotes) {
            sources += """
                SELECT e.id, 1 is_note, e.local_date day,
                    julianday(COALESCE(e.occurred_at,CASE WHEN date(e.created_at,'localtime')=e.local_date THEN e.created_at END)) clock,
                    julianday(e.created_at) added
                FROM atlas_events e WHERE e.source='text' AND e.deleted=0 AND e.local_date BETWEEN ? AND ?
            """.trimIndent()
            arguments += dateBounds
        }
        val slice = if (splitIntervals) "" else "LIMIT ? OFFSET ?"
        if (!splitIntervals) arguments += listOf(limit.toString(), offset.toString())
        val sql = """
            WITH candidates AS (${sources.joinToString("\nUNION ALL\n")}), page AS (
                SELECT * FROM candidates ORDER BY day DESC,clock DESC,added DESC,id DESC,is_note $slice
            )
            SELECT f.*, o.title metric_title, o.config metric_config, p.id item_id, p.is_note,
                e.raw_input note, e.local_date note_date, e.occurred_at note_time, e.zone note_zone
            FROM page p
            LEFT JOIN atlas_facts f ON p.is_note=0 AND f.id=p.id
            LEFT JOIN atlas_objects o ON o.id=f.metric_id
            LEFT JOIN atlas_events e ON p.is_note=1 AND e.id=p.id
            ORDER BY p.day DESC,p.clock DESC,p.added DESC,p.id DESC,p.is_note
        """.trimIndent()
        return readableDatabase.rawQuery(sql, arguments.toTypedArray()).use { cursor ->
            buildList {
                var skipped = 0
                while (size < limit && cursor.moveToNext()) {
                    val record = row(cursor)
                    if (record.optInt("is_note") == 1) {
                        add(obj("id" to record.s("item_id"), "is_note" to 1, "raw_input" to record.s("note"),
                            "local_date" to record.s("note_date"), "occurred_at" to record.s("note_time"), "zone" to record.s("note_zone")))
                        continue
                    }
                    val config = JSONObject(record.s("metric_config"))
                    val fields = JSONObject(record.s("fields_json"))
                    var value = safeResolveRecordValue(record.s("value").toBigDecimalOrNull(), fields, config).value
                    if (splitIntervals) {
                        val span = recordedSpan(record.s("start_at"), record.s("end_at"))
                        val declaredDuration = fields.s("_durationMode") in setOf("net", "manual")
                        val inRange = if (span != null && (union || !declaredDuration)) {
                            val defaultZone = ZoneId.systemDefault()
                            val zone = if (union) defaultZone else runCatching { ZoneId.of(record.s("zone")) }.getOrDefault(defaultZone)
                            val contribution = span.atDates(request.from, request.to, zone)
                            if (contribution != null) value = Units.convert(contribution.seconds(), "秒", config.s("unit"))
                            contribution != null
                        } else record.s("local_date") in dateBounds[0]..dateBounds[1]
                        if (!inRange || skipped++ < offset) continue
                    }
                    add(record.put("value", value?.toPlainString() ?: JSONObject.NULL))
                }
            }
        }
    }

    fun aggregate(metric: String, from: String, to: String,
        method: String = config(metric).s("aggregate", "SUM")): JSONObject = readDataset {
        aggregateMetric(metric, from, to, method, mutableSetOf())
    }

    private fun aggregateMetric(metric: String, from: String, to: String, method: String, path: MutableSet<String>): JSONObject {
        val first = LocalDate.parse(from)
        val last = LocalDate.parse(to)
        require(first <= last) { "日期范围无效" }
        require(method in aggregateMethods) { "未知统计方式" }
        val owner = one("atlas_objects", metric) ?: error("对象不存在")
        val config = JSONObject(owner.s("config", "{}"))
        metricCalculation(config)?.let { definition ->
            require(path.size < 24 && path.add(metric)) { "关联计算存在循环" }
            try {
                return evaluateCalculation(metric, config.s("unit"), from, to, definition) { input, inputFrom ->
                    val source = this.config(input.metricId)
                    val defaultMethod = if (source.s("kind") == "SNAPSHOT") "LAST_SNAPSHOT" else "SUM"
                    aggregateMetric(input.metricId, inputFrom, to, input.method ?: source.s("aggregate", defaultMethod), path)
                }
            } finally {
                path.remove(metric)
            }
        }
        val composite = owner.s("type") == DataLogicContracts.TYPE_ASSET_GROUP ||
            isMetricCompositeCarrier(owner, explicitCompositeCarrierIds())
        val accountBalance = config.s("role") == "balance" && config.s("kind") == "SNAPSHOT" &&
            Units.currency(config.s("unit")) == "CNY"
        if ((composite && method in setOf("SUM", "LAST_SNAPSHOT")) || accountBalance && method == "LAST_SNAPSHOT") {
            val projection = projectAccountMetric(metric, to)
            val known = projection.s("value").toBigDecimalOrNull()
            val count = if (composite) projection.optInt("completeMemberCount") else if (known != null) 1 else 0
            val samples = if (composite) projection.optInt("memberCount") else 1
            return obj(
                "metricId" to metric, "method" to "LAST_SNAPSHOT", "value" to known?.stripTrailingZeros()?.toPlainString(),
                "count" to count, "usedCount" to count, "recordCount" to samples, "missingCount" to (samples - count),
                "from" to from, "to" to to, "asOf" to to, "unit" to projection.s("unit", "元"),
                "status" to projection.s("status"), "reason" to projection.opt("reason"),
                "isCompositeGroup" to composite, "projection" to "BALANCE"
            )
        }
        val live = config.s("kind") == "ALLOCATION" && method in setOf("SUM", "UNION_DURATION") &&
            query("SELECT 1 FROM atlas_timers WHERE metric_id=? AND state!='STOPPED' LIMIT 1", arrayOf(metric)).isNotEmpty()
        val cacheable = !live && !composite && config.s("role") != "accountChange"
        val revision = query("SELECT revision FROM atlas_revisions WHERE id=?", arrayOf(metric))
            .firstOrNull()?.optLong("revision") ?: 0L
        val cacheKey = "v4|$metric|$from|$to|$method|${ZoneId.systemDefault().id}"
        if (cacheable) query("SELECT result FROM atlas_aggregates WHERE id=? AND revision=?",
            arrayOf(cacheKey, revision.toString())).firstOrNull()?.let { return JSONObject(it.s("result")) }
        val report = evaluateMetric(metric, owner, from, to, method, includeDays = false).summary
        if (cacheable) writableDatabase.insertWithOnConflict("atlas_aggregates", null,
            cv(obj("id" to cacheKey, "metric_id" to metric, "revision" to revision, "result" to report.toString())),
            SQLiteDatabase.CONFLICT_REPLACE)
        return report
    }
    fun export(writer:Writer) {
        val db=readableDatabase;db.beginTransactionNonExclusive()
        try {
            writer.write(obj("format" to "lifeatlas-jsonl","version" to 2,"schemaVersion" to readableDatabase.version).toString()+"\n")
            // 沿用普通 JSONL 数据备份策略：不导出本机照片文件路径索引，也不向用户承诺 JSONL 恢复图片原文件
            val exportTables = tables.filterNot { it == "atlas_event_media" }
            exportTables.forEach { t ->
                db.rawQuery("SELECT * FROM $t ORDER BY id",null).use { c ->
                    while(c.moveToNext()) {
                        val r = row(c)
                        if (t == "atlas_operations") {
                            val rawPatches = r.s("patches")
                            if (rawPatches.contains("atlas_event_media")) {
                                val filtered = runCatching {
                                    JSONArray(rawPatches).objects().filterNot { it.s("table") == "atlas_event_media" }
                                }.getOrDefault(emptyList())
                                r.put("patches", JSONArray(filtered).toString())
                            }
                            val rawRes = r.s("result")
                            if (rawRes.contains("file_path") || rawRes.contains("source_uri")) {
                                runCatching {
                                    val resObj = JSONObject(rawRes)
                                    resObj.optJSONObject("steps")?.let { stepsObj ->
                                        stepsObj.keys().forEach { k ->
                                            stepsObj.optJSONObject(k)?.optJSONObject("savedEvent")?.remove("media")
                                        }
                                    }
                                    r.put("result", resObj.toString())
                                }
                            }
                        }
                        writer.write(obj("table" to t,"row" to r).toString()+"\n")
                    }
                }
            }
            writer.flush()
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun import(reader:BufferedReader) = readDataset {
        val header=JSONObject(reader.readLine() ?: error("备份为空"));require(header.s("format")=="lifeatlas-jsonl" && header.optInt("version")==2){"备份格式不兼容"}
        require(header.optInt("schemaVersion",2)<=readableDatabase.version){"备份来自更高版本，请先更新应用"}
        val recovery=File(appContext.filesDir,"before-restore-${System.currentTimeMillis()}.jsonl");recovery.bufferedWriter().use(::export)
        val db=writableDatabase;db.beginTransaction()
        val change = try {
            db.execSQL("PRAGMA defer_foreign_keys=ON")
            tables.reversed().forEach{db.delete(it,null,null)}
            var line=reader.readLine()
            while(line!=null){
                val entry=JSONObject(line)
                val table=entry.getString("table")
                require(table in tables)
                db.insertOrThrow(table,null,cv(entry.getJSONObject("row")))
                line=reader.readLine()
            }
            db.rawQuery("PRAGMA foreign_key_check",null).use{require(!it.moveToFirst()){ "备份关联校验失败" }}
            db.delete("atlas_aggregates",null,null)
            db.delete("atlas_revisions",null,null)
            planTablesSchema(db)
            migrateLegacyPlanWorkspaceIfNeeded(db)
            AtlasMigration.runV10Maintenance(db)
            seedVersions(db)
            val nextEpoch = AtlasMigration.bumpPersistedEpoch(db, currentEpoch() + 1L)
            val change = CommittedChange(uid(), nextEpoch, receiptIds = null)
            db.setTransactionSuccessful()
            change
        } finally { db.endTransaction() }
        publishCommit(change)
    }
    fun exportCsv(writer:Writer) {
        fun q(x:String)="\""+x.replace("\"","\"\"")+"\""
        writer.write("record_id,event_id,metric_id,kind,value,unit,local_date,occurred_at,start_at,end_at,zone,fields_json\n")
        val definitions=hashMapOf<String,JSONObject>()
        readableDatabase.rawQuery("SELECT id,event_id,metric_id,kind,value,local_date,occurred_at,start_at,end_at,zone,fields_json FROM atlas_facts WHERE deleted=0 ORDER BY local_date,id",null).use{c->while(c.moveToNext()) {
            val definition=definitions.getOrPut(c.getString(2)){config(c.getString(2))};val fields=JSONObject(c.getString(10));val value=safeResolveRecordValue(if(c.isNull(4))null else runCatching{decimal(c.getString(4))}.getOrNull(),fields,definition).value?.toPlainString().orEmpty();fields.put("_unitVersion",definition.optInt("unitVersion",0))
            val row=listOf(c.getString(0),c.getString(1),c.getString(2),c.getString(3),value,definition.s("unit"),c.getString(5),c.getString(6),c.getString(7),c.getString(8),c.getString(9),fields.toString())
            writer.write(row.joinToString(","){q(it ?: "")}+"\n")
        }};writer.flush()
    }
}
