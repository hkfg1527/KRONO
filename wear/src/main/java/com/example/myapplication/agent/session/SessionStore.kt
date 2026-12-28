package com.example.myapplication.agent.session

import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.TaskStatus
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InterruptedIOException
import java.io.IOException
import java.io.DataInputStream
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.channels.FileChannel
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Base64

internal data class LegacyMigrationBatch(val migrated: Int, val total: Int, val stagedComplete: Boolean)
internal sealed interface LegacyCandidateCheck {
    data object Missing : LegacyCandidateCheck
    data object SourceChanged : LegacyCandidateCheck
    data object Invalid : LegacyCandidateCheck
    data class Verified(val sessions: Int, val toolRecords: Int, val storedImages: Int, val missingImages: Long) :
        LegacyCandidateCheck
}
internal data class LegacyMigrationPreflight(
    val fingerprint: String,
    val total: Int,
    val availableBytes: Long,
    val recommendedBytes: Long,
    val candidateLocation: String,
    val hasStaging: Boolean,
) {
    val canStart: Boolean get() = hasStaging || availableBytes >= recommendedBytes
}

enum class SessionSaveIssue { CAPACITY, DISK_SPACE, OTHER }

internal fun sessionSaveIssue(failure: Throwable?): SessionSaveIssue? = when (failure) {
    null -> null
    is SessionSnapshotLimitException -> SessionSaveIssue.CAPACITY
    is java.nio.file.FileSystemException -> if (
        failure.reason.orEmpty().contains("no space left", ignoreCase = true) ||
        failure.reason.orEmpty().contains("disk full", ignoreCase = true)
    ) SessionSaveIssue.DISK_SPACE else SessionSaveIssue.OTHER
    else -> SessionSaveIssue.OTHER
}

enum class RecoveryAvailability { AVAILABLE, BACKUP, TOO_LARGE, DAMAGED }

data class SessionRecoveryEntry(val id: String, val title: String, val availability: RecoveryAvailability,
    val createdAt: Long = 0L, val primaryIssue: RecoveryAvailability? = null)

data class SessionRecoveryHead(val activeSessionId: String?, val inlineOnly: Boolean)

/**
 * Durable proof that a terminal session projection was committed. This metadata
 * deliberately carries only bounded identities and source cursors; it never
 * contains prompts, tool arguments, model output or credentials.
 */
data class SessionProjectionMarker(
    val taskId: String,
    val runId: String,
    val requestId: String,
    val ownerEpoch: Long,
    val invocationId: String? = null,
    val receiptCursor: Long? = null,
    val evidenceCursor: Long? = null,
    val taskStatus: TaskStatus,
    val committedAtMs: Long,
)

data class SessionRecoveryPage(val entries: List<SessionRecoveryEntry>, val nextOffset: Int?,
    val activeSessionId: String?, val inlineOnly: Boolean, val generation: String)

internal fun sessionCatalogGeneration(values: Sequence<String>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (value in values) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val n = bytes.size
        digest.update(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
        digest.update(bytes)
    }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
}

/**
 * sessions.txt 只保存活动任务及 taskId → 分片摘要。分片不可变，先 fsync 分片再原子更换索引。
 * 备份索引只引用上一代仍保留的任务。任何时刻中断，都不会让两代记录互相串写。
 */
class SessionStore internal constructor(
    private val file: File,
    private val onWrite: (String, WritePhase) -> Unit,
    private val maxRestoreBytes: Long,
) {
    constructor(file: File) : this(file, { _, _ -> }, MAX_RESTORE_BYTES)
    internal constructor(file: File, onWrite: (String, WritePhase) -> Unit) :
        this(file, onWrite, MAX_RESTORE_BYTES)
    internal enum class WritePhase { BEFORE_WRITE, AFTER_SYNC, AFTER_RENAME }

    private val backup = File(file.parentFile, file.name + ".bak")
    private val directory = File(file.parentFile, file.name + ".tasks")
    private val lockFile = File(file.parentFile, file.name + ".lock")
    private val originalRecoveryIndex = File(file.parentFile, file.name + ".recovery-original")
    private val recoveryDeletions = File(file.parentFile, file.name + ".recovery-deletions")
    private val pendingDeletions = File(file.parentFile, file.name + ".recovery-deletions-pending")
    private val projectionMarkers = File(file.parentFile, file.name + ".projection-markers")
    private val migratedLegacy = File(file.parentFile, file.name + ".legacy-original")
    private val migratedLegacyBackup = File(file.parentFile, file.name + ".legacy-previous")
    private val writeStage = File(file.parentFile, file.name + ".write-stage")
    @Volatile internal var deferredCleanup = false
        private set

    private data class Ref(val hash: String, val imageChars: Int)
    private data class Index(
        val refs: Map<String, Ref>,
        val active: String,
        val legacy: SessionSnapshot? = null
    )

    // 只记读者上次见到的版本，不额外常驻一份会话数据。另一进程新建、更新、删除的任务
    // 不能被本地未改动的旧快照覆盖；同一任务发生双写则显式报冲突。
    private data class Seen(val ref: Ref, val task: WeakReference<ChatSession>)
    private var seen = emptyMap<String, Seen>()
    private val recoverySeen = mutableMapOf<String, Seen>()
    private val recoveryDeleteRefs = mutableMapOf<String, Ref>()
    // Two bounded catalogs, never session bodies. Require a stable file identity
    // to reuse across independently locked operations (including normal owners).
    private data class CatalogFileStamp(val key: Any, val length: Long, val modified: FileTime)
    private data class CachedCatalog(val stamp: CatalogFileStamp, val source: RecoverySource)
    private data class CatalogLayout(val sourceRows: Map<String, RecoveryRow>, val deleted: Set<String>,
        val active: String, val visible: List<String>, val generation: String)
    private val cachedCatalogs = mutableMapOf<File, CachedCatalog>()
    private var cachedLayout: CatalogLayout? = null
    internal var recoveryCatalogParseCount = 0
        private set
    @Volatile var lastLoadNeedsRecovery: Boolean = false
        private set
    @Volatile var lastLoadExceededBudget: Boolean = false
        private set
    @Volatile var lastSaveImagesLimited: Boolean = false
        private set

    fun load(): SessionSnapshot? = try {
        locked {
            lastLoadExceededBudget = false
            lastLoadNeedsRecovery = originalRecoveryIndex.isFile || recoveryDeletions.isFile || pendingDeletions.isFile
            val deleted = readRecoveryDeletions()
            val readBudget = ReadBudget(maxRestoreBytes)
            val primaryIndex = readIndex(file, readBudget)
            var backupLoaded = false
            var backupIndex: Index? = null
            fun backupIndex(): Index? {
                if (!backupLoaded) {
                    backupLoaded = true
                    backupIndex = readIndex(backup, readBudget)
                }
                return backupIndex
            }
            val index = primaryIndex ?: backupIndex() ?: run {
                lastLoadNeedsRecovery = file.exists() || backup.exists()
                return@locked null
            }
            if (primaryIndex == null) lastLoadNeedsRecovery = true
            // Stat the durable members before decoding any bodies when the full
            // generation cannot fit. The selective catalog remains readable.
            if (index.legacy == null) enforceRestorableSize(index.refs.filterKeys { it !in deleted }.values)
            val observed = mutableMapOf<String, Seen>()
            val sessions = index.legacy?.sessions?.filterNot { it.id in deleted } ?: index.refs.mapNotNull { (id, ref) ->
                if (id in deleted) return@mapNotNull null
                val primaryTask = readTask(id, ref, readBudget)
                val recovered = primaryTask?.let { it to ref } ?: backupIndex()?.let { old ->
                    old.legacy?.sessions?.firstOrNull { it.id == id }?.let { task ->
                        task to (old.refs[id] ?: reference(task, encodeTask(task)))
                    } ?: old.refs[id]?.let { oldRef -> readTask(id, oldRef, readBudget)?.let { it to oldRef } }
                }
                if (primaryTask == null) lastLoadNeedsRecovery = true
                if (recovered != null) {
                    // Track the actual primary reference even when displaying backup bytes.
                    // Loading is never allowed to repair/replace the current index.
                    observed[id] = Seen(ref, WeakReference(recovered.first))
                }
                recovered?.first
            }
            if (index.legacy != null) {
                for (task in sessions) {
                    observed[task.id] = Seen(index.refs.getValue(task.id), WeakReference(task))
                }
            }
            seen = observed
            recoverySeen.clear()
            recoverySeen.putAll(observed)
            recoveryDeleteRefs.clear()
            recoveryDeleteRefs.putAll(index.refs)
            lastLoadExceededBudget = false
            if (sessions.isEmpty()) null else SessionSnapshot(
                sessions, sessions.firstOrNull { it.id == index.active }?.id ?: sessions.first().id,
                imagesLimited = sessions.any(::hasUnstoredImages)
            )
        }
    } catch (_: SessionSnapshotLimitException) {
        // A too-large source is not a missing/corrupt session and must not be
        // replaced by a default session or by a backup silently.
        lastLoadExceededBudget = true
        lastLoadNeedsRecovery = true
        null
    } catch (_: IOException) {
        lastLoadNeedsRecovery = file.exists() || backup.exists()
        null
    }

    /** Run admission while the verified primary projection is protected by the session file lock. */
    internal fun <T> withProjectedTerminalStatuses(
        ids: Set<String>,
        action: (Map<String, com.example.myapplication.agent.TaskStatus>) -> T,
    ): T =
        locked {
            if (ids.isEmpty() || originalRecoveryIndex.isFile || recoveryDeletions.isFile || pendingDeletions.isFile)
                return@locked action(emptyMap())
            val budget = ReadBudget(maxRestoreBytes)
            val index = readIndex(file, budget) ?: return@locked action(emptyMap())
            val sessions = index.legacy?.sessions?.filter { it.id in ids }
                ?: ids.mapNotNull { id -> index.refs[id]?.let { ref -> readTask(id, ref, budget) } }
            val statuses = sessions.filter { it.taskStatus in setOf(
                com.example.myapplication.agent.TaskStatus.COMPLETED,
                com.example.myapplication.agent.TaskStatus.FAILED,
                com.example.myapplication.agent.TaskStatus.CANCELLED,
            ) }.associate { it.id to it.taskStatus }
            action(statuses)
        }

    /**
     * Commits a projection marker only after the matching terminal session row is
     * already durable. A marker can therefore never make an unsaved in-memory
     * session look committed during recovery.
     */
    internal fun saveProjectionMarker(marker: SessionProjectionMarker): Result<Unit> = runCatching {
        require(validId(marker.taskId) && validId(marker.runId) && validId(marker.requestId))
        require(marker.ownerEpoch >= 0L && marker.committedAtMs >= 0L)
        require(marker.invocationId == null || validId(marker.invocationId))
        require(marker.receiptCursor == null || marker.receiptCursor >= 0L)
        require(marker.evidenceCursor == null || marker.evidenceCursor >= 0L)
        require(marker.taskStatus in setOf(TaskStatus.COMPLETED, TaskStatus.FAILED, TaskStatus.CANCELLED, TaskStatus.INTERRUPTED))
        locked {
            val index = readIndex(file) ?: throw IOException("session projection missing")
            val session = index.legacy?.sessions?.firstOrNull { it.id == marker.taskId }
                ?: index.refs[marker.taskId]?.let { readTask(marker.taskId, it, ReadBudget(MAX_SHARD_BYTES.toLong())) }
                ?: throw IOException("session projection missing")
            require(session.taskStatus == marker.taskStatus) { "session projection status mismatch" }
            val rows = readProjectionMarkers().toMutableMap()
            rows[marker.taskId] = marker
            atomicWrite(projectionMarkers, encodeProjectionMarkers(rows.values))
        }
    }

    /** Reads one marker under the same file lock used by session snapshots. */
    internal fun loadProjectionMarker(taskId: String): SessionProjectionMarker? {
        require(validId(taskId))
        return locked { readProjectionMarkers()[taskId] }
    }

    fun save(sessions: List<ChatSession>, activeSessionId: String): Result<Unit> {
        if (lastLoadNeedsRecovery && !lastLoadExceededBudget) {
            // Compatibility for old callers submitting a previously loaded backup
            // unchanged. No save/repair and no implied deletion of omitted records.
            return lockedResult {
                val current = readRecoverySource()
                if (current.inlineOnly) {
                    if (activeSessionId != current.active || sessions.any { seen[it.id]?.task?.get() != it })
                        throw IOException("Recovered source is read-only")
                } else saveRecoveryLocked(current, sessions, activeSessionId, emptySet())
            }
        }
        return saveComplete(sessions, activeSessionId)
    }

    private fun saveComplete(sessions: List<ChatSession>, activeSessionId: String): Result<Unit> = runCatching {
        locked {
            if (lastLoadExceededBudget || originalRecoveryIndex.isFile || recoveryDeletions.isFile || pendingDeletions.isFile || sessions.size > MAX_SESSIONS) throw SessionSnapshotLimitException()
            val before = readIndex(file) ?: run {
                if (file.exists() || backup.exists()) throw IOException("会话索引无法恢复")
                Index(emptyMap(), "")
            }
            val ids = sessions.mapTo(mutableSetOf()) { it.id }
            require(ids.size == sessions.size && ids.none { it.isBlank() || it.length > MAX_ID_CHARS }) { "会话 ID 无效或重复" }
            // A direct save, even without a preceding load, cannot erase a shard this
            // version would be unable to read. Oversized old data requires separate recovery.
            enforceRestorableSize(before.refs.values)
            val created = mutableSetOf<File>()
            var indexesTouched = false
            var completed = false
            try {
                // 首次升级时将旧格式也拆成分片，主索引替换成功前仍可完整读取旧文件。
                before.legacy?.sessions?.forEach { writeTask(it, created) }
                val omitted = before.refs.filterKeys { it !in ids }
                if (omitted.any { (id, ref) -> seen[id]?.let { it.ref != ref } == true }) {
                    throw IOException("Cannot delete a session modified by another writer")
                }
                // An empty request also only deletes rows this writer actually read.
                val external = omitted.filterKeys { it !in seen }
                if (sessions.size + external.size > MAX_SESSIONS) throw SessionSnapshotLimitException()
                val budget = (SessionCodec.MAX_PERSISTED_IMAGE_CHARS -
                    external.values.sumOf { it.imageChars.toLong() }).coerceAtLeast(0).toInt()
                val projected = SessionCodec.limitImages(sessions, budget)
                for ((index, incoming) in sessions.withIndex()) {
                    if (incoming === projected[index]) continue
                    val disk = before.refs[incoming.id] ?: continue
                    if (disk.imageChars == 0) continue
                    val removed = HashSet<String>()
                    for ((row, view) in incoming.history.zip(projected[index].history)) {
                        if (row !== view && view.imageDataUrls.isEmpty()) removed += row.imageDataUrls
                    }
                    if (removed.isEmpty()) continue
                    val durable = before.legacy?.sessions?.firstOrNull { it.id == incoming.id }
                        ?: readTask(incoming.id, disk, ReadBudget(MAX_SHARD_BYTES.toLong()))
                    if (durable == null || durable.history.any { msg -> msg.imageDataUrls.any { it in removed } }) {
                        throw IOException("Image budget would remove already durable image data")
                    }
                }
                val next = linkedMapOf<String, Ref>()
                val writeBudget = ReadBudget(MAX_RESTORE_BYTES)
                external.values.forEach { writeBudget.consume(shardSize(it)) }
                val observed = mutableMapOf<String, Seen>()
                for (task in projected) {
                    val id = task.id
                    val base = seen[id]
                    val disk = before.refs[id]
                    val ref = if (base != null && base.task.get() === task) base.ref else writeTask(task, created)
                    observed[id] = Seen(ref, WeakReference(task))
                    when {
                        base?.ref == disk || ref == disk -> next[id] = ref
                        base?.ref == ref -> if (disk != null) next[id] = disk
                        else -> throw IOException("会话已由其他写入者更新")
                    }
                    // Enforce generation budget as shards are staged, rather than
                    // staging up to 1024 maximum-size files before refusing a save.
                    next[id]?.let { writeBudget.consume(shardSize(it)) }
                }
                next.putAll(external)
                val active = activeSessionId.takeIf { it in next } ?: next.keys.firstOrNull().orEmpty()
                val retained = before.refs.filterKeys { it in next }
                val previous = Index(retained, before.active.takeIf { it in retained } ?: retained.keys.firstOrNull().orEmpty())
                val updated = Index(next, active)
                if (before != updated || !file.isFile) {
                    if (before.legacy != null) {
                        // Bounded old-format migration may succeed, but never destroys the
                        // only byte-exact original or a previous backup generation.
                        if (file.isFile && !migratedLegacy.exists())
                            atomicWrite(migratedLegacy, readBounded(file, MAX_INDEX_BYTES))
                        if (backup.isFile && !migratedLegacyBackup.exists())
                            atomicWrite(migratedLegacyBackup, readBounded(backup, MAX_INDEX_BYTES))
                    }
                    indexesTouched = true
                    atomicWrite(backup, encodeIndex(previous))
                    atomicWrite(file, encodeIndex(updated))
                }
                // Projection markers are keyed by session ID. Remove only markers
                // for rows this committed generation no longer retains; never touch
                // another session's marker or unverified files.
                val markers = readProjectionMarkers()
                val retainedMarkers = markers.filterKeys { it in next }
                if (retainedMarkers.size != markers.size) {
                    atomicWrite(projectionMarkers, encodeProjectionMarkers(retainedMarkers.values))
                }
                seen = observed
                lastSaveImagesLimited = projected.any(::hasUnstoredImages)
                val keep = sequenceOf(readIndex(file), readIndex(backup))
                    .filterNotNull()
                    .flatMap { it.refs.values.asSequence() }
                    .mapTo(HashSet()) { it.hash }
                cleanUnreferencedShards(keep)
                completed = true
            } finally {
                // A rejected generation doesn't retain newly-written private data. Once index
                // publication may have begun, recovery/next successful save owns reclamation.
                if (!completed && !indexesTouched) created.forEach { runCatching { Files.deleteIfExists(it.toPath()) } }
            }
        }
        Unit
    }

    /**
     * Each request validates at most one recoverable page of immutable data. A page with
     * large healthy records may be shorter than requested; nextOffset is the first row
     * that has not been inspected. Never reinterpret an omitted row as deleted.
     */
    @Throws(IOException::class)
    fun recoveryPage(offset: Int, limit: Int): SessionRecoveryPage = locked {
        require(offset >= 0 && limit in 1..MAX_RECOVERY_PAGE)
        val source = readRecoverySource()
        val layout = catalogLayout(source)
        val visible = layout.visible
        val budget = ReadBudget(MAX_RESTORE_BYTES)
        val entries = ArrayList<SessionRecoveryEntry>()
        var position = offset.coerceAtMost(visible.size)
        while (position < visible.size && entries.size < limit) {
            val id = visible[position]
            try {
                val inspected = inspectRecovery(source, id, budget)
                val task = inspected.task
                entries += SessionRecoveryEntry(id, task?.title?.take(256)
                    ?: source.rows.getValue(id).legacy?.title ?: "",
                    inspected.availability, task?.createdAt ?: source.rows.getValue(id).legacy?.createdAt ?: 0L,
                    inspected.primaryIssue)
                source.rows[id]?.ref?.let { recoveryDeleteRefs.putIfAbsent(id, it) }
                position++
            } catch (_: RecoveryPageFull) {
                break
            }
        }
        SessionRecoveryPage(entries, position.takeIf { it < visible.size },
            source.active.takeIf { it in source.rows && it !in source.deleted }, source.inlineOnly, layout.generation)
    }

    private fun catalogLayout(source: RecoverySource): CatalogLayout {
        val previous = cachedLayout
        if (previous != null && previous.sourceRows === source.rows &&
            previous.deleted == source.deleted && previous.active == source.active) return previous
        val visible = source.rows.keys.filterNot { it in source.deleted }
        return CatalogLayout(source.rows, source.deleted, source.active, visible, recoveryGeneration(source, visible))
            .also { cachedLayout = it }
    }

    private fun recoveryGeneration(source: RecoverySource, visible: List<String>): String =
        sessionCatalogGeneration(sequence {
            yield(source.active)
            yield(source.inlineOnly.toString())
            // Old inline files do not carry per-row hashes.
            if (source.legacyVersion != null) {
                yield(source.file.length().toString())
                yield(source.file.lastModified().toString())
            }
            for (id in visible) {
                val row = source.rows.getValue(id)
                yield(id)
                yield(row.ref?.hash ?: row.legacy?.title.orEmpty())
            }
        })

    /** Local title search. Reads only the bounded first two header lines of a
     * shard and never decodes a transcript, image, or tool payload. A later
     * open still authenticates the entire selected shard. */
    internal fun recoveryTitleSearch(
        query: String, offset: Int, limit: Int, observedHeaderBytes: ((Int) -> Unit)? = null,
    ): SessionRecoveryPage = locked {
        fun checkInterrupted() {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        }
        require(query.length in 1..80 && offset >= 0 && limit in 1..MAX_RECOVERY_PAGE)
        checkInterrupted()
        val source = readRecoverySource(::checkInterrupted)
        val layout = catalogLayout(source)
        val results = ArrayList<SessionRecoveryEntry>(limit)
        var matches = 0
        var more = false
        for (id in layout.visible) {
            checkInterrupted()
            val row = source.rows.getValue(id)
            val metadata = titleHeader(source, id, row, observedHeaderBytes)
                ?: source.backupSource?.value?.let { prior ->
                    prior.rows[id]?.let { titleHeader(prior, id, it, observedHeaderBytes) }
                } ?: continue
            if (!metadata.title.contains(query, ignoreCase = true)) continue
            if (matches++ < offset) continue
            if (results.size == limit) {
                more = true
                break
            }
            results += metadata
        }
        SessionRecoveryPage(results, (offset + results.size).takeIf { more },
            source.active.takeIf { it in source.rows && it !in source.deleted }, source.inlineOnly,
            sessionCatalogGeneration(sequenceOf(layout.generation, query)),
        )
    }

    private fun titleHeader(source: RecoverySource, id: String, row: RecoveryRow,
        observedHeaderBytes: ((Int) -> Unit)?): SessionRecoveryEntry? {
        val visibleState = if (source.isBackup) RecoveryAvailability.BACKUP else RecoveryAvailability.AVAILABLE
        row.legacy?.let {
            return SessionRecoveryEntry(id, it.title,
                if (it.end - it.start + LEGACY_WRAPPER_LIMIT > MAX_SHARD_BYTES) RecoveryAvailability.TOO_LARGE
                else visibleState, it.createdAt)
        }
        val ref = row.ref ?: return null
        val shard = File(directory, ref.hash + ".task")
        return try {
            if (!Files.isRegularFile(shard.toPath(), NOFOLLOW_LINKS)) return null
            val raw = shard.inputStream()
            val metered = if (observedHeaderBytes == null) raw else object : FilterInputStream(raw) {
                override fun read(): Int = super.read().also { if (it >= 0) observedHeaderBytes(1) }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) observedHeaderBytes(it) }
            }
            metered.buffered(4_096).use { input ->
                if (input.read() != 'v'.code || input.read() != '3'.code || input.read() != '\n'.code) return null
                val header = ByteArrayOutputStream(256)
                while (header.size() < MAX_LEGACY_META_LINE) {
                    val byte = input.read()
                    if (byte == '\n'.code) break
                    if (byte == -1) return null
                    header.write(byte)
                }
                if (header.size() == MAX_LEGACY_META_LINE) return null
                val fields = header.toString("UTF-8").split('\t')
                if (fields.size !in 4..5 || fields[0] != "S" || decodedId(fields[1]) != id) return null
                val created = fields[2].toLongOrNull() ?: return null
                SessionRecoveryEntry(id, decodedId(fields[3]).take(256),
                    if (shard.length() > MAX_SHARD_BYTES) RecoveryAvailability.TOO_LARGE else visibleState, created)
            }
        } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
    }

    /** Read the saved selection without materializing a page of body records. */
    @Throws(IOException::class)
    fun recoveryHead(): SessionRecoveryHead = locked {
        val source = readRecoverySource()
        SessionRecoveryHead(source.active.takeIf { it in source.rows && it !in source.deleted }, source.inlineOnly)
    }

    /**
     * Owner maintenance entry point; never called by restore, save, or a model tool.
     * The original remains authoritative. An incomplete staging index is not an
     * importable database and only becomes visible after the last verified batch.
     */
    internal fun legacyMigrationPreflight(
        freeBytes: (File) -> Long = File::getUsableSpace,
        cancelled: () -> Boolean = { false },
    ): LegacyMigrationPreflight? {
        fun checkCancelled() {
            if (cancelled()) throw java.util.concurrent.CancellationException("Legacy migration cancelled")
        }
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return null
        val length = file.length()
        if (length <= MAX_INDEX_BYTES || length > MAX_LEGACY_MIGRATION_BYTES) return null
        val fingerprint = sourceFingerprint(file, length, ::checkCancelled)
        val catalog = recoveryIndex(file, isBackup = false, checkpoint = ::checkCancelled, strict = true)
            ?.takeIf { it.legacyVersion != null && it.active in it.rows && it.rows.isNotEmpty() }
            ?: return null
        if (catalog.rows.values.any {
                val row = it.legacy ?: return@any true
                row.end - row.start + LEGACY_WRAPPER_LIMIT > MAX_SHARD_BYTES
            }) return null
        if (sourceFingerprint(file, length, ::checkCancelled) != fingerprint) return null
        val parent = file.absoluteFile.parentFile ?: return null
        val staging = File(parent, file.name + ".legacy-staging")
        val hasStaging = Files.isDirectory(staging.toPath(), NOFOLLOW_LINKS) &&
            Files.isRegularFile(File(staging, "source.sha256").toPath(), NOFOLLOW_LINKS)
        if (Files.exists(staging.toPath(), NOFOLLOW_LINKS) && !hasStaging) return null
        return LegacyMigrationPreflight(fingerprint, catalog.rows.size, freeBytes(parent).coerceAtLeast(0),
            length * 2 + MAX_SHARD_BYTES, "${staging.name}/${file.name}", hasStaging)
    }

    internal fun prepareLegacyMigrationBatch(
        limit: Int,
        expectedFingerprint: String? = null,
        cancelled: () -> Boolean = { false },
    ): Result<LegacyMigrationBatch> =
        runCatching {
            require(limit in 1..4)
            locked {
                fun checkCancelled() {
                    if (cancelled()) throw java.util.concurrent.CancellationException("Legacy migration cancelled")
                }
                checkCancelled()
                val length = file.length()
                if (length <= MAX_INDEX_BYTES || length > MAX_LEGACY_MIGRATION_BYTES) {
                    throw IOException("Legacy source outside verified migration size bounds")
                }
                val catalog = recoveryIndex(file, isBackup = false, checkpoint = ::checkCancelled, strict = true)
                    ?.takeIf { it.legacyVersion != null && it.active in it.rows && it.rows.isNotEmpty() }
                    ?: throw IOException("Original legacy catalog cannot be verified")
                val fingerprint = sourceFingerprint(file, length, ::checkCancelled)
                if (expectedFingerprint != null && fingerprint != expectedFingerprint)
                    throw IOException("Legacy source changed since owner preflight")
                val parent = file.absoluteFile.parentFile ?: throw IOException("Legacy source has no parent directory")
                val staging = File(parent, file.name + ".legacy-staging")
                val existing = Files.exists(staging.toPath(), NOFOLLOW_LINKS)
                if (existing && (!Files.isDirectory(staging.toPath(), NOFOLLOW_LINKS) ||
                        !Files.isRegularFile(File(staging, "source.sha256").toPath(), NOFOLLOW_LINKS))) {
                    throw IOException("Unknown migration staging directory")
                }
                if (!existing && parent.usableSpace < length * 2 + MAX_SHARD_BYTES) {
                    throw IOException("Insufficient space for independent legacy copy")
                }
                if (!existing) {
                    val claim = Files.createTempDirectory(parent.toPath(), file.name + ".legacy-claim-").toFile()
                    val temporaryMarker = File(claim, "source.sha256")
                    try {
                        atomicWrite(temporaryMarker, fingerprint.toByteArray(Charsets.US_ASCII))
                        Files.move(claim.toPath(), staging.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    } finally {
                        Files.deleteIfExists(temporaryMarker.toPath())
                        Files.deleteIfExists(claim.toPath())
                    }
                }
                val marker = File(staging, "source.sha256")
                if (String(readBounded(marker, 64), Charsets.US_ASCII) != fingerprint) {
                    throw IOException("Legacy source changed; staging not resumed")
                }

                val destination = SessionStore(File(staging, file.name))
                destination.locked {
                    val checkpoint = File(staging, "partial.index")
                    val finished = Files.isRegularFile(destination.file.toPath(), NOFOLLOW_LINKS)
                    val resume = if (finished) destination.file else checkpoint
                    val previous = destination.readIndex(resume)
                    if (resume.exists() && (previous == null || previous.legacy != null)) {
                        throw IOException("Staged legacy index is invalid")
                    }
                    val next = LinkedHashMap(previous?.refs.orEmpty())
                    val keys = catalog.rows.keys.toList()
                    if (next.keys.toList() != keys.take(next.size) || finished && next.size != keys.size) {
                        throw IOException("Staged legacy index is not a complete prefix")
                    }
                    for (id in keys.drop(next.size).take(limit)) {
                        val task = verifyLegacyRecord(catalog, id, ::checkCancelled)
                        val bytes = destination.encodeTask(task)
                        if (staging.usableSpace < bytes.size.toLong() + MAX_SHARD_BYTES)
                            throw IOException("Insufficient free space in migration staging")
                        val ref = destination.writeTask(task, mutableSetOf())
                        if (destination.readTask(id, ref, ReadBudget(MAX_SHARD_BYTES.toLong())) != task)
                            throw IOException("Staged legacy record failed round trip")
                        next[id] = ref
                    }
                    if (next.values.sumOf { it.imageChars.toLong() } > SessionCodec.MAX_PERSISTED_IMAGE_CHARS)
                        throw IOException("Legacy images exceed restorable budget")
                    checkCancelled()
                    val complete = keys.size == next.size
                    if (complete) {
                        // Re-open every committed prefix row too: the staging area
                        // could have been damaged while the app was off.
                        for ((id, ref) in next) {
                            val stored = destination.readTask(id, ref, ReadBudget(MAX_SHARD_BYTES.toLong()))
                            if (stored == null || stored != verifyLegacyRecord(catalog, id, ::checkCancelled))
                                throw IOException("Staged legacy prefix no longer verifies")
                        }
                    }
                    if (sourceFingerprint(file, length, ::checkCancelled) != fingerprint)
                        throw IOException("Legacy source changed during verification")
                    if (!finished) {
                        val index = encodeIndex(Index(next, catalog.active.takeIf { it in next }.orEmpty()))
                        atomicWrite(if (complete) destination.file else checkpoint, index)
                    }
                    LegacyMigrationBatch(next.size, keys.size, complete)
                }
            }
        }

    /** A completed candidate remains a read-only result, never an activation request. */
    internal fun verifyLegacyCandidate(cancelled: () -> Boolean = { false }): LegacyCandidateCheck {
        fun checkCancelled() {
            if (cancelled()) throw java.util.concurrent.CancellationException("Legacy verification cancelled")
        }
        val parent = file.absoluteFile.parentFile ?: return LegacyCandidateCheck.Missing
        val stage = File(parent, file.name + ".legacy-staging")
        val candidate = SessionStore(File(stage, file.name))
        val marker = File(stage, "source.sha256")
        if (!Files.isDirectory(stage.toPath(), NOFOLLOW_LINKS) ||
            !Files.isRegularFile(candidate.file.toPath(), NOFOLLOW_LINKS)) return LegacyCandidateCheck.Missing
        if (!Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) ||
            !Files.isDirectory(candidate.directory.toPath(), NOFOLLOW_LINKS)) return LegacyCandidateCheck.Invalid
        return try {
            val length = file.length()
            if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) ||
                length <= MAX_INDEX_BYTES || length > MAX_LEGACY_MIGRATION_BYTES)
                return LegacyCandidateCheck.SourceChanged
            val recorded = String(readBounded(marker, 64), Charsets.US_ASCII)
            if (sourceFingerprint(file, length, ::checkCancelled) != recorded)
                return LegacyCandidateCheck.SourceChanged
            val catalog = recoveryIndex(file, isBackup = false, checkpoint = ::checkCancelled, strict = true)
                ?.takeIf { it.legacyVersion != null && it.active in it.rows && it.rows.isNotEmpty() }
                ?: return LegacyCandidateCheck.Invalid
            val index = candidate.readIndex(candidate.file)?.takeIf { it.legacy == null &&
                it.active == catalog.active && it.refs.keys.toList() == catalog.rows.keys.toList() }
                ?: return LegacyCandidateCheck.Invalid
            var tools = 0
            var images = 0
            var missing = 0L
            for ((id, ref) in index.refs) {
                val stored = candidate.readTask(id, ref, ReadBudget(MAX_SHARD_BYTES.toLong()))
                    ?: return LegacyCandidateCheck.Invalid
                if (stored != verifyLegacyRecord(catalog, id, ::checkCancelled))
                    return LegacyCandidateCheck.Invalid
                for (message in stored.history) {
                    tools += message.toolCalls.orEmpty().size
                    if (message.role == com.example.myapplication.agent.AgentRole.TOOL) tools++
                    images += message.imageDataUrls.size
                    missing += (message.imageCount.toLong() - message.imageDataUrls.size).coerceAtLeast(0L)
                }
            }
            if (sourceFingerprint(file, length, ::checkCancelled) != recorded)
                LegacyCandidateCheck.SourceChanged
            else LegacyCandidateCheck.Verified(index.refs.size, tools, images, missing)
        } catch (_: IOException) {
            LegacyCandidateCheck.Invalid
        }
    }

    private fun verifyLegacyRecord(catalog: RecoverySource, id: String, checkCancelled: () -> Unit): ChatSession {
        checkCancelled()
        val row = checkNotNull(catalog.rows.getValue(id).legacy)
        if (row.end - row.start + LEGACY_WRAPPER_LIMIT > MAX_SHARD_BYTES)
            throw IOException("Legacy record exceeds independently verifiable size")
        val bytes = readLegacyBytes(catalog, row)
        val raw = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        // Legacy readers deliberately ignore unknown rows. Migration must
        // not silently normalize or discard such fields.
        val current = catalog.legacyVersion == "v3"
        if (raw.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotBlank() }.any { line ->
                val fields = line.split('\t')
                when (fields[0]) {
                    "S" -> fields.size != (if (current) 5 else 4)
                    "H" -> fields.size !in (if (current) 12..13 else 3..6)
                    "B" -> fields.size !in (if (current) 6..6 else 3..4)
                    "T", "C" -> fields.size != 6
                    else -> true
                }
            }) throw IOException("Legacy record has unrecognized fields")
        val task = decodeLegacyRecord(catalog, id, raw)
            ?: throw IOException("Legacy record cannot be decoded")
        val normalized = encodeTask(task)
        if (SessionCodec.decode(normalized.toString(Charsets.UTF_8))?.sessions?.singleOrNull() != task)
            throw IOException("Lossless legacy conversion could not be verified")
        return task
    }

    private fun sourceFingerprint(path: File, expectedLength: Long, checkpoint: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var count = 0L
        path.inputStream().use { input ->
            while (true) {
                checkpoint()
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                if (count > expectedLength) throw IOException("Legacy source changed while reading")
                digest.update(buffer, 0, n)
            }
        }
        if (count != expectedLength) throw IOException("Legacy source changed while reading")
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
    }

    /** Materialize a single selected body; the complete archive is never loaded by this API. */
    @Throws(IOException::class)
    fun loadRecovered(id: String): ChatSession? = locked {
        val source = readRecoverySource()
        if (id in source.deleted || id !in source.rows) return@locked null
        val selected = inspectRecovery(source, id, ReadBudget(MAX_RESTORE_BYTES)).task ?: return@locked null
        source.rows[id]?.ref?.let {
            recoverySeen[id] = Seen(it, WeakReference(selected))
            recoveryDeleteRefs[id] = it
        }
        selected
    }

    /** Persist only the named edits; unloaded, oversized and damaged rows remain indexed. */
    fun saveRecovered(sessions: List<ChatSession>, activeSessionId: String,
        deletedIds: Set<String> = emptySet()): Result<Unit> = lockedResult {
        saveRecoveryLocked(readRecoverySource(), sessions, activeSessionId, deletedIds)
    }

    private fun lockedResult(action: () -> Unit): Result<Unit> = runCatching { locked(action) }

    private data class LegacyRow(val start: Long, val end: Long, val title: String, val createdAt: Long)
    private data class RecoveryRow(val ref: Ref? = null, val legacy: LegacyRow? = null)
    private data class RecoverySource(
        val file: File,
        val rows: Map<String, RecoveryRow>,
        val active: String,
        val inlineOnly: Boolean,
        val isBackup: Boolean = false,
        val legacyVersion: String? = null,
        val backupSource: Lazy<RecoverySource?>? = null,
        val deleted: Set<String> = emptySet(),
    )
    private data class RecoveryInspection(val task: ChatSession?, val availability: RecoveryAvailability,
        val primaryIssue: RecoveryAvailability? = null)
    private class RecoveryPageFull : IOException()

    private fun readRecoverySource(checkpoint: () -> Unit = {}): RecoverySource {
        checkpoint()
        val primary = cachedRecoveryIndex(file, isBackup = false, checkpoint)
        val previous = lazy {
            checkpoint()
            cachedRecoveryIndex(backup, isBackup = true, checkpoint)
        }
        val source = primary?.copy(backupSource = previous) ?: previous.value
            ?: if (!file.exists() && !backup.exists()) RecoverySource(file, emptyMap(), "", false)
            else throw IOException("No readable recovery index")
        return source.copy(deleted = readRecoveryDeletions())
    }

    private fun catalogStamp(path: File): CatalogFileStamp? = try {
        val attrs = Files.readAttributes(path.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        attrs.fileKey()?.takeIf { attrs.isRegularFile }?.let {
            CatalogFileStamp(it, attrs.size(), attrs.lastModifiedTime())
        }
    } catch (_: IOException) { null }

    private fun cachedRecoveryIndex(path: File, isBackup: Boolean, checkpoint: () -> Unit): RecoverySource? {
        val stamp = catalogStamp(path)
        cachedCatalogs[path]?.takeIf { stamp != null && it.stamp == stamp }?.let { return it.source }
        cachedCatalogs.remove(path)
        recoveryCatalogParseCount++
        val source = recoveryIndex(path, isBackup, checkpoint)
        if (stamp != null && source != null && stamp == catalogStamp(path)) {
            cachedCatalogs[path] = CachedCatalog(stamp, source)
        }
        return source
    }

    private fun recoveryIndex(path: File, isBackup: Boolean, checkpoint: () -> Unit = {},
        strict: Boolean = false): RecoverySource? = try {
        if (!Files.isRegularFile(path.toPath(), NOFOLLOW_LINKS)) null
        else {
            val header = path.inputStream().buffered().use { input ->
                val data = ByteArrayOutputStream(32)
                var next = input.read()
                while (next >= 0 && next != '\n'.code && next != '\t'.code && data.size() < 32) {
                    data.write(next); next = input.read()
                }
                data.toString("US-ASCII").trim()
            }
            when (header) {
                HEADER -> readIndex(path)?.let {
                    RecoverySource(path, it.refs.mapValues { (_, ref) -> RecoveryRow(ref = ref) },
                        it.active, inlineOnly = isBackup, isBackup = isBackup)
                }
                "v1", "v2", "v3" -> legacyRecoveryIndex(path, header, isBackup, checkpoint, strict)
                else -> null
            }
        }
    } catch (interrupted: InterruptedIOException) { throw interrupted }
      catch (_: IOException) { null }
      catch (_: IllegalArgumentException) { null }

    /** Legacy recordings may exceed the normal index cap. Locate compact metadata with
     * a fixed-size scratch buffer; never decode every legacy row to display the index. */
    private fun legacyRecoveryIndex(path: File, version: String, isBackup: Boolean, checkpoint: () -> Unit, strict: Boolean): RecoverySource? {
        val rows = linkedMapOf<String, RecoveryRow>()
        var id: String? = null
        var active = ""
        var title = ""
        var createdAt = 0L
        var start = 0L
        var offset = 0L
        var sawActive = false
        fun finish(end: Long) {
            val key = id ?: return
            if (key in rows || rows.size >= MAX_SESSIONS || end <= start) throw IOException("Invalid legacy index")
            rows[key] = RecoveryRow(legacy = LegacyRow(start, end, title, createdAt))
            id = null
        }
        path.inputStream().buffered(64 * 1_024).use { input ->
            var next = input.read()
            while (next != -1) {
                val lineOffset = offset
                val metadata = next == 'S'.code || next == 'A'.code
                if (strict && lineOffset > 0 && next !in listOf('S'.code, 'A'.code, 'H'.code,
                        'B'.code, 'T'.code, 'C'.code, '\r'.code, '\n'.code)) return null
                if (strict && lineOffset > 0 && next !in listOf('S'.code, 'A'.code, '\r'.code, '\n'.code)
                    && (id == null || sawActive)) return null
                val value = if (metadata || strict && lineOffset == 0L) ByteArrayOutputStream(256) else null
                while (next != -1 && next != '\n'.code) {
                    if (value != null && value.size() <= MAX_LEGACY_META_LINE) value.write(next)
                    offset++
                    if (offset % (64 * 1024) == 0L) checkpoint()
                    next = input.read()
                }
                if (next == '\n'.code) { offset++; next = input.read() }
                if (value != null) {
                    if (value.size() > MAX_LEGACY_META_LINE) throw IOException("Legacy index metadata too large")
                    val fields = value.toString("UTF-8").trimEnd('\r').split('\t')
                    if (strict && lineOffset == 0L && fields != listOf(version)) return null
                    when (fields.firstOrNull()) {
                        "S" -> {
                            if (strict && sawActive) return null
                            // Field contents may be damaged. Refuse an untrustworthy
                            // catalog rather than pretending unknown session ids were deleted.
                            finish(lineOffset)
                            id = fields.getOrNull(1)?.let { if (version == "v3") decodedId(it) else it }
                                ?.takeIf(::validId) ?: return null
                            createdAt = fields.getOrNull(2)?.toLongOrNull() ?: return null
                            title = fields.getOrNull(3)?.let(::decodedId)?.take(256) ?: return null
                            start = lineOffset
                        }
                        "A" -> {
                            if (strict && (sawActive || id == null || fields.size != 2)) return null
                            sawActive = true
                            finish(lineOffset)
                            active = fields.getOrNull(1)?.let { if (version == "v3") decodedId(it) else it }
                                ?.takeIf(::validId) ?: return null
                        }
                    }
                }
            }
        }
        finish(offset)
        return RecoverySource(path, rows, active, inlineOnly = true, isBackup = isBackup, legacyVersion = version)
    }

    private fun inspectRecovery(source: RecoverySource, id: String, budget: ReadBudget): RecoveryInspection {
        val row = source.rows[id] ?: return RecoveryInspection(null, RecoveryAvailability.DAMAGED)
        val first = inspectRecoveryRow(source, id, row, budget)
        if (first.task != null) return first
        val previous = source.backupSource?.value ?: return first
        val fallback = previous.rows[id] ?: return first
        val second = inspectRecoveryRow(previous, id, fallback, budget)
        return if (second.task != null) second.copy(availability = RecoveryAvailability.BACKUP,
            primaryIssue = first.availability) else first
    }

    private fun inspectRecoveryRow(source: RecoverySource, id: String, row: RecoveryRow,
        budget: ReadBudget): RecoveryInspection {
        val size = row.legacy?.let { it.end - it.start + LEGACY_WRAPPER_LIMIT } ?: row.ref?.let {
            File(directory, it.hash + ".task").length()
        } ?: return RecoveryInspection(null, RecoveryAvailability.DAMAGED)
        if (size > MAX_SHARD_BYTES) return RecoveryInspection(null, RecoveryAvailability.TOO_LARGE)
        if (!budget.canConsume(size)) throw RecoveryPageFull()
        val task = try {
            if (row.legacy != null) {
                budget.consume(size)
                readLegacyRecord(source, id, row.legacy)
            } else row.ref?.let { readTask(id, it, budget) }
        } catch (_: SessionSnapshotLimitException) {
            return RecoveryInspection(null, RecoveryAvailability.TOO_LARGE)
        } catch (_: IOException) { null }
        if (task == null) return RecoveryInspection(null, RecoveryAvailability.DAMAGED)
        return RecoveryInspection(task, if (source.isBackup) RecoveryAvailability.BACKUP else RecoveryAvailability.AVAILABLE)
    }

    private fun readLegacyRecord(source: RecoverySource, id: String, row: LegacyRow): ChatSession? {
        return decodeLegacyRecord(source, id, String(readLegacyBytes(source, row), Charsets.UTF_8))
    }

    private fun readLegacyBytes(source: RecoverySource, row: LegacyRow): ByteArray {
        val bytes = ByteArray((row.end - row.start).toInt())
        RandomAccessFile(source.file, "r").use { input ->
            input.seek(row.start)
            input.readFully(bytes)
        }
        return bytes
    }

    private fun decodeLegacyRecord(source: RecoverySource, id: String, raw: String): ChatSession? {
        val version = checkNotNull(source.legacyVersion)
        val active = if (version == "v3") encodedId(id) else id
        val single = "$version\n$raw\nA\t$active\n"
        return SessionCodec.decode(single)?.sessions?.singleOrNull()?.takeIf { it.id == id }
    }

    private fun saveRecoveryLocked(source: RecoverySource, sessions: List<ChatSession>,
        activeSessionId: String, deletedIds: Set<String>) {
        if (source.inlineOnly) throw IOException("Recovered source is read-only")
        settlePendingDeletions()
        val changedIds = sessions.mapTo(mutableSetOf()) { it.id }
        require(sessions.size <= MAX_SESSIONS && deletedIds.size <= MAX_SESSIONS &&
            changedIds.size == sessions.size && (changedIds + deletedIds).all(::validId) &&
            changedIds.intersect(deletedIds).isEmpty() && changedIds.none { it in source.deleted })
        val before = source.rows.mapValues { (_, row) -> checkNotNull(row.ref) }
        if (deletedIds.any { id -> before[id]?.let { it != recoveryDeleteRefs[id] } == true }) {
            throw IOException("Cannot delete a recovered session modified by another writer")
        }
        // A successful initial selection can establish the baseline for explicit
        // deletions even when no row bodies have been materialized.
        val captureDeleteRefs = recoveryDeleteRefs.isEmpty() && deletedIds.isEmpty()
        val next = before.filterKeys { it !in source.deleted && it !in deletedIds }.toMutableMap()
        val created = mutableSetOf<File>()
        val stagedSeen = mutableMapOf<String, Seen>()
        val operationBudget = ReadBudget(MAX_RESTORE_BYTES)
        var published = false
        try {
            for (task in sessions) {
                val base = before[task.id]
                val observed = recoverySeen[task.id]
                if (base != observed?.ref) throw IOException("Recovered session changed since it was opened")
                if (observed?.task?.get() == task) continue
                val imageChars = task.history.sumOf { msg -> msg.imageDataUrls.sumOf { it.length.toLong() } }
                if (imageChars > SessionCodec.MAX_PERSISTED_IMAGE_CHARS) throw SessionSnapshotLimitException()
                val ref = writeTask(task, created)
                operationBudget.consume(shardSize(ref))
                next[task.id] = ref
                stagedSeen[task.id] = Seen(ref, WeakReference(task))
            }
            if (next.size > MAX_SESSIONS ||
                next.values.sumOf { it.imageChars.toLong() } > SessionCodec.MAX_PERSISTED_IMAGE_CHARS)
                throw SessionSnapshotLimitException()
            val active = activeSessionId.takeIf { it in next } ?: source.active.takeIf { it in next }
                ?: next.keys.firstOrNull().orEmpty()
            val explicit = deletedIds.intersect(before.keys)
            if (next == before && active == source.active && explicit.isEmpty()) {
                if (captureDeleteRefs) recoveryDeleteRefs.putAll(before)
                return
            }
            if (file.isFile && !originalRecoveryIndex.exists()) {
                // Preserve the byte-for-byte index that brought us into recovery.
                atomicWrite(originalRecoveryIndex, readBounded(file, MAX_INDEX_BYTES))
            }
            val updated = encodeIndex(Index(next, active))
            if (explicit.isNotEmpty()) {
                val tombstones = source.deleted + explicit
                if (tombstones.size > MAX_SESSIONS) throw SessionSnapshotLimitException()
                val journal = hash(updated) + "\n" + encodeRecoveryDeletions(tombstones)
                atomicWrite(pendingDeletions, journal.toByteArray(Charsets.UTF_8))
            }
            // Replacing the primary index commits both the references and the matching
            // deletion journal. A journal for an unpublished generation is ignored.
            published = true
            atomicWrite(file, updated)
            settlePendingDeletions()
            lastSaveImagesLimited = sessions.any(::hasUnstoredImages)
            recoverySeen.putAll(stagedSeen)
            if (captureDeleteRefs) recoveryDeleteRefs.putAll(before)
            stagedSeen.forEach { (id, row) -> recoveryDeleteRefs[id] = row.ref }
            deletedIds.forEach {
                recoverySeen.remove(it)
                recoveryDeleteRefs.remove(it)
            }
        } finally {
            if (!published) created.forEach { runCatching { Files.deleteIfExists(it.toPath()) } }
        }
    }

    private fun encodeRecoveryDeletions(ids: Set<String>): String =
        ids.sorted().joinToString("\n", postfix = "\n", transform = ::encodedId)

    private fun matchingPendingDeletions(): Set<String>? {
        if (!pendingDeletions.exists()) return null
        val record = String(readBounded(pendingDeletions, MAX_INDEX_BYTES), Charsets.UTF_8)
        val headerEnd = record.indexOf('\n')
        val generation = record.substringBefore('\n')
        if (headerEnd < 0 || !HASH.matches(generation)) throw IOException("Invalid recovery deletion journal")
        if (!file.isFile || generation != hash(readBounded(file, MAX_INDEX_BYTES))) return null
        return decodeRecoveryDeletions(record.substring(headerEnd + 1))
    }

    // Called under the store lock before superseding any generation and once after
    // publication. If interrupted here, the matching journal remains readable.
    private fun settlePendingDeletions() {
        val pending = matchingPendingDeletions()
        if (pending != null) {
            atomicWrite(recoveryDeletions, encodeRecoveryDeletions(pending).toByteArray(Charsets.UTF_8))
        }
        Files.deleteIfExists(pendingDeletions.toPath())
    }

    private fun readRecoveryDeletions(): Set<String> =
        matchingPendingDeletions() ?: if (recoveryDeletions.exists())
            decodeRecoveryDeletions(String(readBounded(recoveryDeletions, MAX_INDEX_BYTES), Charsets.UTF_8))
        else emptySet()

    private fun decodeRecoveryDeletions(raw: String): Set<String> {
        return try {
            val ids = raw.lineSequence().filter { it.isNotBlank() }
                .take(MAX_SESSIONS + 1).map(::decodedId).toList()
            if (ids.size > MAX_SESSIONS || ids.any { !validId(it) } || ids.toSet().size != ids.size)
                throw IOException("Invalid recovery deletions")
            ids.toSet()
        } catch (invalid: IllegalArgumentException) {
            throw IOException("Invalid recovery deletions", invalid)
        }
    }

    private fun validId(id: String) = id.isNotBlank() && id.length <= MAX_ID_CHARS

    private fun enforceRestorableSize(references: Collection<Ref>) {
        val budget = ReadBudget(maxRestoreBytes)
        references.forEach { budget.consume(shardSize(it)) }
    }

    private fun shardSize(ref: Ref): Long =
        File(directory, ref.hash + ".task").length().also {
            if (it > MAX_SHARD_BYTES) throw SessionSnapshotLimitException()
        }

    private fun readTask(id: String, ref: Ref, budget: ReadBudget): ChatSession? {
        val shard = File(directory, ref.hash + ".task")
        if (!Files.isRegularFile(shard.toPath(), NOFOLLOW_LINKS)) return null
        val size = shard.length()
        budget.consume(size)
        val bytes = readBounded(shard, MAX_SHARD_BYTES)
        if (hash(bytes) != ref.hash) return null
        return SessionCodec.decode(String(bytes, Charsets.UTF_8))?.sessions?.singleOrNull()?.takeIf { it.id == id }
    }

    private fun writeTask(task: ChatSession, created: MutableSet<File>): Ref {
        val bytes = encodeTask(task)
        val ref = reference(task, bytes)
        val shard = File(directory, ref.hash + ".task")
        val existed = Files.exists(shard.toPath(), NOFOLLOW_LINKS)
        if (existed && !Files.isRegularFile(shard.toPath(), NOFOLLOW_LINKS)) throw IOException("Invalid task shard")
        if (!existed || hash(readBounded(shard, MAX_SHARD_BYTES)) != ref.hash) {
            atomicWrite(shard, bytes)
            if (!existed) created += shard
        }
        return ref
    }

    private fun encodeTask(task: ChatSession) =
        SessionCodec.encode(listOf(task), task.id, maxEncodedBytes = MAX_SHARD_BYTES).toByteArray(Charsets.UTF_8)

    private fun reference(task: ChatSession, bytes: ByteArray) = Ref(
        hash(bytes), task.history.sumOf { message -> message.imageDataUrls.sumOf { it.length } }
    )

    private fun hash(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun encodeIndex(index: Index): ByteArray = buildString {
        append(HEADER).append('\t').append(encodedId(index.active)).append('\t').appendLine(index.refs.size)
        index.refs.forEach { (id, ref) ->
            append(encodedId(id)).append('\t').append(ref.hash).append('\t').appendLine(ref.imageChars)
        }
    }.toByteArray(Charsets.UTF_8)

    private fun readIndex(source: File, readBudget: ReadBudget? = null): Index? {
        if (!source.isFile) return null
        // A line-format legacy snapshot may be larger than a current plain index, but
        // both are bounded before allocating or migrating.
        val raw = String(readBounded(source, MAX_INDEX_BYTES, readBudget), Charsets.UTF_8)
        if (!raw.startsWith(HEADER)) {
            val legacy = SessionCodec.decode(raw) ?: return null
            if (legacy.sessions.size > MAX_SESSIONS) throw SessionSnapshotLimitException()
            val encodedBudget = ReadBudget(maxRestoreBytes)
            val refs = legacy.sessions.associate { session ->
                val encoded = encodeTask(session)
                encodedBudget.consume(encoded.size.toLong())
                session.id to reference(session, encoded)
            }
            return Index(refs, legacy.activeSessionId, legacy)
        }
        return try {
            val lines = raw.lineSequence().filter(String::isNotEmpty).iterator()
            val header = lines.next().split('\t')
            if (header.size != 3 || header.first() != HEADER) return null
            val count = header[2].toInt()
            if (count > MAX_SESSIONS) throw SessionSnapshotLimitException()
            val refs = linkedMapOf<String, Ref>()
            for (line in lines) {
                if (refs.size >= MAX_SESSIONS) throw SessionSnapshotLimitException()
                val fields = line.split('\t')
                if (fields.size != 3 || !HASH.matches(fields[1])) return null
                val id = decodedId(fields[0])
                if (id.isBlank() || id in refs) return null
                if (id.length > MAX_ID_CHARS) throw SessionSnapshotLimitException()
                val size = fields[2].toInt()
                if (size !in 0..SessionCodec.MAX_PERSISTED_IMAGE_CHARS) return null
                refs[id] = Ref(fields[1], size)
            }
            if (refs.size == count) Index(refs, decodedId(header[1])) else null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun hasUnstoredImages(session: ChatSession): Boolean =
        session.history.any { it.imageCount > it.imageDataUrls.size }

    private fun readBounded(path: File, limit: Int, budget: ReadBudget? = null): ByteArray {
        val size = path.length()
        if (size !in 0L..limit.toLong()) throw SessionSnapshotLimitException()
        budget?.consume(size)
        return DataInputStream(path.inputStream().buffered()).use { input ->
            val bytes = ByteArray(size.toInt())
            input.readFully(bytes)
            if (input.read() != -1) throw SessionSnapshotLimitException()
            bytes
        }
    }

    private class ReadBudget(private var remaining: Long) {
        fun canConsume(size: Long) = size in 0L..remaining
        fun consume(size: Long) {
            if (size !in 0L..remaining) throw SessionSnapshotLimitException()
            remaining -= size
        }
    }

    private fun encodedId(id: String) = Base64.getEncoder().encodeToString(id.toByteArray())
    private fun decodedId(raw: String) = String(Base64.getDecoder().decode(raw), Charsets.UTF_8)

    private fun readProjectionMarkers(): Map<String, SessionProjectionMarker> {
        if (!projectionMarkers.isFile) return emptyMap()
        val lines = String(readBounded(projectionMarkers, MAX_PROJECTION_MARKER_BYTES), Charsets.UTF_8)
            .lineSequence().filter { it.isNotEmpty() }.toList()
        if (lines.firstOrNull() != PROJECTION_HEADER) throw IOException("Invalid projection marker header")
        val result = linkedMapOf<String, SessionProjectionMarker>()
        for (line in lines.drop(1)) {
            val fields = line.split('\t')
            if (fields.size != PROJECTION_FIELDS) throw IOException("Invalid projection marker row")
            val marker = SessionProjectionMarker(
                taskId = fields[0], runId = fields[1], requestId = fields[2],
                ownerEpoch = fields[3].toLongOrNull() ?: throw IOException("Invalid marker owner"),
                invocationId = fields[4].ifEmpty { null },
                receiptCursor = fields[5].ifEmpty { null }?.toLongOrNull()
                    ?: if (fields[5].isEmpty()) null else throw IOException("Invalid marker receipt cursor"),
                evidenceCursor = fields[6].ifEmpty { null }?.toLongOrNull()
                    ?: if (fields[6].isEmpty()) null else throw IOException("Invalid marker evidence cursor"),
                taskStatus = TaskStatus.entries.firstOrNull { it.name == fields[7] }
                    ?: throw IOException("Invalid marker status"),
                committedAtMs = fields[8].toLongOrNull() ?: throw IOException("Invalid marker timestamp"),
            )
            if (!validId(marker.taskId) || !validId(marker.runId) || !validId(marker.requestId) ||
                marker.ownerEpoch < 0L || marker.committedAtMs < 0L ||
                (marker.invocationId != null && !validId(marker.invocationId)) ||
                (marker.receiptCursor != null && marker.receiptCursor < 0L) ||
                (marker.evidenceCursor != null && marker.evidenceCursor < 0L)
            ) throw IOException("Invalid projection marker identity")
            if (result.put(marker.taskId, marker) != null) throw IOException("Duplicate projection marker")
        }
        if (result.size > MAX_SESSIONS) throw SessionSnapshotLimitException()
        return result
    }

    private fun encodeProjectionMarkers(markers: Collection<SessionProjectionMarker>): ByteArray = buildString {
        append(PROJECTION_HEADER).append('\n')
        markers.sortedBy { it.taskId }.forEach { marker ->
            append(marker.taskId).append('\t').append(marker.runId).append('\t').append(marker.requestId)
                .append('\t').append(marker.ownerEpoch).append('\t').append(marker.invocationId.orEmpty())
                .append('\t').append(marker.receiptCursor?.toString().orEmpty())
                .append('\t').append(marker.evidenceCursor?.toString().orEmpty())
                .append('\t').append(marker.taskStatus.name).append('\t').append(marker.committedAtMs).append('\n')
        }
    }.toByteArray(Charsets.UTF_8)

    // Only reclaim names this store could have emitted, and only when their
    // content also verifies. Never remove unknown files or follow symlinks.
    private fun cleanUnreferencedShards(keep: Set<String>) {
        deferredCleanup = false
        val budget = ReadBudget(MAX_RESTORE_BYTES)
        try {
            Files.newDirectoryStream(directory.toPath(), "*.task").use { entries ->
                var candidates = 0
                for (entry in entries) {
                    val key = entry.fileName.toString().removeSuffix(".task")
                    if (key in keep || !HASH.matches(key) || !Files.isRegularFile(entry, NOFOLLOW_LINKS)) continue
                    val size = Files.size(entry)
                    if (size > MAX_SHARD_BYTES) continue
                    if (++candidates > MAX_CLEANUP_CANDIDATES || !budget.canConsume(size)) {
                        deferredCleanup = true
                        break
                    }
                    budget.consume(size)
                    val bytes = readBounded(entry.toFile(), MAX_SHARD_BYTES)
                    if (hash(bytes) == key &&
                        SessionCodec.decode(bytes.toString(Charsets.UTF_8))?.sessions?.size == 1) {
                        Files.deleteIfExists(entry)
                    }
                }
            }
        } catch (_: IOException) {
            // The index was already replaced. A reclamation error doesn't
            // invalidate the committed generation; retry on a later save.
            deferredCleanup = true
        }
    }

    private fun ownedWritePayload(): File {
        val parent = file.absoluteFile.parentFile ?: throw IOException("Session store has no parent directory")
        val marker = File(writeStage, "owner")
        val expected = "KRONO session write stage v1:" + file.name
        if (!Files.exists(writeStage.toPath(), NOFOLLOW_LINKS)) {
            val claim = Files.createTempDirectory(parent.toPath(), file.name + ".write-claim-").toFile()
            val anchor = File(claim, "owner")
            try {
                FileOutputStream(anchor).use { out ->
                    out.write(expected.toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                syncDirectory(claim)
                Files.move(claim.toPath(), writeStage.toPath(), StandardCopyOption.ATOMIC_MOVE)
                syncDirectory(parent)
            } finally {
                Files.deleteIfExists(anchor.toPath())
                Files.deleteIfExists(claim.toPath())
            }
        }
        if (!Files.isDirectory(writeStage.toPath(), NOFOLLOW_LINKS) ||
            !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) ||
            String(readBounded(marker, 1024), Charsets.UTF_8) != expected) {
            throw IOException("Unrecognized session staging directory")
        }
        val payload = File(writeStage, "payload.tmp")
        // atomicWrite always runs under the store owner lock. A previous
        // process cannot still be writing this payload while we reclaim it.
        if (Files.exists(payload.toPath(), NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(payload.toPath(), NOFOLLOW_LINKS))
                throw IOException("Unrecognized session staging payload")
            Files.delete(payload.toPath())
        }
        return payload
    }

    private fun syncDirectory(target: File) {
        // Windows FileChannel cannot open a directory. Retain file fsync and
        // atomic move on that host; Android never bypasses directory fsync.
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
            FileChannel.open(target.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val staging = ownedWritePayload()
        try {
            onWrite(target.name, WritePhase.BEFORE_WRITE)
            FileOutputStream(staging).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            onWrite(target.name, WritePhase.AFTER_SYNC)
            Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncDirectory(target.absoluteFile.parentFile ?: throw IOException("No session target parent"))
            cachedCatalogs.remove(target)
            if (target == file || target == backup || target == recoveryDeletions || target == pendingDeletions) {
                cachedLayout = null
            }
            onWrite(target.name, WritePhase.AFTER_RENAME)
        } finally {
            Files.deleteIfExists(staging.toPath())
        }
    }

    private fun <T> locked(action: () -> T): T = synchronized(processLock) {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("无法创建会话目录")
        }
        RandomAccessFile(lockFile, "rw").use { handle ->
            handle.channel.lock().use { action() }
        }
    }

    private companion object {
        const val HEADER = "task-index-v1"
        const val MAX_CLEANUP_CANDIDATES = 24
        const val MAX_SESSIONS = 1_024
        const val MAX_RECOVERY_PAGE = 32
        const val MAX_LEGACY_META_LINE = 16 * 1_024
        const val LEGACY_WRAPPER_LIMIT = 8 * 1_024
        const val MAX_ID_CHARS = 1_024
        const val MAX_LEGACY_MIGRATION_BYTES = 64L * 1024 * 1024
        const val MAX_INDEX_BYTES = 8 * 1024 * 1024
        const val MAX_PROJECTION_MARKER_BYTES = 128 * 1024
        const val PROJECTION_HEADER = "session-projection-v1"
        const val PROJECTION_FIELDS = 9
        const val MAX_SHARD_BYTES = 4 * 1024 * 1024
        const val MAX_RESTORE_BYTES = 16L * 1024 * 1024
        val HASH = Regex("[A-Za-z0-9_-]{43}")
        // FileLock 负责进程之间的互斥。同 JVM 内先串行，避免 OverlappingFileLockException。
        val processLock = Any()
    }
}
