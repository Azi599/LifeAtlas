package com.lifeatlas.app

import android.content.ContentValues
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 隔离模拟器全场景真实渲染截图验收套件：
 * 覆盖晨曦浅色/深色/纯净白主题、首页欢迎与对话星标搜索、本地智能简报、
 * 星图双轴关联、时间轴星轨与照片墙、全屏构成主义报告、全屏专注计时器与提醒周期。
 */
class VisualShowcaseTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test
    fun captureFullConstructivistShowcase() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val today = LocalDate.now()

        // 1. 清理残留运行中计时器，然后截晨曦默认空态首页
        runBlocking {
            vm.store.query("SELECT id FROM atlas_timers WHERE state != 'STOPPED'").forEach { t ->
                runCatching { vm.actions.single("time.stop", obj("timerId" to t.s("id"))) }
            }
            vm.action("atlas.resetTheme", obj(), "恢复晨曦默认").join()
            vm.clearConversation().join()
        }
        rule.waitForIdle()
        capture("01-home-aurora-light-empty.png")

        // 2. 切深色截星夜晨曦空态首页
        runBlocking { vm.action("atlas.setAppearance", obj("mode" to "dark"), "深色模式").join() }
        rule.waitForIdle()
        capture("02-home-aurora-dark-empty.png")

        // 2b. 切纯净白截纯净白空态首页
        runBlocking { vm.action("atlas.setAppearance", obj("themeId" to "white", "mode" to "light"), "纯净白").join() }
        rule.waitForIdle()
        capture("02b-home-white-empty.png")

        // 3. 切回晨曦浅色并种入丰富合成数据（资产、流水、连续打卡、久未实测、关联双指标、动态报告、计时器）
        runBlocking { vm.action("atlas.resetTheme", obj(), "晨曦浅色").join() }
        fun metric(title: String, kind: String, unit: String, role: String = "", aggregate: String = "SUM"): String {
            val cfg = obj("kind" to kind, "unit" to unit, "aggregate" to aggregate)
            if (role.isNotBlank()) cfg.put("role", role)
            return vm.actions.single("atlas.createObject", obj("type" to "METRIC", "title" to title, "config" to cfg))
                .getJSONObject("steps").getJSONObject("result").s("id")
        }
        val cash = metric("现金钱包", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val bank = metric("招商储蓄卡", "SNAPSHOT", "元", role = "balance", aggregate = "LAST_SNAPSHOT")
        val dining = metric("餐饮消费", "CHANGE", "元", role = "expense")
        val sleep = metric("夜间睡眠", "SNAPSHOT", "小时", aggregate = "MEAN")
        val focus = metric("深度专注", "ALLOCATION", "小时", aggregate = "UNION_DURATION")

        // 久未实测的现金钱包（35 天前）+ 近期储蓄卡实测，确保触发本地简报「余额核对」
        vm.actions.single("atlas.record", obj("metricId" to cash, "value" to "1850.50", "date" to today.minusDays(35).toString()))
        vm.actions.single("atlas.record", obj("metricId" to bank, "value" to "42680.00", "date" to today.minusDays(2).toString()))
        // 一笔待补金额，触发本地简报「待补全」
        vm.actions.single("atlas.record", obj("metricId" to dining, "date" to today.minusDays(1).toString(), "recordTitle" to "晚间便利店小票"))
        // 构造连续 6 天餐饮 + 睡眠双指标样本（同时触发连续打卡与星图双轴强相关曲线）
        val sleepVals = listOf("6.5", "7.2", "8.0", "6.8", "7.6", "8.2")
        val diningVals = listOf("48.5", "36.0", "28.0", "55.0", "32.5", "24.0")
        for (i in 0..5) {
            val d = today.minusDays((5 - i).toLong()).toString()
            vm.actions.single("atlas.record", obj("metricId" to sleep, "value" to sleepVals[i], "date" to d))
            vm.actions.single("atlas.record", obj("metricId" to dining, "value" to diningVals[i], "date" to d, "recordTitle" to "日间餐食 #${i + 1}"))
        }
        // 创建一份含标题/引用/列表/表格的动态 Markdown 报告
        val reportMd = """
            # 11 月生活星图月度洞察
            > 睡眠越充足的日子，当日冲动餐饮支出平均下降 34%。
            ## 关键发现
            - 招商储蓄卡与现金钱包合计资产稳定增长
            - 连续 6 天稳定记录夜间睡眠与餐饮消费
            ## 近期对比明细
            | 日期 | 夜间睡眠 | 餐饮消费 |
            | --- | --- | --- |
            | ${today.minusDays(2)} | 6.8 小时 | 55.0 元 |
            | ${today.minusDays(1)} | 7.6 小时 | 32.5 元 |
            | $today | 8.2 小时 | 24.0 元 |
        """.trimIndent()
        vm.actions.single("atlas.writeFile", obj("name" to "11月生活星图报告.md", "content" to reportMd, "mimeType" to "text/markdown"))
        // 启动一个深度专注计时器
        val timerRes = vm.actions.single("time.start", obj("metricId" to focus, "reminderMinutes" to 25))
            .getJSONObject("steps").getJSONObject("result")
        val timerId = timerRes.s("id")
        // 创建一个灵活每周提醒
        vm.actions.single("reminder.save", obj(
            "title" to "晚间复盘与补账",
            "date" to today.toString(),
            "time" to "21:30",
            "repeatRule" to "WEEKLY:1,3,5",
            "metricId" to dining,
            "quickValue" to "0"
        ), confirmed = true)
        runBlocking { vm.refresh().join() }
        rule.waitForIdle()

        // 4. 截分析页概览（含总资产英雄卡 + 本地智能简报卡 + 时段概览 + 计时器卡片）
        rule.onNodeWithTag("tab-analytics").performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithTag("local-briefing-card").fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
        capture("03-analytics-briefing-light.png")

        // 5. 切到「星图 · 双轴关联」截构成主义双轴曲线（等待智能自动选择最佳双轴指标对并完成入场动画）
        rule.onNodeWithText("星图双轴关联").performScrollTo().performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithTag("starmap-dual-chart").fetchSemanticsNodes().isNotEmpty() }
        Thread.sleep(700)
        rule.waitForIdle()
        capture("04-analytics-starmap-dual-axis.png")

        // 6. 打开「当日全景事件」浮层截屏
        rule.onNodeWithTag("starmap-open-panorama").performScrollTo().performClick()
        rule.waitForIdle()
        capture("05-starmap-day-panorama.png")
        rule.onNodeWithText("关闭").performClick()
        rule.waitForIdle()

        // 7. 返回概览并打开全屏构成主义专注计时器
        rule.onNodeWithText("返回概览").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("atlas-list").performScrollToNode(hasContentDescription("全屏专注计时"))
        rule.onAllNodesWithContentDescription("全屏专注计时").onFirst().performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithTag("focus-timer-fullscreen").fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
        capture("06-focus-timer-constructivist.png")

        // 8. 点「结束保存」截忘记停表回溯弹窗，然后取消并收起
        rule.onNodeWithText("结束保存").performClick()
        rule.waitForIdle()
        capture("07-timer-backtrack-dialog.png")
        rule.onNodeWithText("继续计时").performClick()
        rule.onNodeWithContentDescription("收起专注计时").performClick()
        rule.waitForIdle()

        // 9. 切时间轴截星轨连线 + 照片墙切换
        rule.onNodeWithTag("tab-history").performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithTag("timeline-item").fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
        capture("08-timeline-orbit-light.png")
        rule.onNodeWithText("照片墙").performClick()
        rule.waitForIdle()
        capture("08b-timeline-photo-wall.png")
        rule.onNodeWithText("星轨时间轴").performClick()
        rule.waitForIdle()

        // 10. 切到「我的」页 -> 文件 -> 全屏构成主义 Markdown 报告页
        rule.onNodeWithTag("tab-settings").performClick()
        rule.waitForIdle()
        capture("09-settings-home-light.png")

        rule.onNodeWithText("文件").performScrollTo().performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithText("11月生活星图报告.md").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("11月生活星图报告.md").performClick()
        rule.waitUntil(10000) { rule.onAllNodesWithTag("workspace-report-fullscreen").fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
        capture("10-report-fullscreen-markdown.png")
        rule.onNodeWithContentDescription("关闭报告").performClick()
        rule.waitForIdle()

        // 11. 切外观页截可视化主题画廊（浅色 & 深色）
        rule.onNodeWithContentDescription("返回").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("外观").performScrollTo().performClick()
        rule.waitForIdle()
        capture("11-theme-gallery-light.png")

        // 12. 切回我的 -> 提醒页截灵活周期提醒
        rule.onNodeWithContentDescription("返回").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("提醒").performScrollTo().performClick()
        rule.waitForIdle()
        capture("12-reminders-flexible.png")

        // 12b. 切回我的 -> AI 与模型页截思考等级设置 UI
        rule.onNodeWithContentDescription("返回").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("AI 与模型").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("高").performScrollTo().performClick()
        rule.waitForIdle()
        capture("15-ai-thinking-level-settings.png")
        rule.onNodeWithContentDescription("返回").performClick()
        rule.waitForIdle()

        // 13. 深色模式截分析页（本地简报 + 星图入口）
        runBlocking { vm.action("atlas.setAppearance", obj("mode" to "dark"), "深色模式").join() }
        rule.onNodeWithTag("tab-analytics").performClick()
        rule.waitForIdle()
        capture("13-analytics-dark.png")

        // 14. 切回晨曦浅色，截多条小票核对（批量改日期/归属工具条 + 单行移除）
        runBlocking { vm.action("atlas.resetTheme", obj(), "晨曦浅色").join() }
        rule.onNodeWithTag("tab-workspace").performClick()
        val batchPlan = obj(
            "requestId" to uid(),
            "title" to "核对便利店小票（3 条）",
            "steps" to JSONArray()
                .put(obj("stepId" to "b1", "actionId" to "atlas.record", "args" to obj("metricId" to dining, "value" to "18.50", "date" to today.toString(), "recordTitle" to "冰拿铁咖啡")))
                .put(obj("stepId" to "b2", "actionId" to "atlas.record", "args" to obj("metricId" to dining, "value" to "12.00", "date" to today.toString(), "recordTitle" to "全麦三明治")))
                .put(obj("stepId" to "b3", "actionId" to "atlas.record", "args" to obj("metricId" to dining, "value" to "6.50", "date" to today.toString(), "recordTitle" to "矿泉水")))
        )
        runBlocking { vm.work("核对小票") { obj("status" to "PREVIEW", "plan" to batchPlan) }.join() }
        rule.waitForIdle()
        capture("14-receipt-batch-review.png")
        vm.clearPending()

        // 15. 写入含多轮追问的真实对话记录并截屏，验收首页多轮对话气泡绝对无重叠
        val multiTurn = HomeTurn(
            request = HomeRequest(
                id = uid(),
                input = "我现在的总资产是 6804.79 元，702.07 是微信，剩下的是银行卡",
                exchanges = listOf(
                    obj(
                        "question" to "确认只有微信和银行卡两个账户吗？",
                        "reply" to "是的，没有别的了"
                    )
                )
            ),
            result = obj("answer" to "已为你记好当前余额：微信 702.07 元，银行卡 6102.72 元（按 6804.79 - 702.07 推算），合计 6804.79 元。"),
            message = "已记入 微信余额 702.07 元、银行卡余额 6102.72 元",
            starred = true
        )
        runBlocking {
            val conv = HomeConversation(rule.activity)
            conv.append(multiTurn)
            conv.close()
            vm.loadEarlierConversation().join()
            vm.refresh().join()
        }
        rule.activityRule.scenario.recreate()
        rule.waitForIdle()
        capture("16-multiturn-no-overlap.png")

        // 16. 清理运行中计时器并恢复默认主题
        val vmAfter = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        runBlocking {
            vmAfter.action("time.stop", obj("timerId" to timerId), "结束测试计时").join()
            vmAfter.action("atlas.resetTheme", obj(), "恢复默认").join()
        }
    }

    @Test
    fun captureThinkingAndMultiturnOnly() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        runBlocking {
            vm.action("atlas.resetTheme", obj(), "晨曦默认").join()
            vm.clearConversation().join()
        }
        rule.waitForIdle()

        // 1. 截「我的 -> AI 与模型」5 档思考等级设置 UI
        rule.onNodeWithTag("tab-settings").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("AI 与模型").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("高").performScrollTo().performClick()
        rule.waitForIdle()
        capture("15-ai-thinking-level-settings.png")

        // 2. 切回「输入」首页并注入含两轮追问的真实对话，验收多轮气泡零重叠
        rule.onNodeWithText("输入").performClick()
        rule.waitForIdle()
        val multiTurn = HomeTurn(
            request = HomeRequest(
                id = uid(),
                input = "我现在的总资产是 6804.79 元，702.07 是微信，剩下的是银行卡",
                exchanges = listOf(
                    obj(
                        "question" to "你现在只有微信和银行卡两个账户吗？确认后我就把微信 702.07 元和推算出的银行卡 6102.72 元一起记好。",
                        "reply" to "没有了，只有微信和银行卡"
                    ),
                    obj(
                        "question" to "需要顺便记成今日余额实测吗？",
                        "reply" to "是的，直接记好"
                    )
                )
            ),
            result = obj("answer" to "已为你记好当前余额：微信 702.07 元，银行卡 6102.72 元（按 6804.79 - 702.07 推算），合计 6804.79 元。"),
            message = "已记入 微信余额 702.07 元、银行卡余额 6102.72 元",
            starred = true
        )
        runBlocking {
            val stateField = AtlasModel::class.java.getDeclaredField("state").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val flow = stateField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<AtlasState>
            flow.value = flow.value.copy(
                homeTurns = listOf(multiTurn),
                homeRequest = null,
                pending = null,
                result = multiTurn.result
            )
        }
        rule.waitForIdle()
        Thread.sleep(400)
        capture("16-multiturn-no-overlap.png")
    }

    @Test
    fun captureEleganceAndXhighShowcase() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val today = LocalDate.now().toString()
        runBlocking {
            vm.action("atlas.resetTheme", obj(), "晨曦默认").join()
            vm.clearConversation().join()
            vm.action(
                "atlas.setPreference",
                obj("key" to "memory.naming_style", "label" to "命名与防重习惯", "value" to "账户保持简洁不写零钱通和实测；总资产自动汇总，不重复建总资产账户"),
                "写入测试记忆"
            ).join()
            vm.action(
                "atlas.setPreference",
                obj("key" to "memory.default_pay", "label" to "默认消费账户", "value" to "日常餐饮和小额消费默认记入微信存款"),
                "写入测试记忆2"
            ).join()
            vm.refresh().join()
        }
        rule.waitForIdle()

        // 1. 截「AI 与模型」2×3 含「超高」思考等级矩阵 + 下方「AI 长期记忆」管理卡
        rule.onNodeWithTag("tab-settings").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("AI 与模型").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("超高").performScrollTo().performClick()
        rule.waitForIdle()
        Thread.sleep(300)
        capture("17-ai-xhigh-and-memory.png")

        // 2. 切回首页，复现用户账本场景，验收：零「打开XXX」全宽按钮刷屏、零顶部机器拼接日志、极简无叠词记录卡
        rule.onNodeWithText("输入").performClick()
        rule.waitForIdle()
        val wxRes = vm.actions.single("atlas.createObject", obj(
            "type" to "METRIC", "title" to "微信存款", "reuseMetric" to true,
            "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT")
        )).getJSONObject("steps").getJSONObject("result")
        val bkRes = vm.actions.single("atlas.createObject", obj(
            "type" to "METRIC", "title" to "银行存款", "reuseMetric" to true,
            "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT")
        )).getJSONObject("steps").getJSONObject("result")
        val wxRec = vm.actions.single("atlas.record", obj(
            "metricId" to wxRes.s("id"), "value" to "702.07", "date" to today
        )).getJSONObject("steps").getJSONObject("result")
        val bkRec = vm.actions.single("atlas.record", obj(
            "metricId" to bkRes.s("id"), "value" to "6102", "date" to today
        )).getJSONObject("steps").getJSONObject("result")
        val fileRes = vm.actions.single("atlas.writeFile", obj(
            "name" to "资产账本.md",
            "content" to "# 个人资产账本\n\n- 微信存款：702.07 元\n- 银行存款：6102 元\n- 合计总资产：6804.07 元",
            "mimeType" to "text/markdown"
        )).getJSONObject("steps").getJSONObject("result")
        runBlocking { vm.refresh().join() }

        val cleanTurn1 = HomeTurn(
            request = HomeRequest(id = uid(), input = "我现在总资产 6804.07，其中微信存款 702.07，创建一份可持续记录的文件记住", exchanges = emptyList()),
            result = obj(
                "status" to "DONE",
                "answer" to "已为你记好两个账户：微信存款 702.07 元、银行存款 6102 元（6804.07 - 702.07），系统总资产自动汇总为 6804.07 元，并建好了「资产账本.md」。",
                "steps" to obj(
                    "s1" to wxRes,
                    "s2" to bkRes,
                    "s3" to wxRec,
                    "s4" to bkRec,
                    "s5" to fileRes
                )
            ),
            message = "已保存 2 条记录；已保存文件「资产账本.md」"
        )
        val cleanTurn2 = HomeTurn(
            request = HomeRequest(id = uid(), input = "记住了，以后不要再写重复，也不用写零钱通和实测", exchanges = emptyList()),
            result = obj(
                "status" to "DONE",
                "answer" to "记住了，已写入长期记忆：之后账户命名保持简洁，只记具体资金账户，不会再重复建总资产。"
            ),
            message = ""
        )
        runBlocking {
            val stateField = AtlasModel::class.java.getDeclaredField("state").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val flow = stateField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<AtlasState>
            flow.value = flow.value.copy(
                homeTurns = listOf(cleanTurn1, cleanTurn2),
                homeRequest = null,
                pending = null,
                result = cleanTurn2.result,
                status = ""
            )
        }
        rule.waitForIdle()
        Thread.sleep(400)
        capture("18-clean-chat-no-button-spam.png")
    }

    @Test
    fun captureThinkingStreamAndDisclosureShowcase() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        runBlocking {
            vm.action("atlas.resetTheme", obj(), "晨曦默认").join()
            vm.clearConversation().join()
        }
        rule.waitForIdle()

        val stateField = AtlasModel::class.java.getDeclaredField("state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = stateField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<AtlasState>

        // 1. 截推理进行中的实时流式思考卡片
        flow.value = flow.value.copy(
            homeRequest = HomeRequest(id = uid(), input = "今天微信花了 35 吃午饭，帮我同步算一下最新总资产并追加到资产账本里", exchanges = emptyList()),
            busy = true,
            status = "正在深度思考…",
            liveReasoning = "1. 先看上下文已有对象：微信存款(702.07)、银行存款(6102)、资产账本.md。\n2. 午饭 35 元归入餐饮支出并关联微信账户，扣减后微信余额预计 667.07 元。\n3. 落库后通过最新 financialOverview 核对总资产是否为 6769.07 元，再用 append 模式追加到资产账本.md。"
        )
        rule.waitForIdle()
        Thread.sleep(300)
        capture("19-live-thinking-stream.png")

        // 2. 截完成后两轮对比：第 1 轮默认折叠思考条，第 2 轮点击展开思考过程
        val t1 = HomeTurn(
            request = HomeRequest(id = uid(), input = "昨晚 23:30 到凌晨 01:20 都在写项目代码，帮我记一下", exchanges = emptyList()),
            result = obj(
                "status" to "DONE",
                "_reasoning" to "跨午夜时段 23:30 到次日 01:20 共 110 分钟（约 1.83 小时），归入深度编程时段记录。",
                "answer" to "已记下跨午夜的「深夜编程」时段：23:30 → 01:20（1 小时 50 分钟）。"
            ),
            message = ""
        )
        val t2 = HomeTurn(
            request = HomeRequest(id = uid(), input = "三人聚餐 AA 共 100 元，算我那份记到聚餐里", exchanges = emptyList()),
            result = obj(
                "status" to "DONE",
                "_reasoning" to "100 ÷ 3 = 33.3333…，按财务精度四舍五入为 33.33 元，归入「聚餐」支出指标，无需再追问。",
                "answer" to "已按 100 ÷ 3 记入「聚餐」33.33 元。"
            ),
            message = ""
        )
        flow.value = flow.value.copy(
            busy = false,
            status = "",
            liveReasoning = "",
            homeRequest = null,
            homeTurns = listOf(t1, t2),
            result = t2.result
        )
        rule.waitForIdle()
        // 展开第 2 条的思考过程条，方便一屏同时审视“默认折叠态”与“展开态”！
        rule.onAllNodesWithTag("reasoning-toggle")[1].performClick()
        rule.waitForIdle()
        Thread.sleep(300)
        capture("20-collapsed-and-expanded-reasoning.png")
    }

    @Test
    fun captureUxUpgradeShowcase() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        runBlocking {
            vm.action("atlas.resetTheme", obj(), "晨曦默认").join()
            vm.clearConversation().join()
        }
        rule.waitForIdle()

        val stateField = AtlasModel::class.java.getDeclaredField("state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = stateField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<AtlasState>

        // 1. 截构成主义 Markdown 富文本回复 + 记住偏好微标签 + 干净对话流
        val mdAnswer = """
            ## 当前资产核对
            > 按你的习惯保持账户名简洁，不重复建总资产，差额已自动归入银行存款。
            - **微信存款**：`702.07 元`
            - **银行存款**：`6102.00 元`

            | 账户 | 余额 | 占比 |
            | --- | --- | --- |
            | 微信存款 | 702.07 元 | 10.3% |
            | 银行存款 | 6102.00 元 | 89.7% |
        """.trimIndent()
        val richTurn = HomeTurn(
            request = HomeRequest(id = uid(), input = "我现在总资产 6804.07，其中微信 702.07，剩下是银行存款。以后账户名都保持简洁，别写零钱通和实测", exchanges = emptyList()),
            result = obj(
                "status" to "DONE",
                "_reasoning" to "总资产 6804.07 - 微信 702.07 = 银行存款 6102.00 元；同时调用 user_memory 记住用户的账户简洁命名偏好。",
                "_savedMemories" to JSONArray().put("账户命名简洁").put("不重复建总资产"),
                "answer" to mdAnswer
            ),
            message = ""
        )
        flow.value = flow.value.copy(
            busy = false,
            status = "",
            liveReasoning = "",
            liveAnswer = "",
            homeRequest = null,
            homeTurns = listOf(richTurn),
            result = richTurn.result
        )
        rule.waitForIdle()
        Thread.sleep(350)
        capture("21-chat-markdown-and-memory-chip.png")

        // 2. 截回复正文真流式打字态（上方思考已自动收折成单行「已完成思考」，下方逐字渲染 Markdown 正文）
        flow.value = flow.value.copy(
            homeTurns = emptyList(),
            homeRequest = HomeRequest(id = uid(), input = "帮我深度解读一下最近一周的睡眠和餐饮规律", exchanges = emptyList()),
            busy = true,
            status = "正在生成回复…",
            liveReasoning = "1. 已拉取近 7 天睡眠与餐饮消费明细。\n2. 睡眠低于 7 小时的两天，晚间外卖和咖啡支出明显偏高。",
            liveAnswer = """
                ## 近一周生活节律解读
                从最近 7 天数据看，**睡眠时长与餐饮消费呈现明显负相关**：
                - 睡眠 `≥ 7.5 小时` 的日子，日均餐饮约 **29.5 元**；
                - 晚睡（`< 7 小时`）的日子，日均餐饮升至 **51.8 元**，主要来自次日提神咖啡与夜宵。
                > 建议把晚间复盘提醒提前到 22:30，先稳住入睡时间，饮食开销会自然回落
            """.trimIndent(),
            result = null
        )
        rule.waitForIdle()
        Thread.sleep(350)
        capture("22-live-streaming-answer.png")

        // 3. 截瘦身清理后的「我的」主页（已无旧「应用更新」等废墟入口）
        flow.value = flow.value.copy(busy = false, status = "", liveReasoning = "", liveAnswer = "", homeRequest = null)
        rule.onNodeWithTag("tab-settings").performClick()
        rule.waitForIdle()
        Thread.sleep(300)
        capture("23-settings-clean.png")

        // 4. 截分析页顶栏四芒星「一键 AI 解读当前视图」入口
        rule.onNodeWithTag("tab-analytics").performClick()
        rule.waitForIdle()
        Thread.sleep(300)
        capture("24-analytics-ai-interpret-btn.png")
    }

    @Test
    fun captureQueryAnswerNeverHiddenShowcase() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val today = LocalDate.now()
        runBlocking {
            vm.action("atlas.resetTheme", obj(), "晨曦默认").join()
            vm.clearConversation().join()
        }
        val sleepMetricId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "睡眠", "config" to obj("kind" to "ALLOCATION", "unit" to "分钟", "role" to "sleep", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        vm.actions.single(
            "atlas.record",
            obj("metricId" to sleepMetricId, "value" to "404", "date" to today.minusDays(1).toString())
        )
        val lookupStep = vm.actions.dispatch(
            "atlas.query",
            obj("metricId" to sleepMetricId, "limit" to 10)
        )
        runBlocking { vm.refresh().join() }
        rule.waitForIdle()

        val stateField = AtlasModel::class.java.getDeclaredField("state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = stateField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<AtlasState>
        val queryWithAnswerTurn = HomeTurn(
            request = HomeRequest(id = uid(), input = "我上面发了啊，查一下我最近睡眠记录", exchanges = emptyList()),
            result = obj(
                "status" to "DONE",
                "_reasoning" to "先核对已有睡眠记录，库里目前有昨天（${today.minusDays(1)}）的一条 6 小时 44 分钟记录，同时结合上文图片一起说明。",
                "answer" to "已看到你上文发来的睡眠图，并顺手核对了历史记录：库里昨天记过一条 **6 小时 44 分钟**（404 分钟），今天截图里的 **6 小时 20 分钟** 可以直接补记。",
                "steps" to obj("lookup1" to lookupStep)
            ),
            message = ""
        )
        flow.value = flow.value.copy(
            busy = false,
            status = "",
            liveReasoning = "",
            liveAnswer = "",
            homeRequest = null,
            homeTurns = listOf(queryWithAnswerTurn),
            result = queryWithAnswerTurn.result
        )
        rule.waitForIdle()
        rule.onNodeWithText("已看到你上文发来的睡眠图", substring = true).assertIsDisplayed()
        rule.onNodeWithText("查到 1 条记录").assertIsDisplayed()
        Thread.sleep(300)
        capture("25-query-answer-never-hidden.png")
    }

    @Test
    fun captureV7ExperienceAndAnalyticsShowcase() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val today = LocalDate.now()
        runBlocking {
            vm.action("atlas.resetTheme", obj(), "晨曦默认").join()
            vm.clearConversation().join()
        }

        // 创建 2 个账户余额 + 1 个支出指标 + 1 个睡眠时长指标（覆盖本周、上周及前 3 周，验证全部新分析特性）
        val wxId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "微信存款", "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "accountKey" to "wx_v7", "aggregate" to "LAST_SNAPSHOT"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val bankId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "银行存款", "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "accountKey" to "bank_v7", "aggregate" to "LAST_SNAPSHOT"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val spendId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "日常花销", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val sleepId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "睡眠", "config" to obj("kind" to "ALLOCATION", "unit" to "分钟", "role" to "sleep", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")

        vm.actions.single("atlas.record", obj("metricId" to wxId, "value" to "1280.50", "date" to today.minusDays(1).toString()))
        vm.actions.single("atlas.record", obj("metricId" to bankId, "value" to "5420.00", "date" to today.minusDays(3).toString()))
        vm.actions.single("atlas.setAssetGroup", obj("title" to "总资产", "memberMetricIds" to JSONArray().put(wxId).put(bankId)))

        // 填充最近 21 天数据：前四周睡眠日均 ~455m，近 7 天 ~365m（触发日均回落简报）；支出周末明显高于工作日（触发工作日/周末节律条）
        for (offset in 0..20) {
            val d = today.minusDays(offset.toLong())
            val isWeekend = d.dayOfWeek == java.time.DayOfWeek.SATURDAY || d.dayOfWeek == java.time.DayOfWeek.SUNDAY
            val spend = when {
                offset < 7 -> if (isWeekend) 82 else 34
                else -> if (isWeekend) 96 else 46
            }
            val sleep = if (offset < 7) (355 + (offset % 3) * 12) else (445 + (offset % 3) * 14)
            vm.actions.single("atlas.record", obj("metricId" to spendId, "value" to spend.toString(), "date" to d.toString(), "recordTitle" to if (offset == 0) "瑞幸拿铁与饮水" else "日常餐饮"))
            vm.actions.single("atlas.record", obj("metricId" to sleepId, "value" to sleep.toString(), "date" to d.toString()))
        }
        runBlocking { vm.refresh().join() }
        rule.waitForIdle()

        // 1. 分析页总览：默认周视图 + 资产比例构成条 + 自动展开账户（附实测天数）+ 环比胶囊
        rule.onNodeWithTag("tab-analytics").performClick()
        rule.waitForIdle()
        rule.waitUntil(10000) {
            rule.onAllNodesWithTag("asset-composition-bar", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        Thread.sleep(450)
        capture("26a-analytics-assets-briefing.png")

        rule.onNodeWithText("时段概览").performScrollTo()
        rule.waitForIdle()
        rule.onNodeWithText("记录活动").performScrollTo()
        rule.waitForIdle()
        Thread.sleep(450)
        capture("26b-analytics-week-delta-rows.png")

        // 2. 切到单指标「日常花销」：环比胶囊 + 均值虚线内嵌标值 + 工作日/周末节律条
        rule.onNodeWithTag("atlas-list").performScrollToIndex(0)
        rule.waitForIdle()
        rule.onNodeWithTag("analysis-view-picker").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("日常花销", substring = true).onLast().performClick()
        rule.waitForIdle()
        rule.waitUntil(10000) {
            rule.onAllNodesWithTag("weekday-rhythm-strip", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("weekday-rhythm-strip", useUnmergedTree = true).performScrollTo()
        rule.waitForIdle()
        Thread.sleep(550)
        capture("27-metric-mean-tag-weekday-rhythm.png")

        // 3. 切到星图双轴关联并切换到「前日 → 次日」滞后对齐
        rule.onNodeWithTag("atlas-list").performScrollToIndex(0)
        rule.waitForIdle()
        rule.onNodeWithTag("analysis-view-picker").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("星图 · 双轴关联").performClick()
        rule.waitForIdle()
        rule.waitUntil(10000) {
            rule.onAllNodesWithTag("starmap-lag-toggle", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("前日 → 次日").performClick()
        rule.waitForIdle()
        Thread.sleep(600)
        capture("28-starmap-lag-and-swap.png")

        // 4. 切回首页，注入多轮长对话，验证统一轻操作条 + 向上翻阅时浮现回到底部胶囊
        rule.onNodeWithTag("tab-workspace").performClick()
        rule.waitForIdle()
        val stateField = AtlasModel::class.java.getDeclaredField("state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = stateField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<AtlasState>
        val sampleTurns = (1..5).map { idx ->
            HomeTurn(
                request = HomeRequest(id = "v7-turn-$idx", input = "第 $idx 轮：帮我复盘一下最近的睡眠与花销变化", exchanges = emptyList()),
                result = obj(
                    "status" to "DONE",
                    "answer" to "第 $idx 轮分析结果：最近一周**日常花销较上周回落 18%**，但工作日与周末差异较大；睡眠日均约 **6 小时 08 分**，建议把睡前放松提前半小时。\n\n- 工作日日均消费约 `34 元`\n- 周末日均消费约 `82 元`"
                ),
                message = ""
            )
        }
        flow.value = flow.value.copy(
            busy = false,
            status = "",
            homeRequest = null,
            homeTurns = sampleTurns,
            result = sampleTurns.last().result
        )
        rule.waitForIdle()
        rule.waitUntil(5000) {
            rule.onAllNodesWithTag("turn-retry-v7-turn-5").fetchSemanticsNodes().isNotEmpty()
        }
        Thread.sleep(300)
        capture("29a-chat-reply-action-bar.png")

        // 向上滚到最早消息，触发悬浮「回到底部」微圆按钮
        rule.onNodeWithTag("atlas-list").performScrollToIndex(0)
        rule.waitForIdle()
        rule.waitUntil(5000) {
            rule.onAllNodesWithTag("chat-scroll-bottom").fetchSemanticsNodes().isNotEmpty()
        }
        Thread.sleep(300)
        capture("29b-chat-scroll-bottom-fab.png")

        // 5. 时间轴关键词检索：打开筛选面板并输入「瑞幸」
        rule.onNodeWithTag("tab-history").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("全部记录").performClick()
        rule.waitForIdle()
        rule.waitUntil(5000) {
            rule.onAllNodesWithTag("timeline-keyword-input").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("timeline-keyword-input").performTextInput("瑞幸")
        rule.waitForIdle()
        Thread.sleep(250)
        capture("30a-timeline-keyword-dialog.png")
        rule.onNodeWithText("应用").performClick()
        rule.waitForIdle()
        rule.waitUntil(5000) {
            rule.onAllNodesWithText("含「瑞幸」", substring = true).fetchSemanticsNodes().isNotEmpty() &&
                rule.onAllNodesWithText("瑞幸拿铁与饮水", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        Thread.sleep(300)
        capture("30b-timeline-keyword-applied.png")
    }

    @Test
    fun captureV8ComposerAlarmAndOAuthShowcase() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val today = LocalDate.now()
        runBlocking {
            vm.action("atlas.resetTheme", obj(), "晨曦默认").join()
            vm.clearConversation().join()
        }
        rule.waitForIdle()

        // 1. 验证发送瞬间立即清空输入框草稿（不残留待发文字）
        vm.saveDraft("今天喝了 18 元拿铁，帮我记一下")
        rule.waitForIdle()
        assertTrue(vm.ui.value.draft.isNotBlank())
        vm.submit(vm.draft)
        assertTrue("发送瞬间必须立即清空草稿", vm.ui.value.draft.isEmpty())
        assertTrue("发送瞬间必须立即清空待发图片", vm.ui.value.images.isEmpty())
        rule.waitUntil(8000) {
            !vm.ui.value.busy && (vm.ui.value.homeTurns.isNotEmpty() || vm.ui.value.pending != null || vm.ui.value.result != null)
        }
        vm.clearPending()
        rule.waitUntil(8000) { !vm.ui.value.busy && vm.ui.value.pending == null }
        rule.waitForIdle()

        // 2. 截「我的 → AI 与模型」：新增 OpenAI 官方「使用 ChatGPT 账号登录」卡片 + 2×3 思考矩阵
        rule.onNodeWithTag("tab-settings").performClick()
        rule.waitUntil(8000) {
            rule.onAllNodesWithText("AI 与模型").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("AI 与模型").performScrollTo().performClick()
        rule.waitForIdle()
        rule.waitUntil(5000) {
            rule.onAllNodesWithTag("chatgpt-oauth-card").fetchSemanticsNodes().isNotEmpty()
        }
        Thread.sleep(350)
        capture("31-ai-settings-chatgpt-oauth.png")

        // 3. 截「我的 → 提醒」：新增「系统闹钟声道已就绪 + 试响闹铃」条 + 真闹铃 / 普通通知双模式项
        vm.actions.single("reminder.save", obj(
            "title" to "睡前放下手机与复盘",
            "date" to today.toString(),
            "time" to "22:30",
            "repeatRule" to "WEEKLY:1,3,5,7",
            "alarmMode" to true
        ), confirmed = true)
        vm.actions.single("reminder.save", obj(
            "title" to "午后补水与拉伸",
            "date" to today.toString(),
            "time" to "15:00",
            "daily" to true,
            "alarmMode" to false
        ), confirmed = true)
        runBlocking { vm.refresh().join() }
        rule.onNodeWithContentDescription("返回").performClick()
        rule.waitUntil(5000) {
            rule.onAllNodesWithText("提醒").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("提醒").performScrollTo().performClick()
        rule.waitForIdle()
        rule.waitUntil(5000) {
            rule.onAllNodesWithTag("reminder-test-alarm").fetchSemanticsNodes().isNotEmpty()
        }
        Thread.sleep(350)
        capture("32-reminders-alarm-ready.png")

        // 4. 打开新建提醒弹窗 → 切换「每周」，验收 7 个星期按钮（一二三四五六日）与「闹铃响铃 / 普通通知」完美不裁切
        rule.onNodeWithContentDescription("新建提醒").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("每周").performClick()
        rule.waitForIdle()
        rule.waitUntil(5000) {
            rule.onAllNodesWithTag("reminder-weekday-row").fetchSemanticsNodes().isNotEmpty()
        }
        Thread.sleep(350)
        capture("33-reminder-dialog-weekly-fixed.png")
        rule.onNodeWithText("取消").performClick()
        rule.waitForIdle()

        // 5. 点击「试响闹铃」拉起全屏深色晨曦闹铃界面并截屏，随后正常关闭停铃
        rule.onNodeWithTag("reminder-test-alarm").performClick()
        Thread.sleep(1600)
        captureRawScreen("34-reminder-alarm-fullscreen.png")
        ReminderAlarmService.dismiss(rule.activity)
        Thread.sleep(500)
    }

    @Test
    fun captureV9GptThinkingQuickAccountAndConsistencyShowcase() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val today = LocalDate.now()
        val yesterday = today.minusDays(1).toString()
        val todayStr = today.toString()
        runBlocking {
            vm.action("atlas.resetTheme", obj(), "晨曦默认").join()
            vm.clearConversation().join()
        }

        // 构造与真机一致的数据场景：微信存款(昨日660.28) + 银行卡(昨日6102.00) + 日常花销 + 红包收入 + 长期记忆默认走微信存款
        val wxId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "微信存款", "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val bankId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "银行卡", "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val expId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "日常花销", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val incId = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to "红包收入", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "income", "aggregate" to "SUM"))
        ).getJSONObject("steps").getJSONObject("result").s("id")

        vm.actions.single("atlas.record", obj("metricId" to wxId, "value" to "660.28", "date" to yesterday))
        vm.actions.single("atlas.record", obj("metricId" to bankId, "value" to "6102.00", "date" to yesterday))
        vm.actions.single("atlas.setPreference", obj("key" to "memory.daily_expense_account", "label" to "日常消费默认账户", "value" to "日常消费默认走微信存款"))

        // 昨日收支 + 今日早间记录(00:01) + 今日无时刻 AI 记录
        vm.actions.single("atlas.record", obj("metricId" to incId, "value" to "2.74", "date" to yesterday, "recordTitle" to "微信红包", "noDefaultAccount" to true))
        vm.actions.single("atlas.record", obj("metricId" to expId, "value" to "24", "date" to yesterday, "recordTitle" to "午饭", "noDefaultAccount" to true))
        val morningIso = today.atTime(0, 1).atZone(java.time.ZoneId.systemDefault()).toInstant().toString()
        vm.actions.single("atlas.record", obj("metricId" to expId, "value" to "2.50", "date" to todayStr, "occurredAt" to morningIso, "recordTitle" to "饮水", "noDefaultAccount" to true))
        vm.actions.single("atlas.record", obj("metricId" to expId, "value" to "16.00", "date" to todayStr, "recordTitle" to "午晚饭", "noDefaultAccount" to true))
        vm.actions.single("atlas.record", obj("metricId" to incId, "value" to "7", "date" to todayStr, "recordTitle" to "微信红包", "account" to "微信存款"))
        runBlocking { vm.refresh().join() }
        rule.waitForIdle()

        val stateField = AtlasModel::class.java.getDeclaredField("state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = stateField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<AtlasState>

        // 1. 截 GPT 实时思考流态（带实时章节小标题 + 秒表计时 + 构成主义 Markdown 排版，零裸露星号）
        val gptReasoning = """
            **核对微信存款基准**
            已查询到昨日（$yesterday）实测余额为 `660.28 元`，加上今日 7 元微信红包现为 `667.28 元`。

            **同步收支与账户口径**
            - 本次 10 元红包收入将直接计入 **微信存款**；
            - 更新后微信存款将即时变为 `677.28 元`，总资产同步为 `6779.28 元`。
        """.trimIndent()
        flow.value = flow.value.copy(
            aiBusy = true,
            busy = true,
            status = "正在深度思考…",
            homeRequest = HomeRequest(uid(), "帮我记一笔 10 元红包，核对最新存款", emptyList()),
            homeTurns = emptyList(),
            liveReasoning = gptReasoning,
            liveAnswer = ""
        )
        rule.waitForIdle()
        Thread.sleep(1300)
        rule.onNodeWithTag("live-thinking-panel").assertIsDisplayed()
        capture("35-gpt-live-thinking-markdown.png")

        // 2. 截已完成的 GPT 思考展开态 + 快捷记录展开带账户切换胶囊（微信存款 / 银行卡 / 不绑账户）
        val completedTurn = HomeTurn(
            request = HomeRequest(uid(), "核对一下我的微信存款与总资产", emptyList()),
            result = obj(
                "status" to "DONE",
                "_reasoning" to gptReasoning,
                "answer" to "已核对完毕：微信存款当前为 **667.28 元**，银行卡 **6102.00 元**，总资产 **6769.28 元**。"
            ),
            message = ""
        )
        flow.value = flow.value.copy(
            aiBusy = false,
            busy = false,
            status = "",
            homeRequest = null,
            homeTurns = listOf(completedTurn),
            result = completedTurn.result,
            liveReasoning = "",
            liveAnswer = ""
        )
        rule.waitForIdle()
        rule.onNodeWithTag("reasoning-toggle").performClick()
        rule.waitForIdle()
        vm.startQuickRecord(incId)
        vm.saveQuickDraft("10")
        rule.waitForIdle()
        rule.onNodeWithTag("quick-account-微信存款").assertIsDisplayed()
        Thread.sleep(300)
        capture("36-gpt-reasoning-and-quick-account.png")

        // 3. 提交快捷记录（10 元红包自动绑定微信存款），毫秒级同步后切到分析页，验收：
        //    - 微信存款已自动涨到 677.28 元，总资产 6779.28 元
        //    - 收支行「收入 19.74 元 · 净额 -22.76 元」完整显示无截断
        vm.submitQuickRecord()
        rule.waitUntil(8000) { !vm.ui.value.busy && vm.ui.value.accountBalances.any { it.s("computedBalance") == "677.28" } }
        rule.onNodeWithTag("tab-analytics").performClick()
        rule.waitForIdle()
        rule.waitUntil(8000) {
            rule.onAllNodesWithText("6779.28 元", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("677.28 元", substring = true).assertIsDisplayed()
        rule.onNodeWithText("-22.76 元", substring = true).assertIsDisplayed()
        Thread.sleep(350)
        capture("37-analytics-reconciled-no-ellipsis.png")

        // 4. 切到时间轴，验收顶栏无卡死进度条、晚间记录正确排在早间 00:01 记录之上
        rule.onNodeWithTag("tab-history").performClick()
        rule.waitForIdle()
        Thread.sleep(350)
        capture("38-timeline-chronological-fixed.png")

        // 5. 切到「我的」-> 验收品牌卡版本号 v0.4.3 与「关于与更新 -> 检查更新」行，以及新版本发现面板
        val updateStateField = AppUpdateManager::class.java.getDeclaredField("_state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val updateFlow = updateStateField.get(vm.updater) as kotlinx.coroutines.flow.MutableStateFlow<AppUpdateState>
        updateFlow.value = AppUpdateState.Available(
            AppReleaseInfo(
                versionCode = 36L,
                versionName = "0.4.4",
                tagName = "v0.4.4-c36",
                title = "Life Atlas v0.4.4",
                notes = "### 本次更新亮点\n- **应用内无损热升级**：支持从官方 GitHub Releases 自动拉取、SHA-256 完整性校验并一键覆盖安装；\n- **账目与同步加固**：毫秒级非阻塞同步，收支与存款实时对齐。",
                apkUrl = "https://github.com/Azi599/LifeAtlas/releases/download/v0.4.4-c36/LifeAtlas-v0.4.4-c36.apk",
                apkName = "LifeAtlas-v0.4.4-c36.apk",
                sizeBytes = 29_392_249L,
                sha256 = "208e8f4fcb6c77f4c4f49df791b43dfa553c03dcdbb35588e0afe0666134c5f3"
            )
        )
        rule.onNodeWithTag("tab-settings").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("检查更新").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("发现新版本 v0.4.4").assertIsDisplayed()
        Thread.sleep(300)
        capture("39-settings-with-ota-entry.png")

        rule.onNodeWithText("检查更新").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("app-update-card").assertIsDisplayed()
        rule.onNodeWithTag("app-update-install-btn").assertIsDisplayed()
        Thread.sleep(300)
        capture("40-app-update-panel-ready.png")
    }

    private fun captureRawScreen(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        val context = instrumentation.targetContext
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LifeAtlasShowcase")
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        context.contentResolver.openOutputStream(uri)!!.use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    private fun capture(name: String) {
        rule.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        val committed = CountDownLatch(1)
        rule.activity.runOnUiThread {
            val view = rule.activity.window.decorView
            view.viewTreeObserver.registerFrameCommitCallback { committed.countDown() }
            view.invalidate()
        }
        assertTrue("等待帧提交超时: $name", committed.await(3, TimeUnit.SECONDS))
        Thread.sleep(250)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        val context = instrumentation.targetContext
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LifeAtlasShowcase")
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        context.contentResolver.openOutputStream(uri)!!.use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }
}
