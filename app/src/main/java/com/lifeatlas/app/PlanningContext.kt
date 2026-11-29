package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.OffsetDateTime

/** Short labels let the model address existing objects without inventing database identifiers. */
internal class PlanningContext(private val original: JSONObject) {
    private val aliases = linkedMapOf<String, String>()
    private val referenceKeys = setOf(
        "metricId", "accountMetricId", "xMetricId", "yMetricId", "snapshotMetricId", "fromMetricId", "toMetricId",
        "triggerMetricId", "centerMetricId", "objectId", "parentId", "eventId", "fromId", "toId", "timerId",
        "assetGroupId", "carrierMetricId", "keepId", "swapWithObjectId"
    )

    fun forModel(): JSONObject {
        val objects = (original.optJSONArray("objects") ?: JSONArray()).objects()
        objects.forEach { alias(it.s("id"), if (it.s("type") == "METRIC") "m" else "o") }
        val task = original.optJSONObject("currentTask")
        val accounts = original.optJSONArray("accounts")?.objects().orEmpty().map { acc ->
            acc.copyJson().apply {
                s("snapshotMetricId").takeIf(String::isNotBlank)?.let { put("snapshotMetricId", alias(it, "m")) }
                optJSONArray("ledgerMetricIds")?.let { arr ->
                    put("ledgerMetricIds", JSONArray((0 until arr.length()).map { alias(arr.getString(it), "m") }))
                }
            }
        }
        val assetGroups = original.optJSONArray("assetGroups")?.objects().orEmpty().map { grp ->
            grp.copyJson().apply {
                s("groupId").takeIf { it.isNotBlank() && !it.startsWith("implicit:") }?.let {
                    put("groupId", alias(it, "o"))
                }
                optJSONArray("carrierMetricIds")?.let { arr ->
                    put("carrierMetricIds", JSONArray((0 until arr.length()).map { alias(arr.getString(it), "m") }))
                }
                optJSONArray("items")?.objects()?.forEach { item ->
                    item.s("metricId").takeIf(String::isNotBlank)?.let { item.put("metricId", alias(it, "m")) }
                    item.s("accountKey").takeIf(String::isNotBlank)?.let { item.put("accountKey", alias(it, "m")) }
                }
            }
        }
        val activities = original.optJSONArray("activityDefinitions")?.objects().orEmpty().mapNotNull { def ->
            val spec = runCatching { JSONObject(def.s("spec", "{}")) }.getOrNull() ?: return@mapNotNull null
            val dims = spec.optJSONArray("dimensions")?.objects().orEmpty().map { d ->
                obj("role" to d.s("role"), "label" to d.s("label"), "metricId" to alias(d.s("metricId"), "m"),
                    "metricTitle" to d.s("metricTitle"), "unit" to d.s("unit"))
            }
            obj("activity" to def.s("activity"), "dimensions" to JSONArray(dims))
        }
        val titleByMetricId = objects.filter { it.s("type") == "METRIC" }.associate { it.s("id") to it.s("title") }
        val workflows = original.optJSONArray("workflows")?.objects().orEmpty().take(40).mapNotNull { w ->
            val spec = runCatching { JSONObject(w.s("spec", "{}")) }.getOrNull() ?: return@mapNotNull null
            val triggerId = spec.s("triggerMetricId")
            val wfSteps = spec.optJSONArray("steps")?.objects().orEmpty().map { st ->
                val a = st.optJSONObject("args") ?: JSONObject()
                val aliasedArgs = a.copyJson().apply {
                    s("metricId").takeIf(String::isNotBlank)?.let { put("metricId", alias(it, "m")) }
                    s("objectId").takeIf(String::isNotBlank)?.let { put("objectId", alias(it, "o")) }
                }
                obj("actionId" to st.s("actionId"), "args" to aliasedArgs)
            }
            obj(
                "id" to alias(w.s("id"), "w"),
                "title" to w.s("title"),
                "enabled" to (w.optInt("enabled") == 1),
                "triggerMetricId" to alias(triggerId, "m"),
                "triggerMetricTitle" to titleByMetricId[triggerId].orEmpty(),
                "hasCondition" to spec.has("condition"),
                "steps" to JSONArray(wfSteps)
            )
        }
        val timers = original.optJSONArray("activeTimers")?.objects().orEmpty().map { t ->
            obj("id" to alias(t.s("id"), "t"), "metricId" to alias(t.s("metric_id"), "m"),
                "title" to t.s("title"), "state" to t.s("state"), "runningAt" to t.opt("running_at"))
        }
        val reminders = original.optJSONArray("reminders")?.objects().orEmpty().take(20).map { r ->
            obj("id" to alias(r.s("id"), "a"), "title" to r.s("title"), "date" to r.s("local_date"),
                "time" to r.s("local_time"), "daily" to (r.optInt("daily") == 1), "enabled" to (r.optInt("enabled") == 1))
        }
        val allPreferences = original.optJSONArray("preferences")?.objects().orEmpty()
        val userMemories = allPreferences
            .filter { it.s("key").startsWith("memory.") }
            .map {
                obj(
                    "key" to it.s("key"),
                    "label" to it.s("label"),
                    "content" to it.s("value"),
                    "updatedAt" to it.s("updated_at")
                )
            }
        val sessionHandoff = original.s("sessionHandoff").ifBlank {
            allPreferences.firstOrNull { it.s("key") == "internal.session_handoff" }?.s("value").orEmpty()
        }.trim()
        val systemPreferences = allPreferences.filterNot {
            it.s("key").startsWith("memory.") || it.s("key").startsWith("internal.")
        }
        val workspaceFiles = original.optJSONArray("workspaceFiles")?.objects().orEmpty().take(60).map { f ->
            obj(
                "id" to alias(f.s("id"), "f"),
                "name" to f.s("name"),
                "mimeType" to f.s("mime_type"),
                "isLive" to (f.optInt("is_live") != 0),
                "updatedAt" to f.s("updated_at")
            )
        }
        val financialOverview = original.optJSONObject("financialOverview")?.let { ov ->
            ov.copyJson().apply {
                optJSONArray("accounts")?.objects()?.forEach { acc ->
                    acc.s("metricId").takeIf(String::isNotBlank)?.let { acc.put("metricId", alias(it, "m")) }
                }
            }
        }
        return obj(
            "objects" to JSONArray(objects.map(::objectInfo)),
            "objectsTruncated" to original.optBoolean("objectsTruncated"),
            "workspaceFiles" to JSONArray(workspaceFiles),
            "financialOverview" to financialOverview,
            "planMode" to original.optJSONObject("planMode"),
            "recurringAndBudget" to original.optJSONObject("recurringAndBudget"),
            "accounts" to JSONArray(accounts),
            "assetGroups" to JSONArray(assetGroups),
            "userMemories" to JSONArray(userMemories),
            "sessionHandoff" to sessionHandoff.ifBlank { null },
            "preferences" to JSONArray(systemPreferences),
            "activityDefinitions" to JSONArray(activities),
            "workflows" to JSONArray(workflows),
            "activeTimers" to JSONArray(timers),
            "reminders" to JSONArray(reminders),
            "selectedObjectId" to alias(original.s("selectedObjectId"), "o"),
            "currentPage" to original.s("currentPage", "workspace"),
            "quickRecord" to original.optJSONObject("quickRecord")?.let { qr ->
                obj(
                    "enabled" to qr.optBoolean("enabled", true),
                    "customized" to qr.optBoolean("customized", false),
                    "selectedIds" to JSONArray((qr.optJSONArray("selectedIds") ?: JSONArray()).let { arr ->
                        (0 until arr.length()).map { idx ->
                            val rawId = arr.optString(idx)
                            if (rawId.startsWith("activity:")) rawId else alias(rawId, "m")
                        }
                    })
                )
            },
            "appearance" to original.optJSONObject("appearance")?.let {
                obj("mode" to it.s("mode"), "compact" to (it.optInt("compact") == 1), "themeId" to it.s("theme_id"))
            },
            "recentConversation" to original.optJSONArray("recentConversation")?.let { arr ->
                JSONArray(arr.objects().map { turn ->
                    turn.copyJson().apply {
                        optJSONArray("touchedObjects")?.let { touched ->
                            put("touchedObjects", JSONArray(touched.objects().map { t ->
                                val rawId = t.s("id")
                                val tp = t.s("type")
                                val prefix = when (tp) {
                                    "METRIC" -> "m"
                                    "WORKFLOW" -> "w"
                                    "REMINDER" -> "a"
                                    "RECORD" -> "r"
                                    "EVENT" -> "e"
                                    else -> "o"
                                }
                                t.copyJson().apply {
                                    if (rawId.isNotBlank()) put("id", alias(rawId, prefix))
                                }
                            }))
                        }
                    }
                })
            },
            "lastAnalysis" to original.optJSONObject("lastAnalysis")?.let { analysis ->
                analysis.copyJson().apply {
                    s("objectId").takeIf(String::isNotBlank)?.let { put("objectId", alias(it, "o")) }
                    val ids = optJSONArray("metricIds")
                    if (ids != null) put("metricIds", JSONArray((0 until ids.length()).map { alias(ids.getString(it), "m") }))
                }
            },
            "analysisLayout" to JSONArray(original.optJSONArray("analysisLayout")?.objects().orEmpty().take(40).map { item ->
                val rawObjId = item.s("object_id")
                val viewObj = objects.firstOrNull { it.s("id") == rawObjId }
                obj(
                    "objectId" to alias(rawObjId, "o"),
                    "title" to viewObj?.s("title").orEmpty(),
                    "position" to item.optInt("position"),
                    "hidden" to (item.optInt("hidden") != 0)
                )
            }),
            "currentTask" to task?.let {
                val exchanges = it.optJSONArray("exchanges")?.objects().orEmpty()
                obj(
                    "input" to it.s("originalInput").ifBlank { it.s("rawInput") }.take(2000),
                    "question" to it.s("question").take(500),
                    "clarificationRound" to (exchanges.size + 1),
                    "maxClarificationRounds" to 3,
                    "taskKind" to when {
                        it.optBoolean("imageImport") || original.optBoolean("imageImport") -> "imageImport"
                        it.has("recentEditIds") -> "recentEdit"
                        it.has("timeDraft") -> "timeDraft"
                        it.has("readingDraft") -> "readingDraft"
                        it.has("activityDraft") -> "activityDraft"
                        it.has("reminderDraft") -> "reminderDraft"
                        it.has("timerPlan") -> "timerPlan"
                        it.optJSONArray("options")?.length()?.let { len -> len > 0 } == true -> "choice"
                        else -> "clarification"
                    },
                    "exchanges" to JSONArray(exchanges.takeLast(8).map { turn ->
                        obj("question" to turn.s("question").take(300), "reply" to turn.s("reply").take(800))
                    }),
                    "choices" to JSONArray(it.optJSONArray("options")?.objects().orEmpty().take(8).map { option ->
                        obj("title" to option.s("title").take(200), "records" to JSONArray(option.optJSONObject("plan")
                            ?.optJSONArray("steps")?.objects().orEmpty().mapNotNull { step ->
                                step.optJSONObject("args")?.s("id")?.takeIf { step.s("actionId") == "atlas.editRecord" && it.isNotBlank() }
                                    ?.let { alias(it, "r") }
                            }))
                    })
                )
            },
            "recentOperations" to JSONArray(original.optJSONArray("recentOperations")?.objects().orEmpty().map { operation ->
                val rawRows = operation.optJSONArray("records")?.objects().orEmpty()
                val primaryIds = rawRows.filter { row ->
                    val fields = row.optJSONObject("fields") ?: runCatching { JSONObject(row.s("fields_json")) }.getOrNull()
                    fields?.optBoolean("_accountAutoLeg") != true
                }.mapNotNull { it.s("id").takeIf(String::isNotBlank) }.toSet()
                val visibleRows = rawRows.filter { row ->
                    val fields = row.optJSONObject("fields") ?: runCatching { JSONObject(row.s("fields_json")) }.getOrNull()
                    !(fields?.optBoolean("_accountAutoLeg") == true && fields.s("_linkedCategoryRecordId") in primaryIds)
                }
                obj("title" to operation.s("title").take(150),"at" to operation.s("at"),
                    "affectedCount" to operation.optInt("affectedCount"),
                    "records" to JSONArray(visibleRows.map { row ->
                        record(row).put("event",row.s("event_input").take(300)).put("unit",row.s("unit"))
                    }))
            }),
            "imageSources" to original.optJSONArray("imageSources"),
            "imageImport" to original.optBoolean("imageImport"),
            "imagesInReply" to original.optBoolean("imagesInReply"),
            "attachmentSources" to original.optJSONObject("attachmentSources"),
            "missingAction" to original.opt("missingAction")
        )
    }

    fun bindPlan(plan: JSONObject): JSONObject = plan.copyJson().apply {
        val usedStepIds = mutableSetOf<String>()
        optJSONArray("steps")?.objects()?.forEachIndexed { index, step ->
            val explicit = step.s("stepId").trim().takeIf { it.isNotBlank() && it !in usedStepIds }
            val fallbackId = step.s("id").trim().takeIf { explicit == null && it.isNotBlank() && it !in usedStepIds }
            var candidate = explicit ?: fallbackId ?: "s${index + 1}"
            if (candidate in usedStepIds) {
                var suffix = 2
                while ("${candidate}_$suffix" in usedStepIds) suffix++
                candidate = "${candidate}_$suffix"
            }
            usedStepIds.add(candidate)
            step.put("stepId", candidate)
            if (step.has("id")) step.remove("id")
            step.optJSONObject("args")?.let { args -> step.put("args", bindArgs(step.s("actionId"), args)) }
        }
        optJSONArray("options")?.objects()?.forEach { option ->
            option.optJSONObject("plan")?.let { option.put("plan", bindPlan(it)) }
        }
    }

    fun bindArgs(action: String, args: JSONObject): JSONObject {
        val result = bindFields(args)
        if (action == "atlas.createObject") {
            result.remove("id")
            if (result.s("type") == "METRIC") {
                result.optJSONObject("config")?.let { config ->
                    val role = config.s("role")
                    if (role in setOf("balance", "income", "expense", "accountChange") &&
                        Units.currency(config.s("unit")) != "CNY"
                    ) {
                        config.remove("role")
                    } else if (role == "sleep" && config.s("kind") != "ALLOCATION") {
                        config.remove("role")
                    }
                }
            }
        } else if (result.has("id")) {
            result.put("id", bindReference(result.get("id")))
        }
        if (action == "atlas.searchObjects" && result.s("keyword").isBlank() && result.s("query").isNotBlank()) {
            result.put("keyword", result.s("query"))
            result.remove("query")
        }
        if (action == "atlas.createEvent" && result.s("text").isBlank()) {
            val fallbackText = result.s("title").ifBlank { result.s("content") }.ifBlank { result.s("note") }
            if (fallbackText.isNotBlank()) result.put("text", fallbackText)
        }
        if (result.opt("zone") is String && result.s("zone").isBlank()) result.remove("zone")
        for (timeKey in listOf("occurredAt", "startAt", "endAt")) {
            val rawTime = result.s(timeKey)
            if (rawTime.contains('T')) {
                runCatching { parseIsoInstant(rawTime) }.getOrNull()?.let { result.put(timeKey, it.toString()) }
            }
        }
        if (action in setOf("atlas.query", "atlas.aggregate", "atlas.report", "finance.cashflow")) {
            for (key in listOf("from", "to")) {
                val value = result.s(key)
                val day = runCatching { OffsetDateTime.parse(value).toLocalDate() }.getOrNull()
                    ?: runCatching { LocalDateTime.parse(value).toLocalDate() }.getOrNull()
                if (day != null) result.put(key, day.toString())
                else if (value.isBlank()) result.remove(key)
            }
        }
        return result
    }

    fun toolResult(result: JSONObject): JSONObject = when {
        result.has("reminders") -> obj("reminders" to JSONArray(result.getJSONArray("reminders").objects().take(50).map { row ->
            obj("id" to alias(row.s("id"), "a"), "title" to row.s("title"), "date" to row.s("local_date"),
                "time" to row.s("local_time"), "zone" to row.s("zone"), "daily" to (row.optInt("daily") == 1),
                "enabled" to (row.optInt("enabled") == 1))
        }))
        result.optBoolean("exploration") -> result.copyJson().apply {
            remove("_readRequest")
            remove("summaryLinks")
            optJSONObject("cells")?.let { cells ->
                cells.keys().forEach { key -> cells.optJSONObject(key)?.remove("fingerprint") }
            }
        }
        result.has("records") -> obj(
            "records" to JSONArray(result.getJSONArray("records").objects().map(::record)),
            "metricId" to result.s("metricId").takeIf(String::isNotBlank)?.let { alias(it, "m") },
            "from" to result.s("from"), "to" to result.s("to"), "keyword" to result.s("keyword"),
            "method" to result.s("method").ifBlank { null },
            "selectedGroup" to result.opt("selectedGroup"), "pairedDays" to result.opt("pairedDays"),
            "value" to result.opt("value"), "unit" to result.opt("unit"), "reason" to result.opt("reason"),
            "order" to result.s("order"), "includeNotes" to result.optBoolean("includeNotes"),
            "offset" to result.opt("offset"), "limit" to result.opt("limit"), "hasMore" to result.optBoolean("hasMore"),
            "nextOffset" to result.opt("nextOffset")
        )
        result.has("objects") -> obj("objects" to JSONArray(result.getJSONArray("objects").objects().map(::objectInfo)),
            "offset" to result.optInt("offset"),"hasMore" to result.optBoolean("hasMore"))
        result.has("files") -> obj(
            "files" to JSONArray(result.getJSONArray("files").objects().map { f ->
                f.copyJson().apply {
                    s("id").takeIf(String::isNotBlank)?.let { put("id", alias(it, "f")) }
                }
            })
        )
        result.optBoolean("financialOverview") -> result.copyJson().apply {
            optJSONArray("accounts")?.objects()?.forEach { acc ->
                acc.s("metricId").takeIf(String::isNotBlank)?.let { acc.put("metricId", alias(it, "m")) }
            }
        }
        result.has("analysis") -> obj("analysis" to JSONArray(studyCharts(result.getJSONObject("analysis")).map(::analysisEvidence)))
        else -> result.copyJson().apply {
            // 为写操作或单步返回中的新对象/记录/文件注册短代号，方便同一 Agent 线程在后续轮次直接引用
            s("workspaceFileId").takeIf(String::isNotBlank)?.let { put("workspaceFileId", alias(it, "f")) }
            if (has("workspaceFileId") && s("id").isNotBlank()) put("id", alias(s("id"), "f"))
            else if (has("eventId") && has("metricId") && s("id").isNotBlank()) {
                put("id", alias(s("id"), "r"))
                put("eventId", alias(s("eventId"), "e"))
                put("metricId", alias(s("metricId"), "m"))
            } else if (has("type") && s("id").isNotBlank()) {
                put("id", alias(s("id"), if (s("type") == "METRIC") "m" else "o"))
            }
        }
    }

    private fun alias(id: String, prefix: String): String {
        if (id.isBlank()) return ""
        return aliases.getOrPut(id) { "$prefix${aliases.size + 1}" }
    }

    private fun objectInfo(row: JSONObject): JSONObject {
        val config = row.optJSONObject("config") ?: runCatching { JSONObject(row.s("config")) }.getOrDefault(JSONObject())
        return obj(
            "id" to alias(row.s("id"), if (row.s("type") == "METRIC") "m" else "o"),
            "title" to row.s("title"), "type" to row.s("type"),
            "parentId" to alias(row.s("parent_id"), "o")
        ).apply {
            listOf("kind", "unit", "aggregate", "role", "fields", "aliases", "minimum", "maximum", "decimalPlaces").forEach { key ->
                config.opt(key)?.let { put(key, it) }
            }
            config.optJSONObject("calculation")?.copyJson()?.let { calculation ->
                calculation.optJSONArray("inputs")?.objects()?.forEach { input ->
                    input.put("metricId", alias(input.s("metricId"), "m"))
                }
                put("calculation", calculation)
            }
            if (row.has("recordCount")) put("recordCount", row.optLong("recordCount"))
            if (row.s("latestDate").isNotBlank()) put("latestDate", row.s("latestDate"))
            if (row.has("latestValue") && !row.isNull("latestValue")) put("latestValue", row.opt("latestValue"))
            if (row.s("type") == DataLogicContracts.TYPE_ASSET_GROUP) {
                config.s("unit").takeIf(String::isNotBlank)?.let { put("unit", it) }
                config.s("carrierMetricId").takeIf(String::isNotBlank)?.let { put("carrierMetricId", alias(it, "m")) }
                config.optJSONArray("memberMetricIds")?.let { ids ->
                    put("memberMetricIds", JSONArray((0 until ids.length()).mapNotNull { i ->
                        ids.optString(i).takeIf(String::isNotBlank)?.let { alias(it, "m") }
                    }))
                }
            }
            if(row.s("type")=="VIEW") {
                listOf("component","chart","from","to","date","days","windowDays","relativeDays","dateMode","projection").forEach { key -> config.opt(key)?.let { put(key,it) } }
                if(config.s("metricId").isNotBlank()) put("metricId",alias(config.s("metricId"),"m"))
                if(config.s("centerMetricId").isNotBlank()) put("centerMetricId",alias(config.s("centerMetricId"),"m"))
                config.optJSONArray("metricIds")?.let { ids ->
                    put("metricIds", JSONArray((0 until ids.length()).mapNotNull { i ->
                        ids.optString(i).takeIf(String::isNotBlank)?.let { alias(it, "m") }
                    }))
                }
                config.optJSONArray("components")?.objects()?.take(20)?.let { components ->
                    put("components",JSONArray(components.map{ c ->
                        obj("component" to c.s("component"),"title" to c.opt("title"),"chart" to c.opt("chart"),
                            "from" to c.opt("from"),"to" to c.opt("to"),
                            "date" to c.opt("date"),"days" to c.opt("days"),"windowDays" to c.opt("windowDays"),
                            "relativeDays" to c.opt("relativeDays"),"dateMode" to c.opt("dateMode"),"projection" to c.opt("projection"),
                            "metricId" to c.s("metricId").takeIf{it.isNotBlank()}?.let{alias(it,"m")},
                            "centerMetricId" to c.s("centerMetricId").takeIf{it.isNotBlank()}?.let{alias(it,"m")},
                            "metricIds" to c.optJSONArray("metricIds")?.let { ids ->
                                JSONArray((0 until ids.length()).mapNotNull { i ->
                                    ids.optString(i).takeIf(String::isNotBlank)?.let { alias(it, "m") }
                                })
                            })
                    }))
                }
            }
        }
    }

    private fun record(row: JSONObject): JSONObject {
        if (row.optInt("is_note") == 1) return obj("id" to alias(row.s("id"), "e"), "note" to row.s("raw_input"),
            "hasFullNote" to row.optBoolean("hasFullNote"), "date" to row.s("local_date"), "occurredAt" to row.opt("occurred_at"),
            "zone" to row.opt("zone"), "createdAt" to row.opt("created_at"))
        val metric = row.s("metricId", row.s("metric_id"))
        val fields = row.optJSONObject("fields") ?: runCatching { JSONObject(row.s("fields_json")) }.getOrNull()
        val config = runCatching { JSONObject(row.s("metric_config", row.s("config", "{}"))) }.getOrDefault(JSONObject())
        val rawValue = row.opt("value")
        val incomplete = row.optBoolean("incomplete") ||
            fields?.optBoolean("_incomplete") == true ||
            rawValue == null || rawValue == JSONObject.NULL
        return obj(
            "id" to alias(row.s("id"), "r"), "metricId" to alias(metric, "m"),
            "title" to row.s("metricTitle", row.s("metric_title")),
            "recordTitle" to recordTitle(row), "unit" to row.s("unit"), "createdAt" to row.opt("created_at"),
            "value" to rawValue, "date" to row.s("date", row.s("local_date")),
            "eventId" to alias(row.s("event_id"),"e"), "zone" to row.opt("zone"),
            "occurredAt" to row.opt("occurred_at"), "startAt" to row.opt("start_at"), "endAt" to row.opt("end_at"),
            "fields" to fields,
            "incomplete" to incomplete,
            "account" to fields?.s("account")?.ifBlank { null },
            "autoAccountLeg" to (fields?.optBoolean("_accountAutoLeg") == true),
            "flow" to fields?.s("flow")?.ifBlank { null },
            "durationMode" to fields?.s("_durationMode")?.ifBlank { null },
            "metricKind" to config.s("kind").ifBlank { null },
            "metricRole" to config.s("role").ifBlank { null },
            "eventText" to row.s("event_input", row.s("raw_input")).take(300).ifBlank { null },
            "linkedCount" to row.optInt("linkedCount", 0).takeIf { it > 0 }
        ).apply {
            row.optJSONArray("analysis_inputs")?.let { put("analysisInputs", it) }
        }
    }

    private fun bindReference(value: Any): Any {
        if (value !is String) return value
        val label = value.removePrefix("\$ref:").removeSuffix(".id")
        return aliases.entries.firstOrNull { it.value == label }?.key ?: value
    }

    private fun bindFields(args: JSONObject): JSONObject = JSONObject().apply {
        args.keys().forEach { key ->
            val value = args.get(key)
            val bound = when {
                key == "fields" -> value
                key == "parentId" && value == "null" -> JSONObject.NULL
                key in referenceKeys -> bindReference(value)
                key in setOf("metrics", "changeMetricIds", "metricIds", "recordIds", "memberMetricIds", "removeIds", "selectedIds", "addIds") && value is JSONArray -> JSONArray().apply {
                    for (index in 0 until value.length()) {
                        val item = value.get(index)
                        put(if (item is JSONObject) bindFields(item) else bindReference(item))
                    }
                }
                value is JSONObject -> bindFields(value)
                value is JSONArray -> JSONArray().apply {
                    for (index in 0 until value.length()) {
                        val item = value.get(index)
                        put(if (item is JSONObject) bindFields(item) else item)
                    }
                }
                else -> value
            }
            put(key, bound)
        }
    }
}
