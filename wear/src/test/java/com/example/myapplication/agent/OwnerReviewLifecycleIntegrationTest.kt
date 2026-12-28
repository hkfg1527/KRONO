package com.example.myapplication.agent

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.broker.BrokerProfile
import com.example.myapplication.agent.broker.LocalModelReview
import com.example.myapplication.agent.broker.ModelAccessFailure
import com.example.myapplication.agent.broker.ModelUpstream
import com.example.myapplication.agent.broker.OWNER_REVIEW_PREFIX
import com.example.myapplication.agent.broker.ProfileModelTransport
import com.example.myapplication.agent.broker.ReviewStatus
import com.example.myapplication.agent.broker.TaskModelOptIn
import com.example.myapplication.agent.broker.UpstreamResult
import com.example.myapplication.agent.contract.ConversationBlock
import com.example.myapplication.agent.runtime.AgentRuntime
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.agent.workspace.TaskWorkspaceContext
import com.example.myapplication.agent.workspace.TaskWorkspaceStore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import java.nio.file.Files
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OwnerReviewLifecycleIntegrationTest {
    @get:Rule val temp = TemporaryFolder()
    private val profiles = listOf(
        ProviderProfile("first", "First", "https://fixture.invalid/a", "fixture-secret-a", "alpha"),
        ProviderProfile("second", "Second", "https://fixture.invalid/b", "fixture-secret-b", "beta"),
        ProviderProfile("main", "Main", "https://fixture.invalid/c", "fixture-secret-c", "gamma"),
    )
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private fun prefs() = AgentPreferences(FakeSharedPreferences()).apply {
        wifiOnlyRequests = false
        requestRetries = 0
        compactStrategy = "trim"
        keepLastTurns = 1
        saveProviderProfiles(ProviderProfileBook(profiles, "main"))
    }
    private fun approved(rounds: Int = 2, limit: Int = 4, main: Boolean = false,
        requireWorkspace: Boolean = false,
    ): TaskModelOptIn {
        val targets = profiles.take(if (main) 3 else 2)
        val review = LocalModelReview(targets.associate { p -> p.id to ProfileModelTransport.reviewRoute(
            BrokerProfile(p.id, p.modelName, p.baseUrl, listOf(p.apiKey))
        ) }, listOf("first", "second"), "main".takeIf { main }, targets.associate { it.id to it.name }, rounds, limit, 0)
        return TaskModelOptIn(review.expected.keys, localReview = review, requireWorkspace = requireWorkspace)
    }
    private fun owner(store: SessionStore, settings: AgentPreferences, taskWorkspaces: TaskWorkspaceStore? = null,
        transport: ModelUpstream,
    ): AgentRuntime = AgentRuntime(store, {
        AgentRepository(AgentDispatcher(app, AgentToolRegistry(app, settings), settings,
            RuntimeDependencies.from(app).privilege, transport), settings)
    }, taskWorkspaces = taskWorkspaces)
    private fun report(session: ChatSession) = session.conversationBlocks.filterIsInstance<ConversationBlock.Text>()
        .last { it.id.startsWith(OWNER_REVIEW_PREFIX) }
    private suspend fun waitFor(owner: AgentRuntime, sid: String, status: TaskStatus): ChatSession =
        withTimeout(8_000) { owner.state.first { snapshot -> snapshot.sessions.any { it.id == sid && it.taskStatus == status } } }
            .sessions.first { it.id == sid }

    @Test fun confirmedReviewRequiresRealLeaseAndNormalCompletionReclaimsIt() = runBlocking {
        val missingHome = temp.newFolder()
        val refusing = owner(SessionStore(File(missingHome, "sessions.txt")), prefs()) { _, _, _, _, _ ->
            error("dispatch without a task workspace must be refused")
        }
        try {
            val id = refusing.state.value.activeSessionId
            assertTrue(refusing.startTaskWithModels(id, "review", approved(requireWorkspace = true)))
            val failure = report(waitFor(refusing, id, TaskStatus.FAILED))
            assertTrue(failure.content.startsWith(ReviewStatus.NOT_SENT.en))
            assertTrue(failure.content.contains("workspace is unavailable"))
            assertTrue(failure.content.contains("Requests attempted: 0"))
        } finally { refusing.shutdown() }

        val home = temp.newFolder()
        val calls = AtomicInteger()
        val runtime = owner(SessionStore(File(home, "sessions.txt")), prefs(), TaskWorkspaceStore(home)) { _, _, _, _, attempt ->
            assertNotNull(currentCoroutineContext()[TaskWorkspaceContext]?.lease)
            attempt.markDispatched()
            calls.incrementAndGet()
            UpstreamResult(200, "fixture answer")
        }
        try {
            val id = runtime.state.value.activeSessionId
            assertTrue(runtime.startTaskWithModels(id, "review", approved(requireWorkspace = true)))
            val done = report(waitFor(runtime, id, TaskStatus.COMPLETED))
            assertTrue(done.content.startsWith(ReviewStatus.COMPLETED.en))
            assertEquals(4, calls.get())
            withTimeout(8_000) {
                while (Files.newDirectoryStream(home.toPath().resolve("task-workspaces-v1"), "task-*")
                    .use { it.iterator().hasNext() }) delay(10)
            }
        } finally { runtime.shutdown() }
    }

    @Test fun failedSecondRoundPersistsPartialResultInOriginalSessionAndNeverInHistory() = runBlocking {
        val store = SessionStore(File(temp.root, "sessions.txt"))
        val history = (1..8).flatMap {
            listOf(ChatMessage(AgentRole.USER, "old-$it"), ChatMessage(AgentRole.ASSISTANT, "reply-$it"))
        }
        val original = ChatSession(id = "original", title = "Original", history = history)
        store.save(listOf(original), original.id).getOrThrow()
        val settings = prefs()
        val attempts = AtomicInteger()
        val nextEntered = CompletableDeferred<Unit>()
        val allowFailure = CompletableDeferred<Unit>()
        val runtime = owner(store, settings) { _, _, _, _, attempt ->
            attempt.markDispatched()
            when (attempts.incrementAndGet()) {
                1, 2 -> UpstreamResult(200, "review-only quotation fixture-secret-a")
                else -> {
                    nextEntered.complete(Unit)
                    allowFailure.await()
                    UpstreamResult(503)
                }
            }
        }
        val other = runtime.createSession("other").id
        try {
            assertTrue(runtime.startTaskWithModels(original.id, "private-review-prompt", approved()))
            withTimeout(8_000) { nextEntered.await() }
            assertTrue(runtime.switchSession(other))
            allowFailure.complete(Unit)
            val partial = waitFor(runtime, original.id, TaskStatus.FAILED)
            assertTrue(report(partial).content.startsWith(ReviewStatus.PARTIAL.en))
            assertTrue(report(partial).content.contains("1/2"))
            assertTrue(report(partial).content.contains("Requests attempted: 3"))
            assertFalse(report(partial).content.contains("fixture-secret-a"))
            assertEquals(history, partial.history)
            assertTrue(runtime.state.value.activeSession.conversationBlocks.none { it.id.startsWith(OWNER_REVIEW_PREFIX) })
            runtime.compactSession(original.id)
            assertTrue(runtime.state.value.sessions.first { it.id == original.id }.history
                .none { it.content.orEmpty().contains("review") })
        } finally {
            allowFailure.complete(Unit)
            runtime.shutdown()
        }
        val reopened = owner(store, settings) { _, _, _, _, _ -> error("cold start must not resend") }
        try {
            val persisted = reopened.state.value.sessions.first { it.id == original.id }
            assertTrue(report(persisted).content.startsWith(ReviewStatus.PARTIAL.en))
            assertTrue(persisted.history.none { it.content.orEmpty().contains("review") })
            assertEquals(3, attempts.get())
        } finally {
            reopened.shutdown()
        }
    }

    @Test fun noSendUnknownBudgetAndSynthesisFailureAreDistinct() = runBlocking {
        suspend fun run(mode: String, expected: ReviewStatus, sent: Int, main: Boolean = false) {
            val settings = prefs().apply { if (mode == "budget") modelCallBudget = 2 }
            val store = SessionStore(File(temp.newFolder(), "sessions.txt"))
            val calls = AtomicInteger()
            val runtime = owner(store, settings) { profile, _, _, _, attempt ->
                if (mode == "not-sent") throw ModelAccessFailure("fixture_preflight", 503)
                attempt.markDispatched()
                calls.incrementAndGet()
                if (mode == "unknown" || profile.id == "main") UpstreamResult(503)
                else UpstreamResult(200, "kept quotation")
            }
            try {
                val id = runtime.state.value.activeSessionId
                assertTrue(runtime.startTaskWithModels(id, "bounded task", approved(main = main, limit = if (main) 5 else 4)))
                val result = report(waitFor(runtime, id, TaskStatus.FAILED))
                assertTrue(result.content, result.content.startsWith(expected.en))
                assertTrue(result.content.contains("Requests attempted: $sent"))
                assertEquals(sent, calls.get())
            } finally { runtime.shutdown() }
        }
        run("not-sent", ReviewStatus.NOT_SENT, 0)
        run("unknown", ReviewStatus.UNKNOWN, 1)
        run("budget", ReviewStatus.BUDGET, 2)
        run("synthesis", ReviewStatus.PARTIAL, 5, main = true)
    }

    @Test fun cancellationAndDeletionRejectLateAnswersAndColdRestoreDoesNotReplay() = runBlocking {
        val settings = prefs()
        val store = SessionStore(File(temp.root, "sessions.txt"))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = owner(store, settings) { _, _, _, _, attempt ->
            attempt.markDispatched()
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            UpstreamResult(200, "late answer must never appear")
        }
        val original = runtime.state.value.activeSessionId
        val coldStore = SessionStore(File(temp.newFolder(), "sessions.txt"))
        try {
            assertTrue(runtime.startTaskWithModels(original, "review", approved()))
            withTimeout(8_000) { entered.await() }
            val snapshot = runtime.state.value
            coldStore.save(snapshot.sessions, original).getOrThrow()
            runtime.stopTask(original)
            val cancelled = waitFor(runtime, original, TaskStatus.CANCELLED)
            assertTrue(report(cancelled).content.startsWith(ReviewStatus.CANCELLED.en))
            assertTrue(report(cancelled).content.contains("Requests attempted: 1"))
            runtime.deleteSession(original)
            release.complete(Unit)
            assertFalse(runtime.state.value.sessions.any { it.id == original })
            assertTrue(runtime.state.value.sessions.all { it.conversationBlocks.none { block ->
                block is ConversationBlock.Text && block.content.contains("late answer")
            } })
        } finally { release.complete(Unit); runtime.shutdown() }

        val cold = owner(coldStore, settings) { _, _, _, _, _ -> error("no replay on cold start") }
        try {
            val restored = cold.state.value.sessions.first { it.id == original }
            assertEquals(TaskStatus.INTERRUPTED, restored.taskStatus)
            assertTrue(report(restored).content.startsWith(ReviewStatus.INTERRUPTED.en))
            assertFalse(report(restored).isStreaming)
        } finally { cold.shutdown() }
    }
}
