package com.example.myapplication.presentation.ui.settings

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.TaskRuntimeState
import com.example.myapplication.agent.workspace.OwnerArtifactArchive
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w480dp-h900dp")
class OwnerArtifactsPageTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun pageEnablesCaptureWhenOwnerStartsAfterPageOpens() {
        val owner = FakeOwner()
        val archive = archive()
        compose.setContent {
            WearMaterialTheme {
                OwnerArtifactsPage(
                    onBack = {},
                    archive = archive,
                    owner = owner,
                )
            }
        }

        compose.onNodeWithText("留存此文件").assertDoesNotExist()
        compose.runOnIdle { owner.startTask("session-started-after-open") }

        compose.onNodeWithText("留存此文件").assertExists()
        compose.onNode(hasSetTextAction()).performTextInput("report.txt")
        compose.onNodeWithText("留存此文件").performClick()
        compose.waitForIdle()

        assertEquals(listOf("session-started-after-open"), owner.retainedSessions)
    }

    @Test
    fun pageRetainsAgainstTheSessionThatIsActiveWhenCaptureIsPressed() {
        val owner = FakeOwner().apply { startTask("session-first") }
        val archive = archive()
        compose.setContent {
            WearMaterialTheme {
                OwnerArtifactsPage(
                    onBack = {},
                    archive = archive,
                    owner = owner,
                )
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("report.txt")

        compose.runOnIdle { owner.startTask("session-switched-to") }
        compose.onNodeWithText("留存此文件").performClick()
        compose.waitForIdle()

        assertEquals(listOf("session-switched-to"), owner.retainedSessions)
    }

    private fun archive() = OwnerArtifactArchive(
        File(System.getProperty("java.io.tmpdir"), "owner-artifacts-page-test-${System.nanoTime()}"),
    )

    private class FakeOwner : OwnerArtifactsPageOwner {
        override val state = MutableStateFlow<AgentRuntimeSnapshot?>(null)
        val retainedSessions = mutableListOf<String>()

        override fun canRetainOwnerArtifact(sessionId: String): Boolean =
            state.value?.let { snapshot ->
                snapshot.activeSessionId == sessionId && snapshot.activeTask.isExecuting
            } == true

        override suspend fun retainOwnerArtifact(
            sessionId: String,
            name: String,
            archive: OwnerArtifactArchive,
        ): OwnerArtifactArchive.Item? {
            if (!canRetainOwnerArtifact(sessionId)) return null
            retainedSessions += sessionId
            return null
        }

        fun startTask(sessionId: String) {
            state.value = AgentRuntimeSnapshot(
                sessions = emptyList(),
                activeSessionId = sessionId,
                tasks = mapOf(
                    sessionId to TaskRuntimeState(
                        sessionId = sessionId,
                        agentState = AgentExecutionState(prompt = "task"),
                        isExecuting = true,
                    ),
                ),
            )
        }
    }
}
