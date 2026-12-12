package com.lifeatlas.app

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId

@Composable
fun Pick(label: String, choices: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val title = choices.firstOrNull { it.first == selected }?.second ?: "请选择"
    AtlasControl("$label：$title", AtlasSymbol.Filter, onClick = { expanded = true })
    if (expanded) ChoiceDialog(label, choices, selected, onDismiss = { expanded = false }) {
        expanded = false
        onSelect(it)
    }
}

@Composable
internal fun ChoiceDialog(
    title: String, choices: List<Pair<String, String>>, selected: String,
    onDismiss: () -> Unit, addAction: (() -> Unit)? = null,
    secondaryAction: Pair<String, () -> Unit>? = null, onSelect: (String) -> Unit
) {
    var search by remember { mutableStateOf("") }
    val filtered = remember(choices, search) { choices.filter { it.second.contains(search.trim(), ignoreCase = true) } }
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(title) },
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (choices.size > 8) OutlinedTextField(search, { search = it },
                    modifier = Modifier.fillMaxWidth(), label = { Text("搜索") }, singleLine = true)
                if (filtered.isEmpty()) {
                    Text(if (choices.isEmpty() && addAction != null) "建一个指标，就可以保存第一条记录。"
                        else if (choices.isEmpty()) "暂无可选项" else "没有匹配项", color = colors.onSurfaceVariant)
                } else {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(filtered) { (id, label) ->
                            val active = selected == id
                            androidx.compose.material3.Surface(
                                shape = MaterialTheme.shapes.small,
                                color = if (active) colors.primaryContainer.copy(alpha = 0.65f) else androidx.compose.ui.graphics.Color.Transparent
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .selectable(active, role = Role.RadioButton, onClick = { onSelect(id) })
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
                                        color = if (active) colors.primary else colors.onSurface)
                                    if (active) AtlasGlyph(AtlasSymbol.Check, colors.primary, size = 18.dp)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (addAction == null) TextButton(onClick = onDismiss) { Text("关闭") }
            else Button(onClick = addAction) {
                AtlasGlyph(AtlasSymbol.Plus, size = 16.dp)
                Spacer(Modifier.width(5.dp))
                Text("新建指标")
            }
        },
        dismissButton = when {
            addAction != null -> ({ TextButton(onClick = onDismiss) { Text("取消") } })
            secondaryAction != null -> ({ TextButton(onClick = secondaryAction.second) { Text(secondaryAction.first) } })
            else -> null
        }
    )
}
@Composable
fun ObjectDialog(
    parent: String?, objects: List<JSONObject>, onDismiss: () -> Unit,
    metricOnly: Boolean = false, firstRecord: Boolean = false, busy: Boolean = false, saveError: String = "",
    onSave: (String, String, JSONObject) -> Unit
) {
    var type by remember(metricOnly){mutableStateOf(if(metricOnly) "METRIC" else "PROJECT")};var name by remember{mutableStateOf("")};var kind by remember{mutableStateOf("SNAPSHOT")};var unit by remember{mutableStateOf("")};var aggregate by remember{mutableStateOf("LAST_SNAPSHOT")};var role by remember{mutableStateOf("")};var fields by remember{mutableStateOf<List<JSONObject>>(emptyList())};var addField by remember{mutableStateOf(false)}
    var limits by remember{mutableStateOf(false)}
    var aliases by remember{mutableStateOf("")}
    var minimum by remember{mutableStateOf("")}
    var maximum by remember{mutableStateOf("")}
    var decimals by remember{mutableStateOf("")}
    var error by remember{mutableStateOf("")}
    val title = if (metricOnly) "新建指标" else "新建"
    val parentTitle = objects.firstOrNull { it.s("id") == parent }?.s("title")
    AlertDialog(onDismissRequest={if(!busy) onDismiss()},title={Text(listOfNotNull(title,parentTitle).joinToString(" · "))},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
        if (!metricOnly) Pick("类型",listOf("WORKSPACE","FOLDER","PROJECT","METRIC","DASHBOARD").map{it to typeName(it)},type){type=it}
        OutlinedTextField(name,{name=it;error=""},label={Text(if(metricOnly) "指标名称" else "名称")},modifier=Modifier.fillMaxWidth(),singleLine=true,enabled=!busy)
        if(type=="METRIC") {
            OutlinedTextField(unit,{unit=it;error=""},label={Text("单位，如 kg、页、分钟")},modifier=Modifier.fillMaxWidth(),singleLine=true,enabled=!busy)
            Pick("记录方式",kinds.map{it to kindName(it)},kind){kind=it;if(it=="ALLOCATION" && !Units.isTime(unit))unit="分钟";aggregate=if(it=="SNAPSHOT") "LAST_SNAPSHOT" else "SUM";error=""}
            OutlinedButton(onClick={limits=!limits}){Text(if(limits) "收起高级设置" else "高级设置")}
            if (!metricOnly || limits) {
                Pick("统计方式",aggregateMethods.map{it to methodName(it)},aggregate){aggregate=it}
                Pick("专业规则",listOf("" to "通用指标","income" to "收入（正值）","expense" to "支出（负值）","balance" to "账户余额快照","accountChange" to "账户流水","sleep" to "睡眠时长"),role){role=it;when(it){"balance"->{kind="SNAPSHOT";aggregate="LAST_SNAPSHOT";unit="CNY"};"income","expense","accountChange"->{kind="CHANGE";aggregate="SUM";unit="CNY"};"sleep"->{kind="ALLOCATION";aggregate="SUM";unit="小时"}}}
                fields.forEach{Text("${it.s("title")} · ${it.s("type")}")};TextButton(onClick={addField=true}){Text("添加自定义字段")}
            }
            if(limits) {
                OutlinedTextField(aliases,{aliases=it;error=""},label={Text("别名，每行一个")},modifier=Modifier.fillMaxWidth())
                OutlinedTextField(minimum,{minimum=it;error=""},label={Text("最小值")},modifier=Modifier.fillMaxWidth())
                OutlinedTextField(maximum,{maximum=it;error=""},label={Text("最大值")},modifier=Modifier.fillMaxWidth())
                OutlinedTextField(decimals,{decimals=it;error=""},label={Text("最多小数位")},modifier=Modifier.fillMaxWidth())
            }
        }
        error.ifBlank { saveError }.takeIf(String::isNotBlank)?.let { Text(it,color=MaterialTheme.colorScheme.error) }
    }},confirmButton={Button(enabled=!busy && name.isNotBlank(),onClick={
        val trimmedName = name.trim()
        val config=if(type=="METRIC") obj("kind" to kind,"unit" to unit.trim(),"aggregate" to aggregate,"role" to role,"fields" to JSONArray(fields))
            .apply {
                minimum.trim().takeIf{it.isNotEmpty()}?.let{put("minimum",it)}
                maximum.trim().takeIf{it.isNotEmpty()}?.let{put("maximum",it)}
                decimals.trim().takeIf{it.isNotEmpty()}?.let{put("decimalPlaces",it)}
                val names=aliases.lineSequence().map(String::trim).filter{it.isNotBlank()}.distinct().toList()
                if(names.isNotEmpty())put("aliases",JSONArray(names))
            } else JSONObject()
        val validation = runCatching {
            require(trimmedName.length <= 120) { "名称最多 120 字" }
            if (type == "METRIC") validateMetric(config)
            if (metricOnly) require(objects.none {
                it.s("type") == "METRIC" && it.optInt("archived") == 0 && it.s("parent_id") == parent.orEmpty() &&
                    it.s("title").equals(trimmedName, ignoreCase = true)
            }) { "已有「$trimmedName」，可从已有指标中选用。" }
        }
        if(validation.isSuccess) onSave(type,trimmedName,config)
        else error=validation.exceptionOrNull()?.message ?: "请核对数值限制"
    }){Text(if(firstRecord) "继续记录" else "创建")}},dismissButton={TextButton(onClick=onDismiss,enabled=!busy){Text("取消")}})
    if(addField) FieldDialog(onDismiss={addField=false},onSave={fields=fields+it;addField=false})
}
@Composable fun FieldDialog(onDismiss:()->Unit,onSave:(JSONObject)->Unit) {
    var title by remember{mutableStateOf("")};var id by remember{mutableStateOf("")};var type by remember{mutableStateOf("text")};var required by remember{mutableStateOf(false)};var options by remember{mutableStateOf("")}
    AlertDialog(onDismissRequest=onDismiss,title={Text("自定义字段")},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
        OutlinedTextField(title,{title=it},label={Text("显示名称")},modifier=Modifier.fillMaxWidth());OutlinedTextField(id,{id=it},label={Text("字段标识，英文字母开头")},modifier=Modifier.fillMaxWidth())
        Pick("字段类型",listOf("text" to "文字","decimal" to "数字","date" to "日期","boolean" to "是/否","choice" to "选项"),type){type=it}
        if(type=="choice") OutlinedTextField(options,{options=it},label={Text("选项，每行一个")},modifier=Modifier.fillMaxWidth(),minLines=2)
        Row{Checkbox(required,{required=it});Text("必填",Modifier.padding(top=12.dp))}
    }},confirmButton={TextButton(enabled=title.isNotBlank() && id.matches(Regex("[a-zA-Z][a-zA-Z0-9_]{0,39}")),onClick={onSave(obj("id" to id,"title" to title,"type" to type,"required" to required,"options" to JSONArray(options.lines().filter{it.isNotBlank()})))}){Text("添加")}},dismissButton={TextButton(onClick=onDismiss){Text("取消")}})
}
@Composable fun ManageDialog(o:JSONObject,objects:List<JSONObject>,vm:AtlasModel,onDismiss:()->Unit) {
    var title by remember{mutableStateOf(o.s("title"))};var parent by remember{mutableStateOf(o.s("parent_id"))};var field by remember{mutableStateOf(false)};var relate by remember{mutableStateOf("")}
    AlertDialog(onDismissRequest=onDismiss,title={Text("管理${o.s("title")}")},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
        OutlinedTextField(title,{title=it},label={Text("名称")},modifier=Modifier.fillMaxWidth())
        Pick("移动到",listOf("" to "根空间")+objects.filter{it.s("id")!=o.s("id") && it.s("type") in setOf("FOLDER","PROJECT","WORKSPACE","DASHBOARD")}.map{it.s("id") to it.s("title")},parent){parent=it}
        if(o.s("type")=="METRIC")TextButton(onClick={field=true}){Text("增加字段")}
        Pick("关联对象",objects.filter{it.s("id")!=o.s("id")}.map{it.s("id") to it.s("title")},relate){relate=it}
        if(relate.isNotEmpty())TextButton(onClick={vm.action("atlas.relate",obj("fromId" to o.s("id"),"toId" to relate,"kind" to "display"),"关联对象");onDismiss()}){Text("添加关联")}
        TextButton(onClick={vm.action("atlas.updateObject",obj("id" to o.s("id"),"archived" to (o.optInt("archived")==0)),"更新归档状态");onDismiss()}){Text(if(o.optInt("archived")==0) "归档" else "恢复归档")}
    }},confirmButton={TextButton(onClick={vm.action("atlas.updateObject",obj("id" to o.s("id"),"title" to title,"parentId" to parent.ifEmpty{null}),"更新${o.s("title")}");onDismiss()}){Text("保存")}},dismissButton={TextButton(onClick=onDismiss){Text("关闭")}})
    if(field)FieldDialog(onDismiss={field=false},onSave={f->val c=JSONObject(o.s("config"));val fields=c.optJSONArray("fields") ?: JSONArray();fields.put(f);c.put("fields",fields);vm.action("atlas.updateObject",obj("id" to o.s("id"),"config" to c),"增加字段");field=false;onDismiss()})
}
private val nutritionFieldPattern = Regex(
    "热量|卡路里|千卡|大卡|营养|蛋白质|蛋白|碳水|脂肪|膳食纤维|纤维|糖分|钠|维生素|calorie|kcal|nutrition|protein|carb|fat|fiber|sodium|sugar",
    RegexOption.IGNORE_CASE
)
private val valueFieldPattern = Regex("金额|餐费|费用|价格|花费|实付|amount|cost|price|fee|money|expense", RegexOption.IGNORE_CASE)
private val mealOrExpenseTitlePattern = Regex("餐|饭|饮食|吃|消费|支出|外卖|食堂")

private fun collectExpressionFields(expr: JSONObject?, out: MutableSet<String>) {
    if (expr == null) return
    expr.s("field").takeIf(String::isNotBlank)?.let(out::add)
    expr.optJSONArray("args")?.objects()?.forEach { collectExpressionFields(it, out) }
}

internal fun partitionFormFields(
    metricTitle: String,
    config: JSONObject,
    definitions: List<JSONObject>,
    existingFields: JSONObject = JSONObject()
): Pair<List<JSONObject>, List<JSONObject>> {
    if (definitions.isEmpty()) return emptyList<JSONObject>() to emptyList()
    val exprFields = mutableSetOf<String>().also { collectExpressionFields(config.optJSONObject("expression"), it) }
    val isExpenseTarget = config.s("role") == "expense" ||
        Units.currency(config.s("unit")) == "CNY" ||
        mealOrExpenseTitlePattern.containsMatchIn(metricTitle)
    val primary = mutableListOf<JSONObject>()
    val secondary = mutableListOf<JSONObject>()
    for (field in definitions) {
        val id = field.s("id")
        val title = field.s("title", id)
        val filled = existingFields.s(id).isNotBlank()
        val required = field.optBoolean("required")
        val inFormula = id in exprFields
        val isNutrition = nutritionFieldPattern.containsMatchIn(title) || nutritionFieldPattern.containsMatchIn(id)
        val isValueRelated = valueFieldPattern.containsMatchIn(title) || valueFieldPattern.containsMatchIn(id)
        val keepPrimary = required || filled || inFormula || isValueRelated ||
            (!isNutrition && !isExpenseTarget && definitions.size <= 2)
        if (keepPrimary) primary.add(field) else secondary.add(field)
    }
    return primary to secondary
}

@Composable
fun RecordDialog(
    metric: JSONObject, events: List<JSONObject> = emptyList(), onDismiss: () -> Unit, onSave: (JSONObject) -> Unit,
    pinnedEventId: String? = null, initialDate: String = "", busy: Boolean = false, saveError: String = "",
    accountChoices: List<String> = emptyList(), defaultAccount: String = ""
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val colors = MaterialTheme.colorScheme
    val config = remember(metric) { JSONObject(metric.s("config")) }
    val fields = config.optJSONArray("fields")?.objects().orEmpty()
    val (primaryFields, secondaryFields) = remember(metric.s("title"), config.toString()) {
        partitionFormFields(metric.s("title"), config, fields)
    }
    var showMoreFields by rememberSaveable(metric.s("id")) { mutableStateOf(false) }
    val allocation = config.s("kind") == "ALLOCATION"
    val role = config.s("role")
    val expense = role == "expense"
    val isCnyCashflow = role in setOf("expense", "income") && Units.currency(config.s("unit")) == "CNY"
    val unit = config.s("unit").let { if (it == "CNY") "元" else it }
    val isExpression = config.has("expression")
    var value by rememberSaveable { mutableStateOf("") }
    var date by rememberSaveable { mutableStateOf(initialDate.ifBlank { LocalDate.now().toString() }) }
    var dateEdited by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    var selectedAccount by rememberSaveable(metric.s("id"), defaultAccount) {
        mutableStateOf(if (isCnyCashflow && defaultAccount in accountChoices) defaultAccount else "")
    }
    var eventId by rememberSaveable { mutableStateOf("") }
    var fieldValues by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var localError by remember { mutableStateOf("") }
    var timeMode by rememberSaveable { mutableStateOf("date") }
    var start by rememberSaveable { mutableStateOf("") }
    var end by rememberSaveable { mutableStateOf("") }
    var zone by rememberSaveable { mutableStateOf(ZoneId.systemDefault().id) }
    var showZone by rememberSaveable { mutableStateOf(false) }
    val interval = timeMode == "interval"
    LaunchedEffect(initialDate) { if (initialDate.isNotBlank() && !dateEdited) date = initialDate }

    fun pickTime(key: String) {
        runCatching {
            val selectedZone = ZoneId.of(zone)
            val existing = if (key == "end") end else start
            val local = existing.takeIf(String::isNotBlank)?.let { Instant.parse(it).atZone(selectedZone) }
            chooseInstant(context, local?.toLocalDate()?.toString() ?: date, zone, local?.toLocalTime()) { time ->
                if (key == "end") end = time else {
                    start = time
                    date = Instant.parse(time).atZone(selectedZone).toLocalDate().toString()
                    dateEdited = true
                }
                localError = ""
            }
        }.onFailure { localError = it.message.orEmpty() }
    }

    fun save(incomplete: Boolean) {
        runCatching {
            val enteredDate = LocalDate.parse(date)
            val selectedZone = ZoneId.of(zone)
            val fieldData = JSONObject(fieldValues)
            validateFields(config, fieldData, incomplete)
            val metricValue = if (interval || isExpression) null else value.trim().ifBlank { null }
            metricValue?.let(::decimal)
            val args = obj(
                "metricId" to metric.s("id"), "eventId" to (pinnedEventId ?: eventId.ifBlank { null }),
                "value" to metricValue, "date" to enteredDate.toString(), "zone" to selectedZone.id,
                "fields" to fieldData, "allowIncomplete" to incomplete
            )
            if (expense && name.isNotBlank()) args.put("recordTitle", name.trim())
            if (isCnyCashflow && accountChoices.isNotEmpty()) {
                if (selectedAccount.isNotBlank()) args.put("account", selectedAccount)
                else args.put("noDefaultAccount", true)
            }
            if (timeMode == "instant") {
                require(start.isNotBlank()) { "请选择发生时间" }
                args.put("occurredAt", start).put("date", Instant.parse(start).atZone(selectedZone).toLocalDate().toString())
            }
            if (interval) {
                require(start.isNotBlank() && end.isNotBlank()) { "请选择开始和结束时间" }
                val from = Instant.parse(start)
                require(Instant.parse(end) >= from) { "结束时间不能早于开始时间" }
                args.put("startAt", start).put("endAt", end).put("date", from.atZone(selectedZone).toLocalDate().toString())
            }
            localError = ""
            onSave(args)
        }.onFailure { localError = it.message ?: "请检查填写的内容" }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() }, title = { Text("记录${metric.s("title")}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!isExpression && !interval) {
                    val label = if (expense) "金额" else if (allocation) "时长" else "数值"
                    OutlinedTextField(value, { value = it; localError = "" },
                        label = { Text(listOf(label, unit).filter(String::isNotBlank).joinToString(" · ")) },
                        modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                }
                if (expense) OutlinedTextField(name, { name = it }, label = { Text("商户或事项（可选）") },
                    modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
                if (isCnyCashflow && accountChoices.isNotEmpty()) {
                    val accountOptions = accountChoices.map { it to it } + ("" to "不绑账户")
                    Pick(if (expense) "扣款账户" else "入账账户", accountOptions, selectedAccount) {
                        selectedAccount = it
                        localError = ""
                    }
                }
                val timeOptions = if (allocation) listOf("date" to "仅时长", "interval" to "起止时段")
                    else listOf("date" to "仅日期", "instant" to "具体时刻")
                Pick("时间", timeOptions, timeMode) { timeMode = it; localError = "" }
                if (timeMode == "date") DateInput("发生日期", date) { date = it; dateEdited = true }
                else {
                    val label = if (interval) "开始时间" else "发生时间"
                    AtlasControl(if (start.isBlank()) "选择$label" else "$label · ${formatInstant(start, zone)}",
                        AtlasSymbol.Calendar, onClick = { pickTime("start") })
                    if (interval) AtlasControl(if (end.isBlank()) "选择结束时间" else "结束时间 · ${formatInstant(end, zone)}",
                        AtlasSymbol.Calendar, onClick = { pickTime("end") })
                    TextButton(onClick = { showZone = !showZone }, contentPadding = PaddingValues(horizontal = 0.dp)) {
                        Text(if (showZone) "收起时区" else "调整时区")
                    }
                    if (showZone) OutlinedTextField(zone, { zone = it; start = ""; end = "" },
                        label = { Text("时区") }, modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
                }
                if (pinnedEventId == null && events.isNotEmpty()) {
                    val savedEvents = events.map { it.s("id") to it.s("raw_input").ifBlank { it.s("local_date", "未指定日期") } }
                    Pick("关联事件", listOf("" to "新事件") + savedEvents, eventId) { eventId = it }
                }
                primaryFields.forEach { field ->
                    val id = field.s("id")
                    DynamicField(field, fieldValues[id].orEmpty()) { fieldValues = fieldValues + (id to it) }
                }
                if (secondaryFields.isNotEmpty()) {
                    TextButton(
                        onClick = { showMoreFields = !showMoreFields },
                        contentPadding = PaddingValues(horizontal = 0.dp)
                    ) {
                        Text(if (showMoreFields) "收起更多字段" else "更多字段（${secondaryFields.size}）")
                    }
                    if (showMoreFields) {
                        secondaryFields.forEach { field ->
                            val id = field.s("id")
                            DynamicField(field, fieldValues[id].orEmpty()) { fieldValues = fieldValues + (id to it) }
                        }
                    }
                }
                val error = localError.ifBlank { saveError }
                if (error.isNotBlank()) Text(error, color = colors.error)
                if (fields.any { it.optBoolean("required") && fieldValues[it.s("id")].isNullOrBlank() }) {
                    TextButton(enabled = !busy, onClick = { save(true) }) { Text("先保存，稍后补填") }
                }
            }
        },
        confirmButton = { Button(enabled = !busy, onClick = { save(false) }) { Text(if (busy) "正在保存…" else "保存") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
fun EditFactDialog(
    f: JSONObject, metric: JSONObject? = null, onDismiss: () -> Unit, onSave: (JSONObject) -> Unit, onDelete: () -> Unit,
    busy: Boolean = false, saveError: String = "", accountChoices: List<String> = emptyList()
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val colors = MaterialTheme.colorScheme
    val zone = runCatching { ZoneId.of(f.s("zone")) }.getOrDefault(ZoneId.systemDefault())
    val config = remember(f, metric) { JSONObject(metric?.s("config") ?: f.s("metric_config", "{}")) }
    val originalFields = remember(f) { JSONObject(f.s("fields_json", "{}")) }
    val definitions = config.optJSONArray("fields")?.objects().orEmpty()
    val (primaryFields, secondaryFields) = remember(f.s("id"), metric?.s("title"), config.toString()) {
        partitionFormFields(metric?.s("title") ?: f.s("metric_title"), config, definitions, originalFields)
    }
    var showMoreFields by rememberSaveable(f.s("id")) { mutableStateOf(false) }
    val resolvedNumStr = remember(f.s("id"), f.s("value"), originalFields.toString(), config.toString()) {
        safeResolveRecordValue(f.s("value").toBigDecimalOrNull(), originalFields, config).value?.toPlainString()
            ?: f.s("value")
    }
    val displayedValue = displayDecimal(resolvedNumStr, displayPlaces(config))
    val role = config.s("role")
    val isCnyCashflow = role in setOf("expense", "income") && Units.currency(config.s("unit")) == "CNY" &&
        originalFields.s("flow") != "transfer"
    val originalAccount = remember(f.s("id"), originalFields.toString()) {
        originalFields.s("account").ifBlank { originalFields.s("accountName") }.trim()
            .let { if (it.isBlank()) "" else normalizeAccountBaseName(it) }
    }
    var value by rememberSaveable(f.s("id")) { mutableStateOf(displayedValue) }
    var date by rememberSaveable(f.s("id")) { mutableStateOf(f.s("local_date")) }
    var name by rememberSaveable(f.s("id")) { mutableStateOf(originalFields.s("_recordTitle")) }
    var selectedAccount by rememberSaveable(f.s("id")) { mutableStateOf(originalAccount) }
    var occurred by rememberSaveable(f.s("id")) { mutableStateOf(f.s("occurred_at")) }
    var start by rememberSaveable(f.s("id")) { mutableStateOf(f.s("start_at")) }
    var end by rememberSaveable(f.s("id")) { mutableStateOf(f.s("end_at")) }
    var fields by remember(f.s("id")) { mutableStateOf(originalFields.copyJson()) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var clearTime by rememberSaveable { mutableStateOf(false) }
    var localError by remember { mutableStateOf("") }
    val wasInterval = f.s("start_at").isNotBlank() && f.s("end_at").isNotBlank()
    val isSleep = isSleepMetric(metric?.s("title") ?: f.s("metric_title"), config)
    val timed = if (wasInterval) !clearTime else occurred.isNotBlank() && !clearTime
    val term = if (config.s("kind") == "ALLOCATION") (if (wasInterval && !clearTime && isSleep) "净睡/有效时长" else "时长") else "数值"
    val unit = config.s("unit").let { if (it == "CNY") "元" else it }

    fun pick(existing: String, receive: (String) -> Unit) {
        val old = existing.takeIf(String::isNotBlank)?.let { Instant.parse(it).atZone(zone) }
        chooseInstant(context, old?.toLocalDate()?.toString() ?: date, zone.id, old?.toLocalTime(), receive)
    }

    fun save() {
        runCatching {
            val expected = f.optLong("revision")
            val args = obj("id" to f.s("id"), "_expectedRevision" to expected.takeIf { it > 0 })
            if (expected <= 0) args.remove("_expectedRevision")
            val newValue = value.trim()
            val valueChanged = !config.has("expression") && newValue != displayedValue
            if (!wasInterval || clearTime) {
                if (valueChanged) {
                    if (newValue.isNotBlank()) decimal(newValue)
                    args.put("value", newValue.ifBlank { null } ?: JSONObject.NULL)
                }
            } else {
                val first = Instant.parse(start)
                val last = Instant.parse(end)
                require(last >= first) { "结束时间不能早于开始时间" }
                if (start != f.s("start_at") || end != f.s("end_at")) {
                    args.put("startAt", start).put("endAt", end)
                }
                if (isSleep && valueChanged && newValue.isNotBlank()) {
                    decimal(newValue)
                    args.put("value", newValue).put("allowDurationMismatch", true)
                    fields = fields.copyJson().put("_durationMode", "net")
                }
            }
            val actualDate = when {
                !timed -> LocalDate.parse(date)
                wasInterval && start == f.s("start_at") -> LocalDate.parse(date.ifBlank { f.s("local_date") })
                wasInterval -> if (isSleep && date != f.s("local_date")) LocalDate.parse(date) else Instant.parse(start).atZone(zone).toLocalDate()
                else -> Instant.parse(occurred).atZone(zone).toLocalDate()
            }
            if (actualDate.toString() != f.s("local_date")) args.put("date", actualDate.toString())
            if (clearTime) args.put("clearTime", true)
            else if (!wasInterval && occurred != f.s("occurred_at")) args.put("occurredAt", occurred)
            if (name.trim() != originalFields.s("_recordTitle")) args.put("recordTitle", name.trim())
            if (isCnyCashflow && selectedAccount != originalAccount) {
                args.put("account", selectedAccount.ifBlank { "none" })
            }
            val change = JSONObject()
            definitions.forEach { field ->
                val id = field.s("id")
                if (fields.s(id) != originalFields.s(id)) change.put(id, fields.s(id))
            }
            if (fields.s("_durationMode") != originalFields.s("_durationMode")) {
                change.put("_durationMode", fields.s("_durationMode"))
            }
            if (change.length() > 0) {
                val stillMissingRequired = definitions.any {
                    it.optBoolean("required") && fields.s(it.s("id")).isBlank()
                }
                val preserveIncomplete = originalFields.optBoolean("_incomplete") && stillMissingRequired
                validateFields(config, fields, preserveIncomplete)
                args.put("fields", change).put("allowIncomplete", preserveIncomplete)
            }
            val modified = args.keys().asSequence().any { it != "id" && it != "_expectedRevision" }
            localError = ""
            if (!modified) onDismiss() else onSave(args)
        }.onFailure { localError = it.message ?: "请检查填写的内容" }
    }

    val filledPrimaryFields = primaryFields.filter { fields.s(it.s("id")).isNotBlank() }
    val emptyPrimaryFields = primaryFields.filter { fields.s(it.s("id")).isBlank() }
    val preferFieldsFirst = f.s("value").isBlank() && filledPrimaryFields.isNotEmpty()
    val showValueInput = !config.has("expression") && (!wasInterval || clearTime || isSleep)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() }, title = { Text("修改 · ${recordTitle(f)}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (preferFieldsFirst) {
                    filledPrimaryFields.forEach { field ->
                        val id = field.s("id")
                        DynamicField(field, fields.s(id)) { fields = fields.copyJson().put(id, it) }
                    }
                }
                if (showValueInput) {
                    OutlinedTextField(value, { value = it; localError = "" },
                        label = { Text(listOf(term, unit).filter(String::isNotBlank).joinToString(" · ")) },
                        modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                }
                if (config.s("role") == "expense" || originalFields.has("_recordTitle")) {
                    OutlinedTextField(name, { name = it }, label = { Text("商户或事项") },
                        modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
                }
                if (isCnyCashflow && (accountChoices.isNotEmpty() || originalAccount.isNotBlank())) {
                    val mergedAccounts = (accountChoices + listOfNotNull(originalAccount.takeIf(String::isNotBlank))).distinct()
                    val accountOptions = mergedAccounts.map { it to it } + ("" to "不绑账户")
                    Pick(if (role == "expense") "扣款账户" else "入账账户", accountOptions, selectedAccount) {
                        selectedAccount = it
                        localError = ""
                    }
                }
                if (!timed || (wasInterval && !clearTime && isSleep)) {
                    DateInput(if (wasInterval && !clearTime) "归属日期" else "发生日期", date) { date = it; localError = "" }
                }
                if (wasInterval) {
                    if (!clearTime) {
                        AtlasControl("开始 · ${formatInstant(start, zone.id)}", AtlasSymbol.Calendar,
                            onClick = { pick(start) { start = it; localError = "" } })
                        AtlasControl("结束 · ${formatInstant(end, zone.id)}", AtlasSymbol.Calendar,
                            onClick = { pick(end) { end = it; localError = "" } })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(clearTime, { clearTime = it }, enabled = !busy)
                        Text("仅保留时长")
                    }
                } else {
                    if (!clearTime) AtlasControl(
                        if (occurred.isBlank()) "添加具体时刻" else "发生 · ${formatInstant(occurred, zone.id)}",
                        AtlasSymbol.Calendar, onClick = { pick(occurred) { occurred = it; localError = "" } }
                    )
                    if (occurred.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(clearTime, { clearTime = it }, enabled = !busy)
                        Text("仅保留日期")
                    }
                }
                (if (preferFieldsFirst) emptyPrimaryFields else primaryFields).forEach { field ->
                    val id = field.s("id")
                    DynamicField(field, fields.s(id)) { fields = fields.copyJson().put(id, it) }
                }
                if (secondaryFields.isNotEmpty()) {
                    TextButton(
                        onClick = { showMoreFields = !showMoreFields },
                        contentPadding = PaddingValues(horizontal = 0.dp)
                    ) {
                        Text(if (showMoreFields) "收起更多字段" else "更多字段（${secondaryFields.size}）")
                    }
                    if (showMoreFields) {
                        secondaryFields.forEach { field ->
                            val id = field.s("id")
                            DynamicField(field, fields.s(id)) { fields = fields.copyJson().put(id, it) }
                        }
                    }
                }
                val error = localError.ifBlank { saveError }
                if (error.isNotBlank()) Text(error, color = colors.error)
                TextButton(enabled = !busy, onClick = { confirmDelete = true }) {
                    Text("删除此记录", color = colors.error)
                }
            }
        },
        confirmButton = { Button(enabled = !busy, onClick = ::save) { Text(if (busy) "正在保存…" else "保存") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } }
    )
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false }, title = { Text("删除这条记录？") },
        text = { Text(recordTitle(f)) },
        confirmButton = { Button(onClick = { confirmDelete = false; onDelete() }) { Text("删除") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } }
    )
}
@Composable
fun DateInput(label: String, date: String, onChange: (String) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    val title = if (date.isBlank()) label else "$label：$date"
    AtlasControl(title, AtlasSymbol.Calendar, onClick = { picking = true })
    if (picking) {
        val initial = runCatching { LocalDate.parse(date) }.getOrDefault(LocalDate.now())
        DayChoiceDialog(
            selectedDate = initial,
            onDismiss = { picking = false },
            onSelect = { picked ->
                picking = false
                onChange(picked.toString())
            }
        )
    }
}

internal fun pickDate(context: Context, date: String, onChange: (String) -> Unit) {
    val initial = runCatching { LocalDate.parse(date) }.getOrDefault(LocalDate.now())
    android.app.DatePickerDialog(context, { _, year, month, day ->
        onChange(LocalDate.of(year, month + 1, day).toString())
    }, initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
}
fun chooseInstant(context:android.content.Context,date:String,zone:String,initialTime:java.time.LocalTime?=null,onSave:(String)->Unit) {
    val d=LocalDate.parse(date);val z=java.time.ZoneId.of(zone)
    android.app.DatePickerDialog(context,{_,year,month,day->
        android.app.TimePickerDialog(context,{_,hour,minute->val local=java.time.LocalDateTime.of(year,month+1,day,hour,minute);val offsets=z.rules.getValidOffsets(local)
            if(offsets.isEmpty())android.widget.Toast.makeText(context,"这个当地时刻不存在，请重新选择",android.widget.Toast.LENGTH_LONG).show()
            else if(offsets.size==1)onSave(java.time.ZonedDateTime.ofStrict(local,offsets[0],z).toInstant().toString())
            else android.app.AlertDialog.Builder(context).setTitle("选择时区偏移").setItems(offsets.map{it.toString()}.toTypedArray()){_,which->onSave(java.time.ZonedDateTime.ofStrict(local,offsets[which],z).toInstant().toString())}.show()
        },initialTime?.hour ?: 12,initialTime?.minute ?: 0,true).show()
    },d.year,d.monthValue-1,d.dayOfMonth).show()
}
fun methodName(s:String)=mapOf("SUM" to "累计","MEAN" to "均值","WEIGHTED_MEAN" to "加权平均","LAST_SNAPSHOT" to "最新快照","UNION_DURATION" to "时段并集","MEDIAN" to "中位数","MIN" to "最小值","MAX" to "最大值","COUNT" to "样本数","CALCULATION" to "关联计算")[s] ?: s

@Composable fun CsvImportDialog(objects:List<JSONObject>,onDismiss:()->Unit,onImport:(String?,String,String)->Unit) {
    var metric by remember{mutableStateOf("")};var value by remember{mutableStateOf("value")};var date by remember{mutableStateOf("local_date")}
    AlertDialog(onDismissRequest=onDismiss,title={Text("导入 CSV")},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
        Pick("目标指标",listOf("" to "使用文件中的 metric_id")+objects.filter{it.s("type")=="METRIC"}.map{it.s("id") to it.s("title")},metric){metric=it};OutlinedTextField(value,{value=it},label={Text("数值列名")},modifier=Modifier.fillMaxWidth());OutlinedTextField(date,{date=it},label={Text("日期列名")},modifier=Modifier.fillMaxWidth())
    }},confirmButton={TextButton(enabled=value.isNotBlank() && date.isNotBlank(),onClick={onImport(metric.ifEmpty{null},value,date)}){Text("导入")}},dismissButton={TextButton(onClick=onDismiss){Text("取消")}})
}

@Composable
fun TextEventDialog(
    initial: JSONObject? = null, busy: Boolean = false, saveError: String = "",
    onDismiss: () -> Unit, onSave: (String, String?) -> Unit,
    onDelete: (() -> Unit)? = null
) {
    val context = LocalContext.current
    var text by remember(initial) { mutableStateOf(initial?.s("raw_input").orEmpty()) }
    var date by remember(initial) { mutableStateOf(if(initial==null) LocalDate.now().toString() else initial.s("local_date")) }
    var confirmDelete by remember(initial) { mutableStateOf(false) }
    var pickingDate by remember(initial) { mutableStateOf(false) }
    val validDate = date.isBlank() || runCatching { LocalDate.parse(date) }.isSuccess
    AlertDialog(onDismissRequest={if(!busy) onDismiss()},title={Text(if(initial==null) "记录文字" else "修改文字记录")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(text,{text=it},label={Text("内容")},modifier=Modifier.fillMaxWidth(),minLines=3,enabled=!busy)
            OutlinedTextField(date,{date=it},label={Text("发生日期（可选）")},modifier=Modifier.fillMaxWidth(),singleLine=true,enabled=!busy,
                trailingIcon = {
                    AtlasIconButton(AtlasSymbol.Calendar, "选择发生日期", { pickingDate = true }, enabled = !busy)
                })
            if (!validDate) Text("请使用 YYYY-MM-DD",color=MaterialTheme.colorScheme.error)
            if (saveError.isNotBlank()) Text(saveError, color=MaterialTheme.colorScheme.error)
            if (initial != null && onDelete != null) {
                TextButton(
                    onClick = { confirmDelete = true },
                    enabled = !busy,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("删除此记录") }
            }
        }
    },confirmButton={Button(enabled=!busy && text.isNotBlank() && validDate,onClick={onSave(text.trim(),date.ifBlank{null})}){
        Text(if (busy) "正在保存" else "保存")
    }},dismissButton={TextButton(onClick=onDismiss,enabled=!busy){Text("取消")}})
    if (pickingDate) {
        val initialDate = runCatching { LocalDate.parse(date) }.getOrDefault(LocalDate.now())
        DayChoiceDialog(
            selectedDate = initialDate,
            onDismiss = { pickingDate = false },
            onSelect = { picked ->
                pickingDate = false
                date = picked.toString()
            }
        )
    }
    if (confirmDelete && initial != null && onDelete != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmDelete = false },
            title = { Text("删除文字记录") },
            text = { Text("确定要删除这条文字记录吗？如果该事件下还有其它独立数值记录，它们会保留；可在删除后立即撤销。") },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = { confirmDelete = false; onDelete() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }, enabled = !busy) { Text("取消") } }
        )
    }
}

@Composable fun FinanceDialog(objects:List<JSONObject>,balance:Boolean,onDismiss:()->Unit,onExecute:(String,JSONObject)->Unit) {
    var from by remember{mutableStateOf("")}
    var to by remember{mutableStateOf("")}
    var selected by remember{mutableStateOf<Set<String>>(emptySet())}
    var amount by remember{mutableStateOf("")}
    var date by remember{mutableStateOf(LocalDate.now().toString())}
    val money=objects.filter { item ->
        item.s("type")=="METRIC" && item.optInt("archived")==0 &&
            Units.currency(JSONObject(item.s("config")).s("unit"))=="CNY"
    }
    val snapshots=money.filter{JSONObject(it.s("config")).s("kind")=="SNAPSHOT"}
    val changes=money.filter{JSONObject(it.s("config")).s("kind")=="CHANGE"}
    val accounts=changes.filter{JSONObject(it.s("config")).s("role") in setOf("accountChange","")}
    val validDate=runCatching{LocalDate.parse(date)}.isSuccess
    val validAmount=amount.toBigDecimalOrNull()?.signum()==1
    AlertDialog(onDismissRequest=onDismiss,title={Text(if(balance) "余额" else "转账")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Pick(if(balance) "实测余额" else "转出账户",(if(balance)snapshots else accounts).map{it.s("id") to it.s("title")},from){from=it}
            if(balance) {
                Text("关联流水",style=MaterialTheme.typography.titleSmall)
                changes.forEach { item ->
                    val id=item.s("id")
                    Row(Modifier.fillMaxWidth().clickable {
                        selected=if(id in selected) selected-id else selected+id
                    },verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(id in selected,onCheckedChange={checked->selected=if(checked) selected+id else selected-id})
                        Text(item.s("title"),Modifier.weight(1f))
                    }
                }
            } else {
                Pick("转入账户",accounts.filter{it.s("id")!=from}.map{it.s("id") to it.s("title")},to){to=it}
                OutlinedTextField(amount,{amount=it},label={Text("金额")},modifier=Modifier.fillMaxWidth())
            }
            OutlinedTextField(date,{date=it},label={Text(if(balance) "截止日期" else "发生日期")},modifier=Modifier.fillMaxWidth())
        }
    },confirmButton={
        val ready=from.isNotEmpty() && validDate && if(balance) selected.isNotEmpty()
            else to.isNotEmpty() && from!=to && validAmount
        Button(enabled=ready,onClick={
            if(balance) onExecute("finance.balance",obj("snapshotMetricId" to from,"changeMetricIds" to JSONArray(selected.toList()),"asOf" to date))
            else onExecute("finance.transfer",obj("fromMetricId" to from,"toMetricId" to to,"amount" to amount,"date" to date))
        }){Text(if(balance) "计算" else "转账")}
    },dismissButton={OutlinedButton(onClick=onDismiss){Text("取消")}})
}
@Composable fun CorrelationDialog(objects:List<JSONObject>,onDismiss:()->Unit,onExecute:(JSONObject)->Unit) {
    var x by remember{mutableStateOf("")};var y by remember{mutableStateOf("")};var from by remember{mutableStateOf(LocalDate.now().minusMonths(3).toString())};var to by remember{mutableStateOf(LocalDate.now().toString())};val metrics=objects.filter{it.s("type")=="METRIC"}
    AlertDialog(onDismissRequest=onDismiss,title={Text("相关性分析")},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
        Pick("指标一",metrics.map{it.s("id") to it.s("title")},x){x=it};Pick("指标二",metrics.map{it.s("id") to it.s("title")},y){y=it};OutlinedTextField(from,{from=it},label={Text("开始日期")},modifier=Modifier.fillMaxWidth());OutlinedTextField(to,{to=it},label={Text("结束日期")},modifier=Modifier.fillMaxWidth())
    }},confirmButton={TextButton(enabled=x.isNotEmpty() && y.isNotEmpty(),onClick={onExecute(obj("xMetricId" to x,"yMetricId" to y,"from" to from,"to" to to))}){Text("分析")}},dismissButton={TextButton(onClick=onDismiss){Text("取消")}})
}

@Composable fun DynamicField(field:JSONObject,value:String,onChange:(String)->Unit) {
    val label=field.s("title",field.s("id"))+if(field.optBoolean("required")) " *" else ""
    when(field.s("type")) {
        "choice"->Pick(label,(field.optJSONArray("options") ?: JSONArray()).let{a->(0 until a.length()).map{a.getString(it) to a.getString(it)}},value,onChange)
        "boolean"->Pick(label,listOf("true" to "是","false" to "否"),value,onChange)
        else->OutlinedTextField(value,onChange,label={Text(label)},modifier=Modifier.fillMaxWidth())
    }
}
