package com.lifeatlas.app.attachment

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ChatAttachmentModelTest {

    @Test
    fun testCategoryClassification() {
        assertEquals(AttachmentCategory.IMAGE, AttachmentCategory.fromExtension("jpg"))
        assertEquals(AttachmentCategory.IMAGE, AttachmentCategory.fromExtension(".PNG"))
        assertEquals(AttachmentCategory.IMAGE, AttachmentCategory.fromExtension("webp", "image/webp"))

        assertEquals(AttachmentCategory.TEXT_TABLE, AttachmentCategory.fromExtension("csv"))
        assertEquals(AttachmentCategory.TEXT_TABLE, AttachmentCategory.fromExtension("tsv", "text/tab-separated-values"))

        assertEquals(AttachmentCategory.TEXT_DOCUMENT, AttachmentCategory.fromExtension("txt"))
        assertEquals(AttachmentCategory.TEXT_DOCUMENT, AttachmentCategory.fromExtension("md"))
        assertEquals(AttachmentCategory.TEXT_DOCUMENT, AttachmentCategory.fromExtension("json", "application/json"))
        assertEquals(AttachmentCategory.TEXT_DOCUMENT, AttachmentCategory.fromExtension("log"))

        assertEquals(AttachmentCategory.WORD_DOCUMENT, AttachmentCategory.fromExtension("docx"))
        assertEquals(AttachmentCategory.PDF_DOCUMENT, AttachmentCategory.fromExtension("pdf"))

        assertEquals(AttachmentCategory.UNSUPPORTED, AttachmentCategory.fromExtension("zip"))
        assertEquals(AttachmentCategory.UNSUPPORTED, AttachmentCategory.fromExtension("apk"))
        assertEquals(AttachmentCategory.UNSUPPORTED, AttachmentCategory.fromExtension("mp3"))
        assertEquals(AttachmentCategory.UNSUPPORTED, AttachmentCategory.fromExtension("exe"))
    }

    @Test
    fun testFormattedSize() {
        val zero = ChatAttachment(uri = "test", name = "a.txt", sizeBytes = 0L)
        assertEquals("0 B", zero.formattedSize())

        val small = ChatAttachment(uri = "test", name = "a.txt", sizeBytes = 512L)
        assertEquals("512 B", small.formattedSize())

        val kb = ChatAttachment(uri = "test", name = "a.txt", sizeBytes = 1536L)
        assertEquals("1.5 KB", kb.formattedSize())

        val mb = ChatAttachment(uri = "test", name = "a.txt", sizeBytes = 1024 * 1024 * 3L)
        assertEquals("3.0 MB", mb.formattedSize())
    }

    @Test
    fun testJsonSerializationRoundTrip() {
        val original = ChatAttachment(
            id = "att-12345",
            uri = "content://media/external/file/42",
            name = "支出明细.csv",
            extension = "csv",
            mimeType = "text/csv",
            sizeBytes = 2048L,
            category = AttachmentCategory.TEXT_TABLE,
            localPath = "/data/user/0/app/files/chat_attachments/支出明细_abc.csv",
            readingStatus = ReadingStatus.SUCCESS,
            extractedText = "日期,金额,备注\n2026-11-16,35.5,午餐",
            extractedSummary = "表格文件（UTF-8），共 1 笔记录",
            forReply = true,
            errorMessage = null,
            timestamp = 1731770000000L
        )

        val json = original.toJson()
        val restored = ChatAttachment.fromJson(json)

        assertEquals(original.id, restored.id)
        assertEquals(original.uri, restored.uri)
        assertEquals(original.name, restored.name)
        assertEquals(original.extension, restored.extension)
        assertEquals(original.mimeType, restored.mimeType)
        assertEquals(original.sizeBytes, restored.sizeBytes)
        assertEquals(original.category, restored.category)
        assertEquals(original.localPath, restored.localPath)
        assertEquals(original.readingStatus, restored.readingStatus)
        assertEquals(original.extractedText, restored.extractedText)
        assertEquals(original.extractedSummary, restored.extractedSummary)
        assertEquals(original.forReply, restored.forReply)
        assertNull(restored.errorMessage)
        assertEquals(original.timestamp, restored.timestamp)
    }

    @Test
    fun testDraftImageConversion() {
        val imgAttachment = ChatAttachment(
            uri = "content://media/image/1",
            name = "receipt.jpg",
            category = AttachmentCategory.IMAGE,
            localPath = "/path/to/receipt.jpg",
            extractedText = "超市消费 58元",
            forReply = false
        )

        val draftImage = imgAttachment.toDraftImage()
        assertEquals("/path/to/receipt.jpg", draftImage.uri)
        assertEquals("超市消费 58元", draftImage.reading?.text)
        assertFalse(draftImage.forReply)
    }
}
