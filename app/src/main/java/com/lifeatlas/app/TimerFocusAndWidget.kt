package com.lifeatlas.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.widget.RemoteViews
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 纯函数：从计时器多个分段末尾精准扣除 trimSeconds 秒（用于“忘记停表”回溯修正）。
 * 始终保证至少保留 1 秒有效计时记录，不产生负区间或空区间。
 */
internal fun trimTimerPeriods(
    periods: List<Pair<Instant, Instant>>,
    trimSeconds: Long
): List<Pair<Instant, Instant>> {
    if (periods.isEmpty() || trimSeconds <= 0L) return periods
    val totalSec = periods.sumOf { (s, e) -> Duration.between(s, e).seconds.coerceAtLeast(0L) }
    val effectiveTrim = trimSeconds.coerceAtMost((totalSec - 1L).coerceAtLeast(0L))
    if (effectiveTrim <= 0L) return periods
    var remaining = effectiveTrim
    val reversed = mutableListOf<Pair<Instant, Instant>>()
    for ((start, end) in periods.asReversed()) {
        val segSec = Duration.between(start, end).seconds.coerceAtLeast(0L)
        when {
            remaining <= 0L -> reversed.add(start to end)
            remaining >= segSec -> remaining -= segSec
            else -> {
                reversed.add(start to end.minusSeconds(remaining))
                remaining = 0L
            }
        }
    }
    return reversed.asReversed().ifEmpty {
        val first = periods.first().first
        listOf(first to first.plusSeconds(1L))
    }
}

internal fun computeTimerDisplaySeconds(timer: JSONObject, context: Context): Long {
    val periods = JSONArray(timer.s("periods")).objects()
    val saved = periods.sumOf {
        Duration.between(Instant.parse(it.s("start")), Instant.parse(it.s("end"))).seconds.coerceAtLeast(0L)
    }
    val active = if (timer.s("running_at").isNotEmpty()) {
        val sameBoot = !timer.isNull("elapsed_start") &&
            timer.optInt("boot_count", -1) == android.provider.Settings.Global.getInt(context.contentResolver, "boot_count", 0)
        if (sameBoot) ((SystemClock.elapsedRealtime() - timer.getLong("elapsed_start")) / 1000L).coerceAtLeast(0L)
        else Duration.between(Instant.parse(timer.s("running_at")), Instant.now()).seconds.coerceAtLeast(0L)
    } else 0L
    return (saved + active).coerceAtLeast(0L)
}

internal fun formatClockHms(totalSeconds: Long): String {
    val s = totalSeconds.coerceAtLeast(0L)
    return "%02d:%02d:%02d".format(s / 3600L, (s % 3600L) / 60L, s % 60L)
}

/**
 * 忘记停表回溯修正弹窗：点击「结束」时，既可按当前时刻一键保存，
 * 也可快捷扣除 10/30/60 分钟或自定义分钟，精准重算最终起止区间入库。
 */
@Composable
internal fun TimerStopAdjustDialog(
    title: String,
    elapsedSeconds: Long,
    onDismiss: () -> Unit,
    onConfirmStop: (trimMinutes: Int) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val maxTrimMinutes = ((elapsedSeconds - 60L) / 60L).toInt().coerceAtLeast(0)
    var trimInput by rememberSaveable(title) { mutableStateOf("") }
    val trimMinutes = trimInput.toIntOrNull()?.coerceIn(0, maxTrimMinutes) ?: 0
    val adjustedSeconds = (elapsedSeconds - trimMinutes * 60L).coerceAtLeast(1L)

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AtlasDualPillAccent(height = 16.dp)
                Text("结束「$title」计时")
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = colors.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            if (trimMinutes > 0) "修正后计入时长（已回溯 -$trimMinutes 分钟）" else "当前累计时长",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                        Text(
                            formatClockHms(adjustedSeconds),
                            style = MaterialTheme.typography.headlineSmall,
                            color = colors.primary
                        )
                    }
                }
                if (maxTrimMinutes > 0) {
                    Text("忘记按停止了？可快捷回溯结束时间：", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(10, 30, 60).filter { it <= maxTrimMinutes }.forEach { preset ->
                            FilterChip(
                                selected = trimMinutes == preset,
                                onClick = { trimInput = if (trimMinutes == preset) "" else preset.toString() },
                                label = { Text("-$preset 分") }
                            )
                        }
                    }
                    OutlinedTextField(
                        value = trimInput,
                        onValueChange = { trimInput = it.filter(Char::isDigit).take(4) },
                        label = { Text("自定义回溯分钟（最多 $maxTrimMinutes）") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirmStop(trimMinutes) },
                modifier = Modifier.testTag("timer-confirm-stop")
            ) {
                Text(if (trimMinutes > 0) "按修正时长保存" else "结束并保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("继续计时") }
        }
    )
}

/**
 * 构成主义全屏专注计时器界面：
 * 仅在全屏打开且计时器 RUNNING 时运转几何星轨罗盘动效，暂停或退出立即停止取帧。
 */
@Composable
internal fun FocusTimerFullScreen(
    timer: JSONObject,
    title: String,
    vm: AtlasModel,
    onClose: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val haptics = rememberAtlasHaptics()
    val running = timer.s("state") == "RUNNING"
    var seconds by remember(timer.s("id")) { mutableLongStateOf(computeTimerDisplaySeconds(timer, vm.store.appContext)) }
    var showStopDialog by remember { mutableStateOf(false) }

    LaunchedEffect(timer.toString()) {
        while (true) {
            seconds = computeTimerDisplaySeconds(timer, vm.store.appContext)
            kotlinx.coroutines.delay(1000)
        }
    }

    val orbit = rememberActiveOrbitalPhase(active = running, durationMillis = 12000, staticValue = 0.15f, label = "focus-compass-orbit")

    Surface(
        modifier = Modifier.fillMaxSize().testTag("focus-timer-fullscreen"),
        color = colors.background
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .constructivistFacetDecoration(intensity = 1.0f)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AtlasDualPillAccent(height = 18.dp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    Text(
                        if (running) "构成主义专注态 · 实时计时中" else "已暂停 · 随时继续或保存",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (running) colors.primary else colors.onSurfaceVariant
                    )
                }
                AtlasIconButton(AtlasSymbol.Close, "收起专注计时", onClose)
            }

            // 中央构成主义几何星轨罗盘
            Box(Modifier.size(276.dp), contentAlignment = Alignment.Center) {
                Spacer(
                    Modifier
                        .matchParentSize()
                        .drawWithCache {
                            val c = Offset(size.width / 2f, size.height / 2f)
                            val outerR = size.minDimension * 0.45f
                            val midR = size.minDimension * 0.36f
                            val innerR = size.minDimension * 0.27f
                            val sunBrush = Brush.radialGradient(
                                listOf(
                                    tokens.dawnGlow.copy(alpha = if (tokens.dark) 0.22f else 0.28f),
                                    tokens.irisAccent.copy(alpha = 0.08f),
                                    Color.Transparent
                                ),
                                center = c,
                                radius = outerR * 1.15f
                            )
                            val outerStroke = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round)
                            val midStroke = Stroke(1.4.dp.toPx(), cap = StrokeCap.Round)
                            val sweepBrush = Brush.sweepGradient(
                                listOf(Color.Transparent, tokens.irisAccent, colors.primary, tokens.dawnGlow, Color.Transparent),
                                center = c
                            )
                            val facetTriangle = Path().apply {
                                moveTo(c.x, c.y - outerR * 0.96f)
                                lineTo(c.x + outerR * 0.84f, c.y + outerR * 0.48f)
                                lineTo(c.x - outerR * 0.84f, c.y + outerR * 0.48f)
                                close()
                            }
                            val starPath = buildFourPointStarPath(Offset.Zero, 7.dp.toPx(), innerRatio = 0.22f)
                            val primary = colors.primary
                            val dawn = tokens.dawnGlow
                            val trackColor = colors.outlineVariant.copy(alpha = 0.45f)

                            onDrawBehind {
                                drawCircle(sunBrush, radius = outerR * 1.15f, center = c)
                                drawPath(facetTriangle, color = primary.copy(alpha = if (tokens.dark) 0.08f else 0.055f))
                                drawCircle(trackColor, radius = outerR, center = c, style = midStroke)
                                drawCircle(trackColor.copy(alpha = 0.32f), radius = innerR, center = c, style = midStroke)

                                val rot = orbit.value * 360f
                                rotate(rot, pivot = c) {
                                    drawArc(
                                        brush = sweepBrush,
                                        startAngle = -60f,
                                        sweepAngle = 220f,
                                        useCenter = false,
                                        topLeft = Offset(c.x - outerR, c.y - outerR),
                                        size = Size(outerR * 2f, outerR * 2f),
                                        style = outerStroke
                                    )
                                }
                                rotate(-rot * 1.4f + 30f, pivot = c) {
                                    drawArc(
                                        color = dawn.copy(alpha = 0.78f),
                                        startAngle = 15f,
                                        sweepAngle = 135f,
                                        useCenter = false,
                                        topLeft = Offset(c.x - midR, c.y - midR),
                                        size = Size(midR * 2f, midR * 2f),
                                        style = midStroke
                                    )
                                }
                                // 随秒针前进的构成主义四芒星游标
                                val secAngleRad = ((seconds % 60L) * 6.0 - 90.0) * PI / 180.0
                                val starCenter = Offset(
                                    c.x + outerR * cos(secAngleRad).toFloat(),
                                    c.y + outerR * sin(secAngleRad).toFloat()
                                )
                                drawCircle(dawn.copy(alpha = 0.35f), 11.dp.toPx(), starCenter)
                                translate(starCenter.x, starCenter.y) {
                                    drawPath(starPath, color = primary)
                                }
                            }
                        }
                )
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        formatClockHms(seconds),
                        style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Bold),
                        color = colors.onSurface
                    )
                    Text(
                        if (running) "精准计入 · 可切后台常驻通知" else "计时暂停中",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                }
            }

            // 底部控制按钮
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = {
                        haptics()
                        vm.action(
                            if (running) "time.pause" else "time.resume",
                            obj("timerId" to timer.s("id")),
                            if (running) "暂停计时" else "恢复计时"
                        )
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 52.dp)
                ) {
                    Text(if (running) "暂停" else "继续")
                }
                Button(
                    onClick = {
                        haptics()
                        showStopDialog = true
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 52.dp)
                ) {
                    Text("结束保存")
                }
            }
        }
    }

    if (showStopDialog) {
        TimerStopAdjustDialog(
            title = title,
            elapsedSeconds = seconds,
            onDismiss = { showStopDialog = false },
            onConfirmStop = { trimMin ->
                showStopDialog = false
                vm.action("time.stop", obj("timerId" to timer.s("id"), "trimMinutes" to trimMin), "结束计时")
                onClose()
            }
        )
    }
}

/**
 * 计时器常驻通知控制器：有进行中/暂停计时器时在通知栏展示原生 Chronometer 走表与一键暂停/继续/结束按钮。
 */
internal object TimerNotificationController {
    const val CHANNEL_ID = "atlas_timer_ongoing"
    const val NOTIFICATION_ID = 4108
    const val ACTION_PAUSE = "com.lifeatlas.app.TIMER_PAUSE"
    const val ACTION_RESUME = "com.lifeatlas.app.TIMER_RESUME"
    const val ACTION_STOP = "com.lifeatlas.app.TIMER_STOP"

    fun sync(context: Context, store: AtlasStore) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val activeTimers = runCatching {
            store.query("SELECT * FROM atlas_timers WHERE state != 'STOPPED' ORDER BY created_at DESC LIMIT 1")
        }.getOrDefault(emptyList())
        val timer = activeTimers.firstOrNull()
        if (timer == null) {
            manager.cancel(NOTIFICATION_ID)
            return
        }
        if (!manager.areNotificationsEnabled() ||
            (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
        ) {
            return
        }
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "进行中的计时器", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        val timerId = timer.s("id")
        val title = store.one("atlas_objects", timer.s("metric_id"))?.s("title") ?: "活动计时"
        val running = timer.s("state") == "RUNNING"
        val elapsedSec = computeTimerDisplaySeconds(timer, context)

        fun actionPending(action: String, code: Int): PendingIntent {
            val intent = Intent(context, TimerActionReceiver::class.java)
                .setAction(action)
                .setData(Uri.Builder().scheme("lifeatlas").authority(context.packageName).path("timer-action/$timerId").build())
                .putExtra("timer_id", timerId)
            return PendingIntent.getBroadcast(context, code, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        val openApp = PendingIntent.getActivity(
            context, 200,
            Intent(context, MainActivity::class.java)
                .putExtra(AtlasQuickWidgetProvider.EXTRA_WIDGET_ACTION, AtlasQuickWidgetProvider.ACTION_TIMER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("$title · ${if (running) "计时中" else "已暂停"}")
            .setContentText(if (running) "在通知栏可直接暂停或结束保存" else "已累计 ${formatClockHms(elapsedSec)}")
            .setOngoing(running)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .addAction(
                android.R.drawable.ic_media_pause,
                if (running) "暂停" else "继续",
                actionPending(if (running) ACTION_PAUSE else ACTION_RESUME, 201)
            )
            .addAction(
                android.R.drawable.ic_menu_save,
                "结束保存",
                actionPending(ACTION_STOP, 202)
            )

        if (running) {
            builder.setWhen(System.currentTimeMillis() - elapsedSec * 1000L)
            builder.setUsesChronometer(true)
        }
        manager.notify(NOTIFICATION_ID, builder.build())
    }
}

class TimerActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val timerId = intent.getStringExtra("timer_id").orEmpty()
        if (timerId.isBlank()) return
        val pendingResult = goAsync()
        Thread({
            try {
                AtlasStore(context.applicationContext).use { store ->
                    val actionId = when (intent.action) {
                        TimerNotificationController.ACTION_PAUSE -> "time.pause"
                        TimerNotificationController.ACTION_RESUME -> "time.resume"
                        TimerNotificationController.ACTION_STOP -> "time.stop"
                        else -> null
                    }
                    if (actionId != null) {
                        Actions(store).single(actionId, obj("timerId" to timerId))
                        ReminderAlarms(store).sync()
                        TimerNotificationController.sync(context.applicationContext, store)
                        AtlasQuickWidgetProvider.updateAll(context.applicationContext)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("AtlasTimerAction", "Failed to handle timer notification action", e)
            } finally {
                pendingResult.finish()
            }
        }, "atlas-timer-action").start()
    }
}

/**
 * 原生离线桌面小组件：支持桌面一键「速记」「拍小票」「计时」并实时显示今日笔数或当前计时器。
 */
class AtlasQuickWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, buildRemoteViews(context))
        }
    }

    companion object {
        const val EXTRA_WIDGET_ACTION = "atlas_widget_action"
        const val ACTION_QUICK_NOTE = "quick_note"
        const val ACTION_CAMERA_RECEIPT = "camera_receipt"
        const val ACTION_TIMER = "timer"

        fun updateAll(context: Context) {
            runCatching {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, AtlasQuickWidgetProvider::class.java))
                if (ids.isEmpty()) return
                val views = buildRemoteViews(context)
                ids.forEach { manager.updateAppWidget(it, views) }
            }
        }

        private fun launchIntent(context: Context, action: String, reqCode: Int): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_WIDGET_ACTION, action)
                .setData(Uri.Builder().scheme("lifeatlas").authority(context.packageName).path("widget/$action").build())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(context, reqCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        private fun buildRemoteViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_life_atlas)
            val statusText = runCatching {
                AtlasStore(context.applicationContext).use { store ->
                    val running = store.query("SELECT * FROM atlas_timers WHERE state != 'STOPPED' ORDER BY created_at DESC LIMIT 1").firstOrNull()
                    if (running != null) {
                        val title = store.one("atlas_objects", running.s("metric_id"))?.s("title") ?: "活动"
                        val state = if (running.s("state") == "RUNNING") "计时中" else "已暂停"
                        "$title · $state"
                    } else {
                        val today = LocalDate.now().toString()
                        val cnt = store.query("SELECT COUNT(*) n FROM atlas_facts WHERE deleted = 0 AND local_date = ?", arrayOf(today))
                            .firstOrNull()?.optLong("n") ?: 0L
                        if (cnt > 0L) "今日已记 $cnt 笔" else "随时记录生活事实"
                    }
                }
            }.getOrDefault("随时记录生活事实")
            views.setTextViewText(R.id.widget_status, statusText)
            views.setOnClickPendingIntent(R.id.widget_btn_note, launchIntent(context, ACTION_QUICK_NOTE, 301))
            views.setOnClickPendingIntent(R.id.widget_btn_camera, launchIntent(context, ACTION_CAMERA_RECEIPT, 302))
            views.setOnClickPendingIntent(R.id.widget_btn_timer, launchIntent(context, ACTION_TIMER, 303))
            return views
        }
    }
}
