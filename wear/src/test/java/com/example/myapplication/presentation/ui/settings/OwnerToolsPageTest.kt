package com.example.myapplication.presentation.ui.settings

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.myapplication.agent.ExtensionKind
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w480dp-h900dp")
class OwnerToolsPageTest {
    @get:Rule val compose = createComposeRule()

    @Test fun openingTerminalPageIsNotPermissionToRunTheCheck() {
        val operations = Fake()
        compose.setContent { WearMaterialTheme { OwnerToolsPage(operations, onBack = {}) } }
        compose.onNodeWithText("本地 PTY 自检").performClick()
        compose.waitForIdle()
        assertEquals(0, operations.terminalStarts)
        compose.onNodeWithText("确认开始自检").performClick()
        compose.waitForIdle()
        assertEquals(1, operations.terminalStarts)
    }

    @Test fun noTrustedPackageDisablesFilePickerAndInstaller() {
        val operations = Fake()
        compose.setContent { WearMaterialTheme { OwnerToolsPage(operations, onBack = {}) } }
        compose.onNodeWithText("导入 Python Lite").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("选择 ZIP").assertIsNotEnabled()
        compose.onNodeWithText("确认校验并导入").assertIsNotEnabled()
        assertEquals(0, operations.installs)
    }

    private class Fake : OwnerOperations {
        override val modelReports = MutableStateFlow<List<OwnerModelReport>>(emptyList())
        var terminalStarts = 0
        var installs = 0
        override suspend fun hasTrustedArchive(kind: ExtensionKind) = false
        override suspend fun importArchive(action: OwnerAction.Import): OwnerOutcome {
            installs++
            return OwnerOutcome.Installed
        }
        override suspend fun terminalDiagnostic(): OwnerOutcome {
            terminalStarts++
            return OwnerOutcome.TerminalPassed
        }
        override suspend fun modelChoices() = OwnerModelChoices(null, "", emptyList())
        override suspend fun startModelTask(action: OwnerAction.Models) = OwnerOutcome.Busy
    }
}
