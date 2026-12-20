package com.example.myapplication.agent.extensions

import com.example.myapplication.agent.ExtensionKind
import com.example.myapplication.agent.ExtensionState
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

internal data class ExtensionArtifact(
    val kind: ExtensionKind,
    val version: String,
    val abi: String,
    val archiveBytes: Long,
    val sha256: String,
    val entryPoint: String,
    val source: URI? = null,
) {
    init {
        require(VERSION.matches(version) && abi in SupportedAbis)
        require(archiveBytes in 1..MaxArchive && HASH.matches(sha256))
        require(validPath(entryPoint) && entryPoint != PackageManifest)
        require(source == null || source.scheme == "https" && source.host != null &&
            source.rawUserInfo == null && source.rawQuery == null && source.rawFragment == null &&
            source.port in setOf(-1, 443) && source.rawPath.startsWith("/") &&
            source.rawPath.length in 2..480 && source.normalize() == source)
    }

    internal val manifest: String
        get() = "KRONO-EXTENSION-1\t${kind.name}\t$version\t$abi\t$entryPoint\n"
}

internal object ExtensionCatalog {
    /** Only app-bundled assets may supply pins; never parse pins obtained with the user's archive. */
    fun parse(input: InputStream): List<ExtensionArtifact> {
        val raw = input.readAtMost(16_385)
        require(raw.size <= 16_384)
        val lines = raw.toString(Charsets.US_ASCII).lineSequence().iterator()
        require(lines.hasNext())
        val catalog = lines.next()
        require(catalog in setOf("KRONO-EXTENSION-CATALOG-1", "KRONO-EXTENSION-CATALOG-2"))
        val urls = catalog.endsWith("-2")
        val artifacts = lines.asSequence().filter { it.isNotBlank() }.map { line ->
            val p = line.split('\t')
            require(p.size == if (urls) 7 else 6)
            ExtensionArtifact(ExtensionKind.valueOf(p[0]), p[1], p[2], p[3].toLong(), p[4], p[5],
                p.getOrNull(6)?.takeIf { it.isNotEmpty() }?.let(::URI))
        }.toList()
        require(artifacts.size <= 24 && uniquePins(artifacts))
        return artifacts
    }
}

internal enum class InstallResult { INSTALLED, UNAVAILABLE, INVALID, DOWNGRADE, IO_ERROR, COMMIT_UNCERTAIN }

internal data class InstalledExtension(
    val state: ExtensionState,
    val version: String? = null,
    val entryPoint: File? = null,
)

internal class VerifiedExtensionRead internal constructor(
    val version: String,
    private val authorized: () -> Boolean,
    private val hash: () -> String,
) : AutoCloseable {
    private var active = true
    @Synchronized fun entryFingerprint(): String {
        if (!active || !authorized()) throw IOException("Extension read permission revoked")
        return hash().also { if (!authorized()) throw IOException("Extension read permission revoked") }
    }
    @Synchronized override fun close() { active = false }
}

internal enum class ExtensionPreflightReason {
    NO_PROCESS_ABI, NO_PIN, NOT_INSTALLED, INTEGRITY_INVALID, VERIFIED_PACKAGE_ONLY
}
internal data class ExtensionPreflight(
    val kind: ExtensionKind,
    val processAbi: String?,
    val state: ExtensionState,
    val installedVersion: String?,
    val offeredVersion: String?,
    val offeredArchiveBytes: Long?,
    val downloadHost: String?,
    val canImportPinned: Boolean,
    val canDownloadPinned: Boolean,
    val reason: ExtensionPreflightReason,
)

internal data class TrustedExtensionRelease(
    val kind: ExtensionKind, val version: String, val source: URI, val bytes: Long,
)

/** Publishes only immutable build-pinned packages. Never grants execution authority. */
internal class ExtensionInstaller(
    private val root: File,
    trustedArtifacts: List<ExtensionArtifact>,
    supportedAbis: List<String>,
    private val beforePublish: () -> Unit = {},
    private val directorySync: DirectorySync = DirectorySync.host,
) {
    private val abi = supportedAbis.firstOrNull()?.takeIf { it in SupportedAbis }
    private val artifacts = trustedArtifacts.toList().also { require(uniquePins(it)) }
    private data class Record(val artifact: ExtensionArtifact, val directory: File)
    private data class Payload(val path: String, val bytes: Long, val sha256: String)

    /** Bounded, synchronous read lease for an already authorized owner review.
     * Gross installs/recovery use the same process and OS file lock, so a
     * provider cannot publish a different generation halfway through this read.
     * Deliberately does not grant the caller a raw program path to execute. */
    internal fun <T> withVerifiedReadLease(kind: ExtensionKind, authorized: () -> Boolean,
        read: (VerifiedExtensionRead) -> T): T? {
        if (!hasPins(kind) || !authorized()) return null
        return locked {
            recover(kind)
            val record = readRecord(kind) ?: return@locked null
            checkInstalled(record)
            if (!authorized()) return@locked null
            val entry = File(record.directory, "payload/" + record.artifact.entryPoint)
            val lease = VerifiedExtensionRead(record.artifact.version, authorized) {
                Files.newInputStream(entry.toPath(), NOFOLLOW_LINKS).use { source ->
                    copyAndHash(source, null, MaxEntry) {
                        if (!authorized()) throw IOException("Extension read permission revoked")
                    }.second
                }
            }
            try { read(lease) } finally { lease.close() }
        }
    }

    fun hasPins(kind: ExtensionKind): Boolean = artifacts.any { it.kind == kind && it.abi == abi }

    fun trustedRelease(kind: ExtensionKind): TrustedExtensionRelease? =
        artifacts.filter { it.kind == kind && it.abi == abi && it.source != null }
            .maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
            ?.let { TrustedExtensionRelease(it.kind, it.version, checkNotNull(it.source), it.archiveBytes) }

    /** Diagnostic only: it never returns an entry point or grants execution. */
    fun preflight(kind: ExtensionKind): ExtensionPreflight {
        val pinned = artifacts.filter { it.kind == kind && it.abi == abi }
        val installed = inspect(kind)
        val offered = pinned.maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
        val download = trustedRelease(kind)
        val reason = when {
            abi == null -> ExtensionPreflightReason.NO_PROCESS_ABI
            pinned.isEmpty() -> ExtensionPreflightReason.NO_PIN
            installed.state == ExtensionState.INVALID -> ExtensionPreflightReason.INTEGRITY_INVALID
            installed.state != ExtensionState.VERIFIED -> ExtensionPreflightReason.NOT_INSTALLED
            else -> ExtensionPreflightReason.VERIFIED_PACKAGE_ONLY
        }
        return ExtensionPreflight(kind, abi, installed.state, installed.version,
            offered?.version, offered?.archiveBytes, download?.source?.host,
            pinned.isNotEmpty(), download != null, reason)
    }

    fun inspect(kind: ExtensionKind): InstalledExtension {
        if (!hasPins(kind)) return InstalledExtension(ExtensionState.UNAVAILABLE)
        return try {
            locked {
                recover(kind)
                val record = readRecord(kind) ?: return@locked InstalledExtension(ExtensionState.UNAVAILABLE)
                checkInstalled(record)
                InstalledExtension(ExtensionState.VERIFIED, record.artifact.version,
                    File(record.directory, "payload/" + record.artifact.entryPoint))
            }
        } catch (_: Exception) {
            InstalledExtension(ExtensionState.INVALID)
        }
    }

    fun importArchive(kind: ExtensionKind, bytes: InputStream): InstallResult {
        val candidates = artifacts.filter { it.kind == kind && it.abi == abi }
        return importPinned(kind, bytes, candidates)
    }

    fun importRelease(release: TrustedExtensionRelease, bytes: InputStream, checkpoint: () -> Unit): InstallResult {
        if (release != trustedRelease(release.kind)) return InstallResult.UNAVAILABLE
        val candidates = artifacts.filter { it.kind == release.kind && it.abi == abi && it.version == release.version &&
            it.source == release.source && it.archiveBytes == release.bytes }
        return importPinned(release.kind, bytes, candidates, checkpoint)
    }

    private fun importPinned(kind: ExtensionKind, bytes: InputStream, candidates: List<ExtensionArtifact>,
        checkpoint: () -> Unit = {}): InstallResult {
        if (candidates.isEmpty()) return InstallResult.UNAVAILABLE
        return try {
            locked {
                recover(kind)
                install(kind, bytes, candidates, checkpoint)
            }
        } catch (_: InvalidPackage) {
            InstallResult.INVALID
        } catch (_: IOException) {
            InstallResult.IO_ERROR
        } catch (_: SecurityException) {
            InstallResult.IO_ERROR
        }
    }

    private fun install(kind: ExtensionKind, bytes: InputStream, candidates: List<ExtensionArtifact>,
        checkpoint: () -> Unit): InstallResult {
        checkpoint()
        val stage = Files.createTempDirectory(root.toPath(), ".stage-").toFile()
        var moved: File? = null
        var switched = false
        try {
            val archive = File(stage, "package.zip")
            val hash = FileOutputStream(archive).use {
                copyAndHash(bytes, it, candidates.maxOf { a -> a.archiveBytes }, checkpoint)
            }
            val artifact = candidates.singleOrNull { it.archiveBytes == hash.first && it.sha256 == hash.second }
                ?: return InstallResult.INVALID

            val oldRecord = readRecord(kind)
            if (oldRecord != null && compareVersions(oldRecord.artifact.version, artifact.version) > 0) {
                return InstallResult.DOWNGRADE
            }
            val packageRoot = File(stage, "unpacked").apply { makeDirectory() }
            val payloadRoot = File(packageRoot, "payload").apply { makeDirectory() }
            val entries = try {
                validateArchive(archive, payloadRoot, artifact, checkpoint)
            } catch (e: java.util.zip.ZipException) {
                throw InvalidPackage()
            } catch (e: IllegalArgumentException) {
                throw InvalidPackage()
            }

            writeSynced(File(packageRoot, "record"), buildString {
                appendLine(artifact.sha256)
                entries.sortedBy { it.path }.forEach { appendLine("${it.path}\t${it.bytes}\t${it.sha256}") }
            })
            // Sync the complete tree before any pointer can refer to it.
            Files.walk(packageRoot.toPath()).use { paths ->
                paths.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }
                    .sorted(Comparator.reverseOrder()).forEach {
                        directorySync.sync(it.toFile(), DirectorySyncPoint.PACKAGE_TREE)
                    }
            }
            moved = File(root, "${kind.name.lowercase()}-${UUID.randomUUID()}")
            Files.move(packageRoot.toPath(), moved.toPath(), ATOMIC_MOVE)
            val pointerNext = File(stage, "active")
            writeSynced(pointerNext, moved.name + "\n")
            beforePublish()
            checkpoint()
            // A durable journal names the only two generations eligible for recovery.
            // It must precede the pointer swap; retain both generations on uncertain commit.
            val transaction = journal(kind)
            val journalNext = File(stage, "journal")
            writeSynced(journalNext, (oldRecord?.directory?.name ?: "-") + "\n" + moved.name + "\n")
            Files.move(journalNext.toPath(), transaction.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            directorySync.sync(root, DirectorySyncPoint.PREPARE_POINTER)
            Files.move(pointerNext.toPath(), pointer(kind).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            switched = true
            try {
                directorySync.sync(root, DirectorySyncPoint.COMMIT_POINTER)
            } catch (_: IOException) {
                return InstallResult.COMMIT_UNCERTAIN
            } catch (_: SecurityException) {
                return InstallResult.COMMIT_UNCERTAIN
            }
            // Active is now durable. Cleanup errors must not erase it or masquerade as a failed install.
            retireJournal(transaction, oldRecord?.directory)
            return InstallResult.INSTALLED
        } finally {
            if (!switched) {
                runCatching { Files.deleteIfExists(journal(kind).toPath()) }
                moved?.let(::removeTree)
            }
            removeTree(stage)
        }
    }

    private fun validateArchive(archive: File, out: File, artifact: ExtensionArtifact,
        checkpoint: () -> Unit): List<Payload> {
        val central = RestrictedZip.list(archive)
        val records = mutableListOf<Payload>()
        var total = 0L
        var manifestSeen = false
        var targetSeen = false
        ZipFile(archive).use { zip ->
            val archiveEntries = zip.entries().asSequence().toList()
            need(archiveEntries.map { it.name } == central.map { it.name })
            for ((entry, metadata) in archiveEntries.zip(central)) {
                checkpoint()
                need(entry.size == metadata.size && entry.compressedSize == metadata.compressed && entry.crc == metadata.crc)
                val path = entry.name.removeSuffix("/")
                need(validPath(path))
                if (entry.isDirectory) {
                    need(entry.size == 0L && entry.crc == 0L)
                    Files.createDirectories(File(out, path).toPath())
                    continue
                }
                need(entry.size in 1..MaxEntry && total + entry.size <= MaxExpanded)
                total += entry.size
                if (path == PackageManifest) {
                    val want = artifact.manifest.toByteArray()
                    need(entry.size == want.size.toLong())
                    zip.getInputStream(entry).use { need(it.readAtMost(want.size + 1).contentEquals(want)) }
                    manifestSeen = true
                    continue
                }
                val file = File(out, path)
                Files.createDirectories(file.parentFile!!.toPath())
                need(!Files.exists(file.toPath(), NOFOLLOW_LINKS))
                val hash = zip.getInputStream(entry).use { input ->
                    FileOutputStream(file).use { output ->
                        copyAndHash(input, output, entry.size, checkpoint).also { output.fd.sync() }
                    }
                }
                need(hash.first == entry.size)
                val header = file.inputStream().use { it.readAtMost(64) }
                val isElf = header.size >= 4 && header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
                    header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()
                if (path == artifact.entryPoint) {
                    need(isElf)
                    targetSeen = true
                }
                if (isElf) validateElf(header, artifact.abi)
                records += Payload(path, hash.first, hash.second)
            }
        }
        need(manifestSeen && targetSeen)
        return records
    }

    private fun validateElf(header: ByteArray, abi: String) {
        val wide = abi == "arm64-v8a"
        val minimum = if (wide) 64 else 52
        fun u8(i: Int) = header[i].toInt() and 255
        fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        need(header.size >= minimum && u8(4) == (if (wide) 2 else 1) && u8(5) == 1 && u8(6) == 1)
        need(u16(16) in 2..3 && u16(18) == (if (wide) 183 else 40) &&
            u8(20) == 1 && u8(21) == 0 && u8(22) == 0 && u8(23) == 0 &&
            u16(if (wide) 52 else 40) == minimum)
    }

    private fun readRecord(kind: ExtensionKind): Record? =
        readPointerName(kind)?.let { readGeneration(kind, it) }

    private fun readPointerName(kind: ExtensionKind): String? {
        val p = pointer(kind)
        if (!Files.exists(p.toPath(), NOFOLLOW_LINKS)) return null
        return boundedText(p, 64).trimEnd('\n').also { generation(kind, it) }
    }

    private fun generation(kind: ExtensionKind, dirName: String): File {
        need(dirName.startsWith(kind.name.lowercase() + "-") && RunId.matches(dirName.substringAfter('-')))
        return File(root, dirName)
    }

    private fun readGeneration(kind: ExtensionKind, dirName: String): Record {
        val dir = generation(kind, dirName)
        need(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
        val recorded = boundedText(File(dir, "record"), MaxRecord)
        val pin = recorded.substringBefore('\n')
        val artifact = artifacts.singleOrNull { it.kind == kind && it.abi == abi && it.sha256 == pin }
            ?: throw InvalidPackage()
        return Record(artifact, dir)
    }

    private fun checkInstalled(record: Record) {
        val payloadDir = File(record.directory, "payload")
        need(Files.isDirectory(payloadDir.toPath(), NOFOLLOW_LINKS))
        val declared = boundedText(File(record.directory, "record"), MaxRecord).lineSequence().drop(1)
            .filter { it.isNotEmpty() }.map { line ->
                val p = line.split('\t')
                need(p.size == 3 && validPath(p[0]) && HASH.matches(p[2]))
                val length = p[1].toLongOrNull() ?: throw InvalidPackage()
                need(length in 1..MaxEntry)
                Payload(p[0], length, p[2])
            }.toList()
        val expected = declared.associateBy { it.path }.toMutableMap()
        need(expected.size == declared.size && expected.size <= MaxEntries &&
            declared.sumOf { it.bytes } <= MaxExpanded && record.artifact.entryPoint in expected)
        // No following links, and verify there are no undeclared files.
        Files.walk(payloadDir.toPath()).use { paths ->
            val nodes = paths.iterator()
            var visited = 0
            while (nodes.hasNext()) {
                val node = nodes.next()
                need(++visited <= MaxEntries * 12)
                if (Files.isDirectory(node, NOFOLLOW_LINKS)) continue
                need(Files.isRegularFile(node, NOFOLLOW_LINKS))
                val name = payloadDir.toPath().relativize(node).joinToString("/") { it.toString() }
                val spec = expected.remove(name) ?: throw InvalidPackage()
                need(Files.size(node) == spec.bytes)
                val hash = Files.newInputStream(node).use { copyAndHash(it, null, spec.bytes) }
                need(hash.first == spec.bytes && hash.second == spec.sha256)
            }
        }
        need(expected.isEmpty())
    }

    private fun pointer(kind: ExtensionKind) = File(root, "active-${kind.name.lowercase()}")

    private fun <T> locked(block: () -> T): T = synchronized(InstallLock) {
        if (!Files.exists(root.toPath(), NOFOLLOW_LINKS)) root.makeDirectory()
        need(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
        val lockFile = File(root, ".install-lock")
        need(!Files.isSymbolicLink(lockFile.toPath()))
        RandomAccessFile(lockFile, "rw").use { raf -> raf.channel.lock().use { block() } }
    }

    private fun boundedText(file: File, max: Int): String {
        need(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
        val raw = file.inputStream().use { it.readAtMost(max + 1) }
        need(raw.size <= max && raw.all { it in 0..127 })
        return raw.toString(Charsets.US_ASCII)
    }

    private fun journal(kind: ExtensionKind) = File(root, "pending-${kind.name.lowercase()}")

    /** The process/file lock excludes a concurrent installer while recovering. */
    private fun recover(kind: ExtensionKind) {
        // File names only; never follow a symlink or sweep arbitrary generation directories.
        Files.newDirectoryStream(root.toPath(), ".stage-*").use { dirs ->
            for (entry in dirs) {
                if (entry.fileName.toString().matches(Regex("\\.stage-[0-9]{1,24}"))) removeTree(entry.toFile())
            }
        }
        val pending = journal(kind)
        if (!Files.exists(pending.toPath(), NOFOLLOW_LINKS)) return
        val parts = boundedText(pending, 128).trimEnd('\n').split('\n')
        need(parts.size == 2 && parts[0] != parts[1])
        val previous = parts[0].takeUnless { it == "-" }
        previous?.let { generation(kind, it) }
        val next = parts[1]
        generation(kind, next)
        val observed = try { readPointerName(kind) } catch (_: InvalidPackage) { null }
        need(observed == null || observed == previous || observed == next)
        val chosen = when (observed) {
            next -> try {
                checkInstalled(readGeneration(kind, next))
                next
            } catch (_: InvalidPackage) { previous }
            else -> previous
        }
        chosen?.let { checkInstalled(readGeneration(kind, it)) }
        if (observed != chosen || (chosen == null && Files.exists(pointer(kind).toPath(), NOFOLLOW_LINKS))) {
            if (chosen == null) Files.deleteIfExists(pointer(kind).toPath())
            else {
                val draft = Files.createTempFile(root.toPath(), ".restore-", ".ptr").toFile()
                try {
                    writeSynced(draft, chosen + "\n")
                    Files.move(draft.toPath(), pointer(kind).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } finally { Files.deleteIfExists(draft.toPath()) }
            }
        }
        directorySync.sync(root, DirectorySyncPoint.RECOVERY)
        val obsolete = if (chosen == next) previous else next
        retireJournal(pending, obsolete?.let { generation(kind, it) })
    }

    private fun retireJournal(pending: File, obsolete: File?) {
        try {
            Files.deleteIfExists(pending.toPath())
            directorySync.sync(root, DirectorySyncPoint.RECOVERY)
        } catch (_: IOException) {
            return // Active is already durable; retain obsolete data if cleanup could not be confirmed.
        } catch (_: SecurityException) {
            return
        }
        obsolete?.let(::removeTree)
    }

    private fun writeSynced(file: File, data: String) = FileOutputStream(file).use { out ->
        out.write(data.toByteArray(Charsets.US_ASCII))
        out.fd.sync()
    }

    private fun File.makeDirectory() {
        if (!mkdir() && !Files.isDirectory(toPath(), NOFOLLOW_LINKS)) throw IOException("Cannot create install directory")
    }

    private fun removeTree(file: File) {
        runCatching {
            if (Files.exists(file.toPath(), NOFOLLOW_LINKS)) {
                Files.walk(file.toPath()).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }

    private companion object { val InstallLock = Any() }
}

private fun uniquePins(pins: List<ExtensionArtifact>): Boolean =
    pins.distinctBy { Triple(it.kind, it.abi, it.version) }.size == pins.size &&
        pins.distinctBy { Triple(it.kind, it.abi, it.sha256) }.size == pins.size

private fun compareVersions(a: String, b: String): Int {
    val x = a.split('.'); val y = b.split('.')
    for (i in x.indices) {
        val c = x[i].toInt().compareTo(y[i].toInt())
        if (c != 0) return c
    }
    return 0
}

internal fun validPath(path: String): Boolean =
    path.length in 1..180 && path.split('/').let { parts -> parts.size <= 12 && parts.all(Segment::matches) }

internal fun need(condition: Boolean) { if (!condition) throw InvalidPackage() }
internal class InvalidPackage : Exception()

private fun copyAndHash(input: InputStream, output: FileOutputStream?, max: Long,
    checkpoint: () -> Unit = {}): Pair<Long, String> {
    var total = 0L
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(16 * 1024)
    while (true) {
        checkpoint()
        val count = input.read(buffer)
        if (count < 0) break
        need(count > 0 && total <= max - count)
        total += count
        digest.update(buffer, 0, count)
        output?.write(buffer, 0, count)
    }
    return total to digest.digest().joinToString("") { "%02x".format(it) }
}

private val VERSION = Regex("(0|[1-9][0-9]{0,5})(\\.(0|[1-9][0-9]{0,5})){2}")
private val HASH = Regex("[0-9a-f]{64}")
private val RunId = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val Segment = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,89}")
private val SupportedAbis = setOf("arm64-v8a", "armeabi-v7a")
internal const val MaxEntries = 384
internal const val MaxArchive = 32L * 1024 * 1024
private const val MaxEntry = 24L * 1024 * 1024
private const val MaxExpanded = 64L * 1024 * 1024
private const val MaxRecord = MaxEntries * 300 + 100
private const val PackageManifest = "krono-extension.tsv"

/** Keep the API-30 compatibility build independent of newer InputStream helpers. */
internal fun InputStream.readAtMost(maximum: Int): ByteArray {
    val buffer = ByteArray(maximum)
    var length = 0
    while (length < maximum) {
        val added = read(buffer, length, maximum - length)
        if (added < 0) break
        need(added > 0)
        length += added
    }
    return if (length == maximum) buffer else buffer.copyOf(length)
}
