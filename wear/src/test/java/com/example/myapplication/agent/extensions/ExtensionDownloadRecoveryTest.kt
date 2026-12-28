package com.example.myapplication.agent.extensions

import com.example.myapplication.agent.ExtensionKind
import com.example.myapplication.agent.ExtensionState
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExtensionDownloadRecoveryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun cancellationWhileReadingClosesTheBodyAndDoesNotPublish() = runBlocking {
        val bytes = archive()
        val artifact = fixturePin(bytes)
        val installer = ExtensionInstaller(folder.root, listOf(artifact), listOf("arm64-v8a"))
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val socketClosed = AtomicBoolean(false)
        val relay = object : FakeResponse(artifact.source!!) {
            override fun getInputStream() = object : InputStream() {
                override fun read(): Int {
                    entered.countDown()
                    check(leave.await(8, TimeUnit.SECONDS))
                    return -1
                }
                override fun close() { closed.set(true) }
            }
            override fun disconnect() { socketClosed.set(true); leave.countDown() }
        }
        val downloader = TrustedExtensionDownloader(installer) { relay }
        val job = launch(Dispatchers.Default) {
            downloader.download(installer.trustedRelease(ExtensionKind.CLI)!!)
        }
        try {
            assertTrue(runInterruptible(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            job.cancelAndJoin()
        } finally {
            leave.countDown()
        }
        assertTrue(closed.get())
        assertTrue(socketClosed.get())
        assertEquals(ExtensionState.UNAVAILABLE, installer.inspect(ExtensionKind.CLI).state)
        assertTrue(folder.root.list().orEmpty().none { it.startsWith(".stage-") })
    }

    @Test fun redirectNeitherReadsTheBodyNorFollowsAnotherOrigin() = runBlocking {
        val artifact = fixturePin(archive())
        val store = ExtensionInstaller(folder.root, listOf(artifact), listOf("arm64-v8a"))
        val opens = mutableListOf<URI>()
        val redirect = object : FakeResponse(artifact.source!!) {
            override fun getResponseCode() = 308
            override fun getHeaderField(name: String) =
                if (name.equals("Location", ignoreCase = true)) "https://elsewhere.invalid/release.zip" else null
            override fun getInputStream(): InputStream = throw AssertionError("redirect body read")
        }
        val download = TrustedExtensionDownloader(store) { opens += it; redirect }
        assertEquals(InstallResult.IO_ERROR, download.download(store.trustedRelease(ExtensionKind.CLI)!!))
        assertEquals(listOf(artifact.source), opens)
        assertFalse(redirect.instanceFollowRedirects)
        assertEquals(ExtensionState.UNAVAILABLE, store.inspect(ExtensionKind.CLI).state)
    }

    @Test fun exactArchiveDigestDoesNotOverrideManifestOrAbiVerification() {
        val broken = archive(manifest = "KRONO-EXTENSION-1\tCLI\t9.9.8\tarm64-v8a\tbin/krono-cli\n")
        val otherAbi = archive(machine = 40)
        val good = archive()
        for (payload in listOf(broken, otherAbi)) {
            // Each digest matches the full byte stream; structural/ABI checks must still reject.
            val store = ExtensionInstaller(folder.root, listOf(fixturePin(payload)), listOf("arm64-v8a"))
            assertEquals(InstallResult.INVALID, store.importArchive(ExtensionKind.CLI, payload.inputStream()))
            assertEquals(ExtensionState.UNAVAILABLE, store.inspect(ExtensionKind.CLI).state)
        }
        val pinned = ExtensionInstaller(folder.root, listOf(fixturePin(good)), listOf("arm64-v8a"))
        assertEquals(InstallResult.INSTALLED, pinned.importArchive(ExtensionKind.CLI, good.inputStream()))
    }

    private fun fixturePin(bytes: ByteArray) =
        ExtensionArtifact(ExtensionKind.CLI, "9.9.9", "arm64-v8a", bytes.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
            "bin/krono-cli", URI("https://fixture.invalid/release.zip"))

    private fun archive(
        manifest: String = "KRONO-EXTENSION-1\tCLI\t9.9.9\tarm64-v8a\tbin/krono-cli\n",
        machine: Int = 183,
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("krono-extension.tsv"))
            zip.write(manifest.toByteArray(Charsets.US_ASCII))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("bin/krono-cli"))
            zip.write(ByteArray(64).apply {
                this[0] = 0x7f; this[1] = 0x45; this[2] = 0x4c; this[3] = 0x46
                this[4] = 2; this[5] = 1; this[6] = 1; this[16] = 3
                this[18] = machine.toByte(); this[20] = 1; this[52] = 64
            })
            zip.closeEntry()
        }
        return bytes.toByteArray()
    }

    private abstract class FakeResponse(uri: URI) : HttpsURLConnection(uri.toURL()) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getCipherSuite() = "test-only"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }
}
