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
    val metricMap = metrics.associateBy { it.s("id") }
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

    // 近期 7 天内可补记或转请假的漏卡条目
    val recentFailedMakeup = activePlans.flatMap { plan ->
        val cutoff = today.minusDays(7).toString()
        plan.failedPeriods.filter { pk -> pk >= cutoff && pk !in plan.completedPeriods }
            .map { pk -> plan to pk }
    }.sortedByDescending { it.second }.take(6)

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
                    item("plan-sec-pending") {
                        AtlasSectionTitle("待完成（${pendingToday.size}）")
                    }
                    items(pendingToday, key = { "today-pending-${it.id}" }) { plan ->
                        PlanItemCard(
                            plan = plan,
                            workspace = workspace,
                            linkedMetric = metricMap[plan.linkedMetricId],
                            linkedReminder = reminderMap[plan.reminderId],
                            today = today,
                            expanded = expandedPlanId == plan.id,
                            celebrating = celebratingPlanId == plan.id,
                            busy = busy,
                            onExpand = { onExpandPlan(if (expandedPlanId == plan.id) null else plan.id) },
                            onToggle = { onTogglePlan(plan.id) },
                            onFail = { onFailPlan(plan.id) },
                            onFreeze = { until -> onFreezePlan(plan.id, until) },
                            onEdit = { onEditPlan(plan) },
                            onDelete = { onDeletePlan(plan.id) }
                        )
                    }
                }
                if (completedToday.isNotEmpty()) {
                    item("plan-sec-done") {
                        AtlasSectionTitle("已完成（${completedToday.size}）")
                    }
                    items(completedToday, key = { "today-done-${it.id}" }) { plan ->
                        PlanItemCard(
                            plan = plan,
                            workspace = workspace,
                            linkedMetric = metricMap[plan.linkedMetricId],
                            linkedReminder = reminderMap[plan.reminderId],
                            today = today,
                            expanded = expandedPlanId == plan.id,
                            celebrating = celebratingPlanId == plan.id,
                            busy = busy,
                            onExpand = { onExpandPlan(if (expandedPlanId == plan.id) null else plan.id) },
                            onToggle = { onTogglePlan(plan.id) },
                            onFail = { onFailPlan(plan.id) },
                            onFreeze = { until -> onFreezePlan(plan.id, until) },
                            onEdit = { onEditPlan(plan) },
                            onDelete = { onDeletePlan(plan.id) }
                        )
                    }
                }
                if (failedToday.isNotEmpty()) {
                    item("plan-sec-failed") {
                        AtlasSectionTitle("本周期未完成（${failedToday.size}）")
                    }
                    items(failedToday, key = { "today-fail-${it.id}" }) { plan ->
                        PlanItemCard(
                            plan = plan,
                            workspace = workspace,
                            linkedMetric = metricMap[plan.linkedMetricId],
                            linkedReminder = reminderMap[plan.reminderId],
                            today = today,
                            expanded = expandedPlanId == plan.id,
                            celebrating = celebratingPlanId == plan.id,
                            busy = busy,
                            onExpand = { onExpandPlan(if (expandedPlanId == plan.id) null else plan.id) },
                            onToggle = { onTogglePlan(plan.id) },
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
                        linkedMetric = metricMap[plan.linkedMetricId],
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
                    AtlasSectionTitle("星辉心愿池")
                    FilledTonalButton(
                        enabled = !busy,
                        onClick = onCreateReward,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text("添加心愿")
                    }
                }
            }
            if (workspace.rewards.isEmpty()) {
                item("reward-empty") {
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("给自律设一份真实的犒劳", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "例如「喝一杯精品手冲 · 60 星辉」「放空看场电影 · 120 星辉」，攒够星辉即可一键兑换，让每一份坚持都有回响。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(onClick = onCreateReward, contentPadding = PaddingValues(horizontal = 4.dp)) {
                                Text("创建第一个心愿奖励")
                            }
                        }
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
                AtlasSectionTitle(if (totalCount > 0) "星辉流水账本（完整保存 · 共 $totalCount 条）" else "星辉流水账本")
            }
            if (workspace.ledger.isEmpty()) {
                item("ledger-empty") {
                    AtlasEmptyState(
                        "还没有星辉流水",
                        "完成或结算第一条计划后，每一次星辉增减都会完整永久记录在这里。",
                        AtlasSymbol.Star
                    )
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

    OutlinedCard(Modifier.fillMaxWidth().testTag("plan-starlight-hero")) {
        Column(
            Modifier
                .fillMaxWidth()
                .constructivistFacetDecoration(intensity = 0.85f)
                .padding(horizontal = 16.dp, vertical = 15.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AtlasGlyph(AtlasSymbol.Star, colors.primary, size = 16.dp, accentFill = true)
                        Text(rank.title, style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    }
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            animatedPoints.toString(),
                            style = MaterialTheme.typography.displaySmall,
                            color = if (points < 0) colors.error else colors.onSurface
                        )
                        Text(
                            "星辉",
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }
                    Text(rank.subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = colors.primaryContainer.copy(alpha = 0.85f)
                    ) {
                        Text(
                            text = if (todayTotal > 0) "今日 $todayDone / $todayTotal" else "今日待启程",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                    if (maxStreak > 0) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = tokens.dawnGlow.copy(alpha = if (tokens.dark) 0.22f else 0.28f)
                        ) {
                            Text(
                                text = "最高连胜 $maxStreak",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurface,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }

            // 护航与请假状态栏
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (graceAvailable) colors.secondaryContainer.copy(alpha = 0.72f) else colors.surfaceContainerHigh
                ) {
                    Text(
                        text = if (graceAvailable) "本月免扣盾 1/1" else "本月免扣盾已用",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (graceAvailable) colors.onSecondaryContainer else colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (vacationActive) colors.tertiaryContainer else colors.surfaceContainerLow,
                    border = BorderStroke(1.dp, if (vacationActive) colors.tertiary else tokens.controlBorder),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(enabled = !busy, role = Role.Button) { vacationDialogOpen = true }
                ) {
                    Text(
                        text = if (vacationActive) "休假护航至 ${vacationUntil.removePrefix("${LocalDate.now().year}-")}" else "请假 / 休假",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (vacationActive) colors.onTertiaryContainer else colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }

            // 星阶推进细条
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(colors.surfaceContainerHighest)
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(progress.coerceIn(0.03f, 1f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(3.dp))
                            .background(
                                Brush.horizontalGradient(
                                    if (points < 0) listOf(colors.error, colors.tertiary)
                                    else listOf(colors.primary, tokens.dawnGlow)
                                )
                            )
                    )
                }
                val nextLabel = rank.nextPoints?.let { np ->
                    val diff = (np - points).coerceAtLeast(1)
                    "再获得 $diff 星辉晋升「${rank.nextTitle}」"
                } ?: "已达最高星阶「晨曦领航」"
                Text(nextLabel, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
        }
    }

    if (vacationDialogOpen) {
        val today = LocalDate.now()
        AlertDialog(
            onDismissRequest = { vacationDialogOpen = false },
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            title = { Text("请假 / 休假模式") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "出差、生病或需要彻底放空时，开启休假模式期间所有计划自动豁免、不扣星辉且保住连胜记录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                    if (vacationActive) {
                        Text("当前已开启休假至 $vacationUntil", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { vacationDialogOpen = false; onSetGlobalVacation(today.toString()) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) { Text("仅今天") }
                        FilledTonalButton(
                            onClick = { vacationDialogOpen = false; onSetGlobalVacation(today.plusDays(2).toString()) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) { Text("3 天") }
                        FilledTonalButton(
                            onClick = { vacationDialogOpen = false; onSetGlobalVacation(today.plusDays(6).toString()) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) { Text("7 天") }
                    }
                    OutlinedButton(
                        onClick = {
                            vacationDialogOpen = false
                            pickDate(context, vacationUntil.ifBlank { today.plusDays(3).toString() }) { picked ->
                                onSetGlobalVacation(picked)
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("自定义休假截止日期") }
                }
            },
            confirmButton = {
                if (vacationActive) {
                    TextButton(onClick = { vacationDialogOpen = false; onSetGlobalVacation("") }) {
                        Text("立即结束休假")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { vacationDialogOpen = false }) { Text("关闭") }
            }
        )
    }
}

/** 多日未打开或自然结算后的温和「这几天小结」卡片。 */
@Composable
private fun CatchUpSummaryCard(
    summary: PlanCatchUpSummary,
    busy: Boolean,
    onMakeup: (String, String) -> Unit,
    onExcuse: (String, String) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val actionableItems = summary.items.filter { it.status == PlanPeriodStatus.FAILED }.take(4)

    OutlinedCard(
        Modifier.fillMaxWidth().testTag("plan-catchup-card"),
        border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.28f))
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(colors.surfaceContainerLow.copy(alpha = 0.65f))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AtlasDualPillAccent(height = 14.dp)
                    Text("这几天小结", style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
                }
                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.heightIn(min = 32.dp)
                ) {
                    Text("知道了", style = MaterialTheme.typography.labelMedium)
                }
            }

            val notes = buildList {
                if (summary.graceWaivedCount > 0) add("本月免扣盾已自动挡掉 ${summary.graceWaivedCount} 次漏卡")
                if (summary.deductedTotal > 0) add("本次温和结算共扣 ${summary.deductedTotal} 星辉（如当时在忙可一键请假返还或补记）")
                if (summary.cappedWaivedCount > 0) add("其余 ${summary.cappedWaivedCount} 次已自动封顶免扣，重新出发就好")
            }.joinToString("；")
            if (notes.isNotBlank()) {
                Text(notes, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }

            actionableItems.forEach { item ->
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(item.planTitle, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${item.periodKey} · 扣 ${item.deductedPoints} 星辉",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                    TextButton(
                        enabled = !busy,
                        onClick = { onExcuse(item.planId, item.periodKey) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = tokens.irisAccent)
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
    OutlinedCard(
        Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AtlasDualPillAccent(height = 13.dp)
                Text(
                    "近期有 ${items.size} 项未完成记录（支持补记完成或转为请假）",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurface
                )
            }
            items.forEach { (plan, periodKey) ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(plan.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "$periodKey · 扣 ${plan.penaltyPoints} 星辉",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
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
    linkedMetric: JSONObject?,
    linkedReminder: JSONObject?,
    today: LocalDate,
    expanded: Boolean,
    celebrating: Boolean,
    busy: Boolean,
    onExpand: () -> Unit,
    onToggle: () -> Unit,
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

    val linkedMetricTitle = linkedMetric?.s("title").orEmpty()
    val linkedMetricUnit = linkedMetric?.let { runCatching { JSONObject(it.s("config", "{}")).s("unit") }.getOrDefault("") }.orEmpty()
    val autoRuleText = remember(plan, linkedMetricTitle, linkedMetricUnit) {
        if (plan.hasMetricLink) plan.autoRuleLabel(linkedMetricTitle, linkedMetricUnit) else ""
    }
    val alarmClock = linkedReminder?.takeIf { it.optInt("enabled", 1) == 1 }?.s("local_time")?.take(5).orEmpty()

    val metaLine = remember(plan, today, weeklyCount, streak, frozen, autoRuleText, alarmClock) {
        listOfNotNull(
            when (plan.kind) {
                PlanKind.ONCE -> if (plan.targetDate == today.toString()) "今日截止" else "截止 ${plan.targetDate}"
                PlanKind.DAILY -> "每日计划"
                PlanKind.WEEKLY -> "本周 $weeklyCount / ${plan.weeklyTarget} 次"
            },
            if (frozen) "请假保连胜" else null,
            if (streak >= 2) "连胜 $streak" else null,
            if (alarmClock.isNotBlank()) "闹铃 $alarmClock" else null,
            autoRuleText.takeIf(String::isNotBlank),
            plan.note.takeIf(String::isNotBlank)
        ).joinToString(" · ")
    }

    OutlinedCard(Modifier.fillMaxWidth().testTag("plan-card-${plan.id}")) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onExpand)
                    .padding(horizontal = 12.dp, vertical = 11.dp),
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
                                onToggle()
                            }
                        )
                        .testTag("plan-check-${plan.id}"),
                    contentAlignment = Alignment.Center
                ) {
                    if (plan.kind == PlanKind.WEEKLY && !done) {
                        Box(
                            Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(if (weeklyCount > 0) colors.primaryContainer else colors.surfaceContainerLow)
                                .border(
                                    width = 1.5.dp,
                                    color = if (weeklyCount > 0) colors.primary else tokens.controlBorder,
                                    shape = CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "$weeklyCount/${plan.weeklyTarget}",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = if (weeklyCount > 0) colors.primary else colors.onSurfaceVariant
                            )
                        }
                    } else {
                        Box(
                            Modifier
                                .size(30.dp)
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
                                    width = 1.8.dp,
                                    color = when {
                                        done -> colors.primary
                                        failed -> colors.error
                                        frozen -> colors.tertiary
                                        else -> tokens.controlBorder
                                    },
                                    shape = CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            when {
                                done -> AtlasGlyph(AtlasSymbol.Check, colors.onPrimary, size = 16.dp)
                                failed -> AtlasGlyph(AtlasSymbol.Close, colors.error, size = 14.dp)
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
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "+${plan.rewardPoints}",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (done) colors.primary else colors.primary.copy(alpha = 0.9f)
                    )
                    if (plan.penaltyPoints > 0) {
                        Text(
                            "-${plan.penaltyPoints}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.error.copy(alpha = 0.85f)
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(tween(180)) + fadeIn(tween(150)),
                exit = shrinkVertically(tween(150)) + fadeOut(tween(120))
            ) {
                Column {
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = colors.outlineVariant.copy(alpha = 0.7f))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (!failed) {
                                TextButton(
                                    enabled = !busy,
                                    onClick = { haptics(); onFail() },
                                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(if (plan.penaltyPoints > 0) "未完成 (-${plan.penaltyPoints})" else "未完成")
                                }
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
                            ) {
                                Text(if (plan.isFrozenOn(today)) "恢复打卡" else "请假3天")
                            }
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
}

@Composable
private fun PlanManageCard(
    plan: AtlasPlan,
    linkedMetric: JSONObject?,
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
    val metricTitle = linkedMetric?.s("title").orEmpty()
    val metricUnit = linkedMetric?.let { runCatching { JSONObject(it.s("config", "{}")).s("unit") }.getOrDefault("") }.orEmpty()
    val alarmClock = linkedReminder?.takeIf { it.optInt("enabled", 1) == 1 }?.s("local_time")?.take(5).orEmpty()

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(plan.title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        listOfNotNull(
                            plan.kind.label,
                            if (plan.kind == PlanKind.WEEKLY) "每周 ${plan.weeklyTarget} 次" else null,
                            if (plan.kind == PlanKind.ONCE) "截止 ${plan.targetDate}" else "始于 ${plan.targetDate}",
                            "+${plan.rewardPoints} / -${plan.penaltyPoints}",
                            if (plan.isFrozenOn(today)) "请假至 ${plan.frozenUntilDate}" else null,
                            if (alarmClock.isNotBlank()) "闹铃 $alarmClock" else null,
                            if (plan.hasMetricLink) plan.autoRuleLabel(metricTitle, metricUnit) else null,
                            if (streak > 0) "连胜 $streak" else null
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
                Switch(checked = plan.enabled, enabled = !busy, onCheckedChange = onToggleEnabled)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    enabled = !busy,
                    onClick = { if (plan.isFrozenOn(today)) onFreeze("") else onFreeze(today.plusDays(2).toString()) }
                ) { Text(if (plan.isFrozenOn(today)) "结束请假" else "请假3天") }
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
            Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AtlasIconBadge(
                symbol = AtlasSymbol.Star,
                tint = if (affordable) colors.primary else colors.onSurfaceVariant,
                containerColor = if (affordable) colors.primaryContainer else colors.surfaceContainerHigh,
                size = 38.dp,
                iconSize = 18.dp
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(reward.title, style = MaterialTheme.typography.titleSmall)
                Text(
                    listOfNotNull(
                        "${reward.costPoints} 星辉",
                        if (!affordable) "还差 ${reward.costPoints - currentPoints} 星辉" else "可立即兑换",
                        if (reward.redeemedCount > 0) "已兑换 ${reward.redeemedCount} 次" else null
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
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(entry.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(entry.reason.label, timeLabel.takeIf(String::isNotBlank), "结余 ${entry.balanceAfter} 星辉")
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
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            AtlasIconBadge(
                symbol = AtlasSymbol.Plan,
                tint = colors.primary,
                containerColor = colors.primaryContainer,
                size = 42.dp,
                iconSize = 20.dp
            )
            Text("开启你的星辉计划", style = MaterialTheme.typography.titleMedium)
            Text(
                "每兑现一条计划即可收获「星辉」晋升星阶、兑换心愿；支持绑定指标记录自动打卡、开启真闹铃提醒，以及请假护航与每月首次漏卡免扣。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
            Text("快速启用灵感模板", style = MaterialTheme.typography.labelMedium, color = colors.primary)
            val templates = remember {
                listOf(
                    Triple("23:00 前早睡", PlanKind.DAILY, Pair(20, 15)),
                    Triple("运动 30 分钟", PlanKind.WEEKLY, Pair(40, 30)),
                    Triple("专注阅读 20 分钟", PlanKind.DAILY, Pair(10, 5))
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                templates.forEach { (title, kind, scores) ->
                    Surface(
                        onClick = { onPickTemplate(title, kind, if (kind == PlanKind.WEEKLY) 3 else 1, scores.first, scores.second) },
                        shape = MaterialTheme.shapes.small,
                        color = colors.surfaceContainerLow,
                        border = BorderStroke(1.dp, colors.outlineVariant)
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text(title, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "${if (kind == PlanKind.WEEKLY) "每周 3 次" else kind.label} · 完成 +${scores.first} / 未完成 -${scores.second} 星辉",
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
                Text("自定义新建计划")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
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
    val linkableMetrics = remember(metrics) {
        metrics.filter { m ->
            val cfg = runCatching { JSONObject(m.s("config", "{}")) }.getOrDefault(JSONObject())
            m.s("type") == "METRIC" && m.optInt("archived") == 0 && cfg.s("role") != "accountChange"
        }
    }

    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var note by remember { mutableStateOf(initial?.note.orEmpty()) }
    var kind by remember { mutableStateOf(initial?.kind ?: PlanKind.DAILY) }
    var targetDate by remember { mutableStateOf(initial?.targetDate ?: LocalDate.now().toString()) }
    var weeklyTarget by remember { mutableStateOf((initial?.weeklyTarget ?: 3).toString()) }
    var rewardText by remember { mutableStateOf((initial?.rewardPoints ?: 20).toString()) }
    var penaltyText by remember { mutableStateOf((initial?.penaltyPoints ?: 15).toString()) }

    // 指标自动打卡绑定
    var linkedMetricId by remember { mutableStateOf(initial?.linkedMetricId.orEmpty()) }
    var autoMatchOp by remember {
        mutableStateOf(
            initial?.autoMatchOp?.takeIf { it != PlanAutoMatchOp.NONE }
                ?: if (!initial?.linkedMetricId.isNullOrBlank()) PlanAutoMatchOp.GTE else PlanAutoMatchOp.GTE
        )
    }
    var autoThreshold by remember { mutableStateOf(initial?.autoMatchThreshold.orEmpty()) }
    var metricPickerOpen by remember { mutableStateOf(false) }

    // 现有闹铃系统绑定
    var reminderEnabled by remember { mutableStateOf(initialReminder != null && initialReminder.optInt("enabled", 1) == 1) }
    var reminderTime by remember { mutableStateOf(initialReminder?.s("local_time")?.take(5)?.ifBlank { "21:00" } ?: "21:00") }

    val selectedMetric = remember(linkedMetricId, linkableMetrics) {
        linkableMetrics.firstOrNull { it.s("id") == linkedMetricId }
    }
    val selectedMetricUnit = remember(selectedMetric) {
        selectedMetric?.let { runCatching { JSONObject(it.s("config", "{}")).s("unit") }.getOrDefault("") }.orEmpty()
    }

    val reward = rewardText.trim().toIntOrNull()
    val penalty = penaltyText.trim().toIntOrNull()
    val weeklyInt = weeklyTarget.trim().toIntOrNull() ?: 3
    val metricRuleValid = linkedMetricId.isBlank() ||
        autoMatchOp == PlanAutoMatchOp.ANY ||
        autoThreshold.trim().toBigDecimalOrNull() != null
    val valid = title.trim().isNotBlank() &&
        reward != null && reward in 1..5000 &&
        penalty != null && penalty in 0..5000 &&
        (kind != PlanKind.WEEKLY || weeklyInt in 1..7) &&
        metricRuleValid

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = { Text(if (initial == null) "新建星辉计划" else "编辑计划") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("计划名称（如 23 点前入睡 / 运动 30 分钟）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // 模式选择
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PlanKind.entries.forEach { k ->
                        val selected = kind == k
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 40.dp)
                                .clickable(role = Role.RadioButton) { kind = k },
                            shape = MaterialTheme.shapes.small,
                            color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
                            border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) colors.primary else tokens.controlBorder)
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
                Text(kind.description, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)

                if (kind == PlanKind.ONCE) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val todayStr = LocalDate.now().toString()
                        val tomorrowStr = LocalDate.now().plusDays(1).toString()
                        FilterChip(selected = targetDate == todayStr, onClick = { targetDate = todayStr }, label = { Text("今天") })
                        FilterChip(selected = targetDate == tomorrowStr, onClick = { targetDate = tomorrowStr }, label = { Text("明天") })
                        FilterChip(
                            selected = targetDate != todayStr && targetDate != tomorrowStr,
                            onClick = { pickDate(context, targetDate) { targetDate = it } },
                            label = { Text(if (targetDate != todayStr && targetDate != tomorrowStr) targetDate else "选日期") }
                        )
                    }
                } else if (kind == PlanKind.WEEKLY) {
                    OutlinedTextField(
                        value = weeklyTarget,
                        onValueChange = { weeklyTarget = it.filter(Char::isDigit).take(1) },
                        label = { Text("每周目标次数（1–7 次）") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // 指标联动自动打卡区块
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = colors.surfaceContainerLow,
                    border = BorderStroke(1.dp, tokens.controlBorder)
                ) {
                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("自动打卡联动（可选）", style = MaterialTheme.typography.labelLarge)
                                Text(
                                    selectedMetric?.s("title")?.let { "已绑定「$it」" } ?: "记入时间轴满足条件时自动打卡",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            TextButton(
                                onClick = { metricPickerOpen = !metricPickerOpen },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(if (selectedMetric != null) "更换指标" else "绑定指标")
                            }
                        }
                        if (metricPickerOpen) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                FilterChip(
                                    selected = linkedMetricId.isBlank(),
                                    onClick = { linkedMetricId = ""; metricPickerOpen = false },
                                    label = { Text("不绑定") }
                                )
                                linkableMetrics.take(18).forEach { m ->
                                    val mid = m.s("id")
                                    FilterChip(
                                        selected = linkedMetricId == mid,
                                        onClick = {
                                            linkedMetricId = mid
                                            metricPickerOpen = false
                                        },
                                        label = { Text(m.s("title"), maxLines = 1) }
                                    )
                                }
                            }
                        }
                        if (linkedMetricId.isNotBlank()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                listOf(PlanAutoMatchOp.ANY, PlanAutoMatchOp.GTE, PlanAutoMatchOp.LTE).forEach { op ->
                                    FilterChip(
                                        selected = autoMatchOp == op,
                                        onClick = { autoMatchOp = op },
                                        label = { Text(op.symbol.ifBlank { op.label }) }
                                    )
                                }
                            }
                            if (autoMatchOp != PlanAutoMatchOp.ANY) {
                                val unitSuffix = if (selectedMetricUnit == "CNY") "元" else selectedMetricUnit
                                OutlinedTextField(
                                    value = autoThreshold,
                                    onValueChange = { s -> autoThreshold = s.filter { it.isDigit() || it == '.' || it == '-' } },
                                    label = { Text("达标阈值${if (unitSuffix.isNotBlank()) "（单位：$unitSuffix）" else ""}") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }

                // 闹铃提醒区块（直接接入系统真闹铃）
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = colors.surfaceContainerLow,
                    border = BorderStroke(1.dp, tokens.controlBorder)
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("真闹铃提醒", style = MaterialTheme.typography.labelLarge)
                            Text(
                                if (reminderEnabled) "每天/到期 $reminderTime 准时响铃" else "开启后自动加入系统闹铃提醒",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                        if (reminderEnabled) {
                            TextButton(
                                onClick = {
                                    val parts = reminderTime.split(":")
                                    val h = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 21
                                    val m = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
                                    TimePickerDialog(context, { _, hh, mm ->
                                        reminderTime = "${hh.toString().padStart(2, '0')}:${mm.toString().padStart(2, '0')}"
                                    }, h, m, true).show()
                                }
                            ) { Text(reminderTime) }
                        }
                        Switch(checked = reminderEnabled, onCheckedChange = { reminderEnabled = it })
                    }
                }

                // 奖惩星辉预设档位
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("星辉奖惩预设", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PlanDifficulty.entries.forEach { d ->
                            val active = reward == d.reward && penalty == d.penalty
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable(role = Role.Button) {
                                        rewardText = d.reward.toString()
                                        penaltyText = d.penalty.toString()
                                    },
                                shape = MaterialTheme.shapes.small,
                                color = if (active) colors.primaryContainer else colors.surfaceContainerLow,
                                border = BorderStroke(1.dp, if (active) colors.primary else tokens.controlBorder)
                            ) {
                                Column(
                                    Modifier.padding(vertical = 6.dp, horizontal = 4.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        d.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (active) colors.onPrimaryContainer else colors.onSurface
                                    )
                                    Text(
                                        "+${d.reward}/-${d.penalty}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = rewardText,
                            onValueChange = { rewardText = it.filter(Char::isDigit).take(4) },
                            label = { Text("完成加星辉") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = penaltyText,
                            onValueChange = { penaltyText = it.filter(Char::isDigit).take(4) },
                            label = { Text("未完成扣星辉") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("验收标准或备注（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                enabled = valid,
                onClick = {
                    val effectiveOp = if (linkedMetricId.isBlank()) PlanAutoMatchOp.NONE else autoMatchOp
                    val saved = (initial ?: AtlasPlan(id = uid(), title = title.trim())).copy(
                        title = title.trim(),
                        note = note.trim(),
                        kind = kind,
                        targetDate = targetDate,
                        weeklyTarget = weeklyInt.coerceIn(1, 7),
                        rewardPoints = reward!!,
                        penaltyPoints = penalty!!,
                        linkedMetricId = linkedMetricId,
                        autoMatchOp = effectiveOp,
                        autoMatchThreshold = if (effectiveOp == PlanAutoMatchOp.ANY || effectiveOp == PlanAutoMatchOp.NONE) "" else autoThreshold.trim()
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
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("心愿奖励（如 精品咖啡 / 看场电影）") },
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
