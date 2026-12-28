package com.example.myapplication.agent.runtime.ipc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import com.example.myapplication.agent.AgentDisplayPreferences
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import com.example.myapplication.agent.ToolDefinition
import com.example.myapplication.agent.runtime.AgentRuntimeSnapshot
import com.example.myapplication.agent.runtime.RuntimeController
import com.example.myapplication.agent.runtime.RuntimeHistoryPage
import com.example.myapplication.agent.runtime.RuntimeHistoryPaging
import com.example.myapplication.agent.runtime.RuntimeAccessRevoked
import com.example.myapplication.agent.runtime.RuntimeReplyTimeout
import com.example.myapplication.agent.runtime.RuntimeResultUnknown
import com.example.myapplication.agent.runtime.RuntimeQueueBusy
import com.example.myapplication.agent.runtime.RuntimeNotSent
import com.example.myapplication.agent.runtime.freezeStreamingBlocks
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray

/** Same-UID client. Never falls back to another owner or replays a lost mutation. */
internal class RuntimeWorkerClient(
    private val app: Context,
    private val display: () -> AgentDisplayPreferences,
    private val prefs: AgentPreferences,
    private val tools: () -> List<ToolDefinition>,
    private val clearMemory: () -> Unit,
    private val memoryCount: () -> Int,
    private val onConnected: (Boolean) -> Unit,
    private val onTaskAccepted: () -> Unit,
) : RuntimeController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val historySelectionEpoch = AtomicLong()
    private val guard = Any()
    private val initial = ChatSession(id = "session_default", title = "当前对话")
    private val snapshots = MutableStateFlow(AgentRuntimeSnapshot(listOf(initial), initial.id, emptyMap()))
    override val state: StateFlow<AgentRuntimeSnapshot> = snapshots.asStateFlow()
    private val invalidations = Channel<Unit>(Channel.CONFLATED)
    private var pending: Connection? = null
    private var attached: Link? = null
    private var idle: Job? = null
    private var renewal: Job? = null
    private var renewalDeadline = 0L
    private var revoked = false
    private val phases = MutableStateFlow(RuntimeLinkPhase.OFFLINE)
    internal val linkPhase: StateFlow<RuntimeLinkPhase> = phases.asStateFlow()
    private var refresh: Job? = null
    /** Retain only the original identity, never the disconnected Binder or its replies. */
    private val unresolved = LinkedHashMap<String, RequestIdentity>()
    override val requiresAsyncCommands = true
    override val acceptsCalls: Boolean get() = synchronized(guard) {
        !revoked && attached?.binding?.hasSnapshot == true
    }

    private data class Link(val binding: Connection, val remote: IRuntimeWorker, @Volatile var lease: IpcLease,
        /** Stable prefix independent from Binder's reconnect-scoped sequence. */
        val requestId: String,
        val sequence: AtomicLong = AtomicLong(),
        val replies: ConcurrentHashMap<Long, CompletableFuture<Bundle>> = ConcurrentHashMap())

    private data class RequestIdentity(val sequence: Long, val requestId: String)

    /**
     * Durable IPC receipts intentionally carry only a bounded status envelope.
     * These operations can reconstruct their public result from that envelope;
     * session creation and history reads also carry payloads and must remain
     * UNKNOWN after a lost reply instead of fabricating an incomplete result.
     */
    private val receiptRecoveryOperations = setOf(
        "start", "start_review", "stop", "approve", "remember", "deny", "switch",
        "history_open", "delete", "compact", "prune",
    )

    private fun rememberUnresolved(request: RequestIdentity): Unit = synchronized(guard) {
        unresolved[request.requestId] = request
        // Evict the oldest entry so a new disconnect can always be queried.
        if (unresolved.size > 32) unresolved.remove(unresolved.keys.first())
    }

    private inner class Connection : ServiceConnection {
        val readiness = WorkerSnapshotReady()
        val hasSnapshot: Boolean get() = readiness.hasSnapshot
        var registered = false
        private val events = object : IRuntimeEvents.Stub() {
            override fun onCommandResult(token: String, sequence: Long, result: Bundle) {
                val link = synchronized(guard) {
                    attached?.takeIf { it.binding === this@Connection && it.lease.token == token }
                } ?: return
                link.replies[sequence]?.complete(result)
            }
            override fun onStateChanged(generation: String) {
                if (synchronized(guard) { attached?.let { it.binding === this@Connection && it.lease.generation == generation } } == true) {
                    invalidations.trySend(Unit)
                }
            }
        }
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val remote = IRuntimeWorker.Stub.asInterface(binder)
            val lease = runCatching {
                remote.connect(RuntimeIpcGate.VERSION, RuntimeIpcGate.VERSION, events).lease()
            }.getOrNull()?.takeIf { it.token.isNotEmpty() && it.version == RuntimeIpcGate.VERSION }
            val published = synchronized(guard) {
                if (pending !== this || lease == null || revoked) false else {
                    attached = Link(this, remote, lease, requestId = "link-${UUID.randomUUID()}")
                    true
                }
            }
            if (published) {
                invalidations.trySend(Unit)
            } else {
                lease?.let { runCatching { remote.disconnect(it.bundle()) } }
                drop(this, ownerDied = false)
            }
        }
        override fun onServiceDisconnected(name: ComponentName) = drop(this, ownerDied = true)
        override fun onBindingDied(name: ComponentName) = drop(this, ownerDied = true)
        override fun onNullBinding(name: ComponentName) = drop(this, ownerDied = false)
    }

    init {
        scope.launch {
            for (signal in invalidations) {
                val link = synchronized(guard) { attached } ?: continue
                val observedLease = link.lease
                val snapshot = runCatching {
                    val fd = link.remote.snapshot(observedLease.bundle()) ?: return@runCatching null
                    RuntimeWire.decode(readRuntimePayload(fd, RuntimeWire.MAX_SNAPSHOT))
                }.getOrNull()
                val matches = synchronized(guard) { !revoked && attached === link && link.lease == observedLease }
                if (!matches) continue
                if (snapshot == null) {
                    val hadTasks = synchronized(guard) {
                        link.binding.hasSnapshot && snapshots.value.hasActiveTasks
                    }
                    drop(link.binding, ownerDied = false)
                    if (hadTasks) refreshSnapshotOnly() // read only; no mutation replay
                    continue
                }
                synchronized(guard) {
                    if (!revoked && attached === link && link.lease == observedLease) {
                        snapshots.value = snapshot
                        if (!link.binding.hasSnapshot) {
                            phases.value = RuntimeLinkPhase.READY
                            onConnected(true)
                            link.binding.readiness.acceptSnapshot()
                        }
                    }
                }
                scheduleIdle()
                scheduleRenewal(link)
            }
        }
        refreshSnapshotOnly()
    }

    /** One-shot read-only refresh; duplicates coalesce and never replay an input. */
    internal fun refreshSnapshotOnly(): Unit = synchronized(guard) {
        if (revoked || refresh?.isActive == true) return@synchronized
        refresh = scope.launch {
            val alreadyReady = acceptsCalls
            val connection = ensureBinding()
            if (!connection.readiness.awaitSettlement(850))
                drop(connection, ownerDied = false, onlyBeforeSnapshot = true)
            else if (alreadyReady && acceptsCalls) invalidations.trySend(Unit)
        }
    }

    private fun ensureBinding(): Connection = synchronized(guard) {
        pending?.let { return@synchronized it }
        val connection = Connection()
        if (revoked) {
            connection.readiness.close()
            return@synchronized connection
        }
        pending = connection
        phases.value = RuntimeLinkPhase.CONNECTING
        connection.registered = runCatching {
            val dispatch = Executor { runnable -> scope.launch { runnable.run() }; Unit }
            app.bindService(Intent(app, RuntimeWorkerService::class.java), Context.BIND_AUTO_CREATE, dispatch, connection)
        }.getOrDefault(false)
        if (!connection.registered) {
            pending = null
            phases.value = RuntimeLinkPhase.OFFLINE
            connection.readiness.close()
        }
        connection
    }

    private fun scheduleIdle() = synchronized(guard) {
        if (snapshots.value.hasActiveTasks || attached?.replies?.isNotEmpty() == true) {
            idle?.cancel()
            idle = null
            return@synchronized
        }
        val connection = pending ?: return@synchronized
        idle?.cancel()
        idle = scope.launch {
            delay(22_000)
            drop(connection, ownerDied = false, onlyIfIdle = true)
        }
    }

    private fun scheduleRenewal(link: Link): Unit = synchronized(guard) {
        if (attached !== link || revoked) return@synchronized
        val lease = link.lease
        val waitMs = leaseRenewalDelay(snapshots.value.hasActiveTasks, lease.expiresAtMs, SystemClock.elapsedRealtime())
        if (waitMs == null) {
            renewal?.cancel()
            renewal = null
            renewalDeadline = 0L
            return@synchronized
        }
        if (renewalDeadline == lease.expiresAtMs && renewal?.isActive == true) return@synchronized
        renewal?.cancel()
        renewalDeadline = lease.expiresAtMs
        renewal = scope.launch {
            delay(waitMs)
            if (!synchronized(guard) {
                    attached === link && link.lease == lease && !revoked && snapshots.value.hasActiveTasks
                }) return@launch
            val renewed = if (clientLeaseExpired(lease, SystemClock.elapsedRealtime())) null
                else runCatching { link.remote.renew(lease.bundle()).lease() }.getOrNull()
                    ?.takeIf { matchingRenewal(lease, it, SystemClock.elapsedRealtime()) }
            val stillCurrent = synchronized(guard) {
                if (attached !== link || link.lease != lease || revoked) false
                else {
                    if (renewed != null) link.lease = renewed
                    renewal = null
                    renewalDeadline = 0L
                    true
                }
            }
            if (!stillCurrent) return@launch
            if (renewed == null) {
                drop(link.binding, ownerDied = false)
                if (snapshots.value.hasActiveTasks) refreshSnapshotOnly()
            } else {
                invalidations.trySend(Unit)
                scheduleRenewal(link)
            }
        }
    }

    private fun drop(connection: Connection, ownerDied: Boolean, revoked: Boolean = false,
        onlyIfIdle: Boolean = false, onlyBeforeSnapshot: Boolean = false) {
        val link = synchronized(guard) {
            if (pending !== connection || (onlyBeforeSnapshot && connection.hasSnapshot)) return
            if (onlyIfIdle && (snapshots.value.hasActiveTasks || attached?.replies?.isNotEmpty() == true)) return
            pending = null
            idle?.cancel()
            idle = null
            renewal?.cancel()
            renewal = null
            renewalDeadline = 0L
            val old = attached
            attached = null
            phases.value = if (this.revoked) RuntimeLinkPhase.REVOKED else RuntimeLinkPhase.OFFLINE
            onConnected(false)
            if (ownerDied || revoked) {
                val current = snapshots.value
                snapshots.value = current.copy(sessions = current.sessions.map {
                    if (it.taskStatus == TaskStatus.RUNNING || it.taskStatus == TaskStatus.WAITING_APPROVAL)
                        it.copy(taskStatus = TaskStatus.INTERRUPTED, conversationBlocks = it.conversationBlocks.freezeStreamingBlocks())
                    else it
                }, tasks = emptyMap())
            }
            old
        }
        // A pending transport reply stays unknown even when revoked: the
        // mutation may already have run before its authority was withdrawn.
        link?.replies?.values?.forEach { it.completeExceptionally(RuntimeResultUnknown()) }
        connection.readiness.close()
        if (!ownerDied) link?.let { runCatching { it.remote.disconnect(it.lease.bundle()) } }
        if (connection.registered) runCatching { app.unbindService(connection) }
        if (ownerDied) scope.launch {
            // One reconnect to read durable state; no polling and never resubmit any action.
            delay(220)
            refreshSnapshotOnly()
        }
    }

    fun revoke() {
        val link = synchronized(guard) {
            if (revoked) return
            revoked = true
            phases.value = RuntimeLinkPhase.REVOKED
            onConnected(false)
            attached
        }
        scope.launch {
            try {
                revokeRemote(link)
            } finally {
                invalidations.cancel()
                scope.coroutineContext[Job]?.cancel()
            }
        }
    }

    private fun revokeRemote(link: Link?) {
        if (link != null) {
            runCatching { link.remote.revokeIfDisabled() }
            drop(link.binding, ownerDied = false, revoked = true)
        } else {
            synchronized(guard) { pending }?.let { drop(it, ownerDied = false, revoked = true) }
            // Report to an existing worker without creating a new process. Its own
            // ContentObserver enforces the same revocation even when binding fails.
            val done = CountDownLatch(1)
            val control = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    runCatching { IRuntimeWorker.Stub.asInterface(binder).revokeIfDisabled() }
                    done.countDown()
                }
                override fun onServiceDisconnected(name: ComponentName) { done.countDown() }
                override fun onNullBinding(name: ComponentName) { done.countDown() }
                override fun onBindingDied(name: ComponentName) { done.countDown() }
            }
            val dispatch = Executor { runnable -> scope.launch { runnable.run() }; Unit }
            val bound = runCatching { app.bindService(Intent(app, RuntimeWorkerService::class.java),
                0, dispatch, control) }.getOrDefault(false)
            if (bound) try { done.await(1, TimeUnit.SECONDS) }
            finally { runCatching { app.unbindService(control) } }
        }
    }

    private fun send(
        link: Link, op: String, args: Bundle, fd: ParcelFileDescriptor?,
        stillCurrent: () -> Boolean = { true },
    ): Bundle {
        val budgetMs = if (op == "compact") 75_000L else 5_000L
        val expires = SystemClock.elapsedRealtime() + budgetMs
        val reply = CompletableFuture<Bundle>()
        val token = synchronized(link) {
            if (!stillCurrent()) return Bundle()
            val seq = link.sequence.incrementAndGet()
            synchronized(guard) {
                if (revoked) throw RuntimeAccessRevoked()
                if (attached !== link || !link.binding.hasSnapshot)
                    throw RuntimeNotSent()
                link.replies[seq] = reply
            }
            val requestId = "${link.requestId}-$seq"
            try { link.remote.request(link.lease.bundle(), seq, requestId, expires, op, args, fd) }
            catch (e: Exception) {
                link.replies.remove(seq)
                scheduleIdle()
                // A transport failure at the Binder boundary cannot distinguish
                // a missing dispatch from one whose result was lost.
                rememberUnresolved(RequestIdentity(seq, requestId))
                throw RuntimeResultUnknown(e, requestId)
            }
            RequestIdentity(seq, requestId)
        }
        return try {
            val remaining = (expires - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            try {
                awaitRuntimeCommandReply(reply, remaining).also {
                    if (it.getBoolean("timedOut")) throw RuntimeReplyTimeout()
                    if (it.getBoolean("retryConnection") || it.getBoolean("recoveryRequired")) {
                        throw RuntimeResultUnknown()
                    }
                }
            } catch (failure: RuntimeReplyTimeout) {
                rememberUnresolved(token)
                throw RuntimeReplyTimeout(token.requestId)
            } catch (failure: RuntimeResultUnknown) {
                rememberUnresolved(token)
                throw RuntimeResultUnknown(failure, token.requestId)
            } catch (interrupted: InterruptedException) {
                rememberUnresolved(token)
                Thread.currentThread().interrupt()
                throw RuntimeResultUnknown(interrupted, token.requestId)
            }.also {
                if (it.getBoolean("queueBusy")) throw RuntimeQueueBusy()
            }
        } finally {
            link.replies.remove(token.sequence)
            // Keep only the bounded request identity for recovery; the Binder link may
            // still go idle and reconnect later without replaying this command.
            scheduleIdle()
        }
    }

    /**
     * Query a lost reply's durable receipt using the original requestId/sequence.
     * This path is intentionally read-only and never calls request() or replays a command.
     * Null means no local identity is retained or no authenticated link is available yet.
     */
    internal fun queryReceipt(requestId: String): Bundle? {
        requireWorkerThread()
        val remembered = synchronized(guard) { unresolved[requestId] } ?: return null
        val connection = ensureBinding()
        if (!connection.readiness.awaitSettlement(850)) {
            drop(connection, ownerDied = false, onlyBeforeSnapshot = true)
            return null
        }
        val link = synchronized(guard) {
            if (revoked) null else attached?.takeIf { it.binding === connection && it.binding.hasSnapshot }
        } ?: return null
        val result = runCatching {
            link.remote.queryReceipt(link.lease.bundle(), remembered.sequence, remembered.requestId)
        }.getOrNull() ?: return null
        // Only a decoded durable terminal receipt closes the local recovery window.
        // `receipt_not_found`, owner/journal errors and other recoveryRequired responses
        // are transient evidence gaps and must retain the original request identity.
        synchronized(guard) {
            if (revoked || attached !== link) return null
            if (result.containsKey("receiptOutcome")) unresolved.remove(requestId, remembered)
        }
        return result
    }

    /** Alias used by recovery callers; kept separate to make the no-replay contract explicit. */
    internal fun recoverRequest(requestId: String): Bundle? = queryReceipt(requestId)

    /**
     * Make one bounded, read-only recovery attempt for a lost reply.
     * Pending, recovery-required, retry and timed-out envelopes stay unresolved;
     * no mutable request is ever submitted from this path.
     */
    private fun recoverLostReply(op: String, requestId: String?): Bundle? {
        if (requestId == null) return null
        val receipt = try {
            recoverRequest(requestId)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return null
        if (receipt.getBoolean("pending") || receipt.getBoolean("recoveryRequired") ||
            receipt.getBoolean("retryConnection") || receipt.getBoolean("timedOut")
        ) return null
        val outcome = receipt.getString("receiptOutcome") ?: return null
        if (outcome != "ok" && outcome != "not_ok") return null
        if (!receipt.containsKey("ok") || receipt.getBoolean("ok") != (outcome == "ok")) return null
        if (receipt.getString("operation") != op) return null
        if (op !in receiptRecoveryOperations) return null
        return receipt
    }

    private fun requireWorkerThread() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Remote runtime calls must not run on the UI thread" }
    }

    private fun request(
        op: String, args: Bundle = Bundle(), fd: ParcelFileDescriptor? = null,
        stillCurrent: () -> Boolean = { true },
    ): Bundle {
        requireWorkerThread()
        if (synchronized(guard) { revoked }) throw RuntimeAccessRevoked()
        if (!stillCurrent()) return Bundle()
        val connection = ensureBinding()
        if (!connection.readiness.awaitSettlement(850)) {
            drop(connection, ownerDied = false, onlyBeforeSnapshot = true)
            throw RuntimeNotSent()
        }
        val link = synchronized(guard) {
            if (revoked) throw RuntimeAccessRevoked()
            attached?.takeIf { it.binding === connection && connection.hasSnapshot }
        } ?: throw RuntimeNotSent()
        if (clientLeaseExpired(link.lease, SystemClock.elapsedRealtime())) {
            drop(link.binding, ownerDied = false)
            refreshSnapshotOnly()
            throw RuntimeNotSent()
        }
        val result = try { send(link, op, args, fd, stillCurrent) }
        catch (e: RuntimeReplyTimeout) {
            invalidations.trySend(Unit)
            // A single read-only lookup can close a durable terminal receipt.
            // Rich payload operations deliberately remain unresolved because
            // the bounded receipt cannot reconstruct their response body.
            recoverLostReply(op, e.requestId)?.let {
                invalidations.trySend(Unit)
                return it
            }
            throw e
        }
        catch (e: RuntimeResultUnknown) {
            if (e.cause is InterruptedException) {
                invalidations.trySend(Unit)
                throw e
            }
            drop(link.binding, ownerDied = false)
            // queryReceipt waits for a fresh authenticated snapshot before reading
            // the journal. A lost reply must never cause a second dispatch.
            recoverLostReply(op, e.requestId)?.let {
                invalidations.trySend(Unit)
                return it
            }
            throw e
        }
        catch (e: RuntimeQueueBusy) { throw e }
        catch (e: RuntimeNotSent) { throw e }
        catch (e: RuntimeAccessRevoked) { throw e }
        catch (e: InterruptedException) { throw e }
        catch (_: Exception) { drop(link.binding, ownerDied = true); return Bundle() }
        if (op != "history_page" && op != "history_search") invalidations.trySend(Unit)
        return result
    }

    private fun session(id: String) = Bundle().apply { putString("session", id) }
    private fun approval(id: String, req: String) = session(id).apply { putString("approval", req) }

    override fun startTask(sessionId: String, prompt: String, imageDataUrls: List<String>): Boolean {
        requireWorkerThread()
        if (prompt.length > 32_768 || imageDataUrls.size > 8 ||
            imageDataUrls.sumOf { it.length.toLong() } > RuntimeWire.MAX_IMAGES) return false
        val args = session(sessionId).apply { putString("prompt", prompt) }
        val accepted = if (imageDataUrls.isEmpty()) request("start", args).getBoolean("ok") else {
            val bytes = JSONArray(imageDataUrls).toString().toByteArray(Charsets.UTF_8)
            if (bytes.size > RuntimeWire.MAX_IMAGES) return false
            writeRuntimePayload(app.cacheDir, bytes).use { request("start", args, it).getBoolean("ok") }
        }
        if (accepted) onTaskAccepted()
        return accepted
    }
    internal fun startModelReview(
        sessionId: String,
        prompt: String,
        firstProfileId: String,
        secondProfileId: String,
        synthesizerProfileId: String?,
        rounds: Int,
        maxCalls: Int,
        retries: Int,
        chinese: Boolean,
    ): Boolean {
        requireWorkerThread()
        val reviewRequest = DetachedModelReviewRequest(
            sessionId = sessionId,
            prompt = prompt,
            firstProfileId = firstProfileId,
            secondProfileId = secondProfileId,
            synthesizerProfileId = synthesizerProfileId,
            rounds = rounds,
            maxCalls = maxCalls,
            retries = retries,
            chinese = chinese,
        )
        if (!isValidDetachedModelReviewRequest(reviewRequest)) return false
        val args = session(sessionId).apply {
            putString("prompt", prompt)
            putString("firstProfileId", firstProfileId)
            putString("secondProfileId", secondProfileId)
            if (synthesizerProfileId != null) putString("synthesizerProfileId", synthesizerProfileId)
            putInt("rounds", rounds)
            putInt("maxCalls", maxCalls)
            putInt("retries", retries)
            putBoolean("chinese", chinese)
        }
        val accepted = request("start_review", args).getBoolean("ok")
        if (accepted) onTaskAccepted()
        return accepted
    }
    override fun stopTask(sessionId: String) { request("stop", session(sessionId)) }
    override fun approveTask(sessionId: String, requestId: String) =
        snapshots.value.tasks[sessionId]?.approvalDetailsUnavailable != true &&
            request("approve", approval(sessionId, requestId)).getBoolean("ok")
    override fun approveTaskAndRemember(sessionId: String, requestId: String) =
        snapshots.value.tasks[sessionId]?.approvalDetailsUnavailable != true &&
            request("remember", approval(sessionId, requestId)).getBoolean("ok")
    override fun rejectTask(sessionId: String, requestId: String) =
        request("deny", approval(sessionId, requestId)).getBoolean("ok")
    override fun switchSession(sessionId: String): Boolean {
        val epoch = historySelectionEpoch.incrementAndGet()
        return request("switch", session(sessionId)) { historySelectionEpoch.get() == epoch }.getBoolean("ok")
    }
    override suspend fun historyPage(offset: Int): RuntimeHistoryPage? = runInterruptible(Dispatchers.IO) {
        if (!RuntimeHistoryPaging.validOffset(offset)) null
        else request("history_page", Bundle().apply { putInt("offset", offset) })
            .getString("history")?.let(RuntimeHistoryWire::decode)
    }
    override suspend fun historySearch(query: String, offset: Int): RuntimeHistoryPage? = runInterruptible(Dispatchers.IO) {
        if (!RuntimeHistoryPaging.validOffset(offset) || query.length !in 1..RuntimeHistoryPaging.MAX_QUERY_CHARS) null
        else request("history_search", Bundle().apply { putInt("offset", offset); putString("query", query) })
            .getString("history")?.let(RuntimeHistoryWire::decode)
    }

    override suspend fun openHistorySession(sessionId: String): Boolean {
        if (sessionId.length !in 1..RuntimeHistoryPaging.MAX_ID_CHARS) return false
        val epoch = historySelectionEpoch.incrementAndGet()
        return runInterruptible(Dispatchers.IO) {
            request("history_open", session(sessionId)) {
                historySelectionEpoch.get() == epoch
            }.getBoolean("ok") && historySelectionEpoch.get() == epoch
        }
    }
    override fun createSession(title: String): ChatSession {
        historySelectionEpoch.incrementAndGet()
        val r = request("new", Bundle().apply { putString("title", title.take(128)) })
        val id = checkNotNull(r.getString("created")) { "独立运行时尚未连接" }
        return ChatSession(id = id, title = title, createdAt = r.getLong("createdAt"))
    }
    override fun deleteSession(sessionId: String) {
        historySelectionEpoch.incrementAndGet()
        request("delete", session(sessionId))
    }
    override suspend fun compactSession(sessionId: String): Boolean = runInterruptible(Dispatchers.IO) {
        request("compact", session(sessionId)).getBoolean("ok")
    }
    override suspend fun pruneExpiredSessionsAsync(currentTimeMs: Long) = withContext(Dispatchers.IO) {
        request("prune", Bundle().apply { putLong("now", currentTimeMs) }); Unit
    }
    override fun displayPreferencesSnapshot() = display()
    override fun updatePreferencesBlock(update: (AgentPreferences) -> Unit) = update(prefs)
    override fun registeredTools() = tools()
    override fun clearLongTermMemory() = clearMemory()
    override fun memoryFactCount() = memoryCount()
}
