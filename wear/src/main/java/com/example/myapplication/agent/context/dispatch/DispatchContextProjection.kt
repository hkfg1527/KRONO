package com.example.myapplication.agent.context.dispatch

import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.SubAgentPolicy
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.ToolTurnReceipts
import com.example.myapplication.agent.context.FolioContextView
import com.example.myapplication.agent.context.FolioEvidenceHandle
import com.example.myapplication.agent.context.FolioEvidencePage
import com.example.myapplication.agent.context.FolioEvidenceReader
import com.example.myapplication.agent.context.FolioHistorySource
import com.example.myapplication.agent.context.FolioMessageDigest
import com.example.myapplication.agent.context.ToolCandidate
import com.example.myapplication.agent.context.ToolSelection
import com.example.myapplication.agent.context.ToolSelector

/**
 * A request-scoped projection that can be consumed by a dispatcher after it snapshots its
 * authoritative in-memory conversation under the history lock. This class does not mutate or
 * persist that conversation and does not itself imply that the model request uses the projection.
 *
 * [candidateHotHistory] is only the bounded hot window. A caller that needs older evidence must
 * explicitly resolve its handles with [materializeOutboundHistory] before serializing a request.
 */
class DispatchContextProjection private constructor(
    val sessionId: String,
    val runId: String,
    val historyRevision: Long,
    val contextView: FolioContextView,
    val toolSelection: ToolSelection,
    private val source: FolioHistorySource,
) {
    /** Original definitions from the caller's already-authorized active tool set. */
    val outboundToolDefinitions: List<ToolDefinition>
        get() = toolSelection.tools.map { it.definition }

    /** System prompt plus the recent bounded window; this can omit handles listed by [contextView]. */
    val candidateHotHistory: List<ChatMessage>
        get() = contextView.systemMessages + contextView.hotWindow

    fun readEvidence(handle: FolioEvidenceHandle, offset: Int, limit: Int): Result<FolioEvidencePage> =
        FolioEvidenceReader(source).read(handle, offset, limit)

    /**
     * Selects bounded older evidence with a local lexical pass. Non-success tool receipts are
     * mandatory even when they do not match the current query; UNKNOWN/NOT_RUN/declined/error
     * state cannot disappear merely because it fell outside the hot window. The selector never
     * calls a model, opens a tool, or changes the active permission set.
     */
    fun selectEvidenceHandleIds(taskText: String, maxRelevantHandles: Int = DEFAULT_RELEVANT_HANDLES): Set<String> {
        return FolioEvidenceSelector.select(source, contextView, taskText, maxRelevantHandles)
    }

    /**
     * Materializes the hot window plus the explicitly selected older evidence segments in their
     * original order. Unknown, stale, cross-session, and cross-run handles fail closed.
     */
    fun materializeOutboundHistory(selectedEvidenceHandleIds: Set<String>): List<ChatMessage> {
        val handlesById = contextView.evidenceHandles.associateBy { it.id }
        require(selectedEvidenceHandleIds.all(handlesById::containsKey)) {
            "selected evidence handle is outside this projection"
        }

        val indexed = mutableListOf<Pair<Int, ChatMessage>>()
        contextView.systemMessages.forEachIndexed { index, message -> indexed += index to message }
        val hotStart = source.messageCount - contextView.hotWindow.size
        contextView.hotWindow.forEachIndexed { index, message -> indexed += (hotStart + index) to message }

        selectedEvidenceHandleIds.forEach { id ->
            val handle = checkNotNull(handlesById[id])
            var offset = 0
            while (offset < handle.endExclusive - handle.startIndex) {
                val page = readEvidence(handle, offset, MAX_EVIDENCE_PAGE_SIZE).getOrThrow()
                page.messages.forEachIndexed { index, message ->
                    indexed += (handle.startIndex + offset + index) to message
                }
                check(page.nextOffset > offset) { "evidence reader made no progress" }
                offset = page.nextOffset
            }
        }
        return indexed.sortedBy { it.first }.map { it.second }
    }

    companion object {
        /**
         * Builds an immutable snapshot adapter from the dispatcher's lock-protected history copy.
         * The revision must advance on every append, removal, restore, or compaction.
         * `activeTools` must already be filtered by runtime enablement, model capability, and access
         * policy; ToolSelector can only reduce or return that exact set.
         */
        fun build(
            sessionId: String,
            runId: String,
            historyRevision: Long,
            authoritativeHistory: List<ChatMessage>,
            taskText: String,
            activeTools: List<ToolDefinition>,
            hotMessageLimit: Int = DEFAULT_HOT_MESSAGE_LIMIT,
            pageSize: Int = DEFAULT_PAGE_SIZE,
            toolTopK: Int = DEFAULT_TOOL_TOP_K,
        ): DispatchContextProjection {
            require(sessionId.isNotBlank()) { "session id must not be blank" }
            require(runId.isNotBlank()) { "run id must not be blank" }
            require(historyRevision >= 0) { "history revision must be non-negative" }
            val systemMessageCount = authoritativeHistory.takeWhile { it.role == AgentRole.SYSTEM }.size
            FolioEvidenceSelector.requireBoundedHistory(
                messageCount = authoritativeHistory.size,
                leadingSystemMessages = systemMessageCount,
                hotMessageLimit = hotMessageLimit,
            )
            require(activeTools.map { it.name }.distinct().size == activeTools.size) {
                "active tool names must be unique"
            }

            // Dispatcher already supplies a lock-protected list snapshot. ChatMessage and
            // ToolCall are immutable values, so a shallow list copy avoids duplicating image
            // payloads and tool arguments on constrained Wear devices.
            val snapshot = authoritativeHistory.toList()
            val source = SnapshotHistorySource(sessionId, runId, historyRevision, snapshot)
            val view = FolioContextView.build(source, hotMessageLimit, pageSize)
            val selection = ToolSelector.select(
                taskText = taskText,
                activeTools = activeTools.map(::candidateFor),
                topK = toolTopK,
            )
            return DispatchContextProjection(
                sessionId = sessionId,
                runId = runId,
                historyRevision = historyRevision,
                contextView = view,
                toolSelection = selection,
                source = source,
            )
        }

        private const val DEFAULT_HOT_MESSAGE_LIMIT = 64
        private const val DEFAULT_PAGE_SIZE = 32
        private const val DEFAULT_TOOL_TOP_K = 8
        private const val DEFAULT_RELEVANT_HANDLES = 2
        private const val MAX_EVIDENCE_PAGE_SIZE = 128

        /** Routing metadata is local and bounded, and only annotates the caller's active set. */
        private fun candidateFor(definition: ToolDefinition): ToolCandidate =
            if (definition.name == SubAgentPolicy.TOOL_NAME) {
                ToolCandidate(
                    definition = definition,
                    aliases = listOf("委派", "交给子代理", "子代理", "delegate", "delegate task"),
                    examples = listOf("把这个任务委派给子代理", "delegate this task"),
                    priority = 2,
                )
            } else if (definition.name in setOf("fs.write", "fs_write")) {
                ToolCandidate(
                    definition = definition,
                    aliases = listOf("保存文件", "写入文件", "创建文件", "save file", "write file", "create file"),
                )
            } else {
                ToolCandidate(definition)
            }
    }
}

/** Streamed, fail-closed lexical selection for old evidence; no whole handle is materialized. */
internal object FolioEvidenceSelector {
    const val SCAN_PAGE_MESSAGES = 16
    const val MAX_SCAN_MESSAGES = 4_096
    const val MAX_SCAN_CHARS = 1_048_576
    const val MAX_SELECTED_EVIDENCE_MESSAGES = 512
    const val MAX_SELECTED_EVIDENCE_CHARS = 524_288
    private const val MAX_RELEVANT_HANDLES = 16
    private const val MAX_QUERY_CHARS = 512
    private const val MAX_CONTENT_CHARS = 4_096
    private const val MAX_NAME_CHARS = 256
    private const val MAX_TOOL_CALLS_PER_MESSAGE = 8
    private const val MAX_TOOL_NAME_CHARS = 128
    private const val MAX_TOOL_ARGUMENT_CHARS = 512

    fun requireBoundedHistory(messageCount: Int, leadingSystemMessages: Int, hotMessageLimit: Int) {
        require(messageCount >= 0 && leadingSystemMessages in 0..messageCount)
        require(hotMessageLimit in 0..512)
        val omittedHistory = (messageCount - leadingSystemMessages - hotMessageLimit).coerceAtLeast(0)
        if (omittedHistory > MAX_SCAN_MESSAGES) {
            throw FolioEvidenceScanLimitException("上下文历史超过安全扫描上限，未发送模型请求。")
        }
    }

    fun select(
        source: FolioHistorySource,
        view: FolioContextView,
        taskText: String,
        maxRelevantHandles: Int,
    ): Set<String> {
        require(maxRelevantHandles in 0..MAX_RELEVANT_HANDLES) { "evidence handle limit is out of range" }
        if (view.evidenceHandles.isEmpty()) return emptySet()
        val queryTerms = tokenize(taskText, MAX_QUERY_CHARS)
        val reader = FolioEvidenceReader(source)
        val mandatory = mutableListOf<ScoredHandle>()
        val relevant = mutableListOf<ScoredHandle>()
        var scannedMessages = 0
        var scannedChars = 0

        for (handle in view.evidenceHandles) {
            val matchedTerms = linkedSetOf<String>()
            var preserveHandle = false
            var handleOutputChars = 0L
            var offset = 0
            val handleSize = handle.endExclusive - handle.startIndex
            while (offset < handleSize) {
                val requested = minOf(SCAN_PAGE_MESSAGES, handleSize - offset)
                val page = reader.read(handle, offset, requested).getOrElse { throw it }
                check(page.messages.size == requested && page.nextOffset > offset) {
                    "authoritative evidence page was truncated or made no progress"
                }
                scannedMessages += page.messages.size
                if (scannedMessages > MAX_SCAN_MESSAGES) {
                    throw FolioEvidenceScanLimitException("上下文历史超过安全扫描上限，未发送模型请求。")
                }
                for (message in page.messages) {
                    handleOutputChars += messageOutputCharCount(message)
                    if (message.role == "tool" && (ToolTurnReceipts.isUnconfirmed(message) || message.toolError)) {
                        preserveHandle = true
                    }
                    if (queryTerms.isNotEmpty()) {
                        val terms = messageTerms(message)
                        scannedChars += messageSearchCharCount(message)
                        if (scannedChars > MAX_SCAN_CHARS) {
                            throw FolioEvidenceScanLimitException("上下文检索超过安全字符上限，未发送模型请求。")
                        }
                        matchedTerms += terms.intersect(queryTerms)
                    }
                }
                offset = page.nextOffset
            }
            if (preserveHandle) mandatory += ScoredHandle(handle, Int.MAX_VALUE, handleOutputChars)
            if (matchedTerms.isNotEmpty()) relevant += ScoredHandle(handle, matchedTerms.size, handleOutputChars)
        }

        val selected = linkedMapOf<String, ScoredHandle>()
        mandatory.forEach { selected[it.handle.id] = it }
        relevant.sortedWith(
            compareByDescending<ScoredHandle> { it.score }
                .thenByDescending { it.handle.endExclusive }
                .thenBy { it.handle.id }
        ).take(maxRelevantHandles).forEach { candidate ->
            if (candidate.handle.id !in selected) selected[candidate.handle.id] = candidate
        }
        val selectedMessages = selected.values.sumOf { it.handle.endExclusive - it.handle.startIndex }
        val selectedChars = selected.values.sumOf { it.outputChars }
        if (selectedMessages > MAX_SELECTED_EVIDENCE_MESSAGES || selectedChars > MAX_SELECTED_EVIDENCE_CHARS) {
            throw FolioEvidenceScanLimitException("必要证据超过单次请求上限，未发送模型请求。")
        }
        return selected.keys
    }

    private fun messageOutputCharCount(message: ChatMessage): Long =
        message.content.orEmpty().length.toLong() +
            message.name.orEmpty().length.toLong() +
            message.imageDataUrls.sumOf { it.length.toLong() } +
            message.toolCalls.orEmpty().sumOf { call ->
                call.name.length.toLong() + call.arguments.length.toLong()
            }

    private data class ScoredHandle(
        val handle: FolioEvidenceHandle,
        val score: Int,
        val outputChars: Long,
    )

    private fun messageTerms(message: ChatMessage): Set<String> = buildSet {
        addAll(tokenize(message.content.orEmpty(), MAX_CONTENT_CHARS))
        addAll(tokenize(message.name.orEmpty(), MAX_NAME_CHARS))
        message.toolCalls.orEmpty().take(MAX_TOOL_CALLS_PER_MESSAGE).forEach { call ->
            addAll(tokenize(call.name, MAX_TOOL_NAME_CHARS))
            addAll(tokenize(call.arguments, MAX_TOOL_ARGUMENT_CHARS))
        }
    }

    private fun messageSearchCharCount(message: ChatMessage): Int =
        message.content.orEmpty().length.coerceAtMost(MAX_CONTENT_CHARS) +
            message.name.orEmpty().length.coerceAtMost(MAX_NAME_CHARS) +
            message.toolCalls.orEmpty().take(MAX_TOOL_CALLS_PER_MESSAGE).sumOf { call ->
                call.name.length.coerceAtMost(MAX_TOOL_NAME_CHARS) +
                    call.arguments.length.coerceAtMost(MAX_TOOL_ARGUMENT_CHARS)
            }

    private fun tokenize(text: String, maxChars: Int): Set<String> {
        val normalized = text.take(maxChars).lowercase(java.util.Locale.ROOT)
        val terms = linkedSetOf<String>()
        ENGLISH_TERM.findAll(normalized).forEach { terms += it.value }
        CJK_SEQUENCE.findAll(normalized).forEach { match ->
            val chars = match.value
            chars.forEach { terms += it.toString() }
            chars.windowed(2).forEach { terms += it }
        }
        return terms
    }

    private val ENGLISH_TERM = Regex("[a-z0-9]+")
    private val CJK_SEQUENCE = Regex("[\\u3400-\\u9FFF]+")
}

class FolioEvidenceScanLimitException(message: String) : IllegalStateException(message)

private class SnapshotHistorySource(
    override val sessionId: String,
    override val runId: String,
    revision: Long,
    private val messages: List<ChatMessage>,
) : FolioHistorySource {
    override val historyGeneration: String = "dispatch-history-revision:$revision"
    override val messageCount: Int get() = messages.size

    override fun digestRange(startIndex: Int, endExclusive: Int): String? {
        if (startIndex < 0 || endExclusive > messages.size || startIndex >= endExclusive) return null
        return FolioMessageDigest.digest(messages.subList(startIndex, endExclusive))
    }

    override fun readRange(startIndex: Int, endExclusive: Int): List<ChatMessage>? {
        if (startIndex < 0 || endExclusive > messages.size || startIndex > endExclusive) return null
        return messages.subList(startIndex, endExclusive).toList()
    }
}
