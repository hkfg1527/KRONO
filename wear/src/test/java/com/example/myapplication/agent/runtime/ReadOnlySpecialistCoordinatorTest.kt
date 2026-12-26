package com.example.myapplication.agent.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ReadOnlySpecialistCoordinatorTest {

    @Test
    fun rejectsNonAllowlistedAndWriteShellRootToolsBeforeLaunch() = runTest {
        val launched = AtomicBoolean(false)
        val coordinator = ReadOnlySpecialistCoordinator(
            readOnlyAllowlist = setOf("read_file", "web_search", "run_shell"),
            maxConcurrency = 2,
        )
        val budget = SharedTaskBudget(10)

        val result = coordinator.execute(
            tasks = listOf(
                SpecialistTask("unlisted", setOf("list_files")) {
                    launched.set(true)
                    "bad"
                },
                SpecialistTask("shell-even-if-listed", setOf("run_shell")) {
                    launched.set(true)
                    "bad"
                },
                SpecialistTask("root-tool", setOf("root_diagnose")) {
                    launched.set(true)
                    "bad"
                },
                SpecialistTask("allowed", setOf("read_file", "web_search")) {
                    "ok"
                },
            ),
            sharedBudget = budget,
        )

        assertFalse(launched.get())
        assertEquals(SpecialistMergePolicy.SINGLE_OWNER_MERGE, result.mergePolicy)
        assertEquals(
            listOf(
                SpecialistStatus.REJECTED_DISALLOWED_TOOL,
                SpecialistStatus.REJECTED_DISALLOWED_TOOL,
                SpecialistStatus.REJECTED_DISALLOWED_TOOL,
                SpecialistStatus.SUCCEEDED,
            ),
            result.outcomes.map { it.status },
        )
        assertEquals(listOf("list_files"), result.outcomes[0].rejectedTools)
        assertEquals(listOf("run_shell"), result.outcomes[1].rejectedTools)
        assertEquals(listOf("root_diagnose"), result.outcomes[2].rejectedTools)
        assertEquals("ok", result.outcomes[3].value)
        assertEquals(1, result.totalBudgetConsumed)
        assertEquals(9, result.remainingBudgetAfter)
        assertEquals(3, result.rejectedCount)
    }

    @Test
    fun enforcesMaxConcurrencyAndDeterministicInputOrdering() = runBlocking {
        val coordinator = ReadOnlySpecialistCoordinator(
            readOnlyAllowlist = setOf("read_file"),
            maxConcurrency = 2,
            defaultTimeoutMs = 2_000L,
        )
        val active = AtomicInteger(0)
        val observedPeak = AtomicInteger(0)
        val budget = SharedTaskBudget(10)

        val result = coordinator.execute(
            tasks = (0 until 5).map { idx ->
                SpecialistTask("spec-$idx", setOf("read_file"), budgetCost = 1) {
                    val cur = active.incrementAndGet()
                    observedPeak.updateAndGet { prev -> maxOf(prev, cur) }
                    try {
                        delay((5 - idx) * 20L)
                        "value-$idx"
                    } finally {
                        active.decrementAndGet()
                    }
                }
            },
            sharedBudget = budget,
        )

        assertTrue(observedPeak.get() <= 2)
        assertTrue(result.peakConcurrencyObserved <= 2)
        assertEquals((0 until 5).map { "spec-$it" }, result.outcomes.map { it.taskId })
        assertEquals((0 until 5).map { "value-$it" }, result.outcomes.map { it.value })
        assertEquals(5, result.succeededCount)
        assertEquals(5, result.remainingBudgetAfter)
    }

    @Test
    fun sharedBudgetNeverOvercommitsAcrossConcurrentBatches() = runBlocking {
        val coordinator = ReadOnlySpecialistCoordinator(
            readOnlyAllowlist = setOf("read_file"),
            maxConcurrency = 4,
            defaultTimeoutMs = 2_000L,
        )
        val budget = SharedTaskBudget(initialRemaining = 5)
        val executedCost = AtomicInteger(0)

        val batches = (0 until 4).map { batchIdx ->
            async(Dispatchers.Default) {
                coordinator.execute(
                    tasks = (0 until 3).map { taskIdx ->
                        SpecialistTask("b$batchIdx-t$taskIdx", setOf("read_file"), budgetCost = 1) {
                            delay(10L)
                            executedCost.addAndGet(1)
                            "done"
                        }
                    },
                    sharedBudget = budget,
                )
            }
        }.awaitAll()

        val totalSucceeded = batches.sumOf { it.succeededCount }
        val totalRejected = batches.sumOf { it.rejectedCount }
        assertEquals(5, executedCost.get())
        assertEquals(5, totalSucceeded)
        assertEquals(7, totalRejected)
        assertEquals(0, budget.remaining())
        assertEquals(5, budget.consumed())
    }

    @Test
    fun supervisedModeIsolatesFailuresAndTimeoutsWhilePreservingNullableSuccess() = runTest {
        val coordinator = ReadOnlySpecialistCoordinator(
            readOnlyAllowlist = setOf("read_file"),
            maxConcurrency = 3,
            defaultTimeoutMs = 500L,
            failFast = false,
        )
        val budget = SharedTaskBudget(10)

        val result = coordinator.execute<String?>(
            tasks = listOf(
                SpecialistTask("fails", setOf("read_file")) {
                    throw IllegalStateException("boom")
                },
                SpecialistTask("times-out", setOf("read_file"), timeoutMs = 50L) {
                    delay(1_000L)
                    "late"
                },
                SpecialistTask("returns-null", setOf("read_file")) {
                    null
                },
                SpecialistTask("succeeds", setOf("read_file")) {
                    "ok"
                },
            ),
            sharedBudget = budget,
        )

        assertEquals(SpecialistStatus.FAILED, result.outcomes[0].status)
        assertEquals("IllegalStateException", result.outcomes[0].errorCode)
        assertEquals(SpecialistStatus.TIMED_OUT, result.outcomes[1].status)
        assertEquals(SpecialistStatus.SUCCEEDED, result.outcomes[2].status)
        assertNull(result.outcomes[2].value)
        assertEquals(SpecialistStatus.SUCCEEDED, result.outcomes[3].status)
        assertEquals("ok", result.outcomes[3].value)
        assertEquals(2, result.succeededCount)
        assertEquals(1, result.failedCount)
        assertEquals(1, result.timedOutCount)
    }

    @Test
    fun failFastCancelsSiblingsWithoutClobberingFailingTaskOutcome() = runBlocking {
        val coordinator = ReadOnlySpecialistCoordinator(
            readOnlyAllowlist = setOf("read_file"),
            maxConcurrency = 3,
            defaultTimeoutMs = 5_000L,
            failFast = true,
        )
        val slowStarted = CompletableDeferred<Unit>()
        val slowCancelled = AtomicBoolean(false)

        val result = coordinator.execute(
            tasks = listOf(
                SpecialistTask("slow-sibling", setOf("read_file")) {
                    slowStarted.complete(Unit)
                    try {
                        delay(5_000L)
                        "never"
                    } catch (ce: CancellationException) {
                        slowCancelled.set(true)
                        throw ce
                    }
                },
                SpecialistTask("fast-fail", setOf("read_file")) {
                    slowStarted.await()
                    throw RuntimeException("abort")
                },
            ),
            sharedBudget = SharedTaskBudget(5),
        )

        assertTrue(slowCancelled.get())
        assertEquals(SpecialistStatus.CANCELLED, result.outcomes[0].status)
        assertEquals(SpecialistStatus.FAILED, result.outcomes[1].status)
        assertEquals("RuntimeException", result.outcomes[1].errorCode)
    }

    @Test
    fun parentCancellationPropagatesToActiveSpecialists() = runBlocking {
        val coordinator = ReadOnlySpecialistCoordinator(
            readOnlyAllowlist = setOf("read_file"),
            maxConcurrency = 2,
            defaultTimeoutMs = 10_000L,
            failFast = false,
        )
        val started = CompletableDeferred<Unit>()
        val childCancelled = AtomicBoolean(false)

        val job = launch(Dispatchers.Default) {
            coordinator.execute(
                tasks = listOf(
                    SpecialistTask("worker", setOf("read_file")) {
                        started.complete(Unit)
                        try {
                            delay(10_000L)
                            "done"
                        } catch (ce: CancellationException) {
                            childCancelled.set(true)
                            throw ce
                        }
                    },
                ),
                sharedBudget = SharedTaskBudget(3),
            )
        }

        started.await()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertTrue(childCancelled.get())
    }

    @Test
    fun duplicateTaskIdsAreRejectedBeforeLaunch() = runTest {
        val coordinator = ReadOnlySpecialistCoordinator(setOf("read_file"), maxConcurrency = 2)
        val budget = SharedTaskBudget(5)
        val result = coordinator.execute(
            tasks = listOf(
                SpecialistTask("dup", setOf("read_file")) { "first" },
                SpecialistTask("dup", setOf("read_file")) { "second" },
            ),
            sharedBudget = budget,
        )

        assertEquals(SpecialistStatus.SUCCEEDED, result.outcomes[0].status)
        assertEquals(SpecialistStatus.REJECTED_DUPLICATE_ID, result.outcomes[1].status)
        assertEquals(1, result.totalBudgetConsumed)
    }
}
