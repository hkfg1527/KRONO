package com.example.myapplication.agent.runtime.ipc

import java.util.UUID

internal data class IpcLease(val generation: String, val token: String, val version: Int, val expiresAtMs: Long = 0L)

internal fun leaseRenewalDelay(active: Boolean, expiresAtMs: Long, nowMs: Long): Long? =
    if (!active || expiresAtMs <= 0L) null else (expiresAtMs - nowMs - 120_000L).coerceAtLeast(0L)

/** An elapsed-realtime deadline expires across device sleep as well as while awake. */
internal fun clientLeaseExpired(lease: IpcLease, nowMs: Long): Boolean =
    lease.expiresAtMs <= nowMs

internal fun matchingRenewal(previous: IpcLease, reply: IpcLease, nowMs: Long): Boolean =
    reply.generation == previous.generation && reply.token == previous.token &&
        reply.version == previous.version && reply.expiresAtMs > previous.expiresAtMs &&
        !clientLeaseExpired(reply, nowMs)

internal sealed interface IpcReply<out T> {
    data class Applied<T>(val value: T) : IpcReply<T>
    data class Repeated<T>(val value: T) : IpcReply<T>
    data object Refused : IpcReply<Nothing>
}

/** A generation and strictly increasing request sequence make old operations non-replayable. */
internal class RuntimeIpcGate<T : Any>(
    private val ownerUid: Int,
    private val clockMs: () -> Long,
    private val ttlMs: Long = 10 * 60_000L,
    private val replyLimit: Int = 32,
    private val peerLimit: Int = 8,
) {
    private class Peer<T>(var deadline: Long) {
        val replies = linkedMapOf<Long, T>()
        var highWater = 0L
    }

    val generation = UUID.randomUUID().toString()
    private val peers = mutableMapOf<String, Peer<T>>()

    @Synchronized
    fun connect(uid: Int, minVersion: Int, maxVersion: Int): IpcLease? {
        if (uid != ownerUid || VERSION !in minVersion..maxVersion) return null
        val now = clockMs()
        peers.entries.removeAll { it.value.deadline <= now }
        if (peers.size >= peerLimit) return null
        val token = UUID.randomUUID().toString()
        peers[token] = Peer(now + ttlMs)
        return IpcLease(generation, token, VERSION, now + ttlMs)
    }

    @Synchronized
    fun authorized(uid: Int, lease: IpcLease): Boolean =
        uid == ownerUid && lease.generation == generation && lease.version == VERSION &&
            peers[lease.token]?.let { it.deadline > clockMs() } == true

    @Synchronized
    fun renew(uid: Int, lease: IpcLease): IpcLease? {
        if (!authorized(uid, lease)) return null
        val deadline = clockMs() + ttlMs
        peers.getValue(lease.token).deadline = deadline
        return lease.copy(expiresAtMs = deadline)
    }

    @Synchronized
    fun revoke(lease: IpcLease) {
        if (lease.generation == generation) peers.remove(lease.token)
    }

    fun request(uid: Int, lease: IpcLease, sequence: Long, action: () -> T): IpcReply<T> {
        val peer = synchronized(this) {
            if (!authorized(uid, lease) || sequence <= 0) return IpcReply.Refused
            val entry = peers.getValue(lease.token)
            entry.replies[sequence]?.let { return IpcReply.Repeated(it) }
            if (sequence <= entry.highWater) return IpcReply.Refused
            entry.highWater = sequence // reserve even if the application action failed
            entry
        }
        val result = try { action() } catch (_: Exception) { return IpcReply.Refused }
        return synchronized(this) {
            if (!authorized(uid, lease)) return@synchronized IpcReply.Refused
            peer.replies[sequence] = result
            if (peer.replies.size > replyLimit) peer.replies.remove(peer.replies.keys.first())
            IpcReply.Applied(result)
        }
    }

    companion object { const val VERSION = 2 }
}
