package com.example.myapplication.agent.remote

import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class ConsoleRemindersEndpointTest {

    private class FakeReminderPort : ConsoleReminderPort {
        val calls = ArrayList<String>()
        var listHandler: (Boolean) -> Map<String, Any?> = { includeHistory ->
            linkedMapOf(
                "ok" to true,
                "status" to "success",
                "count" to 1,
                "reconciliationCount" to 0,
                "readiness" to linkedMapOf(
                    "postNotificationsGranted" to true,
                    "appNotificationsEnabled" to true,
                    "channelExists" to true,
                    "channelImportance" to "high",
                    "notificationsReady" to true,
                    "exactAlarmAllowed" to true,
                ),
                "items" to listOf(
                    linkedMapOf(
                        "id" to "rem-1",
                        "title" to "喝水",
                        "due_at_ms" to 1766725200000L,
                        "zone" to "Asia/Shanghai",
                        "zone_id" to "Asia/Shanghai",
                        "revision" to 1,
                        "status" to if (includeHistory) "fired" else "scheduled",
                        "delivery_mode" to "exact",
                        "delivery_guaranteed" to true,
                        "dedupe_key" to "secret-dedupe-key",
                    )
                ),
            )
        }
        var addHandler: (String, Long, String, String?) -> Map<String, Any?> = { title, dueAtMs, zoneId, _ ->
            linkedMapOf(
                "ok" to true,
                "status" to "scheduled",
                "id" to "rem-new",
                "title" to title,
                "due_at_ms" to dueAtMs,
                "zone" to zoneId,
                "zone_id" to zoneId,
                "revision" to 1,
                "delivery_mode" to "exact",
                "delivery_guaranteed" to true,
            )
        }
        var cancelHandler: (String) -> Map<String, Any?> = { id ->
            linkedMapOf(
                "ok" to true,
                "status" to "cancelled",
                "id" to id,
                "delivery_guaranteed" to false,
            )
        }
        var snoozeHandler: (String, Long) -> Map<String, Any?> = { id, delayMs ->
            linkedMapOf(
                "ok" to true,
                "status" to "scheduled",
                "id" to id,
                "due_at_ms" to 1766725200000L + delayMs,
                "delivery_mode" to "exact",
                "delivery_guaranteed" to true,
            )
        }

        override fun list(includeHistory: Boolean): Map<String, Any?> {
            calls += "list:$includeHistory"
            return listHandler(includeHistory)
        }

        override fun add(title: String, dueAtMs: Long, zoneId: String, dedupeKey: String?): Map<String, Any?> {
            calls += "add:$title:$dueAtMs:$zoneId:${dedupeKey.orEmpty()}"
            return addHandler(title, dueAtMs, zoneId, dedupeKey)
        }

        override fun cancel(id: String): Map<String, Any?> {
            calls += "cancel:$id"
            return cancelHandler(id)
        }

        override fun snooze(id: String, delayMs: Long): Map<String, Any?> {
            calls += "snooze:$id:$delayMs"
            return snoozeHandler(id, delayMs)
        }
    }

    private fun api(
        reminders: ConsoleReminderPort? = FakeReminderPort(),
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
        reminders = reminders,
    )

    private fun request(
        method: String,
        path: String,
        body: String? = null,
        query: Map<String, String> = emptyMap(),
        token: String? = "2468",
        headers: Map<String, String> = emptyMap(),
        bodyTooLarge: Boolean = false,
        client: String = "192.168.1.10",
    ): ConsoleRequest {
        val mergedHeaders = LinkedHashMap<String, String>()
        if (token != null) mergedHeaders["X-Console-Token"] = token
        mergedHeaders.putAll(headers)
        val raw = body?.toByteArray(StandardCharsets.UTF_8)
        return ConsoleRequest(
            method = method,
            path = path,
            query = query,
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
    fun remindersRoutesEnforceAuthAndThrottle() {
        val port = FakeReminderPort()
        val throttle = ConsoleAuthThrottle(maxFailures = 2, lockDurationMs = 60_000L)
        val endpoint = api(reminders = port, throttle = throttle, clock = { 10_000L })

        assertEquals(401, endpoint.handle(request("GET", "/api/reminders", token = null)).status)
        assertEquals(401, endpoint.handle(request("POST", "/api/reminders", """{"title":"t","dueAtMs":1766725200000}""", token = "bad")).status)
        assertEquals(429, endpoint.handle(request("POST", "/api/reminders/cancel", """{"id":"rem-1"}""", token = "2468")).status)
        assertEquals(429, endpoint.handle(request("POST", "/api/reminders/snooze", """{"id":"rem-1","delayMs":300000}""", token = "2468")).status)
        assertTrue(port.calls.isEmpty())
    }

    @Test
    fun writeRoutesRejectCrossSiteOriginsAndAllowSameOriginOrCli() {
        val port = FakeReminderPort()
        val endpoint = api(reminders = port)

        val crossRoutes = listOf(
            "/api/reminders" to """{"title":"喝水","dueAtMs":1766725200000}""",
            "/api/reminders/cancel" to """{"id":"rem-1"}""",
            "/api/reminders/snooze" to """{"id":"rem-1","delayMs":300000}""",
        )
        for ((path, payload) in crossRoutes) {
            val crossFetch = endpoint.handle(
                request("POST", path, payload, headers = mapOf("Sec-Fetch-Site" to "cross-site", "Host" to "127.0.0.1:8080"))
            )
            assertEquals(403, crossFetch.status)
            assertEquals("forbidden_origin", json(crossFetch)["error"])

            val evilOrigin = endpoint.handle(
                request("POST", path, payload, headers = mapOf("Origin" to "http://evil.example:8080", "Host" to "127.0.0.1:8080"))
            )
            assertEquals(403, evilOrigin.status)
            assertEquals("forbidden_origin", json(evilOrigin)["error"])

            val schemeMismatch = endpoint.handle(
                request("POST", path, payload, headers = mapOf("Origin" to "https://127.0.0.1:8080", "Host" to "127.0.0.1:8080"))
            )
            assertEquals(403, schemeMismatch.status)

            val nullOrigin = endpoint.handle(
                request("POST", path, payload, headers = mapOf("Origin" to "null", "Host" to "127.0.0.1:8080"))
            )
            assertEquals(403, nullOrigin.status)
        }
        assertTrue(port.calls.isEmpty())

        val sameOrigin = endpoint.handle(
            request(
                "POST",
                "/api/reminders",
                """{"title":"吃药","dueAtMs":1766725200000}""",
                headers = mapOf("Origin" to "http://127.0.0.1:8080", "Host" to "127.0.0.1:8080"),
            )
        )
        assertEquals(200, sameOrigin.status)
        val cliCancel = endpoint.handle(request("POST", "/api/reminders/cancel", """{"id":"rem-1"}"""))
        assertEquals(200, cliCancel.status)
        assertEquals(2, port.calls.size)
    }

    @Test
    fun unavailablePortReturns503AndWrongMethodsReturn405() {
        val absent = api(reminders = null)
        assertEquals(503, absent.handle(request("GET", "/api/reminders")).status)
        assertEquals("reminders_unavailable", json(absent.handle(request("GET", "/api/reminders")))["error"])
        assertEquals(503, absent.handle(request("POST", "/api/reminders", """{"title":"ok","dueAtMs":1766725200000}""")).status)
        assertEquals(503, absent.handle(request("POST", "/api/reminders/cancel", """{"id":"rem-1"}""")).status)
        assertEquals(503, absent.handle(request("POST", "/api/reminders/snooze", """{"id":"rem-1","delayMs":60000}""")).status)

        val endpoint = api()
        assertEquals(405, endpoint.handle(request("DELETE", "/api/reminders")).status)
        assertEquals(405, endpoint.handle(request("GET", "/api/reminders/cancel")).status)
        assertEquals(405, endpoint.handle(request("GET", "/api/reminders/snooze")).status)
    }

    @Test
    fun listHandlesIncludeHistoryAndStripsSensitiveKeys() {
        val port = FakeReminderPort()
        val endpoint = api(reminders = port)

        val activeResp = endpoint.handle(request("GET", "/api/reminders"))
        assertEquals(200, activeResp.status)
        val activeBody = json(activeResp)
        assertEquals(true, activeBody["ok"])
        assertEquals("success", activeBody["status"])
        assertEquals(0, activeBody["reconciliationCount"])
        assertFalse("Must never leak raw dedupe_key", activeResp.text().contains("secret-dedupe-key"))
        val readiness = activeBody["readiness"] as Map<*, *>
        assertEquals(true, readiness["notificationsReady"])
        assertEquals(true, readiness["exactAlarmAllowed"])
        val items = activeBody["items"] as List<*>
        val first = items[0] as Map<*, *>
        assertEquals("scheduled", first["status"])
        assertEquals("exact", first["delivery_mode"])
        assertEquals(true, first["delivery_guaranteed"])
        assertEquals("Asia/Shanghai", first["zone_id"])

        assertEquals(200, endpoint.handle(request("GET", "/api/reminders", query = mapOf("includeHistory" to "true"))).status)
        assertEquals(200, endpoint.handle(request("GET", "/api/reminders", query = mapOf("includeHistory" to "1"))).status)
        assertEquals(listOf("list:false", "list:true", "list:true"), port.calls)
    }

    @Test
    fun addValidatesFieldsWithoutLeakingTitleAndMapsPortErrors() {
        val port = FakeReminderPort()
        val endpoint = api(reminders = port)
        val secretTitle = "SECRET_MEDICAL_APPOINTMENT_123"

        assertEquals(413, endpoint.handle(request("POST", "/api/reminders", """{"title":"x","dueAtMs":1766725200000}""", bodyTooLarge = true)).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/reminders", "not-json")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/reminders", """{"title":"   ","dueAtMs":1766725200000}""")).status)

        val tooLongTitle = secretTitle + "a".repeat(121 - secretTitle.length)
        val tooLongResp = endpoint.handle(request("POST", "/api/reminders", """{"title":"$tooLongTitle","dueAtMs":1766725200000}"""))
        assertEquals(400, tooLongResp.status)
        assertFalse(tooLongResp.text().contains(secretTitle))

        val badDueResp = endpoint.handle(request("POST", "/api/reminders", """{"title":"$secretTitle","dueAtMs":0}"""))
        assertEquals(400, badDueResp.status)
        assertFalse(badDueResp.text().contains(secretTitle))

        val negDueResp = endpoint.handle(request("POST", "/api/reminders", """{"title":"$secretTitle","dueAtMs":-5}"""))
        assertEquals(400, negDueResp.status)
        assertFalse(negDueResp.text().contains(secretTitle))

        val fracDueResp = endpoint.handle(request("POST", "/api/reminders", """{"title":"$secretTitle","dueAtMs":1766725200000.5}"""))
        assertEquals(400, fracDueResp.status)
        assertFalse(fracDueResp.text().contains(secretTitle))

        val badZoneResp = endpoint.handle(request("POST", "/api/reminders", """{"title":"$secretTitle","dueAtMs":1766725200000,"zoneId":"Invalid/Zone"}"""))
        assertEquals(400, badZoneResp.status)
        assertFalse(badZoneResp.text().contains(secretTitle))
        assertFalse(badZoneResp.text().contains("Invalid/Zone"))
        assertTrue(port.calls.isEmpty())

        val validTitle = "a".repeat(120)
        val okResp = endpoint.handle(
            request("POST", "/api/reminders", """{"title":"$validTitle","dueAtMs":1766725200000,"zoneId":"Asia/Shanghai","dedupeKey":"dk-1"}""")
        )
        assertEquals(200, okResp.status)
        assertEquals(true, json(okResp)["ok"])
        assertEquals("add:$validTitle:1766725200000:Asia/Shanghai:dk-1", port.calls.single())

        port.addHandler = { _, _, _, _ ->
            linkedMapOf(
                "ok" to false,
                "status" to "error",
                "error_type" to "reconciliation_required",
                "reconciliation_key" to "add:raw-op-key-secret",
                "dedupe_key" to "raw-dedupe-secret",
                "message" to "failed for $secretTitle",
            )
        }
        val reconResp = endpoint.handle(request("POST", "/api/reminders", """{"title":"$secretTitle","dueAtMs":1766725200000}"""))
        assertEquals(409, reconResp.status)
        assertEquals("reconciliation_required", json(reconResp)["error"])
        assertFalse(reconResp.text().contains("raw-op-key-secret"))
        assertFalse(reconResp.text().contains("raw-dedupe-secret"))
        assertFalse(reconResp.text().contains(secretTitle))
    }

    @Test
    fun cancelValidatesIdAndMapsNotFoundAndReconciliationStatuses() {
        val port = FakeReminderPort()
        val endpoint = api(reminders = port)

        assertEquals(400, endpoint.handle(request("POST", "/api/reminders/cancel", """{"id":""}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/reminders/cancel", """{"id":"bad id!"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/reminders/cancel", """{"id":"${"x".repeat(129)}"}""")).status)
        assertTrue(port.calls.isEmpty())

        assertEquals(200, endpoint.handle(request("POST", "/api/reminders/cancel", """{"id":"${"a".repeat(128)}"}""")).status)

        port.cancelHandler = { linkedMapOf("ok" to false, "error" to "not_found") }
        val notFound = endpoint.handle(request("POST", "/api/reminders/cancel", """{"id":"missing-1"}"""))
        assertEquals(404, notFound.status)
        assertEquals("not_found", json(notFound)["error"])

        port.cancelHandler = {
            linkedMapOf(
                "ok" to false,
                "error" to "reconciliation_required",
                "reconciliation_key" to "cancel:op-secret",
                "reconciliation_persisted" to true,
            )
        }
        val conflict = endpoint.handle(request("POST", "/api/reminders/cancel", """{"id":"rem-1"}"""))
        assertEquals(409, conflict.status)
        assertEquals("reconciliation_required", json(conflict)["error"])
        assertFalse(conflict.text().contains("op-secret"))
    }

    @Test
    fun snoozeValidatesIdAndDelayBoundsAndMapsStatuses() {
        val port = FakeReminderPort()
        val endpoint = api(reminders = port)

        assertEquals(400, endpoint.handle(request("POST", "/api/reminders/snooze", """{"id":"rem-1","delayMs":59999}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/reminders/snooze", """{"id":"rem-1","delayMs":86400001}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/reminders/snooze", """{"id":"rem-1"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/reminders/snooze", """{"id":"rem-1","delayMs":60000.5}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/reminders/snooze", """{"id":"bad id","delayMs":60000}""")).status)
        assertTrue(port.calls.isEmpty())

        assertEquals(200, endpoint.handle(request("POST", "/api/reminders/snooze", """{"id":"rem-1","delayMs":60000}""")).status)
        assertEquals(200, endpoint.handle(request("POST", "/api/reminders/snooze", """{"id":"rem-1","delayMs":86400000}""")).status)
        assertEquals(listOf("snooze:rem-1:60000", "snooze:rem-1:86400000"), port.calls)

        port.snoozeHandler = { _, _ -> linkedMapOf("ok" to false, "error" to "not_found") }
        assertEquals(404, endpoint.handle(request("POST", "/api/reminders/snooze", """{"id":"rem-1","delayMs":300000}""")).status)

        port.snoozeHandler = { _, _ ->
            linkedMapOf("ok" to false, "error" to "reconciliation_required", "reconciliation_key" to "snooze:secret")
        }
        val recon = endpoint.handle(request("POST", "/api/reminders/snooze", """{"id":"rem-1","delayMs":300000}"""))
        assertEquals(409, recon.status)
        assertFalse(recon.text().contains("secret"))
    }
}
