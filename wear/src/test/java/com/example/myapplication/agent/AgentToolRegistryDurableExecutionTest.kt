package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.runtime.AgentRunIdentity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentToolRegistryDurableExecutionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun sameInvocationAfterRestartUsesTerminalReceiptWithoutRepeatingEffect() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val auditFile = File(temp.root, "audit.jsonl")
        val identity = AgentRunIdentity("run-1", "request-1", 1L)
        val call = ToolCall("provider-call-1", "device", """{"action":"app_power","ultraSaving":true}""")
        var effects = 0

        fun registry(): AgentToolRegistry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(AuditLogStore(auditFile))
            onPowerModeChange = { effects++ }
        }

        val firstRegistry = registry()
        val first = firstRegistry.executePreparedTool(
            call,
            firstRegistry.preparedToolPolicy(call),
            identity,
            invocationId = "invocation-1",
        )
        assertEquals("first dispatch should reach the fixture effect", 1, effects)
        assertTrue(first.output, !first.isError)

        val restartedRegistry = registry()
        val repeated = restartedRegistry.executePreparedTool(
            call,
            restartedRegistry.preparedToolPolicy(call),
            identity,
            invocationId = "invocation-1",
        )
        assertEquals("durable terminal receipt must suppress a second side effect", 1, effects)
        assertTrue(repeated.isError)
        assertEquals("tool_invocation_already_recorded", JSONObject(repeated.output).getString("error_type"))
    }

    @Test
    fun intentWithoutReceiptAfterRestartIsUnknownAndNeverDispatchedAgain() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val auditFile = File(temp.root, "audit.jsonl")
        val identity = AgentRunIdentity("run-2", "request-2", 3L)
        val call = ToolCall("provider-call-2", "device", """{"action":"app_power","ultraSaving":false}""")
        val intent = ToolInvocationIntent(
            runId = identity.runId,
            requestId = identity.requestId,
            ownerEpoch = identity.ownerEpoch,
            invocationId = "invocation-2",
            toolName = call.name,
            argumentDigest = AuditLogStore.digestArguments(call.arguments),
        )
        assertEquals(ToolInvocationAdmission.CLAIMED, AuditLogStore(auditFile).beginToolInvocation(intent).getOrThrow())

        var effects = 0
        val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(AuditLogStore(auditFile))
            onPowerModeChange = { effects++ }
        }
        val result = registry.executePreparedTool(
            call,
            registry.preparedToolPolicy(call),
            identity,
            invocationId = "invocation-2",
        )

        assertEquals(0, effects)
        assertTrue(result.isError)
        assertEquals("tool_result_unknown", JSONObject(result.output).getString("error_type"))
    }

    @Test
    fun identityAwareExecutionFailsClosedWithoutDurableJournal() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var effects = 0
        val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(AuditLogSink { Result.success(Unit) })
            onPowerModeChange = { effects++ }
        }
        val call = ToolCall("provider-call-3", "device", """{"action":"app_power","ultraSaving":true}""")
        val result = registry.executePreparedTool(
            call,
            registry.preparedToolPolicy(call),
            AgentRunIdentity("run-3", "request-3", 1L),
            invocationId = "invocation-3",
        )

        assertEquals(0, effects)
        assertTrue(result.isError)
        assertEquals("tool_execution_journal_unavailable", JSONObject(result.output).getString("error_type"))
    }

    @Test
    fun effectWithFailedTerminalJournalWriteReturnsUnknownInsteadOfSuccess() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var effects = 0
        val journal = object : AuditLogSink, ToolInvocationJournal {
            private var claimed: ToolInvocationIntent? = null

            override fun append(record: AuditRecord): Result<Unit> = Result.success(Unit)

            override fun beginToolInvocation(intent: ToolInvocationIntent): Result<ToolInvocationAdmission> {
                claimed = intent
                return Result.success(ToolInvocationAdmission.CLAIMED)
            }

            override fun recordToolInvocationReceipt(receipt: ToolInvocationReceipt): Result<Boolean> =
                Result.failure(java.io.IOException("receipt fsync failed"))

            override fun findToolInvocation(runId: String, invocationId: String): Result<ToolInvocationState?> =
                Result.success(claimed?.let { ToolInvocationState(it, null) })
        }
        val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(journal)
            onPowerModeChange = { effects++ }
        }
        val call = ToolCall("provider-call-4", "device", """{"action":"app_power","ultraSaving":true}""")
        val result = registry.executePreparedTool(
            call,
            registry.preparedToolPolicy(call),
            AgentRunIdentity("run-4", "request-4", 9L),
            invocationId = "invocation-4",
        )

        assertEquals(1, effects)
        assertTrue(result.isError)
        assertEquals("unknown", JSONObject(result.output).getString("status"))
        assertEquals("tool_audit_unavailable", JSONObject(result.output).getString("error_type"))
        assertFalse("一次成功工具效果不能因写 receipt 失败而显示成功", result.output.contains("\"status\":\"success\""))
    }

    @Test
    fun failedIntentDurabilityBlocksTheEffect() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var effects = 0
        val journal = object : AuditLogSink, ToolInvocationJournal {
            override fun append(record: AuditRecord): Result<Unit> = Result.success(Unit)
            override fun beginToolInvocation(intent: ToolInvocationIntent): Result<ToolInvocationAdmission> =
                Result.failure(java.io.IOException("intent fsync failed"))
            override fun recordToolInvocationReceipt(receipt: ToolInvocationReceipt): Result<Boolean> =
                Result.failure(IllegalStateException("intent did not commit"))
            override fun findToolInvocation(runId: String, invocationId: String): Result<ToolInvocationState?> =
                Result.success(null)
        }
        val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(journal)
            onPowerModeChange = { effects++ }
        }
        val call = ToolCall("provider-call-5", "device", """{"action":"app_power","ultraSaving":false}""")
        val result = registry.executePreparedTool(
            call,
            registry.preparedToolPolicy(call),
            AgentRunIdentity("run-5", "request-5", 9L),
            invocationId = "invocation-5",
        )

        assertEquals(0, effects)
        assertTrue(result.isError)
        assertEquals("tool_execution_journal_unavailable", JSONObject(result.output).getString("error_type"))
    }

    @Test
    fun intentWithApprovalReferenceIsDurableBeforeUserReviewAndDeclineIsTerminal() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = File(temp.root, "approval-audit.jsonl")
        val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(AuditLogStore(file))
        }
        val identity = AgentRunIdentity("run-approval", "request-approval", 2L)
        val call = ToolCall("provider-approval", "device", """{"action":"app_power","ultraSaving":true}""")
        var effects = 0
        registry.onPowerModeChange = { effects++ }

        val prepared = registry.prepareToolInvocation(
            call,
            registry.preparedToolPolicy(call),
            identity,
            invocationId = "invocation-approval",
            approvalRef = "approval-9",
        )
        assertTrue(prepared is ToolInvocationPreparation.Ready)
        val state = AuditLogStore(file).findToolInvocation("run-approval", "invocation-approval").getOrThrow()
        assertEquals("approval-9", state?.intent?.approvalRef)
        assertEquals(null, state?.receipt)
        assertEquals(0, effects)

        val permit = (prepared as ToolInvocationPreparation.Ready).permit
        assertTrue(registry.completePreparedToolInvocation(permit, ToolInvocationOutcome.DECLINED, "user-declined"))
        assertEquals(0, effects)
        val terminal = AuditLogStore(file).findToolInvocation("run-approval", "invocation-approval").getOrThrow()
        assertEquals(ToolInvocationOutcome.DECLINED, terminal?.receipt?.outcome)
        assertFalse("同一permit只能终结一次", registry.completePreparedToolInvocation(permit, ToolInvocationOutcome.DECLINED, "again"))
    }

    @Test
    fun approvedPermitCanDispatchOnlyOnce() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = File(temp.root, "approved-audit.jsonl")
        val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(AuditLogStore(file))
        }
        val call = ToolCall("provider-approved", "device", """{"action":"app_power","ultraSaving":true}""")
        val identity = AgentRunIdentity("run-approved", "request-approved", 2L)
        var effects = 0
        registry.onPowerModeChange = { effects++ }
        val permit = (registry.prepareToolInvocation(
            call, registry.preparedToolPolicy(call), identity, "invocation-approved", "approval-10",
        ) as ToolInvocationPreparation.Ready).permit

        val first = registry.executePreparedTool(call, registry.preparedToolPolicy(call), permit)
        val repeated = registry.executePreparedTool(call, registry.preparedToolPolicy(call), permit)

        assertEquals(1, effects)
        assertTrue(first.output, !first.isError)
        assertEquals("tool_invocation_conflict", JSONObject(repeated.output).getString("error_type"))
    }

    @Test
    fun approvalPermitCannotBeReusedForDifferentArguments() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = File(temp.root, "approval-mismatch.jsonl")
        val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(AuditLogStore(file))
        }
        val original = ToolCall("provider-original", "device", """{"action":"app_power","ultraSaving":true}""")
        val identity = AgentRunIdentity("run-mismatch", "request-mismatch", 1L)
        var effects = 0
        registry.onPowerModeChange = { effects++ }
        val permit = (registry.prepareToolInvocation(
            original, registry.preparedToolPolicy(original), identity, "invocation-mismatch", "approval-mismatch",
        ) as ToolInvocationPreparation.Ready).permit

        val wrongCall = original.copy(arguments = """{"action":"app_power","ultraSaving":false}""")
        val result = registry.executePreparedTool(wrongCall, registry.preparedToolPolicy(wrongCall), permit)

        assertEquals(0, effects)
        assertEquals("tool_invocation_conflict", JSONObject(result.output).getString("error_type"))
        assertEquals(
            ToolInvocationOutcome.NOT_RUN,
            AuditLogStore(file).findToolInvocation(identity.runId, "invocation-mismatch").getOrThrow()?.receipt?.outcome,
        )
    }
}
