package com.example.myapplication.agent.broker

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ControlledModelChannelTest {
    @Test fun outOfScopeAndOutOfOrderRequestsAreNotForwarded() = runBlocking {
        val attempts = AtomicInteger()
        val port = WorkerModelPort { attempts.incrementAndGet(); BrokerReply(502, "{}") }
        assertEquals(401, port.request(1, "{}").status)
        withContext(port.scope) {
            assertEquals(409, port.request(2, "{}").status)
            assertEquals(502, port.request(1, "{}").status)
            assertEquals(409, port.request(1, "{}").status)
            assertEquals(502, port.request(2, "{}").status)
            port.close()
            assertEquals(401, port.request(3, "{}").status)
        }
        assertEquals(2, attempts.get())
    }

    @Test fun simultaneousDuplicateDoesNotDispatchAndCloseRejectsLateResult() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val port = WorkerModelPort {
            attempts.incrementAndGet()
            entered.complete(Unit)
            finish.await()
            BrokerReply(200, """{"demo":"late"}""")
        }
        withContext(port.scope) {
            val inFlight = async { port.request(1, "{}") }
            entered.await()
            assertEquals(409, port.request(1, "{}").status)
            port.close()
            finish.complete(Unit)
            val result = inFlight.await()
            assertEquals(401, result.status)
            assertFalse(result.json.contains("late"))
        }
        assertEquals(1, attempts.get())
    }

    @Test fun ownerConfirmationIsClaimedAtMostOnce() = runBlocking {
        val optIn = TaskModelOptIn(setOf("fixture"))
        val claims = List(16) { async(kotlinx.coroutines.Dispatchers.Default) { optIn.tryClaimForStart() } }
            .count { it.await() }
        assertEquals(1, claims)
    }

    @Test fun aControlledWorkerCannotBeCombinedWithALoopbackListener() {
        assertThrows(IllegalArgumentException::class.java) {
            TaskModelOptIn(setOf("fixture"), loopback = true, controlledWorker = ControlledModelWorker { _, _ -> })
        }
    }
}
