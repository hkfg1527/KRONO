package com.example.myapplication.agent.runtime

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64

/**
 * A bounded, metadata-only store for unresolved invocation manifests.
 *
 * The store is deliberately separate from [TaskCheckpointStore]. A checkpoint keeps the
 * manifest hash as a recovery pointer; this file keeps the bounded body needed to inspect a
 * multi-invocation UNKNOWN after process restart. It never stores prompts, arguments, output,
 * credentials, or arbitrary payloads. The Runtime must still reconcile each entry against the
 * durable intent/receipt journal before taking any action; loading a body never authorizes replay.
 *
 * This class is an isolated persistence seam. Production Runtime wiring must be added by the
 * single Runtime owner only after its lifecycle and cleanup policy are separately reviewed.
 */
class UnresolvedInvocationManifestStore(
    private val file: File,
    private val maxManifests: Int = DEFAULT_MAX_MANIFESTS,
) {
    private val lockFile = File(file.parentFile ?: File("."), file.name + ".lock")
    private val tempFile = File(file.parentFile ?: File("."), file.name + ".tmp")

    init {
        require(maxManifests in 1..MAX_MANIFESTS) {
            "maxManifests must be between 1 and $MAX_MANIFESTS"
        }
    }

    /** Persist one manifest; an identical reference is idempotent and never rewrites bytes. */
    fun persist(manifest: UnresolvedInvocationManifest): Result<Unit> = runCatching {
        locked {
            val rows = readRows().toMutableList()
            val existing = rows.firstOrNull { it.manifestRef == manifest.manifestRef }
            if (existing != null) {
                require(sameManifest(existing, manifest)) { "conflicting unresolved manifest reference" }
                return@locked Unit
            }
            require(rows.size < maxManifests) { "unresolved manifest store capacity exceeded" }
            rows += manifest
            atomicWrite(encode(rows))
        }
    }

    /** Load one body by its checkpoint reference. Missing evidence returns null. */
    fun load(manifestRef: String): Result<UnresolvedInvocationManifest?> = runCatching {
        require(HASH.matches(manifestRef)) { "manifestRef must be a SHA-256 hash" }
        locked { readRows().firstOrNull { it.manifestRef == manifestRef } }
    }

    /** Remove a body after its owning task has been safely retired. */
    fun remove(manifestRef: String): Result<Boolean> = runCatching {
        require(HASH.matches(manifestRef)) { "manifestRef must be a SHA-256 hash" }
        locked {
            val rows = readRows()
            if (rows.none { it.manifestRef == manifestRef }) {
                false
            } else {
                atomicWrite(encode(rows.filterNot { it.manifestRef == manifestRef }))
                true
            }
        }
    }

    private fun sameManifest(a: UnresolvedInvocationManifest, b: UnresolvedInvocationManifest): Boolean =
        a.manifestRef == b.manifestRef &&
            a.runId == b.runId &&
            a.requestId == b.requestId &&
            a.ownerEpoch == b.ownerEpoch &&
            a.entries == b.entries

    private fun readRows(): List<UnresolvedInvocationManifest> {
        if (!file.isFile) return emptyList()
        if (file.length() > MAX_FILE_BYTES) throw IllegalStateException("unresolved manifest store too large")
        val text = String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)
        if (text.isEmpty() || !text.endsWith('\n')) {
            throw IllegalStateException("unresolved manifest store has an uncommitted tail")
        }
        val lines = text.split('\n').toMutableList().also { if (it.lastOrNull() == "") it.removeAt(it.lastIndex) }
        val header = lines.firstOrNull()?.split('\t')
            ?: throw IllegalStateException("missing unresolved manifest store header")
        if (header.size != 3 || header[0] != HEADER) {
            throw IllegalStateException("unsupported unresolved manifest store version")
        }
        val declaredRows = header[1].toIntOrNull()
            ?: throw IllegalStateException("invalid unresolved manifest count")
        val rowLines = lines.drop(1)
        if (declaredRows !in 0..maxManifests || declaredRows != rowLines.size || rowLines.any { it.isEmpty() }) {
            throw IllegalStateException("unresolved manifest count mismatch")
        }
        if (digest(rowLines.joinToString("\n")) != header[2]) {
            throw IllegalStateException("unresolved manifest store checksum mismatch")
        }

        val manifests = rowLines.map { line ->
            val columns = line.split('\t')
            if (columns.size != 2) throw IllegalStateException("invalid unresolved manifest row")
            val payload = decodeBase64(columns[0])
            if (digest(payload) != columns[1]) throw IllegalStateException("unresolved manifest row checksum mismatch")
            decodeManifest(payload)
        }
        if (manifests.map { it.manifestRef }.toSet().size != manifests.size) {
            throw IllegalStateException("duplicate unresolved manifest reference")
        }
        return manifests
    }

    private fun decodeManifest(payload: String): UnresolvedInvocationManifest {
        val fields = payload.split('\t')
        if (fields.size < BASE_FIELDS || fields[0] != FORMAT_VERSION) {
            throw IllegalStateException("invalid unresolved manifest payload")
        }
        val manifestRef = decodeRequired(fields[1])
        val runId = decodeRequired(fields[2])
        val requestId = decodeRequired(fields[3])
        val ownerEpoch = fields[4].toLongOrNull() ?: throw IllegalStateException("invalid manifest owner epoch")
        val count = fields[5].toIntOrNull()
            ?: throw IllegalStateException("invalid unresolved invocation count")
        if (count !in 1..UnresolvedInvocationManifest.MAX_ENTRIES || fields.size != BASE_FIELDS + count * ENTRY_FIELDS) {
            throw IllegalStateException("invalid unresolved invocation count")
        }
        val entries = ArrayList<UnresolvedInvocation>(count)
        var index = BASE_FIELDS
        repeat(count) {
            val invocationId = decodeRequired(fields[index++])
            val toolName = decodeRequired(fields[index++])
            val phase = runCatching { InvocationObservationPhase.valueOf(decodeRequired(fields[index++])) }
                .getOrElse { throw IllegalStateException("invalid unresolved invocation phase") }
            val cursor = fields[index++].takeUnless { it == NULL }?.toLongOrNull()
                ?: fields[index - 1].takeUnless { it == NULL }?.let {
                    throw IllegalStateException("invalid unresolved evidence cursor")
                }
            val detailCode = fields[index++].takeUnless { it == NULL }?.let(::decodeRequired)
            entries += UnresolvedInvocation(
                runId = runId,
                requestId = requestId,
                ownerEpoch = ownerEpoch,
                invocationId = invocationId,
                toolName = toolName,
                phase = phase,
                evidenceCursor = cursor,
                detailCode = detailCode,
            )
        }
        val manifest = UnresolvedInvocationManifest.create(entries)
        if (manifest.runId != runId || manifest.requestId != requestId || manifest.ownerEpoch != ownerEpoch ||
            manifest.manifestRef != manifestRef
        ) throw IllegalStateException("unresolved manifest identity or digest mismatch")
        return manifest
    }

    private fun encode(manifests: List<UnresolvedInvocationManifest>): ByteArray {
        val rowLines = manifests.map { manifest ->
            val payload = encodeManifest(manifest)
            encodeBase64(payload) + '\t' + digest(payload)
        }
        return buildString {
            append(HEADER).append('\t').append(rowLines.size).append('\t')
                .append(digest(rowLines.joinToString("\n"))).append('\n')
            rowLines.forEach { append(it).append('\n') }
        }.toByteArray(StandardCharsets.UTF_8)
    }

    private fun encodeManifest(manifest: UnresolvedInvocationManifest): String = buildString {
        append(FORMAT_VERSION).append('\t')
            .append(encodeRequired(manifest.manifestRef)).append('\t')
            .append(encodeRequired(manifest.runId)).append('\t')
            .append(encodeRequired(manifest.requestId)).append('\t')
            .append(manifest.ownerEpoch).append('\t')
            .append(manifest.entries.size)
        manifest.entries.forEach { entry ->
            append('\t').append(encodeRequired(entry.invocationId))
                .append('\t').append(encodeRequired(entry.toolName))
                .append('\t').append(encodeRequired(entry.phase.name))
                .append('\t').append(entry.evidenceCursor?.toString() ?: NULL)
                .append('\t').append(entry.detailCode?.let(::encodeRequired) ?: NULL)
        }
    }

    private fun atomicWrite(bytes: ByteArray) {
        require(bytes.size <= MAX_FILE_BYTES) { "unresolved manifest store too large" }
        val parent = file.absoluteFile.parentFile ?: throw IllegalStateException("unresolved manifest parent missing")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("unresolved manifest parent missing")
        }
        FileOutputStream(tempFile).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(tempFile.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun <T> locked(action: () -> T): T = synchronized(processLock) {
        val parent = file.absoluteFile.parentFile ?: File(".")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("unresolved manifest parent missing")
        }
        RandomAccessFile(lockFile, "rw").use { handle -> handle.channel.lock().use { action() } }
    }

    private fun encodeRequired(value: String): String = encodeBase64(value)

    private fun decodeRequired(value: String): String {
        if (value == NULL) throw IllegalStateException("missing required unresolved manifest field")
        return decodeBase64(value)
    }

    private fun encodeBase64(value: String): String = BASE64_ENCODER.encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decodeBase64(value: String): String = runCatching {
        String(BASE64_DECODER.decode(value), StandardCharsets.UTF_8)
    }.getOrElse { throw IllegalStateException("invalid unresolved manifest field encoding") }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        const val DEFAULT_MAX_MANIFESTS = 64
        const val MAX_MANIFESTS = 256
        private const val MAX_FILE_BYTES = 256 * 1024
        private const val HEADER = "krono-unresolved-manifests-v1"
        private const val FORMAT_VERSION = "1"
        private const val BASE_FIELDS = 6
        private const val ENTRY_FIELDS = 5
        private const val NULL = "-"
        private val HASH = Regex("^[a-f0-9]{64}$")
        private val BASE64_ENCODER = Base64.getUrlEncoder().withoutPadding()
        private val BASE64_DECODER = Base64.getUrlDecoder()
        private val processLock = Any()
    }
}
