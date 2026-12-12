package com.lifeatlas.app

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

private val weekdayLabels = listOf(1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "五", 6 to "六", 7 to "日")

internal fun formatRepeatRule(daily: Boolean, repeatRule: String): String {
    val rule = repeatRule.trim().uppercase()
    return when {
        rule.startsWith("WEEKLY:") -> {
            val days = rule.removePrefix("WEEKLY:").split(",")
                .mapNotNull { it.trim().toIntOrNull()?.takeIf { d -> d in 1..7 } }
                .distinct().sorted()
            if (days.size == 7) "每天"
            else if (days.isEmpty()) "每周"
            else "每周" + days.joinToString("、") { d -> weekdayLabels.first { it.first == d }.second }
        }
        rule.startsWith("MONTHLY:") -> {
            val dom = rule.removePrefix("MONTHLY:").trim().toIntOrNull()?.coerceIn(1, 31) ?: 1
            "每月 $dom 日"
        }
        daily -> "每天"
        else -> ""
    }
}

internal fun reminderSchedule(row: JSONObject): String {
    val zone = row.s("zone")
    val zoneSuffix = if (zone.isNotBlank() && zone != ZoneId.systemDefault().id) " · $zone" else ""
    val clock = row.s("local_time").take(5)
    val date = row.s("local_date")
    val repeat = formatRepeatRule(row.optInt("daily") == 1, row.s("repeat_rule"))
    val base = if (repeat.isNotBlank()) "$repeat $clock$zoneSuffix" else "$date · $clock$zoneSuffix"
    val modeLabel = if (isReminderAlarmMode(row)) "闹铃" else "普通通知"
    return listOfNotNull(
        base,
        modeLabel,
        "一键记录".takeIf { row.s("metric_id").isNotBlank() }
    ).joinToString(" · ")
}

internal fun LazyListScope.reminderItems(
    state: AtlasState, onPermission: () -> Unit, onEdit: (JSONObject) -> Unit,
    onToggle: (JSONObject, Boolean) -> Unit, onCreate: () -> Unit
) {
    item("reminder-permission") { ReminderPermissionNotice(onPermission) }
    if (state.reminders.isEmpty()) item("reminder-empty") {
        AtlasEmptyState("还没有提醒", "支持真闹铃响铃（含锁屏全屏弹窗与 5 分钟贪睡）和单次/每日/每周/每月提醒。", AtlasSymbol.Calendar) {
            TextButton(onClick = onCreate) { Text("设置提醒") }
        }
    }
    items(state.reminders, key = { "reminder-" + it.s("id") }) { reminder ->
        ReminderRow(reminder, state.busy, onEdit = { onEdit(reminder) }, onToggle = { onToggle(reminder, it) })
    }
}

@Composable
private fun ReminderPermissionNotice(onPermission: () -> Unit) {
    val context = LocalContext.current
    val activity = context as? MainActivity
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    var refresh by remember { mutableIntStateOf(0) }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh++
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    val nm = remember { context.getSystemService(NotificationManager::class.java) }
    val enabled = remember(refresh) { nm.areNotificationsEnabled() }
    val exact = remember(refresh) { context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms() }
    val fullScreenAllowed = remember(refresh) {
        if (Build.VERSION.SDK_INT >= 34) nm.canUseFullScreenIntent() else true
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!enabled || !exact || !fullScreenAllowed) OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                when {
                    !enabled -> {
                        Text("通知未开启", style = MaterialTheme.typography.titleSmall)
                        Text("开启通知后才能收到闹铃与提醒。", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = onPermission, contentPadding = PaddingValues(horizontal = 0.dp)) { Text("开启通知") }
                    }
                    !exact -> {
                        Text("允许准时闹铃", style = MaterialTheme.typography.titleSmall)
                        Text("开启后可走系统闹钟调度，手机休眠省电也能准秒响铃。", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = {
                            val uri = "package:${context.packageName}".toUri()
                            val settings = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, uri)
                            runCatching { context.startActivity(settings) }.recoverCatching {
                                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
                            }
                        }, contentPadding = PaddingValues(horizontal = 0.dp)) { Text("去开启准时闹铃") }
                    }
                    !fullScreenAllowed -> {
                        Text("允许锁屏全屏响铃", style = MaterialTheme.typography.titleSmall)
                        Text("开启全屏通知权限后，锁屏状态下闹铃也能直接亮屏弹出关闭界面。", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = {
                            val uri = "package:${context.packageName}".toUri()
                            if (Build.VERSION.SDK_INT >= 34) {
                                runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, uri)) }
                                    .recoverCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)) }
                            }
                        }, contentPadding = PaddingValues(horizontal = 0.dp)) { Text("去开启全屏闹铃") }
                    }
                }
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = colors.surfaceContainerLow,
            border = BorderStroke(1.dp, tokens.controlBorder)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AtlasDualPillAccent(height = 14.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("系统闹钟声道已就绪", style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
                    Text("闹铃走系统闹钟音量并带震动与贪睡", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
                OutlinedButton(
                    onClick = { ReminderAlarmService.triggerTestAlarm(context) },
                    modifier = Modifier.heightIn(min = 38.dp).testTag("reminder-test-alarm"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("试响闹铃", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun ReminderRow(row: JSONObject, busy: Boolean, onEdit: () -> Unit, onToggle: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val enabled = row.optInt("enabled") == 1
    val recurring = isReminderRecurring(row)
    val passed = runCatching {
        !recurring && reminderNextMoment(
            LocalDate.parse(row.s("local_date")), LocalTime.parse(row.s("local_time")),
            ZoneId.of(row.s("zone")), false, row.s("repeat_rule"), Instant.now()
        ) <= Instant.now()
    }.getOrDefault(true)
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).heightIn(min = 66.dp).clickable(role = Role.Button, onClick = onEdit)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                val badgeTint = if (passed) colors.onSurfaceVariant else if (enabled) colors.primary else colors.onSurfaceVariant
                AtlasIconBadge(
                    symbol = AtlasSymbol.Calendar,
                    tint = badgeTint,
                    containerColor = badgeTint.copy(alpha = 0.12f),
                    size = 38.dp,
                    iconSize = 19.dp
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(row.s("title"), style = MaterialTheme.typography.titleSmall)
                    Text(reminderSchedule(row), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    if (passed) Text("时间已过", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }
            if (passed) AtlasIconButton(AtlasSymbol.Pencil, "修改提醒", onEdit, enabled = !busy)
            else Switch(enabled, onToggle, enabled = !busy, modifier = Modifier.semantics {
                contentDescription = if (enabled) "关闭${row.s("title")}" else "开启${row.s("title")}"
            })
        }
    }
}

@Composable
internal fun ReminderDialog(
    reminder: JSONObject?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (JSONObject) -> Unit,
    onDelete: ((String) -> Unit)? = null,
    metrics: List<JSONObject> = emptyList(),
    saveError: String = ""
) {
    val context = LocalContext.current
    val zone = runCatching { ZoneId.of(reminder?.s("zone")) }.getOrDefault(ZoneId.systemDefault())
    val next = remember(reminder) { ZonedDateTime.now(zone).plusMinutes(15).truncatedTo(ChronoUnit.MINUTES) }
    val initRule = reminder?.s("repeat_rule").orEmpty().uppercase()
    val initMode = when {
        initRule.startsWith("WEEKLY:") -> "每周"
        initRule.startsWith("MONTHLY:") -> "每月"
        reminder?.optInt("daily") == 1 -> "每天"
        else -> "一次"
    }
    val initialClockStr = (reminder?.s("local_time")?.takeIf(String::isNotBlank) ?: next.toLocalTime().toString()).take(5)
    var title by rememberSaveable(reminder?.s("id")) { mutableStateOf(reminder?.s("title").orEmpty()) }
    var date by rememberSaveable(reminder?.s("id")) { mutableStateOf(reminder?.s("local_date") ?: next.toLocalDate().toString()) }
    var time by rememberSaveable(reminder?.s("id")) { mutableStateOf(initialClockStr) }
    var repeatMode by rememberSaveable(reminder?.s("id")) { mutableStateOf(initMode) }
    var alarmMode by rememberSaveable(reminder?.s("id")) { mutableStateOf(reminder?.let(::isReminderAlarmMode) ?: true) }
    var weekDays by rememberSaveable(reminder?.s("id")) {
        mutableStateOf(
            if (initRule.startsWith("WEEKLY:")) initRule.removePrefix("WEEKLY:")
            else "${next.dayOfWeek.value}"
        )
    }
    var monthDay by rememberSaveable(reminder?.s("id")) {
        mutableStateOf(
            if (initRule.startsWith("MONTHLY:")) initRule.removePrefix("MONTHLY:")
            else "${next.dayOfMonth}"
        )
    }
    var metricId by rememberSaveable(reminder?.s("id")) { mutableStateOf(reminder?.s("metric_id").orEmpty()) }
    var quickValue by rememberSaveable(reminder?.s("id")) { mutableStateOf(reminder?.s("quick_value").orEmpty()) }
    var error by rememberSaveable { mutableStateOf("") }
    var delete by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val activeWeekSet = weekDays.split(",").mapNotNull { it.trim().toIntOrNull()?.takeIf { d -> d in 1..7 } }.toSet()
    val metricChoices = remember(metrics) {
        listOf("" to "不绑定（仅提醒）") + metrics
            .filter { it.s("type") == "METRIC" && it.optInt("archived") == 0 }
            .map { it.s("id") to it.s("title") }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = { Text(if (reminder == null) "新建提醒" else "修改提醒") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(title, { title = it; error = "" }, modifier = Modifier.fillMaxWidth(),
                    label = { Text("提醒内容") }, singleLine = true)
                AtlasPeriodTabs(
                    options = listOf("闹铃响铃", "普通通知"),
                    selected = if (alarmMode) "闹铃响铃" else "普通通知",
                    onSelect = { alarmMode = (it == "闹铃响铃") }
                )
                AtlasPeriodTabs(listOf("一次", "每天", "每周", "每月"), repeatMode, { repeatMode = it; error = "" })
                when (repeatMode) {
                    "一次" -> DateInput("日期", date) { date = it; error = "" }
                    "每周" -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("重复星期", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                            Row(
                                Modifier.fillMaxWidth().testTag("reminder-weekday-row"),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                weekdayLabels.forEach { (num, label) ->
                                    val selected = num in activeWeekSet
                                    Surface(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(38.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable(role = Role.Checkbox) {
                                                val nextSet = if (selected) activeWeekSet - num else activeWeekSet + num
                                                weekDays = nextSet.sorted().joinToString(",")
                                                error = ""
                                            },
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
                                        border = BorderStroke(
                                            width = if (selected) 1.4.dp else 1.dp,
                                            color = if (selected) colors.primary else tokens.controlBorder
                                        )
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                label,
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                                ),
                                                color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    "每月" -> {
                        OutlinedTextField(
                            value = monthDay,
                            onValueChange = { monthDay = it.filter(Char::isDigit).take(2); error = "" },
                            label = { Text("每月几号（1–31）") },
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                AtlasControl("时间 · $time", AtlasSymbol.History, onClick = {
                    val initial = runCatching { LocalTime.parse(time) }.getOrDefault(next.toLocalTime())
                    TimePickerDialog(context, { _, hour, minute ->
                        time = LocalTime.of(hour, minute).toString().take(5)
                        error = ""
                    }, initial.hour, initial.minute, true).show()
                })
                if (metricChoices.size > 1) {
                    Pick("通知栏一键顺手记录", metricChoices, metricId) { metricId = it }
                    if (metricId.isNotBlank()) {
                        OutlinedTextField(
                            value = quickValue,
                            onValueChange = { quickValue = it },
                            label = { Text("默认记录数值（可留空，如 1 或 250）") },
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                val displayErr = error.ifBlank { saveError }
                if (displayErr.isNotBlank()) Text(displayErr, color = colors.error, style = MaterialTheme.typography.bodySmall)
                if (reminder != null && onDelete != null) TextButton(onClick = { delete = true }) {
                    Text("删除提醒", color = colors.error)
                }
            }
        },
        confirmButton = {
            Button(enabled = !busy && title.trim().length in 1..160, onClick = {
                val dateValue = runCatching { LocalDate.parse(date) }.getOrDefault(LocalDate.now(zone))
                val clockValue = runCatching { LocalTime.parse(time.take(5)) }.getOrNull()
                if (clockValue == null) {
                    error = "请重新选择有效时间。"
                    return@Button
                }
                val computedRule = when (repeatMode) {
                    "每周" -> {
                        if (activeWeekSet.isEmpty()) {
                            error = "请至少选择一天重复星期。"
                            return@Button
                        }
                        "WEEKLY:" + activeWeekSet.sorted().joinToString(",")
                    }
                    "每月" -> {
                        val dom = monthDay.toIntOrNull()
                        if (dom == null || dom !in 1..31) {
                            error = "请输入 1 到 31 之间的每月日期。"
                            return@Button
                        }
                        "MONTHLY:$dom"
                    }
                    else -> ""
                }
                val isDaily = repeatMode == "每天"
                if (repeatMode == "一次" && !dateValue.atTime(clockValue).atZone(zone).isAfter(ZonedDateTime.now(zone))) {
                    error = "这个时间已经过去，请重新选择。"
                } else onSave(
                    obj(
                        "id" to reminder?.s("id"),
                        "title" to title.trim(),
                        "date" to dateValue.toString(),
                        "time" to clockValue.toString().take(5),
                        "daily" to isDaily,
                        "repeatRule" to computedRule,
                        "metricId" to metricId,
                        "quickValue" to quickValue.trim(),
                        "alarmMode" to alarmMode,
                        "zone" to zone.id
                    )
                )
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )

    if (delete && reminder != null && onDelete != null) AlertDialog(
        onDismissRequest = { delete = false }, title = { Text("删除这个提醒？") },
        text = { Text(reminder.s("title")) },
        confirmButton = { Button(onClick = { onDelete(reminder.s("id")); delete = false }) { Text("删除") } },
        dismissButton = { TextButton(onClick = { delete = false }) { Text("取消") } }
    )
}

@Composable
internal fun TimerReminderDialog(
    vm: AtlasModel, metric: JSONObject, initial: Int?, onDismiss: () -> Unit
) {
    var input by rememberSaveable(metric.s("id")) { mutableStateOf(initial?.takeIf { it > 0 }?.toString() ?: "25") }
    val minutes = Offline.timerReminderMinutes(input)
    fun start(delay: Int) {
        vm.action("time.start", obj("metricId" to metric.s("id"), "reminderMinutes" to delay), "开始计时")
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text("${metric.s("title")}计时") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("按实际计时长度提醒，暂停时不计入。")
                OutlinedTextField(input, { input = it }, label = { Text("提醒时间（分钟）") },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(), singleLine = true)
                ActionRow {
                    listOf(15, 25, 45).forEach { value ->
                        TextButton(onClick = { input = value.toString() }) { Text("$value 分钟") }
                    }
                }
                TextButton(onClick = { start(0) }, contentPadding = PaddingValues(horizontal = 0.dp)) {
                    Text("不提醒，直接开始")
                }
            }
        },
        confirmButton = { Button(enabled = minutes != null, onClick = { minutes?.let(::start) }) { Text("开始") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
