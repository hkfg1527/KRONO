package com.example.myapplication.agent.context.dispatch

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ToolCall
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.SubAgentPolicy
import com.example.myapplication.agent.context.FolioContextView
import com.example.myapplication.agent.context.FolioHistorySource
import com.example.myapplication.agent.context.FolioMessageDigest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatchContextProjectionTest {
    @Test
    fun selectedEvidenceCanBeMaterializedInOriginalOrderFromImmutableSnapshot() {
        val history = mutableListOf(
            ChatMessage(AgentRole.SYSTEM, "system"),
            ChatMessage(AgentRole.USER, "old question"),
            ChatMessage(AgentRole.ASSISTANT, "old answer"),
            ChatMessage(AgentRole.USER, "current question"),
        )
        val projection = DispatchContextProjection.build(
            sessionId = "session-a",
            runId = "run-a",
            historyRevision = 12,
            authoritativeHistory = history,
            taskText = "current question",
            activeTools = emptyList(),
            hotMessageLimit = 1,
            pageSize = 1,
        )
        val handleIds = projection.contextView.evidenceHandles.map { it.id }.toSet()

        history[1] = ChatMessage(AgentRole.USER, "mutated after snapshot")
        val outbound = projection.materializeOutboundHistory(handleIds)

        assertEquals(
            listOf("system", "old question", "old answer", "current question"),
            outbound.map { it.content },
        )
        assertEquals(2, projection.candidateHotHistory.size)
    }

    @Test
    fun scopedEvidenceRejectsHandlesFromAnotherRunOrHistoryRevision() {
        val history = listOf(ChatMessage(AgentRole.USER, "historical evidence"))
        val owner = projection("run-a", revision = 2, history = history)
        val handle = owner.contextView.evidenceHandles.single()
        val otherRun = projection("run-b", revision = 2, history = history)
        val laterRevision = projection("run-a", revision = 3, history = history)

        assertTrue(otherRun.readEvidence(handle, offset = 0, limit = 1).isFailure)
        assertTrue(laterRevision.readEvidence(handle, offset = 0, limit = 1).isFailure)
    }

    @Test
    fun unchangedSnapshotKeepsStableHandleWhileContentRevisionChangesScope() {
        val history = listOf(ChatMessage(AgentRole.USER, "stable older evidence"))
        val first = projection("run-a", revision = 9, history = history)
        val sameRevision = projection("run-a", revision = 9, history = history)
        val nextRevision = projection("run-a", revision = 10, history = history)

        assertEquals(first.contextView.evidenceHandles.single(), sameRevision.contextView.evidenceHandles.single())
        assertTrue(first.contextView.evidenceHandles.single() != nextRevision.contextView.evidenceHandles.single())
    }

    @Test
    fun selectedToolDefinitionsAreOriginalObjectsFromAuthorizedActiveSet() {
        val read = tool("read_file", "Read an approved workspace file")
        val status = tool("device_status", "Read watch battery and status")
        val projection = DispatchContextProjection.build(
            sessionId = "session-a",
            runId = "run-a",
            historyRevision = 1,
            authoritativeHistory = emptyList(),
            taskText = "read file",
            activeTools = listOf(read, status),
            toolTopK = 1,
        )

        assertEquals(listOf("read_file"), projection.outboundToolDefinitions.map { it.name })
        assertSame(read, projection.outboundToolDefinitions.single())
        assertTrue(projection.outboundToolDefinitions.all { it === read || it === status })
    }

    @Test
    fun explicitChineseDelegationKeepsSubAgentSchemaInAuthorizedProjection() {
        val delegate = SubAgentPolicy.toolDefinition()
        val reminder = tool("reminder", "创建本地提醒或稍后提醒")
        val clipboard = tool("copy_to_clipboard", "把文字复制到手表剪贴板")
        val status = tool("device_status", "读取手表当前状态")
        val active = listOf(delegate, reminder, clipboard, status)

        val projection = DispatchContextProjection.build(
            sessionId = "session-a",
            runId = "run-a",
            historyRevision = 1,
            authoritativeHistory = emptyList(),
            taskText = "委派复制并稍后提醒",
            activeTools = active,
        )

        val selected = projection.outboundToolDefinitions.map { it.name }.toSet()
        assertTrue("明确委派任务必须能选中子代理工具 schema", SubAgentPolicy.TOOL_NAME in selected)
        assertTrue("请求里的提醒动作仍应选中其已授权工具", "reminder" in selected)
        assertTrue("请求里的复制动作仍应选中其已授权工具", "copy_to_clipboard" in selected)
        assertTrue(selected.all { name -> active.any { it.name == name } })
        assertTrue("无关 schema 不应因路由别名加入", "device_status" !in selected)
    }

    @Test
    fun materializationRejectsHandlesOutsideThisProjection() {
        val projection = projection(
            runId = "run-a",
            revision = 1,
            history = listOf(ChatMessage(AgentRole.USER, "private history")),
        )

        assertTrue(runCatching { projection.materializeOutboundHistory(setOf("foreign-handle")) }.isFailure)
    }

    @Test
    fun localEvidenceSelectionFindsRelevantOlderTextWithoutSelectingUnrelatedSegments() {
        val relevant = ChatMessage(AgentRole.USER, "old cedar research result")
        val unrelated = ChatMessage(AgentRole.USER, "random notes about lunch")
        val projection = projection("run-a", 5, listOf(relevant, unrelated, ChatMessage(AgentRole.USER, "now")))

        val selected = projection.selectEvidenceHandleIds("search cedar", maxRelevantHandles = 1)
        val outbound = projection.materializeOutboundHistory(selected)

        assertTrue(outbound.any { it.content == relevant.content })
        assertTrue(outbound.none { it.content == unrelated.content })
    }

    @Test
    fun localEvidenceSelectionAlwaysKeepsNonSuccessToolReceipts() {
        val call = ChatMessage(
            role = AgentRole.ASSISTANT,
            toolCalls = listOf(ToolCall("call-unknown", "write_file", "{}")),
        )
        val unknown = ChatMessage(
            role = AgentRole.TOOL,
            content = "{\"status\":\"error\",\"error_type\":\"tool_result_unknown\"}",
            toolCallId = "call-unknown",
            toolError = true,
        )
        val projection = projection("run-a", 6, listOf(call, unknown, ChatMessage(AgentRole.USER, "recent")))

        val selected = projection.selectEvidenceHandleIds("unrelated status", maxRelevantHandles = 0)
        val outbound = projection.materializeOutboundHistory(selected)

        assertEquals(listOf(call, unknown), outbound.take(2))
    }

    @Test
    fun largeHistoryEvidenceScanUsesBoundedPagesAndHasStableSelection() {
        val messages = buildList {
            add(ChatMessage(AgentRole.SYSTEM, "system"))
            repeat(1_200) { index ->
                add(ChatMessage(AgentRole.USER,
                    if (index == 777) "historical cedar evidence" else "old unrelated record $index"))
            }
            add(ChatMessage(AgentRole.USER, "recent"))
        }
        val source = TrackingFolioSource("session-a", "run-a", messages)
        val view = FolioContextView.build(source, hotMessageLimit = 1, pageSize = 128)
        source.maxObservedReadRange = 0

        val first = FolioEvidenceSelector.select(source, view, "find cedar", maxRelevantHandles = 2)
        val maxPage = source.maxObservedReadRange
        val second = FolioEvidenceSelector.select(source, view, "find cedar", maxRelevantHandles = 2)

        assertTrue(first.isNotEmpty())
        assertEquals(first, second)
        assertTrue("selection must read bounded pages, observed=$maxPage", maxPage <= FolioEvidenceSelector.SCAN_PAGE_MESSAGES)
    }

    @Test
    fun scanLimitRejectsProjectionInsteadOfSilentlyDroppingUnseenReceipts() {
        val messages = buildList {
            add(ChatMessage(AgentRole.SYSTEM, "system"))
            repeat(FolioEvidenceSelector.MAX_SCAN_MESSAGES + 32) { index ->
                add(ChatMessage(AgentRole.USER, "old record $index"))
            }
        }
        val source = TrackingFolioSource("session-a", "run-a", messages)
        val view = FolioContextView.build(source, hotMessageLimit = 1, pageSize = 128)

        val failure = runCatching {
            FolioEvidenceSelector.select(source, view, "search unrelated", maxRelevantHandles = 2)
        }.exceptionOrNull()

        assertTrue(failure is FolioEvidenceScanLimitException)
    }

    @Test
    fun projectionRejectsOversizedHistoryBeforeBuildingEvidenceHandles() {
        val history = List(FolioEvidenceSelector.MAX_SCAN_MESSAGES + 2) { index ->
            ChatMessage(AgentRole.USER, "record $index")
        }

        val failure = runCatching {
            DispatchContextProjection.build(
                sessionId = "session-a",
                runId = "run-a",
                historyRevision = 1,
                authoritativeHistory = history,
                taskText = "search history",
                activeTools = emptyList(),
                hotMessageLimit = 1,
            )
        }.exceptionOrNull()

        assertTrue(failure is FolioEvidenceScanLimitException)
    }

    @Test
    fun selectedReceiptEvidenceHasAnExplicitOutboundSizeLimit() {
        val messages = buildList {
            add(ChatMessage(AgentRole.SYSTEM, "system"))
            repeat(12) { index ->
                val callId = "call-$index"
                add(ChatMessage(
                    role = AgentRole.ASSISTANT,
                    toolCalls = listOf(ToolCall(callId, "write_file", "{}")),
                ))
                add(ChatMessage(
                    role = AgentRole.TOOL,
                    content = "x".repeat(50_000),
                    toolCallId = callId,
                    toolError = true,
                ))
            }
        }
        val source = TrackingFolioSource("session-a", "run-a", messages)
        val view = FolioContextView.build(source, hotMessageLimit = 0, pageSize = 1)

        val failure = runCatching {
            FolioEvidenceSelector.select(source, view, "unrelated request", maxRelevantHandles = 0)
        }.exceptionOrNull()

        assertTrue(failure is FolioEvidenceScanLimitException)
    }

    @Test
    fun protectedToolCallAndReceiptStayTogetherWhenEvidenceIsResolved() {
        val call = ChatMessage(
            role = AgentRole.ASSISTANT,
            toolCalls = listOf(ToolCall("call-1", "write_file", "{}")),
        )
        val receipt = ChatMessage(role = AgentRole.TOOL, content = "UNKNOWN", toolCallId = "call-1")
        val projection = projection("run-a", 4, listOf(call, receipt, ChatMessage(AgentRole.USER, "later")))
        val selectedHandles = projection.contextView.evidenceHandles.map { it.id }.toSet()

        val outbound = projection.materializeOutboundHistory(selectedHandles)

        assertEquals(listOf(call, receipt, ChatMessage(AgentRole.USER, "later")), outbound)
        assertTrue(projection.contextView.protectedEvidenceCount > 0)
    }

    private fun projection(runId: String, revision: Long, history: List<ChatMessage>) =
        DispatchContextProjection.build(
            sessionId = "session-a",
            runId = runId,
            historyRevision = revision,
            authoritativeHistory = history,
            taskText = "read evidence",
            activeTools = emptyList(),
            hotMessageLimit = 0,
            pageSize = 1,
        )

    private fun tool(name: String, description: String) = ToolDefinition(
        name = name,
        description = description,
        parametersSchema = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject())
        },
    )
}

private class TrackingFolioSource(
    override val sessionId: String,
    override val runId: String,
    private val messages: List<ChatMessage>,
) : FolioHistorySource {
    override val historyGeneration: String = "generation-1"
    override val messageCount: Int get() = messages.size
    var maxObservedReadRange: Int = 0

    override fun digestRange(startIndex: Int, endExclusive: Int): String? {
        if (startIndex < 0 || endExclusive > messages.size || startIndex >= endExclusive) return null
        return FolioMessageDigest.digest(messages.subList(startIndex, endExclusive))
    }

    override fun readRange(startIndex: Int, endExclusive: Int): List<ChatMessage>? {
        if (startIndex < 0 || endExclusive > messages.size || startIndex > endExclusive) return null
        maxObservedReadRange = maxOf(maxObservedReadRange, endExclusive - startIndex)
        return messages.subList(startIndex, endExclusive).toList()
    }
}
