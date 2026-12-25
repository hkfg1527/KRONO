package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.runtime.AgentRunIdentity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherBudgetPermitClosureTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun budgetRejectedPreparedPermitIsClosedWithNotRunReceipt() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val auditFile = File(temp.root, "audit.jsonl")
        temp.newFile("audit.jsonl")
        val registry = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences())).apply {
            bindAuditLogStore(AuditLogStore(auditFile))
        }
        val identity = AgentRunIdentity("run-budget", "request-budget", 1L)
        val call = ToolCall("provider-budget", "device", """{"action":"app_power","ultraSaving":true}""")
        val prepared = registry.prepareToolInvocation(
            call,
            registry.preparedToolPolicy(call),
            identity,
            invocationId = "invocation-budget",
            approvalRef = "invocation-budget",
        )
        val permit = (prepared as ToolInvocationPreparation.Ready).permit

        assertTrue(
            registry.completePreparedToolInvocation(
                permit,
                ToolInvocationOutcome.NOT_RUN,
                "tool-budget-exhausted",
            )
        )
        val executionJournal = File(temp.root, "tool-execution-ledger.jsonl")
        val rows = executionJournal.readLines().map(::JSONObject)
        assertTrue(rows.any {
            it.optString("phase") == "RECEIPT" &&
                it.optString("outcome") == ToolInvocationOutcome.NOT_RUN.name
        })
    }
}
