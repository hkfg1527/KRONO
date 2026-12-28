package com.example.myapplication.agent.runtime

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UnresolvedInvocationManifestStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun persistsBoundedManifestAndLoadsItAfterStoreReopen() {
        val file = File(temp.root, "unresolved-manifests.log")
        val manifest = manifest()
        val store = UnresolvedInvocationManifestStore(file, maxManifests = 4)

        assertTrue(store.persist(manifest).isSuccess)
        val reopened = UnresolvedInvocationManifestStore(file, maxManifests = 4)
        val restored = reopened.load(manifest.manifestRef).getOrThrow()

        assertEquals(manifest.manifestRef, restored?.manifestRef)
        assertEquals(manifest.runId, restored?.runId)
        assertEquals(manifest.entries, restored?.entries)
        val raw = file.readText()
        assertFalse(raw.contains("private-prompt"))
        assertFalse(raw.contains("tool-output"))
        assertFalse(raw.contains("secret-token"))
    }

    @Test
    fun duplicateManifestIsIdempotentAndMissingManifestIsNull() {
        val file = File(temp.root, "unresolved-manifests.log")
        val manifest = manifest()
        val store = UnresolvedInvocationManifestStore(file, maxManifests = 4)

        store.persist(manifest).getOrThrow()
        val before = Files.readAllBytes(file.toPath())
        store.persist(manifest).getOrThrow()

        assertTrue(before.contentEquals(Files.readAllBytes(file.toPath())))
        assertNull(store.load("f".repeat(64)).getOrThrow())
    }

    @Test
    fun capacityDoesNotEvictExistingManifest() {
        val file = File(temp.root, "unresolved-manifests.log")
        val store = UnresolvedInvocationManifestStore(file, maxManifests = 1)
        val first = manifest(runId = "run-first", requestId = "request-first")
        val second = manifest(runId = "run-second", requestId = "request-second")

        store.persist(first).getOrThrow()
        assertTrue(store.persist(second).isFailure)
        assertEquals(first.manifestRef, store.load(first.manifestRef).getOrThrow()?.manifestRef)
        assertNull(store.load(second.manifestRef).getOrThrow())
    }

    @Test
    fun corruptManifestStoreFailsClosed() {
        val file = File(temp.root, "unresolved-manifests.log")
        val store = UnresolvedInvocationManifestStore(file, maxManifests = 4)
        val manifest = manifest()
        store.persist(manifest).getOrThrow()
        Files.write(file.toPath(), Files.readAllBytes(file.toPath()) + "corrupt".toByteArray(StandardCharsets.UTF_8))

        assertTrue(UnresolvedInvocationManifestStore(file, maxManifests = 4).load(manifest.manifestRef).isFailure)
        assertTrue(UnresolvedInvocationManifestStore(file, maxManifests = 4).persist(manifest).isFailure)
    }

    @Test
    fun removeIsAtomicAndDoesNotExposeStaleBody() {
        val file = File(temp.root, "unresolved-manifests.log")
        val manifest = manifest()
        val store = UnresolvedInvocationManifestStore(file, maxManifests = 4)
        store.persist(manifest).getOrThrow()

        assertTrue(store.remove(manifest.manifestRef).getOrThrow())
        assertNull(UnresolvedInvocationManifestStore(file, maxManifests = 4).load(manifest.manifestRef).getOrThrow())
        assertFalse(store.remove(manifest.manifestRef).getOrThrow())
    }

    private fun manifest(
        runId: String = "run-private",
        requestId: String = "request-private",
    ): UnresolvedInvocationManifest = UnresolvedInvocationManifest.create(
        listOf(
            UnresolvedInvocation(
                runId = runId,
                requestId = requestId,
                ownerEpoch = 3L,
                invocationId = "invocation-a",
                toolName = "fs_write",
                phase = InvocationObservationPhase.UNKNOWN,
                evidenceCursor = 9L,
                detailCode = "tool_result_unknown",
            ),
            UnresolvedInvocation(
                runId = runId,
                requestId = requestId,
                ownerEpoch = 3L,
                invocationId = "invocation-b",
                toolName = "calendar_create",
                phase = InvocationObservationPhase.REQUESTED,
                evidenceCursor = null,
                detailCode = null,
            ),
        ),
    )
}
