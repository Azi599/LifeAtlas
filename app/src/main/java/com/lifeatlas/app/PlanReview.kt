package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.LocalDate

/** Resolve display metadata without executing any step or altering source values. */
object PlanReview {
    fun metric(plan:JSONObject,args:JSONObject,objects:List<JSONObject>):JSONObject {
        val ref=args.optJSONObject("metricId")?.s("\$ref")
        if(ref!=null) {
            val path=ref.split('.');val step=(plan.optJSONArray("steps") ?: JSONArray()).objects().firstOrNull{it.s("stepId")==path.first()}
            val a=step?.optJSONObject("args") ?: JSONObject()
            if(path.getOrNull(1)=="metricIds") {
                val m=(a.optJSONObject("manifest")?.optJSONArray("metrics") ?: JSONArray()).objects().firstOrNull{it.s("key")==path.getOrNull(2)}
                if(m!=null)return obj("title" to m.s("title"),"config" to m.toString())
            }
            if(a.s("type")=="METRIC")return obj("title" to a.s("title"),"config" to (a.optJSONObject("config") ?: JSONObject()).toString())
        }
        return objects.firstOrNull{it.s("id")==args.s("metricId")} ?: obj("title" to args.s("title","记录"),"config" to "{}")
    }
    internal fun assignMetricChoices(plan: JSONObject, source: String, objects: List<JSONObject>) {
        val metrics = objects.filter { it.s("type") == "METRIC" && it.optInt("archived") == 0 }
        val steps = plan.getJSONArray("steps").objects()
        val standalone = steps.count { it.s("actionId") == "atlas.record" } == 1
        for (step in steps) {
            step.remove("metricChoices")
            step.remove("metricConfirmed")
            if (!standalone || step.s("actionId") != "atlas.record") continue
            val args = step.getJSONObject("args")
            val target = metrics.firstOrNull { it.s("id") == args.s("metricId") } ?: continue
            val config = JSONObject(target.s("config"))
            val unit = config.s("unit")
            val fields = config.optJSONArray("fields")?.toString() ?: "[]"
            val matchedNames = metrics.mapNotNull { candidate ->
                val other = JSONObject(candidate.s("config"))
                val aliases = other.optJSONArray("aliases") ?: JSONArray()
                val names = listOf(candidate.s("title")) + (0 until aliases.length()).map { aliases.optString(it) }
                val matched = names.filter { it.isNotBlank() && source.contains(it, ignoreCase = true) }
                    .maxByOrNull { it.length }
                if (matched != null &&
                    other.s("kind") == config.s("kind") && other.s("role") == config.s("role") &&
                    (other.s("unit") == unit || Units.dimension(unit)?.let { it == Units.dimension(other.s("unit")) } == true) &&
                    (other.optJSONArray("fields")?.toString() ?: "[]") == fields &&
                    other.optJSONObject("expression")?.toString() == config.optJSONObject("expression")?.toString()
                ) candidate to matched else null
            }
            val candidates = matchedNames.filter { (candidate, matched) ->
                val shadowedByLonger = matchedNames.any { (other, otherMatch) ->
                    other !== candidate && otherMatch.length > matched.length &&
                        otherMatch.contains(matched, ignoreCase = true) &&
                        source.replace(otherMatch, "", ignoreCase = true).contains(matched, ignoreCase = true).not()
                }
                !shadowedByLonger
            }.map { it.first }
            if (candidates.size < 2 || target !in candidates) continue
            // Anchor the submitted quantity to the unit in which it was proposed.
            if (args.s("value").isNotBlank() && args.s("unit").isBlank()) args.put("unit", unit)
            step.put("metricChoices", JSONArray(candidates.map { it.s("id") }))
        }
    }

    internal fun metricChoices(step: JSONObject): List<String> {
        val choices = step.optJSONArray("metricChoices") ?: return emptyList()
        return (0 until choices.length()).map { choices.getString(it) }
    }

    internal fun metricSelectionPending(step: JSONObject): Boolean {
        val choices = metricChoices(step)
        return choices.isNotEmpty() &&
            (!step.optBoolean("metricConfirmed") || step.getJSONObject("args").s("metricId") !in choices)
    }

    fun unit(metric:JSONObject):String=JSONObject(metric.s("config","{}")).s("unit").let{if(it=="CNY")"元" else it}
    fun value(metric:JSONObject,args:JSONObject):String {
        val config = JSONObject(metric.s("config", "{}"))
        return runCatching {
            val fields = args.optJSONObject("fields") ?: JSONObject()
            val resolved = recordValue(args, fields, config)
            if (resolved != null) resolved.stripTrailingZeros().toPlainString()
            else if (extractDisplayFields(fields, config).isNotEmpty()) {
                formatDisplayValueWithFields(null, config.s("unit"), args.s("startAt"), args.s("endAt"), fields, config)
            } else "待补数值"
        }.getOrDefault("请核对数值")
    }
    fun totals(plan:JSONObject,objects:List<JSONObject>):List<String> {
        val groups=linkedMapOf<String,Pair<BigDecimal,Int>>()
        val imageImport=plan.optBoolean("imageImport")
        (plan.optJSONArray("steps") ?: JSONArray()).objects().filter{it.s("actionId")=="atlas.record"}.forEach{step->
            val a=step.optJSONObject("args") ?: JSONObject();val m=metric(plan,a,objects);val number=value(m,a).toBigDecimalOrNull() ?: return@forEach
            val c=JSONObject(m.s("config","{}"));if(c.s("kind")!="CHANGE" || c.s("aggregate","SUM")!="SUM")return@forEach
            val key=m.s("title")+" · "+unit(m);val old=groups[key] ?: (BigDecimal.ZERO to 0);groups[key]=(old.first+number) to (old.second+1)
        }
        return groups.filterValues{it.second>1 || imageImport}.map{(key,v)->"$key：${displayDecimal(v.first)}（${v.second}笔）"}
    }
}
