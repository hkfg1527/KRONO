package com.example.myapplication.agent.broker

import com.example.myapplication.agent.ModelCallBudget
import com.example.myapplication.agent.TaskBudget
import com.example.myapplication.agent.TaskBudgetCounter
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FixtureTaskWorkspaceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun cleanupKeepsLiveTasksIsolatedAndOnlyRemovesCrashedLease() {
        val root = temporary.root.toPath()
        val unrelated = Files.writeString(root.resolve("keep"), "outside")
        val manager = FixtureTaskWorkspace(root)
        manager.acquire().use { first ->
            val crashed = manager.acquire()
            first.writeArtifact("task.json", "survivor".toByteArray())
            crashed.writeArtifact("task.json", "abandoned".toByteArray())
            assertEquals("survivor", first.readArtifact("task.json").decodeToString())
            assertEquals("abandoned", crashed.readArtifact("task.json").decodeToString())
            assertThrows(IllegalArgumentException::class.java) { first.readArtifact("../task.json") }
            assertEquals(2, taskCount())
            FixtureTaskWorkspace(root).clearStale()
            assertEquals(2, taskCount())
            crashed.simulateOwnerDeath()
            assertThrows(IllegalStateException::class.java) { crashed.readArtifact("task.json") }
            FixtureTaskWorkspace(root).clearStale()
            assertEquals(1, taskCount())
            assertEquals("survivor", first.readArtifact("task.json").decodeToString())
        }
        assertEquals(0, taskCount())
        assertEquals("outside", Files.readString(unrelated))
    }

    @Test fun killedSubprocessLeavesOnlyAnOrphanThatTheNextOwnerClears() {
        val root = temporary.root.toPath()
        val layout = FixtureTaskWorkspace(root)
        val javaHome = File(System.getProperty("java.home"), "bin")
        val java = File(javaHome, if (System.getProperty("os.name").startsWith("Windows", true)) "java.exe" else "java")
        val classpath = listOf(FixtureWorkspaceCrashWorker::class.java, FixtureTaskWorkspace::class.java, Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).path }.distinct()
            .joinToString(File.pathSeparator)
        val child = ProcessBuilder(java.absolutePath, "-cp", classpath,
            FixtureWorkspaceCrashWorker::class.java.name, root.toString())
            .redirectErrorStream(true).redirectOutput(root.resolve("fixture-worker-output").toFile()).start()
        try {
            val ready = root.resolve("worker-ready")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!Files.isRegularFile(ready) && child.isAlive && System.nanoTime() < deadline) {
                Thread.sleep(20)
            }
            assertTrue("child never acquired a lease", Files.isRegularFile(ready))
            layout.clearStale()
            assertEquals(1, taskCount()) // a separate process still owns the OS lock
            assertTrue(child.destroyForcibly().waitFor(5, TimeUnit.SECONDS))
            FixtureTaskWorkspace(root).clearStale()
            assertEquals(0, taskCount())
        } finally {
            child.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }

    private fun taskCount(): Int = Files.newDirectoryStream(temporary.root.toPath(), "task-*").use { it.count() }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class FixtureBrokerCancellationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun cancellationRevokesBrokerAndRemovesWorkspace() = runBlocking {
        val manager = FixtureTaskWorkspace(temporary.root.toPath())
        val ready = CompletableDeferred<URI>()
        val keepAlive = CompletableDeferred<Unit>()
        val hits = AtomicInteger()
        val profile = BrokerProfile("one", "fixture", "https://fixture.invalid/v1", listOf("fixture-secret"))
        val budget = TaskBudget(TaskBudgetCounter(4), ModelCallBudget(4, 4), 30) { 1L }
        val broker = TaskModelAccess(listOf(profile), budget, transport = { _, _, _, _, _ ->
            hits.incrementAndGet()
            UpstreamResult(200, "clean")
        })
        val body = """{"model":"one","messages":[{"role":"user","content":"fixture"}]}"""
        val running = launch {
            manager.acquire().use { lease ->
                broker.use {
                    broker.activate(loopback = true, onExpiry = {})
                    val endpoint = URI(checkNotNull(broker.endpoint))
                    lease.writeArtifact("task.json", body.toByteArray())
                    val cleanReply = withContext(Dispatchers.IO) {
                        val link = endpoint.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
                        try {
                            link.requestMethod = "POST"
                            link.doOutput = true
                            link.instanceFollowRedirects = false
                            link.connectTimeout = 2_000
                            link.readTimeout = 2_000
                            link.setRequestProperty("Authorization", "Bearer " + broker.bearer)
                            link.outputStream.use { it.write(lease.readArtifact("task.json")) }
                            assertEquals(200, link.responseCode)
                            link.inputStream.bufferedReader().use { it.readText() }
                        } finally {
                            link.disconnect()
                        }
                    }
                    assertFalse(cleanReply.contains(broker.bearer))
                    assertFalse(cleanReply.contains("fixture-secret"))
                    lease.writeArtifact("answer.json", cleanReply.toByteArray())
                    ready.complete(endpoint)
                    keepAlive.await()
                }
            }
        }
        val endpoint = ready.await()
        assertEquals(1, taskCount())
        running.cancelAndJoin()
        assertNull(broker.endpoint)
        Socket().use { socket ->
            assertThrows(ConnectException::class.java) {
                socket.connect(InetSocketAddress("127.0.0.1", endpoint.port), 1_000)
            }
        }
        assertEquals(401, broker.respond(broker.bearer, body).status)
        assertEquals(1, hits.get())
        assertEquals(0, taskCount())
    }

    private fun taskCount(): Int = Files.newDirectoryStream(temporary.root.toPath(), "task-*").use { it.count() }
}


// Child JVM uses no Android classloader, network, tokens or real accounts.
object FixtureWorkspaceCrashWorker {
    @JvmStatic fun main(args: Array<String>) {
        val root = Path.of(args.single())
        FixtureTaskWorkspace(root).acquire().use { lease ->
            lease.writeArtifact("task.json", "{}".toByteArray())
            Files.createFile(root.resolve("worker-ready"))
            Thread.sleep(TimeUnit.SECONDS.toMillis(25))
        }
    }
}
