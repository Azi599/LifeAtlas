package com.lifeatlas.app.attachment

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ChatAttachmentExtractorTest {

    @Test
    fun testDecodeAutoCharsetUtf8() {
        val sample = "今天学习 Kotlin 3小时，阅读 1小时"
        val bytes = sample.toByteArray(StandardCharsets.UTF_8)
        val (text, charset) = ChatAttachmentExtractor.decodeTextWithAutoCharset(bytes)
        assertEquals(sample, text)
        assertEquals("UTF-8", charset)
    }

    @Test
    fun testDecodeAutoCharsetUtf8Bom() {
        val sample = "账单记录：早餐 15元"
        val contentBytes = sample.toByteArray(StandardCharsets.UTF_8)
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val withBom = bom + contentBytes

        val (text, charset) = ChatAttachmentExtractor.decodeTextWithAutoCharset(withBom)
        assertEquals(sample, text)
        assertEquals("UTF-8-BOM", charset)
    }

    @Test
    fun testDecodeAutoCharsetGbk() {
        val sample = "中文日常记账明细：交通费 20元"
        val gbkBytes = sample.toByteArray(Charset.forName("GB18030"))

        val (text, charset) = ChatAttachmentExtractor.decodeTextWithAutoCharset(gbkBytes)
        assertEquals(sample, text)
        assertEquals("GB18030", charset)
    }

    @Test
    fun testDecodeAutoCharsetUtf16Le() {
        val sample = "体重 65.5kg"
        val contentBytes = sample.toByteArray(StandardCharsets.UTF_16LE)
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val withBom = bom + contentBytes

        val (text, charset) = ChatAttachmentExtractor.decodeTextWithAutoCharset(withBom)
        assertEquals(sample, text)
        assertEquals("UTF-16LE", charset)
    }

    @Test
    fun testExtractEmptyFile() {
        val emptyStream = ByteArrayInputStream(ByteArray(0))
        val result = ChatAttachmentExtractor.extractPlainText(emptyStream)
        assertEquals(ReadingStatus.SUCCESS, result.status)
        assertEquals("", result.text)
        assertTrue(result.summary.contains("0 字节"))
    }

    @Test
    fun testExtractCsvTable() {
        val csv = """
            日期,项目,金额,账户
            2026-11-14,超市购物,"128.50",微信零钱
            2026-11-15,地铁充值,50,交通卡
            2026-11-16,午餐快餐,32,支付宝
        """.trimIndent()

        val stream = ByteArrayInputStream(csv.toByteArray(StandardCharsets.UTF_8))
        val result = ChatAttachmentExtractor.extractTableData(stream, isTsv = false)

        assertEquals(ReadingStatus.SUCCESS, result.status)
        assertNotNull(result.text)
        assertTrue(result.text!!.contains("| 日期 | 项目 | 金额 | 账户 |"))
        assertTrue(result.text!!.contains("128.50"))
        assertTrue(result.summary.contains("共 3 笔记录"))
        assertTrue(result.summary.contains("日期, 项目, 金额"))
    }

    @Test
    fun testExtractTsvTable() {
        val tsv = "时间\t事项\t时长\n09:00\t开会\t60分钟\n10:30\t编程\t120分钟"
        val stream = ByteArrayInputStream(tsv.toByteArray(StandardCharsets.UTF_8))
        val result = ChatAttachmentExtractor.extractTableData(stream, isTsv = true)

        assertEquals(ReadingStatus.SUCCESS, result.status)
        assertTrue(result.text!!.contains("| 时间 | 事项 | 时长 |"))
        assertTrue(result.summary.contains("共 2 笔记录"))
    }

    @Test
    fun testExtractSyntheticDocx() {
        // 创建合法的合成 docx ZIP 压缩包内存流
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            val xml = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                    <w:body>
                        <w:p><w:r><w:t>个人周度复盘与生活总结</w:t></w:r></w:p>
                        <w:p><w:r><w:t>本周总计锻炼 4 次，跑步 18km。</w:t></w:r></w:p>
                        <w:p><w:r><w:t>总支出 450 元，均在预算内。</w:t></w:r></w:p>
                    </w:body>
                </w:document>
            """.trimIndent()
            zos.write(xml.toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }

        val docxStream = ByteArrayInputStream(baos.toByteArray())
        val result = ChatAttachmentExtractor.extractWordDocument(docxStream)

        assertEquals(ReadingStatus.SUCCESS, result.status)
        assertNotNull(result.text)
        assertTrue(result.text!!.contains("个人周度复盘与生活总结"))
        assertTrue(result.text!!.contains("本周总计锻炼 4 次，跑步 18km。"))
        assertTrue(result.text!!.contains("总支出 450 元，均在预算内。"))
        assertTrue(result.summary.contains("共 3 个段落"))
    }

    @Test
    fun testTruncationOfExcessiveText() {
        val hugeText = "A".repeat(ChatAttachmentExtractor.MAX_EXTRACT_CHARS + 5000)
        val stream = ByteArrayInputStream(hugeText.toByteArray(StandardCharsets.UTF_8))
        val result = ChatAttachmentExtractor.extractPlainText(stream)

        assertEquals(ReadingStatus.SUCCESS, result.status)
        assertEquals(ChatAttachmentExtractor.MAX_EXTRACT_CHARS, result.text!!.length)
        assertTrue(result.summary.contains("已截取前"))
    }
}
