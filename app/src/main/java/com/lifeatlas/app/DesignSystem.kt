package com.lifeatlas.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import kotlin.math.*

data class AtlasTokens(
    val chartGrid: Color = Color(0xFFE6E0F5),
    val controlBorder: Color = Color(0xFF7D7796),
    val gradient: List<Pair<Float, Color>> = emptyList(),
    val angle: Float = 142f,
    val dark: Boolean = false,
    val auroraAtmosphere: Boolean = true,
    val dawnGlow: Color = Color(0xFFFFB2C6),
    val dawnSoft: Color = Color(0xFFFFD6C4),
    val irisAccent: Color = Color(0xFF8F7CF0),
    val irisDeep: Color = Color(0xFF4331A3),
    val cardSurface: Color = Color.White,
    val cardBorderTop: Color = Color(0xFF847EA0),
    val cardBorderBottom: Color = Color(0xFF7D7796),
    val statusBarBackdrop: Color = Color(0xFFF4EEFF),
    val navigationBarBackdrop: Color = Color.White,
    val chartPalette: List<Color> = listOf(
        Color(0xFF5A45C6),
        Color(0xFFC94B72),
        Color(0xFF2D73B0),
        Color(0xFF6F53CC),
        Color(0xFFC26B38),
        Color(0xFF277D6E)
    )
)

internal data class ResolvedAtlasTheme(
    val scheme: ColorScheme,
    val tokens: AtlasTokens,
    val worstBackdropColors: List<Color>
)

val LocalAtlasTokens = staticCompositionLocalOf { AtlasTokens() }
val LocalAtlasBackground = staticCompositionLocalOf { Color.White }
internal val LocalMotionEnabled = staticCompositionLocalOf { true }

fun themeColor(hex: String) = Color(0xff000000 or hex.removePrefix("#").toLong(16))
fun colorHex(color: Color) = "#%06X".format(color.toArgb() and 0xffffff)

/**
 * Porter-Duff source-over 合成：将半透明前景色叠加到不透明背景色上得到实际像素色。
 */
fun compositeOverBackground(foreground: Color, background: Color): Color {
    val a = foreground.alpha.coerceIn(0f, 1f)
    if (a >= 0.999f) return foreground.copy(alpha = 1f)
    return Color(
        red = foreground.red * a + background.red * (1f - a),
        green = foreground.green * a + background.green * (1f - a),
        blue = foreground.blue * a + background.blue * (1f - a),
        alpha = 1f
    )
}

fun contrastRatio(a: Color, b: Color): Double {
    val x = a.luminance().toDouble()
    val y = b.luminance().toDouble()
    return (max(x, y) + 0.05) / (min(x, y) + 0.05)
}

/**
 * 考虑半透明混合后的实际可读对比度（用于严格验证叠层前景与真实底色）。
 */
fun effectiveContrastRatio(foreground: Color, background: Color): Double {
    val opaqueBg = background.copy(alpha = 1f)
    val effectiveFg = compositeOverBackground(foreground, opaqueBg)
    return contrastRatio(effectiveFg, opaqueBg)
}

fun onColor(background: Color): Color {
    val opaque = background.copy(alpha = 1f)
    return if (contrastRatio(opaque, Color.Black) >= contrastRatio(opaque, Color.White)) Color.Black else Color.White
}

fun readableColor(color: Color, background: Color, ratio: Double = 4.5): Color {
    val opaqueBg = background.copy(alpha = 1f)
    val opaqueFg = compositeOverBackground(color, opaqueBg)
    if (contrastRatio(opaqueFg, opaqueBg) >= ratio) return opaqueFg
    val target = onColor(opaqueBg)
    for (step in 1..100) {
        val candidate = lerp(opaqueFg, target, step / 100f)
        if (contrastRatio(candidate, opaqueBg) >= ratio) return candidate
    }
    return target
}

/**
 * 针对必须满足 ≥3:1 的交互边界与数据可视化色系做真实背景校准。
 */
fun readableNonTextColor(color: Color, background: Color, ratio: Double = 3.0): Color =
    readableColor(color, background, ratio = ratio)

internal fun readableAgainstAll(color: Color, backgrounds: List<Color>, ratio: Double = 4.5): Color {
    if (backgrounds.isEmpty()) return color
    if (backgrounds.all { contrastRatio(color, it) >= ratio }) return color
    val preferred = onColor(backgrounds.first())
    for (step in 1..100) {
        val candidate = lerp(color, preferred, step / 100f)
        if (backgrounds.all { contrastRatio(candidate, it) >= ratio }) return candidate
    }
    val whiteOk = backgrounds.all { contrastRatio(Color.White, it) >= ratio }
    val blackOk = backgrounds.all { contrastRatio(Color.Black, it) >= ratio }
    return when {
        preferred == Color.Black && blackOk -> Color.Black
        preferred == Color.White && whiteOk -> Color.White
        blackOk -> Color.Black
        whiteOk -> Color.White
        else -> preferred
    }
}

private val atlasTypography = Typography(
    displaySmall = atlasText(38, 46, FontWeight.Bold, letterSpacing = -0.6f, tabular = true),
    headlineMedium = atlasText(30, 38, FontWeight.Bold, letterSpacing = -0.45f, tabular = true),
    headlineSmall = atlasText(24, 32, FontWeight.SemiBold, letterSpacing = -0.3f, tabular = true),
    titleLarge = atlasText(20, 28, FontWeight.SemiBold, letterSpacing = -0.2f, tabular = true),
    titleMedium = atlasText(17, 24, FontWeight.SemiBold, letterSpacing = -0.1f, tabular = true),
    titleSmall = atlasText(15, 22, FontWeight.SemiBold, tabular = true),
    bodyLarge = atlasText(16, 24),
    bodyMedium = atlasText(15, 23),
    bodySmall = atlasText(13, 20),
    labelLarge = atlasText(14, 20, FontWeight.Medium, letterSpacing = 0.1f, tabular = true),
    labelMedium = atlasText(12, 18, FontWeight.Medium, letterSpacing = 0.15f, tabular = true),
    labelSmall = atlasText(11, 16, FontWeight.Medium, letterSpacing = 0.2f, tabular = true)
)

private fun atlasText(
    size: Int,
    line: Int,
    weight: FontWeight = FontWeight.Normal,
    letterSpacing: Float = 0f,
    tabular: Boolean = false
) = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = weight,
    letterSpacing = letterSpacing.sp,
    fontFeatureSettings = if (tabular) "tnum" else null
)

private val atlasShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

/**
 * 纯函数主题解析器：供运行时 AtlasTheme 与 JVM 对比度门禁测试 100% 共享同一计算逻辑。
 */
internal fun resolveAtlasTheme(config: JSONObject, dark: Boolean): ResolvedAtlasTheme {
    val c = config.getJSONObject(if (dark) "dark" else "light")
    val background = themeColor(c.s("background"))
    val surface = themeColor(c.s("surface"))
    val seed = themeColor(c.s("primary"))
    val rawAccent = c.s("accent").takeIf { it.matches(Regex("#[A-Fa-f0-9]{6}")) }?.let(::themeColor)
        ?: if (dark) Color(0xFFFFAEC3) else Color(0xFFC94B72)
    val ink = readableColor(themeColor(c.s("text")), surface, 4.5)
    val mutedInk = themeColor(c.s("secondaryText"))
    val primary = readableColor(seed, surface, 4.5)
    val tertiary = readableColor(rawAccent, surface, 4.5)

    val tintBase = lerp(surface, seed, if (dark) .045f else .024f)
    val accentSurface = lerp(surface, seed, if (dark) .22f else .105f)
    val tertiarySurface = lerp(surface, rawAccent, if (dark) .22f else .12f)
    val low = lerp(tintBase, ink, if (dark) .045f else .022f)
    val middle = lerp(tintBase, ink, if (dark) .078f else .040f)
    val high = lerp(tintBase, ink, if (dark) .115f else .064f)
    // 轻量装饰分隔线
    val decorativeEdge = lerp(lerp(surface, seed, if (dark) .22f else .15f), ink, if (dark) .12f else .08f)
    // 必要交互控件边界：同时对 surface 与 low 容器底色严格达到 ≥3.05:1
    val rawControlEdge = lerp(lerp(surface, seed, if (dark) .30f else .22f), ink, if (dark) .36f else .32f)
    val controlBorder = readableAgainstAll(rawControlEdge, listOf(surface, low), ratio = 3.05)
    val secondary = readableAgainstAll(mutedInk, listOf(surface, low, middle), ratio = 4.5)

    val auroraAtmosphere = c.optBoolean("aurora", false)
    val dawnGlow = if (dark) lerp(rawAccent, Color(0xFFFFAEC8), 0.32f) else lerp(rawAccent, Color(0xFFFFB8CB), 0.42f)
    val dawnSoft = if (dark) lerp(rawAccent, Color(0xFFE996B2), 0.22f) else Color(0xFFFFD5C2)
    val irisAccent = if (dark) lerp(seed, Color(0xFFA99BFF), 0.32f) else lerp(seed, Color(0xFF9382F4), 0.42f)
    val irisDeep = if (dark) lerp(seed, Color(0xFF5D4AC4), 0.42f) else lerp(seed, Color(0xFF3A2892), 0.36f)

    var gradient = if (c.optBoolean("gradient")) {
        c.getJSONArray("stops").objects().map { it.getDouble("position").toFloat() to themeColor(it.s("color")) }
    } else emptyList()

    // 采集真实可能落到文字底下的最差背景集合（含渐变两端、中点及晨曦光晕叠层最强点）
    fun backdropSamples(stops: List<Pair<Float, Color>>): List<Color> {
        val base = if (stops.isEmpty()) listOf(background) else {
            val mid = if (stops.size >= 2) lerp(stops.first().second, stops.last().second, 0.5f) else stops.first().second
            stops.map { it.second } + mid
        }
        if (!auroraAtmosphere) return base
        val sunAlpha = if (dark) 0.14f else 0.18f
        val irisAlpha = if (dark) 0.14f else 0.12f
        return base + base.map { compositeOverBackground(dawnGlow.copy(alpha = sunAlpha), it) } +
            base.map { compositeOverBackground(irisAccent.copy(alpha = irisAlpha), it) }
    }

    var worstSamples = backdropSamples(gradient)
    var backgroundInk = readableAgainstAll(ink, worstSamples, ratio = 4.5)
    if (gradient.isNotEmpty() && !worstSamples.all { contrastRatio(backgroundInk, it) >= 4.5 }) {
        val original = gradient
        for (step in 0..20) {
            val tinted = original.map { it.first to lerp(it.second, background, step / 20f) }
            val samples = backdropSamples(tinted)
            val candidate = listOf(ink, Color.Black, Color.White)
                .firstOrNull { color -> samples.all { contrastRatio(color, it) >= 4.5 } }
            if (candidate != null) {
                gradient = tinted
                worstSamples = samples
                backgroundInk = candidate
                break
            }
        }
    }

    // 6 色晨曦可视化调色盘：全部对 surface 与 low 容器底色校准 ≥3.1:1（即使柱体渐变底部也清晰可辨）
    val rawChartPalette = if (dark) listOf(
        primary,
        Color(0xFFFFA3BC),
        Color(0xFF7CC0F0),
        Color(0xFFC3AFFF),
        Color(0xFFF2B080),
        Color(0xFF77D1BC)
    ) else listOf(
        primary,
        Color(0xFFC94B72),
        Color(0xFF2D73B0),
        Color(0xFF6F53CC),
        Color(0xFFC26B38),
        Color(0xFF277D6E)
    )
    val chartPalette = rawChartPalette.map { readableAgainstAll(it, listOf(surface, low), ratio = 3.1) }

    val cardBorderTop = if (dark) lerp(controlBorder, Color(0xFFD8CEFF), 0.18f) else lerp(controlBorder, seed, 0.14f)
    val cardBorderBottom = controlBorder

    val base = if (dark) darkColorScheme() else lightColorScheme()
    val errorColor = readableAgainstAll(base.error, listOf(surface, low), ratio = 4.5)
    val onSurfaceResolved = readableAgainstAll(ink, listOf(surface, low, middle), ratio = 4.5)
    val primaryResolved = readableAgainstAll(primary, listOf(surface, low, middle), ratio = 4.5)
    val tertiaryResolved = readableAgainstAll(tertiary, listOf(surface, low, middle), ratio = 4.5)

    val statusBarBackdrop = if (gradient.isNotEmpty()) {
        val topStop = gradient.first().second
        if (auroraAtmosphere) compositeOverBackground(dawnGlow.copy(alpha = if (dark) 0.14f else 0.18f), topStop) else topStop
    } else if (auroraAtmosphere) {
        compositeOverBackground(dawnGlow.copy(alpha = if (dark) 0.14f else 0.18f), background)
    } else {
        background
    }

    val scheme = base.copy(
        primary = primaryResolved,
        onPrimary = onColor(primaryResolved),
        primaryContainer = accentSurface,
        onPrimaryContainer = readableColor(primaryResolved, accentSurface, 4.5),
        secondary = secondary,
        onSecondary = onColor(secondary),
        secondaryContainer = middle,
        onSecondaryContainer = readableColor(ink, middle, 4.5),
        tertiary = tertiaryResolved,
        onTertiary = onColor(tertiaryResolved),
        tertiaryContainer = tertiarySurface,
        onTertiaryContainer = readableColor(tertiaryResolved, tertiarySurface, 4.5),
        background = background,
        onBackground = backgroundInk,
        surface = surface,
        onSurface = onSurfaceResolved,
        surfaceVariant = high,
        onSurfaceVariant = secondary,
        surfaceTint = Color.Transparent,
        surfaceContainerLowest = surface,
        surfaceContainerLow = low,
        surfaceContainer = middle,
        surfaceContainerHigh = high,
        surfaceContainerHighest = lerp(tintBase, ink, if (dark) .15f else .095f),
        outline = controlBorder,
        outlineVariant = decorativeEdge,
        error = errorColor,
        onError = onColor(errorColor),
        inverseSurface = if (dark) Color(0xFFF2EEFF) else Color(0xFF231F3E),
        inverseOnSurface = if (dark) Color(0xFF1C1833) else Color(0xFFF6F3FF),
        inversePrimary = if (dark) readableColor(seed, Color(0xFFF2EEFF)) else readableColor(seed, Color(0xFF231F3E))
    )

    val tokens = AtlasTokens(
        chartGrid = decorativeEdge,
        controlBorder = controlBorder,
        gradient = gradient,
        angle = c.optDouble("angle", 142.0).toFloat(),
        dark = dark,
        auroraAtmosphere = auroraAtmosphere,
        dawnGlow = dawnGlow,
        dawnSoft = dawnSoft,
        irisAccent = irisAccent,
        irisDeep = irisDeep,
        cardSurface = surface,
        cardBorderTop = cardBorderTop,
        cardBorderBottom = cardBorderBottom,
        statusBarBackdrop = statusBarBackdrop,
        navigationBarBackdrop = surface,
        chartPalette = chartPalette
    )

    return ResolvedAtlasTheme(scheme = scheme, tokens = tokens, worstBackdropColors = worstSamples)
}

@Composable
fun AtlasTheme(config: JSONObject, dark: Boolean, compact: Boolean = false, content: @Composable () -> Unit) {
    val resolved = remember(config.toString(), dark) { resolveAtlasTheme(config, dark) }
    val motionEnabled = observeSystemMotionEnabled()
    val typography = remember(compact) {
        if (compact) atlasTypography.copy(
            bodyLarge = atlasText(16, 22),
            bodyMedium = atlasText(15, 21)
        ) else atlasTypography
    }

    CompositionLocalProvider(
        LocalAtlasBackground provides resolved.scheme.background,
        LocalContentColor provides resolved.scheme.onBackground,
        LocalAtlasTokens provides resolved.tokens,
        LocalMotionEnabled provides motionEnabled
    ) {
        MaterialTheme(colorScheme = resolved.scheme, typography = typography, shapes = atlasShapes, content = content)
    }
}

/**
 * 全应用大气背景层：
 * - 纯色主题保持完全纯色零装饰；
 * - 晨曦氛围模式使用静态预缓存 drawWithCache 绘制晨曦日轮柔光、冰雾薰衣草晕与极微星轨弧，
 *   静置 0 FPS 持续取帧、逐帧 0 对象分配。
 */
@Composable
fun AtlasBackdrop(content: @Composable () -> Unit) {
    val tokens = LocalAtlasTokens.current
    val colors = MaterialTheme.colorScheme

    Box(Modifier.fillMaxSize().background(colors.background)) {
        if (tokens.gradient.isNotEmpty() || tokens.auroraAtmosphere) {
            Spacer(
                Modifier
                    .matchParentSize()
                    .drawWithCache {
                        val w = size.width
                        val h = size.height
                        val linearBrush = if (tokens.gradient.isNotEmpty()) {
                            val radians = tokens.angle * PI / 180.0
                            val radius = sqrt(w * w + h * h) / 2.0
                            val dx = (cos(radians) * radius).toFloat()
                            val dy = (sin(radians) * radius).toFloat()
                            val cx = w / 2f
                            val cy = h / 2f
                            Brush.linearGradient(
                                *tokens.gradient.toTypedArray(),
                                start = Offset(cx - dx, cy - dy),
                                end = Offset(cx + dx, cy + dy)
                            )
                        } else null

                        val sunCenter = Offset(w * 0.85f, h * 0.10f)
                        val sunRadius = maxOf(w, h) * 0.52f
                        val sunBrush = if (tokens.auroraAtmosphere) Brush.radialGradient(
                            colors = listOf(
                                tokens.dawnGlow.copy(alpha = if (tokens.dark) 0.14f else 0.18f),
                                tokens.dawnSoft.copy(alpha = if (tokens.dark) 0.06f else 0.10f),
                                Color.Transparent
                            ),
                            center = sunCenter,
                            radius = sunRadius
                        ) else null

                        val irisCenter = Offset(w * 0.10f, h * 0.18f)
                        val irisRadius = maxOf(w, h) * 0.48f
                        val irisBrush = if (tokens.auroraAtmosphere) Brush.radialGradient(
                            colors = listOf(
                                tokens.irisAccent.copy(alpha = if (tokens.dark) 0.14f else 0.12f),
                                Color.Transparent
                            ),
                            center = irisCenter,
                            radius = irisRadius
                        ) else null

                        val orbitBrush = if (tokens.auroraAtmosphere) Brush.horizontalGradient(
                            colors = listOf(
                                Color.Transparent,
                                (if (tokens.dark) Color.White else colors.primary).copy(alpha = if (tokens.dark) 0.08f else 0.065f),
                                tokens.dawnGlow.copy(alpha = if (tokens.dark) 0.12f else 0.13f),
                                Color.Transparent
                            )
                        ) else null
                        val orbitPivot = Offset(w * 0.58f, h * 0.17f)
                        val orbitTopLeft = Offset(-w * 0.12f, h * 0.04f)
                        val orbitSize = Size(w * 1.24f, h * 0.24f)
                        val orbitStroke = Stroke(width = 1.2.dp.toPx(), cap = StrokeCap.Round)
                        val starPath = if (tokens.auroraAtmosphere) {
                            buildFourPointStarPath(Offset(w * 0.89f, h * 0.09f), 6.5.dp.toPx(), innerRatio = 0.22f)
                        } else null
                        val starColor = if (tokens.dark) tokens.dawnGlow else colors.primary
                        val starAlpha = if (tokens.dark) 0.24f else 0.16f

                        onDrawBehind {
                            linearBrush?.let { drawRect(it) }
                            sunBrush?.let { drawCircle(brush = it, radius = sunRadius, center = sunCenter) }
                            irisBrush?.let { drawCircle(brush = it, radius = irisRadius, center = irisCenter) }
                            orbitBrush?.let { brush ->
                                rotate(-18f, pivot = orbitPivot) {
                                    drawArc(
                                        brush = brush,
                                        startAngle = 12f,
                                        sweepAngle = 158f,
                                        useCenter = false,
                                        topLeft = orbitTopLeft,
                                        size = orbitSize,
                                        style = orbitStroke
                                    )
                                }
                            }
                            starPath?.let { drawPath(it, color = starColor, alpha = starAlpha) }
                        }
                    }
            )
        }
        content()
    }
}

@Composable
fun Button(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
    content: @Composable RowScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    androidx.compose.material3.Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp).atlasPressScale(interactionSource, pressedScale = 0.96f),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        interactionSource = interactionSource,
        elevation = ButtonDefaults.buttonElevation(
            defaultElevation = 1.dp,
            pressedElevation = 0.dp,
            disabledElevation = 0.dp
        ),
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.primary,
            contentColor = colors.onPrimary,
            disabledContainerColor = colors.surfaceContainerHighest,
            disabledContentColor = colors.onSurfaceVariant
        ),
        contentPadding = contentPadding,
        content = content
    )
}

@Composable
fun OutlinedButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
    content: @Composable RowScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val interactionSource = remember { MutableInteractionSource() }
    androidx.compose.material3.OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp).atlasPressScale(interactionSource, pressedScale = 0.965f),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        interactionSource = interactionSource,
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = colors.surface,
            contentColor = readableColor(colors.onSurface, colors.surface)
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (enabled) tokens.controlBorder else colors.outlineVariant
        ),
        contentPadding = contentPadding,
        content = content
    )
}

@Composable
fun TextButton(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    content: @Composable RowScope.() -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    androidx.compose.material3.TextButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp).atlasPressScale(interactionSource, pressedScale = 0.96f),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        interactionSource = interactionSource,
        colors = ButtonDefaults.textButtonColors(
            contentColor = readableColor(MaterialTheme.colorScheme.primary, LocalAtlasBackground.current)
        ),
        contentPadding = contentPadding,
        content = content
    )
}

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val background = colors.surfaceContainerLow
    androidx.compose.material3.Card(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = background, contentColor = colors.onSurface),
        border = BorderStroke(width = 0.9.dp, color = colors.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = if (tokens.dark) 0.dp else 1.dp)
    ) {
        CompositionLocalProvider(LocalAtlasBackground provides background) { content() }
    }
}

@Composable
fun OutlinedCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    androidx.compose.material3.OutlinedCard(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.outlinedCardColors(containerColor = colors.surface, contentColor = colors.onSurface),
        border = BorderStroke(width = 1.dp, color = colors.outlineVariant),
        elevation = CardDefaults.outlinedCardElevation(defaultElevation = if (tokens.dark) 0.dp else 1.5.dp)
    ) {
        CompositionLocalProvider(LocalAtlasBackground provides colors.surface) { content() }
    }
}

@Composable
fun Surface(modifier: Modifier = Modifier, shape: Shape = RectangleShape, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    androidx.compose.material3.Surface(modifier, shape = shape, color = colors.surface, contentColor = colors.onSurface) {
        CompositionLocalProvider(LocalAtlasBackground provides colors.surface, content = content)
    }
}

@Composable
fun OutlinedTextField(
    value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier,
    label: (@Composable () -> Unit)? = null, enabled: Boolean = true, singleLine: Boolean = false,
    minLines: Int = 1, maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    visualTransformation: androidx.compose.ui.text.input.VisualTransformation = androidx.compose.ui.text.input.VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default, keyboardActions: KeyboardActions = KeyboardActions.Default,
    placeholder: (@Composable () -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    androidx.compose.material3.OutlinedTextField(
        value, onValueChange, modifier = modifier, label = label, placeholder = placeholder,
        enabled = enabled, singleLine = singleLine, minLines = minLines, maxLines = maxLines,
        shape = MaterialTheme.shapes.small, visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions, keyboardActions = keyboardActions,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = colors.surface,
            unfocusedContainerColor = colors.surfaceContainerLow,
            disabledContainerColor = colors.surfaceContainerLow,
            focusedBorderColor = colors.primary,
            unfocusedBorderColor = tokens.controlBorder
        )
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActionRow(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        content()
    }
}
