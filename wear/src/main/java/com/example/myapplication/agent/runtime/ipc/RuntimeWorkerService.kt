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
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ApiProtocol
import com.example.myapplication.agent.ModelConfigCodec
import com.example.myapplication.agent.ProviderProfile
import com.example.myapplication.agent.ProviderProfileBook
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.broker.BrokerProfile
import com.example.myapplication.agent.broker.LocalModelReview
import com.example.myapplication.agent.broker.PROFILE_ID
import com.example.myapplication.agent.broker.ProfileModelTransport
import com.example.myapplication.agent.broker.ReviewRoute
import com.example.myapplication.agent.broker.TaskModelOptIn
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.runtime.RuntimeHistoryPaging
import com.example.myapplication.agent.runtime.ipc.receipt.IpcReceiptCodec
import com.example.myapplication.agent.runtime.ipc.receipt.IpcReceiptClaimOutcome
import com.example.myapplication.agent.runtime.ipc.receipt.IpcReceiptRecordOutcome
import com.example.myapplication.agent.runtime.ipc.receipt.IpcReceiptEnvelope
import com.example.myapplication.agent.runtime.ipc.receipt.PersistentIpcReceiptJournal
import com.example.myapplication.presentation.ui.settings.OwnerActionRunner
import java.util.Locale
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
    @Volatile private var ipcReceiptJournal: PersistentIpcReceiptJournal? = null
    private var owner: RuntimeOwnerLock? = null
    private var idle: Job? = null
    private var starting = 0
    private data class Command(
        val uid: Int, val lease: IpcLease, val sequence: Long, val requestId: String, val expiresAtMs: Long,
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
                execute(command).deliverIn(
                    scope,
                    { deliverTerminal(command, it) },
                    ::scheduleIdle,
                    { deliverTerminal(command, recoveryRequired("pending_await_unknown")) },
                )
            }
        }
    }
    @Volatile private var stopping = false

    private fun kernel(): AgentRuntime? = synchronized(guard) {
        if (stopping || !dependencies.detachedWorkerAllowed()) return@synchronized null
        engine?.let { return@synchronized it }
        val acquired = RuntimeOwnerLock.acquire(filesDir) ?: return@synchronized null
        try {
            // RuntimeOwnerLock is held before advancing the durable owner epoch.
            // A replacement process therefore receives a fresh journal and can
            // never replay a PENDING side effect from a dead owner.
            ipcReceiptJournal = dependencies.openIpcReceiptJournalForOwner()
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
            val journal = ipcReceiptJournal
            ipcReceiptJournal = null
            try {
                if (journal != null) dependencies.releaseIpcReceiptJournalForOwner(journal)
            } finally {
                acquired.close()
            }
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

        /** Read-only recovery for a timed-out request; it never enters commandQueue. */
        override fun queryReceipt(lease: Bundle, sequence: Long, requestId: String): Bundle {
            val uid = Binder.getCallingUid()
            val handle = lease.lease()
            if (!gate.authorized(uid, handle)) return recoveryRequired("unauthorized")
            if (!DURABLE_IDENTIFIER.matches(requestId) || sequence <= 0L) {
                return recoveryRequired("invalid_request_id")
            }
            val journal = ipcReceiptJournal ?: return recoveryRequired("journal_unavailable")
            val query = runCatching {
                journal.query(journal.ownerGeneration, sequence, requestId)
            }.getOrElse { return recoveryRequired("journal_error") }
                ?: return recoveryRequired("receipt_not_found")
            return when (query.outcome) {
                IpcReceiptClaimOutcome.PENDING -> Bundle().apply {
                    putBoolean("pending", true)
                    putString("requestId", requestId)
                }
                IpcReceiptClaimOutcome.TERMINAL -> query.receipt?.let { decodeReceipt(it.response) }
                    ?: recoveryRequired("terminal_receipt_missing")
                else -> recoveryRequired(query.outcome.name.lowercase())
            }
        }

        override fun request(lease: Bundle, sequence: Long, requestId: String, expiresAtMs: Long, operation: String,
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
            if (!DURABLE_IDENTIFIER.matches(requestId)) {
                payload?.close()
                runCatching { peers[handle.token]?.events?.onCommandResult(handle.token, sequence,
                    recoveryRequired("invalid_request_id")) }
                return
            }
            val deadline = expiresAtMs.coerceAtMost(SystemClock.elapsedRealtime() + 90_000L)
            val journal = ipcReceiptJournal
            if (journal == null) {
                payload?.close()
                runCatching { peers[handle.token]?.events?.onCommandResult(handle.token, sequence,
                    recoveryRequired("journal_unavailable")) }
                return
            }
            val claim = runCatching {
                journal.claim(journal.ownerGeneration, sequence, requestId)
            }.getOrNull()
            when (claim?.outcome) {
                IpcReceiptClaimOutcome.TERMINAL -> {
                    payload?.close()
                    val result = claim.receipt?.let { decodeReceipt(it.response) }
                        ?: recoveryRequired("terminal_receipt_missing")
                    runCatching { peers[handle.token]?.events?.onCommandResult(handle.token, sequence, result) }
                    return
                }
                IpcReceiptClaimOutcome.CLAIMED -> Unit
                else -> {
                    payload?.close()
                    runCatching { peers[handle.token]?.events?.onCommandResult(handle.token, sequence,
                        recoveryRequired(claim?.outcome?.name?.lowercase() ?: "journal_error")) }
                    return
                }
            }
            val command = Command(uid, handle, sequence, requestId, deadline, operation, arguments, payload)
            if (!commandQueue.trySend(command).isSuccess) {
                payload?.close()
                deliverTerminal(command, Bundle().apply { putBoolean("queueBusy", true) })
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

    /** Persist the bounded terminal projection before exposing the callback. */
    private fun deliverTerminal(command: Command, result: Bundle) {
        val journal = ipcReceiptJournal
        val projected = if (journal == null) recoveryRequired("journal_unavailable") else {
            val bytes = runCatching { encodeReceipt(command, result) }.getOrNull()
            if (bytes == null) recoveryRequired("receipt_projection_failed") else {
                val recorded = runCatching {
                    journal.recordTerminal(
                        journal.ownerGeneration,
                        command.sequence,
                        command.requestId,
                        receiptCode(result),
                        bytes,
                    )
                }.getOrNull()
                if (recorded == IpcReceiptRecordOutcome.RECORDED ||
                    recorded == IpcReceiptRecordOutcome.ALREADY_RECORDED
                ) result else recoveryRequired("receipt_not_persisted")
            }
        }
        deliver(command, projected)
    }

    private fun encodeReceipt(command: Command, result: Bundle): ByteArray =
        IpcReceiptCodec.encode(
            IpcReceiptEnvelope(
                responseCode = receiptCode(result),
                requestId = command.requestId,
                ok = result.booleanOrNull("ok"),
                timedOut = result.booleanOrNull("timedOut"),
                queueBusy = result.booleanOrNull("queueBusy"),
                recoveryRequired = result.booleanOrNull("recoveryRequired"),
                retryConnection = result.booleanOrNull("retryConnection"),
                metadata = mapOf("operation" to command.operation.takeIf { DURABLE_IDENTIFIER.matches(it) }
                    .orEmpty().ifBlank { "unknown" }),
            ),
        )

    private fun decodeReceipt(bytes: ByteArray): Bundle = runCatching {
        val receipt = IpcReceiptCodec.decode(bytes)
        Bundle().apply {
            receipt.ok?.let { putBoolean("ok", it) }
            receipt.timedOut?.let { putBoolean("timedOut", it) }
            receipt.queueBusy?.let { putBoolean("queueBusy", it) }
            receipt.recoveryRequired?.let { putBoolean("recoveryRequired", it) }
            receipt.retryConnection?.let { putBoolean("retryConnection", it) }
            putString("receiptOutcome", receipt.responseCode)
            receipt.metadata["operation"]?.let { putString("operation", it) }
        }
    }.getOrElse { recoveryRequired("receipt_decode_failed") }

    private fun recoveryRequired(reason: String) = Bundle().apply {
        putBoolean("recoveryRequired", true)
        putString("recoveryReason", reason.take(64))
    }

    private fun Bundle.booleanOrNull(key: String): Boolean? =
        if (containsKey(key)) getBoolean(key) else null

    private fun receiptCode(result: Bundle): String = when {
        result.getBoolean("recoveryRequired") -> "recovery_required"
        result.getBoolean("retryConnection") -> "retry_connection"
        result.getBoolean("timedOut") -> "timed_out"
        result.getBoolean("queueBusy") -> "queue_busy"
        result.getBoolean("ok") -> "ok"
        else -> "not_ok"
    }

    private fun execute(command: Command): RuntimeWorkerReply<Bundle> {
        val (uid, handle, sequence, requestId, expiresAtMs, operation, arguments, payload) = command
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
                if (operation == "start_review") {
                    if (payload != null || FORBIDDEN_REVIEW_KEYS.any { arguments.containsKey(it) }) {
                        return@request RuntimeWorkerReply.Immediate(ok(false))
                    }
                    val reviewRequest = DetachedModelReviewRequest(
                        sessionId = id,
                        prompt = arguments.getString("prompt").orEmpty(),
                        firstProfileId = arguments.getString("firstProfileId").orEmpty(),
                        secondProfileId = arguments.getString("secondProfileId").orEmpty(),
                        synthesizerProfileId = arguments.getString("synthesizerProfileId"),
                        rounds = arguments.getInt("rounds", -1),
                        maxCalls = arguments.getInt("maxCalls", -1),
                        retries = arguments.getInt("retries", -1),
                        chinese = arguments.getBoolean("chinese", false),
                    )
                    if (!isValidDetachedModelReviewRequest(reviewRequest)) {
                        return@request RuntimeWorkerReply.Immediate(ok(false))
                    }
                    return@request startReviewAfterGate(command, runtime, reviewRequest)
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

    /** Resolve owner-pinned HTTPS profiles inside `:runtime`; credentials never cross Binder. */
    private fun startReviewAfterGate(
        command: Command,
        runtime: AgentRuntime,
        request: DetachedModelReviewRequest,
    ): RuntimeWorkerReply<Bundle> {
        val ticket = deferredStarts.reserve(request.sessionId) ?: return RuntimeWorkerReply.Immediate(
            Bundle().apply { putBoolean("queueBusy", true) },
        )
        synchronized(guard) { starting++ }
        val result = scope.async {
            try {
                if (stopping || !dependencies.detachedWorkerAllowed()) return@async ok(false)
                val preferences = dependencies.preferences
                val book = preferences.providerProfiles()
                val active = book.active()
                val optIn = buildDetachedModelReviewOptIn(
                    book = book,
                    activeRoute = active?.let { activeReviewRoute(preferences, it) },
                    callBudget = preferences.modelCallBudget,
                    requestRetries = preferences.requestRetries,
                    request = request,
                ) ?: return@async ok(false)
                val started = synchronized(guard) {
                    deferredStarts.commit(ticket) {
                        if (stopping || engine !== runtime || SystemClock.elapsedRealtime() >= command.expiresAtMs ||
                            !gate.authorized(command.uid, command.lease) || runtime.state.value.historyReadOnly ||
                            !dependencies.detachedWorkerAllowed()
                        ) false
                        else {
                            val kept = runCatching {
                                startService(
                                    Intent(this@RuntimeWorkerService, RuntimeWorkerService::class.java)
                                        .setAction(HOLD),
                                )
                            }.getOrNull() != null
                            kept && runtime.startTaskWithModels(request.sessionId, request.prompt, optIn)
                        }
                    }
                }
                ok(started)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ok(false)
            }
        }
        result.invokeOnCompletion {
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
        val (runtime, lock, journal) = synchronized(guard) {
            stopping = true
            Triple(engine, owner, ipcReceiptJournal).also {
                engine = null
                owner = null
                ipcReceiptJournal = null
            }
        }
        if (lock == null) {
            try {
                runtime?.shutdown()
            } finally {
                if (journal != null) dependencies.releaseIpcReceiptJournalForOwner(journal)
            }
        } else {
            lock.finishThenRelease {
                try {
                    runtime?.shutdown()
                } finally {
                    // Clear the process cache while the exclusive owner lock is
                    // still held, before another service instance can acquire it.
                    if (journal != null) dependencies.releaseIpcReceiptJournalForOwner(journal)
                }
            }
        }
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
        private val DURABLE_IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        private val FORBIDDEN_REVIEW_KEYS = setOf("apiKey", "apiKeys", "baseUrl", "route", "routes")
    }
}

internal data class DetachedModelReviewRequest(
    val sessionId: String,
    val prompt: String,
    val firstProfileId: String,
    val secondProfileId: String,
    val synthesizerProfileId: String?,
    val rounds: Int,
    val maxCalls: Int,
    val retries: Int,
    val chinese: Boolean,
)

internal fun isValidDetachedModelReviewRequest(request: DetachedModelReviewRequest): Boolean {
    if (request.sessionId.isBlank()) return false
    if (request.prompt.isBlank() || request.prompt.length > OwnerActionRunner.MODEL_PROMPT_MAX) return false
    if (!PROFILE_ID.matches(request.firstProfileId) || !PROFILE_ID.matches(request.secondProfileId)) return false
    if (request.firstProfileId == request.secondProfileId) return false
    if (request.synthesizerProfileId != null && !PROFILE_ID.matches(request.synthesizerProfileId)) return false
    if (request.rounds !in 1..3 || request.retries !in 0..3) return false
    val minCalls = request.rounds * 2 + if (request.synthesizerProfileId != null) 1 else 0
    return request.maxCalls in minCalls..28
}

/** Pure resolver used by `:runtime` so multi-model credentials and URLs never cross Binder. */
internal fun buildDetachedModelReviewOptIn(
    book: ProviderProfileBook,
    activeRoute: ReviewRoute?,
    callBudget: Int,
    requestRetries: Int,
    request: DetachedModelReviewRequest,
): TaskModelOptIn? {
    if (!isValidDetachedModelReviewRequest(request)) return null
    val minCalls = request.rounds * 2 + if (request.synthesizerProfileId != null) 1 else 0
    val expectedMaxCalls = minOf(callBudget, minCalls * (request.retries + 1))
    if (request.retries != requestRetries || callBudget < minCalls || request.maxCalls != expectedMaxCalls) {
        return null
    }
    val selectedIds = (listOf(request.firstProfileId, request.secondProfileId) +
        listOfNotNull(request.synthesizerProfileId)).distinct()
    val routes = linkedMapOf<String, ReviewRoute>()
    val labels = linkedMapOf<String, String>()
    for (id in selectedIds) {
        val profile = book.profiles.filter { it.id == id }.singleOrNull() ?: return null
        val route = resolveProfileReviewRoute(profile) ?: return null
        routes[id] = route
        labels[id] = profile.name.ifBlank { profile.id }
    }
    if (request.synthesizerProfileId != null) {
        val active = book.active() ?: return null
        if (active.id != request.synthesizerProfileId) return null
        if (activeRoute == null || routes[request.synthesizerProfileId] != activeRoute) return null
    }
    val review = runCatching {
        LocalModelReview(
            expected = routes,
            reviewers = listOf(request.firstProfileId, request.secondProfileId),
            synthesizer = request.synthesizerProfileId,
            labels = labels,
            rounds = request.rounds,
            maxCalls = request.maxCalls,
            retries = request.retries,
            chinese = request.chinese,
        )
    }.getOrNull() ?: return null
    return TaskModelOptIn(routes.keys, loopback = false, localReview = review, requireWorkspace = true)
}

private fun profileReviewKeys(profile: ProviderProfile): List<String> =
    (listOf(profile.apiKey) + profile.apiKeys).map(String::trim).filter(String::isNotBlank).distinct()

private fun resolveProfileReviewRoute(profile: ProviderProfile): ReviewRoute? = runCatching {
    val candidate = BrokerProfile(
        profile.id,
        profile.modelName,
        profile.baseUrl,
        profileReviewKeys(profile),
        profile.apiProtocol.trim().lowercase(Locale.ROOT),
    )
    ProfileModelTransport.reviewRoute(candidate)
}.getOrNull()

private fun activeReviewRoute(preferences: AgentPreferences, active: ProviderProfile): ReviewRoute? =
    runCatching {
        val key = preferences.apiKey.trim()
        require(key.isNotEmpty() && key in profileReviewKeys(active))
        val model = preferences.modelName
        val protocol = ModelConfigCodec.decode(preferences.modelConfigsJson).findById(model)?.protocol
            ?: ApiProtocol.OPENAI_CHAT
        ProfileModelTransport.reviewRoute(
            BrokerProfile(active.id, model, preferences.baseUrl, listOf(key),
                protocol.name.lowercase(Locale.ROOT)),
        )
    }.getOrNull()
