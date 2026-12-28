package com.example.myapplication.agent.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Merge ownership policy for read-only specialist fan-in results. */
enum class SpecialistMergePolicy {
    SINGLE_OWNER_MERGE,
}

/** Terminal classification for one specialist subtask. */
enum class SpecialistStatus {
    SUCCEEDED,
    FAILED,
    TIMED_OUT,
    CANCELLED,
    REJECTED_DISALLOWED_TOOL,
    REJECTED_BUDGET_EXHAUSTED,
    REJECTED_DUPLICATE_ID,
}

/** Atomic shared budget shared across all specialist subtasks in a run. */
class SharedTaskBudget(initialRemaining: Int) {
    private val remainingAtomic = AtomicInteger(initialRemaining)
    private val consumedAtomic = AtomicInteger(0)

    init {
        require(initialRemaining >= 0) { "initialRemaining must be non-negative" }
    }

    /** Atomically reserve [cost] units if available; never lets remaining drop below zero. */
    fun tryReserve(cost: Int): Boolean {
        if (cost <= 0) return false
        while (true) {
            val current = remainingAtomic.get()
            if (current < cost) return false
            if (remainingAtomic.compareAndSet(current, current - cost)) {
                consumedAtomic.addAndGet(cost)
                return true
            }
        }
    }

    fun remaining(): Int = remainingAtomic.get()
    fun consumed(): Int = consumedAtomic.get()
}

/** Read-only specialist subtask descriptor. */
data class SpecialistTask<T>(
    val taskId: String,
    val requestedTools: Set<String>,
    val budgetCost: Int = 1,
    val timeoutMs: Long? = null,
    val block: suspend () -> T,
) {
    init {
        require(taskId.isNotBlank()) { "taskId must not be blank" }
        require(budgetCost > 0) { "budgetCost must be positive" }
        require(timeoutMs == null || timeoutMs > 0L) { "timeoutMs must be positive when provided" }
    }
}

/** Outcome of one specialist subtask, returned in exact input task order. */
data class SpecialistOutcome<T>(
    val taskId: String,
    val index: Int,
    val status: SpecialistStatus,
    val value: T? = null,
    val errorCode: String? = null,
    val durationMs: Long = 0L,
    val budgetCharged: Int = 0,
    val rejectedTools: List<String> = emptyList(),
)

/** Deterministic ordered fan-in bundle owned by a single caller/owner. */
data class SpecialistBatchResult<T>(
    val outcomes: List<SpecialistOutcome<T>>,
    val mergePolicy: SpecialistMergePolicy = SpecialistMergePolicy.SINGLE_OWNER_MERGE,
    val singleOwnerId: String,
    val totalBudgetConsumed: Int,
    val remainingBudgetAfter: Int,
    val succeededCount: Int,
    val failedCount: Int,
    val timedOutCount: Int,
    val rejectedCount: Int,
    val cancelledCount: Int,
    val peakConcurrencyObserved: Int,
)

/**
 * Bounded concurrent coroutine fan-out/fan-in coordinator for read-only specialist subtasks (#71).
 *
 * Enforces explicit allowlist admission (always rejecting write, shell, and root tools before
 * launch), semaphore-bounded concurrency (`1..4`, aligned with `ResourceGovernor`), atomic
 * shared budget reservation, structured cancellation propagation, per-task timeout, and
 * deterministic input-order fan-in under [SpecialistMergePolicy.SINGLE_OWNER_MERGE].
 */
class ReadOnlySpecialistCoordinator(
    readOnlyAllowlist: Set<String>,
    val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
    val defaultTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val failFast: Boolean = false,
    private val singleOwnerId: String = "runtime-owner",
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val normalizedAllowlist: Set<String> = readOnlyAllowlist
        .mapNotNull { it.trim().lowercase(Locale.ROOT).takeIf(String::isNotEmpty) }
        .toSet()

    init {
        require(maxConcurrency in 1..MAX_ALLOWED_CONCURRENCY) {
            "maxConcurrency must be between 1 and $MAX_ALLOWED_CONCURRENCY"
        }
        require(defaultTimeoutMs > 0L) { "defaultTimeoutMs must be positive" }
        require(singleOwnerId.isNotBlank()) { "singleOwnerId must not be blank" }
    }

    /** Execute admitted read-only specialist tasks and return outcomes in exact input order. */
    suspend fun <T> execute(
        tasks: List<SpecialistTask<T>>,
        sharedBudget: SharedTaskBudget,
    ): SpecialistBatchResult<T> {
        if (tasks.isEmpty()) {
            return SpecialistBatchResult(
                outcomes = emptyList(),
                singleOwnerId = singleOwnerId,
                totalBudgetConsumed = 0,
                remainingBudgetAfter = sharedBudget.remaining(),
                succeededCount = 0,
                failedCount = 0,
                timedOutCount = 0,
                rejectedCount = 0,
                cancelledCount = 0,
                peakConcurrencyObserved = 0,
            )
        }

        val outcomes = arrayOfNulls<SpecialistOutcome<T>>(tasks.size)
        val admitted = ArrayList<Pair<Int, SpecialistTask<T>>>(tasks.size)
        val seenIds = HashSet<String>()
        var batchBudgetConsumed = 0

        for ((index, task) in tasks.withIndex()) {
            if (!seenIds.add(task.taskId)) {
                outcomes[index] = SpecialistOutcome(
                    taskId = task.taskId,
                    index = index,
                    status = SpecialistStatus.REJECTED_DUPLICATE_ID,
                    errorCode = "duplicate_task_id",
                )
                continue
            }
            val disallowed = findDisallowedTools(task.requestedTools)
            if (disallowed.isNotEmpty()) {
                outcomes[index] = SpecialistOutcome(
                    taskId = task.taskId,
                    index = index,
                    status = SpecialistStatus.REJECTED_DISALLOWED_TOOL,
                    errorCode = "disallowed_tool",
                    rejectedTools = disallowed,
                )
                continue
            }
            if (!sharedBudget.tryReserve(task.budgetCost)) {
                outcomes[index] = SpecialistOutcome(
                    taskId = task.taskId,
                    index = index,
                    status = SpecialistStatus.REJECTED_BUDGET_EXHAUSTED,
                    errorCode = "budget_exhausted",
                )
                continue
            }
            batchBudgetConsumed += task.budgetCost
            admitted += index to task
        }

        val semaphore = Semaphore(maxConcurrency)
        val activeCount = AtomicInteger(0)
        val peakConcurrency = AtomicInteger(0)

        if (admitted.isNotEmpty()) {
            if (failFast) {
                runFailFast(admitted, semaphore, activeCount, peakConcurrency, outcomes)
            } else {
                runSupervised(admitted, semaphore, activeCount, peakConcurrency, outcomes)
            }
        }

        val orderedOutcomes = outcomes.mapIndexed { idx, entry ->
            entry ?: error("missing specialist outcome at index $idx")
        }

        return SpecialistBatchResult(
            outcomes = orderedOutcomes,
            mergePolicy = SpecialistMergePolicy.SINGLE_OWNER_MERGE,
            singleOwnerId = singleOwnerId,
            totalBudgetConsumed = batchBudgetConsumed,
            remainingBudgetAfter = sharedBudget.remaining(),
            succeededCount = orderedOutcomes.count { it.status == SpecialistStatus.SUCCEEDED },
            failedCount = orderedOutcomes.count { it.status == SpecialistStatus.FAILED },
            timedOutCount = orderedOutcomes.count { it.status == SpecialistStatus.TIMED_OUT },
            rejectedCount = orderedOutcomes.count {
                it.status == SpecialistStatus.REJECTED_DISALLOWED_TOOL ||
                    it.status == SpecialistStatus.REJECTED_BUDGET_EXHAUSTED ||
                    it.status == SpecialistStatus.REJECTED_DUPLICATE_ID
            },
            cancelledCount = orderedOutcomes.count { it.status == SpecialistStatus.CANCELLED },
            peakConcurrencyObserved = peakConcurrency.get(),
        )
    }

    private suspend fun <T> runSupervised(
        admitted: List<Pair<Int, SpecialistTask<T>>>,
        semaphore: Semaphore,
        activeCount: AtomicInteger,
        peakConcurrency: AtomicInteger,
        outcomes: Array<SpecialistOutcome<T>?>,
    ) {
        val parentJob = currentCoroutineContext()[Job]
        supervisorScope {
            val jobs = admitted.map { (index, task) ->
                async {
                    runSingleTask(
                        index = index,
                        task = task,
                        semaphore = semaphore,
                        activeCount = activeCount,
                        peakConcurrency = peakConcurrency,
                        parentJob = parentJob,
                        onFailure = null,
                    )
                }
            }
            for ((pos, deferred) in jobs.withIndex()) {
                val index = admitted[pos].first
                outcomes[index] = deferred.await()
            }
        }
    }

    private suspend fun <T> runFailFast(
        admitted: List<Pair<Int, SpecialistTask<T>>>,
        semaphore: Semaphore,
        activeCount: AtomicInteger,
        peakConcurrency: AtomicInteger,
        outcomes: Array<SpecialistOutcome<T>?>,
    ) {
        val parentJob = currentCoroutineContext()[Job]
        val failFastTriggered = AtomicBoolean(false)
        val deferreds = arrayOfNulls<Deferred<SpecialistOutcome<T>>>(admitted.size)
        coroutineScope {
            val triggerCancelSiblings: (Int) -> Unit = { failedPos ->
                if (failFastTriggered.compareAndSet(false, true)) {
                    for (otherPos in deferreds.indices) {
                        if (otherPos != failedPos) {
                            deferreds[otherPos]?.cancel(CancellationException(FAIL_FAST_REASON))
                        }
                    }
                }
            }
            for ((pos, entry) in admitted.withIndex()) {
                val (index, task) = entry
                deferreds[pos] = async(start = CoroutineStart.LAZY) {
                    runSingleTask(
                        index = index,
                        task = task,
                        semaphore = semaphore,
                        activeCount = activeCount,
                        peakConcurrency = peakConcurrency,
                        parentJob = parentJob,
                        onFailure = { triggerCancelSiblings(pos) },
                    )
                }
            }
            for (deferred in deferreds) {
                deferred?.start()
            }
            for ((pos, entry) in admitted.withIndex()) {
                val (index, task) = entry
                val deferred = deferreds[pos] ?: error("missing specialist job at position $pos")
                outcomes[index] = try {
                    deferred.await()
                } catch (ce: CancellationException) {
                    if (failFastTriggered.get() && parentJob?.isCancelled != true) {
                        SpecialistOutcome(
                            taskId = task.taskId,
                            index = index,
                            status = SpecialistStatus.CANCELLED,
                            errorCode = FAIL_FAST_REASON,
                            budgetCharged = task.budgetCost,
                        )
                    } else {
                        throw ce
                    }
                }
            }
        }
    }

    private suspend fun <T> runSingleTask(
        index: Int,
        task: SpecialistTask<T>,
        semaphore: Semaphore,
        activeCount: AtomicInteger,
        peakConcurrency: AtomicInteger,
        parentJob: Job?,
        onFailure: (() -> Unit)?,
    ): SpecialistOutcome<T> {
        val startMs = clockMs()
        val effectiveTimeoutMs = task.timeoutMs?.let { minOf(it, defaultTimeoutMs) } ?: defaultTimeoutMs
        return try {
            semaphore.withPermit {
                val nowActive = activeCount.incrementAndGet()
                updatePeak(peakConcurrency, nowActive)
                try {
                    val result = withTimeout(effectiveTimeoutMs) {
                        task.block()
                    }
                    val elapsed = (clockMs() - startMs).coerceAtLeast(0L)
                    SpecialistOutcome(
                        taskId = task.taskId,
                        index = index,
                        status = SpecialistStatus.SUCCEEDED,
                        value = result,
                        durationMs = elapsed,
                        budgetCharged = task.budgetCost,
                    )
                } finally {
                    activeCount.decrementAndGet()
                }
            }
        } catch (_: TimeoutCancellationException) {
            onFailure?.invoke()
            SpecialistOutcome(
                taskId = task.taskId,
                index = index,
                status = SpecialistStatus.TIMED_OUT,
                errorCode = "timeout",
                durationMs = (clockMs() - startMs).coerceAtLeast(0L),
                budgetCharged = task.budgetCost,
            )
        } catch (ce: CancellationException) {
            if (!currentCoroutineContext().isActive || parentJob?.isCancelled == true) {
                throw ce
            }
            SpecialistOutcome(
                taskId = task.taskId,
                index = index,
                status = SpecialistStatus.CANCELLED,
                errorCode = ce.message ?: "cancelled",
                durationMs = (clockMs() - startMs).coerceAtLeast(0L),
                budgetCharged = task.budgetCost,
            )
        } catch (t: Throwable) {
            onFailure?.invoke()
            val errorCode = TraceReplayDiff.redactSecrets(
                t.javaClass.simpleName.ifBlank { "task_failed" },
                64,
            ).text
            SpecialistOutcome(
                taskId = task.taskId,
                index = index,
                status = SpecialistStatus.FAILED,
                errorCode = errorCode,
                durationMs = (clockMs() - startMs).coerceAtLeast(0L),
                budgetCharged = task.budgetCost,
            )
        }
    }

    private fun findDisallowedTools(requestedTools: Set<String>): List<String> =
        requestedTools
            .map { it.trim() }
            .filter { tool ->
                val lower = tool.lowercase(Locale.ROOT)
                lower.isEmpty() ||
                    lower !in normalizedAllowlist ||
                    TraceReplayDiff.isWriteOrDestructiveTool(lower)
            }
            .sorted()

    private fun updatePeak(peak: AtomicInteger, current: Int) {
        while (true) {
            val prev = peak.get()
            if (current <= prev) return
            if (peak.compareAndSet(prev, current)) return
        }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENCY = 3
        const val MAX_ALLOWED_CONCURRENCY = 4
        const val DEFAULT_TIMEOUT_MS = 10_000L
        private const val FAIL_FAST_REASON = "fail_fast_cancelled"
    }
}
