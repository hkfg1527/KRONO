package com.example.myapplication.agent.workspace

import java.io.File
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OwnerTaskArtifactTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun verifiedReadonlySnapshotNeedsExplicitDestinationAndDoesNotOverwrite() {
        val work = tmp.newFolder()
        val selected = tmp.newFolder()
        val data = "你好😀".repeat(600).toByteArray()
        val artifact = TaskWorkspaceStore(work).acquire().use { lease ->
            lease.writeArtifact("result.txt", data)
            OwnerTaskArtifact.capture(lease, "result.txt")
        }
        artifact.use {
            val preview = it.preview()
            assertTrue(preview.partial)
            assertTrue(preview.text!!.startsWith("你好😀"))
            assertEquals(0, selected.listFiles()!!.size)
            val saved = it.saveNewTo(selected)
            assertArrayEquals(data, saved.readBytes())
            assertTrue(runCatching { it.saveNewTo(selected) }.isFailure)
            assertArrayEquals(data, saved.readBytes())
            assertEquals(listOf("result.txt"), selected.listFiles()!!.map(File::getName))
        }
        assertTrue(runCatching { artifact.preview() }.isFailure)
    }

    @Test fun cancelledStagingLeavesNoPublishedOrTemporaryFile() {
        val selected = tmp.newFolder()
        TaskWorkspaceStore(tmp.newFolder()).acquire().use { lease ->
            lease.writeArtifact("binary.bin", ByteArray(120_000))
            assertTrue(runCatching { OwnerTaskArtifact.capture(lease, "../binary.bin") }.isFailure)
            OwnerTaskArtifact.capture(lease, "binary.bin").use { artifact ->
                assertNull(artifact.preview().text)
                var checks = 0
                val r = runCatching { artifact.saveNewTo(selected) { ++checks == 3 } }
                assertTrue(r.exceptionOrNull() is CancellationException)
                assertTrue(selected.listFiles()!!.isEmpty())
            }
        }
    }
}
