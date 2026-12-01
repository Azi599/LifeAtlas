package com.lifeatlas.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.roundToInt

internal const val PREF_RECURRING_RULES = "atlas.recurring_rules"
internal const val PREF_MONTHLY_BUDGET_CNY = "atlas.monthly_budget_cny"

data class RecurringRule(
    val id: String,
    val title: String,
    val metricId: String,
    val amount: String,
    val dayOfMonth: Int = 1,
    val account: String = "",
    val autoPost: Boolean = true,
    val enabled: Boolean = true,
    val lastPostedMonth: String = ""
) {
    fun toJson(): JSONObject = obj(
        "id" to id,
        "title" to title,
        "metricId" to metricId,
        "amount" to amount,
        "dayOfMonth" to dayOfMonth.coerceIn(1, 31),
        "account" to account,
        "autoPost" to autoPost,
        "enabled" to enabled,
        "lastPostedMonth" to lastPostedMonth
    )

    companion object {
        fun fromJson(j: JSONObject): RecurringRule? {
            val id = j.s("id").trim()
            val metricId = j.s("metricId").trim()
            val amount = j.s("amount").trim()
            if (id.isBlank() || metricId.isBlank() || amount.toBigDecimalOrNull()?.let { it.signum() > 0 } != true) {
                return null
            }
            return RecurringRule(
                id = id,
                title = j.s("title").trim(),
                metricId = metricId,
                amount = amount,
                dayOfMonth = j.optInt("dayOfMonth", 1).coerceIn(1, 31),
                account = j.s("account").trim(),
                autoPost = j.optBoolean("autoPost", true),
                enabled = j.optBoolean("enabled", true),
                lastPostedMonth = j.s("lastPostedMonth").trim()
            )
        }
    }
}

internal data class MonthlyBudgetStatus(
    val budget: BigDecimal,
    val spent: BigDecimal,
    val remaining: BigDecimal,
    val ratio: Float,
    val percent: Int,
    val exceeded: Boolean,
    val dailyAllowance: BigDecimal?
)

/** 将规则设定的每月几号安全钳制到指定自然月的真实天数内（例如 31 号在 2 月自动落到 28/29 号）。 */
internal fun effectiveDueDayOfMonth(dayOfMonth: Int, yearMonth: YearMonth): Int =
    dayOfMonth.coerceIn(1, yearMonth.lengthOfMonth())

/** 计算截至 today 已到期且本月尚未入账的周期账单列表。 */
internal fun evaluateDueRecurringRules(
    rules: List<RecurringRule>,
    today: LocalDate = LocalDate.now(),
    autoOnly: Boolean = false
): List<RecurringRule> {
    val ym = YearMonth.from(today)
    val ymKey = ym.toString()
    return rules.filter { rule ->
        rule.enabled &&
            (!autoOnly || rule.autoPost) &&
            rule.lastPostedMonth != ymKey &&
            today.dayOfMonth >= effectiveDueDayOfMonth(rule.dayOfMonth, ym)
    }
}

/** 计算自然月预算进度与超支/剩余每日可用额。 */
internal fun computeMonthlyBudgetProgress(
    spentCny: BigDecimal,
    budgetCny: BigDecimal,
    today: LocalDate = LocalDate.now(),
    targetMonth: YearMonth = YearMonth.from(today)
): MonthlyBudgetStatus? {
    if (budgetCny.signum() <= 0) return null
    val safeSpent = spentCny.coerceAtLeast(BigDecimal.ZERO)
    val remaining = budgetCny.subtract(safeSpent)
    val ratioDouble = safeSpent.divide(budgetCny, 4, RoundingMode.HALF_UP).toDouble()
    val percent = (ratioDouble * 100.0).roundToInt().coerceAtLeast(0)
    val exceeded = remaining.signum() < 0
    val dailyAllowance = if (!exceeded && targetMonth == YearMonth.from(today)) {
        val daysLeft = (targetMonth.lengthOfMonth() - today.dayOfMonth + 1).coerceAtLeast(1)
        remaining.divide(daysLeft.toBigDecimal(), 2, RoundingMode.HALF_UP)
    } else null
    return MonthlyBudgetStatus(
        budget = budgetCny,
        spent = safeSpent,
        remaining = remaining,
        ratio = ratioDouble.toFloat().coerceIn(0f, 1f),
        percent = percent,
        exceeded = exceeded,
        dailyAllowance = dailyAllowance
    )
}

internal fun parseRecurringRulesJson(raw: String?): List<RecurringRule> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        JSONArray(raw).objects().mapNotNull(RecurringRule::fromJson)
    }.getOrDefault(emptyList())
}

internal fun AtlasStore.recurringRules(): List<RecurringRule> =
    parseRecurringRulesJson(preference(PREF_RECURRING_RULES))

internal fun AtlasStore.monthlyBudgetCny(): BigDecimal? =
    preference(PREF_MONTHLY_BUDGET_CNY)?.trim()?.toBigDecimalOrNull()?.takeIf { it.signum() > 0 }

internal fun AtlasStore.saveRecurringRulesDirect(rules: List<RecurringRule>) = readDataset {
    val encoded = JSONArray(rules.map { it.toJson() }).toString()
    val db = writableDatabase
    val nested = inAtlasTransaction()
    db.beginTransaction()
    var nextEpoch: Long? = null
    try {
        val values = ContentValues().apply {
            put("id", PREF_RECURRING_RULES)
            put("key", PREF_RECURRING_RULES)
            put("value", encoded)
            put("label", "周期账单规则")
            put("updated_at", now())
        }
        db.insertWithOnConflict("atlas_preferences", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        if (nested) {
            notifyDirectMutationInTransaction()
        } else {
            nextEpoch = AtlasMigration.bumpPersistedEpoch(db, currentEpoch() + 1L)
        }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
    nextEpoch?.let { publishCommit(CommittedChange(uid(), it, receiptIds = null)) }
}

internal fun AtlasStore.saveMonthlyBudgetDirect(amount: BigDecimal?) = readDataset {
    val db = writableDatabase
    val nested = inAtlasTransaction()
    db.beginTransaction()
    var nextEpoch: Long? = null
    try {
        if (amount == null || amount.signum() <= 0) {
            db.delete("atlas_preferences", "key=?", arrayOf(PREF_MONTHLY_BUDGET_CNY))
        } else {
            val values = ContentValues().apply {
                put("id", PREF_MONTHLY_BUDGET_CNY)
                put("key", PREF_MONTHLY_BUDGET_CNY)
                put("value", amount.stripTrailingZeros().toPlainString())
                put("label", "月度支出预算")
                put("updated_at", now())
            }
            db.insertWithOnConflict("atlas_preferences", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
        if (nested) {
            notifyDirectMutationInTransaction()
        } else {
            nextEpoch = AtlasMigration.bumpPersistedEpoch(db, currentEpoch() + 1L)
        }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
    nextEpoch?.let { publishCommit(CommittedChange(uid(), it, receiptIds = null)) }
}

/** 极简晨曦星图月度预算水位线（用于分析总览「收支」行下方与预算页）。 */
@Composable
internal fun MonthlyBudgetBar(
    status: MonthlyBudgetStatus,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val barColor = when {
        status.exceeded -> colors.error
        status.percent >= 85 -> colors.tertiary
        else -> colors.primary
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) Modifier.clip(MaterialTheme.shapes.small).clickable(role = Role.Button, onClick = onClick)
                else Modifier
            )
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (status.exceeded) {
                    "本月预算已超支 ${displayDecimal(status.remaining.abs(), 2)} 元"
                } else {
                    "本月预算 · 已用 ${displayDecimal(status.spent, 2)} / ${displayDecimal(status.budget, 0)} 元"
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (status.exceeded) colors.error else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "${status.percent}%",
                style = MaterialTheme.typography.labelMedium,
                color = barColor
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(colors.surfaceContainerHighest)
        ) {
            Box(
                Modifier
                    .fillMaxWidth(status.ratio.coerceIn(0.02f, 1f))
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(3.dp))
                    .background(
                        Brush.horizontalGradient(
                            if (status.exceeded) listOf(colors.error.copy(alpha = 0.85f), colors.error)
                            else listOf(colors.primary, tokens.dawnGlow.copy(alpha = 0.9f))
                        )
                    )
            )
        }
        status.dailyAllowance?.let { daily ->
            Text(
                text = "本月剩余 ${displayDecimal(status.remaining, 2)} 元 · 日均可用 ${displayDecimal(daily, 2)} 元",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun RecurringBudgetPanel(
    vm: AtlasModel,
    activeAccountNames: List<String>
) {
    val state by vm.ui.collectAsState()
    val colors = MaterialTheme.colorScheme
    val today = remember(state.revision) { LocalDate.now() }
    val ym = remember(today) { YearMonth.from(today) }
    val ymKey = ym.toString()

    val cashflowMetrics = remember(state.objects) {
        state.objects.filter { o ->
            o.s("type") == "METRIC" && o.optInt("archived") == 0 &&
                runCatching { JSONObject(o.s("config", "{}")) }.getOrNull()?.let { c ->
                    c.s("role") in setOf("expense", "income") && Units.currency(c.s("unit")) == "CNY"
                } == true
        }
    }
    val metricTitleById = remember(state.objects) {
        state.objects.associate { it.s("id") to it.s("title") }
    }
    var monthSpent by remember(state.datasetEpoch) { mutableStateOf(BigDecimal.ZERO) }
    LaunchedEffect(state.datasetEpoch, ymKey) {
        monthSpent = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val cash = vm.store.cashflow(ym.atDay(1).toString(), ym.atEndOfMonth().toString())
            cash.firstOrNull { it.s("unit") == "元" }?.s("expense")?.toBigDecimalOrNull() ?: BigDecimal.ZERO
        }
    }

    var editingBudget by rememberSaveable { mutableStateOf(false) }
    var budgetDraft by rememberSaveable { mutableStateOf(state.monthlyBudgetCny?.stripTrailingZeros()?.toPlainString().orEmpty()) }
    var editingRule by remember { mutableStateOf<RecurringRule?>(null) }
    var creatingRule by remember { mutableStateOf(false) }

    val dueManualRules = remember(state.recurringRules, today) {
        evaluateDueRecurringRules(state.recurringRules, today, autoOnly = false)
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // 1. 月度总支出预算水位线卡
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AtlasDualPillAccent(height = 14.dp)
                        Text("月度支出预算", style = MaterialTheme.typography.titleSmall)
                    }
                    TextButton(
                        onClick = {
                            budgetDraft = state.monthlyBudgetCny?.stripTrailingZeros()?.toPlainString().orEmpty()
                            editingBudget = true
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(if (state.monthlyBudgetCny != null) "修改" else "设置")
                    }
                }
                val budgetStatus = state.monthlyBudgetCny?.let {
                    computeMonthlyBudgetProgress(monthSpent, it, today, ym)
                }
                if (budgetStatus != null) {
                    MonthlyBudgetBar(budgetStatus)
                } else {
                    Text(
                        "设置一个温和的月度总支出预算后，分析页「收支」下方会展示实时进度条与日均可用额度。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
            }
        }

        // 2. 待确认到期账单提示
        if (dueManualRules.isNotEmpty()) {
            OutlinedCard(
                Modifier.fillMaxWidth(),
                border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.45f))
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "本月有 ${dueManualRules.size} 笔固定账单已到期",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.primary
                    )
                    dueManualRules.forEach { rule ->
                        val title = rule.title.ifBlank { metricTitleById[rule.metricId] ?: "固定账单" }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("$title · ${rule.amount} 元", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    listOfNotNull(
                                        "每月 ${rule.dayOfMonth} 日",
                                        rule.account.takeIf(String::isNotBlank)?.let { "账户：$it" }
                                    ).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            FilledTonalButton(
                                enabled = !state.localBusy,
                                onClick = { vm.postRecurringRuleNow(rule.id) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("本月入账")
                            }
                        }
                    }
                }
            }
        }

        // 3. 周期性固定账单 / 订阅列表
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            AtlasSectionTitle("固定周期账单")
            Button(
                enabled = cashflowMetrics.isNotEmpty() && !state.localBusy,
                onClick = { creatingRule = true },
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text("新增周期账单")
            }
        }
        if (cashflowMetrics.isEmpty()) {
            AtlasEmptyState(
                "先创建一个收支指标",
                "例如「日常花销」「房租」「订阅服务」后，就可以在这里添加每月自动入账的周期账单。",
                AtlasSymbol.Calendar
            )
        } else if (state.recurringRules.isEmpty()) {
            AtlasEmptyState(
                "还没有周期账单",
                "房租、话费、会员订阅等固定开销可设为每月到期自动入账，彻底告别每月重复手记。",
                AtlasSymbol.Calendar
            )
        } else {
            state.recurringRules.forEach { rule ->
                val metricName = metricTitleById[rule.metricId] ?: "收支指标"
                val displayTitle = rule.title.ifBlank { metricName }
                val postedThisMonth = rule.lastPostedMonth == ymKey
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(displayTitle, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    listOfNotNull(
                                        metricName.takeIf { it != displayTitle },
                                        "${rule.amount} 元",
                                        "每月 ${rule.dayOfMonth} 日",
                                        rule.account.takeIf(String::isNotBlank),
                                        if (rule.autoPost) "自动入账" else "手动确认",
                                        if (postedThisMonth) "本月已入账" else null
                                    ).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = rule.enabled,
                                onCheckedChange = { enabled ->
                                    vm.saveRecurringRule(rule.copy(enabled = enabled))
                                }
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (rule.enabled && !postedThisMonth) {
                                TextButton(
                                    enabled = !state.localBusy,
                                    onClick = { vm.postRecurringRuleNow(rule.id) }
                                ) { Text("立即入账") }
                            }
                            TextButton(onClick = { editingRule = rule }) { Text("编辑") }
                            TextButton(
                                onClick = { vm.deleteRecurringRule(rule.id) },
                                colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                            ) { Text("删除") }
                        }
                    }
                }
            }
        }
    }

    if (editingBudget) {
        AlertDialog(
            onDismissRequest = { editingBudget = false },
            shape = MaterialTheme.shapes.large,
            title = { Text("设置月度支出预算") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = budgetDraft,
                        onValueChange = { budgetDraft = it },
                        label = { Text("每月预算金额（元）") },
                        placeholder = { Text("例如 3000，留空表示关闭预算条") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val v = budgetDraft.trim().toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
                    vm.saveMonthlyBudget(v)
                    editingBudget = false
                }) { Text("保存") }
            },
            dismissButton = {
                Row {
                    if (state.monthlyBudgetCny != null) {
                        TextButton(onClick = {
                            vm.saveMonthlyBudget(null)
                            editingBudget = false
                        }) { Text("清除预算") }
                    }
                    TextButton(onClick = { editingBudget = false }) { Text("取消") }
                }
            }
        )
    }

    if (creatingRule || editingRule != null) {
        RecurringRuleDialog(
            initial = editingRule,
            metrics = cashflowMetrics,
            accountChoices = activeAccountNames,
            defaultAccount = state.defaultAccountName,
            onDismiss = {
                creatingRule = false
                editingRule = null
            },
            onSave = { rule ->
                vm.saveRecurringRule(rule)
                creatingRule = false
                editingRule = null
            }
        )
    }
}

@Composable
private fun RecurringRuleDialog(
    initial: RecurringRule?,
    metrics: List<JSONObject>,
    accountChoices: List<String>,
    defaultAccount: String,
    onDismiss: () -> Unit,
    onSave: (RecurringRule) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var selectedMetricId by remember { mutableStateOf(initial?.metricId ?: metrics.firstOrNull()?.s("id").orEmpty()) }
    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var amount by remember { mutableStateOf(initial?.amount.orEmpty()) }
    var dayText by remember { mutableStateOf((initial?.dayOfMonth ?: 1).toString()) }
    var account by remember { mutableStateOf(initial?.account ?: defaultAccount) }
    var autoPost by remember { mutableStateOf(initial?.autoPost ?: true) }
    var pickingMetric by remember { mutableStateOf(false) }
    var pickingAccount by remember { mutableStateOf(false) }

    val selectedMetricTitle = metrics.firstOrNull { it.s("id") == selectedMetricId }?.s("title") ?: "选择收支指标"
    val parsedAmount = amount.trim().toBigDecimalOrNull()
    val parsedDay = dayText.trim().toIntOrNull()
    val valid = selectedMetricId.isNotBlank() && parsedAmount != null && parsedAmount.signum() > 0 &&
        parsedDay != null && parsedDay in 1..31

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        title = { Text(if (initial == null) "新增周期账单" else "编辑周期账单") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AtlasControl(selectedMetricTitle, AtlasSymbol.Change, onClick = { pickingMetric = true })
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("账单名称（如 房租 / ChatGPT 订阅）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = amount,
                        onValueChange = { amount = it },
                        label = { Text("金额（元）") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1.2f)
                    )
                    OutlinedTextField(
                        value = dayText,
                        onValueChange = { dayText = it.filter(Char::isDigit).take(2) },
                        label = { Text("每月几号") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(0.8f)
                    )
                }
                if (accountChoices.isNotEmpty()) {
                    AtlasControl(
                        if (account.isBlank()) "不绑定账户" else "关联账户：$account",
                        AtlasSymbol.Folder,
                        onClick = { pickingAccount = true }
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("到期自动入账", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "打开应用时若已过每月账单日，自动记入并同步扣减账户余额",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                    Switch(checked = autoPost, onCheckedChange = { autoPost = it })
                }
            }
        },
        confirmButton = {
            Button(
                enabled = valid,
                onClick = {
                    onSave(
                        RecurringRule(
                            id = initial?.id ?: uid(),
                            title = title.trim().ifBlank { selectedMetricTitle },
                            metricId = selectedMetricId,
                            amount = parsedAmount!!.stripTrailingZeros().toPlainString(),
                            dayOfMonth = parsedDay!!.coerceIn(1, 31),
                            account = account.trim(),
                            autoPost = autoPost,
                            enabled = initial?.enabled ?: true,
                            lastPostedMonth = initial?.lastPostedMonth.orEmpty()
                        )
                    )
                }
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )

    if (pickingMetric) {
        ChoiceDialog(
            title = "选择对应收支指标",
            choices = metrics.map { it.s("id") to it.s("title") },
            selected = selectedMetricId,
            onDismiss = { pickingMetric = false }
        ) { picked ->
            selectedMetricId = picked
            pickingMetric = false
        }
    }
    if (pickingAccount) {
        ChoiceDialog(
            title = "选择关联账户",
            choices = listOf("" to "不绑定账户") + accountChoices.map { it to it },
            selected = account,
            onDismiss = { pickingAccount = false }
        ) { picked ->
            account = picked
            pickingAccount = false
        }
    }
}
