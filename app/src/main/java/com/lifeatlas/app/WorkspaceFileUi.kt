package com.lifeatlas.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import org.json.JSONObject

private const val WORKSPACE_FILES_PAGE_SIZE = 20
private const val WORKSPACE_TEXT_PAGE_CHARS = 12000

/**
 * 将工作区长文本按目标页长切分为多个连续字符区间，并严格保护每个依据链接（[WorkspaceCitation]）不被边界截断，
 * 保证超过 32,000 字符及任意位置的正文与依据都能完整渲染和访问。
 */
internal fun sliceWorkspacePages(
    textLength: Int,
    citations: List<WorkspaceCitation>,
    text: String? = null,
    targetPageChars: Int = WORKSPACE_TEXT_PAGE_CHARS
): List<IntRange> {
    if (textLength <= 0) return listOf(0 until 0)
    if (textLength <= targetPageChars) return listOf(0 until textLength)
    val sortedCitations = citations
        .filter { it.start in 0 until it.end && it.end <= textLength }
        .sortedBy { it.start }
    val pages = mutableListOf<IntRange>()
    var start = 0
    while (start < textLength) {
        var end = (start + targetPageChars).coerceAtMost(textLength)
        if (end < textLength) {
            // 优先在临近换行处断页，提升阅读连贯性
            if (text != null) {
                val searchFrom = (end - 400).coerceAtLeast(start + 1)
                val nl = text.lastIndexOf('\n', end - 1)
                if (nl >= searchFrom) end = nl + 1
            }
            // 若分页点恰好落在某条依据区间内部，则推至该依据边界之外，绝不切断引用
            val crossing = sortedCitations.firstOrNull { it.start < end && end < it.end }
            if (crossing != null) {
                end = if (crossing.start > start) crossing.start else crossing.end
            }
            if (end <= start) end = (start + targetPageChars).coerceAtMost(textLength)
        }
        pages.add(start until end)
        start = end
    }
    return pages
}

@Composable
internal fun WorkspaceFileReceipt(
    store: AtlasStore,
    id: String,
    epoch: Long,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null,
    onOpenReport: ((fileId: String, fileName: String) -> Unit)? = null
) {
    val name by produceState<String?>(null, store, id, epoch) {
        value = withContext(Dispatchers.IO) { store.one(WORKSPACE_FILES, id)?.s("name").orEmpty() }
    }
    val current = name ?: return
    if (current.isBlank()) Text("文件已删除", color = MaterialTheme.colorScheme.onSurfaceVariant)
    else WorkspaceFileButton(store, id, current, epoch, onOpenRecords, onOpenReport = onOpenReport)
}

@Composable
private fun WorkspaceFileButton(
    store: AtlasStore, id: String, name: String, epoch: Long,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?,
    onOpenReport: ((fileId: String, fileName: String) -> Unit)? = null,
    onRemove: (() -> Unit)? = null
) {
    var open by rememberSaveable(id) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    OutlinedCard(
        Modifier
            .fillMaxWidth()
            .atlasPressScale(interactionSource, pressedScale = 0.975f)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(
                    interactionSource = interactionSource,
                    indication = LocalIndication.current,
                    role = Role.Button
                ) {
                    if (onOpenReport != null) onOpenReport(id, name)
                    else open = true
                }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AtlasIconBadge(
                symbol = AtlasSymbol.File,
                tint = colors.primary,
                containerColor = colors.primaryContainer,
                size = 38.dp,
                iconSize = 18.dp
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("点击全屏阅读或导出长图", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            AtlasGlyph(AtlasSymbol.Next, colors.onSurfaceVariant, size = 16.dp)
        }
    }
    if (open) WorkspaceFileDialog(
        store, id, name, epoch,
        onDismiss = { open = false },
        onRemove = onRemove,
        onOpenRecords = onOpenRecords
    )
}

@Composable
internal fun WorkspaceFilesPanel(
    vm: AtlasModel,
    epoch: Long,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)? = null,
    onOpenReport: ((fileId: String, fileName: String) -> Unit)? = null
) {
    var retryNonce by remember { mutableStateOf(0) }
    var page by rememberSaveable { mutableStateOf(0) }
    val loaded by produceState<Result<List<JSONObject>>?>(null, vm.store, epoch, retryNonce) {
        value = null
        value = withContext(Dispatchers.IO) {
            try {
                Result.success(vm.store.workspaceFiles())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                Result.failure(failed)
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val outcome = loaded
        when {
            outcome == null -> AtlasOrbitalProgressBar()
            outcome.isFailure -> {
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            outcome.exceptionOrNull()?.message ?: "暂时无法读取文件列表",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.error
                        )
                        OutlinedButton(
                            onClick = { retryNonce++ },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text("重试")
                        }
                    }
                }
            }
            else -> {
                val allFiles = outcome.getOrThrow()
                if (allFiles.isEmpty()) {
                    AtlasEmptyState("还没有文件", "可以在输入页让助手创建文件。", AtlasSymbol.Folder)
                } else {
                    val pageCount = ((allFiles.size - 1) / WORKSPACE_FILES_PAGE_SIZE) + 1
                    val safePage = page.coerceIn(0, pageCount - 1)
                    if (safePage != page) {
                        LaunchedEffect(safePage) { page = safePage }
                    }
                    val startIdx = safePage * WORKSPACE_FILES_PAGE_SIZE
                    val pageItems = allFiles.subList(startIdx, (startIdx + WORKSPACE_FILES_PAGE_SIZE).coerceAtMost(allFiles.size))
                    if (pageCount > 1) {
                        Text(
                            "共 ${allFiles.size} 份文件 · 第 ${safePage + 1} / $pageCount 页",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant
                        )
                    }
                    pageItems.forEach { row ->
                        val id = row.s("id")
                        key(id) {
                            WorkspaceFileButton(vm.store, id, row.s("name"), epoch, onOpenRecords, onOpenReport = onOpenReport) {
                                vm.action("atlas.deleteFile", obj("id" to id), "删除文件")
                            }
                        }
                    }
                    if (pageCount > 1) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = { page = (safePage - 1).coerceAtLeast(0) },
                                enabled = safePage > 0,
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("上一页") }
                            Text("${safePage + 1} / $pageCount", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                            OutlinedButton(
                                onClick = { page = (safePage + 1).coerceAtMost(pageCount - 1) },
                                enabled = safePage < pageCount - 1,
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("下一页") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceFileDialog(
    store: AtlasStore, id: String, name: String, epoch: Long, onDismiss: () -> Unit, onRemove: (() -> Unit)?,
    onOpenRecords: ((AnalysisRecordsRequest) -> Unit)?
) {
    val colors = MaterialTheme.colorScheme
    var retryNonce by remember(id) { mutableStateOf(0) }
    val preview = key(store, id, epoch, retryNonce) {
        val loaded by produceState<Result<WorkspaceFile>?>(null) {
            value = withContext(Dispatchers.IO) {
                try {
                    Result.success(store.renderWorkspaceFile(id))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failed: Exception) {
                    Result.failure(failed)
                }
            }
        }
        loaded
    }
    val file = preview?.getOrNull()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var exporting by remember { mutableStateOf(false) }
    var exportBytes by remember(id) { mutableStateOf<ByteArray?>(null) }
    var exportHash by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var pageIndex by rememberSaveable(id, epoch) { mutableStateOf(0) }
    var showCitationsDialog by remember(id) { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(file?.mime ?: "application/octet-stream")) { uri ->
        val bytes = exportBytes
        val expectedHash = exportHash
        exportBytes = null
        exportHash = null
        if (uri != null) scope.launch {
            exporting = true
            try {
                withContext(Dispatchers.IO) {
                    val snapshot = bytes ?: store.renderWorkspaceFile(id).bytes.also {
                        check(workspaceBytesHash(it) == expectedHash) { "预览数据已更新，请重新导出" }
                    }
                    val stream = context.contentResolver.openOutputStream(uri, "wt") ?: error("无法写入所选位置")
                    stream.use { it.write(snapshot) }
                }
                status = "文件已导出"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                status = failed.message ?: "导出失败"
            } finally {
                exporting = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!exporting) onDismiss() },
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AtlasIconBadge(AtlasSymbol.File, colors.primary, colors.primaryContainer, size = 34.dp, iconSize = 17.dp)
                Text(file?.name ?: name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when {
                    preview == null -> AtlasOrbitalProgressBar()
                    file == null -> {
                        Text(preview.exceptionOrNull()?.message ?: "暂时无法读取文件", color = colors.error)
                        OutlinedButton(onClick = { retryNonce++ }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("重试")
                        }
                    }
                    file.text -> {
                        val content = remember(file) { file.bytes.toString(Charsets.UTF_8) }
                        val pages = remember(content, file.citations) {
                            sliceWorkspacePages(content.length, file.citations, text = content)
                        }
                        val safePage = pageIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
                        if (safePage != pageIndex) {
                            LaunchedEffect(safePage) { pageIndex = safePage }
                        }
                        val pageRange = pages[safePage]
                        val pageText = remember(content, pageRange) {
                            if (content.isEmpty()) "" else content.substring(pageRange.first, pageRange.last + 1)
                        }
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
                        val pageCitations = remember(file.citations, pageRange) {
                            file.citations.filter { it.start >= pageRange.first && it.end <= pageRange.last + 1 }
                        }
                        val linked = buildAnnotatedString {
                            append(pageText.ifEmpty { "空文件" })
                            if (onOpenRecords != null && pageText.isNotEmpty()) {
                                pageCitations.forEach { citation ->
                                    val localStart = citation.start - pageRange.first
                                    val localEnd = citation.end - pageRange.first
                                    if (localStart in 0 until localEnd && localEnd <= length) {
                                        addLink(LinkAnnotation.Clickable("evidence:${citation.start}", styles = linkStyles, linkInteractionListener = {
                                            onDismiss()
                                            onOpenRecords(citation.request)
                                        }), localStart, localEnd)
                                    }
                                }
                            }
                        }
                        if (onOpenRecords != null && file.citations.isNotEmpty()) {
                            Text(
                                "共 ${file.citations.size} 处依据，可点击高亮文字或下方按钮查看原始记录",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.primary
                            )
                        }
                        if (pages.size > 1) {
                            Text(
                                "第 ${safePage + 1} / ${pages.size} 页（字符 ${pageRange.first + 1}–${pageRange.last + 1} / 共 ${content.length}）",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                        SelectionContainer { Text(linked, style = MaterialTheme.typography.bodyMedium) }
                        if (pages.size > 1) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedButton(
                                    onClick = { pageIndex = (safePage - 1).coerceAtLeast(0) },
                                    enabled = safePage > 0,
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("workspace-page-prev")
                                ) { Text("上一页") }
                                Text("${safePage + 1} / ${pages.size}", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                                OutlinedButton(
                                    onClick = { pageIndex = (safePage + 1).coerceAtMost(pages.size - 1) },
                                    enabled = safePage < pages.size - 1,
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("workspace-page-next")
                                ) { Text("下一页") }
                            }
                        }
                        if (onOpenRecords != null && file.citations.isNotEmpty()) {
                            OutlinedButton(
                                onClick = {
                                    if (file.citations.size == 1) {
                                        onDismiss()
                                        onOpenRecords(file.citations.single().request)
                                    } else {
                                        showCitationsDialog = true
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("workspace-evidence-list")
                            ) {
                                Text(
                                    if (file.citations.size == 1) "查看原始依据记录"
                                    else "查看全部依据（${file.citations.size} 项）"
                                )
                            }
                        }
                    }
                    else -> Text("${file.mime} · ${file.bytes.size} 字节", style = MaterialTheme.typography.bodyMedium)
                }
                if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall, color = colors.primary)
                if (onRemove != null) TextButton(
                    onClick = { onRemove(); onDismiss() },
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                ) { Text("删除文件") }
            }
        },
        confirmButton = {
            Button(enabled = file != null && !exporting && exportHash == null, onClick = {
                file?.let {
                    exportBytes = it.bytes
                    exportHash = workspaceBytesHash(it.bytes)
                    status = ""
                    export.launch(it.name)
                }
            }) { Text("导出") }
        },
        dismissButton = { TextButton(enabled = !exporting, onClick = onDismiss) { Text("关闭") } }
    )
    if (showCitationsDialog && file != null && onOpenRecords != null) {
        AlertDialog(
            onDismissRequest = { showCitationsDialog = false },
            shape = MaterialTheme.shapes.large,
            containerColor = colors.surface,
            title = { Text("全部报告依据（${file.citations.size} 项）") },
            text = {
                val content = remember(file) { file.bytes.toString(Charsets.UTF_8) }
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
                                    onDismiss()
                                    onOpenRecords(citation.request)
                                }
                                .padding(horizontal = 4.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    "${index + 1}. $label",
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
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
