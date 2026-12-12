package com.lifeatlas.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Rule
import org.junit.Test

class UiTest {
    @get:Rule(order=0) val rule=createAndroidComposeRule<MainActivity>()
    @get:Rule(order=1) val failures=object:org.junit.rules.TestWatcher(){override fun failed(error:Throwable,description:org.junit.runner.Description){runCatching{capture("failure-"+description.methodName+".png")}}}
    @Test fun manualProjectCreationWorksWithoutAi(){
        rule.onNodeWithTag("tab-settings").performClick()
        rule.onNodeWithText("空间管理").performClick()
        rule.onNodeWithContentDescription("新建对象").performClick()
        rule.onNodeWithText("名称").performTextInput("离线项目-${System.currentTimeMillis()}")
        rule.onNodeWithText("创建",useUnmergedTree=true).performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("新建对象").assertExists()
    }
    @Test fun secondaryActionsStayReachableFromTheirSections() {
        rule.onNodeWithTag("command-input").assertIsDisplayed()
        rule.onNodeWithText("新增记录").assertDoesNotExist()
        rule.onNodeWithContentDescription("新增").performClick()
        rule.onNodeWithText("新增记录").assertIsDisplayed()
        rule.onNodeWithText("记文字").performClick()
        rule.onNodeWithText("记录文字").assertIsDisplayed()
        rule.onNodeWithText("取消").performClick()
        rule.onNodeWithTag("tab-settings").performClick()
        rule.onNodeWithText("插件中心").assertDoesNotExist()
        rule.onNodeWithText("功能包").assertDoesNotExist()
        rule.onNodeWithText("工作流").performScrollTo().performClick()
        rule.onNodeWithText("在首页直接告诉 AI", substring = true).assertIsDisplayed()
        rule.runOnUiThread{rule.activity.onBackPressedDispatcher.onBackPressed()}
        rule.waitForIdle()
        rule.onNodeWithTag("atlas-list").performScrollToNode(hasText("数据管理"))
        rule.onNodeWithText("数据管理").performClick()
        rule.onNodeWithTag("atlas-list").performScrollToNode(hasText("备份全部数据"))
        rule.onNodeWithText("备份全部数据").assertIsDisplayed()
    }
    @Test fun ambiguousRecordCanChangeMetricBeforeSaving() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val date = java.time.LocalDate.now().toString()
        fun create(title: String, unit: String): String {
            val config = obj(
                "kind" to "ALLOCATION",
                "unit" to unit,
                "aggregate" to "SUM",
                "aliases" to JSONArray().put("半小时")
            )
            return vm.actions.single("atlas.createObject", obj("type" to "METRIC", "title" to title, "config" to config))
                .getJSONObject("steps").getJSONObject("result").getString("id")
        }
        val wrong = create("舞蹈练习", "小时")
        val right = create("吉他练习", "分钟")
        val args = obj("metricId" to wrong, "value" to "0.5", "date" to date)
        val step = obj("stepId" to "s1", "actionId" to "atlas.record", "args" to args)
        val plan = obj("title" to "记下半小时练习", "ai" to true, "steps" to JSONArray().put(step))
        PlanReview.assignMetricChoices(plan, "刚练了半小时", vm.store.objects(all = true))
        runBlocking { vm.execute(plan, true).join() }
        org.junit.Assert.assertTrue(vm.store.facts(wrong).isEmpty())
        org.junit.Assert.assertTrue(vm.ui.value.error.contains("归属"))
        runBlocking { vm.execute(plan.put("fromChoice", true), true).join() }
        rule.onNodeWithText("确认保存").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("记到：请选择").performScrollTo().performClick()
        rule.onNodeWithText("吉他练习").performScrollTo().performClick()
        rule.onNodeWithText("30 分钟").performScrollTo().assertIsDisplayed()
        capture("record-metric-review.png")
        rule.onNodeWithText("确认保存").performScrollTo().assertIsEnabled().performClick()
        rule.waitUntil(10000) { !vm.ui.value.busy && vm.ui.value.pending == null }
        rule.onNodeWithTag("command-status").assertIsDisplayed()
        org.junit.Assert.assertTrue(vm.store.facts(wrong).isEmpty())
        org.junit.Assert.assertEquals(0, vm.store.facts(right).single().s("value").toBigDecimal().compareTo(30.toBigDecimal()))
    }

    @Test fun themeEditorPreviewAndRestartRender() {
        var vm=ViewModelProvider(rule.activity)[AtlasModel::class.java]
        if(vm.store.metrics().none{it.s("title")=="浇水量"}) {
            val id=vm.actions.single("atlas.createObject",obj("type" to "METRIC","title" to "浇水量","config" to obj("kind" to "CHANGE","unit" to "ml","aggregate" to "SUM"))).getJSONObject("steps").getJSONObject("result").s("id")
            vm.actions.single("atlas.record",obj("metricId" to id,"value" to "250","date" to java.time.LocalDate.now().toString()))
        }
        runBlocking{vm.action("atlas.resetTheme",obj(),"默认主题").join()};rule.waitForIdle();capture("default-home.png")
        rule.onNodeWithTag("tab-history").performClick()
        rule.onNodeWithTag("atlas-list").performScrollToNode(hasTestTag("timeline-item"))
        rule.onAllNodesWithTag("timeline-item").onFirst().assertIsDisplayed()
        capture("timeline.png")
        rule.onNodeWithTag("tab-analytics").performClick()
        rule.waitUntil(10000){rule.onAllNodesWithTag("composition-pie").fetchSemanticsNodes().isNotEmpty()}
        val pieNode = rule.onAllNodesWithTag("composition-pie").onFirst()
        pieNode.performScrollTo().assertIsDisplayed()
        assertChartHasRenderedPixels(pieNode)
        capture("analysis-pie.png")
        val barTab = rule.onAllNodesWithText("柱状")
        if (barTab.fetchSemanticsNodes().isNotEmpty()) {
            barTab.onFirst().performScrollTo().performClick()
            rule.waitForIdle()
        }
        rule.waitUntil(10000){
            rule.onAllNodes(hasTestTag("composition-bar") or (hasTestTag("trend-chart") and hasContentDescription("柱状图", substring = true)))
                .fetchSemanticsNodes().isNotEmpty()
        }
        val barChart = if (rule.onAllNodesWithTag("composition-bar").fetchSemanticsNodes().isNotEmpty()) {
            rule.onAllNodesWithTag("composition-bar").onFirst()
        } else {
            rule.onAllNodes(hasTestTag("trend-chart") and hasContentDescription("柱状图", substring = true)).onFirst()
        }
        barChart.performScrollTo().assertIsDisplayed()
        assertChartHasRenderedPixels(barChart)
        capture("analysis-bars.png")
        rule.onNodeWithTag("tab-workspace").performClick()
        rule.onNodeWithTag("command-input").performClick().performTextInput("创建新的生活项目")
        rule.waitUntil(10000){androidx.core.view.ViewCompat.getRootWindowInsets(rule.activity.window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true}
        capture("keyboard.png");closeKeyboard()
        rule.onNodeWithTag("tab-settings").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick){it()};rule.waitUntil(10000){rule.onAllNodesWithText("外观").fetchSemanticsNodes().isNotEmpty()};rule.onNodeWithText("外观").performScrollTo().performClick();rule.onNodeWithText("已保存主题：${ThemeDefaults.TITLE}").assertExists();capture("theme-editor.png")
        rule.onNodeWithText("自定义配色").performScrollTo().performClick()
        rule.onNodeWithText("主题名称").performScrollTo().performTextClearance();rule.onNodeWithText("主题名称").performTextInput("粉紫日记");closeKeyboard()
        rule.onNodeWithText("主色").performScrollTo().performClick();rule.onNodeWithText("调色盘").assertExists();capture("color-picker.png")
        rule.onNodeWithText("HEX").performTextClearance();rule.onNodeWithText("HEX").performTextInput("#BAA1D7");rule.onNodeWithText("选择").performClick();closeKeyboard()
        val startGradient = org.json.JSONObject(vm.ui.value.themeConfig).getJSONObject("light").optBoolean("gradient")
        val startStops = org.json.JSONObject(vm.ui.value.themeConfig).getJSONObject("light").getJSONArray("stops").length()
        if (!startGradient) {
            rule.onNodeWithText("背景：纯色").performScrollTo().performClick();rule.onNodeWithText("渐变").performClick()
        }
        rule.onNodeWithText("添加色标").performScrollTo().performClick()
        rule.onNodeWithText("色标 3").performScrollTo().performClick();rule.onNodeWithText("HEX").performTextClearance();rule.onNodeWithText("HEX").performTextInput("#FBCBDF");rule.onNodeWithText("选择").performClick();closeKeyboard()
        rule.onNodeWithText("另存为新主题").performScrollTo().assertIsDisplayed();capture("gradient-editor.png");rule.onNodeWithText("另存为新主题").performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick){it()}
        rule.waitUntil(10000){vm.ui.value.themeId!=ThemeDefaults.ID && !vm.ui.value.busy}
        val savedId=vm.ui.value.themeId;val saved=org.json.JSONObject(vm.ui.value.themeConfig).getJSONObject("light")
        org.junit.Assert.assertEquals("#BAA1D7",saved.s("primary"));org.junit.Assert.assertTrue(saved.getBoolean("gradient"));org.junit.Assert.assertEquals((startStops + 1).coerceAtMost(5),saved.getJSONArray("stops").length())
        rule.onNodeWithText("单色主题图标").performScrollTo().assertIsDisplayed();capture("icon-masks.png")
        rule.activityRule.scenario.recreate();vm=ViewModelProvider(rule.activity)[AtlasModel::class.java];runBlocking{vm.refresh().join()};rule.waitForIdle();org.junit.Assert.assertEquals(savedId,vm.ui.value.themeId)
        rule.onNodeWithTag("tab-workspace").performClick();capture("custom-gradient-home.png")
        vm.clearPending();runBlocking{vm.action("atlas.setAppearance",obj("mode" to "dark"),"深色").join()};rule.waitForIdle();capture("dark-home.png")
        runBlocking{vm.action("atlas.resetTheme",obj(),"默认主题").join()}
    }
    @Test fun localInputAndTimelineEditWorkAcrossFourTabs() {
        val vm=ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val title="测试咖啡杯数"
        val metric = vm.actions.single("atlas.createObject",obj("type" to "METRIC","title" to title,
            "config" to obj("kind" to "CHANGE","unit" to "杯","aggregate" to "SUM")))
            .getJSONObject("steps").getJSONObject("result").s("id")
        runBlocking { vm.refresh().join() }
        listOf("workspace","history","analytics","settings").forEach { id -> rule.onNodeWithTag("tab-$id").assertIsDisplayed() }
        rule.onNodeWithText("空间管理").assertDoesNotExist()
        rule.onNodeWithTag("command-input").performClick()
        rule.waitUntil(10000){androidx.core.view.ViewCompat.getRootWindowInsets(rule.activity.window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true}
        rule.onNodeWithTag("command-input").performTextReplacement("记录今天${title}两杯")
        rule.onNodeWithTag("command-send").assertIsDisplayed().performClick()
        rule.waitUntil(10000) { vm.store.facts(metric).isNotEmpty() && !vm.ui.value.busy }
        closeKeyboard()
        rule.onNodeWithTag("tab-history").performClick()
        rule.onNodeWithTag("command-input").assertDoesNotExist()
        val row = hasTestTag("timeline-item") and hasAnyDescendant(hasText(title))
        rule.onNodeWithTag("atlas-list").performScrollToNode(row)
        rule.onNode(row).performClick()
        rule.waitUntil(5000) {
            rule.onAllNodes(hasContentDescription("修改", substring = true) and hasAnyAncestor(row)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNode(hasContentDescription("修改", substring = true) and hasAnyAncestor(row)).performClick()
        rule.onNodeWithText("数值").performTextReplacement("3")
        rule.onNodeWithText("保存").assertIsDisplayed().performClick()
        rule.waitUntil(10000) { vm.store.facts(metric).single().s("value")=="3" && !vm.ui.value.busy }
        rule.onNode(hasText("3 杯") and hasAnyAncestor(row)).assertIsDisplayed()
    }

    @Test fun switchingTabsKeepsTimelinePositionAndSettingsShowFeedback() {
        val vm=ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val title="位置测试 ${System.currentTimeMillis()}"
        val metric=vm.actions.single("atlas.createObject",obj("type" to "METRIC","title" to title,
            "config" to obj("kind" to "CHANGE","unit" to "条","aggregate" to "SUM")))
            .getJSONObject("steps").getJSONObject("result").s("id")
        repeat(18){value->vm.actions.single("atlas.record",obj("metricId" to metric,"value" to value.toString(),"date" to java.time.LocalDate.now().toString()))}
        runBlocking{vm.refresh().join()}
        rule.onNodeWithTag("tab-history").performClick()
        val row=hasTestTag("timeline-item") and hasAnyDescendant(hasText("8 条")) and hasAnyDescendant(hasText(title))
        rule.onNodeWithTag("atlas-list").performScrollToNode(row)
        rule.onNode(row).assertIsDisplayed()
        rule.onNodeWithTag("tab-settings").performClick()
        rule.onNodeWithText("外观").performClick()
        rule.onNodeWithText("已保存主题", substring = true).performScrollTo().performClick()
        rule.onNode(hasText("薰衣草") and hasAnyAncestor(isDialog())).performClick()
        rule.onNodeWithText("应用所选主题").performScrollTo().performClick()
        rule.waitUntil(10000){!vm.ui.value.busy && vm.ui.value.status=="外观已更新"}
        rule.waitUntil(10000){rule.onAllNodesWithText("外观已更新").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithText("外观已更新").assertIsDisplayed()
        rule.onNodeWithTag("tab-history").performClick()
        rule.onNode(row).assertIsDisplayed()
    }

    @Test fun pinnedChartCanChangeStyleAndHideWithoutDeletingData() {
        val vm=ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val date=java.time.LocalDate.now().toString()
        val metric=vm.actions.single("atlas.createObject",obj("type" to "METRIC","title" to "测量刻度",
            "config" to obj("kind" to "CHANGE","unit" to "格","aggregate" to "SUM")))
            .getJSONObject("steps").getJSONObject("result").s("id")
        vm.actions.single("atlas.record",obj("metricId" to metric,"value" to "12","date" to date))
        val view=vm.actions.single("atlas.createView",obj("title" to "刻度图表",
            "components" to JSONArray().put(obj("component" to "chart","metricId" to metric,"chart" to "line"))))
            .getJSONObject("steps").getJSONObject("result").s("id")
        runBlocking{vm.refresh().join()}
        rule.onNodeWithTag("tab-settings").performClick()
        rule.onNodeWithText("空间管理").performClick()
        rule.onNodeWithTag("atlas-list").performScrollToNode(hasText("刻度图表"))
        rule.onNodeWithText("刻度图表").performClick()
        rule.onNodeWithContentDescription("空间操作").performClick()
        rule.onNodeWithText("固定到分析").performClick()
        rule.waitUntil(10000){vm.store.one("atlas_layout",view)?.optInt("hidden")==0 && !vm.ui.value.busy}
        rule.onNodeWithTag("tab-analytics").performClick()
        val card = hasTestTag("pinned-board-card-$view")
        rule.waitUntil(10000){rule.onAllNodes(hasTestTag("trend-chart") and hasAnyAncestor(card)).fetchSemanticsNodes().isNotEmpty()}
        // 选前真实渲染断言：折线图
        rule.onNode(hasTestTag("trend-chart") and hasAnyAncestor(card) and hasContentDescription("折线图", substring = true)).assertIsDisplayed()
        // 点击切换到柱状图
        rule.onNode(hasText("柱状") and hasAnyAncestor(card)).performScrollTo().performClick()
        rule.waitUntil(10000){
            val config=org.json.JSONObject(vm.store.one("atlas_objects",view)!!.s("config"))
            config.getJSONArray("components").getJSONObject(0).s("chart")=="bar" && !vm.ui.value.busy
        }
        // 选后真实渲染断言：柱状图（含非空像素校验）
        val barTrend = rule.onNode(hasTestTag("trend-chart") and hasAnyAncestor(card) and hasContentDescription("柱状图", substring = true))
        barTrend.assertIsDisplayed()
        assertChartHasRenderedPixels(barTrend)
        // 切走再重进，依然保持柱状图渲染
        rule.onNodeWithTag("tab-workspace").performClick()
        rule.onNodeWithTag("tab-analytics").performClick()
        rule.onNode(hasTestTag("trend-chart") and hasAnyAncestor(card) and hasContentDescription("柱状图", substring = true)).assertIsDisplayed()
        // 从紧凑菜单隐藏，并验证保留原始数据
        rule.onNodeWithContentDescription("管理刻度图表").performScrollTo().performClick()
        rule.onNodeWithText("隐藏").performClick()
        rule.waitUntil(10000){vm.store.one("atlas_layout",view)?.optInt("hidden")==1 && !vm.ui.value.busy}
        rule.onAllNodes(card).assertCountEquals(0)
        org.junit.Assert.assertNotNull(vm.store.one("atlas_objects",view))
        org.junit.Assert.assertEquals("12",vm.store.facts(metric).single().s("value"))
    }

    @Test fun pinnedCompositionChartSwitchesBetweenRingAndBarAndSyncsWithConversation() {
        val vm = ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val date = java.time.LocalDate.now().toString()
        fun balanceMetric(title: String): String = vm.actions.single(
            "atlas.createObject",
            obj("type" to "METRIC", "title" to title, "config" to obj("kind" to "SNAPSHOT", "unit" to "元", "role" to "balance"))
        ).getJSONObject("steps").getJSONObject("result").s("id")
        val cash = balanceMetric("现金余额")
        val wechat = balanceMetric("微信余额")
        val alipay = balanceMetric("支付宝余额")
        val total = balanceMetric("总资产")
        vm.actions.single("atlas.record", obj("metricId" to cash, "value" to "5000", "date" to date))
        vm.actions.single("atlas.record", obj("metricId" to wechat, "value" to "8000", "date" to date))
        vm.actions.single("atlas.record", obj("metricId" to alipay, "value" to "12000", "date" to date))
        vm.actions.single("atlas.record", obj("metricId" to total, "value" to "25000", "date" to date))
        val view = vm.actions.single(
            "atlas.createView",
            obj(
                "title" to "总资产占比",
                "components" to JSONArray().put(
                    obj(
                        "component" to "chart",
                        "chart" to "ring",
                        "metricIds" to JSONArray(listOf(cash, wechat, alipay)),
                        "centerMetricId" to total,
                        "date" to date
                    )
                )
            )
        ).getJSONObject("steps").getJSONObject("result").s("id")
        vm.actions.single("atlas.layout", obj("objectId" to view, "first" to true, "hidden" to false))
        runBlocking { vm.refresh().join() }

        rule.onNodeWithTag("tab-analytics").performClick()
        val card = hasTestTag("pinned-board-card-$view")
        rule.waitUntil(10000) {
            rule.onAllNodes(hasTestTag("composition-pie") and hasAnyAncestor(card)).fetchSemanticsNodes().isNotEmpty()
        }
        // 选前：真实渲染圆环占比图，不提供趋势/日历假选项
        rule.onNode(hasTestTag("composition-pie") and hasAnyAncestor(card) and hasContentDescription("占比图", substring = true)).performScrollTo().assertIsDisplayed()
        rule.onAllNodes(hasTestTag("composition-bar") and hasAnyAncestor(card)).assertCountEquals(0)
        rule.onAllNodes(hasText("趋势") and hasAnyAncestor(card)).assertCountEquals(0)
        rule.onAllNodes(hasText("日历") and hasAnyAncestor(card)).assertCountEquals(0)

        // 1. UI 点击切换到柱状图 -> 立即真实切换为柱状图且保留项目
        rule.onNode(hasText("柱状") and hasAnyAncestor(card)).performScrollTo().performClick()
        rule.waitUntil(10000) {
            rule.onAllNodes(hasTestTag("composition-bar") and hasAnyAncestor(card)).fetchSemanticsNodes().isNotEmpty() && !vm.ui.value.busy
        }
        val compBar = rule.onNode(hasTestTag("composition-bar") and hasAnyAncestor(card) and hasContentDescription("柱状图", substring = true))
        compBar.performScrollTo().assertIsDisplayed()
        assertChartHasRenderedPixels(compBar)
        rule.onAllNodes(hasTestTag("composition-pie") and hasAnyAncestor(card)).assertCountEquals(0)
        rule.onNode(hasText("现金") and hasAnyAncestor(card)).performScrollTo().assertIsDisplayed()
        rule.onNode(hasText("微信") and hasAnyAncestor(card)).performScrollTo().assertIsDisplayed()
        rule.onNode(hasText("支付宝") and hasAnyAncestor(card)).performScrollTo().assertIsDisplayed()
        val savedAfterUi = org.json.JSONObject(vm.store.one("atlas_objects", view)!!.s("config"))
        org.junit.Assert.assertEquals("bar", savedAfterUi.getJSONArray("components").getJSONObject(0).s("chart"))

        // 2. 切换至独立看板视图与切换 Tab 后重新进入，依然保持柱状图渲染
        rule.onNodeWithTag("analysis-view-picker").performScrollTo().performClick()
        rule.onNode(hasText("看板 · 总资产占比") and hasAnyAncestor(isDialog())).performClick()
        rule.waitUntil(10000) {
            rule.onAllNodes(hasTestTag("composition-bar") and hasAnyAncestor(card)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNode(hasTestTag("composition-bar") and hasAnyAncestor(card)).performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("tab-workspace").performClick()
        rule.onNodeWithTag("tab-analytics").performClick()
        rule.onNode(hasTestTag("composition-bar") and hasAnyAncestor(card)).performScrollTo().assertIsDisplayed()

        // 3. 对话改图路径：通过 atlas.setChartType 改回 ring，屏幕立刻重绘为圆环
        runBlocking { vm.action("atlas.setChartType", obj("objectId" to view, "chart" to "ring"), "更改图表类型").join() }
        rule.waitUntil(10000) {
            rule.onAllNodes(hasTestTag("composition-pie") and hasAnyAncestor(card)).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNode(hasTestTag("composition-pie") and hasAnyAncestor(card)).performScrollTo().assertIsDisplayed()
        rule.onAllNodes(hasTestTag("composition-bar") and hasAnyAncestor(card)).assertCountEquals(0)

        // 4. 菜单隐藏 -> Snackbar 撤销恢复
        rule.onNodeWithContentDescription("管理总资产占比").performScrollTo().performClick()
        rule.onNodeWithText("隐藏").performClick()
        rule.waitUntil(10000) { vm.store.one("atlas_layout", view)?.optInt("hidden") == 1 && !vm.ui.value.busy }
        rule.onAllNodes(card).assertCountEquals(0)
        rule.onNodeWithText("撤销").performClick()
        rule.waitUntil(10000) { vm.store.one("atlas_layout", view)?.optInt("hidden") == 0 && !vm.ui.value.busy }
        rule.onNode(hasTestTag("composition-pie") and hasAnyAncestor(card)).performScrollTo().assertIsDisplayed()
    }

    @Test fun accountBalanceCanIncludeMoreThanOneLedger() {
        val vm=ViewModelProvider(rule.activity)[AtlasModel::class.java]
        val suffix=System.currentTimeMillis().toString()
        fun create(title:String,kind:String):String = vm.actions.single("atlas.createObject",obj(
            "type" to "METRIC","title" to title,"config" to obj("kind" to kind,"unit" to "元")
        )).getJSONObject("steps").getJSONObject("result").s("id")
        val balanceTitle="账户实测 $suffix"
        val firstTitle="账户流水甲 $suffix"
        val secondTitle="账户流水乙 $suffix"
        val snapshot=create(balanceTitle,"SNAPSHOT")
        val first=create(firstTitle,"CHANGE")
        val second=create(secondTitle,"CHANGE")
        val today=java.time.LocalDate.now()
        fun record(metric:String,date:String,value:String) {
            vm.actions.single("atlas.record",obj("metricId" to metric,"date" to date,"value" to value))
        }
        record(first,today.minusDays(2).toString(),"100")
        record(snapshot,today.minusDays(1).toString(),"300")
        record(first,today.toString(),"-15")
        record(second,today.toString(),"40")
        runBlocking{vm.refresh().join()}
        rule.onNodeWithTag("tab-analytics").performClick()
        rule.onNodeWithContentDescription("分析工具").performClick()
        rule.onNodeWithText("余额").performClick()
        rule.onNodeWithText("实测余额：请选择").performClick()
        rule.onNode(hasText(balanceTitle) and hasClickAction() and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        rule.onNode(hasText(firstTitle) and hasClickAction()).performScrollTo().performClick()
        rule.onNode(hasText(secondTitle) and hasClickAction()).performScrollTo().performClick()
        rule.onNodeWithText("计算").assertIsDisplayed().assertIsEnabled().performClick()
        rule.waitUntil(10000){
            !vm.ui.value.busy && vm.ui.value.result?.optJSONObject("steps")?.optJSONObject("result")
                ?.optBoolean("balanceProjection")==true
        }
        val result=vm.ui.value.result!!.getJSONObject("steps").getJSONObject("result")
        org.junit.Assert.assertEquals(0,result.s("value").toBigDecimal().compareTo("325".toBigDecimal()))
    }

    private fun closeKeyboard(){
        rule.activity.runOnUiThread{
            rule.activity.window.insetsController?.hide(android.view.WindowInsets.Type.ime())
            val token=rule.activity.currentFocus?.windowToken
            rule.activity.currentFocus?.clearFocus()
            (rule.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(token,0)
        }
        rule.waitUntil(10000){androidx.core.view.ViewCompat.getRootWindowInsets(rule.activity.window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())!=true}
        rule.waitForIdle();Thread.sleep(300)
    }

    private fun assertChartHasRenderedPixels(node: SemanticsNodeInteraction) {
        val image = node.captureToImage()
        val width = image.width
        val height = image.height
        org.junit.Assert.assertTrue("图表区域宽高需为正数", width > 16 && height > 16)
        val pixels = IntArray(width * height)
        image.readPixels(pixels)
        val distinctColors = HashSet<Int>()
        val step = maxOf(1, pixels.size / 4000)
        var i = 0
        while (i < pixels.size && distinctColors.size < 3) {
            distinctColors.add(pixels[i])
            i += step
        }
        org.junit.Assert.assertTrue("图表绘图区不可为单色空白画布（仅采到 ${distinctColors.size} 种色）", distinctColors.size >= 2)
    }

    @org.junit.After fun restoreDefault(){runCatching{val vm=ViewModelProvider(rule.activity)[AtlasModel::class.java];runBlocking{vm.action("atlas.resetTheme",obj(),"默认主题").join()}}}
    private fun capture(name:String) {
        rule.waitForIdle()
        val instrumentation=androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        val committed=java.util.concurrent.CountDownLatch(1)
        rule.activity.runOnUiThread{val view=rule.activity.window.decorView;view.viewTreeObserver.registerFrameCommitCallback{committed.countDown()};view.invalidate()}
        val frameCommitted = committed.await(3,java.util.concurrent.TimeUnit.SECONDS)
        org.junit.Assert.assertTrue("等待帧提交超时: $name", frameCommitted)
        val bitmap=instrumentation.uiAutomation.takeScreenshot()
        val context=instrumentation.targetContext
        val values=android.content.ContentValues().apply{put(android.provider.MediaStore.Images.Media.DISPLAY_NAME,name);put(android.provider.MediaStore.Images.Media.MIME_TYPE,"image/png");put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,"Pictures/LifeAtlas")}
        val uri=context.contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values)!!
        context.contentResolver.openOutputStream(uri)!!.use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
    }
}
