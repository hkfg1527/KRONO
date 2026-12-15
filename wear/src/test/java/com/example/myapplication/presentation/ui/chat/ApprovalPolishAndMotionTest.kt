package com.example.myapplication.presentation.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.example.myapplication.R
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.presentation.ApprovalCollapseDurationMs
import com.example.myapplication.presentation.ui.ApprovalSliderLogic
import com.example.myapplication.presentation.ui.BottomBarVisualMetrics
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 实机 4.0.0 审批与底栏回归/打磨 TDD 守护：
 *  1. 拒绝退场期间不得把已清空的 risk 回退成黄字「需要确认」闪帧；
 *  2. 底栏从停止/审批切回待机时主球不得吃宽胶囊宽度膨胀成 84dp 大白球；
 *  3. 审批滑轨拖动期仅在绘制/图形层读进度，轨道分色锚在拇指圆心消掉竖直切缝；
 *  4. 审批进入/塌缩/执行响应迅速，不阻塞 260ms 再启动工具。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w192dp-h192dp-round")
class ApprovalPolishAndMotionTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `拒绝退场期间保持上一轮高风险标题而不得闪现需要确认`() {
        val app = RuntimeEnvironment.getApplication()
        val highHeadline = app.getString(R.string.ui_approval_headline_high)
        val mediumHeadline = app.getString(R.string.ui_approval_headline_confirm)
        var visible by mutableStateOf(true)
        var toolName by mutableStateOf("run_shell")
        var risk by mutableStateOf<RiskAssessment?>(
            RiskAssessment(
                isHighRisk = true,
                aiRiskLevel = RiskLevel.HIGH,
                commandText = "rm -rf /data/local/tmp/test",
                whatItDoes = "删除测试目录",
                worstCase = "特权命令：将以最高可用权限执行",
                rememberable = false,
            )
        )

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides true) {
                    Box(Modifier.size(192.dp)) {
                        ApprovalFloatingLayer(
                            visible = visible,
                            toolName = toolName,
                            risk = risk,
                            collapse = 0f,
                        )
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(300)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(highHeadline).assertIsDisplayed()

        // 模拟 rejectPending(): 立刻把 visible 置 false 并清空 toolName/risk
        composeRule.runOnIdle {
            visible = false
            toolName = ""
            risk = null
        }
        // 退场淡出中段（~48ms）：画面上仍在淡出的必须保持红标题「高风险操作」，不得闪成黄字「需要确认」
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.onNodeWithText(mediumHeadline).assertDoesNotExist()
        composeRule.onNodeWithText(highHeadline).assertExists()
    }

    @Test
    fun `滑轨分色边界恒定落在拇指圆心而不是左切边`() {
        val center0 = ApprovalSliderLogic.thumbCenterX(trackWidthPx = 340f, thumbSlotPx = 64f, progress = 0f)
        val centerMid = ApprovalSliderLogic.thumbCenterX(trackWidthPx = 340f, thumbSlotPx = 64f, progress = 0.5f)
        val center1 = ApprovalSliderLogic.thumbCenterX(trackWidthPx = 340f, thumbSlotPx = 64f, progress = 1f)
        assertEquals(308f, center0, 0.01f)
        assertEquals(170f, centerMid, 0.01f)
        assertEquals(32f, center1, 0.01f)
    }

    @Test
    fun `主球切回待机时直径锁死在OrbVisualDiameter而不受88dp停止或172dp审批宽度拉伸`() {
        val bottom = clean(BottomPath)
        assertFalse(
            "主球尺寸不许再乘以 capsuleWidth（停止 88dp / 审批 172dp 退回待机会闪现 84dp 巨球）",
            bottom.contains("val orbVisualTargetWidth = (capsuleWidth"),
        )
        assertEquals(48f, BottomBarVisualMetrics.OrbVisualDiameter.value, 0.01f)
    }

    @Test
    fun `ApprovalTrack拖动读取不重排不重组且支持同步塌缩收起`() {
        val bottom = clean(BottomPath)
        val chat = clean(ChatPath)
        assertFalse(
            "ApprovalTrack 拇指位移动画不许再走 layout .offset，应走 graphicsLayer { translationX = ... }",
            bottom.contains(".offset { IntOffset(-(dragProgress.value * travelPx)"),
        )
        assertFalse(
            "ApprovalTrack 文案切换不许在组合期直接读 dragProgress.value 导致每像素重组",
            bottom.contains("ApprovalTextRes.actionLabelResOf(dragProgress.value)"),
        )
        assertTrue(
            "BottomInteractiveBlock 应接收 isApprovalCollapsing 让底部绿色滑轨同步收起",
            bottom.contains("isApprovalCollapsing: Boolean") &&
                chat.contains("isApprovalCollapsing = state.isApprovalCollapsing"),
        )
    }

    @Test
    fun `审批出入场与执行反馈节奏轻快且无冗余阻断等待`() {
        val overlay = clean(OverlayPath)
        val dispatcher = clean(DispatcherPath)
        assertTrue(
            "放行塌缩时长应收紧到 <= 160ms，避免按钮久悬僵死",
            ApprovalCollapseDurationMs <= 160,
        )
        assertFalse(
            "AgentDispatcher 批准放行后不许再 sleep 260ms 阻塞工具开始执行",
            dispatcher.contains("approvalVisualState = ApprovalVisualState.APPROVED_GREEN") &&
                dispatcher.contains("delay(260)"),
        )
        assertTrue(
            "紧凑档命令行槽位应使用等宽文本令牌增强指令可读性",
            overlay.contains("Wear.TextMono"),
        )
    }

    @Test
    fun `径向暗晕铺满全屏不被底部预留区裁切出水平缝且塌缩时同步恢复对话背景`() {
        val overlay = clean(OverlayPath)
        val chat = clean(ChatPath)
        val haloIndex = overlay.indexOf("Brush.radialGradient(")
        val reserveIndex = overlay.indexOf(".padding(bottom = ApprovalContentBandReserve)")
        assertTrue("未找到径向暗晕或底部预留节点", haloIndex >= 0 && reserveIndex >= 0)
        assertTrue(
            "ApprovalHalo 必须绘制在 padding(bottom = ApprovalContentBandReserve) 之外的全屏层上，避免在 y=104dp 裁出水平硬边",
            haloIndex < reserveIndex,
        )
        assertTrue(
            "审批放行塌缩一旦开始（isApprovalCollapsing），背景列表应同步开始恢复可见度而非黑屏空等",
            chat.contains("isApprovalFocus && !state.isApprovalCollapsing"),
        )
    }

    private fun clean(path: String): String =
        readProjectFile(path)
            .replace(Regex("""/\*[\s\S]*?\*/"""), " ")
            .replace(Regex("""//[^\n]*"""), " ")

    private companion object {
        const val BottomPath =
            "src/main/java/com/example/myapplication/presentation/ui/BottomInteractiveBlock.kt"
        const val ChatPath =
            "src/main/java/com/example/myapplication/presentation/ui/chat/ChatScreen.kt"
        const val OverlayPath =
            "src/main/java/com/example/myapplication/presentation/ui/chat/ApprovalOverlay.kt"
        const val DispatcherPath =
            "src/main/java/com/example/myapplication/agent/AgentDispatcher.kt"
    }
}
