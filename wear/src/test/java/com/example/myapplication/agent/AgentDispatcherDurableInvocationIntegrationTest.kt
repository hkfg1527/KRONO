package com.example.myapplication.agent

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.provider.CalendarContract
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.SecurityMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * A03 red test: the real Dispatcher must persist an invocation intent before
 * entering the approval callback. This is intentionally stronger than the
 * isolated AgentToolRegistry durable API tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentDispatcherDurableInvocationIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun dispatcherPersistsIntentBeforeApprovalForStableRunInvocation() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-a03-test"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.STANDARD
                toolApprovalPolicy = ToolApprovalPolicy.ALWAYS
                toolWorkspaceEnabled = true
            }
            val ledgerFile = File(temp.root, "audit.jsonl")
            val registry = AgentToolRegistry(app, preferences)
            val dispatcher = AgentDispatcher(app, registry, preferences)
            // Dispatcher construction binds the host sink; this test supplies a
            // deterministic journal on the same registry instance afterward.
            registry.bindAuditLogStore(AuditLogStore(ledgerFile))

            var approvalObserved = false
            dispatcher.onRequireConfirmation = { _, _, _ ->
                approvalObserved = true
                val journal = File(ledgerFile.parentFile, "tool-execution-ledger.jsonl")
                assertTrue(
                    "A03 requires INTENT to be durable before approval is shown",
                    journal.isFile && journal.readText().lineSequence().any {
                        it.contains("\"phase\":\"INTENT\"") && it.contains("\"toolName\":\"device\"")
                            && it.contains("\"invocationId\":\"inv1_")
                    },
                )
                true
            }

            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("开启省电模式") {}
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, toolCallsResponse())
            }
            job.await()
            assertTrue("approval callback must have been reached", approvalObserved)
        }
    }

    @Test
    fun approvalReturnAfterStopClosesDurableIntentAsNotRun() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-a03-stop-test"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.STANDARD
                toolApprovalPolicy = ToolApprovalPolicy.ALWAYS
                toolWorkspaceEnabled = true
            }
            val ledgerFile = File(temp.root, "stop-audit.jsonl")
            val registry = AgentToolRegistry(app, preferences)
            val dispatcher = AgentDispatcher(app, registry, preferences)
            registry.bindAuditLogStore(AuditLogStore(ledgerFile))
            dispatcher.onRequireConfirmation = { _, _, _ ->
                dispatcher.cancelCurrentExecution()
                true
            }

            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("开启省电模式，然后停止") {}
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, toolCallsResponse())
            }
            job.await()

            val journal = File(temp.root, "tool-execution-ledger.jsonl").readText()
            assertTrue("approval stop must close the durable intent", journal.contains("\"phase\":\"RECEIPT\""))
            assertTrue("approval stop must persist NOT_RUN when no dispatch occurred", journal.contains("\"outcome\":\"NOT_RUN\""))
            assertTrue("approval stop must preserve the stable invocation identity", journal.contains("\"invocationId\":\"inv1_"))
        }
    }

    @Test
    fun unknownToolReceiptUsesStableIdsForSkippedRemainder() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val calendarHandler = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { packageName = "com.test.calendar" }
        }
        shadowOf(app.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_INSERT)
                .setDataAndType(CalendarContract.Events.CONTENT_URI, "vnd.android.cursor.dir/event"),
            calendarHandler,
        )
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val preferences = AgentPreferences(FakeSharedPreferences()).apply {
                baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                apiKey = "sk-a03-unknown-test"
                streamMode = false
                requestRetries = 0
                securityMode = SecurityMode.STANDARD
                toolApprovalPolicy = ToolApprovalPolicy.ALWAYS
                toolWorkspaceEnabled = true
            }
            val registry = AgentToolRegistry(app, preferences).apply {
                onLaunchIntent = { null }
            }
            val dispatcher = AgentDispatcher(app, registry, preferences)
            dispatcher.onRequireConfirmation = { _, _, _ -> true }

            val job = async(Dispatchers.IO) {
                dispatcher.executeUserPrompt("创建日程，然后开启省电模式") {}
            }
            server.accept().use { socket ->
                readRequest(socket)
                writeJsonResponse(socket, unknownThenSkippedResponse())
            }
            job.await()

            val skipped = dispatcher.harnessEventLog.checkpoint().events
                .filter { it.kind == com.example.myapplication.agent.runtime.HarnessEventKind.TOOL_RESULT_RECORDED }
                .firstOrNull { it.toolOutcome == com.example.myapplication.agent.runtime.HarnessToolOutcome.NOT_RUN }
            assertTrue("UNKNOWN remainder must emit a skipped tool receipt", skipped != null)
            assertTrue(
                "skipped remainder must use the stable invocation identity",
                skipped!!.invocationId?.startsWith("inv1_") == true,
            )
        }
    }

    private fun toolCallsResponse(): String = JSONObject().apply {
        put("choices", org.json.JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("tool_calls", org.json.JSONArray().put(JSONObject().apply {
                    put("id", "a03-device-call")
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", "device")
                        put("arguments", "{\"action\":\"app_power\",\"ultraSaving\":true}")
                    })
                }))
            })
            put("finish_reason", "tool_calls")
        }))
    }.toString()

    private fun unknownThenSkippedResponse(): String = JSONObject().apply {
        put("choices", org.json.JSONArray().put(JSONObject().apply {
            put("message", JSONObject().apply {
                put("role", "assistant")
                put("tool_calls", org.json.JSONArray()
                    .put(JSONObject().apply {
                        put("id", "a03-calendar-call")
                        put("type", "function")
                        put("function", JSONObject().apply {
                            put("name", "create_calendar_event")
                            put("arguments", "{\"title\":\"评审\",\"beginLocal\":\"2030-02-01 10:00\",\"durationMinutes\":45}")
                        })
                    })
                    .put(JSONObject().apply {
                        put("id", "a03-device-call")
                        put("type", "function")
                        put("function", JSONObject().apply {
                            put("name", "device")
                            put("arguments", "{\"action\":\"app_power\",\"ultraSaving\":true}")
                        })
                    }))
            })
            put("finish_reason", "tool_calls")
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
