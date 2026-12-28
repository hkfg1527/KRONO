package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.runtime.HarnessEventKind
import com.example.myapplication.agent.runtime.HarnessStopReason
import com.example.myapplication.agent.runtime.HarnessToolOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherHarnessReceiptOutcomeTest {
    @Test
    fun coroutineCancellationInsideApprovalCallbackStillClosesInvocationAndTask() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "harness-receipt-test"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.EXPERT
                toolApprovalPolicy = ToolApprovalPolicy.NEVER
                toolWorkspaceEnabled = true
                sandboxLevel = SandboxLevel.FULL
            }
            val dispatcher = AgentDispatcher(context, AgentToolRegistry(context, preferences), preferences)
            lateinit var execution: Job
            dispatcher.onRequireConfirmation = { _, _, _ ->
                execution.cancel(CancellationException("approval callback cancelled"))
                currentCoroutineContext().ensureActive()
                false
            }
            execution = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("cancel in approval callback") { }
            }

            server.accept().use { socket -> writeJsonResponse(socket, oneShellToolCall()) }
            execution.join()

            val events = dispatcher.harnessEventLog.checkpoint().events
            val invocationEvents = events.filter {
                it.kind == HarnessEventKind.TOOL_REQUESTED ||
                    it.kind == HarnessEventKind.TOOL_RESULT_RECORDED
            }
            assertEquals(2, invocationEvents.size)
            assertEquals(invocationEvents[0].invocationId, invocationEvents[1].invocationId)
            assertEquals(HarnessToolOutcome.NOT_RUN, invocationEvents[1].toolOutcome)
            assertEquals(HarnessEventKind.TASK_STOPPED, events.last().kind)
            assertEquals(HarnessStopReason.CANCELLED, events.last().stopReason)
        }
    }

    @Test
    fun coroutineCancellationDuringRejectedApprovalWaitStillClosesInvocationAndTask() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "harness-receipt-test"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.EXPERT
                toolApprovalPolicy = ToolApprovalPolicy.NEVER
                toolWorkspaceEnabled = true
                sandboxLevel = SandboxLevel.FULL
            }
            val dispatcher = AgentDispatcher(context, AgentToolRegistry(context, preferences), preferences)
            lateinit var execution: Job
            dispatcher.onRequireConfirmation = { _, _, _ -> false }
            execution = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("cancel during rejection wait") { state ->
                    if (state.approvalVisualState == ApprovalVisualState.REJECTED_EBB) {
                        execution.cancel(CancellationException("rejection wait cancelled"))
                    }
                }
            }

            server.accept().use { socket -> writeJsonResponse(socket, oneShellToolCall()) }
            execution.join()

            val events = dispatcher.harnessEventLog.checkpoint().events
            val invocationEvents = events.filter {
                it.kind == HarnessEventKind.TOOL_REQUESTED ||
                    it.kind == HarnessEventKind.TOOL_RESULT_RECORDED
            }
            assertEquals(2, invocationEvents.size)
            assertEquals(invocationEvents[0].invocationId, invocationEvents[1].invocationId)
            assertEquals(HarnessToolOutcome.DECLINED, invocationEvents[1].toolOutcome)
            assertEquals(HarnessEventKind.TASK_STOPPED, events.last().kind)
            assertEquals(HarnessStopReason.CANCELLED, events.last().stopReason)
        }
    }

    @Test
    fun approvalCancellationMarksEveryPendingToolInvocationNotRunBeforeTerminal() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "harness-receipt-test"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.EXPERT
                toolApprovalPolicy = ToolApprovalPolicy.NEVER
                toolWorkspaceEnabled = true
                sandboxLevel = SandboxLevel.FULL
            }
            val dispatcher = AgentDispatcher(context, AgentToolRegistry(context, preferences), preferences)
            dispatcher.onRequireConfirmation = { _, _, _ ->
                dispatcher.cancelCurrentExecution()
                false
            }
            val states = CopyOnWriteArrayList<AgentExecutionState>()
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("confirm two commands") { states += it }
            }

            server.accept().use { socket -> writeJsonResponse(socket, twoShellToolCalls()) }
            job.await()

            val events = dispatcher.harnessEventLog.checkpoint().events
            val callEvents = events.filter {
                it.kind == HarnessEventKind.TOOL_REQUESTED || it.kind == HarnessEventKind.TOOL_RESULT_RECORDED
            }
            assertEquals("each returned call needs one request and one result", 4, callEvents.size)
            val invocations = callEvents.groupBy { it.invocationId }
            assertEquals(2, invocations.size)
            invocations.values.forEach { invocation ->
                assertEquals(2, invocation.size)
                assertEquals(HarnessEventKind.TOOL_REQUESTED, invocation[0].kind)
                assertEquals(HarnessEventKind.TOOL_RESULT_RECORDED, invocation[1].kind)
                assertEquals(HarnessToolOutcome.NOT_RUN, invocation[1].toolOutcome)
            }
            assertEquals(HarnessEventKind.TASK_STOPPED, events.last().kind)
            assertEquals(HarnessStopReason.CANCELLED, events.last().stopReason)
            assertTrue(states.last().isFinished)
        }
    }

    @Test
    fun failedToolReceiptIsCorrelatedAndCannotSatisfySuccessEvidence() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 6_000
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "harness-receipt-test"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.EXPERT
                toolApprovalPolicy = ToolApprovalPolicy.NEVER
                toolWorkspaceEnabled = true
            }
            val dispatcher = AgentDispatcher(context, AgentToolRegistry(context, preferences), preferences)
            val states = CopyOnWriteArrayList<AgentExecutionState>()
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("check missing file") { states += it }
            }

            server.accept().use { socket -> writeJsonResponse(socket, missingFileToolCall()) }
            server.accept().use { socket -> writeJsonResponse(socket, finalResponse()) }
            job.await()

            val toolEvents = dispatcher.harnessEventLog.checkpoint().events.filter {
                it.kind == HarnessEventKind.TOOL_REQUESTED || it.kind == HarnessEventKind.TOOL_RESULT_RECORDED
            }
            assertEquals(2, toolEvents.size)
            val requested = toolEvents.single { it.kind == HarnessEventKind.TOOL_REQUESTED }
            val result = toolEvents.single { it.kind == HarnessEventKind.TOOL_RESULT_RECORDED }
            assertNotNull(requested.invocationId)
            assertEquals(requested.invocationId, result.invocationId)
            assertEquals(HarnessToolOutcome.FAILED, result.toolOutcome)
            assertEquals("fs.read", requested.detailCode)
            assertEquals("fs.read", result.detailCode)
            assertFalse(toolEvents.joinToString().contains("missing-private-path"))
            assertFalse(toolEvents.joinToString().contains("file_not_found"))
            val terminal = dispatcher.harnessEventLog.checkpoint().events.last()
            assertEquals(HarnessStopReason.ERROR, terminal.stopReason)
            assertEquals("verification_failed", terminal.detailCode)
            assertTrue(states.last().isFinished)
        }
    }

    private fun missingFileToolCall(): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("tool_calls", JSONArray().put(JSONObject().apply {
                    put("id", "provider-call-id-must-not-be-recorded")
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", "fs.read")
                        put("arguments", JSONObject().put("path", "missing-private-path").toString())
                    })
                }))
            })
            put("finish_reason", "tool_calls")
        }))
    }.toString()

    private fun twoShellToolCalls(): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("tool_calls", JSONArray()
                    .put(shellToolCall("provider-call-1", "id"))
                    .put(shellToolCall("provider-call-2", "pwd")))
            })
            put("finish_reason", "tool_calls")
        }))
    }.toString()

    private fun oneShellToolCall(): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("tool_calls", JSONArray().put(shellToolCall("provider-call-1", "id")))
            })
            put("finish_reason", "tool_calls")
        }))
    }.toString()

    private fun shellToolCall(id: String, command: String): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", ShellPolicy.TOOL_RUN_SHELL)
            put("arguments", JSONObject().put("command", command).toString())
        })
    }

    private fun finalResponse(): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().put("role", "assistant").put("content", "The file is unavailable."))
            put("finish_reason", "stop")
        }))
    }.toString()

    private fun writeJsonResponse(socket: Socket, responseBody: String) {
        val input = BufferedInputStream(socket.getInputStream())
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
        }
        val contentLength = headers.first { it.startsWith("Content-Length:", ignoreCase = true) }
            .substringAfter(':').trim().toInt()
        repeat(contentLength) { check(input.read() >= 0) { "request body ended early" } }
        val bytes = responseBody.toByteArray(StandardCharsets.UTF_8)
        socket.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                .toByteArray(StandardCharsets.US_ASCII))
            write(bytes)
            flush()
        }
    }
}
