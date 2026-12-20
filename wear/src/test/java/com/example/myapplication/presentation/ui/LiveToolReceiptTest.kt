package com.example.myapplication.presentation.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w233dp-h233dp-round-mdpi")
class LiveToolReceiptTest {
    @get:Rule val rule = createComposeRule()
    private fun show(summary: String?, running: Boolean = false) {
        rule.setContent {
            CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                SpringColoredToolPill(ConversationBlock.ToolCall("item", "fs.read", "{}", summary, running), false, {})
            }
        }
    }

    @Test fun missingReceiptNeverClaimsExecution() {
        show(null)
        rule.onNodeWithText("· 结果未确认").assertExists()
    }

    @Test fun interruptionIsVisibleWithoutExpanding() {
        show("工具已中止等待，结果未确认。请先核对。")
        rule.onNodeWithText("· 结果未确认").assertExists()
    }

    @Test fun executionOverridesTemporaryPermissionNote() {
        show("权限规则直接放行", true)
        rule.onNodeWithText("· 执行中...").assertExists()
    }
}
