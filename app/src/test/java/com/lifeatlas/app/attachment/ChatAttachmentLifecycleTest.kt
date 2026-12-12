package com.lifeatlas.app.attachment

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ChatAttachmentLifecycleTest {

    @Test
    fun testAppendAndDeduplication() {
        val list = mutableListOf<ChatAttachment>()

        // 第一次选择 2 个附件
        val att1 = ChatAttachment(id = "1", uri = "content://file/1", name = "a.txt")
        val att2 = ChatAttachment(id = "2", uri = "content://file/2", name = "b.csv")
        list.addAll(listOf(att1, att2))
        assertEquals(2, list.size)

        // 追加选择：包含一个重复的 att1，和一个新的 att3
        val existingUris = list.map { it.uri }.toSet()
        val candidateUris = listOf("content://file/1", "content://file/3")
        val newAdditions = candidateUris.filter { it !in existingUris }.map { uri ->
            ChatAttachment(id = UUID.randomUUID().toString(), uri = uri, name = uri.substringAfterLast('/'))
        }
        list.addAll(newAdditions)

        // 验证去重追加成功
        assertEquals(3, list.size)
        assertEquals("content://file/1", list[0].uri)
        assertEquals("content://file/2", list[1].uri)
        assertEquals("content://file/3", list[2].uri)
    }

    @Test
    fun testRemoveSingleItem() {
        val att1 = ChatAttachment(id = "1", uri = "uri1", name = "a.txt")
        val att2 = ChatAttachment(id = "2", uri = "uri2", name = "b.csv")
        val att3 = ChatAttachment(id = "3", uri = "uri3", name = "c.pdf")
        var list = listOf(att1, att2, att3)

        // 移除中间的 att2
        list = list.filterNot { it.id == "2" }

        assertEquals(2, list.size)
        assertEquals("1", list[0].id)
        assertEquals("3", list[1].id)
    }

    @Test
    fun testPartialFailureIsolation() {
        // 模拟 3 个附件：1 个成功读取，1 个损坏读取失败，1 个不支持读取
        val att1 = ChatAttachment(
            name = "ok.txt",
            category = AttachmentCategory.TEXT_DOCUMENT,
            readingStatus = ReadingStatus.SUCCESS,
            extractedText = "今日支出 100元"
        )
        val att2 = ChatAttachment(
            name = "corrupted.docx",
            category = AttachmentCategory.WORD_DOCUMENT,
            readingStatus = ReadingStatus.FAILED,
            errorMessage = "文件损坏或已从外部删除"
        )
        val att3 = ChatAttachment(
            name = "video.mp4",
            category = AttachmentCategory.UNSUPPORTED,
            readingStatus = ReadingStatus.UNSUPPORTED,
            extractedSummary = "格式不支持直接读取"
        )

        val batch = listOf(att1, att2, att3)

        // 整体状态不应崩溃，允许继续发送成功项
        val successful = batch.filter { it.readingStatus == ReadingStatus.SUCCESS }
        val failed = batch.filter { it.readingStatus == ReadingStatus.FAILED }
        val unsupported = batch.filter { it.readingStatus == ReadingStatus.UNSUPPORTED }

        assertEquals(1, successful.size)
        assertEquals(1, failed.size)
        assertEquals(1, unsupported.size)

        // 用户移除失败项后，剩余项继续可用
        val fixedBatch = batch.filterNot { it.readingStatus == ReadingStatus.FAILED }
        assertEquals(2, fixedBatch.size)
        assertTrue(fixedBatch.any { it.name == "ok.txt" })
        assertTrue(fixedBatch.any { it.name == "video.mp4" })
    }

    @Test
    fun testFollowUpReplyAttachment() {
        // 模拟用户在追问时添加附件
        val replyAttachment = ChatAttachment(
            uri = "content://file/supplement.csv",
            name = "supplement.csv",
            category = AttachmentCategory.TEXT_TABLE,
            forReply = true
        )
        assertTrue(replyAttachment.forReply)

        val initialAttachment = ChatAttachment(
            uri = "content://file/main.jpg",
            name = "main.jpg",
            category = AttachmentCategory.IMAGE,
            forReply = false
        )

        val all = listOf(initialAttachment, replyAttachment)
        val forCurrentReply = all.filter { it.forReply }
        assertEquals(1, forCurrentReply.size)
        assertEquals("supplement.csv", forCurrentReply.first().name)
    }

    @Test
    fun testProcessDeathAndRestoration() {
        // 模拟进程被杀前，将草稿与历史中的附件持久化为 JSON 字符串并存入 SQLite/Prefs
        val originalList = listOf(
            ChatAttachment(
                id = "att-1",
                uri = "content://media/1",
                name = "对账单.csv",
                category = AttachmentCategory.TEXT_TABLE,
                sizeBytes = 4096L,
                localPath = "/cache/att-1.csv",
                readingStatus = ReadingStatus.SUCCESS,
                extractedText = "项目,金额\n午餐,25",
                extractedSummary = "表格，共 1 行"
            ),
            ChatAttachment(
                id = "att-2",
                uri = "content://media/2",
                name = "资料.zip",
                category = AttachmentCategory.UNSUPPORTED,
                sizeBytes = 1048576L,
                readingStatus = ReadingStatus.UNSUPPORTED
            )
        )

        val jsonArray = JSONArray(originalList.map { it.toJson() })
        val persistedStr = jsonArray.toString()

        // 模拟进程重启，重新加载并反序列化
        val restoredArray = JSONArray(persistedStr)
        val restoredList = (0 until restoredArray.length()).map {
            ChatAttachment.fromJson(restoredArray.getJSONObject(it))
        }

        assertEquals(2, restoredList.size)
        assertEquals("att-1", restoredList[0].id)
        assertEquals("对账单.csv", restoredList[0].name)
        assertEquals(AttachmentCategory.TEXT_TABLE, restoredList[0].category)
        assertEquals("项目,金额\n午餐,25", restoredList[0].extractedText)

        assertEquals("att-2", restoredList[1].id)
        assertEquals("资料.zip", restoredList[1].name)
        assertEquals(AttachmentCategory.UNSUPPORTED, restoredList[1].category)
        assertEquals(ReadingStatus.UNSUPPORTED, restoredList[1].readingStatus)
    }
}
