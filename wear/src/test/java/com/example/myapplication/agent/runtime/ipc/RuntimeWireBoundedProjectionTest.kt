package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.AgentExecutionState
import com.example.myapplication.agent.ModelAttemptReceipt
import com.example.myapplication.agent.AttemptCount
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.contract.RiskAssessment
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.RuntimePendingApproval
import com.example.myapplication.agent.runtime.TaskRuntimeState
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class RuntimeWireBoundedProjectionTest {
    @Test fun threeActiveTasksKeepExactApprovalIdsWithinBudgetAndFlagProjection() {
        // Deterministic corpus. Reuse shared large input strings rather than measuring fixture creation.
        val long = "片段🙂\n".repeat(18_000)
        val image = "data:image/png;base64," + "Z".repeat(140_000)
        val body = "开始\n" + long
        val archiveTitle = "旧标题".repeat(1_200)
        val archive = List(620) { index ->
            ChatSession(id = "archived-$index", title = archiveTitle, createdAt = index.toLong(),
                conversationBlocks = emptyList())
        }
        val live = List(3) { index ->
            ChatSession(id = "live-$index", title = "任务 $index", createdAt = 1_000L + index,
                conversationBlocks = List(240) { ConversationBlock.Text("live-$index-$it", body) },
                history = List(480) { ChatMessage(AgentRole.USER, long, imageDataUrls = listOf(image, image)) },
                taskStatus = TaskStatus.WAITING_APPROVAL)
        }
        val tasks = live.mapIndexed { n, session ->
            val approval = RuntimePendingApproval(session.id, "query",
                RiskAssessment(riskSummary = "R".repeat(4_096), commandText = "verified $n"),
                requestId = "approval-$n")
            session.id to TaskRuntimeState(session.id, AgentExecutionState(long, conversationBlocks = session.conversationBlocks),
                isExecuting = true, pendingApproval = approval, approvalTimeoutSeq = n.toLong())
        }.toMap()
        val before = AgentRuntimeSnapshot(archive + live, live.first().id, tasks)
        val start = System.nanoTime()
        val wire = RuntimeWire.snapshot(before)
        val restored = requireNotNull(RuntimeWire.decode(wire))
        val millis = (System.nanoTime() - start) / 1_000_000
        assertTrue(wire.size <= RuntimeWire.MAX_SNAPSHOT)
        assertTrue(restored.projectionLimited)
        assertEquals(3, restored.waitingApprovalCount)
        assertEquals(3, restored.runningTaskCount)
        assertEquals(live.first().id, restored.activeSessionId)
        live.forEachIndexed { n, session ->
            val task = restored.tasks.getValue(session.id)
            assertEquals("approval-$n", task.pendingApproval?.requestId)
            assertEquals("verified $n", task.pendingApproval?.command)
            assertEquals("R".repeat(4_096), task.pendingApproval?.risk?.riskSummary)
            assertFalse(task.approvalDetailsUnavailable)
            assertEquals(n.toLong(), task.approvalTimeoutSeq)
        }
        assertTrue(restored.activeSession.history.all { it.imageDataUrls.isEmpty() })
        assertEquals(listOf(image, image), before.activeSession.history.first().imageDataUrls)
        assertEquals(long, before.activeSession.history.first().content)
        assertEquals(623, before.sessions.size)
        println("RuntimeWire stress: ${wire.size} bytes, ${restored.sessions.size} projected sessions, 3 live approvals, $millis ms encode+decode")
    }

    @Test fun denseUtf8SnapshotKeepsOnlyFullyDisclosedApprovalActionsAndReceiptCounts() {
        val cjk = "园".repeat(4_096)
        val unicodeTitle = "庭🙂".repeat(4_000)
        val png = "data:image/png;base64," + "X".repeat(70_000)
        val sessions = List(3) { index ->
            ChatSession(id = "mix-$index", title = unicodeTitle, createdAt = index.toLong(),
                history = List(80) { ChatMessage(AgentRole.USER, unicodeTitle, imageDataUrls = listOf(png)) },
                taskStatus = TaskStatus.WAITING_APPROVAL)
        }
        val observed = ModelAttemptReceipt(AttemptCount(7, 2), AttemptCount(1, 0),
            AttemptCount(0, 0), AttemptCount(1, 3), AttemptCount(0, 0))
        val tasks = sessions.mapIndexed { n, session ->
            val command = "签🙂".repeat(if (n == 1) 3000 else 2700)
            val risk = RiskAssessment(riskSummary = cjk, whatItDoes = cjk, worstCase = cjk, commandText = command)
            val approval = RuntimePendingApproval(session.id, "fixture", risk, requestId = "decision-$n")
            session.id to TaskRuntimeState(session.id, AgentExecutionState("active", modelAttempts = observed),
                isExecuting = true, pendingApproval = approval)
        }.toMap()
        val wire = RuntimeWire.snapshot(AgentRuntimeSnapshot(sessions, sessions[1].id, tasks))
        val projected = checkNotNull(RuntimeWire.decode(wire))
        assertTrue(wire.size <= RuntimeWire.MAX_SNAPSHOT)
        assertEquals(3, projected.runningTaskCount)
        assertEquals(3, projected.waitingApprovalCount)
        val rawTasks = JSONObject(String(wire, Charsets.UTF_8)).getJSONObject("tasks")
        assertFalse(rawTasks.getJSONObject("mix-1").has("approval"))
        assertEquals("decision-1", projected.activeTask.pendingApproval?.requestId)
        assertTrue(projected.activeTask.approvalDetailsUnavailable)
        assertEquals(observed, projected.activeTask.agentState.modelAttempts)
        assertEquals("签🙂".repeat(2700), projected.tasks.getValue("mix-0").pendingApproval?.command)
        assertTrue(projected.activeSession.title.encodeToByteArray().size <= 512)
        println("dense snapshot: ${wire.size}/${RuntimeWire.MAX_SNAPSHOT} bytes")
    }

    @Test fun longReviewPreviewKeepsOutcomeAndCountHeaderWithoutEditingOriginal() {
        val body = "部分完成\n已完成轮次：1/3 · 已尝试发送：3 次\n" + "内容🙂".repeat(4_000)
        val report = ConversationBlock.Text("owner-review:fixture:zh", body)
        val s = ChatSession("s", "session", 1, listOf(report))
        val restored = RuntimeWire.decode(RuntimeWire.snapshot(AgentRuntimeSnapshot(listOf(s), "s", emptyMap())))!!
        val shown = restored.activeSession.conversationBlocks.single() as ConversationBlock.Text
        assertTrue(restored.projectionLimited)
        assertTrue(shown.content.startsWith("部分完成\n已完成轮次：1/3 · 已尝试发送：3 次\n"))
        assertTrue(shown.content.length <= 4_096)
        assertEquals(body, report.content)
    }

    @Test fun oversizedWarningNeverLeavesAPartiallyDisclosedApprovalActionable() {
        val s = ChatSession(id = "s", title = "Session", createdAt = 1, conversationBlocks = emptyList())
        listOf(RiskAssessment(riskSummary = "Q".repeat(4_097)),
            RiskAssessment(whatItDoes = "Q".repeat(4_097)),
            RiskAssessment(worstCase = "Q".repeat(4_097))).forEach { warning ->
            val approval = RuntimePendingApproval("s", "query", warning, "short", "exact-with-warning")
            assertFalse(RuntimeWire.approvalDetailsDisplayable(approval))
            val task = TaskRuntimeState("s", AgentExecutionState("prompt"), isExecuting = true, pendingApproval = approval)
            val output = RuntimeWire.snapshot(AgentRuntimeSnapshot(listOf(s), "s", mapOf("s" to task)))
            assertFalse(JSONObject(String(output, Charsets.UTF_8)).getJSONObject("tasks").getJSONObject("s").has("approval"))
            val decoded = RuntimeWire.decode(output)!!
            assertTrue(decoded.activeTask.approvalDetailsUnavailable)
            assertEquals("exact-with-warning", decoded.activeTask.pendingApproval?.requestId)
        }
    }

    @Test fun oversizedApprovalPreservesIdentityButNeverLooksActionableToOlderClients() {
        val s = ChatSession(id = "s", title = "Session", createdAt = 1, conversationBlocks = emptyList())
        val pending = RuntimePendingApproval("s", "query", RiskAssessment(commandText = "Q".repeat(22_000)),
            requestId = "exact-approval")
        val task = TaskRuntimeState("s", AgentExecutionState("prompt"), isExecuting = true, pendingApproval = pending)
        val wire = RuntimeWire.snapshot(AgentRuntimeSnapshot(listOf(s), "s", mapOf(s.id to task)))
        val row = JSONObject(String(wire, Charsets.UTF_8)).getJSONObject("tasks").getJSONObject("s")
        assertFalse(row.has("approval"))
        val restored = requireNotNull(RuntimeWire.decode(wire))
        assertTrue(restored.projectionLimited)
        assertTrue(restored.activeTask.approvalDetailsUnavailable)
        assertEquals("exact-approval", restored.activeTask.pendingApproval?.requestId)
        assertEquals("", restored.activeTask.pendingApproval?.command)
        assertEquals(1, restored.waitingApprovalCount)
    }
}
