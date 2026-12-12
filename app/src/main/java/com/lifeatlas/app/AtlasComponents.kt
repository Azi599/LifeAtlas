package com.lifeatlas.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val AtlasPageWidth = 680.dp
internal val AtlasPageInset = 18.dp

internal enum class AtlasSymbol {
    Entry, Plan, History, Analysis, Bars, Heatmap, Person, Back, Next, Down, More, Photo, Camera, File, Plus, Close,
    Send, Stop, Check, Pencil, Delete, Undo, Redo, Calendar, Filter, Folder, Appearance, Ai, Data, Package, Update, Help, Pie,
    Snapshot, Change, Income, Expense, Duration, Workflow, Search, Star, Pin, Fullscreen, Swap, Copy, Refresh
}

private val glyphStroke = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val heatmapAlphas = floatArrayOf(.38f, .7f, 1f)
private val cachedStarGlyphPath by lazy { buildFourPointStarPath(Offset(12f, 12f), 8.6f, innerRatio = 0.25f) }
private val cachedAiGlyphPath by lazy {
    Path().apply {
        moveTo(12f, 3f)
        quadraticTo(14.1f, 9.9f, 21f, 12f)
        quadraticTo(14.1f, 14.1f, 12f, 21f)
        quadraticTo(9.9f, 14.1f, 3f, 12f)
        quadraticTo(9.9f, 9.9f, 12f, 3f)
        close()
    }
}
private val cachedAnalysisAreaPath by lazy {
    Path().apply {
        moveTo(6f, 19f); lineTo(8f, 15f); lineTo(12f, 10f); lineTo(15f, 12f)
        lineTo(20f, 6f); lineTo(20f, 19f); close()
    }
}
private val cachedPersonShouldersPath by lazy {
    Path().apply { moveTo(5f, 20f); cubicTo(5f, 12f, 19f, 12f, 19f, 20f) }
}
private val cachedPersonFilledPath by lazy {
    Path().apply { addPath(cachedPersonShouldersPath); close() }
}
private val cachedHelpQuestionPath by lazy {
    Path().apply {
        moveTo(9f, 9f); cubicTo(9f, 5f, 16f, 6f, 15f, 10f); cubicTo(14f, 12f, 12f, 11f, 12f, 14f)
    }
}
private val cachedUndoArcPath by lazy {
    Path().apply {
        moveTo(4f, 11f); lineTo(14f, 11f)
        cubicTo(18.5f, 11f, 20f, 14f, 20f, 16.5f)
        cubicTo(20f, 19f, 17.5f, 20f, 14f, 20f)
        lineTo(10f, 20f)
    }
}
private val cachedRedoArcPath by lazy {
    Path().apply {
        moveTo(20f, 11f); lineTo(10f, 11f)
        cubicTo(5.5f, 11f, 4f, 14f, 4f, 16.5f)
        cubicTo(4f, 19f, 6.5f, 20f, 10f, 20f)
        lineTo(14f, 20f)
    }
}
private val cachedCopyBackPath by lazy {
    Path().apply {
        moveTo(6f, 15f); lineTo(5f, 15f)
        cubicTo(4f, 15f, 4f, 14f, 4f, 13f)
        lineTo(4f, 6f)
        cubicTo(4f, 4.5f, 4.5f, 4f, 6f, 4f)
        lineTo(13f, 4f)
        cubicTo(14f, 4f, 15f, 4.5f, 15f, 6f)
    }
}
private val glyphPolylineCache = java.util.concurrent.ConcurrentHashMap<String, Path>()
private fun cachedPolyline(key: String, vararg points: Pair<Int, Int>): Path =
    glyphPolylineCache.getOrPut(key) {
        Path().apply {
            points.forEachIndexed { index, (x, y) ->
                if (index == 0) moveTo(x.toFloat(), y.toFloat()) else lineTo(x.toFloat(), y.toFloat())
            }
        }
    }

@Composable
internal fun AtlasGlyph(
    symbol: AtlasSymbol,
    tint: Color = LocalContentColor.current,
    size: Dp = 22.dp,
    contentDescription: String? = null,
    accentFill: Boolean = false
) {
    val fillTint = tint.copy(alpha = 0.16f)
    Canvas(
        Modifier.size(size).then(
            if (contentDescription.isNullOrBlank()) Modifier
            else Modifier.semantics { this.contentDescription = contentDescription }
        )
    ) {
        scale(this.size.width / 24f, this.size.height / 24f, Offset.Zero) {
            val stroke = glyphStroke

            fun lines(tag: String, vararg points: Pair<Int, Int>) {
                drawPath(cachedPolyline(tag, *points), tint, style = stroke)
            }

            fun frame(x: Int, y: Int, width: Int, height: Int, corner: Float = 3.5f) {
                if (accentFill) {
                    drawRoundRect(
                        fillTint,
                        Offset(x.toFloat(), y.toFloat()),
                        Size(width.toFloat(), height.toFloat()),
                        CornerRadius(corner)
                    )
                }
                drawRoundRect(
                    tint,
                    Offset(x.toFloat(), y.toFloat()),
                    Size(width.toFloat(), height.toFloat()),
                    CornerRadius(corner),
                    style = stroke
                )
            }

            when (symbol) {
                AtlasSymbol.Entry -> {
                    frame(4, 4, 16, 16, corner = 4f)
                    lines("e1", 8 to 9, 16 to 9)
                    lines("e2", 8 to 13, 14 to 13)
                }
                AtlasSymbol.Plan -> {
                    frame(4, 4, 16, 16, corner = 4.5f)
                    lines("pl1", 8 to 12, 11 to 15, 16 to 9)
                    if (accentFill) drawCircle(tint, 1.3f, Offset(17.5f, 6.5f))
                }
                AtlasSymbol.History -> {
                    if (accentFill) drawCircle(fillTint, 8.5f, Offset(12f, 12f))
                    drawCircle(tint, 8.5f, Offset(12f, 12f), style = stroke)
                    lines("h1", 12 to 7, 12 to 12, 16 to 14)
                }
                AtlasSymbol.Analysis -> {
                    if (accentFill) drawPath(cachedAnalysisAreaPath, fillTint)
                    lines("a1", 4 to 5, 4 to 19, 20 to 19)
                    lines("a2", 8 to 15, 12 to 10, 15 to 12, 20 to 6)
                    if (accentFill) drawCircle(tint, 1.5f, Offset(20f, 6f))
                }
                AtlasSymbol.Bars -> {
                    lines("b1", 4 to 5, 4 to 19, 21 to 19)
                    lines("b2", 8 to 15, 8 to 12)
                    lines("b3", 13 to 15, 13 to 6)
                    lines("b4", 18 to 15, 18 to 9)
                }
                AtlasSymbol.Heatmap -> {
                    for (row in 0..2) for (column in 0..2) {
                        drawRoundRect(
                            tint.copy(alpha = heatmapAlphas[(row + 2 * column) % 3]),
                            Offset(4.5f + 5.5f * column, 4.5f + 5.5f * row),
                            Size(4f, 4f),
                            CornerRadius(1.2f)
                        )
                    }
                }
                AtlasSymbol.Person -> {
                    if (accentFill) drawCircle(fillTint, 3.6f, Offset(12f, 8f))
                    drawCircle(tint, 3.5f, Offset(12f, 8f), style = stroke)
                    if (accentFill) drawPath(cachedPersonFilledPath, fillTint)
                    drawPath(cachedPersonShouldersPath, tint, style = stroke)
                }
                AtlasSymbol.Back -> lines("bk", 14 to 6, 8 to 12, 14 to 18)
                AtlasSymbol.Next -> lines("nx", 9 to 6, 15 to 12, 9 to 18)
                AtlasSymbol.Down -> lines("dn", 6 to 9, 12 to 15, 18 to 9)
                AtlasSymbol.More -> {
                    drawCircle(tint, 1.45f, Offset(5f, 12f))
                    drawCircle(tint, 1.45f, Offset(12f, 12f))
                    drawCircle(tint, 1.45f, Offset(19f, 12f))
                }
                AtlasSymbol.Photo -> {
                    frame(3, 4, 18, 16)
                    drawCircle(tint, 1.6f, Offset(9f, 9f))
                    lines("ph", 4 to 17, 8 to 13, 12 to 16, 17 to 10, 21 to 14)
                }
                AtlasSymbol.Camera -> {
                    lines("cm", 3 to 18, 3 to 8, 7 to 8, 9 to 5, 15 to 5, 17 to 8, 21 to 8, 21 to 18, 3 to 18)
                    drawCircle(tint, 3.3f, Offset(12f, 13f), style = stroke)
                }
                AtlasSymbol.File -> {
                    lines("fl1", 6 to 3, 14 to 3, 18 to 7, 18 to 21, 6 to 21, 6 to 3)
                    lines("fl2", 14 to 3, 14 to 7, 18 to 7)
                    lines("fl3", 9 to 12, 15 to 12)
                    lines("fl4", 9 to 16, 13 to 16)
                }
                AtlasSymbol.Plus -> {
                    lines("p1", 6 to 12, 18 to 12)
                    lines("p2", 12 to 6, 12 to 18)
                }
                AtlasSymbol.Close -> {
                    lines("c1", 6 to 6, 18 to 18)
                    lines("c2", 18 to 6, 6 to 18)
                }
                AtlasSymbol.Send -> {
                    lines("s1", 6 to 11, 12 to 5, 18 to 11)
                    lines("s2", 12 to 5, 12 to 19)
                }
                AtlasSymbol.Stop -> drawRoundRect(tint, Offset(7f, 7f), Size(10f, 10f), CornerRadius(2.4f))
                AtlasSymbol.Check -> lines("ck", 5 to 12, 10 to 17, 19 to 7)
                AtlasSymbol.Pencil -> {
                    lines("pn1", 4 to 19, 5 to 14, 16 to 3, 21 to 8, 10 to 19, 4 to 19)
                    lines("pn2", 13 to 6, 18 to 11)
                }
                AtlasSymbol.Calendar -> {
                    frame(4, 5, 16, 15)
                    lines("ca1", 8 to 3, 8 to 7)
                    lines("ca2", 16 to 3, 16 to 7)
                    lines("ca3", 4 to 10, 20 to 10)
                    drawCircle(tint, 1.3f, Offset(9f, 15f))
                }
                AtlasSymbol.Filter -> {
                    lines("ft1", 4 to 6, 20 to 6)
                    lines("ft2", 7 to 12, 17 to 12)
                    lines("ft3", 10 to 18, 14 to 18)
                }
                AtlasSymbol.Folder -> lines("fd", 3 to 19, 3 to 6, 9 to 6, 11 to 8, 21 to 8, 21 to 19, 3 to 19)
                AtlasSymbol.Appearance -> {
                    drawCircle(tint, 8f, Offset(12f, 12f), style = stroke)
                    drawArc(tint, -90f, 180f, true, Offset(4f, 4f), Size(16f, 16f))
                }
                AtlasSymbol.Ai -> {
                    if (accentFill) drawPath(cachedAiGlyphPath, fillTint)
                    drawPath(cachedAiGlyphPath, tint, style = stroke)
                }
                AtlasSymbol.Data -> {
                    frame(5, 4, 14, 16, 2.5f)
                    lines("dt1", 5 to 9, 19 to 9)
                    lines("dt2", 5 to 15, 19 to 15)
                    drawCircle(tint, 0.95f, Offset(8f, 6.5f))
                    drawCircle(tint, 0.95f, Offset(8f, 12f))
                    drawCircle(tint, 0.95f, Offset(8f, 17.5f))
                }
                AtlasSymbol.Package -> {
                    lines("pk1", 4 to 7, 12 to 3, 20 to 7, 20 to 17, 12 to 21, 4 to 17, 4 to 7)
                    lines("pk2", 4 to 7, 12 to 11, 20 to 7)
                    lines("pk3", 12 to 11, 12 to 21)
                }
                AtlasSymbol.Update -> {
                    lines("up1", 12 to 4, 12 to 15)
                    lines("up2", 8 to 11, 12 to 15, 16 to 11)
                    lines("up3", 4 to 16, 4 to 20, 20 to 20, 20 to 16)
                }
                AtlasSymbol.Help -> {
                    drawCircle(tint, 8.5f, Offset(12f, 12f), style = stroke)
                    drawPath(cachedHelpQuestionPath, tint, style = stroke)
                    drawCircle(tint, 1f, Offset(12f, 17f))
                }
                AtlasSymbol.Pie -> {
                    if (accentFill) drawCircle(fillTint, 8.5f, Offset(12f, 12f))
                    drawCircle(tint, 8.5f, Offset(12f, 12f), style = stroke)
                    lines("pi1", 12 to 12, 12 to 4)
                    lines("pi2", 12 to 12, 19 to 16)
                }
                AtlasSymbol.Delete -> {
                    lines("dl1", 4 to 7, 20 to 7)
                    lines("dl2", 9 to 7, 9 to 4, 15 to 4, 15 to 7)
                    lines("dl3", 6 to 7, 7 to 20, 17 to 20, 18 to 7)
                    lines("dl4", 10 to 11, 10 to 16)
                    lines("dl5", 14 to 11, 14 to 16)
                }
                AtlasSymbol.Undo -> {
                    lines("un", 9 to 7, 4 to 11, 9 to 15)
                    drawPath(cachedUndoArcPath, tint, style = stroke)
                }
                AtlasSymbol.Redo -> {
                    lines("rd", 15 to 7, 20 to 11, 15 to 15)
                    drawPath(cachedRedoArcPath, tint, style = stroke)
                }
                AtlasSymbol.Snapshot -> {
                    drawCircle(tint, 8f, Offset(12f, 12f), style = stroke)
                    drawCircle(tint, 2.2f, Offset(12f, 12f))
                    lines("sn1", 12 to 2, 12 to 5)
                    lines("sn2", 12 to 19, 12 to 22)
                    lines("sn3", 2 to 12, 5 to 12)
                    lines("sn4", 19 to 12, 22 to 12)
                }
                AtlasSymbol.Change -> {
                    lines("ch1", 8 to 19, 8 to 5)
                    lines("ch2", 5 to 8, 8 to 5, 11 to 8)
                    lines("ch3", 16 to 5, 16 to 19)
                    lines("ch4", 13 to 16, 16 to 19, 19 to 16)
                }
                AtlasSymbol.Income -> {
                    if (accentFill) drawCircle(fillTint, 8.2f, Offset(12f, 12f))
                    lines("inc1", 17 to 7, 7 to 17)
                    lines("inc2", 7 to 10, 7 to 17, 14 to 17)
                }
                AtlasSymbol.Expense -> {
                    if (accentFill) drawCircle(fillTint, 8.2f, Offset(12f, 12f))
                    lines("exp1", 7 to 17, 17 to 7)
                    lines("exp2", 10 to 7, 17 to 7, 17 to 14)
                }
                AtlasSymbol.Duration -> {
                    lines("du1", 6 to 4, 18 to 4)
                    lines("du2", 6 to 20, 18 to 20)
                    lines("du3", 7 to 4, 7 to 8, 12 to 12, 7 to 16, 7 to 20)
                    lines("du4", 17 to 4, 17 to 8, 12 to 12, 17 to 16, 17 to 20)
                }
                AtlasSymbol.Workflow -> {
                    drawCircle(tint, 2.5f, Offset(6f, 7f), style = stroke)
                    drawCircle(tint, 2.5f, Offset(18f, 17f), style = stroke)
                    lines("wf", 8 to 7, 14 to 7, 14 to 17, 15 to 17)
                }
                AtlasSymbol.Search -> {
                    if (accentFill) drawCircle(fillTint, 6.2f, Offset(10.5f, 10.5f))
                    drawCircle(tint, 6.2f, Offset(10.5f, 10.5f), style = stroke)
                    lines("sr", 15 to 15, 20 to 20)
                }
                AtlasSymbol.Star -> {
                    if (accentFill) drawPath(cachedStarGlyphPath, tint)
                    else drawPath(cachedStarGlyphPath, tint, style = stroke)
                }
                AtlasSymbol.Pin -> {
                    if (accentFill) drawCircle(fillTint, 4.2f, Offset(12f, 8.5f))
                    lines("pi_1", 8 to 5, 16 to 5)
                    lines("pi_2", 9 to 5, 8 to 12, 16 to 12, 15 to 5)
                    lines("pi_3", 12 to 12, 12 to 20)
                }
                AtlasSymbol.Fullscreen -> {
                    lines("fs1", 4 to 9, 4 to 4, 9 to 4)
                    lines("fs2", 15 to 4, 20 to 4, 20 to 9)
                    lines("fs3", 20 to 15, 20 to 20, 15 to 20)
                    lines("fs4", 9 to 20, 4 to 20, 4 to 15)
                }
                AtlasSymbol.Swap -> {
                    lines("sw1", 5 to 8, 19 to 8)
                    lines("sw2", 15 to 4, 19 to 8, 15 to 12)
                    lines("sw3", 19 to 16, 5 to 16)
                    lines("sw4", 9 to 12, 5 to 16, 9 to 20)
                }
                AtlasSymbol.Copy -> {
                    frame(9, 9, 11, 11, corner = 2.5f)
                    drawPath(cachedCopyBackPath, tint, style = stroke)
                }
                AtlasSymbol.Refresh -> {
                    drawArc(
                        tint,
                        startAngle = -50f,
                        sweepAngle = 285f,
                        useCenter = false,
                        topLeft = Offset(4.5f, 4.5f),
                        size = Size(15f, 15f),
                        style = stroke
                    )
                    lines("rf", 16 to 4, 19 to 7, 15 to 9)
                }
            }
        }
    }
}

/**
 * 统一的柔光圆角图标徽章：用于列表、设置项、概览摘要行与卡片头部，赋予柔和的彩色层次。
 */
@Composable
internal fun AtlasIconBadge(
    symbol: AtlasSymbol,
    tint: Color = MaterialTheme.colorScheme.primary,
    containerColor: Color = tint.copy(alpha = 0.12f),
    size: Dp = 36.dp,
    iconSize: Dp = 18.dp,
    contentDescription: String? = null
) {
    Box(
        Modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.34f))
            .background(containerColor),
        contentAlignment = Alignment.Center
    ) {
        AtlasGlyph(symbol, tint, size = iconSize, contentDescription = contentDescription, accentFill = true)
    }
}

internal enum class RecordFlowDirection {
    INCOME, EXPENSE, TRANSFER, BALANCE, NEUTRAL
}

internal fun resolveRecordFlowDirection(
    row: org.json.JSONObject,
    configOverride: org.json.JSONObject? = null
): RecordFlowDirection {
    val config = configOverride ?: runCatching {
        org.json.JSONObject(row.s("metric_config", row.s("config", "{}")))
    }.getOrDefault(org.json.JSONObject())
    val fields = row.optJSONObject("fields") ?: runCatching {
        org.json.JSONObject(row.s("fields_json", "{}"))
    }.getOrDefault(org.json.JSONObject())
    val role = config.s("role").trim().lowercase()
    val flow = fields.s("flow").trim().lowercase()
    val unit = row.s("unit").ifBlank { config.s("unit") }
    val numeric = row.s("value").toBigDecimalOrNull() ?: row.s("raw_value").toBigDecimalOrNull()

    return when {
        flow == "transfer" -> RecordFlowDirection.TRANSFER
        role == "balance" -> RecordFlowDirection.BALANCE
        flow in setOf("income", "refund") || role == "income" -> RecordFlowDirection.INCOME
        flow == "expense" || role == "expense" -> RecordFlowDirection.EXPENSE
        role == "accountchange" || (config.s("kind") == "CHANGE" && Units.currency(unit) == "CNY") -> {
            when {
                numeric == null -> RecordFlowDirection.NEUTRAL
                numeric.signum() > 0 -> RecordFlowDirection.INCOME
                numeric.signum() < 0 -> RecordFlowDirection.EXPENSE
                else -> RecordFlowDirection.NEUTRAL
            }
        }
        else -> RecordFlowDirection.NEUTRAL
    }
}

internal fun semanticFlowColor(
    direction: RecordFlowDirection,
    tokens: AtlasTokens,
    colors: ColorScheme
): Color = when (direction) {
    RecordFlowDirection.INCOME -> if (tokens.dark) Color(0xFF5CE0A4) else Color(0xFF1B8A5A)
    RecordFlowDirection.EXPENSE -> if (tokens.dark) Color(0xFFFF869A) else Color(0xFFC8465E)
    RecordFlowDirection.TRANSFER -> tokens.chartPalette.getOrElse(2) { colors.tertiary }
    RecordFlowDirection.BALANCE -> colors.primary
    RecordFlowDirection.NEUTRAL -> colors.primary
}

internal data class SemanticVisual(
    val symbol: AtlasSymbol?,
    val categoryLabel: String,
    val contentDescription: String
)

internal fun resolveMetricSemanticVisual(config: org.json.JSONObject, latestOnly: Boolean = false): SemanticVisual {
    val kind = config.s("kind").trim()
    val role = config.s("role").trim().lowercase()
    val unit = config.s("unit").trim()
    return when {
        role == "income" -> SemanticVisual(AtlasSymbol.Income, "收入", "收入记录")
        role == "expense" -> SemanticVisual(AtlasSymbol.Expense, "支出", "支出记录")
        role == "balance" -> {
            val label = if (latestOnly) "当前余额" else "余额快照"
            SemanticVisual(AtlasSymbol.Snapshot, label, "$label · 账户余额实测")
        }
        role == "sleep" || kind == "ALLOCATION" || Units.isTime(unit) -> {
            SemanticVisual(AtlasSymbol.Duration, "时长", "时长 · 时段或累计用时")
        }
        kind == "SNAPSHOT" -> {
            val label = if (latestOnly) "最新值" else "实测"
            SemanticVisual(AtlasSymbol.Snapshot, label, "$label · 状态或测量记录")
        }
        role == "accountchange" || kind == "CHANGE" -> {
            SemanticVisual(AtlasSymbol.Change, "记录", "增减或收支记录")
        }
        else -> SemanticVisual(null, "指标", "")
    }
}

internal fun resolveObjectSemanticVisual(obj: org.json.JSONObject): SemanticVisual {
    val type = obj.s("type").trim()
    val config = runCatching { org.json.JSONObject(obj.s("config", "{}")) }.getOrDefault(org.json.JSONObject())
    return when (type) {
        "METRIC" -> resolveMetricSemanticVisual(config)
        "VIEW" -> {
            val comp = config.s("component")
            val chartStyle = when (comp) {
                "chart" -> config.s("chart", "line")
                "schema" -> config.optJSONArray("components")?.objects()
                    ?.firstOrNull { it.s("component") == "chart" }?.s("chart", "bar").orEmpty()
                else -> ""
            }
            val sym = when {
                chartStyle == "list" -> AtlasSymbol.Entry
                chartStyle.isNotBlank() -> chartStyleSymbol(chartStyle)
                comp == "report" -> AtlasSymbol.Data
                else -> AtlasSymbol.Analysis
            }
            SemanticVisual(sym, "视图", "视图 · 图表或页面")
        }
        "DASHBOARD" -> SemanticVisual(AtlasSymbol.Bars, "看板", "看板")
        "WORKSPACE", "FOLDER", "PROJECT" -> SemanticVisual(AtlasSymbol.Folder, typeName(type), typeName(type))
        "WORKFLOW" -> SemanticVisual(AtlasSymbol.Workflow, "工作流", "工作流")
        else -> SemanticVisual(null, typeName(type), "")
    }
}

internal fun resolveRecordRowSemanticVisual(row: org.json.JSONObject, grouped: Boolean = false): SemanticVisual {
    val isNote = row.optInt("is_note") == 1 || (row.s("source") == "text" && !row.has("metric_id"))
    if (isNote) {
        return SemanticVisual(AtlasSymbol.Entry, "笔记", "笔记 · 文字记录")
    }
    if (grouped) {
        val hasNoteText = row.s("event_source") == "text" && row.s("note").isNotBlank()
        return if (hasNoteText) {
            SemanticVisual(AtlasSymbol.Entry, "事件笔记", "事件笔记 · 含关联记录")
        } else {
            SemanticVisual(null, "组合记录", "")
        }
    }
    val config = runCatching { org.json.JSONObject(row.s("metric_config", row.s("config", "{}"))) }.getOrDefault(org.json.JSONObject())
    val direction = resolveRecordFlowDirection(row, config)
    when (direction) {
        RecordFlowDirection.INCOME -> return SemanticVisual(AtlasSymbol.Income, "收入", "收入记录")
        RecordFlowDirection.EXPENSE -> return SemanticVisual(AtlasSymbol.Expense, "支出", "支出记录")
        RecordFlowDirection.TRANSFER -> return SemanticVisual(AtlasSymbol.Swap, "转账", "账户转账")
        RecordFlowDirection.BALANCE -> return SemanticVisual(AtlasSymbol.Snapshot, "余额快照", "账户余额实测")
        RecordFlowDirection.NEUTRAL -> Unit
    }
    val rawKind = row.s("kind").ifBlank { config.s("kind") }
    val rawUnit = row.s("unit").ifBlank { config.s("unit") }
    val effectiveConfig = config.copyJson().apply {
        if (s("kind").isBlank() && rawKind.isNotBlank()) put("kind", rawKind)
        if (s("unit").isBlank() && rawUnit.isNotBlank()) put("unit", rawUnit)
    }
    return resolveMetricSemanticVisual(effectiveConfig)
}

@Composable
internal fun AtlasIconButton(
    symbol: AtlasSymbol, label: String, onClick: () -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true
) {
    val interactionSource = remember { MutableInteractionSource() }
    IconButton(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = modifier
            .size(48.dp)
            .atlasPressScale(interactionSource, pressedScale = 0.88f)
            .semantics { contentDescription = label },
        colors = IconButtonDefaults.iconButtonColors(
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
        )
    ) { AtlasGlyph(symbol) }
}

@Composable
internal fun AtlasPageBar(
    title: String, busy: Boolean, compact: Boolean,
    onBack: (() -> Unit)? = null,
    backDescription: String = "返回",
    actions: @Composable RowScope.() -> Unit = {}
) {
    val isBrandHome = title == "Life Atlas" && onBack == null
    Column(
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
    ) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Row(
                Modifier
                    .widthIn(max = AtlasPageWidth)
                    .fillMaxWidth()
                    .padding(horizontal = AtlasPageInset)
                    .heightIn(min = if (compact) 50.dp else 62.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onBack != null) {
                    AtlasIconButton(AtlasSymbol.Back, backDescription, onBack)
                } else if (isBrandHome) {
                    AtlasBrandStarMark(busy = busy, size = 26.dp)
                }
                AnimatedContent(
                    targetState = title,
                    modifier = Modifier.weight(1f),
                    transitionSpec = {
                        (fadeIn(tween(200)) + slideInVertically(tween(220)) { it / 5 }) togetherWith fadeOut(tween(110))
                    },
                    label = "page-bar-title"
                ) { currentTitle ->
                    Text(
                        currentTitle,
                        Modifier.semantics { heading() },
                        style = if (onBack == null) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                actions()
            }
        }
        if (busy) AtlasOrbitalProgressBar(height = 2.5.dp)
        else Spacer(Modifier.height(2.5.dp))
    }
}

private data class AtlasDestination(val id: String, val title: String, val symbol: AtlasSymbol)

private val destinations = listOf(
    AtlasDestination("workspace", "输入", AtlasSymbol.Entry),
    AtlasDestination("plans", "计划", AtlasSymbol.Plan),
    AtlasDestination("history", "时间轴", AtlasSymbol.History),
    AtlasDestination("analytics", "分析", AtlasSymbol.Analysis),
    AtlasDestination("settings", "我的", AtlasSymbol.Person)
)

internal fun atlasDestinationTitle(id: String) = destinations.firstOrNull { it.id == id }?.title.orEmpty()

@Composable
internal fun AtlasNavigation(current: String, onSelect: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val haptics = rememberAtlasHaptics()
    val selectedIndex = destinations.indexOfFirst { it.id == current }.coerceAtLeast(0)
    val navBg = if (tokens.auroraAtmosphere) {
        colors.surface.copy(alpha = if (tokens.dark) 0.94f else 0.96f)
    } else colors.surface

    Column(Modifier.fillMaxWidth().background(navBg).testTag("atlas-navigation")) {
        // 顶缘晨曦微光高光线
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            colors.outlineVariant.copy(alpha = 0.45f),
                            tokens.irisAccent.copy(alpha = 0.35f),
                            tokens.dawnGlow.copy(alpha = 0.42f),
                            colors.outlineVariant.copy(alpha = 0.45f)
                        )
                    )
                )
        )
        Box(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
            contentAlignment = Alignment.Center
        ) {
            BoxWithConstraints(
                Modifier
                    .widthIn(max = AtlasPageWidth)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                val slotWidth = maxWidth / destinations.size
                val pillWidth = 54.dp.coerceAtMost(slotWidth - 6.dp)
                val indicatorOffset by animateDpAsState(
                    targetValue = slotWidth * selectedIndex + (slotWidth - pillWidth) / 2,
                    animationSpec = AtlasSprings.ConstructivistDp,
                    label = "nav-pill-offset"
                )
                val pillBrush = remember(colors.primaryContainer, tokens.dawnGlow, tokens.dark) {
                    Brush.linearGradient(
                        listOf(
                            colors.primaryContainer,
                            colors.primaryContainer.copy(alpha = 0.88f),
                            tokens.dawnGlow.copy(alpha = if (tokens.dark) 0.26f else 0.30f)
                        )
                    )
                }
                // 构成主义斜切棱光游标 + 底部双杠星轨标线（graphicsLayer 纯 GPU 平移，切换零 Relayout）
                Box(
                    Modifier
                        .graphicsLayer {
                            translationX = indicatorOffset.toPx()
                            translationY = 4.dp.toPx()
                        }
                        .width(pillWidth)
                        .height(30.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(pillBrush)
                        .drawWithCache {
                            val w = size.width
                            val h = size.height
                            val facet = Path().apply {
                                moveTo(w * 0.64f, 0f)
                                lineTo(w, 0f)
                                lineTo(w, h)
                                lineTo(w * 0.48f, h)
                                close()
                            }
                            val facetColor = colors.primary.copy(alpha = if (tokens.dark) 0.16f else 0.10f)
                            val barY = h - 2.2.dp.toPx()
                            val primaryBar = colors.primary
                            val dawnBar = tokens.dawnGlow
                            onDrawBehind {
                                drawPath(facet, facetColor)
                                drawLine(
                                    primaryBar,
                                    Offset(w * 0.24f, barY),
                                    Offset(w * 0.64f, barY),
                                    strokeWidth = 2.dp.toPx(),
                                    cap = StrokeCap.Round
                                )
                                drawLine(
                                    dawnBar,
                                    Offset(w * 0.69f, barY),
                                    Offset(w * 0.78f, barY),
                                    strokeWidth = 2.dp.toPx(),
                                    cap = StrokeCap.Round
                                )
                            }
                        }
                        .border(
                            width = 0.9.dp,
                            color = colors.primary.copy(alpha = if (tokens.dark) 0.32f else 0.20f),
                            shape = RoundedCornerShape(14.dp)
                        )
                )

                Row(Modifier.fillMaxWidth().selectableGroup()) {
                    destinations.forEach { destination ->
                        val selected = current == destination.id
                        val interactionSource = remember { MutableInteractionSource() }
                        val ink by animateColorAsState(
                            if (selected) colors.primary else colors.onSurfaceVariant,
                            tween(180),
                            label = "nav-ink-${destination.id}"
                        )
                        val iconScale by animateFloatAsState(
                            targetValue = if (selected) 1.09f else 1f,
                            animationSpec = AtlasSprings.BouncyFloat,
                            label = "nav-scale-${destination.id}"
                        )
                        Column(
                            Modifier
                                .weight(1f)
                                .heightIn(min = 56.dp)
                                .clip(MaterialTheme.shapes.small)
                                .testTag("tab-${destination.id}")
                                .atlasPressScale(interactionSource, pressedScale = 0.93f)
                                .selectable(
                                    selected = selected,
                                    interactionSource = interactionSource,
                                    indication = LocalIndication.current,
                                    role = Role.Tab,
                                    onClick = {
                                        if (!selected) haptics()
                                        onSelect(destination.id)
                                    }
                                )
                                .padding(horizontal = 2.dp, vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Box(
                                Modifier
                                    .width(54.dp)
                                    .height(30.dp)
                                    .graphicsLayer {
                                        scaleX = iconScale
                                        scaleY = iconScale
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                AtlasGlyph(destination.symbol, ink, size = 20.dp, accentFill = selected)
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                destination.title,
                                color = ink,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                ),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AtlasEmptyState(
    title: String, description: String, symbol: AtlasSymbol,
    modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    OutlinedCard(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth()) {
            Spacer(
                Modifier
                    .matchParentSize()
                    .drawWithCache {
                        val glowCenter = Offset(size.width * 0.90f, size.height * 0.18f)
                        val glowRadius = size.width * 0.36f
                        val glowBrush = Brush.radialGradient(
                            listOf(tokens.dawnGlow.copy(alpha = 0.14f), Color.Transparent),
                            center = glowCenter,
                            radius = glowRadius
                        )
                        val starPath = buildFourPointStarPath(
                            center = Offset(size.width - 24.dp.toPx(), 24.dp.toPx()),
                            radius = 6.5.dp.toPx()
                        )
                        val primaryColor = colors.primary
                        onDrawBehind {
                            drawCircle(brush = glowBrush, radius = glowRadius, center = glowCenter)
                            drawPath(starPath, color = primaryColor, alpha = 0.18f)
                        }
                    }
            )
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AtlasIconBadge(
                    symbol = symbol,
                    tint = colors.primary,
                    containerColor = colors.primaryContainer,
                    size = 42.dp,
                    iconSize = 21.dp
                )
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (description.isNotBlank()) {
                    Text(description, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                action?.invoke()
            }
        }
    }
}

@Composable
internal fun AtlasSectionTitle(title: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.semantics { heading() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AtlasDualPillAccent(height = 15.dp)
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
internal fun AtlasPeriodTabs(
    options: List<String>, selected: String, onSelect: (String) -> Unit,
    modifier: Modifier = Modifier, symbols: Map<String, AtlasSymbol> = emptyMap()
) {
    if (options.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val haptics = rememberAtlasHaptics()
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(colors.surfaceContainerLow)
            .border(0.8.dp, colors.outlineVariant.copy(alpha = 0.7f), MaterialTheme.shapes.medium)
            .padding(4.dp)
            .selectableGroup()
    ) {
        val gap = 4.dp
        val width = (maxWidth - gap * (options.size - 1)) / options.size
        val index = options.indexOf(selected)
        val offset by animateDpAsState(
            targetValue = (width + gap) * index.coerceAtLeast(0),
            animationSpec = AtlasSprings.SnappyDp,
            label = "period-position"
        )
        val borderBrush = remember(colors.primary, tokens.dawnGlow) {
            Brush.horizontalGradient(
                listOf(
                    colors.primary.copy(alpha = 0.26f),
                    tokens.dawnGlow.copy(alpha = 0.34f)
                )
            )
        }
        if (index >= 0) Box(Modifier.matchParentSize()) {
            androidx.compose.material3.Surface(
                modifier = Modifier
                    .graphicsLayer { translationX = offset.toPx() }
                    .width(width)
                    .fillMaxHeight(),
                shape = MaterialTheme.shapes.small,
                color = colors.surface,
                shadowElevation = if (tokens.dark) 0.dp else 1.5.dp,
                border = BorderStroke(
                    width = 0.85.dp,
                    brush = borderBrush
                )
            ) {}
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            options.forEach { option ->
                val active = selected == option
                val symbol = symbols[option]
                val interactionSource = remember { MutableInteractionSource() }
                val ink by animateColorAsState(
                    if (active) colors.primary else colors.onSurfaceVariant,
                    tween(160),
                    label = "period-color"
                )
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(MaterialTheme.shapes.small)
                        .atlasPressScale(interactionSource, pressedScale = 0.96f)
                        .selectable(
                            selected = active,
                            interactionSource = interactionSource,
                            indication = LocalIndication.current,
                            role = Role.Tab,
                            onClick = {
                                if (!active) haptics()
                                onSelect(option)
                            }
                        )
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (symbol != null) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            AtlasGlyph(symbol, ink, size = 19.dp, accentFill = active)
                            Text(
                                option,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                                ),
                                color = ink,
                                textAlign = TextAlign.Center
                            )
                        }
                    } else {
                        Text(
                            option,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                            ),
                            color = ink,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun AtlasControl(
    title: String, icon: AtlasSymbol, onClick: () -> Unit, modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val interactionSource = remember { MutableInteractionSource() }
    androidx.compose.material3.Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .atlasPressScale(interactionSource, pressedScale = 0.975f),
        shape = MaterialTheme.shapes.medium,
        color = colors.surface,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, tokens.controlBorder)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AtlasIconBadge(
                symbol = icon,
                tint = colors.primary,
                containerColor = colors.primaryContainer.copy(alpha = 0.85f),
                size = 32.dp,
                iconSize = 16.dp
            )
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            AtlasGlyph(AtlasSymbol.Down, colors.onSurfaceVariant, size = 16.dp)
        }
    }
}
