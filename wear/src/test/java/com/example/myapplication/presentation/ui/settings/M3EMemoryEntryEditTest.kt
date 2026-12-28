package com.example.myapplication.presentation.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import com.example.myapplication.R
import com.example.myapplication.agent.contract.MemoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class M3EMemoryEntryEditTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w192dp-h192dp-round-mdpi")
    fun editSavesByStableIdAndKeepsCardOutOfDeleteFlow() {
        var update: Pair<String, String>? = null
        val entry = MemoryEntry(
            id = "memory-17",
            content = "Use compact replies",
            index = 3,
            createdAt = 11L,
            updatedAt = 12L,
            category = "preference",
        )
        composeRule.setContent {
            MaterialTheme {
                M3EMemoryEntryCard(
                    entry = entry,
                    onUpdate = { id, content -> update = id to content; true },
                    onDelete = {},
                )
            }
        }

        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EDIT_TAG).assertHasClickAction().performClick()
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EDIT_FIELD_TAG).performTextReplacement("Modified preference")
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_SAVE_TAG).performClick()

        composeRule.runOnIdle {
            assertEquals("memory-17", update?.first)
            assertEquals("Modified preference", update?.second)
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun cancelDoesNotCallPersistence() {
        var calls = 0
        composeRule.setContent {
            MaterialTheme {
                M3EMemoryEntryCard(
                    entry = MemoryEntry("memory-cancel", "保留原文"),
                    onUpdate = { _, _ -> calls += 1; true },
                    onDelete = {},
                )
            }
        }

        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EDIT_TAG).performClick()
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EDIT_FIELD_TAG).performTextReplacement("不应保存")
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_CANCEL_TAG).performClick()

        composeRule.runOnIdle { assertEquals(0, calls) }
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EDIT_FIELD_TAG).assertDoesNotExist()
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w192dp-h192dp-round-mdpi")
    fun failedUpdateKeepsEditorOpenAndShowsRetryableState() {
        var calls = 0
        composeRule.setContent {
            MaterialTheme {
                M3EMemoryEntryCard(
                    entry = MemoryEntry("memory-fail", "Original"),
                    onUpdate = { _, _ -> calls += 1; false },
                    onDelete = {},
                )
            }
        }

        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EDIT_TAG).performClick()
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_SAVE_TAG).performClick()

        composeRule.runOnIdle { assertEquals(1, calls) }
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EDIT_FIELD_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_SAVE_FAILED_TAG, useUnmergedTree = true).assertExists()
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w480dp-h900dp")
    fun memoryListPageRefreshesEntryTextAfterSuccessfulEdit() {
        val backingEntries = mutableListOf(
            MemoryEntry(
                id = "memory-list-1",
                content = "Old reply style",
                index = 0,
                createdAt = 10L,
                updatedAt = 10L,
                category = "preference",
            ),
        )
        var updates = 0
        var loads = 0
        val item = SettingItem(
            key = SettingsKey.MEMORY_MANAGE,
            titleRes = R.string.settings_row_memory_manage,
            summaryRes = R.string.settings_summary_memory_manage,
            control = SettingControl.MemoryList(count = backingEntries.size),
        )

        composeRule.setContent {
            CompositionLocalProvider(LocalAnimationsEnabled provides false) {
                MaterialTheme {
                    M3EMemoryListPage(
                        item = item,
                        initialEntries = backingEntries.toList(),
                        onLoadEntries = {
                            loads += 1
                            backingEntries.toList()
                        },
                        onAddEntry = { null },
                        onDeleteEntry = { false },
                        onClearOnlyMemory = {},
                        onBack = {},
                        onUpdateEntry = { id, content ->
                            updates += 1
                            val idx = backingEntries.indexOfFirst { it.id == id }
                            if (idx < 0) {
                                false
                            } else {
                                backingEntries[idx] = backingEntries[idx].copy(content = content, updatedAt = 20L)
                                true
                            }
                        },
                    )
                }
            }
        }

        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_TEXT_TAG, useUnmergedTree = true)
            .assertTextEquals("Old reply style")

        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EDIT_TAG).performClick()
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EDIT_FIELD_TAG).performTextReplacement("Updated reply style")
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_SAVE_TAG).performClick()

        composeRule.runOnIdle {
            assertEquals(1, updates)
            assertEquals(1, loads)
            assertEquals("Updated reply style", backingEntries.single().content)
        }
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_EDIT_FIELD_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(M3E_MEMORY_ENTRY_TEXT_TAG, useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals("Updated reply style")
    }
}
