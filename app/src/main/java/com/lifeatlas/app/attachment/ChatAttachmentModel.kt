package com.lifeatlas.app.attachment

import com.lifeatlas.app.DraftImage
import com.lifeatlas.app.ImageReading
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * 附件分类，明确界定哪些能真实读取分析、哪些仅作为附件保留
 */
enum class AttachmentCategory(val label: String, val readable: Boolean) {
    IMAGE("图片", true),
    TEXT_TABLE("表格", true),
    TEXT_DOCUMENT("纯文本文档", true),
    WORD_DOCUMENT("Word文档", true),
    PDF_DOCUMENT("PDF文档", true),
    UNSUPPORTED("不支持直接读取", false);

    companion object {
        fun fromExtension(ext: String, mime: String? = null): AttachmentCategory {
            val cleanExt = ext.trim().lowercase(Locale.ROOT).removePrefix(".")
            return when {
                cleanExt in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic") ||
                    mime?.startsWith("image/") == true -> IMAGE
                cleanExt in setOf("csv", "tsv") ||
                    mime in setOf("text/csv", "text/tab-separated-values") -> TEXT_TABLE
                cleanExt in setOf("txt", "md", "markdown", "json", "log", "xml", "html", "htm", "yaml", "yml", "ini", "conf", "properties") ||
                    mime?.startsWith("text/") == true || mime in setOf("application/json", "application/xml") -> TEXT_DOCUMENT
                cleanExt == "docx" || mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> WORD_DOCUMENT
                cleanExt == "pdf" || mime == "application/pdf" -> PDF_DOCUMENT
                else -> UNSUPPORTED
            }
        }
    }
}

/**
 * 附件内容提取状态
 */
enum class ReadingStatus(val label: String) {
    PENDING("等待读取"),
    READING("正在读取"),
    SUCCESS("已读取内容"),
    UNSUPPORTED("不支持读取内容"),
    FAILED("读取失败")
}

/**
 * 统一会话附件模型
 */
data class ChatAttachment(
    val id: String = UUID.randomUUID().toString(),
    val uri: String = "",
    val name: String,
    val extension: String = name.substringAfterLast('.', "").lowercase(Locale.ROOT),
    val mimeType: String = "",
    val sizeBytes: Long = 0L,
    val category: AttachmentCategory = AttachmentCategory.fromExtension(extension, mimeType),
    val localPath: String? = null,
    val readingStatus: ReadingStatus = if (category.readable) ReadingStatus.PENDING else ReadingStatus.UNSUPPORTED,
    val extractedText: String? = null,
    val extractedSummary: String? = null,
    val forReply: Boolean = false,
    val errorMessage: String? = null,
    val timestamp: Long = System.currentTimeMillis()
) {
    val isImage: Boolean get() = category == AttachmentCategory.IMAGE

    fun formattedSize(): String {
        if (sizeBytes <= 0L) return "0 B"
        return when {
            sizeBytes < 1024 -> "$sizeBytes B"
            sizeBytes < 1024 * 1024 -> "%.1f KB".format(Locale.US, sizeBytes / 1024.0)
            else -> "%.1f MB".format(Locale.US, sizeBytes / (1024.0 * 1024.0))
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("uri", uri)
        put("name", name)
        put("extension", extension)
        put("mimeType", mimeType)
        put("sizeBytes", sizeBytes)
        put("category", category.name)
        put("localPath", localPath)
        put("readingStatus", readingStatus.name)
        put("extractedText", extractedText)
        put("extractedSummary", extractedSummary)
        put("forReply", forReply)
        put("errorMessage", errorMessage)
        put("timestamp", timestamp)
    }

    fun toDraftImage(): DraftImage {
        val reading = if (extractedText != null) {
            ImageReading(extractedText, "")
        } else null
        return DraftImage(uri = localPath ?: uri, reading = reading, forReply = forReply)
    }

    companion object {
        fun fromJson(json: JSONObject): ChatAttachment {
            val catStr = json.optString("category", AttachmentCategory.UNSUPPORTED.name)
            val cat = runCatching { AttachmentCategory.valueOf(catStr) }.getOrDefault(AttachmentCategory.UNSUPPORTED)
            val statStr = json.optString("readingStatus", ReadingStatus.PENDING.name)
            val stat = runCatching { ReadingStatus.valueOf(statStr) }.getOrDefault(ReadingStatus.PENDING)

            return ChatAttachment(
                id = json.optString("id", UUID.randomUUID().toString()),
                uri = json.optString("uri", ""),
                name = json.optString("name", "未命名附件"),
                extension = json.optString("extension", ""),
                mimeType = json.optString("mimeType", ""),
                sizeBytes = json.optLong("sizeBytes", 0L),
                category = cat,
                localPath = json.optString("localPath").takeIf { it.isNotBlank() },
                readingStatus = stat,
                extractedText = json.optString("extractedText").takeIf { it.isNotBlank() },
                extractedSummary = json.optString("extractedSummary").takeIf { it.isNotBlank() },
                forReply = json.optBoolean("forReply", false),
                errorMessage = json.optString("errorMessage").takeIf { it.isNotBlank() },
                timestamp = json.optLong("timestamp", System.currentTimeMillis())
            )
        }

        fun fromImageUri(uriStr: String, forReply: Boolean = false): ChatAttachment {
            val file = File(uriStr)
            val name = if (file.name.isNotBlank()) file.name else "图片_${uriStr.hashCode() and 0xFFFF}.jpg"
            val ext = name.substringAfterLast('.', "jpg").lowercase(Locale.ROOT)
            val cat = AttachmentCategory.fromExtension(ext, "image/jpeg")
            val size = if (file.exists()) file.length() else 0L

            return ChatAttachment(
                uri = uriStr,
                name = name,
                extension = ext,
                mimeType = "image/jpeg",
                sizeBytes = size,
                category = cat,
                localPath = if (file.exists()) file.absolutePath else null,
                readingStatus = ReadingStatus.PENDING,
                forReply = forReply
            )
        }
    }
}
