package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.privilege.ShellJobManager
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RunShellSchemaAndApprovalTest {

    private fun newRegistry(prefs: AgentPreferences = AgentPreferences(FakeSharedPreferences())): AgentToolRegistry {
        val app = ApplicationProvider.getApplicationContext<Application>()
        return AgentToolRegistry(app, prefs, PrivilegedCommandRunner { cmd, _ ->
            ShellRun(command = cmd, exitCode = 0, stdout = "ok", stderr = "", backend = "DIRECT")
        })
    }

    @Test
    fun sharedProcessLimitDoesNotLetAnotherConversationReadOrStopJobs() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = ShellJobManager(
            workspaceRoot = app.filesDir,
            processStarter = { _, _, _ -> throw java.io.IOException("private launch diagnostic") }
        )
        fun registry() = AgentToolRegistry(app, AgentPreferences(FakeSharedPreferences()), sharedShellJobManager = manager)
        val owner = registry()
        val other = registry()
        suspend fun AgentToolRegistry.call(args: String) =
            JSONObject(executeTool(ToolCall("call", "run_shell", args)).output)

        val job = owner.call("""{"command":"echo test","background":true}""")
        val id = job.getString("job_id")
        assertEquals(1, owner.call("""{"action":"list"}""").getInt("count"))
        assertEquals(0, other.call("""{"action":"list"}""").getInt("count"))
        for (action in listOf("poll", "stop")) {
            val denied = other.call("""{"action":"$action","job_id":"$id"}""")
            assertEquals("job_not_found", denied.getString("error_type"))
            assertFalse(denied.toString().contains("private launch diagnostic"))
        }
        assertEquals("failed", owner.call("""{"action":"poll","job_id":"$id"}""").getString("status"))
    }

    @Test
    fun modelSchemaDoesNotRequireCommandForJobManagementActions() {
        val registry = newRegistry()
        val schema = registry.activeDefinitions()
            .firstOrNull { it.name == ShellPolicy.TOOL_RUN_SHELL }
            ?.parametersSchema
        assertNotNull("run_shell definition must be exposed when enabled", schema)
        val required = schema!!.optJSONArray("required")
        val requiredNames = (0 until (required?.length() ?: 0)).map { required!!.getString(it) }
        assertFalse(
            "run_shell schema must not unconditionally require command because list/poll/stop do not take command; got required=$requiredNames",
            "command" in requiredNames
        )
        assertTrue(schema.getJSONObject("properties").has("action"))
        assertTrue(schema.getJSONObject("properties").has("job_id"))
        assertTrue(schema.getJSONObject("properties").has("command"))
    }

    @Test
    fun listPollStopWorkWithoutCommandWhileExecValidatesCommandAndApprovalRemainsRequired() = runBlocking {
        val registry = newRegistry()
        assertTrue(
            "run_shell must remain forced-approval across exec and job management actions",
            registry.requiresApprovalAlways(ShellPolicy.TOOL_RUN_SHELL)
        )

        val listRes = registry.executeTool(ToolCall("l1", "run_shell", """{"action":"list"}"""))
        assertFalse(listRes.output, listRes.isError)
        val listJson = JSONObject(listRes.output)
        assertEquals("success", listJson.getString("status"))
        assertEquals(0, listJson.getInt("count"))

        val pollMissing = registry.executeTool(ToolCall("p1", "run_shell", """{"action":"poll"}"""))
        assertTrue(pollMissing.isError)
        assertEquals("invalid_job_id", JSONObject(pollMissing.output).getString("error_type"))

        val stopMissing = registry.executeTool(ToolCall("s1", "run_shell", """{"action":"stop","job_id":"unknown"}"""))
        assertTrue(stopMissing.isError)
        assertEquals("job_not_found", JSONObject(stopMissing.output).getString("error_type"))

        val execEmpty = registry.executeTool(ToolCall("e1", "run_shell", """{}"""))
        assertTrue(execEmpty.isError)
        assertEquals("invalid_command", JSONObject(execEmpty.output).getString("error_type"))
    }
}
