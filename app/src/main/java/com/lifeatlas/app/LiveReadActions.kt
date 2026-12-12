package com.lifeatlas.app

import org.json.JSONObject

internal object LiveReadActions {
    // Only registered reads may be replayed from a saved conversation.
    val ids = setOf("atlas.query", "atlas.aggregate", "atlas.analyze", "atlas.chart", "atlas.correlation",
        "finance.cashflow", "finance.dailySpending", "finance.spendingShare", "finance.balance", "time.occupied",
        EXPLORE_DATA, EXPLORE_SOURCES)

    fun requestFor(result: JSONObject): JSONObject? {
        result.optJSONObject("_readRequest")?.let { stored ->
            val action = stored.s("action")
            val from = result.s("from")
            val to = result.s("to")
            if (action !in setOf(EXPLORE_DATA, EXPLORE_SOURCES) || from.isBlank() || to.isBlank()) return stored
            val args = stored.optJSONObject("args") ?: return stored
            val fixed = if (action == EXPLORE_DATA) args.atExploreRange(from, to) else {
                val query = args.optJSONObject("query") ?: return stored
                args.copyJson().put("query", query.atExploreRange(from, to))
            }
            return obj("action" to action, "args" to fixed)
        }
        val analysis = result.optJSONObject("analysis")
        val lookup = result.optJSONObject("lookup")
        return when {
            analysis != null -> {
                val scope = analysis.optJSONObject("request") ?: analysis.optJSONObject("scope") ?: return null
                obj("action" to "atlas.analyze", "args" to scope)
            }
            result.optBoolean("assetGroup") -> obj(
                "action" to "atlas.analyze",
                "args" to obj(
                    "assetGroupId" to result.s("groupId"),
                    "projection" to "ACCOUNT_BALANCE",
                    "dateMode" to "CURRENT"
                )
            )
            result.optBoolean("balanceProjection") -> {
                val saved = result.optJSONObject("balanceRequest")?.copyJson() ?: JSONObject()
                val stableId = result.s("snapshotMetricId").ifBlank { result.s("accountKey") }
                if (saved.optJSONArray("changeMetricIds") == null &&
                    saved.s("accountMetricId").isBlank() && stableId.isNotBlank() && stableId != result.s("account")) {
                    saved.put("accountMetricId", stableId).remove("account")
                }
                if (saved.s("accountMetricId").isBlank() && saved.s("snapshotMetricId").isBlank())
                    saved.put("account", saved.s("account").ifBlank { result.s("account") })
                if (!result.optBoolean("liveBalance") && saved.s("asOf").isBlank() && result.s("asOf").isNotBlank())
                    saved.put("asOf", result.s("asOf"))
                obj("action" to "finance.balance", "args" to saved)
            }
            lookup != null && result.has("records") -> obj("action" to "atlas.query", "args" to lookup.copyJson()
                .put("offset", result.optInt("offset")).put("limit", result.optInt("limit", 30)))
            result.has("method") && result.has("metricId") && result.has("from") && result.has("to") ->
                obj("action" to "atlas.aggregate", "args" to obj("metricId" to result.s("metricId"),
                    "method" to result.s("method"), "from" to result.s("from"), "to" to result.s("to")))
            else -> null
        }
    }

    fun requiresCurrentData(result: JSONObject): Boolean {
        return requestFor(result) != null ||
            listOf("analysis", "records", "points", "pearson", "occupancy", "cashflow", "spendingShare", "assetGroup", "exploration")
                .any(result::has)
    }

    fun replay(store: AtlasStore, request: JSONObject): JSONObject? {
        val action = request.s("action")
        val args = request.optJSONObject("args") ?: return null
        if (action !in ids) return null
        return store.readDataset { Actions(store).dispatch(action, args.copyJson()) }
    }
}
