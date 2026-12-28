package com.example.myapplication.agent.session

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import java.io.File
import java.io.InterruptedIOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HistorySearchPressureTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun titleScansRemainBoundedAndAbortWithoutLeavingAStaleSearchResult() {
        val store = SessionStore(File(tmp.root, "sessions.txt"))
        val rooms = List(64) { i ->
            ChatSession(id = "id-$i", title = "庭院 $i",
                history = listOf(ChatMessage(AgentRole.USER, "large body ".repeat(4096))))
        }
        store.save(rooms, rooms.first().id).getOrThrow()
        store.recoveryHead() // warm only the tiny index
        var cancelledBytes = 0
        try {
            assertTrue(runCatching {
                store.recoveryTitleSearch("missing", 0, 12) {
                    cancelledBytes += it
                    if (cancelledBytes >= 8_192) Thread.currentThread().interrupt()
                }
            }.exceptionOrNull() is InterruptedIOException)
            assertTrue(cancelledBytes < 64 * 4096)
        } finally { Thread.interrupted() }
        var peakBytes = 0
        val times = List(25) { i ->
            var bytes = 0
            val start = System.nanoTime()
            val page = store.recoveryTitleSearch("庭院 ${39 + i}", 0, 12) { bytes += it }
            assertEquals(listOf("id-${39 + i}"), page.entries.map { it.id })
            peakBytes = maxOf(peakBytes, bytes)
            System.nanoTime() - start
        }.sorted()
        assertTrue(peakBytes in 1..(64 * 4096))
        println("title-search fixture: max-header-read=$peakBytes bytes; cancel-read=$cancelledBytes bytes; p95=${times[23] / 1_000_000.0}ms")
    }
}
