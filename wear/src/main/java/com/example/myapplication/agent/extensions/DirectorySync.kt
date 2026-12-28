package com.example.myapplication.agent.extensions

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

internal enum class DirectorySyncPoint { PACKAGE_TREE, PREPARE_POINTER, COMMIT_POINTER, RECOVERY }

internal fun interface DirectorySync {
    fun sync(directory: File, point: DirectorySyncPoint)

    companion object {
        /** Android production: a directory fsync is required, and failure is propagated. */
        val android = DirectorySync { directory, _ ->
            FileChannel.open(directory.toPath(), READ).use { it.force(true) }
        }

        /**
         * The Windows JVM provider cannot open directories as FileChannels. Local host tests
         * still require atomic renames, file flushes and recovery records. Reflush regular
         * children only; this does not claim to flush NTFS directory metadata on power loss.
         * Android explicitly uses [android], never this host adapter.
         */
        val windowsHost = DirectorySync { directory, _ ->
            Files.newDirectoryStream(directory.toPath()).use { children ->
                for (entry in children) {
                    if (entry.fileName.toString() != ".install-lock" && Files.isRegularFile(entry, NOFOLLOW_LINKS)) {
                        FileChannel.open(entry, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
                    }
                }
            }
        }

        val host: DirectorySync
            get() = if (System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true))
                windowsHost else android
    }
}
