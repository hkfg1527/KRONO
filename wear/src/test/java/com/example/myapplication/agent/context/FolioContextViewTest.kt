package com.example.myapplication.agent.context

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FolioContextViewTest {
    @Test
    fun viewKeepsBoundedHotWindowAndReturnsStableScopedEvidenceHandles() {
        val history = listOf(
            ChatMessage(AgentRole.SYSTEM, "system"),
            ChatMessage(AgentRole.USER, "first user"),
            ChatMessage(AgentRole.ASSISTANT, "first answer"),
            ChatMessage(AgentRole.USER, "second user"),
            ChatMessage(AgentRole.ASSISTANT, "second answer"),
        )
        val source = InMemoryFolioSource("session-a", "run-a", history)

        val view = FolioContextView.build(source, hotMessageLimit = 2, pageSize = 2)

        assertEquals(history.take(1), view.systemMessages)
        assertEquals(history.takeLast(2), view.hotWindow)
        assertEquals(1, view.evidenceHandles.size)
        val handle = view.evidenceHandles.first()
        val reader = FolioEvidenceReader(source)
        val firstPage = reader.read(handle, offset = 0, limit = 1).getOrThrow()
        assertEquals(1, firstPage.messages.size)
        assertTrue(firstPage.hasMore)
        val secondPage = reader.read(handle, offset = firstPage.nextOffset, limit = 1).getOrThrow()
        assertEquals(history[2], secondPage.messages.single())
        assertFalse(secondPage.hasMore)
        assertEquals(handle, FolioContextView.build(source, hotMessageLimit = 2, pageSize = 2).evidenceHandles.first())
    }

    @Test
    fun handlesRejectCrossSessionCrossRunExpiredAndTamperedReferences() {
        val history = listOf(ChatMessage(AgentRole.USER, "protected evidence"))
        val owner = InMemoryFolioSource("session-a", "run-a", history)
        val handle = FolioContextView.build(owner, hotMessageLimit = 0).evidenceHandles.single()

        assertTrue(FolioEvidenceReader(InMemoryFolioSource("session-b", "run-a", history)).read(handle, 0, 1).isFailure)
        assertTrue(FolioEvidenceReader(InMemoryFolioSource("session-a", "run-b", history)).read(handle, 0, 1).isFailure)
        assertTrue(owner.expire(handle))
        assertTrue(FolioEvidenceReader(owner).read(handle, 0, 1).isFailure)
        assertTrue(FolioEvidenceReader(owner).read(handle.copy(digest = "tampered"), 0, 1).isFailure)
    }

    @Test
    fun readerRejectsChangedContentEvenWhenOriginalHandleStillHasValidScope() {
        val original = ChatMessage(role = AgentRole.USER, content = "before")
        val source = MutableFolioSource("session-a", "run-a", mutableListOf(original))
        val handle = FolioContextView.build(source, hotMessageLimit = 0).evidenceHandles.single()
        source.messages[0] = ChatMessage(role = AgentRole.USER, content = "after")

        assertTrue(FolioEvidenceReader(source).read(handle, 0, 1).isFailure)
    }

    @Test
    fun builderFailsClosedWhenAnAuthoritativeRangeOrDigestIsUnavailable() {
        val base = InMemoryFolioSource("session-a", "run-a", listOf(
            ChatMessage(role = AgentRole.USER, content = "evidence"),
        ))
        val unavailableRange = object : FolioHistorySource by base {
            override fun readRange(startIndex: Int, endExclusive: Int): List<ChatMessage>? = null
        }
        val unavailableDigest = object : FolioHistorySource by base {
            override fun digestRange(startIndex: Int, endExclusive: Int): String? = null
        }

        assertTrue(runCatching { FolioContextView.build(unavailableRange, hotMessageLimit = 0) }.isFailure)
        assertTrue(runCatching { FolioContextView.build(unavailableDigest, hotMessageLimit = 0) }.isFailure)
    }

    @Test
    fun canonicalDigestSeparatesMessageAndPayloadCollections() {
        val oneMessageWithText = FolioMessageDigest.digest(listOf(
            ChatMessage(role = AgentRole.USER, content = "a|tool|b"),
        ))
        val multipleMessages = FolioMessageDigest.digest(listOf(
            ChatMessage(role = AgentRole.USER, content = "a"),
            ChatMessage(role = AgentRole.TOOL, content = "b"),
        ))
        val toolCall = FolioMessageDigest.digest(listOf(
            ChatMessage(role = AgentRole.ASSISTANT, toolCalls = listOf(ToolCall("id", "tool", "{}"))),
        ))
        val imageMarker = FolioMessageDigest.digest(listOf(
            ChatMessage(role = AgentRole.ASSISTANT, content = "", imageCount = 1),
        ))
        assertFalse(oneMessageWithText == multipleMessages)
        assertFalse(toolCall == imageMarker)
    }

    @Test
    fun toolCallsAndReceiptsStayInOneEvidenceGroup() {
        val assistant = ChatMessage(
            role = AgentRole.ASSISTANT,
            content = "using a tool",
            toolCalls = listOf(ToolCall("call-1", "read", "{}")),
        )
        val receipt = ChatMessage(role = AgentRole.TOOL, content = "{status:unknown}", toolCallId = "call-1")
        val unrelated = ChatMessage(role = AgentRole.USER, content = "later")
        val source = InMemoryFolioSource("session-a", "run-a", listOf(assistant, receipt, unrelated))

        val view = FolioContextView.build(source, hotMessageLimit = 1, pageSize = 8)

        val page = FolioEvidenceReader(source).read(view.evidenceHandles.single(), 0, 8).getOrThrow()
        assertEquals(listOf(assistant, receipt), page.messages)
        assertTrue(view.protectedEvidenceCount >= 1)
    }

    @Test
    fun pageSizedHandlesExpandToKeepUnknownAndNotRunReceiptsWithTheirCallGroup() {
        val assistant = ChatMessage(
            role = AgentRole.ASSISTANT,
            toolCalls = listOf(ToolCall("unknown-call", "write", "{}"), ToolCall("not-run-call", "read", "{}")),
        )
        val unknown = ChatMessage(role = AgentRole.TOOL, content = "unknown", toolCallId = "unknown-call")
        val notRun = ChatMessage(role = AgentRole.TOOL, content = "not_run", toolCallId = "not-run-call")
        val later = ChatMessage(role = AgentRole.USER, content = "later")
        val source = InMemoryFolioSource("session-a", "run-a", listOf(assistant, unknown, notRun, later))

        val view = FolioContextView.build(source, hotMessageLimit = 0, pageSize = 1)

        assertEquals(2, view.evidenceHandles.size)
        val firstGroup = FolioEvidenceReader(source).read(view.evidenceHandles.first(), 0, 8).getOrThrow()
        assertEquals(listOf(assistant, unknown, notRun), firstGroup.messages)
        assertEquals(listOf("unknown-call", "not-run-call"),
            firstGroup.messages.drop(1).map { it.toolCallId })
        assertTrue(view.protectedEvidenceCount >= 1)
    }
}

private class InMemoryFolioSource(
    override val sessionId: String,
    override val runId: String,
    messages: List<ChatMessage>,
) : FolioHistorySource {
    private val messages = messages.toMutableList()
    private val expired = mutableSetOf<Pair<Int, Int>>()
    override val historyGeneration: String = "generation-1"
    override val messageCount: Int get() = messages.size

    override fun digestRange(startIndex: Int, endExclusive: Int): String? {
        if (startIndex < 0 || endExclusive > messages.size || startIndex >= endExclusive) return null
        if (startIndex to endExclusive in expired) return null
        return FolioMessageDigest.digest(messages.subList(startIndex, endExclusive))
    }

    override fun readRange(startIndex: Int, endExclusive: Int): List<ChatMessage>? {
        if (startIndex < 0 || endExclusive > messages.size || startIndex > endExclusive) return null
        if ((startIndex until endExclusive).any { index -> expired.any { index in it.first until it.second } }) return null
        return messages.subList(startIndex, endExclusive).toList()
    }

    fun expire(handle: FolioEvidenceHandle): Boolean = expired.add(handle.startIndex to handle.endExclusive)
}

private class MutableFolioSource(
    override val sessionId: String,
    override val runId: String,
    val messages: MutableList<ChatMessage>,
) : FolioHistorySource {
    override val historyGeneration: String = "generation-1"
    override val messageCount: Int get() = messages.size
    override fun digestRange(startIndex: Int, endExclusive: Int): String? =
        if (startIndex >= 0 && endExclusive <= messages.size && startIndex < endExclusive)
            FolioMessageDigest.digest(messages.subList(startIndex, endExclusive)) else null
    override fun readRange(startIndex: Int, endExclusive: Int): List<ChatMessage>? =
        if (startIndex >= 0 && endExclusive <= messages.size && startIndex <= endExclusive)
            messages.subList(startIndex, endExclusive).toList() else null
}
