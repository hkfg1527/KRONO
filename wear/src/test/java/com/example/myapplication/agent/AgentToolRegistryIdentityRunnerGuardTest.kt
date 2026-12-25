package com.example.myapplication.agent

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guard for the identity-aware sub-agent binding.
 *
 * AgentDispatcher now binds only bindSubAgentRunnerWithIdentity.  The execution
 * path must therefore select that runner before consulting the legacy nullable
 * runner.  This source guard is intentional: the Android unit-test org.json
 * stub cannot safely execute the full registry JSON boundary.
 */
class AgentToolRegistryIdentityRunnerGuardTest {

    @Test
    fun identityAwareRunnerIsSelectedBeforeLegacyUnavailableGuard() {
        val source = readProjectFile("src/main/java/com/example/myapplication/agent/AgentToolRegistry.kt")
        val body = source
            .substringAfter("private suspend fun executeRunSubAgent")
            .substringBefore("\n    private suspend fun executeSelfDefinedTool")
        val identityCall = body.indexOf("identityRunner?.invoke")
        val legacyUnavailableGuard = body.indexOf("subAgentRunner ?: return errorJson(\"subagent_unavailable\"")
        assertTrue("executeRunSubAgent must inspect identity-aware binding first", identityCall >= 0)
        assertTrue(
            "legacy null guard must not short-circuit identity-aware binding",
            legacyUnavailableGuard < 0 || identityCall < legacyUnavailableGuard,
        )
    }
}
