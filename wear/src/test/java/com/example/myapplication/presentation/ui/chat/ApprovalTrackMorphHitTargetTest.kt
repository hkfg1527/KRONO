package com.example.myapplication.presentation.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.example.myapplication.presentation.ui.BottomBlockMode
import com.example.myapplication.presentation.ui.BottomInteractiveBlock
import com.example.myapplication.presentation.ui.metrics.ScreenMetrics
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w192dp-h192dp-mdpi")
class ApprovalTrackMorphHitTargetTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun onlyMorphingOrbTapRejectsBeforeTrackIsReady() {
        var mode by mutableStateOf(BottomBlockMode.IDLE)
        var rejectCount = 0
        val outerWingSwipes = MutableSharedFlow<Unit>()
        composeRule.setContent {
            WearMaterialTheme {
                CompositionLocalProvider(LocalAnimationsEnabled provides true) {
                    // Keep the track top fixed so the changing block height cannot move the tap target.
                    Box(Modifier.size(192.dp).padding(top = 72.dp)) {
                        BottomInteractiveBlock(
                            mode = mode,
                            modifier = Modifier.testTag("approval-block"),
                            onVoiceStartRecord = {},
                            onVoiceStopAndTrigger = {},
                            onLeftKeyboardClick = {},
                            onRightActionClick = {},
                            onStopClick = {},
                            onAllow = {},
                            onReject = { rejectCount++ },
                            onApprovalProgress = {},
                            onSwipeUpSettings = {},
                            outerWingSwipes = outerWingSwipes,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnIdle { mode = BottomBlockMode.ACTION_ALLOW }
        composeRule.mainClock.advanceTimeUntil(timeoutMillis = 1_000) {
            composeRule.onAllNodesWithTag("approval-track", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }

        val track = composeRule.onNodeWithTag("approval-track", useUnmergedTree = true).assertIsDisplayed()
        composeRule.waitForIdle()
        val trackBounds = track.fetchSemanticsNode().boundsInRoot
        val morphSurfaceBounds = composeRule
            .onNodeWithTag("approval-morph-surface", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        assertEquals("the hit target remains 44dp high", 44f, trackBounds.height, 0f)
        assertEquals("the initial white orb stays 48dp high", 48f, morphSurfaceBounds.height, 0f)
        assertEquals("the orb bottom remains inside the reserved block", 53f, morphSurfaceBounds.bottom - trackBounds.top, 0f)
        val blankOffsetPx = with(composeRule.density) { 40.dp.toPx() }
        val orbCenterYPx = with(composeRule.density) { (ScreenMetrics.BottomBarBlockHeightDp / 2f).dp.toPx() }
        assertTrue(
            "white-orb center must be inside the measured track hit area",
            orbCenterYPx in 0f..trackBounds.height,
        )
        assertTrue("blank tap must stay within measured track width", trackBounds.width / 2f + blankOffsetPx < trackBounds.width)

        fun tapAt(xOffsetPx: Float): Int {
            track.performTouchInput {
                val x = trackBounds.width / 2f + xOffsetPx
                // At morph progress zero, the orb center remains at this baseline inside the 44dp hit box.
                down(Offset(x, orbCenterYPx))
                up()
            }
            return composeRule.runOnIdle { rejectCount }
        }

        val afterOrbTap = tapAt(0f)
        val afterBlankTrackTap = tapAt(blankOffsetPx)
        assertEquals("a tap on the morphing white orb still rejects", 1, afterOrbTap)
        assertEquals("a tap on blank track before morph completion does not reject", afterOrbTap, afterBlankTrackTap)

        composeRule.mainClock.advanceTimeBy(1_000)
        val afterExpandedTrackTap = tapAt(blankOffsetPx)
        assertEquals("a tap on the expanded track rejects", afterBlankTrackTap + 1, afterExpandedTrackTap)
    }
}
