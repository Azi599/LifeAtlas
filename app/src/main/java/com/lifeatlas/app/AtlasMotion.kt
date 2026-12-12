package com.lifeatlas.app

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 晨曦星图（Aurora Atlas）物理动效规格库。
 * 空间位移与微交互统一采用物理弹簧；静置态严禁运行装饰性持续取帧循环。
 */
internal object AtlasSprings {
    /** 构成主义精准快启高阻尼弹簧：干脆、克制、无多余拖尾 */
    val ConstructivistFloat: SpringSpec<Float> = spring(
        dampingRatio = 0.86f,
        stiffness = 560f
    )
    val ConstructivistDp: SpringSpec<Dp> = spring(
        dampingRatio = 0.84f,
        stiffness = 540f
    )
    /** 构成主义折面扫光缓动：凌厉切入、丝滑收束 */
    val ConstructivistEase = CubicBezierEasing(0.16f, 1.0f, 0.3f, 1.0f)

    val SnappyFloat: SpringSpec<Float> = spring(
        dampingRatio = 0.82f,
        stiffness = 540f
    )
    val BouncyFloat: SpringSpec<Float> = spring(
        dampingRatio = 0.72f,
        stiffness = 440f
    )
    val FluidFloat: SpringSpec<Float> = spring(
        dampingRatio = 0.88f,
        stiffness = 280f
    )
    val GentleFloat: SpringSpec<Float> = spring(
        dampingRatio = 0.92f,
        stiffness = 180f
    )
    val SnappyDp: SpringSpec<Dp> = spring(
        dampingRatio = 0.84f,
        stiffness = 520f
    )
    val FluidIntOffset: SpringSpec<androidx.compose.ui.unit.IntOffset> = spring(
        dampingRatio = 0.86f,
        stiffness = 320f
    )
    val FluidIntSize: SpringSpec<androidx.compose.ui.unit.IntSize> = spring(
        dampingRatio = 0.88f,
        stiffness = 340f
    )
}

/**
 * 根作用域唯一观察者：动态观察系统 ANIMATOR_DURATION_SCALE（支持前台热切换 1 → 0 → 1），
 * 通过 LocalMotionEnabled 向下零开销广播，彻底避免全应用每个按钮/列表卡片重复注册 ContentObserver 与同步 Binder IPC。
 */
@Composable
internal fun observeSystemMotionEnabled(): Boolean {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    fun readEnabled(): Boolean = runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) > 0f
    }.getOrDefault(true)

    var enabled by remember(context) { mutableStateOf(readEnabled()) }

    DisposableEffect(context, lifecycleOwner) {
        val resolver = context.contentResolver
        val uri = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                enabled = readEnabled()
            }
        }
        runCatching { resolver.registerContentObserver(uri, false, observer) }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) enabled = readEnabled()
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            runCatching { resolver.unregisterContentObserver(observer) }
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
        }
    }
    return enabled
}

/** O(1) 无 IPC 零分配读取当前动效开关（由根部 AtlasTheme 统一提供）。 */
@Composable
internal fun rememberMotionEnabled(): Boolean = LocalMotionEnabled.current

/**
 * 仅在真实忙碌或明确激活任务期间运行的轨道周期（0f..1f）。
 * active == false 或系统关闭动画时不创建无限过渡，零空闲帧请求。
 */
@Composable
internal fun rememberActiveOrbitalPhase(
    active: Boolean,
    durationMillis: Int = 1750,
    staticValue: Float = 0.35f,
    label: String = "atlas-orbital"
): State<Float> {
    val motionEnabled = rememberMotionEnabled()
    if (!active || !motionEnabled) {
        return remember(staticValue) { mutableFloatStateOf(staticValue) }
    }
    val transition = rememberInfiniteTransition(label = label)
    return transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis, easing = LinearEasing)
        ),
        label = "$label-cycle"
    )
}

/**
 * 基于 InteractionSource 的零侵入物理按压微缩修饰符。
 * 配合标准 Material Ripple / 焦点状态层使用；系统关闭动画时自动停用缩放。
 */
internal fun Modifier.atlasPressScale(
    interactionSource: InteractionSource,
    pressedScale: Float = 0.965f
): Modifier = composed {
    val motionEnabled = rememberMotionEnabled()
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && motionEnabled) pressedScale else 1f,
        animationSpec = AtlasSprings.SnappyFloat,
        label = "atlas-press-scale"
    )
    this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * 记录已播放过首次浮现动画的稳定键（上限裁剪防止无界增长），
 * 保证 LazyColumn 列表项滚出屏幕再滚回时不重复闪烁重播。
 */
internal object AtlasPlayedEntrances {
    private val played = LinkedHashSet<Any>()

    @Synchronized
    fun shouldAnimate(key: Any): Boolean {
        if (key in played) return false
        if (played.size > 256) {
            val iter = played.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
        played.add(key)
        return true
    }
}

/**
 * 构成主义斜轴折面浮现 + 一次性星芒棱光扫掠修饰符：
 * - 同一稳定 key 仅首次显现播放一次干脆的几何切入与对角微光扫过（420ms 后归静，静置 0 FPS）；
 * - 滚动复用时不重播；系统动画关闭时立即呈现完整终态；
 * - 扫光 Path/Brush 在 drawWithCache 内缓存，逐帧零分配。
 */
internal fun Modifier.atlasEntrance(
    key: Any = Unit,
    offsetYDp: Float = 9f,
    withFacetSweep: Boolean = true
): Modifier = composed {
    val motionEnabled = rememberMotionEnabled()
    val animateNow = remember(key) { motionEnabled && AtlasPlayedEntrances.shouldAnimate(key) }
    if (!animateNow) return@composed this
    val tokens = LocalAtlasTokens.current
    val progress = remember(key) { Animatable(0f) }
    val sweep = remember(key) { Animatable(if (withFacetSweep) 0f else 1f) }
    LaunchedEffect(key, motionEnabled) {
        if (!motionEnabled) {
            progress.snapTo(1f)
            sweep.snapTo(1f)
        } else if (progress.value < 1f) {
            progress.animateTo(1f, AtlasSprings.ConstructivistFloat)
        }
    }
    LaunchedEffect(key, motionEnabled, withFacetSweep) {
        if (!motionEnabled || !withFacetSweep) {
            sweep.snapTo(1f)
        } else if (sweep.value < 1f) {
            sweep.animateTo(1f, tween(380, easing = AtlasSprings.ConstructivistEase))
        }
    }
    this
        .graphicsLayer {
            val p = progress.value.coerceIn(0f, 1f)
            if (p < 0.999f) {
                alpha = p
                translationY = (1f - p) * offsetYDp * density
                translationX = (1f - p) * (offsetYDp * 0.25f) * density
                val s = 0.986f + 0.014f * p
                scaleX = s
                scaleY = s
            }
        }
        .drawWithCache {
            val w = size.width
            val h = size.height
            val slant = h * 0.36f
            val bandW = maxOf(w * 0.26f, 44.dp.toPx())
            val sweepPath = Path().apply {
                moveTo(slant, 0f)
                lineTo(slant + bandW, 0f)
                lineTo(bandW, h)
                lineTo(0f, h)
                close()
            }
            val sweepBrush = Brush.horizontalGradient(
                colors = listOf(
                    Color.Transparent,
                    (if (tokens.dark) tokens.dawnGlow else Color.White).copy(alpha = if (tokens.dark) 0.14f else 0.42f),
                    tokens.irisAccent.copy(alpha = if (tokens.dark) 0.10f else 0.14f),
                    Color.Transparent
                ),
                startX = 0f,
                endX = slant + bandW
            )
            onDrawWithContent {
                drawContent()
                val sw = sweep.value
                if (withFacetSweep && sw > 0.005f && sw < 0.995f) {
                    val tx = -(slant + bandW) + (w + slant + bandW * 2f) * sw
                    val fade = sin(sw * PI).toFloat().coerceIn(0f, 1f)
                    translate(left = tx) {
                        drawPath(path = sweepPath, brush = sweepBrush, alpha = fade)
                    }
                }
            }
        }
}

/**
 * 构成主义三层几何折面 + 日轮星轨静态背景修饰符（源自应用图标右侧构图），
 * 适用于英雄卡片、晨间简报卡、星图关联卡与全屏报告页眉，全缓存零逐帧分配。
 */
internal fun Modifier.constructivistFacetDecoration(
    intensity: Float = 1f
): Modifier = composed {
    val tokens = LocalAtlasTokens.current
    val colors = MaterialTheme.colorScheme
    this.drawWithCache {
        val w = size.width
        val h = size.height
        val facetPrimary = Path().apply {
            moveTo(w * 0.64f, 0f)
            lineTo(w, 0f)
            lineTo(w, h)
            lineTo(w * 0.48f, h)
            close()
        }
        val facetSecondary = Path().apply {
            moveTo(w * 0.78f, 0f)
            lineTo(w, 0f)
            lineTo(w, h * 0.86f)
            close()
        }
        val facetBlade = Path().apply {
            moveTo(w * 0.56f, 0f)
            lineTo(w * 0.61f, 0f)
            lineTo(w * 0.46f, h)
            lineTo(w * 0.41f, h)
            close()
        }
        val brushPrimary = Brush.linearGradient(
            listOf(
                colors.primary.copy(alpha = (if (tokens.dark) 0.13f else 0.08f) * intensity),
                tokens.irisAccent.copy(alpha = (if (tokens.dark) 0.05f else 0.04f) * intensity)
            ),
            start = Offset(w * 0.52f, 0f),
            end = Offset(w, h)
        )
        val brushSecondary = Brush.linearGradient(
            listOf(
                tokens.dawnGlow.copy(alpha = (if (tokens.dark) 0.14f else 0.16f) * intensity),
                Color.Transparent
            ),
            start = Offset(w, 0f),
            end = Offset(w * 0.65f, h * 0.9f)
        )
        val bladeColor = (if (tokens.dark) Color.White else colors.primary).copy(alpha = (if (tokens.dark) 0.05f else 0.045f) * intensity)
        val sunCenter = Offset(w * 0.88f, h * 0.24f)
        val sunRadius = minOf(w, h) * 0.28f
        val sunBrush = Brush.radialGradient(
            listOf(
                tokens.dawnGlow.copy(alpha = (if (tokens.dark) 0.20f else 0.26f) * intensity),
                Color.Transparent
            ),
            center = sunCenter,
            radius = sunRadius
        )
        val starPath = buildFourPointStarPath(Offset(w * 0.89f, h * 0.72f), minOf(w, h).coerceAtLeast(36f) * 0.088f, innerRatio = 0.22f)
        val starColor = colors.primary.copy(alpha = (if (tokens.dark) 0.30f else 0.19f) * intensity)
        val orbitStroke = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round)
        val orbitBrush = Brush.linearGradient(
            listOf(
                Color.Transparent,
                (if (tokens.dark) Color.White else colors.primary).copy(alpha = 0.18f * intensity),
                tokens.dawnGlow.copy(alpha = 0.36f * intensity)
            ),
            start = Offset(w * 0.44f, h),
            end = Offset(w, 0f)
        )
        val orbitPath = Path().apply {
            moveTo(w * 0.42f, h * 0.96f)
            quadraticTo(w * 0.72f, h * 0.48f, w * 0.98f, h * 0.08f)
        }
        onDrawBehind {
            drawPath(facetPrimary, brushPrimary)
            drawPath(facetSecondary, brushSecondary)
            drawPath(facetBlade, bladeColor)
            drawCircle(sunBrush, radius = sunRadius, center = sunCenter)
            drawPath(orbitPath, orbitBrush, style = orbitStroke)
            drawPath(starPath, starColor)
        }
    }
}

/**
 * 一次性构成主义星芒几何脉冲（用于记录保存成功、洞察固定成功、完成打卡等高光时刻）。
 * 520ms 内绽放双层星轨弧 + 45° 定格旋转四芒星 + 斜切光针，随后彻底停帧归静。
 */
@Composable
internal fun AtlasStarBurstCelebration(
    triggerKey: Any?,
    modifier: Modifier = Modifier,
    size: Dp = 32.dp
) {
    val motionEnabled = rememberMotionEnabled()
    val tokens = LocalAtlasTokens.current
    val colors = MaterialTheme.colorScheme
    val progress = remember { Animatable(1f) }
    LaunchedEffect(triggerKey, motionEnabled) {
        if (triggerKey != null && motionEnabled) {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(520, easing = AtlasSprings.ConstructivistEase))
        } else {
            progress.snapTo(1f)
        }
    }
    Spacer(
        modifier
            .size(size)
            .drawWithCache {
                val c = Offset(this.size.width / 2f, this.size.height / 2f)
                val maxR = this.size.minDimension / 2f
                val star = buildFourPointStarPath(c, maxR * 0.46f, innerRatio = 0.21f)
                val ringStroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                val rayStroke = 1.4.dp.toPx()
                val primary = colors.primary
                val dawn = tokens.dawnGlow
                val iris = tokens.irisAccent
                onDrawBehind {
                    val p = progress.value
                    if (p >= 0.995f) return@onDrawBehind
                    val fade = (1f - p).coerceIn(0f, 1f)
                    val ringR = maxR * (0.28f + 0.70f * p)
                    val topLeft = Offset(c.x - ringR, c.y - ringR)
                    val arcSize = Size(ringR * 2f, ringR * 2f)
                    drawArc(
                        color = primary.copy(alpha = 0.55f * fade),
                        startAngle = -55f + p * 40f,
                        sweepAngle = 140f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = ringStroke
                    )
                    drawArc(
                        color = dawn.copy(alpha = 0.72f * fade),
                        startAngle = 125f - p * 40f,
                        sweepAngle = 120f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = ringStroke
                    )
                    val rayStart = maxR * (0.35f + 0.35f * p)
                    val rayEnd = maxR * (0.62f + 0.36f * p)
                    val diag = 0.7071f
                    drawLine(
                        iris.copy(alpha = 0.65f * fade),
                        Offset(c.x + rayStart * diag, c.y - rayStart * diag),
                        Offset(c.x + rayEnd * diag, c.y - rayEnd * diag),
                        rayStroke,
                        StrokeCap.Round
                    )
                    drawLine(
                        dawn.copy(alpha = 0.65f * fade),
                        Offset(c.x - rayStart * diag, c.y + rayStart * diag),
                        Offset(c.x - rayEnd * diag, c.y + rayEnd * diag),
                        rayStroke,
                        StrokeCap.Round
                    )
                    val starScale = 0.45f + 0.75f * sin(p * PI).toFloat()
                    rotate(degrees = 45f * p, pivot = c) {
                        scale(starScale, starScale, pivot = c) {
                            drawPath(star, color = primary.copy(alpha = 0.90f * fade))
                        }
                    }
                }
            }
    )
}

/**
 * 带时间节流（默认 45ms）的轻触觉反馈辅助，避免连续拖动触发高频抖震。
 */
@Composable
internal fun rememberAtlasHaptics(minIntervalMs: Long = 45L): () -> Unit {
    val haptic = LocalHapticFeedback.current
    val lastFired = remember { mutableLongStateOf(0L) }
    return remember(haptic, minIntervalMs) {
        {
            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - lastFired.longValue >= minIntervalMs) {
                lastFired.longValue = nowMs
                runCatching { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
            }
        }
    }
}

/**
 * 构建源自应用图标的弧边四角星芒 Path（在 drawWithCache 中一次性构建并缓存复用，零逐帧分配）。
 */
internal fun buildFourPointStarPath(
    center: Offset,
    radius: Float,
    innerRatio: Float = 0.24f
): Path = Path().apply {
    val r = radius
    val c = radius * innerRatio
    moveTo(center.x, center.y - r)
    quadraticTo(center.x + c, center.y - c, center.x + r, center.y)
    quadraticTo(center.x + c, center.y + c, center.x, center.y + r)
    quadraticTo(center.x - c, center.y + c, center.x - r, center.y)
    quadraticTo(center.x - c, center.y - c, center.x, center.y - r)
    close()
}

/**
 * 顶栏品牌微徽标：源自应用图标的四角星芒 + 微光星环。
 * 常态（busy == false）为静态高清矢量构图，零后台帧请求；
 * 仅在真实忙碌（busy == true）且系统开启动画时旋转指示。
 */
@Composable
internal fun AtlasBrandStarMark(
    busy: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp
) {
    val tokens = LocalAtlasTokens.current
    val colors = MaterialTheme.colorScheme
    val orbit = rememberActiveOrbitalPhase(active = busy, durationMillis = 1800, staticValue = 0f, label = "brand-star-orbit")
    Spacer(
        modifier
            .size(size)
            .then(if (busy) Modifier.progressSemantics() else Modifier)
            .drawWithCache {
                val r = this.size.minDimension / 2f
                val c = Offset(this.size.width / 2f, this.size.height / 2f)
                val glowBrush = Brush.radialGradient(
                    colors = listOf(
                        tokens.dawnGlow.copy(alpha = if (busy) 0.42f else 0.28f),
                        tokens.irisAccent.copy(alpha = 0.08f),
                        Color.Transparent
                    ),
                    center = c,
                    radius = r * 1.15f
                )
                val ringBrush = Brush.sweepGradient(
                    colors = listOf(
                        Color.Transparent,
                        tokens.irisAccent.copy(alpha = 0.65f),
                        tokens.dawnGlow.copy(alpha = 0.85f),
                        Color.Transparent
                    ),
                    center = c
                )
                val ringTopLeft = Offset(c.x - r * 0.88f, c.y - r * 0.88f)
                val ringSize = Size(r * 1.76f, r * 1.76f)
                val innerRingTopLeft = Offset(c.x - r * 0.68f, c.y - r * 0.68f)
                val innerRingSize = Size(r * 1.36f, r * 1.36f)
                val ringStroke = Stroke(width = 1.45.dp.toPx(), cap = StrokeCap.Round)
                val innerStroke = Stroke(width = 1.0.dp.toPx(), cap = StrokeCap.Round)
                val outerStar = buildFourPointStarPath(c, r * 0.56f, innerRatio = 0.21f)
                val innerStar = buildFourPointStarPath(c, r * 0.22f, innerRatio = 0.28f)
                val facetDiamond = Path().apply {
                    moveTo(c.x, c.y - r * 0.72f)
                    lineTo(c.x + r * 0.72f, c.y)
                    lineTo(c.x, c.y + r * 0.72f)
                    lineTo(c.x - r * 0.72f, c.y)
                    close()
                }
                val primaryColor = colors.primary
                val dawnColor = tokens.dawnGlow

                onDrawBehind {
                    drawCircle(brush = glowBrush, radius = r * 1.15f, center = c)
                    drawPath(facetDiamond, color = primaryColor.copy(alpha = 0.08f))
                    val angle = if (busy) orbit.value * 360f else -24f
                    rotate(angle, pivot = c) {
                        drawArc(
                            brush = ringBrush,
                            startAngle = 0f,
                            sweepAngle = if (busy) 275f else 210f,
                            useCenter = false,
                            topLeft = ringTopLeft,
                            size = ringSize,
                            style = ringStroke
                        )
                    }
                    if (busy) {
                        rotate(-angle * 1.35f + 45f, pivot = c) {
                            drawArc(
                                color = dawnColor.copy(alpha = 0.78f),
                                startAngle = 20f,
                                sweepAngle = 115f,
                                useCenter = false,
                                topLeft = innerRingTopLeft,
                                size = innerRingSize,
                                style = innerStroke
                            )
                        }
                    }
                    rotate(if (busy) orbit.value * 180f else 0f, pivot = c) {
                        drawPath(outerStar, color = primaryColor)
                        drawPath(innerStar, color = Color.White, alpha = 0.78f)
                    }
                }
            }
    )
}

/**
 * 晨曦星轨流光进度条：仅在真实加载/忙碌期间挂载，带标准不确定进度无障碍语义，
 * drawWithCache 预缓存流光画笔，逐帧零分配。
 */
@Composable
internal fun AtlasOrbitalProgressBar(
    modifier: Modifier = Modifier,
    height: Dp = 2.5.dp
) {
    val tokens = LocalAtlasTokens.current
    val colors = MaterialTheme.colorScheme
    val motionEnabled = rememberMotionEnabled()
    val phase = rememberActiveOrbitalPhase(active = true, durationMillis = 1450, staticValue = 0.35f, label = "orbital-progress")
    Spacer(
        modifier
            .fillMaxWidth()
            .height(height)
            .progressSemantics()
            .drawWithCache {
                val h = size.height
                val corner = CornerRadius(h / 2f, h / 2f)
                val trackColor = colors.primary.copy(alpha = 0.14f)
                val bandWidth = size.width * 0.44f
                val bandBrush = Brush.horizontalGradient(
                    colors = listOf(
                        Color.Transparent,
                        tokens.irisAccent.copy(alpha = 0.78f),
                        colors.primary,
                        tokens.dawnGlow,
                        Color.Transparent
                    ),
                    startX = 0f,
                    endX = bandWidth
                )
                val staticBrush = Brush.horizontalGradient(
                    colors = listOf(colors.primary.copy(alpha = 0.4f), colors.primary, tokens.dawnGlow.copy(alpha = 0.6f))
                )
                onDrawBehind {
                    drawRoundRect(color = trackColor, cornerRadius = corner)
                    if (!motionEnabled) {
                        drawRoundRect(brush = staticBrush, cornerRadius = corner)
                    } else {
                        val tx = -bandWidth + (size.width + bandWidth * 1.25f) * phase.value
                        translate(left = tx) {
                            drawRoundRect(
                                brush = bandBrush,
                                topLeft = Offset.Zero,
                                size = Size(bandWidth, h),
                                cornerRadius = corner
                            )
                        }
                    }
                }
            }
    )
}

/**
 * 思考中 / 处理中星轨微光球：仅在 busy == true 时挂载，附标准不确定进度语义与零逐帧分配缓存。
 */
@Composable
internal fun AtlasThinkingOrb(
    modifier: Modifier = Modifier,
    size: Dp = 20.dp
) {
    val tokens = LocalAtlasTokens.current
    val colors = MaterialTheme.colorScheme
    val orbit = rememberActiveOrbitalPhase(active = true, durationMillis = 1600, staticValue = 0.25f, label = "thinking-orb")
    Spacer(
        modifier
            .size(size)
            .progressSemantics()
            .drawWithCache {
                val c = Offset(this.size.width / 2f, this.size.height / 2f)
                val r = this.size.minDimension / 2f
                val haloColor = tokens.dawnGlow.copy(alpha = 0.24f)
                val arcBrush = Brush.sweepGradient(
                    listOf(Color.Transparent, colors.primary, tokens.dawnGlow),
                    center = c
                )
                val arcTopLeft = Offset(c.x - r * 0.82f, c.y - r * 0.82f)
                val arcSize = Size(r * 1.64f, r * 1.64f)
                val arcStroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                val starPath = buildFourPointStarPath(c, r * 0.45f, innerRatio = 0.24f)
                val starColor = colors.primary

                onDrawBehind {
                    val t = orbit.value
                    val pulse = 0.88f + 0.12f * sin(t * 2f * PI).toFloat()
                    drawCircle(color = haloColor, radius = r, center = c, alpha = pulse)
                    rotate(t * 360f, pivot = c) {
                        drawArc(
                            brush = arcBrush,
                            startAngle = 0f,
                            sweepAngle = 250f,
                            useCenter = false,
                            topLeft = arcTopLeft,
                            size = arcSize,
                            style = arcStroke
                        )
                    }
                    scale(pulse, pulse, pivot = c) {
                        drawPath(starPath, color = starColor)
                    }
                }
            }
    )
}

/**
 * 源自应用图标原图 `launcher-source.jpg` 的「晨曦双峰星轨」抽象徽章插画。
 * 全路径与渐变在 drawWithCache 中一次性缓存；静态构图，零空闲持续取帧。
 */
@Composable
internal fun AtlasDawnEmblem(
    modifier: Modifier = Modifier,
    size: Dp = 104.dp
) {
    val tokens = LocalAtlasTokens.current
    val colors = MaterialTheme.colorScheme

    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Spacer(
            Modifier
                .size(size)
                .drawWithCache {
                    val w = this.size.width
                    val h = this.size.height

                    val outerGlowCenter = Offset(w * 0.50f, h * 0.50f)
                    val outerGlowRadius = w * 0.52f
                    val outerGlowBrush = Brush.radialGradient(
                        colors = listOf(
                            tokens.irisAccent.copy(alpha = 0.20f),
                            tokens.dawnGlow.copy(alpha = 0.14f),
                            Color.Transparent
                        ),
                        center = outerGlowCenter,
                        radius = outerGlowRadius
                    )

                    val sunCenter = Offset(w * 0.46f, h * 0.43f)
                    val sunRadius = w * 0.28f
                    val sunBrush = Brush.linearGradient(
                        colors = listOf(
                            tokens.dawnGlow.copy(alpha = 0.90f),
                            tokens.dawnSoft.copy(alpha = 0.82f),
                            tokens.irisAccent.copy(alpha = 0.12f)
                        ),
                        start = Offset(sunCenter.x - sunRadius, sunCenter.y - sunRadius),
                        end = Offset(sunCenter.x + sunRadius, sunCenter.y + sunRadius)
                    )

                    val orbitPivot = Offset(w * 0.5f, h * 0.56f)
                    val orbitTopLeft = Offset(w * 0.08f, h * 0.42f)
                    val orbitSize = Size(w * 0.84f, h * 0.28f)
                    val backOrbitStroke = Stroke(width = 2.0.dp.toPx(), cap = StrokeCap.Round)
                    val frontOrbitStroke = Stroke(width = 2.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    val frontOrbitBrush = Brush.horizontalGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.28f),
                            Color.White.copy(alpha = 0.96f),
                            tokens.dawnSoft.copy(alpha = 0.86f)
                        )
                    )

                    val peakTop = Offset(w * 0.53f, h * 0.25f)
                    val leftFoot = Offset(w * 0.23f, h * 0.78f)
                    val rightFoot = Offset(w * 0.82f, h * 0.78f)
                    val innerTop = Offset(w * 0.53f, h * 0.46f)
                    val innerLeft = Offset(w * 0.37f, h * 0.78f)
                    val innerRight = Offset(w * 0.68f, h * 0.78f)

                    val leftFacet = Path().apply {
                        moveTo(peakTop.x, peakTop.y)
                        lineTo(leftFoot.x, leftFoot.y)
                        lineTo(innerLeft.x, innerLeft.y)
                        lineTo(innerTop.x, innerTop.y)
                        close()
                    }
                    val rightFacet = Path().apply {
                        moveTo(peakTop.x, peakTop.y)
                        lineTo(rightFoot.x, rightFoot.y)
                        lineTo(innerRight.x, innerRight.y)
                        lineTo(innerTop.x, innerTop.y)
                        close()
                    }
                    val leftBrush = Brush.linearGradient(
                        colors = listOf(tokens.irisDeep, colors.primary),
                        start = peakTop,
                        end = leftFoot
                    )
                    val rightBrush = Brush.linearGradient(
                        colors = listOf(tokens.irisAccent, tokens.irisAccent.copy(alpha = 0.64f)),
                        start = peakTop,
                        end = rightFoot
                    )

                    val mainStar = buildFourPointStarPath(Offset(w * 0.81f, h * 0.23f), w * 0.098f, innerRatio = 0.22f)
                    val subStar = buildFourPointStarPath(Offset(w * 0.21f, h * 0.36f), w * 0.050f, innerRatio = 0.25f)
                    val primaryColor = colors.primary
                    val dawnColor = tokens.dawnGlow
                    val theta = 0.65
                    val sparkCenter = Offset(
                        w * 0.50f + (w * 0.42f) * cos(theta).toFloat(),
                        h * 0.56f + (h * 0.14f) * sin(theta).toFloat()
                    )

                    onDrawBehind {
                        drawCircle(brush = outerGlowBrush, radius = outerGlowRadius, center = outerGlowCenter)
                        drawCircle(brush = sunBrush, radius = sunRadius, center = sunCenter)
                        rotate(-16f, pivot = orbitPivot) {
                            drawArc(
                                color = Color.White.copy(alpha = 0.52f),
                                startAngle = 195f,
                                sweepAngle = 155f,
                                useCenter = false,
                                topLeft = orbitTopLeft,
                                size = orbitSize,
                                style = backOrbitStroke
                            )
                        }
                        drawPath(path = leftFacet, brush = leftBrush)
                        drawPath(path = rightFacet, brush = rightBrush)
                        rotate(-16f, pivot = orbitPivot) {
                            drawArc(
                                brush = frontOrbitBrush,
                                startAngle = 8f,
                                sweepAngle = 175f,
                                useCenter = false,
                                topLeft = orbitTopLeft,
                                size = orbitSize,
                                style = frontOrbitStroke
                            )
                            drawCircle(color = dawnColor.copy(alpha = 0.42f), radius = 5.dp.toPx(), center = sparkCenter)
                            drawCircle(color = Color.White, radius = 2.2.dp.toPx(), center = sparkCenter)
                        }
                        drawPath(mainStar, color = primaryColor)
                        drawPath(subStar, color = dawnColor, alpha = 0.88f)
                    }
                }
        )
    }
}

/**
 * 源自应用图标中发卡元素的「双杠微光标记」，drawWithCache 缓存画笔，零重绘分配。
 */
@Composable
internal fun AtlasDualPillAccent(
    modifier: Modifier = Modifier,
    height: Dp = 16.dp
) {
    val tokens = LocalAtlasTokens.current
    val colors = MaterialTheme.colorScheme
    Spacer(
        modifier
            .size(width = 7.dp, height = height)
            .drawWithCache {
                val barWidth = 2.6.dp.toPx()
                val radius = CornerRadius(barWidth / 2f, barWidth / 2f)
                val leftBrush = Brush.verticalGradient(listOf(colors.primary, tokens.irisAccent))
                val rightBrush = Brush.verticalGradient(listOf(tokens.dawnGlow, tokens.irisAccent.copy(alpha = 0.65f)))
                val rightTopLeft = Offset(barWidth + 1.8.dp.toPx(), size.height * 0.18f)
                val rightSize = Size(barWidth * 0.85f, size.height * 0.64f)
                onDrawBehind {
                    drawRoundRect(brush = leftBrush, topLeft = Offset.Zero, size = Size(barWidth, size.height), cornerRadius = radius)
                    drawRoundRect(brush = rightBrush, topLeft = rightTopLeft, size = rightSize, cornerRadius = radius)
                }
            }
    )
}
