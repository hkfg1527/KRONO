package com.example.myapplication.agent

import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.SecurityMode
import com.example.myapplication.agent.runtime.AgentRunIdentity
import com.example.myapplication.agent.runtime.HarnessEventKind
import com.example.myapplication.agent.runtime.HarnessToolOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * A04/A03 integration guard: a previously committed UNKNOWN receipt is terminal
 * evidence that still requires recovery. Dispatcher must not relabel it NOT_RUN.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherPreviouslyRecordedUnknownTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun previouslyRecordedUnknownReceiptRemainsUnknown() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val callId = "unknown-device-call"
            val arguments = "{\"action\":\"app_power\",\"ultraSaving\":true}"
            val identity = AgentRunIdentity(
                runId = "run-previously-recorded-unknown",
                requestId = "request-previously-recorded-unknown",
                ownerEpoch = 0L,
            )
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-a04-unknown-test"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.STANDARD
                toolApprovalPolicy = ToolApprovalPolicy.ALWAYS
                toolWorkspaceEnabled = true
            }
            val ledgerFile = File(temp.root, "previously-unknown-audit.jsonl")
            val journal = AuditLogStore(ledgerFile)
            val invocationId = DurableInvocationIdentity.create(
                runId = identity.runId,
                turnOrdinal = 1,
                callOrdinal = 0,
                providerCallId = callId,
                toolName = "device",
                argumentDigest = AuditLogStore.digestArguments(arguments),
            )
            val intent = ToolInvocationIntent(
                runId = identity.runId,
                requestId = identity.requestId,
                ownerEpoch = identity.ownerEpoch,
                invocationId = invocationId,
                toolName = "device",
                argumentDigest = AuditLogStore.digestArguments(arguments),
                approvalRef = invocationId,
            )
            assertEquals(ToolInvocationAdmission.CLAIMED, journal.beginToolInvocation(intent).getOrThrow())
            journal.recordToolInvocationReceipt(
                ToolInvocationReceipt(
                    intent = intent,
                    outcome = ToolInvocationOutcome.UNKNOWN,
                    receiptDigest = AuditLogStore.digestArguments("unknown-terminal"),
                )
            ).getOrThrow()

            val registry = AgentToolRegistry(app, preferences).apply {
            }
            val dispatcher = AgentDispatcher(app, registry, preferences)
            // AgentDispatcher init binds the process default; replace it after
            // construction with the deterministic journal used by this fixture.
            registry.bindAuditLogStore(journal)
            val prepared = kotlinx.coroutines.runBlocking {
                registry.prepareToolInvocation(
                    ToolCall(callId, "device", arguments),
                    registry.preparedToolPolicy(ToolCall(callId, "device", arguments)),
                    identity,
                    invocationId,
                    approvalRef = invocationId,
                )
            }
            assertTrue(
                "fixture must resolve to PreviouslyRecorded UNKNOWN; prepared=$prepared state=${journal.findToolInvocation(identity.runId, invocationId).getOrNull()}",
                prepared is ToolInvocationPreparation.PreviouslyRecorded,
            )
            var approvalShown = false
            dispatcher.onRequireConfirmation = { _, _, _ ->
                approvalShown = true
                false
            }
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt(
                    prompt = "开启省电模式",
                    runIdentity = identity,
                    onStateUpdate = {},
                )
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, toolCallResponse(callId, arguments))
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, finalResponse())
            }
            job.await()

            val outcomes = dispatcher.harnessEventLog.checkpoint().events
                .filter { it.kind == HarnessEventKind.TOOL_RESULT_RECORDED }
                .mapNotNull { it.toolOutcome }
            val ledgerText = File(ledgerFile.parentFile, "tool-execution-ledger.jsonl")
                .takeIf { it.isFile }
                ?.readText()
            assertFalse(
                "PreviouslyRecorded must not enter approval again; invocation=$invocationId outcomes=$outcomes ledger=$ledgerText",
                approvalShown,
            )
            assertEquals(listOf(HarnessToolOutcome.UNKNOWN), outcomes)
        }
    }

    private fun toolCallResponse(callId: String, arguments: String): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("tool_calls", JSONArray().put(JSONObject().apply {
                    put("id", callId)
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", "device")
                        put("arguments", arguments)
                    })
                }))
            })
            put("finish_reason", "tool_calls")
        }))
    }.toString()

    private fun finalResponse(): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("content", "已保留为待核对状态")
            })
            put("finish_reason", "stop")
        }))
    }.toString()

    private fun readRequest(socket: Socket) {
        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        reader.readLine() ?: return
        val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val length = headers.firstOrNull { it.startsWith("Content-Length:", true) }
            ?.substringAfter(':')?.trim()?.toInt() ?: 0
        repeat(length) { reader.read() }
    }

    private fun writeJsonResponse(socket: Socket, json: String) {
        val body = json.toByteArray(Charsets.UTF_8)
        socket.getOutputStream().use { out ->
            out.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.ISO_8859_1)
            )
            out.write(body)
            out.flush()
        }
    }
}
