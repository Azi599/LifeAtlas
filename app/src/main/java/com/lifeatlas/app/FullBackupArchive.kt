package com.lifeatlas.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.StringWriter
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal data class ArchiveManifest(
    val format: String,
    val version: Int,
    val schemaVersion: Int,
    val exportedAt: String,
    val turnCount: Int,
    val mediaCount: Int
)

internal data class ArchiveExportSummary(
    val turnCount: Int,
    val mediaCount: Int
)

internal data class ArchiveRestoreSummary(
    val turnCount: Int,
    val mediaCount: Int
)

internal object FullBackupArchive {
    const val FORMAT = "lifeatlas-archive"
    const val VERSION = 1
    const val ENTRY_MANIFEST = "manifest.json"
    const val ENTRY_DATA = "atlas-data.jsonl"
    const val ENTRY_CONVERSATION = "conversation-turns.json"
    const val ENTRY_MEDIA_INDEX = "event-media-index.json"
    const val MEDIA_PREFIX = "media/"
    private const val MAX_SINGLE_MEDIA_BYTES = 25L * 1024L * 1024L
    private const val MAX_ARCHIVE_BYTES = 512L * 1024L * 1024L

    /** 识别字节流头部是否为 ZIP 魔数（PK\x03\x04 或空归档 PK\x05\x06）。 */
    fun isZipMagic(headerBytes: ByteArray): Boolean =
        headerBytes.size >= 4 &&
            headerBytes[0] == 0x50.toByte() &&
            headerBytes[1] == 0x4B.toByte() &&
            ((headerBytes[2] == 0x03.toByte() && headerBytes[3] == 0x04.toByte()) ||
                (headerBytes[2] == 0x05.toByte() && headerBytes[3] == 0x06.toByte()))

    /**
     * 校验 ZIP 条目路径安全性，彻底杜绝 Zip Slip 路径穿越。
     * 仅允许白名单根文件或单层 `media/<安全文件名>`。
     */
    fun sanitizeEntryName(rawName: String?): String? {
        val clean = rawName?.trim()?.replace('\\', '/') ?: return null
        if (clean.isEmpty() || clean.startsWith("/") || clean.contains("..") || clean.contains(":")) return null
        if (clean in setOf(ENTRY_MANIFEST, ENTRY_DATA, ENTRY_CONVERSATION, ENTRY_MEDIA_INDEX)) return clean
        if (clean.startsWith(MEDIA_PREFIX)) {
            val fileName = clean.removePrefix(MEDIA_PREFIX)
            if (fileName.isBlank() || fileName.contains('/') || fileName.startsWith(".")) return null
            if (!Regex("^[a-zA-Z0-9._-]{1,120}$").matches(fileName)) return null
            return MEDIA_PREFIX + fileName
        }
        return null
    }

    fun validateManifest(rawJson: String, currentSchemaVersion: Int): ArchiveManifest {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull()
            ?: error("归档清单格式损坏")
        val format = obj.s("format")
        val version = obj.optInt("version", -1)
        val schemaVersion = obj.optInt("schemaVersion", 2)
        require(format == FORMAT && version == VERSION) { "这不是有效的 Life Atlas 完整归档包" }
        require(schemaVersion <= currentSchemaVersion) { "归档来自更高版本的应用，请先更新 Life Atlas 后再恢复" }
        return ArchiveManifest(
            format = format,
            version = version,
            schemaVersion = schemaVersion,
            exportedAt = obj.s("exportedAt"),
            turnCount = obj.optInt("turnCount", 0),
            mediaCount = obj.optInt("mediaCount", 0)
        )
    }

    /**
     * 纯字节打包函数（供核心导出与 JVM 单元测试共用）：
     * 写入 manifest.json、atlas-data.jsonl、conversation-turns.json、event-media-index.json 与 media/<file>。
     */
    fun writeArchive(
        output: OutputStream,
        schemaVersion: Int,
        dataJsonl: String,
        conversationRows: List<JSONObject>,
        mediaEntries: List<Pair<JSONObject, ByteArray>>
    ): ArchiveExportSummary {
        val mediaIndex = JSONArray()
        val safeMediaPairs = mutableListOf<Pair<String, ByteArray>>()
        val usedNames = hashSetOf<String>()
        mediaEntries.forEachIndexed { idx, (row, bytes) ->
            if (bytes.isEmpty() || bytes.size.toLong() > MAX_SINGLE_MEDIA_BYTES) return@forEachIndexed
            val rawBase = File(row.s("file_path")).name
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .take(80)
                .ifBlank { "media_${idx + 1}.jpg" }
            var candidate = rawBase
            var suffix = 1
            while (!usedNames.add(candidate)) {
                val ext = candidate.substringAfterLast('.', "jpg")
                val stem = candidate.substringBeforeLast('.', candidate).take(60)
                candidate = "${stem}_${suffix++}.$ext"
            }
            val entryName = MEDIA_PREFIX + candidate
            mediaIndex.put(row.copyJson().put("archive_entry", entryName))
            safeMediaPairs.add(entryName to bytes)
        }

        val manifest = obj(
            "format" to FORMAT,
            "version" to VERSION,
            "schemaVersion" to schemaVersion,
            "exportedAt" to Instant.now().toString(),
            "turnCount" to conversationRows.size,
            "mediaCount" to safeMediaPairs.size
        )

        ZipOutputStream(output).use { zip ->
            fun putText(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            putText(ENTRY_MANIFEST, manifest.toString(2))
            putText(ENTRY_DATA, dataJsonl)
            putText(ENTRY_CONVERSATION, JSONArray(conversationRows).toString())
            putText(ENTRY_MEDIA_INDEX, mediaIndex.toString())
            safeMediaPairs.forEach { (entryName, bytes) ->
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return ArchiveExportSummary(
            turnCount = conversationRows.size,
            mediaCount = safeMediaPairs.size
        )
    }

    internal data class ParsedArchivePayload(
        val manifest: ArchiveManifest,
        val dataJsonl: String,
        val conversationRows: List<JSONObject>,
        val mediaIndexRows: List<JSONObject>,
        val mediaBytesByEntry: Map<String, ByteArray>
    )

    /**
     * 安全解包与校验（不触碰数据库，可在内存中或 JVM 单元测试直接验证防 Zip Slip 与完整还原）。
     */
    fun readArchive(input: InputStream, currentSchemaVersion: Int): ParsedArchivePayload {
        var manifestText: String? = null
        var dataJsonl: String? = null
        var conversationText: String? = null
        var mediaIndexText: String? = null
        val mediaBytes = linkedMapOf<String, ByteArray>()
        var totalBytes = 0L

        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) {
                    zip.closeEntry()
                    continue
                }
                val safeName = sanitizeEntryName(entry.name)
                    ?: error("归档包含非法路径条目：${entry.name}")
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(16384)
                while (true) {
                    val n = zip.read(chunk)
                    if (n < 0) break
                    totalBytes += n
                    require(totalBytes <= MAX_ARCHIVE_BYTES) { "归档包体积超出安全上限" }
                    buf.write(chunk, 0, n)
                }
                zip.closeEntry()
                when {
                    safeName == ENTRY_MANIFEST -> manifestText = buf.toString(Charsets.UTF_8.name())
                    safeName == ENTRY_DATA -> dataJsonl = buf.toString(Charsets.UTF_8.name())
                    safeName == ENTRY_CONVERSATION -> conversationText = buf.toString(Charsets.UTF_8.name())
                    safeName == ENTRY_MEDIA_INDEX -> mediaIndexText = buf.toString(Charsets.UTF_8.name())
                    safeName.startsWith(MEDIA_PREFIX) -> {
                        val bytes = buf.toByteArray()
                        if (bytes.isNotEmpty() && bytes.size.toLong() <= MAX_SINGLE_MEDIA_BYTES) {
                            mediaBytes[safeName] = bytes
                        }
                    }
                }
            }
        }

        val manifest = validateManifest(manifestText ?: error("归档缺少 manifest.json"), currentSchemaVersion)
        val jsonl = dataJsonl?.takeIf(String::isNotBlank) ?: error("归档缺少主数据 atlas-data.jsonl")
        val turns = conversationText?.let { raw ->
            runCatching { JSONArray(raw).objects() }.getOrDefault(emptyList())
        }.orEmpty()
        val mediaIndex = mediaIndexText?.let { raw ->
            runCatching { JSONArray(raw).objects() }.getOrDefault(emptyList())
        }.orEmpty()

        return ParsedArchivePayload(
            manifest = manifest,
            dataJsonl = jsonl,
            conversationRows = turns,
            mediaIndexRows = mediaIndex,
            mediaBytesByEntry = mediaBytes
        )
    }

    /** 端到端导出完整归档（主数据库 + 全部对话轮次 + 本地照片原图）。 */
    fun exportToStream(
        context: Context,
        store: AtlasStore,
        conversation: HomeConversation,
        output: OutputStream
    ): ArchiveExportSummary {
        val dataWriter = StringWriter()
        store.export(dataWriter)
        val turns = conversation.exportAllRows()
        val mediaRows = store.exportEventMediaRows()
        val mediaPairs = mediaRows.mapNotNull { row ->
            val path = row.s("file_path").trim()
            if (path.isBlank()) return@mapNotNull null
            val file = File(path)
            if (!file.exists() || !file.isFile || file.length() <= 0L || file.length() > MAX_SINGLE_MEDIA_BYTES) {
                return@mapNotNull null
            }
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@mapNotNull null
            row to bytes
        }
        return writeArchive(
            output = output,
            schemaVersion = store.readableDatabase.version,
            dataJsonl = dataWriter.toString(),
            conversationRows = turns,
            mediaEntries = mediaPairs
        )
    }

    /** 端到端恢复完整归档（自动保存本地恢复点、恢复主账、重写当前设备照片路径并还原对话历史）。 */
    fun restoreFromStream(
        context: Context,
        store: AtlasStore,
        conversation: HomeConversation,
        input: InputStream
    ): ArchiveRestoreSummary {
        val parsed = readArchive(input, store.readableDatabase.version)
        // 1. 先原子恢复主数据（store.import 内部自动落盘覆盖前恢复点并校验外键）
        ByteArrayInputStream(parsed.dataJsonl.toByteArray(Charsets.UTF_8)).bufferedReader().use(store::import)

        // 2. 还原本地照片原图至当前设备私有 event_media 目录并重写路径入库
        val mediaDir = ChatImageStore.getEventMediaDir(context)
        val restoredMediaRows = mutableListOf<JSONObject>()
        for (meta in parsed.mediaIndexRows) {
            val entryName = sanitizeEntryName(meta.s("archive_entry")) ?: continue
            val bytes = parsed.mediaBytesByEntry[entryName] ?: continue
            val fileName = entryName.removePrefix(MEDIA_PREFIX)
            val targetFile = File(mediaDir, fileName)
            // 二次 canonical 防护
            if (targetFile.parentFile?.canonicalFile != mediaDir.canonicalFile) continue
            runCatching {
                targetFile.writeBytes(bytes)
                val row = meta.copyJson().apply {
                    remove("archive_entry")
                    put("file_path", targetFile.absolutePath)
                    put("retention_mode", "LOCAL_COPY")
                    put("deleted", 0)
                }
                restoredMediaRows.add(row)
            }
        }
        val insertedMediaCount = if (restoredMediaRows.isNotEmpty()) {
            store.restoreEventMediaRows(restoredMediaRows)
        } else 0

        // 3. 恢复完整对话历史（含星标与顺序）
        conversation.replaceAllRows(parsed.conversationRows)
        ChatThumbnailCache.clear()

        return ArchiveRestoreSummary(
            turnCount = parsed.conversationRows.size,
            mediaCount = insertedMediaCount
        )
    }
}
