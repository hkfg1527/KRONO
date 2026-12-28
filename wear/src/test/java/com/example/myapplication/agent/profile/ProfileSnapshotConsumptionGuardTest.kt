package com.example.myapplication.agent.profile

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B01/B02 integration guard. ProfilePolicyStore and AgentRuntime admission tests prove that
 * an immutable snapshot is created, but they do not prove that its execution budgets reach
 * the model/tool loop. These source guards remain red until the single runtime/dispatcher
 * owner adds an explicit, per-run consumption seam.
 */
class ProfileSnapshotConsumptionGuardTest {
    private val runtime = readProjectFile("src/main/java/com/example/myapplication/agent/runtime/AgentRuntime.kt")
    private val dispatcher = readProjectFile("src/main/java/com/example/myapplication/agent/AgentDispatcher.kt")

    @Test
    fun runtimeMustForwardThePinnedSnapshotToItsGateway() {
        assertTrue(
            "AgentRuntime must pass the pinned ProfileSnapshot into the gateway send path",
            runtime.contains("setExecutionProfile") ||
                runtime.contains("sendProfileSnapshot") ||
                runtime.contains("ExecutionProfileContext"),
        )
    }

    @Test
    fun dispatcherMustConsumeAllSnapshotBudgetDimensions() {
        assertTrue(
            "Dispatcher must consume model, tool and parallel limits from the per-run snapshot",
            dispatcher.contains("ProfileSnapshot") &&
                dispatcher.contains("maxModelAttempts") &&
                dispatcher.contains("maxToolAttempts") &&
                dispatcher.contains("maxParallelTools"),
        )
    }
}
