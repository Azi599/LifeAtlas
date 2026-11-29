package com.lifeatlas.app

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
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val ledgerTimeFmt = DateTimeFormatter.ofPattern("MM-dd HH:mm")

internal fun LazyListScope.planModeItems(
    workspace: PlanWorkspaceData,
    subTab: String,
    onSubTabChange: (String) -> Unit,
    expandedPlanId: String?,
    onExpandPlan: (String?) -> Unit,
    celebratingPlanId: String?,
    onTogglePlan: (String) -> Unit,
    onFailPlan: (String) -> Unit,
    onMakeupFailed: (String, String) -> Unit,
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
    val activePlans = workspace.plans.filter { !it.archived && it.enabled }
    val todayPlans = activePlans.filter { plan ->
        when (plan.kind) {
            PlanKind.DAILY -> plan.targetDate <= todayStr
            PlanKind.WEEKLY -> plan.targetDate <= PlanEngine.weekStart(today).plusDays(6).toString()
            PlanKind.ONCE -> {
                val done = PlanEngine.isCompletedForDate(plan, today)
                val failed = PlanEngine.isFailedForDate(plan, today)
                // 单次计划：今天/近期未完成，或今天刚完成/刚失败均展示在今日视图
                plan.targetDate <= todayStr || !done && !failed
            }
        }
    }
    val todayDoneCount = todayPlans.count { PlanEngine.isCompletedForDate(it, today) }
    val maxStreak = activePlans.maxOfOrNull { PlanEngine.currentStreak(it, today) } ?: 0

    // 近期 7 天内可补记的逾期/漏卡条目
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
            maxStreak = maxStreak
        )
    }

    if (recentFailedMakeup.isNotEmpty()) {
        item("plan-recent-failed") {
            RecentFailedMakeupCard(
                items = recentFailedMakeup,
                busy = busy,
                onMakeup = onMakeupFailed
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
                            today = today,
                            expanded = expandedPlanId == plan.id,
                            celebrating = celebratingPlanId == plan.id,
                            busy = busy,
                            onExpand = { onExpandPlan(if (expandedPlanId == plan.id) null else plan.id) },
                            onToggle = { onTogglePlan(plan.id) },
                            onFail = { onFailPlan(plan.id) },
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
                            today = today,
                            expanded = expandedPlanId == plan.id,
                            celebrating = celebratingPlanId == plan.id,
                            busy = busy,
                            onExpand = { onExpandPlan(if (expandedPlanId == plan.id) null else plan.id) },
                            onToggle = { onTogglePlan(plan.id) },
                            onFail = { onFailPlan(plan.id) },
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
                            today = today,
                            expanded = expandedPlanId == plan.id,
                            celebrating = celebratingPlanId == plan.id,
                            busy = busy,
                            onExpand = { onExpandPlan(if (expandedPlanId == plan.id) null else plan.id) },
                            onToggle = { onTogglePlan(plan.id) },
                            onFail = { onFailPlan(plan.id) },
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
                        today = today,
                        busy = busy,
                        onToggleEnabled = { en -> onToggleEnabled(plan, en) },
                        onEdit = { onEditPlan(plan) },
                        onDelete = { onDeletePlan(plan.id) }
                    )
                }
            }
        }

        else -> {
            // 星辉兑换 + 积分账本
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
                AtlasSectionTitle("星辉流水账本")
            }
            if (workspace.ledger.isEmpty()) {
                item("ledger-empty") {
                    AtlasEmptyState(
                        "还没有星辉流水",
                        "完成或结算第一条计划后，每一次星辉增减都会清晰记录在这里。",
                        AtlasSymbol.Star
                    )
                }
            } else {
                items(workspace.ledger.take(50), key = { "ledger-${it.id}" }) { entry ->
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
    maxStreak: Int
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val (rank, progress) = remember(points) { resolveStarlightRank(points) }
    val animatedPoints by animateIntAsState(
        targetValue = points,
        animationSpec = tween(260),
        label = "starlight-points"
    )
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
                        Text(
                            rank.title,
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.primary
                        )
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
                    Text(
                        rank.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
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
}

@Composable
private fun RecentFailedMakeupCard(
    items: List<Pair<AtlasPlan, String>>,
    busy: Boolean,
    onMakeup: (String, String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    OutlinedCard(
        Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, colors.error.copy(alpha = 0.35f))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(Modifier.size(7.dp).background(colors.error, CircleShape))
                Text(
                    "近期有 ${items.size} 项未完成已扣星辉（如实际已完成可补记）",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.error
                )
            }
            items.forEach { (plan, periodKey) ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(plan.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "$periodKey · 已扣 ${plan.penaltyPoints} 星辉",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                    TextButton(
                        enabled = !busy,
                        onClick = { onMakeup(plan.id, periodKey) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("补记完成")
                    }
                }
            }
        }
    }
}

@Composable
private fun PlanItemCard(
    plan: AtlasPlan,
    today: LocalDate,
    expanded: Boolean,
    celebrating: Boolean,
    busy: Boolean,
    onExpand: () -> Unit,
    onToggle: () -> Unit,
    onFail: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val haptics = rememberAtlasHaptics()
    val done = remember(plan, today) { PlanEngine.isCompletedForDate(plan, today) }
    val failed = remember(plan, today) { PlanEngine.isFailedForDate(plan, today) }
    val weeklyCount = remember(plan, today) { PlanEngine.weeklyCountForDate(plan, today) }
    val streak = remember(plan, today) { PlanEngine.currentStreak(plan, today) }

    val metaLine = remember(plan, today, weeklyCount, streak) {
        listOfNotNull(
            when (plan.kind) {
                PlanKind.ONCE -> if (plan.targetDate == today.toString()) "今日截止" else "截止 ${plan.targetDate}"
                PlanKind.DAILY -> "每日计划"
                PlanKind.WEEKLY -> "本周 $weeklyCount / ${plan.weeklyTarget} 次"
            },
            if (streak >= 2) "连胜 $streak" else null,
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
                // 左侧大号打卡按钮（48dp 触控区）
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
                                .background(
                                    if (weeklyCount > 0) colors.primaryContainer else colors.surfaceContainerLow
                                )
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
                                        else -> Color.Transparent
                                    }
                                )
                                .border(
                                    width = 1.8.dp,
                                    color = when {
                                        done -> colors.primary
                                        failed -> colors.error
                                        else -> tokens.controlBorder
                                    },
                                    shape = CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            when {
                                done -> AtlasGlyph(AtlasSymbol.Check, colors.onPrimary, size = 16.dp)
                                failed -> AtlasGlyph(AtlasSymbol.Close, colors.error, size = 14.dp)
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

                // 右侧奖惩星辉微标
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
                        if (!failed) {
                            TextButton(
                                enabled = !busy,
                                onClick = {
                                    haptics()
                                    onFail()
                                },
                                colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(if (plan.penaltyPoints > 0) "未完成 (-${plan.penaltyPoints})" else "记为未完成")
                            }
                        } else {
                            TextButton(
                                enabled = !busy,
                                onClick = {
                                    haptics()
                                    onToggle()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text("改判完成")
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
    today: LocalDate,
    busy: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val streak = remember(plan, today) { PlanEngine.currentStreak(plan, today) }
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
                            "完成 +${plan.rewardPoints} / 未完成 -${plan.penaltyPoints}",
                            if (streak > 0) "连胜 $streak" else null
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
                Switch(checked = plan.enabled, enabled = !busy, onCheckedChange = onToggleEnabled)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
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
                onClick = {
                    haptics()
                    onRedeem()
                },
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
            Text(
                text = if (entry.delta >= 0) "+${entry.delta}" else "${entry.delta}",
                style = MaterialTheme.typography.titleSmall,
                color = if (entry.delta >= 0) colors.primary else colors.error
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
                "每兑现一条计划即可收获「星辉」积分晋升星阶、兑换心愿；若到期未完成，系统会如实扣除星辉。你也可以直接在首页对 AI 说「定个计划……」。",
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

@Composable
internal fun PlanEditorDialog(
    initial: AtlasPlan?,
    onDismiss: () -> Unit,
    onSave: (AtlasPlan) -> Unit
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var note by remember { mutableStateOf(initial?.note.orEmpty()) }
    var kind by remember { mutableStateOf(initial?.kind ?: PlanKind.DAILY) }
    var targetDate by remember { mutableStateOf(initial?.targetDate ?: LocalDate.now().toString()) }
    var weeklyTarget by remember { mutableStateOf((initial?.weeklyTarget ?: 3).toString()) }
    var rewardText by remember { mutableStateOf((initial?.rewardPoints ?: 20).toString()) }
    var penaltyText by remember { mutableStateOf((initial?.penaltyPoints ?: 15).toString()) }

    val reward = rewardText.trim().toIntOrNull()
    val penalty = penaltyText.trim().toIntOrNull()
    val weeklyInt = weeklyTarget.trim().toIntOrNull() ?: 3
    val valid = title.trim().isNotBlank() &&
        reward != null && reward in 1..5000 &&
        penalty != null && penalty in 0..5000 &&
        (kind != PlanKind.WEEKLY || weeklyInt in 1..7)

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
                    label = { Text("计划名称（如 23 点前入睡 / 跑 5 公里）") },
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
                    val saved = (initial ?: AtlasPlan(id = uid(), title = title.trim())).copy(
                        title = title.trim(),
                        note = note.trim(),
                        kind = kind,
                        targetDate = targetDate,
                        weeklyTarget = weeklyInt.coerceIn(1, 7),
                        rewardPoints = reward!!,
                        penaltyPoints = penalty!!
                    )
                    onSave(saved)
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
