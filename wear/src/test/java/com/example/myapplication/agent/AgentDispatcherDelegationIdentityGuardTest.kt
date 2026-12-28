package com.example.myapplication.agent

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/** Static seam guard: nested delegation must retain parent invocation identity. */
class AgentDispatcherDelegationIdentityGuardTest {
    private val dispatcher = readProjectFile("src/main/java/com/example/myapplication/agent/AgentDispatcher.kt")
    private val registry = readProjectFile("src/main/java/com/example/myapplication/agent/AgentToolRegistry.kt")

    @Test
    fun childExecutionCarriesDelegationEdgeAndContext() {
        val child = dispatcher.substring(
            dispatcher.indexOf("private suspend fun executeSubAgentTool("),
            dispatcher.indexOf("private fun rejectedToolResult("),
        )
        assertTrue(child.contains("ToolInvocationContextElement(invocationId)"))
        assertTrue(child.contains("delegationIdentity"))
        assertTrue(child.contains("harnessRecorder?.record"))
    }

    @Test
    fun registryUsesIdentityAwareBindingWhenParentContextExists() {
        assertTrue(registry.contains("ToolInvocationContextElement"))
        assertTrue(registry.contains("bindSubAgentRunnerWithIdentity"))
        assertTrue(registry.contains("parentInvocationId"))
    }
}
