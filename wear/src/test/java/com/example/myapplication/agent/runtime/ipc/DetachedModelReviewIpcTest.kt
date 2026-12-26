package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.ProviderProfile
import com.example.myapplication.agent.ProviderProfileBook
import com.example.myapplication.agent.broker.BrokerProfile
import com.example.myapplication.agent.broker.ProfileModelTransport
import com.example.myapplication.presentation.ui.settings.OwnerActionRunner
import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetachedModelReviewIpcTest {
    private val first = ProviderProfile(
        id = "prof_a",
        name = "Alpha",
        baseUrl = "https://alpha.example/v1",
        apiKey = "sk-alpha-secret",
        modelName = "model-a",
        apiProtocol = "OPENAI_CHAT",
    )
    private val second = ProviderProfile(
        id = "prof_b",
        name = "Beta",
        baseUrl = "https://beta.example",
        apiKey = "sk-beta-secret",
        modelName = "model-b",
        apiProtocol = "ANTHROPIC_MESSAGES",
    )
    private val main = ProviderProfile(
        id = "prof_main",
        name = "Main",
        baseUrl = "https://main.example/v1",
        apiKey = "sk-main-secret",
        modelName = "model-m",
        apiProtocol = "OPENAI_RESPONSES",
    )
    private val mainRoute = ProfileModelTransport.reviewRoute(
        BrokerProfile(main.id, main.modelName, main.baseUrl, listOf(main.apiKey), "openai_responses"),
    )

    private fun request(
        sessionId: String = "session_1",
        prompt: String = "Review this plan",
        firstProfileId: String = first.id,
        secondProfileId: String = second.id,
        synthesizerProfileId: String? = null,
        rounds: Int = 1,
        maxCalls: Int = 4,
        retries: Int = 1,
        chinese: Boolean = true,
    ) = DetachedModelReviewRequest(
        sessionId = sessionId,
        prompt = prompt,
        firstProfileId = firstProfileId,
        secondProfileId = secondProfileId,
        synthesizerProfileId = synthesizerProfileId,
        rounds = rounds,
        maxCalls = maxCalls,
        retries = retries,
        chinese = chinese,
    )

    @Test
    fun resolvesValidTwoReviewerPlanWithoutLoopbackAndRequiringWorkspace() {
        val book = ProviderProfileBook(profiles = listOf(first, second), activeProfileId = first.id)
        val optIn = buildDetachedModelReviewOptIn(
            book = book,
            activeRoute = null,
            callBudget = 8,
            requestRetries = 1,
            request = request(),
        )
        assertNotNull(optIn)
        val review = checkNotNull(optIn!!.localReview)
        assertFalse(optIn.loopback)
        assertTrue(optIn.requireWorkspace)
        assertEquals(setOf(first.id, second.id), optIn.profileIds)
        assertEquals(optIn.profileIds, review.expected.keys)
        assertEquals(listOf(first.id, second.id), review.reviewers)
        assertNull(review.synthesizer)
        assertEquals(mapOf(first.id to "Alpha", second.id to "Beta"), review.labels)
        assertEquals("https://alpha.example/v1/chat/completions", review.expected[first.id]?.endpoint)
        assertEquals("https://beta.example/v1/messages", review.expected[second.id]?.endpoint)
        assertEquals(1, review.rounds)
        assertEquals(4, review.maxCalls)
        assertEquals(1, review.retries)
        assertTrue(review.chinese)
    }

    @Test
    fun resolvesSynthesizerOnlyWhenActiveProfileAndRouteMatch() {
        val book = ProviderProfileBook(profiles = listOf(first, second, main), activeProfileId = main.id)
        val accepted = buildDetachedModelReviewOptIn(
            book = book,
            activeRoute = mainRoute,
            callBudget = 8,
            requestRetries = 1,
            request = request(synthesizerProfileId = main.id, maxCalls = 6),
        )
        assertNotNull(accepted)
        assertEquals(setOf(first.id, second.id, main.id), accepted!!.profileIds)
        assertEquals(main.id, accepted.localReview!!.synthesizer)

        assertNull(
            "synthesizer must match stored activeProfileId",
            buildDetachedModelReviewOptIn(
                book = book,
                activeRoute = mainRoute,
                callBudget = 8,
                requestRetries = 1,
                request = request(synthesizerProfileId = first.id, maxCalls = 6),
            ),
        )
        assertNull(
            "synthesizer requires live active route",
            buildDetachedModelReviewOptIn(
                book = book,
                activeRoute = null,
                callBudget = 8,
                requestRetries = 1,
                request = request(synthesizerProfileId = main.id, maxCalls = 6),
            ),
        )
        assertNull(
            "drifted active route must fail closed",
            buildDetachedModelReviewOptIn(
                book = book,
                activeRoute = mainRoute.copy(endpoint = "https://other.example/responses"),
                callBudget = 8,
                requestRetries = 1,
                request = request(synthesizerProfileId = main.id, maxCalls = 6),
            ),
        )
    }

    @Test
    fun allowsSynthesizerMatchingOneReviewerWhenItIsTheActiveProfile() {
        val firstRoute = ProfileModelTransport.reviewRoute(
            BrokerProfile(first.id, first.modelName, first.baseUrl, listOf(first.apiKey), "openai_chat"),
        )
        val book = ProviderProfileBook(profiles = listOf(first, second), activeProfileId = first.id)
        val optIn = buildDetachedModelReviewOptIn(
            book = book,
            activeRoute = firstRoute,
            callBudget = 8,
            requestRetries = 1,
            request = request(synthesizerProfileId = first.id, maxCalls = 6),
        )
        assertNotNull(optIn)
        assertEquals(setOf(first.id, second.id), optIn!!.profileIds)
        assertEquals(first.id, optIn.localReview!!.synthesizer)
    }

    @Test
    fun acceptsExactMaximumBoundaries() {
        val book = ProviderProfileBook(profiles = listOf(first, second, main), activeProfileId = main.id)
        val optIn = buildDetachedModelReviewOptIn(
            book = book,
            activeRoute = mainRoute,
            callBudget = 32,
            requestRetries = 3,
            request = request(
                prompt = "a".repeat(OwnerActionRunner.MODEL_PROMPT_MAX),
                synthesizerProfileId = main.id,
                rounds = 3,
                maxCalls = 28,
                retries = 3,
                chinese = false,
            ),
        )
        assertNotNull(optIn)
        assertFalse(optIn!!.loopback)
        assertTrue(optIn.requireWorkspace)
        assertEquals(28, optIn.localReview!!.maxCalls)
        assertFalse(optIn.localReview!!.chinese)
    }

    @Test
    fun rejectsMissingDuplicateAndIneligibleProfiles() {
        val book = ProviderProfileBook(profiles = listOf(first, second), activeProfileId = first.id)
        assertNull(buildDetachedModelReviewOptIn(book, null, 8, 1, request(secondProfileId = "missing")))
        assertNull(
            buildDetachedModelReviewOptIn(
                ProviderProfileBook(listOf(first, first, second), first.id),
                null,
                8,
                1,
                request(),
            ),
        )

        val ineligible = listOf(
            second.copy(baseUrl = "http://beta.example"),
            second.copy(baseUrl = "https://beta.example?leak=1"),
            second.copy(baseUrl = "https://user:pass@beta.example"),
            second.copy(apiKey = "   ", apiKeys = emptyList()),
            second.copy(apiProtocol = "unsupported"),
        )
        for (bad in ineligible) {
            assertNull(
                "ineligible profile must be rejected: ${bad.baseUrl}/${bad.apiProtocol}",
                buildDetachedModelReviewOptIn(
                    ProviderProfileBook(listOf(first, bad), first.id),
                    null,
                    8,
                    1,
                    request(),
                ),
            )
        }
    }

    @Test
    fun rejectsInvalidIdentifiersPromptDistinctnessAndBounds() {
        val book = ProviderProfileBook(profiles = listOf(first, second, main), activeProfileId = main.id)
        val invalid = listOf(
            request(sessionId = "   "),
            request(prompt = "   "),
            request(prompt = "x".repeat(OwnerActionRunner.MODEL_PROMPT_MAX + 1)),
            request(firstProfileId = first.id, secondProfileId = first.id),
            request(synthesizerProfileId = ""),
            request(synthesizerProfileId = "bad id"),
            request(rounds = 0, maxCalls = 0),
            request(rounds = 4, maxCalls = 8),
            request(retries = -1, maxCalls = 2),
            request(retries = 4, maxCalls = 8),
            request(retries = 0, maxCalls = 2),
            request(rounds = 1, maxCalls = 3, retries = 1),
            request(rounds = 1, maxCalls = 5, retries = 1),
            request(rounds = 1, maxCalls = 1, retries = 1),
        )
        for (bad in invalid) {
            assertNull("invalid request must fail closed: $bad", buildDetachedModelReviewOptIn(book, mainRoute, 8, 1, bad))
        }
        assertNull(
            "callBudget below minimum required calls must fail closed",
            buildDetachedModelReviewOptIn(book, mainRoute, callBudget = 1, requestRetries = 1, request = request(maxCalls = 1)),
        )
    }

    @Test
    fun clientStartReviewBundleNeverCarriesCredentialsOrEndpoints() {
        val client = readProjectFile("src/main/java/com/example/myapplication/agent/runtime/ipc/RuntimeWorkerClient.kt")
        val recoverySet = client.substringAfter("private val receiptRecoveryOperations = setOf(").substringBefore(")")
        assertTrue("start_review must support read-only receipt recovery", "\"start_review\"" in recoverySet)

        val method = client.substringAfter("internal fun startModelReview(")
            .substringBefore("override fun stopTask(")
        assertTrue("startModelReview must enforce worker thread", "requireWorkerThread()" in method)
        assertTrue("startModelReview must send start_review", "request(\"start_review\", args)" in method)
        assertTrue("startModelReview must notify accepted task", "if (accepted) onTaskAccepted()" in method)
        for (forbidden in listOf("apiKey", "apiKeys", "baseUrl", "ReviewRoute", "\"route\"", "\"routes\"")) {
            assertFalse("Binder bundle must never contain $forbidden", forbidden in method)
        }
    }

    @Test
    fun serviceStartReviewStaysBehindDetachedGateAndForbiddenKeyCheck() {
        val service = readProjectFile("src/main/java/com/example/myapplication/agent/runtime/ipc/RuntimeWorkerService.kt")
        val handler = service.substringAfter("if (operation == \"start_review\") {")
            .substringBefore("val result = when (operation)")
        assertTrue("service must reject payload or forbidden credential keys", "FORBIDDEN_REVIEW_KEYS" in handler)
        assertTrue("service must use startReviewAfterGate", "startReviewAfterGate(" in handler)

        val startFn = service.substringAfter("private fun startReviewAfterGate(")
            .substringBefore("private fun runHistoryRequest(")
        assertTrue("service must re-check detachedWorkerAllowed before starting", "dependencies.detachedWorkerAllowed()" in startFn)
        assertTrue("service must use deferredStarts", "deferredStarts.reserve(" in startFn && "deferredStarts.commit(" in startFn)
        assertTrue("service must enter AgentRuntime via startTaskWithModels", "runtime.startTaskWithModels(" in startFn)
    }
}
