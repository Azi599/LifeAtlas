package com.lifeatlas.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID

object ChatThumbnailCache {
    private const val MAX_CACHE_KB = 8 * 1024 // 上限 8 MB，防止多图与长图场景推高 GPU/内存峰值
    private val cache = object : android.util.LruCache<String, androidx.compose.ui.graphics.ImageBitmap>(MAX_CACHE_KB) {
        override fun sizeOf(key: String, value: androidx.compose.ui.graphics.ImageBitmap): Int {
            // 按像素估算字节数（RGB_565 约 2B/px，保守按 3B/px 计，最小 1 KB）
            val approxBytes = value.width.toLong() * value.height.toLong() * 3L
            return (approxBytes / 1024L).toInt().coerceAtLeast(1)
        }
    }
    fun get(key: String): androidx.compose.ui.graphics.ImageBitmap? = cache.get(key)
    fun put(key: String, bitmap: androidx.compose.ui.graphics.ImageBitmap) { cache.put(key, bitmap) }
    fun clear() { cache.evictAll() }
}

object ChatImageStore {
    private const val DIR_NAME = "chat_images"
    private const val EVENT_MEDIA_DIR_NAME = "event_media"

    fun getDir(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    fun getEventMediaDir(context: Context): File = File(context.filesDir, EVENT_MEDIA_DIR_NAME).apply { mkdirs() }

    fun isEventMediaOwned(context: Context, pathOrUri: String?): Boolean {
        val raw = pathOrUri?.trim()?.takeIf(String::isNotEmpty) ?: return false
        val uri = parseUri(raw)
        val file = if (uri.scheme == "file") File(uri.path.orEmpty()) else File(raw)
        return file.exists() && file.length() > 0 && runCatching {
            file.parentFile?.canonicalFile == getEventMediaDir(context).canonicalFile
        }.getOrDefault(false)
    }

    /**
     * 将已明确记入生活主账的图片提升至独立持久化目录 `event_media/`，
     * 使其生命周期与临时聊天附件目录 `chat_images/` 彻底隔离（清空聊天不会删除主账照片）。
     */
    fun promoteToEventMedia(
        context: Context,
        sourcePathOrUri: String,
        mediaId: String = UUID.randomUUID().toString().take(12),
        keepLocalCopy: Boolean = true,
        originalUri: String = ""
    ): String {
        if (sourcePathOrUri.isBlank()) return sourcePathOrUri
        if (isEventMediaOwned(context, sourcePathOrUri)) {
            val uri = parseUri(sourcePathOrUri)
            return if (uri.scheme == "file") File(uri.path.orEmpty()).absolutePath else sourcePathOrUri
        }
        if (!keepLocalCopy && originalUri.isNotBlank() && !isLocalOwnedCopy(context, originalUri)) {
            val uri = parseUri(originalUri)
            if (uri.scheme == "content") {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            return originalUri
        }
        return try {
            val dir = getEventMediaDir(context)
            val safeId = mediaId.replace(Regex("[^a-zA-Z0-9_-]"), "").ifBlank { UUID.randomUUID().toString().take(12) }
            val targetFile = File(dir, "evt_$safeId.jpg")
            val sourceUri = parseUri(sourcePathOrUri)
            val directFile = when {
                sourceUri.scheme == "file" -> File(sourceUri.path.orEmpty())
                sourcePathOrUri.startsWith("/") || File(sourcePathOrUri).isAbsolute -> File(sourcePathOrUri)
                else -> null
            }
            if (directFile != null && directFile.exists() && directFile.length() > 0 &&
                directFile.extension.lowercase() in setOf("jpg", "jpeg", "png", "webp")
            ) {
                directFile.inputStream().use { input ->
                    FileOutputStream(targetFile).use { output -> input.copyTo(output) }
                }
                if (targetFile.exists() && targetFile.length() > 0) {
                    return targetFile.absolutePath
                }
            }
            // 回退到先解码压缩写入，再迁移到 event_media
            val readable = saveReadableCopy(context, sourcePathOrUri)
            val readableFile = File(readable)
            if (readableFile.exists() && readableFile.length() > 0) {
                readableFile.inputStream().use { input ->
                    FileOutputStream(targetFile).use { output -> input.copyTo(output) }
                }
                if (targetFile.exists() && targetFile.length() > 0) {
                    return targetFile.absolutePath
                }
            }
            sourcePathOrUri
        } catch (_: Throwable) {
            sourcePathOrUri
        }
    }

    fun resolveReadableUri(imageUriStr: String, localPath: String? = null): Uri {
        val localFile = localPath?.takeIf(String::isNotBlank)?.let(::File)
        if (localFile != null && localFile.exists() && localFile.length() > 0) {
            return Uri.fromFile(localFile)
        }
        return parseUri(imageUriStr)
    }

    fun isLocalOwnedCopy(context: Context, pathOrUri: String?): Boolean {
        val raw = pathOrUri?.trim()?.takeIf(String::isNotEmpty) ?: return false
        val uri = parseUri(raw)
        val file = if (uri.scheme == "file") File(uri.path.orEmpty()) else File(raw)
        return file.exists() && file.length() > 0 && runCatching {
            file.parentFile?.canonicalFile == getDir(context).canonicalFile
        }.getOrDefault(false)
    }

    fun parseUri(imageUriStr: String): Uri {
        val trimmed = imageUriStr.trim()
        val file = File(trimmed)
        return if (file.isAbsolute || trimmed.startsWith("/")) {
            Uri.fromFile(file)
        } else {
            Uri.parse(trimmed)
        }
    }

    /**
     * 计算目标尺寸，特别针对长截图反例：
     * 如果是长截图（height / width > 1.8f），绝不按最长边压缩（否则宽度会被缩成极窄导致文字糊死），
     * 而是保持宽度基准（最大 1200，若不足 1200 则保持原宽 100%），高度等比缩放；
     * 普通照片则限制最长边不超过 1600。
     */
    fun calculateTargetDimensions(origW: Int, origH: Int): Pair<Int, Int> {
        if (origW <= 0 || origH <= 0) return origW to origH
        val isLongScreenshot = origH.toFloat() / origW > 1.8f
        return if (isLongScreenshot) {
            if (origW > 1200) {
                val ratio = 1200f / origW
                1200 to (origH * ratio).toInt()
            } else {
                origW to origH
            }
        } else {
            val longest = maxOf(origW, origH)
            if (longest > 1600) {
                val ratio = 1600f / longest
                (origW * ratio).toInt() to (origH * ratio).toInt()
            } else {
                origW to origH
            }
        }
    }

    /**
     * 将图片保存为可读且省空间的本地应用私有副本。
     * - 解决相册原件临时权限失效问题；
     * - 优先尝试持久 URI 授权；
     * - 保证长截图中的每一行文字均清晰可辨；
     * - 采用 JPEG 82% 质量压缩，相较原图极大节省磁盘空间。
     */
    fun saveReadableCopy(context: Context, imageUriStr: String): String {
        if (imageUriStr.isBlank()) return imageUriStr
        return try {
            val dir = getDir(context)
            if (imageUriStr.startsWith(dir.absolutePath)) return imageUriStr

            val uri = parseUri(imageUriStr)
            if (uri.scheme == "file") {
                val path = uri.path.orEmpty()
                val f = File(path)
                if (f.exists() && f.length() > 0 && f.parentFile?.canonicalFile == dir.canonicalFile) {
                    return f.absolutePath
                }
            } else if (uri.scheme == "content") {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }

            val targetFile = File(dir, "img_${UUID.randomUUID().toString().take(12)}.jpg")
            // 先尝试安全将外部 content:// 流一次落盘到临时文件，避免部分 Android 14+ / Photo Picker URI
            // 在多次 openInputStream（先测边界再解码）或并发访问时句柄失效导致第二张图读取失败。
            val stagedTemp: File? = if (uri.scheme == "content") {
                runCatching {
                    val tmp = File(dir, "tmp_${UUID.randomUUID().toString().take(12)}.bin")
                    val copied = openStream(context, uri)?.use { input ->
                        FileOutputStream(tmp).use { output -> input.copyTo(output) }
                    } ?: 0L
                    if (copied > 0L && tmp.exists() && tmp.length() > 0L) tmp else {
                        runCatching { tmp.delete() }
                        null
                    }
                }.getOrNull()
            } else null

            try {
                val decodeUri = stagedTemp?.let { Uri.fromFile(it) } ?: uri
                if (Build.VERSION.SDK_INT >= 28 && decodeUri.scheme in setOf("content", "file")) {
                    val decoded = runCatching {
                        val source = if (decodeUri.scheme == "file") {
                            ImageDecoder.createSource(File(decodeUri.path.orEmpty()))
                        } else {
                            ImageDecoder.createSource(context.contentResolver, decodeUri)
                        }
                        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                            val (targetW, targetH) = calculateTargetDimensions(info.size.width, info.size.height)
                            if (targetW > 0 && targetH > 0) {
                                decoder.setTargetSize(targetW, targetH)
                            }
                            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        }
                    }.getOrNull()
                    if (decoded != null) {
                        FileOutputStream(targetFile).use { out ->
                            decoded.compress(Bitmap.CompressFormat.JPEG, 82, out)
                        }
                        decoded.recycle()
                        if (targetFile.exists() && targetFile.length() > 0L) {
                            return targetFile.absolutePath
                        }
                    }
                }

                val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                openStream(context, decodeUri)?.use { BitmapFactory.decodeStream(it, null, boundsOptions) }
                val origW = boundsOptions.outWidth
                val origH = boundsOptions.outHeight

                if (origW <= 0 || origH <= 0) {
                    return imageUriStr
                }

                val (targetW, targetH) = calculateTargetDimensions(origW, origH)
                val sampleSize = computePowerOfTwoSampleSize(origW, origH, targetW, targetH)

                val decodeOptions = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                }
                val decoded = openStream(context, decodeUri)?.use {
                    BitmapFactory.decodeStream(it, null, decodeOptions)
                } ?: return imageUriStr

                val scaled = if (decoded.width != targetW || decoded.height != targetH) {
                    Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                } else {
                    decoded
                }

                FileOutputStream(targetFile).use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
                }
                if (scaled != decoded) decoded.recycle()
                scaled.recycle()

                if (targetFile.exists() && targetFile.length() > 0L) targetFile.absolutePath else imageUriStr
            } finally {
                if (stagedTemp != null) runCatching { stagedTemp.delete() }
            }
        } catch (_: Throwable) {
            imageUriStr
        }
    }

    internal fun computePowerOfTwoSampleSize(origW: Int, origH: Int, reqW: Int, reqH: Int): Int {
        if (origW <= 0 || origH <= 0 || reqW <= 0 || reqH <= 0) return 1
        var sample = 1
        while ((origW / (sample * 2)) >= reqW && (origH / (sample * 2)) >= reqH) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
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
                    val path = uri.toString()
                    val f = File(path)
                    if (f.exists()) f.inputStream()
                    else runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
                }
            }
        }.getOrNull()
    }

    /**
     * 按需低开销软解码缩略图，默认最长边 132px，ARGB_8888 或 RGB_565。
     */
    fun decodeThumbnail(context: Context, imageUriStr: String, maxDimension: Int = 132): Bitmap? {
        return runCatching {
            val uri = parseUri(imageUriStr)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream(context, uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val origW = bounds.outWidth
            val origH = bounds.outHeight
            if (origW <= 0 || origH <= 0) return null

            val sample = computePowerOfTwoSampleSize(origW, origH, maxDimension, maxDimension)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = openStream(context, uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null

            val longest = maxOf(bmp.width, bmp.height)
            if (longest > maxDimension) {
                val ratio = maxDimension.toFloat() / longest
                val scaled = Bitmap.createScaledBitmap(bmp, (bmp.width * ratio).toInt().coerceAtLeast(1), (bmp.height * ratio).toInt().coerceAtLeast(1), true)
                if (scaled != bmp) bmp.recycle()
                scaled
            } else {
                bmp
            }
        }.getOrNull()
    }

    /**
     * 解码大图供点开回看，最长边默认限制 1600px 防止 OOM。
     */
    fun decodeFull(context: Context, imageUriStr: String, maxDimension: Int = 1600): Bitmap? {
        return runCatching {
            val uri = parseUri(imageUriStr)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream(context, uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val origW = bounds.outWidth
            val origH = bounds.outHeight
            if (origW <= 0 || origH <= 0) return null

            val sample = computePowerOfTwoSampleSize(origW, origH, maxDimension, maxDimension)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
            }
            val bmp = openStream(context, uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null

            val longest = maxOf(bmp.width, bmp.height)
            if (longest > maxDimension) {
                val ratio = maxDimension.toFloat() / longest
                val scaled = Bitmap.createScaledBitmap(bmp, (bmp.width * ratio).toInt().coerceAtLeast(1), (bmp.height * ratio).toInt().coerceAtLeast(1), true)
                if (scaled != bmp) bmp.recycle()
                scaled
            } else {
                bmp
            }
        }.getOrNull()
    }

    /**
     * 清空应用拥有的聊天副本文件，回收只属于聊天的图像缓存，绝不触碰系统相册原件。
     */
    fun clearOwnedCopies(context: Context) {
        runCatching {
            val dir = File(context.filesDir, DIR_NAME)
            if (dir.exists()) {
                dir.listFiles()?.forEach { it.delete() }
            }
        }
    }
}
