package com.example.myapplication.presentation.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.material3.MaterialTheme
import com.example.myapplication.R
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class M3ENetDiagExpandTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w192dp-h192dp-round-mdpi")
    fun longReportCanExpandAndCollapseWithoutLosingItsContent() {
        val report = (1..7).joinToString("\n") { index ->
            "Check $index completed."
        }
        composeRule.setContent {
            CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                MaterialTheme {
                    Box(Modifier.width(176.dp)) {
                        M3ENetDiagResult(report)
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val reportNode = composeRule.onNodeWithTag(M3E_NET_DIAG_REPORT_TAG, useUnmergedTree = true)
        val collapsedHeight = reportNode.fetchSemanticsNode().boundsInRoot.height
        composeRule.onNodeWithTag(M3E_NET_DIAG_TOGGLE_TAG)
            .assertExists()
            .assertHasClickAction()
            .performClick()
        composeRule.waitForIdle()

        val expandedHeight = reportNode.fetchSemanticsNode().boundsInRoot.height
        assertTrue("展开后必须能读取超过首屏摘要的完整诊断正文", expandedHeight > collapsedHeight)
        composeRule.onNodeWithTag(M3E_NET_DIAG_TOGGLE_TAG)
            .assertExists()
            .assertHasClickAction()
            .performClick()
        val collapsedAgainHeight = reportNode.fetchSemanticsNode().boundsInRoot.height
        assertTrue("收起后恢复紧凑摘要高度 ($collapsedAgainHeight < $expandedHeight)", collapsedAgainHeight < expandedHeight)
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun shortReportDoesNotShowAnExpansionAction() {
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.width(176.dp)) {
                    M3ENetDiagResult("网络连接正常")
                }
            }
        }
        composeRule.onNodeWithTag(M3E_NET_DIAG_REPORT_TAG, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.settings_net_diag_expand))
            .assertDoesNotExist()
    }
}
