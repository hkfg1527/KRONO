package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.RuntimePendingApproval
import com.example.myapplication.agent.runtime.TaskRuntimeState
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class RuntimeWireTest {
    @Test fun activeSnapshotKeepsApprovalIdentityAndProgressButDoesNotCopySourceImages() {
        val blocks = listOf(ConversationBlock.Text("block", "prompt", isUser = true, imageCount = 1))
        val session = ChatSession("s", "active", 1, blocks, history = listOf(
            ChatMessage(AgentRole.USER, "prompt", imageDataUrls = listOf("data:image/png;base64,sensitivebytes"))
        ), taskStatus = TaskStatus.WAITING_APPROVAL)
        val other = ChatSession("other", "other", 2, listOf(ConversationBlock.Text("o", "private older text")))
        val approval = RuntimePendingApproval("s", "query", RiskAssessment(commandText = "test query"),
            requestId = "specific-approval")
        val task = TaskRuntimeState("s", AgentExecutionState("prompt", conversationBlocks = blocks),
            isExecuting = true, pendingApproval = approval, approvalTimeoutSeq = 3)
        val encoded = RuntimeWire.snapshot(AgentRuntimeSnapshot(listOf(other, session), "s", mapOf("s" to task)))
        val decoded = RuntimeWire.decode(encoded)!!
        assertEquals("s", decoded.activeSessionId)
        assertEquals(approval, decoded.activeTask.pendingApproval)
        assertEquals(3L, decoded.activeTask.approvalTimeoutSeq)
        assertEquals(blocks, decoded.activeTask.agentState.conversationBlocks)
        assertTrue(decoded.activeSession.history.single().imageDataUrls.isEmpty())
        assertTrue(decoded.sessions.first().conversationBlocks.isEmpty())
        assertFalse(encoded.toString(Charsets.UTF_8).contains("sensitivebytes"))
    }

    @Test fun malformedAndOverBudgetSnapshotsAreRejected() {
        assertNull(RuntimeWire.decode("invalid".toByteArray()))
        assertNull(RuntimeWire.decode(ByteArray(RuntimeWire.MAX_SNAPSHOT + 1)))
    }

    @Test fun anOlderLiveTaskStillCountsTowardActiveRenewalOutsideTheArchiveWindow() {
        val sessions = List(300) {
            ChatSession(id = "s$it", title = "session $it", createdAt = it.toLong(), conversationBlocks = emptyList())
        }
        val task = TaskRuntimeState("s299", AgentExecutionState("long task"), isExecuting = true)
        val encoded = RuntimeWire.snapshot(AgentRuntimeSnapshot(sessions, "s0", mapOf("s299" to task)))
        val decoded = RuntimeWire.decode(encoded)!!
        assertEquals(256, decoded.sessions.size)
        assertTrue(decoded.hasActiveTasks)
        assertTrue(decoded.tasks.getValue("s299").isExecuting)
        assertEquals("s0", decoded.activeSessionId)
    }
}
