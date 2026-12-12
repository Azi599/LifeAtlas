package com.lifeatlas.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

internal enum class BriefingKind {
    MISSING_VALUES,
    STALE_BALANCE,
    TREND_SHIFT,
    STREAK
}

internal data class LocalBriefingItem(
    val id: String,
    val kind: BriefingKind,
    val badge: String,
    val title: String,
    val detail: String,
    val actionLabel: String,
    val metricId: String = "",
    val from: LocalDate? = null,
    val to: LocalDate? = null
)

/**
 * 纯函数：计算截至 today（或昨天）的连续打卡天数，便于本地规则与 JVM 单测共享。
 */
internal fun computeStreakDays(sortedDistinctDays: List<LocalDate>, today: LocalDate): Int {
    if (sortedDistinctDays.isEmpty()) return 0
    val daySet = sortedDistinctDays.toHashSet()
    var cursor = when {
        today in daySet -> today
        today.minusDays(1) in daySet -> today.minusDays(1)
        else -> return 0
    }
    var count = 0
    while (cursor in daySet) {
        count++
        cursor = cursor.minusDays(1)
    }
    return count
}

/**
 * 纯函数：对比近 7 天总计与前 28 天周均值，返回变化比例（如 +0.42 表示高出 42%），
 * 仅在基线有效且幅度达到阈值时返回非空。
 */
internal fun computeWeeklyShiftRatio(
    recent7Total: BigDecimal,
    prior28Total: BigDecimal,
    priorActiveWeeks: Int,
    minAbsRatio: Double = 0.35
): Double? {
    if (priorActiveWeeks < 2) return null
    val weeklyBaseline = prior28Total.divide(BigDecimal(4), 6, RoundingMode.HALF_UP)
    if (weeklyBaseline.abs() < BigDecimal("0.0001")) return null
    val ratio = recent7Total.subtract(weeklyBaseline)
        .divide(weeklyBaseline.abs(), 4, RoundingMode.HALF_UP)
        .toDouble()
    return ratio.takeIf { it.isFinite() && abs(it) >= minAbsRatio }
}

/**
 * 纯函数：对比近 7 天有记录日的日均值与前 28 天有记录日的日均值，适合时长/作息（如睡眠、学习）类指标。
 */
internal fun computeDailyAverageShiftRatio(
    recentDayTotals: List<BigDecimal>,
    priorDayTotals: List<BigDecimal>,
    minRecentDays: Int = 3,
    minPriorDays: Int = 5,
    minAbsRatio: Double = 0.15
): Double? {
    if (recentDayTotals.size < minRecentDays || priorDayTotals.size < minPriorDays) return null
    val recentAvg = MathEngine.mean(recentDayTotals) ?: return null
    val priorAvg = MathEngine.mean(priorDayTotals) ?: return null
    if (priorAvg.abs() < BigDecimal("0.0001")) return null
    val ratio = recentAvg.subtract(priorAvg)
        .divide(priorAvg.abs(), 4, RoundingMode.HALF_UP)
        .toDouble()
    return ratio.takeIf { it.isFinite() && abs(it) >= minAbsRatio }
}

/**
 * 零网络、零 API 费用的本地智能晨间/周报摘要引擎：
 * 直接从本地 SQLite 事实表扫描待补记录、久未核对账户、本周显著波动与连续记录里程碑。
 */
internal fun computeLocalBriefing(store: AtlasStore, today: LocalDate = LocalDate.now()): List<LocalBriefingItem> {
    val items = mutableListOf<LocalBriefingItem>()
    val metrics = store.metrics().associateBy { it.s("id") }
    if (metrics.isEmpty()) return emptyList()

    // 1. 待补数值/金额记录（近 30 天）
    val monthStart = today.minusDays(29)
    val missingRows = store.query(
        """
        SELECT f.metric_id, COUNT(*) AS cnt, MIN(f.local_date) AS first_day, MAX(f.local_date) AS last_day
        FROM atlas_facts f JOIN atlas_objects o ON o.id = f.metric_id
        WHERE f.deleted = 0 AND o.archived = 0 AND (f.value IS NULL OR TRIM(f.value) = '')
          AND f.local_date BETWEEN ? AND ?
        GROUP BY f.metric_id ORDER BY cnt DESC LIMIT 1
        """.trimIndent(),
        arrayOf(monthStart.toString(), today.toString())
    )
    missingRows.firstOrNull()?.let { row ->
        val cnt = row.optLong("cnt")
        val metricId = row.s("metric_id")
        val title = metrics[metricId]?.s("title") ?: "记录"
        if (cnt > 0L) {
            val from = runCatching { LocalDate.parse(row.s("first_day")) }.getOrDefault(monthStart)
            val to = runCatching { LocalDate.parse(row.s("last_day")) }.getOrDefault(today)
            items.add(
                LocalBriefingItem(
                    id = "missing-$metricId",
                    kind = BriefingKind.MISSING_VALUES,
                    badge = "待补全",
                    title = "「$title」有 $cnt 笔待补数值",
                    detail = "近 30 天未填完整的数据不按 0 计入统计，点开即可就地补齐。",
                    actionLabel = "去补全",
                    metricId = metricId,
                    from = from,
                    to = to
                )
            )
        }
    }

    // 2. 账户实测余额久未核对（超过 30 天）
    val balanceMetrics = metrics.values.filter { m ->
        val cfg = runCatching { JSONObject(m.s("config", "{}")) }.getOrDefault(JSONObject())
        cfg.s("role") == "balance" || (cfg.s("kind") == "SNAPSHOT" && m.s("title").contains("余额"))
    }
    var stalest: Triple<JSONObject, Long, String>? = null
    for (bm in balanceMetrics) {
        val latest = store.query(
            "SELECT MAX(local_date) AS latest_day FROM atlas_facts WHERE metric_id = ? AND deleted = 0 AND value IS NOT NULL",
            arrayOf(bm.s("id"))
        ).firstOrNull()?.s("latest_day").orEmpty()
        val latestDate = runCatching { LocalDate.parse(latest) }.getOrNull() ?: continue
        val gap = ChronoUnit.DAYS.between(latestDate, today)
        if (gap >= 30L && (stalest == null || gap > stalest.second)) {
            stalest = Triple(bm, gap, latest)
        }
    }
    stalest?.let { (bm, gap, latest) ->
        items.add(
            LocalBriefingItem(
                id = "stale-${bm.s("id")}",
                kind = BriefingKind.STALE_BALANCE,
                badge = "余额核对",
                title = "「${bm.s("title")}」已 $gap 天未实测",
                detail = "上次实测于 $latest，顺手核对一次可让当前余额推算更精准。",
                actionLabel = "记实测",
                metricId = bm.s("id")
            )
        )
    }

    // 3. 近 7 天对比前 28 天显著波动（时长/作息类按有效日均对比，收支类按周累计对比）
    val recentStart = today.minusDays(6)
    val priorStart = today.minusDays(34)
    val priorEnd = today.minusDays(7)
    var strongestShift: Pair<Double, LocalBriefingItem>? = null
    for (metric in metrics.values) {
        val cfg = runCatching { JSONObject(metric.s("config", "{}")) }.getOrDefault(JSONObject())
        val kind = cfg.s("kind")
        if (kind !in setOf("CHANGE", "ALLOCATION")) continue
        val id = metric.s("id")
        val recentRows = store.query(
            "SELECT local_date, value FROM atlas_facts WHERE metric_id = ? AND deleted = 0 AND value IS NOT NULL AND local_date BETWEEN ? AND ?",
            arrayOf(id, recentStart.toString(), today.toString())
        )
        if (recentRows.isEmpty()) continue
        val priorRows = store.query(
            "SELECT local_date, value FROM atlas_facts WHERE metric_id = ? AND deleted = 0 AND value IS NOT NULL AND local_date BETWEEN ? AND ?",
            arrayOf(id, priorStart.toString(), priorEnd.toString())
        )
        if (priorRows.size < 2) continue
        val unit = cfg.s("unit").let { if (it == "CNY") "元" else it }
        if (kind == "ALLOCATION") {
            val recentDaily = recentRows.groupBy { it.s("local_date") }
                .values.mapNotNull { list ->
                    val vals = list.mapNotNull { it.s("value").toBigDecimalOrNull()?.abs() }
                    if (vals.isEmpty()) null else MathEngine.sum(vals)
                }
            val priorDaily = priorRows.groupBy { it.s("local_date") }
                .values.mapNotNull { list ->
                    val vals = list.mapNotNull { it.s("value").toBigDecimalOrNull()?.abs() }
                    if (vals.isEmpty()) null else MathEngine.sum(vals)
                }
            val ratio = computeDailyAverageShiftRatio(recentDaily, priorDaily) ?: continue
            val recentAvg = MathEngine.mean(recentDaily) ?: continue
            val priorAvg = MathEngine.mean(priorDaily) ?: continue
            val pct = (abs(ratio) * 100.0).toInt()
            val direction = if (ratio > 0) "高出" else "低于"
            val recentDisp = if (unit in setOf("秒", "分钟", "小时")) {
                formatDuration(Units.convert(recentAvg, unit, "秒") ?: recentAvg)
            } else "${displayDecimal(recentAvg, 1)} $unit".trim()
            val priorDisp = if (unit in setOf("秒", "分钟", "小时")) {
                formatDuration(Units.convert(priorAvg, unit, "秒") ?: priorAvg)
            } else "${displayDecimal(priorAvg, 1)} $unit".trim()
            val item = LocalBriefingItem(
                id = "shift-$id",
                kind = BriefingKind.TREND_SHIFT,
                badge = if (ratio > 0) "日均上升" else "日均回落",
                title = "「${metric.s("title")}」近 7 天日均${direction}平时 $pct%",
                detail = "近期日均 $recentDisp（前四周日均 $priorDisp，按有记录日期统计）。",
                actionLabel = "看趋势",
                metricId = id,
                from = priorStart,
                to = today
            )
            val weighted = abs(ratio) * 1.4
            if (strongestShift == null || weighted > abs(strongestShift.first)) {
                strongestShift = weighted to item
            }
        } else {
            val recentSum = MathEngine.sum(recentRows.mapNotNull { it.s("value").toBigDecimalOrNull()?.abs() })
            val priorSum = MathEngine.sum(priorRows.mapNotNull { it.s("value").toBigDecimalOrNull()?.abs() })
            val activeWeeks = priorRows.mapNotNull { row ->
                runCatching {
                    ChronoUnit.DAYS.between(priorStart, LocalDate.parse(row.s("local_date"))) / 7L
                }.getOrNull()
            }.distinct().size
            val ratio = computeWeeklyShiftRatio(recentSum, priorSum, activeWeeks) ?: continue
            val pct = (abs(ratio) * 100.0).toInt()
            val weeklyAvg = priorSum.divide(BigDecimal(4), 2, RoundingMode.HALF_UP)
            val direction = if (ratio > 0) "高出" else "低于"
            val item = LocalBriefingItem(
                id = "shift-$id",
                kind = BriefingKind.TREND_SHIFT,
                badge = if (ratio > 0) "近期上升" else "近期回落",
                title = "「${metric.s("title")}」近 7 天${direction}平时 $pct%",
                detail = "近 7 天累计 ${displayDecimal(recentSum, 2)} $unit（前四周周均 ${displayDecimal(weeklyAvg, 2)} $unit）。".trim(),
                actionLabel = "看趋势",
                metricId = id,
                from = priorStart,
                to = today
            )
            if (strongestShift == null || abs(ratio) > abs(strongestShift.first)) {
                strongestShift = abs(ratio) to item
            }
        }
    }
    strongestShift?.second?.let(items::add)

    // 4. 连续记录里程碑（≥ 3 天）
    val streakCutoff = today.minusDays(60)
    var bestStreak: Pair<Int, JSONObject>? = null
    for (metric in metrics.values) {
        val days = store.query(
            "SELECT DISTINCT local_date FROM atlas_facts WHERE metric_id = ? AND deleted = 0 AND local_date >= ? ORDER BY local_date ASC",
            arrayOf(metric.s("id"), streakCutoff.toString())
        ).mapNotNull { runCatching { LocalDate.parse(it.s("local_date")) }.getOrNull() }
        val streak = computeStreakDays(days, today)
        if (streak >= 3 && (bestStreak == null || streak > bestStreak.first)) {
            bestStreak = streak to metric
        }
    }
    bestStreak?.let { (streak, metric) ->
        items.add(
            LocalBriefingItem(
                id = "streak-${metric.s("id")}",
                kind = BriefingKind.STREAK,
                badge = "连续记录",
                title = "「${metric.s("title")}」已连续记录 $streak 天",
                detail = "稳定积累是最有价值的生活样本，点击查看这段时间的曲线变化。",
                actionLabel = "看曲线",
                metricId = metric.s("id")
            )
        )
    }

    return items.take(4)
}

private const val PREF_BRIEFING_DISMISSED_DAY = "local_briefing_dismissed_day"

@Composable
internal fun LocalBriefingCard(
    vm: AtlasModel,
    state: AtlasState,
    onOpenMetric: (String) -> Unit,
    onRecordMetric: (JSONObject) -> Unit,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null
) {
    val today = remember { LocalDate.now() }
    val todayKey = today.toString()
    var dismissedToday by remember(state.revision) {
        mutableStateOf(runCatching { vm.store.preference(PREF_BRIEFING_DISMISSED_DAY) == todayKey }.getOrDefault(false))
    }
    var collapsed by rememberSaveable { mutableStateOf(false) }
    val items by produceState<List<LocalBriefingItem>>(emptyList(), vm.store, state.datasetEpoch, state.revision, dismissedToday) {
        if (dismissedToday) {
            value = emptyList()
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            try {
                computeLocalBriefing(vm.store, today)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
    if (dismissedToday || items.isEmpty()) return

    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val haptics = rememberAtlasHaptics()
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("local-briefing-card")
            .atlasEntrance(key = "briefing-$todayKey-${items.size}"),
        border = BorderStroke(1.dp, tokens.controlBorder)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .constructivistFacetDecoration(intensity = 0.85f)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AtlasDualPillAccent(height = 16.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("今日简报", style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
                    Text(
                        "纯本地账本巡检 · ${items.size} 条提醒",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                }
                TextButton(
                    onClick = { collapsed = !collapsed },
                    modifier = Modifier.heightIn(min = 40.dp)
                ) {
                    Text(if (collapsed) "展开" else "收起")
                }
                AtlasIconButton(AtlasSymbol.Close, "今日不再显示简报", onClick = {
                    haptics()
                    dismissedToday = true
                    vm.action(
                        "atlas.setPreference",
                        obj("key" to PREF_BRIEFING_DISMISSED_DAY, "value" to todayKey, "label" to "今日简报忽略日期"),
                        "隐藏今日简报"
                    )
                })
            }

            AnimatedVisibility(
                visible = !collapsed,
                enter = expandVertically(AtlasSprings.FluidIntSize) + fadeIn(),
                exit = shrinkVertically(AtlasSprings.FluidIntSize) + fadeOut()
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items.forEach { item ->
                        val interaction = remember { MutableInteractionSource() }
                        val badgeColor = when (item.kind) {
                            BriefingKind.MISSING_VALUES -> colors.error
                            BriefingKind.STALE_BALANCE -> colors.tertiary
                            BriefingKind.TREND_SHIFT -> colors.primary
                            BriefingKind.STREAK -> tokens.chartPalette.getOrElse(5) { colors.primary }
                        }
                        val metricObj = state.objects.firstOrNull { it.s("id") == item.metricId }
                        fun handleClick() {
                            haptics()
                            when (item.kind) {
                                BriefingKind.MISSING_VALUES -> {
                                    if (onOpenRecords != null && item.from != null && item.to != null && item.metricId.isNotBlank()) {
                                        onOpenRecords(
                                            AnalysisRecordsRequest(
                                                from = item.from,
                                                to = item.to,
                                                kind = AnalysisRecordKind.COUNT,
                                                metricId = item.metricId,
                                                label = metricObj?.s("title") ?: "待补记录"
                                            )
                                        )
                                    } else if (item.metricId.isNotBlank()) {
                                        onOpenMetric(item.metricId)
                                    }
                                }
                                BriefingKind.STALE_BALANCE -> {
                                    if (metricObj != null) onRecordMetric(metricObj)
                                    else if (item.metricId.isNotBlank()) onOpenMetric(item.metricId)
                                }
                                BriefingKind.TREND_SHIFT, BriefingKind.STREAK -> {
                                    if (item.metricId.isNotBlank()) onOpenMetric(item.metricId)
                                }
                            }
                        }
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .background(colors.surfaceContainerLow)
                                .atlasPressScale(interaction, 0.985f)
                                .clickable(
                                    interactionSource = interaction,
                                    indication = LocalIndication.current,
                                    role = Role.Button,
                                    onClick = ::handleClick
                                )
                                .padding(horizontal = 13.dp, vertical = 11.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(badgeColor.copy(alpha = 0.14f))
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        item.badge,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = readableColor(badgeColor, compositeOverBackground(badgeColor.copy(alpha = 0.14f), colors.surfaceContainerLow))
                                    )
                                }
                                Spacer(Modifier.weight(1f))
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        item.actionLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.primary
                                    )
                                    AtlasGlyph(AtlasSymbol.Next, colors.primary, size = 14.dp)
                                }
                            }
                            Text(
                                item.title,
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                item.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}
