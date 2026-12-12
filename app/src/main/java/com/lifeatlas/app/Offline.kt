package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.time.LocalDate

/**
 * 极简本地辅助工具集：
 * 自然语言理解与规划已全面交由原生 Agent，不再维护庞大的本地正则规则引擎，
 * 仅保留快捷活动记录拼装、显式日期解析、选项点选匹配与计时器分钟解析等基础工具。
 */
internal object Offline {
    private val localPrefix = Regex("^(?:本地|离线)(?:记录|记账|记|执行|操作|模式)?[：:，,\\s]*")
    private val isoDateRegex = Regex("(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})")
    private val cnYmdRegex = Regex("(\\d{4})年(\\d{1,2})月(\\d{1,2})[日号]?")
    private val cnMdRegex = Regex("(\\d{1,2})月(\\d{1,2})[日号]?")

    internal fun explicitlyOffline(input: String): Boolean =
        localPrefix.containsMatchIn(input.trim())

    internal fun parseExplicitDate(value: String, today: LocalDate = LocalDate.now()): LocalDate? {
        val text = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC).replace(" ", "")
        if (text.isBlank()) return null
        return when {
            text.contains("大前天") -> today.minusDays(3)
            text.contains("前天") -> today.minusDays(2)
            text.contains("昨天") || text.contains("昨晚") || text.contains("昨早") -> today.minusDays(1)
            text.contains("今天") || text.contains("今晚") || text.contains("今早") -> today
            text.contains("明天") || text.contains("明晚") || text.contains("明早") -> today.plusDays(1)
            text.contains("后天") -> today.plusDays(2)
            else -> isoDateRegex.find(text)?.let { m ->
                runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
            } ?: cnYmdRegex.find(text)?.let { m ->
                runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
            } ?: cnMdRegex.find(text)?.let { m ->
                runCatching { LocalDate.of(today.year, m.groupValues[1].toInt(), m.groupValues[2].toInt()) }.getOrNull()
            }
        }
    }

    internal fun timerReminderMinutes(input: String): Int? {
        val cleaned = Normalizer.normalize(input.trim(), Normalizer.Form.NFKC)
            .trimEnd('。', '！', '!', '？', '?', ' ')
        if (cleaned in setOf("不提醒", "不用提醒", "关闭提醒", "不", "不用", "0")) return 0
        val hourMatch = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:小时|钟头|h)", RegexOption.IGNORE_CASE).find(cleaned)
        if (hourMatch != null) {
            return runCatching { (hourMatch.groupValues[1].toDouble() * 60.0).toInt() }.getOrNull()?.takeIf { it in 1..1440 }
        }
        val minMatch = Regex("(\\d+)\\s*(?:分钟|分|m)?", RegexOption.IGNORE_CASE).find(cleaned)
        return minMatch?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..1440 }
    }

    internal fun matchOptionReply(input: String, choices: List<JSONObject>): JSONObject? {
        val text = Normalizer.normalize(input.trim(), Normalizer.Form.NFKC)
            .trimEnd('。', '！', '!', '？', '?').trim()
        if (text.isEmpty() || choices.isEmpty()) return null

        for (choice in choices) {
            if (choice.s("title") == text || choice.s("reply") == text) return choice
        }
        val digitsMap = mapOf(
            '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8
        )
        val ordinalPattern = Regex("^(?:请|帮我|给我)?(?:就选|选|选个|来个|选一下|要|就)?(?:第)?([1-8一二两三四五六七八])(?:个|项|条|号)?(?:吧|啊)?$")
        ordinalPattern.matchEntire(text)?.let { m ->
            val digitStr = m.groupValues[1]
            val idx = digitStr.toIntOrNull() ?: digitsMap[digitStr.first()] ?: 0
            if (idx in 1..choices.size) return choices[idx - 1]
        }
        val clean = text.replaceFirst(Regex("^(?:请|帮我|给我|麻烦)?(?:就选|选|选个|来个|选一下|要|就)"), "")
            .replace(Regex("(?:吧|啊|呀|呢|了|的|各项|项|条)$"), "").trim()
        if (clean.isNotEmpty()) {
            fun mainTitle(c: JSONObject): String = c.s("title").split(" · ").first().trim()
            val exact = choices.filter { mainTitle(it) == clean }
            if (exact.size == 1) return exact.single()
            val contains = choices.filter { mainTitle(it).contains(clean) || it.s("title").contains(clean) }
            if (contains.size == 1) return contains.single()
        }
        return null
    }

    internal fun buildActivityRecordPlan(
        rawInput: String,
        activity: String,
        date: String,
        values: List<JSONObject>,
        occurredAt: String? = null,
        zone: String? = null
    ): JSONObject {
        val steps = JSONArray()
        val eventId = uid()
        val eventArgs = obj("id" to eventId, "text" to rawInput, "date" to date, "groupOnly" to true)
        if (!occurredAt.isNullOrBlank()) eventArgs.put("occurredAt", occurredAt)
        if (!zone.isNullOrBlank()) eventArgs.put("zone", zone)
        steps.put(obj("stepId" to "s0", "actionId" to "atlas.createEvent", "args" to eventArgs))
        values.forEachIndexed { index, item ->
            val recordArgs = obj(
                "metricId" to item.s("metricId"),
                "value" to item.s("value"),
                "unit" to item.s("unit"),
                "date" to date,
                "eventId" to eventId
            )
            if (!occurredAt.isNullOrBlank()) recordArgs.put("occurredAt", occurredAt)
            if (!zone.isNullOrBlank()) recordArgs.put("zone", zone)
            steps.put(obj("stepId" to "s${index + 1}", "actionId" to "atlas.record", "args" to recordArgs))
        }
        return obj(
            "requestId" to uid(),
            "title" to "${activity}记录",
            "rawInput" to rawInput,
            "local" to true,
            "steps" to steps
        )
    }
}
