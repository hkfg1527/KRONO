package com.example.myapplication.agent.runtime.ipc

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentDisplayPreferences
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.RuntimeResultUnknown
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * K-06 regression: interrupting the waiting thread after Binder dispatch must keep the
 * original (requestId, sequence) for receipt lookup, restore the interrupt flag, and
 * surface RuntimeResultUnknown so callers do not retry blindly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K06InterruptRecoveryTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun interruptAfterBinderDispatchPreservesIdentityRestoresFlagAndSupportsReceiptQuery() = runBlocking {
        val dispatched = CountDownLatch(1)
        val worker = SilentWorker(app, dispatched)
        val client = RuntimeWorkerClient(
            app = BindingContext(app, worker),
            display = { AgentDisplayPreferences() },
            prefs = AgentPreferences(app),
            tools = { emptyList() },
            clearMemory = {},
            memoryCount = { 0 },
            onConnected = {},
            onTaskAccepted = {},
        )
        try {
            withTimeout(3_000L) {
                while (!client.acceptsCalls) delay(20L)
            }

            val failureRef = AtomicReference<Throwable?>()
            val interruptedAfterCatch = AtomicBoolean(false)
            val caller = Thread {
                try {
                    client.startTask("session_default", "do not replay on interrupt")
                } catch (throwable: Throwable) {
                    failureRef.set(throwable)
                    interruptedAfterCatch.set(Thread.currentThread().isInterrupted)
                }
            }
            caller.start()
            assertTrue("request should be dispatched to worker", dispatched.await(3, TimeUnit.SECONDS))
            // Give the caller a moment to enter awaitRuntimeCommandReply, then interrupt.
            Thread.sleep(50L)
            caller.interrupt()
            caller.join(3_000L)

            val failure = failureRef.get()
            assertTrue("expected RuntimeResultUnknown, got $failure", failure is RuntimeResultUnknown)
            assertTrue("cause must preserve InterruptedException", failure?.cause is InterruptedException)
            assertTrue("thread interrupt flag must be restored", interruptedAfterCatch.get())
            assertEquals("command must be dispatched exactly once", 1, worker.requests.size)

            val sent = worker.requests.single()
            val unknown = failure as RuntimeResultUnknown
            assertEquals(sent.requestId, unknown.requestId)

            var receipt: Bundle? = null
            val queryThread = Thread {
                receipt = client.queryReceipt(checkNotNull(unknown.requestId))
            }
            queryThread.start()
            queryThread.join(3_000L)

            assertNotNull("queryReceipt must recover the retained identity", receipt)
            assertEquals(1, worker.queries.size)
            assertEquals(sent.sequence, worker.queries.single().sequence)
            assertEquals(sent.requestId, worker.queries.single().requestId)
            assertTrue(receipt!!.getBoolean("pending"))

            // Pending receipt must keep the identity retained for a later lookup.
            var secondReceipt: Bundle? = null
            val secondQueryThread = Thread {
                secondReceipt = client.queryReceipt(checkNotNull(unknown.requestId))
            }
            secondQueryThread.start()
            secondQueryThread.join(3_000L)
            assertNotNull(secondReceipt)
            assertEquals(2, worker.queries.size)
        } finally {
            client.revoke()
        }
    }

    private class BindingContext(base: Context, private val worker: IBinder) : ContextWrapper(base) {
        override fun bindService(
            service: Intent,
            flags: Int,
            executor: Executor,
            connection: ServiceConnection,
        ): Boolean {
            executor.execute {
                connection.onServiceConnected(
                    ComponentName(this, RuntimeWorkerService::class.java),
                    worker,
                )
            }
            return true
        }

        override fun unbindService(connection: ServiceConnection) = Unit
    }

    private data class Request(val sequence: Long, val requestId: String)
    private data class Query(val sequence: Long, val requestId: String)

    private class SilentWorker(
        private val app: Application,
        private val dispatched: CountDownLatch,
    ) : IRuntimeWorker.Stub() {
        private val lease = IpcLease(
            generation = "fake-generation",
            token = "fake-token",
            version = RuntimeIpcGate.VERSION,
            expiresAtMs = SystemClock.elapsedRealtime() + 600_000L,
        )
        val requests = mutableListOf<Request>()
        val queries = mutableListOf<Query>()

        override fun connect(minVersion: Int, maxVersion: Int, events: IRuntimeEvents): Bundle = lease.bundle()
        override fun renew(lease: Bundle): Bundle = this.lease.bundle()
        override fun revokeIfDisabled() = Unit
        override fun disconnect(lease: Bundle) = Unit

        override fun snapshot(lease: Bundle): ParcelFileDescriptor = writeRuntimePayload(
            app.cacheDir,
            RuntimeWire.snapshot(
                AgentRuntimeSnapshot(
                    sessions = listOf(ChatSession("session_default", "当前对话")),
                    activeSessionId = "session_default",
                    tasks = emptyMap(),
                ),
            ),
        )

        override fun queryReceipt(lease: Bundle, sequence: Long, requestId: String): Bundle {
            queries += Query(sequence, requestId)
            return Bundle().apply { putBoolean("pending", true) }
        }

        override fun request(
            lease: Bundle,
            sequence: Long,
            requestId: String,
            expiresAtMs: Long,
            operation: String,
            arguments: Bundle,
            payload: ParcelFileDescriptor?,
        ) {
            payload?.close()
            requests += Request(sequence, requestId)
            dispatched.countDown()
        }
    }
}
