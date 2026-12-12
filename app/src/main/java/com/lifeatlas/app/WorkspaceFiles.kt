package com.lifeatlas.app

import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import java.time.DateTimeException
import java.time.LocalDate
import java.util.concurrent.CancellationException

internal const val WORKSPACE_FILES = "atlas_workspace_files"
private const val MaxFileBytes = 256 * 1024
private const val EvidenceVersion = 2
private val fileMime = Regex("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+")
private val cellKey = Regex("c[0-9a-f]{24}")
private val slot = Regex("""\{\{(?:evidence:([A-Za-z][A-Za-z0-9_-]*)\.(c[0-9a-f]{24})|([A-Za-z][A-Za-z0-9_-]*(?:\.[A-Za-z0-9_-]+)*))\}\}""")

internal fun createWorkspaceFilesSchema(db: SQLiteDatabase) {
    db.execSQL("""
        CREATE TABLE IF NOT EXISTS atlas_workspace_files(
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            mime_type TEXT NOT NULL,
            encoding TEXT NOT NULL,
            content TEXT NOT NULL,
            queries TEXT NOT NULL,
            byte_count INTEGER NOT NULL,
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL
        )
    """.trimIndent())
}

internal fun AtlasStore.workspaceFiles(): List<JSONObject> = query("""
    SELECT id, name, mime_type, encoding, byte_count, created_at, updated_at, queries!='[]' is_live
    FROM atlas_workspace_files ORDER BY updated_at DESC, id LIMIT 200
""".trimIndent())

private fun fileBytes(content: String, encoding: String): ByteArray = when (encoding) {
    "UTF8" -> content.toByteArray(Charsets.UTF_8)
    "BASE64" -> Base64.decode(content, Base64.DEFAULT)
    else -> error("请选择 UTF8 或 BASE64")
}

private data class FileQuery(val key: String, val request: JSONObject, val days: Int?, val savedEvidence: JSONObject?)

private data class FileCellReference(val query: String, val id: String, val evidence: Boolean)

private fun MatchResult.cellReference(): FileCellReference? {
    val (query, id, path) = destructured
    if (query.isNotBlank()) return FileCellReference(query, id, evidence = true)
    val parts = path.split('.', limit = 4)
    if (parts.size < 3 || parts[1] != "cells" || !cellKey.matches(parts[2])) return null
    return FileCellReference(parts[0], parts[2], evidence = false)
}

private fun fileQueries(array: JSONArray): List<FileQuery> {
    require(array.length() <= 8) { "每份文件最多关联八个查询" }
    val keys = mutableSetOf<String>()
    return (0 until array.length()).map { index ->
        val spec = array.getJSONObject(index)
        val key = spec.getString("key")
        require(key.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}")) && keys.add(key)) { "文件中的查询名称需要唯一" }
        val action = spec.getString("actionId")
        val args = spec.getJSONObject("args").copyJson()
        val days = spec.optInt("days", 0).takeIf { spec.has("days") }
        require(days == null || days in 1..3660) { "查询范围需在 1 到 3660 天之间" }
        FileQuery(key, obj("action" to action, "args" to args), days, spec.optJSONObject("_evidence"))
    }
}

private data class FileQueryResult(val query: FileQuery, val args: JSONObject, val result: JSONObject)

private fun AtlasStore.executeFileQuery(
    source: FileQuery, today: LocalDate, includeCells: Set<String> = emptySet(), allowUnavailable: Boolean = false
): FileQueryResult {
    val request = source.request.copyJson()
    val args = request.getJSONObject("args")
    val action = request.s("action")
    val dateArgs = if (action == EXPLORE_SOURCES) args.optJSONObject("query") ?: args else args
    source.days?.let { days ->
        dateArgs.put("from", today.minusDays(days.toLong() - 1).toString()).put("to", today.toString())
        if (action == "finance.balance") args.put("asOf", today.toString())
    }
    if ((action == EXPLORE_DATA || action == EXPLORE_SOURCES) && dateArgs.s("to").isBlank()) {
        dateArgs.put("to", today.toString())
    }
    if (action == EXPLORE_DATA && includeCells.isNotEmpty()) args.put("includeCells", JSONArray(includeCells.toList()))
    val result = try {
        LiveReadActions.replay(this, request) ?: error("查询已不可用")
    } catch (failure: Exception) {
        if (!allowUnavailable || failure is CancellationException) throw failure
        when (failure) {
            is IllegalArgumentException, is IllegalStateException, is JSONException, is DateTimeException ->
                obj("error" to (failure.message ?: "当前查询不可用"))
            else -> throw failure
        }
    }
    result.remove("_readRequest")
    return FileQueryResult(source, args, result)
}

internal fun workspaceBytesHash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { "%02x".format(it.toInt() and 255) }

private fun evidenceFingerprint(result: JSONObject, cell: JSONObject): String {
    val basis = obj("from" to result.s("from"), "to" to result.s("to"), "method" to cell.s("method"),
        "value" to cell.opt("value"), "unit" to cell.s("unit"), "source" to cell.s("fingerprint"), "reason" to cell.opt("reason"))
    return workspaceBytesHash(basis.toString().toByteArray(Charsets.UTF_8))
}

private fun sameJson(left: Any?, right: Any?): Boolean = when {
    left is JSONObject && right is JSONObject -> left.length() == right.length() &&
        left.keys().asSequence().all { right.has(it) && sameJson(left.opt(it), right.opt(it)) }
    left is JSONArray && right is JSONArray -> left.length() == right.length() &&
        (0 until left.length()).all { sameJson(left.opt(it), right.opt(it)) }
    else -> left == right
}

private fun FileQuery.evidenceArgs() = request.getJSONObject("args").copyJson().apply {
    listOf("offset", "limit", "includeCells").forEach { remove(it) }
    if (days != null) {
        remove("from")
        remove("to")
    }
}

private fun AtlasStore.bindFileEvidence(template: String, queries: JSONArray, previous: JSONArray) {
    val references = slot.findAll(template).mapNotNull { it.cellReference() }
        .groupBy(FileCellReference::query)
    val specs = fileQueries(queries)
    require(references.all { (key, entries) -> specs.any { it.key == key } || specs.isEmpty() && entries.none(FileCellReference::evidence) }) {
        "报告引用缺少对应查询"
    }
    val prior = fileQueries(previous).associateBy(FileQuery::key)
    val today = LocalDate.now()
    specs.forEachIndexed { index, query ->
        val spec = queries.getJSONObject(index)
        spec.remove("_evidence")
        val referenced = references[query.key].orEmpty()
        require(referenced.map(FileCellReference::id).distinct().size <= 120) { "单个查询引用的分组结果过多" }
        val ids = referenced.filter(FileCellReference::evidence).map(FileCellReference::id).toSet()
        if (ids.isEmpty()) return@forEachIndexed
        require(query.request.s("action") == EXPLORE_DATA) { "依据链接需要组合查询" }
        val snapshot = JSONObject()
        val retained = prior[query.key]?.takeIf {
            it.days == query.days && it.request.s("action") == EXPLORE_DATA && sameJson(it.evidenceArgs(), query.evidenceArgs())
        }?.savedEvidence
        ids.forEach { id -> retained?.optJSONObject(id)?.let { snapshot.put(id, it) } }
        val newIds = ids.filterNot(snapshot::has).toSet()
        if (newIds.isNotEmpty()) {
            val evaluated = executeFileQuery(query, today, newIds).result
            val cells = evaluated.getJSONObject("cells")
            for (id in newIds) {
                val cell = cells.optJSONObject(id) ?: error("依据对应的统计分组当前不存在，请重新查询")
                snapshot.put(id, obj("hash" to evidenceFingerprint(evaluated, cell), "version" to EvidenceVersion))
            }
        }
        spec.put("_evidence", snapshot)
    }
}

internal fun AtlasStore.writeWorkspaceFile(args: JSONObject): JSONObject {
    val append = args.optBoolean("append", false)
    val requestedId = args.s("id").trim()
    val requestedName = args.s("name").trim()
    val matchedByName = if (requestedId.isBlank() && append && requestedName.isNotBlank()) {
        query("SELECT * FROM $WORKSPACE_FILES WHERE name=? ORDER BY updated_at DESC, id LIMIT 1", arrayOf(requestedName)).firstOrNull()
    } else null
    val previous = when {
        requestedId.isNotBlank() -> one(WORKSPACE_FILES, requestedId) ?: error("文件已删除或不存在")
        matchedByName != null -> matchedByName
        else -> null
    }
    val id = previous?.s("id") ?: requestedId.ifBlank { uid() }
    val name = requestedName.ifBlank { previous?.s("name").orEmpty() }
    require(name.length in 1..180 && name !in setOf(".", "..") && name.none {
        it.isISOControl() || it in "/\\:*?\"<>|"
    }) { "请填写不带路径的文件名" }
    val encoding = args.s("encoding").ifBlank { previous?.s("encoding") ?: "UTF8" }.uppercase()
    require(encoding in setOf("UTF8", "BASE64")) { "请选择 UTF8 或 BASE64" }
    val previousQueries = previous?.s("queries")?.let(::JSONArray) ?: JSONArray()
    val queries = if (args.isNull("queries")) JSONArray(previousQueries.toString())
        else JSONArray(args.getJSONArray("queries").toString())
    require(args.has("content") || previous != null || queries.length() > 0) { "请提供文件内容或数据查询" }
    val suppliedContent = args.optString("content").takeIf { args.has("content") }
    require(suppliedContent == null || suppliedContent.length <= MaxFileBytes * 2) { "文件内容超过 256 KB" }
    val bytes = if (append && previous != null && suppliedContent != null) {
        require(encoding == "UTF8" && previous.s("encoding", "UTF8") == "UTF8") { "追加写入仅支持 UTF8 文本文件" }
        val existingText = Base64.decode(previous.s("content"), Base64.DEFAULT).toString(Charsets.UTF_8)
        val merged = when {
            existingText.isEmpty() -> suppliedContent
            suppliedContent.isEmpty() -> existingText
            existingText.endsWith("\n") || suppliedContent.startsWith("\n") -> existingText + suppliedContent
            else -> "$existingText\n$suppliedContent"
        }
        merged.toByteArray(Charsets.UTF_8)
    } else {
        suppliedContent?.let { fileBytes(it, encoding) }
            ?: previous?.let { Base64.decode(it.s("content"), Base64.DEFAULT) } ?: ByteArray(0)
    }
    require(bytes.size <= MaxFileBytes) { "文件内容超过 256 KB" }
    require(queries.toString().length <= 16000) { "文件的查询配置过长" }
    val sources = fileQueries(queries)
    if (!args.isNull("queries")) require(sources.all { it.request.s("action") in LiveReadActions.ids }) { "文件可以绑定数据查询" }
    require(sources.isEmpty() || encoding == "UTF8") { "绑定查询的文件使用 UTF8 文本" }
    if (encoding == "UTF8" && (previous == null || args.has("content") || args.has("queries"))) {
        bindFileEvidence(bytes.toString(Charsets.UTF_8), queries, previousQueries)
        require(queries.toString().length <= 16000) { "文件的查询与依据配置过长" }
    }
    val mime = args.s("mimeType").ifBlank {
        previous?.s("mime_type") ?: when {
            encoding == "BASE64" -> "application/octet-stream"
            sources.isNotEmpty() && bytes.isEmpty() -> "application/json"
            name.endsWith(".md", ignoreCase = true) -> "text/markdown"
            else -> "text/plain"
        }
    }
    require(fileMime.matches(mime)) { "文件类型格式无效" }
    val time = now()
    put(WORKSPACE_FILES, obj("id" to id, "name" to name, "mime_type" to mime,
        "encoding" to encoding, "content" to Base64.encodeToString(bytes, Base64.NO_WRAP), "queries" to queries.toString(),
        "byte_count" to bytes.size, "created_at" to (previous?.s("created_at") ?: time), "updated_at" to time))
    return obj("workspaceFileId" to id, "id" to id, "name" to name, "appended" to (append && previous != null), "message" to "已保存文件「$name」")
}

internal data class WorkspaceCitation(val start: Int, val end: Int, val request: AnalysisRecordsRequest)

internal data class WorkspaceFile(
    val id: String, val name: String, val mime: String, val text: Boolean, val bytes: ByteArray,
    val citations: List<WorkspaceCitation> = emptyList()
)

internal fun AtlasStore.renderWorkspaceFile(id: String): WorkspaceFile = readDataset {
    val row = one(WORKSPACE_FILES, id) ?: error("文件已删除或不存在")
    val queries = fileQueries(JSONArray(row.s("queries", "[]")))
    val stored = Base64.decode(row.s("content"), Base64.DEFAULT)
    val encoding = row.s("encoding")
    val citations = mutableListOf<WorkspaceCitation>()
    val bytes = if (queries.isEmpty()) stored else {
        val template = stored.toString(Charsets.UTF_8)
        val slots = slot.findAll(template).toList()
        val references = slots.mapNotNull { it.cellReference() }.groupBy(FileCellReference::query)
        val data = JSONObject()
        val today = LocalDate.now()
        val outcomes = linkedMapOf<String, FileQueryResult>()
        for (source in queries) {
            val included = references[source.key].orEmpty().map(FileCellReference::id).toSet()
            val output = executeFileQuery(source, today, included, allowUnavailable = true)
            outcomes[source.key] = output
            data.put(source.key, output.result)
        }
        val result = if (template.isEmpty()) data.toString(2) else buildString {
            var previous = 0
            for (match in slots) {
                append(template, previous, match.range.first)
                previous = match.range.last + 1
                val (queryKey, cellId, path) = match.destructured
                if (queryKey.isNotBlank()) {
                    val output = outcomes[queryKey]
                    if (output == null || output.result.has("error") || output.query.request.s("action") != EXPLORE_DATA) {
                        append("依据暂不可用")
                        continue
                    }
                    val result = output.result
                    val saved = output.query.savedEvidence?.optJSONObject(cellId)
                    val cell = result.optJSONObject("cells")?.optJSONObject(cellId)
                    if (cell == null) {
                        append("依据所在分组暂无数据")
                        continue
                    }
                    val start = length
                    append(when {
                        saved == null -> "查看依据"
                        saved.optInt("version") != EvidenceVersion -> "查看当前依据"
                        saved.s("hash") != evidenceFingerprint(result, cell) -> "查看依据（统计已更新）"
                        else -> "查看依据"
                    })
                    citations.add(WorkspaceCitation(start, length,
                        explorationRequest(output.args, cellId, result.s("from"), result.s("to"), cell.s("label"), cell.s("method"))))
                } else {
                    val parts = path.split('.')
                    val outcome = outcomes[parts.first()]
                    if (outcome?.result?.has("error") == true) {
                        append("数据暂不可用")
                        continue
                    }
                    val content = parts.fold(data as Any?) { value, key ->
                        when (value) {
                            is JSONObject -> value.opt(key)
                            is JSONArray -> key.toIntOrNull()?.let(value::opt)
                            else -> null
                        }
                    }
                    val reference = match.cellReference()
                    val emptyValue = if (reference != null && parts.size == 4 && parts.last() == "value") {
                        outcome?.result?.optJSONObject("cells")?.optJSONObject(reference.id)?.s("reason", "暂无数据")
                            ?: "分组暂无数据"
                    } else "—"
                    append(if (content == null || content == JSONObject.NULL) emptyValue else content.toString())
                }
            }
            append(template, previous, template.length)
        }
        result.toByteArray(Charsets.UTF_8)
    }
    require(bytes.size <= MaxFileBytes) { "当前查询结果超过 256 KB，请缩小范围" }
    WorkspaceFile(id, row.s("name"), row.s("mime_type"), encoding == "UTF8", bytes, citations)
}

internal fun AtlasStore.readWorkspaceFile(args: JSONObject): JSONObject = readDataset {
    val id = args.getString("id")
    if (!args.optBoolean("template")) return@readDataset fileReadResult(renderWorkspaceFile(id), args)
    val row = one(WORKSPACE_FILES, id) ?: error("文件已删除或不存在")
    val encoding = row.s("encoding")
    val bytes = Base64.decode(row.s("content"), Base64.DEFAULT)
    val file = WorkspaceFile(id, row.s("name"), row.s("mime_type"), encoding == "UTF8", bytes)
    val queries = JSONArray(row.s("queries", "[]"))
    queries.objects().forEach { it.remove("_evidence") }
    fileReadResult(file, args).put("encoding", encoding).put("queries", queries).put("template", true)
}

private fun fileReadResult(file: WorkspaceFile, args: JSONObject): JSONObject {
    val limit = args.optInt("limit", 16000).coerceIn(1, 32000)
    val offset = args.optInt("offset", 0).coerceAtLeast(0)
    val text = file.bytes.takeIf { file.text }?.toString(Charsets.UTF_8)
    val start = if (text == null) 0 else offset.coerceAtMost(text.length)
    val end = if (text == null) 0 else (start + limit).coerceAtMost(text.length)
    return obj("workspaceFileId" to file.id, "id" to file.id, "name" to file.name, "mimeType" to file.mime,
        "size" to file.bytes.size, "content" to text?.substring(start, end),
        "nextOffset" to end.takeIf { text != null && it < text.length })
}
