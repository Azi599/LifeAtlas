package com.lifeatlas.app.attachment

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.UUID

/**
 * 附件存储管理：
 * 负责沙箱持久化拷贝、临时权限持久化、文件名安全净化与配额限制
 */
object ChatAttachmentStore {
    private const val DIR_NAME = "chat_attachments"
    const val MAX_FILE_SIZE_BYTES = 25 * 1024 * 1024L // 单文件上限 25MB

    fun getDir(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    fun clearOwnedCopies(context: Context) {
        val dir = File(context.filesDir, DIR_NAME)
        if (dir.exists()) {
            dir.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }

    fun parseUri(uriStr: String): Uri {
        val trimmed = uriStr.trim()
        val file = File(trimmed)
        return if (file.isAbsolute || trimmed.startsWith("/")) {
            Uri.fromFile(file)
        } else {
            Uri.parse(trimmed)
        }
    }

    /**
     * 安全净化文件名，防止路径穿越 (Path Traversal) 与危险字符
     */
    fun sanitizeFileName(name: String): String {
        val clean = name.replace('\\', '/').substringAfterLast('/')
            .replace(Regex("[\\x00-\\x1F\\x7F/<>:\"\\\\|?*]"), "_")
            .trim()
            .take(120)
        return if (clean.isBlank()) "attachment_${UUID.randomUUID().toString().take(8)}" else clean
    }

    /**
     * 从 ContentResolver 或 Uri 中解析文件元数据（名称、大小、MimeType）
     */
    fun resolveMetadata(context: Context, uri: Uri): Triple<String, Long, String> {
        var name = ""
        var size = 0L
        val mime = context.contentResolver.getType(uri).orEmpty()

        if (uri.scheme == "content") {
            runCatching {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (cursor.moveToFirst()) {
                        if (nameIdx >= 0) name = cursor.getString(nameIdx).orEmpty()
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                    }
                }
            }
        }

        if (name.isBlank()) {
            val path = uri.path.orEmpty()
            name = path.substringAfterLast('/')
        }
        name = sanitizeFileName(name)

        if (size <= 0L) {
            runCatching {
                openStream(context, uri)?.use { input ->
                    size = input.available().toLong()
                }
            }
        }

        return Triple(name, size, mime)
    }

    /**
     * 将附件安全拷贝至应用私有沙箱目录，避免 ContentUri 临时权限失效
     */
    fun saveAttachmentCopy(context: Context, uriStr: String): Pair<String, Long> {
        if (uriStr.isBlank()) return uriStr to 0L
        val uri = parseUri(uriStr)
        val dir = getDir(context)

        // 已经位于私有目录则直接复用
        if (uri.scheme == "file") {
            val file = File(uri.path.orEmpty())
            if (file.exists() && file.parentFile?.canonicalFile == dir.canonicalFile) {
                return file.absolutePath to file.length()
            }
        }

        // 尝试获取持久权限
        if (uri.scheme == "content") {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }

        val (rawName, _, _) = resolveMetadata(context, uri)
        val ext = rawName.substringAfterLast('.', "")
        val prefix = sanitizeFileName(rawName.substringBeforeLast('.'))
        val targetFileName = "${prefix}_${UUID.randomUUID().toString().take(8)}.${ext}".trimEnd('.')
        val targetFile = File(dir, targetFileName)

        var totalBytes = 0L
        openStream(context, uri)?.use { input ->
            FileOutputStream(targetFile).use { output ->
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    totalBytes += read
                    if (totalBytes > MAX_FILE_SIZE_BYTES) {
                        output.flush()
                        targetFile.delete()
                        throw IllegalStateException("文件大小超过 25MB 限制（已读取 ${totalBytes / (1024 * 1024)}MB）")
                    }
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        } ?: throw IllegalStateException("无法读取该附件内容，可能已被移除或缺少读取权限")

        return targetFile.absolutePath to totalBytes
    }

    fun openStream(context: Context, uri: Uri): InputStream? {
        return runCatching {
            when (uri.scheme) {
                "file" -> {
                    val path = uri.path ?: ""
                    val f = File(path)
                    if (f.exists()) f.inputStream()
                    else {
                        val clean = if (path.startsWith("/") && path.length > 2 && path[2] == ':') path.substring(1) else path
                        val f2 = File(clean)
                        if (f2.exists()) f2.inputStream() else null
                    }
                }
                "content" -> context.contentResolver.openInputStream(uri)
                else -> {
                    val f = File(uri.toString())
                    if (f.exists()) f.inputStream()
                    else runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
                }
            }
        }.getOrNull()
    }
}
