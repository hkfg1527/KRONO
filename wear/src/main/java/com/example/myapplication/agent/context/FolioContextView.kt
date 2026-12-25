package com.example.myapplication.agent.context

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** A scoped, content-addressed reference to a contiguous range in the authoritative history. */
data class FolioEvidenceHandle internal constructor(
    val id: String,
    val sessionId: String,
    val runId: String,
    val historyGeneration: String,
    val digest: String,
    internal val startIndex: Int,
    internal val endExclusive: Int,
)

data class FolioEvidencePage(
    val messages: List<ChatMessage>,
    val nextOffset: Int,
    val hasMore: Boolean,
)

class FolioEvidenceUnavailableException(message: String) : IllegalStateException(message)

/**
 * Adapter over the one authoritative history. Implementations should stream `digestRange`
 * from storage and load only the requested page in `readRange`.
 */
interface FolioHistorySource {
    val sessionId: String
    val runId: String
    /** Changes when a history shard is deleted, replaced, or restored from another generation. */
    val historyGeneration: String
    val messageCount: Int

    fun digestRange(startIndex: Int, endExclusive: Int): String?
    fun readRange(startIndex: Int, endExclusive: Int): List<ChatMessage>?
}

data class FolioContextView(
    val sessionId: String,
    val runId: String,
    val systemMessages: List<ChatMessage>,
    val hotWindow: List<ChatMessage>,
    val evidenceHandles: List<FolioEvidenceHandle>,
    val protectedEvidenceCount: Int,
) {
    companion object {
        fun build(source: FolioHistorySource, hotMessageLimit: Int, pageSize: Int = 32): FolioContextView =
            FolioContextViewBuilder.build(source, hotMessageLimit, pageSize)
    }
}

/**
 * Builds a bounded projection without replacing or copying the authoritative conversation.
 * Large omitted ranges stay addressable through scoped handles and bounded page reads.
 */
object FolioContextViewBuilder {
    fun build(
        source: FolioHistorySource,
        hotMessageLimit: Int,
        pageSize: Int = DEFAULT_PAGE_SIZE,
    ): FolioContextView {
        require(source.sessionId.isNotBlank() && source.runId.isNotBlank())
        require(source.historyGeneration.isNotBlank())
        require(source.messageCount >= 0)
        require(hotMessageLimit in 0..MAX_HOT_MESSAGE_LIMIT)
        require(pageSize in 1..MAX_PAGE_SIZE)

        val count = source.messageCount
        val generation = source.historyGeneration
        check(count >= 0) { "invalid authoritative history size" }
        var systemEnd = 0
        while (systemEnd < count && readExact(source, systemEnd, systemEnd + 1).single().role == AgentRole.SYSTEM) {
            systemEnd++
        }
        val system = readExact(source, 0, systemEnd)
        val dialogCount = count - systemEnd
        val initialTailStart = (count - minOf(dialogCount, hotMessageLimit)).coerceAtLeast(systemEnd)
        val tailStart = adjustTailStartToToolBoundary(source, initialTailStart, systemEnd, count)

        val hot = if (tailStart < count) readExact(source, tailStart, count) else emptyList()
        val handles = mutableListOf<FolioEvidenceHandle>()
        var cursor = systemEnd
        while (cursor < tailStart) {
            val candidate = minOf(tailStart, cursor + pageSize)
            val next = adjustEvidenceEndToToolBoundary(source, cursor, candidate, tailStart)
            handles.add(createHandle(source, cursor, next))
            cursor = next
        }
        val protectedCount = countProtectedToolGroups(source, systemEnd, tailStart)
        check(source.messageCount == count && source.historyGeneration == generation) {
            "authoritative history changed while building context view"
        }
        return FolioContextView(source.sessionId, source.runId, system, hot, handles, protectedCount)
    }

    private fun readExact(source: FolioHistorySource, start: Int, end: Int): List<ChatMessage> {
        if (start == end) return emptyList()
        val messages = source.readRange(start, end)
            ?: throw FolioEvidenceUnavailableException("authoritative history range unavailable")
        if (messages.size != end - start) throw FolioEvidenceUnavailableException("authoritative history range truncated")
        return messages
    }

    private fun adjustTailStartToToolBoundary(
        source: FolioHistorySource,
        start: Int,
        dialogStart: Int,
        count: Int,
    ): Int {
        if (start >= count) return count
        val first = readExact(source, start, start + 1).single()
        if (first.role != AgentRole.TOOL) return start
        val callId = first.toolCallId ?: return skipLeadingTools(source, start, count)
        var end = start + 1
        while (end < count && readExact(source, end, end + 1).single().role == AgentRole.TOOL) {
            if (end - start >= MAX_TOOL_GROUP_MESSAGES) {
                throw FolioEvidenceUnavailableException("tool evidence group exceeds safe bound")
            }
            end++
        }
        var scanEnd = start
        while (scanEnd > dialogStart) {
            val scanStart = maxOf(dialogStart, scanEnd - SCAN_CHUNK)
            val page = readExact(source, scanStart, scanEnd)
            val initiator = page.indexOfLast { message ->
                message.role == AgentRole.ASSISTANT && message.toolCalls.orEmpty().any { it.id == callId }
            }
            if (initiator >= 0) return end
            scanEnd = scanStart
        }
        return skipLeadingTools(source, start, count)
    }

    private fun adjustEvidenceEndToToolBoundary(
        source: FolioHistorySource,
        chunkStart: Int,
        candidateEnd: Int,
        rangeEnd: Int,
    ): Int {
        if (candidateEnd >= rangeEnd) return rangeEnd
        val nextMessage = readExact(source, candidateEnd, candidateEnd + 1).single()
        if (nextMessage.role != AgentRole.TOOL || nextMessage.toolCallId == null) return candidateEnd
        var scanEnd = candidateEnd
        while (scanEnd > chunkStart) {
            val scanStart = maxOf(chunkStart, scanEnd - SCAN_CHUNK)
            val page = readExact(source, scanStart, scanEnd)
            val initiator = page.indexOfLast { message ->
                message.role == AgentRole.ASSISTANT && message.toolCalls.orEmpty().any { it.id == nextMessage.toolCallId }
            }
            if (initiator >= 0) {
                var end = candidateEnd + 1
                while (end < rangeEnd && readExact(source, end, end + 1).single().role == AgentRole.TOOL) {
                    if (end - chunkStart >= MAX_TOOL_GROUP_MESSAGES) {
                        throw FolioEvidenceUnavailableException("tool evidence group exceeds safe bound")
                    }
                    end++
                }
                return end
            }
            scanEnd = scanStart
        }
        return candidateEnd
    }

    private fun skipLeadingTools(source: FolioHistorySource, start: Int, count: Int): Int {
        var cursor = start
        while (cursor < count && readExact(source, cursor, cursor + 1).single().role == AgentRole.TOOL) cursor++
        return cursor
    }

    private fun createHandle(source: FolioHistorySource, start: Int, end: Int): FolioEvidenceHandle {
        require(start >= 0 && end > start && end <= source.messageCount)
        val digest = source.digestRange(start, end)
            ?: throw FolioEvidenceUnavailableException("evidence digest unavailable")
        require(digest.matches(DIGEST)) { "evidence digest is invalid" }
        val material = "folio-v1\u0000${source.sessionId}\u0000${source.runId}\u0000${source.historyGeneration}\u0000$start\u0000$end\u0000$digest"
        val id = sha256(material).take(32)
        return FolioEvidenceHandle(id, source.sessionId, source.runId, source.historyGeneration, digest, start, end)
    }

    private fun countProtectedToolGroups(source: FolioHistorySource, systemEnd: Int, hotStart: Int): Int {
        if (hotStart <= systemEnd) return 0
        var count = 0
        var pending = emptySet<String>()
        var cursor = systemEnd
        while (cursor < hotStart) {
            val end = minOf(hotStart, cursor + SCAN_CHUNK)
            val page = readExact(source, cursor, end)
            for (message in page) {
                if (message.role == AgentRole.ASSISTANT && !message.toolCalls.isNullOrEmpty()) {
                    pending = message.toolCalls.map { it.id }.toSet()
                    count++
                } else if (message.role == AgentRole.TOOL) {
                    val toolCallId = message.toolCallId
                    if (toolCallId != null && toolCallId in pending) {
                        if (pending.size == 1) pending = emptySet() else pending = pending - toolCallId
                    }
                }
            }
            cursor = end
        }
        return count
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private val DIGEST = Regex("[a-fA-F0-9]{64}")
    private const val DEFAULT_PAGE_SIZE = 32
    private const val MAX_PAGE_SIZE = 128
    private const val MAX_HOT_MESSAGE_LIMIT = 512
    private const val MAX_TOOL_GROUP_MESSAGES = 256
    private const val SCAN_CHUNK = 32
}

/** Resolves handles only inside their original session/run scope, and rejects changed history. */
class FolioEvidenceReader(
    private val source: FolioHistorySource,
    private val maxPageSize: Int = 128,
) {
    init { require(maxPageSize in 1..128) }

    fun read(handle: FolioEvidenceHandle, offset: Int, limit: Int): Result<FolioEvidencePage> = runCatching {
        require(offset >= 0) { "offset must be non-negative" }
        require(limit in 1..maxPageSize) { "page limit out of range" }
        require(handle.sessionId == source.sessionId && handle.runId == source.runId &&
            handle.historyGeneration == source.historyGeneration) { "evidence handle scope mismatch or expired" }
        require(handle.startIndex >= 0 && handle.endExclusive > handle.startIndex && handle.endExclusive <= source.messageCount) {
            "evidence handle expired or deleted"
        }
        require(handle.digest.matches(Regex("[a-fA-F0-9]{64}"))) { "invalid evidence digest" }
        val expectedId = MessageDigest.getInstance("SHA-256")
            .digest("folio-v1\u0000${handle.sessionId}\u0000${handle.runId}\u0000${handle.historyGeneration}\u0000${handle.startIndex}\u0000${handle.endExclusive}\u0000${handle.digest}"
                .toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(32)
        require(handle.id == expectedId) { "invalid evidence handle" }
        require(source.digestRange(handle.startIndex, handle.endExclusive) == handle.digest) { "evidence changed" }
        val size = handle.endExclusive - handle.startIndex
        require(offset <= size) { "offset beyond evidence" }
        val start = handle.startIndex + offset
        val end = minOf(handle.endExclusive, start + limit)
        val page = source.readRange(start, end) ?: throw IllegalStateException("evidence unavailable")
        require(page.size == end - start) { "evidence page truncated" }
        FolioEvidencePage(page, end - handle.startIndex, end < handle.endExclusive)
    }
}

/** Canonical digest helper for adapters that read messages from a SessionStore shard. */
object FolioMessageDigest {
    fun digest(messages: List<ChatMessage>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(tag: String, value: String?) {
            val tagBytes = tag.toByteArray(StandardCharsets.UTF_8)
            digest.update(ByteBuffer.allocate(4).putInt(tagBytes.size).array())
            digest.update(tagBytes)
            digest.update(if (value == null) 0.toByte() else 1.toByte())
            val bytes = value.orEmpty().toByteArray(StandardCharsets.UTF_8)
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        add("message-count", messages.size.toString())
        messages.forEach { message ->
            add("message-start", "v1")
            add("role", message.role); add("content", message.content); add("tool-call-id", message.toolCallId)
            add("name", message.name); add("reasoning", message.reasoningContent); add("finish", message.finishReason)
            add("tool-error", if (message.toolError) "1" else "0")
            add("image-count", message.imageCount.toString())
            add("prompt-tokens", message.promptTokens.toString())
            add("completion-tokens", message.completionTokens.toString())
            add("tool-call-count", message.toolCalls.orEmpty().size.toString())
            message.toolCalls.orEmpty().forEach { call ->
                add("tool-call-start", "v1")
                add("tool-call-id", call.id); add("tool-name", call.name); add("tool-arguments", call.arguments)
            }
            add("image-url-count", message.imageDataUrls.size.toString())
            message.imageDataUrls.forEach { add("image-url", it) }
            add("message-end", "v1")
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
