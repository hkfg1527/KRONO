package com.example.myapplication.agent.broker

import com.example.myapplication.agent.ModelCallBudget
import com.example.myapplication.agent.TaskBudget
import com.example.myapplication.agent.TaskBudgetCounter
import com.example.myapplication.agent.workspace.TaskWorkspaceStore
import java.io.Closeable
import java.io.IOException
import java.net.JarURLConnection
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ControlledModelWorkspaceIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val prompt = """{"model":"fixture","messages":[{"role":"user","content":"fixture prompt"}]}"""
    private val key = "synthetic-not-a-provider-key"

    private fun broker(limit: Int = 4, send: ModelUpstream): TaskModelAccess {
        val profile = BrokerProfile("fixture", "fake", "https://example.invalid/v1", listOf(key))
        return TaskModelAccess(listOf(profile),
            TaskBudget(TaskBudgetCounter(4), ModelCallBudget(limit, 4), 30) { 1L },
            transport = send)
    }

    @Test fun objectHandoffSharesBudgetAndWritesOnlySanitizedArtifacts() = runBlocking {
        val store = TaskWorkspaceStore(temporary.root)
        val hits = AtomicInteger()
        val access = broker(limit = 1) { _, _, _, _, _ ->
            hits.incrementAndGet()
            UpstreamResult(200, "result: " + key)
        }
        lateinit var offered: ControlledModelChannel
        val task = store.acquire()
        task.use { lease ->
            access.use {
                access.activate(loopback = false, onExpiry = {})
                access.handoffToControlledWorker(lease) { workspace, channel ->
                    offered = channel
                    assertNull(access.endpoint)
                    workspace.writeArtifact("request.json", prompt.toByteArray())
                    val data = workspace.readArtifact("request.json").decodeToString()
                    val response = channel.request(1, data)
                    assertEquals(200, response.status)
                    assertFalse(response.json.contains(key))
                    assertFalse(response.json.contains(access.bearer))
                    workspace.writeArtifact("answer.json", response.json.toByteArray())
                    assertEquals(409, channel.request(1, data).status)
                    val exhausted = channel.request(2, data.replace("prompt", "more"))
                    assertEquals(429, exhausted.status)
                    assertTrue(exhausted.json.contains("model_call_budget_exceeded"))
                }
                assertTrue(lease.readArtifact("answer.json").decodeToString().contains("[REDACTED]"))
                assertEquals(401, offered.request(3, prompt).status)
                try {
                    access.handoffToControlledWorker(lease) { _, _ -> error("second handoff not allowed") }
                    fail("expected one-shot handoff")
                } catch (failure: ModelAccessFailure) {
                    assertEquals(409, failure.status)
                }
            }
            store.acquire().use { other ->
                assertThrows(IOException::class.java) { other.readArtifact("answer.json") }
            }
        }
        assertThrows(IllegalStateException::class.java) { task.readArtifact("answer.json") }
        assertEquals(1, hits.get())
        assertEquals(0, workspaceCount())
    }

    @Test fun revocationDisconnectsActiveAttemptCancelsWorkerAndRemovesWorkspace() = runBlocking {
        withTimeout(5_000) {
            val store = TaskWorkspaceStore(temporary.root)
            val entered = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val hits = AtomicInteger()
            val access = broker { _, _, _, _, attempt ->
                hits.incrementAndGet()
                attempt.attach(Closeable { closed.complete(Unit) })
                entered.complete(Unit)
                closed.await()
                attempt.check()
                error("late response must never succeed")
            }
            lateinit var retained: ControlledModelChannel
            val job = launch {
                store.acquire().use { lease ->
                    access.use {
                        access.activate(loopback = false, onExpiry = {})
                        access.handoffToControlledWorker(lease) { workspace, port ->
                            retained = port
                            workspace.writeArtifact("started.txt", byteArrayOf(1))
                            val result = port.request(1, prompt)
                            assertNotEquals(200, result.status)
                        }
                    }
                }
            }
            entered.await()
            assertEquals(1, workspaceCount())
            access.close()
            job.join()
            assertTrue(closed.isCompleted)
            assertNull(access.endpoint)
            assertEquals(401, retained.request(2, prompt).status)
            assertEquals(1, hits.get())
            assertEquals(0, workspaceCount())
        }
    }

    @Test fun fixedChildProcessReceivesOnlySanitizedResultsOverAnonymousPipes() = runBlocking {
        val store = TaskWorkspaceStore(temporary.root)
        val hits = AtomicInteger()
        val access = broker { _, _, _, _, _ ->
            hits.incrementAndGet()
            UpstreamResult(200, "answer " + key)
        }
        store.acquire().use { lease ->
            access.use {
                access.activate(loopback = false, onExpiry = {})
                access.handoffToControlledWorker(lease) { workspace, channel ->
                    runFixedJvmChild(workspace, channel, access.bearer)
                }
            }
        }
        assertEquals(1, hits.get())
        assertEquals(0, workspaceCount())
    }

    @Test fun existingLoopbackListenerClosesOnLeaseRevocation() {
        val access = broker { _, _, _, _, _ -> error("a closed listener cannot dispatch") }
        val oldPort = access.use {
            access.activate(loopback = true, onExpiry = {})
            val uri = java.net.URI(checkNotNull(access.endpoint))
            assertEquals("127.0.0.1", uri.host)
            assertEquals(BrokerHttpRequest.PATH, uri.path)
            uri.port
        }
        assertNull(access.endpoint)
        java.net.Socket().use { peer ->
            assertThrows(java.net.ConnectException::class.java) {
                peer.connect(java.net.InetSocketAddress("127.0.0.1", oldPort), 2_000)
            }
        }
    }

    private suspend fun runFixedJvmChild(
        workspace: com.example.myapplication.agent.workspace.TaskWorkspaceLease,
        channel: ControlledModelChannel,
        brokerToken: String
    ) = coroutineScope {
        val windows = System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true)
        val java = File(File(System.getProperty("java.home"), "bin"), if (windows) "java.exe" else "java")
        val classpath = listOf(FixedModelPipeChild::class.java, Unit::class.java).map {
            // Robolectric's instrumented classes may have no CodeSource location.
            val path = it.name.replace('.', '/') + ".class"
            val resource = checkNotNull(it.getResource("/" + path))
            when (resource.protocol) {
                "jar" -> File((resource.openConnection() as JarURLConnection).jarFileURL.toURI())
                "file" -> File(resource.toURI()).let { file ->
                    path.split('/').fold(file) { parent, _ -> checkNotNull(parent.parentFile) }
                }
                else -> error("Unsupported fixture classpath")
            }.absolutePath
        }.distinct().joinToString(File.pathSeparator)
        // Fixed fixture class only, no user command or real interpreter. No credentials/paths to a
        // workspace cross the child boundary; stdout/stdin carry a tiny test-only request protocol.
        val command = listOf(java.absolutePath, "-cp", classpath, FixedModelPipeChild::class.java.name)
        check(command.none { it.contains(key) || it.contains(brokerToken) })
        val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.to(File(if (windows) "NUL" else "/dev/null")))
            .apply { environment().clear() }.start()
        val killOnTimeout = launch(Dispatchers.Default) {
            delay(8_000)
            process.destroyForcibly()
        }
        try {
            process.inputStream.bufferedReader().use { input ->
                process.outputStream.bufferedWriter().use { output ->
                    assertEquals("READY", withContext(Dispatchers.IO) { input.readLine() })
                    repeat(2) { n ->
                        val request = withContext(Dispatchers.IO) { input.readLine() }
                        assertEquals("1 " + prompt, request)
                        val reply = channel.request(1, prompt)
                        assertEquals(if (n == 0) 200 else 409, reply.status)
                        check(!reply.json.contains(key) && !reply.json.contains(brokerToken))
                        if (n == 0) workspace.writeArtifact("child-answer.json", reply.json.toByteArray())
                        withContext(Dispatchers.IO) {
                            output.write(reply.status.toString() + " " + reply.json)
                            output.newLine()
                            output.flush()
                        }
                    }
                    assertEquals("DONE", withContext(Dispatchers.IO) { input.readLine() })
                }
            }
            assertTrue(process.waitFor(2, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
        } finally {
            killOnTimeout.cancel()
            if (process.isAlive) process.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
        }
    }

    private fun workspaceCount(): Int = Files.newDirectoryStream(
        temporary.root.toPath().resolve("task-workspaces-v1"), "task-*"
    ).use { it.count() }
}


// Drives exactly one valid request and its duplicate. Child imports no app/auth classes.
object FixedModelPipeChild {
    @JvmStatic fun main(args: Array<String>) {
        check(args.isEmpty())
        val input = System.`in`.bufferedReader()
        val request = """1 {"model":"fixture","messages":[{"role":"user","content":"fixture prompt"}]}"""
        println("READY")
        println(request)
        check(input.readLine()?.let { it.startsWith("200 ") && it.contains("[REDACTED]") } == true)
        println(request)
        check(input.readLine()?.startsWith("409 ") == true)
        println("DONE")
    }
}
