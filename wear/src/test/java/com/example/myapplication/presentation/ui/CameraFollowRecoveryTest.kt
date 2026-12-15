package com.example.myapplication.presentation.ui

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 思考胶囊自动收起后的镜头回拉契约：
 *  - 思考阶段把提问顶出顶部后，正文到来、思考折叠留出底部余白时，镜头须在 slack 内平滑拉回；
 *  - 不得把末行顶过底部安全线，也不得让 ChatScreen 的 `dispatchRawDelta` 判断提前吞掉负位移。
 */
class CameraFollowRecoveryTest {

    @Test
    fun `正向溢出时返回向下追焦正距离`() {
        val delta = CameraCurve.followDistancePx(
            viewportHeightPx = 384,
            safeTopPx = 84,
            safeBottomPx = 152,
            totalItemsCount = 3,
            lastVisibleIndex = 2,
            lastBottomPx = 280,
            lastTopPx = 100,
            promptTopPx = 60,
            promptVisible = true,
            canScrollForward = true,
            canScrollBackward = true,
        )
        assertEquals(48, delta)
    }

    @Test
    fun `思考收起后顶部仍被裁切且底部有空余时返回负向回拉距离`() {
        // 384 - 152 = 232 safeBottomLimit; lastBottom = 170 -> slack = 62px 空余
        // prompt 顶在 -48px（距 safeTopPx=84 差 132px），受限于 slack 只回拉 -62px
        val delta = CameraCurve.followDistancePx(
            viewportHeightPx = 384,
            safeTopPx = 84,
            safeBottomPx = 152,
            totalItemsCount = 3,
            lastVisibleIndex = 2,
            lastBottomPx = 170,
            lastTopPx = 50,
            promptTopPx = -48,
            promptVisible = true,
            canScrollForward = true,
            canScrollBackward = true,
        )
        assertEquals(-62, delta)
    }

    @Test
    fun `提问已完全滚出屏外且回答卡片顶部低于安全顶边时按空余平滑回拉`() {
        val delta = CameraCurve.followDistancePx(
            viewportHeightPx = 384,
            safeTopPx = 84,
            safeBottomPx = 152,
            totalItemsCount = 3,
            lastVisibleIndex = 2,
            lastBottomPx = 172,
            lastTopPx = -12,
            promptTopPx = null,
            promptVisible = false,
            canScrollForward = false,
            canScrollBackward = true,
        )
        assertEquals(-60, delta)
    }

    @Test
    fun `不能反向滚动或已到提问安全顶边时回拉为零`() {
        assertEquals(
            0,
            CameraCurve.followDistancePx(
                viewportHeightPx = 384,
                safeTopPx = 84,
                safeBottomPx = 152,
                totalItemsCount = 3,
                lastVisibleIndex = 2,
                lastBottomPx = 170,
                lastTopPx = 120,
                promptTopPx = 84,
                promptVisible = true,
                canScrollForward = false,
                canScrollBackward = true,
            ),
        )
        assertEquals(
            0,
            CameraCurve.followDistancePx(
                viewportHeightPx = 384,
                safeTopPx = 84,
                safeBottomPx = 152,
                totalItemsCount = 3,
                lastVisibleIndex = 2,
                lastBottomPx = 170,
                lastTopPx = -10,
                promptTopPx = -40,
                promptVisible = true,
                canScrollForward = false,
                canScrollBackward = false,
            ),
        )
    }

    @Test
    fun `ChatScreen 摄像头循环不得在负位移时被 dispatchRawDelta 小于等于零直接打断`() {
        val chat = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/chat/ChatScreen.kt")
        assertFalse(
            "dispatchRawDelta(step) <= 0f 会直接打断合法的负向回拉镜头",
            chat.contains("dispatchRawDelta(step) <= 0f"),
        )
        assertTrue(
            "ChatScreen 应接入 CameraCurve.followDistancePx",
            chat.contains("CameraCurve.followDistancePx("),
        )
    }

    @Test
    fun `末尾气泡不重复叠GroupGapDp且流式换行期间带起步初速不滞后`() {
        val list = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/chat/ConversationList.kt")
        val chat = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/chat/ChatScreen.kt")
        assertTrue(
            "最后一条无后续气泡的条目不应再白加 GroupGapDp（10dp），避免把顶部思考完成胶囊顶出时钟下方",
            list.contains("index < items.lastIndex"),
        )
        assertTrue(
            "流式生成期间（executingNow）新换行出现时应给予适度初速，避免每次从 speed=0 起步导致末行跌入停止键后方",
            chat.contains("executingNow && remaining > deadZonePx"),
        )
    }
}
