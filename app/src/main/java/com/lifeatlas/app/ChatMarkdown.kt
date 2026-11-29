package com.lifeatlas.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal sealed interface ChatMdBlock {
    data class Heading(val level: Int, val text: String) : ChatMdBlock
    data class Paragraph(val text: String) : ChatMdBlock
    data class BulletList(val items: List<String>) : ChatMdBlock
    data class OrderedList(val items: List<Pair<String, String>>) : ChatMdBlock
    data class Quote(val lines: List<String>) : ChatMdBlock
    data class CodeBlock(val language: String, val code: String) : ChatMdBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : ChatMdBlock
    data object Divider : ChatMdBlock
}

private val ORDERED_ITEM_REGEX = Regex("^(\\d{1,3})[.)、]\\s+(.+)$")
private val BULLET_ITEM_REGEX = Regex("^[-*•·]\\s+(.+)$")
private val HEADING_REGEX = Regex("^(#{1,4})\\s+(.+)$")
private val DIVIDER_REGEX = Regex("^([-*_])\\1{2,}$")
private val TABLE_SEP_REGEX = Regex("^\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*:?-{2,}:?\\s*\\|?$")

private fun splitTableRow(line: String): List<String> =
    line.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }

internal fun parseChatMarkdownBlocks(raw: String): List<ChatMdBlock> {
    val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
    if (normalized.isEmpty()) return emptyList()
    val lines = normalized.split('\n')
    val blocks = mutableListOf<ChatMdBlock>()
    var i = 0

    while (i < lines.size) {
        val rawLine = lines[i]
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) {
            i++
            continue
        }

        // 代码块（兼容流式未闭合状态）
        if (trimmed.startsWith("```")) {
            val lang = trimmed.removePrefix("```").trim()
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size && !lines[i].trim().startsWith("```")) {
                codeLines.add(lines[i])
                i++
            }
            if (i < lines.size && lines[i].trim().startsWith("```")) i++
            blocks.add(ChatMdBlock.CodeBlock(lang, codeLines.joinToString("\n")))
            continue
        }

        // 分割线
        if (DIVIDER_REGEX.matches(trimmed)) {
            blocks.add(ChatMdBlock.Divider)
            i++
            continue
        }

        // 标题
        val headingMatch = HEADING_REGEX.matchEntire(trimmed)
        if (headingMatch != null) {
            blocks.add(ChatMdBlock.Heading(headingMatch.groupValues[1].length, headingMatch.groupValues[2].trim()))
            i++
            continue
        }

        // Markdown 表格（表头行 + 分隔行）
        if (trimmed.contains('|') && i + 1 < lines.size && TABLE_SEP_REGEX.matches(lines[i + 1].trim())) {
            val headers = splitTableRow(trimmed)
            i += 2
            val rows = mutableListOf<List<String>>()
            while (i < lines.size) {
                val rTrim = lines[i].trim()
                if (rTrim.isEmpty() || !rTrim.contains('|')) break
                rows.add(splitTableRow(rTrim))
                i++
            }
            if (headers.isNotEmpty()) {
                blocks.add(ChatMdBlock.Table(headers, rows))
                continue
            }
        }

        // 引用块
        if (trimmed.startsWith(">")) {
            val quoteLines = mutableListOf<String>()
            while (i < lines.size && lines[i].trim().startsWith(">")) {
                quoteLines.add(lines[i].trim().removePrefix(">").trim())
                i++
            }
            blocks.add(ChatMdBlock.Quote(quoteLines.filter(String::isNotBlank)))
            continue
        }

        // 无序列表
        if (BULLET_ITEM_REGEX.matches(trimmed)) {
            val items = mutableListOf<String>()
            while (i < lines.size) {
                val m = BULLET_ITEM_REGEX.matchEntire(lines[i].trim()) ?: break
                items.add(m.groupValues[1].trim())
                i++
            }
            blocks.add(ChatMdBlock.BulletList(items))
            continue
        }

        // 有序列表
        if (ORDERED_ITEM_REGEX.matches(trimmed)) {
            val items = mutableListOf<Pair<String, String>>()
            while (i < lines.size) {
                val m = ORDERED_ITEM_REGEX.matchEntire(lines[i].trim()) ?: break
                items.add(m.groupValues[1] to m.groupValues[2].trim())
                i++
            }
            blocks.add(ChatMdBlock.OrderedList(items))
            continue
        }

        // 普通段落（合并连续普通行）
        val para = mutableListOf<String>()
        while (i < lines.size) {
            val cur = lines[i].trim()
            if (cur.isEmpty() || cur.startsWith("```") || cur.startsWith(">") ||
                HEADING_REGEX.matches(cur) || BULLET_ITEM_REGEX.matches(cur) ||
                ORDERED_ITEM_REGEX.matches(cur) || DIVIDER_REGEX.matches(cur) ||
                (cur.contains('|') && i + 1 < lines.size && TABLE_SEP_REGEX.matches(lines[i + 1].trim()))
            ) {
                break
            }
            para.add(cur)
            i++
        }
        if (para.isNotEmpty()) {
            blocks.add(ChatMdBlock.Paragraph(para.joinToString("\n")))
        }
    }
    return blocks
}

internal fun parseInlineMarkdown(
    text: String,
    codeBg: Color = Color(0x185B5BD6),
    codeFg: Color = Color(0xFF4747B8),
    accentColor: Color = Color.Unspecified
): AnnotatedString = buildAnnotatedString {
    var i = 0
    val n = text.length
    while (i < n) {
        // 行内代码 `code`
        if (text[i] == '`') {
            val end = text.indexOf('`', i + 1)
            if (end > i + 1) {
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.5.sp,
                        background = codeBg,
                        color = codeFg
                    )
                ) {
                    append(" ${text.substring(i + 1, end)} ")
                }
                i = end + 1
                continue
            }
        }
        // 粗体 **bold**
        if (i + 1 < n && text[i] == '*' && text[i + 1] == '*') {
            val end = text.indexOf("**", i + 2)
            if (end > i + 2) {
                val inner = text.substring(i + 2, end)
                withStyle(
                    SpanStyle(
                        fontWeight = FontWeight.SemiBold,
                        color = if (accentColor != Color.Unspecified) accentColor else Color.Unspecified
                    )
                ) {
                    append(parseInlineMarkdown(inner, codeBg, codeFg, Color.Unspecified))
                }
                i = end + 2
                continue
            }
        }
        // 删除线 ~~strike~~
        if (i + 1 < n && text[i] == '~' && text[i + 1] == '~') {
            val end = text.indexOf("~~", i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                    append(text.substring(i + 2, end))
                }
                i = end + 2
                continue
            }
        }
        // 斜体 *italic*（避免把普通乘号误判，要求前后不是空白）
        if (text[i] == '*' && (i + 1 < n && text[i + 1] != ' ' && text[i + 1] != '*')) {
            val end = text.indexOf('*', i + 1)
            if (end > i + 1 && text[end - 1] != ' ') {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(text.substring(i + 1, end))
                }
                i = end + 1
                continue
            }
        }
        append(text[i])
        i++
    }
}

internal fun extractLatestThinkingHeadline(reasoning: String): String {
    if (reasoning.isBlank()) return ""
    val lines = reasoning.replace("\r\n", "\n").replace('\r', '\n').lines()
    for (i in lines.indices.reversed()) {
        val line = lines[i].trim()
        if (line.isEmpty()) continue
        val boldMatch = Regex("^\\*\\*(.+?)\\*\\*(?:[:：]?\\s*.*)?$").matchEntire(line)
        if (boldMatch != null) {
            val title = boldMatch.groupValues[1].trim().trimEnd(':', '：', '.', '。')
            if (title.isNotBlank()) return title.take(28)
        }
        val headingMatch = HEADING_REGEX.matchEntire(line)
        if (headingMatch != null) {
            val title = headingMatch.groupValues[2].replace("**", "").trim().trimEnd(':', '：', '.', '。')
            if (title.isNotBlank()) return title.take(28)
        }
    }
    return ""
}

/**
 * 晨曦星图 · 构成主义对话富文本渲染器：
 * 零第三方重依赖，支持标题、粗斜体、行内代码、列表、引用、代码块、轻量表格及流式半截容错。
 * compact/muted 模式专供思考过程面板复用：更轻巧的行距与柔和次色，粗体小标题清晰醒目。
 */
@Composable
internal fun ChatMarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    selectable: Boolean = true,
    streaming: Boolean = false,
    compact: Boolean = false,
    muted: Boolean = false
) {
    val blocks = remember(markdown) { parseChatMarkdownBlocks(markdown) }
    if (blocks.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val codeBg = colors.primary.copy(alpha = if (tokens.dark) 0.18f else 0.09f)
    val codeFg = colors.primary
    val bodyColor = if (muted) colors.onSurfaceVariant else colors.onSurface
    val headingColor = if (muted) colors.onSurface.copy(alpha = 0.88f) else colors.onSurface
    val boldAccent = if (muted) colors.onSurface.copy(alpha = 0.90f) else Color.Unspecified
    val bodyStyle = if (compact) MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp)
    else MaterialTheme.typography.bodyLarge.copy(lineHeight = 24.sp)
    val listStyle = if (compact) MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp)
    else MaterialTheme.typography.bodyLarge.copy(lineHeight = 23.sp)
    val blockGap = if (compact) 5.dp else 8.dp

    @Composable
    fun Content() {
        Column(
            modifier = modifier.fillMaxWidth().testTag("chat-markdown-body"),
            verticalArrangement = Arrangement.spacedBy(blockGap)
        ) {
            blocks.forEachIndexed { idx, block ->
                val isLast = idx == blocks.lastIndex
                when (block) {
                    is ChatMdBlock.Heading -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 7.dp),
                            modifier = Modifier.padding(top = if (idx > 0) (if (compact) 3.dp else 4.dp) else 0.dp)
                        ) {
                            Box(
                                Modifier
                                    .width(if (compact) 2.5.dp else if (block.level <= 2) 3.dp else 5.dp)
                                    .height(if (compact) 11.dp else if (block.level <= 2) 15.dp else 5.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(if (block.level <= 2) colors.primary else colors.tertiary)
                            )
                            Text(
                                text = parseInlineMarkdown(block.text, codeBg, codeFg, boldAccent),
                                style = if (compact) {
                                    MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                                } else when (block.level) {
                                    1 -> MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold)
                                    2 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                                    else -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                                },
                                color = headingColor
                            )
                        }
                    }

                    is ChatMdBlock.Paragraph -> {
                        val suffix = if (streaming && isLast) " ▍" else ""
                        Text(
                            text = parseInlineMarkdown(block.text + suffix, codeBg, codeFg, boldAccent),
                            style = bodyStyle,
                            color = bodyColor
                        )
                    }

                    is ChatMdBlock.BulletList -> {
                        Column(verticalArrangement = Arrangement.spacedBy(if (compact) 3.dp else 5.dp)) {
                            block.items.forEachIndexed { itemIdx, item ->
                                val suffix = if (streaming && isLast && itemIdx == block.items.lastIndex) " ▍" else ""
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(if (compact) 7.dp else 9.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Box(
                                        Modifier
                                            .padding(top = if (compact) 7.dp else 9.dp)
                                            .size(if (compact) 4.dp else 5.dp)
                                            .clip(RoundedCornerShape(1.5.dp))
                                            .background(colors.primary.copy(alpha = 0.78f))
                                    )
                                    Text(
                                        text = parseInlineMarkdown(item + suffix, codeBg, codeFg, boldAccent),
                                        style = listStyle,
                                        color = bodyColor,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }

                    is ChatMdBlock.OrderedList -> {
                        Column(verticalArrangement = Arrangement.spacedBy(if (compact) 3.dp else 5.dp)) {
                            block.items.forEachIndexed { itemIdx, (num, item) ->
                                val suffix = if (streaming && isLast && itemIdx == block.items.lastIndex) " ▍" else ""
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Text(
                                        text = "$num.",
                                        style = (if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge)
                                            .copy(fontWeight = FontWeight.SemiBold),
                                        color = colors.primary,
                                        modifier = Modifier.padding(top = if (compact) 1.dp else 2.dp).widthIn(min = if (compact) 16.dp else 20.dp)
                                    )
                                    Text(
                                        text = parseInlineMarkdown(item + suffix, codeBg, codeFg, boldAccent),
                                        style = listStyle,
                                        color = bodyColor,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }

                    is ChatMdBlock.Quote -> {
                        val suffix = if (streaming && isLast) " ▍" else ""
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.surfaceContainerLow.copy(alpha = 0.72f))
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                Modifier
                                    .width(2.5.dp)
                                    .heightIn(min = 20.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(colors.primary.copy(alpha = 0.55f))
                            )
                            Text(
                                text = parseInlineMarkdown(block.lines.joinToString("\n") + suffix, codeBg, codeFg),
                                style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp),
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    is ChatMdBlock.CodeBlock -> {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = colors.surfaceContainerLow.copy(alpha = 0.9f),
                            border = BorderStroke(0.8.dp, colors.outlineVariant.copy(alpha = 0.7f))
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (block.language.isNotBlank()) {
                                    Text(
                                        block.language.lowercase(),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant
                                    )
                                }
                                Row(Modifier.horizontalScroll(rememberScrollState())) {
                                    Text(
                                        text = block.code,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = FontFamily.Monospace,
                                            lineHeight = 19.sp
                                        ),
                                        color = colors.onSurface
                                    )
                                }
                            }
                        }
                    }

                    is ChatMdBlock.Table -> {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = colors.surface.copy(alpha = 0.85f),
                            border = BorderStroke(0.8.dp, colors.outlineVariant.copy(alpha = 0.8f))
                        ) {
                            val colCount = maxOf(block.headers.size, block.rows.maxOfOrNull { it.size } ?: 0)
                            val fitFullWidth = colCount in 1..4
                            val tableModifier = if (fitFullWidth) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                            Column(tableModifier) {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .background(colors.primary.copy(alpha = if (tokens.dark) 0.16f else 0.08f))
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    for (c in 0 until colCount) {
                                        val cellMod = if (fitFullWidth) {
                                            Modifier.weight(if (c == 0) 1.2f else 1f)
                                        } else {
                                            Modifier.widthIn(min = 76.dp, max = 160.dp)
                                        }
                                        Text(
                                            text = parseInlineMarkdown(block.headers.getOrElse(c) { "" }, codeBg, codeFg),
                                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                            color = colors.onSurface,
                                            modifier = cellMod
                                        )
                                    }
                                }
                                block.rows.forEachIndexed { rIdx, row ->
                                    if (rIdx > 0) HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        for (c in 0 until colCount) {
                                            val cellMod = if (fitFullWidth) {
                                                Modifier.weight(if (c == 0) 1.2f else 1f)
                                            } else {
                                                Modifier.widthIn(min = 76.dp, max = 160.dp)
                                            }
                                            Text(
                                                text = parseInlineMarkdown(row.getOrElse(c) { "" }, codeBg, codeFg),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = colors.onSurface,
                                                modifier = cellMod
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    ChatMdBlock.Divider -> {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 2.dp),
                            color = colors.outlineVariant.copy(alpha = 0.7f)
                        )
                    }
                }
            }
        }
    }

    if (selectable) {
        SelectionContainer { Content() }
    } else {
        Content()
    }
}
