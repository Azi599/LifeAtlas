package com.lifeatlas.app.attachment

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import com.lifeatlas.app.ImageText
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * 附件文本与表格内容提取器
 * 优先支持日常文本、表格、Word、PDF及图片的真实文本提取
 * 无需引入大型外部依赖，保持轻量高效与内存安全
 */
object ChatAttachmentExtractor {
    const val MAX_EXTRACT_CHARS = 50_000 // 单个附件提取上限 50,000 字符，防内存溢出与上下文耗尽
    const val MAX_PDF_PAGES = 5 // PDF 渲染识别默认最多前 5 页

    data class ExtractionResult(
        val status: ReadingStatus,
        val text: String?,
        val summary: String,
        val errorMessage: String? = null
    )

    /**
     * 智能探测字节流的编码（支持 UTF-8, UTF-8 BOM, GB18030/GBK, UTF-16LE, UTF-16BE）
     */
    fun decodeTextWithAutoCharset(bytes: ByteArray): Pair<String, String> {
        if (bytes.isEmpty()) return "" to "UTF-8"

        // 1. 检查 BOM 头
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8) to "UTF-8-BOM"
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE) to "UTF-16LE"
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE) to "UTF-16BE"
        }

        // 2. 尝试无 BOM 的严格 UTF-8 解码
        try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString()
            return decoded to "UTF-8"
        } catch (_: Throwable) {
            // UTF-8 校验失败，回退到常见中文 Windows 编码 GB18030 (兼容 GBK/GB2312)
        }

        try {
            val gbkCharset = Charset.forName("GB18030")
            val decoder = gbkCharset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString()
            return decoded to "GB18030"
        } catch (_: Throwable) {
            // 回退到容错 UTF-8
        }

        return String(bytes, StandardCharsets.UTF_8) to "UTF-8(fallback)"
    }

    /**
     * 提取纯文本或代码文件内容
     */
    fun extractPlainText(input: InputStream): ExtractionResult {
        val bytes = input.readBytes()
        if (bytes.isEmpty()) {
            return ExtractionResult(ReadingStatus.SUCCESS, "", "空文本文件（0 字节）")
        }
        val (text, charsetName) = decodeTextWithAutoCharset(bytes)
        val lineCount = text.count { it == '\n' } + 1
        val truncated = text.take(MAX_EXTRACT_CHARS)
        val isTruncated = text.length > MAX_EXTRACT_CHARS
        val summary = if (isTruncated) {
            "纯文本文档（$charsetName），共 $lineCount 行，已截取前 $MAX_EXTRACT_CHARS 字"
        } else {
            "纯文本文档（$charsetName），共 $lineCount 行，${text.length} 字"
        }
        return ExtractionResult(ReadingStatus.SUCCESS, truncated, summary)
    }

    /**
     * 解析 CSV / TSV 表格数据
     */
    fun extractTableData(input: InputStream, isTsv: Boolean = false): ExtractionResult {
        val bytes = input.readBytes()
        if (bytes.isEmpty()) {
            return ExtractionResult(ReadingStatus.SUCCESS, "", "空表格文件（0 字节）")
        }
        val (rawText, charsetName) = decodeTextWithAutoCharset(bytes)
        val lines = rawText.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) {
            return ExtractionResult(ReadingStatus.SUCCESS, "", "空表格（无有效数据行）")
        }

        val delimiter = if (isTsv) '\t' else {
            val firstLine = lines.first()
            when {
                firstLine.count { it == ',' } >= firstLine.count { it == '\t' } && firstLine.count { it == ',' } >= firstLine.count { it == ';' } -> ','
                firstLine.count { it == '\t' } > firstLine.count { it == ',' } -> '\t'
                firstLine.count { it == ';' } > firstLine.count { it == ',' } -> ';'
                else -> ','
            }
        }

        val parsedRows = lines.take(200).map { line -> parseCsvLine(line, delimiter) }
        val header = parsedRows.firstOrNull().orEmpty()
        val totalRows = lines.size
        val dataRows = (totalRows - 1).coerceAtLeast(0)

        val sb = StringBuilder()
        sb.append("表格数据概览（").append(charsetName).append("，共 ").append(totalRows).append(" 行）：\n\n")

        if (header.isNotEmpty()) {
            sb.append("| ").append(header.joinToString(" | ")).append(" |\n")
            sb.append("| ").append(header.joinToString(" | ") { "---" }).append(" |\n")
            for (row in parsedRows.drop(1).take(50)) {
                val padded = if (row.size < header.size) row + List(header.size - row.size) { "" } else row.take(header.size)
                sb.append("| ").append(padded.joinToString(" | ")).append(" |\n")
            }
        }

        val fullText = sb.toString().take(MAX_EXTRACT_CHARS)
        val colSummary = if (header.isNotEmpty()) "，包含列：[${header.take(6).joinToString(", ")}]" else ""
        val summary = "表格文件（$charsetName），共 $dataRows 笔记录$colSummary"

        return ExtractionResult(ReadingStatus.SUCCESS, fullText, summary)
    }

    private fun parseCsvLine(line: String, delimiter: Char): List<String> {
        val result = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '\"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '\"') {
                        cur.append('\"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                c == delimiter && !inQuotes -> {
                    result.add(cur.toString().trim())
                    cur.clear()
                }
                else -> cur.append(c)
            }
            i++
        }
        result.add(cur.toString().trim())
        return result
    }

    /**
     * 解析 Word (.docx) 文件中的纯文本
     * 基于标准 ZipInputStream 与 XML 标签解析，无需第三方依赖
     */
    fun extractWordDocument(input: InputStream): ExtractionResult {
        return try {
            val zis = ZipInputStream(input)
            var entry: ZipEntry?
            var documentXml: String? = null
            while (zis.nextEntry.also { entry = it } != null) {
                if (entry?.name == "word/document.xml") {
                    documentXml = zis.readBytes().toString(StandardCharsets.UTF_8)
                    break
                }
            }
            if (documentXml.isNullOrBlank()) {
                ExtractionResult(ReadingStatus.FAILED, null, "无效的 Word 文档（缺少 document.xml）", "无法解析 docx 结构")
            } else {
                val text = extractTextFromDocxXml(documentXml)
                val paragraphs = text.count { it == '\n' } + 1
                val truncated = text.take(MAX_EXTRACT_CHARS)
                ExtractionResult(ReadingStatus.SUCCESS, truncated, "Word 文档，共 $paragraphs 个段落，${truncated.length} 字")
            }
        } catch (e: Exception) {
            ExtractionResult(ReadingStatus.FAILED, null, "Word 文档读取失败：${e.message}", e.message)
        }
    }

    fun extractTextFromDocxXml(xml: String): String {
        val sb = StringBuilder()
        val regex = Regex("<w:p(?:\\s[^>]*)?>.*?</w:p>", RegexOption.DOT_MATCHES_ALL)
        val textRegex = Regex("<w:t(?:\\s[^>]*)?>(.*?)</w:t>", RegexOption.DOT_MATCHES_ALL)

        val paragraphs = regex.findAll(xml)
        for (p in paragraphs) {
            val pXml = p.value
            val pText = StringBuilder()
            for (t in textRegex.findAll(pXml)) {
                val raw = t.groupValues[1]
                val decoded = raw.replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&apos;", "'")
                pText.append(decoded)
            }
            if (pText.isNotBlank()) {
                sb.append(pText.toString().trim()).append("\n")
            }
        }
        return sb.toString().trimEnd()
    }

    /**
     * 提取 PDF 文档内容：
     * Android 环境下调用 PdfRenderer 渲染页面至 Bitmap 并复用 ImageText(MLKit) OCR
     */
    suspend fun extractPdfDocument(context: Context, uri: Uri): ExtractionResult {
        return try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: return ExtractionResult(ReadingStatus.FAILED, null, "无法打开 PDF 文件描述符")

            pfd.use { descriptor ->
                val renderer = android.graphics.pdf.PdfRenderer(descriptor)
                try {
                    val pageCount = renderer.pageCount
                    if (pageCount == 0) {
                        return ExtractionResult(ReadingStatus.SUCCESS, "", "空 PDF 文档（0 页）")
                    }
                    ExtractionResult(
                        ReadingStatus.UNSUPPORTED,
                        null,
                        "PDF 文档共 $pageCount 页；当前已精简移除本地离线 OCR，请将关键页截图发给多模态 AI 直接识图，或导出文字/CSV/Word 附件读取"
                    )
                } finally {
                    renderer.close()
                }
            }
        } catch (e: Throwable) {
            ExtractionResult(ReadingStatus.FAILED, null, "PDF 读取失败：${e.message}", e.message)
        }
    }

    /**
     * 统一提取调度入口
     */
    suspend fun extract(context: Context, attachment: ChatAttachment): ChatAttachment {
        val stream = try {
            val path = attachment.localPath ?: attachment.uri
            ChatAttachmentStore.openStream(context, ChatAttachmentStore.parseUri(path))
        } catch (e: Exception) {
            return attachment.copy(
                readingStatus = ReadingStatus.FAILED,
                errorMessage = "打开文件失败：${e.message}"
            )
        }

        if (stream == null) {
            return attachment.copy(
                readingStatus = ReadingStatus.FAILED,
                errorMessage = "附件文件已不存在或不可读取"
            )
        }

        val result: ExtractionResult = stream.use { input ->
            when (attachment.category) {
                AttachmentCategory.TEXT_DOCUMENT -> extractPlainText(input)
                AttachmentCategory.TEXT_TABLE -> extractTableData(input, attachment.extension == "tsv")
                AttachmentCategory.WORD_DOCUMENT -> extractWordDocument(input)
                AttachmentCategory.PDF_DOCUMENT -> {
                    val uri = ChatAttachmentStore.parseUri(attachment.localPath ?: attachment.uri)
                    extractPdfDocument(context, uri)
                }
                AttachmentCategory.IMAGE -> {
                    ExtractionResult(ReadingStatus.SUCCESS, "", "图片已就绪，将由多模态 AI 直接识图")
                }
                AttachmentCategory.UNSUPPORTED -> {
                    ExtractionResult(
                        ReadingStatus.UNSUPPORTED,
                        null,
                        "文件格式（.${attachment.extension.uppercase(Locale.ROOT)}）暂不支持直接读取内容，已作为附件保留"
                    )
                }
            }
        }

        return attachment.copy(
            readingStatus = result.status,
            extractedText = result.text,
            extractedSummary = result.summary,
            errorMessage = result.errorMessage
        )
    }
}
