package com.example.myapplication.agent.remote

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.FakeSharedPreferences
import com.example.myapplication.agent.toolbox.PocketLists
import com.example.myapplication.agent.toolbox.ReminderStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConsoleListsAndRepeatTest {

    private lateinit var app: Application
    private lateinit var realListsPort: ConsoleListsPort
    private lateinit var realReminderPort: ConsoleReminderPort

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("wrist_lists", Context.MODE_PRIVATE).edit().clear().commit()
        realListsPort = object : ConsoleListsPort {
            override fun execute(plan: Boolean, args: JSONObject): JSONObject =
                PocketLists.execute(app, plan, args)
        }
        realReminderPort = ReminderStoreConsolePort(app)
    }

    private fun api(
        lists: ConsoleListsPort? = realListsPort,
        reminders: ConsoleReminderPort? = realReminderPort,
    ): ConsoleApi = ConsoleApi(
        settings = AgentPreferencesSettingsPort(AgentPreferences(FakeSharedPreferences())),
        capabilities = { emptyMap() },
        actions = { "" },
        assets = { null },
        token = { "2468" },
        serverPort = { 8080 },
        uptime = { 100L },
        reminders = reminders,
        lists = lists,
    )

    private fun request(
        method: String,
        path: String,
        body: String? = null,
        query: Map<String, String> = emptyMap(),
        token: String? = "2468",
        headers: Map<String, String> = emptyMap(),
        bodyTooLarge: Boolean = false,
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
            client = "192.168.1.20",
        )
    }

    private fun json(response: ConsoleResponse): Map<String, Any?> =
        requireNotNull(ConsoleJson.parseObject(response.text())) {
            "Expected JSON response, got: ${response.text()}"
        }

    @Test
    fun listsAndPauseResumeRoutesEnforceAuthOrigin503AndMethods() {
        val endpoint = api()
        val authCases = listOf(
            request("GET", "/api/lists", token = null),
            request("POST", "/api/lists", """{"store":"personal","action":"summary"}""", token = "bad"),
            request("POST", "/api/reminders/pause", """{"id":"rem-1"}""", token = null),
            request("POST", "/api/reminders/resume", """{"id":"rem-1"}""", token = "bad"),
        )
        for (req in authCases) {
            assertEquals("${req.method} ${req.path} should require auth", 401, endpoint.handle(req).status)
        }

        val originCases = listOf(
            request("GET", "/api/lists", headers = mapOf("Sec-Fetch-Site" to "cross-site", "Host" to "127.0.0.1:8080")),
            request("GET", "/api/lists", headers = mapOf("Origin" to "http://evil.example:8080", "Host" to "127.0.0.1:8080")),
            request("POST", "/api/lists", """{"store":"personal","action":"summary"}""", headers = mapOf("Origin" to "null", "Host" to "127.0.0.1:8080")),
            request("POST", "/api/lists", """{"store":"personal","action":"summary"}""", headers = mapOf("Origin" to "https://127.0.0.1:8080", "Host" to "127.0.0.1:8080")),
            request("POST", "/api/reminders/pause", """{"id":"rem-1"}""", headers = mapOf("Sec-Fetch-Site" to "cross-site", "Host" to "127.0.0.1:8080")),
            request("POST", "/api/reminders/resume", """{"id":"rem-1"}""", headers = mapOf("Origin" to "http://evil.example:8080", "Host" to "127.0.0.1:8080")),
        )
        for (req in originCases) {
            val resp = endpoint.handle(req)
            assertEquals("${req.method} ${req.path} should reject bad origin", 403, resp.status)
            assertEquals("forbidden_origin", json(resp)["error"])
        }

        val absent = api(lists = null, reminders = null)
        val missingListsGet = absent.handle(request("GET", "/api/lists"))
        assertEquals(503, missingListsGet.status)
        assertEquals("lists_unavailable", json(missingListsGet)["error"])
        val missingListsPost = absent.handle(request("POST", "/api/lists", """{"store":"personal","action":"summary"}"""))
        assertEquals(503, missingListsPost.status)
        assertEquals("lists_unavailable", json(missingListsPost)["error"])
        assertEquals(503, absent.handle(request("POST", "/api/reminders/pause", """{"id":"rem-1"}""")).status)
        assertEquals(503, absent.handle(request("POST", "/api/reminders/resume", """{"id":"rem-1"}""")).status)

        assertEquals(405, endpoint.handle(request("DELETE", "/api/lists")).status)
        assertEquals(405, endpoint.handle(request("GET", "/api/reminders/pause")).status)
        assertEquals(405, endpoint.handle(request("GET", "/api/reminders/resume")).status)
    }

    @Test
    fun listsValidatesStoreActionAndFieldsStrictly() {
        val endpoint = api()

        assertEquals(400, endpoint.handle(request("GET", "/api/lists", query = mapOf("store" to "invalid"))).status)
        assertEquals(400, endpoint.handle(request("GET", "/api/lists", query = mapOf("store" to "personal", "list" to "unknown"))).status)
        assertEquals(400, endpoint.handle(request("GET", "/api/lists", query = mapOf("store" to "plan", "list" to "shopping"))).status)
        assertEquals(400, endpoint.handle(request("GET", "/api/lists", query = mapOf("include_done" to "maybe"))).status)
        assertEquals(400, endpoint.handle(request("GET", "/api/lists", query = mapOf("offset" to "-1"))).status)

        assertEquals(413, endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"summary"}""", bodyTooLarge = true)).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/lists", "not-json")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/lists", """{"store":"other","action":"summary"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"list"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"drop_all"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/lists", """{"store":"plan","action":"add","list":"notes","text":"x"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"add","text":"   "}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"add","list":"expenses","text":"coffee","amount":"0"}""")).status)
        assertEquals(400, endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"complete","id":"bad id!"}""")).status)
        assertEquals(404, endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"remove","id":"missing-id-123"}""")).status)
    }

    @Test
    fun listsEndToEndSupportsAddSearchCompleteReopenMergeDuplicatesExpensesAndPlanIsolation() {
        val endpoint = api()
        val sameOrigin = mapOf("Origin" to "http://127.0.0.1:8080", "Host" to "127.0.0.1:8080")

        val add1 = json(endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"add","list":"shopping","text":"Milk"}""", headers = sameOrigin)))
        val add2 = json(endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"add","list":"shopping","text":"  milk  "}""", headers = sameOrigin)))
        val add3 = json(endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"add","list":"shopping","text":"Bread"}""", headers = sameOrigin)))
        assertEquals(true, add1["ok"])
        assertEquals(true, add2["ok"])
        assertEquals(true, add3["ok"])
        val firstId = add1["id"] as String
        val dupId = add2["id"] as String

        val initial = json(endpoint.handle(request("GET", "/api/lists", query = mapOf("store" to "personal", "list" to "shopping"), headers = sameOrigin)))
        assertEquals(true, initial["ok"])
        assertEquals("personal", initial["store"])
        val initialSummary = initial["summary"] as Map<*, *>
        assertEquals(3, initialSummary["total_count"])
        assertEquals(3, initialSummary["open_count"])
        assertEquals(0, initialSummary["done_count"])
        assertEquals(1, initialSummary["duplicate_group_count"])
        assertEquals(3, (initial["items"] as List<*>).size)

        val completeResp = json(endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"complete","list":"shopping","id":"$dupId"}""")))
        assertEquals(true, completeResp["ok"])
        assertEquals(true, completeResp["done"])

        val openOnly = json(endpoint.handle(request("GET", "/api/lists", query = mapOf("store" to "personal", "list" to "shopping", "include_done" to "false"))))
        assertEquals(2, (openOnly["items"] as List<*>).size)
        assertEquals(1, (openOnly["summary"] as Map<*, *>)["done_count"])

        val mergeResp = json(endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"merge_duplicates","list":"shopping"}""")))
        assertEquals(true, mergeResp["ok"])
        assertEquals(1, mergeResp["merged_count"])
        assertEquals(2, mergeResp["remaining_count"])

        val afterMerge = json(endpoint.handle(request("GET", "/api/lists", query = mapOf("store" to "personal", "list" to "shopping", "query" to "milk"))))
        val mergedItems = afterMerge["items"] as List<*>
        assertEquals(1, mergedItems.size)
        val surviving = mergedItems[0] as Map<*, *>
        assertEquals(firstId, surviving["id"])
        assertEquals(true, surviving["done"])

        val reopenResp = json(endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"reopen","list":"shopping","id":"$firstId"}""")))
        assertEquals(false, reopenResp["done"])

        val expenseResp = json(endpoint.handle(request("POST", "/api/lists", """{"store":"personal","action":"add","list":"expenses","text":"Lunch","amount":"12.5"}""")))
        assertEquals(true, expenseResp["ok"])
        val expensesGet = json(endpoint.handle(request("GET", "/api/lists", query = mapOf("store" to "personal", "list" to "expenses"))))
        val expenseItem = (expensesGet["items"] as List<*>).single() as Map<*, *>
        assertEquals("12.50", expenseItem["amount"])

        val planAdd = json(endpoint.handle(request("POST", "/api/lists", """{"store":"plan","action":"add","text":"Ship console checklists"}""")))
        assertEquals(true, planAdd["ok"])
        assertEquals("plan", planAdd["store"])
        val planId = planAdd["id"] as String

        val planGet = json(endpoint.handle(request("GET", "/api/lists", query = mapOf("store" to "plan"))))
        assertEquals(1, (planGet["summary"] as Map<*, *>)["total_count"])
        assertEquals("plan", planGet["list"])

        val postSearch = json(endpoint.handle(request("POST", "/api/lists", """{"store":"plan","action":"search","query":"console","include_done":true,"offset":0}""")))
        assertEquals(1, postSearch["matched_count"])

        val postSummary = json(endpoint.handle(request("POST", "/api/lists", """{"store":"plan","action":"summary"}""")))
        assertEquals(1, postSummary["total_count"])

        val removePlan = json(endpoint.handle(request("POST", "/api/lists", """{"store":"plan","action":"remove","id":"$planId"}""")))
        assertEquals(true, removePlan["ok"])
        assertEquals(0, (json(endpoint.handle(request("GET", "/api/lists", query = mapOf("store" to "plan"))))["summary"] as Map<*, *>)["total_count"])
        assertEquals(3, (json(endpoint.handle(request("GET", "/api/lists", query = mapOf("store" to "personal"))))["summary"] as Map<*, *>)["total_count"])
    }

    @Test
    fun remindersRepeatCreationPauseAndResumeUseRealReminderStore() {
        val endpoint = api()
        val futureDue = System.currentTimeMillis() + 3_600_000L

        val badRepeatType = endpoint.handle(
            request("POST", "/api/reminders", """{"title":"Daily walk","dueAtMs":$futureDue,"repeat":42}""")
        )
        assertEquals(400, badRepeatType.status)
        assertEquals("bad_type", json(badRepeatType)["error"])

        val badRepeatValue = endpoint.handle(
            request("POST", "/api/reminders", """{"title":"Daily walk","dueAtMs":$futureDue,"repeat":"hourly"}""")
        )
        assertEquals(400, badRepeatValue.status)
        assertEquals("bad_value", json(badRepeatValue)["error"])
        assertEquals("repeat", json(badRepeatValue)["field"])

        val createdResp = endpoint.handle(
            request("POST", "/api/reminders", """{"title":"Daily walk","dueAtMs":$futureDue,"zoneId":"UTC","repeat":"daily"}""")
        )
        assertEquals(200, createdResp.status)
        val created = json(createdResp)
        assertEquals(true, created["ok"])
        assertEquals("daily", created["repeat"])
        assertEquals(false, created["paused"])
        val dailyId = created["id"] as String

        val defaultRepeatResp = endpoint.handle(
            request("POST", "/api/reminders", """{"title":"One-off","dueAtMs":${futureDue + 60_000L},"zoneId":"UTC"}""")
        )
        assertEquals(200, defaultRepeatResp.status)
        assertEquals("once", json(defaultRepeatResp)["repeat"])

        val listedBefore = json(endpoint.handle(request("GET", "/api/reminders")))
        val itemsBefore = listedBefore["items"] as List<*>
        val dailyBefore = itemsBefore.map { it as Map<*, *> }.first { it["id"] == dailyId }
        assertEquals("daily", dailyBefore["repeat"])
        assertEquals(false, dailyBefore["paused"])
        assertEquals("scheduled", dailyBefore["status"])

        assertEquals(400, endpoint.handle(request("POST", "/api/reminders/pause", """{"id":"bad id!"}""")).status)
        assertEquals(404, endpoint.handle(request("POST", "/api/reminders/pause", """{"id":"missing-rem-1"}""")).status)
        assertEquals(404, endpoint.handle(request("POST", "/api/reminders/resume", """{"id":"missing-rem-1"}""")).status)

        val pauseResp = endpoint.handle(request("POST", "/api/reminders/pause", """{"id":"$dailyId"}"""))
        assertEquals(200, pauseResp.status)
        val pausedBody = json(pauseResp)
        assertEquals(true, pausedBody["ok"])
        assertEquals("paused", pausedBody["status"])
        assertEquals(true, pausedBody["paused"])
        assertEquals("paused", pausedBody["delivery_mode"])
        assertFalse(pauseResp.text().contains("dedupe_key"))

        assertEquals(409, endpoint.handle(request("POST", "/api/reminders/pause", """{"id":"$dailyId"}""")).status)

        val listedPaused = json(endpoint.handle(request("GET", "/api/reminders")))
        val dailyPaused = (listedPaused["items"] as List<*>).map { it as Map<*, *> }.first { it["id"] == dailyId }
        assertEquals("scheduled", dailyPaused["status"])
        assertEquals(true, dailyPaused["paused"])
        assertEquals("paused", dailyPaused["delivery_mode"])
        assertEquals("daily", dailyPaused["repeat"])

        val resumeResp = endpoint.handle(request("POST", "/api/reminders/resume", """{"id":"$dailyId"}"""))
        assertEquals(200, resumeResp.status)
        val resumedBody = json(resumeResp)
        assertEquals(true, resumedBody["ok"])
        assertEquals("scheduled", resumedBody["status"])
        assertEquals(false, resumedBody["paused"])
        assertEquals("daily", resumedBody["repeat"])

        assertEquals(409, endpoint.handle(request("POST", "/api/reminders/resume", """{"id":"$dailyId"}""")).status)

        val listedResumed = json(endpoint.handle(request("GET", "/api/reminders")))
        val dailyResumed = (listedResumed["items"] as List<*>).map { it as Map<*, *> }.first { it["id"] == dailyId }
        assertEquals("scheduled", dailyResumed["status"])
        assertEquals(false, dailyResumed["paused"])
        assertTrue(dailyResumed["delivery_mode"] != ReminderStore.MODE_PAUSED)
    }
}
