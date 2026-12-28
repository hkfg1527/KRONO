package com.example.myapplication.agent.remote

import com.example.myapplication.agent.FakeSharedPreferences
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.runtime.HarnessEvent
import com.example.myapplication.agent.runtime.HarnessEventKind
import com.example.myapplication.agent.runtime.HarnessToolOutcome
import com.example.myapplication.agent.runtime.PersistentHarnessEventStore
import com.example.myapplication.agent.runtime.TaskCheckpoint
import com.example.myapplication.agent.runtime.TaskCheckpointStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ConsoleTasksEndpointTest {

    private class FakeTasks(private val values: List<ConsoleTaskSummary>) : ConsoleTaskPort {
        var listCalls = 0
        override fun list(): List<ConsoleTaskSummary> {
            listCalls += 1
            return values
        }
    }

    private fun api(tasks: ConsoleTaskPort? = null): ConsoleApi = ConsoleApi(
        settings = AgentPreferencesSettingsPort(AgentPreferences(FakeSharedPreferences())),
        capabilities = { emptyMap() },
        actions = { "" },
        assets = { null },
        token = { "2468" },
        serverPort = { 8080 },
        uptime = { 100L },
        tasks = tasks,
    )

    private fun request(method: String = "GET", path: String = "/api/tasks", token: String? = "2468") = ConsoleRequest(
        method = method,
        path = path,
        query = token?.let { mapOf("t" to it) }.orEmpty(),
    )

    private fun body(response: ConsoleResponse): Map<String, Any?> =
        requireNotNull(ConsoleJson.parseObject(response.text()))

    @Test
    fun taskSnapshotRequiresConsoleAuthenticationAndReadOnlyGet() {
        val tasks = FakeTasks(emptyList())
        val endpoint = api(tasks)
        assertEquals(401, endpoint.handle(request(token = null)).status)
        assertEquals(401, endpoint.handle(request(token = "wrong")).status)
        assertEquals(405, endpoint.handle(request(method = "POST")).status)
        assertEquals(0, tasks.listCalls)
        assertEquals(503, api().handle(request()).status)
    }

    @Test
    fun snapshotIsBoundedAndContainsOnlySafeTaskMetadata() {
        val tasks = (1..70).map { index ->
            ConsoleTaskSummary(
                id = "task-$index" + if (index == 1) "i".repeat(90) else "",
                status = if (index == 1) "WAITING_APPROVAL" else "RUNNING",
                activeToolCount = 500,
                completedToolCount = if (index == 1) 500 else index,
                createdAtMs = index.toLong(),
                active = index == 1,
            )
        }
        val response = api(FakeTasks(tasks)).handle(request())
        assertEquals(200, response.status)
        val payload = body(response)
        assertEquals(70, payload["total"])
        assertEquals(true, payload["truncated"])
        assertEquals(setOf("ok", "total", "truncated", "tasks"), payload.keys)
        val rows = payload["tasks"] as List<*>
        assertEquals(ConsoleApi.MAX_TASKS, rows.size)
        val first = rows.first() as Map<*, *>
        assertTrue((first["id"] as String).startsWith("task-1"))
        assertEquals(ConsoleApi.MAX_TASK_ID_CHARS, (first["id"] as String).length)
        assertEquals("WAITING_APPROVAL", first["status"])
        assertEquals(true, first["running"])
        assertEquals(true, first["waitingApproval"])
        assertEquals(99, first["activeToolCount"])
        assertEquals(99, first["completedToolCount"])
        assertEquals(
            setOf("id", "status", "running", "waitingApproval", "activeToolCount", "completedToolCount", "createdAtMs", "active",
                "harnessState", "checkpointRecoveryState", "verifierState", "receiptCursorPresent"),
            first.keys,
        )
        val encoded = response.text()
        assertFalse("快照不得包含prompt或任务标题", encoded.contains("Network setup") || encoded.contains("title"))
        assertFalse("快照不得包含对话正文", encoded.contains("conversationBlocks") || encoded.contains("thoughtChain"))
        assertFalse("快照不得包含审批或工具正文", encoded.contains("approvalContent") || encoded.contains("toolInput") || encoded.contains("toolOutput"))
    }

    @Test
    fun truncatedSnapshotKeepsApprovalsRunningAndSelectedTasksVisible() {
        val history = (1..ConsoleApi.MAX_TASKS).map { index ->
            ConsoleTaskSummary("old-$index", "COMPLETED", 0, 1, index.toLong(), false)
        }
        val selected = history.first().copy(id = "selected", active = true)
        val running = history.first().copy(id = "running", status = "RUNNING")
        val waiting = history.first().copy(id = "waiting", status = "WAITING_APPROVAL")
        val payload = body(api(FakeTasks(history + listOf(selected, running, waiting))).handle(request()))
        val ids = (payload["tasks"] as List<*>).map { (it as Map<*, *>)["id"] }
        assertEquals(ConsoleApi.MAX_TASKS + 3, payload["total"])
        assertEquals(true, payload["truncated"])
        assertEquals(ConsoleApi.MAX_TASKS, ids.size)
        assertEquals(listOf("waiting", "running", "selected", "old-1", "old-2"), ids.take(5))
    }

    @Test
    fun taskSnapshotNormalizesUnexpectedStatusAndControlCharacters() {
        val task = ConsoleTaskSummary(
            id = "id\u0000-1", status = "not-a-real-status",
            activeToolCount = -4, completedToolCount = 2,
            createdAtMs = -100L, active = false,
        )
        val row = (body(api(FakeTasks(listOf(task))).handle(request()))["tasks"] as List<*>).single() as Map<*, *>
        assertEquals("id-1", row["id"])
        assertFalse(row.containsKey("title"))
        assertEquals("UNKNOWN", row["status"])
        assertEquals(0, row["activeToolCount"])
        assertEquals(0, row["createdAtMs"])
    }

    @Test
    fun taskSnapshotPreservesRecoveryAndEvidenceStatesForConsoleRendering() {
        val tasks = listOf(
            ConsoleTaskSummary("recovery", "RECOVERY_REQUIRED", 1, 0, 1L, true),
            ConsoleTaskSummary("unknown", "UNKNOWN", 0, 0, 2L, false),
            ConsoleTaskSummary("not-run", "NOT_RUN", 0, 0, 3L, false),
            ConsoleTaskSummary("verified", "VERIFIED", 0, 1, 4L, false),
        )
        val rows = (body(api(FakeTasks(tasks)).handle(request()))["tasks"] as List<*>)
            .map { it as Map<*, *> }
        assertEquals(listOf("recovery", "unknown", "not-run", "verified"), rows.map { it["id"] })
        assertEquals(listOf("RECOVERY_REQUIRED", "UNKNOWN", "NOT_RUN", "VERIFIED"), rows.map { it["status"] })
    }

    @Test
    fun taskSnapshotIncludesOnlyPresentEvidenceFields() {
        val task = ConsoleTaskSummary(
            id = "evidence",
            status = "RECOVERY_REQUIRED",
            activeToolCount = 0,
            completedToolCount = 1,
            createdAtMs = 1L,
            active = false,
            runId = "run-1",
            harnessState = "AVAILABLE",
            harnessEventCount = 2,
            harnessEventsTruncated = false,
            latestSafeHarnessEvent = ConsoleSafeHarnessEvent(
                kind = "TOOL_RESULT_RECORDED", sequence = 2, terminal = false, toolOutcome = "UNKNOWN",
            ),
            checkpointRecoveryState = "RECOVERY_REQUIRED",
            verifierState = "NOT_PRESENT",
            receiptOutcome = "UNKNOWN",
            receiptCursorPresent = true,
        )
        val row = (body(api(FakeTasks(listOf(task))).handle(request()))["tasks"] as List<*>).single() as Map<*, *>
        assertEquals("run-1", row["runId"])
        assertEquals("AVAILABLE", row["harnessState"])
        assertEquals(2, row["harnessEventCount"])
        assertEquals(false, row["harnessEventsTruncated"])
        assertEquals("RECOVERY_REQUIRED", row["checkpointRecoveryState"])
        assertEquals("NOT_PRESENT", row["verifierState"])
        assertEquals("UNKNOWN", row["receiptOutcome"])
        assertEquals(true, row["receiptCursorPresent"])
        val event = row["latestSafeHarnessEvent"] as Map<*, *>
        assertEquals(setOf("kind", "sequence", "durable", "terminal", "toolOutcome"), event.keys)
        assertEquals("TOOL_RESULT_RECORDED", event["kind"])
        assertEquals(true, event["durable"])
        assertEquals("UNKNOWN", event["toolOutcome"])
    }

    @Test
    fun taskSnapshotProjectsBoundedToolNamesAndLoopPhaseWithoutArguments() {
        val task = ConsoleTaskSummary(
            id = "running-tool",
            status = "RUNNING",
            activeToolCount = 2,
            completedToolCount = 1,
            createdAtMs = 1L,
            active = true,
            loopPhase = "TOOL_EXECUTING",
            activeToolNames = listOf(
                "run_shell",
                " web_search ",
                "bad name",
                "calendar",
                "fifth_tool",
            ),
        )
        val response = api(FakeTasks(listOf(task))).handle(request())
        val row = (body(response)["tasks"] as List<*>).single() as Map<*, *>
        assertEquals("TOOL_EXECUTING", row["loopPhase"])
        assertEquals(listOf("run_shell", "web_search", "badname", "calendar"), row["activeToolNames"])
        val encoded = response.text()
        assertFalse("工具参数和正文不得进入状态投影", encoded.contains("api_key") || encoded.contains("toolInput"))
        assertFalse("工具列表必须有界", encoded.contains("fifth_tool"))
    }

    @Test
    fun taskSnapshotOmitsEmptyLoopDetails() {
        val task = ConsoleTaskSummary("idle", "IDLE", 0, 0, 1L, false)
        val row = (body(api(FakeTasks(listOf(task))).handle(request()))["tasks"] as List<*>).single() as Map<*, *>
        assertFalse(row.containsKey("loopPhase"))
        assertFalse(row.containsKey("activeToolNames"))
    }

    @Test
    fun runEvidenceReadsPersistentHarnessRowsOnlyForTheCheckpointRun() {
        val directory = Files.createTempDirectory("console-harness-evidence").toFile()
        try {
            val storeFile = directory.resolve("harness-events.log")
            val writer = PersistentHarnessEventStore(storeFile)
            listOf(
                HarnessEvent(1, "session-1", HarnessEventKind.TASK_STARTED, 10L, runId = "run-1", ownerEpoch = 2L),
                HarnessEvent(2, "session-1", HarnessEventKind.TOOL_RESULT_RECORDED, 20L,
                    toolOutcome = HarnessToolOutcome.UNKNOWN, runId = "run-1", ownerEpoch = 2L),
                HarnessEvent(3, "session-1", HarnessEventKind.TASK_FAILED, 30L,
                    runId = "run-1", ownerEpoch = 2L),
                HarnessEvent(4, "session-1", HarnessEventKind.TASK_STARTED, 40L, runId = "run-2", ownerEpoch = 2L),
            ).forEach { writer.append(it).getOrThrow() }

            val projection = ConsoleBridge.projectRunEvidence(
                checkpoint = TaskCheckpoint(
                    taskId = "session-1",
                    status = TaskCheckpointStatus.RECOVERY_REQUIRED,
                    detailCode = "tool_result_unknown",
                    updatedAtMs = 30L,
                    runId = "run-1",
                    ownerEpoch = 2L,
                    receiptCursor = 8L,
                ),
                checkpointUnavailable = false,
                // Reopen the file to prove this projection reads the durable sidecar.
                harnessEventStore = PersistentHarnessEventStore(storeFile),
            )

            assertEquals("run-1", projection.runId)
            assertEquals("AVAILABLE", projection.harnessState)
            assertEquals(3, projection.harnessEventCount)
            assertEquals(false, projection.harnessEventsTruncated)
            assertEquals("RECOVERY_REQUIRED", projection.checkpointRecoveryState)
            assertEquals("UNKNOWN", projection.receiptOutcome)
            assertEquals(true, projection.receiptCursorPresent)
            assertEquals("NOT_PRESENT", projection.verifierState)
            assertEquals("TASK_FAILED", projection.latestSafeHarnessEvent?.kind)
            assertEquals(3L, projection.latestSafeHarnessEvent?.sequence)
            assertEquals(true, projection.latestSafeHarnessEvent?.durable)
            assertEquals(true, projection.latestSafeHarnessEvent?.terminal)
            assertNull(projection.latestSafeHarnessEvent?.toolOutcome)

            val task = ConsoleTaskSummary(
                id = "session-1",
                status = "RECOVERY_REQUIRED",
                activeToolCount = 0,
                completedToolCount = 1,
                createdAtMs = 30L,
                active = false,
                runId = projection.runId,
                harnessState = projection.harnessState,
                harnessEventCount = projection.harnessEventCount,
                harnessEventsTruncated = projection.harnessEventsTruncated,
                latestSafeHarnessEvent = projection.latestSafeHarnessEvent,
                checkpointRecoveryState = projection.checkpointRecoveryState,
                verifierState = projection.verifierState,
                receiptOutcome = projection.receiptOutcome,
                receiptCursorPresent = projection.receiptCursorPresent,
            )
            val row = ((body(api(FakeTasks(listOf(task))).handle(request()))["tasks"] as List<*>).single() as Map<*, *>)
            assertEquals("run-1", row["runId"])
            assertEquals(3, row["harnessEventCount"])
            assertEquals("NOT_PRESENT", row["verifierState"])
            assertFalse("JSON must not expose event IDs, prompt, arguments or result text",
                setOf("eventId", "invocationId", "prompt", "arguments", "output").any { row.toString().contains(it) })

            val laterRun = ConsoleBridge.projectRunEvidence(
                checkpoint = TaskCheckpoint(
                    taskId = "session-1", status = TaskCheckpointStatus.COMPLETED,
                    updatedAtMs = 40L, runId = "run-2", ownerEpoch = 2L,
                ),
                checkpointUnavailable = false,
                harnessEventStore = PersistentHarnessEventStore(storeFile),
            )
            assertEquals(1, laterRun.harnessEventCount)
            assertEquals(false, laterRun.harnessEventsTruncated)
            assertEquals(4L, laterRun.latestSafeHarnessEvent?.sequence)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun missingOrUnreadableSourcesStayExplicitAndNeverImplyVerification() {
        val directory = Files.createTempDirectory("console-no-run").toFile()
        try {
            val emptyStore = PersistentHarnessEventStore(directory.resolve("events.log"))
            val noRun = ConsoleBridge.projectRunEvidence(
                checkpoint = null,
                checkpointUnavailable = false,
                harnessEventStore = emptyStore,
            )
            assertNull(noRun.runId)
            assertEquals("NO_RUN_ID", noRun.harnessState)
            assertNull(noRun.harnessEventCount)
            assertNull(noRun.latestSafeHarnessEvent)
            assertEquals("NO_CHECKPOINT", noRun.checkpointRecoveryState)
            assertEquals(false, noRun.receiptCursorPresent)
            assertEquals("NOT_PRESENT", noRun.verifierState)

            val unreadable = ConsoleBridge.projectRunEvidence(
                checkpoint = null,
                checkpointUnavailable = true,
                harnessEventStore = emptyStore,
            )
            assertEquals("UNAVAILABLE", unreadable.harnessState)
            assertEquals("UNAVAILABLE", unreadable.checkpointRecoveryState)
            assertNull(unreadable.harnessEventCount)
            assertNull(unreadable.receiptCursorPresent)
            assertEquals("NOT_PRESENT", unreadable.verifierState)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun missingRunSequencePrefixIsMarkedTruncatedAndLatestEventIsWithheld() {
        val directory = Files.createTempDirectory("console-partial-run").toFile()
        try {
            val writer = PersistentHarnessEventStore(directory.resolve("events.log"))
            writer.append(HarnessEvent(
                sequence = 2,
                taskId = "session-1",
                kind = HarnessEventKind.TOOL_RESULT_RECORDED,
                timestampMs = 10L,
                toolOutcome = HarnessToolOutcome.REPORTED_OK,
                runId = "run-partial",
                ownerEpoch = 1L,
            )).getOrThrow()

            val projection = ConsoleBridge.projectRunEvidence(
                checkpoint = TaskCheckpoint(
                    taskId = "session-1",
                    status = TaskCheckpointStatus.COMPLETED,
                    updatedAtMs = 10L,
                    runId = "run-partial",
                    ownerEpoch = 1L,
                ),
                checkpointUnavailable = false,
                harnessEventStore = PersistentHarnessEventStore(directory.resolve("events.log")),
            )

            assertEquals("AVAILABLE", projection.harnessState)
            assertEquals(1, projection.harnessEventCount)
            assertEquals(true, projection.harnessEventsTruncated)
            assertNull("partial event history must not be presented as latest safe evidence",
                projection.latestSafeHarnessEvent)
            assertEquals("REPORTED_OK", projection.receiptOutcome)
        } finally {
            directory.deleteRecursively()
        }
    }
}
