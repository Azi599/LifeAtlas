package com.lifeatlas.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Base64
import java.io.File

/** 保留最小占位结构以兼容既有草稿模型；图片理解已全面交由在线多模态大模型处理，不再内置离线 OCR 模型。 */
data class ImageReading(val text: String = "", val layout: String = "[]")

object ImageText {
    private fun decodeScaledBitmap(context: Context, uri: Uri, maxSide: Int): Bitmap {
        val resolved = if (uri.scheme.isNullOrBlank()) ChatImageStore.parseUri(uri.toString()) else uri
        if (Build.VERSION.SDK_INT >= 28 && resolved.scheme in setOf("content", "file")) {
            val decoded = runCatching {
                val source = if (resolved.scheme == "file") {
                    ImageDecoder.createSource(File(resolved.path.orEmpty()))
                } else {
                    ImageDecoder.createSource(context.contentResolver, resolved)
                }
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val longest = maxOf(info.size.width, info.size.height)
                    if (longest > maxSide) decoder.setTargetSize(
                        (info.size.width.toLong() * maxSide / longest).toInt().coerceAtLeast(1),
                        (info.size.height.toLong() * maxSide / longest).toInt().coerceAtLeast(1)
                    )
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrNull()
            if (decoded != null) return decoded
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ChatImageStore.openStream(context, resolved)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "无法读取这张图片" }
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        val sample = (longest / maxSide).coerceAtLeast(1)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = ChatImageStore.openStream(context, resolved)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: error("无法读取这张图片")
        val curLongest = maxOf(bmp.width, bmp.height)
        if (curLongest <= maxSide) return bmp
        val ratio = maxSide.toFloat() / curLongest
        val scaled = Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * ratio).toInt().coerceAtLeast(1),
            (bmp.height * ratio).toInt().coerceAtLeast(1),
            true
        )
        if (scaled != bmp) bmp.recycle()
        return scaled
    }

    /** 将本地图片缩放编码为高清 JPEG Data URL，直接传给多模态大模型识别。 */
    fun dataUrl(context: Context, uri: Uri, maxSide: Int = 1536): String {
        val rawBitmap = decodeScaledBitmap(context, uri, maxSide)
        val bitmap = if (rawBitmap.config == Bitmap.Config.ARGB_8888) {
            rawBitmap
        } else {
            val converted = rawBitmap.copy(Bitmap.Config.ARGB_8888, false)
            if (converted != null) {
                rawBitmap.recycle()
                converted
            } else {
                rawBitmap
            }
        }
        return try {
            val bytes = java.io.ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, bytes)) { "无法读取这张图片" }
            "data:image/jpeg;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        } finally {
            bitmap.recycle()
        }
    }
}
