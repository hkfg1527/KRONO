package com.example.myapplication.presentation.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.example.myapplication.R
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.contract.RiskLevel
import com.example.myapplication.presentation.ApprovalCollapseDurationMs
import com.example.myapplication.presentation.ui.ApprovalAllowDotColor
import com.example.myapplication.presentation.ui.ApprovalRejectDotColor
import com.example.myapplication.presentation.ui.ApprovalSliderLogic
import com.example.myapplication.presentation.ui.BottomBarVisualMetrics
import com.example.myapplication.presentation.ui.BottomBlockMode
import com.example.myapplication.presentation.ui.BottomInteractiveBlock
import com.example.myapplication.presentation.ui.OrbApprovalMorphMath
import com.example.myapplication.presentation.ui.ToolVisualMeta
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import com.example.myapplication.readProjectFile
import kotlinx.coroutines.flow.MutableSharedFlow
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

    @Test
    fun `OrbApprovalMorphMath端点单调性与交叉淡化窗口精确成立`() {
        assertEquals(0f, OrbApprovalMorphMath.widthFraction(0f), 0.0001f)
        assertEquals(0.75f, OrbApprovalMorphMath.widthFraction(0.5f), 0.0001f)
        assertEquals(1f, OrbApprovalMorphMath.widthFraction(1f), 0.0001f)
        assertEquals(0f, OrbApprovalMorphMath.widthFraction(-0.3f), 0.0001f)
        assertEquals(1f, OrbApprovalMorphMath.widthFraction(1.4f), 0.0001f)

        assertEquals(0f, OrbApprovalMorphMath.heightFraction(0f), 0.0001f)
        assertEquals(0.5f, OrbApprovalMorphMath.heightFraction(0.5f), 0.0001f)
        assertEquals(1f, OrbApprovalMorphMath.heightFraction(1f), 0.0001f)
        assertEquals(0f, OrbApprovalMorphMath.heightFraction(-0.2f), 0.0001f)
        assertEquals(1f, OrbApprovalMorphMath.heightFraction(1.2f), 0.0001f)
        assertTrue(
            "横向拉宽应领先于纵向压扁，避免中途缩成扁点",
            OrbApprovalMorphMath.widthFraction(0.5f) > OrbApprovalMorphMath.heightFraction(0.5f),
        )

        var prevW = -1f
        var prevH = -1f
        var prevMic = 2f
        var prevSlider = -1f
        for (i in 0..20) {
            val t = i / 20f
            val w = OrbApprovalMorphMath.widthFraction(t)
            val h = OrbApprovalMorphMath.heightFraction(t)
            val mic = OrbApprovalMorphMath.micAlpha(t)
            val slider = OrbApprovalMorphMath.sliderContentAlpha(t)
            assertTrue("widthFraction 必须单调不减", w >= prevW)
            assertTrue("heightFraction 必须单调不减", h >= prevH)
            assertTrue("micAlpha 必须单调不增", mic <= prevMic)
            assertTrue("sliderContentAlpha 必须单调不减", slider >= prevSlider)
            prevW = w
            prevH = h
            prevMic = mic
            prevSlider = slider
        }

        assertEquals(1f, OrbApprovalMorphMath.micAlpha(0f), 0.0001f)
        assertEquals(0.5f, OrbApprovalMorphMath.micAlpha(0.14f), 0.0001f)
        assertEquals(0f, OrbApprovalMorphMath.micAlpha(0.28f), 0.0001f)
        assertEquals(0f, OrbApprovalMorphMath.sliderContentAlpha(0.42f), 0.0001f)
        assertEquals(0.5f, OrbApprovalMorphMath.sliderContentAlpha(0.71f), 0.0001f)
        assertEquals(1f, OrbApprovalMorphMath.sliderContentAlpha(1f), 0.0001f)
        assertEquals(0f, OrbApprovalMorphMath.micAlpha(0.35f), 0.0001f)
        assertEquals(0f, OrbApprovalMorphMath.sliderContentAlpha(0.35f), 0.0001f)

        assertEquals(29f, OrbApprovalMorphMath.centerYOffsetDp(0f, 29f, 22f), 0.0001f)
        assertEquals(25.5f, OrbApprovalMorphMath.centerYOffsetDp(0.5f, 29f, 22f), 0.0001f)
        assertEquals(22f, OrbApprovalMorphMath.centerYOffsetDp(1f, 29f, 22f), 0.0001f)
        assertEquals(29f, OrbApprovalMorphMath.centerYOffsetDp(-1f, 29f, 22f), 0.0001f)
        assertEquals(22f, OrbApprovalMorphMath.centerYOffsetDp(2f, 29f, 22f), 0.0001f)
    }

    @Test
    fun `绿红圆点语义色精确匹配且随左滑进度联动缩放与透明`() {
        assertEquals(Color(0xFF4ADE80), ApprovalAllowDotColor)
        assertEquals(Color(0xFFF87171), ApprovalRejectDotColor)

        val allowStart = OrbApprovalMorphMath.dotPulse(0f, isAllowSide = true)
        val allowMid = OrbApprovalMorphMath.dotPulse(0.5f, isAllowSide = true)
        val allowEnd = OrbApprovalMorphMath.dotPulse(1f, isAllowSide = true)
        assertEquals(1.0f, allowStart.scale, 0.0001f)
        assertEquals(0.72f, allowStart.alpha, 0.0001f)
        assertEquals(1.35f, allowEnd.scale, 0.0001f)
        assertEquals(1.0f, allowEnd.alpha, 0.0001f)
        assertTrue(allowStart.scale < allowMid.scale && allowMid.scale < allowEnd.scale)
        assertTrue(allowStart.alpha < allowMid.alpha && allowMid.alpha < allowEnd.alpha)

        val rejectStart = OrbApprovalMorphMath.dotPulse(0f, isAllowSide = false)
        val rejectMid = OrbApprovalMorphMath.dotPulse(0.5f, isAllowSide = false)
        val rejectEnd = OrbApprovalMorphMath.dotPulse(1f, isAllowSide = false)
        assertEquals(1.0f, rejectStart.scale, 0.0001f)
        assertEquals(0.92f, rejectStart.alpha, 0.0001f)
        assertEquals(0.82f, rejectEnd.scale, 0.0001f)
        assertEquals(0.35f, rejectEnd.alpha, 0.0001f)
        assertTrue(rejectStart.scale > rejectMid.scale && rejectMid.scale > rejectEnd.scale)
        assertTrue(rejectStart.alpha > rejectMid.alpha && rejectMid.alpha > rejectEnd.alpha)

        assertEquals(allowStart, OrbApprovalMorphMath.dotPulse(-0.5f, isAllowSide = true))
        assertEquals(allowEnd, OrbApprovalMorphMath.dotPulse(1.5f, isAllowSide = true))
        assertEquals(rejectStart, OrbApprovalMorphMath.dotPulse(-0.5f, isAllowSide = false))
        assertEquals(rejectEnd, OrbApprovalMorphMath.dotPulse(1.5f, isAllowSide = false))
    }

    @Test
    fun `紧凑192dp审批浮层同时渲染工具名改动说明命令原文最坏情况与绿红图例`() {
        val app = RuntimeEnvironment.getApplication()
        val toolMeta = ToolVisualMeta.resolve("run_shell")
        val toolDisplay = toolMeta.displayNameRes?.let { app.getString(it) } ?: toolMeta.toolName
        val command = "pm install -r /data/local/tmp/app.apk"
        val whatItDoes = "覆盖安装更新包"
        val worstCase = "特权命令：将以最高可用权限执行"
        val allowLabel = app.getString(R.string.ui_approval_allow)
        val rejectLabel = app.getString(R.string.ui_approval_reject_tap)

        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(Modifier.size(192.dp)) {
                        ApprovalFloatingLayer(
                            visible = true,
                            toolName = "run_shell",
                            risk = RiskAssessment(
                                isHighRisk = true,
                                aiRiskLevel = RiskLevel.HIGH,
                                commandText = command,
                                whatItDoes = whatItDoes,
                                worstCase = worstCase,
                                rememberable = true,
                            ),
                            collapse = 0f,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("approval-legend-row", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("approval-legend-dot-allow", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("approval-legend-dot-reject", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText(allowLabel).assertIsDisplayed()
        composeRule.onNodeWithText(rejectLabel).assertIsDisplayed()

        composeRule.onNodeWithText(command, substring = true).assertExists()
        composeRule.onNodeWithText(worstCase, substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(whatItDoes, substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(toolDisplay, substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `关闭动效时底栏切换审批立刻显现绿红滑轨圆点且移除生硬灰细线`() {
        val bottom = clean(BottomPath)
        val overlay = clean(OverlayPath)
        assertFalse(
            "RememberAndAllowBand 不得保留 Wear.Palette.Border 细灰边",
            bottom.substringAfter("private fun RememberAndAllowBand(")
                .substringBefore("private fun ApprovalTrack(")
                .contains("Wear.Palette.Border"),
        )
        assertFalse(
            "ApprovalOverlay 未点亮风险条不得保留 Wear.Palette.Border",
            overlay.contains("Wear.Palette.Border"),
        )
        assertTrue(
            "底栏白球→滑轨形变应接入 orbToApprovalAnim 且保持单一 translationY 写者",
            bottom.contains("orbToApprovalAnim") &&
                Regex("translationY").findAll(bottom).count() == 1,
        )

        var mode by mutableStateOf(BottomBlockMode.IDLE)
        val swipes = MutableSharedFlow<Unit>()
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                    Box(Modifier.size(192.dp)) {
                        BottomInteractiveBlock(
                            mode = mode,
                            onVoiceStartRecord = {},
                            onVoiceStopAndTrigger = {},
                            onLeftKeyboardClick = {},
                            onRightActionClick = {},
                            onStopClick = {},
                            onAllow = {},
                            onReject = {},
                            onSwipeUpSettings = {},
                            outerWingSwipes = swipes,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("approval-dot-allow", useUnmergedTree = true).assertDoesNotExist()

        composeRule.runOnIdle { mode = BottomBlockMode.ACTION_ALLOW }
        repeat(4) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag("approval-dot-allow", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("approval-dot-reject", useUnmergedTree = true).assertIsDisplayed()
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
