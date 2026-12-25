package com.example.myapplication.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UnresolvedInvocationManifestTest {
    private fun row(
        invocationId: String = "invocation-1",
        runId: String = "run-1",
        requestId: String = "request-1",
        ownerEpoch: Long = 7L,
        cursor: Long? = 42L,
        phase: InvocationObservationPhase = InvocationObservationPhase.UNKNOWN,
        detailCode: String? = "tool_result_unknown",
    ) = UnresolvedInvocation(
        runId = runId,
        requestId = requestId,
        ownerEpoch = ownerEpoch,
        invocationId = invocationId,
        toolName = "fs_write",
        phase = phase,
        evidenceCursor = cursor,
        detailCode = detailCode,
    )

    @Test
    fun manifestIsBoundedMetadataOnlyAndStableAcrossInputOrder() {
        val first = row(invocationId = "invocation-a")
        val second = row(invocationId = "invocation-b", phase = InvocationObservationPhase.REQUESTED)
        val a = UnresolvedInvocationManifest.create(listOf(second, first))
        val b = UnresolvedInvocationManifest.create(listOf(first, second))

        assertEquals(listOf("invocation-a", "invocation-b"), a.entries.map { it.invocationId })
        assertEquals(a.manifestRef, b.manifestRef)
        assertEquals(64, a.manifestRef.length)
        assertTrue(a.entries.all { it.evidenceCursor == 42L })
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (a.entries as MutableList<UnresolvedInvocation>)[0] = second
        }
        val fields = UnresolvedInvocation::class.java.declaredFields.map { it.name }.toSet()
        assertFalse(fields.any { it in setOf("args", "arguments", "output", "content", "payload", "credentials") })
    }

    @Test
    fun manifestRejectsMixedScopeDuplicatesAndOversizedRowsAtomically() {
        assertThrows(IllegalArgumentException::class.java) {
            UnresolvedInvocationManifest.create(listOf(row(), row(invocationId = "invocation-1")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            UnresolvedInvocationManifest.create(listOf(row(), row(invocationId = "invocation-2", runId = "run-2")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            UnresolvedInvocationManifest.create((1..UnresolvedInvocationManifest.MAX_ENTRIES + 1).map {
                row(invocationId = "invocation-$it")
            })
        }
    }

    @Test
    fun rowRejectsInvalidCursorAndUnboundedMetadata() {
        assertThrows(IllegalArgumentException::class.java) { row(cursor = -1L) }
        assertThrows(IllegalArgumentException::class.java) { row(detailCode = "x".repeat(65)) }
        assertThrows(IllegalArgumentException::class.java) { row(invocationId = " ") }
    }

    @Test
    fun manifestReferenceChangesWhenEvidenceChanges() {
        val unknown = UnresolvedInvocationManifest.create(listOf(row()))
        val requested = UnresolvedInvocationManifest.create(
            listOf(row(phase = InvocationObservationPhase.REQUESTED, cursor = null, detailCode = null)),
        )
        assertNotEquals(unknown.manifestRef, requested.manifestRef)
    }
}
