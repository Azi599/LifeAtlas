package com.lifeatlas.app

import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant

internal fun displayPlaces(config: JSONObject?): Int? =
    config?.optInt("decimalPlaces", -1)?.takeIf { it in 0..8 }

internal fun displayDecimal(value: BigDecimal, places: Int? = null): String {
    val stripped = value.stripTrailingZeros()
    if (places == null && stripped.scale() <= 0) return stripped.toPlainString()
    return value.setScale(places ?: 2, RoundingMode.HALF_UP).toPlainString()
}

internal fun displayDecimal(raw: String, places: Int? = null): String =
    raw.toBigDecimalOrNull()?.let { displayDecimal(it, places) } ?: raw

internal fun formatReadableDuration(value: BigDecimal, unit: String, places: Int? = null): String {
    val cleanUnit = if (unit == "CNY") "元" else unit
    if (value.compareTo(BigDecimal.ZERO) == 0) {
        return if (cleanUnit.isBlank()) "0" else "0 $cleanUnit"
    }
    if (places == null && Units.isTime(unit)) {
        val totalSeconds = runCatching {
            Units.convert(value, unit, "s").setScale(0, RoundingMode.HALF_UP).longValueExact()
        }.getOrNull()
        if (totalSeconds != null && totalSeconds >= 60L) {
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val remainderSeconds = totalSeconds % 60L
            if (remainderSeconds == 0L) {
                return buildString {
                    if (hours > 0) append("$hours 小时")
                    if (minutes > 0) {
                        if (isNotEmpty()) append(' ')
                        append("$minutes 分钟")
                    }
                }
            }
        }
    }
    return listOf(displayDecimal(value, places), cleanUnit).filter(String::isNotBlank).joinToString(" ")
}

internal fun intervalSpanSeconds(startAt: String, endAt: String): Long? = runCatching {
    if (startAt.isBlank() || endAt.isBlank()) return@runCatching null
    Duration.between(Instant.parse(startAt), Instant.parse(endAt)).seconds.takeIf { it >= 0 }
}.getOrNull()

internal fun hasDistinctStoredDuration(
    value: BigDecimal?, unit: String, startAt: String, endAt: String, fields: JSONObject
): Boolean {
    if (value == null) return false
    if (fields.s("_durationMode") in setOf("net", "manual")) return true
    val spanSeconds = intervalSpanSeconds(startAt, endAt) ?: return false
    val valueSeconds = runCatching { Units.convert(value, unit, "s") }.getOrNull() ?: return false
    return (valueSeconds - BigDecimal(spanSeconds)).abs() >= BigDecimal.ONE
}

internal fun extractDisplayFields(fields: JSONObject, config: JSONObject): List<JSONObject> {
    val definitions = config.optJSONArray("fields")?.objects().orEmpty()
    val byId = definitions.associateBy { it.s("id") }
    val seen = linkedSetOf<String>()
    val result = mutableListOf<JSONObject>()
    for (def in definitions) {
        val id = def.s("id")
        val raw = fields.s(id).trim()
        if (raw.isNotBlank() && seen.add(id)) {
            val display = if (def.s("type") == "boolean") (if (raw == "true") "是" else "否") else raw
            result.add(obj("id" to id, "title" to def.s("title", id), "type" to def.s("type", "text"), "value" to display))
        }
    }
    fields.keys().forEach { key ->
        if (!key.startsWith("_") && key !in setOf("flow", "transferGroup", "accountId", "accountMetricId") && seen.add(key)) {
            val raw = fields.s(key).trim()
            if (raw.isNotBlank()) {
                val def = byId[key]
                val label = when {
                    def != null -> def.s("title", key)
                    key == "account" || key == "accountName" -> "账户"
                    else -> key
                }
                result.add(obj("id" to key, "title" to label, "type" to (def?.s("type", "text") ?: "text"), "value" to raw))
            }
        }
    }
    return result
}

internal fun formatDisplayValueWithFields(
    value: BigDecimal?, unit: String, startAt: String, endAt: String,
    fields: JSONObject, config: JSONObject, places: Int? = displayPlaces(config)
): String {
    val distinctDuration = hasDistinctStoredDuration(value, unit, startAt, endAt, fields)
    if (value != null && distinctDuration) {
        return formatReadableDuration(value, unit, places)
    }
    val interval = formatRecordedInterval(obj("startAt" to startAt, "endAt" to endAt))
    if (interval != null) return interval
    if (value != null) {
        return if (Units.isTime(unit)) formatReadableDuration(value, unit, places)
        else listOf(displayDecimal(value, places), if (unit == "CNY") "元" else unit)
            .filter(String::isNotBlank).joinToString(" ")
    }
    val filled = extractDisplayFields(fields, config)
    if (filled.isNotEmpty()) {
        val first = filled.first()
        val label = first.s("title")
        val v = first.s("value")
        return if (label.isNotBlank()) "$label $v" else v
    }
    return "待补数值"
}

internal fun buildRecordOutputReceipt(
    id: String,
    eventId: String,
    metricId: String,
    metricTitle: String,
    value: BigDecimal?,
    config: JSONObject,
    date: String,
    fields: JSONObject,
    startAt: String?,
    endAt: String?,
    zone: String,
    occurredAt: String?,
    message: String? = null,
    updatedRecord: Boolean = false,
    triggeredWorkflows: org.json.JSONArray? = null
): JSONObject {
    val unit = config.s("unit")
    val displayFields = extractDisplayFields(fields, config)
    val displayValue = formatDisplayValueWithFields(
        value, unit, startAt.orEmpty(), endAt.orEmpty(), fields, config
    )
    val spanSec = intervalSpanSeconds(startAt.orEmpty(), endAt.orEmpty())
    val incomplete = value == null || fields.optBoolean("_incomplete")
    return obj(
        "id" to id,
        "eventId" to eventId,
        "metricId" to metricId,
        "metricTitle" to metricTitle,
        "recordTitle" to fields.s("_recordTitle"),
        "value" to value?.toPlainString(),
        "unit" to unit,
        "date" to date,
        "fields" to fields,
        "displayFields" to org.json.JSONArray(displayFields),
        "displayValue" to displayValue,
        "incomplete" to incomplete,
        "startAt" to startAt,
        "endAt" to endAt,
        "zone" to zone,
        "occurredAt" to occurredAt,
        "intervalSpanSeconds" to spanSec
    ).apply {
        if (updatedRecord) put("updatedRecord", true)
        if (message != null) put("message", message)
        if (triggeredWorkflows != null && triggeredWorkflows.length() > 0) {
            put("triggeredWorkflows", triggeredWorkflows)
        }
    }
}
