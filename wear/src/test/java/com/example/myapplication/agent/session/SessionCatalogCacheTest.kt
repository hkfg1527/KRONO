package com.example.myapplication.agent.session

import com.example.myapplication.agent.ChatSession
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionCatalogCacheTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun repeatedPagingReusesOnlyCatalogAndSeesOtherWriters() {
        for (count in listOf(1, 96, 623, 1024)) {
            val path = File(temp.newFolder(), "sessions.txt")
            val rows = List(count) { ChatSession(id = "id-$it", title = "title-$it") }
            SessionStore(path).save(rows, rows.first().id).getOrThrow()
            val reader = SessionStore(path)
            val start = System.nanoTime()
            val first = reader.recoveryPage(0, 12)
            val cold = System.nanoTime() - start
            val visits = listOf(0, count / 2, count - 1, 0)
            val warmStart = System.nanoTime()
            repeat(8) {
                visits.forEach { offset ->
                    val page = reader.recoveryPage(offset, 12)
                    assertEquals(first.generation, page.generation)
                    assertEquals(rows.drop(offset).take(12).map { it.id }, page.entries.map { it.id })
                }
            }
            val warm = System.nanoTime() - warmStart
            val stableKey = Files.readAttributes(path.toPath(), BasicFileAttributes::class.java).fileKey()
            if (stableKey != null) assertEquals(1, reader.recoveryCatalogParseCount)
            println("catalog $count: cold ${cold / 1_000_000}ms, 32 warm pages ${warm / 1_000_000}ms, parses=${reader.recoveryCatalogParseCount}")
            val writer = SessionStore(path)
            val latest = writer.load()!!.sessions.toMutableList()
            latest[0] = latest[0].copy(title = "externally renamed")
            writer.save(latest, latest.last().id).getOrThrow()
            val newPage = reader.recoveryPage(0, 12)
            assertNotEquals(first.generation, newPage.generation)
            assertEquals("externally renamed", newPage.entries.first().title)
            assertEquals(rows.last().id, newPage.activeSessionId)
            val key = path.readLines()[1].split('	')[1]
            File(path.parentFile, "sessions.txt.tasks/$key.task").writeText("broken body")
            assertEquals(RecoveryAvailability.BACKUP, reader.recoveryPage(0, 1).entries.single().availability)
        }
    }
}
