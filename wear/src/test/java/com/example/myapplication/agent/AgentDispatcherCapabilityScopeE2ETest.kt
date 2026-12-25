package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.SecurityMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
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
 * A05 production-path guard: mutate the capability while the real Dispatcher
 * is waiting for approval. The invocation must fail closed and the workspace
 * side effect must not happen.
 *
 * This intentionally uses only the public approval callback plus reflection to
 * revoke the already-issued permit. It does not call registry execution APIs
 * directly, so the test exercises Dispatcher -> approval -> permit -> tool.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherCapabilityScopeE2ETest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun revokedCapabilityDuringApprovalBlocksRealDispatcherSideEffect() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val path = "a05-revoked-${System.nanoTime()}.txt"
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
            }
            val ledger = File(temp.root, "audit.jsonl")
            val registry = AgentToolRegistry(app, preferences)
            registry.bindAuditLogStore(AuditLogStore(ledger))
            val dispatcher = AgentDispatcher(app, registry, preferences)
            var approvalReached = false
            dispatcher.onRequireConfirmation = { _, _, _ ->
                approvalReached = true
                revokePreparedCapability(registry)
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
                "revoked scoped capability must prevent fs_write side effect",
                File(workspace, path).exists(),
            )
            val toolResults = dispatcher.getConversationHistory().filter { it.role == AgentRole.TOOL }
            assertTrue("revoked invocation must surface a tool error", toolResults.any {
                it.toolError && it.content.orEmpty().contains("tool_capability_rejected")
            })
        }
    }

    private fun revokePreparedCapability(registry: AgentToolRegistry) {
        val permitsField = AgentToolRegistry::class.java.getDeclaredField("preparedInvocationPermits")
            .apply { isAccessible = true }
        val permits = permitsField.get(registry) as Map<*, *>
        val permit = permits.values.singleOrNull()
            ?: error("approval callback must observe exactly one prepared permit")
        val capability = permit.javaClass.getDeclaredField("capability").apply { isAccessible = true }
            .get(permit) as com.example.myapplication.agent.capability.ScopedToolCapability
        capability.revoke()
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
