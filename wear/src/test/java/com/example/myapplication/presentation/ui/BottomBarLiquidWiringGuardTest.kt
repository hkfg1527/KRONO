package com.example.myapplication.presentation.ui

import com.example.myapplication.presentation.ui.chat.WingLiquidMotion
import com.example.myapplication.readProjectFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 融球大修的接线守护（仓库既有守护风格）：纯函数测完"应该怎么动"，
 * 这里钉"真的这么接了"——弹道规格、收回先白后融、小条贴边、手势进闸、整簇等两翼。
 */
class BottomBarLiquidWiringGuardTest {

    private val block = cleanCode(BottomPath)
    private val chat = cleanCode(ChatPath)

    @Test
    fun theWingTrajectoryNoLongerRidesTheOvershootingSpatialSpring() {
        assertFalse(
            "驱动断开的两翼进度不许再吃 ElasticDisplacement（0.75/350 会过冲，颈部反复粘连）",
            block.contains("M3eMotionRole.ElasticDisplacement"),
        )
        assertTrue("两翼进度必须走 WingLiquidMotion.progressSpring()", block.contains("WingLiquidMotion.progressSpring()"))
        assertFalse("卫星珠不许再用手写欠阻尼弹簧", block.contains("dampingRatio = 0.7"))
    }

    @Test
    fun retractTurnsTheWingsWhiteBeforeTheyMerge() {
        val toneAt = block.indexOf("wingTone.animateTo(WingLiquidMotion.toneGoal(1f, expanding = false)")
        val moveAt = block.indexOf("wingLeftProgress.animateTo(0f")
        assertTrue("收回必须先把色调拉回液态白", toneAt >= 0)
        assertTrue("色调归白必须排在位移之前（先变白、再融合）", moveAt > toneAt)
        assertTrue(
            "翼盘起跑必须等色调基本归白（残留深色 ≤ RetractMergeTone），不许边黑边融",
            block.contains("snapshotFlow { wingTone.value }") &&
                block.contains("it <= WingLiquidMotion.RetractMergeTone") &&
                WingLiquidMotion.RetractMergeTone <= 0.1f,
        )
    }

    @Test
    fun theStripKeepsTheOrbColourAndHugsTheEdge() {
        assertFalse("主球收成小条时颜色不许再向深色药丸插值", block.contains("collapsedPillColor"))
        assertTrue(
            "小条必须按贴边弧条几何绘制",
            block.contains("BottomBarBaseline.stripArc") && block.contains("drawArc("),
        )
    }

    @Test
    fun userGesturesGoThroughTheCollapseGate() {
        // 2026-12-12 口径变更：主键"下滑收起"整体删除（手势与回调一起删），
        // 收起只由连续滚动驱动，新回合首次滑动不能短路计时。
        // 这两条断言从"必须调用"翻成"必须不存在"——方向反了，但对"不许有下滑收起"
        // 这件事是更严的约束：多一处就红。
        assertFalse("主键下滑收起已删除：界面不许再走主动收起", chat.contains("BottomBarCollapseGate.onUserCollapse"))
        assertFalse("底栏块不许再有下滑收起回调", block.contains("onUserCollapse"))
        assertTrue(chat.contains("dispatchPresence(PresenceEvent.TapStrip("))
        assertFalse(chat.contains("BottomBarCollapseGate.onUserExpand"))
        assertFalse(chat.contains("BottomBarCollapseGate.onUserScroll"))
        assertTrue(chat.contains("dispatchPresence(PresenceEvent.Scroll("))
        // 最后一条仍在视口内时，底部留白也可以滚动，主键必须立刻响应。
        assertTrue(chat.contains("listState.canScrollForward && !forceExpandedNow"))
        assertFalse(chat.contains("userScrolledAway && !forceExpandedNow"))
        assertTrue(chat.contains("if (!canScrollForward)"))
        assertTrue(chat.contains("!isContentEndVisible(listState, itemCountNow)"))
        assertTrue("小白条轻触必须调用主动展开", block.contains("onUserExpand()"))
    }

    @Test
    fun theBarWaitsForTheWingsBeforeItCollapses() {
        assertTrue(chat.contains("onWingsBusyChange"))
        assertTrue(block.contains("onWingsBusyChange"))
    }

    private fun cleanCode(path: String): String =
        readProjectFile(path)
            .replace(Regex("""/\*[\s\S]*?\*/"""), " ")
            .replace(Regex("//[^\n]*"), " ")

    private companion object {
        const val BottomPath = "src/main/java/com/example/myapplication/presentation/ui/BottomInteractiveBlock.kt"
        const val ChatPath = "src/main/java/com/example/myapplication/presentation/ui/chat/ChatScreen.kt"
    }
}
