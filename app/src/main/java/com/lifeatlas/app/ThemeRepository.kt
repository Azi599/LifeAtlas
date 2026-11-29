package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject

object ThemeDefaults {
    const val ID = "aurora"
    const val TITLE = "晨曦星图"
    const val MODE = "light"

    fun config(
        primary: String = "#5A45C6",
        background: String = "#FAF8FF",
        deep: String = "#4331A3",
        darkPrimary: String = "#C2B5FF",
        accent: String = "#C94B72",
        darkAccent: String = "#FFAEC3",
        lightSurface: String = "#FFFFFF",
        lightText: String = "#1F1B3A",
        lightSecondary: String = "#524C70",
        darkBackground: String = "#100E1F",
        darkSurface: String = "#1A172F",
        darkText: String = "#F4F1FF",
        darkSecondary: String = "#B8B1D6",
        gradient: Boolean = true,
        aurora: Boolean = true,
        lightStops: List<Pair<Double, String>> = listOf(0.0 to "#F4EEFF", 0.48 to "#FCF8FE", 1.0 to "#FCEBF2"),
        darkStops: List<Pair<Double, String>> = listOf(0.0 to "#16132E", 0.52 to "#110F22", 1.0 to "#221530")
    ) = obj(
        "light" to colors(
            primary = primary,
            background = background,
            surface = lightSurface,
            text = lightText,
            secondary = lightSecondary,
            accent = accent,
            gradient = gradient,
            aurora = aurora,
            angle = 142,
            stops = lightStops
        ),
        "dark" to colors(
            primary = darkPrimary,
            background = darkBackground,
            surface = darkSurface,
            text = darkText,
            secondary = darkSecondary,
            accent = darkAccent,
            gradient = gradient,
            aurora = aurora,
            angle = 142,
            stops = darkStops
        ),
        "deep" to deep
    )

    private fun colors(
        primary: String,
        background: String,
        surface: String,
        text: String,
        secondary: String,
        accent: String,
        gradient: Boolean,
        aurora: Boolean,
        angle: Int,
        stops: List<Pair<Double, String>>
    ) = obj(
        "primary" to primary,
        "background" to background,
        "surface" to surface,
        "text" to text,
        "secondaryText" to secondary,
        "accent" to accent,
        "aurora" to aurora,
        "gradient" to gradient,
        "angle" to angle,
        "stops" to JSONArray().apply {
            stops.forEach { (position, color) ->
                put(obj("color" to color, "position" to position))
            }
        }
    )

    fun presets() = listOf(
        obj("id" to ID, "title" to TITLE, "config" to config().toString()),
        obj(
            "id" to "white",
            "title" to "纯净白",
            "config" to config(
                primary = "#2858AD",
                background = "#FFFFFF",
                deep = "#234C94",
                darkPrimary = "#A9C6FF",
                accent = "#3B66B8",
                darkAccent = "#8BB2FA",
                lightText = "#171A21",
                lightSecondary = "#505A6B",
                darkBackground = "#111318",
                darkSurface = "#171A21",
                darkText = "#EFF2F8",
                darkSecondary = "#B4BECF",
                gradient = false,
                aurora = false,
                lightStops = listOf(0.0 to "#F1F5FC", 1.0 to "#FAFAFB"),
                darkStops = listOf(0.0 to "#1E2C45", 1.0 to "#22252D")
            ).toString()
        ),
        obj(
            "id" to "lavender-tint",
            "title" to "薰衣草",
            "config" to config(
                primary = "#6A4EC2",
                background = "#F9F6FE",
                deep = "#533BA1",
                darkPrimary = "#CDBEFF",
                accent = "#B94D86",
                darkAccent = "#F3AFD6",
                gradient = true,
                aurora = true,
                lightStops = listOf(0.0 to "#F1E9FF", 1.0 to "#FAF6FF"),
                darkStops = listOf(0.0 to "#1B1533", 1.0 to "#141125")
            ).toString()
        ),
        obj(
            "id" to "rose",
            "title" to "晨霞蔷薇",
            "config" to config(
                primary = "#B2436E",
                background = "#FFF8FA",
                deep = "#8E3659",
                darkPrimary = "#F7B0CA",
                accent = "#C35C41",
                darkAccent = "#FFB99F",
                lightText = "#2B1923",
                lightSecondary = "#684E5D",
                darkBackground = "#191018",
                darkSurface = "#241723",
                gradient = true,
                aurora = true,
                lightStops = listOf(0.0 to "#FFEFF5", 0.55 to "#FFF7F8", 1.0 to "#FFF1E8"),
                darkStops = listOf(0.0 to "#281523", 1.0 to "#18101C")
            ).toString()
        ),
        obj(
            "id" to "sage",
            "title" to "鼠尾草",
            "config" to config(
                primary = "#386A56",
                background = "#F6FBF8",
                deep = "#2D5645",
                darkPrimary = "#A5D9C2",
                accent = "#2F7280",
                darkAccent = "#8CC9D6",
                lightText = "#172620",
                lightSecondary = "#4A6158",
                darkBackground = "#101916",
                darkSurface = "#17231F",
                gradient = true,
                aurora = false,
                lightStops = listOf(0.0 to "#EAF7F1", 1.0 to "#F7FBF9"),
                darkStops = listOf(0.0 to "#152620", 1.0 to "#101916")
            ).toString()
        ),
        obj(
            "id" to "ink",
            "title" to "墨色",
            "config" to config(
                primary = "#4B4760",
                background = "#F8F8FB",
                deep = "#353247",
                darkPrimary = "#C9C5DD",
                accent = "#655E80",
                darkAccent = "#A9A2C4",
                lightText = "#1B1A24",
                lightSecondary = "#524F63",
                darkBackground = "#111118",
                darkSurface = "#191922",
                gradient = false,
                aurora = false,
                lightStops = listOf(0.0 to "#F1F0F6", 1.0 to "#F9F9FC"),
                darkStops = listOf(0.0 to "#1D1D28", 1.0 to "#121219")
            ).toString()
        )
    )

    fun validate(config: JSONObject) {
        require(config.toString().length <= 12000) { "主题定义过大" }
        listOf("light", "dark").forEach { mode ->
            val c = config.getJSONObject(mode)
            listOf("primary", "background", "surface", "text", "secondaryText").forEach { key ->
                require(c.s(key).matches(Regex("#[A-Fa-f0-9]{6}"))) { "请输入六位 HEX 颜色" }
            }
            require(c.optDouble("angle", 135.0).isFinite() && c.optDouble("angle", 135.0) in 0.0..360.0) { "角度范围 0–360" }
            val stops = c.getJSONArray("stops").objects()
            require(stops.size in 2..5) { "渐变需包含2至5个色标" }
            stops.forEach {
                require(it.s("color").matches(Regex("#[A-Fa-f0-9]{6}")))
                require(it.getDouble("position").isFinite() && it.getDouble("position") in 0.0..1.0)
            }
            require(stops.zipWithNext().all { it.first.getDouble("position") < it.second.getDouble("position") }) { "色标位置需递增" }
        }
    }
}

class ThemeRepository(private val store: AtlasStore) {
    fun themes(): List<JSONObject> {
        val saved = store.query("SELECT * FROM atlas_themes ORDER BY updated_at DESC").associateBy { it.s("id") }
        val presets = ThemeDefaults.presets()
        val presetIds = presets.map { it.s("id") }.toSet()
        return presets.map { saved[it.s("id")] ?: it } + saved.values.filterNot { it.s("id") in presetIds }
    }

    /**
     * 解析主题 ID：优先尊重数据库中已真实保存的主题行（含用户自定义的 "default" 或 "lavender"），
     * 仅在库中无对应行且不属于当前预设时，兼容历史默认别名。
     */
    private fun activeId(id: String): String {
        if (id.isBlank()) return ThemeDefaults.ID
        if (store.one("atlas_themes", id) != null) return id
        if (ThemeDefaults.presets().any { it.s("id") == id }) return id
        return when (id) {
            "default" -> ThemeDefaults.ID
            "lavender" -> "lavender-tint"
            else -> id
        }
    }

    fun appearance(): JSONObject {
        val row = store.one("atlas_appearance", "global")
            ?: return obj("id" to "global", "theme_id" to ThemeDefaults.ID, "mode" to ThemeDefaults.MODE, "compact" to 0)
        return row.put("theme_id", activeId(row.s("theme_id", ThemeDefaults.ID)))
    }

    fun current(appearance: JSONObject = appearance()): JSONObject {
        val id = activeId(appearance.s("theme_id", ThemeDefaults.ID))
        return store.one("atlas_themes", id) ?: ThemeDefaults.presets().firstOrNull { it.s("id") == id }
            ?: ThemeDefaults.presets().first()
    }

    fun save(a: JSONObject): JSONObject {
        val id = a.s("id").ifBlank { uid() }
        require(id.matches(Regex("[A-Za-z0-9_.-]{1,100}")))
        val old = store.one("atlas_themes", id) ?: themes().firstOrNull { it.s("id") == id }
        val config = JSONObject(old?.s("config") ?: ThemeDefaults.config().toString())
        val patch = a.getJSONObject("config")
        patch.keys().forEach { key ->
            if (key in setOf("light", "dark")) {
                val target = config.getJSONObject(key)
                val values = patch.getJSONObject(key)
                values.keys().forEach { target.put(it, values.get(it)) }
            } else if (key == "deep") config.put(key, patch.get(key))
        }
        ThemeDefaults.validate(config)
        val title = a.s("title", old?.s("title") ?: "自定义主题").trim()
        require(title.length in 1..80)
        store.put(
            "atlas_themes",
            obj(
                "id" to id,
                "title" to title,
                "config" to config.toString(),
                "created_at" to (old?.s("created_at")?.ifBlank { now() } ?: now()),
                "updated_at" to now()
            )
        )
        if (a.optBoolean("select", true)) select(obj("themeId" to id))
        return obj("id" to id, "title" to title, "message" to "主题已保存")
    }

    fun select(a: JSONObject): JSONObject {
        val row = appearance()
        if (a.has("themeId")) {
            val id = activeId(a.s("themeId"))
            require(themes().any { it.s("id") == id }) { "主题不存在" }
            row.put("theme_id", id)
        }
        if (a.has("mode")) {
            require(a.s("mode") in setOf("system", "light", "dark"))
            row.put("mode", a.s("mode"))
        }
        if (a.has("compact")) row.put("compact", if (a.getBoolean("compact")) 1 else 0)
        store.put("atlas_appearance", row)
        return obj("message" to "外观已更新")
    }

    fun reset(): JSONObject {
        if (store.one("atlas_themes", ThemeDefaults.ID) != null) store.remove("atlas_themes", ThemeDefaults.ID)
        return select(obj("themeId" to ThemeDefaults.ID, "mode" to ThemeDefaults.MODE, "compact" to false))
    }

    fun delete(id: String): JSONObject {
        require(ThemeDefaults.presets().none { it.s("id") == id }) { "预设主题请使用恢复默认" }
        if (appearance().s("theme_id") == id) select(obj("themeId" to ThemeDefaults.ID))
        store.remove("atlas_themes", id)
        return obj("message" to "主题已删除")
    }
}
