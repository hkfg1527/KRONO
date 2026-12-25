package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.capability.ScopedToolCapability
import com.example.myapplication.agent.runtime.AgentRunIdentity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * A05 integration red test.  The registry's identity-aware durable permit must
 * carry and enforce the one-shot, run-scoped capability; the standalone
 * ScopedToolCapability contract is not enough.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentToolRegistryCapabilityIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun revokedCapabilityBlocksTheRealDurableRegistryEntryBeforeSideEffect() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val preferences = AgentPreferences(FakeSharedPreferences())
        val auditFile = File(temp.root, "audit.jsonl")
        var effects = 0
        val registry = AgentToolRegistry(app, preferences).apply {
            bindAuditLogStore(AuditLogStore(auditFile))
            onPowerModeChange = { effects++ }
        }
        val identity = AgentRunIdentity("cap-run", "cap-request", 7L)
        val call = ToolCall(
            id = "cap-call",
            name = "device",
            arguments = "{\"action\":\"app_power\",\"ultraSaving\":true}",
        )

        val prepared = registry.prepareToolInvocation(
            call = call,
            prepared = registry.preparedToolPolicy(call),
            runIdentity = identity,
            invocationId = "cap-invocation",
            approvalRef = "cap-approval",
        )
        assertTrue("durable prepare must issue a ready permit", prepared is ToolInvocationPreparation.Ready)
        val permit = (prepared as ToolInvocationPreparation.Ready).permit
        val capability = permitCapability(permit)
        assertNotNull("durable permit must carry a scoped capability", capability)
        assertEquals(identity.runId, capability.scope.runId)
        assertEquals(identity.requestId, capability.scope.requestId)
        assertEquals(identity.ownerEpoch, capability.scope.ownerEpoch)
        assertEquals(call.name, capability.scope.toolName)
        assertEquals("cap-invocation", capability.scope.invocationId)

        capability.revoke()
        val result = registry.executePreparedTool(call, registry.preparedToolPolicy(call), permit)

        assertEquals("revoked capability must block the actual device side effect", 0, effects)
        assertTrue(result.isError)
        assertEquals("tool_capability_rejected", JSONObject(result.output).getString("error_type"))
        assertEquals(
            ToolInvocationOutcome.NOT_RUN,
            AuditLogStore(auditFile).findToolInvocation(identity.runId, "cap-invocation")
                .getOrThrow()?.receipt?.outcome,
        )
    }

    private fun permitCapability(permit: PreparedToolInvocationPermit): ScopedToolCapability {
        val field = permit.javaClass.getDeclaredField("capability").apply { isAccessible = true }
        return requireNotNull(field.get(permit) as? ScopedToolCapability) {
            "prepared durable permit did not expose its scoped capability"
        }
    }
}
