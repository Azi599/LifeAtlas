package com.lifeatlas.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.lifeatlas.app.attachment.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun isQuickMetric(metric: JSONObject): Boolean {
    val type = metric.s("type")
    if ((type.isNotBlank() && type != "METRIC") || metric.optInt("archived") != 0 || metric.s("status") == "HIDDEN") {
        return false
    }
    val config = JSONObject(metric.s("config", "{}"))
    if (config.s("kind") == "EVENT") return false
    if (config.s("role") == "accountChange") return false
    return !config.has("expression") && config.optJSONArray("fields")?.objects().orEmpty().none { it.optBoolean("required") }
}

@Composable
internal fun HomeQuickMetrics(
    metrics: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    onMore: () -> Unit,
    onManage: () -> Unit = onMore,
    maxVisible: Int = 6
) {
    if (metrics.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val haptics = rememberAtlasHaptics()
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        metrics.take(maxVisible).forEach { (id, label) ->
            val interactionSource = remember { MutableInteractionSource() }
            AssistChip(
                onClick = {
                    haptics()
                    onSelect(id)
                },
                interactionSource = interactionSource,
                modifier = Modifier.atlasPressScale(interactionSource, pressedScale = 0.94f),
                label = {
                    Text(
                        label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 132.dp),
                        style = MaterialTheme.typography.labelLarge
                    )
                },
                leadingIcon = { AtlasGlyph(AtlasSymbol.Plus, colors.primary, size = 14.dp) },
                shape = RoundedCornerShape(18.dp),
                colors = AssistChipDefaults.assistChipColors(
                    containerColor = colors.surface.copy(alpha = 0.88f),
                    labelColor = colors.onSurface
                ),
                border = BorderStroke(1.dp, colors.outlineVariant)
            )
        }
        if (metrics.size > maxVisible) AtlasIconButton(AtlasSymbol.More, "更多快捷记录", onMore)
        AtlasIconButton(AtlasSymbol.Filter, "管理快捷记录", onManage)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HomeMessage(
    text: String,
    onCopy: (() -> Unit)? = null,
    onEditResend: ((String) -> Unit)? = null,
    starred: Boolean = false,
    onToggleStar: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val clipboard = LocalClipboardManager.current
    val haptics = rememberAtlasHaptics()
    val hasMenu = onCopy != null || onEditResend != null || onToggleStar != null || onDelete != null
    var menuOpen by remember { mutableStateOf(false) }
    val bubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp)
    BoxWithConstraints(
        Modifier.fillMaxWidth().atlasEntrance(key = text.hashCode(), offsetYDp = 8f),
        contentAlignment = Alignment.CenterEnd
    ) {
        val bubbleMaxWidth = maxWidth * .88f
        Box {
            androidx.compose.material3.Surface(
                modifier = Modifier
                    .widthIn(max = bubbleMaxWidth)
                    .then(
                        if (hasMenu) Modifier.clip(bubbleShape).combinedClickable(
                            onClick = {},
                            onLongClick = {
                                haptics()
                                menuOpen = true
                            }
                        ) else Modifier
                    ),
                shape = bubbleShape,
                color = Color.Transparent,
                contentColor = colors.onPrimaryContainer,
                border = BorderStroke(
                    width = 0.9.dp,
                    color = colors.primary.copy(alpha = if (tokens.dark) 0.28f else 0.16f)
                )
            ) {
                Box(
                    Modifier.background(
                        Brush.linearGradient(
                            listOf(
                                colors.primaryContainer,
                                colors.primaryContainer.copy(alpha = 0.92f),
                                tokens.dawnGlow.copy(alpha = if (tokens.dark) 0.18f else 0.20f)
                            )
                        )
                    )
                ) {
                    if (hasMenu) {
                        Text(
                            text,
                            Modifier.padding(horizontal = 15.dp, vertical = 11.dp),
                            style = MaterialTheme.typography.bodyLarge
                        )
                    } else {
                        SelectionContainer {
                            Text(
                                text,
                                Modifier.padding(horizontal = 15.dp, vertical = 11.dp),
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                }
            }
            if (hasMenu) {
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("复制文字") },
                        onClick = {
                            menuOpen = false
                            clipboard.setText(AnnotatedString(text))
                            onCopy?.invoke()
                        }
                    )
                    if (onEditResend != null) {
                        DropdownMenuItem(
                            text = { Text("编辑重发") },
                            onClick = {
                                menuOpen = false
                                onEditResend(text)
                            }
                        )
                    }
                    if (onToggleStar != null) {
                        DropdownMenuItem(
                            text = { Text(if (starred) "取消收藏" else "收藏此轮") },
                            onClick = {
                                menuOpen = false
                                onToggleStar()
                            }
                        )
                    }
                    if (onDelete != null) {
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("删除此轮", color = colors.error) },
                            onClick = {
                                menuOpen = false
                                onDelete()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun HomeAttachmentGalleryOrCount(
    attachments: List<ChatAttachment>,
    onPreviewImage: (String) -> Unit
) {
    var detailDialog by remember { mutableStateOf<ChatAttachment?>(null) }
    if (detailDialog != null) {
        AttachmentDetailDialog(detailDialog!!) { detailDialog = null }
    }
    val images = attachments.filter { it.isImage }
    val nonImages = attachments.filter { !it.isImage }
    if (images.isNotEmpty()) {
        HomeImageGalleryOrCount(images.map { it.localPath ?: it.uri }, images.size, onPreviewImage)
    }
    if (nonImages.isNotEmpty()) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(vertical = 4.dp)
            ) {
                itemsIndexed(nonImages) { _, att ->
                    FilePillItem(attachment = att, onClick = { detailDialog = att })
                }
            }
        }
    }
}

@Composable
internal fun HomeRequestMessages(
    request: HomeRequest,
    onPreviewImage: (String) -> Unit = {},
    onCopyMessage: (() -> Unit)? = null,
    onEditResend: ((String) -> Unit)? = null,
    starred: Boolean = false,
    onToggleStar: (() -> Unit)? = null,
    onDeleteTurn: (() -> Unit)? = null
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (request.attachments.isNotEmpty()) {
            HomeAttachmentGalleryOrCount(request.attachments, onPreviewImage)
        } else {
            HomeImageGalleryOrCount(request.images, request.imageCount, onPreviewImage)
        }
        if (request.input.isNotBlank()) HomeMessage(
            text = request.input,
            onCopy = onCopyMessage,
            onEditResend = onEditResend,
            starred = starred,
            onToggleStar = onToggleStar,
            onDelete = onDeleteTurn
        )
        request.exchanges.forEach { exchange ->
            if (exchange.s("question").isNotBlank()) Text(
                exchange.s("question"), Modifier.padding(horizontal = 2.dp), style = MaterialTheme.typography.bodyLarge
            )
            val exchangeAttachments = exchange.optJSONArray("attachments")?.let { arr ->
                (0 until arr.length()).mapNotNull { idx ->
                    arr.optJSONObject(idx)?.let { ChatAttachment.fromJson(it) }
                }
            }.orEmpty()
            if (exchangeAttachments.isNotEmpty()) {
                HomeAttachmentGalleryOrCount(exchangeAttachments, onPreviewImage)
            } else {
                val exchangeImages = exchange.optJSONArray("images")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                }.orEmpty()
                HomeImageGalleryOrCount(exchangeImages, exchange.optInt("imageCount"), onPreviewImage)
            }
            if (exchange.s("reply").isNotBlank()) HomeMessage(
                text = exchange.s("reply"),
                onCopy = onCopyMessage,
                onEditResend = onEditResend,
                starred = starred,
                onToggleStar = onToggleStar,
                onDelete = onDeleteTurn
            )
        }
    }
}

@Composable
internal fun HomeImageGalleryOrCount(
    images: List<String>,
    count: Int,
    onPreview: (String) -> Unit
) {
    val existingImages by produceState(initialValue = images, key1 = images) {
        if (images.isEmpty()) {
            value = emptyList()
        } else {
            value = withContext(Dispatchers.IO) {
                images.filter { path ->
                    runCatching {
                        val uri = ChatImageStore.parseUri(path)
                        if (uri.scheme == "file") {
                            val f = java.io.File(uri.path.orEmpty())
                            f.exists() || (path.isNotBlank() && java.io.File(path).exists())
                        } else true
                    }.getOrDefault(true)
                }
            }
        }
    }
    if (existingImages.isNotEmpty()) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(vertical = 4.dp)
            ) {
                itemsIndexed(existingImages) { idx, imgPath ->
                    Box(
                        Modifier
                            .size(60.dp)
                            .clip(MaterialTheme.shapes.small)
                            .clickable { onPreview(imgPath) }
                    ) {
                        ImageThumbnail(imgPath, idx + 1)
                    }
                }
            }
        }
    } else if (count > 0) {
        HomeImageMessage(count)
    }
}

@Composable
private fun HomeImageMessage(count: Int) {
    if (count > 0) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Card {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    AtlasGlyph(AtlasSymbol.Photo, MaterialTheme.colorScheme.primary, size = 17.dp)
                    Text("$count 张图片", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
internal fun EventMediaGallery(
    media: List<JSONObject>,
    onPreviewImage: (String) -> Unit,
    onEditCaption: ((JSONObject) -> Unit)? = null
) {
    if (media.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        itemsIndexed(media, key = { idx, item -> item.s("id").ifBlank { "$idx" } }) { idx, item ->
            val path = item.s("file_path").ifBlank { item.s("source_uri") }
            val slot = item.optInt("slot_index", idx + 1)
            val caption = item.s("caption").trim()
            OutlinedCard(
                modifier = Modifier
                    .width(146.dp)
                    .testTag("event-media-card-$slot")
            ) {
                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(94.dp)
                            .clip(MaterialTheme.shapes.small)
                            .background(colors.surfaceContainerHigh)
                            .clickable { if (path.isNotBlank()) onPreviewImage(path) }
                            .semantics { contentDescription = "查看第${slot}张照片" }
                            .testTag("event-media-thumb-$slot"),
                        contentAlignment = Alignment.Center
                    ) {
                        val context = LocalContext.current
                        val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
                            initialValue = ChatThumbnailCache.get(path),
                            path,
                            context
                        ) {
                            if (value == null && path.isNotBlank()) {
                                value = withContext(Dispatchers.IO) {
                                    ChatThumbnailCache.get(path) ?: ChatImageStore.decodeThumbnail(context, path, 220)
                                        ?.asImageBitmap()?.also { ChatThumbnailCache.put(path, it) }
                                }
                            }
                        }
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap!!,
                                contentDescription = "第${slot}张照片",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop
                            )
                        } else {
                            AtlasGlyph(AtlasSymbol.Photo, colors.onSurfaceVariant, size = 24.dp)
                        }
                    }
                    Text(
                        text = if (caption.isNotBlank()) "第${slot}张 · $caption" else "第${slot}张 · 待补充说明",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (caption.isNotBlank()) colors.onSurface else colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (onEditCaption != null) {
                        TextButton(
                            onClick = { onEditCaption(item) },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                            modifier = Modifier.heightIn(min = 28.dp)
                        ) {
                            Text(if (caption.isBlank()) "补说明" else "改说明", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ImagePreviewDialog(imagePath: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var scale by remember(imagePath) { mutableFloatStateOf(1f) }
    var offset by remember(imagePath) { mutableStateOf(Offset.Zero) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var loaded by remember(imagePath) { mutableStateOf(false) }
    val fullBitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, imagePath, context) {
        loaded = false
        value = withContext(Dispatchers.IO) {
            ChatImageStore.decodeFull(context, imagePath, 1600)?.asImageBitmap()
        }
        loaded = true
    }

    fun clampOffset(raw: Offset, s: Float): Offset {
        if (s <= 1.01f || viewport.width <= 0 || viewport.height <= 0) return Offset.Zero
        val maxX = viewport.width * (s - 1f) / 2f
        val maxY = viewport.height * (s - 1f) / 2f
        return Offset(raw.x.coerceIn(-maxX, maxX), raw.y.coerceIn(-maxY, maxY))
    }

    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        val nextScale = (scale * zoomChange).coerceIn(1f, 4f)
        val nextOffset = if (nextScale <= 1.02f) Offset.Zero else clampOffset(offset + panChange, nextScale)
        scale = nextScale
        offset = nextOffset
    }

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xF00D0C16))
                .systemBarsPadding()
                .testTag("image-preview-dialog")
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .onSizeChanged { viewport = it }
                    .transformable(state = transformState)
                    .pointerInput(imagePath) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.2f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                    offset = Offset.Zero
                                }
                            }
                        )
                    }
                    .pointerInput(imagePath, scale > 1.05f) {
                        if (scale > 1.05f) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                offset = clampOffset(offset + dragAmount, scale)
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                val bm = fullBitmap
                when {
                    bm != null -> {
                        Image(
                            bitmap = bm,
                            contentDescription = "图片内容（${bm.width}x${bm.height}）",
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                    translationX = offset.x
                                    translationY = offset.y
                                }
                                .testTag("image-preview-bitmap"),
                            contentScale = ContentScale.Fit
                        )
                    }
                    loaded -> {
                        Text(
                            "图片文件不可用或已被移除",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFFFB4AB)
                        )
                    }
                    else -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            AtlasThinkingOrb(size = 28.dp)
                            Text("正在加载图片…", style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.85f))
                        }
                    }
                }
            }
            // 顶部极简沉浸浮条
            Row(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = Color.Black.copy(alpha = 0.45f)
                ) {
                    Text(
                        if (scale > 1.05f) "图片预览 · ${"%.1f".format(scale)}x" else "双指缩放或双击放大",
                        Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.9f)
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        onClick = {
                            if (scale > 1.2f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = 2.5f
                                offset = Offset.Zero
                            }
                        },
                        shape = RoundedCornerShape(20.dp),
                        color = Color.Black.copy(alpha = 0.48f),
                        modifier = Modifier.testTag("image-preview-zoom")
                    ) {
                        Text(
                            if (scale > 1.2f) "还原 1x" else "放大 2.5x",
                            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White
                        )
                    }
                    Surface(
                        onClick = onDismiss,
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.48f),
                        modifier = Modifier.size(36.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            AtlasGlyph(AtlasSymbol.Close, Color.White, size = 18.dp, contentDescription = "关闭预览")
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HomeFeedback(
    message: String,
    error: Boolean,
    busy: Boolean,
    onUndo: (() -> Unit)? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val isSuccess = !error && !busy && (
        message.startsWith("已保存") || message.startsWith("已更新") ||
            message.startsWith("记录已更新") || message.endsWith("完成")
        )
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        when {
            busy -> AtlasThinkingOrb(size = 20.dp)
            isSuccess -> Box(
                Modifier.size(20.dp).background(colors.primaryContainer, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                AtlasGlyph(AtlasSymbol.Check, colors.primary, size = 12.dp)
            }
        }
        Text(
            message,
            Modifier
                .weight(1f, fill = false)
                .testTag("command-status")
                .semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
            color = if (error) colors.error else colors.onSurfaceVariant
        )
        if (onUndo != null && !busy && !error) {
            TextButton(onClick = onUndo, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
                Text("撤销")
            }
        } else if (!actionLabel.isNullOrBlank() && onAction != null && !busy && !error) {
            TextButton(onClick = onAction, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
                Text(actionLabel)
            }
        }
    }
}

/**
 * 推理进行中的实时思考过程微卡片（支持 GPT Responses API 分段 Markdown 思考摘要、实时提取当前思考章节标题与运行秒表；
 * 当正文已开始流式输出时自动优雅收折为单行「已完成思考」，让视线自然聚焦在回复正文上）。
 */
@Composable
internal fun LiveThinkingPanel(
    reasoning: String,
    stage: String,
    thinkingDone: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    var expanded by remember { mutableStateOf(!thinkingDone) }
    var elapsedSec by remember { mutableIntStateOf(0) }
    LaunchedEffect(thinkingDone) {
        if (thinkingDone) {
            expanded = false
        } else {
            val startMs = System.currentTimeMillis()
            while (true) {
                kotlinx.coroutines.delay(1000L)
                elapsedSec = ((System.currentTimeMillis() - startMs) / 1000L).toInt().coerceAtLeast(1)
            }
        }
    }
    val latestHeadline = remember(reasoning) { extractLatestThinkingHeadline(reasoning) }
    val headerLabel = when {
        thinkingDone -> if (elapsedSec > 0) "已完成思考 · ${elapsedSec}s" else "已完成思考"
        latestHeadline.isNotBlank() -> if (elapsedSec > 0) "$latestHeadline · ${elapsedSec}s" else latestHeadline
        else -> {
            val base = stage.ifBlank { "深度思考中…" }.trimEnd('…', '.')
            if (elapsedSec > 0) "$base · ${elapsedSec}s" else "${base}…"
        }
    }
    val scroll = rememberScrollState()
    LaunchedEffect(reasoning.length) {
        if (expanded) scroll.scrollTo(scroll.maxValue)
    }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("live-thinking-panel"),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerLow.copy(alpha = 0.86f),
        border = BorderStroke(1.dp, tokens.controlBorder)
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (thinkingDone) {
                    AtlasGlyph(AtlasSymbol.Ai, colors.primary, size = 15.dp)
                } else {
                    AtlasThinkingOrb(size = 18.dp)
                }
                Text(
                    headerLabel,
                    modifier = Modifier.weight(1f).testTag("command-status"),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (thinkingDone) colors.onSurfaceVariant else colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    if (expanded) "收起" else "展开",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant
                )
            }
            AnimatedVisibility(
                visible = expanded && reasoning.isNotBlank(),
                enter = fadeIn(tween(180)) + expandVertically(tween(220)),
                exit = fadeOut(tween(150)) + shrinkVertically(tween(180))
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        Modifier
                            .width(2.dp)
                            .fillMaxHeight()
                            .background(colors.primary.copy(alpha = 0.35f), RoundedCornerShape(2.dp))
                    )
                    Column(Modifier.weight(1f).verticalScroll(scroll)) {
                        ChatMarkdownText(
                            markdown = reasoning.trim(),
                            selectable = false,
                            streaming = !thinkingDone,
                            compact = true,
                            muted = true
                        )
                    }
                }
            }
        }
    }
}

/**
 * 回复正文实时流式呈现块：复用构成主义 Markdown 排版引擎，逐字铺开不闪烁。
 */
@Composable
internal fun LiveStreamingAnswerBlock(text: String) {
    if (text.isBlank()) return
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp, vertical = 4.dp)
            .testTag("live-streaming-answer")
    ) {
        ChatMarkdownText(markdown = text, selectable = false, streaming = true)
    }
}

@Composable
internal fun HomeComposer(
    state: AtlasState,
    focusRequester: FocusRequester,
    onDraft: (String) -> Unit,
    onImage: () -> Unit,
    onRemoveImage: (String) -> Unit,
    onSendImages: (Boolean) -> Unit,
    onStopImage: () -> Unit,
    onStopRequest: () -> Unit,
    onCloseQuickRecord: () -> Unit,
    onQuickFieldDraft: (String, String) -> Unit = { _, _ -> },
    quickAccountOptions: List<String> = emptyList(),
    onQuickAccount: (String) -> Unit = {},
    onTakePhoto: () -> Unit = {},
    onPickFiles: () -> Unit = {},
    onRemoveAttachment: (String) -> Unit = onRemoveImage,
    onPreviewImage: (String) -> Unit = {},
    onSend: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAtlasTokens.current
    val haptics = rememberAtlasHaptics()
    val background = colors.surface
    val replying = state.pending?.has("question") == true
    val draftAttachments = if (replying) state.replyAttachments else state.attachments
    val draftImages = if (replying) state.replyImages else state.images
    val attachments = draftImages
    val quick = state.quickMetricId.isNotBlank() && !replying && draftImages.isEmpty() && draftAttachments.isEmpty()
    val isActivityQuick = quick && state.quickMetricId.startsWith("activity:")
    val text = when {
        quick && !isActivityQuick -> state.quickDraft
        replying -> state.reply
        else -> state.draft
    }
    val stopping = state.canStopRequest || state.processingImage
    val hasAttachments = draftAttachments.isNotEmpty() || attachments.isNotEmpty()
    val sendsAttachments = text.isBlank() && !quick && hasAttachments
    val sendsPhotos = text.isBlank() && !quick && attachments.isNotEmpty()
    val sendLabel = when {
        stopping -> "停止"
        quick -> "保存数值"
        replying -> "回复"
        hasAttachments && text.isNotBlank() -> "发送内容"
        sendsAttachments -> if (draftAttachments.any { !it.isImage }) "发送附件" else "发送图片"
        else -> "发送文字"
    }
    val canSend = !state.busy && (stopping || sendsAttachments || (if (isActivityQuick) true else text.isNotBlank()))
    var imageMenu by remember { mutableStateOf(false) }
    var plusMenu by remember { mutableStateOf(false) }
    var detailAttachment by remember { mutableStateOf<ChatAttachment?>(null) }
    if (detailAttachment != null) {
        AttachmentDetailDialog(detailAttachment!!) { detailAttachment = null }
    }

    val activityName = if (isActivityQuick) state.quickMetricId.removePrefix("activity:") else ""
    val actDef = if (isActivityQuick) state.activityDefinitions.firstOrNull { it.s("activity") == activityName } else null
    val dims = actDef?.let(::parseActivityDimensions).orEmpty()
    val activityFocusRequesters = remember(dims) { dims.associate { it.role to FocusRequester() } }
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(isActivityQuick, state.quickFocusedRole, dims) {
        if (isActivityQuick && state.quickFocusedRole.isNotBlank() && dims.any { it.role == state.quickFocusedRole }) {
            withFrameNanos { }
            activityFocusRequesters[state.quickFocusedRole]?.requestFocus()
            keyboardController?.show()
        }
    }
    LaunchedEffect(isActivityQuick, state.quickMetricId, dims) {
        if (isActivityQuick && state.quickFocusedRole.isBlank() && dims.isNotEmpty()) {
            withFrameNanos { }
            activityFocusRequesters[dims.first().role]?.requestFocus()
            keyboardController?.show()
        }
    }

    // 输入胶囊活跃态光晕与发件按钮物理弹跃
    val composerEngaged = canSend || stopping || quick || replying || hasAttachments
    val sendScale by animateFloatAsState(
        targetValue = if (canSend || stopping) 1f else 0.94f,
        animationSpec = AtlasSprings.BouncyFloat,
        label = "send-active-scale"
    )
    val sendBg by animateColorAsState(
        targetValue = when {
            stopping -> colors.tertiary
            canSend -> colors.primary
            else -> colors.surfaceContainerHighest
        },
        animationSpec = tween(180),
        label = "send-bg"
    )
    val sendFg by animateColorAsState(
        targetValue = when {
            stopping -> colors.onTertiary
            canSend -> colors.onPrimary
            else -> colors.onSurfaceVariant
        },
        animationSpec = tween(180),
        label = "send-fg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (composerEngaged) colors.primary else tokens.controlBorder,
        animationSpec = tween(200),
        label = "composer-border"
    )

    androidx.compose.material3.Surface(
        modifier = Modifier.fillMaxWidth(),
        color = background,
        contentColor = colors.onSurface,
        shape = MaterialTheme.shapes.extraLarge,
        shadowElevation = if (tokens.dark) 0.dp else 4.dp,
        border = BorderStroke(if (composerEngaged) 1.5.dp else 1.dp, borderColor)
    ) {
        CompositionLocalProvider(LocalAtlasBackground provides background) {
            Column(Modifier.padding(horizontal = 6.dp, vertical = 6.dp)) {
                AnimatedVisibility(
                    visible = quick,
                    enter = expandVertically(AtlasSprings.FluidIntSize) + fadeIn(),
                    exit = shrinkVertically(AtlasSprings.FluidIntSize) + fadeOut()
                ) {
                    Column {
                        if (isActivityQuick) {
                            Row(
                                Modifier.fillMaxWidth().padding(start = 12.dp, top = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                AtlasGlyph(AtlasSymbol.Entry, colors.primary, size = 17.dp, accentFill = true)
                                Text(activityName, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = colors.primary)
                                AtlasIconButton(AtlasSymbol.Close, "取消快捷记录", onCloseQuickRecord, enabled = !state.busy)
                            }
                            if (state.quickError.isNotBlank()) Text(
                                state.quickError, Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.bodySmall, color = colors.error
                            )
                        } else {
                            val metric = state.objects.firstOrNull { it.s("id") == state.quickMetricId }
                            val unit = metric?.let { PlanReview.unit(it) }.orEmpty()
                            val metricConfig = remember(metric?.s("id"), metric?.s("config")) {
                                metric?.let { runCatching { JSONObject(it.s("config", "{}")) }.getOrNull() }
                            }
                            val isQuickCashflow = metricConfig != null &&
                                metricConfig.s("role") in setOf("income", "expense") &&
                                Units.currency(metricConfig.s("unit")) == "CNY"
                            Row(
                                Modifier.fillMaxWidth().padding(start = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                AtlasGlyph(AtlasSymbol.Entry, colors.primary, size = 17.dp, accentFill = true)
                                Text(
                                    listOf(metric?.s("title") ?: "快捷记录", unit).filter(String::isNotBlank).joinToString(" · "),
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colors.primary
                                )
                                AtlasIconButton(AtlasSymbol.Close, "取消快捷记录", onCloseQuickRecord, enabled = !state.busy)
                            }
                            if (isQuickCashflow && quickAccountOptions.isNotEmpty()) {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(start = 12.dp, end = 8.dp, bottom = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        if (metricConfig?.s("role") == "income") "入账" else "扣款",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant
                                    )
                                    quickAccountOptions.forEach { accName ->
                                        val selected = state.quickAccount == accName
                                        FilterChip(
                                            selected = selected,
                                            onClick = { onQuickAccount(accName) },
                                            enabled = !state.busy,
                                            label = { Text(accName, style = MaterialTheme.typography.labelSmall) },
                                            modifier = Modifier.height(30.dp).testTag("quick-account-$accName")
                                        )
                                    }
                                    FilterChip(
                                        selected = state.quickAccount.isBlank(),
                                        onClick = { onQuickAccount("") },
                                        enabled = !state.busy,
                                        label = { Text("不绑账户", style = MaterialTheme.typography.labelSmall) },
                                        modifier = Modifier.height(30.dp).testTag("quick-account-none")
                                    )
                                }
                            }
                            if (state.quickError.isNotBlank()) Text(
                                state.quickError, Modifier.padding(horizontal = 12.dp),
                                style = MaterialTheme.typography.bodySmall, color = colors.error
                            )
                        }
                    }
                }
                if (draftAttachments.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 7.dp, end = 6.dp, top = 3.dp, bottom = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ComposerAttachmentBar(
                            attachments = draftAttachments,
                            modifier = Modifier.weight(1f),
                            onRemove = if (state.busy) null else ({ att -> onRemoveAttachment(att.id) }),
                            onPreviewImage = { att -> onPreviewImage(att.localPath ?: att.uri) },
                            onViewDetail = { att -> detailAttachment = att }
                        )
                        if (draftAttachments.size > 1) Text(
                            "${draftAttachments.size} 个",
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                } else if (attachments.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 7.dp, end = 6.dp, top = 3.dp, bottom = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ComposerAttachments(attachments, Modifier.weight(1f), onRemove = onRemoveImage.takeUnless { state.busy })
                        if (!replying && !sendsPhotos) Box {
                            AssistChip(
                                onClick = { imageMenu = true },
                                label = { Text("识别 ${attachments.size} 张") },
                                enabled = !state.busy,
                                shape = MaterialTheme.shapes.large
                            )
                            DropdownMenu(
                                expanded = imageMenu && !state.busy,
                                onDismissRequest = { imageMenu = false },
                                shape = MaterialTheme.shapes.medium,
                                containerColor = colors.surface,
                                border = BorderStroke(1.dp, colors.outlineVariant)
                            ) {
                                DropdownMenuItem(text = { Text("仅识别图片") }, onClick = {
                                    imageMenu = false
                                    onSendImages(false)
                                })
                                DropdownMenuItem(text = { Text("用文字说明图片") }, onClick = {
                                    imageMenu = false
                                    onSendImages(true)
                                })
                            }
                        } else if (attachments.size > 1) Text(
                            "${attachments.size} 张",
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (!quick) {
                        Box {
                            AtlasIconButton(AtlasSymbol.Plus, "添加拍照、图片或文件", { plusMenu = true }, enabled = !state.busy)
                            AttachmentPlusMenu(
                                expanded = plusMenu && !state.busy,
                                onDismissRequest = { plusMenu = false },
                                onTakePhoto = onTakePhoto,
                                onPickImages = onImage,
                                onPickFiles = onPickFiles
                            )
                        }
                    }
                    if (isActivityQuick) {
                        Column(
                            Modifier.weight(1f).padding(start = 8.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            dims.forEachIndexed { index, dim ->
                                val fieldValue = state.quickFieldDrafts[dim.role].orEmpty()
                                val requester = activityFocusRequesters[dim.role] ?: remember { FocusRequester() }
                                val isLast = index == dims.size - 1
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 40.dp)
                                        .background(colors.surfaceContainerLow, MaterialTheme.shapes.small)
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        dim.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.onSurfaceVariant,
                                        modifier = Modifier.widthIn(min = 28.dp)
                                    )
                                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                        if (fieldValue.isEmpty()) {
                                            Text(
                                                "数字",
                                                color = colors.onSurfaceVariant,
                                                style = MaterialTheme.typography.bodyMedium
                                            )
                                        }
                                        BasicTextField(
                                            value = fieldValue,
                                            onValueChange = { onQuickFieldDraft(dim.role, it) },
                                            enabled = !state.busy,
                                            modifier = Modifier.fillMaxWidth().focusRequester(requester)
                                                .testTag("quick-field-${dim.role}")
                                                .semantics { contentDescription = "${dim.label}数值" },
                                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                                            cursorBrush = SolidColor(colors.primary),
                                            keyboardOptions = KeyboardOptions(
                                                keyboardType = KeyboardType.Decimal,
                                                imeAction = if (isLast) ImeAction.Done else ImeAction.Next
                                            ),
                                            keyboardActions = KeyboardActions(
                                                onDone = { if (canSend) onSend() },
                                                onNext = {
                                                    if (!isLast) {
                                                        activityFocusRequesters[dims[index + 1].role]?.requestFocus()
                                                    }
                                                }
                                            ),
                                            singleLine = true
                                        )
                                    }
                                    Text(
                                        dim.unit,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.primary
                                    )
                                }
                            }
                        }
                    } else {
                        LaunchedEffect(quick, state.quickMetricId) {
                            if (quick) {
                                withFrameNanos { }
                                focusRequester.requestFocus()
                                keyboardController?.show()
                            }
                        }
                        val placeholder = if (quick) "输入数值" else if (replying) "补充一句…" else "记点什么，或问一问"
                        BasicTextField(
                            value = text,
                            onValueChange = onDraft,
                            enabled = !state.busy,
                            modifier = Modifier.weight(1f).focusRequester(focusRequester).testTag("command-input")
                                .semantics {
                                    contentDescription = if (quick) "输入数值" else if (replying) "补充内容" else "输入内容"
                                },
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                            cursorBrush = SolidColor(colors.primary),
                            keyboardOptions = if (quick) KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done)
                            else KeyboardOptions(imeAction = ImeAction.Default),
                            keyboardActions = KeyboardActions(onDone = { if (quick && canSend) onSend() }),
                            singleLine = quick,
                            minLines = 1,
                            maxLines = if (quick) 1 else 4,
                            decorationBox = { field ->
                                Box(
                                    Modifier.heightIn(min = 48.dp)
                                        .padding(start = if (quick) 12.dp else 2.dp, end = 2.dp, top = 11.dp, bottom = 11.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    if (text.isEmpty()) Text(
                                        placeholder,
                                        color = colors.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodyLarge
                                    )
                                    field()
                                }
                            }
                        )
                    }
                    val sendInteraction = remember { MutableInteractionSource() }
                    FilledIconButton(
                        onClick = {
                            haptics()
                            when {
                                state.processingImage -> onStopImage()
                                stopping -> onStopRequest()
                                else -> onSend()
                            }
                        },
                        enabled = canSend || stopping,
                        interactionSource = sendInteraction,
                        modifier = Modifier
                            .size(48.dp)
                            .graphicsLayer {
                                scaleX = sendScale
                                scaleY = sendScale
                            }
                            .atlasPressScale(sendInteraction, pressedScale = 0.88f)
                            .testTag("command-send")
                            .semantics { contentDescription = sendLabel },
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = sendBg,
                            contentColor = sendFg,
                            disabledContainerColor = colors.surfaceContainerHighest,
                            disabledContentColor = colors.onSurfaceVariant
                        )
                    ) { AtlasGlyph(if (stopping) AtlasSymbol.Stop else AtlasSymbol.Send) }
                }
            }
        }
    }
}

@Composable
internal fun ComposerAttachments(
    images: List<DraftImage>, modifier: Modifier = Modifier, onRemove: ((String) -> Unit)? = null
) {
    LazyRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(images, key = { _, image -> image.uri }) { index, image ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                ImageThumbnail(image.uri, index + 1)
                if (onRemove != null) {
                    AtlasIconButton(
                        symbol = AtlasSymbol.Close,
                        label = "移除第 ${index + 1} 张图片",
                        onClick = { onRemove(image.uri) }
                    )
                }
            }
        }
    }
}

@Composable
private fun ImageThumbnail(
    image: String, number: Int
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val thumbnail by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        initialValue = ChatThumbnailCache.get(image),
        key1 = image,
        key2 = context
    ) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                val cached = ChatThumbnailCache.get(image)
                if (cached != null) return@withContext cached
                val bmp = ChatImageStore.decodeThumbnail(context, image, 132)
                bmp?.asImageBitmap()?.also { ChatThumbnailCache.put(image, it) }
            }
        }
    }
    Box(
        Modifier.size(54.dp).clip(MaterialTheme.shapes.small).background(colors.surfaceContainerHigh)
            .semantics { contentDescription = "第 $number 张图片" },
        contentAlignment = Alignment.Center
    ) {
        val preview = thumbnail
        if (preview != null) Image(
            preview,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop
        )
        else AtlasGlyph(AtlasSymbol.Photo, colors.onSurfaceVariant, size = 20.dp)
        Surface(
            Modifier.align(Alignment.BottomStart).padding(3.dp),
            color = colors.surface.copy(alpha = 0.92f),
            shape = MaterialTheme.shapes.extraSmall
        ) {
            Text(number.toString(), Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelSmall)
        }
    }
}
