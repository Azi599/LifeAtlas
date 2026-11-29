package com.lifeatlas.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

@Composable
fun ThemeEditor(vm: AtlasModel) {
    val state by vm.ui.collectAsState()
    val themes = remember(state.revision) { ThemeRepository(vm.store).themes() }
    var selected by rememberSaveable { mutableStateOf(state.themeId) }
    var draft by rememberSaveable(
        stateSaver = Saver<JSONObject, String>(save = { it.toString() }, restore = { JSONObject(it) })
    ) { mutableStateOf(JSONObject(state.themeConfig)) }
    var name by rememberSaveable {
        mutableStateOf(themes.firstOrNull { it.s("id") == selected }?.s("title") ?: "自定义主题")
    }
    var mode by rememberSaveable { mutableStateOf("light") }
    var picker by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf("") }
    var advanced by rememberSaveable { mutableStateOf(false) }

    fun change(key: String, value: Any) {
        draft = draft.copyJson().apply { getJSONObject(mode).put(key, value) }
    }

    val c = draft.getJSONObject(mode)
    val stops = c.getJSONArray("stops").objects()
    val colors = MaterialTheme.colorScheme
    val haptics = rememberAtlasHaptics()
    val effectiveDark = when (state.theme) {
        "dark" -> true
        "light" -> false
        else -> isSystemInDarkTheme()
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // 可视化主题色板画廊（真实按当前生效深浅模式与各主题纯色/渐变/光晕定义渲染）
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AtlasSectionTitle("主题画廊")
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                themes.forEach { themeItem ->
                    val id = themeItem.s("id")
                    val title = themeItem.s("title")
                    val cfg = remember(themeItem) { runCatching { JSONObject(themeItem.s("config")) }.getOrNull() }
                    val resolvedPreview = remember(cfg, effectiveDark) { cfg?.let { resolveAtlasTheme(it, effectiveDark) } }
                    val pScheme = resolvedPreview?.scheme
                    val pTokens = resolvedPreview?.tokens
                    val pPrimary = pScheme?.primary ?: colors.primary
                    val pBg = pScheme?.background ?: colors.background
                    val pAccent = pTokens?.dawnGlow ?: pPrimary
                    val pGradient = pTokens?.gradient.orEmpty()
                    val pAurora = pTokens?.auroraAtmosphere == true
                    val isSelected = selected == id
                    val isApplied = state.themeId == id
                    val interaction = remember { MutableInteractionSource() }
                    val borderColor by animateColorAsState(
                        if (isSelected) colors.primary else LocalAtlasTokens.current.controlBorder,
                        label = "swatch-border"
                    )
                    val swatchStateDesc = when {
                        isApplied && isSelected -> "当前使用中且已选中"
                        isApplied -> "当前使用中"
                        isSelected -> "已选中待应用"
                        else -> "未选中"
                    }
                    androidx.compose.material3.Surface(
                        modifier = Modifier
                            .width(98.dp)
                            .atlasPressScale(interaction, 0.95f)
                            .clip(MaterialTheme.shapes.medium)
                            .selectable(
                                selected = isSelected,
                                interactionSource = interaction,
                                indication = LocalIndication.current,
                                role = Role.RadioButton
                            ) {
                                haptics()
                                selected = id
                                draft = JSONObject(themeItem.s("config"))
                                name = title
                            }
                            .semantics { stateDescription = swatchStateDesc },
                        shape = MaterialTheme.shapes.medium,
                        color = colors.surface,
                        border = BorderStroke(if (isSelected) 2.dp else 1.dp, borderColor)
                    ) {
                        Column(
                            Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(50.dp)
                                    .clip(MaterialTheme.shapes.small)
                                    .background(pBg),
                                contentAlignment = Alignment.Center
                            ) {
                                Spacer(
                                    Modifier
                                        .fillMaxSize()
                                        .drawWithCache {
                                            val w = size.width
                                            val h = size.height
                                            val bgBrush = if (pGradient.size >= 2) {
                                                Brush.linearGradient(*pGradient.toTypedArray())
                                            } else null
                                            val facetPath = Path().apply {
                                                moveTo(w * 0.56f, 0f)
                                                lineTo(w, 0f)
                                                lineTo(w, h)
                                                lineTo(w * 0.36f, h)
                                                close()
                                            }
                                            val facetColor = pPrimary.copy(alpha = if (pAurora) 0.12f else 0.07f)
                                            val sunCenter = Offset(w * 0.76f, h * 0.28f)
                                            val sunRadius = h * 0.72f
                                            val sunBrush = if (pAurora) Brush.radialGradient(
                                                listOf(pAccent.copy(alpha = 0.55f), Color.Transparent),
                                                center = sunCenter,
                                                radius = sunRadius
                                            ) else null
                                            val orbitPath = Path().apply {
                                                moveTo(w * 0.14f, h * 0.88f)
                                                quadraticTo(w * 0.48f, h * 0.40f, w * 0.90f, h * 0.16f)
                                            }
                                            val orbitStroke = androidx.compose.ui.graphics.drawscope.Stroke(1.2.dp.toPx(), cap = StrokeCap.Round)
                                            val dotCenter = Offset(w * 0.30f, h * 0.54f)
                                            val dotRadius = 7.5.dp.toPx()
                                            val starPath = if (pAurora) {
                                                buildFourPointStarPath(Offset(w * 0.72f, h * 0.34f), 6.2.dp.toPx(), 0.22f)
                                            } else null
                                            onDrawBehind {
                                                bgBrush?.let { drawRect(it) }
                                                drawPath(facetPath, facetColor)
                                                sunBrush?.let { drawCircle(brush = it, radius = sunRadius, center = sunCenter) }
                                                if (pAurora) {
                                                    drawPath(orbitPath, pPrimary.copy(alpha = 0.26f), style = orbitStroke)
                                                }
                                                drawCircle(pPrimary, dotRadius, dotCenter)
                                                starPath?.let { drawPath(it, color = pPrimary) }
                                            }
                                        }
                                )
                                if (isApplied) {
                                    Box(
                                        Modifier
                                            .align(Alignment.BottomEnd)
                                            .padding(4.dp)
                                            .size(16.dp)
                                            .background(colors.primary, CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        AtlasGlyph(AtlasSymbol.Check, colors.onPrimary, size = 10.dp)
                                    }
                                }
                            }
                            Text(
                                title,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (isSelected) colors.primary else colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // 保留完整文本选择控件与外部交互契约
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Pick("已保存主题", themes.map { it.s("id") to it.s("title") }, selected) { id ->
                    selected = id
                    val t = themes.first { it.s("id") == id }
                    draft = JSONObject(t.s("config"))
                    name = t.s("title")
                }
                AnimatedVisibility(
                    visible = selected != state.themeId,
                    enter = expandVertically(AtlasSprings.FluidIntSize) + fadeIn(),
                    exit = shrinkVertically(AtlasSprings.FluidIntSize) + fadeOut()
                ) {
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            haptics()
                            vm.action("atlas.setAppearance", obj("themeId" to selected), "应用主题")
                        }
                    ) { Text("应用所选主题") }
                }
                Pick(
                    "显示模式",
                    listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色"),
                    state.theme
                ) { vm.action("atlas.setAppearance", obj("mode" to it), "更改显示模式") }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("紧凑间距", style = MaterialTheme.typography.bodyLarge)
                        Text("收紧列表行距，一屏展示更多内容", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    Switch(state.compact, { vm.action("atlas.setAppearance", obj("compact" to it), "调整间距") })
                }
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { advanced = !advanced }) {
                Text(if (advanced) "收起自定义配色" else "自定义配色")
            }
            TextButton(onClick = {
                vm.action("atlas.resetTheme", JSONObject(), "恢复默认主题")
                selected = ThemeDefaults.ID
                draft = ThemeDefaults.config()
                name = ThemeDefaults.TITLE
                error = ""
            }) { Text("恢复默认主题") }
        }

        AnimatedVisibility(
            visible = advanced,
            enter = expandVertically(AtlasSprings.FluidIntSize) + fadeIn(),
            exit = shrinkVertically(AtlasSprings.FluidIntSize) + fadeOut()
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(name, { name = it }, label = { Text("主题名称") }, modifier = Modifier.fillMaxWidth())
                        Pick("编辑配色", listOf("light" to "浅色", "dark" to "深色"), mode) { mode = it }
                        listOf(
                            "primary" to "主色",
                            "background" to "背景",
                            "surface" to "内容底色",
                            "text" to "主要文字",
                            "secondaryText" to "次要文字"
                        ).forEach { (key, title) ->
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    Modifier
                                        .size(30.dp)
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .background(themeColor(c.s(key)))
                                )
                                TextButton(onClick = { picker = key }) { Text(title) }
                                Spacer(Modifier.weight(1f))
                                Text(c.s(key), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                            }
                        }
                        Pick(
                            "背景",
                            listOf("solid" to "纯色", "gradient" to "渐变"),
                            if (c.optBoolean("gradient")) "gradient" else "solid"
                        ) { change("gradient", it == "gradient") }
                        if (c.optBoolean("gradient")) {
                            Text("角度 " + c.optInt("angle") + "°", style = MaterialTheme.typography.labelLarge)
                            Slider(c.optDouble("angle", 135.0).toFloat(), { change("angle", it.toInt()) }, valueRange = 0f..360f)
                            stops.forEachIndexed { i, stop ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(26.dp).background(themeColor(stop.s("color")), MaterialTheme.shapes.extraSmall))
                                    TextButton(onClick = { picker = "stop:$i" }) { Text("色标 " + (i + 1)) }
                                    if (stops.size > 2) TextButton(onClick = {
                                        val a = c.getJSONArray("stops").let { JSONArray(it.toString()) }
                                        a.remove(i)
                                        change("stops", a)
                                    }) { Text("移除") }
                                }
                                Text("位置 " + "%.0f".format(stop.getDouble("position") * 100) + "%", style = MaterialTheme.typography.labelLarge)
                                val lo = if (i == 0) 0f else (stops[i - 1].getDouble("position").toFloat() + stop.getDouble("position").toFloat()) / 2
                                val hi = if (i == stops.lastIndex) 1f else (stops[i + 1].getDouble("position").toFloat() + stop.getDouble("position").toFloat()) / 2
                                Slider(
                                    stop.getDouble("position").toFloat(),
                                    { v ->
                                        val a = JSONArray(c.getJSONArray("stops").toString())
                                        a.getJSONObject(i).put("position", v.toDouble())
                                        change("stops", a)
                                    },
                                    valueRange = lo..hi
                                )
                            }
                            if (stops.size < 5) OutlinedButton(onClick = {
                                val sorted = stops.zipWithNext().maxBy { it.second.getDouble("position") - it.first.getDouble("position") }
                                val pos = (sorted.first.getDouble("position") + sorted.second.getDouble("position")) / 2
                                val next = stops.map { it.copyJson() } + obj("color" to c.s("primary"), "position" to pos)
                                change("stops", JSONArray(next.sortedBy { it.getDouble("position") }))
                            }) { Text("添加色标") }
                        }
                    }
                }

                AtlasSectionTitle("实时预览")
                AtlasTheme(draft, mode == "dark", state.compact) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 196.dp)
                            .clip(MaterialTheme.shapes.large)
                    ) {
                        AtlasBackdrop {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    AtlasBrandStarMark(busy = false, size = 20.dp)
                                    Text("Life Atlas", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onBackground)
                                }
                                OutlinedCard(Modifier.fillMaxWidth()) {
                                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(state.objects.firstOrNull { it.s("type") == "PROJECT" }?.s("title") ?: "我的空间", style = MaterialTheme.typography.titleMedium)
                                        Text("记录", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                                        Box(
                                            Modifier
                                                .background(MaterialTheme.colorScheme.primary, MaterialTheme.shapes.small)
                                                .padding(horizontal = 16.dp, vertical = 10.dp)
                                        ) {
                                            Text("主按钮示例", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimary)
                                        }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(26.dp)) {
                                    AtlasGlyph(AtlasSymbol.Entry, MaterialTheme.colorScheme.primary)
                                    AtlasGlyph(AtlasSymbol.History, MaterialTheme.colorScheme.onSurfaceVariant)
                                    AtlasGlyph(AtlasSymbol.Analysis, MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                Button(modifier = Modifier.fillMaxWidth(), onClick = {
                    runCatching {
                        ThemeDefaults.validate(draft)
                        vm.action("atlas.saveTheme", obj("id" to selected, "title" to name, "config" to draft), "保存主题")
                    }.onFailure { error = it.message.orEmpty() }
                }) { Text("保存并应用") }
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                    runCatching {
                        ThemeDefaults.validate(draft)
                        val id = uid()
                        selected = id
                        vm.action("atlas.saveTheme", obj("id" to id, "title" to name, "config" to draft), "保存新主题")
                    }.onFailure { error = it.message.orEmpty() }
                }) { Text("另存为新主题") }
                if (selected !in ThemeDefaults.presets().map { it.s("id") }) {
                    TextButton(onClick = {
                        vm.action("atlas.deleteTheme", obj("id" to selected), "删除主题")
                        selected = ThemeDefaults.ID
                        draft = ThemeDefaults.config()
                        name = ThemeDefaults.TITLE
                    }) { Text("删除此主题") }
                }
            }
        }
    }
    picker?.let { target ->
        val initial = if (target.startsWith("stop:")) stops[target.substringAfter(':').toInt()].s("color") else c.s(target)
        ColorPicker(initial, onDismiss = { picker = null }, onSelect = { hex ->
            if (target.startsWith("stop:")) {
                val a = JSONArray(c.getJSONArray("stops").toString())
                a.getJSONObject(target.substringAfter(':').toInt()).put("color", hex)
                change("stops", a)
            } else change(target, hex)
            picker = null
        })
    }
}

@Composable
fun ColorPicker(initial: String, onDismiss: () -> Unit, onSelect: (String) -> Unit) {
    val initialHsv = remember(initial) { FloatArray(3).also { android.graphics.Color.colorToHSV(themeColor(initial).toArgb(), it) } }
    var hue by remember { mutableFloatStateOf(initialHsv[0]) }
    var saturation by remember { mutableFloatStateOf(initialHsv[1]) }
    var value by remember { mutableFloatStateOf(initialHsv[2]) }
    var hex by remember { mutableStateOf(initial) }
    fun sync() {
        hex = colorHex(Color(android.graphics.Color.HSVToColor(floatArrayOf(hue, saturation, value))))
    }
    val pure = Color(android.graphics.Color.HSVToColor(floatArrayOf(hue, 1f, 1f)))
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        title = { Text("调色盘") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(170.dp)
                        .clip(MaterialTheme.shapes.medium)
                        .pointerInput(hue) {
                            detectTapGestures { offset ->
                                saturation = (offset.x / size.width).coerceIn(0f, 1f)
                                value = (1 - offset.y / size.height).coerceIn(0f, 1f)
                                sync()
                            }
                        }
                        .pointerInput(hue) {
                            detectDragGestures { change, _ ->
                                change.consume()
                                saturation = (change.position.x / size.width).coerceIn(0f, 1f)
                                value = (1 - change.position.y / size.height).coerceIn(0f, 1f)
                                sync()
                            }
                        }
                ) {
                    drawRect(Brush.horizontalGradient(listOf(Color.White, pure)))
                    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                    val point = Offset(saturation * size.width, (1 - value) * size.height)
                    drawCircle(Color.Black, 7.dp.toPx(), point, style = androidx.compose.ui.graphics.drawscope.Stroke(3.dp.toPx()))
                    drawCircle(Color.White, 7.dp.toPx(), point, style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx()))
                }
                Text("色相", style = MaterialTheme.typography.labelLarge)
                Slider(hue, { hue = it; sync() }, valueRange = 0f..360f)
                OutlinedTextField(
                    hex,
                    { typed ->
                        hex = typed.uppercase()
                        if (hex.matches(Regex("#[A-F0-9]{6}"))) {
                            val hsv = FloatArray(3)
                            android.graphics.Color.colorToHSV(themeColor(hex).toArgb(), hsv)
                            hue = hsv[0]
                            saturation = hsv[1]
                            value = hsv[2]
                        }
                    },
                    label = { Text("HEX") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (hex.matches(Regex("#[A-F0-9]{6}"))) {
                    Box(Modifier.fillMaxWidth().height(36.dp).background(themeColor(hex), MaterialTheme.shapes.small))
                }
            }
        },
        confirmButton = { TextButton(enabled = hex.matches(Regex("#[A-Fa-f0-9]{6}")), onClick = { onSelect(hex) }) { Text("选择") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
