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
import com.example.myapplication.agent.runtime.RuntimeReplyTimeout
import com.example.myapplication.agent.runtime.RuntimeResultUnknown
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/**
 * A07 blocking behavior: a timed-out action may be completed from its durable
 * receipt, but the recovery path must use the original identity and must never
 * submit the action again. This uses a fake Binder boundary and a real client,
 * so a source-only caller guard cannot satisfy it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class A07TimeoutRecoveryCallerRedTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun timedOutActionQueriesOriginalIdentityOnceWithoutReplayingMutation() = runBlocking {
        val worker = FakeWorker(app, Bundle().apply {
            putBoolean("ok", true)
            putString("receiptOutcome", "ok")
            putString("operation", "start")
        }, timeoutBySilence = true)
        val context = BindingContext(app, worker)
        val client = RuntimeWorkerClient(
            app = context,
            display = { AgentDisplayPreferences() },
            prefs = AgentPreferences(app),
            tools = { emptyList() },
            clearMemory = {},
            memoryCount = { 0 },
            onConnected = {},
            onTaskAccepted = {},
        )
        try {
            awaitReady(client)
            val accepted = withContext(Dispatchers.IO) {
                client.startTask("session_default", "recover this")
            }
            assertTrue("a terminal durable ok receipt should recover a safe action", accepted)
            assertEquals("the mutation is submitted exactly once", 1, worker.requests.size)
            assertEquals("the timeout is queried exactly once", 1, worker.queries.size)
            val request = worker.requests.single()
            val query = worker.queries.single()
            assertEquals(request.sequence, query.sequence)
            assertEquals(request.requestId, query.requestId)
        } finally {
            client.revoke()
        }
    }

    @Test
    fun pendingReceiptStaysTimeoutAndStillDoesNotReplayMutation() = runBlocking {
        val worker = FakeWorker(app, Bundle().apply {
            putBoolean("pending", true)
            putString("requestId", "placeholder")
        })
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
            awaitReady(client)
            val failure = runCatching {
                withContext(Dispatchers.IO) { client.startTask("session_default", "still running") }
            }.exceptionOrNull()
            assertTrue("a pending receipt must not become a successful terminal result", failure is RuntimeReplyTimeout)
            assertEquals(1, worker.requests.size)
            assertEquals(1, worker.queries.size)
            assertEquals(worker.requests.single().sequence, worker.queries.single().sequence)
            assertEquals(worker.requests.single().requestId, worker.queries.single().requestId)
        } finally {
            client.revoke()
        }
    }

    @Test
    fun recoveryRequiredReplyRemainsUnknownAndDoesNotReplayMutation() = runBlocking {
        val worker = FakeWorker(
            app,
            receipt = Bundle().apply { putBoolean("recoveryRequired", true) },
            commandReply = Bundle().apply { putBoolean("recoveryRequired", true) },
        )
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
            awaitReady(client)
            val failure = runCatching {
                withContext(Dispatchers.IO) { client.startTask("session_default", "run once") }
            }.exceptionOrNull()
            assertTrue("a reply requiring receipt recovery must stay outcome-unknown", failure is RuntimeResultUnknown)
            assertEquals("the mutation is submitted exactly once", 1, worker.requests.size)
            assertEquals("the original request is queried exactly once", 1, worker.queries.size)
            assertEquals(worker.requests.single().sequence, worker.queries.single().sequence)
            assertEquals(worker.requests.single().requestId, worker.queries.single().requestId)
        } finally {
            client.revoke()
        }
    }

    @Test
    fun terminalReceiptWithoutRichPayloadIsQueriedButDoesNotFabricateResult() = runBlocking {
        val worker = FakeWorker(app, Bundle().apply {
            putBoolean("ok", true)
            putString("receiptOutcome", "ok")
            putString("operation", "new")
        })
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
            awaitReady(client)
            val failure = runCatching {
                withContext(Dispatchers.IO) { client.createSession("must not fabricate id") }
            }.exceptionOrNull()
            assertTrue("a status-only receipt cannot recreate the created session id", failure is RuntimeReplyTimeout)
            assertEquals(1, worker.requests.size)
            assertEquals(1, worker.queries.size)
            assertEquals(worker.requests.single().sequence, worker.queries.single().sequence)
            assertEquals(worker.requests.single().requestId, worker.queries.single().requestId)
        } finally {
            client.revoke()
        }
    }

    @Test
    fun disconnectAfterDispatchQueriesOriginalReceiptOnNewLinkWithoutReplaying() = runBlocking {
        for (terminal in listOf(true, false)) {
            val worker = FakeWorker(app, Bundle().apply {
                if (terminal) {
                    putBoolean("ok", true)
                    putString("receiptOutcome", "ok")
                    putString("operation", "start")
                } else putBoolean("pending", true)
            })
            val context = BindingContext(app, worker)
            worker.afterDispatch = { context.disconnect() }
            val client = RuntimeWorkerClient(context, { AgentDisplayPreferences() }, AgentPreferences(app),
                { emptyList() }, {}, { 0 }, {}, {})
            try {
                awaitReady(client)
                val result = runCatching {
                    withContext(Dispatchers.IO) { client.startTask("session_default", "run once") }
                }
                assertEquals("one dispatch even after reconnect", 1, worker.requests.size)
                assertEquals("read the durable receipt on reconnect", 1, worker.queries.size)
                assertEquals(worker.requests.single().sequence, worker.queries.single().sequence)
                assertEquals(worker.requests.single().requestId, worker.queries.single().requestId)
                if (terminal) assertTrue(result.getOrThrow())
                else assertTrue(result.exceptionOrNull() is RuntimeResultUnknown)
            } finally {
                client.revoke()
            }
        }
    }

    private suspend fun awaitReady(client: RuntimeWorkerClient) {
        withTimeout(3_000L) {
            while (!client.acceptsCalls) delay(20L)
        }
    }

    private class BindingContext(base: Context, private val worker: IBinder) : ContextWrapper(base) {
        private lateinit var active: ServiceConnection

        fun disconnect() = active.onServiceDisconnected(ComponentName(this, RuntimeWorkerService::class.java))

        override fun bindService(
            service: Intent,
            flags: Int,
            executor: Executor,
            connection: ServiceConnection,
        ): Boolean {
            executor.execute {
                active = connection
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

    private class FakeWorker(
        private val app: Application,
        private val receipt: Bundle,
        private val timeoutBySilence: Boolean = false,
        private val commandReply: Bundle? = null,
    ) : IRuntimeWorker.Stub() {
        private val lease = IpcLease(
            generation = "fake-generation",
            token = "fake-token",
            version = RuntimeIpcGate.VERSION,
            expiresAtMs = SystemClock.elapsedRealtime() + 600_000L,
        )
        private var events: IRuntimeEvents? = null
        val requests = mutableListOf<Request>()
        val queries = mutableListOf<Query>()
        var afterDispatch: (() -> Unit)? = null

        override fun connect(minVersion: Int, maxVersion: Int, events: IRuntimeEvents): Bundle {
            this.events = events
            return lease.bundle()
        }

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
            return Bundle(receipt)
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
            afterDispatch?.let { it(); return }
            if (!timeoutBySilence) {
                events?.onCommandResult(this.lease.token, sequence, Bundle(commandReply ?: Bundle().apply {
                    putBoolean("timedOut", true)
                }))
            }
        }
    }
}
