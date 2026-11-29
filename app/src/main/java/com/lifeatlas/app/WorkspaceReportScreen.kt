package com.lifeatlas.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

internal sealed class ReportMarkdownBlock {
    data class Heading(val level: Int, val text: String, val startOffset: Int, val endOffset: Int) : ReportMarkdownBlock()
    data class Quote(val text: String, val startOffset: Int, val endOffset: Int) : ReportMarkdownBlock()
    data class Bullet(val marker: String, val text: String, val startOffset: Int, val endOffset: Int) : ReportMarkdownBlock()
    data class Table(val headers: List<String>, val rows: List<List<String>>, val startOffset: Int, val endOffset: Int) : ReportMarkdownBlock()
    data class Paragraph(val text: String, val startOffset: Int, val endOffset: Int) : ReportMarkdownBlock()
    data class Divider(val startOffset: Int) : ReportMarkdownBlock()
}

/**
 * 纯函数 Markdown 块解析器：精确保留原始字符偏移，确保任意块内的 [WorkspaceCitation] 坐标零漂移。
 */
internal fun parseReportMarkdownBlocks(text: String, baseOffset: Int = 0): List<ReportMarkdownBlock> {
    if (text.isEmpty()) return emptyList()
    data class LineSpan(val raw: String, val start: Int, val end: Int)
    val lines = mutableListOf<LineSpan>()
    var cursor = 0
    while (cursor <= text.length) {
        val nl = text.indexOf('\n', cursor)
        if (nl < 0) {
            if (cursor < text.length) lines.add(LineSpan(text.substring(cursor), baseOffset + cursor, baseOffset + text.length))
            break
        } else {
            lines.add(LineSpan(text.substring(cursor, nl), baseOffset + cursor, baseOffset + nl))
            cursor = nl + 1
            if (cursor == text.length) break
        }
    }

    val blocks = mutableListOf<ReportMarkdownBlock>()
    var i = 0
    val dividerRegex = Regex("^\\s*([-*_])\\1{2,}\\s*$")
    val headingRegex = Regex("^(#{1,3})\\s+(.*)$")
    val bulletRegex = Regex("^\\s*([-*•]|\\d+\\.)\\s+(.*)$")
    val tableSepRegex = Regex("^\\s*\\|?[\\s:-]+\\|[\\s|:-]*$")

    fun splitTableCells(line: String): List<String> =
        line.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }

    while (i < lines.size) {
        val cur = lines[i]
        val trimmed = cur.raw.trim()
        if (trimmed.isEmpty()) {
            i++
            continue
        }
        if (dividerRegex.matches(cur.raw)) {
            blocks.add(ReportMarkdownBlock.Divider(cur.start))
            i++
            continue
        }
        val heading = headingRegex.matchEntire(cur.raw)
        if (heading != null) {
            val prefixLen = cur.raw.length - heading.groupValues[2].length
            blocks.add(
                ReportMarkdownBlock.Heading(
                    level = heading.groupValues[1].length,
                    text = heading.groupValues[2],
                    startOffset = cur.start + prefixLen,
                    endOffset = cur.end
                )
            )
            i++
            continue
        }
        if (trimmed.startsWith(">")) {
            val contentStartInLine = cur.raw.indexOf('>').let { idx ->
                var pos = idx + 1
                if (pos < cur.raw.length && cur.raw[pos] == ' ') pos++
                pos
            }
            blocks.add(
                ReportMarkdownBlock.Quote(
                    text = cur.raw.substring(contentStartInLine),
                    startOffset = cur.start + contentStartInLine,
                    endOffset = cur.end
                )
            )
            i++
            continue
        }
        if (trimmed.contains("|") && i + 1 < lines.size && tableSepRegex.matches(lines[i + 1].raw)) {
            val headers = splitTableCells(cur.raw)
            val tableStart = cur.start
            var tableEnd = lines[i + 1].end
            i += 2
            val tableRows = mutableListOf<List<String>>()
            while (i < lines.size && lines[i].raw.trim().contains("|")) {
                tableRows.add(splitTableCells(lines[i].raw))
                tableEnd = lines[i].end
                i++
            }
            blocks.add(ReportMarkdownBlock.Table(headers, tableRows, tableStart, tableEnd))
            continue
        }
        val bullet = bulletRegex.matchEntire(cur.raw)
        if (bullet != null) {
            val marker = bullet.groupValues[1]
            val body = bullet.groupValues[2]
            val bodyOffset = cur.raw.length - body.length
            blocks.add(
                ReportMarkdownBlock.Bullet(
                    marker = if (marker in setOf("-", "*", "•")) "◆" else marker,
                    text = body,
                    startOffset = cur.start + bodyOffset,
                    endOffset = cur.end
                )
            )
            i++
            continue
        }
        // 普通段落保留单行偏移以精确匹配依据链接
        blocks.add(ReportMarkdownBlock.Paragraph(cur.raw, cur.start, cur.end))
        i++
    }
    return blocks
}

/**
 * 纯 Android Canvas 离屏渲染构成主义「晨曦星图」精美排版长图 PNG，无需外部渲染依赖。
 */
internal fun renderReportLongImagePng(
    title: String,
    content: String,
    dark: Boolean = false,
    primaryArgb: Int = 0xFF5A45C6.toInt(),
    dawnArgb: Int = 0xFFFFB2C6.toInt()
): ByteArray {
    val width = 1080
    val padX = 68f
    val contentW = (width - padX * 2).toInt()
    val bgColor = if (dark) 0xFF100E1F.toInt() else 0xFFFAF8FF.toInt()
    val cardBg = if (dark) 0xFF1A172F.toInt() else 0xFFFFFFFF.toInt()
    val inkColor = if (dark) 0xFFF4F1FF.toInt() else 0xFF1F1B3A.toInt()
    val subColor = if (dark) 0xFFB8B1D6.toInt() else 0xFF524C70.toInt()
    val dividerColor = if (dark) 0xFF342E52.toInt() else 0xFFE2DCF2.toInt()

    val h1Paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = inkColor; textSize = 46f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    val h2Paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primaryArgb; textSize = 36f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = inkColor; textSize = 31f
    }
    val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = subColor; textSize = 26f
    }

    val safeContent = if (content.length > 24000) content.take(24000) + "\n\n（正文较长，已截选前 24,000 字，完整原文可通过「导出文件」保存）" else content
    val blocks = parseReportMarkdownBlocks(safeContent)

    fun makeLayout(text: String, paint: TextPaint, maxWidth: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, maxWidth.coerceAtLeast(120))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(10f, 1.15f)
            .build()

    val titleLayout = makeLayout(title.ifBlank { "Life Atlas 报告" }, h1Paint, contentW - 80)
    val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
    val headerHeight = 160f + titleLayout.height

    data class MeasuredItem(val block: ReportMarkdownBlock, val layout: StaticLayout?, val height: Float)
    val measured = mutableListOf<MeasuredItem>()
    var totalBodyH = 0f
    val maxBodyHeight = 14800f

    for (block in blocks) {
        if (totalBodyH >= maxBodyHeight) break
        val item = when (block) {
            is ReportMarkdownBlock.Heading -> {
                val p = if (block.level == 1) h1Paint else h2Paint
                val l = makeLayout(block.text, p, contentW - 24)
                MeasuredItem(block, l, l.height + 34f)
            }
            is ReportMarkdownBlock.Quote -> {
                val l = makeLayout(block.text, subPaint, contentW - 56)
                MeasuredItem(block, l, l.height + 36f)
            }
            is ReportMarkdownBlock.Bullet -> {
                val l = makeLayout("${block.marker}  ${block.text}", bodyPaint, contentW - 24)
                MeasuredItem(block, l, l.height + 16f)
            }
            is ReportMarkdownBlock.Table -> {
                val rendered = buildString {
                    appendLine(block.headers.joinToString("  |  "))
                    block.rows.take(25).forEach { appendLine(it.joinToString("  |  ")) }
                }.trimEnd()
                val l = makeLayout(rendered, subPaint, contentW - 36)
                MeasuredItem(block, l, l.height + 40f)
            }
            is ReportMarkdownBlock.Paragraph -> {
                val l = makeLayout(block.text, bodyPaint, contentW)
                MeasuredItem(block, l, l.height + 18f)
            }
            is ReportMarkdownBlock.Divider -> MeasuredItem(block, null, 28f)
        }
        measured.add(item)
        totalBodyH += item.height
    }

    val footerHeight = 124f
    val totalHeight = (headerHeight + totalBodyH + footerHeight + 72f).toInt().coerceIn(480, 16000)
    val bmp = Bitmap.createBitmap(width, totalHeight, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    canvas.drawColor(bgColor)

    // 顶部构成主义折面页眉
    val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, width.toFloat(), headerHeight,
            intArrayOf(cardBg, bgColor), null, Shader.TileMode.CLAMP
        )
    }
    canvas.drawRect(0f, 0f, width.toFloat(), headerHeight, headerPaint)
    val facetPath = Path().apply {
        moveTo(width * 0.62f, 0f)
        lineTo(width.toFloat(), 0f)
        lineTo(width.toFloat(), headerHeight)
        lineTo(width * 0.48f, headerHeight)
        close()
    }
    canvas.drawPath(facetPath, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = primaryArgb
        alpha = if (dark) 44 else 24
    })
    canvas.drawCircle(width * 0.87f, headerHeight * 0.42f, 76f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = dawnArgb
        alpha = if (dark) 56 else 84
    })
    // 顶部双杠几何标记
    val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    barPaint.color = primaryArgb
    canvas.drawRoundRect(RectF(padX, 64f, padX + 10f, 112f), 5f, 5f, barPaint)
    barPaint.color = dawnArgb
    canvas.drawRoundRect(RectF(padX + 16f, 72f, padX + 24f, 104f), 4f, 4f, barPaint)
    canvas.drawText("LIFE ATLAS · 可追溯动态报告", padX + 40f, 96f, subPaint)

    canvas.save()
    canvas.translate(padX, 128f)
    titleLayout.draw(canvas)
    canvas.restore()

    val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dividerColor; strokeWidth = 2f }
    canvas.drawLine(padX, headerHeight - 4f, width - padX, headerHeight - 4f, linePaint)

    // 正文白色承载卡
    val bodyCardRect = RectF(padX - 24f, headerHeight + 20f, width - padX + 24f, headerHeight + totalBodyH + 56f)
    canvas.drawRoundRect(bodyCardRect, 28f, 28f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cardBg })
    canvas.drawRoundRect(bodyCardRect, 28f, 28f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = dividerColor; strokeWidth = 2f
    })

    var y = headerHeight + 48f
    val quoteBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = primaryArgb; alpha = if (dark) 36 else 18 }
    val accentBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = primaryArgb }
    for (item in measured) {
        when (item.block) {
            is ReportMarkdownBlock.Heading -> {
                canvas.drawRoundRect(RectF(padX, y + 6f, padX + 8f, y + (item.layout?.height ?: 36) - 4f), 4f, 4f, accentBarPaint)
                canvas.save()
                canvas.translate(padX + 22f, y)
                item.layout?.draw(canvas)
                canvas.restore()
            }
            is ReportMarkdownBlock.Quote -> {
                val h = (item.layout?.height ?: 32) + 20f
                canvas.drawRoundRect(RectF(padX, y, width - padX, y + h), 14f, 14f, quoteBgPaint)
                canvas.drawRoundRect(RectF(padX, y, padX + 8f, y + h), 4f, 4f, accentBarPaint)
                canvas.save()
                canvas.translate(padX + 26f, y + 10f)
                item.layout?.draw(canvas)
                canvas.restore()
            }
            is ReportMarkdownBlock.Table -> {
                val h = (item.layout?.height ?: 40) + 24f
                canvas.drawRoundRect(RectF(padX, y, width - padX, y + h), 14f, 14f, quoteBgPaint)
                canvas.save()
                canvas.translate(padX + 18f, y + 12f)
                item.layout?.draw(canvas)
                canvas.restore()
            }
            is ReportMarkdownBlock.Divider -> {
                canvas.drawLine(padX, y + 14f, width - padX, y + 14f, linePaint)
            }
            else -> {
                canvas.save()
                canvas.translate(padX, y)
                item.layout?.draw(canvas)
                canvas.restore()
            }
        }
        y += item.height
    }

    canvas.drawText("生成于 $stamp · 本地 SQLite 事实核算", padX, totalHeight - 44f, subPaint)

    val out = ByteArrayOutputStream()
    bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
    bmp.recycle()
    return out.toByteArray()
}

@Composable
internal fun WorkspaceReportFullScreen(
    store: AtlasStore,
    fileId: String,
    fallbackName: String,
    epoch: Long,
    onClose: () -> Unit,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null,
    onDelete: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberAtlasHaptics()

    var retryNonce by remember(fileId) { mutableIntStateOf(0) }
    var pageIndex by rememberSaveable(fileId, epoch) { mutableIntStateOf(0) }
    var showCitationsDialog by remember(fileId) { mutableStateOf(false) }
    var status by remember(fileId) { mutableStateOf("") }
    var exporting by remember(fileId) { mutableStateOf(false) }
    var pendingExportBytes by remember(fileId) { mutableStateOf<ByteArray?>(null) }
    var pendingExportHash by rememberSaveable(fileId) { mutableStateOf<String?>(null) }
    var pendingLongImage by remember(fileId) { mutableStateOf<ByteArray?>(null) }

    val loaded by produceState<Result<WorkspaceFile>?>(null, store, fileId, epoch, retryNonce) {
        value = null
        value = withContext(Dispatchers.IO) {
            try {
                Result.success(store.renderWorkspaceFile(fileId))
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
    val file = loaded?.getOrNull()

    val exportRawLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(file?.mime ?: "application/octet-stream")
    ) { uri ->
        val bytes = pendingExportBytes
        val expectedHash = pendingExportHash
        pendingExportBytes = null
        pendingExportHash = null
        if (uri != null) scope.launch {
            exporting = true
            try {
                withContext(Dispatchers.IO) {
                    val snapshot = bytes ?: store.renderWorkspaceFile(fileId).bytes.also {
                        check(workspaceBytesHash(it) == expectedHash) { "预览数据已更新，请重新导出" }
                    }
                    val stream = context.contentResolver.openOutputStream(uri, "wt") ?: error("无法写入所选位置")
                    stream.use { it.write(snapshot) }
                }
                status = "原文已导出"
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                status = e.message ?: "导出失败"
            } finally {
                exporting = false
            }
        }
    }

    val exportImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("image/png")
    ) { uri ->
        val png = pendingLongImage
        pendingLongImage = null
        if (uri != null && png != null) scope.launch {
            exporting = true
            try {
                withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openOutputStream(uri, "wt") ?: error("无法写入长图位置")
                    stream.use { it.write(png) }
                }
                status = "构成主义排版长图已保存"
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                status = e.message ?: "长图导出失败"
            } finally {
                exporting = false
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize().testTag("workspace-report-fullscreen"),
        color = colors.background
    ) {
        Column(Modifier.fillMaxSize()) {
            AtlasPageBar(
                title = "报告阅读",
                busy = loaded == null || exporting,
                compact = false,
                onBack = { if (!exporting) onClose() },
                backDescription = "关闭报告"
            ) {
                    if (file != null && file.text) {
                        AtlasIconButton(AtlasSymbol.Photo, "导出精美长图", onClick = {
                            if (exporting) return@AtlasIconButton
                            scope.launch {
                                exporting = true
                                try {
                                    val text = file.bytes.toString(Charsets.UTF_8)
                                    val png = withContext(Dispatchers.Default) {
                                        renderReportLongImagePng(
                                            title = file.name,
                                            content = text,
                                            dark = tokens.dark,
                                            primaryArgb = colors.primary.toArgb(),
                                            dawnArgb = tokens.dawnGlow.toArgb()
                                        )
                                    }
                                    pendingLongImage = png
                                    val safeName = file.name.substringBeforeLast('.').ifBlank { "LifeAtlas-Report" } + ".png"
                                    exportImageLauncher.launch(safeName)
                                } catch (e: Exception) {
                                    status = e.message ?: "生成长图失败"
                                } finally {
                                    exporting = false
                                }
                            }
                        }, enabled = !exporting)
                    }
                    if (file != null) {
                        TextButton(
                            enabled = !exporting,
                            onClick = {
                                pendingExportBytes = file.bytes
                                pendingExportHash = workspaceBytesHash(file.bytes)
                                status = ""
                                exportRawLauncher.launch(file.name)
                            }
                        ) { Text("导出") }
                    }
                }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
                contentPadding = PaddingValues(horizontal = AtlasPageInset, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (status.isNotBlank()) {
                    item("report-status") {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = colors.primaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                AtlasGlyph(AtlasSymbol.Check, colors.onPrimaryContainer, size = 16.dp)
                                Text(status, style = MaterialTheme.typography.bodySmall, color = colors.onPrimaryContainer, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
                when {
                    loaded == null -> item("loading") { AtlasOrbitalProgressBar() }
                    file == null -> item("error") {
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(loaded?.exceptionOrNull()?.message ?: "暂时无法读取报告内容", color = colors.error)
                                OutlinedButton(onClick = { retryNonce++ }, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text("重试加载")
                                }
                            }
                        }
                    }
                    !file.text -> item("binary") {
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(file.name, style = MaterialTheme.typography.titleMedium)
                                Text("${file.mime} · ${file.bytes.size} 字节", color = colors.onSurfaceVariant)
                                Text("此文件为二进制格式，可点击右上角「导出」保存到本机查看。", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                        }
                    }
                    else -> {
                        val content = file.bytes.toString(Charsets.UTF_8)
                        val pages = sliceWorkspacePages(content.length, file.citations, text = content)
                        val safePage = pageIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
                        val pageRange = pages[safePage]
                        val pageText = if (content.isEmpty()) "" else content.substring(pageRange.first, pageRange.last + 1)
                        val blocks = parseReportMarkdownBlocks(pageText, baseOffset = pageRange.first)
                        val linkBg = compositeOverBackground(colors.primaryContainer.copy(alpha = 0.44f), colors.surface)
                        val linkColor = readableColor(colors.primary, linkBg)
                        val linkStyles = TextLinkStyles(
                            style = SpanStyle(
                                color = linkColor,
                                fontWeight = FontWeight.SemiBold,
                                textDecoration = TextDecoration.Underline,
                                background = colors.primaryContainer.copy(alpha = 0.44f)
                            ),
                            focusedStyle = SpanStyle(
                                color = colors.onPrimary,
                                fontWeight = FontWeight.Bold,
                                textDecoration = TextDecoration.Underline,
                                background = colors.primary
                            ),
                            hoveredStyle = SpanStyle(
                                color = readableColor(colors.primary, colors.primaryContainer),
                                fontWeight = FontWeight.SemiBold,
                                textDecoration = TextDecoration.Underline,
                                background = colors.primaryContainer
                            ),
                            pressedStyle = SpanStyle(
                                color = colors.onPrimary,
                                fontWeight = FontWeight.Bold,
                                textDecoration = TextDecoration.Underline,
                                background = colors.primary
                            )
                        )

                        // 构成主义报告头卡片
                        item("report-hero") {
                            OutlinedCard(
                                Modifier.fillMaxWidth().atlasEntrance(key = "report-hero-$fileId"),
                                border = BorderStroke(1.dp, tokens.controlBorder)
                            ) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .constructivistFacetDecoration(intensity = 0.9f)
                                        .padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    val displayDocTitle = file.name.removeSuffix(".md").removeSuffix(".MD").ifBlank { file.name }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        AtlasDualPillAccent(height = 18.dp)
                                        Text(displayDocTitle, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                                    }
                                    val meta = buildList {
                                        add("${content.length} 字")
                                        if (file.name.endsWith(".md", ignoreCase = true)) add("Markdown 报告")
                                        if (pages.size > 1) add("第 ${safePage + 1} / ${pages.size} 页")
                                        if (file.citations.isNotEmpty()) add("${file.citations.size} 处实时依据")
                                    }.joinToString(" · ")
                                    Text(meta, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                                    if (onOpenRecords != null && file.citations.isNotEmpty()) {
                                        OutlinedButton(
                                            onClick = {
                                                haptics()
                                                if (file.citations.size == 1) {
                                                    onClose()
                                                    onOpenRecords(file.citations.single().request)
                                                } else showCitationsDialog = true
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp).testTag("report-all-citations")
                                        ) {
                                            AtlasGlyph(AtlasSymbol.Analysis, colors.primary, size = 16.dp)
                                            Spacer(Modifier.width(6.dp))
                                            Text("查看全部依据（${file.citations.size} 项）")
                                        }
                                    }
                                }
                            }
                        }

                        // 正文富文本卡片
                        item("report-body-page-$safePage") {
                            OutlinedCard(Modifier.fillMaxWidth()) {
                                SelectionContainer {
                                    Column(
                                        Modifier.fillMaxWidth().padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        if (blocks.isEmpty()) {
                                            Text("空文件", color = colors.onSurfaceVariant)
                                        } else {
                                            blocks.forEach { block ->
                                                ReportBlockView(
                                                    block = block,
                                                    citations = file.citations,
                                                    linkStyles = linkStyles,
                                                    onOpenCitation = onOpenRecords?.let { open ->
                                                        { req ->
                                                            onClose()
                                                            open(req)
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (pages.size > 1) {
                            item("report-paging") {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedButton(
                                        onClick = { pageIndex = (safePage - 1).coerceAtLeast(0) },
                                        enabled = safePage > 0,
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) { Text("上一页") }
                                    Text("${safePage + 1} / ${pages.size}", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                                    OutlinedButton(
                                        onClick = { pageIndex = (safePage + 1).coerceAtMost(pages.size - 1) },
                                        enabled = safePage < pages.size - 1,
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) { Text("下一页") }
                                }
                            }
                        }

                        if (onDelete != null) {
                            item("report-delete") {
                                TextButton(
                                    onClick = { onDelete(); onClose() },
                                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                                ) { Text("删除此文件") }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCitationsDialog && file != null && onOpenRecords != null) {
        val content = remember(file) { file.bytes.toString(Charsets.UTF_8) }
        AlertDialog(
            onDismissRequest = { showCitationsDialog = false },
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            title = { Text("全部报告依据（${file.citations.size} 项）") },
            text = {
                LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    itemsIndexed(file.citations) { index, citation ->
                        if (index > 0) HorizontalDivider()
                        val label = citation.request.label.ifBlank { "依据 ${index + 1}" }
                        val rangeText = if (citation.request.from == citation.request.to) citation.request.from.toString()
                        else "${citation.request.from} — ${citation.request.to}"
                        val snippet = if (citation.start in 0 until citation.end && citation.end <= content.length) {
                            content.substring(citation.start, citation.end)
                        } else ""
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(role = Role.Button) {
                                    showCitationsDialog = false
                                    onClose()
                                    onOpenRecords(citation.request)
                                }
                                .padding(horizontal = 4.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("${index + 1}. $label", style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(
                                    listOf(rangeText, snippet).filter(String::isNotBlank).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            AtlasGlyph(AtlasSymbol.Next, colors.onSurfaceVariant, size = 15.dp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCitationsDialog = false }) { Text("关闭") }
            }
        )
    }
}

@Composable
private fun ReportBlockView(
    block: ReportMarkdownBlock,
    citations: List<WorkspaceCitation>,
    linkStyles: TextLinkStyles,
    onOpenCitation: ((AnalysisRecordsRequest) -> Unit)?
) {
    val colors = MaterialTheme.colorScheme
    fun annotatedFor(text: String, startOffset: Int, endOffset: Int) = buildAnnotatedString {
        append(text)
        if (onOpenCitation != null) {
            citations.filter { it.start >= startOffset && it.end <= endOffset }.forEach { c ->
                val localStart = c.start - startOffset
                val localEnd = c.end - startOffset
                if (localStart in 0 until localEnd && localEnd <= length) {
                    addLink(
                        LinkAnnotation.Clickable("report-cite:${c.start}", styles = linkStyles) {
                            onOpenCitation(c.request)
                        },
                        localStart,
                        localEnd
                    )
                }
            }
        }
    }

    when (block) {
        is ReportMarkdownBlock.Heading -> {
            Row(
                Modifier.fillMaxWidth().padding(top = if (block.level == 1) 6.dp else 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (block.level <= 2) AtlasDualPillAccent(height = if (block.level == 1) 18.dp else 14.dp)
                Text(
                    annotatedFor(block.text, block.startOffset, block.endOffset),
                    style = when (block.level) {
                        1 -> MaterialTheme.typography.titleLarge
                        2 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.titleSmall
                    },
                    color = if (block.level == 2) colors.primary else colors.onSurface
                )
            }
        }
        is ReportMarkdownBlock.Quote -> {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .background(colors.primaryContainer.copy(alpha = 0.24f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(Modifier.width(3.dp).heightIn(min = 20.dp).background(colors.primary, RoundedCornerShape(2.dp)))
                Text(
                    annotatedFor(block.text, block.startOffset, block.endOffset),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        is ReportMarkdownBlock.Bullet -> {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    block.marker,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary,
                    modifier = Modifier.padding(top = 2.dp)
                )
                Text(
                    annotatedFor(block.text, block.startOffset, block.endOffset),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        is ReportMarkdownBlock.Table -> {
            val colCount = maxOf(block.headers.size, block.rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
            Column(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .clip(MaterialTheme.shapes.small)
                    .border(1.dp, colors.outlineVariant, MaterialTheme.shapes.small)
            ) {
                Row(Modifier.background(colors.primaryContainer.copy(alpha = 0.42f))) {
                    for (c in 0 until colCount) {
                        Text(
                            block.headers.getOrElse(c) { "" },
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.onSurface,
                            modifier = Modifier.widthIn(min = 96.dp, max = 180.dp).padding(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                }
                block.rows.forEachIndexed { rIdx, row ->
                    HorizontalDivider(color = colors.outlineVariant)
                    Row(Modifier.background(if (rIdx % 2 == 1) colors.surfaceContainerLow else Color.Transparent)) {
                        for (c in 0 until colCount) {
                            Text(
                                row.getOrElse(c) { "" },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurface,
                                modifier = Modifier.widthIn(min = 96.dp, max = 180.dp).padding(horizontal = 10.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }
        }
        is ReportMarkdownBlock.Divider -> HorizontalDivider(color = colors.outlineVariant)
        is ReportMarkdownBlock.Paragraph -> {
            Text(
                annotatedFor(block.text, block.startOffset, block.endOffset),
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}
