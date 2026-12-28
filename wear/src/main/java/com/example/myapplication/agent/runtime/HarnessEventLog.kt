package com.example.myapplication.agent.runtime

/** Metadata-only milestones emitted by the controlled agent harness. */
enum class HarnessEventKind {
    TASK_STARTED,
    MODEL_TURN_STARTED,
    TOOL_REQUESTED,
    TOOL_RESULT_RECORDED,
    HANDOFF_STARTED,
    HANDOFF_COMPLETED,
    SNAPSHOT_SAVED,
    TASK_STOPPED,
    TASK_FAILED,
}

/** Structured reasons for a loop stopping. No model text or tool arguments are stored. */
enum class HarnessStopReason {
    COMPLETED,
    CANCELLED,
    APPROVAL_REQUIRED,
    BUDGET_EXHAUSTED,
    DUPLICATE_SPIN,
    ERROR,
    RECOVERY_REQUIRED,
}

/** A bounded classification of the tool receipt observed by the dispatcher. */
enum class HarnessToolOutcome {
    REPORTED_OK,
    FAILED,
    DECLINED,
    UNKNOWN,
    NOT_RUN,
}

data class HarnessEvent(
    val sequence: Long,
    val taskId: String,
    val kind: HarnessEventKind,
    val timestampMs: Long,
    val stopReason: HarnessStopReason? = null,
    val detailCode: String? = null,
    val toolOutcome: HarnessToolOutcome? = null,
    val invocationId: String? = null,
    val runId: String? = null,
    val ownerEpoch: Long? = null,
    val delegationId: String? = null,
    val parentInvocationId: String? = null,
)

data class HarnessEventPage(
    val events: List<HarnessEvent>,
    val nextCursor: Long,
    val hasMore: Boolean,
    val oldestSequence: Long?,
)

/**
 * Bounded in-memory event ledger for a single runtime owner.
 *
 * The ledger is deliberately metadata-only and exposes cursor reads so a console or
 * worker can resume from a known sequence without retaining prompts, arguments or output.
 */
class HarnessEventLog(
    rawMaxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val maxEntries = rawMaxEntries.coerceIn(MIN_MAX_ENTRIES, MAX_MAX_ENTRIES)
    private val lock = Any()
    private val events = ArrayDeque<HarnessEvent>()
    private var nextSequence = 1L

    fun append(
        taskId: String,
        kind: HarnessEventKind,
        stopReason: HarnessStopReason? = null,
        detailCode: String? = null,
        toolOutcome: HarnessToolOutcome? = null,
        invocationId: String? = null,
        runId: String? = null,
        ownerEpoch: Long? = null,
        delegationId: String? = null,
        parentInvocationId: String? = null,
    ): HarnessEvent {
        require(TASK_ID.matches(taskId)) { "taskId must be a bounded identifier" }
        require(detailCode == null || DETAIL_CODE.matches(detailCode)) {
            "detailCode must be a bounded identifier"
        }
        require(toolOutcome == null || kind == HarnessEventKind.TOOL_RESULT_RECORDED) {
            "toolOutcome is only valid for tool result events"
        }
        require(invocationId == null || INVOCATION_ID.matches(invocationId)) {
            "invocationId must be a bounded identifier"
        }
        require(runId == null || TASK_ID.matches(runId)) { "runId must be a bounded identifier" }
        require(ownerEpoch == null || ownerEpoch >= 0L) { "ownerEpoch must be non-negative" }
        require(delegationId == null || INVOCATION_ID.matches(delegationId)) {
            "delegationId must be a bounded identifier"
        }
        require(parentInvocationId == null || INVOCATION_ID.matches(parentInvocationId)) {
            "parentInvocationId must be a bounded identifier"
        }
        require((delegationId == null) == (parentInvocationId == null)) {
            "delegation identity must include both edge fields"
        }
        val event = synchronized(lock) {
            val created = HarnessEvent(
                sequence = nextSequence++,
                taskId = taskId,
                kind = kind,
                timestampMs = clockMs().coerceAtLeast(0L),
                stopReason = stopReason,
                detailCode = detailCode,
                toolOutcome = toolOutcome,
                invocationId = invocationId,
                runId = runId,
                ownerEpoch = ownerEpoch,
                delegationId = delegationId,
                parentInvocationId = parentInvocationId,
            )
            events.addLast(created)
            while (events.size > maxEntries) events.removeFirst()
            created
        }
        return event
    }

    /** Read events strictly after [afterSequence], returning a cursor for the last row. */
    fun read(afterSequence: Long = 0L, limit: Int = DEFAULT_PAGE_SIZE): HarnessEventPage {
        require(afterSequence >= 0L) { "afterSequence must be non-negative" }
        require(limit in 1..MAX_PAGE_SIZE) { "limit must be between 1 and $MAX_PAGE_SIZE" }
        synchronized(lock) {
            val matching = events.filter { it.sequence > afterSequence }
            val page = matching.take(limit)
            val nextCursor = page.lastOrNull()?.sequence ?: afterSequence
            return HarnessEventPage(
                events = page,
                nextCursor = nextCursor,
                hasMore = matching.size > page.size,
                oldestSequence = events.firstOrNull()?.sequence,
            )
        }
    }

    /** Capture a stable bounded snapshot and its resume cursor. */
    fun checkpoint(): HarnessEventPage = synchronized(lock) {
        HarnessEventPage(
            events = events.toList(),
            nextCursor = nextSequence - 1L,
            hasMore = false,
            oldestSequence = events.firstOrNull()?.sequence,
        )
    }

    fun size(): Int = synchronized(lock) { events.size }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 128
        const val MIN_MAX_ENTRIES = 8
        const val MAX_MAX_ENTRIES = 512
        const val DEFAULT_PAGE_SIZE = 32
        const val MAX_PAGE_SIZE = 128
        private val TASK_ID = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        private val DETAIL_CODE = Regex("^[A-Za-z0-9_.:-]{1,64}$")
        // DurableInvocationIdentity uses an `inv1_` prefix plus a full SHA-256
        // digest (69 characters). Keep the in-memory event boundary wide enough
        // to carry that stable identity without truncation or aliasing.
        private val INVOCATION_ID = Regex("^[A-Za-z0-9_.:-]{1,128}$")
    }
}
