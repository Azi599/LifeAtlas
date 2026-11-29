package com.lifeatlas.app

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId

internal fun reminderMoment(date: LocalDate, time: LocalTime, zone: ZoneId, daily: Boolean, after: Instant): Instant =
    reminderNextMoment(date, time, zone, daily, "", after)

/**
 * 纯函数：根据重复规则计算下一次提醒触发时刻。
 * repeatRule 支持：
 * - ""（沿用 daily：单次或每天）
 * - "WEEKLY:1,3,5"（1=周一 … 7=周日）
 * - "MONTHLY:15"（每月几号，若当月天数不足则自动落于月底）
 */
internal fun reminderNextMoment(
    date: LocalDate,
    time: LocalTime,
    zone: ZoneId,
    daily: Boolean,
    repeatRule: String,
    after: Instant
): Instant {
    val rule = repeatRule.trim().uppercase()
    val afterDate = after.atZone(zone).toLocalDate()
    if (rule.startsWith("WEEKLY:")) {
        val daysOfWeek = rule.removePrefix("WEEKLY:")
            .split(",")
            .mapNotNull { it.trim().toIntOrNull()?.takeIf { d -> d in 1..7 } }
            .toSet()
        if (daysOfWeek.isNotEmpty()) {
            var cursor = maxOf(date, afterDate)
            for (step in 0..14) {
                if (cursor.dayOfWeek.value in daysOfWeek) {
                    val candidate = cursor.atTime(time).atZone(zone).toInstant()
                    if (candidate > after) return candidate
                }
                cursor = cursor.plusDays(1)
            }
        }
    } else if (rule.startsWith("MONTHLY:")) {
        val dom = rule.removePrefix("MONTHLY:").trim().toIntOrNull()?.coerceIn(1, 31)
        if (dom != null) {
            val baseDate = maxOf(date, afterDate)
            var ym = YearMonth.from(baseDate)
            for (step in 0..24) {
                val targetDay = ym.atDay(dom.coerceAtMost(ym.lengthOfMonth()))
                if (targetDay >= date) {
                    val candidate = targetDay.atTime(time).atZone(zone).toInstant()
                    if (candidate > after) return candidate
                }
                ym = ym.plusMonths(1)
            }
        }
    }
    var day = if (daily) maxOf(date, afterDate) else date
    var moment = day.atTime(time).atZone(zone).toInstant()
    if (daily && moment <= after) {
        day = day.plusDays(1)
        moment = day.atTime(time).atZone(zone).toInstant()
    }
    return moment
}

internal fun isReminderRecurring(reminder: JSONObject): Boolean =
    reminder.optInt("daily") == 1 || reminder.s("repeat_rule").isNotBlank()

internal fun isReminderAlarmMode(reminder: JSONObject): Boolean =
    reminder.optInt("alarm_mode", 1) != 0

internal class ReminderAlarms(private val store: AtlasStore) {
    private val context = store.appContext
    private val manager = context.getSystemService(AlarmManager::class.java)
    private val savedSchedules = context.getSharedPreferences("scheduled_reminders", Context.MODE_PRIVATE)

    fun sync() = synchronized(lock) {
        val previous = savedSchedules.getStringSet("active", emptySet()).orEmpty()
        val active = buildSet {
            val now = Instant.now()
            store.reminders().filter { it.optInt("enabled") == 1 }.forEach { reminder ->
                runCatching {
                    val key = "scheduled/" + reminder.s("id")
                    val date = LocalDate.parse(reminder.s("local_date"))
                    val clock = LocalTime.parse(reminder.s("local_time"))
                    val zone = ZoneId.of(reminder.s("zone").ifBlank { ZoneId.systemDefault().id })
                    val daily = reminder.optInt("daily") == 1
                    val repeatRule = reminder.s("repeat_rule")
                    val recurring = daily || repeatRule.isNotBlank()
                    val nowLocal = now.atZone(zone)
                    val version = reminder.s("updated_at")
                    val lastSchedule = savedSchedules.getString(key, "")
                    val previouslyScheduled = lastSchedule
                        ?.takeIf { it.substringBefore('|') == version }?.substringAfter('|')
                        ?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    val canDeliverLate = previouslyScheduled != null && previouslyScheduled <= now &&
                        if (recurring) previouslyScheduled.atZone(zone).toLocalDate() == nowLocal.toLocalDate()
                        else Duration.between(previouslyScheduled, now).toHours() < 24
                    val scheduled = if (canDeliverLate) previouslyScheduled!!
                    else reminderNextMoment(date, clock, zone, daily, repeatRule, now)
                    if (scheduled <= now && !canDeliverLate) return@runCatching
                    savedSchedules.edit().putString(key, "$version|$scheduled").apply()
                    schedule(
                        key = key,
                        clock = AlarmManager.RTC_WAKEUP,
                        time = scheduled.toEpochMilli(),
                        planned = scheduled.toString(),
                        useAlarmClock = true
                    )
                    add(key)
                }.onFailure { err ->
                    android.util.Log.w("AtlasReminders", "Skipped malformed reminder ${reminder.s("id")}", err)
                }
            }

            store.query("""
                SELECT t.* FROM atlas_timers t JOIN atlas_objects o ON o.id = t.metric_id
                WHERE t.state = 'RUNNING' AND t.reminder_minutes > 0 AND o.archived = 0
            """.trimIndent()).forEach { timer ->
                val elapsed = timerElapsedMillis(timer, context)
                val target = timer.getInt("reminder_minutes") * 60_000L
                val key = "timer/" + timer.s("id")
                val alreadySent = savedSchedules.getBoolean("delivered/$key", false)
                if (!alreadySent) {
                    schedule(key, AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + (target - elapsed).coerceAtLeast(500L))
                    add(key)
                }
            }
        }
        (previous - active).forEach { key -> manager.cancel(alarmIntent(key)) }
        savedSchedules.edit().apply {
            (previous - active).filter { it.startsWith("scheduled/") }.forEach { remove(it) }
            putStringSet("active", active)
        }.apply()
    }

    private fun alarmIntent(key: String, planned: String? = null): PendingIntent {
        val data = Uri.Builder().scheme("lifeatlas").authority(context.packageName).path(key).build()
        val intent = Intent(context, ReminderReceiver::class.java).setAction(RECEIVE).setData(data)
        if (planned != null) intent.putExtra("planned", planned)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun schedule(
        key: String,
        clock: Int,
        time: Long,
        planned: String? = null,
        useAlarmClock: Boolean = false
    ) {
        val operation = alarmIntent(key, planned)
        try {
            if (useAlarmClock && clock == AlarmManager.RTC_WAKEUP && manager.canScheduleExactAlarms()) {
                val showIntent = PendingIntent.getActivity(
                    context,
                    (key.hashCode() and 0x7FFFFFFF) + 7,
                    Intent(context, MainActivity::class.java)
                        .setData(Uri.Builder().scheme("lifeatlas").authority(context.packageName).path("reminders").build())
                        .putExtra("destination", "reminders")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                manager.setAlarmClock(AlarmManager.AlarmClockInfo(time, showIntent), operation)
            } else if (manager.canScheduleExactAlarms()) {
                manager.setExactAndAllowWhileIdle(clock, time, operation)
            } else {
                manager.setAndAllowWhileIdle(clock, time, operation)
            }
        } catch (_: SecurityException) {
            manager.setAndAllowWhileIdle(clock, time, operation)
        }
    }

    fun deliver(intent: Intent) = synchronized(lock) {
        if (intent.action == ACTION_SNOOZE_DUE) {
            val id = intent.getStringExtra(ReminderAlarmService.EXTRA_REMINDER_ID).orEmpty().ifBlank { "snooze" }
            val title = intent.getStringExtra(ReminderAlarmService.EXTRA_TITLE).orEmpty().ifBlank { "Life Atlas 闹铃" }
            val metricId = intent.getStringExtra(ReminderAlarmService.EXTRA_METRIC_ID).orEmpty()
            val quickValue = intent.getStringExtra(ReminderAlarmService.EXTRA_QUICK_VALUE).orEmpty()
            triggerAlarmOrFallback(id, title, metricId, quickValue)
            return
        }
        val parts = intent.data?.pathSegments.orEmpty()
        val id = parts.getOrNull(1) ?: return
        when (parts.firstOrNull()) {
            "scheduled" -> deliverReminder(id, intent.getStringExtra("planned"))
            "timer" -> deliverTimer(id)
        }
    }

    private fun triggerAlarmOrFallback(reminderId: String, title: String, metricId: String, quickValue: String) {
        val started = runCatching {
            ReminderAlarmService.startAlarm(context, reminderId, title, metricId, quickValue)
            true
        }.getOrDefault(false)
        if (!started) {
            notify("scheduled/$reminderId", title, "闹铃时间到了", "reminders", quickAction = buildQuickAction(reminderId, title, metricId, quickValue), highAlert = true)
        }
    }

    private fun buildQuickAction(id: String, title: String, metricId: String, quickValue: String): NotificationCompat.Action? {
        if (metricId.isBlank()) return null
        val actionIntent = Intent(context, ReminderReceiver::class.java)
            .setAction(ACTION_QUICK_RECORD)
            .setData(Uri.Builder().scheme("lifeatlas").authority(context.packageName).path("quick-record/$id").build())
            .putExtra("reminder_id", id)
            .putExtra("metric_id", metricId)
            .putExtra("quick_value", quickValue)
            .putExtra("reminder_title", title)
        val pending = PendingIntent.getBroadcast(
            context, id.hashCode(), actionIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Action.Builder(
            android.R.drawable.ic_input_add,
            if (quickValue.isNotBlank()) "已完成并记录 ($quickValue)" else "已完成并记录",
            pending
        ).build()
    }

    fun quickRecordFromNotification(intent: Intent) = synchronized(lock) {
        val reminderId = intent.getStringExtra("reminder_id").orEmpty()
        val metricId = intent.getStringExtra("metric_id").orEmpty()
        val quickValue = intent.getStringExtra("quick_value").orEmpty()
        val title = intent.getStringExtra("reminder_title").orEmpty()
        if (metricId.isBlank()) return
        val metric = store.one("atlas_objects", metricId)?.takeIf { it.optInt("archived") == 0 } ?: return
        val zone = ZoneId.systemDefault()
        val instant = Instant.now()
        val args = obj(
            "metricId" to metricId,
            "date" to instant.atZone(zone).toLocalDate().toString(),
            "occurredAt" to instant.toString(),
            "zone" to zone.id
        )
        if (quickValue.isNotBlank()) args.put("value", quickValue)
        Actions(store).single("atlas.record", args)
        val unit = runCatching { JSONObject(metric.s("config", "{}")).s("unit") }.getOrDefault("")
        val summary = listOf(metric.s("title"), quickValue, unit).filter(String::isNotBlank).joinToString(" ")
        ReminderAlarmService.dismiss(context)
        notify("scheduled/$reminderId", title.ifBlank { metric.s("title") }, "已完成并记录：$summary", "history", quickAction = null)
        AtlasQuickWidgetProvider.updateAll(context)
    }

    private fun deliverReminder(id: String, planned: String?) {
        val whenDue = planned?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return
        // 容忍系统合并唤醒最多提前 60 秒触发，避免早到 3 秒就被静默丢弃
        if (whenDue > Instant.now().plusSeconds(60)) return
        val reminder = store.one("atlas_reminders", id)?.takeIf { it.optInt("enabled") == 1 } ?: return
        val zone = ZoneId.of(reminder.s("zone"))
        val moment = whenDue.atZone(zone)
        if (moment.toLocalDate() < LocalDate.parse(reminder.s("local_date")) ||
            whenDue != moment.toLocalDate().atTime(LocalTime.parse(reminder.s("local_time"))).atZone(zone).toInstant()) {
            return
        }
        val recurring = isReminderRecurring(reminder)
        if (recurring && moment.toLocalDate() != LocalDate.now(zone)) return
        if (!recurring) {
            if (moment.toLocalDate() != LocalDate.parse(reminder.s("local_date"))) return
            val active = store.transact("提醒到时", "reminder-delivered-$id-$planned", includeInUndo = false) {
                val current = store.one("atlas_reminders", id)
                val ready = current != null && current.optInt("enabled") == 1 &&
                    current.s("updated_at") == reminder.s("updated_at")
                if (ready) store.put("atlas_reminders", current!!.put("enabled", 0).put("updated_at", now()))
                obj("alert" to ready)
            }.optBoolean("alert")
            if (!active) return
        }
        savedSchedules.edit().remove("scheduled/$id").apply()
        val metricId = reminder.s("metric_id")
        val quickValue = reminder.s("quick_value")
        val title = reminder.s("title")
        if (isReminderAlarmMode(reminder)) {
            triggerAlarmOrFallback(id, title, metricId, quickValue)
        } else {
            val quickAction = buildQuickAction(id, title, metricId, quickValue)
            val contentText = if (metricId.isNotBlank()) "到提醒时间了，可在通知栏一键记录" else "到提醒时间了"
            notify("scheduled/$id", title, contentText, "reminders", quickAction = quickAction, highAlert = true)
        }
    }

    private fun deliverTimer(id: String) {
        val timer = store.one("atlas_timers", id)?.takeIf { it.s("state") == "RUNNING" } ?: return
        val minutes = timer.optInt("reminder_minutes")
        if (minutes <= 0 || timerElapsedMillis(timer, context) < minutes * 60_000L) return
        val title = store.one("atlas_objects", timer.s("metric_id"))?.takeIf { it.optInt("archived") == 0 }?.s("title") ?: return
        val delivered = "delivered/timer/$id"
        if (savedSchedules.getBoolean(delivered, false)) return
        savedSchedules.edit().putBoolean(delivered, true).apply()
        notify("timer/$id", title, "有效计时已达到 $minutes 分钟", "analytics")
    }

    private fun notify(
        key: String,
        title: String,
        content: String,
        page: String,
        quickAction: NotificationCompat.Action? = null,
        highAlert: Boolean = false
    ) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled() ||
            Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val channelId = if (highAlert) CHANNEL_V2 else CHANNEL
        if (notifications.getNotificationChannel(channelId) == null) {
            val ch = NotificationChannel(
                channelId,
                if (highAlert) "Life Atlas 重要提醒" else "Life Atlas 提醒",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 350L, 200L, 350L)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                if (highAlert) {
                    val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                    setSound(
                        sound,
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                }
            }
            notifications.createNotificationChannel(ch)
        }
        val contentIntent = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
            .setData(Uri.Builder().scheme("lifeatlas").authority(context.packageName).path(page).build())
            .putExtra("destination", page)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(if (highAlert) NotificationCompat.CATEGORY_REMINDER else NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
        if (quickAction != null) builder.addAction(quickAction)
        notifications.notify(key, 1, builder.build())
    }

    companion object {
        private val lock = Any()
        const val RECEIVE = "com.lifeatlas.app.REMINDER_DUE"
        const val ACTION_SNOOZE_DUE = "com.lifeatlas.app.REMINDER_SNOOZE_DUE"
        const val ACTION_QUICK_RECORD = "com.lifeatlas.app.REMINDER_QUICK_RECORD"
        const val CHANNEL = "atlas_reminders"
        const val CHANNEL_V2 = "atlas_reminders_v2"

        fun scheduleSnooze(
            context: Context,
            reminderId: String,
            title: String,
            metricId: String,
            quickValue: String,
            minutes: Int = ReminderAlarmService.SNOOZE_MINUTES
        ) {
            val manager = context.getSystemService(AlarmManager::class.java)
            val triggerAt = System.currentTimeMillis() + minutes * 60_000L
            val intent = Intent(context, ReminderReceiver::class.java).apply {
                action = ACTION_SNOOZE_DUE
                data = Uri.Builder().scheme("lifeatlas").authority(context.packageName).path("snooze/$reminderId").build()
                putExtra(ReminderAlarmService.EXTRA_REMINDER_ID, reminderId)
                putExtra(ReminderAlarmService.EXTRA_TITLE, title)
                putExtra(ReminderAlarmService.EXTRA_METRIC_ID, metricId)
                putExtra(ReminderAlarmService.EXTRA_QUICK_VALUE, quickValue)
            }
            val op = PendingIntent.getBroadcast(
                context,
                (reminderId.hashCode() and 0x7FFFFFFF) + 900,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            try {
                if (manager.canScheduleExactAlarms()) {
                    val show = PendingIntent.getActivity(
                        context, 901,
                        Intent(context, MainActivity::class.java)
                            .putExtra("destination", "reminders")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    manager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, show), op)
                } else {
                    manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, op)
                }
            } catch (_: SecurityException) {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, op)
            }
        }
    }
}

internal fun timerElapsedMillis(timer: JSONObject, context: Context): Long =
    timerIntervals(timer, context).sumOf { (start, end) -> Duration.between(start, end).toMillis().coerceAtLeast(0) }

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = goAsync()
        Thread({
            try {
                AtlasStore(context.applicationContext).use { store ->
                    val alarms = ReminderAlarms(store)
                    when (intent.action) {
                        ReminderAlarms.RECEIVE, ReminderAlarms.ACTION_SNOOZE_DUE -> alarms.deliver(intent)
                        ReminderAlarms.ACTION_QUICK_RECORD -> alarms.quickRecordFromNotification(intent)
                    }
                    alarms.sync()
                }
            } catch (e: Exception) {
                android.util.Log.w("AtlasReminders", "Could not update scheduled reminders", e)
            } finally {
                result.finish()
            }
        }, "atlas-reminders").start()
    }
}
