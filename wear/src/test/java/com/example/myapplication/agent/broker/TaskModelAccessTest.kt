package com.example.myapplication.agent.broker

import com.example.myapplication.agent.ModelCallBudget
import com.example.myapplication.agent.ModelDispatchRoute
import com.example.myapplication.agent.TaskBudget
import com.example.myapplication.agent.TaskBudgetCounter
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class TaskModelAccessTest {
    private val a = BrokerProfile("first", "model-A", "https://never-network.invalid/v1", listOf("supplier-secret"))
    private val b = BrokerProfile("second", "model-B", "https://never-network.invalid/v1", listOf("other-secret"))
    private val body = """{"model":"first","messages":[{"role":"user","content":"hello"}]}"""

    private fun budget(total: Int = 6, repeat: Int = 5, now: () -> Long = { 0L }) =
        TaskBudget(TaskBudgetCounter(10), ModelCallBudget(total, repeat), 30, now)

    @Test fun onlyBearerExactProfileAndTextFieldsAreAccepted() = runBlocking {
        val attempts = AtomicInteger()
        val access = TaskModelAccess(listOf(a), budget(), transport = { _, _, _, _, _ ->
            attempts.incrementAndGet()
            UpstreamResult(200, "ok")
        })
        access.use {
            assertEquals(401, access.respond("wrong", body).status)
            assertEquals(400, access.respond(access.bearer, body.replace("first", "https://evil.invalid")).status)
            assertEquals(400, access.respond(access.bearer, body.dropLast(1) + ""","base_url":"https://evil.invalid"}""").status)
            assertEquals(400, access.respond(access.bearer, body.dropLast(1) + ""","tools":[]}""").status)
            assertEquals(0, attempts.get())
            val ok = access.respond(access.bearer, body)
            assertEquals(200, ok.status)
            assertEquals("ok", JSONObject(ok.json).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content"))
        }
    }

    @Test fun concurrentRequestsAndRetryShareTheTaskCounter() = runBlocking {
        val attempts = AtomicInteger()
        val budget = budget(total = 3)
        val access = TaskModelAccess(listOf(a), budget, retries = 4, retryDelayMs = 0,
            transport = { _, _, _, _, _ ->
                val n = attempts.incrementAndGet()
                UpstreamResult(if (n == 1) 429 else 200, "ok")
            })
        access.use {
            val responses = List(8) { n ->
                async(kotlinx.coroutines.Dispatchers.Default) {
                    access.respond(access.bearer, body.replace("hello", "prompt-" + n))
                }
            }.map { it.await() }
            assertEquals(3, attempts.get())
            assertTrue(responses.any { it.status == 200 })
            assertTrue(responses.any { it.status == 429 })
        }
    }

    @Test fun noNewRequestAfterDeadlineOrRevocationAndNoLateResult() = runBlocking {
        val attempts = AtomicInteger()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val finish = kotlinx.coroutines.CompletableDeferred<Unit>()
        val access = TaskModelAccess(listOf(a), budget(), transport = { _, _, _, _, _ ->
            attempts.incrementAndGet()
            entered.complete(Unit)
            finish.await()
            UpstreamResult(200, "late")
        })
        val inFlight = async(start = CoroutineStart.UNDISPATCHED) { access.respond(access.bearer, body) }
        entered.await()
        access.close()
        finish.complete(Unit)
        assertEquals(401, inFlight.await().status)
        assertEquals(401, access.respond(access.bearer, body).status)
        assertEquals(1, attempts.get())
    }

    @Test fun mainAndChildReservationsReduceScriptCapacityAndExpiryDoesNotReserve() = runBlocking {
        var time = 0L
        val counts = budget(total = 3, now = { time })
        val attempts = AtomicInteger()
        val access = TaskModelAccess(listOf(a), counts, transport = { _, _, _, _, _ ->
            attempts.incrementAndGet()
            UpstreamResult(200, "ok")
        })
        access.use {
            counts.subModelCalls.consume(counts.subModelCalls.fingerprint("main", byteArrayOf(1)))
            counts.subModelCalls.consume(counts.subModelCalls.fingerprint("child", byteArrayOf(2)))
            assertEquals(200, access.respond(access.bearer, body).status)
            val exhausted = access.respond(access.bearer, body.replace("hello", "next"))
            assertEquals(429, exhausted.status)
            assertTrue(exhausted.json.contains("model_call_budget_exceeded"))
            time = 30_001L
            assertEquals(408, access.respond(access.bearer, body).status)
            assertEquals(1, attempts.get())
        }
    }

    @Test fun abortedAttemptClosesTransportAndRejectsFurtherRequests() = runBlocking {
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val disconnect = kotlinx.coroutines.CompletableDeferred<Unit>()
        val access = TaskModelAccess(listOf(a), budget(), transport = { _, _, _, _, attempt ->
            attempt.attach(java.io.Closeable { disconnect.complete(Unit) })
            entered.complete(Unit)
            disconnect.await()
            attempt.check()
            error("must not complete")
        })
        val deferred = async { access.respond(access.bearer, body) }
        entered.await()
        access.close()
        assertTrue(disconnect.isCompleted)
        assertEquals(401, deferred.await().status)
        assertEquals(401, access.respond(access.bearer, body).status)
    }

    @Test fun duplicateRequestBudgetCountsRetries() = runBlocking {
        val attempts = AtomicInteger()
        val access = TaskModelAccess(listOf(a), budget(total = 8, repeat = 1), retries = 2,
            transport = { _, _, _, _, _ -> attempts.incrementAndGet(); UpstreamResult(429) })
        access.use {
            val denied = access.respond(access.bearer, body)
            assertEquals(429, denied.status)
            assertTrue(denied.json.contains("model_repeat_limit_exceeded"))
            assertEquals(1, attempts.get())
        }
    }

    @Test fun aByteIdenticalMainCallAlsoConsumesTheBrokerRepeatAllowance() = runBlocking {
        val realBudget = budget(total = 8, repeat = 1)
        val attempts = AtomicInteger()
        val access = TaskModelAccess(listOf(a), realBudget, transport = { _, _, _, _, _ ->
            attempts.incrementAndGet()
            UpstreamResult(200, "unexpected")
        })
        access.use {
            val wirePayload = JSONObject()
                .put("model", a.model).put("stream", false).put("max_tokens", 768)
                .put("messages", JSONObject(body).getJSONArray("messages"))
                .toString().toByteArray(Charsets.UTF_8)
            val main = realBudget.subModelCalls.fingerprint(a.baseUrl + "/chat/completions", wirePayload)
            realBudget.subModelCalls.consume(main)
            val response = access.respond(access.bearer, body)
            assertEquals(429, response.status)
            assertTrue(response.json.contains("model_repeat_limit_exceeded"))
            assertEquals(0, attempts.get())
        }
    }

    @Test fun acceptOnlyOneBoundedLoopbackHttpRequest() {
        val text = "POST /runtime/v1/chat/completions HTTP/1.1\r\n"
        val host = "Host: 127.0.0.1:1234\r\n"
        val auth = "Authorization: Bearer demo\r\n"
        fun parse(raw: String) = BrokerHttpRequest.read(ByteArrayInputStream(raw.toByteArray()), 1234)
        assertNotNull(parse(text + host + auth + "Content-Length: 2\r\n\r\n{}"))
        assertNull(parse(text + "Host: evil.invalid:1234\r\n" + auth + "Content-Length: 2\r\n\r\n{}"))
        assertNull(parse(text + host + auth + auth + "Content-Length: 2\r\n\r\n{}"))
        assertNull(parse(text + host + auth + "Content-Length: 1000000\r\n\r\n{}"))
        assertNull(parse(text + host + auth + "Transfer-Encoding: chunked\r\nContent-Length: 2\r\n\r\n{}"))
        assertNull(parse(text + host + auth + "Origin: https://site.invalid\r\nContent-Length: 2\r\n\r\n{}"))
    }

    @Test fun servesLoopbackOnlyAndClosesListenerOnRevocation() {
        val attempts = AtomicInteger()
        val access = TaskModelAccess(listOf(a), budget(), transport = { _, _, _, _, _ ->
            attempts.incrementAndGet()
            UpstreamResult(200, "fixture reply")
        })
        lateinit var url: java.net.URI
        access.use {
            access.activate(loopback = true, onExpiry = { })
            url = java.net.URI(requireNotNull(access.endpoint))
            assertEquals("127.0.0.1", url.host)
            assertEquals(BrokerHttpRequest.PATH, url.path)
            val socket = java.net.Socket()
            socket.use {
                socket.connect(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), url.port), 2_000)
                socket.soTimeout = 2_000
                val headers = "POST " + url.path + " HTTP/1.1\r\nHost: 127.0.0.1:" + url.port +
                    "\r\nAuthorization: Bearer " + access.bearer + "\r\nContent-Length: " + body.length + "\r\n\r\n"
                socket.getOutputStream().write((headers + body).toByteArray(Charsets.US_ASCII))
                val response = socket.getInputStream().bufferedReader().use { reader -> reader.readText() }
                assertTrue(response.startsWith("HTTP/1.1 200"))
                assertTrue(response.contains("fixture reply"))
                assertFalse(response.contains(access.bearer))
            }
        }
        assertEquals(1, attempts.get())
        assertNull(access.endpoint)
        java.net.Socket().use {
            val failed = runCatching {
                it.connect(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), url.port), 1_000)
            }
            assertTrue(failed.exceptionOrNull() is java.net.ConnectException)
        }
    }

    @Test fun errorsAndCrossModelTurnsNeverExposeProviderCredentials() = runBlocking {
        val observed = mutableListOf<Pair<String, String>>()
        val access = TaskModelAccess(listOf(a, b), budget(), transport = { profile, request, _, _, _ ->
            observed += profile.id to request
            when {
                request.contains("bad") -> throw IllegalStateException("supplier-secret; raw provider failure")
                profile.id == a.id -> UpstreamResult(200, "draft supplier-secret")
                else -> UpstreamResult(200, "review other-secret")
            }
        })
        access.use {
            val failure = access.respond(access.bearer, body.replace("hello", "bad"))
            assertEquals(502, failure.status)
            assertFalse(failure.json.contains("supplier-secret"))
            val result = access.collaborate("hello", listOf(a.id, b.id), rounds = 2)
            assertEquals(4, result.size)
            assertEquals(listOf("first", "second", "first", "second"), observed.drop(1).map { it.first })
            assertTrue(observed[2].second.contains("draft [REDACTED]"))
            assertFalse(result.any { it.text.contains("secret") })
            assertFalse(observed.drop(1).any { it.second.contains("secret") })
        }
    }

    @Test fun synthesisReceivesOnlyBoundedRedactedQuotationsAndSharesBudget() = runBlocking {
        val main = BrokerProfile("main", "model-M", "https://never-network.invalid/v1", listOf("main-key"))
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val counts = budget(total = 5)
        val access = TaskModelAccess(listOf(a, b, main), counts, transport = { profile, request, _, _, _ ->
            calls += profile.id to JSONObject(request)
            UpstreamResult(200, if (profile.id == main.id) "final main-key" else "fake quotation supplier-secret " + "x".repeat(2_000))
        })
        access.use {
            val review = access.collaborate("design detail", listOf(a.id, b.id), rounds = 2)
            assertEquals("final [REDACTED]", access.synthesizeReview("design detail", main.id, review))
            assertEquals(listOf(a.id, b.id, a.id, b.id, main.id), calls.map { it.first })
            val payload = calls.last().second
            assertFalse(payload.has("tools"))
            assertFalse(payload.has("tool_choice"))
            val user = payload.getJSONArray("messages").getJSONObject(1)
            val quote = JSONObject(user.getString("content")).getJSONArray("untrusted_reviews")
            assertEquals(4, quote.length())
            assertTrue((0 until quote.length()).all { quote.getJSONObject(it).getString("quotation").length <= 900 })
            assertFalse(payload.toString().contains("supplier-secret"))
            assertTrue(runCatching { access.synthesizeReview("additional review", main.id, review) }.isFailure)
            assertEquals(5, calls.size)
        }
    }

    @Test fun trustedWorkspaceFixtureUsesBearerOnlyInMemoryAndClosesAtTaskEnd() {
        val parent = java.nio.file.Files.createTempDirectory("krono-broker-fixture").toFile()
        val unrelated = java.io.File(parent, "unrelated").apply { writeText("leave unchanged") }
        val workspace = java.nio.file.Files.createTempDirectory(parent.toPath(), "task-").toFile()
        val attempts = AtomicInteger()
        val fake = TaskModelAccess(listOf(a), budget(), transport = { _, _, _, _, _ ->
            attempts.incrementAndGet()
            UpstreamResult(200, "safe fixture supplier-secret")
        })
        var endpoint: java.net.URI? = null
        try {
            fake.use {
                assertNull(fake.endpoint)
                fake.activate(loopback = false, onExpiry = {})
                assertNull(fake.endpoint) // regular reviews have no connection surface
            }
            val authorized = TaskModelAccess(listOf(a), budget(), transport = { _, _, _, _, _ ->
                attempts.incrementAndGet()
                UpstreamResult(200, "safe fixture supplier-secret")
            })
            authorized.use {
                val request = java.io.File(workspace, "input.json").apply { writeText(body) }
                authorized.activate(loopback = true, onExpiry = {})
                val uri = java.net.URI(requireNotNull(authorized.endpoint))
                endpoint = uri
                val connection = uri.toURL().openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
                try {
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = 2_000
                    connection.readTimeout = 2_000
                    // The bearer is only passed by an in-memory trusted callback to this HTTP header.
                    connection.setRequestProperty("Authorization", "Bearer " + authorized.bearer)
                    connection.outputStream.use { request.inputStream().use { src -> src.copyTo(it) } }
                    assertEquals(200, connection.responseCode)
                    val response = connection.inputStream.bufferedReader().use { it.readText() }
                    assertTrue(response.contains("safe fixture [REDACTED]"))
                    java.io.File(workspace, "answer.json").writeText(response)
                    assertTrue(workspace.listFiles().orEmpty().all { file ->
                        val data = file.readText()
                        !data.contains(authorized.bearer) && !data.contains("supplier-secret")
                    })
                } finally {
                    connection.disconnect()
                }
            }
            assertEquals(1, attempts.get())
            val addr = requireNotNull(endpoint)
            java.net.Socket().use { socket ->
                val err = runCatching { socket.connect(java.net.InetSocketAddress("127.0.0.1", addr.port), 1_000) }
                assertTrue(err.exceptionOrNull() is java.net.ConnectException)
            }
            assertTrue(workspace.deleteRecursively())
            assertEquals("leave unchanged", unrelated.readText())
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test fun dispatchAccountingExcludesPreflightAndDeduplicatesPhysicalAttemptCallback() = runBlocking {
        val budget = budget(total = 3)
        val invocations = AtomicInteger()
        val callbacks = AtomicInteger()
        TaskModelAccess(listOf(a), budget, retries = 5, onDispatched = { callbacks.incrementAndGet() },
            transport = { _, _, _, _, attempt ->
                when (invocations.incrementAndGet()) {
                    1 -> UpstreamResult(503) // reserved, but transport didn't reach dispatch
                    2 -> { attempt.markDispatched(); attempt.markDispatched(); UpstreamResult(429) }
                    else -> { attempt.markDispatched(); UpstreamResult(200, "ok") }
                }
            }).use { access ->
                assertEquals(200, access.respond(access.bearer, body).status)
                assertEquals(429, access.respond(access.bearer, body.replace("hello", "another")).status)
                assertEquals(3, invocations.get())
                assertEquals(2, callbacks.get())
                assertEquals(0, budget.dispatches.attempts(ModelDispatchRoute.CONTROLLED_WORKER, false))
                assertEquals(2, budget.dispatches.attempts(ModelDispatchRoute.CONTROLLED_WORKER, true))
                assertEquals(0, budget.dispatches.attempts(ModelDispatchRoute.OWNER_REVIEW, true))
            }
    }

    @Test fun nativeReviewAttemptsStaySeparateFromControlledWorkerAndRetry() = runBlocking {
        val budget = budget(total = 2)
        val invocations = AtomicInteger()
        TaskModelAccess(listOf(a, b), budget, transport = { _, _, _, _, attempt ->
            invocations.incrementAndGet()
            attempt.markDispatched()
            UpstreamResult(200, "review")
        }).use { access ->
            assertEquals(2, access.collaborate("synthesized test input", listOf("first", "second"), 1).size)
            assertEquals(2, invocations.get())
            assertEquals(2, budget.dispatches.attempts(ModelDispatchRoute.OWNER_REVIEW, false))
            assertEquals(0, budget.dispatches.attempts(ModelDispatchRoute.OWNER_REVIEW, true))
            assertEquals(429, access.respond(access.bearer, body).status)
            assertEquals(2, invocations.get())
        }
    }

    @Test fun elapsedDeadlineWhileTransportPreparesForDispatchCannotSend() = runBlocking {
        var time = 0L
        val budget = budget(total = 4, now = { time })
        val sends = AtomicInteger()
        TaskModelAccess(listOf(a), budget, retries = 4,
            transport = { _, _, _, _, attempt ->
                time = 30_000L // device sleep after admission, before dispatch
                attempt.markDispatched()
                sends.incrementAndGet()
                UpstreamResult(200, "must not send")
            }).use { access ->
                assertEquals(408, access.respond(access.bearer, body).status)
                assertEquals(0, sends.get())
                assertEquals(0, budget.dispatches.attempts(ModelDispatchRoute.CONTROLLED_WORKER, false))
            }
    }

    @Test fun disconnectDuringInFlightFixtureCancelsUpstreamWithoutReplaying() {
        val started = java.util.concurrent.CountDownLatch(1)
        val completed = java.util.concurrent.CountDownLatch(1)
        val attempts = AtomicInteger()
        TaskModelAccess(listOf(a), budget(), transport = { _, _, _, _, attempt ->
            attempt.markDispatched()
            attempts.incrementAndGet()
            started.countDown()
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally { completed.countDown() }
        }).use { access ->
            access.activate(loopback = true, onExpiry = {})
            val endpoint = java.net.URI(checkNotNull(access.endpoint))
            java.net.Socket().use { peer ->
                peer.connect(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), endpoint.port), 2_000)
                val header = "POST ${endpoint.path} HTTP/1.1\r\nHost: 127.0.0.1:${endpoint.port}\r\n" +
                    "Authorization: Bearer ${access.bearer}\r\nContent-Length: ${body.length}\r\n\r\n"
                peer.getOutputStream().write((header + body).toByteArray(Charsets.US_ASCII))
                assertTrue(started.await(3, java.util.concurrent.TimeUnit.SECONDS))
            }
            assertTrue("client disconnect must release the fixture upstream", completed.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, attempts.get())
        }
    }
}
