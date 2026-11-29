package com.lifeatlas.app.attachment

import org.junit.Assert.*
import org.junit.Test

class ChatAttachmentStoreTest {

    @Test
    fun testSanitizeFileName() {
        // 1. 路径穿越防护
        assertEquals("passwd", ChatAttachmentStore.sanitizeFileName("../../../../etc/passwd"))
        assertEquals("file.txt", ChatAttachmentStore.sanitizeFileName("..\\..\\windows\\file.txt"))

        // 2. 危险控制字符与非法字符清洗
        val dirty = "my*file:name?<test>|.csv"
        val clean = ChatAttachmentStore.sanitizeFileName(dirty)
        assertFalse(clean.contains('*'))
        assertFalse(clean.contains(':'))
        assertFalse(clean.contains('?'))
        assertFalse(clean.contains('<'))
        assertFalse(clean.contains('>'))
        assertFalse(clean.contains('|'))
        assertTrue(clean.endsWith(".csv"))

        // 3. 空白或空文件名回退
        val emptyClean = ChatAttachmentStore.sanitizeFileName("   ")
        assertTrue(emptyClean.startsWith("attachment_"))

        // 4. 超长文件名截断
        val longName = "a".repeat(200) + ".txt"
        val sanitizedLong = ChatAttachmentStore.sanitizeFileName(longName)
        assertTrue(sanitizedLong.length <= 120)
    }

    @Test
    fun testMaxFileSizeConstant() {
        assertEquals(25 * 1024 * 1024L, ChatAttachmentStore.MAX_FILE_SIZE_BYTES)
    }
}
