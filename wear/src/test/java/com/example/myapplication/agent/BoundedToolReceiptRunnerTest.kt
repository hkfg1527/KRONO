package com.example.myapplication.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BoundedToolReceiptRunnerTest {
    @Test fun timedOutBackendKeepsSlotAndCannotPublishItsLateAnswer() = runTest {
        val runner = BoundedToolReceiptRunner(backgroundScope, 1)
        val blocked = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val first = async {
            runner.await(100) {
                withContext(NonCancellable) { entered.complete(Unit); blocked.await(); "late" }
            }
        }
        entered.await()
        advanceTimeBy(101)
        assertNull(first.await())
        assertTrue(runCatching { runner.await(1_000) { error("slot already occupied") } }
            .exceptionOrNull() is ToolReceiptSlotsBusy)
        blocked.complete(Unit)
        runCurrent()
        assertEquals("fresh", runner.await(1_000) { "fresh" })
    }

    @Test fun ownerCancellationIsNotAReceiptAndRemainsBoundedUntilUnwind() = runTest {
        val runner = BoundedToolReceiptRunner(backgroundScope, 1)
        val blocked = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val first = async {
            runner.await(10_000) {
                withContext(NonCancellable) { entered.complete(Unit); blocked.await(); "late" }
            }
        }
        entered.await()
        first.cancelAndJoin()
        assertTrue(first.isCancelled)
        assertTrue(runCatching { runner.await(1_000) { error("must not start") } }
            .exceptionOrNull() is ToolReceiptSlotsBusy)
        blocked.complete(Unit)
        runCurrent()
        assertEquals("fresh", runner.await(1_000) { "fresh" })
    }
}
