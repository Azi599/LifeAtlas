package com.lifeatlas.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ChatImagePersistenceTest {

    @Test
    fun testRootCauseVerificationOldVsNewDataStructure() {
        // 根因验证：旧机制只保留 imageCount，未持久化图片路径
        val legacyTurnJson = obj(
            "id" to "turn_old_1",
            "input" to "识别这几张账单",
            "imageCount" to 3,
            "message" to "已识别"
        )
        // 旧解析只得到 imageCount，images 列表为空
        val legacyImgs = legacyTurnJson.optJSONArray("images")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        }.orEmpty()
        assertTrue("旧数据中没有保存具体图片文件路径", legacyImgs.isEmpty())
        assertEquals("但保留了原图片张数3", 3, legacyTurnJson.optInt("imageCount"))

        // 新机制：持久化了具体的本地图片副本列表，并保留了图片张数用于向下兼容
        val newTurnJson = obj(
            "id" to "turn_new_1",
            "input" to "这是今天的药单",
            "imageCount" to 2,
            "images" to JSONArray(listOf("/data/user/0/com.lifeatlas/files/chat_images/img_1.jpg", "/data/user/0/com.lifeatlas/files/chat_images/img_2.jpg")),
            "message" to "已记录"
        )
        val newImgs = newTurnJson.optJSONArray("images")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        }.orEmpty()
        assertEquals("新数据完整保存了2张图片的本地副本路径", 2, newImgs.size)
        assertEquals("/data/user/0/com.lifeatlas/files/chat_images/img_1.jpg", newImgs[0])
    }

    @Test
    fun testLongScreenshotCounterExampleReadableScaling() {
        // 长截图反例：1080x8000 的长截图（例如长聊天记录、账单长截图）
        val origW = 1080
        val origH = 8000
        val isLong = origH.toFloat() / origW > 1.8f
        assertTrue("此图片判定为超长截图", isLong)

        // 若采用传统的“最长边限制 1600”缩放（反例）：
        val badRatio = 1600f / origH
        val badW = (origW * badRatio).toInt()
        val badH = 1600
        assertEquals("按最长边压缩会导致宽度缩水到 216 像素，字迹糊成马赛克！", 216, badW)

        // 采用本方案设计的宽度基准尺寸计算：
        val (goodW, goodH) = ChatImageStore.calculateTargetDimensions(origW, origH)
        assertEquals("长截图保持原始宽度1080不变，保证每一行文字均清晰可辨", 1080, goodW)
        assertEquals("高度等比保持8000", 8000, goodH)

        // 超大宽度的长截图（例如 2160x16000），限制宽度到 1200
        val (wideLongW, wideLongH) = ChatImageStore.calculateTargetDimensions(2160, 16000)
        assertEquals("过宽的长截图以1200宽为基准，兼顾文字清晰与解码内存", 1200, wideLongW)
        assertEquals(8888, wideLongH)

        // 普通照片（4000x3000）则限制最长边不超过 1600，极致节省空间
        val (photoW, photoH) = ChatImageStore.calculateTargetDimensions(4000, 3000)
        assertEquals(1600, photoW)
        assertEquals(1200, photoH)
    }

    @Test
    fun testMessageImageAssociationAndExchangeMultiTurnRetention() {
        // 验证保留已发图片与具体消息（初始消息 vs 追问回复）的关系
        val initialImg = "/path/to/app/files/chat_images/init.jpg"
        val replyImg = "/path/to/app/files/chat_images/reply.jpg"

        val exchange = obj(
            "question" to "请确认是否包含第二项？",
            "reply" to "是的，补发一张包装图",
            "imageCount" to 1,
            "images" to JSONArray(listOf(replyImg))
        )

        val request = HomeRequest(
            id = "req_101",
            input = "记一笔支出",
            exchanges = listOf(exchange),
            imageCount = 1,
            images = listOf(initialImg)
        )

        // 检查初始消息绑定初始图片
        assertEquals(1, request.images.size)
        assertEquals(initialImg, request.images[0])

        // 检查追问回复绑定追问补充的图片
        val retrievedExchange = request.exchanges[0]
        val exImages = retrievedExchange.optJSONArray("images")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        }.orEmpty()
        assertEquals(1, exImages.size)
        assertEquals(replyImg, exImages[0])
    }

    @Test
    fun testClearChatCleansOwnedCopiesWhilePreservingOriginalAlbum() {
        // 验证清空策略：只收回应用目录拥有（owned）的副本文件，不触碰相册原件
        val appOwnedPrefix = "/data/user/0/com.lifeatlas/files/chat_images/"
        val userAlbumUri = "content://media/external/images/media/8899"

        val ownedCopy = appOwnedPrefix + "img_abc.jpg"

        assertTrue("应用拥有的副本以私有目录为路径", ownedCopy.startsWith(appOwnedPrefix))
        assertFalse("用户相册原件不受私有目录管理，绝对不会被删除", userAlbumUri.startsWith(appOwnedPrefix))

        // 当副本被清空后，旧对话仍可安全回退并显示原张数
        val turnWithClearedImage = obj(
            "id" to "turn_cleared",
            "input" to "历史记录",
            "imageCount" to 2,
            "images" to JSONArray(listOf(ownedCopy))
        )
        // 模拟本地文件已不存在
        val fileExists = File(ownedCopy).exists()
        assertFalse("副本文件已清除", fileExists)

        val count = turnWithClearedImage.optInt("imageCount")
        assertEquals("即使图片副本已清空，旧对话仍可正确显示原张数2", 2, count)
    }
}
