package com.example.myapplication.agent.broker

import com.example.myapplication.agent.ModelCallBudget
import com.example.myapplication.agent.TaskBudget
import com.example.myapplication.agent.TaskBudgetCounter
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class SingleRemainingDispatchTest {
    private val profile = BrokerProfile("fixture", "fixture-model", "https://fixture.invalid", listOf("fixture-key"))
    private fun budget() = TaskBudget(TaskBudgetCounter(5), ModelCallBudget(1, 2), 30, { 0L })
    private fun body(n: Int) = """{"model":"fixture","messages":[{"role":"user","content":"request-$n"}]}"""

    @Test fun oneRemainingSlotIsNeverRefundedWhenACompetingRequestIsCancelled() = runBlocking {
        val firstTask = budget()
        val invocations = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val access = TaskModelAccess(listOf(profile), firstTask, retries = 0, transport = { _, _, _, _, receipt ->
            receipt.markDispatched()
            invocations.incrementAndGet()
            entered.complete(Unit)
            release.await()
            UpstreamResult(200, "fixture")
        })
        try {
            val replies = List(5) { n ->
                async(Dispatchers.Default) { gate.await(); access.respond(access.bearer, body(n)).status }
            }
            gate.complete(Unit)
            withTimeout(3_000) { entered.await() }
            access.close()
            release.complete(Unit)
            val statuses = withTimeout(3_000) { replies.awaitAll() }
            assertTrue(statuses.none { it == 200 })
            assertEquals(1, invocations.get())

            val followup: ModelUpstream = { _, _, _, _, receipt ->
                receipt.markDispatched()
                invocations.incrementAndGet()
                UpstreamResult(200, "fixture")
            }
            TaskModelAccess(listOf(profile), firstTask, retries = 0, transport = followup).use {
                assertEquals(429, it.respond(it.bearer, body(9)).status)
            }
            assertEquals(1, invocations.get())
            TaskModelAccess(listOf(profile), budget(), retries = 0, transport = followup).use {
                assertEquals(200, it.respond(it.bearer, body(9)).status)
            }
            assertEquals(2, invocations.get())
        } finally {
            release.complete(Unit)
            access.close()
        }
    }
}
