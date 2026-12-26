package com.example.myapplication.agent

import com.example.myapplication.presentation.ErrorMessage
import com.example.myapplication.presentation.TextInputEvent
import com.example.myapplication.presentation.TextInputState
import com.example.myapplication.presentation.reduce
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M3.9 多模态图片识别（Vision）TDD 契约测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VisionMultimodalTest {

    @Test
    fun targetDimensionsScaleLargeImagesProportionallyAndKeepSmallOnes() {
        val (w1, h1) = ImageAttachmentProcessor.computeTargetDimensions(4000, 3000, maxEdgePx = 768)
        assertEquals(768, w1)
        assertEquals(576, h1)

        val (w2, h2) = ImageAttachmentProcessor.computeTargetDimensions(1080, 1920, maxEdgePx = 768)
        assertEquals(432, w2)
        assertEquals(768, h2)

        val (smallW, smallH) = ImageAttachmentProcessor.computeTargetDimensions(320, 240, maxEdgePx = 768)
        assertEquals("小图不应强行放大", 320, smallW)
        assertEquals(240, smallH)

        assertEquals(0 to 0, ImageAttachmentProcessor.computeTargetDimensions(0, 100, 768))
    }

    @Test
    fun sampleSizeComputesPowerOfTwoForMemorySafety() {
        assertEquals(1, ImageAttachmentProcessor.calculateInSampleSize(768, 768, 768))
        assertEquals(1, ImageAttachmentProcessor.calculateInSampleSize(1151, 768, 768))
        assertEquals(2, ImageAttachmentProcessor.calculateInSampleSize(1152, 768, 768))
        assertEquals(2, ImageAttachmentProcessor.calculateInSampleSize(1535, 1000, 768))
        assertEquals(2, ImageAttachmentProcessor.calculateInSampleSize(1000, 1535, 768))
        assertEquals(2, ImageAttachmentProcessor.calculateInSampleSize(1600, 1200, 768))
        assertEquals(4, ImageAttachmentProcessor.calculateInSampleSize(4000, 3000, 768))
        assertEquals(1, ImageAttachmentProcessor.calculateInSampleSize(0, 768, 768))
    }

    @Test
    fun encodeJpegDataUrlFormatsValidUriAndRejectsOversizePayload() {
        val sampleBytes = byteArrayOf(1, 2, 3, 4)
        val encoded = ImageAttachmentProcessor.encodeJpegDataUrl(sampleBytes)
        assertNotNull(encoded)
        assertTrue(encoded!!.startsWith("data:image/jpeg;base64,"))
        assertNull(ImageAttachmentProcessor.encodeJpegDataUrl(ByteArray(200), maxBytes = 100))
        assertNull(ImageAttachmentProcessor.encodeJpegDataUrl(ByteArray(0)))
    }

    @Test
    fun chatMessageToJsonEmitsMultimodalContentArrayWhenImagesAttached() {
        val msg = ChatMessage(
            role = AgentRole.USER,
            content = "图里是什么表盘",
            imageDataUrls = listOf("data:image/jpeg;base64,AAAA")
        )
        val json = msg.toJson()
        val arr = json.optJSONArray("content")
        assertNotNull("附带图片时 content 必须序列化为多模态数组", arr)
        assertEquals(2, arr!!.length())
        assertEquals("text", arr.getJSONObject(0).getString("type"))
        assertEquals("image_url", arr.getJSONObject(1).getString("type"))
        assertEquals(
            "data:image/jpeg;base64,AAAA",
            arr.getJSONObject(1).getJSONObject("image_url").getString("url")
        )

        val textOnly = msg.withoutImages().toJson()
        assertEquals("图里是什么表盘", textOnly.optString("content"))
    }

    @Test
    fun mainRequestBodyStripsOlderHistoryImagesAndHonorsVisionToggle() {
        val oldImg = "data:image/jpeg;base64,OLD"
        val newImg = "data:image/jpeg;base64,NEW"
        val history = listOf(
            ChatMessage(role = AgentRole.SYSTEM, content = "sys"),
            ChatMessage(role = AgentRole.USER, content = "第一张", imageDataUrls = listOf(oldImg)),
            ChatMessage(role = AgentRole.ASSISTANT, content = "收到第一张"),
            ChatMessage(role = AgentRole.USER, content = "第二张", imageDataUrls = listOf(newImg))
        )

        val prefsOn = AgentPreferences(FakeSharedPreferences()).apply { visionEnabled = true }
        val bodyOn = buildMainRequestBody(prefsOn, history, emptyList(), null)
        val msgsOn = bodyOn.getJSONArray("messages")
        val firstUserContent = msgsOn.getJSONObject(1).get("content")
        assertTrue("较早轮次的历史图片必须剥离，应退回纯文本字符串", firstUserContent is String)
        val lastUserContent = msgsOn.getJSONObject(3).optJSONArray("content")
        assertNotNull("当前最新一轮必须保留多模态数组", lastUserContent)
        assertEquals(newImg, lastUserContent!!.getJSONObject(1).getJSONObject("image_url").getString("url"))

        val prefsOff = AgentPreferences(FakeSharedPreferences()).apply { visionEnabled = false }
        val bodyOff = buildMainRequestBody(prefsOff, history, emptyList(), null)
        val offLast = bodyOff.getJSONArray("messages").getJSONObject(3).get("content")
        assertTrue("visionEnabled 关闭时不得发送任何 image_url", offLast is String)
    }

    @Test
    fun textInputStateHandlesImagesAndImageOnlySubmit() {
        val s1 = TextInputState(isOpen = true)
            .reduce(TextInputEvent.AddImage("data:image/jpeg;base64,X"))
        assertEquals(1, s1.attachedImages.size)

        val submitted = s1.reduce(TextInputEvent.Submit)
        assertFalse("带图无字也允许提交识图", submitted.isOpen)
        assertTrue(submitted.lastSent!!.isNotBlank())
        assertEquals(listOf("data:image/jpeg;base64,X"), submitted.lastSentImages)
        assertTrue(submitted.attachedImages.isEmpty())

        val removed = s1.reduce(TextInputEvent.RemoveImage(0))
        assertTrue(removed.attachedImages.isEmpty())
    }

    @Test
    fun errorMessageMapsUnsupportedVisionErrorsCleanly() {
        val f1 = ErrorMessage.of("HTTP 400: {\"error\":{\"message\":\"This model does not support image_url content\"}}")
        assertEquals("当前模型不支持识图", f1.headline)
    }
}
