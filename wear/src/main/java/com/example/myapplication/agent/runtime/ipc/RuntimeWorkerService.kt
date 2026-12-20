package com.example.myapplication.agent.runtime.ipc

import android.app.Service
import android.content.Intent
import android.database.ContentObserver
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.runtime.RuntimeHistoryPaging
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray

/** App-private Binder host. It runs as the app UID and never exposes a network listener. */
class RuntimeWorkerService : Service() {
    private data class Peer(val lease: IpcLease, val events: IRuntimeEvents,
        val registration: RuntimeListenerRegistration)
    private val gate = RuntimeIpcGate<RuntimeWorkerReply<Bundle>>(Process.myUid(), SystemClock::elapsedRealtime)
    private val peers = ConcurrentHashMap<String, Peer>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val guard = Any()
    // Binder has several dispatch threads. A separate short-lived serialization
    // lock caps concurrent transient snapshot memory without delaying stop/deny.
    private val snapshotSerialization = Any()
    // Disk-heavy history requests are admitted in order but run off the mutation
    // queue. Stop and deny still act even if a history page is slow.
    private val historyJobs = Semaphore(2)
    private val deferredStarts = RuntimeDeferredStarts(2)
    private val dependencies by lazy { RuntimeDependencies.from(this) }
    @Volatile private var engine: AgentRuntime? = null
    private var owner: RuntimeOwnerLock? = null
    private var idle: Job? = null
    private var starting = 0
    private data class Command(
        val uid: Int, val lease: IpcLease, val sequence: Long, val expiresAtMs: Long,
        val operation: String, val arguments: Bundle, val payload: ParcelFileDescriptor?,
    )
    private val commandQueue = Channel<Command>(16, onUndeliveredElement = { runCatching { it.payload?.close() } })
    private val modeObserver = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { revokeIfDisabledOnOwner() }
    }

    override fun onCreate() {
        super.onCreate()
        contentResolver.registerContentObserver(RuntimeSettingsProvider.modeChangesUri(this), false, modeObserver)
        scope.launch {
            for (command in commandQueue) {
                execute(command).deliverIn(scope, { deliver(command, it) }, ::scheduleIdle)
            }
        }
    }
    @Volatile private var stopping = false

    private fun kernel(): AgentRuntime? = synchronized(guard) {
        if (stopping || !dependencies.detachedWorkerAllowed()) return@synchronized null
        engine?.let { return@synchronized it }
        val acquired = RuntimeOwnerLock.acquire(filesDir) ?: return@synchronized null
        try {
            dependencies.newRuntime(hostForeground = false).also { runtime ->
                owner = acquired
                engine = runtime
                scope.launch {
                    runtime.state.collect { state ->
                        ArrayList(peers.values).forEach {
                            if (!gate.authorized(Process.myUid(), it.lease)) remove(it.lease)
                            else runCatching { it.events.onStateChanged(gate.generation) }
                                .onFailure { _ -> remove(it.lease) }
                        }
                        if (state.hasActiveTasks) synchronized(guard) { idle?.cancel(); idle = null }
                        else scheduleIdle()
                        delay(65)
                    }
                }
            }
        } catch (e: Exception) {
            acquired.close()
            throw e
        }
    }

    private val binder = object : IRuntimeWorker.Stub() {
        override fun connect(minVersion: Int, maxVersion: Int, events: IRuntimeEvents): Bundle {
            val uid = Binder.getCallingUid()
            if (uid != Process.myUid() || stopping) return Bundle()
            // A quiet task may not emit another frame before a lease expires.
            // Remove its callback on new handshake, not just on state changes.
            ArrayList(peers.values).forEach { if (!gate.authorized(uid, it.lease)) remove(it.lease) }
            val lease = gate.connect(uid, minVersion, maxVersion) ?: return Bundle()
            val runtime = try { kernel() } catch (_: Exception) { null }
            if (runtime == null) { gate.revoke(lease); return Bundle() }
            val death = IBinder.DeathRecipient { remove(lease) }
            val registration = RuntimeListenerRegistration(
                link = { events.asBinder().linkToDeath(death, 0) },
                unlink = { events.asBinder().unlinkToDeath(death, 0) },
            )
            peers[lease.token] = Peer(lease, events, registration)
            if (!registration.attach() || stopping || !gate.authorized(uid, lease)) {
                remove(lease)
                return Bundle()
            }
            scheduleIdle()
            return lease.bundle()
        }

        override fun renew(lease: Bundle): Bundle {
            val uid = Binder.getCallingUid()
            val handle = lease.lease()
            if (!gate.authorized(uid, handle) || stopping || engine?.state?.value?.hasActiveTasks != true ||
                !runCatching { dependencies.detachedWorkerAllowed() }.getOrDefault(false)) return Bundle()
            return gate.renew(uid, handle)?.bundle() ?: Bundle()
        }

        // Acts on observed owner configuration, not on a caller's expired capability.
        // This path cannot execute a task or override enabled local settings.
        override fun revokeIfDisabled() {
            if (Binder.getCallingUid() == Process.myUid()) revokeIfDisabledOnOwner()
        }

        override fun disconnect(lease: Bundle) {
            val handle = lease.lease()
            if (gate.authorized(Binder.getCallingUid(), handle)) remove(handle)
        }

        override fun snapshot(lease: Bundle): ParcelFileDescriptor? {
            val uid = Binder.getCallingUid()
            val handle = lease.lease()
            return synchronized(snapshotSerialization) {
                if (stopping || !gate.authorized(uid, handle)) return@synchronized null
                val present = engine?.state?.value ?: return@synchronized null
                try {
                    val preview = RuntimeWire.snapshot(present)
                    if (stopping || !gate.authorized(uid, handle)) null
                    else writeRuntimePayload(cacheDir, preview)
                } catch (_: Exception) { null }
            }
        }

        override fun request(lease: Bundle, sequence: Long, expiresAtMs: Long, operation: String,
            arguments: Bundle, payload: ParcelFileDescriptor?) {
            val uid = Binder.getCallingUid()
            val handle = lease.lease()
            if (!gate.authorized(uid, handle)) {
                payload?.close()
                // Only the authenticated app UID and registered callback can receive a status-only reply.
                if (uid == Process.myUid() && handle.generation == gate.generation) {
                    runCatching { peers[handle.token]?.events?.onCommandResult(handle.token, sequence, reconnect()) }
                }
                return
            }
            val deadline = expiresAtMs.coerceAtMost(SystemClock.elapsedRealtime() + 90_000L)
            if (!commandQueue.trySend(Command(uid, handle, sequence, deadline, operation, arguments, payload)).isSuccess) {
                payload?.close()
                runCatching {
                    peers[handle.token]?.events?.onCommandResult(handle.token, sequence,
                        Bundle().apply { putBoolean("queueBusy", true) })
                }
            }
        }
    }

    private fun deliver(command: Command, result: Bundle) {
        val statusOnly = result.getBoolean("retryConnection")
        if (!statusOnly && !gate.authorized(command.uid, command.lease)) return
        peers[command.lease.token]?.let { peer ->
            runCatching { peer.events.onCommandResult(command.lease.token, command.sequence, result) }
        }
    }

    private fun execute(command: Command): RuntimeWorkerReply<Bundle> {
        val (uid, handle, sequence, expiresAtMs, operation, arguments, payload) = command
        return try {
            val response = gate.request(uid, handle, sequence) {
                if (SystemClock.elapsedRealtime() >= expiresAtMs) {
                    return@request RuntimeWorkerReply.Immediate(timedOut())
                }
                check(!stopping && (operation in setOf("stop", "deny", "revoke") || dependencies.detachedWorkerAllowed())) { "Detached runtime disabled" }
                val runtime = checkNotNull(engine)
                if (SystemClock.elapsedRealtime() >= expiresAtMs) {
                    return@request RuntimeWorkerReply.Immediate(timedOut())
                }
                val id = arguments.getString("session").orEmpty()
                val requestId = arguments.getString("approval").orEmpty()
                if (operation in setOf("history_page", "history_search", "history_open")) {
                    if (payload != null) return@request RuntimeWorkerReply.Immediate(ok(false))
                    val mayContinue = {
                        !stopping && SystemClock.elapsedRealtime() < expiresAtMs &&
                            gate.authorized(uid, handle) &&
                            runCatching { dependencies.detachedWorkerAllowed() }.getOrDefault(false)
                    }
                    if (operation == "history_page" || operation == "history_search") {
                        val offset = arguments.getInt("offset", -1)
                        val query = if (operation == "history_search") arguments.getString("query")?.trim().orEmpty() else null
                        if (query != null && query.length !in 1..RuntimeHistoryPaging.MAX_QUERY_CHARS) {
                            return@request RuntimeWorkerReply.Immediate(ok(false))
                        }
                        if (!RuntimeHistoryPaging.validOffset(offset)) {
                            return@request RuntimeWorkerReply.Immediate(ok(false))
                        }
                        return@request runHistoryRequest(expiresAtMs, mayContinue) {
                            val page = if (query == null) runtime.historyPage(offset) else runtime.historySearch(query, offset)
                            page?.let {
                                ok(true).apply { putString("history", RuntimeHistoryWire.encode(page)) }
                            } ?: ok(false)
                        }
                    }
                    if (!mayContinue()) return@request RuntimeWorkerReply.Immediate(ok(false))
                    val selection = runtime.beginHistorySelection(id, mayContinue)
                        ?: return@request RuntimeWorkerReply.Immediate(ok(false))
                    return@request runHistoryRequest(expiresAtMs, mayContinue) { ok(selection()) }
                }
                if (operation == "compact") {
                    val deferred = synchronized(guard) {
                        if (stopping || !dependencies.detachedWorkerAllowed() ||
                            !gate.authorized(uid, handle) || SystemClock.elapsedRealtime() >= expiresAtMs
                        ) null else runtime.beginCompaction(id)?.also { it.start() }
                    } ?: return@request RuntimeWorkerReply.Immediate(ok(false))
                    return@request RuntimeWorkerReply.Pending {
                        val remaining = (expiresAtMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
                        try {
                            val completed = withTimeoutOrNull(remaining) { runtime.awaitCompaction(deferred) }
                            if (completed == null) timedOut() else ok(completed)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            ok(false)
                        }
                    }
                }
                if (operation == "start") {
                    val prompt = arguments.getString("prompt").orEmpty()
                    require(prompt.isNotBlank() && prompt.length <= 32_768)
                    return@request startAfterDecode(command, runtime, id, prompt)
                }
                val result = when (operation) {
                    "stop" -> synchronized(guard) {
                        deferredStarts.cancel(id)
                        runtime.stopTask(id)
                        ok(true)
                    }
                    "approve" -> ok(canDisplayApproval(runtime, id, requestId) &&
                        runtime.approveTask(id, requestId))
                    "remember" -> ok(canDisplayApproval(runtime, id, requestId) &&
                        runtime.approveTaskAndRemember(id, requestId))
                    "deny" -> ok(runtime.rejectTask(id, requestId))
                    "revoke" -> {
                        synchronized(guard) { stopping = true }
                        scope.launch { finishOwner(); stopSelf() }
                        ok(true)
                    }
                    "switch" -> ok(runtime.switchSession(id))
                    "new" -> if (runtime.state.value.historyReadOnly) ok(false) else {
                        val title = arguments.getString("title").orEmpty().take(128)
                        val created = runtime.createSession(title.ifBlank { "新对话" })
                        ok(true).apply { putString("created", created.id); putLong("createdAt", created.createdAt) }
                    }
                    "delete" -> if (runtime.state.value.historyReadOnly) ok(false) else {
                        synchronized(guard) {
                            deferredStarts.cancel(id)
                            runtime.deleteSession(id)
                            ok(true)
                        }
                    }
                    "prune" -> { runBlocking(Dispatchers.IO) {
                        runtime.pruneExpiredSessionsAsync(arguments.getLong("now"))
                    }; ok(true) }
                    else -> ok(false)
                }
                return@request RuntimeWorkerReply.Immediate(result)
            }
            when (response) {
                is IpcReply.Applied -> response.value
                is IpcReply.Repeated -> response.value
                IpcReply.Refused -> RuntimeWorkerReply.Immediate(reconnect())
            }
        } finally {
            payload?.let { runCatching { it.close() } }
        }
    }

    /** Decode outside the serial actor; sequence reservation occurred in gate.request. */
    private fun startAfterDecode(command: Command, runtime: AgentRuntime, id: String, prompt: String):
        RuntimeWorkerReply<Bundle> {
        val ticket = deferredStarts.reserve(id) ?: return RuntimeWorkerReply.Immediate(
            Bundle().apply { putBoolean("queueBusy", true) })
        val copy = try {
            command.payload?.dup()
        } catch (_: Exception) {
            deferredStarts.release(ticket)
            return RuntimeWorkerReply.Immediate(ok(false))
        }
        synchronized(guard) { starting++ }
        val result = scope.async {
            try {
                val images = copy?.let {
                    val json = JSONArray(readRuntimePayload(it, RuntimeWire.MAX_IMAGES).toString(Charsets.UTF_8))
                    require(json.length() <= 8)
                    List(json.length()) { index ->
                        json.getString(index).also { value ->
                            require(value.startsWith("data:image/") && value.contains(";base64,"))
                        }
                    }
                }.orEmpty()
                val started = synchronized(guard) {
                    deferredStarts.commit(ticket) {
                        if (stopping || engine !== runtime || SystemClock.elapsedRealtime() >= command.expiresAtMs ||
                            !gate.authorized(command.uid, command.lease) || runtime.state.value.historyReadOnly ||
                            !dependencies.detachedWorkerAllowed()) false
                        else {
                            // Preserve the existing worker service hold and authorization.
                            val kept = runCatching { startService(Intent(this@RuntimeWorkerService,
                                RuntimeWorkerService::class.java).setAction(HOLD)) }.getOrNull() != null
                            kept && runtime.startTask(id, prompt, images)
                        }
                    }
                }
                ok(started)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { ok(false) }
        }
        result.invokeOnCompletion {
            runCatching { copy?.close() }
            synchronized(guard) {
                deferredStarts.release(ticket)
                starting--
            }
            scheduleIdle()
        }
        return RuntimeWorkerReply.Pending { result.await() }
    }

    private fun runHistoryRequest(
        expiresAtMs: Long,
        authorized: () -> Boolean,
        work: suspend () -> Bundle,
    ): RuntimeWorkerReply<Bundle> {
        if (!historyJobs.tryAcquire()) return RuntimeWorkerReply.Immediate(
            Bundle().apply { putBoolean("queueBusy", true) })
        synchronized(guard) { starting++ }
        // Store the same deferred in the sequence receipt. A repeated Binder
        // sequence observes its existing result and never reopens a session.
        val result = scope.async {
            if (!authorized()) return@async reconnect()
            val remaining = (expiresAtMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
            try {
                val value = withTimeoutOrNull(remaining) { work() } ?: return@async timedOut()
                if (authorized()) value else reconnect()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ok(false)
            }
        }
        result.invokeOnCompletion {
            historyJobs.release()
            synchronized(guard) { starting-- }
            scheduleIdle()
        }
        return RuntimeWorkerReply.Pending { result.await() }
    }

    private fun canDisplayApproval(runtime: AgentRuntime, id: String, requestId: String): Boolean =
        runtime.state.value.tasks[id]?.pendingApproval?.let {
            it.requestId == requestId && RuntimeWire.approvalDetailsDisplayable(it)
        } == true

    private fun reconnect() = Bundle().apply { putBoolean("retryConnection", true) }

    private fun timedOut() = Bundle().apply { putBoolean("timedOut", true) }

    private fun ok(ok: Boolean) = Bundle().apply { putBoolean("ok", ok) }

    private fun remove(lease: IpcLease) {
        gate.revoke(lease)
        peers.remove(lease.token)?.registration?.close()
        scheduleIdle()
    }

    private fun scheduleIdle() = synchronized(guard) {
        if (stopping || engine?.hasPendingWork() == true || starting > 0) return@synchronized
        if (idle?.isActive == true) return@synchronized
        idle = scope.launch {
            delay(IDLE_MS)
            val safe = synchronized(guard) {
                if (engine?.hasPendingWork() == true || starting > 0) false
                else { stopping = true; true }
            }
            if (safe) {
                finishOwner()
                stopSelf()
            }
        }
    }

    override fun onBind(intent: Intent): IBinder = binder
    override fun onUnbind(intent: Intent): Boolean { scheduleIdle(); return false }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        scheduleIdle()
        return START_NOT_STICKY
    }

    private fun revokeIfDisabledOnOwner() {
        scope.launch {
            if (runCatching { dependencies.detachedWorkerAllowed() }.getOrDefault(false)) return@launch
            val elected = synchronized(guard) {
                if (stopping || engine == null) false else { stopping = true; true }
            }
            if (elected) {
                peers.values.forEach { gate.revoke(it.lease) }
                finishOwner()
                stopSelf()
            }
        }
    }

    private fun finishOwner() {
        val (runtime, lock) = synchronized(guard) {
            stopping = true
            (engine to owner).also { engine = null; owner = null }
        }
        if (lock == null) runtime?.shutdown() else lock.finishThenRelease { runtime?.shutdown() }
    }

    override fun onDestroy() {
        stopping = true
        contentResolver.unregisterContentObserver(modeObserver)
        commandQueue.cancel()
        scope.cancel()
        ArrayList(peers.values).forEach { remove(it.lease) }
        finishOwner()
        super.onDestroy()
    }

    companion object {
        private const val HOLD = "krono.action.RUNTIME_HOLD"
        private const val IDLE_MS = 35_000L
    }
}
