package com.example.myapplication.agent.contract

import android.content.ContextWrapper
import com.example.myapplication.agent.FakeSharedPreferences
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentMemoryR7Test {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun simultaneousWritersDoNotLoseFactsOrAddDuplicatesAndOldApprovalCannotResurrectThem() {
        val prefs = FakeSharedPreferences()
        val context = ContextWrapper(null)
        val file = File(tmp.root, "memory-writer.lock")
        val stores = List(3) { AgentMemory(context, prefs, file) }
        prefs.edit().putString("long_term_notes", "Legacy fact\nLegacy fact!").commit()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val replies = (0 until 12).map { index ->
                pool.submit<MemoryFactBook.Status> {
                    stores[index % 3].rememberFact("fact ${index % 4}", 12).status
                }
            }.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(4, replies.count { it == MemoryFactBook.Status.ADDED })
            assertEquals(8, replies.count { it == MemoryFactBook.Status.DUPLICATE })
            assertEquals(5, stores[0].facts().size)
            val initial = stores[0].writeEpoch()
            val existing = stores[1].listEntries().first()
            assertTrue(stores[1].deleteEntry(existing.id))
            assertEquals(MemoryFactBook.Status.UNAVAILABLE,
                stores[2].rememberFact(existing.content, 12, expectedWriteEpoch = initial).status)
            val then = stores[0].writeEpoch()
            stores[2].clearLongTermMemory()
            assertEquals(MemoryFactBook.Status.UNAVAILABLE,
                stores[0].rememberFact("late callback", 12, expectedWriteEpoch = then).status)
            assertTrue(stores[1].facts().isEmpty())
            assertEquals(MemoryFactBook.Status.ADDED,
                stores[2].rememberFact("new user-approved fact", 12, expectedWriteEpoch = stores[2].writeEpoch()).status)
        } finally { pool.shutdownNow() }
    }
}
