package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.capability.ScopedToolCapability
import com.example.myapplication.agent.contract.SecurityMode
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
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration

/**
 * A05 production-path guard: let the issued capability expire while the real
 * Dispatcher is waiting for approval. The invocation must fail closed.
 *
 * The public approval callback and elapsed clock exercise Dispatcher -> approval
 * -> permit -> tool without reaching into the registry's opaque permit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherCapabilityScopeE2ETest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun expiredCapabilityDuringApprovalBlocksRealDispatcherSideEffect() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val path = "a05-expired-${System.nanoTime()}.txt"
        val workspace = File(app.filesDir, AgentToolRegistry.WORKSPACE_DIRECTORY)
        File(workspace, path).delete()

        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-a05-capability-test"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.STANDARD
                toolApprovalPolicy = ToolApprovalPolicy.ALWAYS
                toolWorkspaceEnabled = true
                modelRunTimeoutSeconds = 600
            }
            val registry = AgentToolRegistry(app, preferences)
            val dispatcher = AgentDispatcher(app, registry, preferences)
            val ledger = CapturingAuditLogStore(AuditLogStore(File(temp.root, "audit.jsonl")))
            registry.bindAuditLogStore(ledger)
            var approvalReached = false
            dispatcher.onRequireConfirmation = { _, _, _ ->
                approvalReached = true
                ShadowSystemClock.advanceBy(Duration.ofMillis(ScopedToolCapability.MAX_TTL_MS))
                true
            }

            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("写入一个文件") {}
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, toolCallResponse(path))
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, textResponse("已收到"))
            }
            job.await()

            assertTrue("real Dispatcher approval callback must be reached", approvalReached)
            assertFalse(
                "expired scoped capability must prevent fs_write side effect",
                File(workspace, path).exists(),
            )
            val toolResults = dispatcher.getConversationHistory().filter { it.role == AgentRole.TOOL }
            assertTrue("expired invocation must surface a tool error", toolResults.any {
                it.toolError && it.content.orEmpty().contains("tool_capability_rejected")
            })

            val intent = requireNotNull(ledger.lastIntent) { "durable approval intent must be recorded" }
            val stored = requireNotNull(
                ledger.findToolInvocation(intent.runId, intent.invocationId).getOrThrow(),
            ) { "the durable journal must retain the invocation receipt" }
            assertEquals(intent, stored.intent)
            assertEquals(ToolInvocationOutcome.NOT_RUN, stored.receipt?.outcome)
        }
    }

    private class CapturingAuditLogStore(private val delegate: AuditLogStore) : AuditLogSink, ToolInvocationJournal {
        @Volatile
        var lastIntent: ToolInvocationIntent? = null
            private set

        override fun append(record: AuditRecord): Result<Unit> = delegate.append(record)

        override fun beginToolInvocation(intent: ToolInvocationIntent): Result<ToolInvocationAdmission> {
            lastIntent = intent
            return delegate.beginToolInvocation(intent)
        }

        override fun recordToolInvocationReceipt(receipt: ToolInvocationReceipt): Result<Boolean> =
            delegate.recordToolInvocationReceipt(receipt)

        override fun findToolInvocation(runId: String, invocationId: String): Result<ToolInvocationState?> =
            delegate.findToolInvocation(runId, invocationId)
    }

    private fun toolCallResponse(path: String): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("tool_calls", JSONArray().put(JSONObject().apply {
                    put("id", "a05-revoke-call")
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", "fs_write")
                        put("arguments", JSONObject().put("path", path).put("content", "must-not-write").toString())
                    })
                }))
            })
            put("finish_reason", "tool_calls")
        }))
    }.toString()

    private fun textResponse(text: String): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().put("role", "assistant").put("content", text))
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
