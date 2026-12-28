package com.example.myapplication.agent.remote

import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class ConsoleReviewScriptsEndpointTest {

    private class FakeReviewPort : ConsoleModelReviewPort {
        val calls = ArrayList<String>()
        var statusHandler: () -> Map<String, Any?> = {
            linkedMapOf(
                "ok" to true,
                "available" to true,
                "sessionId" to "sess-1",
                "sessionTitle" to "Main Session",
                "profiles" to listOf(
                    linkedMapOf(
                        "id" to "prof-a",
                        "name" to "Alpha",
                        "host" to "api.alpha.example",
                        "model" to "alpha-1",
                        "apiKey" to "sk-should-never-leak-alpha",
                        "apiKeys" to listOf("sk-secret-list"),
                        "baseUrl" to "https://api.alpha.example/v1?token=secret-query",
                        "endpoint" to "https://api.alpha.example/v1/chat/completions",
                    ),
                    linkedMapOf(
                        "id" to "prof-b",
                        "name" to "Beta",
                        "host" to "api.beta.example:8443",
                        "model" to "beta-2",
                        "apiKey" to "sk-should-never-leak-beta",
                    ),
                ),
                "activeProfileId" to "prof-a",
                "callBudget" to 8,
                "requestRetries" to 1,
                "reports" to listOf(
                    linkedMapOf(
                        "supplier" to "Alpha",
                        "text" to "Review summary text",
                        "apiKey" to "sk-report-leak",
                    )
                ),
                "apiKey" to "sk-top-level-leak",
            )
        }
        var startHandler: (
            sessionId: String,
            prompt: String,
            firstProfileId: String,
            secondProfileId: String,
            synthesizerProfileId: String?,
            rounds: Int,
            maxCalls: Int,
            retries: Int,
            chinese: Boolean,
        ) -> Map<String, Any?> = { sessionId, _, _, _, _, _, _, _, _ ->
            linkedMapOf("ok" to true, "accepted" to true, "sessionId" to sessionId)
        }

        override fun status(): Map<String, Any?> {
            calls += "status"
            return statusHandler()
        }

        override fun start(
            sessionId: String,
            prompt: String,
            firstProfileId: String,
            secondProfileId: String,
            synthesizerProfileId: String?,
            rounds: Int,
            maxCalls: Int,
            retries: Int,
            chinese: Boolean,
        ): Map<String, Any?> {
            calls += "start:$sessionId:$firstProfileId:$secondProfileId:${synthesizerProfileId.orEmpty()}:$rounds:$maxCalls:$retries:$chinese"
            return startHandler(
                sessionId,
                prompt,
                firstProfileId,
                secondProfileId,
                synthesizerProfileId,
                rounds,
                maxCalls,
                retries,
                chinese,
            )
        }
    }

    private class FakeScriptsPort : ConsoleScriptsPort {
        val calls = ArrayList<String>()
        var listHandler: () -> Map<String, Any?> = {
            linkedMapOf(
                "ok" to true,
                "status" to "success",
                "count" to 1,
                "scripts" to listOf(
                    linkedMapOf(
                        "id" to "check_env",
                        "relative_path" to "scripts/check.sh",
                        "sha256" to "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                        "version" to 2,
                        "timeout_ms" to 5000L,
                        "description" to "Checks workspace env",
                        "args_schema" to listOf(
                            linkedMapOf(
                                "name" to "verbose",
                                "type" to "BOOLEAN",
                                "required" to false,
                                "max_length" to 128,
                                "min_value" to null,
                                "max_value" to null,
                            )
                        ),
                        "registered_at_ms" to 1766725200000L,
                        "content" to "#!/bin/sh\necho secret-script-body",
                    )
                ),
            )
        }
        var registerHandler: (String, String, String, List<Map<String, Any?>>, Long) -> Map<String, Any?> =
            { id, path, _, _, timeoutMs ->
                linkedMapOf(
                    "ok" to true,
                    "status" to "success",
                    "id" to id,
                    "relative_path" to path,
                    "sha256" to "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
                    "version" to 1,
                    "timeout_ms" to timeoutMs,
                )
            }
        var removeHandler: (String) -> Map<String, Any?> = { id ->
            linkedMapOf("ok" to true, "status" to "success", "id" to id, "removed" to true)
        }
        var runHandler: (String, Map<String, Any?>) -> Map<String, Any?> = { _, _ ->
            linkedMapOf(
                "ok" to true,
                "status" to "completed",
                "exit_code" to 0,
                "stdout" to "all good\n",
                "stderr" to "",
                "truncated" to false,
                "error_type" to null,
                "message" to "should not leak internal message",
            )
        }

        override fun list(): Map<String, Any?> {
            calls += "list"
            return listHandler()
        }

        override fun register(
            id: String,
            relativePath: String,
            description: String,
            argsSchema: List<Map<String, Any?>>,
            timeoutMs: Long,
        ): Map<String, Any?> {
            calls += "register:$id:$relativePath:$description:${argsSchema.size}:$timeoutMs"
            return registerHandler(id, relativePath, description, argsSchema, timeoutMs)
        }

        override fun remove(id: String): Map<String, Any?> {
            calls += "remove:$id"
            return removeHandler(id)
        }

        override fun run(id: String, args: Map<String, Any?>): Map<String, Any?> {
            calls += "run:$id:${args.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }}"
            return runHandler(id, args)
        }
    }

    private fun api(
        review: ConsoleModelReviewPort? = FakeReviewPort(),
        scripts: ConsoleScriptsPort? = FakeScriptsPort(),
        throttle: ConsoleAuthThrottle = ConsoleAuthThrottle(maxFailures = 5, lockDurationMs = 60_000L),
        clock: () -> Long = { 10_000L },
    ): ConsoleApi = ConsoleApi(
        settings = AgentPreferencesSettingsPort(AgentPreferences(FakeSharedPreferences())),
        capabilities = { emptyMap() },
        actions = { "" },
        assets = { null },
        token = { "2468" },
        serverPort = { 8080 },
        uptime = { 100L },
        throttle = throttle,
        clock = clock,
        review = review,
        scripts = scripts,
    )

    private fun request(
        method: String,
        path: String,
        body: String? = null,
        token: String? = "2468",
        headers: Map<String, String> = emptyMap(),
        bodyTooLarge: Boolean = false,
        client: String = "192.168.1.20",
    ): ConsoleRequest {
        val mergedHeaders = LinkedHashMap<String, String>()
        if (token != null) mergedHeaders["X-Console-Token"] = token
        mergedHeaders.putAll(headers)
        val raw = body?.toByteArray(StandardCharsets.UTF_8)
        return ConsoleRequest(
            method = method,
            path = path,
            headers = mergedHeaders,
            body = body,
            bodyBytes = raw?.size ?: 0,
            bodyTooLarge = bodyTooLarge,
            client = client,
        )
    }

    private fun json(response: ConsoleResponse): Map<String, Any?> =
        requireNotNull(ConsoleJson.parseObject(response.text())) {
            "Expected JSON response, got: ${response.text()}"
        }

    @Test
    fun reviewAndScriptsRoutesEnforceAuthAndThrottle() {
        val reviewPort = FakeReviewPort()
        val scriptsPort = FakeScriptsPort()
        val throttle = ConsoleAuthThrottle(maxFailures = 2, lockDurationMs = 60_000L)
        val endpoint = api(review = reviewPort, scripts = scriptsPort, throttle = throttle)

        assertEquals(401, endpoint.handle(request("GET", "/api/review", token = null)).status)
        assertEquals(401, endpoint.handle(request("GET", "/api/scripts", token = "bad")).status)
        assertEquals(429, endpoint.handle(request("POST", "/api/review/start", """{}""", token = "2468")).status)
        assertEquals(429, endpoint.handle(request("POST", "/api/scripts/run", """{"id":"check_env"}""", token = "2468")).status)
        assertTrue(reviewPort.calls.isEmpty())
        assertTrue(scriptsPort.calls.isEmpty())
    }

    @Test
    fun writeRoutesRejectCrossSiteOriginsAndOversizedBodies() {
        val reviewPort = FakeReviewPort()
        val scriptsPort = FakeScriptsPort()
        val endpoint = api(review = reviewPort, scripts = scriptsPort)

        val writes = listOf(
            "/api/review/start" to """{"sessionId":"sess-1","prompt":"check","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":1,"maxCalls":4,"retries":1}""",
            "/api/scripts/register" to """{"id":"check_env","relativePath":"scripts/check.sh","description":"desc","argsSchema":[],"timeoutMs":5000}""",
            "/api/scripts/remove" to """{"id":"check_env"}""",
            "/api/scripts/run" to """{"id":"check_env","args":{}}""",
        )
        for ((path, payload) in writes) {
            val crossFetch = endpoint.handle(
                request("POST", path, payload, headers = mapOf("Sec-Fetch-Site" to "cross-site", "Host" to "127.0.0.1:8080"))
            )
            assertEquals(403, crossFetch.status)
            assertEquals("forbidden_origin", json(crossFetch)["error"])

            val evilOrigin = endpoint.handle(
                request("POST", path, payload, headers = mapOf("Origin" to "http://evil.example:8080", "Host" to "127.0.0.1:8080"))
            )
            assertEquals(403, evilOrigin.status)

            val tooLarge = endpoint.handle(request("POST", path, payload, bodyTooLarge = true))
            assertEquals(413, tooLarge.status)
        }
        assertTrue(reviewPort.calls.isEmpty())
        assertTrue(scriptsPort.calls.isEmpty())
    }

    @Test
    fun unavailablePortsReturn503AndWrongMethodsReturn405() {
        val absent = api(review = null, scripts = null)
        assertEquals(503, absent.handle(request("GET", "/api/review")).status)
        assertEquals("review_unavailable", json(absent.handle(request("GET", "/api/review")))["error"])
        assertEquals(
            503,
            absent.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"check","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":1,"maxCalls":2,"retries":0}""",
                )
            ).status,
        )
        assertEquals(503, absent.handle(request("GET", "/api/scripts")).status)
        assertEquals("scripts_unavailable", json(absent.handle(request("GET", "/api/scripts")))["error"])
        assertEquals(
            503,
            absent.handle(
                request(
                    "POST",
                    "/api/scripts/register",
                    """{"id":"check_env","relativePath":"scripts/check.sh","description":"d","argsSchema":[],"timeoutMs":5000}""",
                )
            ).status,
        )
        assertEquals(503, absent.handle(request("POST", "/api/scripts/remove", """{"id":"check_env"}""")).status)
        assertEquals(503, absent.handle(request("POST", "/api/scripts/run", """{"id":"check_env","args":{}}""")).status)

        val endpoint = api()
        assertEquals(405, endpoint.handle(request("POST", "/api/review")).status)
        assertEquals(405, endpoint.handle(request("GET", "/api/review/start")).status)
        assertEquals(405, endpoint.handle(request("POST", "/api/scripts")).status)
        assertEquals(405, endpoint.handle(request("GET", "/api/scripts/register")).status)
        assertEquals(405, endpoint.handle(request("GET", "/api/scripts/remove")).status)
        assertEquals(405, endpoint.handle(request("GET", "/api/scripts/run")).status)
    }

    @Test
    fun getReviewProjectsSafeMetadataOnlyAndOmitsAllSecretsAndUrls() {
        val endpoint = api()
        val response = endpoint.handle(request("GET", "/api/review"))
        assertEquals(200, response.status)
        val raw = response.text()
        assertFalse(raw.contains("sk-should-never-leak"))
        assertFalse(raw.contains("sk-secret-list"))
        assertFalse(raw.contains("secret-query"))
        assertFalse(raw.contains("sk-report-leak"))
        assertFalse(raw.contains("sk-top-level-leak"))
        assertFalse(raw.contains("baseUrl"))
        assertFalse(raw.contains("endpoint"))

        val body = json(response)
        assertEquals(true, body["ok"])
        assertEquals(true, body["available"])
        assertEquals("sess-1", body["sessionId"])
        assertEquals("prof-a", body["activeProfileId"])
        assertEquals(8, body["callBudget"])
        assertEquals(1, body["requestRetries"])
        val profiles = body["profiles"] as List<*>
        assertEquals(2, profiles.size)
        val first = profiles[0] as Map<*, *>
        assertEquals(setOf("id", "name", "host", "model"), first.keys)
        val reports = body["reports"] as List<*>
        assertEquals(1, reports.size)
        assertEquals(setOf("supplier", "text"), (reports[0] as Map<*, *>).keys)
    }

    @Test
    fun postReviewStartValidatesBoundsDistinctnessAndSanitizesErrors() {
        val port = FakeReviewPort()
        val endpoint = api(review = port)

        // Same first and second profile rejected
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"check","firstProfileId":"prof-a","secondProfileId":"prof-a","rounds":1,"maxCalls":2,"retries":0}""",
                )
            ).status,
        )
        // Blank or >2000 prompt rejected
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"   ","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":1,"maxCalls":2,"retries":0}""",
                )
            ).status,
        )
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"${"a".repeat(2001)}","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":1,"maxCalls":2,"retries":0}""",
                )
            ).status,
        )
        // Rounds out of 1..3 rejected
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"ok","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":4,"maxCalls":8,"retries":0}""",
                )
            ).status,
        )
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"ok","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":4294967297,"maxCalls":2,"retries":0}""",
                )
            ).status,
        )
        // maxCalls >28 or below minCalls rejected
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"ok","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":1,"maxCalls":29,"retries":0}""",
                )
            ).status,
        )
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"ok","firstProfileId":"prof-a","secondProfileId":"prof-b","synthesizerProfileId":"prof-a","rounds":1,"maxCalls":2,"retries":0}""",
                )
            ).status,
        )
        // retries out of 0..3 rejected
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"ok","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":1,"maxCalls":2,"retries":4}""",
                )
            ).status,
        )
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"ok","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":1,"maxCalls":2,"retries":4294967296}""",
                )
            ).status,
        )
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"ok","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":1,"maxCalls":4294967298,"retries":0}""",
                )
            ).status,
        )
        // Invalid chinese type rejected
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/review/start",
                    """{"sessionId":"sess-1","prompt":"ok","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":1,"maxCalls":2,"retries":0,"chinese":"yes"}""",
                )
            ).status,
        )
        assertTrue(port.calls.isEmpty())

        val okResp = endpoint.handle(
            request(
                "POST",
                "/api/review/start",
                """{"sessionId":"sess-1","prompt":"Compare options","firstProfileId":"prof-a","secondProfileId":"prof-b","synthesizerProfileId":"prof-a","rounds":2,"maxCalls":10,"retries":1,"chinese":true}""",
                headers = mapOf("Origin" to "http://127.0.0.1:8080", "Host" to "127.0.0.1:8080"),
            )
        )
        assertEquals(200, okResp.status)
        assertEquals(true, json(okResp)["ok"])
        assertEquals(listOf("start:sess-1:prof-a:prof-b:prof-a:2:10:1:true"), port.calls)

        port.startHandler = { _, _, _, _, _, _, _, _, _ ->
            linkedMapOf("ok" to false, "error" to "busy", "message" to "sk-raw-upstream-secret")
        }
        val busyResp = endpoint.handle(
            request(
                "POST",
                "/api/review/start",
                """{"sessionId":"sess-1","prompt":"ok","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":1,"maxCalls":2,"retries":0}""",
            )
        )
        assertEquals(409, busyResp.status)
        assertEquals("busy", json(busyResp)["error"])
        assertFalse(busyResp.text().contains("sk-raw-upstream-secret"))
    }

    @Test
    fun postReviewStartAcceptsExactIntegerBounds() {
        val port = FakeReviewPort()
        val endpoint = api(review = port)
        val payloads = listOf(
            """{"sessionId":"sess-1","prompt":"minimum","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":1,"maxCalls":2,"retries":0}""",
            """{"sessionId":"sess-1","prompt":"maximum","firstProfileId":"prof-a","secondProfileId":"prof-b","rounds":3,"maxCalls":28,"retries":3}""",
        )

        payloads.forEach { payload ->
            assertEquals(200, endpoint.handle(request("POST", "/api/review/start", payload)).status)
        }

        assertEquals(
            listOf(
                "start:sess-1:prof-a:prof-b::1:2:0:false",
                "start:sess-1:prof-a:prof-b::3:28:3:false",
            ),
            port.calls,
        )
    }

    @Test
    fun scriptsRoutesValidateInputsOmitContentsAndMapStatusCodes() {
        val port = FakeScriptsPort()
        val endpoint = api(scripts = port)

        // GET /api/scripts strips script content
        val listResp = endpoint.handle(request("GET", "/api/scripts"))
        assertEquals(200, listResp.status)
        assertFalse(listResp.text().contains("secret-script-body"))
        val scripts = json(listResp)["scripts"] as List<*>
        assertEquals(1, scripts.size)
        assertNull((scripts[0] as Map<*, *>)["content"])

        // Register validation
        assertEquals(
            400,
            endpoint.handle(
                request("POST", "/api/scripts/register", """{"id":"BAD_ID","relativePath":"scripts/a.sh","description":"d","argsSchema":[],"timeoutMs":5000}""")
            ).status,
        )
        assertEquals(
            400,
            endpoint.handle(
                request("POST", "/api/scripts/register", """{"id":"ok_id","relativePath":"../etc/passwd","description":"d","argsSchema":[],"timeoutMs":5000}""")
            ).status,
        )
        assertEquals(
            400,
            endpoint.handle(
                request("POST", "/api/scripts/register", """{"id":"ok_id","relativePath":"scripts/a.sh","description":"d","argsSchema":[],"timeoutMs":100}""")
            ).status,
        )
        assertEquals(
            400,
            endpoint.handle(
                request("POST", "/api/scripts/register", """{"id":"ok_id","relativePath":"scripts/a.sh","description":"d","argsSchema":[{"name":"x","type":"FLOAT"}],"timeoutMs":5000}""")
            ).status,
        )
        assertEquals(
            400,
            endpoint.handle(
                request(
                    "POST",
                    "/api/scripts/register",
                    """{"id":"ok_id","relativePath":"scripts/a.sh","description":"d","argsSchema":[{"name":"x","type":"STRING","maxLength":4294967297}],"timeoutMs":5000}""",
                )
            ).status,
        )

        val regOk = endpoint.handle(
            request(
                "POST",
                "/api/scripts/register",
                """{"id":"check_env","relativePath":"scripts/check.sh","description":"Check","argsSchema":[{"name":"count","type":"INT","required":true,"minValue":1,"maxValue":10}],"timeoutMs":5000}""",
            )
        )
        assertEquals(200, regOk.status)
        assertEquals("check_env", json(regOk)["id"])

        // Remove validation + 404 + 200
        assertEquals(400, endpoint.handle(request("POST", "/api/scripts/remove", """{"id":"INVALID!"}""")).status)
        port.removeHandler = { linkedMapOf("ok" to false, "status" to "error", "error_type" to "not_found") }
        assertEquals(404, endpoint.handle(request("POST", "/api/scripts/remove", """{"id":"missing_script"}""")).status)
        port.removeHandler = { id -> linkedMapOf("ok" to true, "status" to "success", "id" to id, "removed" to true) }
        assertEquals(200, endpoint.handle(request("POST", "/api/scripts/remove", """{"id":"check_env"}""")).status)

        // Run validation + conservative receipt + 404 + 409 digest_mismatch
        assertEquals(400, endpoint.handle(request("POST", "/api/scripts/run", """{"id":"check_env","args":"not-a-map"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/scripts/run", """{"id":"BAD!","args":{}}""")).status)

        val runOk = endpoint.handle(
            request("POST", "/api/scripts/run", """{"id":"check_env","args":{"verbose":true}}""")
        )
        assertEquals(200, runOk.status)
        val runBody = json(runOk)
        assertEquals(true, runBody["ok"])
        assertEquals("completed", runBody["status"])
        assertEquals(0, runBody["exit_code"])
        assertEquals("all good\n", runBody["stdout"])
        assertEquals("", runBody["stderr"])
        assertEquals(false, runBody["truncated"])
        assertFalse(runOk.text().contains("should not leak internal message"))

        port.runHandler = { _, _ ->
            linkedMapOf("ok" to false, "status" to "error", "error_type" to "not_found")
        }
        assertEquals(404, endpoint.handle(request("POST", "/api/scripts/run", """{"id":"missing_one","args":{}}""")).status)

        port.runHandler = { _, _ ->
            linkedMapOf("ok" to false, "status" to "error", "error_type" to "digest_mismatch")
        }
        val mismatch = endpoint.handle(request("POST", "/api/scripts/run", """{"id":"check_env","args":{}}"""))
        assertEquals(409, mismatch.status)
        assertEquals("digest_mismatch", json(mismatch)["error_type"])
    }
}
