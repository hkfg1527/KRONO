package com.example.myapplication.agent.workspace

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.*
import org.junit.Test

class OwnerArtifactExportTest {
    private val data = "园🌱".repeat(8_000).toByteArray()

    @Test fun exactBytesAndCompleteOnlyAfterStreamClose() {
        val sink = ByteArrayOutputStream()
        assertEquals(OwnerArtifactExportStatus.COMPLETE, OwnerArtifactExport.write(data, { sink }))
        assertArrayEquals(data, sink.toByteArray())
        assertEquals(OwnerArtifactExportStatus.POSSIBLY_PARTIAL,
            OwnerArtifactExport.write(data, {
                object : ByteArrayOutputStream() {
                    override fun close() { throw IOException("provider commit failed") }
                }
            }))
    }

    @Test fun failedOpeningDoesNotClaimBytesButWriteFailureStaysUnconfirmed() {
        assertEquals(OwnerArtifactExportStatus.NOT_WRITTEN,
            OwnerArtifactExport.write(data, { throw SecurityException("no grant") }))
        assertEquals(OwnerArtifactExportStatus.NOT_WRITTEN,
            OwnerArtifactExport.write(data, { error("must not open") }) { true })
        assertEquals(OwnerArtifactExportStatus.POSSIBLY_PARTIAL, OwnerArtifactExport.write(data, {
            object : OutputStream() {
                override fun write(b: Int) { throw IOException("provider disconnected") }
            }
        }))
    }

    @Test fun streamingCancellationClosesSinkAndReportsPossiblePartialBytes() {
        var written = 0
        var closed = false
        assertEquals(OwnerArtifactExportStatus.POSSIBLY_PARTIAL, OwnerArtifactExport.write(data, {
            object : OutputStream() {
                override fun write(b: Int) { written++ }
                override fun close() { closed = true }
            }
        }) { written != 0 })
        assertEquals(32 * 1024, written)
        assertTrue(closed)
    }
}
