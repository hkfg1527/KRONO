package com.example.myapplication.agent.extensions

import com.example.myapplication.agent.ExtensionKind
import com.example.myapplication.agent.ExtensionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExtensionInstallerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun unlistedArtifactStaysUnavailable() {
        val bytes = archive("1.2.0")
        val installer = ExtensionInstaller(tmp.root, emptyList(), listOf("arm64-v8a"))
        assertEquals(ExtensionState.UNAVAILABLE, installer.inspect(ExtensionKind.PYTHON).state)
        assertEquals(InstallResult.UNAVAILABLE, installer.importArchive(ExtensionKind.PYTHON, bytes.inputStream()))
        assertNull(installer.inspect(ExtensionKind.PYTHON).entryPoint)
    }

    @Test fun verifiedImportAndUpgradeUsePinnedArchiveForCorrectAbi() {
        val older = archive("1.2.0", "armeabi-v7a")
        val newer = archive("1.3.0", "armeabi-v7a")
        val store = ExtensionInstaller(tmp.root, listOf(pin(older, "1.2.0", "armeabi-v7a"),
            pin(newer, "1.3.0", "armeabi-v7a")), listOf("armeabi-v7a"))
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.PYTHON, older.inputStream()))
        val first = store.inspect(ExtensionKind.PYTHON)
        assertEquals("1.2.0", first.version)
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.PYTHON, newer.inputStream()))
        val second = store.inspect(ExtensionKind.PYTHON)
        assertEquals(ExtensionState.VERIFIED, second.state)
        assertEquals("1.3.0", second.version)
        assertNotNull(second.entryPoint)
        assertFalse(first.entryPoint == second.entryPoint)
        assertEquals(InstallResult.DOWNGRADE, store.importArchive(ExtensionKind.PYTHON, older.inputStream()))
        assertEquals("1.3.0", store.inspect(ExtensionKind.PYTHON).version)
    }

    @Test fun malformedPinnedReplacementDoesNotChangeTheInstalledCopy() {
        val valid = archive("1.2.0")
        val invalid = archive("1.3.0", extra = "../outside")
        val store = installer(valid to "1.2.0", invalid to "1.3.0")
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.PYTHON, valid.inputStream()))
        assertEquals(InstallResult.INVALID, store.importArchive(ExtensionKind.PYTHON, invalid.inputStream()))
        assertEquals("1.2.0", store.inspect(ExtensionKind.PYTHON).version)
        assertFalse(File(tmp.root, "outside").exists())
        assertTrue(tmp.root.listFiles().orEmpty().none { it.name.startsWith(".stage-") })
    }

    @Test fun pinnedUnixSymlinkIsRejectedNotExtractedAsARegularFile() {
        val raw = archive("1.2.0")
        val patched = raw.copyOf()
        val marker = byteArrayOf(0x50, 0x4b, 1, 2)
        val central = (0..patched.size - 4).first { i -> marker.indices.all { patched[i + it] == marker[it] } }
        patched[central + 5] = 3 // Unix "made by"
        patched[central + 41] = 0xa0.toByte() // S_IFLNK external attributes
        val store = installer(patched to "1.2.0")
        assertEquals(InstallResult.INVALID, store.importArchive(ExtensionKind.PYTHON, patched.inputStream()))
        assertEquals(ExtensionState.UNAVAILABLE, store.inspect(ExtensionKind.PYTHON).state)
    }

    @Test fun bogusElfAbiAndModifiedPinAreRejected() {
        val wrongElf = archive("1.2.0", elfAbi = "armeabi-v7a")
        val good = archive("1.3.0")
        val store = installer(wrongElf to "1.2.0", good to "1.3.0")
        assertEquals(InstallResult.INVALID, store.importArchive(ExtensionKind.PYTHON, wrongElf.inputStream()))
        val modified = good.copyOf().apply { this[15] = (this[15] + 1).toByte() }
        assertEquals(InstallResult.INVALID, store.importArchive(ExtensionKind.PYTHON, modified.inputStream()))
    }

    @Test fun alteredInstalledFilesNeverReportVerified() {
        val bytes = archive("1.2.0")
        val store = installer(bytes to "1.2.0")
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.PYTHON, bytes.inputStream()))
        store.inspect(ExtensionKind.PYTHON).entryPoint!!.writeText("changed")
        assertEquals(ExtensionState.INVALID, store.inspect(ExtensionKind.PYTHON).state)
    }

    @Test fun commitFailureLeavesExistingBytesAndPointerUnchanged() {
        val older = archive("1.2.0")
        val newer = archive("1.3.0")
        val pins = listOf(pin(older, "1.2.0"), pin(newer, "1.3.0"))
        val store = ExtensionInstaller(tmp.root, pins, listOf("arm64-v8a"))
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.PYTHON, older.inputStream()))
        val before = store.inspect(ExtensionKind.PYTHON)
        val unavailableWrite = ExtensionInstaller(tmp.root, pins, listOf("arm64-v8a"), beforePublish = {
            throw java.io.IOException("test: pointer replacement refused")
        })
        assertEquals(InstallResult.IO_ERROR,
            unavailableWrite.importArchive(ExtensionKind.PYTHON, newer.inputStream()))
        assertEquals(before, store.inspect(ExtensionKind.PYTHON))
        assertEquals(1, tmp.root.listFiles().orEmpty().count { it.isDirectory })
    }

    @Test fun cliImportUsesIndependentKindAndAbiAndCatalogPins() {
        val artifact = archive("2.0.0", kind = ExtensionKind.CLI)
        val pin = pin(artifact, "2.0.0").copy(kind = ExtensionKind.CLI, entryPoint = "bin/krono-cli")
        val catalog = "KRONO-EXTENSION-CATALOG-1\nCLI\t2.0.0\tarm64-v8a\t${artifact.size}\t${pin.sha256}\tbin/krono-cli\n"
        val pins = ExtensionCatalog.parse(catalog.byteInputStream())
        assertEquals(listOf(pin), pins)
        val wrongAbi = ExtensionInstaller(tmp.root, pins, listOf("x86_64", "arm64-v8a"))
        assertEquals(InstallResult.UNAVAILABLE, wrongAbi.importArchive(ExtensionKind.CLI, artifact.inputStream()))
        val store = ExtensionInstaller(tmp.root, pins, listOf("arm64-v8a"))
        assertEquals(InstallResult.UNAVAILABLE, store.importArchive(ExtensionKind.PYTHON, artifact.inputStream()))
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.CLI, artifact.inputStream()))
        assertEquals("krono-cli", store.inspect(ExtensionKind.CLI).entryPoint!!.name)
    }

    @Test fun truncatedAndOversizedArchiveCannotStageAnInstall() {
        val bytes = archive("1.2.0")
        val store = installer(bytes to "1.2.0")
        assertEquals(InstallResult.INVALID, store.importArchive(ExtensionKind.PYTHON, bytes.copyOf(bytes.size - 1).inputStream()))
        assertEquals(InstallResult.INVALID, store.importArchive(ExtensionKind.PYTHON, bytes.copyOf(bytes.size + 1).inputStream()))
        assertTrue(tmp.root.listFiles().orEmpty().none { it.isDirectory })
    }

    @Test fun downloadedAndLocalArchivesUseSamePinnedInstaller() = kotlinx.coroutines.runBlocking {
        val zip = archive("2.1.0")
        val local = pin(zip, "2.1.0")
        val url = "https://releases.example.invalid/krono/demo.zip"
        val line = "PYTHON\t2.1.0\tarm64-v8a\t${zip.size}\t${local.sha256}\tbin/python\t$url"
        val pins = ExtensionCatalog.parse("KRONO-EXTENSION-CATALOG-2\n$line\n".byteInputStream())
        val store = ExtensionInstaller(tmp.root, pins, listOf("arm64-v8a"))
        val release = store.trustedRelease(ExtensionKind.PYTHON)!!
        val fake = FakeExtensionConnection(release.source, zip)
        val downloader = TrustedExtensionDownloader(store) { fake }
        assertEquals(InstallResult.INSTALLED, downloader.download(release))
        assertFalse(fake.instanceFollowRedirects)
        assertTrue(fake.disconnected)
        assertEquals("2.1.0", store.inspect(ExtensionKind.PYTHON).version)
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.PYTHON, zip.inputStream()))
    }

    @Test fun sourceMismatchRedirectAndBadBytesDoNotPublish() = kotlinx.coroutines.runBlocking {
        val zip = archive("2.1.0")
        val local = pin(zip, "2.1.0")
        val source = java.net.URI("https://releases.example.invalid/krono/demo.zip")
        val store = ExtensionInstaller(tmp.root, listOf(local.copy(source = source)), listOf("arm64-v8a"))
        val release = store.trustedRelease(ExtensionKind.PYTHON)!!
        var opens = 0
        val bytes = zip.copyOf().apply { this[20] = (this[20] + 1).toByte() }
        var response = FakeExtensionConnection(source, bytes, 302)
        val downloader = TrustedExtensionDownloader(store) { opens++; response }
        assertEquals(InstallResult.UNAVAILABLE, downloader.download(
            release.copy(source = java.net.URI("https://different.example.invalid/demo.zip"))))
        assertEquals(0, opens)
        assertEquals(InstallResult.IO_ERROR, downloader.download(release))
        assertFalse(response.bodyOpened)
        response = FakeExtensionConnection(source, bytes)
        assertEquals(InstallResult.INVALID, downloader.download(release))
        assertTrue(response.disconnected)
        assertEquals(ExtensionState.UNAVAILABLE, store.inspect(ExtensionKind.PYTHON).state)
        assertTrue(tmp.root.listFiles().orEmpty().none { it.name.startsWith(".stage-") })
    }

    @Test fun noUrlOrWrongAbiNeverOffersDownload() {
        val zip = archive("2.1.0")
        val local = pin(zip, "2.1.0")
        val store = ExtensionInstaller(tmp.root, listOf(local), listOf("arm64-v8a"))
        assertNull(store.trustedRelease(ExtensionKind.PYTHON))
        val remote = local.copy(source = java.net.URI("https://releases.example.invalid/demo.zip"))
        assertNull(ExtensionInstaller(tmp.root, listOf(remote), listOf("armeabi-v7a"))
            .trustedRelease(ExtensionKind.PYTHON))
        assertTrue(runCatching { local.copy(source = java.net.URI("http://releases.example.invalid/demo.zip")) }.isFailure)
        assertTrue(runCatching { local.copy(source = java.net.URI("https://user@releases.example.invalid/demo.zip")) }.isFailure)
    }

    @Test fun cancelledBeforePublishingKeepsPreviousVerifiedGeneration() {
        val older = archive("2.0.0")
        val newer = archive("2.1.0")
        val source = java.net.URI("https://releases.example.invalid/demo.zip")
        val pinned = listOf(pin(older, "2.0.0"), pin(newer, "2.1.0").copy(source = source))
        val prior = ExtensionInstaller(tmp.root, pinned, listOf("arm64-v8a"))
        assertEquals(InstallResult.INSTALLED, prior.importArchive(ExtensionKind.PYTHON, older.inputStream()))
        val current = prior.inspect(ExtensionKind.PYTHON)
        var cancelled = false
        val interrupted = ExtensionInstaller(tmp.root, pinned, listOf("arm64-v8a"), beforePublish = { cancelled = true })
        val release = interrupted.trustedRelease(ExtensionKind.PYTHON)!!
        val result = runCatching {
            interrupted.importRelease(release, newer.inputStream()) {
                if (cancelled) throw kotlinx.coroutines.CancellationException("fixture cancelled")
            }
        }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(current, prior.inspect(ExtensionKind.PYTHON))
        assertFalse(tmp.root.listFiles().orEmpty().any { it.name.startsWith(".stage-") })
        assertEquals(1, tmp.root.listFiles().orEmpty().count { it.isDirectory })
    }

    @Test fun windowsHostStrategyPublishesAtomicallyWithoutOpeningDirectoriesAsFiles() {
        val zip = archive("2.1.0")
        val store = ExtensionInstaller(tmp.root, listOf(pin(zip, "2.1.0")), listOf("arm64-v8a"),
            directorySync = DirectorySync.windowsHost)
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.PYTHON, zip.inputStream()))
        assertEquals("2.1.0", store.inspect(ExtensionKind.PYTHON).version)
    }

    @Test fun preSwitchDiskFailureIsNotCommittedAndKeepsOldVersion() {
        val older = archive("2.0.0")
        val newer = archive("2.1.0")
        val pins = listOf(pin(older, "2.0.0"), pin(newer, "2.1.0"))
        val store = ExtensionInstaller(tmp.root, pins, listOf("arm64-v8a"))
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.PYTHON, older.inputStream()))
        val first = store.inspect(ExtensionKind.PYTHON)
        val failed = ExtensionInstaller(tmp.root, pins, listOf("arm64-v8a"),
            directorySync = DirectorySync { folder, point ->
                if (point == DirectorySyncPoint.PREPARE_POINTER) throw java.io.IOException("fixture: no space")
                DirectorySync.host.sync(folder, point)
            })
        assertEquals(InstallResult.IO_ERROR, failed.importArchive(ExtensionKind.PYTHON, newer.inputStream()))
        assertEquals(first, store.inspect(ExtensionKind.PYTHON))
        assertEquals(1, tmp.root.listFiles().orEmpty().count { it.isDirectory })
    }

    @Test fun pointerSyncFailureReportsUnknownAndReopenCanFinalizeNewVersion() {
        val (store, first) = interruptAfterPointerSwap()
        assertEquals(2, tmp.root.listFiles().orEmpty().count { it.isDirectory })
        assertTrue(first.entryPoint!!.isFile)
        val reopened = store.inspect(ExtensionKind.PYTHON)
        assertEquals("2.1.0", reopened.version)
        assertTrue(reopened.entryPoint!!.isFile)
        assertFalse(first.entryPoint.isFile)
        assertEquals(1, tmp.root.listFiles().orEmpty().count { it.isDirectory })
    }

    @Test fun lostPointerAfterUncertainCommitRecoversPreviousGeneration() {
        val (store, first) = interruptAfterPointerSwap()
        assertTrue(java.io.File(tmp.root, "active-python").delete())
        // Simulates the filesystem losing the pointer and leaving an interrupted staging directory.
        val abandoned = java.io.File(tmp.root, ".stage-12345").apply { mkdir() }
        java.io.File(abandoned, "partial").writeText("partial")
        assertEquals(first, store.inspect(ExtensionKind.PYTHON))
        assertTrue(first.entryPoint!!.isFile)
        assertFalse(abandoned.exists())
        assertEquals(1, tmp.root.listFiles().orEmpty().count { it.isDirectory })
    }

    @Test fun corruptCandidateAfterUncertainPointerRecoveryIsRepeatable() {
        val (store, previous) = interruptAfterPointerSwap()
        val currentName = File(tmp.root, "active-python").readText().trim()
        val currentRecord = File(File(tmp.root, currentName), "record")
        assertTrue(currentRecord.isFile)
        currentRecord.writeText("damaged after commit")
        val reopened = store.inspect(ExtensionKind.PYTHON)
        assertEquals(previous, reopened)
        repeat(4) { assertEquals(previous, store.inspect(ExtensionKind.PYTHON)) }
        assertTrue(previous.entryPoint!!.isFile)
        assertFalse(File(tmp.root, currentName).exists())
        assertFalse(File(tmp.root, "pending-python").exists())
    }

    @Test fun twoInvalidGenerationsRemainUnavailableAndDoNotExposeEntryPoint() {
        val (store, previous) = interruptAfterPointerSwap()
        val currentName = File(tmp.root, "active-python").readText().trim()
        File(File(tmp.root, currentName), "record").writeText("invalid")
        previous.entryPoint!!.writeBytes(byteArrayOf(1, 2))
        repeat(3) {
            val status = store.inspect(ExtensionKind.PYTHON)
            assertEquals(ExtensionState.INVALID, status.state)
            assertNull(status.entryPoint)
        }
        assertTrue(File(tmp.root, "pending-python").isFile)
    }

    @Test fun downloadImportCannotRetireGenerationDuringVerifiedReadAndRevocationStopsAdditionalReads() {
        val older = archive("3.0.0")
        val newer = archive("3.1.0")
        val store = installer(older to "3.0.0", newer to "3.1.0")
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.PYTHON, older.inputStream()))
        val first = store.inspect(ExtensionKind.PYTHON)
        val started = java.util.concurrent.CountDownLatch(1)
        val pendingUpgrade = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
        lateinit var captured: VerifiedExtensionRead
        val reader = java.util.concurrent.CompletableFuture.runAsync {
            store.withVerifiedReadLease(ExtensionKind.PYTHON, allowed::get) { lease ->
                captured = lease
                val hash = lease.entryFingerprint()
                check(lease.version == "3.0.0")
                started.countDown()
                check(finish.await(10, java.util.concurrent.TimeUnit.SECONDS))
                check(first.entryPoint!!.isFile)
                check(runCatching { lease.entryFingerprint() }.isFailure)
                check(hash.length == 64)
            }
        }
        try {
            assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val install = java.util.concurrent.CompletableFuture.supplyAsync {
                pendingUpgrade.countDown()
                store.importArchive(ExtensionKind.PYTHON, newer.inputStream())
            }
            assertTrue(pendingUpgrade.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(install.isDone)
            allowed.set(false)
            finish.countDown()
            reader.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(InstallResult.INSTALLED, install.get(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("3.1.0", store.inspect(ExtensionKind.PYTHON).version)
            assertFalse(first.entryPoint!!.isFile)
            allowed.set(true)
            assertTrue(runCatching { captured.entryFingerprint() }.isFailure)
        } finally { finish.countDown() }
    }

    @Test fun preflightDistinguishesNoAbiNoPinInvalidAndVerifiedPackageWithoutExecution() {
        val portable = archive("4.0.0")
        val noAbi = ExtensionInstaller(tmp.root, listOf(pin(portable, "4.0.0")), listOf("x86_64"))
        assertEquals(ExtensionPreflightReason.NO_PROCESS_ABI, noAbi.preflight(ExtensionKind.PYTHON).reason)
        val store = installer(portable to "4.0.0")
        assertEquals(ExtensionPreflightReason.NO_PIN, store.preflight(ExtensionKind.CLI).reason)
        val planned = store.preflight(ExtensionKind.PYTHON)
        assertEquals("arm64-v8a", planned.processAbi)
        assertEquals("4.0.0", planned.offeredVersion)
        assertEquals(portable.size.toLong(), planned.offeredArchiveBytes)
        assertTrue(planned.canImportPinned)
        assertFalse(planned.canDownloadPinned)
        assertNull(planned.downloadHost)
        assertEquals(ExtensionPreflightReason.NOT_INSTALLED, planned.reason)
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.PYTHON, portable.inputStream()))
        assertEquals(ExtensionPreflightReason.VERIFIED_PACKAGE_ONLY, store.preflight(ExtensionKind.PYTHON).reason)
        store.inspect(ExtensionKind.PYTHON).entryPoint!!.appendText("damaged")
        assertEquals(ExtensionPreflightReason.INTEGRITY_INVALID, store.preflight(ExtensionKind.PYTHON).reason)
    }

    private fun interruptAfterPointerSwap(): Pair<ExtensionInstaller, InstalledExtension> {
        val older = archive("2.0.0")
        val newer = archive("2.1.0")
        val pins = listOf(pin(older, "2.0.0"), pin(newer, "2.1.0"))
        val store = ExtensionInstaller(tmp.root, pins, listOf("arm64-v8a"))
        assertEquals(InstallResult.INSTALLED, store.importArchive(ExtensionKind.PYTHON, older.inputStream()))
        val first = store.inspect(ExtensionKind.PYTHON)
        val interrupted = ExtensionInstaller(tmp.root, pins, listOf("arm64-v8a"),
            directorySync = DirectorySync { folder, point ->
                if (point == DirectorySyncPoint.COMMIT_POINTER) throw java.io.IOException("fixture: directory flush failed")
                DirectorySync.host.sync(folder, point)
            })
        assertEquals(InstallResult.COMMIT_UNCERTAIN, interrupted.importArchive(ExtensionKind.PYTHON, newer.inputStream()))
        assertFalse(java.io.File(tmp.root, "active-python").readText().contains(first.entryPoint!!.parentFile.parentFile.parentFile.name))
        return store to first
    }

    private class FakeExtensionConnection(source: java.net.URI, private val bytes: ByteArray,
        private val status: Int = 200) : javax.net.ssl.HttpsURLConnection(source.toURL()) {
        var bodyOpened = false
        var disconnected = false
        override fun getResponseCode() = status
        override fun getContentLengthLong() = bytes.size.toLong()
        override fun getInputStream(): java.io.InputStream {
            bodyOpened = true
            return bytes.inputStream()
        }
        override fun disconnect() { disconnected = true }
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
        override fun getServerCertificates(): Array<java.security.cert.Certificate>? = null
    }

    private fun installer(vararg entries: Pair<ByteArray, String>): ExtensionInstaller =
        ExtensionInstaller(tmp.root, entries.map { (bytes, version) -> pin(bytes, version) }, listOf("arm64-v8a"))

    private fun pin(bytes: ByteArray, version: String, abi: String = "arm64-v8a") =
        ExtensionArtifact(ExtensionKind.PYTHON, version, abi, bytes.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, "bin/python")

    private fun archive(version: String, abi: String = "arm64-v8a",
        extra: String? = null, elfAbi: String = abi, kind: ExtensionKind = ExtensionKind.PYTHON): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun add(path: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
            val path = if (kind == ExtensionKind.PYTHON) "bin/python" else "bin/krono-cli"
            add("krono-extension.tsv", "KRONO-EXTENSION-1\t$kind\t$version\t$abi\t$path\n".toByteArray())
            add(path, ByteArray(64).apply {
                this[0] = 0x7f; this[1] = 'E'.code.toByte(); this[2] = 'L'.code.toByte(); this[3] = 'F'.code.toByte()
                this[4] = (if (elfAbi == "arm64-v8a") 2 else 1).toByte()
                this[5] = 1; this[6] = 1; this[16] = 3
                this[18] = (if (elfAbi == "arm64-v8a") 183 else 40).toByte()
                this[20] = 1
                this[if (elfAbi == "arm64-v8a") 52 else 40] = (if (elfAbi == "arm64-v8a") 64 else 52).toByte()
            })
            if (extra != null) add(extra, byteArrayOf(42))
        }
        return output.toByteArray()
    }
}
