package com.example.myapplication.agent.toolbox

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

/** Known KRONO private storage buckets under `filesDir` and `cacheDir`. */
enum class StorageCategory(val id: String) {
    SESSIONS("sessions"),
    CHECKPOINTS("checkpoints"),
    HARNESS_EVENTS("harness_events"),
    AUDIT_JOURNAL("audit_journal"),
    ARTIFACTS("artifacts"),
    SCRIPTS("scripts"),
    MEMORY("memory"),
    CONSOLE_DRAFTS("console_drafts"),
    CACHE("cache"),
    OTHER("other"),
}

/** Aggregated usage for a single [StorageCategory]. */
data class StorageCategoryUsage(
    val category: StorageCategory,
    val bytes: Long,
    val fileCount: Int,
    val fraction: Double,
)

/** Metadata-only entry describing one of the largest scanned files. */
data class LargeFileEntry(
    val relativePath: String,
    val category: StorageCategory,
    val bytes: Long,
)

/** Result of scanning app-private directories within strict file-count and depth caps. */
data class AppStorageReport(
    val categories: List<StorageCategoryUsage>,
    val totalBytes: Long,
    val totalFiles: Int,
    val largestFiles: List<LargeFileEntry>,
    val truncated: Boolean,
)

/**
 * Bounded, symlink-safe directory usage scanner for KRONO's app-private storage.
 *
 * Reads only directory listings and file sizes (never file contents), skips symbolic links,
 * and stops early with `truncated = true` when [maxFilesScanned] or [maxDepth] is reached.
 */
class AppStorageBreakdown(
    private val maxFilesScanned: Int = MAX_FILES_SCANNED,
    private val maxDepth: Int = MAX_DEPTH,
    private val maxLargestFiles: Int = MAX_LARGEST_FILES,
) {
    init {
        require(maxFilesScanned >= 1) { "maxFilesScanned must be >= 1" }
        require(maxDepth >= 0) { "maxDepth must be >= 0" }
        require(maxLargestFiles >= 0) { "maxLargestFiles must be >= 0" }
    }

    /**
     * Scans [filesDir] and optional [cacheDir], deduplicating if [cacheDir] resides inside [filesDir].
     */
    fun scan(filesDir: File, cacheDir: File? = null): AppStorageReport {
        val state = ScanState()
        val cacheCanonical = cacheDir?.let(::safeRealPathOrNull)

        scanRoot(
            root = filesDir,
            prefix = "",
            isCache = false,
            skipCanonicalDir = cacheCanonical,
            state = state,
        )
        if (cacheDir != null && !state.truncated) {
            scanRoot(
                root = cacheDir,
                prefix = "cache/",
                isCache = true,
                skipCanonicalDir = null,
                state = state,
            )
        }

        val totalBytes = state.bytesByCategory.values.sum()
        val categories = state.countsByCategory.keys
            .union(state.bytesByCategory.keys)
            .map { category ->
                val bytes = state.bytesByCategory[category] ?: 0L
                val count = state.countsByCategory[category] ?: 0
                val fraction = if (totalBytes > 0L) bytes.toDouble() / totalBytes.toDouble() else 0.0
                StorageCategoryUsage(
                    category = category,
                    bytes = bytes,
                    fileCount = count,
                    fraction = fraction,
                )
            }
            .sortedWith(
                compareByDescending<StorageCategoryUsage> { it.bytes }
                    .thenByDescending { it.fileCount }
                    .thenBy { it.category.id },
            )

        return AppStorageReport(
            categories = categories,
            totalBytes = totalBytes,
            totalFiles = state.totalFiles,
            largestFiles = state.largest.toList(),
            truncated = state.truncated,
        )
    }

    /**
     * Maps a normalized path relative to `filesDir` (or `cacheDir` when [isCache] is true)
     * onto a KRONO [StorageCategory].
     */
    fun categorize(relativePath: String, isCache: Boolean = false): StorageCategory {
        if (isCache) return StorageCategory.CACHE
        val normalized = relativePath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return StorageCategory.OTHER
        val segments = normalized.split('/')
        val top = segments[0]
        val second = segments.getOrNull(1)

        return when {
            top == "cache" -> StorageCategory.CACHE
            top == "sessions" || top == "sessions.txt" || top.startsWith("sessions.txt.") ||
                top.startsWith("sessions-") || top.startsWith("sessions_") -> StorageCategory.SESSIONS

            top == "checkpoints" || top == "task-checkpoints.tsv" ||
                top.startsWith("task-checkpoints.") || top.startsWith("task-checkpoints-") ||
                top == "unresolved-invocation-manifests.tsv" ||
                top.startsWith("unresolved-invocation-manifests.") -> StorageCategory.CHECKPOINTS

            top == "harness_events" || top == "harness-events" ||
                top == "harness-events.log" || top.startsWith("harness-events.") -> StorageCategory.HARNESS_EVENTS

            top == "audit_journal" || top == "audit-journal" ||
                top == "audit.jsonl" || top.startsWith("audit.jsonl.") ||
                top.startsWith("ipc-receipts-") || top.startsWith("ipc-owner-generation") -> StorageCategory.AUDIT_JOURNAL

            top == "artifacts" || top == "owner-artifacts" ||
                top == "task-workspaces-v1" || top == "diagnostics" -> StorageCategory.ARTIFACTS

            top == "scripts" || (top == "workspace" && second == "scripts") -> StorageCategory.SCRIPTS

            top == "memory" || top.startsWith("memory-") ||
                top.startsWith("memory_") || top.startsWith("memory.") -> StorageCategory.MEMORY

            top == "console_drafts" || top == "console-drafts" ||
                top == "drafts" || top == "chat-drafts" || top == "draft-images" -> StorageCategory.CONSOLE_DRAFTS

            else -> StorageCategory.OTHER
        }
    }

    private fun scanRoot(
        root: File,
        prefix: String,
        isCache: Boolean,
        skipCanonicalDir: String?,
        state: ScanState,
    ) {
        val rootPath = root.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(rootPath)) return
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) return

        val canonicalRoot = safeRealPathOrNull(root) ?: return
        if (skipCanonicalDir != null && canonicalRoot == skipCanonicalDir) return
        if (!state.visitedDirs.add(canonicalRoot)) return

        // Iterative DFS avoids call-stack exhaustion while honoring maxDepth strictly.
        data class DirFrame(val dir: File, val relativePrefix: String, val depth: Int)
        val stack = ArrayDeque<DirFrame>()
        stack.addLast(DirFrame(root, "", 0))

        while (stack.isNotEmpty()) {
            val frame = stack.removeLast()
            val children = try {
                frame.dir.listFiles()
            } catch (_: SecurityException) {
                null
            } ?: continue
            children.sortBy { it.name }

            for (child in children) {
                if (state.totalFiles >= maxFilesScanned) {
                    state.truncated = true
                    return
                }
                val childPath = child.toPath()
                if (Files.isSymbolicLink(childPath)) continue

                val childRel = if (frame.relativePrefix.isEmpty()) {
                    child.name
                } else {
                    "${frame.relativePrefix}/${child.name}"
                }

                val isDir = try {
                    Files.isDirectory(childPath, LinkOption.NOFOLLOW_LINKS)
                } catch (_: SecurityException) {
                    continue
                }

                if (isDir) {
                    val canonicalChild = safeRealPathOrNull(child) ?: continue
                    if (skipCanonicalDir != null && canonicalChild == skipCanonicalDir) continue
                    if (!state.visitedDirs.add(canonicalChild)) continue
                    val nextDepth = frame.depth + 1
                    if (nextDepth > maxDepth) {
                        val hasEntries = try {
                            child.list()?.isNotEmpty() == true
                        } catch (_: SecurityException) {
                            false
                        }
                        if (hasEntries) {
                            state.truncated = true
                        }
                        continue
                    }
                    stack.addLast(DirFrame(child, childRel, nextDepth))
                } else if (isRegularFileNoFollow(childPath)) {
                    val sizeBytes = try {
                        Files.size(childPath).coerceAtLeast(0L)
                    } catch (_: IOException) {
                        continue
                    } catch (_: SecurityException) {
                        continue
                    }
                    val category = categorize(childRel, isCache = isCache)
                    state.totalFiles++
                    state.bytesByCategory[category] = (state.bytesByCategory[category] ?: 0L) + sizeBytes
                    state.countsByCategory[category] = (state.countsByCategory[category] ?: 0) + 1
                    state.recordLargest(
                        LargeFileEntry(
                            relativePath = prefix + childRel,
                            category = category,
                            bytes = sizeBytes,
                        ),
                    )
                }
            }
        }
    }

    private fun isRegularFileNoFollow(path: java.nio.file.Path): Boolean = try {
        Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
    } catch (_: SecurityException) {
        false
    }

    private fun safeRealPathOrNull(file: File): String? = try {
        file.toPath().toRealPath(LinkOption.NOFOLLOW_LINKS).toString()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private inner class ScanState {
        val visitedDirs = HashSet<String>()
        val bytesByCategory = LinkedHashMap<StorageCategory, Long>()
        val countsByCategory = LinkedHashMap<StorageCategory, Int>()
        val largest = ArrayList<LargeFileEntry>(maxLargestFiles + 1)
        var totalFiles = 0
        var truncated = false

        fun recordLargest(entry: LargeFileEntry) {
            if (maxLargestFiles == 0) return
            largest.add(entry)
            largest.sortWith(
                compareByDescending<LargeFileEntry> { it.bytes }
                    .thenBy { it.relativePath },
            )
            if (largest.size > maxLargestFiles) {
                largest.removeAt(largest.lastIndex)
            }
        }
    }

    companion object {
        const val MAX_FILES_SCANNED = 5000
        const val MAX_DEPTH = 6
        const val MAX_LARGEST_FILES = 5
    }
}
