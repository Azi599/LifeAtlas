package com.lifeatlas.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * 短时前台保活服务（Android 14+ 使用 shortService 类型，无需额外敏感权限）：
 * 在用户跳转浏览器完成 ChatGPT OAuth 授权的数十秒内防止系统（如 OriginOS / MIUI 后台墓碑）
 * 冻结本应用进程，确保 127.0.0.1 本地回环回调毫秒级可达；授权完成/取消/超时后立即自动销毁。
 */
class OAuthKeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel(this)
        val openApp = PendingIntent.getActivity(
            this,
            4092,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("正在等待 ChatGPT 授权返回…")
            .setContentText("在浏览器点同意后将自动接管并回到 Life Atlas")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openApp)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "atlas_oauth_session"
        private const val NOTIFICATION_ID = 4092
        private const val ACTION_START = "com.lifeatlas.app.OAUTH_KEEP_ALIVE_START"
        private const val ACTION_STOP = "com.lifeatlas.app.OAUTH_KEEP_ALIVE_STOP"

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "账号授权连接",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "登录 ChatGPT 时短暂保持本地授权回调不被系统冻结，完成后自动消失"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        fun start(context: Context) {
            runCatching {
                val intent = Intent(context, OAuthKeepAliveService::class.java).setAction(ACTION_START)
                context.startForegroundService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, OAuthKeepAliveService::class.java))
            }
        }
    }
}
