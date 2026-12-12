package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.*

class CapabilityMissing(val action:String):IllegalStateException("需要扩展操作能力")

/**
 * 纯函数：将模型可能输出到 commit_plan 中的计划/周期账单别名动作统一归一化为标准 actionId 与 args。
 */
internal fun normalizeCommitActionAndArgs(action: String, args: JSONObject): Pair<String, JSONObject> {
    val cleanAction = action.trim()
    val out = args.copyJson()
    val lower = cleanAction.lowercase()
    val planModeByAlias = mapOf(
        "plan.complete" to "complete",
        "plan.done" to "complete",
        "plan.checkin" to "complete",
        "plan.check_in" to "complete",
        "plan.toggle" to "toggle",
        "plan.uncomplete" to "uncomplete",
        "plan.revoke" to "revoke",
        "plan.create" to "create",
        "plan.add" to "create",
        "plan.update" to "update",
        "plan.edit" to "update",
        "plan.fail" to "fail",
        "plan.miss" to "fail",
        "plan.makeup" to "makeup",
        "plan.freeze" to "freeze",
        "plan.vacation" to "freeze",
        "plan.leave" to "freeze",
        "plan.excuse" to "excuse",
        "plan.refund_leave" to "excuse",
        "plan.delete" to "delete",
        "plan.remove" to "delete",
        "plan.createreward" to "create_reward",
        "plan.create_reward" to "create_reward",
        "plan.redeem" to "redeem_reward",
        "plan.redeemreward" to "redeem_reward",
        "plan.redeem_reward" to "redeem_reward",
        "plan.deletereward" to "delete_reward",
        "plan.delete_reward" to "delete_reward",
        "plan.list" to "list",
        "plan.stats" to "stats"
    )
    if (lower in setOf("plan.manage", "manage_plans", "atlas.manageplans", "plans.manage") || lower in planModeByAlias) {
        planModeByAlias[lower]?.let { inferredMode ->
            if (out.s("mode").isBlank()) out.put("mode", inferredMode)
        }
        return "plan.manage" to out
    }
    val recurringModeByAlias = mapOf(
        "budget.set" to "set_budget",
        "finance.setbudget" to "set_budget",
        "recurring.setbudget" to "set_budget",
        "recurring.set_budget" to "set_budget",
        "budget.clear" to "clear_budget",
        "finance.clearbudget" to "clear_budget",
        "recurring.clearbudget" to "clear_budget",
        "recurring.clear_budget" to "clear_budget",
        "recurring.save" to "save_rule",
        "recurring.create" to "save_rule",
        "recurring.update" to "save_rule",
        "recurring.save_rule" to "save_rule",
        "recurring.delete" to "delete_rule",
        "recurring.remove" to "delete_rule",
        "recurring.delete_rule" to "delete_rule",
        "recurring.list" to "list"
    )
    if (lower in setOf("recurring.manage", "manage_recurring", "atlas.managerecurring") || lower in recurringModeByAlias) {
        recurringModeByAlias[lower]?.let { inferredMode ->
            if (out.s("mode").isBlank()) out.put("mode", inferredMode)
        }
        if (out.s("mode").equals("set_budget", ignoreCase = true) && out.s("budgetCny").isBlank()) {
            val fallback = out.s("amount").ifBlank { out.s("budget") }.ifBlank { out.s("value") }.trim()
            if (fallback.isNotBlank()) out.put("budgetCny", fallback)
        }
        return "recurring.manage" to out
    }
    return cleanAction to out
}

class Actions(val store:AtlasStore) {
    val catalog=linkedMapOf(
        "atlas.writeFile" to "在应用中创建或修改文件 args id?,name?,mimeType?,encoding?(UTF8/BASE64),content?,queries?:[{key,actionId,args,days?}]",
        EXPLORE_DATA to "组合筛选、按日期或字段分组并对照多项记录。args from?,to?,days?,period?,groupField?,series:[{key,metricId,method?,valueField?,groupField?,unit?,where?}],excludeDates?,excludeDays?,compare?,offset?,limit?",
        EXPLORE_SOURCES to "查看组合统计某个结果实际使用的记录。args query:原组合查询参数,cellId,offset?,limit?",
        "atlas.listFiles" to "查看应用里保存的文件",
        "atlas.readFile" to "读取文件文本或元数据 args id,offset?,limit?,template?。template=true 读取可编辑正文和原查询定义",
        "atlas.deleteFile" to "删除应用内的文件 args id，可撤销",
        "atlas.saveTheme" to "创建或调整主题 args id?,title?,config:{light?:{primary?,background?,surface?,text?,secondaryText?,gradient?,angle?,stops?:[{color:#HEX,position:0..1}]},dark?:同上},select?；2至5个色标，支持更新当前主题，使用 atlas.getTheme 查询",
        "atlas.getTheme" to "返回当前外观、主题配置和已保存主题",
        "atlas.setAppearance" to "应用外观 args themeId?,mode?(system/light/dark),compact?(boolean)",
        "atlas.resetTheme" to "恢复默认白色外观，可撤销",
        "atlas.deleteTheme" to "删除自定义主题 args id",
        "system.undo" to "撤销最近操作；单独执行",
        "system.redo" to "恢复最近撤销；单独执行",
        "atlas.createObject" to "创建工作空间、目录、项目、指标、仪表盘、页面；args type,title,parentId?,config?。指标 config={kind,unit,aggregate,aliases?:[常用说法],role?(income/expense/balance/accountChange/sleep),minimum?,maximum?,decimalPlaces?,fields:[{id,title,type,required,options?}],expression?}",
        "atlas.updateObject" to "修改或移动对象 args id,title?,parentId?,config?,addFields?,removeFieldIds?,updateFields?,aggregate?,decimalPlaces?,minimum?,maximum?,aliases?,components?,addComponents?,removeComponentIndex?,chart?,dateMode?,days?,from?,to?,historyMode?(recalculate/preserve),archived?；支持增量更新字段与视图组件",
        "atlas.relate" to "关联对象 args fromId,toId,kind",
        "atlas.createEvent" to "创建文字事件 args text,date?,occurredAt?,zone?,media?；把同一事件的独立记录链接在一起时，可用 groupOnly=true 创建内部联系，不另在时间轴显示文字记录",
        "atlas.editEvent" to "修改文字事件 args id,text,date?",
        "atlas.updateEventMedia" to "修改事件中指定图片的说明 args eventId,slotIndex,caption；按真实事件与图片槽位绑定，可撤销",
        "atlas.deleteEvent" to "删除事件记录 args id,scope?(noteOnly/wholeEvent)；可撤销",
        "atlas.copyObject" to "复制对象定义 args id,title?；不复制数据事实",
        "atlas.deleteObject" to "归档对象 args id，可撤销，保留底层记录事实",
        "atlas.deduplicateViews" to "整理并归档重复的看板或页面视图 args keyword?,keepId?,removeIds?:[id]；保留底层记录事实，可撤销",
        "atlas.record" to "新增记录 args metricId,value?(十进制字符串),unit?(原始数值的单位),date(YYYY-MM-DD),occurredAt?,fields?,eventId?,startAt?,endAt?,zone?(IANA 时区),account?(关联账户名称或指标id),flow?(income/expense/refund),recordTitle?。时刻需带 Z 或 UTC 偏移；未知数值留空",
        "atlas.editRecord" to "修改记录 args id,metricId?(改到新指标/纠正收支类型),value?,date?,fields?,startAt?,endAt?,zone?,clearTime?,recordTitle?,account?(关联/切换账户或空串清除),flow?；时长与区间必须一致",
        "atlas.deleteRecord" to "软删除记录 args id；可撤销",
        "atlas.restoreRecord" to "恢复记录 args id",
        "atlas.setPreference" to "保存日常默认偏好 args key,value,label?（如 finance.default_account=\"微信\"）",
        "atlas.deletePreference" to "删除已保存偏好 args key",
        "atlas.setQuickRecord" to "管理首页快捷记录栏 args enabled?(boolean),selectedIds?:[id],addIds?:[id],removeIds?:[id],clear?(boolean),resetRecommended?(boolean)；可撤销",
        "atlas.setActivityDefinition" to "设置或更新多维活动记录方式 args activity,definition?:{activity,dimensions:[{role,label,metricId,metricTitle,unit}]},addDimensions?:[...],removeRoles?:[...]",
        "atlas.deleteActivityDefinition" to "删除多维活动记录定义 args activity；可撤销",
        "atlas.searchObjects" to "按名称发现对象和指标 args keyword,type?,offset?，返回至多100个真实对象",
        "atlas.query" to "查询记录 args metricId?,from?,to?,order?,keyword?,id?,includeNotes?,offset?,limit? 每页最多100条",
        "atlas.chart" to "生成图表 args metricId,from,to,chart?(line/bar/heatmap)；返回实际日统计点",
        "atlas.analyze" to "在对话中分析真实记录 args metricId?,metricIds?,objectId?(已有分析视图),fieldId?,from?,to?,chart?,decimals?,mode?(overview/time/finance/activity)",
        "atlas.aggregate" to "精确统计 args metricId,from,to,method?；SUM MEAN WEIGHTED_MEAN LAST_SNAPSHOT UNION_DURATION MEDIAN MIN MAX COUNT",
        "atlas.createView" to "创建声明式页面 args title,parentId?,pinned?,first?,components:[{component:form/history/chart/summary/text/navigation,metricId?,metricIds?,assetGroupId?,centerMetricId?,chart?,text?,objectId?}]",
        "atlas.report" to "创建报告页面 args title,metrics:[metricId],from,to",
        "atlas.layout" to "固定或调整分析页看板布局顺序 args objectId,position?,first?,last?,swapWithObjectId?,hidden?；隐藏不删除数据",
        "atlas.setChartType" to "修改分析图表类型 args objectId,chart(line/bar/heatmap/ring/pie),componentIndex?",
        "atlas.setWorkflowStatus" to "启停工作流 args id,enabled",
        "atlas.deleteWorkflow" to "删除工作流 args id，可撤销",
        "atlas.setAssetGroup" to "创建或更新显式资产组合（如总资产）args id?,title?,unit?,parentId?,memberMetricIds:[id],carrierMetricId?",
        "atlas.linkAccountLedger" to "关联账户实测余额指标与账户流水指标 args snapshotMetricId,ledgerMetricId",
        "atlas.workflow" to "创建或升级版本化工作流 args id?,title,spec={triggerMetricId,condition?:表达式,steps:[{actionId,args}]}，steps 内可引用 {\"\$ref\":\"record.date\"}、record.value、record.eventId 等变量；保存记录时执行一次",
        "time.occupied" to "多指标实际占用时长，重叠只算一次 args recordIds 或 metricIds,from,to；仅有时长的记录单列",
        "time.start" to "开始计时 args metricId（ALLOCATION）, reminderMinutes?（有效计时达到多少分钟时提醒；0 为不提醒）",
        "time.pause" to "暂停 args timerId",
        "time.resume" to "恢复 args timerId",
        "time.stop" to "结束计时并保存有起止时间的分段记录 args timerId",
        "reminder.save" to "设置单次或每日提醒 args id?, title, date (YYYY-MM-DD), time (HH:mm), daily?, zone?；计划须核对后保存",
        "reminder.list" to "查看当前提醒",
        "reminder.toggle" to "开启或关闭已有提醒 args id, enabled",
        "reminder.delete" to "删除已有提醒 args id；需要确认",
        "plan.manage" to "管理计划模式与星辉积分 args mode(list/stats/create/update/complete/toggle/fail/makeup/freeze/excuse/delete/create_reward/redeem_reward/delete_reward), planId?, title?, newTitle?, kind?, targetDate?, weeklyTarget?, rewardPoints?, penaltyPoints?, criteria?, evidence?, reminderTime?, untilDate?, costPoints?, rewardId?",
        "recurring.manage" to "管理周期账单与月度支出预算 args mode(list/set_budget/clear_budget/save_rule/delete_rule), budgetCny?, ruleId?, title?, metricId?, amount?, dayOfMonth?, account?, autoPost?, enabled?",
        "finance.cashflow" to "查询收支和净现金流 args from,to,metricIds?；排除转账，列出缺失金额",
        "finance.dailySpending" to "每日支出趋势 args from,to；未记录或金额缺失的日期留空",
        "finance.spendingShare" to "支出占比 args from,to,metricIds；缺失金额或总额不大于零时不给比例",
        "finance.recentTransferAudit" to "核对最近保存的转账是否排除于收支",
        "finance.balance" to "查询账户余额 args accountMetricId 或 account,asOf?；依据账户实测与关联流水，使用应用内同一读数",
        "finance.overview" to "查询系统自动汇总的真实总资产与全部具体资金账户余额构成明细 args asOf?",
        "finance.transfer" to "转账 args fromMetricId,toMetricId,amount,date,occurredAt?,zone?；同币种两条关联变化，净额0；仅明确实时转（如现在/具体时刻）传occurredAt",
        "atlas.capabilities" to "列出宿主及动态能力",
        "atlas.navigate" to "导航 args page(workspace/spaces/history/analytics/settings),objectId?",
        "atlas.correlation" to "按日对齐两个指标 args xMetricId,yMetricId,from,to，缺失不补0，至少3对样本"
    )
    private fun inferFinanceRoleForMetricCreation(
        title: String,
        config: JSONObject,
        rawInput: String = "",
        preferredFlow: String = ""
    ): String? {
        if (config.s("role").isNotBlank()) return null
        if (config.s("kind") != "CHANGE" || Units.currency(config.s("unit")) != "CNY") return null
        val cleanTitle = java.text.Normalizer.normalize(title, java.text.Normalizer.Form.NFKC).trim()
        if (cleanTitle.isBlank()) return null
        // 避免误改统计比率/目标/预算/计次或账户自身变化
        val excluded = Regex("次数|人数|天数|笔数|单数|比例|占比|率|均值|平均|目标|预期|预算|差额|排名|账户|流水|余额")
        if (excluded.containsMatchIn(cleanTitle)) return null
        when (preferredFlow.trim().lowercase()) {
            "income" -> return "income"
            "expense", "refund" -> return "expense"
        }
        val toIncome = Regex("(?:不是|错记成|记成了|误记成|不要记成).{0,6}支出|其实是.{0,10}(?:收入|工资|奖金|报销|进账|收款)|改(?:记|成|入|进|为).{0,4}收入|(?:转为|算作)收入|(?:发|收到|领|赚|进账).{0,6}(?:奖金|工资|薪水|分红|补贴|津贴|报销|收入)")
        val toExpense = Regex("(?:不是|错记成|记成了|误记成|不要记成).{0,6}收入|其实是.{0,10}(?:支出|消费|花费)|改(?:记|成|入|进|为).{0,4}支出|(?:转为|算作)支出")
        val incomeName = Regex("^(?:.*(?:工资|奖金|薪资|分红|补贴|津贴|报销款?|兼职|副业|利息|进账|收款)|(?:个人|日常|其他|额外|工资|奖金|理财|房租|投资)?收入)$")
        val expenseName = Regex("^(?:.*(?:支出|消费|花销|花费))$")
        return when {
            incomeName.matches(cleanTitle) -> "income"
            toIncome.containsMatchIn(rawInput) && !toExpense.containsMatchIn(rawInput) && !cleanTitle.contains("支出") -> "income"
            expenseName.matches(cleanTitle) -> "expense"
            toExpense.containsMatchIn(rawInput) && !toIncome.containsMatchIn(rawInput) && !cleanTitle.contains("收入") -> "expense"
            else -> null
        }
    }

    private fun validateUi(components:JSONArray) {
        require(components.length() in 1..50)
        components.objects().forEach{c->
            require(c.s("component") in setOf("form","history","chart","summary","text","navigation","live_query")){"界面组件未注册"}
            if (c.s("component") == "live_query") {
                val req = c.optJSONObject("request")
                require(req != null && req.s("action") in LiveReadActions.ids && req.optJSONObject("args") != null) { "洞察查询未注册" }
            }
            if(c.s("component") in setOf("form","history","chart","summary")) {
                val hasMetric = c.s("metricId").isNotEmpty() || c.s("metricKey").isNotEmpty() ||
                    (c.optJSONArray("metricIds")?.length() ?: 0) > 0 || (c.optJSONArray("metricKeys")?.length() ?: 0) > 0 ||
                    c.s("component") == "chart" && c.s("assetGroupId").isNotBlank()
                require(hasMetric){ "组件缺少指标引用" }
            }
            if(c.s("component")=="chart") require(c.s("chart","line") in setOf("line","bar","heatmap","ring","pie"))
        }
    }
    internal fun validateProposedPlan(plan: JSONObject) {
        if (plan.s("requestId").isNotBlank() && store.one("atlas_operations", plan.s("requestId")) != null) return
        val steps = plan.getJSONArray("steps")
        require(steps.length() in 1..60) { "操作步骤应为 1 至 60 项" }
        val previous = mutableSetOf<String>()
        fun requireReference(value: Any, table: String, label: String): JSONObject? {
            if (value is JSONObject) {
                val reference = value.s("\$ref")
                require(reference.isNotBlank() && reference.substringBefore('.') in previous) { "$label 引用无效" }
                return null
            } else {
                val row = store.one(table, value.toString())
                require(row != null && row.optInt("deleted") == 0 && row.optInt("archived") == 0) { "$label 不存在，请查找实际对象" }
                if (label == "指标") require(row.s("type") == "METRIC") { "请选择实际指标" }
                return row
            }
        }
        for (step in steps.objects()) {
            val rawAction = step.getString("actionId")
            val rawArgs = step.optJSONObject("args") ?: JSONObject()
            val (action, args) = normalizeCommitActionAndArgs(rawAction, rawArgs)
            if (action != rawAction) step.put("actionId", action)
            step.put("args", args)
            step.remove("planPreview")
            step.remove("recurringPreview")
            val id = step.s("stepId")
            require(id.isNotBlank() && id !in previous) { "步骤需要唯一编号（stepId）" }
            require(action in catalog || action in ExternalActions.ids) {
                "不支持的操作类型：$action，请仅使用已注册的 actionId"
            }
            when (action) {
                "atlas.createObject" -> {
                    val type = args.getString("type")
                    val title = args.getString("title").trim()
                    require(type in objectTypes && title.isNotBlank()) { "请选择对象类型并填写名称" }
                    if (!args.isNull("parentId") && args.s("parentId").isNotBlank()) {
                        requireReference(args.get("parentId"), "atlas_objects", "上级对象")
                    }
                    if (type == "VIEW") {
                        require(args.optJSONObject("config")?.s("component") in setOf("schema", "chart", "report")) {
                            "页面要有可用内容，请使用 atlas.createView 或 atlas.report"
                        }
                    }
                    if (type == "METRIC") {
                        val cfg = args.getJSONObject("config")
                        val stepRef = "\$ref"
                        val linkedFlow = steps.objects().firstNotNullOfOrNull { downstream ->
                            val dAct = downstream.s("actionId")
                            val dArgs = downstream.optJSONObject("args") ?: return@firstNotNullOfOrNull null
                            val pointsHere = dArgs.optJSONObject("metricId")?.s(stepRef)?.substringBefore('.') == id
                            if (dAct in setOf("atlas.record", "atlas.editRecord") && pointsHere) {
                                dArgs.s("flow").ifBlank { dArgs.optJSONObject("fields")?.s("flow").orEmpty() }.takeIf(String::isNotBlank)
                            } else null
                        }.orEmpty()
                        if (cfg.isNull("calculation")) {
                            inferFinanceRoleForMetricCreation(title, cfg, plan.s("rawInput"), linkedFlow)?.let { inferred ->
                                cfg.put("role", inferred)
                            }
                        }
                        validateMetric(cfg)
                        if (args.optJSONObject("parentId") == null) {
                            val parent = args.s("parentId")
                            val existing = store.query(
                                "SELECT id FROM atlas_objects WHERE type='METRIC' AND archived=0 AND title=? AND COALESCE(parent_id,'')=? LIMIT 1",
                                arrayOf(title, parent)
                            )
                            require(args.optBoolean("reuseMetric") || existing.isEmpty()) { "已有指标「$title」，请使用它来保存记录" }
                        }
                    }
                }
                "atlas.createEvent" -> {
                    require(args.s("text").isNotBlank()) { "请填写事件内容" }
                    if (args.s("date").isBlank()) args.put("date", LocalDate.now().toString())
                    normalizePlanRecordTimes(args)
                }
                "atlas.editEvent" -> {
                    val event = requireReference(args.get("id"), "atlas_events", "事件")
                    require(event == null || event.s("source") == "text") { "请选择文字记录" }
                    require(args.s("text").isNotBlank()) { "请填写事件内容" }
                    args.s("date").takeIf(String::isNotBlank)?.let(LocalDate::parse)
                }
                "atlas.updateEventMedia" -> {
                    val event = requireReference(args.get("eventId"), "atlas_events", "事件")
                    require(event == null || event.optInt("deleted") == 0) { "事件已删除" }
                    val slotIndex = args.optInt("slotIndex", 0)
                    require(slotIndex in 1..50) { "图片序号无效" }
                    require(args.s("caption").trim().isNotBlank()) { "请填写图片说明" }
                }
                "atlas.deleteEvent" -> {
                    val event = requireReference(args.get("id"), "atlas_events", "事件")
                    val scope = args.s("scope", "noteOnly").ifBlank { "noteOnly" }
                    require(scope in setOf("noteOnly", "wholeEvent")) { "删除范围仅支持 noteOnly 或 wholeEvent" }
                    if (event != null && scope == "noteOnly" && event.s("source") != "text") {
                        val hasFacts = store.query("SELECT id FROM atlas_facts WHERE event_id=? AND deleted=0 LIMIT 1", arrayOf(event.s("id"))).isNotEmpty()
                        require(!hasFacts) { "请删除具体记录，或明确指定删除整组记录（scope=\"wholeEvent\"）" }
                    }
                }
                "atlas.record" -> {
                    var metric = requireReference(args.get("metricId"), "atlas_objects", "指标")
                        ?: PlanReview.metric(plan, args, emptyList())
                    var config = JSONObject(metric.s("config"))
                    if (isAbsoluteBalanceIntent(args, config, metric.s("title")) &&
                        (config.s("role") != "balance" || config.s("kind") != "SNAPSHOT")
                    ) {
                        val accRef = normalizeAccountBaseName(args.s("account").ifBlank { metric.s("title") })
                        require(accRef.isNotBlank() && config.s("role") in setOf("accountChange", "balance", "income", "expense", "")) {
                            "记录实测余额必须使用 role=\"balance\"、kind=\"SNAPSHOT\" 的余额指标"
                        }
                        args.remove("flow")
                        args.optJSONObject("fields")?.apply {
                            remove("_balanceSnapshot")
                            remove("_accountAutoLeg")
                            remove("_linkedCategoryRecordId")
                        }
                        val existingSnap = store.resolveAccount(accRef).snapshotMetric
                        if (existingSnap != null) {
                            args.put("metricId", existingSnap.s("id"))
                            metric = existingSnap
                            config = JSONObject(existingSnap.s("config", "{}"))
                        } else {
                            args.put("_redirectBalanceAccount", accRef)
                            config = obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT")
                        }
                    }
                    if (config.s("role") == "accountChange") {
                        require(args.s("flow").lowercase() !in setOf("snapshot", "balance")) {
                            "账户流水（accountChange）不能使用 snapshot/balance，请选用或新建 role=\"balance\" 的 SNAPSHOT 余额指标"
                        }
                    }
                    if (args.s("date").isBlank()) args.put("date", LocalDate.now().toString())
                    normalizePlanRecordTimes(args)
                    args.opt("eventId")?.takeUnless { it == JSONObject.NULL || it.toString().isBlank() }?.let {
                        requireReference(it, "atlas_events", "事件")
                    }
                    LocalDate.parse(args.getString("date"))
                    args.s("value").takeIf { it.isNotBlank() }?.let(::decimal)
                    require(args.isNull("fields") || args.optJSONObject("fields") != null) { "记录字段应按名称和数值提供" }
                    listOf("occurredAt", "startAt", "endAt").forEach { key ->
                        args.s(key).takeIf { it.isNotBlank() }?.let { rawTime ->
                            args.put(key, parseIsoInstant(rawTime).toString())
                        }
                    }
                    if (config.s("kind").isNotBlank()) {
                        val fields = args.optJSONObject("fields") ?: JSONObject()
                        if (args.s("startAt").isNotBlank() && args.s("endAt").isNotBlank() &&
                            args.s("value").isNotBlank() && isSleepMetric(metric.s("title"), config) &&
                            !args.optBoolean("allowDurationMismatch") && fields.s("_durationMode").isBlank()
                        ) {
                            val span = Units.convert(
                                secondsBetween(Instant.parse(args.s("startAt")), Instant.parse(args.s("endAt"))),
                                "s", config.s("unit")
                            )
                            val raw = decimal(args.s("value")).let { v ->
                                val u = args.s("unit").ifBlank { config.s("unit") }
                                Units.convert(v, u, config.s("unit"))
                            }
                            if (raw >= BigDecimal.ZERO && raw <= span && raw.compareTo(span) != 0) {
                                args.put("allowDurationMismatch", true)
                                fields.put("_durationMode", "net")
                                args.put("fields", fields)
                            }
                        }
                        validateFields(config, fields, args.optBoolean("allowIncomplete"))
                        recordValue(args, fields, config, metric.s("title"))
                    }
                }
                "atlas.editRecord", "atlas.deleteRecord", "atlas.restoreRecord" -> {
                    if (action == "atlas.restoreRecord") {
                        require(store.one("atlas_facts", args.getString("id")) != null) { "要恢复的记录不存在" }
                    } else {
                        requireReference(args.get("id"), "atlas_facts", "记录")
                    }
                    if (action == "atlas.editRecord") {
                        if(plan.optBoolean("ai")) {
                            if(args.s("value").isBlank()) args.remove("value")
                            args.optJSONObject("fields")?.let { fields ->
                                fields.keys().asSequence().filter{fields.isNull(it)}.toList().forEach(fields::remove)
                                if(fields.length()==0) args.remove("fields")
                            }
                        }
                        if (args.has("metricId") && !args.isNull("metricId")) {
                            requireReference(args.get("metricId"), "atlas_objects", "指标")
                        }
                        require(args.keys().asSequence().any { it in setOf("metricId", "value", "date", "fields", "occurredAt", "startAt", "endAt", "recordTitle", "account", "accountMetricId", "flow") && !args.isNull(it) } ||
                            args.optBoolean("clearTime") || (!plan.optBoolean("ai") && args.has("value"))) {
                            "请先问清楚要修改的内容"
                        }
                        require(args.isNull("fields") || args.optJSONObject("fields") != null) { "修改字段应按名称和数值提供" }
                        args.s("value").takeIf { it.isNotBlank() }?.let(::decimal)
                    }
                    val row = store.one("atlas_facts", args.s("id"))
                    if (row != null) {
                        if (action == "atlas.editRecord") {
                            normalizePlanEditTimes(args, row)
                        }
                        val previousReview = step.optJSONObject("review")
                        require(previousReview == null || previousReview.optLong("revision") == row.optLong("revision")) {
                            "记录已变化，请重新提交指令核对"
                        }
                        val targetMetricObj = if (action == "atlas.editRecord" && args.has("metricId") && !args.isNull("metricId")) {
                            val refOrId = args.get("metricId")
                            if (refOrId is JSONObject) PlanReview.metric(plan, args, emptyList())
                            else store.one("atlas_objects", refOrId.toString())
                        } else null
                        val metric = targetMetricObj ?: store.one("atlas_objects", row.s("metric_id"))
                        val config = JSONObject(metric?.s("config", "{}") ?: "{}")
                        val oldMetric = store.one("atlas_objects", row.s("metric_id"))
                        val oldConfig = JSONObject(oldMetric?.s("config", "{}") ?: "{}")
                        if (plan.optBoolean("ai")) {
                            val rawText = plan.s("rawInput")
                            val oldRole = oldConfig.s("role")
                            val newRole = config.s("role")
                            val toIncome = Regex("(?:不是|错记成|记成了|误记成|不要记成).{0,6}支出|其实是.{0,10}(?:收入|工资|奖金|报销|进账|收款)|改(?:记|成|入|进|为).{0,4}收入|(?:转为|算作)收入")
                            val toExpense = Regex("(?:不是|错记成|记成了|误记成|不要记成).{0,6}收入|其实是.{0,10}(?:支出|消费|花费)|改(?:记|成|入|进|为).{0,4}支出|(?:转为|算作)支出")
                            if (oldRole == "expense" && toIncome.containsMatchIn(rawText) && !toExpense.containsMatchIn(rawText) && newRole != "income") {
                                require(false) { "用户明确要把这笔支出改记为收入，请新建或选用 role=\"income\" 的收入指标并在 atlas.editRecord 传入新的 metricId，不要留在原支出指标或未设收入角色" }
                            }
                            if (oldRole == "income" && toExpense.containsMatchIn(rawText) && !toIncome.containsMatchIn(rawText) && newRole != "expense") {
                                require(false) { "用户明确要把这笔收入改记为支出，请新建或选用 role=\"expense\" 的支出指标并在 atlas.editRecord 传入新的 metricId，不要留在原收入指标或未设支出角色" }
                            }
                        }
                        val fields = JSONObject(row.s("fields_json"))
                        args.put("_expectedRevision", row.optLong("revision"))
                        val value = resolvedRecordValue(row.s("value").takeIf { it.isNotBlank() }?.let(::decimal), fields, oldConfig)
                        val proposedFields = fields.copyJson()
                        args.optJSONObject("fields")?.let { changes ->
                            changes.keys().forEach { key ->
                                if (!key.startsWith("_")) proposedFields.put(key, changes.get(key))
                                else if (key == "_durationMode") {
                                    val mode = changes.s(key)
                                    if (mode in setOf("net", "manual")) proposedFields.put(key, mode)
                                    else proposedFields.remove(key)
                                }
                            }
                        }
                        if (args.s("flow").isNotBlank() && proposedFields.s("flow") != "transfer") {
                            proposedFields.put("flow", args.s("flow"))
                        } else if (proposedFields.s("flow") != "transfer" && (targetMetricObj != null || oldConfig.s("role") != config.s("role"))) {
                            when (config.s("role")) {
                                "income" -> proposedFields.put("flow", "income")
                                "expense" -> if (oldConfig.s("role") != "expense" || proposedFields.s("flow") != "refund") {
                                    proposedFields.put("flow", "expense")
                                }
                            }
                        }
                        if (args.has("recordTitle")) proposedFields.put("_recordTitle", args.s("recordTitle"))
                        proposedFields.put("_unitVersion", config.optInt("unitVersion"))
                            .put("_schemaRevision", metric?.optLong("revision", 1) ?: 1)
                        val proposedValue = if (args.has("value")) {
                            val raw = args.s("value").takeIf { it.isNotBlank() }?.let(::decimal)
                            if (raw != null) {
                                val unit=config.s("unit")
                                normalizedValue(Units.convert(raw,args.s("unit").ifBlank{unit},unit),proposedFields,config)
                            } else null
                        } else if (targetMetricObj != null && value != null) {
                            val adjusted = if (oldConfig.s("role") in setOf("income", "expense") && config.s("role") in setOf("income", "expense")) value.abs() else value
                            normalizedValue(Units.convert(adjusted, oldConfig.s("unit").ifBlank { config.s("unit") }, config.s("unit")), proposedFields, config)
                        } else value
                        proposedValue?.let { validateMetricValue(config, it, metric?.s("title").orEmpty()) }
                        step.put("review", obj("title" to metric?.s("title"), "date" to row.s("local_date"),
                            "proposedValue" to proposedValue?.toPlainString(),
                            "value" to value?.toPlainString(), "unit" to config.s("unit"), "revision" to row.optLong("revision"),
                            "zone" to row.s("zone"), "startAt" to row.opt("start_at"), "endAt" to row.opt("end_at"),
                            "occurredAt" to row.opt("occurred_at"), "fields" to fields))
                    }
                }
                "finance.transfer" -> {
                    if (args.s("date").isBlank()) args.put("date", LocalDate.now().toString())
                    normalizePlanRecordTimes(args)
                    val fromId = args.opt("fromMetricId")?.takeIf { it != JSONObject.NULL && it.toString().isNotBlank() }
                    val toId = args.opt("toMetricId")?.takeIf { it != JSONObject.NULL && it.toString().isNotBlank() }
                    if (fromId != null) requireReference(fromId, "atlas_objects", "转出账户")
                    if (toId != null) requireReference(toId, "atlas_objects", "转入账户")
                    if (args.s("amount").isNotBlank()) require(decimal(args.getString("amount")) > BigDecimal.ZERO) { "转账金额必须大于 0" }
                    args.s("date").takeIf(String::isNotBlank)?.let(LocalDate::parse)
                    args.s("occurredAt").takeIf(String::isNotBlank)?.let { parseIsoInstant(it) }
                }
                "reminder.save" -> {
                    val previous = args.s("id").takeIf(String::isNotBlank)?.let { requireReference(it, "atlas_reminders", "提醒") }
                    val definition = reminderDefinition(args, previous, checkFuture = false)
                    args.put("date", definition.getString("local_date")).put("time", definition.getString("local_time"))
                    args.put("zone", definition.getString("zone"))
                }
                "reminder.toggle", "reminder.delete" -> requireReference(args.get("id"), "atlas_reminders", "提醒")
                "atlas.navigate" -> require(args.s("page") in setOf("workspace", "spaces", "history", "analytics", "settings", "reminders")) {
                    "请选择输入、时间轴、分析或我的"
                }
                "atlas.createView" -> {
                    val components = args.getJSONArray("components")
                    validateUi(components)
                    for (component in components.objects()) {
                        when (component.s("component")) {
                            "form", "history", "chart", "summary" -> {
                                if (component.has("metricId") && component.s("metricId").isNotBlank()) {
                                    requireReference(component.get("metricId"), "atlas_objects", "指标")
                                }
                                component.optJSONArray("metricIds")?.let { ids ->
                                    for (i in 0 until ids.length()) {
                                        val id = ids.getString(i)
                                        if (id.isNotBlank()) requireReference(id, "atlas_objects", "指标")
                                    }
                                }
                                if (component.has("centerMetricId") && component.s("centerMetricId").isNotBlank()) {
                                    requireReference(component.get("centerMetricId"), "atlas_objects", "指标")
                                }
                                val dateMode = component.s("dateMode")
                                if (dateMode.isNotBlank()) {
                                    require(dateMode in setOf("CURRENT", "AS_OF")) { "日期模式仅支持 CURRENT 或 AS_OF" }
                                }
                                component.s("date").takeIf(String::isNotBlank)?.let(LocalDate::parse)
                                component.s("from").takeIf(String::isNotBlank)?.let(LocalDate::parse)
                                component.s("to").takeIf(String::isNotBlank)?.let(LocalDate::parse)
                                listOf("days", "windowDays", "relativeDays").forEach { key ->
                                    if (component.has(key) && !component.isNull(key)) {
                                        require(component.optInt(key, -1) in 1..3660) { "滚动天数范围需在 1 到 3660 天之间" }
                                    }
                                }
                            }
                            "navigation" -> requireReference(component.get("objectId"), "atlas_objects", "跳转对象")
                        }
                    }
                }
                "atlas.setAppearance" -> {
                    val compact = args.opt("compact")
                    if (compact is Number && compact.toDouble() in setOf(0.0, 1.0)) args.put("compact", compact.toInt() == 1)
                }
                "atlas.setQuickRecord" -> {
                    require(
                        args.has("enabled") || args.has("selectedIds") || args.has("addIds") ||
                            args.has("removeIds") || args.optBoolean("clear") || args.optBoolean("resetRecommended")
                    ) { "请指定要调整的快捷记录状态或项目" }
                }
                "atlas.deduplicateViews" -> {
                    val hasTarget = args.s("keyword").trim().isNotBlank() ||
                        args.s("keepId").trim().isNotBlank() ||
                        (args.optJSONArray("removeIds")?.length() ?: 0) > 0
                    require(hasTarget) { "请指明要整理的看板名称或具体看板对象" }
                    args.s("keepId").takeIf(String::isNotBlank)?.let { kid ->
                        val row = requireReference(kid, "atlas_objects", "保留看板")
                        if (row != null) require(row.s("type") in setOf("VIEW", "DASHBOARD")) { "保留目标必须是看板或页面视图，不能是${typeName(row.s("type"))}" }
                    }
                    args.optJSONArray("removeIds")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val rid = arr.optString(i)
                            if (rid.isNotBlank()) {
                                val row = requireReference(rid, "atlas_objects", "整理看板")
                                if (row != null) require(row.s("type") in setOf("VIEW", "DASHBOARD")) { "仅允许整理看板或页面视图，不能对${typeName(row.s("type"))}「${row.s("title")}」执行看板去重" }
                            }
                        }
                    }
                }
                "atlas.updateObject" -> {
                    val idRef = args.opt("id") ?: error("请指定要更新的对象 ID")
                    requireReference(idRef, "atlas_objects", "对象")
                    if (!args.isNull("parentId") && args.s("parentId").isNotBlank()) {
                        requireReference(args.get("parentId"), "atlas_objects", "上级对象")
                    }
                }
                "atlas.deleteObject" -> {
                    val idRef = args.opt("id") ?: error("请指定要归档的对象 ID")
                    requireReference(idRef, "atlas_objects", "对象")
                }
                "atlas.setActivityDefinition" -> {
                    require(args.s("activity").isNotBlank()) { "请指定活动名称" }
                    val rawText = plan.s("rawInput")
                    val hasAutomationRule = Regex("每次.{0,24}(?:自动|都自动|都会自动|联动)|自动(?:记|写|追加|触发|扣除|更新)").containsMatchIn(rawText)
                    require(!plan.optBoolean("ai") || !hasAutomationRule || steps.objects().any { it.s("actionId") == "atlas.workflow" }) {
                        "用户要求的是自动触发联动规则，请改用 atlas.workflow 创建持久化工作流，不要替代为 atlas.setActivityDefinition 记录方式"
                    }
                }
                "atlas.deleteActivityDefinition" -> {
                    require(args.s("activity").isNotBlank()) { "请指定要删除的活动名称" }
                }
                "atlas.setPreference" -> {
                    require(args.s("key").isNotBlank() && args.s("value").isNotBlank()) { "请提供偏好键和值" }
                }
                "atlas.deletePreference" -> {
                    require(args.s("key").isNotBlank()) { "请提供偏好键" }
                }
                "finance.balance" -> {
                    val hasAccount = args.s("account").isNotBlank()
                    val ref = args.opt("accountMetricId") ?: args.opt("snapshotMetricId")
                    require(hasAccount || ref != null && ref != JSONObject.NULL && ref.toString().isNotBlank()) { "请指定要查询的账户" }
                    if (ref != null && ref != JSONObject.NULL && ref !is JSONObject && ref.toString().isNotBlank())
                        requireReference(ref, "atlas_objects", "指标")
                    args.s("asOf").takeIf(String::isNotBlank)?.let(LocalDate::parse)
                }
                "finance.overview" -> {
                    args.s("asOf").takeIf(String::isNotBlank)?.let(LocalDate::parse)
                }
                "atlas.workflow" -> {
                    require(args.s("title").isNotBlank()) { "请为工作流填写名称" }
                    val spec = args.optJSONObject("spec") ?: JSONObject()
                    val wfSteps = spec.optJSONArray("steps")?.objects().orEmpty()
                    require(wfSteps.size in 1..10) { "工作流需包含 1 至 10 个步骤" }
                    require(spec.has("triggerMetricId") && !spec.isNull("triggerMetricId")) { "请选择工作流触发指标" }
                    requireReference(spec.get("triggerMetricId"), "atlas_objects", "触发指标")
                    fun checkNotBalanceMetricRef(refVal: Any?) {
                        when (refVal) {
                            is JSONObject -> {
                                val stepId = refVal.s("\$ref").substringBefore('.')
                                val upStep = steps.objects().firstOrNull { it.s("stepId") == stepId && it.s("actionId") == "atlas.createObject" }
                                val upRole = upStep?.optJSONObject("args")?.optJSONObject("config")?.s("role").orEmpty()
                                require(upRole != "balance") { "不能对实测余额设置自动扣款或写入规则" }
                            }
                            else -> {
                                val metricId = refVal?.toString().orEmpty()
                                val targetConfig = metricId.takeIf(String::isNotBlank)?.let { store.one("atlas_objects", it) }
                                    ?.let { runCatching { JSONObject(it.s("config", "{}")) }.getOrNull() }
                                require(targetConfig?.s("role") != "balance") { "不能对实测余额设置自动扣款或写入规则" }
                            }
                        }
                    }
                    checkNotBalanceMetricRef(spec.opt("triggerMetricId"))
                    val allowedWfActions = setOf("atlas.createObject","atlas.updateObject","atlas.layout","atlas.relate","atlas.record","atlas.report")
                    wfSteps.forEach { wfStep ->
                        val wfAction = wfStep.s("actionId")
                        require(wfAction in allowedWfActions) { "工作流动作未获授权：$wfAction" }
                        val wfArgs = wfStep.optJSONObject("args") ?: JSONObject()
                        checkNotBalanceMetricRef(wfArgs.opt("metricId"))
                        require(wfArgs.s("flow").lowercase() !in setOf("snapshot", "balance")) {
                            "不能对实测余额设置自动扣款或写入规则"
                        }
                    }
                }
                "atlas.report" -> {
                    val metrics = args.getJSONArray("metrics")
                    require(metrics.length() in 1..50) { "请选已有指标生成报告" }
                    for (index in 0 until metrics.length()) requireReference(metrics.get(index), "atlas_objects", "指标")
                    require(LocalDate.parse(args.getString("from")) <= LocalDate.parse(args.getString("to"))) { "报告日期范围有误" }
                }
                "time.start" -> {
                    val hasMetric = args.s("metricId").isNotBlank() || args.opt("metricId") is JSONObject
                    if (hasMetric) {
                        val target = requireReference(args.get("metricId"), "atlas_objects", "指标")
                        if (target != null) {
                            require(JSONObject(target.s("config", "{}")).s("kind") == "ALLOCATION") { "请选择时长类指标开始计时" }
                        }
                    } else {
                        require(args.s("title").isNotBlank()) { "请说明要为哪项活动开始计时" }
                    }
                }
                "plan.manage" -> {
                    val mode = args.s("mode", "list").trim().lowercase()
                    val ws = store.planWorkspace(ledgerLimit = 1)
                    fun findExistingPlan(): AtlasPlan? {
                        val pid = args.s("planId").trim()
                        if (pid.isNotBlank()) ws.plans.firstOrNull { it.id == pid }?.let { return it }
                        val q = args.s("title").trim()
                        if (q.isBlank()) return null
                        return ws.plans.firstOrNull { !it.archived && it.title.equals(q, ignoreCase = true) }
                            ?: ws.plans.firstOrNull { !it.archived && it.title.contains(q, ignoreCase = true) }
                    }
                    fun findExistingReward(): StarlightReward? {
                        val rid = args.s("rewardId").trim()
                        val q = args.s("title").trim()
                        return ws.rewards.firstOrNull { rid.isNotBlank() && it.id == rid }
                            ?: ws.rewards.firstOrNull { q.isNotBlank() && it.title.contains(q, ignoreCase = true) }
                    }
                    when (mode) {
                        "create", "add" -> {
                            require(args.s("title").trim().isNotBlank()) { "请提供计划名称（title）" }
                            args.s("targetDate").trim().takeIf(String::isNotBlank)?.let(LocalDate::parse)
                        }
                        "complete", "done", "checkin", "check_in",
                        "toggle", "uncomplete", "revoke", "undo_complete",
                        "update", "edit",
                        "fail", "miss", "give_up",
                        "makeup", "excuse", "refund_leave",
                        "delete", "remove" -> {
                            val target = findExistingPlan()
                                ?: throw IllegalArgumentException("未找到匹配的计划，请提供有效的 planId 或 title")
                            if (mode in setOf("complete", "done", "checkin", "check_in", "toggle", "uncomplete", "revoke", "undo_complete", "update", "edit", "fail", "miss", "give_up")) {
                                args.s("targetDate").trim().takeIf(String::isNotBlank)?.let(LocalDate::parse)
                            }
                            step.put(
                                "planPreview",
                                obj(
                                    "title" to target.title,
                                    "kind" to target.kind.id,
                                    "rewardPoints" to target.rewardPoints,
                                    "penaltyPoints" to target.penaltyPoints
                                )
                            )
                        }
                        "freeze", "vacation", "leave" -> {
                            args.s("untilDate").trim().takeIf(String::isNotBlank)?.let(LocalDate::parse)
                            findExistingPlan()?.let { target ->
                                step.put("planPreview", obj("title" to target.title, "kind" to target.kind.id))
                            }
                        }
                        "create_reward" -> {
                            require(args.s("title").trim().isNotBlank() && args.optInt("costPoints", 0) > 0) {
                                "请提供心愿名称（title）与正数所需星辉（costPoints）"
                            }
                        }
                        "redeem_reward", "delete_reward" -> {
                            val reward = findExistingReward()
                                ?: throw IllegalArgumentException("未找到对应的星辉心愿")
                            step.put("planPreview", obj("title" to reward.title, "costPoints" to reward.costPoints))
                        }
                    }
                }
                "recurring.manage" -> {
                    val mode = args.s("mode", "list").trim().lowercase()
                    val rules = store.recurringRules()
                    when (mode) {
                        "set_budget" -> {
                            val amount = args.s("budgetCny").trim().toBigDecimalOrNull()
                            require(amount != null && amount.signum() > 0) { "请提供大于 0 的月度支出预算金额（budgetCny）" }
                        }
                        "save_rule", "create", "update" -> {
                            val rid = args.s("ruleId").trim()
                            val existing = rules.firstOrNull { rid.isNotBlank() && it.id == rid }
                                ?: args.s("title").trim().takeIf(String::isNotBlank)?.let { q ->
                                    rules.firstOrNull { it.title.equals(q, ignoreCase = true) }
                                }
                            val title = args.s("title").trim().ifBlank { existing?.title.orEmpty() }
                            val amountStr = args.s("amount").trim().ifBlank { existing?.amount.orEmpty() }
                            require(title.isNotBlank()) { "请提供周期账单名称（title）" }
                            require(amountStr.toBigDecimalOrNull()?.let { it.signum() > 0 } == true) { "请提供大于 0 的金额（amount）" }
                            step.put("recurringPreview", obj("title" to title, "amount" to amountStr, "dayOfMonth" to args.optInt("dayOfMonth", existing?.dayOfMonth ?: 1)))
                        }
                        "delete_rule", "delete" -> {
                            val rid = args.s("ruleId").trim()
                            val q = args.s("title").trim()
                            val target = rules.firstOrNull { rid.isNotBlank() && it.id == rid }
                                ?: rules.firstOrNull { q.isNotBlank() && it.title.contains(q, ignoreCase = true) }
                                ?: throw IllegalArgumentException("未找到要删除的周期账单")
                            step.put("recurringPreview", obj("title" to target.title, "amount" to target.amount, "dayOfMonth" to target.dayOfMonth))
                        }
                    }
                }
            }
            previous.add(id)
        }
    }

    fun execute(plan:JSONObject,confirmed:Boolean=false):JSONObject {
        val steps=plan.getJSONArray("steps");require(steps.length() in 1..60)
        if(!confirmed && (steps.objects().any{it.s("actionId")=="reminder.delete"} || steps.objects().count{it.s("actionId") in setOf("atlas.deleteRecord","atlas.deleteObject")}>10)) return obj("status" to "PREVIEW","plan" to plan.copyJson())
        val refs=linkedMapOf<String,JSONObject>();val request=plan.s("requestId").ifEmpty{uid()};require(request.length<=160)
        store.one("atlas_operations",request)?.let{return JSONObject(it.s("result"))}
        val hasExternal=steps.objects().any{it.s("actionId") in ExternalActions.ids}
        val atomic=plan.optBoolean("atomic",true)
        if(hasExternal)require(!atomic || steps.length()==1){"外部操作与本地多步操作请使用 atomic=false"}
        if(!atomic || hasExternal) {
            steps.objects().forEachIndexed{i,step->
                val id=step.s("stepId","s$i");require(id !in refs);val args=resolve(step.optJSONObject("args") ?: JSONObject(),refs,deferRecord=(step.s("actionId")=="atlas.workflow")) as JSONObject;val key="$request:$id"
                try {
                    val old=store.one("atlas_operations",key)
                    refs[id]=if(old!=null)JSONObject(old.s("result"))else {
                        val result=if(step.s("actionId") in ExternalActions.ids)ExternalActions(store).dispatch(step.s("actionId"),args)else null
                        store.transact(plan.s("title","执行操作"),key){result ?: dispatch(step.s("actionId"),args,plan.s("rawInput"))}
                    }
                }catch(e:Exception){return obj("status" to "PARTIAL","steps" to JSONObject(refs.mapValues{it.value}),"failedStep" to id,"message" to "已完成 ${refs.size} 项；${e.message}","retryPlan" to plan)}
            }
            return store.transact(plan.s("title","执行操作"),request){obj("status" to "DONE","steps" to JSONObject(refs.mapValues{it.value}),"message" to completionMessage(steps,refs))}
        }
        return store.transact(plan.s("title","执行操作"),request) {
            val batchRecordIds = mutableSetOf<String>()
            steps.objects().forEachIndexed { i, step ->
                val id = step.s("stepId", "s$i")
                require(id !in refs) { "重复步骤" }
                val actionId = step.getString("actionId")
                val args = resolve(step.optJSONObject("args") ?: JSONObject(), refs, deferRecord = (actionId == "atlas.workflow")) as JSONObject
                val idempotentPeer = settleBatchLinkedPeer(actionId, args, batchRecordIds)
                refs[id] = idempotentPeer ?: dispatch(actionId, args, plan.s("rawInput")).also {
                    if (actionId in setOf("atlas.editRecord", "atlas.deleteRecord", "atlas.restoreRecord")) {
                        batchRecordIds.add(args.s("id"))
                    }
                }
            }
            obj("status" to "DONE","steps" to JSONObject(refs.mapValues{it.value}),"message" to completionMessage(steps,refs))
        }
    }

    private fun settleBatchLinkedPeer(actionId: String, args: JSONObject, batchPrimaryIds: Set<String>): JSONObject? {
        if (actionId !in setOf("atlas.editRecord", "atlas.deleteRecord", "atlas.restoreRecord")) return null
        if (batchPrimaryIds.isEmpty()) return null
        val targetId = args.s("id").takeIf(String::isNotBlank) ?: return null
        val row = store.one("atlas_facts", targetId) ?: return null
        val fields = runCatching { JSONObject(row.s("fields_json", "{}")) }.getOrNull() ?: return null
        if (!fields.optBoolean("_accountAutoLeg") || fields.s("_linkedCategoryRecordId") !in batchPrimaryIds) return null
        val expected = args.optLong("_expectedRevision", -1L)
        if (expected >= 0 && row.optLong("revision") != expected + 1) return null
        if (actionId == "atlas.deleteRecord" || actionId == "atlas.restoreRecord") {
            return obj("id" to targetId)
        }
        val extraKeys = args.keys().asSequence().filter {
            it !in setOf("id", "value", "unit", "date", "occurredAt", "account", "accountMetricId", "flow", "recordTitle", "_expectedRevision")
        }.toList()
        if (extraKeys.isNotEmpty()) {
            args.put("_expectedRevision", row.optLong("revision"))
            return null
        }
        val owner = store.one("atlas_objects", row.s("metric_id"))
        val definition = JSONObject(owner?.s("config", "{}") ?: "{}")
        val value = resolvedRecordValue(row.s("value").toBigDecimalOrNull(), fields, definition)
        return recordOutputReceipt(
            id = row.s("id"), eventId = row.s("event_id"), metricId = row.s("metric_id"),
            metricTitle = owner?.s("title").orEmpty(), value = value, config = definition,
            date = row.s("local_date"), fields = fields, startAt = row.s("start_at").ifBlank { null },
            endAt = row.s("end_at").ifBlank { null }, zone = row.s("zone"),
            occurredAt = row.s("occurred_at").ifBlank { null },
            message = "记录已更新", updatedRecord = true
        )
    }

    private fun completionMessage(steps: JSONArray, refs: Map<String, JSONObject>): String {
        val count = refs.size
        val actions = steps.objects().map {
            normalizeCommitActionAndArgs(it.s("actionId"), it.optJSONObject("args") ?: JSONObject()).first
        }
        val records = actions.count { it == "atlas.record" }
        val edits = actions.count { it in setOf("atlas.editRecord", "atlas.editEvent") }
        val deletes = actions.count { it in setOf("atlas.deleteRecord", "atlas.deleteEvent") }
        val readOnly = setOf("atlas.analyze", "atlas.query", "finance.balance", "finance.overview", "finance.cashflow", "finance.dailySpending", "finance.spendingShare", "time.occupied", "reminder.list",
            EXPLORE_DATA, EXPLORE_SOURCES)
        val stepMessages = refs.values.mapNotNull { it.s("message").takeIf(String::isNotBlank) }.distinct()
        return when {
            actions.any { it == "atlas.deduplicateViews" } -> {
                refs.values.firstOrNull { it.optBoolean("deduplicatedViews") }?.s("message")
                    ?: stepMessages.firstOrNull() ?: "已整理重复看板"
            }
            actions.any { it == "atlas.setQuickRecord" } -> {
                refs.values.firstOrNull { it.optBoolean("quickRecordUpdated") }?.s("message")
                    ?: stepMessages.firstOrNull() ?: "已更新快捷记录栏"
            }
            actions.any { it == "atlas.setActivityDefinition" } -> {
                refs.values.firstOrNull { it.has("activity") && it.s("message").isNotBlank() }?.s("message")
                    ?: run {
                        val step = steps.objects().first { it.s("actionId") == "atlas.setActivityDefinition" }
                        val activity = step.optJSONObject("args")?.s("activity").orEmpty()
                        if (activity.isNotBlank()) "已设置以后${activity}的记录方式" else "已保存记录设置"
                    }
            }
            actions.any { it == "atlas.workflow" } -> {
                val step = steps.objects().first { it.s("actionId") == "atlas.workflow" }
                val wfTitle = step.optJSONObject("args")?.s("title").orEmpty()
                if (wfTitle.isNotBlank()) "已创建自动化工作流「$wfTitle」" else "已保存自动化工作流"
            }
            actions.any { it == "atlas.setWorkflowStatus" } -> {
                val enabled = steps.objects().first { it.s("actionId") == "atlas.setWorkflowStatus" }
                    .optJSONObject("args")?.optBoolean("enabled") ?: false
                if (enabled) "工作流已开启" else "工作流已停用"
            }
            records > 0 && actions.any { it in setOf("plan.manage", "recurring.manage") } -> {
                val extra = steps.objects().mapIndexedNotNull { idx, st ->
                    val canonical = normalizeCommitActionAndArgs(st.s("actionId"), st.optJSONObject("args") ?: JSONObject()).first
                    if (canonical in setOf("plan.manage", "recurring.manage")) {
                        refs[st.s("stepId", "s$idx")]?.s("message")?.takeIf(String::isNotBlank)
                    } else null
                }.distinct()
                (listOf("已保存 $records 条记录") + extra).joinToString("；")
            }
            records > 0 && edits == 0 && deletes == 0 && actions.none { it in setOf("atlas.createView", "atlas.updateObject", "atlas.deleteObject", "atlas.layout", "atlas.setChartType", "atlas.setAppearance", "atlas.saveTheme", "atlas.resetTheme", "plan.manage", "recurring.manage") } -> "已保存 $records 条记录"
            edits > 0 && records == 0 && deletes == 0 && actions.all { it in setOf("atlas.editRecord", "atlas.editEvent", "atlas.createObject") } -> if (edits == 1) "记录已更新" else "已更新 $edits 条记录"
            deletes > 0 && records == 0 && edits == 0 && actions.all { it in setOf("atlas.deleteRecord", "atlas.deleteEvent") } -> if (deletes == 1) "已删除记录" else "已删除 $deletes 条记录"
            records > 0 && edits > 0 -> "已保存并更新相关记录"
            actions.all { it in readOnly } -> ""
            stepMessages.isNotEmpty() && stepMessages.size <= 3 -> stepMessages.joinToString("；")
            else -> "已完成 $count 项操作"
        }
    }
    private fun resolve(value:Any,refs:Map<String,JSONObject>,deferRecord:Boolean=false):Any = when(value) {
        is JSONObject->if(value.has("\$ref")) {
            val path=value.getString("\$ref").split('.')
            if(deferRecord && path[0]=="record" && path[0] !in refs)value.copyJson()
            else {var result:Any=refs[path[0]] ?: error("引用的步骤尚未执行");val fields=path.drop(1).ifEmpty{listOf("id")};fields.forEach{field->result=when(val current=result){is JSONObject->current.get(field);is JSONArray->current.get(field.toInt());else->error("引用路径无效")}};when(result){is JSONObject->(result as JSONObject).copyJson();is JSONArray->JSONArray(result.toString());else->result}}
        }else JSONObject().apply{value.keys().forEach{key->put(key,resolve(value.get(key),refs,deferRecord || key in setOf("manifest","spec")))}}
        is JSONArray->JSONArray().apply{for(i in 0 until value.length())put(resolve(value.get(i),refs,deferRecord))}
        else->value
    }
    fun single(action:String,args:JSONObject,title:String=action,confirmed:Boolean=false)=execute(obj("requestId" to uid(),"title" to title,"steps" to JSONArray().put(obj("stepId" to "result","actionId" to action,"args" to args))),confirmed)
    fun dispatch(action:String,a:JSONObject,raw:String=""):JSONObject {
        val result = dispatchImpl(action, a, raw)
        if (action in LiveReadActions.ids && action != "finance.balance") {
            result.put("_readRequest", obj("action" to action, "args" to a.copyJson()))
        }
        return result
    }

    private fun dispatchImpl(rawAction:String,rawArgs:JSONObject,raw:String):JSONObject {
        val (action, normalizedArgs) = normalizeCommitActionAndArgs(rawAction, rawArgs)
        val a = if (action == rawAction) rawArgs else normalizedArgs
        when(action) {
            "plan.manage" -> return AgentTools.executePlanTool(this, a)
            "recurring.manage" -> return AgentTools.executeRecurringTool(this, a)
            EXPLORE_DATA -> return store.explore(a)
            EXPLORE_SOURCES -> return store.exploreSources(a)
            "atlas.writeFile" -> return store.writeWorkspaceFile(a)
            "atlas.listFiles" -> return obj("files" to JSONArray(store.workspaceFiles()))
            "atlas.readFile" -> return store.readWorkspaceFile(a)
            "atlas.deleteFile" -> {
                val id = a.getString("id")
                val file = store.one(WORKSPACE_FILES, id) ?: error("文件已删除或不存在")
                store.remove(WORKSPACE_FILES, id)
                return obj("message" to "已删除文件「${file.s("name")}」")
            }
            "atlas.getTheme"->{val t=ThemeRepository(store);return obj("appearance" to t.appearance(),"current" to t.current(),"themes" to JSONArray(t.themes()))}
            "atlas.saveTheme"->return ThemeRepository(store).save(a)
            "atlas.setAppearance"->return ThemeRepository(store).select(a)
            "atlas.resetTheme"->return ThemeRepository(store).reset()
            "atlas.deleteTheme"->return ThemeRepository(store).delete(a.getString("id"))
            "atlas.setActivityDefinition" -> {
                val activity = a.getString("activity").trim()
                val existingDef = store.activityDefinition(activity)
                val baseSpec = existingDef?.let { runCatching { JSONObject(it.s("spec", "{}")) }.getOrNull() } ?: obj("activity" to activity)
                val suppliedDef = a.optJSONObject("definition") ?: a.optJSONObject("spec")
                val finalSpec = if (suppliedDef != null) {
                    suppliedDef.copyJson().apply { if (s("activity").isBlank()) put("activity", activity) }
                } else {
                    val dims = baseSpec.optJSONArray("dimensions")?.objects().orEmpty().toMutableList()
                    val removeRoles = a.optJSONArray("removeRoles")?.let { arr ->
                        (0 until arr.length()).map { arr.optString(it).trim() }.filter(String::isNotBlank).toSet()
                    }.orEmpty()
                    if (removeRoles.isNotEmpty()) {
                        dims.removeAll { d -> d.s("role") in removeRoles || d.s("label") in removeRoles || d.s("metricTitle") in removeRoles }
                    }
                    a.optJSONArray("addDimensions")?.objects()?.forEach { newDim ->
                        val r = newDim.s("role").ifBlank { newDim.s("label") }
                        val idx = dims.indexOfFirst { it.s("role") == r && r.isNotBlank() }
                        if (idx >= 0) dims[idx] = newDim else dims.add(newDim)
                    }
                    baseSpec.copyJson().put("activity", activity).put("dimensions", JSONArray(dims))
                }
                val row = store.saveActivityDefinition(activity, finalSpec)
                val dimLabels = finalSpec.optJSONArray("dimensions")?.objects().orEmpty().mapNotNull { it.s("label", it.s("metricTitle")).takeIf(String::isNotBlank) }
                val dimHint = if (dimLabels.isNotEmpty()) "（维度：${dimLabels.joinToString("、")}）" else ""
                return obj("id" to row.s("id"), "activity" to activity, "dimensions" to finalSpec.optJSONArray("dimensions"), "message" to "已设置以后${activity}的记录方式$dimHint")
            }
            "atlas.deleteActivityDefinition" -> {
                val activity = a.getString("activity").trim()
                val existing = store.activityDefinition(activity) ?: error("未找到「$activity」的活动定义")
                store.remove("atlas_activity_definitions", existing.s("id"))
                return obj("id" to existing.s("id"), "activity" to activity, "message" to "已删除「$activity」的多维活动记录定义")
            }
            "atlas.setQuickRecord" -> {
                val qs = QuickRecordStore(store.appContext)
                val current = qs.loadFromAtlasStore(store)
                fun resolveTargetId(rawRef: String): String {
                    val ref = rawRef.trim()
                    if (ref.isBlank()) return ""
                    if (ref.startsWith("activity:")) return ref
                    store.one("atlas_objects", ref)?.takeIf { it.s("type") == "METRIC" && it.optInt("archived") == 0 }?.let { return it.s("id") }
                    store.activityDefinition(ref)?.let { return "activity:${it.s("activity")}" }
                    val byMetricTitle = store.query("SELECT id FROM atlas_objects WHERE type='METRIC' AND archived=0 AND title=? LIMIT 1", arrayOf(ref)).firstOrNull()
                    if (byMetricTitle != null) return byMetricTitle.s("id")
                    return ref
                }
                val t = now()
                fun savePref(key: String, value: String) {
                    store.put("atlas_preferences", obj("id" to key, "key" to key, "value" to value, "label" to "快捷记录配置", "updated_at" to t))
                }
                val nextEnabled = if (a.has("enabled")) a.optBoolean("enabled", current.enabled) else current.enabled
                val resetRec = a.optBoolean("resetRecommended")
                val clearAll = a.optBoolean("clear")
                val hasSelectionMutation = a.has("selectedIds") || a.has("addIds") || a.has("removeIds") || clearAll || resetRec
                val nextCustomized: Boolean
                val nextSelected: List<String>
                if (resetRec) {
                    nextCustomized = false
                    nextSelected = emptyList()
                } else if (clearAll) {
                    nextCustomized = true
                    nextSelected = emptyList()
                } else if (a.has("selectedIds")) {
                    val arr = a.optJSONArray("selectedIds") ?: JSONArray()
                    nextCustomized = true
                    nextSelected = (0 until arr.length()).mapNotNull { resolveTargetId(arr.optString(it)).takeIf(String::isNotBlank) }.distinct()
                } else if (a.has("addIds") || a.has("removeIds")) {
                    nextCustomized = true
                    val baseList = if (current.customized) current.selectedIds.toMutableList() else {
                        store.metrics().filter(::isQuickMetric).take(3).map { it.s("id") }.toMutableList()
                    }
                    a.optJSONArray("addIds")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val resolvedId = resolveTargetId(arr.optString(i))
                            if (resolvedId.isNotBlank() && resolvedId !in baseList) baseList.add(resolvedId)
                        }
                    }
                    a.optJSONArray("removeIds")?.let { arr ->
                        val toRemove = (0 until arr.length()).mapNotNull { resolveTargetId(arr.optString(it)).takeIf(String::isNotBlank) }.toSet()
                        baseList.removeAll { it in toRemove }
                    }
                    nextSelected = baseList.distinct()
                } else {
                    nextCustomized = current.customized
                    nextSelected = current.selectedIds
                }
                savePref(DataLogicContracts.PREF_QUICK_RECORD_ENABLED, nextEnabled.toString())
                if (hasSelectionMutation || store.preference(DataLogicContracts.PREF_QUICK_RECORD_CUSTOMIZED) != null) {
                    savePref(DataLogicContracts.PREF_QUICK_RECORD_CUSTOMIZED, nextCustomized.toString())
                    savePref(DataLogicContracts.PREF_QUICK_RECORD_SELECTED_IDS, JSONArray(nextSelected).toString())
                }
                val updatedCfg = QuickRecordConfig(enabled = nextEnabled, customized = nextCustomized, selectedIds = nextSelected)
                qs.syncToSharedPreferences(updatedCfg)
                val msg = when {
                    !nextEnabled && a.has("enabled") -> "已收起并关闭输入页快捷记录栏"
                    resetRec -> "已恢复快捷记录栏为自动推荐"
                    clearAll -> "已清空快捷记录栏自选项"
                    hasSelectionMutation -> {
                        val labels = nextSelected.mapNotNull { sid ->
                            if (sid.startsWith("activity:")) sid.removePrefix("activity:")
                            else store.one("atlas_objects", sid)?.s("title")
                        }
                        if (labels.isEmpty()) "已清空快捷记录栏" else "已更新快捷记录栏（当前：${labels.joinToString("、")}）"
                    }
                    else -> "已开启输入页快捷记录栏"
                }
                return obj(
                    "quickRecordUpdated" to true,
                    "enabled" to nextEnabled,
                    "customized" to nextCustomized,
                    "selectedIds" to JSONArray(nextSelected),
                    "message" to msg
                )
            }
            "atlas.deduplicateViews" -> {
                val keyword = a.s("keyword").trim()
                val explicitKeepId = a.s("keepId").trim()
                val explicitRemoveIds = a.optJSONArray("removeIds")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
                }.orEmpty().distinct()
                require(keyword.isNotBlank() || explicitKeepId.isNotBlank() || explicitRemoveIds.isNotEmpty()) {
                    "请明确指定要整理的看板名称或看板对象，不能无范围整理全库"
                }
                val allViews = store.query("SELECT * FROM atlas_objects WHERE type IN ('VIEW','DASHBOARD') AND archived=0 ORDER BY updated_at DESC, id DESC")
                val layoutMap = store.query("SELECT * FROM atlas_layout").associateBy { it.s("object_id") }
                val objectsById = store.query("SELECT id, title, type, config FROM atlas_objects WHERE archived=0").associateBy { it.s("id") }

                fun normalizeBoardName(raw: String): String =
                    java.text.Normalizer.normalize(raw.trim(), java.text.Normalizer.Form.NFKC)
                        .replace(Regex("(?:[（(][^）)]*[）)]|\\s)+$"), "")
                        .replace(Regex("(?:看板|视图|页面|仪表盘|卡片|图表|图|占比|构成|分布|汇总|总览|概览|的|\\s)+$"), "")
                        .replace(Regex("^(?:的|\\s)+"), "")
                        .trim()

                fun boardTargetSubjectKey(v: JSONObject): String {
                    val normTitle = normalizeBoardName(v.s("title")).lowercase()
                    val comps = analysisComponents(v)
                    val primary = comps.firstOrNull { it.s("component") == "chart" } ?: comps.firstOrNull()
                    if (primary == null) return "title:$normTitle"
                    val centerId = primary.s("centerMetricId")
                    if (centerId.isNotBlank()) return "center:$centerId"
                    val singleId = primary.s("metricId")
                    val multiIds = primary.optJSONArray("metricIds")?.let { arr ->
                        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
                    }.orEmpty().sorted()
                    if (singleId.isNotBlank() && multiIds.size <= 1) return "metric:$singleId"
                    if (multiIds.isNotEmpty()) return "multi:${multiIds.joinToString(",")}:$normTitle"
                    return "title:$normTitle"
                }

                fun matchesTargetKeyword(v: JSONObject, targetNorm: String): Boolean {
                    if (targetNorm.isBlank()) return false
                    val vTitle = v.s("title").trim()
                    val vNorm = normalizeBoardName(vTitle)
                    if (vTitle.equals(targetNorm, ignoreCase = true) || vNorm.equals(targetNorm, ignoreCase = true)) return true
                    val strippedComposition = vNorm.replace(Regex("(?:占比|构成|分布|汇总|总览|概览)$"), "").trim()
                    if (strippedComposition.isNotEmpty() && strippedComposition.equals(targetNorm, ignoreCase = true)) return true
                    val comps = analysisComponents(v)
                    for (comp in comps) {
                        val cid = comp.s("centerMetricId")
                        if (cid.isNotBlank()) {
                            val centerTitle = objectsById[cid]?.s("title").orEmpty()
                            if (centerTitle.equals(targetNorm, ignoreCase = true) || normalizeBoardName(centerTitle).equals(targetNorm, ignoreCase = true)) {
                                return true
                            }
                        }
                        val mid = comp.s("metricId")
                        val mids = comp.optJSONArray("metricIds")
                        if (mid.isNotBlank() && (mids == null || mids.length() <= 1)) {
                            val mTitle = objectsById[mid]?.s("title").orEmpty()
                            if (mTitle.equals(targetNorm, ignoreCase = true) || normalizeBoardName(mTitle).equals(targetNorm, ignoreCase = true)) {
                                return true
                            }
                        }
                    }
                    return false
                }

                if (explicitKeepId.isNotBlank()) {
                    val row = store.one("atlas_objects", explicitKeepId) ?: error("要保留的看板不存在")
                    require(row.s("type") in setOf("VIEW", "DASHBOARD") && row.optInt("archived") == 0) {
                        "保留目标必须是未归档的看板或页面视图，不能操作${typeName(row.s("type"))}「${row.s("title")}」"
                    }
                }
                explicitRemoveIds.forEach { rid ->
                    val row = store.one("atlas_objects", rid) ?: error("要整理的看板不存在：$rid")
                    require(row.s("type") in setOf("VIEW", "DASHBOARD") && row.optInt("archived") == 0) {
                        "仅允许整理未归档的看板或页面视图，不能对${typeName(row.s("type"))}「${row.s("title")}」执行看板去重"
                    }
                }

                val targetNorm = normalizeBoardName(keyword)
                val matchedCandidates = when {
                    explicitKeepId.isNotBlank() && explicitRemoveIds.isNotEmpty() -> {
                        allViews.filter { it.s("id") == explicitKeepId || it.s("id") in explicitRemoveIds }
                    }
                    targetNorm.isNotBlank() -> {
                        val strict = allViews.filter { matchesTargetKeyword(it, targetNorm) }
                        // 优先在当前可见范围（未隐藏固定看板）内定位；若可见看板不足 2 张再包含同主题未归档视图
                        val visibleStrict = strict.filter { layoutMap[it.s("id")]?.optInt("hidden", 1) == 0 }
                        if (visibleStrict.size >= 2) visibleStrict else strict
                    }
                    else -> emptyList()
                }

                if (matchedCandidates.isEmpty()) {
                    val label = targetNorm.ifBlank { keyword }.ifBlank { "指定" }
                    return obj(
                        "deduplicatedViews" to true,
                        "noop" to true,
                        "removedCount" to 0,
                        "message" to "未找到名为「$label」的看板，未改动任何现有看板或记录"
                    )
                }

                val keepView = when {
                    explicitKeepId.isNotBlank() -> matchedCandidates.firstOrNull { it.s("id") == explicitKeepId }
                        ?: store.one("atlas_objects", explicitKeepId)!!
                    else -> matchedCandidates.sortedWith(
                        compareByDescending<JSONObject> { v -> layoutMap[v.s("id")]?.optInt("hidden", 1) == 0 }
                            .thenByDescending { v -> analysisComponents(v).size }
                            .thenByDescending { v -> v.s("updated_at") }
                    ).first()
                }

                val removeViews = if (explicitRemoveIds.isNotEmpty()) {
                    val keepSubject = boardTargetSubjectKey(keepView)
                    val keepNorm = normalizeBoardName(keepView.s("title"))
                    explicitRemoveIds.filter { it != keepView.s("id") }.mapNotNull { store.one("atlas_objects", it) }.filter { rv ->
                        if (targetNorm.isNotBlank()) {
                            require(matchesTargetKeyword(rv, targetNorm) || normalizeBoardName(rv.s("title")).equals(keepNorm, ignoreCase = true) || boardTargetSubjectKey(rv) == keepSubject) {
                                "看板「${rv.s("title")}」不属于「$targetNorm」的重复看板，已拒绝误归档其他用途看板"
                            }
                        }
                        rv.optInt("archived") == 0
                    }
                } else {
                    matchedCandidates.filter { it.s("id") != keepView.s("id") }
                }

                if (removeViews.isEmpty()) {
                    return obj(
                        "id" to keepView.s("id"),
                        "title" to keepView.s("title"),
                        "keptId" to keepView.s("id"),
                        "keptTitle" to keepView.s("title"),
                        "removedIds" to JSONArray(),
                        "removedCount" to 0,
                        "noop" to true,
                        "deduplicatedViews" to true,
                        "message" to "当前只有 1 个「${keepView.s("title")}」看板，无需额外整理"
                    )
                }

                removeViews.forEach { rv ->
                    val rid = rv.s("id")
                    dispatch("atlas.updateObject", obj("id" to rid, "archived" to true))
                    layoutMap[rid]?.let { existingLayout ->
                        store.put("atlas_layout", existingLayout.copyJson().put("hidden", 1))
                    }
                }
                val keepId = keepView.s("id")
                val existingKeepLayout = layoutMap[keepId]
                if (existingKeepLayout != null && existingKeepLayout.optInt("hidden") != 0) {
                    store.put("atlas_layout", existingKeepLayout.copyJson().put("hidden", 0))
                } else if (existingKeepLayout == null && keepView.s("type") == "VIEW" && analysisComponents(keepView).isNotEmpty()) {
                    val pos = (layoutMap.values.minOfOrNull { it.optInt("position") } ?: 0) - 1
                    store.put("atlas_layout", obj("id" to keepId, "object_id" to keepId, "position" to pos, "hidden" to 0))
                }
                val removedTitles = removeViews.joinToString("、") { "「${it.s("title")}」" }
                val msg = "已整理重复看板：保留「${keepView.s("title")}」，归档移除多余的 $removedTitles（底层记录完整保留，可随时撤销）"
                return obj(
                    "id" to keepId,
                    "title" to keepView.s("title"),
                    "keptId" to keepId,
                    "keptTitle" to keepView.s("title"),
                    "removedIds" to JSONArray(removeViews.map { it.s("id") }),
                    "removedCount" to removeViews.size,
                    "deduplicatedViews" to true,
                    "message" to msg
                )
            }
            "atlas.setPreference" -> {
                val key = a.getString("key").trim()
                val value = a.getString("value").trim()
                val label = a.s("label").trim()
                require(key.isNotBlank() && value.isNotBlank()) { "请提供偏好键和值" }
                if (key == DataLogicContracts.PREF_DEFAULT_ACCOUNT_NAME) {
                    val resolved = store.resolveAccount(value)
                    require(!resolved.isAmbiguous) { "存在多个同名「${resolved.name.ifBlank { value }}」账户，请具体指定账户指标再设默认账户" }
                    val targetId = resolved.ledgerMetrics.firstOrNull()?.s("id")
                        ?: resolved.snapshotMetric?.s("id")
                    if (!targetId.isNullOrBlank()) {
                        store.put("atlas_preferences", obj(
                            "id" to DataLogicContracts.PREF_DEFAULT_ACCOUNT_ID,
                            "key" to DataLogicContracts.PREF_DEFAULT_ACCOUNT_ID,
                            "value" to targetId,
                            "label" to label,
                            "updated_at" to now()
                        ))
                    } else {
                        store.remove("atlas_preferences", DataLogicContracts.PREF_DEFAULT_ACCOUNT_ID)
                    }
                }
                store.put("atlas_preferences", obj(
                    "id" to key, "key" to key, "value" to value, "label" to label, "updated_at" to now()
                ))
                return obj("key" to key, "value" to value, "label" to label,
                    "message" to (label.ifBlank { "已记住默认设置" }))
            }
            "atlas.deletePreference" -> {
                val key = a.getString("key").trim()
                require(key.isNotBlank()) { "请提供偏好键" }
                store.remove("atlas_preferences", key)
                if (key == DataLogicContracts.PREF_DEFAULT_ACCOUNT_NAME) {
                    store.remove("atlas_preferences", DataLogicContracts.PREF_DEFAULT_ACCOUNT_ID)
                }
                return obj("key" to key, "message" to "已清除该偏好设置")
            }
            "atlas.setAssetGroup" -> {
                val gid = a.s("id").trim().ifBlank { uid() }
                require(gid != DEFAULT_ASSET_GROUP) { "请选择已有资产组合或新建" }
                val existing = store.one("atlas_objects", gid)
                require(existing == null || existing.s("type") == DataLogicContracts.TYPE_ASSET_GROUP) { "该对象不是资产组合" }
                val previous = existing?.let { row -> JSONObject(row.s("config", "{}")) } ?: JSONObject()
                val title = a.s("title").trim().ifBlank { existing?.s("title") ?: "总资产" }
                require(title.length in 1..120) { "请填写 1 至 120 字的名称" }
                val unit = a.s("unit").trim().ifBlank { previous.s("unit", "元") }
                require(Units.currency(unit) == "CNY") { "资产组暂仅支持同币种人民币账户" }
                val parent = if (a.has("parentId")) a.s("parentId").trim() else existing?.s("parent_id").orEmpty()
                if (parent.isNotBlank()) require(store.one("atlas_objects", parent)?.s("type") in setOf("WORKSPACE", "FOLDER", "PROJECT")) { "请选择上级空间" }
                val relations = store.query(
                    "SELECT * FROM atlas_relations WHERE from_id=? AND kind IN (?,?) ORDER BY rowid",
                    arrayOf(gid, DataLogicContracts.REL_ASSET_MEMBER, DataLogicContracts.REL_COMPOSITE_CARRIER)
                )
                val memberIds = a.optJSONArray("memberMetricIds")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it).trim() }.filter(String::isNotBlank).distinct()
                } ?: relations.filter { it.s("kind") == DataLogicContracts.REL_ASSET_MEMBER }.map { it.s("to_id") }
                    .ifEmpty {
                        previous.optJSONArray("memberMetricIds")?.let { arr ->
                            (0 until arr.length()).map(arr::getString).distinct()
                        }.orEmpty()
                    }
                require(memberIds.isNotEmpty()) { "请至少选择一个资产组成员指标" }
                val explicitCarriers = store.explicitCompositeCarrierIds()
                val carrierId = if (a.has("carrierMetricId")) a.s("carrierMetricId").takeIf(String::isNotBlank)
                    else relations.firstOrNull { it.s("kind") == DataLogicContracts.REL_COMPOSITE_CARRIER }?.s("to_id")
                        ?: previous.s("carrierMetricId").takeIf(String::isNotBlank)
                val accountIds = mutableSetOf<String>()
                memberIds.forEach { mid ->
                    val m = store.one("atlas_objects", mid) ?: error("成员指标不存在：$mid")
                    require(m.s("type") == "METRIC" && m.optInt("archived") == 0) { "成员「${m.s("title")}」不可用" }
                    require(!isMetricCompositeCarrier(m, explicitCarriers) && mid != carrierId) {
                        "「${m.s("title")}」属于聚合载体，不能加入资产组成员"
                    }
                    val mCfg = runCatching { JSONObject(m.s("config", "{}")) }.getOrDefault(JSONObject())
                    require(Units.currency(mCfg.s("unit")) == Units.currency(unit)) {
                        "成员「${m.s("title")}」与资产组单位不一致"
                    }
                    require(mCfg.s("kind") == "SNAPSHOT" && mCfg.s("role") in setOf("balance", "") ||
                        mCfg.s("kind") == "CHANGE" && mCfg.s("role") == "accountChange") {
                        "请选择账户余额或账户流水指标"
                    }
                    val account = store.resolveAccount(mid)
                    require(!account.isAmbiguous) { "「${m.s("title")}」关联了多个账户，请先核对账户关系" }
                    require(accountIds.add(account.snapshotMetric?.s("id") ?: mid)) { "同一账户只需加入一次" }
                }
                if (carrierId != null) {
                    val carrier = store.one("atlas_objects", carrierId) ?: error("载体指标不存在：$carrierId")
                    require(carrier.s("type") == "METRIC" && carrier.optInt("archived") == 0) { "载体指标不可用" }
                    val owner = store.query("SELECT 1 FROM atlas_relations WHERE to_id=? AND kind=? AND from_id<>? LIMIT 1",
                        arrayOf(carrierId, DataLogicContracts.REL_COMPOSITE_CARRIER, gid))
                    require(owner.isEmpty()) { "该指标已属于另一个资产组合" }
                    require(store.query("SELECT 1 FROM atlas_relations WHERE to_id=? AND kind=? LIMIT 1",
                        arrayOf(carrierId, DataLogicContracts.REL_ASSET_MEMBER)).isEmpty()) { "该指标已作为某个组合的成员" }
                    require(carrierId !in memberIds) { "载体指标不能同时作为自身成员" }
                }
                val t = now()
                val cfg = previous.put("unit", unit).apply {
                    remove("memberMetricIds")
                    remove("carrierMetricId")
                }
                store.put("atlas_objects", obj(
                    "id" to gid,
                    "parent_id" to parent.ifBlank { null },
                    "type" to DataLogicContracts.TYPE_ASSET_GROUP,
                    "title" to title,
                    "config" to cfg.toString(),
                    "plugin_id" to null,
                    "revision" to (existing?.optLong("revision", 0L)?.plus(1L) ?: 1L),
                    "archived" to 0,
                    "created_at" to (existing?.s("created_at")?.ifBlank { t } ?: t),
                    "updated_at" to t
                ))
                val desired = memberIds.map { it to DataLogicContracts.REL_ASSET_MEMBER } +
                    listOfNotNull(carrierId?.let { it to DataLogicContracts.REL_COMPOSITE_CARRIER })
                val existingPairs = relations.associateBy { it.s("to_id") to it.s("kind") }
                relations.filter { (it.s("to_id") to it.s("kind")) !in desired }
                    .forEach { store.remove("atlas_relations", it.s("id")) }
                desired.filterNot(existingPairs::containsKey).forEach { (metricId, kind) ->
                    store.put("atlas_relations", obj(
                        "id" to uid(), "from_id" to gid, "to_id" to metricId, "kind" to kind
                    ))
                }
                return obj("id" to gid, "assetGroupUpdated" to true, "memberCount" to memberIds.size, "message" to "已保存「$title」的构成")
            }
            "atlas.linkAccountLedger" -> {
                val snapId = a.getString("snapshotMetricId").trim()
                val ledgerId = a.getString("ledgerMetricId").trim()
                val snap = store.one("atlas_objects", snapId) ?: error("余额指标不存在")
                val ledger = store.one("atlas_objects", ledgerId) ?: error("流水指标不存在")
                val snapCfg = runCatching { JSONObject(snap.s("config", "{}")) }.getOrDefault(JSONObject())
                val ledgerCfg = runCatching { JSONObject(ledger.s("config", "{}")) }.getOrDefault(JSONObject())
                require(snap.s("type") == "METRIC" && snap.optInt("archived") == 0 && snapCfg.s("kind") == "SNAPSHOT" &&
                    snapCfg.s("role") in setOf("balance", "") && Units.currency(snapCfg.s("unit")) == "CNY" &&
                    !isMetricCompositeCarrier(snap, store.explicitCompositeCarrierIds())) {
                    "请选择人民币实测余额指标"
                }
                require(ledger.s("type") == "METRIC" && ledger.optInt("archived") == 0 && ledgerCfg.s("kind") == "CHANGE" &&
                    ledgerCfg.s("role") == "accountChange" && Units.currency(ledgerCfg.s("unit")) == "CNY") {
                    "请选择人民币流水变化指标"
                }
                val owners = store.query(
                    "SELECT id,from_id FROM atlas_relations WHERE to_id=? AND kind=?",
                    arrayOf(ledgerId, DataLogicContracts.REL_ACCOUNT_LEDGER)
                )
                require(owners.none { it.s("from_id") != snapId }) { "该流水已关联另一个账户" }
                val relId = owners.firstOrNull()?.s("id") ?: uid().also { id ->
                    store.put("atlas_relations", obj(
                        "id" to id, "from_id" to snapId, "to_id" to ledgerId, "kind" to DataLogicContracts.REL_ACCOUNT_LEDGER
                    ))
                }
                return obj("id" to relId, "snapshotMetricId" to snapId, "ledgerMetricId" to ledgerId, "message" to "已关联账户余额与流水")
            }
            "atlas.createObject" -> {
                val type=a.getString("type");require(type in objectTypes);val title=a.getString("title").trim();require(title.length in 1..120)
                val config=a.optJSONObject("config") ?: JSONObject()
                if(type=="METRIC") {
                    if (config.isNull("calculation"))
                        inferFinanceRoleForMetricCreation(title, config, raw)?.let { config.put("role", it) }
                    validateMetric(config)
                }
                val parent=a.s("parentId").ifEmpty{null};if(parent!=null) require(store.one("atlas_objects",parent)!=null) {"上级对象不存在"}
                if(type=="METRIC" && a.optBoolean("reuseMetric")) {
                    val matches=store.query("SELECT id,config FROM atlas_objects WHERE type='METRIC' AND archived=0 AND title=? AND COALESCE(parent_id,'')=?",
                        arrayOf(title,parent.orEmpty()))
                    if(matches.isNotEmpty()) {
                        val existing=matches.singleOrNull() ?: error("有多个同名指标，请选择要使用的指标")
                        val before=JSONObject(existing.s("config"))
                        require(listOf("kind","unit","role","minimum","maximum","decimalPlaces","calculation").all{before.s(it)==config.s(it)}) {
                            "同名指标的记录方式不同，请先核对"
                        }
                        return obj("id" to existing.s("id"),"title" to title)
                    }
                }
                val id = a.s("id").ifEmpty { uid() }
                if (type == "METRIC") store.validateCalculation(id, config)
                val t=now();store.put("atlas_objects",obj("id" to id,"parent_id" to parent,"type" to type,"title" to title,"config" to config.toString(),"plugin_id" to a.s("pluginId").ifEmpty{null},"revision" to 1,"archived" to 0,"created_at" to t,"updated_at" to t))
                val typeLabel = typeName(type)
                return obj("id" to id,"title" to title,"type" to type,"createdObject" to true,"message" to "已创建$typeLabel「$title」")
            }
            "atlas.updateObject" -> {
                val row=store.one("atlas_objects",a.getString("id")) ?: error("对象不存在")
                val oldTitle = row.s("title")
                val objType = row.s("type")
                val changeNotes = mutableListOf<String>()
                if(a.has("parentId")) {
                    val parent=a.s("parentId").ifEmpty{null}
                    var cursor=parent
                    val seen=hashSetOf(row.getString("id"))
                    while(cursor!=null){
                        require(seen.add(cursor)){"目录不能循环包含"}
                        cursor=store.one("atlas_objects",cursor)?.s("parent_id")?.ifEmpty{null}
                    }
                    row.put("parent_id",parent ?: JSONObject.NULL)
                    val parentTitle = parent?.let { store.one("atlas_objects", it)?.s("title") } ?: "根空间"
                    changeNotes += "移动到「$parentTitle」"
                }
                if(a.has("title")){
                    val newTitle = a.getString("title").trim()
                    require(newTitle.isNotEmpty())
                    row.put("title",newTitle)
                    if (newTitle != oldTitle) changeNotes += "改名为「$newTitle」"
                    if(objType=="METRIC") {
                        store.updateActivityDefinitionMetricTitle(row.s("id"), newTitle)
                        val curCfg = runCatching { JSONObject(row.s("config", "{}")) }.getOrDefault(JSONObject())
                        if (!a.has("config") && curCfg.s("role") in setOf("balance", "accountChange") && oldTitle.isNotBlank() && oldTitle != newTitle) {
                            val aliases = curCfg.optJSONArray("aliases") ?: JSONArray()
                            val existingSet = (0 until aliases.length()).map { aliases.optString(it) }.toSet()
                            val oldBase = normalizeAccountBaseName(oldTitle)
                            if (oldTitle !in existingSet) aliases.put(oldTitle)
                            if (oldBase.isNotBlank() && oldBase !in existingSet && oldBase != oldTitle) aliases.put(oldBase)
                            curCfg.put("aliases", aliases)
                            row.put("config", curCfg.toString())
                        }
                    }
                }
                val hasMetricPatches = objType == "METRIC" && (
                    a.has("config") || a.has("addFields") || a.has("removeFieldIds") || a.has("updateFields") ||
                        a.has("aggregate") || a.has("defaultAggregate") || a.has("decimalPlaces") ||
                        a.has("minimum") || a.has("maximum") || a.has("aliases")
                    )
                val hasViewPatches = objType == "VIEW" && (
                    a.has("config") || a.has("components") || a.has("addComponents") ||
                        a.has("removeComponentIndex") || a.has("chart") || a.has("dateMode") ||
                        a.has("days") || a.has("from") || a.has("to")
                    )
                if (hasMetricPatches) {
                    val before = JSONObject(row.s("config", "{}"))
                    val next = before.copyJson()
                    a.optJSONObject("config")?.let { patchCfg ->
                        patchCfg.keys().forEach { k -> next.put(k, patchCfg.get(k)) }
                    }
                    listOf("aggregate" to "aggregate", "defaultAggregate" to "aggregate", "minimum" to "minimum", "maximum" to "maximum", "decimalPlaces" to "decimalPlaces").forEach { (argKey, cfgKey) ->
                        if (a.has(argKey)) {
                            if (a.isNull(argKey) || a.s(argKey).isBlank()) next.remove(cfgKey)
                            else next.put(cfgKey, a.get(argKey))
                        }
                    }
                    if (a.has("aliases") && a.optJSONArray("aliases") != null) {
                        next.put("aliases", a.getJSONArray("aliases"))
                    }
                    val currentFields = next.optJSONArray("fields")?.objects().orEmpty().map { it.copyJson() }.toMutableList()
                    fun sanitizeFieldId(rawId: String, title: String, existingIds: Set<String>): String {
                        val candidate = rawId.trim().takeIf { it.matches(Regex("[a-zA-Z][a-zA-Z0-9_]{0,39}")) }
                            ?: run {
                                val ascii = title.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
                                if (ascii.isNotEmpty() && ascii.first() in 'a'..'z') ascii.take(32)
                                else "field_${(existingIds.size + 1)}"
                            }
                        if (candidate !in existingIds) return candidate
                        var idx = 2
                        while ("${candidate}_$idx" in existingIds) idx++
                        return "${candidate}_$idx"
                    }
                    val removeIds = a.optJSONArray("removeFieldIds")?.let { arr ->
                        (0 until arr.length()).map { arr.optString(it).trim() }.filter(String::isNotBlank).toSet()
                    }.orEmpty()
                    if (removeIds.isNotEmpty()) {
                        val beforeSize = currentFields.size
                        currentFields.removeAll { f -> f.s("id") in removeIds || f.s("title") in removeIds }
                        if (currentFields.size < beforeSize) changeNotes += "移除了字段"
                    }
                    a.optJSONArray("updateFields")?.objects()?.forEach { uf ->
                        val targetKey = uf.s("id").ifBlank { uf.s("oldTitle") }.ifBlank { uf.s("title") }
                        val idx = currentFields.indexOfFirst { it.s("id") == targetKey || it.s("title") == targetKey }
                        if (idx >= 0) {
                            val existingField = currentFields[idx]
                            if (uf.s("title").isNotBlank()) existingField.put("title", uf.s("title").trim())
                            if (uf.s("type").isNotBlank()) existingField.put("type", uf.s("type").trim())
                            if (uf.has("required")) existingField.put("required", uf.optBoolean("required"))
                            if (uf.optJSONArray("options") != null) existingField.put("options", uf.getJSONArray("options"))
                            changeNotes += "更新了字段「${existingField.s("title")}」"
                        }
                    }
                    a.optJSONArray("addFields")?.objects()?.forEach { af ->
                        val fTitle = af.s("title").ifBlank { af.s("name") }.ifBlank { af.s("id") }.trim()
                        require(fTitle.isNotBlank()) { "新增字段需要提供名称" }
                        val existingIdx = currentFields.indexOfFirst { it.s("title") == fTitle || (af.s("id").isNotBlank() && it.s("id") == af.s("id")) }
                        val fType = af.s("type", "text").lowercase().let {
                            when (it) {
                                "number", "float", "double", "int", "integer", "数值", "数字" -> "decimal"
                                "bool", "是否" -> "boolean"
                                "select", "enum", "选项" -> "choice"
                                "日期" -> "date"
                                "文字", "文本", "string" -> "text"
                                else -> if (it in setOf("text", "decimal", "date", "boolean", "choice")) it else "text"
                            }
                        }
                        if (existingIdx >= 0) {
                            val existingField = currentFields[existingIdx]
                            existingField.put("title", fTitle).put("type", fType)
                            if (af.has("required")) existingField.put("required", af.optBoolean("required"))
                            if (af.optJSONArray("options") != null) existingField.put("options", af.getJSONArray("options"))
                            changeNotes += "更新了字段「$fTitle」"
                        } else {
                            val usedIds = currentFields.map { it.s("id") }.toSet()
                            val fid = sanitizeFieldId(af.s("id"), fTitle, usedIds)
                            val newField = obj(
                                "id" to fid,
                                "title" to fTitle,
                                "type" to fType,
                                "required" to af.optBoolean("required", false)
                            ).apply {
                                af.optJSONArray("options")?.let { put("options", it) }
                                if (af.has("minimum")) put("minimum", af.get("minimum"))
                                if (af.has("maximum")) put("maximum", af.get("maximum"))
                            }
                            currentFields.add(newField)
                            changeNotes += "新增字段「$fTitle」"
                        }
                    }
                    if (a.has("addFields") || a.has("removeFieldIds") || a.has("updateFields") || currentFields.isNotEmpty()) {
                        next.put("fields", JSONArray(currentFields))
                    }
                    if (before.s("aggregate") != next.s("aggregate") && next.s("aggregate").isNotBlank()) {
                        changeNotes += "统计方式设为${methodName(next.s("aggregate"))}"
                    }
                    if (before.s("decimalPlaces") != next.s("decimalPlaces") && next.s("decimalPlaces").isNotBlank()) {
                        changeNotes += "小数位设为 ${next.s("decimalPlaces")} 位"
                    }
                    validateMetric(next)
                    store.validateCalculation(row.s("id"), next)
                    if (before.isNull("calculation") && !next.isNull("calculation")) {
                        require(store.query("SELECT 1 FROM atlas_facts WHERE metric_id=? LIMIT 1", arrayOf(row.s("id"))).isEmpty()) {
                            "请为关联计算新建指标"
                        }
                    }
                    require(before.s("kind") == next.s("kind")) { "指标语义已有历史，需创建新指标" }
                    require(before.s("unit") == next.s("unit")) { "单位变化请通过插件迁移" }
                    next.put("unitVersion", before.optInt("unitVersion", 0))
                    next.put("conversions", before.optJSONArray("conversions") ?: JSONArray())
                    retainCalculationHistory(
                        before,
                        next,
                        row.optLong("revision", 1) + 1,
                        a.s("historyMode", "recalculate"),
                        store.query("SELECT id FROM atlas_facts WHERE metric_id=? LIMIT 1", arrayOf(row.s("id"))).isNotEmpty()
                    )
                    row.put("config", next.toString())
                } else if (hasViewPatches) {
                    val before = JSONObject(row.s("config", "{}"))
                    val next = if (a.has("config")) a.getJSONObject("config").copyJson() else before.copyJson()
                    if (a.optJSONArray("components") != null) {
                        val comps = a.getJSONArray("components")
                        validateUi(comps)
                        next.put("component", "schema").put("components", comps)
                        changeNotes += "更新了页面组件布局"
                    } else if (next.s("component") == "schema" || a.has("addComponents") || a.has("removeComponentIndex")) {
                        val comps = (next.optJSONArray("components")?.objects().orEmpty().map { it.copyJson() }).toMutableList()
                        if (a.has("removeComponentIndex")) {
                            val rIdx = a.optInt("removeComponentIndex", -1)
                            if (rIdx in comps.indices) {
                                comps.removeAt(rIdx)
                                changeNotes += "移除了页面组件"
                            }
                        }
                        a.optJSONArray("addComponents")?.objects()?.forEach { ac ->
                            comps.add(ac.copyJson())
                            val compLabel = when (ac.s("component")) {
                                "summary" -> "汇总"
                                "chart" -> "图表"
                                "form" -> "录入表单"
                                "history" -> "历史列表"
                                else -> ac.s("component").ifBlank { "视图" }
                            }
                            changeNotes += "新增了${compLabel}组件"
                        }
                        if (a.has("chart")) {
                            val chartStyle = normalizeChartStyle(a.s("chart"))
                            comps.filter { it.s("component") == "chart" }.forEach { it.put("chart", chartStyle) }
                            changeNotes += "图表切换为${chartStyleLabel(chartStyle)}"
                        }
                        if (a.has("dateMode")) {
                            comps.filter { it.s("component") in setOf("chart", "summary", "history") }.forEach { it.put("dateMode", a.s("dateMode")) }
                        }
                        if (a.has("days")) {
                            comps.filter { it.s("component") in setOf("chart", "summary", "history") }.forEach { it.put("days", a.optInt("days")) }
                        }
                        if (a.has("from")) {
                            comps.filter { it.s("component") in setOf("chart", "summary", "history") }.forEach { it.put("from", a.s("from")) }
                        }
                        if (a.has("to")) {
                            comps.filter { it.s("component") in setOf("chart", "summary", "history") }.forEach { it.put("to", a.s("to")) }
                        }
                        if (comps.isNotEmpty()) {
                            val arr = JSONArray(comps)
                            validateUi(arr)
                            next.put("component", "schema").put("components", arr)
                        }
                    } else if (next.s("component") == "chart") {
                        if (a.has("chart")) {
                            val chartStyle = normalizeChartStyle(a.s("chart"))
                            next.put("chart", chartStyle)
                            changeNotes += "图表切换为${chartStyleLabel(chartStyle)}"
                        }
                        listOf("dateMode", "from", "to", "date").forEach { k -> if (a.has(k)) next.put(k, a.get(k)) }
                        if (a.has("days")) next.put("days", a.optInt("days"))
                    }
                    row.put("config", next.toString())
                } else if (a.has("config")) {
                    row.put("config", a.getJSONObject("config").toString())
                }
                if(a.has("archived")) {
                    val arch = a.getBoolean("archived")
                    row.put("archived", if (arch) 1 else 0)
                    changeNotes += if (arch) "已归档" else "已恢复归档"
                    if (arch) {
                        store.one("atlas_layout", row.s("id"))?.let { existingLayout ->
                            if (existingLayout.optInt("hidden") == 0) {
                                store.put("atlas_layout", existingLayout.copyJson().put("hidden", 1))
                            }
                        }
                    }
                }
                row.put("revision",row.getLong("revision")+1);row.put("updated_at",now());store.put("atlas_objects",row)
                val finalTitle = row.s("title")
                val cleanNotes = changeNotes.distinct()
                val summaryMsg = when {
                    cleanNotes == listOf("已归档") -> "已归档「$finalTitle」"
                    cleanNotes == listOf("已恢复归档") -> "已恢复「$finalTitle」"
                    cleanNotes.size == 1 && cleanNotes.first().startsWith("改名为「") ->
                        "已将「$oldTitle」${cleanNotes.first()}"
                    cleanNotes.isNotEmpty() ->
                        "已更新「$finalTitle」：${cleanNotes.joinToString("，")}"
                    else -> "已更新「$finalTitle」"
                }
                return obj(
                    "id" to row.s("id"),
                    "title" to finalTitle,
                    "type" to objType,
                    "archived" to (row.optInt("archived") != 0),
                    "updatedObject" to true,
                    "message" to summaryMsg
                )
            }
            "atlas.createEvent" -> {
                val text = a.getString("text")
                val groupOnly = a.optBoolean("groupOnly")
                val date = a.s("date").ifBlank { null }
                val occurredAt = a.s("occurredAt").ifBlank { null }
                val zone = a.s("zone").ifBlank { ZoneId.systemDefault().id }
                val id = event(text, a.s("id").ifBlank { uid() }, date, occurredAt, zone,
                    source = if (groupOnly) "group" else "text")
                val savedMedia = mutableListOf<JSONObject>()
                val mediaArr = a.optJSONArray("media")
                if (mediaArr != null && mediaArr.length() > 0) {
                    val t = now()
                    for (i in 0 until mediaArr.length()) {
                        val m = mediaArr.optJSONObject(i) ?: continue
                        val filePath = m.s("filePath").ifBlank { m.s("path") }.trim()
                        if (filePath.isBlank()) continue
                        val slot = m.optInt("slotIndex", i + 1).coerceAtLeast(1)
                        val mediaRow = obj(
                            "id" to m.s("id").ifBlank { uid() },
                            "event_id" to id,
                            "slot_index" to slot,
                            "file_path" to filePath,
                            "caption" to m.s("caption").trim(),
                            "mime_type" to m.s("mimeType", "image/jpeg").ifBlank { "image/jpeg" },
                            "source_uri" to m.s("sourceUri"),
                            "retention_mode" to m.s("retentionMode", "LOCAL_COPY").ifBlank { "LOCAL_COPY" },
                            "deleted" to 0,
                            "created_at" to t,
                            "updated_at" to t
                        )
                        store.put("atlas_event_media", mediaRow)
                        savedMedia += mediaRow
                    }
                }
                if (groupOnly) return obj("id" to id)
                val savedEvt = obj(
                    "id" to id, "source" to "text", "raw_input" to text.take(240),
                    "local_date" to date, "occurred_at" to occurredAt, "zone" to zone
                ).apply {
                    if (savedMedia.isNotEmpty()) put("media", JSONArray(savedMedia))
                }
                val msg = if (savedMedia.isNotEmpty()) "已保存 ${savedMedia.size} 张照片到主账" else "已保存事件"
                return obj("id" to id, "message" to msg, "savedEvent" to savedEvt)
            }
            "atlas.updateEventMedia" -> {
                val eventId = a.getString("eventId")
                val event = store.one("atlas_events", eventId) ?: error("事件不存在")
                require(event.optInt("deleted") == 0) { "事件已删除" }
                val slotIndex = a.optInt("slotIndex", 0)
                require(slotIndex in 1..50) { "图片序号无效" }
                val caption = a.getString("caption").trim()
                require(caption.isNotBlank() && caption.length <= 2000) { "请填写图片说明" }
                val mediaId = a.s("mediaId")
                val mediaRows = store.eventMedia(eventId)
                val target = mediaRows.firstOrNull { m ->
                    if (mediaId.isNotBlank()) m.s("id") == mediaId else m.optInt("slot_index") == slotIndex
                } ?: error("该事件中没有第 ${slotIndex} 张照片")
                val updatedRow = target.copyJson()
                    .put("caption", caption)
                    .put("updated_at", now())
                store.put("atlas_event_media", updatedRow)
                val latestMedia = store.eventMedia(eventId)
                val savedEvt = obj(
                    "id" to eventId,
                    "source" to event.s("source"),
                    "raw_input" to event.s("raw_input").take(240),
                    "local_date" to event.s("local_date").ifBlank { JSONObject.NULL },
                    "occurred_at" to event.s("occurred_at").ifBlank { JSONObject.NULL },
                    "zone" to event.s("zone"),
                    "media" to JSONArray(latestMedia)
                )
                return obj(
                    "id" to eventId,
                    "mediaId" to updatedRow.s("id"),
                    "slotIndex" to updatedRow.optInt("slot_index"),
                    "caption" to caption,
                    "message" to "已为第 ${updatedRow.optInt("slot_index")} 张照片补充说明：$caption",
                    "savedEvent" to savedEvt,
                    "touchedRecordIds" to JSONArray().put(eventId)
                )
            }
            "atlas.editEvent" -> {
                val event = store.one("atlas_events",a.getString("id")) ?: error("记录不存在")
                require(event.optInt("deleted") == 0) { "记录已删除" }
                require(event.s("source")=="text") {"请选择文字记录"}
                val text = a.getString("text").trim()
                require(text.isNotBlank() && text.length <= 100000) {"请填写记录内容"}
                val date = a.s("date").takeIf { it.isNotBlank() }?.let(LocalDate::parse)
                val time = event.s("occurred_at").takeIf { it.isNotBlank() && date != null }?.let {
                    val evtZone = ZoneId.of(event.s("zone").ifBlank { ZoneId.systemDefault().id })
                    val oldDate = Instant.parse(it).atZone(evtZone).toLocalDate()
                    val shift = java.time.temporal.ChronoUnit.DAYS.between(oldDate, date!!)
                    requireNotNull(shiftInstantPreserveLocalTime(it, shift, evtZone)) {
                        "目标日期事件时刻在当前时区不唯一，请同时确认具体时刻"
                    }.toString()
                }
                event.put("raw_input",text).put("local_date",date?.toString() ?: JSONObject.NULL)
                    .put("occurred_at",time ?: JSONObject.NULL)
                    .put("precision",if (time!=null) "INSTANT" else if (date!=null) "DATE" else "UNKNOWN")
                    .put("updated_at",now())
                store.put("atlas_events",event)
                return obj("id" to event.s("id"))
            }
            "atlas.deleteEvent" -> {
                val eventId = a.getString("id")
                val event = store.one("atlas_events", eventId) ?: error("记录不存在")
                require(event.optInt("deleted") == 0) { "记录已删除" }
                val scope = a.s("scope", "noteOnly").ifBlank { "noteOnly" }
                require(scope in setOf("noteOnly", "wholeEvent")) { "删除范围仅支持 noteOnly 或 wholeEvent" }
                val activeFacts = store.query("SELECT * FROM atlas_facts WHERE event_id=? AND deleted=0", arrayOf(eventId))
                val touchedIds = mutableListOf<String>()
                if (scope == "wholeEvent") {
                    for (fact in activeFacts) {
                        val current = store.one("atlas_facts", fact.s("id")) ?: continue
                        if (current.optInt("deleted") != 0) continue
                        current.put("deleted", 1).put("updated_at", now()).put("revision", current.getLong("revision") + 1)
                        store.put("atlas_facts", current)
                        indexFields(current)
                        touchedIds += current.s("id")
                        val fJson = runCatching { JSONObject(current.s("fields_json", "{}")) }.getOrNull()
                        val peerId = fJson?.s("_linkedAccountRecordId").orEmpty().ifBlank { fJson?.s("_linkedCategoryRecordId").orEmpty() }
                        if (peerId.isNotBlank()) {
                            store.one("atlas_facts", peerId)?.let { peer ->
                                if (peer.optInt("deleted") == 0) {
                                    peer.put("deleted", 1).put("updated_at", now()).put("revision", peer.getLong("revision") + 1)
                                    store.put("atlas_facts", peer)
                                    indexFields(peer)
                                    touchedIds += peer.s("id")
                                }
                            }
                        }
                    }
                    event.put("deleted", 1).put("updated_at", now())
                    store.put("atlas_events", event)
                    store.eventMedia(eventId).forEach { m ->
                        store.put("atlas_event_media", m.copyJson().put("deleted", 1).put("updated_at", now()))
                    }
                } else {
                    if (activeFacts.isEmpty()) {
                        event.put("deleted", 1).put("updated_at", now())
                        store.eventMedia(eventId).forEach { m ->
                            store.put("atlas_event_media", m.copyJson().put("deleted", 1).put("updated_at", now()))
                        }
                    } else {
                        require(event.s("source") == "text") { "请选择文字记录或指定整组删除" }
                        // Convert text event to internal group so linked facts remain intact and Undo restores source="text".
                        event.put("source", "group").put("updated_at", now())
                    }
                    store.put("atlas_events", event)
                }
                return obj(
                    "id" to eventId,
                    "deletedEventId" to eventId,
                    "scope" to scope,
                    "deletedCount" to touchedIds.distinct().size,
                    "touchedRecordIds" to JSONArray(touchedIds.distinct())
                )
            }
            "atlas.deleteObject" -> return dispatch("atlas.updateObject",obj("id" to a.getString("id"),"archived" to true))
            "atlas.copyObject" -> {val source=store.one("atlas_objects",a.getString("id")) ?: error("对象不存在");return dispatch("atlas.createObject",obj("type" to source.s("type"),"title" to a.s("title",source.s("title")+" 副本"),"parentId" to source.s("parent_id").ifEmpty{null},"config" to JSONObject(source.s("config"))))}
            "atlas.relate" -> {
                val from = a.getString("fromId")
                val to = a.getString("toId")
                val kind = a.s("kind", "related")
                require(store.one("atlas_objects", from) != null && store.one("atlas_objects", to) != null) { "关联对象不存在" }
                require(kind !in setOf(DataLogicContracts.REL_ASSET_MEMBER, DataLogicContracts.REL_ACCOUNT_LEDGER,
                    DataLogicContracts.REL_COMPOSITE_CARRIER)) { "请使用资产组合或账户设置调整关系" }
                val id = uid()
                store.put("atlas_relations", obj("id" to id, "from_id" to from, "to_id" to to, "kind" to kind))
                return obj("id" to id)
            }
            "atlas.record" -> return record(a,raw)
            "atlas.editRecord","atlas.deleteRecord","atlas.restoreRecord" -> {
                val r=store.one("atlas_facts",a.getString("id")) ?: error("记录不存在")
                require(!a.has("_expectedRevision") || a.optLong("_expectedRevision") == r.optLong("revision")) {
                    "记录已变化，请重新提交指令核对"
                }
                if(action=="atlas.editRecord") {
                    val originalMetricId = r.s("metric_id")
                    val oldMetricOwner = store.one("atlas_objects", originalMetricId)
                    val oldConfig = JSONObject(oldMetricOwner?.s("config","{}") ?: "{}")
                    val nextMetricId = a.s("metricId").takeIf { it.isNotBlank() && it != originalMetricId }
                    val metricOwner = if (nextMetricId != null) {
                        val nextObj = store.one("atlas_objects", nextMetricId) ?: error("目标指标不存在")
                        require(nextObj.s("type") == "METRIC" && nextObj.optInt("archived") == 0) { "目标指标不可用" }
                        val nextCfg = JSONObject(nextObj.s("config", "{}"))
                        val oldKind = oldConfig.s("kind")
                        val nextKind = nextCfg.s("kind")
                        require((oldKind == "ALLOCATION") == (nextKind == "ALLOCATION")) { "不能直接将普通数值与时段类型互改" }
                        r.put("metric_id", nextMetricId)
                        r.put("kind", nextKind)
                        nextObj
                    } else oldMetricOwner
                    val c=JSONObject(metricOwner?.s("config","{}") ?: "{}")
                    require(c.isNull("calculation")) { "请修改关联指标的来源记录" }
                    val isSleep=isSleepMetric(metricOwner?.s("title").orEmpty(),c)
                    val fields=JSONObject(r.s("fields_json"));val transferGroup=if(fields.s("flow")=="transfer")fields.s("transferGroup")else ""
                    if (a.has("recordTitle")) {
                        val title = a.s("recordTitle").trim().take(120)
                        if (title.isBlank()) fields.remove("_recordTitle") else fields.put("_recordTitle", title)
                    }
                    val metricChanged = nextMetricId != null
                    val roleChanged = oldConfig.s("role") != c.s("role")
                    val suppliedFlow = a.optJSONObject("fields")?.s("flow").orEmpty()
                    if (a.s("flow").isNotBlank() && transferGroup.isEmpty()) {
                        fields.put("flow", a.s("flow"))
                    }
                    if(a.has("fields")){
                        val supplied=a.getJSONObject("fields")
                        supplied.keys().forEach{key->
                            if(!key.startsWith("_")) fields.put(key,supplied.get(key))
                            else if(key=="_durationMode") {
                                val mode=supplied.s(key)
                                if(mode in setOf("net","manual")) fields.put(key,mode) else fields.remove(key)
                            }
                        }
                        validateFields(c,fields,a.optBoolean("allowIncomplete"))
                    }
                    if (a.s("flow").isBlank() && suppliedFlow.isBlank() && transferGroup.isEmpty() && (metricChanged || roleChanged)) {
                        when (c.s("role")) {
                            "income" -> fields.put("flow", "income")
                            "expense" -> if (oldConfig.s("role") != "expense" || fields.s("flow") != "refund") {
                                fields.put("flow", "expense")
                            }
                        }
                    }
                    if(transferGroup.isNotEmpty())fields.put("flow","transfer").put("transferGroup",transferGroup)
                    val recompute=c.has("expression") && a.has("fields")
                    if(a.has("value") || recompute || metricChanged) {
                        val unit=c.s("unit")
                        var v=if(recompute)Expressions.eval(c.getJSONObject("expression"),fields.keys().asSequence().mapNotNull{k->fields.s(k).toBigDecimalOrNull()?.let{k to it}}.toMap())
                        else if(a.has("value")) a.s("value").ifEmpty{null}?.let{Units.convert(decimal(it),a.s("unit").ifBlank{unit},unit)}
                        else r.s("value").takeIf{it.isNotBlank()}?.let(::decimal)?.let { existing ->
                            val mag = if (oldConfig.s("role") in setOf("income","expense") && c.s("role") in setOf("income","expense")) existing.abs() else existing
                            Units.convert(mag, oldConfig.s("unit").ifBlank { unit }, unit)
                        }
                        if(fields.s("flow")!="transfer"){
                            if(c.s("role")=="expense") v=if(fields.s("flow")=="refund") v?.abs() else v?.abs()?.negate()
                            else if(c.s("role")=="income") v=v?.abs()
                            else if(c.s("role")=="accountChange") when(fields.s("flow")) {
                                "expense" -> v = v?.abs()?.negate()
                                "income", "refund" -> v = v?.abs()
                            }
                        }
                        if(c.s("kind")=="ALLOCATION")require(v==null || v>=BigDecimal.ZERO)
                        if(v!=null && c.s("role") in setOf("income","expense","balance","accountChange")) {
                            val places = c.optInt("decimalPlaces", 2).coerceIn(0, 8)
                            v = v.setScale(places, java.math.RoundingMode.HALF_UP)
                        }
                        r.put("value",v?.toPlainString() ?: JSONObject.NULL);fields.put("_unitVersion",c.optInt("unitVersion",0));fields.put("_schemaRevision",metricOwner?.optLong("revision",1) ?: 1L)
                        if(v!=null && runCatching{validateFields(c,fields,false)}.isSuccess) fields.remove("_incomplete")
                        if(c.s("role") in setOf("income","expense","balance","accountChange")){if(v==null)fields.remove("_minorUnits")else fields.put("_minorUnits",v.movePointRight(c.optInt("decimalPlaces",2)).toBigIntegerExact().toString())}
                    }
                    var shiftedStartArg: String? = null
                    var shiftedEndArg: String? = null
                    var shiftedOccurredArg: String? = null
                    if(a.has("date")){
                        val chosenDate=LocalDate.parse(a.getString("date"))
                        val oldDate = LocalDate.parse(r.s("local_date"))
                        val shiftDays = java.time.temporal.ChronoUnit.DAYS.between(oldDate, chosenDate)
                        val editZone = ZoneId.of(a.s("zone", r.s("zone")).ifBlank { ZoneId.systemDefault().id })
                        val allowedCrossMidnightDate = r.s("start_at").isNotEmpty() && runCatching {
                            val startDay = Instant.parse(r.s("start_at")).atZone(editZone).toLocalDate()
                            val endDay = r.s("end_at").takeIf(String::isNotBlank)?.let { Instant.parse(it).atZone(editZone).toLocalDate() } ?: startDay
                            chosenDate in startDay.minusDays(1)..endDay
                        }.getOrDefault(false)
                        r.put("local_date", chosenDate.toString())
                        if (!a.optBoolean("clearTime") && shiftDays != 0L) {
                            if (r.s("occurred_at").isNotEmpty() && !a.has("occurredAt")) {
                                shiftedOccurredArg = requireNotNull(shiftInstantPreserveLocalTime(r.s("occurred_at"), shiftDays, editZone)) {
                                    "目标日期原时刻在当前时区不唯一，请显式指定时刻"
                                }.toString()
                            }
                            if (r.s("start_at").isNotEmpty() && !allowedCrossMidnightDate) {
                                if (!a.has("startAt")) {
                                    shiftedStartArg = requireNotNull(shiftInstantPreserveLocalTime(r.s("start_at"), shiftDays, editZone)) {
                                        "目标日期开始时刻在当前时区不唯一，请同时修改起止时间"
                                    }.toString()
                                }
                                if (r.s("end_at").isNotBlank() && !a.has("endAt")) {
                                    shiftedEndArg = requireNotNull(shiftInstantPreserveLocalTime(r.s("end_at"), shiftDays, editZone)) {
                                        "目标日期结束时刻在当前时区不唯一，请同时修改起止时间"
                                    }.toString()
                                }
                            }
                        }
                    }
                    if(a.optBoolean("clearTime")){r.put("start_at",JSONObject.NULL);r.put("end_at",JSONObject.NULL);r.put("occurred_at",JSONObject.NULL);r.put("precision","DATE");fields.remove("_durationMode")}
                    val effectiveStartArg = a.s("startAt").ifBlank { shiftedStartArg.orEmpty() }
                    val effectiveEndArg = a.s("endAt").ifBlank { shiftedEndArg.orEmpty() }
                    val intervalChanged = effectiveStartArg.isNotBlank() || effectiveEndArg.isNotBlank()
                    if(intervalChanged && !a.optBoolean("clearTime")){
                        require(c.s("kind")=="ALLOCATION")
                        val start=Instant.parse(effectiveStartArg.ifBlank { r.s("start_at") });val end=Instant.parse(effectiveEndArg.ifBlank { r.s("end_at") })
                        require(end>=start)
                        val zone=ZoneId.of(a.s("zone",r.s("zone")).ifBlank{ZoneId.systemDefault().id})
                        val startLocal=start.atZone(zone).toLocalDate();val endLocal=end.atZone(zone).toLocalDate();val chosenLocal=LocalDate.parse(r.s("local_date"))
                        require(startLocal==chosenLocal || (isSleep && chosenLocal in startLocal.minusDays(1)..endLocal))
                        r.put("start_at",start.toString());r.put("end_at",end.toString());r.put("zone",zone.id);r.put("precision","INTERVAL")
                        if(!a.has("value") && fields.s("_durationMode") !in setOf("net","manual")) {
                            r.put("value",Units.convert(secondsBetween(start,end),"s",c.s("unit")).toPlainString())
                        }
                    }
                    if(r.s("start_at").isNotEmpty() && a.has("value") && !intervalChanged){
                        val duration=Units.convert(secondsBetween(Instant.parse(r.s("start_at")),Instant.parse(r.s("end_at"))),"s",c.s("unit"))
                        val currentValue=r.s("value").takeIf{it.isNotEmpty()}?.let(::decimal)
                        val distinctAllowed = a.optBoolean("allowDurationMismatch") || a.optBoolean("keepInterval") || fields.s("_durationMode") in setOf("net","manual")
                        if(currentValue!=null && currentValue.compareTo(duration)!=0) {
                            require(distinctAllowed){"时长与原时段不一致，请修改起止时间或选择仅保留时长"}
                            if(fields.s("_durationMode").isBlank()) fields.put("_durationMode", if(isSleep) "net" else "manual")
                        } else if(distinctAllowed && currentValue!=null && currentValue.compareTo(duration)==0) {
                            fields.remove("_durationMode")
                        }
                    }
                    val effectiveOccurredArg = a.s("occurredAt").ifBlank { shiftedOccurredArg.orEmpty() }
                    if(effectiveOccurredArg.isNotBlank() && !a.optBoolean("clearTime")){
                        r.put("occurred_at",parseIsoInstant(effectiveOccurredArg).toString())
                        if (a.s("zone").isNotBlank()) r.put("zone", ZoneId.of(a.s("zone")).id)
                        r.put("precision","INSTANT")
                    }
                    if(r.s("occurred_at").isNotEmpty())require(Instant.parse(r.s("occurred_at")).atZone(ZoneId.of(r.s("zone"))).toLocalDate().toString()==r.s("local_date")){"发生日期与原时刻不一致"}
                    if(a.has("value") || recompute || intervalChanged || metricChanged) {
                        r.s("value").takeIf{it.isNotBlank()}?.let{validateMetricValue(c,decimal(it), metricOwner?.s("title").orEmpty())}
                    }
                    // Synchronize paired facts cleanly without creating new mirror _accountAutoLeg rows
                    var editSyncedPeerId: String? = null
                    if (transferGroup.isEmpty() && c.s("role") in setOf("income", "expense")) {
                        val requestedAccount = when {
                            a.has("accountMetricId") -> a.s("accountMetricId").trim()
                            a.has("account") -> a.s("account").trim()
                            else -> null
                        }
                        val existingLinkedId = fields.s("_linkedAccountRecordId").ifBlank {
                            store.query("SELECT id, fields_json FROM atlas_facts WHERE event_id=? AND id!=?", arrayOf(r.s("event_id"), r.s("id")))
                                .firstOrNull { peer ->
                                    val pf = runCatching { JSONObject(peer.s("fields_json", "{}")) }.getOrNull()
                                    pf?.s("_linkedCategoryRecordId") == r.s("id")
                                }?.s("id").orEmpty()
                        }
                        val existingPeer = existingLinkedId.takeIf(String::isNotBlank)?.let { store.one("atlas_facts", it) }
                        val recordVal = r.s("value").takeIf(String::isNotBlank)?.let(::decimal)
                        val effectiveFlow = if (c.s("role") == "expense" && fields.s("flow") == "refund") "refund" else c.s("role")
                        if (requestedAccount != null && (requestedAccount.isBlank() || requestedAccount.equals("none", ignoreCase = true))) {
                            fields.remove("account")
                            fields.remove("_accountMetricId")
                            fields.remove("_linkedAccountRecordId")
                            if (existingPeer != null && existingPeer.optInt("deleted") == 0) {
                                existingPeer.put("deleted", 1).put("updated_at", now()).put("revision", existingPeer.getLong("revision") + 1)
                                store.put("atlas_facts", existingPeer)
                                indexFields(existingPeer)
                                editSyncedPeerId = existingPeer.s("id")
                            }
                        } else {
                            val targetAccRef = requestedAccount ?: fields.s("account").ifBlank { fields.s("_accountMetricId") }
                            if (targetAccRef.isNotBlank()) {
                                val (ledgerId, accName) = store.findOrCreateAccountLedgerMetric(targetAccRef) { tbl, objRow ->
                                    store.put(tbl, objRow)
                                }
                                fields.put("account", accName)
                                fields.put("_accountMetricId", ledgerId)
                                if (existingPeer != null && recordVal != null) {
                                    val ledgerCfg = store.config(ledgerId)
                                    val targetPlaces = ledgerCfg.optInt("decimalPlaces", 2)
                                    val rawLedgerVal = Units.convert(recordVal, c.s("unit"), ledgerCfg.s("unit")).stripTrailingZeros()
                                    val ledgerVal = if (rawLedgerVal.scale() <= targetPlaces) {
                                        rawLedgerVal.setScale(targetPlaces, java.math.RoundingMode.HALF_UP)
                                    } else {
                                        rawLedgerVal.setScale(targetPlaces, java.math.RoundingMode.HALF_UP)
                                    }
                                    val pf = JSONObject(existingPeer.s("fields_json", "{}"))
                                    pf.put("flow", effectiveFlow).put("account", accName).put("_linkedCategoryRecordId", r.s("id")).put("_accountAutoLeg", true)
                                    if (pf.has("_autoLegFolded")) pf.put("_autoLegFolded", "exact")
                                    pf.put("_unitVersion", ledgerCfg.optInt("unitVersion", 0))
                                    pf.put("_minorUnits", ledgerVal.movePointRight(ledgerVal.scale().coerceAtLeast(0)).toBigIntegerExact().toString())
                                    if (fields.s("_recordTitle").isNotBlank()) pf.put("_recordTitle", fields.s("_recordTitle"))
                                    else pf.remove("_recordTitle")
                                    existingPeer.put("metric_id", ledgerId)
                                        .put("kind", ledgerCfg.s("kind"))
                                        .put("value", ledgerVal.toPlainString())
                                        .put("local_date", r.s("local_date"))
                                        .put("occurred_at", r.opt("occurred_at") ?: JSONObject.NULL)
                                        .put("start_at", r.opt("start_at") ?: JSONObject.NULL)
                                        .put("end_at", r.opt("end_at") ?: JSONObject.NULL)
                                        .put("precision", r.s("precision"))
                                        .put("zone", r.s("zone"))
                                        .put("fields_json", pf.toString())
                                        .put("deleted", 0)
                                        .put("updated_at", now())
                                        .put("revision", existingPeer.getLong("revision") + 1)
                                    store.put("atlas_facts", existingPeer)
                                    indexFields(existingPeer)
                                    fields.put("_linkedAccountRecordId", existingPeer.s("id"))
                                    editSyncedPeerId = existingPeer.s("id")
                                }
                            }
                        }
                    } else if (transferGroup.isEmpty() && c.s("role") == "accountChange" && fields.optBoolean("_accountAutoLeg") && fields.s("_linkedCategoryRecordId").isNotBlank()) {
                        // Reverse-sync legacy mirror _accountAutoLeg edits back to its linked primary fact in the same transaction.
                        val linkedCat = store.one("atlas_facts", fields.s("_linkedCategoryRecordId"))
                        if (linkedCat != null && linkedCat.optInt("deleted") == 0) {
                            val catOwner = store.one("atlas_objects", linkedCat.s("metric_id"))
                            val catCfg = JSONObject(catOwner?.s("config", "{}") ?: "{}")
                            val catFields = JSONObject(linkedCat.s("fields_json", "{}"))
                            val accName = normalizeAccountBaseName(metricOwner?.s("title").orEmpty())
                            if (accName.isNotBlank()) {
                                fields.put("account", accName)
                                catFields.put("account", accName)
                            }
                            catFields.put("_accountMetricId", r.s("metric_id"))
                            catFields.put("_linkedAccountRecordId", r.s("id"))
                            if (fields.s("_recordTitle").isNotBlank()) catFields.put("_recordTitle", fields.s("_recordTitle"))
                            else if (a.has("recordTitle")) catFields.remove("_recordTitle")
                            val ledgerVal = r.s("value").takeIf(String::isNotBlank)?.let(::decimal)
                            if (ledgerVal != null) {
                                var converted = Units.convert(ledgerVal, c.s("unit"), catCfg.s("unit"))
                                if (catCfg.s("role") == "expense") {
                                    converted = if (catFields.s("flow") == "refund") converted.abs() else converted.abs().negate()
                                } else if (catCfg.s("role") == "income") {
                                    converted = converted.abs()
                                }
                                converted = converted.stripTrailingZeros()
                                val targetCatPlaces = catCfg.optInt("decimalPlaces", 2)
                                if (converted.scale() <= targetCatPlaces) {
                                    converted = converted.setScale(targetCatPlaces, java.math.RoundingMode.UNNECESSARY)
                                }
                                linkedCat.put("value", converted.toPlainString())
                                catFields.put("_minorUnits", converted.movePointRight(converted.scale().coerceAtLeast(0)).toBigIntegerExact().toString())
                            } else {
                                linkedCat.put("value", JSONObject.NULL)
                                catFields.remove("_minorUnits")
                            }
                            if (fields.has("_autoLegFolded")) fields.put("_autoLegFolded", "exact")
                            catFields.put("_unitVersion", catCfg.optInt("unitVersion", 0))
                            catFields.put("_schemaRevision", catOwner?.optLong("revision", 1) ?: 1L)
                            linkedCat.put("local_date", r.s("local_date"))
                                .put("occurred_at", r.opt("occurred_at") ?: JSONObject.NULL)
                                .put("start_at", r.opt("start_at") ?: JSONObject.NULL)
                                .put("end_at", r.opt("end_at") ?: JSONObject.NULL)
                                .put("precision", r.s("precision"))
                                .put("zone", r.s("zone"))
                                .put("fields_json", catFields.toString())
                                .put("updated_at", now())
                                .put("revision", linkedCat.getLong("revision") + 1)
                            store.put("atlas_facts", linkedCat)
                            indexFields(linkedCat)
                            editSyncedPeerId = linkedCat.s("id")
                        }
                    } else if (transferGroup.isEmpty()) {
                        val existingLinkedId = fields.s("_linkedAccountRecordId")
                        if (existingLinkedId.isNotBlank()) {
                            store.one("atlas_facts", existingLinkedId)?.let { peer ->
                                if (peer.optInt("deleted") == 0) {
                                    peer.put("deleted", 1).put("updated_at", now()).put("revision", peer.getLong("revision") + 1)
                                    store.put("atlas_facts", peer)
                                    indexFields(peer)
                                    editSyncedPeerId = peer.s("id")
                                }
                            }
                            fields.remove("_linkedAccountRecordId")
                        }
                        fields.remove("_accountMetricId")
                    }
                    r.put("fields_json",fields.toString())
                } else r.put("deleted",if(action=="atlas.deleteRecord") 1 else 0)
                r.put("updated_at",now());r.put("revision",r.getLong("revision")+1);store.put("atlas_facts",r);indexFields(r)
                val touchedIds = mutableListOf(r.s("id"))
                val transferFields=JSONObject(r.s("fields_json"))
                if (action == "atlas.editRecord") {
                    transferFields.s("_linkedAccountRecordId").takeIf(String::isNotBlank)?.let { linkedId ->
                        if (linkedId !in touchedIds) touchedIds += linkedId
                    }
                    transferFields.s("_linkedCategoryRecordId").takeIf(String::isNotBlank)?.let { catId ->
                        if (catId !in touchedIds) touchedIds += catId
                    }
                } else {
                    val linkedPeerId = transferFields.s("_linkedAccountRecordId").ifBlank { transferFields.s("_linkedCategoryRecordId") }
                    if (linkedPeerId.isNotBlank()) {
                        store.one("atlas_facts", linkedPeerId)?.let { peer ->
                            peer.put("deleted", r.getInt("deleted")).put("updated_at", now()).put("revision", peer.getLong("revision") + 1)
                            store.put("atlas_facts", peer)
                            indexFields(peer)
                            touchedIds += peer.s("id")
                        }
                    }
                }
                if(transferFields.s("flow")=="transfer") {
                    val group=transferFields.s("transferGroup");val legs=store.query("SELECT * FROM atlas_facts WHERE event_id=?",arrayOf(r.s("event_id"))).filter{JSONObject(it.s("fields_json")).s("transferGroup")==group};require(legs.size==2){"转账需要两条关联变化"}
                    val peer=legs.first{it.s("id")!=r.s("id")};peer.put("deleted",r.getInt("deleted"))
                    if(action=="atlas.editRecord"){
                        require(r.s("value").isNotEmpty()){"转账金额不能为空"};val sourceConfig=store.config(r.s("metric_id"));val peerConfig=store.config(peer.s("metric_id"));val amount=normalizedValue(decimal(r.s("value")),transferFields,sourceConfig)
                        val other=Units.convert(amount,sourceConfig.s("unit"),peerConfig.s("unit")).negate();peer.put("value",other.toPlainString()).put("local_date",r.s("local_date"));val pf=JSONObject(peer.s("fields_json")).put("_unitVersion",peerConfig.optInt("unitVersion",0));if(peerConfig.s("role") in setOf("income","expense","balance","accountChange"))pf.put("_minorUnits",other.movePointRight(peerConfig.optInt("decimalPlaces",2)).toBigIntegerExact().toString());peer.put("fields_json",pf.toString())
                        peer.put("occurred_at",r.opt("occurred_at") ?: JSONObject.NULL).put("precision",r.s("precision")).put("zone",r.s("zone"))
                    }
                    peer.put("updated_at",now()).put("revision",peer.getLong("revision")+1);store.put("atlas_facts",peer);indexFields(peer)
                    touchedIds += peer.s("id")
                }
                if (action != "atlas.editRecord") {
                    store.one("atlas_events", r.s("event_id"))?.let { evt ->
                        if (r.getInt("deleted") == 1 && evt.s("source") != "text") {
                            val hasRemaining = store.query("SELECT id FROM atlas_facts WHERE event_id=? AND deleted=0 LIMIT 1", arrayOf(evt.s("id"))).isNotEmpty()
                            if (!hasRemaining && evt.optInt("deleted") == 0) {
                                evt.put("deleted", 1).put("updated_at", now())
                                store.put("atlas_events", evt)
                            }
                        } else if (r.getInt("deleted") == 0 && evt.optInt("deleted") != 0) {
                            evt.put("deleted", 0).put("updated_at", now())
                            store.put("atlas_events", evt)
                        }
                    }
                    return obj("id" to r.s("id"), "touchedRecordIds" to JSONArray(touchedIds.distinct()))
                }
                val owner = store.one("atlas_objects", r.s("metric_id"))
                val definition = JSONObject(owner?.s("config", "{}") ?: "{}")
                val fields = JSONObject(r.s("fields_json"))
                val value = resolvedRecordValue(r.s("value").toBigDecimalOrNull(), fields, definition)
                return recordOutputReceipt(
                    id = r.s("id"), eventId = r.s("event_id"), metricId = r.s("metric_id"),
                    metricTitle = owner?.s("title").orEmpty(), value = value, config = definition,
                    date = r.s("local_date"), fields = fields, startAt = r.s("start_at").ifBlank { null },
                    endAt = r.s("end_at").ifBlank { null }, zone = r.s("zone"),
                    occurredAt = r.s("occurred_at").ifBlank { null },
                    message = "记录已更新", updatedRecord = true
                ).put("touchedRecordIds", JSONArray(touchedIds.distinct()))
            }
            "atlas.searchObjects" -> {
                val keyword=a.s("keyword")
                require(keyword.length<=100)
                val offset=a.optInt("offset").coerceAtLeast(0)
                val type=a.s("type").takeIf{it.isNotBlank()}
                val rows=store.query(
                    "SELECT * FROM atlas_objects WHERE archived=0 AND title LIKE ? ${if(type!=null) "AND type=?" else ""} ORDER BY title,id LIMIT 101 OFFSET ?",
                    (listOf("%$keyword%")+listOfNotNull(type)+offset.toString()).toTypedArray()
                )
                return obj("objects" to JSONArray(rows.take(100)),"offset" to offset,"hasMore" to (rows.size>100))
            }
            "atlas.query" -> return store.lookupRecords(a)
            "atlas.chart" -> {
                val id = a.getString("metricId")
                val chart = a.s("chart", "line")
                require(chart in setOf("line", "bar", "heatmap"))
                val points = store.dailySeries(id, a.getString("from"), a.getString("to"))
                val unit = points.firstOrNull()?.s("unit")?.takeIf { it.isNotBlank() } ?: store.config(id).s("unit")
                return obj("metricId" to id, "chart" to chart, "unit" to unit, "points" to JSONArray(points))
            }
            "atlas.analyze" -> return store.conversationAnalysis(a)
            "atlas.aggregate" -> return store.readDataset {
                val filter = RecordFilter.fromJson(a)
                val id = a.s("metricId")
                val config = if (id.isNotBlank()) store.config(id) else JSONObject()
                val filtered = id.isBlank() || filter.subjectFilter.isNotBlank() || filter.roleFilter.isNotBlank() ||
                    filter.targetUnit.isNotBlank() || filter.keyword.isNotBlank() || filter.recordId.isNotBlank() ||
                    filter.recentLimit > 0 || filter.recentPricedOnly || filter.order == TimelineOrder.ENTRY
                if (filtered && config.isNull("calculation")) {
                    val method = a.s("method", config.s("aggregate", "MEAN"))
                    return@readDataset store.lookupRecords(a.copyJson().put("aggregateMethod", method))
                }
                val from = a.s("from").ifBlank { "0001-01-01" }
                val to = a.s("to").ifBlank { "9999-12-31" }
                val method = a.s("method", config.s("aggregate", "SUM"))
                val base = store.aggregate(id, from, to, method)
                val includeRecords = a.optBoolean("includeRecords")
                val findEarliest = a.optBoolean("findEarliest")
                if (includeRecords || findEarliest) {
                    val title = store.one("atlas_objects", id)?.s("title").orEmpty()
                    val amount = base.s("value").toBigDecimalOrNull()?.let { analysisMeasurement(it, base.s("unit")) }
                    val summary = "${methodName(base.s("method"))} ${amount ?: base.s("reason", "暂无可计算记录")}"
                    val earliest = base.optJSONObject("earliestRecord")?.takeIf { findEarliest }?.let {
                        "${it.s("date")} 最早记录「${it.s("title")}」 ${it.s("value")} ${it.s("unit")}".trimEnd()
                    }
                    base.put("querySummary", listOfNotNull(summary, earliest).joinToString("\n"))
                    val request = base.metricAggregateRecords(title)
                    if (includeRecords && request != null) {
                        val offset = a.optInt("offset").coerceAtLeast(0)
                        val limit = a.optInt("limit", 30).coerceIn(1, 100)
                        val rows = store.analysisRecords(request, offset, limit + 1)
                        base.put("records", JSONArray(rows.take(limit))).put("offset", offset).put("limit", limit)
                            .put("hasMore", rows.size > limit).put("totalCount", base.optLong("recordCount"))
                        if (rows.size > limit) base.put("nextOffset", offset.toLong() + limit)
                    }
                }
                base
            }
            "atlas.createView" -> {
                val components = JSONArray(a.getJSONArray("components").toString())
                validateUi(components)
                val groups = store.assetGroups()
                for (component in components.objects().filter { it.s("component") == "chart" }) {
                    val current = component.s("assetGroupId")
                    val centerId = component.s("centerMetricId")
                    val groupId = current.ifBlank {
                        groups.singleOrNull { group ->
                            group.id == centerId || group.carrierMetrics.any { it.s("id") == centerId }
                        }?.id.orEmpty()
                    }
                    if (groupId.isBlank()) continue
                    require(groupId == DEFAULT_ASSET_GROUP || groups.any { it.id == groupId }) { "没有找到该资产组合" }
                    component.put("assetGroupId", groupId).put("projection", "ACCOUNT_BALANCE")
                    component.remove("metricId")
                    component.remove("metricIds")
                    component.remove("centerMetricId")
                }
                val created = dispatch(
                    "atlas.createObject",
                    obj(
                        "type" to "VIEW",
                        "title" to a.getString("title"),
                        "parentId" to a.s("parentId").ifEmpty { null },
                        "config" to obj("component" to "schema", "components" to components)
                    )
                )
                val vid = created.s("id")
                val vTitle = created.s("title")
                val wantPinned = a.optBoolean("pinned", a.optBoolean("first", false))
                if (wantPinned && vid.isNotBlank()) {
                    dispatch("atlas.layout", obj("objectId" to vid, "first" to a.optBoolean("first", true), "hidden" to false))
                    created.put("pinned", true).put("message", "已创建页面「$vTitle」并固定到分析页")
                } else {
                    created.put("message", "已创建页面「$vTitle」")
                }
                return created.put("createdView", true)
            }
            "atlas.report" -> return dispatch("atlas.createObject", obj("type" to "VIEW", "title" to a.s("title","统计报告"),
                "config" to obj("component" to "report", "metrics" to a.getJSONArray("metrics"),
                    "from" to a.s("from"), "to" to a.s("to"))))
            "atlas.layout" -> {
                val id=a.getString("objectId")
                val targetObj=store.one("atlas_objects",id) ?: error("对象不存在")
                val swapId=a.s("swapWithObjectId").trim()
                if (swapId.isNotBlank() && swapId != id) {
                    val otherObj = store.one("atlas_objects", swapId) ?: error("要对调的看板不存在")
                    val visibleRows = store.query("SELECT * FROM atlas_layout WHERE hidden=0 ORDER BY position,id").toMutableList()
                    if (visibleRows.none { it.s("object_id") == id }) {
                        visibleRows.add(obj("id" to id, "object_id" to id, "position" to visibleRows.size, "hidden" to 0))
                    }
                    if (visibleRows.none { it.s("object_id") == swapId }) {
                        visibleRows.add(obj("id" to swapId, "object_id" to swapId, "position" to visibleRows.size, "hidden" to 0))
                    }
                    val idxA = visibleRows.indexOfFirst { it.s("object_id") == id }
                    val idxB = visibleRows.indexOfFirst { it.s("object_id") == swapId }
                    if (idxA >= 0 && idxB >= 0) {
                        val tmp = visibleRows[idxA]
                        visibleRows[idxA] = visibleRows[idxB]
                        visibleRows[idxB] = tmp
                    }
                    visibleRows.forEachIndexed { index, row ->
                        val oid = row.s("object_id")
                        store.put("atlas_layout", obj("id" to oid, "object_id" to oid, "position" to index, "hidden" to 0))
                    }
                    val tTitle = targetObj.s("title", "看板")
                    val oTitle = otherObj.s("title", "看板")
                    return obj(
                        "id" to id,
                        "title" to tTitle,
                        "swappedWithId" to swapId,
                        "swappedWithTitle" to oTitle,
                        "layoutUpdated" to true,
                        "message" to "已对调「$tTitle」与「$oTitle」在分析页的位置"
                    )
                }
                val existing=store.one("atlas_layout",id)
                val position=when {
                    a.optBoolean("first") -> {
                        val first=store.query("SELECT MIN(position) position FROM atlas_layout WHERE hidden=0").firstOrNull()?.optInt("position") ?: 0
                        first.coerceAtLeast(Int.MIN_VALUE+1)-1
                    }
                    a.optBoolean("last") -> {
                        val last=store.query("SELECT MAX(position) position FROM atlas_layout WHERE hidden=0").firstOrNull()?.optInt("position") ?: 0
                        last.coerceAtMost(Int.MAX_VALUE-1)+1
                    }
                    else -> a.optInt("position",existing?.optInt("position") ?: 0)
                }
                val hidden=if(a.optBoolean("hidden",existing?.optInt("hidden")==1)) 1 else 0
                store.put("atlas_layout",obj("id" to id,"object_id" to id,"position" to position,"hidden" to hidden))
                val tTitle = targetObj.s("title", "图表")
                val msg = when {
                    hidden == 1 -> "已从分析页隐藏「$tTitle」（底层数据完整保留）"
                    a.optBoolean("first") -> "已将「$tTitle」置顶到分析页最前"
                    a.optBoolean("last") -> "已将「$tTitle」移到分析页末尾"
                    else -> "已将「$tTitle」固定到分析页"
                }
                return obj("id" to id, "title" to tTitle, "hidden" to (hidden == 1), "position" to position, "layoutUpdated" to true, "message" to msg)
            }
            "atlas.setChartType" -> {
                val id=a.getString("objectId")
                val view=store.one("atlas_objects",id) ?: error("图表不存在")
                require(view.s("type")=="VIEW" && view.optInt("archived")==0)
                val chart=normalizeChartStyle(a.getString("chart"))
                require(chart in setOf("line","bar","heatmap","ring")) {"请选择折线图、柱状图、热力图或占比图"}
                val config=JSONObject(view.s("config"))
                val target=when(config.s("component")) {
                    "chart" -> config.takeUnless{it.s("chart")=="list"}
                    "schema" -> config.getJSONArray("components").let{items->
                        if(a.has("componentIndex")) items.optJSONObject(a.getInt("componentIndex"))?.takeIf{it.s("component")=="chart"}
                        else items.objects().singleOrNull{it.s("component")=="chart"} ?: items.objects().firstOrNull{it.s("component")=="chart"}
                    }
                    else -> null
                } ?: error("请选择页面内的具体图表")
                val metricConfig = target.s("metricId").takeIf(String::isNotBlank)?.let { mid ->
                    store.one("atlas_objects", mid)?.let { JSONObject(it.s("config", "{}")) }
                }
                val supported = supportedChartStylesForComponent(target, metricConfig)
                require(chart in supported) {
                    val names = supported.joinToString("、", transform = ::chartStyleLabel)
                    "当前图表不支持${chartStyleLabel(chart)}，仅支持$names"
                }
                target.put("chart",chart)
                return dispatch("atlas.updateObject",obj("id" to id,"config" to config))
                    .put("chart", chart)
                    .put("message", "已切换为${chartStyleLabel(chart)}")
            }
            "atlas.workflow" -> {
                val title = a.getString("title").trim(); require(title.isNotBlank()) { "请为工作流填写名称" }
                val spec=a.getJSONObject("spec").copyJson();val wfSteps = (spec.optJSONArray("steps") ?: JSONArray()).objects();require(wfSteps.size in 1..10);require(store.one("atlas_objects",spec.getString("triggerMetricId"))?.s("type")=="METRIC"){"触发指标不存在"}
                fun ensureNotBalanceMetric(metricId: String) {
                    val cfg = metricId.takeIf(String::isNotBlank)?.let { store.one("atlas_objects", it) }
                        ?.let { runCatching { JSONObject(it.s("config", "{}")) }.getOrNull() }
                    require(cfg?.s("role") != "balance") { "不能对实测余额设置自动扣款或写入规则" }
                }
                ensureNotBalanceMetric(spec.s("triggerMetricId"))
                wfSteps.forEach { wfStep ->
                    val wfArgs = wfStep.optJSONObject("args") ?: JSONObject()
                    ensureNotBalanceMetric(wfArgs.s("metricId"))
                    require(wfArgs.s("flow").lowercase() !in setOf("snapshot", "balance")) {
                        "不能对实测余额设置自动扣款或写入规则"
                    }
                }
                val id=a.s("id").ifBlank{uid()};require(id.length<=180);val before=store.one("atlas_workflows",id);spec.put("version",(before?.let{JSONObject(it.s("spec")).optInt("version",1)} ?: 0)+1)
                store.put("atlas_workflows",obj("id" to id,"title" to title,"spec" to spec.toString(),"enabled" to (before?.optInt("enabled") ?: 1)))
                return obj("id" to id,"workflowTitle" to title,"version" to spec.optInt("version"),"workflowSaved" to true,"message" to "已启用自动化工作流「$title」")
            }
            "atlas.setWorkflowStatus"->{val row=store.one("atlas_workflows",a.getString("id")) ?: error("工作流不存在");val enabled=a.getBoolean("enabled");store.put("atlas_workflows",row.put("enabled",if(enabled)1 else 0));return obj("id" to row.s("id"),"workflowTitle" to row.s("title"),"enabled" to enabled,"message" to if(enabled) "已开启工作流「${row.s("title")}」" else "已停用工作流「${row.s("title")}」")}
            "atlas.deleteWorkflow"->{store.remove("atlas_workflows",a.getString("id"));return obj("message" to "工作流已删除")}
            "time.start","time.pause","time.resume","time.stop" -> return timer(action,a)
            "reminder.save", "reminder.toggle", "reminder.delete", "reminder.list" -> return reminder(action, a)
            "time.occupied" -> return store.occupancy(a)
            "finance.dailySpending" -> return store.dailySpending(a.getString("from"),a.getString("to"))
            "finance.spendingShare" -> {
                val metrics=a.getJSONArray("metricIds")
                require(metrics.length() in 1..60)
                return store.spendingShare(a.getString("from"),a.getString("to"),
                    (0 until metrics.length()).map(metrics::getString).toSet())
            }
            "finance.recentTransferAudit" -> return store.recentTransferAudit()
            "finance.removeDuplicatePair" -> {
                val date=a.getString("date")
                val groups=store.duplicateExpenseGroups(date)
                val pair=groups.singleOrNull()?.takeIf{it.size==2}
                if(pair==null) return obj("duplicateRemoval" to true,"message" to if(groups.isEmpty()) "这一天没有两笔金额相同的支出"
                    else "找到多条金额相同的支出，请在时间轴核对后选择删除")
                pair.forEach{dispatch("atlas.deleteRecord",obj("id" to it.s("id")))}
                return obj("duplicateRemoval" to true,"message" to "已删除两笔 ${pair.first().s("amount")} 元支出","date" to date)
            }
            "finance.cashflow" -> {
                val metrics = a.optJSONArray("metricIds")?.let{items->(0 until items.length()).map(items::getString).toSet()}.orEmpty()
                val from=a.getString("from");val to=a.getString("to")
                return obj("cashflow" to JSONArray(store.cashflow(from,to,metrics)),"from" to from,"to" to to,
                    "onlyExpense" to a.optBoolean("onlyExpense"),"includeBasis" to a.optBoolean("includeBasis"))
            }
            "finance.balance" -> {
                val to = a.s("asOf", LocalDate.now().toString())
                val accountRef = a.s("account").trim()
                val explicitSnap = a.s("snapshotMetricId").trim()
                val explicitChanges = a.optJSONArray("changeMetricIds")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                }.orEmpty()
                if (explicitSnap.isNotBlank() && explicitChanges.isNotEmpty()) {
                    require(explicitChanges.distinct().size == explicitChanges.size) { "账户变化指标重复" }
                    return store.computeAccountBalance(explicitSnap, explicitChanges, to, accountRef, includeChangeDetails = true)
                        .put("balanceRequest", a.copyJson())
                        .put("asOf", to)
                }
                val requestedId = a.s("accountMetricId").trim().ifBlank { explicitSnap }
                val resolved = store.resolveAccount(requestedId.ifBlank { accountRef })
                if (resolved.isAmbiguous) {
                    return obj(
                        "balanceProjection" to true,
                        "hasAnchor" to false,
                        "account" to resolved.name.ifBlank { accountRef },
                        "asOf" to to,
                        "status" to "ambiguous",
                        "value" to null,
                        "balanceRequest" to a.copyJson(),
                        "duplicateSnapshotIds" to JSONArray(resolved.duplicateSnapshotIds),
                        "reason" to "「${resolved.name.ifBlank { accountRef }}」匹配多个账户"
                    )
                }
                if (resolved.unitMismatch) {
                    return obj(
                        "balanceProjection" to true,
                        "hasAnchor" to false,
                        "account" to resolved.name.ifBlank { accountRef },
                        "asOf" to to,
                        "status" to "unit_mismatch",
                        "value" to null,
                        "balanceRequest" to a.copyJson(),
                        "reason" to "账户「${resolved.name.ifBlank { accountRef }}」使用其他币种"
                    )
                }
                val metricId = resolved.snapshotMetric?.s("id") ?: resolved.ledgerMetrics.firstOrNull()?.s("id")
                if (metricId == null) {
                    return obj("balanceProjection" to true, "asOf" to to, "account" to accountRef,
                        "liveBalance" to a.s("asOf").isBlank(), "value" to null, "reason" to "找不到对应的账户",
                        "balanceRequest" to a.copyJson())
                }
                return store.projectAccountMetric(metricId, to, includeChangeDetails = true)
                    .put("balanceRequest", obj("accountMetricId" to metricId, "asOf" to a.s("asOf").ifBlank { null }))
                    .put("liveBalance", a.s("asOf").isBlank())
            }
            "finance.overview" -> {
                val to = a.s("asOf", LocalDate.now().toString())
                val (accounts, groups) = store.financialOverview(to)
                var total = BigDecimal.ZERO
                var valuedCount = 0
                val cleanAccounts = JSONArray()
                accounts.forEach { acc ->
                    val bal = acc.s("computedBalance").toBigDecimalOrNull()
                    val unit = acc.s("unit", "元")
                    val name = acc.s("displayName").ifBlank { acc.s("name") }
                    val title = acc.s("title").ifBlank { name }
                    if (bal != null && (unit == "元" || Units.currency(unit) == "CNY")) {
                        total = total.add(bal)
                        valuedCount++
                    }
                    cleanAccounts.put(
                        obj(
                            "name" to name,
                            "title" to title,
                            "metricId" to acc.s("snapshotMetricId").ifBlank { acc.s("accountKey") },
                            "balance" to acc.opt("computedBalance"),
                            "unit" to unit,
                            "asOf" to acc.s("asOf"),
                            "anchorDate" to acc.opt("anchorDate"),
                            "status" to acc.s("status")
                        )
                    )
                }
                val defaultGroupTotal = groups.firstOrNull { it.s("groupId") == "implicit:default" }?.opt("total")
                val effectiveTotal = defaultGroupTotal?.toString()?.toBigDecimalOrNull() ?: total
                return obj(
                    "financialOverview" to true,
                    "asOf" to to,
                    "totalAssets" to if (valuedCount > 0) effectiveTotal.stripTrailingZeros().toPlainString() else null,
                    "unit" to "元",
                    "accountCount" to accounts.size,
                    "accounts" to cleanAccounts
                )
            }
            "finance.transfer" -> {
                val from = a.s("fromMetricId").ifBlank {
                    val ref = a.s("fromAccount").trim()
                    require(ref.isNotBlank()) { "请指定转出账户" }
                    store.findOrCreateAccountLedgerMetric(ref) { tbl, row -> store.put(tbl, row) }.first
                }
                val to = a.s("toMetricId").ifBlank {
                    val ref = a.s("toAccount").trim()
                    require(ref.isNotBlank()) { "请指定转入账户" }
                    store.findOrCreateAccountLedgerMetric(ref) { tbl, row -> store.put(tbl, row) }.first
                }
                require(from != to) { "转出和转入需要是不同的账户" }
                val f=store.config(from);val t=store.config(to)
                require(f.s("kind")=="CHANGE" && t.s("kind")=="CHANGE" && Units.currency(f.s("unit"))=="CNY" &&
                    sameAccountUnit(f.s("unit"),t.s("unit"))){"转账需要人民币账户"}
                val amount=decimal(a.getString("amount"));require(amount>BigDecimal.ZERO)
                val credit=Units.convert(amount,f.s("unit"),t.s("unit"))
                val zone = a.s("zone").ifBlank { ZoneId.systemDefault().id }
                ZoneId.of(zone)
                val occurred = a.s("occurredAt").ifEmpty { null }?.let { parseIsoInstant(it).toString() }
                val date = a.s("date").ifBlank {
                    occurred?.let { Instant.parse(it).atZone(ZoneId.of(zone)).toLocalDate().toString() } ?: LocalDate.now().toString()
                }
                if (occurred != null) {
                    require(Instant.parse(occurred).atZone(ZoneId.of(zone)).toLocalDate().toString() == date) {
                        "转账发生时刻与日期不一致"
                    }
                }
                val e=event(raw,date=date,occurred=occurred,zone=zone)
                record(obj("metricId" to from,"value" to (-amount).toPlainString(),"date" to date,"occurredAt" to occurred,"zone" to zone,"eventId" to e,"fields" to obj("flow" to "transfer","transferGroup" to e)),raw,false)
                record(obj("metricId" to to,"value" to credit.toPlainString(),"date" to date,"occurredAt" to occurred,"zone" to zone,"eventId" to e,"fields" to obj("flow" to "transfer","transferGroup" to e)),raw,false)
                return obj("eventId" to e,"netChange" to "0","transferAmount" to amount.toPlainString(),"unit" to f.s("unit"),
                    "fromMetricId" to from,"toMetricId" to to,"date" to date,"occurredAt" to occurred)
            }
            "atlas.capabilities" -> return obj("actions" to JSONObject(catalog))
            "atlas.navigate" -> return obj("page" to a.s("page","spaces"),"objectId" to a.s("objectId"))
            "atlas.correlation" -> {
                val from=a.getString("from")
                val to=a.getString("to")
                fun byDay(id:String):Map<String,Double> = store.dailySeries(id,from,to)
                    .filter{it.optLong("missingCount")==0L}
                    .mapNotNull{point->point.s("value").toDoubleOrNull()?.takeIf{it.isFinite()}?.let{point.s("date") to it}}.toMap()
                val first=a.getString("xMetricId")
                val second=a.getString("yMetricId")
                require(first!=second){"请选择两个不同指标"}
                val x=byDay(first);val y=byDay(second);val pairs=x.keys.intersect(y.keys).map{x.getValue(it) to y.getValue(it)}
                return obj("pearson" to MathEngine.pearson(pairs),"samplePairs" to pairs.size,"from" to from,"to" to to,
                    "definition" to "按天配对，只纳入两个指标都有完整数值的日期。相关性不表明因果。")
            }
            else -> throw CapabilityMissing(action)
        }
    }
    private fun sameAccountUnit(from:String,to:String):Boolean =
        Units.currency(from)==Units.currency(to)
    private fun event(raw:String,id:String=uid(),date:String?=null,occurred:String?=null,zone:String=ZoneId.systemDefault().id,source:String="workspace"):String {
        require(id.length<=120 && raw.length<=100000);if(store.one("atlas_events",id)!=null)return id
        if(date!=null)LocalDate.parse(date);ZoneId.of(zone);if(occurred!=null)require(parseIsoInstant(occurred).atZone(ZoneId.of(zone)).toLocalDate().toString()==date){"事件发生时刻与日期不一致"}
        val t=now();store.put("atlas_events",obj("id" to id,"raw_input" to raw,"source" to source,"created_at" to t,"updated_at" to t,"zone" to zone,"local_date" to date,"occurred_at" to occurred,"precision" to if(occurred!=null) "INSTANT" else if(date!=null) "DATE" else "UNKNOWN"));return id
    }
    private fun isAbsoluteBalanceIntent(args: JSONObject, config: JSONObject, metricTitle: String): Boolean {
        val flow = args.s("flow").trim().lowercase()
        val fields = args.optJSONObject("fields")
        val recTitle = args.s("recordTitle")
        return flow in setOf("snapshot", "balance") ||
            fields?.optBoolean("_balanceSnapshot") == true ||
            (config.s("role") == "accountChange" &&
                Regex("(?:实测|实际|盘点|目前|现在).{0,4}余额|余额实测").containsMatchIn(recTitle))
    }

    private fun record(a:JSONObject,raw:String,runWorkflow:Boolean=true):JSONObject {
        var metric=a.getString("metricId");var owner=store.one("atlas_objects",metric) ?: error("指标不存在");require(owner.s("type")=="METRIC" && owner.optInt("archived")==0)
        val initialCfg = JSONObject(owner.s("config"))
        require(initialCfg.isNull("calculation")) { "请修改关联指标的来源记录" }
        val redirectAccount = a.s("_redirectBalanceAccount").trim().ifBlank {
            if (isAbsoluteBalanceIntent(a, initialCfg, owner.s("title")) &&
                (initialCfg.s("role") != "balance" || initialCfg.s("kind") != "SNAPSHOT")
            ) normalizeAccountBaseName(a.s("account").ifBlank { owner.s("title") }) else ""
        }
        if (redirectAccount.isNotBlank()) {
            val (snapId, _) = store.findOrCreateAccountSnapshotMetric(redirectAccount) { tbl, row ->
                store.put(tbl, row)
            }
            metric = snapId
            a.put("metricId", snapId)
            a.remove("_redirectBalanceAccount")
            a.remove("flow")
            owner = store.one("atlas_objects", metric) ?: error("余额指标创建失败")
        }
        val plugin=owner.s("plugin_id");if(plugin.isNotEmpty()) require(store.query("SELECT id FROM atlas_plugins WHERE plugin_id=? AND status='ACTIVE'",arrayOf(plugin)).isNotEmpty()) {"请先启用插件"}
        val c=JSONObject(owner.s("config"));val kind=c.getString("kind");val date=a.s("date",LocalDate.now().toString());LocalDate.parse(date)
        val fields=(a.optJSONObject("fields") ?: JSONObject()).copyJson()
        if (c.s("role") == "balance") {
            fields.remove("flow"); fields.remove("_balanceSnapshot"); fields.remove("_accountAutoLeg"); fields.remove("_linkedCategoryRecordId")
        } else if (a.s("flow").isNotBlank() && fields.s("flow").isBlank()) {
            fields.put("flow", a.s("flow"))
        } else if (c.s("role") in setOf("income", "expense") && fields.s("flow").isBlank()) {
            fields.put("flow", c.s("role"))
        }
        val sourceIdx = a.optInt("sourceImageIndex", fields.optInt("sourceImageIndex", 0))
        val sourceExcerpt = a.s("sourceExcerpt").ifBlank { fields.s("sourceExcerpt") }.trim()
        val sourceTimeExcerpt = a.s("sourceTimeExcerpt").ifBlank { fields.s("sourceTimeExcerpt") }.trim()
        fields.remove("sourceImageIndex")
        fields.remove("sourceExcerpt")
        fields.remove("sourceTimeExcerpt")
        if (sourceIdx > 0) fields.put("_sourceImageIndex", sourceIdx)
        if (sourceExcerpt.isNotBlank()) fields.put("_sourceExcerpt", sourceExcerpt.take(4000))
        fields.put("_unitVersion", c.optInt("unitVersion", 0))
        fields.put("_schemaRevision", owner.optLong("revision", 1))
        if (sourceTimeExcerpt.isNotBlank()) fields.put("_sourceTimeExcerpt", sourceTimeExcerpt.take(4000))
        a.s("recordTitle").trim().takeIf(String::isNotBlank)?.let { fields.put("_recordTitle", it.take(120)) }
        validateFields(c,fields,a.optBoolean("allowIncomplete"));if(a.optBoolean("allowIncomplete"))fields.put("_incomplete",true)
        val rawValue = recordValue(a, fields, c, owner.s("title"))
        val value = if (rawValue != null && kind == "SNAPSHOT" && (a.optBoolean("cumulativeIncrement") || fields.optBoolean("_cumulativeIncrement"))) {
            val prev = store.query(
                "SELECT value, fields_json FROM atlas_facts WHERE metric_id=? AND local_date=? AND deleted=0 AND value IS NOT NULL ORDER BY COALESCE(occurred_at, created_at) DESC, created_at DESC, rowid DESC LIMIT 1",
                arrayOf(metric, date)
            ).firstOrNull()?.let { row ->
                safeResolveRecordValue(row.s("value").toBigDecimalOrNull(), JSONObject(row.s("fields_json", "{}")), c).value
            } ?: BigDecimal.ZERO
            fields.put("增量", "+${rawValue.stripTrailingZeros().toPlainString()} ${c.s("unit")}".trim())
            fields.remove("_cumulativeIncrement")
            prev + rawValue
        } else rawValue
        if (c.s("role") in setOf("income","expense","balance","accountChange") && value != null) {
            fields.put("_minorUnits", value.movePointRight(value.scale()).toBigIntegerExact().toString())
        }
        val start=a.s("startAt").ifEmpty{null}?.let { parseIsoInstant(it).toString() };val end=a.s("endAt").ifEmpty{null}?.let { parseIsoInstant(it).toString() };val occurred=a.s("occurredAt").ifEmpty{null}?.let { parseIsoInstant(it).toString() };val zone=a.s("zone").ifBlank{ZoneId.systemDefault().id};ZoneId.of(zone)
        if(start!=null){
            val zoneObj=ZoneId.of(zone)
            val startDate=Instant.parse(start).atZone(zoneObj).toLocalDate()
            val endDate=end?.let{Instant.parse(it).atZone(zoneObj).toLocalDate()} ?: startDate
            val chosen=LocalDate.parse(date)
            require(chosen in startDate.minusDays(1)..endDate){"时段日期与起止时间跨度不匹配"}
        }
        if(occurred!=null) {require(Instant.parse(occurred).atZone(ZoneId.of(zone)).toLocalDate().toString()==date){"发生时刻与日期不一致"}}
        val e=a.s("eventId").ifEmpty{event(raw,date=date,occurred=occurred,zone=zone)}
        require(store.one("atlas_events",e)!=null)
        val id=a.s("recordId").ifEmpty{uid()}
        require(id.length<=120 && store.one("atlas_facts",id)==null){"记录标识不可用"}
        val t=now()
        // Attach account ownership directly onto the single canonical user fact instead of spawning mirror _accountAutoLeg rows.
        val explicitAccountProvided = a.has("accountMetricId") || a.has("account") || fields.has("account")
        val explicitAccountRef = a.s("accountMetricId").ifBlank { a.s("account") }.ifBlank { fields.s("account") }.trim()
        val optedOutOfDefaultAccount = a.optBoolean("noDefaultAccount") ||
            (explicitAccountProvided && (explicitAccountRef.isBlank() || explicitAccountRef.equals("none", ignoreCase = true) || explicitAccountRef == "无"))
        val accountRef = when {
            optedOutOfDefaultAccount -> ""
            explicitAccountRef.isNotBlank() -> explicitAccountRef
            c.s("role") in setOf("income", "expense") && fields.s("flow") != "transfer" ->
                store.resolveConfiguredDefaultAccountRef(c.s("role"))
            else -> ""
        }
        if (optedOutOfDefaultAccount) {
            fields.remove("account")
            fields.remove("_accountMetricId")
        }
        if (accountRef.isNotBlank() && c.s("role") in setOf("income", "expense") && fields.s("flow") != "transfer") {
            val (ledgerMetricId, accountName) = store.findOrCreateAccountLedgerMetric(accountRef) { tbl, row ->
                store.put(tbl, row)
            }
            fields.put("account", accountName)
            fields.put("_accountMetricId", ledgerMetricId)
        }
        val fact=obj("id" to id,"event_id" to e,"metric_id" to metric,"kind" to kind,"value" to value?.toPlainString(),"local_date" to date,"occurred_at" to occurred,"start_at" to start,"end_at" to end,"precision" to if(start!=null) "INTERVAL" else if(occurred!=null) "INSTANT" else "DATE","zone" to zone,"fields_json" to fields.toString(),"deleted" to 0,"revision" to 1,"created_at" to t,"updated_at" to t)
        store.put("atlas_facts",fact);indexFields(fact)
        val triggeredWorkflows = JSONArray()
        if (runWorkflow) store.query("SELECT * FROM atlas_workflows WHERE enabled=1 LIMIT 100").forEach { w ->
            val spec = JSONObject(w.s("spec"))
            if (spec.s("triggerMetricId") == metric) {
                val vars = fields.keys().asSequence().mapNotNull { k -> fields.s(k).toBigDecimalOrNull()?.let { k to it } }.toMap() +
                    listOfNotNull(value?.let { "value" to it }).toMap()
                if (!spec.has("condition") || Expressions.eval(spec.getJSONObject("condition"), vars) > BigDecimal.ZERO) {
                    val wfExecuted = JSONArray()
                    (spec.optJSONArray("steps") ?: JSONArray()).objects().forEach { step ->
                        val actionId = step.s("actionId")
                        require(actionId in setOf("atlas.createObject","atlas.updateObject","atlas.layout","atlas.relate","atlas.record","atlas.report")) { "工作流动作未获授权" }
                        val rawStepArgs = step.optJSONObject("args") ?: JSONObject()
                        val resolved = resolve(rawStepArgs, mapOf("record" to obj("id" to id,"metricId" to metric,"value" to value?.toPlainString(),"date" to date,"eventId" to e,"fields" to fields))) as JSONObject
                        if (actionId == "atlas.record") {
                            if (resolved.s("date").isBlank()) resolved.put("date", date)
                            val targetMetricId = resolved.s("metricId")
                            val targetRole = targetMetricId.takeIf(String::isNotBlank)?.let { store.one("atlas_objects", it) }
                                ?.let { runCatching { JSONObject(it.s("config", "{}")) }.getOrNull()?.s("role") }.orEmpty()
                            require(targetRole != "balance" && resolved.s("flow").lowercase() !in setOf("snapshot", "balance")) {
                                "不能对实测余额设置自动扣款或写入规则"
                            }
                            val created = record(resolved, raw, false)
                            wfExecuted.put(
                                obj(
                                    "actionId" to actionId,
                                    "recordId" to created.s("id"),
                                    "metricTitle" to created.s("metricTitle"),
                                    "displayValue" to created.s("displayValue"),
                                    "date" to created.s("date")
                                )
                            )
                        } else {
                            val out = dispatch(actionId, resolved, raw)
                            wfExecuted.put(obj("actionId" to actionId, "id" to out.s("id"), "message" to out.s("message")))
                        }
                    }
                    triggeredWorkflows.put(obj("workflowId" to w.s("id"), "workflowTitle" to w.s("title"), "executed" to wfExecuted))
                }
            }
        }
        val autoCompletedPlans = if (runWorkflow) {
            runCatching {
                store.autoCheckPlansForRecord(
                    metricId = metric,
                    metricTitle = owner.s("title"),
                    metricKind = kind,
                    metricUnit = c.s("unit"),
                    factDate = date,
                    factValue = value
                )
            }.getOrDefault(emptyList())
        } else emptyList()
        return recordOutputReceipt(
            id = id, eventId = e, metricId = metric, metricTitle = owner.s("title"),
            value = value, config = c, date = date, fields = fields,
            startAt = start, endAt = end, zone = zone, occurredAt = occurred,
            triggeredWorkflows = triggeredWorkflows.takeIf { it.length() > 0 }
        ).apply {
            if (autoCompletedPlans.isNotEmpty()) {
                put("autoCompletedPlans", JSONArray(autoCompletedPlans))
            }
        }
    }
    private fun indexFields(f:JSONObject) {
        val fields=JSONObject(f.s("fields_json"));store.query("SELECT id,field_id FROM atlas_fields WHERE fact_id=?",arrayOf(f.s("id"))).filter{!fields.has(it.s("field_id"))}.forEach{store.remove("atlas_fields",it.s("id"))};fields.keys().forEach{k->store.put("atlas_fields",obj("id" to "${f.s("id")}:$k","fact_id" to f.s("id"),"field_id" to k,"value" to fields.s(k),"type" to if(fields.s(k).toBigDecimalOrNull()!=null) "decimal" else "text"))}
    }
    private fun reminderDefinition(
        args: JSONObject, previous: JSONObject?, now: Instant = Instant.now(), checkFuture: Boolean = true
    ): JSONObject {
        val title = args.s("title", previous?.s("title").orEmpty()).trim()
        require(title.length in 1..160) { "请填写提醒内容，最多 160 个字" }
        val zone = ZoneId.of(args.s("zone", previous?.s("zone").orEmpty()).ifBlank { ZoneId.systemDefault().id })
        val rawTime = args.s("time", previous?.s("local_time").orEmpty()).trim()
        val timeMatch = Regex("^(\\d{1,2}):(\\d{2})(?::\\d{2})?$").matchEntire(rawTime)
        require(timeMatch != null) { "请指定要提醒的时间" }
        val normalizedClock = "${timeMatch.groupValues[1].padStart(2, '0')}:${timeMatch.groupValues[2]}"
        val clock = LocalTime.parse(normalizedClock)
        val repeatRule = args.s("repeatRule", previous?.s("repeat_rule").orEmpty()).trim().uppercase()
        val daily = if (repeatRule.isNotBlank()) false else args.optBoolean("daily", previous?.optInt("daily") == 1)
        val recurring = daily || repeatRule.isNotBlank()
        val metricId = args.s("metricId", previous?.s("metric_id").orEmpty()).trim()
        val quickValue = args.s("quickValue", previous?.s("quick_value").orEmpty()).trim()
        val alarmMode = args.optBoolean("alarmMode", previous?.optInt("alarm_mode", 1) != 0)
        val date = LocalDate.parse(args.s("date", previous?.s("local_date").orEmpty()).ifBlank { now.atZone(zone).toLocalDate().toString() })
        require(!checkFuture || recurring || reminderNextMoment(date, clock, zone, daily, repeatRule, now) > now) { "提醒时间已经过去，请选一个未来的时间" }
        return obj(
            "id" to (previous?.s("id") ?: uid()), "title" to title, "local_date" to date.toString(),
            "local_time" to clock.toString(), "zone" to zone.id, "daily" to if (daily) 1 else 0,
            "repeat_rule" to repeatRule, "metric_id" to metricId, "quick_value" to quickValue,
            "alarm_mode" to if (alarmMode) 1 else 0, "enabled" to 1,
            "created_at" to (previous?.s("created_at") ?: now.toString()), "updated_at" to now.toString()
        )
    }

    private fun reminder(action: String, args: JSONObject): JSONObject {
        if (action == "reminder.list") return obj("reminders" to JSONArray(store.reminders()))
        val id = args.s("id")
        val previous = if (id.isBlank()) null else store.one("atlas_reminders", id) ?: error("这条提醒已不存在")
        return when (action) {
            "reminder.save" -> {
                val reminder = reminderDefinition(args, previous)
                store.put("atlas_reminders", reminder)
                obj("reminder" to reminder, "message" to "提醒已保存")
            }
            "reminder.toggle" -> {
                requireNotNull(previous)
                val enabled = args.getBoolean("enabled")
                if (enabled && !isReminderRecurring(previous)) {
                    val scheduled = LocalDate.parse(previous.s("local_date")).atTime(LocalTime.parse(previous.s("local_time")))
                        .atZone(ZoneId.of(previous.s("zone"))).toInstant()
                    require(scheduled > Instant.now()) { "原提醒时间已过，请修改时间后再开启" }
                }
                store.put("atlas_reminders", previous.put("enabled", if (enabled) 1 else 0).put("updated_at", now()))
                obj("message" to if (enabled) "提醒已开启" else "提醒已关闭", "reminderEnabled" to enabled)
            }
            else -> {
                requireNotNull(previous)
                store.remove("atlas_reminders", id)
                obj("message" to "提醒已删除")
            }
        }
    }

    private fun timer(action:String,a:JSONObject):JSONObject {
        if (action == "time.start") {
            var metric = a.s("metricId")
            if (metric.isBlank()) {
                val title = a.s("title").trim()
                require(title.isNotBlank()) { "请说明要为哪项活动开始计时" }
                val existing = store.query(
                    "SELECT id, config FROM atlas_objects WHERE type='METRIC' AND archived=0 AND title=?",
                    arrayOf(title)
                )
                val alloc = existing.firstOrNull {
                    runCatching { JSONObject(it.s("config", "{}")).s("kind") == "ALLOCATION" }.getOrDefault(false)
                }
                metric = alloc?.s("id") ?: dispatch(
                    "atlas.createObject",
                    obj("type" to "METRIC", "title" to title, "reuseMetric" to true,
                        "config" to obj("kind" to "ALLOCATION", "unit" to "小时", "aggregate" to "UNION_DURATION"))
                ).getString("id")
            }
            require(store.config(metric).s("kind") == "ALLOCATION") { "请选择时长类指标开始计时" }
            val running = store.query("SELECT id FROM atlas_timers WHERE metric_id = ? AND state != 'STOPPED' LIMIT 1", arrayOf(metric))
            require(running.isEmpty()) { "这项活动已有计时" }
            val minutes = if (a.has("reminderMinutes")) {
                a.s("reminderMinutes").toIntOrNull()?.takeIf { it in 0..1440 }
                    ?: error("提醒时间应为 1 至 1440 分钟，也可选择不提醒")
            } else store.timerReminderMinutes(metric) ?: 0
            val id = uid()
            val start = now()
            store.put("atlas_timers", obj(
                "id" to id, "metric_id" to metric, "state" to "RUNNING", "periods" to "[]",
                "running_at" to start, "zone" to ZoneId.systemDefault().id, "created_at" to start,
                "elapsed_start" to android.os.SystemClock.elapsedRealtime(), "reminder_minutes" to minutes,
                "boot_count" to android.provider.Settings.Global.getInt(store.appContext.contentResolver, "boot_count", 0)
            ))
            return obj("id" to id, "timerStarted" to true, "minutes" to minutes)
        }
        val timer=store.one("atlas_timers",a.getString("timerId")) ?: error("计时不存在");require(timer.s("state")!="STOPPED");val periods=JSONArray(timer.s("periods"));val running=timer.s("running_at")
        if(action=="time.resume") {require(timer.s("state")=="PAUSED");timer.put("state","RUNNING");timer.put("running_at",now());timer.put("elapsed_start",android.os.SystemClock.elapsedRealtime());timer.put("boot_count",android.provider.Settings.Global.getInt(store.appContext.contentResolver,"boot_count",0))}
        else {if(running.isNotEmpty()){val sameBoot=timer.optInt("boot_count",-1)==android.provider.Settings.Global.getInt(store.appContext.contentResolver,"boot_count",0);val end=if(sameBoot && !timer.isNull("elapsed_start")) Instant.parse(running).plusMillis((android.os.SystemClock.elapsedRealtime()-timer.getLong("elapsed_start")).coerceAtLeast(0)) else maxOf(Instant.parse(running),Instant.now());periods.put(obj("start" to running,"end" to end.toString()))};if(action=="time.stop"){val trimMin=a.optInt("trimMinutes",0).coerceAtLeast(0);if(trimMin>0){val trimmed=trimTimerPeriods(periods.objects().map{Instant.parse(it.s("start")) to Instant.parse(it.s("end"))},trimMin*60L);while(periods.length()>0)periods.remove(0);trimmed.forEach{(s,e)->periods.put(obj("start" to s.toString(),"end" to e.toString()))}}};timer.put("periods",periods.toString());timer.put("running_at",JSONObject.NULL);timer.put("state",if(action=="time.stop") "STOPPED" else "PAUSED")}
        store.put("atlas_timers",timer)
        if(action=="time.stop") {
            val e=event("计时记录")
            val owner=store.one("atlas_objects",timer.s("metric_id")) ?: error("对象不存在")
            val config=JSONObject(owner.s("config"))
            val sleep=isSleepMetric(owner.s("title"),config)
            val zone=ZoneId.of(timer.s("zone"))
            periods.objects().forEach{p->
                val start=Instant.parse(p.getString("start"));val end=Instant.parse(p.getString("end"))
                val seconds=secondsBetween(start,end);val amount=Units.convert(seconds,"s",config.s("unit"))
                val factDate=if(sleep) Instant.parse(timer.s("created_at")).atZone(zone).toLocalDate() else start.atZone(zone).toLocalDate()
                record(obj("eventId" to e,"metricId" to timer.s("metric_id"),"date" to factDate.toString(),"zone" to zone.id,"value" to amount.toPlainString(),"startAt" to start.toString(),"endAt" to end.toString()),"计时记录",false)
            }
        }
        val result = obj("id" to timer.s("id"),"state" to timer.s("state"))
        if(action=="time.stop") {
            val unit=store.config(timer.s("metric_id")).s("unit")
            val seconds=MathEngine.sum(periods.objects().map{p->secondsBetween(Instant.parse(p.s("start")),Instant.parse(p.s("end")))})
            result.put("duration",Units.convert(seconds,"s",unit).stripTrailingZeros().toPlainString()).put("unit",unit)
        }
        return result
    }

    private fun normalizePlanRecordTimes(args: JSONObject) {
        val zone = ZoneId.of(args.s("zone").ifBlank { ZoneId.systemDefault().id })
        val fallbackDate = runCatching { LocalDate.parse(args.s("date")) }.getOrDefault(LocalDate.now())
        val startRaw = args.s("startAt")
        val startInstant = if (startRaw.isNotBlank()) normalizeInstantArg(startRaw, fallbackDate, zone) else null
        if (startRaw.isNotBlank()) {
            require(startInstant != null) { "请核对开始时刻格式" }
            args.put("startAt", startInstant.toString())
        }
        val endRaw = args.s("endAt")
        if (endRaw.isNotBlank()) {
            val endInstant = normalizeInstantArg(endRaw, fallbackDate, zone, afterInstant = startInstant)
            require(endInstant != null) { "请核对结束时刻格式" }
            args.put("endAt", endInstant.toString())
        }
        val occRaw = args.s("occurredAt")
        if (occRaw.isNotBlank()) {
            val occInstant = normalizeInstantArg(occRaw, fallbackDate, zone)
            require(occInstant != null) { "请核对发生时刻格式" }
            args.put("occurredAt", occInstant.toString())
            // 若发生时刻已包含明确日期，自动与 local_date 对齐，避免跨午夜/时区误触发不一致报错
            val occDate = occInstant.atZone(zone).toLocalDate().toString()
            if (args.s("date") != occDate) {
                args.put("date", occDate)
            }
        }
    }

    private fun normalizePlanEditTimes(args: JSONObject, row: JSONObject) {
        val zone = ZoneId.of(args.s("zone").ifBlank { row.s("zone").ifBlank { ZoneId.systemDefault().id } })
        val baseDate = runCatching { LocalDate.parse(args.s("date")) }.getOrNull()
            ?: runCatching { LocalDate.parse(row.s("local_date")) }.getOrDefault(LocalDate.now())
        val startRaw = args.s("startAt")
        val startInstant = if (startRaw.isNotBlank()) normalizeInstantArg(startRaw, baseDate, zone) else {
            row.s("start_at").takeIf(String::isNotBlank)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        }
        if (startRaw.isNotBlank()) {
            require(startInstant != null) { "请核对开始时刻格式" }
            args.put("startAt", startInstant.toString())
        }
        val endRaw = args.s("endAt")
        if (endRaw.isNotBlank()) {
            val endFallback = startInstant?.atZone(zone)?.toLocalDate() ?: baseDate
            val endInstant = normalizeInstantArg(endRaw, endFallback, zone, afterInstant = startInstant)
            require(endInstant != null) { "请核对结束时刻格式" }
            args.put("endAt", endInstant.toString())
        }
        val occRaw = args.s("occurredAt")
        if (occRaw.isNotBlank()) {
            val occInstant = normalizeInstantArg(occRaw, baseDate, zone)
            require(occInstant != null) { "请核对发生时刻格式" }
            args.put("occurredAt", occInstant.toString())
        }
    }

    private fun recordOutputReceipt(
        id: String, eventId: String, metricId: String, metricTitle: String,
        value: BigDecimal?, config: JSONObject, date: String, fields: JSONObject,
        startAt: String?, endAt: String?, zone: String, occurredAt: String?,
        message: String? = null, updatedRecord: Boolean = false,
        triggeredWorkflows: JSONArray? = null
    ): JSONObject = buildRecordOutputReceipt(
        id, eventId, metricId, metricTitle, value, config, date, fields,
        startAt, endAt, zone, occurredAt, message, updatedRecord, triggeredWorkflows
    )
}
