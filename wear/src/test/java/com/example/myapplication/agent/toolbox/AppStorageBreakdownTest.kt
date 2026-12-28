package com.example.myapplication.agent.toolbox

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppStorageBreakdownTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun categorizesKronoFilesAndCacheSortedWithFractionsAndLargestFive() {
        val filesDir = temp.newFolder("files")
        val cacheDir = temp.newFolder("cache")

        writeSized(File(filesDir, "sessions.txt"), 100)
        writeSized(File(filesDir, "sessions.txt.tasks/t1"), 400)
        writeSized(File(filesDir, "task-checkpoints.tsv"), 200)
        writeSized(File(filesDir, "harness-events.log"), 150)
        writeSized(File(filesDir, "audit.jsonl"), 300)
        writeSized(File(filesDir, "owner-artifacts/report.bin"), 250)
        writeSized(File(filesDir, "workspace/scripts/sync.sh"), 50)
        writeSized(File(filesDir, "memory-writer.lock"), 20)
        writeSized(File(filesDir, "console_drafts/draft1.bin"), 80)
        writeSized(File(filesDir, "local-terminal/history"), 10)
        writeSized(File(cacheDir, "payload-1.tmp"), 350)
        writeSized(File(cacheDir, "payload-2.tmp"), 90)

        val report = AppStorageBreakdown().scan(filesDir, cacheDir)
        assertFalse(report.truncated)
        assertEquals(12, report.totalFiles)
        assertEquals(2000L, report.totalBytes)

        val byCat = report.categories.associateBy { it.category }
        assertEquals(500L, byCat[StorageCategory.SESSIONS]?.bytes)
        assertEquals(2, byCat[StorageCategory.SESSIONS]?.fileCount)
        assertEquals(0.25, byCat[StorageCategory.SESSIONS]!!.fraction, 1e-6)
        assertEquals(200L, byCat[StorageCategory.CHECKPOINTS]?.bytes)
        assertEquals(150L, byCat[StorageCategory.HARNESS_EVENTS]?.bytes)
        assertEquals(300L, byCat[StorageCategory.AUDIT_JOURNAL]?.bytes)
        assertEquals(250L, byCat[StorageCategory.ARTIFACTS]?.bytes)
        assertEquals(50L, byCat[StorageCategory.SCRIPTS]?.bytes)
        assertEquals(20L, byCat[StorageCategory.MEMORY]?.bytes)
        assertEquals(80L, byCat[StorageCategory.CONSOLE_DRAFTS]?.bytes)
        assertEquals(440L, byCat[StorageCategory.CACHE]?.bytes)
        assertEquals(10L, byCat[StorageCategory.OTHER]?.bytes)

        // Sorted descending by bytes.
        assertEquals(StorageCategory.SESSIONS, report.categories.first().category)
        assertEquals(StorageCategory.OTHER, report.categories.last().category)

        // Top 5 largest files using relative names.
        assertEquals(5, report.largestFiles.size)
        assertEquals(
            listOf(
                "sessions.txt.tasks/t1",
                "cache/payload-1.tmp",
                "audit.jsonl",
                "owner-artifacts/report.bin",
                "task-checkpoints.tsv",
            ),
            report.largestFiles.map { it.relativePath },
        )
    }

    @Test
    fun missingOrEmptyDirectoriesReturnEmptyReport() {
        val missing = File(temp.root, "does-not-exist")
        val report = AppStorageBreakdown().scan(missing, null)
        assertEquals(0L, report.totalBytes)
        assertEquals(0, report.totalFiles)
        assertTrue(report.categories.isEmpty())
        assertTrue(report.largestFiles.isEmpty())
        assertFalse(report.truncated)
    }

    @Test
    fun enforcesMaxFilesCapAndSetsTruncatedFlag() {
        val filesDir = temp.newFolder("many-files")
        repeat(10) { i ->
            writeSized(File(filesDir, "sessions/s$i.dat"), 100)
        }
        val report = AppStorageBreakdown(maxFilesScanned = 4).scan(filesDir)
        assertTrue(report.truncated)
        assertEquals(4, report.totalFiles)
        assertEquals(400L, report.totalBytes)
    }

    @Test
    fun enforcesMaxDepthCapAndSetsTruncatedFlag() {
        val filesDir = temp.newFolder("deep")
        writeSized(File(filesDir, "a/b/shallow.txt"), 100) // depth 3
        writeSized(File(filesDir, "a/b/c/d/too-deep.txt"), 999) // depth 5

        val report = AppStorageBreakdown(maxDepth = 3).scan(filesDir)
        assertTrue(report.truncated)
        assertEquals(1, report.totalFiles)
        assertEquals(100L, report.totalBytes)
        assertEquals(listOf("a/b/shallow.txt"), report.largestFiles.map { it.relativePath })
    }

    @Test
    fun skipsNestedCacheDirDoubleCounting() {
        val filesDir = temp.newFolder("root")
        val nestedCache = File(filesDir, "cache")
        writeSized(File(filesDir, "sessions.txt"), 100)
        writeSized(File(nestedCache, "blob.bin"), 200)

        val report = AppStorageBreakdown().scan(filesDir, nestedCache)
        assertEquals(2, report.totalFiles)
        assertEquals(300L, report.totalBytes)
        val byCat = report.categories.associateBy { it.category }
        assertEquals(200L, byCat[StorageCategory.CACHE]?.bytes)
        assertEquals(1, byCat[StorageCategory.CACHE]?.fileCount)
    }

    @Test
    fun skipsSymbolicLinksWhenSupportedByHost() {
        val filesDir = temp.newFolder("sym-root")
        val outside = temp.newFolder("outside")
        val realFile = writeSized(File(filesDir, "sessions.txt"), 100)
        val externalFile = writeSized(File(outside, "huge.bin"), 10_000)

        val fileLink = File(filesDir, "link-file.bin").toPath()
        val dirLink = File(filesDir, "link-dir").toPath()
        try {
            Files.createSymbolicLink(fileLink, externalFile.toPath())
            Files.createSymbolicLink(dirLink, outside.toPath())
        } catch (_: Exception) {
            Assume.assumeTrue("Symbolic link creation requires elevated privileges on this host", false)
            return
        }

        val report = AppStorageBreakdown().scan(filesDir)
        assertEquals(1, report.totalFiles)
        assertEquals(realFile.length(), report.totalBytes)
        assertEquals(listOf("sessions.txt"), report.largestFiles.map { it.relativePath })
    }

    @Test
    fun categorizeCoversRemainingKnownMappings() {
        val scanner = AppStorageBreakdown()
        assertEquals(StorageCategory.SESSIONS, scanner.categorize("sessions.txt.bak"))
        assertEquals(StorageCategory.CHECKPOINTS, scanner.categorize("unresolved-invocation-manifests.tsv"))
        assertEquals(StorageCategory.HARNESS_EVENTS, scanner.categorize("harness-events.log.1"))
        assertEquals(StorageCategory.AUDIT_JOURNAL, scanner.categorize("ipc-receipts-4/journal"))
        assertEquals(StorageCategory.ARTIFACTS, scanner.categorize("task-workspaces-v1/abc/out.bin"))
        assertEquals(StorageCategory.ARTIFACTS, scanner.categorize("diagnostics/bundle.zip"))
        assertEquals(StorageCategory.SCRIPTS, scanner.categorize("workspace\\scripts\\tool.sh"))
        assertEquals(StorageCategory.MEMORY, scanner.categorize("memory/notes.txt"))
        assertEquals(StorageCategory.CONSOLE_DRAFTS, scanner.categorize("draft-images/img1.png"))
        assertEquals(StorageCategory.CACHE, scanner.categorize("anything", isCache = true))
        assertEquals(StorageCategory.OTHER, scanner.categorize("workspace/notes.txt"))
    }

    private fun writeSized(file: File, sizeBytes: Int): File {
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(sizeBytes))
        return file
    }
}
