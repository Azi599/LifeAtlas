package com.lifeatlas.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID

internal data class PendingCameraCapture(
    val filePath: String,
    val contentUri: Uri
)

internal sealed class CameraLaunchOutcome {
    data class Ready(val capture: PendingCameraCapture) : CameraLaunchOutcome()
    data class Unavailable(val reason: String) : CameraLaunchOutcome()
}

internal sealed class CameraResultOutcome {
    data class Captured(val file: File, val uri: Uri) : CameraResultOutcome()
    object Cancelled : CameraResultOutcome()
    data class Failed(val reason: String) : CameraResultOutcome()
}

/**
 * 相机适配层：负责可用相机探测、临时文件与 FileProvider URI 生成及拍照返回结果校验。
 * 绝不在无相机或取消时伪装成图库，且失败/取消时保持现有输入草稿。
 */
internal object CameraCaptureAdapter {
    private const val CAMERA_DIR = "camera"

    fun cameraIntent(): Intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)

    fun hasAvailableCamera(packageManager: PackageManager): Boolean {
        val intent = cameraIntent()
        return intent.resolveActivity(packageManager) != null
    }

    fun cameraDir(cacheDir: File): File = File(cacheDir, CAMERA_DIR).apply { mkdirs() }

    fun createTempPhotoFile(cacheDir: File, prefix: String = "photo"): File {
        val dir = cameraDir(cacheDir)
        cleanupStaleEmptyFiles(dir)
        return File(dir, "${prefix}_${UUID.randomUUID().toString().take(12)}.jpg")
    }

    fun cleanupStaleEmptyFiles(dir: File, maxAgeMs: Long = 30 * 60 * 1000L, nowMs: Long = System.currentTimeMillis()) {
        if (!dir.exists()) return
        dir.listFiles()?.forEach { file ->
            if (file.isFile && (file.length() == 0L || nowMs - file.lastModified() > maxAgeMs)) {
                runCatching { file.delete() }
            }
        }
    }

    fun prepareCameraCapture(
        context: Context,
        authority: String = "${context.packageName}.updates",
        cameraAvailable: Boolean = hasAvailableCamera(context.packageManager)
    ): CameraLaunchOutcome {
        if (!cameraAvailable) {
            return CameraLaunchOutcome.Unavailable("当前设备没有可用的相机")
        }
        return try {
            val file = createTempPhotoFile(context.cacheDir)
            val uri = FileProvider.getUriForFile(context, authority, file)
            CameraLaunchOutcome.Ready(PendingCameraCapture(file.absolutePath, uri))
        } catch (_: Exception) {
            CameraLaunchOutcome.Unavailable("暂时无法准备拍照文件")
        }
    }

    fun resolveCameraResult(success: Boolean, pendingFilePath: String?): CameraResultOutcome {
        val file = pendingFilePath?.takeIf { it.isNotBlank() }?.let(::File)
        if (!success) {
            if (file != null && file.exists() && file.length() == 0L) {
                runCatching { file.delete() }
            }
            return CameraResultOutcome.Cancelled
        }
        if (file == null || !file.exists() || file.length() <= 0L) {
            if (file != null && file.exists()) {
                runCatching { file.delete() }
            }
            return CameraResultOutcome.Failed("未获取到拍摄的照片")
        }
        return CameraResultOutcome.Captured(file, Uri.fromFile(file))
    }
}
