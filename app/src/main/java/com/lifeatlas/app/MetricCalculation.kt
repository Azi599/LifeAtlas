package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject

internal data class CalculationInput(val name: String, val metricId: String, val method: String?, val unit: String?, val asOf: Boolean)

internal data class MetricCalculation(val inputs: List<CalculationInput>, val expression: JSONObject)

internal fun metricCalculation(config: JSONObject): MetricCalculation? {
    if (config.isNull("calculation")) return null
    val definition = config.getJSONObject("calculation")
    val array = definition.getJSONArray("inputs")
    require(array.length() in 1..12) { "请为关联计算选择 1 到 12 项来源" }
    val names = mutableSetOf<String>()
    val inputs = (0 until array.length()).map { index ->
        val input = array.getJSONObject(index)
        val name = input.getString("name")
        require(name.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,39}")) && names.add(name)) { "来源名称需要唯一" }
        val metricId = input.getString("metricId")
        val method = input.s("method").takeIf(String::isNotBlank)
        val window = input.s("window", "PERIOD")
        require(metricId.isNotBlank() && (method == null || method in aggregateMethods) && window in setOf("PERIOD", "AS_OF")) {
            "请选择有效的来源和统计口径"
        }
        CalculationInput(name, metricId, method, input.s("unit").takeIf(String::isNotBlank), window == "AS_OF")
    }
    val expression = definition.getJSONObject("expression")
    Expressions.validate(expression, names)
    return MetricCalculation(inputs, expression)
}

internal fun AtlasStore.validateCalculation(metricId: String, config: JSONObject) {
    val definition = metricCalculation(config) ?: return
    require(config.s("role").isBlank() && config.s("kind") != "ALLOCATION" && !config.has("expression")) {
        "关联计算请使用独立指标定义"
    }
    val tree = mutableSetOf(metricId)
    val visited = mutableSetOf<String>()
    fun visit(id: String) {
        require(id !in tree && tree.size < 24 && visited.size < 256) { "指标关系包含循环或层级过深" }
        if (!visited.add(id)) return
        val source = one("atlas_objects", id)
        require(source != null && source.optInt("archived") == 0 &&
            source.s("type") in setOf("METRIC", DataLogicContracts.TYPE_ASSET_GROUP)) { "有关联指标已归档或不存在" }
        tree.add(id)
        metricCalculation(JSONObject(source.s("config", "{}")))?.inputs?.forEach { visit(it.metricId) }
        tree.remove(id)
    }
    definition.inputs.forEach { visit(it.metricId) }
}

internal fun AtlasStore.evaluateCalculation(
    metricId: String, unit: String, from: String, to: String, definition: MetricCalculation,
    read: (CalculationInput, String) -> JSONObject
): JSONObject {
    val values = mutableMapOf<String, java.math.BigDecimal>()
    val sources = definition.inputs.map { input ->
        val source = one("atlas_objects", input.metricId)?.takeIf { it.optInt("archived") == 0 }
        val inputFrom = if (input.asOf) "0001-01-01" else from
        val result = if (source == null) null else read(input, inputFrom)
        val original = result?.s("value")?.toBigDecimalOrNull()
        val inputUnit = input.unit ?: result?.s("unit").orEmpty()
        val amount = original?.let { number ->
            runCatching { Units.convert(number, result?.s("unit").orEmpty(), inputUnit) }.getOrNull()
        }
        if (amount != null) values[input.name] = amount
        val reason = when {
            source == null -> "来源已归档或不存在"
            original == null -> result?.s("reason").orEmpty().ifBlank { "该时间范围没有可用数据" }
            amount == null -> "来源单位无法转换"
            else -> null
        }
        obj("name" to input.name, "metricId" to input.metricId, "title" to (source?.s("title") ?: input.name),
            "from" to inputFrom, "to" to to, "unit" to inputUnit, "value" to amount?.stripTrailingZeros()?.toPlainString(),
            "method" to result?.s("method"), "reason" to reason)
    }
    val value = if (values.size == definition.inputs.size) runCatching { Expressions.eval(definition.expression, values) }.getOrNull() else null
    val reason = when {
        values.size < definition.inputs.size -> "有 ${definition.inputs.size - values.size} 项来源待补充"
        value == null -> "当前数据无法完成计算"
        else -> null
    }
    return obj("metricId" to metricId, "method" to "CALCULATION", "derived" to true,
        "value" to value?.stripTrailingZeros()?.toPlainString(), "unit" to unit, "from" to from, "to" to to,
        "count" to values.size, "recordCount" to definition.inputs.size, "missingCount" to (definition.inputs.size - values.size),
        "status" to if (value == null) ReadStatus.INCOMPLETE.wire else ReadStatus.OK.wire, "reason" to reason,
        "sources" to JSONArray(sources))
}

internal fun AtlasStore.calculatedSeries(metricId: String, from: String, to: String, definition: MetricCalculation): List<JSONObject> {
    val visited = mutableSetOf(metricId)
    val days = sortedSetOf<String>()
    fun visit(input: CalculationInput) {
        if (!visited.add(input.metricId) || visited.size > 256) return
        val row = one("atlas_objects", input.metricId)?.takeIf { it.optInt("archived") == 0 } ?: return
        val calculation = metricCalculation(JSONObject(row.s("config", "{}")))
        if (calculation != null) calculation.inputs.forEach(::visit)
        else dailySeries(input.metricId, from, to, input.method).forEach { days.add(it.s("date")) }
    }
    definition.inputs.forEach(::visit)
    if (days.isEmpty()) days.add(to)
    return days.map { day ->
        val value = aggregate(metricId, day, day)
        obj("date" to day, "value" to value.opt("value"), "method" to "CALCULATION",
            "count" to value.optInt("count"), "missingCount" to value.optInt("missingCount"), "status" to value.s("status"))
    }
}
