package com.example.myapplication.agent.runtime

import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.session.SessionStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AgentRuntimeUnknownResultCrashWindowTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun startupSurfacesUnknownToolResultWhenCheckpointOutrunsIdleSessionSnapshot() = runTest {
        val sessionStore = SessionStore(File(temp.root, "sessions.txt"))
        val checkpointStore = TaskCheckpointStore(File(temp.root, "checkpoints.tsv"))
        val session = ChatSession(
            id = "crash-window-session",
            taskStatus = TaskStatus.IDLE,
            conversationBlocks = listOf(
                ConversationBlock.Text("old-turn", "previous request", isUser = true),
            ),
        )
        sessionStore.save(listOf(session), session.id).getOrThrow()

        // The tool may already have taken effect, while the debounced session snapshot
        // still contains only the previous turn. The checkpoint is the durable evidence.
        checkpointStore.save(
            taskId = session.id,
            status = TaskCheckpointStatus.RECOVERY_REQUIRED,
            cursor = 3L,
            requestId = "new-turn-before-crash",
            detailCode = "tool_result_unknown",
        ).getOrThrow()

        val gatewayCreations = AtomicInteger()
        val runtime = AgentRuntime(
            sessionStore = sessionStore,
            gatewayFactory = {
                gatewayCreations.incrementAndGet()
                error("startup recovery must not create a gateway or replay tools")
            },
            scope = backgroundScope,
            checkpointStore = checkpointStore,
        )

        val restored = runtime.state.value
        assertEquals(session.conversationBlocks, restored.activeSession.conversationBlocks)
        assertEquals(TaskStatus.INTERRUPTED, restored.activeSession.taskStatus)
        assertFalse(restored.hasActiveTasks)
        assertTrue(restored.activeTask.agentState.errorMessage.orEmpty().contains("核对"))
        assertEquals(0, gatewayCreations.get())
        runtime.shutdown()
    }
}
