package com.example.myapplication.agent.frontier.candidate

import com.example.myapplication.agent.profile.ExecutionProfile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Persisted lifecycle metadata. ACTIVE is deliberately absent; this store cannot publish a policy. */
enum class CandidateRecordStatus {
    DRAFT,
    STATIC_VALIDATED,
    REPLAYED,
    LIVE_EVAL_AUTHORIZED,
    EVALUATED,
    REVIEWED,
    AVAILABLE,
    REJECTED,
    INVALID,
    UNKNOWN,
    REVOKED,
}

data class StoredCandidateManifest(
    val manifest: CandidateManifest,
    val status: CandidateRecordStatus,
    val updatedAtEpochMillis: Long,
)

/** Narrow persistence seam. Implementations store only manifest declarations and lifecycle metadata. */
interface CandidateManifestStore {
    fun load(candidateId: String): Result<StoredCandidateManifest?>
    fun loadAll(): Result<List<StoredCandidateManifest>>
    fun put(manifest: CandidateManifest): Result<StoredCandidateManifest>
    fun transitionStatus(
        candidateId: String,
        immutableContentHash: String,
        expectedStatus: CandidateRecordStatus,
        nextStatus: CandidateRecordStatus,
    ): Result<StoredCandidateManifest>
}

/**
 * Bounded file-backed store for immutable candidate declarations.
 *
 * Each update rewrites a canonical binary snapshot under an in-process and OS file lock, fsyncs a
 * sibling temporary file, then requires an atomic replace. Both the store file checksum and each
 * CandidateManifest hash are checked before any read or update is accepted. Corruption therefore
 * fails closed and is never repaired by overwriting the evidence.
 *
 * Status changes are compare-and-set metadata only. They do not verify evaluator evidence and
 * cannot activate or publish a strategy; trusted callers must enforce those separate gates.
 */
class FileCandidateManifestStore(
    private val file: File,
    private val maxEntries: Int = MAX_ENTRIES,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : CandidateManifestStore {
    private val absoluteFile = file.absoluteFile
    private val lockFile = File(absoluteFile.parentFile ?: File("."), absoluteFile.name + ".lock")
    private val tempFile = File(absoluteFile.parentFile ?: File("."), absoluteFile.name + ".tmp")
    private val processLock = processLocks.computeIfAbsent(absoluteFile.path) { Any() }

    init {
        require(maxEntries in 1..MAX_ENTRIES) { "maxEntries must be within the supported store bound" }
    }

    override fun load(candidateId: String): Result<StoredCandidateManifest?> = runCatching {
        require(CANDIDATE_ID.matches(candidateId)) { "candidateId is invalid" }
        withLock { readRecords().firstOrNull { it.manifest.candidateId == candidateId } }
    }

    override fun loadAll(): Result<List<StoredCandidateManifest>> = runCatching {
        withLock { Collections.unmodifiableList(readRecords().sortedBy { it.manifest.candidateId }) }
    }

    /** Inserts a DRAFT once. Reusing an ID with different content is a hard conflict. */
    override fun put(manifest: CandidateManifest): Result<StoredCandidateManifest> = runCatching {
        require(manifest.verifyContentHash()) { "candidate manifest hash is invalid" }
        withLock {
            val current = readRecords()
            val existing = current.firstOrNull { it.manifest.candidateId == manifest.candidateId }
            if (existing != null) {
                require(existing.manifest.immutableContentHash == manifest.immutableContentHash) {
                    "candidate ID is already bound to different immutable content"
                }
                existing
            } else {
                if (current.size >= maxEntries) throw CandidateManifestCapacityException()
                val now = clockMs()
                require(now >= 0L) { "store clock must be non-negative" }
                val stored = StoredCandidateManifest(manifest, CandidateRecordStatus.DRAFT, now)
                atomicWrite(current + stored)
                stored
            }
        }
    }

    /**
     * Updates status only when the expected hash and state still match. The state graph prevents
     * skipping review stages. ACTIVE is intentionally not a store state or a transition target.
     */
    override fun transitionStatus(
        candidateId: String,
        immutableContentHash: String,
        expectedStatus: CandidateRecordStatus,
        nextStatus: CandidateRecordStatus,
    ): Result<StoredCandidateManifest> = runCatching {
        require(CANDIDATE_ID.matches(candidateId)) { "candidateId is invalid" }
        require(HASH.matches(immutableContentHash)) { "immutableContentHash is invalid" }
        require(expectedStatus != nextStatus) { "status transition must change state" }
        require(nextStatus != CandidateRecordStatus.LIVE_EVAL_AUTHORIZED &&
            nextStatus != CandidateRecordStatus.AVAILABLE
        ) { "live evaluation authorization and availability require a separate trusted gate" }
        require(nextStatus in ALLOWED_TRANSITIONS.getValue(expectedStatus)) { "candidate status transition is not allowed" }
        withLock {
            val current = readRecords()
            val index = current.indexOfFirst { it.manifest.candidateId == candidateId }
            if (index < 0) throw CandidateManifestNotFoundException()
            val existing = current[index]
            require(existing.manifest.immutableContentHash == immutableContentHash) {
                "candidate hash changed before status update"
            }
            require(existing.status == expectedStatus) { "candidate status changed before update" }
            val now = clockMs()
            require(now >= 0L) { "store clock must be non-negative" }
            val nextTimestamp = if (existing.updatedAtEpochMillis == Long.MAX_VALUE) Long.MAX_VALUE
            else maxOf(now, existing.updatedAtEpochMillis + 1L)
            val updated = existing.copy(status = nextStatus, updatedAtEpochMillis = nextTimestamp)
            val replacement = current.toMutableList().also { it[index] = updated }
            atomicWrite(replacement)
            updated
        }
    }

    private fun <T> withLock(block: () -> T): T = synchronized(processLock) {
        val parent = absoluteFile.parentFile ?: File(".")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("candidate store parent directory is unavailable")
        }
        RandomAccessFile(lockFile, "rw").use { handle ->
            handle.channel.lock().use { block() }
        }
    }

    private fun readRecords(): List<StoredCandidateManifest> {
        if (!absoluteFile.exists()) return emptyList()
        if (!absoluteFile.isFile) throw IOException("candidate store path is not a file")
        val size = absoluteFile.length()
        if (size < MIN_FILE_BYTES || size > MAX_FILE_BYTES.toLong()) throw IOException("candidate store size is invalid")
        val bytes = Files.readAllBytes(absoluteFile.toPath())
        if (bytes.size.toLong() != size) throw IOException("candidate store changed while reading")
        val payloadSize = bytes.size - DIGEST_BYTES
        if (payloadSize <= 0) throw IOException("candidate store is truncated")
        val payload = bytes.copyOfRange(0, payloadSize)
        val persistedDigest = bytes.copyOfRange(payloadSize, bytes.size)
        if (!MessageDigest.isEqual(sha256(payload), persistedDigest)) {
            throw IOException("candidate store checksum mismatch")
        }
        return decodePayload(payload)
    }

    private fun decodePayload(payload: ByteArray): List<StoredCandidateManifest> {
        val input = DataInputStream(ByteArrayInputStream(payload))
        val magic = ByteArray(MAGIC.size)
        input.readFully(magic)
        if (!magic.contentEquals(MAGIC)) throw IOException("unsupported candidate store header")
        val version = input.readInt()
        if (version != STORE_VERSION) throw IOException("unsupported candidate store version")
        val count = input.readInt()
        if (count < 0 || count > maxEntries) throw CandidateManifestCapacityException()
        val result = ArrayList<StoredCandidateManifest>(count)
        val seenIds = HashSet<String>(count)
        repeat(count) {
            val candidateId = input.readBoundedString()
            val baseVersion = input.readBoundedString()
            val policySchemaVersion = input.readInt()
            val engineCompatibility = EngineCompatibility(input.readInt(), input.readInt())
            val profiles = input.readEnums<ExecutionProfile>()
            val modules = input.readEnums<CandidateModule>()
            val hooks = input.readEnums<CandidateHook>()
            val dependencies = input.readStrings()
            val conflicts = input.readStrings()
            val resources = CandidateResourceBudget(
                maxModelAttempts = input.readInt(),
                maxToolAttempts = input.readInt(),
                maxParallelTools = input.readInt(),
                maxCandidateBranches = input.readInt(),
                maxSearchDepth = input.readInt(),
            )
            val fixtureSetId = input.readBoundedString()
            val verifierVersion = input.readInt()
            val provenance = enumValueOf<CandidateProvenance>(input.readBoundedString())
            val createdAt = input.readLong()
            val contentHash = input.readBoundedString()
            val status = enumValueOf<CandidateRecordStatus>(input.readBoundedString())
            val updatedAt = input.readLong()
            if (updatedAt < 0L) throw IOException("candidate timestamp is invalid")
            val manifest = CandidateManifest.restore(
                candidateId = candidateId,
                baseVersion = baseVersion,
                policySchemaVersion = policySchemaVersion,
                engineCompatibility = engineCompatibility,
                intendedProfiles = profiles,
                changedModules = modules,
                allowedHooks = hooks,
                dependencies = dependencies,
                conflicts = conflicts,
                declaredResources = resources,
                fixtureSetId = fixtureSetId,
                verifierVersion = verifierVersion,
                provenance = provenance,
                createdAtEpochMillis = createdAt,
                immutableContentHash = contentHash,
            )
            if (!seenIds.add(candidateId)) throw IOException("duplicate candidate ID in store")
            result += StoredCandidateManifest(manifest, status, updatedAt)
        }
        if (input.available() != 0) throw IOException("candidate store has trailing bytes")
        return result
    }

    private fun atomicWrite(records: Collection<StoredCandidateManifest>) {
        if (records.size > maxEntries) throw CandidateManifestCapacityException()
        val payload = encodePayload(records)
        if (payload.size + DIGEST_BYTES > MAX_FILE_BYTES) throw IOException("candidate store exceeds byte bound")
        val bytes = payload + sha256(payload)
        FileOutputStream(tempFile).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(
            tempFile.toPath(),
            absoluteFile.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    }

    private fun encodePayload(records: Collection<StoredCandidateManifest>): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.write(MAGIC)
            output.writeInt(STORE_VERSION)
            output.writeInt(records.size)
            records.sortedBy { it.manifest.candidateId }.forEach { stored ->
                val manifest = stored.manifest
                output.writeBoundedString(manifest.candidateId)
                output.writeBoundedString(manifest.baseVersion)
                output.writeInt(manifest.policySchemaVersion)
                output.writeInt(manifest.engineCompatibility.minApi)
                output.writeInt(manifest.engineCompatibility.maxApi)
                output.writeEnums(manifest.intendedProfiles.map { it.name })
                output.writeEnums(manifest.changedModules.map { it.name })
                output.writeEnums(manifest.allowedHooks.map { it.name })
                output.writeStrings(manifest.dependencies)
                output.writeStrings(manifest.conflicts)
                output.writeInt(manifest.declaredResources.maxModelAttempts)
                output.writeInt(manifest.declaredResources.maxToolAttempts)
                output.writeInt(manifest.declaredResources.maxParallelTools)
                output.writeInt(manifest.declaredResources.maxCandidateBranches)
                output.writeInt(manifest.declaredResources.maxSearchDepth)
                output.writeBoundedString(manifest.fixtureSetId)
                output.writeInt(manifest.verifierVersion)
                output.writeBoundedString(manifest.provenance.name)
                output.writeLong(manifest.createdAtEpochMillis)
                output.writeBoundedString(manifest.immutableContentHash)
                output.writeBoundedString(stored.status.name)
                output.writeLong(stored.updatedAtEpochMillis)
            }
        }
        return bytes.toByteArray()
    }

    private fun DataOutputStream.writeBoundedString(value: String) {
        val encoded = value.toByteArray(Charsets.UTF_8)
        if (encoded.size > MAX_STRING_BYTES) throw IOException("candidate store field exceeds bound")
        writeInt(encoded.size)
        write(encoded)
    }

    private fun DataInputStream.readBoundedString(): String {
        val length = readInt()
        if (length < 0 || length > MAX_STRING_BYTES || length > available()) {
            throw IOException("candidate store field length is invalid")
        }
        val encoded = ByteArray(length)
        readFully(encoded)
        val decoder: CharsetDecoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return decoder.decode(java.nio.ByteBuffer.wrap(encoded)).toString()
    }

    private fun DataOutputStream.writeEnums(values: List<String>) {
        if (values.size > MAX_LIST_ITEMS) throw IOException("candidate enum list exceeds bound")
        writeInt(values.size)
        values.sorted().forEach { writeBoundedString(it) }
    }

    private inline fun <reified T : Enum<T>> DataInputStream.readEnums(): List<T> {
        val count = readInt()
        if (count < 0 || count > MAX_LIST_ITEMS) throw IOException("candidate enum list size is invalid")
        val values = List(count) { enumValueOf<T>(readBoundedString()) }
        if (values.size != values.toSet().size) throw IOException("duplicate enum value in candidate store")
        return values
    }

    private fun DataOutputStream.writeStrings(values: List<String>) {
        if (values.size > MAX_LIST_ITEMS) throw IOException("candidate reference list exceeds bound")
        writeInt(values.size)
        values.sorted().forEach { writeBoundedString(it) }
    }

    private fun DataInputStream.readStrings(): List<String> {
        val count = readInt()
        if (count < 0 || count > MAX_LIST_ITEMS) throw IOException("candidate reference list size is invalid")
        val values = List(count) { readBoundedString() }
        if (values.size != values.toSet().size) throw IOException("duplicate reference in candidate store")
        return values
    }

    companion object {
        private const val STORE_VERSION = 1
        private const val MAX_ENTRIES = 64
        private const val MAX_FILE_BYTES = 256 * 1024
        private const val DIGEST_BYTES = 32
        private const val MAX_STRING_BYTES = 256
        private const val MAX_LIST_ITEMS = 32
        private val MAGIC = "KRONO-CANDIDATE-STORE".toByteArray(Charsets.US_ASCII)
        private val MIN_FILE_BYTES = MAGIC.size.toLong() + Int.SIZE_BYTES * 2L + DIGEST_BYTES
        private val CANDIDATE_ID = Regex("^cand_[a-z0-9][a-z0-9_-]{3,43}$")
        private val HASH = Regex("^[0-9a-f]{64}$")
        private val processLocks = ConcurrentHashMap<String, Any>()
        private val ALLOWED_TRANSITIONS = mapOf(
            CandidateRecordStatus.DRAFT to setOf(
                CandidateRecordStatus.STATIC_VALIDATED,
                CandidateRecordStatus.REJECTED,
                CandidateRecordStatus.INVALID,
                CandidateRecordStatus.UNKNOWN,
            ),
            CandidateRecordStatus.STATIC_VALIDATED to setOf(
                CandidateRecordStatus.REPLAYED,
                CandidateRecordStatus.REJECTED,
                CandidateRecordStatus.INVALID,
                CandidateRecordStatus.UNKNOWN,
            ),
            CandidateRecordStatus.REPLAYED to setOf(
                CandidateRecordStatus.EVALUATED,
                CandidateRecordStatus.REJECTED,
                CandidateRecordStatus.INVALID,
                CandidateRecordStatus.UNKNOWN,
            ),
            CandidateRecordStatus.LIVE_EVAL_AUTHORIZED to setOf(
                CandidateRecordStatus.EVALUATED,
                CandidateRecordStatus.REJECTED,
                CandidateRecordStatus.INVALID,
                CandidateRecordStatus.UNKNOWN,
            ),
            CandidateRecordStatus.EVALUATED to setOf(
                CandidateRecordStatus.REVIEWED,
                CandidateRecordStatus.REJECTED,
                CandidateRecordStatus.INVALID,
                CandidateRecordStatus.UNKNOWN,
            ),
            CandidateRecordStatus.REVIEWED to setOf(
                CandidateRecordStatus.REJECTED,
                CandidateRecordStatus.INVALID,
                CandidateRecordStatus.UNKNOWN,
            ),
            CandidateRecordStatus.AVAILABLE to setOf(
                CandidateRecordStatus.REVOKED,
                CandidateRecordStatus.UNKNOWN,
            ),
        )

        private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}

internal class CandidateManifestCapacityException : IllegalStateException("candidate store capacity exceeded")
internal class CandidateManifestNotFoundException : NoSuchElementException("candidate not found")
