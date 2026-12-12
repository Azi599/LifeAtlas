package com.lifeatlas.app

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.time.LocalDate

internal fun parsePlanObject(text: String): JSONObject {
    var cleaned = text.trim()
    if (cleaned.startsWith("```")) {
        cleaned = cleaned.replaceFirst(Regex("^```[a-zA-Z]*\\s*"), "").removeSuffix("```").trim()
    }
    fun unwrapEnvelope(objVal: JSONObject): JSONObject {
        val isEnvelope = objVal.has("choices") &&
            listOf("steps", "question", "tools", "answer", "observation").none(objVal::has)
        if (!isEnvelope) return objVal
        val content = objVal.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.s("content").orEmpty()
        return if (content.isNotBlank()) parsePlanObject(content) else objVal
    }
    val tokener = JSONTokener(cleaned)
    val first = runCatching { tokener.nextValue() }.getOrNull()
    if (first is JSONObject) {
        require(!tokener.more()) { "请将回复整理为一个完整的操作计划" }
        return unwrapEnvelope(first)
    }
    val start = cleaned.indexOf('{')
    val end = cleaned.lastIndexOf('}')
    if (start >= 0 && end > start) {
        val sliced = JSONTokener(cleaned.substring(start, end + 1))
        val objVal = sliced.nextValue() as? JSONObject ?: throw JSONException("需要一个操作对象")
        require(!sliced.more()) { "请将回复整理为一个完整的操作计划" }
        return unwrapEnvelope(objVal)
    }
    throw JSONException("需要一个操作对象")
}

internal fun asksBalanceDetails(input: String): Boolean =
    Regex("明细|哪几笔|哪些(?:流水|支出|消费|收入|转账|记录|变动)|怎么(?:算|变|扣|少|多)的|具体(?:流水|花费|变动|明细)|列(?:出|一下)|逐笔").containsMatchIn(input)

internal fun formatBalanceProjectionSummary(
    proj: JSONObject,
    today: LocalDate = LocalDate.now(),
    includeDetails: Boolean = false
): String {
    val acc = proj.s("account").ifBlank { "账户" }
    val unit = proj.s("unit").let { if (it == "CNY" || it.isBlank()) "元" else it }
    val status = proj.s("status")
    val asOf = proj.s("asOf")
    val isHistorical = asOf.isNotBlank() && asOf < today.toString()
    val timePrefix = if (isHistorical) "截至 $asOf，" else ""
    val currentWord = if (isHistorical) "" else "当前"

    if (status in setOf("ambiguous", "duplicate_account", "unit_mismatch")) {
        return proj.s("reason").ifBlank { "${acc}余额暂时无法自动计算" }
    }

    if (!proj.optBoolean("hasAnchor", false)) {
        val reason = proj.s("reason")
        val base = when {
            reason.isNotBlank() && isHistorical -> "截至 $asOf，$reason"
            reason.isNotBlank() -> reason
            else -> "${timePrefix}尚未记录${acc}实测余额"
        }
        if (!includeDetails) return base
        val included = proj.optJSONArray("includedChanges")?.objects().orEmpty()
        val count = proj.optInt("includedChangeCount", included.size)
        val truncated = proj.optBoolean("includedChangesTruncated")
        return when {
            count > 0 && !truncated && included.size == count -> {
                val items = included.joinToString("、") { "${it.s("title")} ${it.s("amount")} $unit" }
                "$base；已记录流水：$items"
            }
            count > 0 -> "$base（共 $count 笔流水，请查看账户流水了解完整明细）"
            else -> base
        }
    }

    val anchorDate = proj.s("anchorDate")
    val anchorValue = proj.s("anchorValue")
    val uncertainCount = proj.optInt("uncertainSameDayCount")
    val missingCount = proj.optInt("missingCount")
    if (uncertainCount > 0 || missingCount > 0 || proj.isNull("value") || proj.s("value").isBlank()) {
        val confirmedDelta = proj.s("confirmedDelta")
        val caveats = listOfNotNull(
            if (uncertainCount > 0) "$uncertainCount 条同日流水先后待核对" else null,
            if (missingCount > 0) "$missingCount 条流水金额待补充" else null
        ).joinToString("、").ifBlank { proj.s("reason").ifBlank { "存在待核对流水" } }
        return "${timePrefix}${acc}以 $anchorDate 实测 $anchorValue $unit 为锚点，已确认净变动 $confirmedDelta $unit；另有 $caveats，暂无法确定最终推算余额"
    }

    val value = proj.s("value")
    val netDelta = proj.s("netDelta")
    val base = "${timePrefix}${acc}${currentWord}推算余额为 $value $unit（以 $anchorDate 实测 $anchorValue $unit 为锚点，后续净变动 $netDelta $unit）"
    if (!includeDetails) return base
    val included = proj.optJSONArray("includedChanges")?.objects().orEmpty()
    val count = proj.optInt("includedChangeCount", included.size)
    val truncated = proj.optBoolean("includedChangesTruncated")
    return when {
        count == 0 -> "$base，期间无后续变动流水"
        !truncated && included.size == count -> {
            val items = included.joinToString("、") { "${it.s("title")} ${it.s("amount")} $unit" }
            "$base；纳入计算的流水：$items"
        }
        else -> "$base（共纳入 $count 笔后续流水，请查看账户流水了解完整明细）"
    }
}

internal fun formatBalanceProjectionsSummary(
    projections: List<JSONObject>,
    today: LocalDate = LocalDate.now(),
    includeDetails: Boolean = false
): String = projections.joinToString("；") { formatBalanceProjectionSummary(it, today, includeDetails) }
    .let { if (it.isBlank()) "" else if (it.endsWith("。")) it else "$it。" }

internal fun deterministicExecutionSummary(
    executedResult: JSONObject,
    today: LocalDate = LocalDate.now(),
    includeBalanceDetails: Boolean = false
): String {
    val stepsObj = executedResult.optJSONObject("steps") ?: return executedResult.s("message")
    val steps = stepsObj.keys().asSequence().mapNotNull(stepsObj::optJSONObject).toList()
    if (steps.isEmpty()) return executedResult.s("message")
    val parts = mutableListOf<String>()
    steps.forEach { step ->
        when {
            step.has("metricTitle") && step.has("id") -> {
                val title = step.s("recordTitle").ifBlank { step.s("metricTitle") }
                val valueText = step.s("displayValue").ifBlank { step.s("value") }
                val acc = step.optJSONObject("fields")?.s("account").orEmpty()
                val verb = if (step.optBoolean("updatedRecord")) "已更新" else "已记入"
                val accNote = if (acc.isNotBlank()) "（$acc）" else ""
                val wfNote = step.optJSONArray("triggeredWorkflows")?.objects().orEmpty().flatMap { wf ->
                    val wfName = wf.s("workflowTitle")
                    wf.optJSONArray("executed")?.objects().orEmpty().mapNotNull { ex ->
                        val item = listOfNotNull(
                            ex.s("metricTitle").takeIf(String::isNotBlank),
                            ex.s("displayValue").takeIf(String::isNotBlank)
                        ).joinToString(" ")
                        if (item.isNotBlank()) "已自动触发「$wfName」记入 $item" else null
                    }
                }.joinToString("，")
                val baseText = "$verb $title $valueText$accNote".trim()
                parts.add(if (wfNote.isNotBlank()) "$baseText（$wfNote）" else baseText)
            }
            step.optBoolean("workflowSaved") -> {
                parts.add(step.s("message").ifBlank { "已保存自动化工作流「${step.s("workflowTitle")}」" })
            }
            step.has("workflowTitle") && step.has("enabled") -> {
                parts.add(step.s("message").ifBlank { if (step.optBoolean("enabled")) "工作流已开启" else "工作流已停用" })
            }
            step.has("transferAmount") -> {
                val unit = step.s("unit").let { if (it == "CNY" || it.isBlank()) "元" else it }
                parts.add("已记录转账 ${step.s("transferAmount")} $unit".trim())
            }
            step.optBoolean("balanceProjection") -> {
                parts.add(formatBalanceProjectionSummary(step, today, includeBalanceDetails))
            }
            step.has("cashflow") -> {
                val flows = step.optJSONArray("cashflow")?.objects().orEmpty()
                val onlyExpense = step.optBoolean("onlyExpense")
                val rangePrefix = "${step.s("from")} 至 ${step.s("to")}".trim()
                if (flows.isEmpty()) {
                    parts.add("$rangePrefix 没有查到${if (onlyExpense) "支出" else "收支"}记录".trim())
                } else {
                    flows.forEach { flow ->
                        val u = flow.s("unit").ifBlank { "元" }
                        val exp = flow.s("expense").takeIf(String::isNotBlank)?.let { "支出净额 $it $u" }
                        val inc = if (!onlyExpense) flow.s("income").takeIf(String::isNotBlank)?.let { "收入 $it $u" } else null
                        val breakdown = flow.optJSONArray("spending")?.objects().orEmpty()
                            .joinToString("、") { item -> "${item.s("title")} ${item.s("value")} $u".trim() }
                        val header = listOfNotNull(inc, exp).joinToString("，")
                        val full = if (breakdown.isNotBlank() && header.isNotBlank()) "$header（$breakdown）" else header
                        if (full.isNotBlank()) parts.add("$rangePrefix $full".trim())
                    }
                }
            }
            step.has("key") && step.s("message").isNotBlank() -> parts.add(step.s("message"))
            step.optBoolean("deduplicatedViews") || step.optBoolean("quickRecordUpdated") ||
                step.optBoolean("createdView") || step.optBoolean("updatedObject") ||
                step.optBoolean("layoutUpdated") || step.has("activity") && step.s("message").isNotBlank() -> {
                val msg = step.s("message")
                if (msg.isNotBlank()) parts.add(msg.trimEnd('。'))
            }
            step.optBoolean("createdObject") -> {
                val hasDownstreamRecordOrView = steps.any { other ->
                    (other.has("metricTitle") && other.s("metricId") == step.s("id")) ||
                        other.optBoolean("createdView") || other.has("activity")
                }
                if (!hasDownstreamRecordOrView && step.s("message").isNotBlank()) {
                    parts.add(step.s("message").trimEnd('。'))
                }
            }
            step.s("querySummary").isNotBlank() -> parts.add(step.s("querySummary").trimEnd('。'))
            step.has("savedEvent") -> {
                val rawText = step.optJSONObject("savedEvent")?.s("raw_input").orEmpty()
                parts.add("原话已留下：${rawText.lineSequence().firstOrNull().orEmpty().take(60)}".trimEnd('：'))
            }
            step.s("message").isNotBlank() && !step.has("records") && !step.has("analysis") -> {
                parts.add(step.s("message").trimEnd('。'))
            }
        }
    }
    return parts.distinct().joinToString("，").let { if (it.isBlank()) "" else if (it.endsWith("。")) it else "$it。" }
}

internal fun isAttachmentReadOnlyPrompt(userSpeech: String): Boolean {
    val trimmed = java.text.Normalizer.normalize(userSpeech.trim(), java.text.Normalizer.Form.NFKC)
    if (trimmed.isBlank()) return false
    val negatedWrite = Regex("(?:别|不要|不用|不必|无须|无需|勿|先别)(?:保存|记录|记下|入库|写入|记)")
    val hasExplicitNoSave = negatedWrite.containsMatchIn(trimmed)
    val cleaned = trimmed.replace(negatedWrite, "")
    val readOnlyVerb = Regex("只看(?:看|一眼)?|看一眼|仅查看|总结|概括|摘要|解释|翻译|列出|提取文字|里面写了什么|写了什么|是什么内容|讲了什么|看懂")
    val writeIntentVerb = Regex("记|记录|导入|保存|写入|录|加|新增|补记|删|修改|改|转账|提醒|计时")
    return (hasExplicitNoSave || readOnlyVerb.containsMatchIn(cleaned)) && !writeIntentVerb.containsMatchIn(cleaned)
}
