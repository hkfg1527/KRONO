package com.example.myapplication.agent.session

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionAtomicRecoveryTest {
    @get:Rule val folder = TemporaryFolder()

    private fun row(id: String, body: String = id) = ChatSession(
        id, id, 1L, emptyList(), listOf(ChatMessage(AgentRole.USER, body))
    )

    @Test fun interruptedRecoveryDoesNotMixNewDeletionsWithOldBodies() {
        exercise(recovery = true)
    }

    @Test fun interruptedOrdinarySaveDoesNotMixGenerations() {
        exercise(recovery = false)
    }

    private fun exercise(recovery: Boolean) {
        val a = row("a")
        val b = row("b")
        val c = row("c")
        val changed = row("a", "updated")
        val before = Triple(listOf(a, b), "b", null)
        val after = Triple(listOf(changed, c), "c", null)
        fun setup(file: File) {
            val store = SessionStore(file)
            store.save(listOf(a, b), "a").getOrThrow()
            store.save(listOf(a, b), "b").getOrThrow()
        }
        fun update(store: SessionStore): Result<Unit> {
            assertNotNull(store.load())
            return if (recovery) store.saveRecovered(listOf(changed, c), "c", setOf("b"))
            else store.save(listOf(changed, c), "c")
        }
        fun snapshot(file: File): Triple<List<ChatSession?>, String?, Int?> {
            val reader = SessionStore(file)
            val page = reader.recoveryPage(0, 8)
            return Triple(page.entries.map { reader.loadRecovered(it.id) }, page.activeSessionId, page.nextOffset)
        }
        val baseline = File(folder.newFolder(), "sessions.txt")
        setup(baseline)
        val steps = mutableListOf<Pair<String, SessionStore.WritePhase>>()
        update(SessionStore(baseline) { name, phase -> steps += name to phase }).getOrThrow()
        assertEquals(after, snapshot(baseline))
        assertTrue(steps.any { it.first.endsWith(".task") })
        assertTrue(steps.any { it.first == baseline.name })
        if (recovery) assertTrue(steps.any { it.first.endsWith(".recovery-deletions") })
        for ((at, step) in steps.withIndex()) {
            val file = File(folder.newFolder(), baseline.name)
            setup(file)
            var count = 0
            val result = update(SessionStore(file) { _, _ ->
                if (count++ == at) throw IOException("injected failure: $step")
            })
            assertTrue("fault not reached: $step", result.isFailure)
            val actual = snapshot(file)
            assertTrue("mixed generation after $step: $actual", actual == before || actual == after)
        }
    }
}
