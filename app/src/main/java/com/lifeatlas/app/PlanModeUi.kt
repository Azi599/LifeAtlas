package com.lifeatlas.app

import android.app.TimePickerDialog
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val ledgerTimeFmt = DateTimeFormatter.ofPattern("MM-dd HH:mm")

internal fun LazyListScope.planModeItems(
    workspace: PlanWorkspaceData,
    metrics: List<JSONObject>,
    reminders: List<JSONObject>,
    subTab: String,
    onSubTabChange: (String) -> Unit,
    expandedPlanId: String?,
    onExpandPlan: (String?) -> Unit,
    celebratingPlanId: String?,
    onTogglePlan: (String) -> Unit,
    onVerifyPlanWithPhoto: (AtlasPlan, Boolean) -> Unit = { _, _ -> },
    onFailPlan: (String) -> Unit,
    onMakeupFailed: (String, String) -> Unit,
    onExcuseFailed: (String, String) -> Unit,
    onFreezePlan: (String, String) -> Unit,
    onSetGlobalVacation: (String) -> Unit,
    onDismissCatchUp: () -> Unit,
    onEditPlan: (AtlasPlan) -> Unit,
    onToggleEnabled: (AtlasPlan, Boolean) -> Unit,
    onDeletePlan: (String) -> Unit,
    onCreatePlan: () -> Unit,
    onCreateQuickTemplate: (title: String, kind: PlanKind, weeklyTarget: Int, reward: Int, penalty: Int) -> Unit,
    onCreateReward: () -> Unit,
    onRedeemReward: (String) -> Unit,
    onDeleteReward: (String) -> Unit,
    busy: Boolean
) {
    val today = LocalDate.now()
    val todayStr = today.toString()
    val reminderMap = reminders.associateBy { it.s("id") }

    val activePlans = workspace.plans.filter { !it.archived && it.enabled }
    val todayPlans = activePlans.filter { plan ->
        when (plan.kind) {
            PlanKind.DAILY -> plan.targetDate <= todayStr
            PlanKind.WEEKLY -> plan.targetDate <= PlanEngine.weekStart(today).plusDays(6).toString()
            PlanKind.ONCE -> {
                val done = PlanEngine.isCompletedForDate(plan, today)
                val failed = PlanEngine.isFailedForDate(plan, today)
                plan.targetDate <= todayStr || (!done && !failed)
            }
        }
    }
    val todayDoneCount = todayPlans.count { PlanEngine.isCompletedForDate(it, today) }
    val maxStreak = activePlans.maxOfOrNull { PlanEngine.currentStreak(it, today) } ?: 0
    val graceAvailable = workspace.hasMonthlyGraceAvailable(today)
    val vacationActive = workspace.isVacationActive(today)

    val recentFailedMakeup = activePlans.flatMap { plan ->
        val cutoff = today.minusDays(7).toString()
        plan.failedPeriods.filter { pk -> pk >= cutoff && pk !in plan.completedPeriods }
            .map { pk -> plan to pk }
    }.sortedByDescending { it.second }.take(5)

    item("plan-starlight-hero") {
        StarlightHeroCard(
            points = workspace.points,
            todayDone = todayDoneCount,
            todayTotal = todayPlans.size,
            maxStreak = maxStreak,
            graceAvailable = graceAvailable,
            vacationActive = vacationActive,
            vacationUntil = workspace.vacationUntilDate,
            busy = busy,
            onSetGlobalVacation = onSetGlobalVacation
        )
    }

    val catchUp = workspace.catchUpSummary
    if (catchUp != null && catchUp.hasVisibleContent) {
        item("plan-catchup-summary") {
            CatchUpSummaryCard(
                summary = catchUp,
                busy = busy,
                onMakeup = onMakeupFailed,
                onExcuse = onExcuseFailed,
                onDismiss = onDismissCatchUp
            )
        }
    } else if (recentFailedMakeup.isNotEmpty()) {
        item("plan-recent-failed") {
            RecentFailedMakeupCard(
                items = recentFailedMakeup,
                busy = busy,
                onMakeup = onMakeupFailed,
                onExcuse = onExcuseFailed
            )
        }
    }

    item("plan-sub-tabs") {
        AtlasPeriodTabs(
            options = listOf("今日计划", "全部计划", "星辉兑换"),
            selected = subTab,
            onSelect = onSubTabChange
        )
    }

    when (subTab) {
        "今日计划" -> {
            val pendingToday = todayPlans.filter { !PlanEngine.isCompletedForDate(it, today) && !PlanEngine.isFailedForDate(it, today) }
            val completedToday = todayPlans.filter { PlanEngine.isCompletedForDate(it, today) }
            val failedToday = todayPlans.filter { PlanEngine.isFailedForDate(it, today) && !PlanEngine.isCompletedForDate(it, today) }

            if (todayPlans.isEmpty()) {
                item("plan-empty-today") {
                    PlanEmptyWelcomeCard(
                        onCreatePlan = onCreatePlan,
                        onPickTemplate = onCreateQuickTemplate
                    )
                }
            } else {
                if (pendingToday.isNotEmpty()) {
                    item("plan-sec-pending") { AtlasSectionTitle("待完成（${pendingToday.size}）") }
                    items(pendingToday, key = { "today-pending-${it.id}" }) { plan ->
                        PlanItemCard(
                            plan = plan,
                            workspace = workspace,
                            linkedReminder = reminderMap[plan.reminderId],
                            today = today,
                            expanded = expandedPlanId == plan.id,
                            celebrating = celebratingPlanId == plan.id,
                            busy = busy,
                            onExpand = { onExpandPlan(if (expandedPlanId == plan.id) null else plan.id) },
                            onToggle = { onTogglePlan(plan.id) },
                            onVerifyWithPhoto = { useCamera -> onVerifyPlanWithPhoto(plan, useCamera) },
                            onFail = { onFailPlan(plan.id) },
                            onFreeze = { until -> onFreezePlan(plan.id, until) },
                            onEdit = { onEditPlan(plan) },
                            onDelete = { onDeletePlan(plan.id) }
                        )
                    }
                }
                if (completedToday.isNotEmpty()) {
                    item("plan-sec-done") { AtlasSectionTitle("已完成（${completedToday.size}）") }
                    items(completedToday, key = { "today-done-${it.id}" }) { plan ->
                        PlanItemCard(
                            plan = plan,
                            workspace = workspace,
                            linkedReminder = reminderMap[plan.reminderId],
                            today = today,
                            expanded = expandedPlanId == plan.id,
                            celebrating = celebratingPlanId == plan.id,
                            busy = busy,
                            onExpand = { onExpandPlan(if (expandedPlanId == plan.id) null else plan.id) },
                            onToggle = { onTogglePlan(plan.id) },
                            onVerifyWithPhoto = { useCamera -> onVerifyPlanWithPhoto(plan, useCamera) },
                            onFail = { onFailPlan(plan.id) },
                            onFreeze = { until -> onFreezePlan(plan.id, until) },
                            onEdit = { onEditPlan(plan) },
                            onDelete = { onDeletePlan(plan.id) }
                        )
                    }
                }
                if (failedToday.isNotEmpty()) {
                    item("plan-sec-failed") { AtlasSectionTitle("未完成（${failedToday.size}）") }
                    items(failedToday, key = { "today-fail-${it.id}" }) { plan ->
                        PlanItemCard(
                            plan = plan,
                            workspace = workspace,
                            linkedReminder = reminderMap[plan.reminderId],
                            today = today,
                            expanded = expandedPlanId == plan.id,
                            celebrating = celebratingPlanId == plan.id,
                            busy = busy,
                            onExpand = { onExpandPlan(if (expandedPlanId == plan.id) null else plan.id) },
                            onToggle = { onTogglePlan(plan.id) },
                            onVerifyWithPhoto = { useCamera -> onVerifyPlanWithPhoto(plan, useCamera) },
                            onFail = { onFailPlan(plan.id) },
                            onFreeze = { until -> onFreezePlan(plan.id, until) },
                            onEdit = { onEditPlan(plan) },
                            onDelete = { onDeletePlan(plan.id) }
                        )
                    }
                }
            }
        }

        "全部计划" -> {
            val all = workspace.plans.filterNot { it.archived }
            if (all.isEmpty()) {
                item("plan-empty-all") {
                    PlanEmptyWelcomeCard(
                        onCreatePlan = onCreatePlan,
                        onPickTemplate = onCreateQuickTemplate
                    )
                }
            } else {
                items(all, key = { "all-plan-${it.id}" }) { plan ->
                    PlanManageCard(
                        plan = plan,
                        linkedReminder = reminderMap[plan.reminderId],
                        today = today,
                        busy = busy,
                        onToggleEnabled = { en -> onToggleEnabled(plan, en) },
                        onFreeze = { until -> onFreezePlan(plan.id, until) },
                        onEdit = { onEditPlan(plan) },
                        onDelete = { onDeletePlan(plan.id) }
                    )
                }
            }
        }

        else -> {
            item("reward-header") {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    AtlasSectionTitle("星辉心愿")
                    TextButton(
                        enabled = !busy,
                        onClick = onCreateReward,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("添加心愿")
                    }
                }
            }
            if (workspace.rewards.isEmpty()) {
                item("reward-empty") {
                    AtlasEmptyState("还没有心愿", "攒够星辉即可兑换奖励。", AtlasSymbol.Star) {
                        TextButton(onClick = onCreateReward) { Text("添加心愿") }
                    }
                }
            } else {
                items(workspace.rewards, key = { "reward-${it.id}" }) { reward ->
                    StarlightRewardCard(
                        reward = reward,
                        currentPoints = workspace.points,
                        busy = busy,
                        onRedeem = { onRedeemReward(reward.id) },
                        onDelete = { onDeleteReward(reward.id) }
                    )
                }
            }

            item("ledger-header") {
                val totalCount = workspace.ledgerTotalCount.coerceAtLeast(workspace.ledger.size)
                AtlasSectionTitle(if (totalCount > 0) "星辉流水（$totalCount）" else "星辉流水")
            }
            if (workspace.ledger.isEmpty()) {
                item("ledger-empty") {
                    AtlasEmptyState("暂无星辉流水", "完成或结算计划后将记录在此。", AtlasSymbol.Star)
                }
            } else {
                items(workspace.ledger, key = { "ledger-${it.id}" }) { entry ->
                    StarlightLedgerRow(entry)
                }
            }
        }
    }
}

@Composable
private fun StarlightHeroCard(
    points: Int,
    todayDone: Int,
    todayTotal: Int,
    maxStreak: Int,
    graceAvailable: Boolean,
    vacationActive: Boolean,
    vacationUntil: String,
    busy: Boolean,
    onSetGlobalVacation: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val context = LocalContext.current
    val (rank, progress) = remember(points) { resolveStarlightRank(points) }
    val animatedPoints by animateIntAsState(
        targetValue = points,
        animationSpec = tween(260),
        label = "starlight-points"
    )
    var vacationDialogOpen by remember { mutableStateOf(false) }
    var vacationDatePickerOpen by remember { mutableStateOf(false) }

    OutlinedCard(Modifier.fillMaxWidth().testTag("plan-starlight-hero")) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        listOf(
                            colors.primary.copy(alpha = if (tokens.dark) 0.14f else 0.06f),
                            tokens.dawnGlow.copy(alpha = if (tokens.dark) 0.10f else 0.09f),
                            colors.surface
                        )
                    )
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AtlasGlyph(AtlasSymbol.Star, colors.primary, size = 15.dp, accentFill = true)
                    Text(rank.title, style = MaterialTheme.typography.labelLarge, color = colors.primary)
                }
                Text(
                    text = if (todayTotal > 0) "今日 $todayDone / $todayTotal" else "今日待启程",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant
                )
            }

            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    animatedPoints.toString(),
                    style = MaterialTheme.typography.displaySmall,
                    color = if (points < 0) colors.error else colors.primary
                )
                Text(
                    "星辉",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp)
                )
            }

            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(colors.surfaceContainerHighest)
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(progress.coerceIn(0.03f, 1f))
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(2.dp))
                        .background(
                            Brush.horizontalGradient(
                                if (points < 0) listOf(colors.error, colors.tertiary)
                                else listOf(colors.primary, tokens.dawnGlow)
                            )
                        )
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val statusLine = listOfNotNull(
                    if (graceAvailable) "本月免扣盾 1/1" else "免扣盾已用",
                    if (maxStreak > 0) "连胜 $maxStreak" else null
                ).joinToString(" · ")
                Text(
                    statusLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant
                )
                Text(
                    text = if (vacationActive) "休假至 ${vacationUntil.removePrefix("${LocalDate.now().year}-")}" else "休假",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (vacationActive) colors.tertiary else colors.primary,
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.extraSmall)
                        .clickable(enabled = !busy, role = Role.Button) { vacationDialogOpen = true }
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
    }

    if (vacationDialogOpen) {
        val today = LocalDate.now()
        AlertDialog(
            onDismissRequest = { vacationDialogOpen = false },
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            title = { Text("休假模式") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "休假期间免打卡、不扣星辉且保住连胜。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                    if (vacationActive) {
                        Text("当前休假至 $vacationUntil", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { vacationDialogOpen = false; onSetGlobalVacation(today.toString()) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                        ) { Text("今天") }
                        FilledTonalButton(
                            onClick = { vacationDialogOpen = false; onSetGlobalVacation(today.plusDays(2).toString()) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                        ) { Text("3 天") }
                        FilledTonalButton(
                            onClick = { vacationDialogOpen = false; onSetGlobalVacation(today.plusDays(6).toString()) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                        ) { Text("7 天") }
                    }
                    OutlinedButton(
                        onClick = {
                            vacationDialogOpen = false
                            vacationDatePickerOpen = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("选择截止日期") }
                }
            },
            confirmButton = {
                if (vacationActive) {
                    TextButton(onClick = { vacationDialogOpen = false; onSetGlobalVacation("") }) {
                        Text("结束休假")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { vacationDialogOpen = false }) { Text("关闭") }
            }
        )
    }
    if (vacationDatePickerOpen) {
        val initial = runCatching { LocalDate.parse(vacationUntil) }.getOrDefault(LocalDate.now().plusDays(3))
        DayChoiceDialog(
            selectedDate = initial,
            onDismiss = { vacationDatePickerOpen = false },
            onSelect = { picked ->
                vacationDatePickerOpen = false
                onSetGlobalVacation(picked.toString())
            }
        )
    }
}

@Composable
private fun CatchUpSummaryCard(
    summary: PlanCatchUpSummary,
    busy: Boolean,
    onMakeup: (String, String) -> Unit,
    onExcuse: (String, String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val actionableItems = summary.items.filter { it.status == PlanPeriodStatus.FAILED }.take(4)

    OutlinedCard(Modifier.fillMaxWidth().testTag("plan-catchup-card")) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val notes = buildList {
                if (summary.graceWaivedCount > 0) add("免扣盾挡掉 ${summary.graceWaivedCount} 次")
                if (summary.deductedTotal > 0) add("扣 ${summary.deductedTotal} 星辉")
                if (summary.cappedWaivedCount > 0) add("其余 ${summary.cappedWaivedCount} 次已封顶免扣")
            }.joinToString(" · ")

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("近期小结", style = MaterialTheme.typography.titleSmall)
                    if (notes.isNotBlank()) {
                        Text(
                            notes,
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    modifier = Modifier.heightIn(min = 32.dp)
                ) { Text("知道了", style = MaterialTheme.typography.labelMedium) }
            }

            actionableItems.forEach { item ->
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(item.planTitle, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${item.periodKey} · -${item.deductedPoints}", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                    TextButton(
                        enabled = !busy,
                        onClick = { onExcuse(item.planId, item.periodKey) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) { Text("请假返还") }
                    TextButton(
                        enabled = !busy,
                        onClick = { onMakeup(item.planId, item.periodKey) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) { Text("补记") }
                }
            }
        }
    }
}

@Composable
private fun RecentFailedMakeupCard(
    items: List<Pair<AtlasPlan, String>>,
    busy: Boolean,
    onMakeup: (String, String) -> Unit,
    onExcuse: (String, String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("近期未完成（${items.size}）", style = MaterialTheme.typography.titleSmall)
            items.forEach { (plan, periodKey) ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(plan.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("$periodKey · -${plan.penaltyPoints}", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                    TextButton(
                        enabled = !busy,
                        onClick = { onExcuse(plan.id, periodKey) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) { Text("请假返还") }
                    TextButton(
                        enabled = !busy,
                        onClick = { onMakeup(plan.id, periodKey) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) { Text("补记") }
                }
            }
        }
    }
}

@Composable
private fun PlanItemCard(
    plan: AtlasPlan,
    workspace: PlanWorkspaceData,
    linkedReminder: JSONObject?,
    today: LocalDate,
    expanded: Boolean,
    celebrating: Boolean,
    busy: Boolean,
    onExpand: () -> Unit,
    onToggle: () -> Unit,
    onVerifyWithPhoto: (Boolean) -> Unit,
    onFail: () -> Unit,
    onFreeze: (String) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val haptics = rememberAtlasHaptics()
    val done = remember(plan, today) { PlanEngine.isCompletedForDate(plan, today) }
    val failed = remember(plan, today) { PlanEngine.isFailedForDate(plan, today) }
    val frozen = remember(plan, workspace, today) { PlanEngine.isProtectedForDate(plan, workspace, today) }
    val weeklyCount = remember(plan, today) { PlanEngine.weeklyCountForDate(plan, today) }
    val streak = remember(plan, today) { PlanEngine.currentStreak(plan, today) }
    val alarmClock = linkedReminder?.takeIf { it.optInt("enabled", 1) == 1 }?.s("local_time")?.take(5).orEmpty()
    val requiresPhoto = remember(plan.note, plan.title) { planRequiresPhotoProof(plan) }
    var photoProofDialogOpen by remember(plan.id) { mutableStateOf(false) }

    val metaLine = remember(plan, today, weeklyCount, streak, frozen, alarmClock) {
        listOfNotNull(
            when (plan.kind) {
                PlanKind.ONCE -> if (plan.targetDate == today.toString()) "今日截止" else plan.targetDate
                PlanKind.DAILY -> "每日"
                PlanKind.WEEKLY -> "本周 $weeklyCount/${plan.weeklyTarget}"
            },
            if (frozen) "请假中" else null,
            if (streak >= 2) "连胜 $streak" else null,
            alarmClock.takeIf(String::isNotBlank),
            plan.note.takeIf(String::isNotBlank)
        ).joinToString(" · ")
    }

    OutlinedCard(Modifier.fillMaxWidth().testTag("plan-card-${plan.id}")) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onExpand)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable(
                            enabled = !busy,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = LocalIndication.current,
                            role = Role.Checkbox,
                            onClick = {
                                haptics()
                                if (!done && requiresPhoto) {
                                    photoProofDialogOpen = true
                                } else {
                                    onToggle()
                                }
                            }
                        )
                        .testTag("plan-check-${plan.id}"),
                    contentAlignment = Alignment.Center
                ) {
                    if (plan.kind == PlanKind.WEEKLY && !done) {
                        Box(
                            Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(if (weeklyCount > 0) colors.primaryContainer else Color.Transparent)
                                .border(1.5.dp, if (weeklyCount > 0) colors.primary else tokens.controlBorder, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "$weeklyCount/${plan.weeklyTarget}",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                color = if (weeklyCount > 0) colors.primary else colors.onSurfaceVariant
                            )
                        }
                    } else {
                        Box(
                            Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        done -> colors.primary
                                        failed -> colors.errorContainer
                                        frozen -> colors.tertiaryContainer
                                        else -> Color.Transparent
                                    }
                                )
                                .border(
                                    1.6.dp,
                                    when {
                                        done -> colors.primary
                                        failed -> colors.error
                                        frozen -> colors.tertiary
                                        else -> tokens.controlBorder
                                    },
                                    CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            when {
                                done -> AtlasGlyph(AtlasSymbol.Check, colors.onPrimary, size = 15.dp)
                                failed -> AtlasGlyph(AtlasSymbol.Close, colors.error, size = 13.dp)
                                frozen -> Text("假", style = MaterialTheme.typography.labelSmall, color = colors.onTertiaryContainer)
                            }
                        }
                    }
                    if (celebrating) {
                        AtlasStarBurstCelebration(triggerKey = "${plan.id}-${plan.completedPeriods.size}", size = 44.dp)
                    }
                }

                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = plan.title,
                        style = MaterialTheme.typography.titleSmall.copy(
                            textDecoration = if (done) TextDecoration.LineThrough else TextDecoration.None
                        ),
                        color = if (done) colors.onSurfaceVariant else colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (metaLine.isNotBlank()) {
                        Text(
                            text = metaLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (failed && !done) colors.error else colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("+${plan.rewardPoints}", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    if (plan.penaltyPoints > 0) {
                        Text("-${plan.penaltyPoints}", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(tween(180)) + fadeIn(tween(150)),
                exit = shrinkVertically(tween(150)) + fadeOut(tween(120))
            ) {
                Column {
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = colors.outlineVariant.copy(alpha = 0.6f))
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (!done) {
                                TextButton(
                                    enabled = !busy,
                                    onClick = { haptics(); onVerifyWithPhoto(false) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("plan-verify-photo-${plan.id}")
                                ) { Text("发图验货") }
                            }
                            if (!failed) {
                                TextButton(
                                    enabled = !busy,
                                    onClick = { haptics(); onFail() },
                                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) { Text("未完成") }
                            } else {
                                TextButton(
                                    enabled = !busy,
                                    onClick = { haptics(); onToggle() },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) { Text("改判完成") }
                            }
                            TextButton(
                                enabled = !busy,
                                onClick = {
                                    haptics()
                                    if (plan.isFrozenOn(today)) onFreeze("") else onFreeze(today.plusDays(2).toString())
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) { Text(if (plan.isFrozenOn(today)) "恢复" else "请假") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            TextButton(
                                enabled = !busy,
                                onClick = onEdit,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) { Text("编辑") }
                            TextButton(
                                enabled = !busy,
                                onClick = onDelete,
                                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) { Text("删除") }
                        }
                    }
                }
            }
        }
    }

    if (photoProofDialogOpen) {
        AlertDialog(
            onDismissRequest = { photoProofDialogOpen = false },
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            title = { Text(plan.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (plan.note.isNotBlank()) {
                        Text(
                            "验收条件：${plan.note}",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                    Button(
                        enabled = !busy,
                        onClick = {
                            photoProofDialogOpen = false
                            onVerifyWithPhoto(false)
                        },
                        modifier = Modifier.fillMaxWidth().testTag("plan-proof-pick-${plan.id}")
                    ) {
                        AtlasGlyph(AtlasSymbol.Photo, colors.onPrimary, size = 16.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("选截图交给 AI 验货")
                    }
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            photoProofDialogOpen = false
                            onVerifyWithPhoto(true)
                        },
                        modifier = Modifier.fillMaxWidth().testTag("plan-proof-camera-${plan.id}")
                    ) {
                        AtlasGlyph(AtlasSymbol.Camera, colors.primary, size = 16.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("拍照交给 AI 验货")
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        photoProofDialogOpen = false
                        onToggle()
                    },
                    modifier = Modifier.testTag("plan-proof-manual-${plan.id}")
                ) { Text("直接手动打卡") }
            },
            dismissButton = {
                TextButton(onClick = { photoProofDialogOpen = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun PlanManageCard(
    plan: AtlasPlan,
    linkedReminder: JSONObject?,
    today: LocalDate,
    busy: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onFreeze: (String) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val streak = remember(plan, today) { PlanEngine.currentStreak(plan, today) }
    val alarmClock = linkedReminder?.takeIf { it.optInt("enabled", 1) == 1 }?.s("local_time")?.take(5).orEmpty()

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(plan.title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        listOfNotNull(
                            if (plan.kind == PlanKind.WEEKLY) "每周 ${plan.weeklyTarget} 次" else plan.kind.badge,
                            "+${plan.rewardPoints}/-${plan.penaltyPoints}",
                            alarmClock.takeIf(String::isNotBlank),
                            plan.note.takeIf(String::isNotBlank),
                            if (plan.isFrozenOn(today)) "请假至 ${plan.frozenUntilDate}" else null,
                            if (streak > 0) "连胜 $streak" else null
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(checked = plan.enabled, enabled = !busy, onCheckedChange = onToggleEnabled)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    enabled = !busy,
                    onClick = { if (plan.isFrozenOn(today)) onFreeze("") else onFreeze(today.plusDays(2).toString()) }
                ) { Text(if (plan.isFrozenOn(today)) "恢复" else "请假") }
                TextButton(enabled = !busy, onClick = onEdit) { Text("编辑") }
                TextButton(
                    enabled = !busy,
                    onClick = onDelete,
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                ) { Text("删除") }
            }
        }
    }
}

@Composable
private fun StarlightRewardCard(
    reward: StarlightReward,
    currentPoints: Int,
    busy: Boolean,
    onRedeem: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val haptics = rememberAtlasHaptics()
    val affordable = currentPoints >= reward.costPoints
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AtlasIconBadge(
                symbol = AtlasSymbol.Star,
                tint = if (affordable) colors.primary else colors.onSurfaceVariant,
                containerColor = if (affordable) colors.primaryContainer else colors.surfaceContainerHigh,
                size = 36.dp,
                iconSize = 17.dp
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(reward.title, style = MaterialTheme.typography.titleSmall)
                Text(
                    listOfNotNull(
                        "${reward.costPoints} 星辉",
                        if (!affordable) "差 ${reward.costPoints - currentPoints}" else "可兑换",
                        if (reward.redeemedCount > 0) "已兑 ${reward.redeemedCount} 次" else null
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (affordable) colors.primary else colors.onSurfaceVariant
                )
            }
            FilledTonalButton(
                enabled = affordable && !busy,
                onClick = { haptics(); onRedeem() },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) { Text("兑换") }
            AtlasIconButton(AtlasSymbol.Delete, "删除心愿", onDelete, enabled = !busy)
        }
    }
}

@Composable
private fun StarlightLedgerRow(entry: StarlightEntry) {
    val colors = MaterialTheme.colorScheme
    val timeLabel = remember(entry.createdAt) {
        runCatching {
            Instant.parse(entry.createdAt).atZone(ZoneId.systemDefault()).format(ledgerTimeFmt)
        }.getOrDefault("")
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(entry.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(entry.reason.label, timeLabel.takeIf(String::isNotBlank), "结余 ${entry.balanceAfter}")
                        .joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant
                )
            }
            val deltaText = when {
                entry.delta > 0 -> "+${entry.delta}"
                entry.delta < 0 -> "${entry.delta}"
                else -> "0"
            }
            Text(
                text = deltaText,
                style = MaterialTheme.typography.titleSmall,
                color = when {
                    entry.delta > 0 -> colors.primary
                    entry.delta < 0 -> colors.error
                    else -> colors.onSurfaceVariant
                }
            )
        }
    }
}

@Composable
private fun PlanEmptyWelcomeCard(
    onCreatePlan: () -> Unit,
    onPickTemplate: (title: String, kind: PlanKind, weeklyTarget: Int, reward: Int, penalty: Int) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val templates = remember {
        listOf(
            Triple("每天睡眠 7 小时", PlanKind.DAILY, Pair(20, 15)),
            Triple("运动 30 分钟", PlanKind.WEEKLY, Pair(40, 30)),
            Triple("阅读 20 分钟", PlanKind.DAILY, Pair(10, 5))
        )
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("还没有计划", style = MaterialTheme.typography.titleMedium)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                templates.forEach { (title, kind, scores) ->
                    Surface(
                        onClick = { onPickTemplate(title, kind, if (kind == PlanKind.WEEKLY) 3 else 1, scores.first, scores.second) },
                        shape = MaterialTheme.shapes.small,
                        color = colors.surfaceContainerLow
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text(title, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "${if (kind == PlanKind.WEEKLY) "每周 3 次" else kind.badge} · +${scores.first} / -${scores.second}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            AtlasGlyph(AtlasSymbol.Plus, colors.primary, size = 16.dp)
                        }
                    }
                }
            }
            Button(onClick = onCreatePlan, modifier = Modifier.fillMaxWidth()) {
                Text("新建计划")
            }
        }
    }
}

/**
 * 极简通透的计划编辑弹窗（严格对齐 Forms.kt 与晨曦星图风格）：
 * 砍掉繁复的机器阈值套娃表单，只需写自然语言标题与验收条件，由 AI 自动读懂并按语义核验打卡。
 */
@Composable
internal fun PlanEditorDialog(
    initial: AtlasPlan?,
    metrics: List<JSONObject>,
    reminders: List<JSONObject>,
    onDismiss: () -> Unit,
    onSave: (plan: AtlasPlan, reminderEnabled: Boolean, reminderTime: String) -> Unit
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current

    val initialReminder = remember(initial, reminders) {
        initial?.reminderId?.takeIf(String::isNotBlank)?.let { rid ->
            reminders.firstOrNull { it.s("id") == rid }
        }
    }

    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var criteria by remember { mutableStateOf(initial?.note.orEmpty()) }
    var kind by remember { mutableStateOf(initial?.kind ?: PlanKind.DAILY) }
    var targetDate by remember { mutableStateOf(initial?.targetDate ?: LocalDate.now().toString()) }
    var weeklyTarget by remember { mutableIntStateOf((initial?.weeklyTarget ?: 3).coerceIn(1, 7)) }
    var rewardText by remember { mutableStateOf((initial?.rewardPoints ?: 20).toString()) }
    var penaltyText by remember { mutableStateOf((initial?.penaltyPoints ?: 15).toString()) }
    val presets = remember { listOf(PlanDifficulty.LIGHT, PlanDifficulty.STANDARD, PlanDifficulty.CHALLENGE) }
    val initialIsPreset = initial == null || presets.any { it.reward == initial.rewardPoints && it.penalty == initial.penaltyPoints }
    var customPoints by remember { mutableStateOf(!initialIsPreset) }

    var reminderEnabled by remember { mutableStateOf(initialReminder != null && initialReminder.optInt("enabled", 1) == 1) }
    var reminderTime by remember { mutableStateOf(initialReminder?.s("local_time")?.take(5)?.ifBlank { "22:00" } ?: "22:00") }

    val reward = rewardText.trim().toIntOrNull()
    val penalty = penaltyText.trim().toIntOrNull()
    val valid = title.trim().isNotBlank() &&
        reward != null && reward in 1..5000 &&
        penalty != null && penalty in 0..5000

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = { Text(if (initial == null) "新建计划" else "编辑计划") },
        text = {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(top = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("计划名称") },
                    placeholder = { Text("如：每天睡眠 7 小时") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // 频率三段轻胶囊
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PlanKind.entries.forEach { k ->
                        val selected = kind == k
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 40.dp)
                                .clip(MaterialTheme.shapes.small)
                                .clickable(role = Role.RadioButton) { kind = k },
                            shape = MaterialTheme.shapes.small,
                            color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
                            border = BorderStroke(if (selected) 1.4.dp else 1.dp, if (selected) colors.primary else tokens.controlBorder.copy(alpha = 0.65f))
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 8.dp)) {
                                Text(
                                    k.badge,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                if (kind == PlanKind.ONCE) {
                    var pickingTargetDate by remember { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val todayStr = LocalDate.now().toString()
                        val tomorrowStr = LocalDate.now().plusDays(1).toString()
                        FilterChip(selected = targetDate == todayStr, onClick = { targetDate = todayStr }, label = { Text("今天") })
                        FilterChip(selected = targetDate == tomorrowStr, onClick = { targetDate = tomorrowStr }, label = { Text("明天") })
                        FilterChip(
                            selected = targetDate != todayStr && targetDate != tomorrowStr,
                            onClick = { pickingTargetDate = true },
                            label = { Text(if (targetDate != todayStr && targetDate != tomorrowStr) targetDate else "选日期") }
                        )
                    }
                    if (pickingTargetDate) {
                        val initial = runCatching { LocalDate.parse(targetDate) }.getOrDefault(LocalDate.now())
                        DayChoiceDialog(
                            selectedDate = initial,
                            onDismiss = { pickingTargetDate = false },
                            onSelect = { picked ->
                                pickingTargetDate = false
                                targetDate = picked.toString()
                            }
                        )
                    }
                } else if (kind == PlanKind.WEEKLY) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("每周目标", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                enabled = weeklyTarget > 1,
                                onClick = { weeklyTarget = (weeklyTarget - 1).coerceAtLeast(1) },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.size(34.dp)
                            ) { Text("-") }
                            Text("$weeklyTarget 次", style = MaterialTheme.typography.titleSmall)
                            OutlinedButton(
                                enabled = weeklyTarget < 7,
                                onClick = { weeklyTarget = (weeklyTarget + 1).coerceAtMost(7) },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.size(34.dp)
                            ) { Text("+") }
                        }
                    }
                }

                OutlinedTextField(
                    value = criteria,
                    onValueChange = { criteria = it },
                    label = { Text("验收条件（可选）") },
                    placeholder = { Text("如：需截图，发给 AI 自动核验") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // 星辉分值：一行极简档位，仅选自定义时展开输入框
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("星辉", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        presets.forEach { d ->
                            val active = !customPoints && reward == d.reward && penalty == d.penalty
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable(role = Role.Button) {
                                        customPoints = false
                                        rewardText = d.reward.toString()
                                        penaltyText = d.penalty.toString()
                                    },
                                shape = MaterialTheme.shapes.small,
                                color = if (active) colors.primaryContainer else colors.surfaceContainerLow,
                                border = BorderStroke(if (active) 1.4.dp else 1.dp, if (active) colors.primary else tokens.controlBorder.copy(alpha = 0.65f))
                            ) {
                                Column(
                                    Modifier.padding(vertical = 7.dp, horizontal = 2.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        "+${d.reward}/-${d.penalty}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (active) colors.onPrimaryContainer else colors.onSurface
                                    )
                                }
                            }
                        }
                        Surface(
                            modifier = Modifier
                                .weight(0.9f)
                                .clip(MaterialTheme.shapes.small)
                                .clickable(role = Role.Button) { customPoints = true },
                            shape = MaterialTheme.shapes.small,
                            color = if (customPoints) colors.primaryContainer else colors.surfaceContainerLow,
                            border = BorderStroke(if (customPoints) 1.4.dp else 1.dp, if (customPoints) colors.primary else tokens.controlBorder.copy(alpha = 0.65f))
                        ) {
                            Box(Modifier.padding(vertical = 7.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    "自定义",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (customPoints) colors.onPrimaryContainer else colors.onSurfaceVariant
                                )
                            }
                        }
                    }

                    AnimatedVisibility(visible = customPoints) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = rewardText,
                                onValueChange = { rewardText = it.filter(Char::isDigit).take(4) },
                                label = { Text("完成 +") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = penaltyText,
                                onValueChange = { penaltyText = it.filter(Char::isDigit).take(4) },
                                label = { Text("未完成 -") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                // 极简提醒行（无外层灰框套娃）
                Row(
                    Modifier.fillMaxWidth().padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("到点提醒", style = MaterialTheme.typography.bodyMedium)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (reminderEnabled) {
                            TextButton(
                                onClick = {
                                    val parts = reminderTime.split(":")
                                    val h = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 22
                                    val m = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
                                    TimePickerDialog(context, { _, hh, mm ->
                                        reminderTime = "${hh.toString().padStart(2, '0')}:${mm.toString().padStart(2, '0')}"
                                    }, h, m, true).show()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) { Text(reminderTime, style = MaterialTheme.typography.titleSmall) }
                        }
                        Switch(checked = reminderEnabled, onCheckedChange = { reminderEnabled = it })
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = valid,
                onClick = {
                    val saved = (initial ?: AtlasPlan(id = uid(), title = title.trim())).copy(
                        title = title.trim(),
                        note = criteria.trim(),
                        kind = kind,
                        targetDate = targetDate,
                        weeklyTarget = weeklyTarget,
                        rewardPoints = reward!!,
                        penaltyPoints = penalty!!
                    )
                    onSave(saved, reminderEnabled, reminderTime)
                }
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
internal fun RewardEditorDialog(
    onDismiss: () -> Unit,
    onSave: (title: String, cost: Int, note: String) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var costText by remember { mutableStateOf("60") }
    var note by remember { mutableStateOf("") }
    val cost = costText.trim().toIntOrNull()
    val valid = title.trim().isNotBlank() && cost != null && cost in 1..50000

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("添加星辉心愿") },
        text = {
            Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("心愿名称") },
                    placeholder = { Text("如：精品咖啡 / 看场电影") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = costText,
                    onValueChange = { costText = it.filter(Char::isDigit).take(5) },
                    label = { Text("所需星辉") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("备注（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                enabled = valid,
                onClick = { onSave(title.trim(), cost!!, note.trim()) }
            ) { Text("添加") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
