package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.SecurityMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * A08 red test for the parent model's absolute run deadline.
 *
 * The first parent turn succeeds and executes a read-only tool. Advancing the
 * monotonic clock beyond modelRunTimeoutSeconds before the next parent turn
 * must stop the loop before opening another physical HTTP connection. The
 * This guard proves the production seam remains wired: shared parent turns
 * consume one absolute run window and must not open a second physical request
 * after that window expires.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class A08MainModelDeadlineRedTest {
    private lateinit var app: Application
    private lateinit var workspace: File

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        workspace = File(app.filesDir, "workspace")
        workspace.deleteRecursively()
        workspace.mkdirs()
        File(workspace, "deadline.txt").writeText("deadline evidence")
    }

    @After
    fun tearDown() {
        workspace.deleteRecursively()
    }

    @Test
    fun expiredParentModelRunDoesNotOpenASecondHttpTurn() = runBlocking {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val prefs = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-a08-deadline-red"
                streamMode = false
                requestRetries = 0
                requestTimeoutSeconds = 40
                modelRunTimeoutSeconds = 30
                securityMode = SecurityMode.EXPERT
                toolApprovalPolicy = ToolApprovalPolicy.NEVER
                toolWorkspaceEnabled = true
                modelCallBudget = 4
                maxAgentSteps = 4
            }
            val dispatcher = AgentDispatcher(app, AgentToolRegistry(app, prefs), prefs)
            val requests = AtomicInteger(0)
            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("读取 deadline.txt 后总结") {}
            }

            server.soTimeout = 25
            while (!job.isCompleted) {
                val socket = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                }
                socket.use {
                    val body = readBody(it)
                    when (requests.incrementAndGet()) {
                        1 -> {
                            val tools = body.optJSONArray("tools") ?: JSONArray()
                            val names = (0 until tools.length()).mapNotNull { index ->
                                tools.optJSONObject(index)?.optJSONObject("function")?.optString("name")
                            }
                            assertTrue("first parent request must include fs_read schema: $names", "fs_read" in names)
                            writeJson(it, toolCallsResponse(
                                toolCall("read-deadline", "fs_read", "{\"path\":\"deadline.txt\"}")
                            ))
                            // The first turn has completed. The next turn is
                            // now well beyond the configured 30-second run cap.
                            ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
                        }
                        else -> writeJson(it, textResponse("must-not-be-requested"))
                    }
                }
            }
            job.await()

            assertEquals(
                "modelRunTimeoutSeconds 到期后主循环不得打开第二个物理模型请求",
                1,
                requests.get(),
            )
        }
    }

    private fun readBody(socket: Socket): JSONObject {
        socket.soTimeout = 5_000
        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        reader.readLine() ?: ""
        val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        val length = headers.firstOrNull { it.startsWith("Content-Length:", true) }
            ?.substringAfter(':')?.trim()?.toInt() ?: 0
        val chars = CharArray(length)
        var offset = 0
        while (offset < length) {
            val read = reader.read(chars, offset, length - offset)
            if (read < 0) break
            offset += read
        }
        return JSONObject(String(chars, 0, offset))
    }

    private fun writeJson(socket: Socket, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        socket.getOutputStream().apply {
            write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.ISO_8859_1))
            write(bytes)
            flush()
        }
    }

    private fun toolCall(id: String, name: String, arguments: String) = JSONObject().apply {
        put("id", id)
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", name)
            put("arguments", arguments)
        })
    }

    private fun toolCallsResponse(vararg calls: JSONObject): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("tool_calls", JSONArray().apply { calls.forEach(::put) })
            })
            put("finish_reason", "tool_calls")
        }))
    }.toString()

    private fun textResponse(text: String): String = JSONObject().apply {
        put("choices", JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("content", text)
            })
            put("finish_reason", "stop")
        }))
    }.toString()
}
