package com.example.myapplication.agent.workspace

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.CancellationException

/** Device-local owner handle. No app workspace path or model credential is
 * present; explicit saving is separate from reading a preview. */
internal class OwnerTaskArtifact private constructor(
    val name: String,
    private var contents: ByteArray?,
) : Closeable {
    data class Preview(val name: String, val bytes: Int, val text: String?, val partial: Boolean)

    @Synchronized fun preview(): Preview {
        val data = requireNotNull(contents) { "Artifact preview has expired" }
        val body = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString()
                .takeUnless { '\u0000' in it }
        } catch (_: java.nio.charset.CharacterCodingException) { null }
        val end = body?.length?.coerceAtMost(MAX_PREVIEW_CHARS) ?: 0
        val safeEnd = if (end > 0 && body?.get(end - 1)?.isHighSurrogate() == true) end - 1 else end
        return Preview(name, data.size, body?.substring(0, safeEnd), body != null && safeEnd < body.length)
    }

    /**
     * Called only after the owner explicitly chooses a local directory. Publish
     * a new basename atomically with no overwrite (ATOMIC_MOVE alone is not a
     * no-clobber contract on all hosts). Unsupported providers fail closed.
     */
    @Synchronized @Throws(IOException::class)
    fun saveNewTo(userSelectedDirectory: File, cancelled: () -> Boolean = { false }): File {
        val data = requireNotNull(contents) { "Artifact preview has expired" }
        fun checkCancelled() { if (cancelled()) throw CancellationException("Artifact export cancelled") }
        checkCancelled()
        val directory = userSelectedDirectory.toPath().toAbsolutePath().normalize()
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw IOException("Choose an existing local directory")
        val target = directory.resolve(name)
        if (Files.exists(target, NOFOLLOW_LINKS)) throw IOException("Destination file already exists")
        val staged = Files.createTempFile(directory, ".krono-export-", ".tmp")
        try {
            FileOutputStream(staged.toFile()).use { out ->
                var offset = 0
                while (offset < data.size) {
                    checkCancelled()
                    val size = minOf(32 * 1024, data.size - offset)
                    out.write(data, offset, size)
                    offset += size
                }
                out.fd.sync()
            }
            checkCancelled()
            Files.createLink(target, staged)
            return target.toFile()
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    @Synchronized
    fun retainIn(archive: OwnerArtifactArchive, publishWhileAuthorized: (() -> Unit) -> Boolean):
        OwnerArtifactArchive.Item = archive.retain(name, requireNotNull(contents), publishWhileAuthorized)

    @Synchronized override fun close() {
        contents?.fill(0)
        contents = null
    }

    companion object {
        private const val MAX_PREVIEW_CHARS = 1_024
        private const val MAX_SNAPSHOT_BYTES = 256 * 1024
        private val safeName = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")
        internal fun capture(lease: TaskWorkspaceLease, name: String): OwnerTaskArtifact {
            require(safeName.matches(name) && !name.endsWith('.'))
            val bytes = lease.readArtifact(name) // current, authenticated lease only
            if (bytes.size > MAX_SNAPSHOT_BYTES) {
                bytes.fill(0)
                throw IOException("Artifact is too large to preview safely")
            }
            return OwnerTaskArtifact(name, bytes)
        }
    }
}
