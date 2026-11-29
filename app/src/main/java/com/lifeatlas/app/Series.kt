package com.lifeatlas.app

import org.json.JSONObject
import java.time.LocalDate
import java.time.temporal.ChronoUnit

fun AtlasStore.dailySeries(metric: String, from: String, to: String, methodOverride: String? = null): List<JSONObject> =
    synchronized(this) {
        val first = LocalDate.parse(from)
        val last = LocalDate.parse(to)
        require(first <= last && ChronoUnit.DAYS.between(first, last) <= 36600) { "日期范围无效" }
        val owner = one("atlas_objects", metric) ?: error("对象不存在")
        val config = JSONObject(owner.s("config", "{}"))
        metricCalculation(config)?.let { return@synchronized calculatedSeries(metric, from, to, it) }
        val composite = owner.s("type") == DataLogicContracts.TYPE_ASSET_GROUP ||
            isMetricCompositeCarrier(owner, explicitCompositeCarrierIds())
        val account = config.s("role") == "balance" && config.s("kind") == "SNAPSHOT" &&
            Units.currency(config.s("unit")) == "CNY"
        val default = if (composite || config.s("kind") == "SNAPSHOT") "LAST_SNAPSHOT" else config.s("aggregate", "SUM")
        val method = (methodOverride ?: config.s("dailyAggregate", default)).takeIf { it in aggregateMethods } ?: "SUM"
        if ((composite && method in setOf("SUM", "LAST_SNAPSHOT")) || account && method == "LAST_SNAPSHOT") {
            return@synchronized financialPositionSeries(metric, from, to)
        }
        evaluateMetric(metric, owner, from, to, method, includeDays = true).days
    }

private fun AtlasStore.financialPositionSeries(metric: String, from: String, to: String): List<JSONObject> {
    val group = assetGroups().singleOrNull { spec -> spec.id == metric || spec.carrierMetrics.any { it.s("id") == metric } }
    val members = group?.members?.map { it.s("id") } ?: listOf(metric)
    val accounts = resolveAccounts(members)
    val sourceIds = (members + accounts.flatMap { account ->
        listOfNotNull(account.snapshotMetric?.s("id")) + account.ledgerMetrics.map { it.s("id") }
    }).distinct()
    val days = sortedSetOf<String>()
    val marks = sourceIds.joinToString(",") { "?" }
    query("""
        SELECT DISTINCT f.local_date FROM atlas_facts f JOIN atlas_objects o ON o.id=f.metric_id
        WHERE f.deleted=0 AND o.archived=0 AND f.local_date BETWEEN ? AND ?
          AND f.metric_id IN ($marks)
    """.trimIndent(), (listOf(from, to) + sourceIds).toTypedArray()).forEach { days.add(it.s("local_date")) }

    val categoryIds = metrics().filter { row ->
        val config = JSONObject(row.s("config", "{}"))
        config.s("role") in setOf("income", "expense") && Units.currency(config.s("unit")) == "CNY"
    }.map { it.s("id") }
    val legacyNames = accounts.filter { !it.explicitLedgerLinked && !it.hasDuplicateName && !it.isAmbiguous }
        .map { it.name }.filter(String::isNotBlank)
    if (categoryIds.isNotEmpty()) {
        val categoryMarks = categoryIds.joinToString(",") { "?" }
        query("""
            SELECT local_date, fields_json FROM atlas_facts
            WHERE deleted=0 AND local_date BETWEEN ? AND ? AND metric_id IN ($categoryMarks)
        """.trimIndent(), (listOf(from, to) + categoryIds).toTypedArray()).forEach { row ->
            val fields = JSONObject(row.s("fields_json", "{}"))
            val accountId = fields.s("_accountMetricId").ifBlank { fields.s("accountId") }
            val name = normalizeAccountBaseName(fields.s("account").ifBlank { fields.s("accountName") })
            val relevant = if (accountId.isNotBlank()) accountId in sourceIds
                else legacyNames.any { it.equals(name, ignoreCase = true) }
            if (relevant && fields.s("flow") != "transfer") days.add(row.s("local_date"))
        }
    }
    // When the account was quiet throughout the selected dates, show the position at the end.
    if (days.isEmpty()) days.add(to)
    return days.map { day ->
        val result = projectAccountMetric(metric, day)
        val known = result.s("value").toBigDecimalOrNull()
        obj("date" to day, "value" to known?.stripTrailingZeros()?.toPlainString(),
            "method" to "LAST_SNAPSHOT", "status" to result.s("status"), "reason" to result.opt("reason"),
            "count" to if (known == null) 0 else 1, "missingCount" to if (known == null) 1 else 0)
    }
}
