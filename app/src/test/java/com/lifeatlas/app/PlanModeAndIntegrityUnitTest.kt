package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.time.LocalDate

class PlanModeAndIntegrityUnitTest {

    @Test
    fun monthlyGraceShieldWaivesFirstMissEachMonthAndRefreshesNextMonth() {
        val nov1 = LocalDate.of(2026, 11, 1)
        val nov3 = LocalDate.of(2026, 11, 3)
        val dec2 = LocalDate.of(2026, 12, 2)

        val plan = AtlasPlan(
            id = "p_read",
            title = "每日阅读 20 分钟",
            kind = PlanKind.DAILY,
            targetDate = nov1.toString(),
            rewardPoints = 20,
            penaltyPoints = 15
        )
        val ws0 = PlanWorkspaceData(points = 100, plans = listOf(plan))

        // 11-01（首漏）被月度星盾挡住，11-02（次漏）正常扣 15
        val s1 = PlanEngine.settleExpiredPlans(ws0, nov3)
        assertEquals(1, s1.graceWaivedCount)
        assertEquals(15, s1.totalDeducted)
        assertEquals(85, s1.workspace.points)
        assertFalse(s1.workspace.hasMonthlyGraceAvailable(nov3))
        assertTrue("2026-11" in s1.workspace.graceUsedMonths)

        // 到了 12 月：月度星盾自动刷新为可用
        assertTrue(s1.workspace.hasMonthlyGraceAvailable(dec2))
        val decPlan = s1.workspace.plans.single().copy(
            completedPeriods = (3..30).map { LocalDate.of(2026, 11, it).toString() },
            settledPeriods = s1.workspace.plans.single().settledPeriods + (3..30).map { LocalDate.of(2026, 11, it).toString() }
        )
        val wsBeforeDec = s1.workspace.copy(plans = listOf(decPlan))
        val s2 = PlanEngine.settleExpiredPlans(wsBeforeDec, dec2)
        // 12-01 首次漏卡享受 12 月星盾，0 扣分
        assertEquals(1, s2.graceWaivedCount)
        assertEquals(0, s2.totalDeducted)
        assertEquals(85, s2.workspace.points)
        assertTrue("2026-12" in s2.workspace.graceUsedMonths)
    }

    @Test
    fun vacationAndPlanFreezePreserveStreakWithoutPenalty() {
        val d1 = LocalDate.of(2026, 11, 10)
        val d2 = LocalDate.of(2026, 11, 11)
        val d3 = LocalDate.of(2026, 11, 12)
        val d4 = LocalDate.of(2026, 11, 13)
        val d5 = LocalDate.of(2026, 11, 14)

        val plan = AtlasPlan(
            id = "p_sleep",
            title = "23:00 早睡",
            kind = PlanKind.DAILY,
            targetDate = d1.toString(),
            rewardPoints = 20,
            penaltyPoints = 15,
            completedPeriods = listOf(d1.toString(), d2.toString()),
            settledPeriods = listOf(d1.toString(), d2.toString())
        )
        // 全局休假覆盖 d3..d4
        val wsVacation = PlanWorkspaceData(
            points = 100,
            plans = listOf(plan),
            vacationFromDate = d3.toString(),
            vacationUntilDate = d4.toString()
        )
        val settled = PlanEngine.settleExpiredPlans(wsVacation, d5)
        assertEquals(0, settled.totalDeducted)
        assertEquals(2, settled.excusedCount)
        assertEquals(100, settled.workspace.points)

        // d5 完成打卡后，跳过 d3、d4 请假日，连胜应保持并续接为 3 天（d1, d2, d5），绝不断裂也不虚增
        val doneD5 = PlanEngine.toggleOrAdvancePlan(settled.workspace, "p_sleep", d5)
        val updatedPlan = doneD5.workspace.plans.single()
        assertEquals(3, PlanEngine.currentStreak(updatedPlan, d5))
    }

    @Test
    fun multiDayAbsenceCapsPenaltiesAndGeneratesGentleCatchUpSummary() {
        val start = LocalDate.of(2026, 11, 1)
        val returnDay = LocalDate.of(2026, 11, 11) // 出差 10 天回来

        val p1 = AtlasPlan("p1", "早睡", kind = PlanKind.DAILY, targetDate = start.toString(), rewardPoints = 20, penaltyPoints = 25)
        val p2 = AtlasPlan("p2", "背单词", kind = PlanKind.DAILY, targetDate = start.toString(), rewardPoints = 20, penaltyPoints = 25)
        val ws = PlanWorkspaceData(points = 200, plans = listOf(p1, p2))

        val settled = PlanEngine.settleExpiredPlans(ws, returnDay)
        // 单计划最多扣 2 次 + 全应用总扣分封顶 60 星辉（绝不会连扣 20 次 = -500）
        assertTrue("总扣分必须严格受全局 60 封顶约束，实际=${settled.totalDeducted}", settled.totalDeducted <= PlanEngine.MAX_TOTAL_PENALTY_PER_SETTLE)
        assertEquals(1, settled.graceWaivedCount)
        assertTrue("超额漏卡必须进入温和封顶免扣", settled.cappedWaivedCount >= 10)
        assertNotNull("必须生成温和的「这几天小结」", settled.summary)
        assertTrue(settled.summary!!.hasVisibleContent)

        // 对被扣分的某一天执行「转为请假返还」：返还实际扣分并保连胜
        val firstFailed = settled.summary!!.items.first { it.status == PlanPeriodStatus.FAILED }
        val beforePoints = settled.workspace.points
        val excused = PlanEngine.excuseFailedPeriod(settled.workspace, firstFailed.planId, firstFailed.periodKey)
        assertEquals(firstFailed.deductedPoints, excused.delta)
        assertEquals(beforePoints + firstFailed.deductedPoints, excused.workspace.points)
    }

    @Test
    fun starlightLedgerNeverTruncatesAt180Entries() {
        val entries = (1..250).map { idx ->
            StarlightEntry(
                id = "e_$idx",
                planId = "p1",
                title = "第 $idx 次坚持",
                delta = 10,
                balanceAfter = idx * 10,
                reason = StarlightReason.COMPLETE,
                periodKey = "2026-11-01"
            )
        }
        val ws = PlanWorkspaceData(points = 2500, ledger = entries, ledgerTotalCount = 250)
        val roundTrip = PlanWorkspaceData.fromJson(ws.toJson().toString())
        assertEquals("账本流水不应再被截断在 180 条", 250, roundTrip.ledger.size)
        assertEquals(2500, roundTrip.points)
    }

    @Test
    fun autoMatchConditionEvaluatesOperatorsAndBoundsAccurately() {
        val base = AtlasPlan(
            id = "p_run",
            title = "运动 30 分钟",
            kind = PlanKind.DAILY,
            linkedMetricId = "m_sport",
            autoMatchOp = PlanAutoMatchOp.GTE,
            autoMatchThreshold = "30"
        )
        assertTrue(PlanEngine.matchesAutoCondition(base, BigDecimal("30")))
        assertTrue(PlanEngine.matchesAutoCondition(base, BigDecimal("45.5")))
        assertFalse(PlanEngine.matchesAutoCondition(base, BigDecimal("29.9")))
        assertFalse(PlanEngine.matchesAutoCondition(base, null))

        val anyPlan = base.copy(autoMatchOp = PlanAutoMatchOp.ANY, autoMatchThreshold = "")
        assertTrue(PlanEngine.matchesAutoCondition(anyPlan, null))

        val ltePlan = base.copy(autoMatchOp = PlanAutoMatchOp.LTE, autoMatchThreshold = "50")
        assertTrue(PlanEngine.matchesAutoCondition(ltePlan, BigDecimal("42")))
        assertFalse(PlanEngine.matchesAutoCondition(ltePlan, BigDecimal("51")))

        val unlinked = base.copy(linkedMetricId = "", autoMatchOp = PlanAutoMatchOp.NONE)
        assertFalse(PlanEngine.matchesAutoCondition(unlinked, BigDecimal("100")))
    }

    @Test
    fun timelineVisualSemanticsEliminateInternalJargonAndDifferentiateIncomeExpense() {
        val incomeRow = obj(
            "metric_title" to "微信红包",
            "value" to "7",
            "unit" to "元",
            "metric_config" to obj("kind" to "CHANGE", "role" to "income", "unit" to "元").toString(),
            "fields_json" to obj("flow" to "income").toString()
        )
        val incomeVisual = resolveRecordRowSemanticVisual(incomeRow)
        assertEquals(AtlasSymbol.Income, incomeVisual.symbol)
        assertEquals("收入", incomeVisual.categoryLabel)
        assertEquals(RecordFlowDirection.INCOME, resolveRecordFlowDirection(incomeRow))
        assertEquals("+7 元", recordDisplayValue(incomeRow))

        val expenseRow = obj(
            "metric_title" to "饮水",
            "value" to "-2.50",
            "unit" to "元",
            "metric_config" to obj("kind" to "CHANGE", "role" to "expense", "unit" to "元").toString(),
            "fields_json" to obj("flow" to "expense").toString()
        )
        val expenseVisual = resolveRecordRowSemanticVisual(expenseRow)
        assertEquals(AtlasSymbol.Expense, expenseVisual.symbol)
        assertEquals("支出", expenseVisual.categoryLabel)
        assertEquals(RecordFlowDirection.EXPENSE, resolveRecordFlowDirection(expenseRow))
        assertEquals("-2.50 元", recordDisplayValue(expenseRow))

        // 正数入库但标了 expense 角色也应统一显示负号
        val positiveExpenseRow = obj(
            "metric_title" to "午饭",
            "value" to "18",
            "unit" to "元",
            "metric_config" to obj("kind" to "CHANGE", "role" to "expense", "unit" to "元").toString(),
            "fields_json" to obj("flow" to "expense").toString()
        )
        assertEquals("-18 元", recordDisplayValue(positiveExpenseRow))

        val sleepRow = obj(
            "metric_title" to "睡眠",
            "value" to "380",
            "unit" to "分钟",
            "metric_config" to obj("kind" to "SNAPSHOT", "unit" to "分钟").toString(),
            "fields_json" to "{}"
        )
        val sleepVisual = resolveRecordRowSemanticVisual(sleepRow)
        assertEquals(AtlasSymbol.Duration, sleepVisual.symbol)
        assertEquals("时长", sleepVisual.categoryLabel)
        assertFalse("不得出现内部术语「当时值」", sleepVisual.categoryLabel.contains("当时值"))

        val balanceRow = obj(
            "metric_title" to "微信存款",
            "value" to "667.28",
            "unit" to "元",
            "metric_config" to obj("kind" to "SNAPSHOT", "role" to "balance", "unit" to "元").toString(),
            "fields_json" to "{}"
        )
        val balanceVisual = resolveRecordRowSemanticVisual(balanceRow)
        assertEquals("余额快照", balanceVisual.categoryLabel)
        assertEquals(RecordFlowDirection.BALANCE, resolveRecordFlowDirection(balanceRow))
    }

    @Test
    fun savableInsightCandidateExtractsOnlyQueryableResultsForCompactActionBar() {
        val queryResult = obj(
            "answer" to "本月共支出 42.50 元。",
            "steps" to obj(
                "s1" to obj(
                    "cashflow" to JSONArray(),
                    "_readRequest" to obj("action" to "finance.cashflow", "args" to obj("from" to "2026-11-01", "to" to "2026-11-30"))
                )
            )
        )
        val candidate = extractSavableInsightCandidate(queryResult, emptyList())
        assertNotNull(candidate)
        assertEquals("收支汇总洞察", candidate!!.first)

        val plainRecordResult = obj(
            "answer" to "已记入饮水 -2.50 元",
            "steps" to obj(
                "s1" to obj("id" to "f1", "eventId" to "e1", "metricId" to "m1", "value" to "-2.50")
            )
        )
        assertNull("普通记账不应出现存为洞察按钮", extractSavableInsightCandidate(plainRecordResult, emptyList()))
    }

    @Test
    fun dataIntegrityReportSummarizesPassWarnAndFailCleanly() {
        val healthy = DataIntegrityReport(
            checkedAt = "2026-11-29T10:00:00Z",
            items = listOf(
                IntegrityCheckItem("a", "账户余额", IntegrityCheckStatus.PASS, "一致"),
                IntegrityCheckItem("b", "时间轴与分析", IntegrityCheckStatus.PASS, "一致")
            )
        )
        assertTrue(healthy.isHealthy)
        assertFalse(healthy.hasCriticalFailure)
        assertTrue(healthy.headline.contains("一致"))

        val broken = DataIntegrityReport(
            checkedAt = "2026-11-29T10:00:00Z",
            items = listOf(
                IntegrityCheckItem("a", "账户余额", IntegrityCheckStatus.FAIL, "差额 7 元"),
                IntegrityCheckItem("b", "重名账户", IntegrityCheckStatus.WARN, "重名")
            )
        )
        assertFalse(broken.isHealthy)
        assertTrue(broken.hasCriticalFailure)
        assertEquals(1, broken.failCount)
        assertEquals(1, broken.warnCount)
    }

    @Test
    fun realConversationEvalDatasetContainsAtLeast35WellFormedCases() {
        val candidates = listOf(
            File("docs/eval-conversations.json"),
            File("../docs/eval-conversations.json")
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("必须存在真实对话回归语料库 docs/eval-conversations.json", file)
        val root = JSONObject(file!!.readText(Charsets.UTF_8))
        val cases = root.getJSONArray("cases")
        assertTrue("回归语料库应包含至少 35 句真实对话，实际=${cases.length()}", cases.length() >= 35)
        val ids = mutableSetOf<String>()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val id = c.getString("id")
            assertTrue("用例 ID 必须唯一: $id", ids.add(id))
            assertTrue("用例输入不能为空: $id", c.getString("input").isNotBlank())
            assertTrue("用例分类不能为空: $id", c.getString("category").isNotBlank())
            assertTrue("每个用例都应包含预期数据库断言: $id", c.getJSONArray("expectedDbAssertions").length() > 0)
        }
    }

    @Test
    fun planningContextForwardsPlanModeCriteriaAndRecurringBudgetToAi() {
        val rawCtx = obj(
            "objects" to JSONArray(),
            "planMode" to obj(
                "starlightPoints" to 120,
                "rank" to "晨星初现",
                "plans" to JSONArray().put(
                    obj(
                        "id" to "p_sleep",
                        "title" to "每天睡眠7小时",
                        "criteria" to "需截图",
                        "kind" to "daily",
                        "doneToday" to false
                    )
                )
            ),
            "recurringAndBudget" to obj(
                "monthlyBudgetCny" to "3000",
                "rules" to JSONArray().put(obj("id" to "r1", "title" to "房租", "amount" to "1800", "dayOfMonth" to 5))
            )
        )
        val modelCtx = PlanningContext(rawCtx).forModel()
        val pm = modelCtx.optJSONObject("planMode")
        assertNotNull("PlanningContext 必须把 planMode 透传给 AI", pm)
        assertEquals(120, pm!!.optInt("starlightPoints"))
        assertEquals("需截图", pm.getJSONArray("plans").getJSONObject(0).s("criteria"))

        val rb = modelCtx.optJSONObject("recurringAndBudget")
        assertNotNull("PlanningContext 必须把 recurringAndBudget 透传给 AI", rb)
        assertEquals("3000", rb!!.s("monthlyBudgetCny"))

        // 验证 AI 工具箱同时暴露全权限 manage_plans 与 manage_recurring
        val defs = AgentTools.definitions()
        val toolNames = (0 until defs.length()).map { defs.getJSONObject(it).getJSONObject("function").s("name") }.toSet()
        assertTrue("manage_plans" in toolNames)
        assertTrue("manage_recurring" in toolNames)
    }
}
