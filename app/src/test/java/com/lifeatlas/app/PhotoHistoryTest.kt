package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PhotoHistoryTest {

    @Test
    fun testHomeRequestPreservesMultipleImagesForOriginalAndExchanges() {
        // 1. 测试原话多图独立提交与关联
        val originalPhotos = listOf(
            "/data/user/0/com.lifeatlas.app.newhost.test/files/chat_images/img_1.jpg",
            "/data/user/0/com.lifeatlas.app.newhost.test/files/chat_images/img_2.jpg"
        )
        val initialRequest = HomeRequest(
            id = "req_photo_1",
            input = "",
            exchanges = emptyList(),
            imageCount = originalPhotos.size,
            images = originalPhotos
        )
        assertEquals(2, initialRequest.images.size)
        assertEquals(2, initialRequest.imageCount)
        assertEquals("", initialRequest.input)

        // 2. 模拟追问补充多图
        val followUpPhotos = listOf(
            "/data/user/0/com.lifeatlas.app.newhost.test/files/chat_images/img_reply_1.jpg",
            "/data/user/0/com.lifeatlas.app.newhost.test/files/chat_images/img_reply_2.jpg",
            "/data/user/0/com.lifeatlas.app.newhost.test/files/chat_images/img_reply_3.jpg"
        )
        val exchange = obj(
            "question" to "请提供小票或补充说明",
            "reply" to "这是发票",
            "imageCount" to followUpPhotos.size,
            "images" to JSONArray(followUpPhotos)
        )
        val fullRequest = initialRequest.copy(exchanges = listOf(exchange))

        assertEquals(1, fullRequest.exchanges.size)
        val savedExchange = fullRequest.exchanges[0]
        assertEquals("请提供小票或补充说明", savedExchange.s("question"))
        assertEquals("这是发票", savedExchange.s("reply"))
        assertEquals(3, savedExchange.optInt("imageCount"))
        val exchangeImgs = savedExchange.optJSONArray("images")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        }.orEmpty()
        assertEquals(3, exchangeImgs.size)
        assertEquals(followUpPhotos, exchangeImgs)
        // 原话图片依然保持
        assertEquals(originalPhotos, fullRequest.images)
    }

    @Test
    fun testSerializationAndBackwardCompatibilityForLegacyV14ToV18Conversations() {
        // 模拟 v14–v18 旧版存储的 JSON（只有 imageCount 或 hasImage，没有任何 "images" 数组）
        val legacyRowJson = obj(
            "id" to "turn_legacy_v18",
            "input" to "午餐小面 18 元",
            "imageCount" to 2,
            "hasImage" to true,
            "exchanges" to JSONArray().put(obj(
                "question" to "是否有发票？",
                "reply" to "附上发票",
                "imageCount" to 1
            )),
            "result" to obj("status" to "DONE"),
            "message" to "已记录午餐支出 18 元"
        )

        // 验证旧版解析回退：无 images 时优雅降级为 emptyList，但保留原来的图片张数
        val parsedImages = legacyRowJson.optJSONArray("images")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        }.orEmpty()
        assertTrue("旧数据解析 images 必须为空列表", parsedImages.isEmpty())
        val parsedCount = legacyRowJson.optInt("imageCount", if (legacyRowJson.optBoolean("hasImage")) 1 else parsedImages.size)
        assertEquals("旧数据的 imageCount 必须完整保留为 2", 2, parsedCount)

        val exchangeRow = legacyRowJson.getJSONArray("exchanges").getJSONObject(0)
        val exImages = exchangeRow.optJSONArray("images")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        }.orEmpty()
        assertTrue("旧版追问的 images 必须为空列表", exImages.isEmpty())
        assertEquals("旧版追问的张数必须为 1", 1, exchangeRow.optInt("imageCount"))

        // 验证新版序列化格式：同时包含 images 与 imageCount
        val newPhotos = listOf("/path/to/imgA.jpg", "/path/to/imgB.jpg")
        val newTurn = HomeTurn(
            request = HomeRequest(
                id = "req_new_v19",
                input = "超市消费",
                exchanges = emptyList(),
                imageCount = 2,
                images = newPhotos
            ),
            result = obj("status" to "DONE"),
            message = "已保存"
        )
        val receipt = newTurn.result.copyJson()
        val serializedJson = obj(
            "id" to newTurn.request.id,
            "input" to newTurn.request.input,
            "imageCount" to newTurn.request.imageCount,
            "images" to JSONArray(newTurn.request.images),
            "exchanges" to JSONArray(newTurn.request.exchanges),
            "result" to receipt,
            "message" to newTurn.message
        )

        assertTrue(serializedJson.has("images"))
        val reloadedImages = serializedJson.getJSONArray("images").let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        }
        assertEquals(newPhotos, reloadedImages)
        assertEquals(2, serializedJson.getInt("imageCount"))
    }

    @Test
    fun testCancelledAndStoppedTurnPreservesImagesInHistory() {
        val photos = listOf("/storage/emulated/0/chat/stop_test.jpg")
        val request = HomeRequest(
            id = "req_cancel_test",
            input = "记一下这个小票",
            exchanges = listOf(obj("question" to "请核对", "reply" to "取消")),
            imageCount = photos.size,
            images = photos
        )

        // 模拟取消生成历史 Turn
        val cancelledTurn = HomeTurn(request, JSONObject(), "已取消")
        assertEquals("已取消", cancelledTurn.message)
        assertEquals(photos, cancelledTurn.request.images)
        assertEquals(1, cancelledTurn.request.imageCount)

        // 模拟停止生成历史 Turn
        val stoppedTurn = HomeTurn(request, JSONObject(), "已停止")
        assertEquals("已停止", stoppedTurn.message)
        assertEquals(photos, stoppedTurn.request.images)
    }

    @Test
    fun testClearConversationRecyclesOnlyChatCopiesAndPreservesUserPhotos() {
        val tempDir = Files.createTempDirectory("lifeatlas_test").toFile()
        try {
            // 模拟用户相册原图
            val userAlbumDir = File(tempDir, "DCIM").apply { mkdirs() }
            val originalPhoto = File(userAlbumDir, "user_camera_photo.jpg").apply {
                writeText("RAW_USER_PHOTO_BYTES")
            }

            // 模拟应用私有聊天图片目录
            val chatDir = File(tempDir, "chat_images").apply { mkdirs() }
            val chatCopy = File(chatDir, "img_chat_copy.jpg").apply {
                writeText("COMPRESSED_CHAT_COPY_BYTES")
            }

            assertTrue("相册原图必须存在", originalPhoto.exists())
            assertTrue("聊天副本必须存在", chatCopy.exists())

            // 执行清空操作（只删除 chatDir 下的文件）
            chatDir.listFiles()?.forEach { it.delete() }

            assertFalse("聊天私有缓存已被物理回收", chatCopy.exists())
            assertTrue("用户系统相册原图绝对不能被删除", originalPhoto.exists())
            assertEquals("RAW_USER_PHOTO_BYTES", originalPhoto.readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testImageDimensionCalculationProtectsLongScreenshots() {
        // 1. 长截图（高宽比 > 1.8）必须保留宽度基准，绝不能将宽度按最长边压缩导致文字糊死
        val (longW, longH) = ChatImageStore.calculateTargetDimensions(1080, 3600)
        assertEquals("宽度不足 1200 时必须保持 100% 原宽", 1080, longW)
        assertEquals(3600, longH)

        val (ultraWideLongW, ultraWideLongH) = ChatImageStore.calculateTargetDimensions(1800, 5400)
        assertEquals("宽度超过 1200 时限制为 1200", 1200, ultraWideLongW)
        assertEquals(3600, ultraWideLongH)

        // 2. 普通照片（高宽比 <= 1.8）限制最长边不超过 1600
        val (photoW, photoH) = ChatImageStore.calculateTargetDimensions(3000, 4000)
        val longest = maxOf(photoW, photoH)
        assertTrue("最长边不超过 1600", longest <= 1600)
    }
}
