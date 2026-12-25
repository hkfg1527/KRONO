package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression guard for the production lifetime of the durable IPC owner generation. */
class PersistentIpcOwnerGenerationProductionWiringTest {
    private val dependencies = readProjectFile(
        "src/main/java/com/example/myapplication/agent/RuntimeDependencies.kt",
    )
    private val service = readProjectFile(
        "src/main/java/com/example/myapplication/agent/runtime/ipc/RuntimeWorkerService.kt",
    )

    @Test
    fun runtimeDependenciesCreatesJournalFromPersistedOwnerGeneration() {
        assertTrue(
            "owner generation must be persisted and used as the receipt-journal owner",
            dependencies.contains("PersistentIpcOwnerGenerationStore(File(app.filesDir, \"ipc-owner-generation\"))") &&
                dependencies.contains("val generation = ipcOwnerGenerationStore.advance()") &&
                dependencies.contains("File(app.filesDir, \"ipc-receipts-\$generation\")"),
        )
    }

    @Test
    fun serviceAcquiresExclusiveOwnerLockBeforeOpeningItsReceiptJournal() {
        val lock = service.indexOf("RuntimeOwnerLock.acquire(filesDir)")
        val journal = service.indexOf("dependencies.openIpcReceiptJournalForOwner()")
        assertTrue("owner lock must precede durable generation advance", lock >= 0 && journal > lock)
    }

    @Test
    fun finishingOwnerReleasesTheCachedJournalBeforeAnotherServiceOwnerStarts() {
        val start = service.indexOf("private fun finishOwner()")
        val end = service.indexOf("override fun onDestroy()", start)
        assertTrue("finishOwner() must be present", start >= 0 && end > start)
        val finish = service.substring(start, end)
        val ownerRelease = finish.indexOf("finishThenRelease")
        val journalRelease = if (ownerRelease >= 0) {
            finish.indexOf("dependencies.releaseIpcReceiptJournalForOwner(", ownerRelease)
        } else -1
        assertTrue(
            "a restarted Service in the same app process must not reuse the previous owner's journal",
            ownerRelease >= 0 && journalRelease > ownerRelease,
        )
    }
}
