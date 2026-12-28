package com.example.myapplication.presentation.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.material3.MaterialTheme
import com.example.myapplication.R
import com.example.myapplication.agent.contract.MemoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
// 自动换行与按钮宽度都依赖实际字形度量，不能依赖模拟文本的固定字符宽度。
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class M3EMemoryEntryExpandTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w192dp-h192dp-round-mdpi")
    fun longMemoryEntryExpandsAndCollapsesWithAccessibleState() {
        val entry = MemoryEntry(
            id = "long-memory",
            content = List(8) {
                "This saved preference should remain readable on a small circular watch display."
            }.joinToString(" "),
        )
        composeRule.setContent {
            CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                MaterialTheme {
                    Box(Modifier.width(176.dp)) {
                        M3EMemoryEntryCard(entry = entry, onDelete = {})
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val entryText = composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_TEXT_TAG, useUnmergedTree = true)
        val collapsedHeight = entryText.fetchSemanticsNode().boundsInRoot.height
        val expandAction = composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EXPAND_TAG)
            .assertExists()
            .assertHasClickAction()
            .assertIsNotSelected()
        val collapsedAction = expandAction.fetchSemanticsNode().boundsInRoot
        assertTrue("展开操作高度至少为 40dp", collapsedAction.height >= 40.dp.value)
        assertTrue("展开操作宽度至少为 40dp", collapsedAction.width >= 40.dp.value)
        composeRule.onNodeWithText(context.getString(R.string.settings_memory_entry_expand)).assertExists()
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EXPAND_TAG).performClick()
        composeRule.waitForIdle()

        val expandedHeight = entryText.fetchSemanticsNode().boundsInRoot.height
        assertTrue("展开后长记忆正文应增加可读行数", expandedHeight > collapsedHeight)
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EXPAND_TAG)
            .assertIsSelected()
        composeRule.onNodeWithText(context.getString(R.string.settings_memory_entry_collapse)).assertExists()
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EXPAND_TAG).performClick()
        composeRule.waitForIdle()

        val collapsedAgainHeight = entryText.fetchSemanticsNode().boundsInRoot.height
        assertTrue("收起后恢复紧凑正文高度", collapsedAgainHeight < expandedHeight)
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w192dp-h192dp-round-mdpi")
    fun largeTextKeepsDeleteTappableBesideTheExpandAction() {
        var deletions = 0
        composeRule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.3f),
                LocalAnimationsEnabled provides false,
            ) {
                MaterialTheme {
                    Box(Modifier.width(176.dp)) {
                        M3EMemoryEntryCard(
                            entry = MemoryEntry("large-text", "A long saved watch preference. ".repeat(8)),
                            onDelete = { deletions++ },
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val expand = composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EXPAND_TAG)
            .assertHasClickAction()
            .assertIsNotSelected()
        val delete = composeRule.onNodeWithTag(M3E_MEMORY_DELETE_ACTION_TAG).assertHasClickAction()
        val bounds = delete.fetchSemanticsNode().boundsInRoot
        val minimum = with(composeRule.density) { 40.dp.toPx() }
        assertTrue("删除键与展开键并排时应保留 40dp 触控区，实际 $bounds", bounds.width >= minimum && bounds.height >= minimum)
        delete.performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(1, deletions) }
        expand.assertIsNotSelected()
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun shortMemoryEntryKeepsOnlyTheDeleteAction() {
        composeRule.setContent {
            MaterialTheme {
                Box(Modifier.width(176.dp)) {
                    M3EMemoryEntryCard(
                        entry = MemoryEntry(id = "short-memory", content = "每天早上先看天气。"),
                        onDelete = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_TEXT_TAG, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EXPAND_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(M3E_MEMORY_DELETE_ACTION_TAG)
            .assertExists()
            .assertHasClickAction()
    }
}
