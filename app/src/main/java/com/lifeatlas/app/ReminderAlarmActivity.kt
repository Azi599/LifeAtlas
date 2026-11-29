package com.lifeatlas.app

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 真闹铃前台响铃服务：
 * 1. 走系统闹钟声道（AudioAttributes.USAGE_ALARM）播放系统默认闹铃音，不受媒体静音影响；
 * 2. 同步节奏震动（VibrationEffect.createWaveform + USAGE_ALARM）；
 * 3. 挂载高优先级全屏通知（CATEGORY_ALARM + fullScreenIntent），锁屏状态下也能唤醒亮屏；
 * 4. 内置 2 分钟安全自动静音保护，并在通知栏和全屏页同步支持关闭、5 分钟贪睡与一键顺手记录。
 */
class ReminderAlarmService : Service() {
    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoSilenceRunnable = Runnable { stopRinging(timedOut = true) }

    private var activeReminderId: String = ""
    private var activeTitle: String = "Life Atlas 闹铃"
    private var activeMetricId: String = ""
    private var activeQuickValue: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISMISS -> {
                stopRinging(timedOut = false)
                return START_NOT_STICKY
            }
            ACTION_SNOOZE -> {
                val id = intent.getStringExtra(EXTRA_REMINDER_ID).orEmpty().ifBlank { activeReminderId }
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { activeTitle }
                val metricId = intent.getStringExtra(EXTRA_METRIC_ID).orEmpty().ifBlank { activeMetricId }
                val quickValue = intent.getStringExtra(EXTRA_QUICK_VALUE).orEmpty().ifBlank { activeQuickValue }
                ReminderAlarms.scheduleSnooze(applicationContext, id, title, metricId, quickValue, SNOOZE_MINUTES)
                stopRinging(timedOut = false)
                return START_NOT_STICKY
            }
            else -> {
                activeReminderId = intent?.getStringExtra(EXTRA_REMINDER_ID).orEmpty().ifBlank { "test" }
                activeTitle = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Life Atlas 提醒" }
                activeMetricId = intent?.getStringExtra(EXTRA_METRIC_ID).orEmpty()
                activeQuickValue = intent?.getStringExtra(EXTRA_QUICK_VALUE).orEmpty()
                startRinging(activeReminderId, activeTitle, activeMetricId, activeQuickValue)
                return START_NOT_STICKY
            }
        }
    }

    private fun startRinging(reminderId: String, title: String, metricId: String, quickValue: String) {
        stopAudioAndVibration()
        mainHandler.removeCallbacks(autoSilenceRunnable)
        ensureAlarmChannel(this)

        val fullScreenIntent = Intent(this, ReminderAlarmActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_REMINDER_ID, reminderId)
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_METRIC_ID, metricId)
            putExtra(EXTRA_QUICK_VALUE, quickValue)
        }
        val fullScreenPending = PendingIntent.getActivity(
            this,
            (reminderId.hashCode() and 0x7FFFFFFF) + 100,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dismissIntent = Intent(this, ReminderAlarmService::class.java).setAction(ACTION_DISMISS)
        val dismissPending = PendingIntent.getService(
            this, 1001, dismissIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val snoozeIntent = Intent(this, ReminderAlarmService::class.java).apply {
            action = ACTION_SNOOZE
            putExtra(EXTRA_REMINDER_ID, reminderId)
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_METRIC_ID, metricId)
            putExtra(EXTRA_QUICK_VALUE, quickValue)
        }
        val snoozePending = PendingIntent.getService(
            this, 1002, snoozeIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, ALARM_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText("闹铃响铃中 · 点击进入全屏界面")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreenPending)
            .setFullScreenIntent(fullScreenPending, true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭闹铃", dismissPending)
            .addAction(android.R.drawable.ic_popup_reminder, "${SNOOZE_MINUTES}分钟后再响", snoozePending)

        if (metricId.isNotBlank()) {
            val quickIntent = Intent(this, ReminderReceiver::class.java)
                .setAction(ReminderAlarms.ACTION_QUICK_RECORD)
                .setData(Uri.Builder().scheme("lifeatlas").authority(packageName).path("quick-record/$reminderId").build())
                .putExtra("reminder_id", reminderId)
                .putExtra("metric_id", metricId)
                .putExtra("quick_value", quickValue)
                .putExtra("reminder_title", title)
            val quickPending = PendingIntent.getBroadcast(
                this, reminderId.hashCode(), quickIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_input_add,
                if (quickValue.isNotBlank()) "完成并记录($quickValue)" else "完成并记录",
                quickPending
            )
        }

        val notification = builder.build().apply {
            flags = flags or Notification.FLAG_INSISTENT
        }
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ALARM_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(ALARM_NOTIFICATION_ID, notification)
        }

        startAlarmSound()
        startAlarmVibration()
        runCatching { startActivity(fullScreenIntent) }
        mainHandler.postDelayed(autoSilenceRunnable, AUTO_SILENCE_MS)
    }

    private fun startAlarmSound() {
        val candidates = listOfNotNull(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        )
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        for (uri in candidates) {
            val player = runCatching {
                MediaPlayer().apply {
                    setAudioAttributes(attrs)
                    setDataSource(this@ReminderAlarmService, uri)
                    isLooping = true
                    prepare()
                    start()
                }
            }.getOrNull()
            if (player != null) {
                mediaPlayer = player
                return
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun startAlarmVibration() {
        runCatching {
            val v = if (Build.VERSION.SDK_INT >= 31) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (!v.hasVibrator()) return
            vibrator = v
            val pattern = longArrayOf(0L, 600L, 350L, 600L, 900L)
            val effect = VibrationEffect.createWaveform(pattern, 0)
            if (Build.VERSION.SDK_INT >= 33) {
                val attrs = android.os.VibrationAttributes.Builder()
                    .setUsage(android.os.VibrationAttributes.USAGE_ALARM)
                    .build()
                v.vibrate(effect, attrs)
            } else {
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                v.vibrate(effect, audioAttrs)
            }
        }
    }

    private fun stopAudioAndVibration() {
        runCatching {
            mediaPlayer?.let { p ->
                if (p.isPlaying) p.stop()
                p.release()
            }
        }
        mediaPlayer = null
        runCatching { vibrator?.cancel() }
        vibrator = null
    }

    private fun stopRinging(timedOut: Boolean) {
        mainHandler.removeCallbacks(autoSilenceRunnable)
        stopAudioAndVibration()
        sendBroadcast(Intent(ACTION_ALARM_STOPPED).setPackage(packageName))
        if (timedOut) {
            val nm = getSystemService(NotificationManager::class.java)
            ensureAlarmChannel(this)
            val openApp = PendingIntent.getActivity(
                this, 1003,
                Intent(this, MainActivity::class.java)
                    .putExtra("destination", "reminders")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val missed = NotificationCompat.Builder(this, ALARM_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("未接闹铃 · $activeTitle")
                .setContentText("已自动静音，点击打开提醒列表")
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .build()
            nm.notify("missed/$activeReminderId", 2, missed)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(autoSilenceRunnable)
        stopAudioAndVibration()
        super.onDestroy()
    }

    companion object {
        const val ALARM_CHANNEL_ID = "atlas_reminder_alarms_v2"
        const val ALARM_NOTIFICATION_ID = 4091
        const val SNOOZE_MINUTES = 5
        private const val AUTO_SILENCE_MS = 120_000L

        const val ACTION_RING = "com.lifeatlas.app.ALARM_RING"
        const val ACTION_DISMISS = "com.lifeatlas.app.ALARM_DISMISS"
        const val ACTION_SNOOZE = "com.lifeatlas.app.ALARM_SNOOZE"
        const val ACTION_ALARM_STOPPED = "com.lifeatlas.app.ALARM_STOPPED"

        const val EXTRA_REMINDER_ID = "reminder_id"
        const val EXTRA_TITLE = "reminder_title"
        const val EXTRA_METRIC_ID = "metric_id"
        const val EXTRA_QUICK_VALUE = "quick_value"

        fun ensureAlarmChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(ALARM_CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                ALARM_CHANNEL_ID,
                "Life Atlas 闹铃提醒",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "用于高优先级闹铃响铃、锁屏弹窗与震动提醒"
                setBypassDnd(true)
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                // 闹铃声道由 ReminderAlarmService 的 MediaPlayer 统一循环播放，渠道本身不叠播二次铃声
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
        }

        fun startAlarm(
            context: Context,
            reminderId: String,
            title: String,
            metricId: String = "",
            quickValue: String = ""
        ) {
            val intent = Intent(context, ReminderAlarmService::class.java).apply {
                action = ACTION_RING
                putExtra(EXTRA_REMINDER_ID, reminderId)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_METRIC_ID, metricId)
                putExtra(EXTRA_QUICK_VALUE, quickValue)
            }
            context.startForegroundService(intent)
        }

        fun dismiss(context: Context) {
            runCatching {
                context.startService(Intent(context, ReminderAlarmService::class.java).setAction(ACTION_DISMISS))
            }
        }

        fun triggerTestAlarm(context: Context) {
            startAlarm(context, "test-alarm", "试响闹铃 · Life Atlas", "", "")
        }
    }
}

/**
 * 构成主义晨曦全屏响铃界面：支持锁屏亮屏展示，提供超大按钮关闭闹铃、5 分钟贪睡与一键顺手记录。
 */
class ReminderAlarmActivity : ComponentActivity() {
    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            runCatching {
                getSystemService(KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
            }
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()

        val filter = IntentFilter(ReminderAlarmService.ACTION_ALARM_STOPPED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(stopReceiver, filter)
        }

        val reminderId = intent.getStringExtra(ReminderAlarmService.EXTRA_REMINDER_ID).orEmpty()
        val title = intent.getStringExtra(ReminderAlarmService.EXTRA_TITLE).orEmpty().ifBlank { "Life Atlas 闹铃" }
        val metricId = intent.getStringExtra(ReminderAlarmService.EXTRA_METRIC_ID).orEmpty()
        val quickValue = intent.getStringExtra(ReminderAlarmService.EXTRA_QUICK_VALUE).orEmpty()

        setContent {
            AtlasTheme(ThemeDefaults.config(), dark = true, compact = false) {
                AlarmRingingScreen(
                    title = title,
                    hasQuickRecord = metricId.isNotBlank(),
                    quickValue = quickValue,
                    onDismiss = {
                        ReminderAlarmService.dismiss(this)
                        finish()
                    },
                    onSnooze = {
                        startService(Intent(this, ReminderAlarmService::class.java).apply {
                            action = ReminderAlarmService.ACTION_SNOOZE
                            putExtra(ReminderAlarmService.EXTRA_REMINDER_ID, reminderId)
                            putExtra(ReminderAlarmService.EXTRA_TITLE, title)
                            putExtra(ReminderAlarmService.EXTRA_METRIC_ID, metricId)
                            putExtra(ReminderAlarmService.EXTRA_QUICK_VALUE, quickValue)
                        })
                        finish()
                    },
                    onQuickRecord = {
                        sendBroadcast(
                            Intent(this, ReminderReceiver::class.java)
                                .setAction(ReminderAlarms.ACTION_QUICK_RECORD)
                                .setData(Uri.Builder().scheme("lifeatlas").authority(packageName).path("quick-record/$reminderId").build())
                                .putExtra("reminder_id", reminderId)
                                .putExtra("metric_id", metricId)
                                .putExtra("quick_value", quickValue)
                                .putExtra("reminder_title", title)
                        )
                        ReminderAlarmService.dismiss(this)
                        finish()
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(stopReceiver) }
        super.onDestroy()
    }
}

@Composable
private fun AlarmRingingScreen(
    title: String,
    hasQuickRecord: Boolean,
    quickValue: String,
    onDismiss: () -> Unit,
    onSnooze: () -> Unit,
    onQuickRecord: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    var clockText by remember { mutableStateOf(LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))) }
    LaunchedEffect(Unit) {
        while (true) {
            clockText = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
            delay(5_000L)
        }
    }
    val pulse by rememberInfiniteTransition(label = "alarm-pulse").animateFloat(
        initialValue = 0.88f,
        targetValue = 1.14f,
        animationSpec = infiniteRepeatable(
            animation = tween(950, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "alarm-ring-scale"
    )

    Box(
        Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF141326), Color(0xFF1C1838), Color(0xFF281D3A))
                )
            )
            .systemBarsPadding()
            .padding(horizontal = 28.dp, vertical = 32.dp)
            .testTag("reminder-alarm-fullscreen")
    ) {
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = colors.primary.copy(alpha = 0.22f),
                border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.45f))
            ) {
                Row(
                    Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AtlasGlyph(AtlasSymbol.Star, tokens.dawnGlow, size = 15.dp, accentFill = true)
                    Text("Life Atlas 闹铃", style = MaterialTheme.typography.labelLarge, color = Color.White)
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Box(Modifier.size(136.dp), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.fillMaxSize()) {
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val rOuter = (size.minDimension / 2f) * 0.92f * pulse
                        val rInner = (size.minDimension / 2f) * 0.62f
                        drawCircle(tokens.dawnGlow.copy(alpha = 0.16f), radius = rOuter, center = center)
                        drawCircle(colors.primary.copy(alpha = 0.42f), radius = rInner, center = center, style = Stroke(2.dp.toPx()))
                        drawPath(buildFourPointStarPath(center, 22.dp.toPx(), 0.28f), color = tokens.dawnGlow)
                    }
                }
                Text(
                    clockText,
                    style = MaterialTheme.typography.displayLarge.copy(fontSize = 64.sp, fontWeight = FontWeight.Light),
                    color = Color.White
                )
                Text(
                    title,
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color.White.copy(alpha = 0.94f),
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (hasQuickRecord) {
                    FilledTonalButton(
                        onClick = onQuickRecord,
                        modifier = Modifier.fillMaxWidth().height(54.dp).testTag("alarm-quick-record-btn"),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        AtlasGlyph(AtlasSymbol.Check, size = 18.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (quickValue.isNotBlank()) "已完成并记录（$quickValue）" else "已完成并记录",
                            style = MaterialTheme.typography.titleSmall
                        )
                    }
                }
                OutlinedButton(
                    onClick = onSnooze,
                    modifier = Modifier.fillMaxWidth().height(54.dp).testTag("alarm-snooze-btn"),
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.32f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                ) {
                    Text("${ReminderAlarmService.SNOOZE_MINUTES} 分钟后再响", style = MaterialTheme.typography.titleSmall)
                }
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth().height(58.dp).testTag("alarm-dismiss-btn"),
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.primary, contentColor = colors.onPrimary)
                ) {
                    Text("关闭闹铃", style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}
