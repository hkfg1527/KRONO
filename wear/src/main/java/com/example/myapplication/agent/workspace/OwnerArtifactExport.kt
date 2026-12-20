package com.example.myapplication.agent.workspace

import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CancellationException

internal enum class OwnerArtifactExportStatus { COMPLETE, NOT_WRITTEN, POSSIBLY_PARTIAL }

/** A document stream is not an atomic file replacement. Never delete on a
 * failed export: this app cannot infer that it owns the provider's document. */
internal object OwnerArtifactExport {
    fun write(data: ByteArray, open: () -> OutputStream?, cancelled: () -> Boolean = { false }): OwnerArtifactExportStatus {
        var writeAttempted = false
        return try {
            if (cancelled()) return OwnerArtifactExportStatus.NOT_WRITTEN
            val sink = open() ?: return OwnerArtifactExportStatus.NOT_WRITTEN
            sink.use {
                var offset = 0
                while (offset < data.size) {
                    if (cancelled()) return if (writeAttempted) OwnerArtifactExportStatus.POSSIBLY_PARTIAL
                        else OwnerArtifactExportStatus.NOT_WRITTEN
                    val block = minOf(32 * 1024, data.size - offset)
                    writeAttempted = true
                    it.write(data, offset, block)
                    offset += block
                }
                it.flush()
            }
            OwnerArtifactExportStatus.COMPLETE
        } catch (_: IOException) {
            if (writeAttempted) OwnerArtifactExportStatus.POSSIBLY_PARTIAL else OwnerArtifactExportStatus.NOT_WRITTEN
        } catch (_: SecurityException) {
            if (writeAttempted) OwnerArtifactExportStatus.POSSIBLY_PARTIAL else OwnerArtifactExportStatus.NOT_WRITTEN
        } catch (_: CancellationException) {
            if (writeAttempted) OwnerArtifactExportStatus.POSSIBLY_PARTIAL else OwnerArtifactExportStatus.NOT_WRITTEN
        }
    }
}
