package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.broker.TaskModelOptIn
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.runtime.HarnessEventKind
import com.example.myapplication.agent.runtime.HarnessStopReason
import com.example.myapplication.agent.runtime.AgentRunIdentity
import com.example.myapplication.agent.runtime.TaskCheckpointStatus
import com.example.myapplication.agent.runtime.TaskCheckpointStore
import com.example.myapplication.agent.session.SessionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherHarnessEventTest {
    @Test
    fun missingApiKeyEmitsTaskStartAndFailureWithoutPromptContent() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = AgentPreferences(FakeSharedPreferences()).apply { apiKey = "" }
        val dispatcher = AgentDispatcher(context, AgentToolRegistry(context, prefs), prefs)
        val sensitivePrompt = "secret prompt must never enter harness events"
        val identity = AgentRunIdentity.create(ownerEpoch = 42L)

        dispatcher.executeUserPrompt(sensitivePrompt, runIdentity = identity) {}

        val events = dispatcher.harnessEventLog.checkpoint().events
        assertEquals(listOf(HarnessEventKind.TASK_STARTED, HarnessEventKind.TASK_FAILED), events.map { it.kind })
        assertEquals(HarnessStopReason.ERROR, events.last().stopReason)
        assertTrue(events.all { it.taskId == events.first().taskId })
        assertTrue(events.all { it.runId == identity.runId && it.ownerEpoch == identity.ownerEpoch })
        assertTrue(events.all { it.taskId == identity.requestId })
        assertTrue(events.first().taskId.matches(Regex("^[0-9a-fA-F-]{36}$")))
        assertFalse(events.joinToString().contains(sensitivePrompt))
    }

    @Test
    fun loopbackTaskOptInEmitsTerminalHarnessFailure() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = AgentPreferences(FakeSharedPreferences()).apply { apiKey = "not-used" }
        val dispatcher = AgentDispatcher(context, AgentToolRegistry(context, prefs), prefs)
        val identity = AgentRunIdentity.create(ownerEpoch = 7L)
        var terminal: AgentExecutionState? = null

        withContext(TaskModelOptIn(setOf("fixture"), loopback = true)) {
            dispatcher.executeUserPrompt("controlled fixture", runIdentity = identity) { terminal = it }
        }

        val events = dispatcher.harnessEventLog.checkpoint().events
        assertEquals(listOf(HarnessEventKind.TASK_STARTED, HarnessEventKind.TASK_FAILED), events.map { it.kind })
        assertEquals(HarnessStopReason.ERROR, events.last().stopReason)
        assertEquals(identity.runId, events.last().runId)
        assertEquals(identity.ownerEpoch, events.last().ownerEpoch)
        assertEquals(events.last(), terminal?.terminalEvent)
        assertTrue(terminal?.isFinished == true)
    }

    @Test
    fun unknownFinalAuditReceiptStopsBatchAndRecordsRecoveryRequired() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val preferences = workspacePreferences(server)
            val registry = AgentToolRegistry(context, preferences)
            val auditRecords = mutableListOf<AuditRecord>()
            val dispatcher = AgentDispatcher(context, registry, preferences)
            registry.bindAuditLogStore(failingAuditJournal(context, auditRecords, "simulated final audit failure"))
            dispatcher.onRequireConfirmation = { _, _, _ -> true }
            val states = CopyOnWriteArrayList<AgentExecutionState>()
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("验证审计尾记录") { states += it }
            }

            server.accept().use { socket ->
                writeJsonResponse(socket, toolCallsResponse(
                    "audit-first", "audit-first.txt", "first",
                    "audit-next", "audit-next.txt", "must-not-run",
                ))
            }
            job.await()

            val workspace = File(context.filesDir, "workspace")
            assertTrue("首个工具已实际写入，审计失败后只能报告未知", File(workspace, "audit-first.txt").isFile)
            assertFalse("未知回执后同批后续工具必须无副作用", File(workspace, "audit-next.txt").exists())

            val toolMessages = dispatcher.getConversationHistory().filter { it.role == AgentRole.TOOL }
            assertEquals(2, toolMessages.size)
            assertEquals("unknown", JSONObject(toolMessages[0].content!!).getString("status"))
            assertEquals("succeeded", JSONObject(toolMessages[0].content!!).getString("operation_status"))
            assertEquals("not_run", JSONObject(toolMessages[1].content!!).getString("status"))
            assertTrue(JSONObject(toolMessages[1].content!!).getString("message").contains("未执行"))

            val finalState = states.last()
            assertTrue(finalState.isFinished)
            assertTrue(finalState.errorMessage.orEmpty().contains("结果未确认"))
            val events = dispatcher.harnessEventLog.checkpoint().events
            assertEquals(HarnessEventKind.TASK_FAILED, events.last().kind)
            assertEquals(HarnessStopReason.RECOVERY_REQUIRED, events.last().stopReason)
            assertEquals("tool_result_unknown", events.last().detailCode)
            assertEquals(listOf(AuditOutcome.STARTED, AuditOutcome.SUCCEEDED), auditRecords.map { it.outcome })
        }
    }

    @Test
    fun runtimeKeepsUnconfirmedReceiptAndCursorSeparateFromNextRequest() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val file = File(context.filesDir, "checkpoints.tsv")
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val preferences = workspacePreferences(server)
            val registry = AgentToolRegistry(context, preferences)
            val dispatcher = AgentDispatcher(context, registry, preferences)
            registry.bindAuditLogStore(failingAuditJournal(context, mutableListOf(), "private failure text"))
            val sessions = File(context.filesDir, "sessions.txt")
            fun openOwner(engine: AgentDispatcher) = AgentRuntime(SessionStore(sessions), { AgentRepository(engine, preferences) },
                checkpointStore = TaskCheckpointStore(file), approvalCollapseMs = 0L)
            val runtime = openOwner(dispatcher)
            val id = runtime.state.value.activeSessionId
            try {
                assertTrue(runtime.startTask(id, "private task"))
                server.accept().use { socket ->
                    writeJsonResponse(socket, toolCallsResponse(
                        "private-id", "first.txt", "private-content",
                        "later-id", "later.txt", "must-not-run",
                    ))
                }
                finishFirstWrite(runtime, id)
                assertTrue(File(context.filesDir, "workspace/first.txt").isFile)
                assertFalse(File(context.filesDir, "workspace/later.txt").exists())
                val event = dispatcher.harnessEventLog.checkpoint().events.last()
                assertEquals(HarnessStopReason.RECOVERY_REQUIRED, event.stopReason)
                runtime.shutdown()
                val saved = TaskCheckpointStore(file).load(id)!!
                assertEquals(TaskCheckpointStatus.RECOVERY_REQUIRED, saved.status)
                assertEquals("tool_result_unknown", saved.detailCode)
                assertEquals(event.sequence, saved.cursor)
                assertEquals(event.taskId, saved.requestId)
                val raw = file.readText()
                listOf("private", "audit-loop-test", "first.txt", "later.txt", "must-not-run").forEach {
                    assertFalse(raw.contains(it))
                }

                val freshDispatcher = AgentDispatcher(context, AgentToolRegistry(context, preferences), preferences)
                val reopened = openOwner(freshDispatcher)
                try {
                    val snapshot = reopened.state.value
                    assertEquals(0, freshDispatcher.harnessEventLog.size())
                    assertEquals(id, snapshot.activeSessionId)
                    assertFalse(snapshot.hasActiveTasks)
                    assertTrue(snapshot.activeTask.agentState.errorMessage.orEmpty().contains("核对"))
                    assertEquals(listOf("unknown", "not_run"), snapshot.activeTask.agentState.completedToolResults
                        .map { JSONObject(it.output).getString("status") })
                    preferences.apiKey = ""
                    assertTrue(reopened.startTask(id, "another request"))
                    withTimeout(6_000) { reopened.state.first { !it.hasActiveTasks } }
                } finally {
                    reopened.shutdown()
                }
                val failed = TaskCheckpointStore(file).load(id)!!
                assertEquals(TaskCheckpointStatus.FAILED, failed.status)
                assertEquals("failed", failed.detailCode)
                val failureEvent = freshDispatcher.harnessEventLog.checkpoint().events.last()
                assertEquals("missing_api_key", failureEvent.detailCode)
                assertEquals(failureEvent.sequence, failed.cursor)
                assertEquals(failureEvent.taskId, failed.requestId)
                assertTrue(failed.requestId != saved.requestId)
            } finally {
                runtime.shutdown()
            }
        }
    }

    @Test
    fun budgetStopRestoresOnlyOneSuccessfulWriteWithoutReplayingIt() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val sessions = File(context.filesDir, "sessions.txt")
        val file = File(context.filesDir, "checkpoints.tsv")
        val first = File(context.filesDir, "workspace/done.txt")
        val later = File(context.filesDir, "workspace/over-limit.txt")
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val preferences = workspacePreferences(server).apply { maxAgentSteps = 1 }
            val dispatcher = AgentDispatcher(context, AgentToolRegistry(context, preferences), preferences)
            val runtime = AgentRuntime(SessionStore(sessions), { AgentRepository(dispatcher, preferences) },
                checkpointStore = TaskCheckpointStore(file), approvalCollapseMs = 0L)
            val id = runtime.state.value.activeSessionId
            try {
                assertTrue(runtime.startTask(id, "write with one slot"))
                server.accept().use { socket ->
                    writeJsonResponse(socket, toolCallsResponse(
                        "one", "done.txt", "first write", "two", "over-limit.txt", "never",
                    ))
                }
                finishFirstWrite(runtime, id)
                assertEquals("first write", first.readText())
                assertFalse(later.exists())
                val checkpoint = TaskCheckpointStore(file).load(id)!!
                assertEquals(TaskCheckpointStatus.FAILED, checkpoint.status)
                assertEquals("tool_budget_exceeded", checkpoint.detailCode)
                assertEquals(dispatcher.harnessEventLog.checkpoint().nextCursor, checkpoint.cursor)
            } finally {
                runtime.shutdown()
            }
        }
        first.writeText("edited after stopping")
        val reopened = AgentRuntime(SessionStore(sessions), { error("restart must not run tools") },
            checkpointStore = TaskCheckpointStore(file))
        try {
            val snapshot = reopened.state.value
            assertFalse(snapshot.hasActiveTasks)
            assertEquals(TaskStatus.FAILED, snapshot.activeSession.taskStatus)
            val receipts = snapshot.activeTask.agentState.completedToolResults
            assertEquals(listOf("one", "two"), receipts.map { it.toolCallId })
            assertEquals("success", JSONObject(receipts.first().output).getString("status"))
            assertFalse(receipts.first().isError)
            assertTrue(receipts.last().output.contains("tool_budget_exceeded"))
            assertEquals("edited after stopping", first.readText())
            assertFalse(later.exists())
            assertTrue("a skipped write cannot be a successful tool result", receipts.last().isError)
        } finally {
            reopened.shutdown()
        }
    }

    private fun workspacePreferences(server: ServerSocket) = AgentPreferences(FakeSharedPreferences()).apply {
        baseUrl = "http://127.0.0.1:${server.localPort}/v1"
        apiKey = "audit-loop-test"
        streamMode = false
        requestRetries = 0
        securityMode = SecurityMode.EXPERT
        toolApprovalPolicy = ToolApprovalPolicy.NEVER
        toolWorkspaceEnabled = true
        parallelToolCalls = false
    }

    private suspend fun finishFirstWrite(runtime: AgentRuntime, id: String) {
        withTimeout(6_000) {
            val state = runtime.state.first { it.tasks[id]?.pendingApproval != null || !it.hasActiveTasks }
            state.tasks[id]?.pendingApproval?.let { assertTrue(runtime.approveTask(id, it.requestId)) }
            runtime.state.first { !it.hasActiveTasks }
        }
    }

    private fun toolCallsResponse(
        firstId: String,
        firstPath: String,
        firstContent: String,
        nextId: String,
        nextPath: String,
        nextContent: String,
    ): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("tool_calls", JSONArray().apply {
                    put(toolCall(firstId, firstPath, firstContent))
                    put(toolCall(nextId, nextPath, nextContent))
                })
            })
            put("finish_reason", "tool_calls")
        }))
    }.toString()

    private fun toolCall(id: String, path: String, content: String): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", "fs_write")
            put("arguments", JSONObject().put("path", path).put("content", content).toString())
        })
    }

    private fun writeJsonResponse(socket: Socket, responseBody: String) {
        val input = BufferedInputStream(socket.getInputStream())
        val headerBytes = ByteArrayOutputStream()
        val headers = mutableListOf<String>()
        while (true) {
            val lineBytes = ByteArrayOutputStream()
            while (true) {
                val next = input.read()
                check(next >= 0) { "request ended before headers" }
                if (next == '\n'.code) break
                if (next != '\r'.code) lineBytes.write(next)
            }
            val line = String(lineBytes.toByteArray(), StandardCharsets.ISO_8859_1)
            if (line.isEmpty()) break
            headers += line
            headerBytes.write(line.toByteArray(StandardCharsets.ISO_8859_1))
        }
        val contentLength = headers.first { it.startsWith("Content-Length:", ignoreCase = true) }
            .substringAfter(':').trim().toInt()
        repeat(contentLength) {
            check(input.read() >= 0) { "request body ended early" }
        }
        val bytes = responseBody.toByteArray(StandardCharsets.UTF_8)
        val output = socket.getOutputStream()
        output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            .toByteArray(StandardCharsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    /**
     * The production dispatcher requires one sink that is both the metadata audit sink and the
     * durable invocation journal. Keep that contract in this failure fixture: STARTED audit rows
     * succeed, terminal audit rows fail, while intent/receipt rows still persist through the
     * real journal implementation. A sink-only lambda would correctly fail closed before fs_write
     * and would never exercise the unknown-final-receipt path this class is meant to cover.
     */
    private fun failingAuditJournal(
        context: Application,
        records: MutableList<AuditRecord>,
        failure: String,
    ): AuditLogSink = object : AuditLogSink, ToolInvocationJournal {
        private val journal = AuditLogStore(File(context.filesDir, "fixture-tool-audit.jsonl"))

        override fun append(record: AuditRecord): Result<Unit> {
            records += record
            return if (record.outcome == AuditOutcome.STARTED) {
                Result.success(Unit)
            } else {
                Result.failure(java.io.IOException(failure))
            }
        }

        override fun beginToolInvocation(intent: ToolInvocationIntent): Result<ToolInvocationAdmission> =
            journal.beginToolInvocation(intent)

        override fun recordToolInvocationReceipt(receipt: ToolInvocationReceipt): Result<Boolean> =
            journal.recordToolInvocationReceipt(receipt)

        override fun findToolInvocation(runId: String, invocationId: String): Result<ToolInvocationState?> =
            journal.findToolInvocation(runId, invocationId)
    }
}
