package com.example.myapplication.agent.runtime.ipc.receipt

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

enum class IpcReceiptClaimOutcome { CLAIMED, PENDING, TERMINAL, OWNER_MISMATCH, CONFLICT, CAPACITY_REACHED }

enum class IpcReceiptRecordOutcome { RECORDED, ALREADY_RECORDED, OWNER_MISMATCH, CONFLICT }

/** Bounded opaque response bytes are returned only to the same owner generation and request identity. */
data class IpcTerminalReceipt(
    val ownerGeneration: String,
    val sequence: Long,
    val requestId: String,
    val responseCode: String,
    val response: ByteArray,
)

data class IpcReceiptClaim(val outcome: IpcReceiptClaimOutcome, val receipt: IpcTerminalReceipt? = null)

/**
 * Durable, bounded receipt contract for an owner-scoped IPC command stream.
 * A claim is written before dispatch; after restart, an unresolved claim remains PENDING and
 * blocks replay. Only the original owner generation can read or append its terminal response.
 * Callers must treat storage exceptions as refusal to execute a side effect.
 */
class PersistentIpcReceiptJournal(
    private val file: File,
    internal val ownerGeneration: String,
    maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val maxEntries = maxEntries.also { require(it in 1..MAX_MAX_ENTRIES) }
    private val lockFile = File(file.parentFile ?: File("."), file.name + ".lock")
    private val tempFile = File(file.parentFile ?: File("."), file.name + ".tmp")

    private data class Entry(
        val sequence: Long,
        val requestId: String,
        val responseCode: String? = null,
        val response: ByteArray? = null,
    ) {
        val isTerminal: Boolean get() = responseCode != null && response != null
    }

    private data class State(val entries: List<Entry>)

    init {
        require(IDENTIFIER.matches(ownerGeneration)) { "ownerGeneration must be a bounded identifier" }
    }

    /**
     * Persists an intent before an IPC action starts. [requestId] is the durable idempotency
     * key; [sequence] is only the transport correlation value and may reset after a Binder
     * reconnect. Reusing a request ID with a different sequence is still a conflict.
     */
    fun claim(generation: String, sequence: Long, requestId: String): IpcReceiptClaim {
        validateIdentity(generation, sequence, requestId)
        return update { state ->
            if (generation != ownerGeneration || state == null) {
                return@update IpcReceiptClaim(IpcReceiptClaimOutcome.OWNER_MISMATCH) to null
            }
            val byRequest = state.entries.firstOrNull { it.requestId == requestId }
            if (byRequest != null) {
                if (byRequest.sequence != sequence) {
                    return@update IpcReceiptClaim(IpcReceiptClaimOutcome.CONFLICT) to null
                }
                if (byRequest.isTerminal) {
                    val receipt = IpcTerminalReceipt(generation, sequence, requestId,
                        byRequest.responseCode!!, byRequest.response!!.copyOf())
                    return@update IpcReceiptClaim(IpcReceiptClaimOutcome.TERMINAL, receipt) to null
                }
                return@update IpcReceiptClaim(IpcReceiptClaimOutcome.PENDING) to null
            }
            val baseEntries = if (state.entries.size >= maxEntries) {
                compactTerminalEntries(state.entries)
                    ?: return@update IpcReceiptClaim(IpcReceiptClaimOutcome.CAPACITY_REACHED) to null
            } else {
                state.entries
            }
            val next = State(baseEntries + Entry(sequence, requestId))
            IpcReceiptClaim(IpcReceiptClaimOutcome.CLAIMED) to next
        }
    }

    /**
     * Evicts the oldest completed terminal entries when claiming at capacity, while never
     * dropping pending entries or the most recent terminal receipt needed for immediate
     * replay idempotency (when capacity allows keeping one).
     */
    private fun compactTerminalEntries(entries: List<Entry>): List<Entry>? {
        val terminalIndices = entries.indices.filter { entries[it].isTerminal }
        val protectedRecentTerminals = minOf(RECENT_TERMINAL_GUARD, maxEntries - 1)
        val evictableCount = terminalIndices.size - protectedRecentTerminals
        val needed = entries.size - maxEntries + 1
        if (evictableCount < needed) return null
        val evictedIndices = terminalIndices.take(needed).toHashSet()
        return entries.filterIndexed { index, _ -> index !in evictedIndices }
    }

    /**
     * Read a request's durable state without claiming, appending, or changing the journal.
     * A caller may use this after a transport timeout with the original request identity;
     * returning PENDING never authorizes replay of the side effect.
     */
    fun query(generation: String, sequence: Long, requestId: String): IpcReceiptClaim? {
        validateIdentity(generation, sequence, requestId)
        return synchronized(processLock(file)) {
            val parent = file.absoluteFile.parentFile ?: throw IOException("receipt parent missing")
            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("receipt parent missing")
            }
            RandomAccessFile(lockFile, "rw").use { handle ->
                handle.channel.lock().use {
                    val state = readState()
                    if (generation != ownerGeneration || state == null) {
                        return@synchronized IpcReceiptClaim(IpcReceiptClaimOutcome.OWNER_MISMATCH)
                    }
                    val entry = state.entries.firstOrNull { it.requestId == requestId }
                        ?: return@synchronized null
                    if (entry.sequence != sequence) {
                        return@synchronized IpcReceiptClaim(IpcReceiptClaimOutcome.CONFLICT)
                    }
                    if (entry.isTerminal) {
                        val receipt = IpcTerminalReceipt(
                            generation,
                            sequence,
                            requestId,
                            entry.responseCode!!,
                            entry.response!!.copyOf(),
                        )
                        IpcReceiptClaim(IpcReceiptClaimOutcome.TERMINAL, receipt)
                    } else {
                        IpcReceiptClaim(IpcReceiptClaimOutcome.PENDING)
                    }
                }
            }
        }
    }

    /** Persist one terminal response before the caller acknowledges completion to the IPC peer. */
    fun recordTerminal(
        generation: String,
        sequence: Long,
        requestId: String,
        responseCode: String,
        response: ByteArray,
    ): IpcReceiptRecordOutcome {
        validateIdentity(generation, sequence, requestId)
        require(RESPONSE_CODE.matches(responseCode)) { "responseCode must be a bounded identifier" }
        require(response.size <= MAX_RESPONSE_BYTES) { "terminal response exceeds the receipt limit" }
        val stableResponse = response.copyOf()
        return update { state ->
            if (generation != ownerGeneration || state == null) {
                return@update IpcReceiptRecordOutcome.OWNER_MISMATCH to null
            }
            val index = state.entries.indexOfFirst { it.requestId == requestId }
            if (index < 0 || state.entries[index].sequence != sequence) {
                return@update IpcReceiptRecordOutcome.CONFLICT to null
            }
            val previous = state.entries[index]
            if (previous.isTerminal) {
                val same = previous.responseCode == responseCode && previous.response!!.contentEquals(stableResponse)
                return@update (if (same) IpcReceiptRecordOutcome.ALREADY_RECORDED
                    else IpcReceiptRecordOutcome.CONFLICT) to null
            }
            val nextEntries = state.entries.toMutableList()
            nextEntries.removeAt(index)
            nextEntries.add(previous.copy(responseCode = responseCode, response = stableResponse))
            IpcReceiptRecordOutcome.RECORDED to State(nextEntries)
        }
    }

    private fun validateIdentity(generation: String, sequence: Long, requestId: String) {
        require(IDENTIFIER.matches(generation)) { "ownerGeneration must be a bounded identifier" }
        require(sequence > 0L) { "sequence must be positive" }
        require(IDENTIFIER.matches(requestId)) { "requestId must be a bounded identifier" }
    }

    private inline fun <T> update(block: (State?) -> Pair<T, State?>): T = synchronized(processLock(file)) {
        val parent = file.absoluteFile.parentFile ?: throw IOException("receipt parent missing")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) throw IOException("receipt parent missing")
        RandomAccessFile(lockFile, "rw").use { handle ->
            handle.channel.lock().use {
                val current = readState()
                val (result, next) = block(current)
                if (next != null) writeState(next)
                result
            }
        }
    }

    /** Null signals a file owned by a different generation; corrupt files throw and fail closed. */
    private fun readState(): State? {
        if (!file.isFile) return State(emptyList())
        if (file.length() > MAX_FILE_BYTES) throw IOException("IPC receipt journal exceeds the read limit")
        val bytes = Files.readAllBytes(file.toPath())
        if (bytes.size > MAX_FILE_BYTES) throw IOException("IPC receipt journal exceeds the read limit")
        if (bytes.size <= CHECKSUM_BYTES) throw IOException("IPC receipt journal checksum is missing")
        val bodySize = bytes.size - CHECKSUM_BYTES
        val body = bytes.copyOfRange(0, bodySize)
        val storedChecksum = bytes.copyOfRange(bodySize, bytes.size)
        val actualChecksum = MessageDigest.getInstance("SHA-256").digest(body)
        if (!MessageDigest.isEqual(storedChecksum, actualChecksum)) {
            throw IOException("IPC receipt journal checksum mismatch")
        }
        val input = DataInputStream(ByteArrayInputStream(body))
        if (input.readUTF() != MAGIC || input.readInt() != VERSION) throw IOException("unsupported IPC receipt journal")
        val storedGeneration = input.readUTF()
        if (!IDENTIFIER.matches(storedGeneration)) throw IOException("invalid owner generation in IPC receipt journal")
        if (storedGeneration != ownerGeneration) return null
        val count = input.readInt()
        if (count !in 0..maxEntries) throw IOException("invalid IPC receipt count")
        val entries = ArrayList<Entry>(count)
        val requestIds = HashSet<String>(count)
        repeat(count) {
            val sequence = input.readLong()
            val requestId = input.readUTF()
            if (sequence <= 0L || !IDENTIFIER.matches(requestId)) throw IOException("invalid IPC receipt identity")
            if (!requestIds.add(requestId)) throw IOException("duplicate IPC request ID")
            val terminal = input.readBoolean()
            val entry = if (!terminal) {
                Entry(sequence, requestId)
            } else {
                val code = input.readUTF()
                val size = input.readInt()
                if (!RESPONSE_CODE.matches(code) || size !in 0..MAX_RESPONSE_BYTES || size > input.available()) {
                    throw IOException("invalid IPC terminal response")
                }
                val response = ByteArray(size)
                input.readFully(response)
                Entry(sequence, requestId, code, response)
            }
            entries += entry
        }
        if (input.available() != 0) throw IOException("trailing IPC receipt journal data")
        return State(entries)
    }

    private fun writeState(state: State) {
        val body = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { output ->
                output.writeUTF(MAGIC)
                output.writeInt(VERSION)
                output.writeUTF(ownerGeneration)
                output.writeInt(state.entries.size)
                state.entries.forEach { entry ->
                    output.writeLong(entry.sequence)
                    output.writeUTF(entry.requestId)
                    output.writeBoolean(entry.isTerminal)
                    if (entry.isTerminal) {
                        output.writeUTF(entry.responseCode!!)
                        val response = entry.response!!
                        output.writeInt(response.size)
                        output.write(response)
                    }
                }
            }
            buffer.toByteArray()
        }
        val checksum = MessageDigest.getInstance("SHA-256").digest(body)
        val bytes = ByteArray(body.size + checksum.size).also { output ->
            System.arraycopy(body, 0, output, 0, body.size)
            System.arraycopy(checksum, 0, output, body.size, checksum.size)
        }
        if (bytes.size > MAX_FILE_BYTES) throw IOException("IPC receipt journal exceeds the write limit")
        FileOutputStream(tempFile).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(tempFile.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun processLock(file: File): Any = processLocks.computeIfAbsent(file.absoluteFile.path) { Any() }

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 128
        const val MAX_MAX_ENTRIES = 512
        const val RECENT_TERMINAL_GUARD = 1
        const val MAX_RESPONSE_BYTES = 16 * 1024
        const val MAX_FILE_BYTES = 2 * 1024 * 1024
        const val CHECKSUM_BYTES = 32
        const val VERSION = 2
        const val MAGIC = "krono-ipc-terminal-receipts"
        val IDENTIFIER = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        val RESPONSE_CODE = Regex("^[A-Za-z0-9_.:-]{1,64}$")
        val processLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    }
}
