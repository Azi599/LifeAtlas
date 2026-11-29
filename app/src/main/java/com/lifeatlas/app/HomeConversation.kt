package com.lifeatlas.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.lifeatlas.app.attachment.ChatAttachment
import org.json.JSONArray
import org.json.JSONObject

internal data class HomeHistoryPage(val turns: List<HomeTurn>, val before: Long?)

internal class HomeConversation(context: Context) : SQLiteOpenHelper(context, "atlas-conversation.db", null, 1) {
    private val legacy = context.getSharedPreferences("atlas_conversation", Context.MODE_PRIVATE)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE turns (seq INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, body TEXT NOT NULL)")
        val prior = runCatching { JSONArray(legacy.getString("turns", "[]")).objects() }.getOrDefault(emptyList())
        prior.forEach { row -> if (row.s("id").isNotBlank()) upsert(db, row) }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun parseTurn(row: JSONObject): HomeTurn {
        val images = row.optJSONArray("images")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        }.orEmpty()
        val count = row.optInt("imageCount", if (row.optBoolean("hasImage")) 1 else images.size)
        val attArr = row.optJSONArray("attachments")
        val attachments = if (attArr != null) {
            (0 until attArr.length()).mapNotNull { idx ->
                attArr.optJSONObject(idx)?.let { ChatAttachment.fromJson(it) }
            }
        } else {
            images.map { ChatAttachment.fromImageUri(it) }
        }
        val request = HomeRequest(
            id = row.s("id"),
            input = row.s("input"),
            exchanges = row.optJSONArray("exchanges")?.objects().orEmpty(),
            imageCount = count,
            images = images,
            attachments = attachments
        )
        return HomeTurn(
            request = request,
            result = row.optJSONObject("result") ?: JSONObject(),
            message = row.s("message"),
            starred = row.optBoolean("starred", false)
        )
    }

    fun read(before: Long? = null): HomeHistoryPage {
        val clause = if (before == null) "" else "WHERE seq < ?"
        val args = before?.let { arrayOf(it.toString()) }
        val rows = readableDatabase.rawQuery("SELECT seq, body FROM turns $clause ORDER BY seq DESC LIMIT 25", args)
            .use { cursor -> buildList {
                while (cursor.moveToNext()) add(cursor.getLong(0) to JSONObject(cursor.getString(1)))
            } }
        val visible = rows.take(24).asReversed()
        val turns = visible.map { (_, row) -> parseTurn(row) }
        return HomeHistoryPage(turns, visible.firstOrNull()?.first.takeIf { rows.size > visible.size })
    }

    fun setStarred(id: String, starred: Boolean) {
        val existing = readableDatabase.rawQuery("SELECT body FROM turns WHERE id = ? LIMIT 1", arrayOf(id)).use { c ->
            if (c.moveToFirst()) runCatching { JSONObject(c.getString(0)) }.getOrNull() else null
        } ?: return
        existing.put("starred", starred)
        upsert(writableDatabase, existing)
    }

    fun search(keyword: String, starredOnly: Boolean, limit: Int = 60): List<HomeTurn> {
        val q = keyword.trim().lowercase()
        val results = mutableListOf<HomeTurn>()
        readableDatabase.rawQuery("SELECT body FROM turns ORDER BY seq DESC LIMIT 300", null).use { cursor ->
            while (cursor.moveToNext() && results.size < limit) {
                val raw = cursor.getString(0)
                val row = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                if (starredOnly && !row.optBoolean("starred", false)) continue
                if (q.isNotBlank()) {
                    val haystack = buildString {
                        append(row.s("input")).append('\n')
                        append(row.s("message")).append('\n')
                        append(row.optJSONObject("result")?.s("answer").orEmpty()).append('\n')
                        append(row.optJSONObject("result")?.toString().orEmpty())
                    }.lowercase()
                    if (q !in haystack) continue
                }
                results.add(parseTurn(row))
            }
        }
        return results.asReversed()
    }

    fun append(turn: HomeTurn) {
        val (request, result, message, starred) = turn
        val receipt = result.copyJson().apply { remove("retryPlan") }
        val attJson = if (request.attachments.isNotEmpty()) {
            JSONArray(request.attachments.map { it.toJson() })
        } else if (request.images.isNotEmpty()) {
            JSONArray(request.images.map { ChatAttachment.fromImageUri(it).toJson() })
        } else null
        upsert(writableDatabase, obj(
            "id" to request.id,
            "input" to request.input,
            "imageCount" to request.imageCount,
            "images" to JSONArray(request.images),
            "attachments" to attJson,
            "exchanges" to JSONArray(request.exchanges),
            "result" to receipt,
            "message" to message,
            "starred" to starred
        ))
    }

    fun delete(id: String) {
        if (id.isBlank()) return
        writableDatabase.delete("turns", "id = ?", arrayOf(id))
    }

    /** 导出全部对话轮次的原始 JSON（严格按 seq 升序），供全量归档打包使用。 */
    fun exportAllRows(): List<JSONObject> =
        readableDatabase.rawQuery("SELECT body FROM turns ORDER BY seq ASC", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    runCatching { JSONObject(cursor.getString(0)) }.getOrNull()?.let(::add)
                }
            }
        }

    /** 用归档中的对话轮次原子替换当前对话库，完整保留顺序与星标。 */
    fun replaceAllRows(rows: List<JSONObject>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("turns", null, null)
            rows.forEach { row ->
                val id = row.s("id").trim()
                if (id.isNotBlank()) {
                    val values = ContentValues().apply {
                        put("id", id)
                        put("body", row.toString())
                    }
                    db.insertWithOnConflict("turns", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        legacy.edit().remove("turns").apply()
    }

    fun clear() {
        writableDatabase.delete("turns", null, null)
        legacy.edit().remove("turns").apply()
    }

    /**
     * 原地更新已有对话轮次的 body，严格保留原有 seq 主键顺序；仅新轮次才分配新 seq。
     * 避免使用 CONFLICT_REPLACE（SQLite 会先删旧行再给最新 seq，导致收藏或回执刷新把旧消息挪到最底）。
     */
    private fun upsert(db: SQLiteDatabase, row: JSONObject) {
        val id = row.s("id")
        require(id.isNotBlank()) { "对话轮次 ID 不能为空" }
        val updateValues = ContentValues().apply {
            put("body", row.toString())
        }
        val affected = db.update("turns", updateValues, "id = ?", arrayOf(id))
        if (affected == 0) {
            val insertValues = ContentValues().apply {
                put("id", id)
                put("body", row.toString())
            }
            check(db.insertOrThrow("turns", null, insertValues) != -1L)
        }
    }
}
