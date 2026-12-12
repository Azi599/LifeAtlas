package com.lifeatlas.app.attachment

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lifeatlas.app.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 附件交互 UI 组件库：
 * 覆盖文件选择入口、草稿条目展示、多选与追加、单项删除、详情弹窗与状态提示
 */

@Composable
fun AttachmentPlusMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    onTakePhoto: () -> Unit = {},
    onPickImages: () -> Unit,
    onPickFiles: () -> Unit
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        shape = MaterialTheme.shapes.medium,
        containerColor = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        DropdownMenuItem(
            text = { Text("拍照") },
            leadingIcon = { AtlasGlyph(AtlasSymbol.Camera, size = 18.dp) },
            onClick = {
                onDismissRequest()
                onTakePhoto()
            }
        )
        DropdownMenuItem(
            text = { Text("图片") },
            leadingIcon = { AtlasGlyph(AtlasSymbol.Photo, size = 18.dp) },
            onClick = {
                onDismissRequest()
                onPickImages()
            }
        )
        DropdownMenuItem(
            text = { Text("文件") },
            leadingIcon = { AtlasGlyph(AtlasSymbol.File, size = 18.dp) },
            onClick = {
                onDismissRequest()
                onPickFiles()
            }
        )
    }
}

@Composable
fun ComposerAttachmentBar(
    attachments: List<ChatAttachment>,
    modifier: Modifier = Modifier,
    onRemove: ((ChatAttachment) -> Unit)? = null,
    onPreviewImage: ((ChatAttachment) -> Unit)? = null,
    onViewDetail: (ChatAttachment) -> Unit = {}
) {
    if (attachments.isEmpty()) return
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
    ) {
        itemsIndexed(attachments, key = { _, att -> att.id }) { index, item ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (item.isImage) {
                    ImageThumbnailItem(
                        attachment = item,
                        number = index + 1,
                        onClick = { (onPreviewImage ?: onViewDetail)(item) }
                    )
                } else {
                    FilePillItem(
                        attachment = item,
                        onClick = { onViewDetail(item) }
                    )
                }

                if (onRemove != null) {
                    IconButton(
                        onClick = { onRemove(item) },
                        modifier = Modifier
                            .size(48.dp)
                            .semantics { contentDescription = "移除附件：${item.name}" }
                    ) {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                            Box(Modifier.padding(5.dp)) {
                                AtlasGlyph(AtlasSymbol.Close, MaterialTheme.colorScheme.onSurface, size = 15.dp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ImageThumbnailItem(
    attachment: ChatAttachment,
    number: Int,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val imagePath = attachment.localPath ?: attachment.uri
    val thumbnail by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        initialValue = ChatThumbnailCache.get(imagePath),
        key1 = imagePath,
        key2 = context
    ) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                val cached = ChatThumbnailCache.get(imagePath)
                if (cached != null) return@withContext cached
                val bmp = ChatImageStore.decodeThumbnail(context, imagePath, 132)
                bmp?.asImageBitmap()?.also { ChatThumbnailCache.put(imagePath, it) }
            }
        }
    }

    Box(
        Modifier
            .size(52.dp)
            .clip(MaterialTheme.shapes.small)
            .background(colors.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .semantics { contentDescription = "第 $number 张图片：${attachment.name}" },
        contentAlignment = Alignment.Center
    ) {
        val preview = thumbnail
        if (preview != null) {
            Image(preview, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            AtlasGlyph(AtlasSymbol.Photo, colors.onSurfaceVariant, size = 20.dp)
        }
        Surface(
            Modifier.align(Alignment.BottomStart).padding(2.dp),
            color = colors.surface,
            shape = MaterialTheme.shapes.extraSmall
        ) {
            Text(number.toString(), Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
fun FilePillItem(
    attachment: ChatAttachment,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val (icon, tint) = when (attachment.category) {
        AttachmentCategory.TEXT_TABLE -> AtlasSymbol.File to colors.primary
        AttachmentCategory.TEXT_DOCUMENT -> AtlasSymbol.File to colors.secondary
        AttachmentCategory.WORD_DOCUMENT -> AtlasSymbol.File to colors.primary
        AttachmentCategory.PDF_DOCUMENT -> AtlasSymbol.File to colors.error
        AttachmentCategory.UNSUPPORTED -> AtlasSymbol.File to colors.outline
        AttachmentCategory.IMAGE -> AtlasSymbol.Photo to colors.primary
    }

    Surface(
        modifier = Modifier
            .height(52.dp)
            .widthIn(max = 160.dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onClick),
        color = colors.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp
    ) {
        Row(
            Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                Modifier
                    .size(32.dp)
                    .background(colors.surfaceContainerHighest, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                AtlasGlyph(icon, tint, size = 16.dp)
            }

            Column(Modifier.weight(1f, fill = false)) {
                Text(
                    text = attachment.name,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = attachment.formattedSize(),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                    if (attachment.readingStatus == ReadingStatus.UNSUPPORTED) {
                        Text(
                            text = "不可读",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error
                        )
                    } else if (attachment.readingStatus == ReadingStatus.SUCCESS) {
                        Text(
                            text = "已读取",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.primary
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun AttachmentDetailDialog(
    attachment: ChatAttachment,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AtlasGlyph(
                    if (attachment.isImage) AtlasSymbol.Photo else AtlasSymbol.File,
                    colors.primary,
                    size = 20.dp
                )
                Text(
                    text = attachment.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    color = colors.surfaceContainerLow,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("类型：${attachment.category.label} (.${attachment.extension})", style = MaterialTheme.typography.bodyMedium)
                        Text("大小：${attachment.formattedSize()} (${attachment.sizeBytes} 字节)", style = MaterialTheme.typography.bodyMedium)
                        Text("读取状态：${attachment.readingStatus.label}", style = MaterialTheme.typography.bodyMedium)
                        if (!attachment.extractedSummary.isNullOrBlank()) {
                            Text("摘要：${attachment.extractedSummary}", style = MaterialTheme.typography.bodyMedium, color = colors.primary)
                        }
                        if (!attachment.errorMessage.isNullOrBlank()) {
                            Text("异常提示：${attachment.errorMessage}", style = MaterialTheme.typography.bodySmall, color = colors.error)
                        }
                    }
                }

                if (!attachment.extractedText.isNullOrBlank()) {
                    Text("读取到的内容预览：", style = MaterialTheme.typography.labelLarge)
                    Surface(
                        color = colors.surfaceContainerHighest,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = attachment.extractedText,
                                modifier = Modifier
                                    .padding(8.dp)
                                    .verticalScroll(rememberScrollState()),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                } else if (!attachment.category.readable) {
                    Text(
                        "暂不支持提取文字内容",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}
