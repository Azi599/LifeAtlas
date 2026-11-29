package com.lifeatlas.app

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * 真实 Android SQLite + Actions + Planner 端到端实测：
 * 验证自由 Agent 可自主推导未逐字出现的数值（如 6804.79 - 702.07 = 6102.72）、
 * 接受直接自然中文答复、遇参数错误自主纠错，以及思考等级设置持久化。
 */
class AgentFreedomAndroidTest {

    @Test
    fun derivedBankBalanceFromTotalMinusWechatSucceedsWithoutWhitelistBlocking() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "agent-freedom-${System.nanoTime()}.db"
        ctx.deleteDatabase(dbName)
        val store = AtlasStore(ctx, dbName)
        try {
            val actions = Actions(store)
            val planner = Planner(actions)
            val cfg = AiConfig("https://api.openai.com/v1/chat/completions", "k", "gpt-5", ThinkingLevel.HIGH)

            planner.chatTransport = { _, _, _ ->
                obj(
                    "title" to "记录微信与银行卡余额",
                    "summarize" to true,
                    "steps" to JSONArray()
                        .put(
                            obj(
                                "stepId" to "s1",
                                "actionId" to "atlas.createObject",
                                "args" to obj(
                                    "type" to "METRIC",
                                    "title" to "微信余额",
                                    "reuseMetric" to true,
                                    "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT")
                                )
                            )
                        )
                        .put(
                            obj(
                                "stepId" to "s2",
                                "actionId" to "atlas.createObject",
                                "args" to obj(
                                    "type" to "METRIC",
                                    "title" to "银行卡余额",
                                    "reuseMetric" to true,
                                    "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT")
                                )
                            )
                        )
                        .put(
                            obj(
                                "stepId" to "s3",
                                "actionId" to "atlas.record",
                                "args" to obj("metricId" to obj("\$ref" to "s1.id"), "value" to "702.07")
                            )
                        )
                        .put(
                            obj(
                                "stepId" to "s4",
                                "actionId" to "atlas.record",
                                "args" to obj("metricId" to obj("\$ref" to "s2.id"), "value" to "6102.72")
                            )
                        )
                ).toString()
            }

            val plan = planner.plan(
                cfg,
                "我现在的总资产是6804.79元，702.07是微信，剩下的就是银行卡",
                obj("objects" to JSONArray())
            )
            assertTrue("应直接通过校验生成可执行 steps，绝不被字面白名单打回追问", plan.has("steps"))
            assertFalse("不应降级成追问", plan.has("question"))

            val executed = actions.execute(plan, confirmed = true)
            assertEquals("DONE", executed.s("status"))
            val bankMetric = store.metrics().first { it.s("title") == "银行卡余额" }
            val wechatMetric = store.metrics().first { it.s("title") == "微信余额" }
            assertEquals("6102.72", store.facts(bankMetric.s("id")).single().s("value"))
            assertEquals("702.07", store.facts(wechatMetric.s("id")).single().s("value"))
        } finally {
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun directNaturalLanguageAndSelfCorrectionWorkEndToEnd() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "agent-self-fix-${System.nanoTime()}.db"
        ctx.deleteDatabase(dbName)
        val store = AtlasStore(ctx, dbName)
        try {
            val actions = Actions(store)
            val planner = Planner(actions)
            val cfg = AiConfig("https://api.openai.com/v1/chat/completions", "k", "gpt-5", ThinkingLevel.MEDIUM)

            // 1. 直接输出自然中文，不强制 JSON
            planner.chatTransport = { _, _, _ -> "按 6804.79 减 702.07 计算，你的银行卡余额为 6102.72 元。" }
            val direct = planner.plan(cfg, "帮我算一下银行卡剩多少", obj("objects" to JSONArray()))
            assertEquals("按 6804.79 减 702.07 计算，你的银行卡余额为 6102.72 元。", direct.s("answer"))

            // 2. 第 1 轮参数有误 -> 收到错误反馈 -> 第 2 轮自主建指标并记下 AA 均摊金额 62 元
            var round = 0
            planner.chatTransport = { _, msgs, _ ->
                round++
                if (round == 1) {
                    obj(
                        "title" to "记支出",
                        "steps" to JSONArray().put(
                            obj("stepId" to "s1", "actionId" to "atlas.record", "args" to obj("metricId" to "non-existent", "value" to "62"))
                        )
                    ).toString()
                } else {
                    val lastUser = msgs.getJSONObject(msgs.length() - 1).s("content")
                    assertTrue("应把具体错误反馈给模型供自我修正", lastUser.contains("不存在"))
                    obj(
                        "title" to "新建并记录 AA 聚餐",
                        "steps" to JSONArray()
                            .put(
                                obj(
                                    "stepId" to "s1",
                                    "actionId" to "atlas.createObject",
                                    "args" to obj(
                                        "type" to "METRIC",
                                        "title" to "聚餐支出",
                                        "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense", "aggregate" to "SUM")
                                    )
                                )
                            )
                            .put(
                                obj(
                                    "stepId" to "s2",
                                    "actionId" to "atlas.record",
                                    "args" to obj("metricId" to obj("\$ref" to "s1.id"), "value" to "62")
                                )
                            )
                    ).toString()
                }
            }
            val fixed = planner.plan(cfg, "三人 AA 共 186 元，帮我记我那份", obj("objects" to JSONArray()))
            assertEquals(2, round)
            assertTrue(fixed.has("steps"))
            assertEquals("DONE", actions.execute(fixed, confirmed = true).s("status"))

            // 3. Settings 思考等级持久化（含 XHIGH 超高档位），完毕恢复原设置不污染其他测试
            val settings = Settings(ctx)
            val prevAi = settings.ai()
            try {
                settings.saveAi("https://api.deepseek.com/chat/completions", "deepseek-chat", "sk-test-key", ThinkingLevel.XHIGH)
                assertEquals(ThinkingLevel.XHIGH, settings.ai().thinkingLevel)
                settings.saveAi("https://api.deepseek.com/chat/completions", "deepseek-chat", "sk-test-key", ThinkingLevel.DEFAULT)
                assertEquals(ThinkingLevel.DEFAULT, settings.ai().thinkingLevel)
            } finally {
                if (prevAi.configured) {
                    settings.saveAi(prevAi.endpoint, prevAi.model, prevAi.key, prevAi.thinkingLevel)
                } else {
                    settings.prefs.edit()
                        .remove("ai_endpoint")
                        .remove("ai_model")
                        .remove("ai_key")
                        .remove("thinking_level")
                        .apply()
                }
            }
        } finally {
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun infrastructureFixesAppendFileAndHiddenHandoffWorkCleanly() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "agent-infra-handoff-${System.nanoTime()}.db"
        ctx.deleteDatabase(dbName)
        val store = AtlasStore(ctx, dbName)
        try {
            val actions = Actions(store)
            val planner = Planner(actions)
            val cfg = AiConfig("https://api.openai.com/v1/chat/completions", "k", "gpt-5", ThinkingLevel.XHIGH)

            // 1. 多位小数（如 100/3 AA 均摊）写入及编辑自动四舍五入不抛 ArithmeticException
            val mealMetricId = actions.single(
                "atlas.createObject",
                obj(
                    "type" to "METRIC", "title" to "聚餐",
                    "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense", "aggregate" to "SUM")
                )
            ).getJSONObject("steps").getJSONObject("result").s("id")
            val recId = actions.single(
                "atlas.record",
                obj("metricId" to mealMetricId, "value" to "33.3333", "date" to "2026-11-24")
            ).getJSONObject("steps").getJSONObject("result").s("id")
            val editRes = actions.single(
                "atlas.editRecord",
                obj("id" to recId, "value" to "16.6667")
            )
            assertEquals("DONE", editRes.s("status"))
            assertEquals("-16.67", store.facts(mealMetricId).single().s("value"))

            // 2. 非睡眠活动跨午夜时段（23:30 -> 次日 01:20）落结束日正常通过
            val workMetricId = actions.single(
                "atlas.createObject",
                obj(
                    "type" to "METRIC", "title" to "深夜编程",
                    "config" to obj("kind" to "ALLOCATION", "unit" to "小时", "aggregate" to "UNION_DURATION")
                )
            ).getJSONObject("steps").getJSONObject("result").s("id")
            val crossMidnight = actions.single(
                "atlas.record",
                obj(
                    "metricId" to workMetricId,
                    "date" to "2026-11-25",
                    "startAt" to "2026-11-24T23:30:00+08:00",
                    "endAt" to "2026-11-25T01:20:00+08:00",
                    "zone" to "Asia/Shanghai"
                )
            )
            assertEquals("DONE", crossMidnight.s("status"))

            // 3. 文件安全追加（append: true）保留历史正文，不生成同名副本，且注入上下文 workspaceFiles
            val firstWrite = actions.single(
                "atlas.writeFile",
                obj("name" to "资产账本.md", "content" to "# 资产账本\n- 微信存款：702.07 元", "mimeType" to "text/markdown")
            ).getJSONObject("steps").getJSONObject("result")
            val fileId = firstWrite.s("workspaceFileId")
            val appended = actions.single(
                "atlas.writeFile",
                obj("name" to "资产账本.md", "content" to "- 银行存款：6102 元", "append" to true)
            ).getJSONObject("steps").getJSONObject("result")
            assertEquals(fileId, appended.s("workspaceFileId"))
            assertTrue(appended.optBoolean("appended"))
            assertEquals(1, store.workspaceFiles().size)
            val rendered = store.renderWorkspaceFile(fileId).bytes.toString(Charsets.UTF_8)
            assertTrue(rendered.contains("微信存款：702.07 元"))
            assertTrue(rendered.contains("银行存款：6102 元"))

            // 4. 长期记忆 + 新对话隐藏交接文档：互不混淆、隐藏交接不进文件列表与用户记忆、自动注入新对话上下文
            AgentTools.executeMemoryTool(
                actions,
                obj("mode" to "save", "key" to "clean_style", "label" to "命名简洁", "content" to "账户名简洁，不写零钱通和实测")
            )
            planner.chatTransport = { _, _, _ ->
                "用户维护「资产账本.md」，当前账户为微信存款与银行存款，偏好简洁命名。"
            }
            val handoffSummary = planner.summarizeSessionHandoff(
                cfg,
                "",
                listOf(
                    HomeTurn(
                        request = HomeRequest(id = uid(), input = "微信 702.07，银行 6102，建资产账本.md", exchanges = emptyList()),
                        result = obj("answer" to "已记好两个账户并创建资产账本.md"),
                        message = ""
                    )
                )
            )
            store.saveSessionHandoff(handoffSummary)
            assertEquals(1, store.userMemories().size)
            assertEquals(1, store.workspaceFiles().size)
            assertEquals(handoffSummary, store.sessionHandoff())

            val modelCtx = PlanningContext(
                obj(
                    "objects" to JSONArray(store.objects(all = true)),
                    "workspaceFiles" to JSONArray(store.workspaceFiles()),
                    "preferences" to JSONArray(store.preferences()),
                    "sessionHandoff" to store.sessionHandoff()
                )
            ).forModel()
            assertEquals(1, modelCtx.getJSONArray("workspaceFiles").length())
            assertTrue(modelCtx.getJSONArray("workspaceFiles").getJSONObject(0).s("id").startsWith("f"))
            assertEquals(1, modelCtx.getJSONArray("userMemories").length())
            assertTrue(modelCtx.s("sessionHandoff").contains("资产账本.md"))

            // 5. 对话单轮删除（HomeConversation.delete）精准移除目标轮次且保留其他轮次
            val conv = HomeConversation(ctx)
            try {
                conv.clear()
                val keepTurn = HomeTurn(HomeRequest("turn-keep-1", "保留这条", emptyList()), obj("answer" to "已保留"), "")
                val delTurn = HomeTurn(HomeRequest("turn-del-2", "删除这条", emptyList()), obj("answer" to "待删"), "")
                conv.append(keepTurn)
                conv.append(delTurn)
                assertEquals(2, conv.read().turns.size)
                conv.delete("turn-del-2")
                val afterDel = conv.read().turns
                assertEquals(1, afterDel.size)
                assertEquals("turn-keep-1", afterDel.single().request.id)
            } finally {
                conv.clear()
                conv.close()
            }

            // 6. 原生多轮消息与历史图片传递：第二轮追问「把上面图里的睡眠也记一下」时模型真实收到上轮历史图片
            var capturedMsgs: JSONArray? = null
            planner.chatTransport = { _, msgs, _ ->
                capturedMsgs = msgs
                "看到你上一轮发来的睡眠图了，已记下今天睡眠 6 小时 20 分钟。"
            }
            val historyMsgs = listOf(
                obj(
                    "role" to "user",
                    "content" to JSONArray()
                        .put(obj("type" to "text", "text" to "还有2.5元饮水"))
                        .put(obj("type" to "text", "text" to "（上文附带的第 1 张图片）"))
                        .put(obj("type" to "image_url", "image_url" to obj("url" to "data:image/jpeg;base64,SLEEP_IMG")))
                ),
                obj("role" to "assistant", "content" to "已记好饮水 2.5 元。")
            )
            val followUpOut = planner.plan(
                cfg,
                "睡眠时间也记一下，我上面发了啊",
                obj("objects" to JSONArray()),
                historyMessages = historyMsgs
            )
            assertNotNull(capturedMsgs)
            assertEquals(4, capturedMsgs!!.length()) // system + hist user(with image) + hist assistant + current user
            assertEquals("user", capturedMsgs!!.getJSONObject(1).s("role"))
            assertEquals(
                "data:image/jpeg;base64,SLEEP_IMG",
                capturedMsgs!!.getJSONObject(1).getJSONArray("content").getJSONObject(2).getJSONObject("image_url").s("url")
            )
            assertTrue(capturedMsgs!!.getJSONObject(0).s("content").contains("多模态图片原则"))
            assertTrue(followUpOut.s("answer").contains("6 小时 20 分钟"))
        } finally {
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun conversationOrderTimelineClockAndMemoryAccountConsistency() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "test-consistency-${System.currentTimeMillis()}.db"
        ctx.deleteDatabase(dbName)
        val store = AtlasStore(ctx, dbName)
        val actions = Actions(store)
        val conv = HomeConversation(ctx)
        try {
            // 1. HomeConversation: 更新星标或刷新回执绝不篡改 seq 顺序
            conv.clear()
            val t1 = HomeTurn(HomeRequest("seq-1", "早上 7 点记水", emptyList()), obj("answer" to "已记饮水"), "")
            val t2 = HomeTurn(HomeRequest("seq-2", "中午记午饭", emptyList()), obj("answer" to "已记午饭"), "")
            val t3 = HomeTurn(HomeRequest("seq-3", "晚上查周报", emptyList()), obj("answer" to "周报完成"), "")
            conv.append(t1)
            conv.append(t2)
            conv.append(t3)
            conv.setStarred("seq-1", true)
            conv.append(t1.copy(result = obj("answer" to "已更正饮水"), starred = true))
            val ordered = conv.read().turns
            assertEquals(listOf("seq-1", "seq-2", "seq-3"), ordered.map { it.request.id })
            assertTrue(ordered[0].starred)
            assertEquals("已更正饮水", ordered[0].result.s("answer"))

            // 2. 记忆默认账户 -> 收支记录自动联动存款余额，收支/存款/记录 100% 一致
            val today = java.time.LocalDate.now()
            val yesterday = today.minusDays(1).toString()
            val todayStr = today.toString()
            val wxId = actions.single(
                "atlas.createObject",
                obj("type" to "METRIC", "title" to "微信存款", "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance", "aggregate" to "LAST_SNAPSHOT"))
            ).getJSONObject("steps").getJSONObject("result").s("id")
            val incId = actions.single(
                "atlas.createObject",
                obj("type" to "METRIC", "title" to "红包收入", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "income", "aggregate" to "SUM"))
            ).getJSONObject("steps").getJSONObject("result").s("id")
            val expId = actions.single(
                "atlas.createObject",
                obj("type" to "METRIC", "title" to "日常花销", "config" to obj("kind" to "CHANGE", "unit" to "元", "role" to "expense", "aggregate" to "SUM"))
            ).getJSONObject("steps").getJSONObject("result").s("id")

            actions.single("atlas.record", obj("metricId" to wxId, "value" to "660.28", "date" to yesterday))
            actions.single("atlas.setPreference", obj("key" to "memory.daily_expense_account", "label" to "日常消费默认账户", "value" to "日常消费默认走微信存款"))
            assertEquals("微信存款", store.inferDefaultAccountForUi("income"))

            // 今日 00:00:01 的定时记录 + 当前时刻记入但未显式传 occurredAt 的收支记录
            val morningInstant = today.atTime(0, 0, 1).atZone(java.time.ZoneId.systemDefault()).toInstant().toString()
            actions.single("atlas.record", obj("metricId" to expId, "value" to "2.50", "date" to todayStr, "occurredAt" to morningInstant, "recordTitle" to "早间饮水"))
            actions.single("atlas.record", obj("metricId" to incId, "value" to "10", "date" to todayStr, "recordTitle" to "晚间红包"))
            // 显式选择不绑账户的支出不应扣减微信存款
            actions.single("atlas.record", obj("metricId" to expId, "value" to "5", "date" to todayStr, "noDefaultAccount" to true, "recordTitle" to "现金零花"))

            // 验证余额与收支严格对齐：660.28 - 2.50 + 10 = 667.78
            val proj = store.projectAccountMetric(wxId, todayStr)
            assertEquals("667.78", proj.s("value"))
            val cash = store.cashflow(todayStr, todayStr).single()
            assertEquals("10", cash.s("income"))
            assertEquals("7.5", cash.s("expense"))

            // 3. 当天未填 occurredAt 的新记录在时间轴中排在更早定时记录之上
            val tl = store.timeline(null, todayStr, todayStr, 0, groupByEvent = true, order = TimelineOrder.OCCURRENCE)
            val titles = tl.map { row ->
                runCatching { org.json.JSONObject(row.s("fields_json", "{}")).s("_recordTitle") }.getOrDefault("")
            }
            val idxEvening = titles.indexOf("晚间红包")
            val idxMorning = titles.indexOf("早间饮水")
            assertTrue("晚间红包应在时间轴找到: $titles", idxEvening >= 0)
            assertTrue("早间饮水应在时间轴找到: $titles", idxMorning >= 0)
            assertTrue("当天未填时刻新记录必须排在更早定时记录之上: $titles", idxEvening < idxMorning)
        } finally {
            conv.clear()
            conv.close()
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }
}
