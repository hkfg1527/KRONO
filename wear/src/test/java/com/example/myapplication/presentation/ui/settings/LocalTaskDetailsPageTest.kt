package com.example.myapplication.presentation.ui.settings

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.R
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.ToolResult
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.TaskRuntimeState
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class LocalTaskDetailsPageTest {
    @get:Rule val compose = createComposeRule()

    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun runningToolCardShowsObservedPhaseAndConservativeReceipt() {
        val session = ChatSession(taskStatus = TaskStatus.RUNNING)
        val runtime = TaskRuntimeState(
            sessionId = session.id,
            agentState = AgentExecutionState(
                prompt = "private prompt must not appear",
                activeToolCalls = listOf(ToolCall("call", "tool_name", "{\"command\":\"secret\"}")),
                completedToolResults = listOf(ToolResult("call", "tool_name", "{\"status\":\"ok\"}")),
                isExecutingTool = true,
            ),
            isExecuting = true,
        )
        val projection = projectLocalTaskDetails(
            AgentRuntimeSnapshot(listOf(session), session.id, mapOf(session.id to runtime)),
            session.id,
            unconfirmedCount = 0,
        )
        val status = context.getString(localTaskStatusLabel(TaskStatus.RUNNING))
        val phase = context.getString(
            R.string.settings_task_phase_value,
            context.getString(localTaskPhaseLabel(LocalTaskLoopPhase.TOOL_EXECUTING)),
        )
        val evidence = context.getString(R.string.settings_task_evidence_reported_ok)

        compose.setContent { WearMaterialTheme { LocalTaskStatusCard(projection) } }
        compose.onAllNodesWithText(status, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText(phase, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText(evidence, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText(context.getString(R.string.settings_task_evidence_not_durable), useUnmergedTree = true)
            .assertCountEquals(1)
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun recoveredHistoryRemainsUnknownAndProjectionLimited() {
        val session = ChatSession(taskStatus = TaskStatus.INTERRUPTED)
        val projection = projectLocalTaskDetails(
            AgentRuntimeSnapshot(
                sessions = listOf(session),
                activeSessionId = session.id,
                tasks = emptyMap(),
                projectionLimited = true,
                historyReadOnly = true,
                historyRecoveryActive = true,
            ),
            session.id,
            unconfirmedCount = 1,
        )

        compose.setContent { WearMaterialTheme { LocalTaskStatusCard(projection) } }
        compose.onAllNodesWithText(context.getString(R.string.settings_task_evidence_unknown), useUnmergedTree = true)
            .assertCountEquals(1)
        compose.onAllNodesWithText(context.getString(R.string.settings_task_evidence_current_only), useUnmergedTree = true)
            .assertCountEquals(1)
        compose.onAllNodesWithText(context.getString(R.string.settings_task_projection_limited), useUnmergedTree = true)
            .assertCountEquals(1)
        compose.onAllNodesWithText(context.getString(R.string.settings_task_evidence_not_durable), useUnmergedTree = true)
            .assertCountEquals(1)
    }
}
