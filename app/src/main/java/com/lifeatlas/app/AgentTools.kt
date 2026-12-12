package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * 个人生活数据化 Agent 原生 OpenAI Function Calling 工具箱定义与映射。
 * 原则：把应用内完整的个人生活数据化能力作为清晰、高自由度的工具提供给模型，
 * 不替模型设想固定套路，让模型自主决定何时查询、推算、建结构、记录、分析或答复。
 */
internal object AgentTools {

    internal fun definitions(): JSONArray = JSONArray()
        .put(
            toolDef(
                name = "query_records",
                description = "查询用户的真实记录、流水与文字事件。可按指标、日期范围、关键词、排序方式和分页检索。",
                properties = obj(
                    "metricId" to prop("string", "可选，目标指标 ID（上下文中的短代号如 m1）"),
                    "from" to prop("string", "可选，起始日期 YYYY-MM-DD"),
                    "to" to prop("string", "可选，结束日期 YYYY-MM-DD"),
                    "order" to prop("string", "可选，occurrence(按发生时间，默认) 或 entry(按录入时间)"),
                    "keyword" to prop("string", "可选，模糊搜索关键词"),
                    "includeNotes" to prop("boolean", "可选，是否包含纯文字事件，默认查全部时为 true"),
                    "offset" to prop("integer", "可选，分页偏移，默认 0"),
                    "limit" to prop("integer", "可选，单页条数，默认 30，最大 100")
                )
            )
        )
        .put(
            toolDef(
                name = "check_finance",
                description = "查询财务真实状态：系统自动汇总的总资产与各账户明细(overview)、单个账户推算余额(balance)、区间收支现金流(cashflow)、每日消费(dailySpending)或分类支出占比(spendingShare)。注意：系统总资产由各个具体 balance 账户自动相加得到。",
                properties = obj(
                    "mode" to prop("string", "查询类型：overview(真实总资产与全部账户明细) / balance(单账户余额) / cashflow(收支汇总) / dailySpending(每日支出) / spendingShare(支出占比)"),
                    "account" to prop("string", "balance 模式可选：账户名称（如 微信/支付宝/银行卡），留空可配合 snapshotMetricId 或自动返回 overview"),
                    "snapshotMetricId" to prop("string", "balance 模式可选：实测余额指标 ID"),
                    "asOf" to prop("string", "balance 模式可选：截止日期 YYYY-MM-DD，默认当前最新"),
                    "from" to prop("string", "cashflow/dailySpending/spendingShare 模式：起始日期 YYYY-MM-DD"),
                    "to" to prop("string", "cashflow/dailySpending/spendingShare 模式：结束日期 YYYY-MM-DD")
                ),
                required = listOf("mode")
            )
        )
        .put(
            toolDef(
                name = "explore_data",
                description = "多指标自由组合探索：支持条件筛选(where)、按日/周/月/年/星期/字段分组、排除特定日期或条件日、以及双指标相关系数(PEARSON)与差值(DIFFERENCE)对照。",
                properties = obj(
                    "from" to prop("string", "可选，起始日期 YYYY-MM-DD"),
                    "to" to prop("string", "可选，结束日期 YYYY-MM-DD"),
                    "period" to prop("string", "可选，分组周期：ALL / DAY / WEEK / MONTH / YEAR / WEEKDAY / WEEK_PART"),
                    "series" to obj(
                        "type" to "array",
                        "description" to "要计算的指标序列，每项包含 key、metricId，可选 method/valueField/groupField/unit/where",
                        "items" to obj("type" to "object")
                    ),
                    "excludeDates" to obj("type" to "array", "items" to obj("type" to "string"), "description" to "可选，要排除的日期列表"),
                    "excludeDays" to obj("type" to "array", "items" to obj("type" to "object"), "description" to "可选，按条件排除日期"),
                    "compare" to obj("type" to "array", "items" to obj("type" to "object"), "description" to "可选，指标对照 [{key,left,right,method}]")
                ),
                required = listOf("series")
            )
        )
        .put(
            toolDef(
                name = "explore_sources",
                description = "查看 explore_data 返回的某个统计分组(cellId)背后的原始依据记录。",
                properties = obj(
                    "cellId" to prop("string", "explore_data 返回的 cell ID"),
                    "query" to obj("type" to "object", "description" to "原 explore_data 查询参数（含 from、to、series 等）"),
                    "offset" to prop("integer", "可选，分页偏移"),
                    "limit" to prop("integer", "可选，分页条数")
                ),
                required = listOf("cellId", "query")
            )
        )
        .put(
            toolDef(
                name = "analyze_data",
                description = "生成可视化分析视图与统计摘要（支持趋势、财务构成、时间占用、活动概览），结果可直接展示为对话图表卡片。",
                properties = obj(
                    "mode" to prop("string", "可选：overview / finance / time / activity"),
                    "metricId" to prop("string", "可选，单指标 ID"),
                    "metricIds" to obj("type" to "array", "items" to obj("type" to "string"), "description" to "可选，多指标 ID 列表"),
                    "from" to prop("string", "可选，起始日期 YYYY-MM-DD"),
                    "to" to prop("string", "可选，结束日期 YYYY-MM-DD"),
                    "dateMode" to prop("string", "可选：CURRENT(实时) 或 AS_OF(指定日)"),
                    "date" to prop("string", "可选，指定截止日期 YYYY-MM-DD"),
                    "chart" to prop("string", "可选：line / bar / heatmap / ring")
                )
            )
        )
        .put(
            toolDef(
                name = "search_objects",
                description = "在全库中按关键词搜索已有指标、项目、目录、看板或视图。",
                properties = obj(
                    "keyword" to prop("string", "搜索关键词，留空可浏览前一批对象"),
                    "type" to prop("string", "可选：METRIC / PROJECT / FOLDER / WORKSPACE / VIEW / DASHBOARD"),
                    "offset" to prop("integer", "可选，分页偏移")
                ),
                required = listOf("keyword")
            )
        )
        .put(
            toolDef(
                name = "workspace_files",
                description = "列出或读取用户工作区中的报告与文档文件（Markdown/CSV/JSON 等）。",
                properties = obj(
                    "mode" to prop("string", "list(列出文件) 或 read(读取指定文件)"),
                    "id" to prop("string", "read 模式必填：文件 ID"),
                    "template" to prop("boolean", "read 模式可选：true 时读取未展开占位符的原始动态模板以便修改")
                ),
                required = listOf("mode")
            )
        )
        .put(
            toolDef(
                name = "check_utilities",
                description = "读取其他应用状态：提醒列表、时间总占用、单指标聚合、双指标相关性或当前外观主题。",
                properties = obj(
                    "actionId" to prop(
                        "string",
                        "具体只读动作：reminder.list / time.occupied / atlas.aggregate / atlas.correlation / atlas.getTheme"
                    ),
                    "args" to obj("type" to "object", "description" to "对应动作的参数对象")
                ),
                required = listOf("actionId")
            )
        )
        .put(
            toolDef(
                name = "user_memory",
                description = "读写用户的跨会话长期记忆与个人偏好（如命名习惯、账户默认归属、不想看到的词汇、记账口径等）。当用户说「记住……」「以后不要……」「以后默认……」时，必须优先调用此工具保存到长期记忆，而不是只写进某篇普通文件。",
                properties = obj(
                    "mode" to prop("string", "操作类型：list(查看全部记忆) / save(新增或更新一条长期记忆) / delete(删除指定记忆)"),
                    "key" to prop("string", "可选记忆键名（如 memory.naming_style）；save 时省略会自动生成，delete 时必填"),
                    "label" to prop("string", "save 时建议填写：2-12 字简短中文标题（如 账户命名习惯）"),
                    "content" to prop("string", "save 时必填：具体要长期遵守的偏好内容")
                ),
                required = listOf("mode")
            )
        )
        .put(
            toolDef(
                name = "manage_plans",
                description = "拥有完整的「计划模式与星辉积分」读写权限：支持查看(list/stats)、新建(create)、修改已有计划(update)、语义核验通过并打卡(complete)、记为未完成(fail)、补记历史漏卡(makeup)、请假/休假冻结(freeze)、漏卡转请假返还(excuse)、删除计划(delete)、添加/兑换/删除星辉心愿(create_reward/redeem_reward/delete_reward)。当用户发来记录或截图满足某项活跃计划的标题与验收标准(criteria)时，直接调用 complete 并填写 evidence 自动通过打卡。",
                properties = obj(
                    "mode" to prop("string", "操作类型：list / stats / create / update / complete / fail / makeup / freeze / excuse / delete / create_reward / redeem_reward / delete_reward"),
                    "planId" to prop("string", "可选，计划 ID（update/complete/fail/makeup/freeze/excuse/delete 时优先传 planId，也可按 title 匹配）"),
                    "title" to prop("string", "计划名称或心愿名称（update 时可改名，或配合 newTitle）"),
                    "newTitle" to prop("string", "update 时可选：修改后的新计划名称"),
                    "kind" to prop("string", "create/update 时可选：once(单次) / daily(每日) / weekly(每周)"),
                    "targetDate" to prop("string", "YYYY-MM-DD（create/update 的截止/起始日，或 complete/makeup/excuse 指定的历史日期）"),
                    "weeklyTarget" to prop("integer", "weekly 计划每周目标次数（1-7，默认 3）"),
                    "rewardPoints" to prop("integer", "完成奖励星辉（默认 20）"),
                    "penaltyPoints" to prop("integer", "未完成扣除星辉（默认 15）"),
                    "enabled" to prop("boolean", "update 时可选：开启或暂停该计划"),
                    "criteria" to prop("string", "自然语言验收标准或备注（例如：需截图、睡满7小时、运动满30分钟）"),
                    "note" to prop("string", "同 criteria，可选备注或验收标准"),
                    "evidence" to prop("string", "complete/fail 时可选：简短核验依据（如：核验截图睡眠7小时20分达标）"),
                    "reminderTime" to prop("string", "create/update 时可选：HH:mm 开启提醒，传空串表示关闭提醒"),
                    "untilDate" to prop("string", "freeze 时可选：请假/冻结截止日期 YYYY-MM-DD（传空串表示取消请假；未传 planId/title 时作用于全局休假）"),
                    "costPoints" to prop("integer", "create_reward 时必填：兑换所需星辉"),
                    "rewardId" to prop("string", "redeem_reward / delete_reward 时可选，心愿 ID 或按 title 匹配")
                ),
                required = listOf("mode")
            )
        )
        .put(
            toolDef(
                name = "manage_recurring",
                description = "拥有完整的「周期账单与月度支出预算」读写权限：查看(list)、设置或清除月度支出预算(set_budget/clear_budget)、新增或修改每月固定周期账单(save_rule)、删除周期账单(delete_rule)。",
                properties = obj(
                    "mode" to prop("string", "操作类型：list / set_budget / clear_budget / save_rule / delete_rule"),
                    "budgetCny" to prop("string", "set_budget 时必填：月度总支出预算金额（人民币正数，如 3000）"),
                    "ruleId" to prop("string", "save_rule 修改或 delete_rule 删除时的规则 ID"),
                    "title" to prop("string", "周期账单名称（如 房租 / 宽带 / 会员）"),
                    "metricId" to prop("string", "关联支出指标 ID 或名称"),
                    "amount" to prop("string", "每期金额（正数字符串，如 1800）"),
                    "dayOfMonth" to prop("integer", "每月扣款日（1-31）"),
                    "account" to prop("string", "可选，关联扣款账户名称（如 微信存款 / 银行卡）"),
                    "autoPost" to prop("boolean", "是否到期自动入账（默认 true）"),
                    "enabled" to prop("boolean", "是否启用（默认 true）")
                ),
                required = listOf("mode")
            )
        )
        .put(
            toolDef(
                name = "commit_plan",
                description = "以原子事务执行一项或多项写操作（记录/修改/删除数据、建指标/看板/工作流/文件、转账、提醒、计时、改布局与外观、撤销重做）。允许你基于用户已知信息和算术推导直接填好最终数值，步骤间可用 {\"${'$'}ref\":\"stepId.id\"} 引用前一步创建的对象。",
                properties = obj(
                    "title" to prop("string", "简短中文标题，描述本次操作"),
                    "steps" to obj(
                        "type" to "array",
                        "description" to "有序执行步骤数组，每项包含 stepId(唯一短编号如 s1)、actionId、args（atlas.writeFile 支持 append:true 追加写入）",
                        "items" to obj(
                            "type" to "object",
                            "properties" to obj(
                                "stepId" to prop("string", "唯一步骤编号，如 s1、s2"),
                                "actionId" to prop("string", "动作 ID，如 atlas.record / atlas.createObject / atlas.editRecord / finance.transfer / atlas.writeFile 等"),
                                "args" to obj("type" to "object", "description" to "动作参数对象")
                            ),
                            "required" to JSONArray(listOf("stepId", "actionId", "args"))
                        )
                    ),
                    "reply" to prop("string", "可选：1 至 2 句自然简洁的中文回复，直接向用户交代本次记入/修改结果与推算过程，避免额外一轮等待"),
                    "summarize" to prop("boolean", "可选，若未填 reply 或包含复杂查询需执行后再总结，设为 true"),
                    "switchTask" to prop("boolean", "可选，若用户开启了与当前挂起追问无关的新任务则设为 true")
                ),
                required = listOf("title", "steps")
            )
        )
        .put(
            toolDef(
                name = "ask_user",
                description = "仅当关键事实确实无法通过上下文或算术合理推断、必须请用户确认时使用。可附带快捷选项供用户点选；若只是普通答复或汇报结果，请直接回复文本而不要调用此工具。",
                properties = obj(
                    "question" to prop("string", "一句清晰自然的中文问题"),
                    "options" to obj(
                        "type" to "array",
                        "description" to "可选，快捷选项列表，每项为 {title, reply} 或 {title, plan}",
                        "items" to obj("type" to "object")
                    ),
                    "switchTask" to prop("boolean", "可选，是否为新任务")
                ),
                required = listOf("question")
            )
        )

    private fun prop(type: String, description: String): JSONObject =
        obj("type" to type, "description" to description)

    private fun toolDef(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String> = emptyList()
    ): JSONObject {
        val params = obj("type" to "object", "properties" to properties)
        if (required.isNotEmpty()) params.put("required", JSONArray(required))
        return obj(
            "type" to "function",
            "function" to obj(
                "name" to name,
                "description" to description,
                "parameters" to params
            )
        )
    }

    /**
     * 将原生工具名与参数转换为内部只读 actionId + args；若非只读工具返回 null。
     */
    internal fun resolveReadToolCall(name: String, rawArgs: JSONObject): Pair<String, JSONObject>? {
        val args = rawArgs.copyJson()
        return when (name) {
            "query_records" -> "atlas.query" to args
            "explore_data" -> EXPLORE_DATA to args
            "explore_sources" -> EXPLORE_SOURCES to args
            "analyze_data" -> "atlas.analyze" to args
            "search_objects" -> "atlas.searchObjects" to args
            "check_finance" -> {
                val mode = args.s("mode", "balance").trim()
                args.remove("mode")
                val noTargetAccount = args.s("account").isBlank() &&
                    args.s("snapshotMetricId").isBlank() &&
                    args.s("accountMetricId").isBlank()
                val actionId = when {
                    mode == "overview" -> "finance.overview"
                    mode == "cashflow" -> "finance.cashflow"
                    mode == "dailySpending" || mode == "daily_spending" -> "finance.dailySpending"
                    mode == "spendingShare" || mode == "spending_share" -> "finance.spendingShare"
                    mode == "recentTransferAudit" -> "finance.recentTransferAudit"
                    noTargetAccount -> "finance.overview"
                    else -> "finance.balance"
                }
                actionId to args
            }
            "workspace_files" -> {
                val mode = args.s("mode", "list").trim()
                args.remove("mode")
                val actionId = if (mode == "read" || args.s("id").isNotBlank()) "atlas.readFile" else "atlas.listFiles"
                actionId to args
            }
            "check_utilities" -> {
                val actionId = args.s("actionId").trim()
                val inner = args.optJSONObject("args")?.copyJson() ?: JSONObject()
                if (actionId.isBlank()) null else actionId to inner
            }
            else -> null
        }
    }

    /**
     * 执行用户跨会话长期记忆读写（复用 atlas_preferences 的 memory.* 命名空间，零迁移成本）。
     */
    internal fun executeMemoryTool(actions: Actions, rawArgs: JSONObject): JSONObject {
        val mode = rawArgs.s("mode", "list").trim().lowercase()
        return when (mode) {
            "save", "set", "upsert" -> {
                val content = rawArgs.s("content").ifBlank { rawArgs.s("value") }.trim()
                require(content.isNotBlank()) { "请提供要记住的具体内容（content）" }
                val label = rawArgs.s("label").trim().ifBlank { content.take(14) }
                val rawKey = rawArgs.s("key").trim()
                val finalKey = when {
                    rawKey.startsWith("memory.") && rawKey.length > "memory.".length -> rawKey
                    rawKey.isNotBlank() -> "memory." + rawKey.replace(Regex("[^A-Za-z0-9_.-]+"), "_").trim('_').ifBlank { uid().take(8) }
                    else -> "memory.${uid().take(8)}"
                }
                actions.single(
                    "atlas.setPreference",
                    obj("key" to finalKey, "value" to content, "label" to label),
                    "记住偏好「$label」"
                )
                obj("saved" to true, "key" to finalKey, "label" to label, "content" to content)
            }
            "delete", "remove" -> {
                val rawKey = rawArgs.s("key").trim()
                require(rawKey.isNotBlank()) { "请提供要删除的记忆 key" }
                val finalKey = if (rawKey.startsWith("memory.")) rawKey else "memory.$rawKey"
                actions.single("atlas.deletePreference", obj("key" to finalKey), "删除长期记忆")
                obj("deleted" to true, "key" to finalKey)
            }
            else -> {
                val items = actions.store.userMemories().map {
                    obj(
                        "key" to it.s("key"),
                        "label" to it.s("label"),
                        "content" to it.s("value"),
                        "updatedAt" to it.s("updated_at")
                    )
                }
                obj("memories" to JSONArray(items), "count" to items.size)
            }
        }
    }

    /**
     * 执行「计划模式与星辉积分」读写操作（行级 SQLite 原子读写，杜绝并发覆盖）。
     */
    internal fun executePlanTool(actions: Actions, rawArgs: JSONObject): JSONObject {
        val store = actions.store
        val today = java.time.LocalDate.now()
        val mode = rawArgs.s("mode", "list").trim().lowercase()
        val settled = store.settleExpiredPlansDirect(today)
        val ws = settled.workspace

        fun findPlan(): AtlasPlan? {
            val pid = rawArgs.s("planId").trim()
            if (pid.isNotBlank()) ws.plans.firstOrNull { it.id == pid }?.let { return it }
            val query = rawArgs.s("title").trim()
            if (query.isBlank()) return null
            return ws.plans.firstOrNull { !it.archived && it.title.equals(query, ignoreCase = true) }
                ?: ws.plans.firstOrNull { !it.archived && it.title.contains(query, ignoreCase = true) }
        }

        fun resolveLinkedMetricId(ref: String): String {
            val clean = ref.trim()
            if (clean.isBlank()) return ""
            store.one("atlas_objects", clean)?.takeIf { it.s("type") == "METRIC" && it.optInt("archived") == 0 }?.let { return it.s("id") }
            val metrics = store.metrics()
            return metrics.firstOrNull { it.s("title").equals(clean, ignoreCase = true) }?.s("id")
                ?: metrics.firstOrNull { it.s("title").contains(clean, ignoreCase = true) }?.s("id")
                ?: ""
        }

        return when (mode) {
            "create", "add" -> {
                val title = rawArgs.s("title").trim()
                require(title.isNotBlank()) { "请提供计划名称（title）" }
                val kind = PlanKind.fromId(rawArgs.s("kind", "once"))
                val targetDate = rawArgs.s("targetDate").trim().ifBlank { today.toString() }
                java.time.LocalDate.parse(targetDate)
                val weeklyTarget = rawArgs.optInt("weeklyTarget", 3).coerceIn(1, 7)
                val rewardPoints = rawArgs.optInt("rewardPoints", 20).coerceIn(1, 5000)
                val penaltyPoints = rawArgs.optInt("penaltyPoints", 15).coerceIn(0, 5000)
                val criteriaText = rawArgs.s("criteria").trim().ifBlank { rawArgs.s("note").trim() }
                val linkedMetricId = resolveLinkedMetricId(rawArgs.s("linkedMetricId"))
                val rawOp = PlanAutoMatchOp.fromId(rawArgs.s("autoMatchOp"))
                val effectiveOp = if (linkedMetricId.isNotBlank() && rawOp == PlanAutoMatchOp.NONE) {
                    if (rawArgs.s("autoMatchThreshold").isNotBlank()) PlanAutoMatchOp.GTE else PlanAutoMatchOp.ANY
                } else rawOp
                val draftPlan = AtlasPlan(
                    id = uid(),
                    title = title,
                    note = criteriaText,
                    kind = kind,
                    targetDate = targetDate,
                    weeklyTarget = weeklyTarget,
                    rewardPoints = rewardPoints,
                    penaltyPoints = penaltyPoints,
                    linkedMetricId = linkedMetricId,
                    autoMatchOp = if (linkedMetricId.isNotBlank()) effectiveOp else PlanAutoMatchOp.NONE,
                    autoMatchThreshold = if (linkedMetricId.isNotBlank()) rawArgs.s("autoMatchThreshold").trim() else ""
                )
                val reminderTime = rawArgs.s("reminderTime").trim()
                val reminderId = if (reminderTime.isNotBlank()) {
                    store.syncPlanReminderDirect(draftPlan, true, reminderTime).also {
                        runCatching { ReminderAlarms(store).sync() }
                    }
                } else ""
                val plan = draftPlan.copy(reminderId = reminderId)
                store.upsertPlanDirect(plan)
                val updated = store.planWorkspace()
                obj(
                    "created" to true,
                    "plan" to plan.toJson(),
                    "starlightPoints" to updated.points,
                    "reminderId" to reminderId,
                    "message" to "已创建${kind.label}「$title」（完成 +$rewardPoints / 未完成 -$penaltyPoints 星辉）"
                )
            }
            "update", "edit" -> {
                val target = findPlan() ?: error("未找到要修改的计划")
                val nextTitle = rawArgs.s("newTitle").trim().ifBlank {
                    if (rawArgs.s("planId").isNotBlank() && rawArgs.s("title").isNotBlank()) rawArgs.s("title").trim() else target.title
                }
                val nextKind = if (rawArgs.has("kind") && rawArgs.s("kind").isNotBlank()) PlanKind.fromId(rawArgs.s("kind")) else target.kind
                val nextTargetDate = if (rawArgs.has("targetDate") && rawArgs.s("targetDate").isNotBlank()) {
                    rawArgs.s("targetDate").trim().also { java.time.LocalDate.parse(it) }
                } else target.targetDate
                val nextWeekly = if (rawArgs.has("weeklyTarget")) rawArgs.optInt("weeklyTarget", target.weeklyTarget).coerceIn(1, 7) else target.weeklyTarget
                val nextReward = if (rawArgs.has("rewardPoints")) rawArgs.optInt("rewardPoints", target.rewardPoints).coerceIn(1, 5000) else target.rewardPoints
                val nextPenalty = if (rawArgs.has("penaltyPoints")) rawArgs.optInt("penaltyPoints", target.penaltyPoints).coerceIn(0, 5000) else target.penaltyPoints
                val nextEnabled = if (rawArgs.has("enabled")) rawArgs.optBoolean("enabled", target.enabled) else target.enabled
                val nextNote = when {
                    rawArgs.has("criteria") -> rawArgs.s("criteria").trim()
                    rawArgs.has("note") -> rawArgs.s("note").trim()
                    else -> target.note
                }
                var updatedPlan = target.copy(
                    title = nextTitle,
                    kind = nextKind,
                    targetDate = nextTargetDate,
                    weeklyTarget = nextWeekly,
                    rewardPoints = nextReward,
                    penaltyPoints = nextPenalty,
                    enabled = nextEnabled,
                    note = nextNote
                )
                if (rawArgs.has("reminderTime")) {
                    val rt = rawArgs.s("reminderTime").trim()
                    val rid = store.syncPlanReminderDirect(updatedPlan, rt.isNotBlank(), rt)
                    updatedPlan = updatedPlan.copy(reminderId = rid)
                    runCatching { ReminderAlarms(store).sync() }
                }
                store.upsertPlanDirect(updatedPlan)
                obj(
                    "updated" to true,
                    "plan" to updatedPlan.toJson(),
                    "message" to "已更新计划「${updatedPlan.title}」"
                )
            }
            "complete", "done", "checkin", "check_in" -> {
                val target = findPlan() ?: error("未找到匹配的计划，请先用 list 确认计划名称或 ID")
                val targetDay = rawArgs.s("targetDate").trim().takeIf(String::isNotBlank)?.let { java.time.LocalDate.parse(it) } ?: today
                val evidence = rawArgs.s("evidence").trim()
                if (PlanEngine.isCompletedForDate(target, targetDay)) {
                    obj(
                        "completed" to true,
                        "alreadyCompleted" to true,
                        "planId" to target.id,
                        "title" to target.title,
                        "delta" to 0,
                        "starlightPoints" to ws.points,
                        "rank" to resolveStarlightRank(ws.points).first.title,
                        "message" to "「${target.title}」本周期已完成，无需重复打卡"
                    )
                } else {
                    val res = store.toggleOrAdvancePlanDirect(target.id, targetDay, evidenceNote = evidence)
                    obj(
                        "completed" to true,
                        "planId" to target.id,
                        "title" to target.title,
                        "delta" to res.delta,
                        "starlightPoints" to res.workspace.points,
                        "rank" to resolveStarlightRank(res.workspace.points).first.title,
                        "message" to res.message
                    )
                }
            }
            "toggle", "uncomplete", "revoke", "undo_complete" -> {
                val target = findPlan() ?: error("未找到匹配的计划，请先用 list 确认计划名称或 ID")
                val targetDay = rawArgs.s("targetDate").trim().takeIf(String::isNotBlank)?.let { java.time.LocalDate.parse(it) } ?: today
                val evidence = rawArgs.s("evidence").trim()
                val res = store.toggleOrAdvancePlanDirect(target.id, targetDay, evidenceNote = evidence)
                obj(
                    "toggled" to true,
                    "planId" to target.id,
                    "title" to target.title,
                    "delta" to res.delta,
                    "starlightPoints" to res.workspace.points,
                    "rank" to resolveStarlightRank(res.workspace.points).first.title,
                    "message" to res.message
                )
            }
            "makeup" -> {
                val target = findPlan() ?: error("未找到匹配的计划")
                val pk = rawArgs.s("targetDate").trim().ifBlank { target.failedPeriods.lastOrNull().orEmpty() }
                require(pk.isNotBlank()) { "该计划没有待补记的逾期记录" }
                val res = store.makeupFailedPlanDirect(target.id, pk)
                obj(
                    "madeUp" to true,
                    "planId" to target.id,
                    "periodKey" to pk,
                    "delta" to res.delta,
                    "starlightPoints" to res.workspace.points,
                    "message" to res.message
                )
            }
            "fail", "miss", "give_up" -> {
                val target = findPlan() ?: error("未找到匹配的计划")
                val targetDay = rawArgs.s("targetDate").trim().takeIf(String::isNotBlank)?.let { java.time.LocalDate.parse(it) } ?: today
                val res = store.markPlanFailedDirect(target.id, targetDay, evidenceNote = rawArgs.s("evidence").trim())
                obj(
                    "failed" to true,
                    "planId" to target.id,
                    "title" to target.title,
                    "delta" to res.delta,
                    "starlightPoints" to res.workspace.points,
                    "message" to res.message
                )
            }
            "freeze", "vacation", "leave" -> {
                val untilRaw = rawArgs.s("untilDate").trim()
                if (untilRaw.isNotBlank()) java.time.LocalDate.parse(untilRaw)
                val target = findPlan()
                val fromStr = if (untilRaw.isBlank()) "" else today.toString()
                if (target != null) {
                    store.setPlanFrozenUntilDirect(target.id, fromStr, untilRaw)
                    obj(
                        "frozen" to untilRaw.isNotBlank(),
                        "planId" to target.id,
                        "title" to target.title,
                        "untilDate" to untilRaw,
                        "message" to if (untilRaw.isNotBlank()) "已为「${target.title}」请假冻结至 $untilRaw（期间免扣分、保连胜）"
                        else "已恢复计划「${target.title}」正常打卡"
                    )
                } else {
                    store.setGlobalVacationUntilDirect(fromStr, untilRaw)
                    obj(
                        "globalVacation" to untilRaw.isNotBlank(),
                        "untilDate" to untilRaw,
                        "message" to if (untilRaw.isNotBlank()) "已开启全局休假模式至 $untilRaw（期间所有计划免扣分、保连胜）"
                        else "已结束全局休假模式"
                    )
                }
            }
            "excuse", "refund_leave" -> {
                val target = findPlan() ?: error("未找到匹配的计划")
                val pk = rawArgs.s("targetDate").trim().ifBlank { target.failedPeriods.lastOrNull().orEmpty() }
                require(pk.isNotBlank()) { "该计划没有待处理的逾期记录" }
                val res = store.excuseFailedPlanDirect(target.id, pk)
                obj(
                    "excused" to true,
                    "planId" to target.id,
                    "periodKey" to pk,
                    "delta" to res.delta,
                    "starlightPoints" to res.workspace.points,
                    "message" to res.message
                )
            }
            "delete", "remove" -> {
                val target = findPlan() ?: error("未找到要删除的计划")
                val (_, remId) = store.deletePlanDirect(target.id)
                if (remId.isNotBlank()) store.deletePlanReminderIfExists(remId)
                val updated = store.planWorkspace()
                obj(
                    "deleted" to true,
                    "planId" to target.id,
                    "title" to target.title,
                    "starlightPoints" to updated.points,
                    "message" to "已删除计划「${target.title}」"
                )
            }
            "create_reward" -> {
                val title = rawArgs.s("title").trim()
                val cost = rawArgs.optInt("costPoints", 0)
                require(title.isNotBlank() && cost > 0) { "请提供心愿名称（title）与正数所需星辉（costPoints）" }
                val reward = store.addStarlightRewardDirect(title, cost, rawArgs.s("note").trim())
                val updated = store.planWorkspace()
                obj(
                    "createdReward" to true,
                    "reward" to reward.toJson(),
                    "starlightPoints" to updated.points,
                    "message" to "已添加星辉心愿「$title」（需 $cost 星辉）"
                )
            }
            "redeem_reward" -> {
                val rid = rawArgs.s("rewardId").trim()
                val query = rawArgs.s("title").trim()
                val target = ws.rewards.firstOrNull { rid.isNotBlank() && it.id == rid }
                    ?: ws.rewards.firstOrNull { query.isNotBlank() && it.title.contains(query, ignoreCase = true) }
                    ?: error("未找到对应的星辉心愿")
                val res = store.redeemStarlightRewardDirect(target.id)
                obj("redeemed" to true, "title" to target.title, "delta" to res.delta, "starlightPoints" to res.workspace.points, "message" to res.message)
            }
            "delete_reward" -> {
                val rid = rawArgs.s("rewardId").trim()
                val query = rawArgs.s("title").trim()
                val target = ws.rewards.firstOrNull { rid.isNotBlank() && it.id == rid }
                    ?: ws.rewards.firstOrNull { query.isNotBlank() && it.title.contains(query, ignoreCase = true) }
                    ?: error("未找到要删除的星辉心愿")
                store.deleteStarlightRewardDirect(target.id)
                obj(
                    "deletedReward" to true,
                    "rewardId" to target.id,
                    "title" to target.title,
                    "message" to "已删除星辉心愿「${target.title}」"
                )
            }
            "stats" -> {
                val stats30 = store.queryPlanCompletionStats(today.minusDays(29), today)
                val stats7 = store.queryPlanCompletionStats(today.minusDays(6), today)
                obj(
                    "starlightPoints" to ws.points,
                    "last7Days" to obj(
                        "completed" to stats7.completedCount,
                        "failed" to stats7.failedCount,
                        "excused" to stats7.excusedCount,
                        "completionRatePct" to (stats7.completionRate * 100f).toInt(),
                        "netStarlightDelta" to stats7.netStarlightDelta
                    ),
                    "last30Days" to obj(
                        "completed" to stats30.completedCount,
                        "failed" to stats30.failedCount,
                        "excused" to stats30.excusedCount,
                        "autoChecked" to stats30.autoCheckedCount,
                        "completionRatePct" to (stats30.completionRate * 100f).toInt(),
                        "netStarlightDelta" to stats30.netStarlightDelta
                    )
                )
            }
            else -> {
                val (rank, _) = resolveStarlightRank(ws.points)
                val stats30 = store.queryPlanCompletionStats(today.minusDays(29), today)
                obj(
                    "starlightPoints" to ws.points,
                    "rank" to rank.title,
                    "monthlyGraceAvailable" to ws.hasMonthlyGraceAvailable(today),
                    "vacationUntilDate" to ws.vacationUntilDate,
                    "completionRate30dPct" to (stats30.completionRate * 100f).toInt(),
                    "plans" to JSONArray(ws.plans.filterNot { it.archived }.map { p ->
                        p.toJson()
                            .put("doneToday", PlanEngine.isCompletedForDate(p, today))
                            .put("failedToday", PlanEngine.isFailedForDate(p, today))
                            .put("frozenToday", p.isFrozenOn(today))
                            .put("streak", PlanEngine.currentStreak(p, today))
                    }),
                    "rewards" to JSONArray(ws.rewards.map { it.toJson() }),
                    "recentLedger" to JSONArray(ws.ledger.take(15).map { it.toJson() })
                )
            }
        }
    }

    /**
     * 执行「周期账单与月度支出预算」完整读写操作，让 AI 与界面共享同等操作权限。
     */
    internal fun executeRecurringTool(actions: Actions, rawArgs: JSONObject): JSONObject {
        val store = actions.store
        val mode = rawArgs.s("mode", "list").trim().lowercase()
        val rules = store.recurringRules()

        fun resolveExpenseMetricId(ref: String): String {
            val clean = ref.trim()
            val metrics = store.metrics()
            if (clean.isNotBlank()) {
                metrics.firstOrNull { it.s("id") == clean }?.let { return it.s("id") }
                metrics.firstOrNull { it.s("title").equals(clean, ignoreCase = true) }?.let { return it.s("id") }
                metrics.firstOrNull { it.s("title").contains(clean, ignoreCase = true) }?.let { return it.s("id") }
            }
            return metrics.firstOrNull {
                runCatching { JSONObject(it.s("config", "{}")).s("role") == "expense" }.getOrDefault(false)
            }?.s("id").orEmpty()
        }

        return when (mode) {
            "set_budget" -> {
                val amount = rawArgs.s("budgetCny").trim().toBigDecimalOrNull()
                require(amount != null && amount.signum() > 0) { "请提供大于 0 的月度支出预算金额（budgetCny）" }
                store.saveMonthlyBudgetDirect(amount)
                obj(
                    "savedBudget" to true,
                    "monthlyBudgetCny" to amount.stripTrailingZeros().toPlainString(),
                    "message" to "已设置月度支出预算为 ${amount.stripTrailingZeros().toPlainString()} 元"
                )
            }
            "clear_budget" -> {
                store.saveMonthlyBudgetDirect(null)
                obj("clearedBudget" to true, "message" to "已清除月度支出预算")
            }
            "save_rule", "create", "update" -> {
                val rid = rawArgs.s("ruleId").trim()
                val existing = rules.firstOrNull { rid.isNotBlank() && it.id == rid }
                    ?: rawArgs.s("title").trim().takeIf(String::isNotBlank)?.let { q ->
                        rules.firstOrNull { it.title.equals(q, ignoreCase = true) }
                    }
                val title = rawArgs.s("title").trim().ifBlank { existing?.title.orEmpty() }
                val amountStr = rawArgs.s("amount").trim().ifBlank { existing?.amount.orEmpty() }
                require(title.isNotBlank()) { "请提供周期账单名称（title）" }
                require(amountStr.toBigDecimalOrNull()?.let { it.signum() > 0 } == true) { "请提供大于 0 的金额（amount）" }
                val metricId = resolveExpenseMetricId(rawArgs.s("metricId").ifBlank { existing?.metricId.orEmpty() })
                require(metricId.isNotBlank()) { "请指定或先创建一个支出指标（metricId）" }
                val day = rawArgs.optInt("dayOfMonth", existing?.dayOfMonth ?: 1).coerceIn(1, 31)
                val account = if (rawArgs.has("account")) rawArgs.s("account").trim() else existing?.account.orEmpty()
                val autoPost = if (rawArgs.has("autoPost")) rawArgs.optBoolean("autoPost", true) else (existing?.autoPost ?: true)
                val enabled = if (rawArgs.has("enabled")) rawArgs.optBoolean("enabled", true) else (existing?.enabled ?: true)
                val saved = RecurringRule(
                    id = existing?.id ?: uid(),
                    title = title,
                    metricId = metricId,
                    amount = amountStr,
                    dayOfMonth = day,
                    account = account,
                    autoPost = autoPost,
                    enabled = enabled,
                    lastPostedMonth = existing?.lastPostedMonth.orEmpty()
                )
                val next = rules.filterNot { it.id == saved.id } + saved
                store.saveRecurringRulesDirect(next)
                obj("savedRule" to true, "rule" to saved.toJson(), "message" to "已保存周期账单「$title」（每月 $day 日 · $amountStr 元）")
            }
            "delete_rule", "delete" -> {
                val rid = rawArgs.s("ruleId").trim()
                val query = rawArgs.s("title").trim()
                val target = rules.firstOrNull { rid.isNotBlank() && it.id == rid }
                    ?: rules.firstOrNull { query.isNotBlank() && it.title.contains(query, ignoreCase = true) }
                    ?: error("未找到要删除的周期账单")
                store.saveRecurringRulesDirect(rules.filterNot { it.id == target.id })
                obj(
                    "deletedRule" to true,
                    "ruleId" to target.id,
                    "title" to target.title,
                    "message" to "已删除周期账单「${target.title}」"
                )
            }
            else -> obj(
                "monthlyBudgetCny" to store.monthlyBudgetCny()?.stripTrailingZeros()?.toPlainString(),
                "rules" to JSONArray(rules.map { it.toJson() })
            )
        }
    }

    /**
     * 规范化 commit_plan 的步骤数组：补全缺失的 stepId，归并计划/周期账单常见别名动作，确保结构整洁。
     */
    internal fun normalizeCommitPlan(rawArgs: JSONObject): JSONObject {
        val plan = rawArgs.copyJson()
        val steps = plan.optJSONArray("steps") ?: JSONArray()
        for (i in 0 until steps.length()) {
            val st = steps.optJSONObject(i) ?: continue
            if (st.s("stepId").isBlank()) st.put("stepId", "s${i + 1}")
            val rawStepArgs = st.optJSONObject("args") ?: JSONObject()
            val (canonicalAction, canonicalArgs) = normalizeCommitActionAndArgs(st.s("actionId"), rawStepArgs)
            st.put("actionId", canonicalAction)
            st.put("args", canonicalArgs)
        }
        if (plan.s("title").isBlank()) plan.put("title", "执行操作")
        if (!plan.has("summarize")) plan.put("summarize", plan.s("reply").isBlank())
        return plan
    }
}
