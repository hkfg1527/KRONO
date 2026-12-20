package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.ExtensionKind
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class OwnerActionRunnerTest {
    @Test fun extensionMustBePinnedAndExplicitlyConfirmedAndSourceMustBeContent() = runTest {
        val target = Fake()
        val runner = OwnerActionRunner(target)
        val action = OwnerAction.Import(ExtensionKind.PYTHON, "content://files/a.zip")
        assertEquals(OwnerOutcome.Refused, runner.run(null))
        assertEquals(OwnerOutcome.Unavailable, runner.run(OwnerActionPermit.confirm(action)))
        target.pinned = true
        assertEquals(OwnerOutcome.Refused, runner.run(OwnerActionPermit.confirm(action.copy(source = "file:///x.zip"))))
        val permit = OwnerActionPermit.confirm(action)
        assertEquals(OwnerOutcome.Installed, runner.run(permit))
        assertEquals(OwnerOutcome.Refused, runner.run(permit))
        assertEquals(listOf(action), target.imports)
    }

    @Test fun terminalEntryCannotRunWithoutConfirmationAndCanOnlyRunOnce() = runTest {
        val target = Fake()
        val runner = OwnerActionRunner(target)
        val approved = OwnerActionPermit.confirm(OwnerAction.TerminalDiagnostic)
        assertEquals(OwnerOutcome.Refused, runner.run(null))
        assertEquals(0, target.terminals)
        assertEquals(OwnerOutcome.TerminalPassed, runner.run(approved))
        assertEquals(OwnerOutcome.Refused, runner.run(approved))
        assertEquals(1, target.terminals)
    }

    @Test fun modelEntryRequiresTwoDistinctCurrentProvidersAndCurrentSession() = runTest {
        val target = Fake()
        val runner = OwnerActionRunner(target)
        val a = OwnerProfile("a", "First", "first.example", "m1")
        val b = OwnerProfile("b", "Second", "second.example", "m2")
        target.models = OwnerModelChoices("session", "Local session", listOf(a, b))
        val action = OwnerAction.Models("session", "Review a design", a, b)
        assertEquals(OwnerOutcome.Refused, runner.run(OwnerActionPermit.confirm(action.copy(second = a))))
        assertEquals(OwnerOutcome.Refused, runner.run(OwnerActionPermit.confirm(action.copy(session = "other"))))
        assertEquals(OwnerOutcome.Refused, runner.run(OwnerActionPermit.confirm(action.copy(first = a.copy(host = "changed.example")))))
        assertEquals(OwnerOutcome.ModelAccepted, runner.run(OwnerActionPermit.confirm(action)))
        assertEquals(listOf(action), target.modelStarts)
    }

    @Test fun reviewRequiresApprovedRoundCountBudgetAndExplicitMainDestination() = runTest {
        val target = Fake()
        val runner = OwnerActionRunner(target)
        val a = OwnerProfile("a", "First", "first.example", "m1")
        val b = OwnerProfile("b", "Second", "second.example", "m2")
        val c = OwnerProfile("c", "Main", "main.example", "m3")
        target.models = OwnerModelChoices("session", "test", listOf(a, b, c), c, callBudget = 7, retries = 1)
        val base = OwnerAction.Models("session", "Review", a, b)
        val good = base.copy(rounds = 3, synthesizer = c, maxCalls = 7, retries = 1)
        assertEquals(OwnerOutcome.Refused, runner.run(OwnerActionPermit.confirm(good.copy(rounds = 4))))
        assertEquals(OwnerOutcome.Refused, runner.run(OwnerActionPermit.confirm(good.copy(synthesizer = a))))
        assertEquals(OwnerOutcome.Refused, runner.run(OwnerActionPermit.confirm(good.copy(maxCalls = 8))))
        assertEquals(OwnerOutcome.ModelAccepted, runner.run(OwnerActionPermit.confirm(good)))
        assertEquals(listOf(good), target.modelStarts)
    }

    private class Fake : OwnerOperations {
        override val modelReports = MutableStateFlow<List<OwnerModelReport>>(emptyList())
        var pinned = false
        val imports = mutableListOf<OwnerAction.Import>()
        var terminals = 0
        var models = OwnerModelChoices(null, "", emptyList())
        val modelStarts = mutableListOf<OwnerAction.Models>()
        override suspend fun hasTrustedArchive(kind: ExtensionKind) = pinned
        override suspend fun importArchive(action: OwnerAction.Import): OwnerOutcome {
            imports += action
            return OwnerOutcome.Installed
        }
        override suspend fun terminalDiagnostic(): OwnerOutcome {
            terminals++
            return OwnerOutcome.TerminalPassed
        }
        override suspend fun modelChoices() = models
        override suspend fun startModelTask(action: OwnerAction.Models): OwnerOutcome {
            modelStarts += action
            return OwnerOutcome.ModelAccepted
        }
    }
}
