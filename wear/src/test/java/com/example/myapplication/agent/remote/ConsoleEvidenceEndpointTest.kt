package com.example.myapplication.agent.remote

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.AuditLogStore
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.FakeSharedPreferences
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolInvocationIntent
import com.example.myapplication.agent.ToolInvocationOutcome
import com.example.myapplication.agent.ToolInvocationReceipt
import com.example.myapplication.agent.ToolResult
import com.example.myapplication.agent.runtime.PersistentHarnessEventStore
import com.example.myapplication.agent.runtime.TaskCheckpoint
import com.example.myapplication.agent.runtime.TaskCheckpointStatus
import com.example.myapplication.agent.runtime.TaskRuntimeState
import com.example.myapplication.agent.runtime.UnresolvedInvocationManifestStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConsoleEvidenceEndpointTest {

    private class FakeEvidencePort(
        var handler: (String?) -> Map<String, Any?> = { sessionId ->
            linkedMapOf(
                "ok" to true,
                "session_id" to sessionId,
                "source_mode" to "detached",
                "receipt_cursor_present" to true,
                "verified_independently" to true, // Must still be forced to false by ConsoleApi
                "active_run_count" to 1,
                "waiting_approval_count" to 2,
                "unresolved_unknown_count" to 3,
                "outcome_summary" to linkedMapOf(
                    "requested" to 1,
                    "opened" to 1,
                    "accepted" to 2,
                    "succeeded" to 3,
                    "failed" to 1,
                    "unsupported" to 1,
                    "unknown" to 2,
                    "total_count" to 11,
                    "verified_count" to 3,
                    "unverified_count" to 8,
                    "raw_secret" to "sk-summary-secret",
                ),
                "recent_invocations" to (1..25).map { idx ->
                    linkedMapOf(
                        "tool_name" to "tool_$idx",
                        "stage" to if (idx == 1) "succeeded" else "unknown",
                        "verified" to (idx == 1),
                        "reason" to if (idx == 1) "exit_zero" else "sk_leak_secret_reason",
                        "status" to if (idx == 1) "succeeded" else "user prompt with token",
                        "arguments" to """{"apiKey":"sk-arg-secret"}""",
                        "output" to "raw tool output secret",
                        "prompt" to "private user prompt",
                    )
                },
                "limitations" to listOf("detached_live_snapshot_only", "Bad Limit With Secret"),
                "apiKey" to "sk-top-level-secret",
                "prompt" to "do not leak prompt",
            )
        },
    ) : ConsoleEvidencePort {
        val calls = ArrayList<String?>()
        override fun snapshot(sessionId: String?): Map<String, Any?> {
            calls += sessionId
            return handler(sessionId)
        }
    }

    private fun api(
        evidence: ConsoleEvidencePort? = FakeEvidencePort(),
        throttle: ConsoleAuthThrottle = ConsoleAuthThrottle(maxFailures = 5, lockDurationMs = 60_000L),
    ): ConsoleApi = ConsoleApi(
        settings = AgentPreferencesSettingsPort(AgentPreferences(FakeSharedPreferences())),
        capabilities = { emptyMap() },
        actions = { "" },
        assets = { null },
        token = { "2468" },
        serverPort = { 8080 },
        uptime = { 100L },
        throttle = throttle,
        clock = { 10_000L },
        evidence = evidence,
    )

    private fun request(
        method: String = "GET",
        path: String = "/api/evidence",
        query: Map<String, String> = emptyMap(),
        token: String? = "2468",
        headers: Map<String, String> = emptyMap(),
        client: String = "192.168.1.30",
    ): ConsoleRequest {
        val mergedHeaders = LinkedHashMap<String, String>()
        if (token != null) mergedHeaders["X-Console-Token"] = token
        mergedHeaders.putAll(headers)
        return ConsoleRequest(
            method = method,
            path = path,
            query = query,
            headers = mergedHeaders,
            client = client,
        )
    }

    private fun json(response: ConsoleResponse): Map<String, Any?> =
        requireNotNull(ConsoleJson.parseObject(response.text())) {
            "Expected JSON response, got: ${response.text()}"
        }

    @Test
    fun evidenceRequiresAuthAndEnforcesThrottleAndMethod() {
        val port = FakeEvidencePort()
        val throttle = ConsoleAuthThrottle(maxFailures = 2, lockDurationMs = 60_000L)
        val endpoint = api(evidence = port, throttle = throttle)

        assertEquals(401, endpoint.handle(request(token = null)).status)
        assertEquals(401, endpoint.handle(request(token = "wrong")).status)
        assertEquals(429, endpoint.handle(request(token = "2468")).status)
        assertTrue(port.calls.isEmpty())

        val openEndpoint = api(evidence = port)
        assertEquals(405, openEndpoint.handle(request(method = "POST")).status)
        assertTrue(port.calls.isEmpty())
    }

    @Test
    fun evidenceRejectsCrossSiteAndBadOriginsAndReturns503WhenMissingPort() {
        val port = FakeEvidencePort()
        val endpoint = api(evidence = port)

        val crossFetch = endpoint.handle(
            request(headers = mapOf("Sec-Fetch-Site" to "cross-site", "Host" to "127.0.0.1:8080"))
        )
        assertEquals(403, crossFetch.status)
        assertEquals("forbidden_origin", json(crossFetch)["error"])

        val evilOrigin = endpoint.handle(
            request(headers = mapOf("Origin" to "http://evil.example:8080", "Host" to "127.0.0.1:8080"))
        )
        assertEquals(403, evilOrigin.status)
        assertEquals("forbidden_origin", json(evilOrigin)["error"])

        val nullOrigin = endpoint.handle(
            request(headers = mapOf("Origin" to "null", "Host" to "127.0.0.1:8080"))
        )
        assertEquals(403, nullOrigin.status)

        val schemeMismatch = endpoint.handle(
            request(headers = mapOf("Origin" to "https://127.0.0.1:8080", "Host" to "127.0.0.1:8080"))
        )
        assertEquals(403, schemeMismatch.status)
        assertTrue(port.calls.isEmpty())

        val missing = api(evidence = null).handle(request())
        assertEquals(503, missing.status)
        assertEquals("evidence_unavailable", json(missing)["error"])

        val sameOrigin = endpoint.handle(
            request(headers = mapOf("Origin" to "http://127.0.0.1:8080", "Host" to "127.0.0.1:8080"))
        )
        assertEquals(200, sameOrigin.status)
        assertEquals(listOf<String?>(null), port.calls)
    }

    @Test
    fun evidenceValidatesSessionIdFilterAndBlocksPathTraversal() {
        val port = FakeEvidencePort()
        val endpoint = api(evidence = port)

        val invalidIds = listOf(
            "",
            "   ",
            ".",
            "..",
            "../etc/passwd",
            "sess/1",
            "sess\\1",
            "a..b",
            "bad id with spaces",
            "a".repeat(ConsoleApi.MAX_TASK_ID_CHARS + 1),
        )
        for (bad in invalidIds) {
            val resp = endpoint.handle(request(query = mapOf("sessionId" to bad)))
            assertEquals("Expected 400 for sessionId='$bad'", 400, resp.status)
            assertEquals("bad_value", json(resp)["error"])
            assertEquals("sessionId", json(resp)["field"])
        }
        assertTrue(port.calls.isEmpty())

        val valid = endpoint.handle(request(query = mapOf("sessionId" to "sess_alpha-01.run:2")))
        assertEquals(200, valid.status)
        assertEquals("sess_alpha-01.run:2", json(valid)["session_id"])
        assertEquals(listOf<String?>("sess_alpha-01.run:2"), port.calls)

        port.handler = { linkedMapOf("ok" to false, "error" to "session_not_found") }
        val notFound = endpoint.handle(request(query = mapOf("sessionId" to "missing-sess")))
        assertEquals(404, notFound.status)
        assertEquals("session_not_found", json(notFound)["error"])
    }

    @Test
    fun evidenceReturnsHonestRedactedSnapshotWithBoundedInvocationsAndNoLeaks() {
        val endpoint = api()
        val response = endpoint.handle(request())
        assertEquals(200, response.status)
        val raw = response.text()

        assertFalse(raw.contains("sk-summary-secret"))
        assertFalse(raw.contains("sk_leak_secret_reason"))
        assertFalse(raw.contains("sk-arg-secret"))
        assertFalse(raw.contains("sk-top-level-secret"))
        assertFalse(raw.contains("raw tool output secret"))
        assertFalse(raw.contains("private user prompt"))
        assertFalse(raw.contains("do not leak prompt"))
        assertFalse(raw.contains("user prompt with token"))
        assertFalse(raw.contains("Bad Limit With Secret"))
        assertFalse(raw.contains("arguments"))
        assertFalse(raw.contains("output"))
        assertFalse(raw.contains("prompt"))

        val body = json(response)
        assertEquals(true, body["ok"])
        assertNull(body["session_id"])
        assertEquals("detached", body["source_mode"])
        assertEquals(true, body["receipt_cursor_present"])
        assertEquals(false, body["verified_independently"])
        assertEquals(1, body["active_run_count"])
        assertEquals(2, body["waiting_approval_count"])
        assertEquals(3, body["unresolved_unknown_count"])

        val summary = body["outcome_summary"] as Map<*, *>
        assertEquals(
            setOf(
                "requested", "opened", "accepted", "succeeded", "failed", "unsupported", "unknown",
                "total_count", "verified_count", "unverified_count",
            ),
            summary.keys,
        )
        assertEquals(11, summary["total_count"])
        assertEquals(3, summary["verified_count"])
        assertEquals(8, summary["unverified_count"])

        val invocations = body["recent_invocations"] as List<*>
        assertEquals(ConsoleApi.MAX_EVIDENCE_INVOCATIONS, invocations.size)
        val first = invocations[0] as Map<*, *>
        assertEquals(setOf("tool_name", "stage", "verified", "reason", "status"), first.keys)
        assertEquals("tool_1", first["tool_name"])
        assertEquals("succeeded", first["stage"])
        assertEquals(true, first["verified"])
        assertEquals("exit_zero", first["reason"])
        val second = invocations[1] as Map<*, *>
        assertEquals("unclassified", second["reason"])
        assertEquals("unknown", second["status"])

        val limitations = (body["limitations"] as List<*>).map { it.toString() }
        assertTrue(limitations.contains("detached_live_snapshot_only"))
        assertTrue(limitations.contains("cursor_existence_is_not_independent_verification"))
        assertTrue(limitations.contains("no_cross_process_replay_enabled"))
    }

    @Test
    fun requiredEvidenceLimitationsSurvivePortAtMaximum() {
        val port = FakeEvidencePort()
        port.handler = { sessionId ->
            linkedMapOf(
                "ok" to true,
                "session_id" to sessionId,
                "limitations" to (1..12).map { "port_limit_$it" },
            )
        }

        val body = json(api(evidence = port).handle(request()))
        val limitations = (body["limitations"] as List<*>).map { it.toString() }

        assertEquals(12, limitations.size)
        assertTrue(limitations.contains("cursor_existence_is_not_independent_verification"))
        assertTrue(limitations.contains("no_cross_process_replay_enabled"))
        assertEquals(10, limitations.count { it.startsWith("port_limit_") })
    }

    @Test
    fun bridgeBuildEvidenceSnapshotUsesRealToolOutcomeVerifierAndAuditWithoutLeakingPayloads() {
        val dir = Files.createTempDirectory("console-evidence-bridge").toFile()
        try {
            val auditStore = AuditLogStore(dir.resolve("audit.jsonl"))
            val harnessStore = PersistentHarnessEventStore(dir.resolve("harness-events.log"))
            val manifestStore = UnresolvedInvocationManifestStore(dir.resolve("manifests.tsv"))

            val intent = ToolInvocationIntent(
                runId = "run-100",
                requestId = "req-100",
                ownerEpoch = 1L,
                invocationId = "inv-unresolved",
                toolName = "run_shell",
                argumentDigest = "a".repeat(64),
            )
            auditStore.beginToolInvocation(intent).getOrThrow()

            val reportedIntent = intent.copy(invocationId = "inv-reported")
            auditStore.beginToolInvocation(reportedIntent).getOrThrow()
            auditStore.recordToolInvocationReceipt(
                ToolInvocationReceipt(
                    intent = reportedIntent,
                    outcome = ToolInvocationOutcome.REPORTED_OK,
                    receiptDigest = "b".repeat(64),
                )
            ).getOrThrow()

            val sessionWithOutputs = ChatSession(
                id = "sess-1",
                title = "Secret Session Title",
                history = listOf(
                    ChatMessage(role = AgentRole.USER, content = "super secret prompt"),
                    ChatMessage(
                        role = AgentRole.TOOL,
                        toolCallId = "call-alarm",
                        name = "set_alarm",
                        content = """{"status":"success","message":"wake up sk-secret-alarm"}""",
                    ),
                ),
                taskStatus = TaskStatus.RUNNING,
            )
            val taskState = TaskRuntimeState(
                sessionId = "sess-1",
                agentState = AgentExecutionState(
                    prompt = "super secret live prompt",
                    completedToolResults = listOf(
                        ToolResult(
                            toolCallId = "call-shell",
                            toolName = "run_shell",
                            output = """{"status":"success","exit_code":0,"stdout":"secret-stdout-data"}""",
                        ),
                    ),
                ),
                isExecuting = true,
            )
            val checkpoint = TaskCheckpoint(
                taskId = "sess-1",
                status = TaskCheckpointStatus.COMPLETED,
                requestId = "req-100",
                updatedAtMs = 100L,
                runId = "run-100",
                ownerEpoch = 1L,
                receiptCursor = 5L,
            )

            val sessionAuditOnly = ChatSession(
                id = "sess-2",
                title = "Audit Only Session",
                history = emptyList(),
                taskStatus = TaskStatus.IDLE,
            )

            auditStore.journalDiskReadCount.set(0)
            val payload = ConsoleBridge.buildEvidenceSnapshot(
                sessions = listOf(sessionWithOutputs, sessionAuditOnly),
                tasks = mapOf("sess-1" to taskState),
                sourceMode = "standard",
                checkpointLoader = { id ->
                    Result.success(if (id == "sess-1" || id == "sess-2") checkpoint.copy(taskId = id) else null)
                },
                harnessEventStore = harnessStore,
                auditLogStore = auditStore,
                manifestStore = manifestStore,
                sessionId = null,
            )

            val endpoint = api(evidence = object : ConsoleEvidencePort {
                override fun snapshot(sessionId: String?): Map<String, Any?> = payload
            })
            val resp = endpoint.handle(request())
            assertEquals(200, resp.status)
            val encoded = resp.text()
            assertFalse(encoded.contains("Secret Session Title"))
            assertFalse(encoded.contains("super secret prompt"))
            assertFalse(encoded.contains("super secret live prompt"))
            assertFalse(encoded.contains("sk-secret-alarm"))
            assertFalse(encoded.contains("secret-stdout-data"))

            val body = json(resp)
            assertEquals("standard", body["source_mode"])
            assertEquals(true, body["receipt_cursor_present"])
            assertEquals(false, body["verified_independently"])
            assertEquals(1, body["active_run_count"])
            assertEquals(0, body["waiting_approval_count"])
            assertEquals(2, body["unresolved_unknown_count"])

            val summary = body["outcome_summary"] as Map<*, *>
            assertEquals(1, summary["succeeded"])
            assertEquals(1, summary["requested"])
            assertEquals(1, summary["accepted"])
            assertEquals(2, summary["unknown"])
            assertEquals(5, summary["total_count"])
            assertEquals(1, summary["verified_count"])
            assertEquals(4, summary["unverified_count"])
            assertEquals(1, auditStore.journalDiskReadCount.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bridgeBuildEvidenceSnapshotMemoizesSharedAuditIdentityAndBoundsSessionScan() {
        val dir = Files.createTempDirectory("console-evidence-bounded").toFile()
        try {
            val auditStore = AuditLogStore(dir.resolve("audit.jsonl"))
            val harnessStore = PersistentHarnessEventStore(dir.resolve("harness-events.log"))
            val manifestStore = UnresolvedInvocationManifestStore(dir.resolve("manifests.tsv"))

            val sharedIdentity = com.example.myapplication.agent.runtime.AgentRunIdentity("run-shared", "req-shared", 2L)
            val intent = ToolInvocationIntent(
                runId = sharedIdentity.runId,
                requestId = sharedIdentity.requestId,
                ownerEpoch = sharedIdentity.ownerEpoch,
                invocationId = "inv-1",
                toolName = "run_shell",
                argumentDigest = "c".repeat(64),
            )
            auditStore.beginToolInvocation(intent).getOrThrow()

            // 50 个会话：1 个审批中（最早创建），1 个执行中，其余 48 个按时间倒序各有 1 条工具输出
            val sessions = (1..50).map { idx ->
                ChatSession(
                    id = "s-$idx",
                    title = "Session $idx",
                    createdAt = idx.toLong(),
                    history = listOf(
                        ChatMessage(
                            role = AgentRole.TOOL,
                            toolCallId = "call-$idx",
                            name = "run_shell",
                            content = """{"status":"success","exit_code":0,"stdout":"ok"}""",
                        ),
                    ),
                    taskStatus = TaskStatus.IDLE,
                )
            }
            val tasks = mapOf(
                "s-1" to TaskRuntimeState(
                    sessionId = "s-1",
                    agentState = AgentExecutionState(prompt = ""),
                    isExecuting = true,
                    pendingApproval = com.example.myapplication.agent.runtime.RuntimePendingApproval(
                        taskId = "s-1",
                        toolName = "run_shell",
                        risk = com.example.myapplication.agent.contract.RiskAssessment(commandText = "id"),
                        requestId = "apr-1",
                    ),
                ),
                "s-2" to TaskRuntimeState(
                    sessionId = "s-2",
                    agentState = AgentExecutionState(prompt = ""),
                    isExecuting = true,
                ),
            )
            val inspectedIds = ArrayList<String>()
            val auditLoaderCalls = ArrayList<com.example.myapplication.agent.runtime.AgentRunIdentity>()
            auditStore.journalDiskReadCount.set(0)
            val payload = ConsoleBridge.buildEvidenceSnapshot(
                sessions = sessions,
                tasks = tasks,
                sourceMode = "standard",
                checkpointLoader = { id ->
                    inspectedIds += id
                    Result.success(
                        TaskCheckpoint(
                            taskId = id,
                            status = TaskCheckpointStatus.COMPLETED,
                            requestId = sharedIdentity.requestId,
                            updatedAtMs = 1L,
                            runId = sharedIdentity.runId,
                            ownerEpoch = sharedIdentity.ownerEpoch,
                        )
                    )
                },
                harnessEventStore = harnessStore,
                auditLogStore = auditStore,
                manifestStore = manifestStore,
                sessionId = null,
                auditReportsLoader = { identity ->
                    auditLoaderCalls += identity
                    runCatching { auditStore.runReports(identity) }
                },
            )

            // 活跃/审批中会话必须优先被检查；其余按 createdAt 倒序在达到 20 条调用后即刻停止
            assertEquals("s-1", inspectedIds[0])
            assertEquals("s-2", inspectedIds[1])
            assertEquals("s-50", inspectedIds[2])
            assertTrue("不应无界扫描全部 50 个会话，实际扫描=${inspectedIds.size}", inspectedIds.size <= ConsoleApi.MAX_EVIDENCE_INVOCATIONS)
            assertEquals("同一运行身份在单次快照中只应读取一次账本", 1, auditLoaderCalls.size)
            assertEquals(1, auditStore.journalDiskReadCount.get())
            assertEquals(1, payload["waiting_approval_count"])
            assertEquals(1, payload["active_run_count"])
            val limitations = (payload["limitations"] as List<*>).map { it.toString() }
            assertTrue(limitations.contains("evidence_scan_truncated"))
            assertTrue(limitations.contains("recent_invocations_truncated"))
            assertEquals(ConsoleApi.MAX_EVIDENCE_INVOCATIONS, (payload["recent_invocations"] as List<*>).size)

            // 50 个空会话也必须受 MAX_EVIDENCE_SESSION_SCAN 硬上限约束
            val emptyInspected = ArrayList<String>()
            val emptySessions = (1..50).map { idx ->
                ChatSession(id = "e-$idx", title = "Empty $idx", createdAt = idx.toLong(), history = emptyList())
            }
            val emptyPayload = ConsoleBridge.buildEvidenceSnapshot(
                sessions = emptySessions,
                tasks = emptyMap(),
                sourceMode = "standard",
                checkpointLoader = { id ->
                    emptyInspected += id
                    Result.success(null)
                },
                harnessEventStore = harnessStore,
                auditLogStore = auditStore,
                manifestStore = manifestStore,
            )
            assertEquals(ConsoleBridge.MAX_EVIDENCE_SESSION_SCAN, emptyInspected.size)
            assertEquals("e-50", emptyInspected.first())
            val emptyLimitations = (emptyPayload["limitations"] as List<*>).map { it.toString() }
            assertTrue(emptyLimitations.contains("evidence_scan_truncated"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
