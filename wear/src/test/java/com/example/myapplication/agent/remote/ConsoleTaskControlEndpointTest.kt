package com.example.myapplication.agent.remote

import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class ConsoleTaskControlEndpointTest {

    private class FakeControlPort : ConsoleTaskControlPort {
        val calls = ArrayList<String>()
        var startHandler: (String?, String, String) -> ConsoleControlResult = { sessionId, _, _ ->
            ConsoleControlResult(ok = true, sessionId = sessionId ?: "active-session", status = 200)
        }
        var stopHandler: (String, String) -> ConsoleControlResult = { sessionId, _ ->
            ConsoleControlResult(ok = true, sessionId = sessionId, status = 200)
        }
        var approveHandler: (String, String, ConsoleApprovalDecision, String) -> ConsoleControlResult =
            { sessionId, _, _, _ ->
                ConsoleControlResult(ok = true, sessionId = sessionId, status = 200)
            }

        override fun start(sessionId: String?, prompt: String, requestId: String): ConsoleControlResult {
            calls += "start:$sessionId:$prompt:$requestId"
            return startHandler(sessionId, prompt, requestId)
        }

        override fun stop(sessionId: String, requestId: String): ConsoleControlResult {
            calls += "stop:$sessionId:$requestId"
            return stopHandler(sessionId, requestId)
        }

        override fun approve(
            sessionId: String,
            approvalRequestId: String,
            decision: ConsoleApprovalDecision,
            requestId: String,
        ): ConsoleControlResult {
            calls += "approve:$sessionId:$approvalRequestId:${decision.name}:$requestId"
            return approveHandler(sessionId, approvalRequestId, decision, requestId)
        }
    }

    private class MutableTaskPort(initial: List<ConsoleTaskSummary>) : ConsoleTaskPort {
        @Volatile var items: List<ConsoleTaskSummary> = initial
        private val listeners = ArrayList<() -> Unit>()
        var unsubscribed = 0

        override fun list(): List<ConsoleTaskSummary> = items

        override fun subscribe(onChange: () -> Unit): () -> Unit {
            synchronized(listeners) { listeners += onChange }
            return {
                synchronized(listeners) {
                    if (listeners.remove(onChange)) unsubscribed += 1
                }
            }
        }

        fun emitChange() {
            val copy = synchronized(listeners) { listeners.toList() }
            copy.forEach { it() }
        }
    }

    private fun api(
        tasks: ConsoleTaskPort? = MutableTaskPort(emptyList()),
        control: ConsoleTaskControlPort? = FakeControlPort(),
        throttle: ConsoleAuthThrottle = ConsoleAuthThrottle(maxFailures = 5, lockDurationMs = 60_000L),
        clock: () -> Long = { 1_000L },
    ): ConsoleApi = ConsoleApi(
        settings = AgentPreferencesSettingsPort(AgentPreferences(FakeSharedPreferences())),
        capabilities = { emptyMap() },
        actions = { "" },
        assets = { null },
        token = { "2468" },
        serverPort = { 8080 },
        uptime = { 100L },
        throttle = throttle,
        clock = clock,
        tasks = tasks,
        taskControl = control,
    )

    private fun request(
        method: String,
        path: String,
        body: String? = null,
        token: String? = "2468",
        headers: Map<String, String> = emptyMap(),
        client: String = "192.168.1.10",
    ): ConsoleRequest {
        val mergedHeaders = LinkedHashMap<String, String>()
        if (token != null) mergedHeaders["X-Console-Token"] = token
        mergedHeaders.putAll(headers)
        val raw = body?.toByteArray(StandardCharsets.UTF_8)
        return ConsoleRequest(
            method = method,
            path = path,
            headers = mergedHeaders,
            body = body,
            bodyBytes = raw?.size ?: 0,
            client = client,
        )
    }

    private fun json(response: ConsoleResponse): Map<String, Any?> =
        requireNotNull(ConsoleJson.parseObject(response.text()))

    @Test
    fun controlRoutesAndStreamEnforceAuthAndThrottle() {
        val control = FakeControlPort()
        val throttle = ConsoleAuthThrottle(maxFailures = 2, lockDurationMs = 60_000L)
        val endpoint = api(control = control, throttle = throttle, clock = { 10_000L })

        assertEquals(401, endpoint.handle(request("POST", "/api/tasks/start", """{"prompt":"hi","requestId":"r1"}""", token = null)).status)
        assertEquals(401, endpoint.handle(request("POST", "/api/tasks/stop", """{"sessionId":"s1","requestId":"r2"}""", token = "bad")).status)
        assertEquals(429, endpoint.handle(request("POST", "/api/tasks/approve", """{"sessionId":"s1","approvalRequestId":"a1","decision":"DENY","requestId":"r3"}""", token = "2468")).status)
        assertEquals(429, endpoint.handle(request("GET", "/api/tasks/stream", token = "2468")).status)
        assertTrue(control.calls.isEmpty())
    }

    @Test
    fun writeRoutesRejectCrossSiteOriginsAndAllowSameOriginOrCli() {
        val control = FakeControlPort()
        val endpoint = api(control = control)
        val payload = """{"prompt":"hello","requestId":"req-origin-1"}"""

        val crossFetch = endpoint.handle(
            request("POST", "/api/tasks/start", payload, headers = mapOf("Sec-Fetch-Site" to "cross-site", "Host" to "127.0.0.1:8080"))
        )
        assertEquals(403, crossFetch.status)
        assertEquals("forbidden_origin", json(crossFetch)["error"])

        val evilOrigin = endpoint.handle(
            request("POST", "/api/tasks/start", payload, headers = mapOf("Origin" to "http://evil.example:8080", "Host" to "127.0.0.1:8080"))
        )
        assertEquals(403, evilOrigin.status)
        assertEquals("forbidden_origin", json(evilOrigin)["error"])

        val schemeMismatch = endpoint.handle(
            request("POST", "/api/tasks/start", payload, headers = mapOf("Origin" to "https://127.0.0.1:8080", "Host" to "127.0.0.1:8080"))
        )
        assertEquals(403, schemeMismatch.status)
        assertEquals("forbidden_origin", json(schemeMismatch)["error"])

        val nullOrigin = endpoint.handle(
            request("POST", "/api/tasks/start", payload, headers = mapOf("Origin" to "null", "Host" to "127.0.0.1:8080"))
        )
        assertEquals(403, nullOrigin.status)
        assertEquals("forbidden_origin", json(nullOrigin)["error"])
        assertTrue(control.calls.isEmpty())

        val sameOrigin = endpoint.handle(
            request(
                "POST",
                "/api/tasks/start",
                """{"prompt":"hello","requestId":"req-origin-ok"}""",
                headers = mapOf("Origin" to "http://127.0.0.1:8080", "Host" to "127.0.0.1:8080"),
            )
        )
        assertEquals(200, sameOrigin.status)

        val cliNoOrigin = endpoint.handle(
            request("POST", "/api/tasks/start", """{"prompt":"cli","requestId":"req-cli-ok"}""")
        )
        assertEquals(200, cliNoOrigin.status)
        assertEquals(2, control.calls.size)
    }

    @Test
    fun controlRoutesValidateParametersAndPreserveTasksPost405() {
        val control = FakeControlPort()
        val endpoint = api(control = control)

        assertEquals(405, endpoint.handle(request("POST", "/api/tasks", "{}")).status)
        assertEquals(405, endpoint.handle(request("GET", "/api/tasks/start")).status)
        assertEquals(405, endpoint.handle(request("GET", "/api/tasks/stop")).status)
        assertEquals(405, endpoint.handle(request("GET", "/api/tasks/approve")).status)
        assertEquals(405, endpoint.handle(request("POST", "/api/tasks/stream", "{}")).status)

        assertEquals(400, endpoint.handle(request("POST", "/api/tasks/start", "")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/tasks/start", """{"prompt":"   ","requestId":"r1"}""")).status)
        val tooLongPrompt = "a".repeat(ConsoleApi.MAX_CONTROL_PROMPT_CHARS + 1)
        assertEquals(400, endpoint.handle(request("POST", "/api/tasks/start", """{"prompt":"$tooLongPrompt","requestId":"r2"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/tasks/start", """{"prompt":"hi","requestId":"bad id!"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/tasks/start", """{"prompt":"hi","requestId":"${"x".repeat(65)}"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/tasks/stop", """{"sessionId":"","requestId":"r3"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/tasks/approve", """{"sessionId":"s1","approvalRequestId":"a1","decision":"MAYBE","requestId":"r4"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/tasks/approve", """{"sessionId":"s1","approvalRequestId":"bad id","decision":"DENY","requestId":"r5"}""")).status)
        assertTrue(control.calls.isEmpty())

        assertEquals(503, api(control = null).handle(request("POST", "/api/tasks/start", """{"prompt":"hi","requestId":"r6"}""")).status)
    }

    @Test
    fun requestIdReplaysIdenticalPayloadAndRejectsConflictsAndExpiresAfterTtl() {
        var nowMs = 1_000L
        val control = FakeControlPort()
        val endpoint = api(control = control, clock = { nowMs })

        val first = endpoint.handle(request("POST", "/api/tasks/start", """{"sessionId":"s1","prompt":"check","requestId":"idem-1"}"""))
        assertEquals(200, first.status)
        val replay = endpoint.handle(request("POST", "/api/tasks/start", """{"sessionId":"s1","prompt":"check","requestId":"idem-1"}"""))
        assertEquals(200, replay.status)
        assertEquals(first.text(), replay.text())
        assertEquals(1, control.calls.size)

        val conflict = endpoint.handle(request("POST", "/api/tasks/start", """{"sessionId":"s1","prompt":"other","requestId":"idem-1"}"""))
        assertEquals(409, conflict.status)
        assertEquals("idempotency_conflict", json(conflict)["error"])
        val crossRouteConflict = endpoint.handle(request("POST", "/api/tasks/stop", """{"sessionId":"s1","requestId":"idem-1"}"""))
        assertEquals(409, crossRouteConflict.status)
        assertEquals("idempotency_conflict", json(crossRouteConflict)["error"])
        assertEquals(1, control.calls.size)

        nowMs += 10L * 60L * 1000L
        val afterTtl = endpoint.handle(request("POST", "/api/tasks/start", """{"sessionId":"s1","prompt":"other","requestId":"idem-1"}"""))
        assertEquals(200, afterTtl.status)
        assertEquals(2, control.calls.size)
    }

    @Test
    fun approveDelegatesDecisionsAndSurfacesWrongApprovalId() {
        val control = FakeControlPort().apply {
            approveHandler = { sessionId, approvalId, _, _ ->
                if (approvalId == "valid-req") ConsoleControlResult(true, sessionId = sessionId, status = 200)
                else ConsoleControlResult(false, sessionId = sessionId, error = "approval_mismatch", status = 409)
            }
        }
        val endpoint = api(control = control)

        val allow = endpoint.handle(request("POST", "/api/tasks/approve", """{"sessionId":"s1","approvalRequestId":"valid-req","decision":"ALLOW_ONCE","requestId":"a1"}"""))
        assertEquals(200, allow.status)
        val remember = endpoint.handle(request("POST", "/api/tasks/approve", """{"sessionId":"s1","approvalRequestId":"valid-req","decision":"ALLOW_AND_REMEMBER","requestId":"a2"}"""))
        assertEquals(200, remember.status)
        val deny = endpoint.handle(request("POST", "/api/tasks/approve", """{"sessionId":"s1","approvalRequestId":"valid-req","decision":"DENY","requestId":"a3"}"""))
        assertEquals(200, deny.status)
        val mismatch = endpoint.handle(request("POST", "/api/tasks/approve", """{"sessionId":"s1","approvalRequestId":"wrong-req","decision":"ALLOW_ONCE","requestId":"a4"}"""))
        assertEquals(409, mismatch.status)
        assertEquals("approval_mismatch", json(mismatch)["error"])
        assertEquals(
            listOf(
                "approve:s1:valid-req:ALLOW_ONCE:a1",
                "approve:s1:valid-req:ALLOW_AND_REMEMBER:a2",
                "approve:s1:valid-req:DENY:a3",
                "approve:s1:wrong-req:ALLOW_ONCE:a4",
            ),
            control.calls,
        )
    }

    @Test
    fun tasksProjectionEmitsApprovalMetadataOnlyWhenWaitingApproval() {
        val port = MutableTaskPort(
            listOf(
                ConsoleTaskSummary(
                    id = "wait-1",
                    status = "WAITING_APPROVAL",
                    activeToolCount = 1,
                    completedToolCount = 0,
                    createdAtMs = 1L,
                    active = true,
                    approvalRequestId = "req-abc-123",
                    approvalToolName = "run_shell",
                    approvalRememberable = false,
                ),
                ConsoleTaskSummary(
                    id = "run-1",
                    status = "RUNNING",
                    activeToolCount = 1,
                    completedToolCount = 0,
                    createdAtMs = 2L,
                    active = false,
                    approvalRequestId = "should-hide",
                    approvalToolName = "run_shell",
                    approvalRememberable = true,
                ),
            )
        )
        val response = api(tasks = port).handle(request("GET", "/api/tasks"))
        assertEquals(200, response.status)
        val rows = json(response)["tasks"] as List<*>
        val waiting = rows[0] as Map<*, *>
        val running = rows[1] as Map<*, *>
        assertEquals("req-abc-123", waiting["approvalRequestId"])
        assertEquals("run_shell", waiting["approvalToolName"])
        assertEquals(false, waiting["approvalRememberable"])
        assertFalse(running.containsKey("approvalRequestId"))
        assertFalse(running.containsKey("approvalToolName"))
        assertFalse(running.containsKey("approvalRememberable"))
    }

    @Test
    fun sseStreamEmitsInitialFrameAndUnsubscribesOnClose() {
        val port = MutableTaskPort(
            listOf(ConsoleTaskSummary("s1", "RUNNING", 1, 0, 1L, true))
        )
        val endpoint = api(tasks = port)
        val response = endpoint.handle(request("GET", "/api/tasks/stream"))
        assertEquals(200, response.status)
        assertEquals(ConsoleResponse.SSE_CONTENT_TYPE, response.contentType)
        assertTrue(response.isStream)
        val stream = response.stream
        assertNotNull(stream)
        val buf = ByteArray(4096)
        val firstLen = stream!!.read(buf)
        val firstFrame = String(buf, 0, firstLen, StandardCharsets.UTF_8)
        assertTrue(firstFrame.startsWith("event: tasks\ndata: "))
        assertTrue(firstFrame.endsWith("\n\n"))
        assertTrue(firstFrame.contains("\"id\":\"s1\""))

        port.items = listOf(ConsoleTaskSummary("s1", "COMPLETED", 0, 1, 1L, true))
        port.emitChange()
        val secondLen = stream.read(buf)
        val secondFrame = String(buf, 0, secondLen, StandardCharsets.UTF_8)
        assertTrue(secondFrame.contains("\"status\":\"COMPLETED\""))

        stream.close()
        assertEquals(1, port.unsubscribed)
        assertEquals(-1, stream.read(buf))
    }
}
