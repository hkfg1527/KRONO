package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.privilege.PrivilegeManager
import com.example.myapplication.agent.privilege.PrivilegedShell
import com.example.myapplication.agent.privilege.ShellResult
import com.example.myapplication.agent.runtime.AgentRunIdentity
import com.example.myapplication.agent.runtime.HarnessEventKind
import com.example.myapplication.agent.runtime.HarnessStopReason
import com.example.myapplication.agent.runtime.HarnessToolOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherSubAgentCancellationBehaviorTest {
    @Test
    fun unrelatedEarlierNotRunDoesNotClassifyDispatchedChildCancellationAsNotRun() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "subagent-cancel-test"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.EXPERT
                toolApprovalPolicy = ToolApprovalPolicy.NEVER
                subAgentEnabled = true
                toolWorkspaceEnabled = true
                sandboxLevel = SandboxLevel.FULL
            }
            val shellExecutions = AtomicInteger()
            val shellStarted = CompletableDeferred<Unit>()
            val privilege = PrivilegeManager(
                context = context,
                directShell = object : PrivilegedShell {
                    override suspend fun run(command: String, timeoutMs: Long): ShellResult {
                        shellExecutions.incrementAndGet()
                        shellStarted.complete(Unit)
                        awaitCancellation()
                    }
                },
                rootChannelProvider = { RootChannel.OFF },
                auditLogStore = RuntimeDependencies.from(context).auditLogStore,
            )
            val dispatcher = AgentDispatcher(
                context,
                AgentToolRegistry(context, preferences),
                preferences,
                privilege,
            )
            val runIdentity = AgentRunIdentity.create(ownerEpoch = 0L)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }
            dispatcher.harnessEventLog.append(
                taskId = "unrelated_task",
                kind = HarnessEventKind.TOOL_RESULT_RECORDED,
                detailCode = "run_shell",
                toolOutcome = HarnessToolOutcome.NOT_RUN,
                invocationId = "unrelated_invocation",
                runId = runIdentity.runId,
            )
            val states = mutableListOf<AgentExecutionState>()
            lateinit var activeRun: Job
            activeRun = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt(
                    prompt = "请委派一个只读子任务并返回结果。",
                    runIdentity = runIdentity,
                    onStateUpdate = { states += it },
                )
            }

            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, runSubAgentToolCall())
            }
            server.accept().use { childSocket ->
                readRequest(childSocket)
                writeJsonResponse(childSocket, childShellToolCall())
            }
            shellStarted.await()
            // This cancellation crosses the child's admitted side-effect boundary. Its own
            // terminal outcome is UNKNOWN; the old unrelated NOT_RUN must not downgrade it.
            activeRun.cancel(CancellationException("cancel while child shell is executing"))
            activeRun.join()

            val events = dispatcher.harnessEventLog.checkpoint().events
            val parentRequest = events.single {
                it.kind == HarnessEventKind.TOOL_REQUESTED && it.detailCode == SubAgentPolicy.TOOL_NAME
            }
            val parentReceipt = events.single {
                it.kind == HarnessEventKind.TOOL_RESULT_RECORDED && it.invocationId == parentRequest.invocationId
            }
            val childRequest = events.single {
                it.kind == HarnessEventKind.TOOL_REQUESTED &&
                    it.detailCode == ShellPolicy.TOOL_RUN_SHELL && it.delegationId != null
            }
            val childReceipt = events.single {
                it.kind == HarnessEventKind.TOOL_RESULT_RECORDED && it.invocationId == childRequest.invocationId
            }
            val eventSummary = events.joinToString { "${it.kind}:${it.detailCode}:${it.toolOutcome}:${it.invocationId}:${it.parentInvocationId}" }
            assertEquals(
                "an unrelated prior NOT_RUN must not downgrade a dispatched child cancellation; events=$eventSummary",
                HarnessToolOutcome.UNKNOWN,
                parentReceipt.toolOutcome,
            )
            assertEquals(HarnessToolOutcome.UNKNOWN, childReceipt.toolOutcome)
            assertEquals(1, shellExecutions.get())
            // This test targets receipt classification. Job cancellation itself is
            // intentionally not used as the UI terminal-state assertion; that is a
            // separate dispatcher lifecycle contract.
        }
    }

    @Test
    fun childApprovalCancellationPersistsNotRunAndRetryDoesNotReplayChild() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "subagent-cancel-test"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.EXPERT
                toolApprovalPolicy = ToolApprovalPolicy.NEVER
                subAgentEnabled = true
                toolWorkspaceEnabled = true
                sandboxLevel = SandboxLevel.FULL
            }
            val shellExecutions = AtomicInteger()
            val privilege = PrivilegeManager(
                context = context,
                directShell = object : PrivilegedShell {
                    override suspend fun run(command: String, timeoutMs: Long): ShellResult {
                        shellExecutions.incrementAndGet()
                        return ShellResult(0, "test-shell-result", "")
                    }
                },
                rootChannelProvider = { RootChannel.OFF },
                auditLogStore = RuntimeDependencies.from(context).auditLogStore,
            )
            val dispatcher = AgentDispatcher(
                context,
                AgentToolRegistry(context, preferences),
                preferences,
                privilege,
            )
            val runIdentity = AgentRunIdentity.create(ownerEpoch = 0L)
            val states = java.util.concurrent.CopyOnWriteArrayList<AgentExecutionState>()
            val approvalCallbacks = AtomicInteger()
            val approvalStarted = CompletableDeferred<Unit>()
            lateinit var activeRun: Job
            dispatcher.onRequireConfirmation = { toolName, _, _ ->
                assertEquals(ShellPolicy.TOOL_RUN_SHELL, toolName)
                approvalCallbacks.incrementAndGet()
                approvalStarted.complete(Unit)
                awaitCancellation()
            }

            activeRun = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt(
                    prompt = "请把检查设备状态这项工作委派给子代理完成，并返回结论。",
                    runIdentity = runIdentity,
                    onStateUpdate = { states += it },
                )
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, runSubAgentToolCall())
            }
            server.accept().use { socket ->
                assertTrue("the nested model request must omit run_subagent", !requestHasSubAgentTool(readRequest(socket)))
                writeJsonResponse(socket, childShellToolCall())
            }
            approvalStarted.await()
            activeRun.cancel(CancellationException("cancel while child approval is pending"))
            activeRun.join()

            val firstRunEvents = dispatcher.harnessEventLog.checkpoint().events
            val childRequest = firstRunEvents.single {
                it.kind == HarnessEventKind.TOOL_REQUESTED &&
                    it.detailCode == ShellPolicy.TOOL_RUN_SHELL && it.delegationId != null
            }
            val childReceiptEvent = firstRunEvents.single {
                it.kind == HarnessEventKind.TOOL_RESULT_RECORDED && it.invocationId == childRequest.invocationId
            }
            val durableChild = RuntimeDependencies.from(context).auditLogStore
                .findToolInvocation(runIdentity.runId, childRequest.invocationId!!)
                .getOrThrow()
            assertNotNull(
                "child approval must have a durable terminal receipt; eventRun=${childRequest.runId}; " +
                    "expectedRun=${runIdentity.runId}; invocation=${childRequest.invocationId}; " +
                    "harnessOutcome=${childReceiptEvent.toolOutcome}",
                durableChild?.receipt,
            )
            assertEquals(ToolInvocationOutcome.NOT_RUN, durableChild?.receipt?.outcome)
            assertEquals(HarnessToolOutcome.NOT_RUN, childReceiptEvent.toolOutcome)
            assertEquals(HarnessEventKind.TASK_STOPPED, firstRunEvents.last().kind)
            assertEquals(HarnessStopReason.CANCELLED, firstRunEvents.last().stopReason)
            assertTrue("cancelled parent task must publish a finished state", states.last().isFinished)
            assertEquals("approval cancellation must happen before the shell executor", 0, shellExecutions.get())

            // Re-submit the same provider call under the same run identity. The durable parent/child
            // invocation key must prevent a fresh child model request and a second side effect.
            val retryStates = mutableListOf<AgentExecutionState>()
            activeRun = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt(
                    prompt = "请把检查设备状态这项工作委派给子代理完成，并返回结论。",
                    runIdentity = runIdentity,
                    onStateUpdate = { retryStates += it },
                )
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, runSubAgentToolCall())
            }
            server.accept().use { socket ->
                val isChildRetry = !requestHasSubAgentTool(readRequest(socket))
                if (isChildRetry) {
                    writeJsonResponse(socket, finalResponse())
                    server.accept().use { parentFinal ->
                        assertTrue("a replayed child should eventually return to the parent", requestHasSubAgentTool(readRequest(parentFinal)))
                        writeJsonResponse(parentFinal, finalResponse())
                    }
                } else {
                    writeJsonResponse(socket, finalResponse())
                }
            }
            activeRun.join()

            val allEvents = dispatcher.harnessEventLog.checkpoint().events
            assertEquals("the same child invocation must not be requested again", 1, allEvents.count {
                it.kind == HarnessEventKind.TOOL_REQUESTED &&
                    it.detailCode == ShellPolicy.TOOL_RUN_SHELL && it.delegationId != null
            })
            assertEquals("approval callback must not run on the retry", 1, approvalCallbacks.get())
            assertEquals("cancelled call must never execute during retry", 0, shellExecutions.get())
        }
    }

    @Test
    fun parentCancellationWaitsForSlowChildApprovalCancellationCleanup() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "subagent-cancel-slow-cleanup"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.EXPERT
                toolApprovalPolicy = ToolApprovalPolicy.NEVER
                subAgentEnabled = true
                toolWorkspaceEnabled = true
                sandboxLevel = SandboxLevel.FULL
            }
            val privilege = PrivilegeManager(
                context = context,
                directShell = object : PrivilegedShell {
                    override suspend fun run(command: String, timeoutMs: Long): ShellResult =
                        error("must not execute")
                },
                rootChannelProvider = { RootChannel.OFF },
                auditLogStore = RuntimeDependencies.from(context).auditLogStore,
            )
            val dispatcher = AgentDispatcher(
                context,
                AgentToolRegistry(context, preferences),
                preferences,
                privilege,
            )
            val runIdentity = AgentRunIdentity.create(ownerEpoch = 0L)
            val approvalStarted = CompletableDeferred<Unit>()
            dispatcher.onRequireConfirmation = { _, _, _ ->
                approvalStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        kotlinx.coroutines.delay(150)
                    }
                }
            }
            val activeRun = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt(
                    prompt = "委派子任务读取设备状态。",
                    runIdentity = runIdentity,
                    onStateUpdate = {},
                )
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, runSubAgentToolCall())
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, childShellToolCall())
            }
            approvalStarted.await()
            activeRun.cancel(CancellationException("cancel with slow child approval unwind"))
            activeRun.join()

            val events = dispatcher.harnessEventLog.checkpoint().events
            val childRequest = events.single {
                it.kind == HarnessEventKind.TOOL_REQUESTED &&
                    it.detailCode == ShellPolicy.TOOL_RUN_SHELL && it.delegationId != null
            }
            val childReceipt = events.firstOrNull {
                it.kind == HarnessEventKind.TOOL_RESULT_RECORDED && it.invocationId == childRequest.invocationId
            }
            assertNotNull("parent must wait for child cancellation receipt before returning; events=$events", childReceipt)
            assertEquals(HarnessToolOutcome.NOT_RUN, childReceipt!!.toolOutcome)
            assertEquals(HarnessEventKind.TASK_STOPPED, events.last().kind)
            assertEquals(HarnessStopReason.CANCELLED, events.last().stopReason)
        }
    }

    private fun requestHasSubAgentTool(requestBody: String): Boolean {
        return SubAgentPolicy.TOOL_NAME in requestToolNames(requestBody)
    }

    private fun requestToolNames(requestBody: String): List<String> {
        val tools = JSONObject(requestBody).optJSONArray("tools") ?: return emptyList()
        return (0 until tools.length()).mapNotNull { index ->
            tools.optJSONObject(index)
                ?.optJSONObject("function")
                ?.optString("name")
        }
    }

    private fun readRequest(socket: Socket): String {
        val input = BufferedInputStream(socket.getInputStream())
        val headerBytes = ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (matched < terminator.size) {
            val next = input.read()
            check(next >= 0) { "request ended before headers completed" }
            headerBytes.write(next)
            matched = if (next.toByte() == terminator[matched]) matched + 1
            else if (next.toByte() == terminator[0]) 1 else 0
        }
        val headers = headerBytes.toString(StandardCharsets.ISO_8859_1.name())
        val contentLength = headers.lineSequence()
            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()?.toIntOrNull()
            ?: error("request did not include content-length")
        val body = ByteArray(contentLength)
        var offset = 0
        while (offset < body.size) {
            val count = input.read(body, offset, body.size - offset)
            check(count > 0) { "request body ended early" }
            offset += count
        }
        return String(body, StandardCharsets.UTF_8)
    }

    private fun writeJsonResponse(socket: Socket, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        socket.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            write(bytes)
            flush()
        }
    }

    private fun runSubAgentToolCall(): String = toolCallResponse(
        "provider-run-subagent",
        SubAgentPolicy.TOOL_NAME,
        JSONObject().put("task", "read the device status").put("focus", "return only the result").toString(),
    )

    private fun childShellToolCall(): String = toolCallResponse(
        "provider-child-shell",
        ShellPolicy.TOOL_RUN_SHELL,
        JSONObject().put("command", "id").toString(),
    )

    private fun toolCallResponse(id: String, name: String, arguments: String): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("tool_calls", JSONArray().put(JSONObject().apply {
                    put("id", id)
                    put("type", "function")
                    put("function", JSONObject().put("name", name).put("arguments", arguments))
                }))
            })
            put("finish_reason", "tool_calls")
        }))
    }.toString()

    private fun finalResponse(): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().put("role", "assistant").put("content", "The device status is available."))
            put("finish_reason", "stop")
        }))
    }.toString()
}
