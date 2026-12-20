package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.ExtensionKind
import com.example.myapplication.agent.broker.ReviewRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class OwnerModelAdmissionR6Test {
    private val a = profile("one")
    private val b = profile("two")
    private val main = profile("active")

    @Test fun admittedSynthesisUsesTheCurrentlyPinnedRouteAndCurrentLimits() {
        val profiles = listOf(a, b, main)
        val real = pinnedOwnerReviewChoices("session", "current", profiles, main.id, main.route, 5, 0)
        assertEquals(main, real.main)
        assertEquals(0, real.retries)
        assertEquals(3, real.maximum(rounds = 1, synthesize = true))
        assertTrue(real.accepts(OwnerAction.Models("session", "review", a, b, synthesizer = main,
            maxCalls = 3, retries = 0)))
        val staleMain = pinnedOwnerReviewChoices("session", "current", profiles, main.id,
            main.route!!.copy(protocol = "anthropic_messages"), 5, 0)
        assertNull(staleMain.main)
        assertFalse(staleMain.accepts(OwnerAction.Models("session", "review", a, b, synthesizer = main,
            maxCalls = 3, retries = 0)))
        assertNull(pinnedOwnerReviewChoices("session", "current", profiles, a.id, main.route, 5, 0).main)
    }

    @Test fun oneConfirmationCanOnlyIssueOneForwardableModelGrant() = runTest {
        val action = OwnerAction.Models("session", "review", a, b)
        val signoff = OwnerActionPermit.confirm(action)
        val attempts = List(16) { async(Dispatchers.Default) { ConfirmedOwnerModelTask.claim(signoff) } }
        val grants = attempts.mapNotNull { it.await() }
        assertEquals(1, grants.size)
        assertEquals(action, grants.single().take())
        assertNull(grants.single().take())
        assertNull(ConfirmedOwnerModelTask.claim(signoff))
        val nonModel = OwnerActionPermit.confirm(OwnerAction.TerminalDiagnostic)
        assertNull(ConfirmedOwnerModelTask.claim(nonModel))
        assertEquals(OwnerAction.TerminalDiagnostic, nonModel.take())
    }

    @Test fun runnerHandsOffTypedGrantAndRefusesAReplay() = runTest {
        var effects = 0
        val action = OwnerAction.Models("session", "review", a, b, maxCalls = 2, retries = 0)
        val operations = object : OwnerOperations {
            override val modelReports = MutableStateFlow<List<OwnerModelReport>>(emptyList())
            override suspend fun hasTrustedArchive(kind: ExtensionKind) = false
            override suspend fun importArchive(action: OwnerAction.Import) = OwnerOutcome.Refused
            override suspend fun terminalDiagnostic() = OwnerOutcome.Refused
            override suspend fun modelChoices() =
                pinnedOwnerReviewChoices("session", "current", listOf(a, b), null, null, 3, 0)
            override suspend fun startModelTask(action: OwnerAction.Models): OwnerOutcome {
                error("the production runner may not call the unconfirmed compatibility route")
            }
            override suspend fun startConfirmedModelTask(permit: ConfirmedOwnerModelTask): OwnerOutcome {
                assertEquals(action, permit.take())
                assertNull(permit.take())
                effects++
                return OwnerOutcome.ModelAccepted
            }
        }
        val runner = OwnerActionRunner(operations)
        val permit = OwnerActionPermit.confirm(action)
        assertEquals(OwnerOutcome.ModelAccepted, runner.run(permit))
        assertEquals(OwnerOutcome.Refused, runner.run(permit))
        assertEquals(1, effects)
    }

    private fun profile(id: String) = OwnerProfile(id, id, "fixture.invalid", "fake-" + id,
        ReviewRoute("https://fixture.invalid/v1/chat/completions", "fake-" + id, "openai_chat"))
}
