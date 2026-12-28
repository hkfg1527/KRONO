package com.example.myapplication.presentation.ui.settings

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.R
import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.AuditLogStore
import com.example.myapplication.agent.ToolInvocationIntent
import com.example.myapplication.agent.ToolInvocationOutcome
import com.example.myapplication.agent.ToolInvocationReceipt
import com.example.myapplication.agent.runtime.AgentRunIdentity
import java.io.File
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.ToolResult
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.TaskCheckpoint
import com.example.myapplication.agent.runtime.TaskCheckpointStatus
import com.example.myapplication.agent.runtime.TaskRuntimeState
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    @Config(sdk = [35])
    fun savedRunShowsOnlyItsOwnReceiptsAndKeepsUnfinishedCallsUnknown() {
        val audit = AuditLogStore(File(context.cacheDir, "details/audit.jsonl"))
        val run = AgentRunIdentity.create(7)
        val other = AgentRunIdentity.create(7)
        fun add(owner: AgentRunIdentity, id: String, outcome: ToolInvocationOutcome?) {
            val intent = ToolInvocationIntent(owner.runId, owner.requestId, owner.ownerEpoch, id, "fs.read", "a".repeat(64))
            audit.beginToolInvocation(intent).getOrThrow()
            if (outcome != null) audit.recordToolInvocationReceipt(
                ToolInvocationReceipt(intent, outcome, "b".repeat(64))
            ).getOrThrow()
        }
        add(run, "one", ToolInvocationOutcome.REPORTED_OK)
        add(other, "one", ToolInvocationOutcome.FAILED)
        add(run, "two", null)
        add(run, "three", ToolInvocationOutcome.NOT_RUN)
        val checkpoint = TaskCheckpoint("session", TaskCheckpointStatus.RECOVERY_REQUIRED,
            requestId = run.requestId, updatedAtMs = 123, runId = run.runId, ownerEpoch = 7)
        val result = savedRunReceipts("session", checkpoint, audit)
        assertEquals(listOf(ToolInvocationOutcome.NOT_RUN, null, ToolInvocationOutcome.REPORTED_OK),
            result.rows.map { it.outcome })
        assertTrue(savedRunReceipts("other", checkpoint, audit).rows.isEmpty())
        assertTrue(savedRunReceipts("session", checkpoint.copy(ownerEpoch = 8), audit).rows.isEmpty())
        assertTrue(savedRunReceipts("session", checkpoint.copy(requestId = other.requestId), audit).rows.isEmpty())
        assertTrue(savedRunReceipts("session", checkpoint.copy(status = TaskCheckpointStatus.WAITING_APPROVAL), audit).rows.isEmpty())
    }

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

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun checkpointSummaryAndCardExposeRealCountsAndFailureWithoutFakingZero() {
        val summary = summarizeTaskCheckpoints(
            listOf(
                TaskCheckpoint("t1", TaskCheckpointStatus.RECOVERY_REQUIRED, updatedAtMs = 1L),
                TaskCheckpoint("t2", TaskCheckpointStatus.WAITING_APPROVAL, updatedAtMs = 2L),
                TaskCheckpoint("t3", TaskCheckpointStatus.WAITING_APPROVAL, updatedAtMs = 3L),
                TaskCheckpoint("t4", TaskCheckpointStatus.INTERRUPTED, updatedAtMs = 4L),
                TaskCheckpoint("t5", TaskCheckpointStatus.COMPLETED, updatedAtMs = 5L),
            ),
        )
        assertFalse(summary.failed)
        assertEquals(5, summary.total)
        assertEquals(1, summary.recoveryRequired)
        assertEquals(2, summary.waitingApproval)
        assertEquals(1, summary.interrupted)

        compose.setContent { WearMaterialTheme { LocalTaskCheckpointsCard(summary) } }
        compose.onAllNodesWithText(context.getString(R.string.settings_task_checkpoints_total, 5), useUnmergedTree = true)
            .assertCountEquals(1)
        compose.onAllNodesWithText(context.getString(R.string.settings_task_checkpoints_counts, 1, 2, 1), useUnmergedTree = true)
            .assertCountEquals(1)
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun checkpointCardFailureDoesNotRenderZeroCount() {
        compose.setContent { WearMaterialTheme { LocalTaskCheckpointsCard(CheckpointSummary(failed = true)) } }
        compose.onAllNodesWithText(context.getString(R.string.settings_task_checkpoints_failed), useUnmergedTree = true)
            .assertCountEquals(1)
        compose.onAllNodesWithText(context.getString(R.string.settings_task_checkpoints_total, 0), useUnmergedTree = true)
            .assertCountEquals(0)
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun resourceSummaryParsesRealValuesAndPreservesUnknowns() {
        val mib = 1024L * 1024L
        val parsed = parseDeviceResourceSummary(
            JSONObject()
                .put("ram_available_bytes", 256L * mib)
                .put("ram_total_bytes", 1024L * mib)
                .put("low_memory", true)
                .put("storage_free_bytes", 512L * mib)
                .put("storage_total_bytes", JSONObject.NULL)
                .put("battery_level_percent", 64)
                .put("battery_temperature_celsius", 36.5)
                .put("is_charging", true)
                .put("system_power_save", false),
        )
        assertEquals(256L, parsed.ramAvailableMb)
        assertEquals(1024L, parsed.ramTotalMb)
        assertEquals(true, parsed.lowMemory)
        assertEquals(512L, parsed.storageFreeMb)
        assertNull(parsed.storageTotalMb)
        assertEquals(64, parsed.batteryPercent)
        assertEquals(36.5, parsed.batteryTempC!!, 0.001)
        assertEquals(true, parsed.charging)
        assertEquals(false, parsed.powerSave)

        val unknown = parseDeviceResourceSummary(JSONObject())
        assertNull(unknown.ramAvailableMb)
        assertNull(unknown.lowMemory)
        assertNull(unknown.batteryPercent)
        assertNull(unknown.powerSave)
        assertTrue(!unknown.failed)

        compose.setContent {
            WearMaterialTheme {
                LocalTaskResourceCard(summary = parsed, refreshing = false, onRefresh = {})
            }
        }
        compose.onAllNodesWithText(
            context.getString(R.string.settings_task_resources_ram_low, "256", "1024"),
            useUnmergedTree = true,
        ).assertCountEquals(1)
        compose.onAllNodesWithText(
            context.getString(R.string.settings_task_resources_storage, "512", "—"),
            useUnmergedTree = true,
        ).assertCountEquals(1)
        compose.onAllNodesWithText(
            context.getString(R.string.settings_task_resources_power_save, context.getString(R.string.settings_task_resources_off)),
            useUnmergedTree = true,
        ).assertCountEquals(1)
    }
}
