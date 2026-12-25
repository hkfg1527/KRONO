package com.example.myapplication.presentation.ui.settings

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import com.example.myapplication.R
import com.example.myapplication.agent.profile.ExecutionProfile
import com.example.myapplication.agent.profile.ProfileAdmission
import com.example.myapplication.agent.profile.ProfileAdmissionMode
import com.example.myapplication.agent.profile.ProfileAdmissionReason
import com.example.myapplication.agent.profile.ProfileSnapshot
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w240dp-h240dp-round-mdpi")
class ProfileAdmissionDetailsTest {
    @get:Rule val compose = createComposeRule()

    private fun choice() = SettingControl.Choice(
        ExecutionProfile.BALANCED.storageId,
        listOf(ChoiceOption(ExecutionProfile.BALANCED.storageId, R.string.settings_execution_profile_balanced)),
    )

    private fun item(snapshot: ProfileSnapshot?) = SettingItem(
        key = SettingsKey.EXECUTION_PROFILE,
        titleRes = R.string.settings_execution_profile,
        control = choice(),
        profileSnapshotPresentation = snapshot?.let(::profileSnapshotPresentation),
    )

    @Test
    fun profileDetailExplainsNextTaskScopeAndBlockedAdmission() {
        val choice = choice()
        val item = SettingItem(
            key = SettingsKey.EXECUTION_PROFILE,
            titleRes = R.string.settings_execution_profile,
            control = choice,
            profileSnapshotPresentation = ProfileSnapshotPresentation(
                profile = ExecutionProfile.BALANCED,
                strategyVersion = "stable-v0",
                admissionMode = ProfileAdmissionMode.BLOCKED,
                admissionReason = ProfileAdmissionReason.INSUFFICIENT_MEMORY,
                maxModelAttempts = 11,
                maxToolAttempts = 7,
                maxParallelTools = 0,
                maxCandidateBranches = 0,
                maxSearchDepth = 0,
                frontierMechanismsEnabled = false,
            ),
        )
        compose.setContent {
            WearMaterialTheme {
                ExecutionProfileChoicePage(item, choice, onPick = {}, onBack = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Next-task preview", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Blocked", useUnmergedTree = true).assertExists()
    }

    @Test
    fun resourceStateUnknownIsShownAsUnknown() {
        val snapshot = ProfileSnapshot(
            profile = ExecutionProfile.LAB,
            strategyVersion = "stable-v0",
            maxModelAttempts = 3,
            maxToolAttempts = 2,
            maxParallelTools = 1,
            maxCandidateBranches = 0,
            maxSearchDepth = 0,
            frontierMechanismsEnabled = false,
            admission = ProfileAdmission(
                ProfileAdmissionMode.PAUSED,
                ProfileAdmissionReason.RESOURCE_STATE_UNKNOWN,
            ),
        )
        compose.setContent {
            WearMaterialTheme {
                ExecutionProfileChoicePage(item(snapshot), choice(), onPick = {}, onBack = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Unknown", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Resource state unknown", useUnmergedTree = true).assertExists()
    }

    @Test
    fun nullObservationDoesNotFabricateReadyOrBudgets() {
        compose.setContent {
            WearMaterialTheme {
                ExecutionProfileChoicePage(item(null), choice(), onPick = {}, onBack = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("No admission observation", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Balanced", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Ready", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Effective model budget", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun previewSnapshotDoesNotReplaceManualChoice() {
        val snapshot = ProfileSnapshot(
            profile = ExecutionProfile.LAB,
            strategyVersion = "stable-v0",
            maxModelAttempts = 3,
            maxToolAttempts = 2,
            maxParallelTools = 1,
            maxCandidateBranches = 0,
            maxSearchDepth = 0,
            frontierMechanismsEnabled = false,
            admission = ProfileAdmission(
                ProfileAdmissionMode.BLOCKED,
                ProfileAdmissionReason.INSUFFICIENT_MEMORY,
            ),
        )
        compose.setContent {
            WearMaterialTheme {
                ExecutionProfileChoicePage(item(snapshot), choice(), onPick = {}, onBack = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("LAB (experimental)", useUnmergedTree = true).assertExists()
    }

    @Test
    fun officialRadioChoiceCallsManualSelectionCallback() {
        var picked: String? = null
        compose.setContent {
            WearMaterialTheme {
                SettingsScreenScaffold(
                    state = rememberTransformingLazyColumnState(),
                    onBack = {},
                    showTimeText = false,
                    showEdgeButton = false,
                ) { motion ->
                    choiceRows(
                        options = listOf("Balanced"),
                        selectedIndex = -1,
                        motion = motion,
                        keyOf = { it },
                        labelOf = { it },
                        useRadioButton = true,
                        onPick = { picked = it },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Balanced", useUnmergedTree = true).performClick()
        assertEquals("Balanced", picked)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w240dp-h240dp-round-mdpi")
class ProfileAdmissionDetailsChineseTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun previewUsesChineseStrings() {
        val choice = SettingControl.Choice(
            ExecutionProfile.BALANCED.storageId,
            listOf(ChoiceOption(ExecutionProfile.BALANCED.storageId, R.string.settings_execution_profile_balanced)),
        )
        val item = SettingItem(
            key = SettingsKey.EXECUTION_PROFILE,
            titleRes = R.string.settings_execution_profile,
            control = choice,
            profileSnapshotPresentation = null,
        )
        compose.setContent {
            WearMaterialTheme {
                ExecutionProfileChoicePage(item, choice, onPick = {}, onBack = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("下一任务预览", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("暂无准入观测", useUnmergedTree = true).assertExists()
    }
}
