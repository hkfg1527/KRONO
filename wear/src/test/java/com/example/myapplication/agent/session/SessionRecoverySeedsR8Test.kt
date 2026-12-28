package com.example.myapplication.agent.session

import com.example.myapplication.agent.AgentRole
import com.example.myapplication.agent.ChatMessage
import com.example.myapplication.agent.ChatSession
import java.io.File
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionRecoverySeedsR8Test {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun threeSeedsExerciseActualPersistenceDeleteReopenSearchAndMigrationCancellation() {
        for (seed in listOf(202608, 84231, 91073)) {
            val root = tmp.newFolder()
            val rng = Random(seed)
            val main = File(root, "sessions.txt")
            val legacyDir = File(root, "legacy").apply { mkdir() }
            val legacy = File(legacyDir, "sessions.txt")
            val protected = ChatSession(id = "kept", title = "保留 🌿 é",
                history = listOf(ChatMessage(AgentRole.USER, "synthetic underlying history")))
            val payload = Base64.getEncoder().encodeToString("试".repeat(350_000).toByteArray())
            legacy.bufferedWriter().use { out ->
                out.appendLine("v2")
                repeat(7) {
                    out.appendLine("S\tlegacy-$it\t$it\t")
                    out.appendLine("H\tuser\t$payload")
                }
                out.appendLine("A\tlegacy-0")
            }
            assertFalse(SessionStore(legacy).prepareLegacyMigrationBatch(1).getOrThrow().stagedComplete)
            SessionStore(main).save(listOf(protected), protected.id).getOrThrow()
            val pool = Executors.newFixedThreadPool(2)
            try {
                repeat(6) { round ->
                    val tag = rng.nextInt(100_000)
                    val dropping = ChatSession(id = "drop-$tag", title = "drop-$tag")
                    val new = ChatSession(id = "new-$tag", title = "find-($tag)")
                    val owner = SessionStore(main)
                    owner.saveRecovered(listOf(dropping), protected.id).getOrThrow()
                    val start = CountDownLatch(1)
                    val add = pool.submit {
                        check(start.await(5, TimeUnit.SECONDS))
                        SessionStore(main).saveRecovered(listOf(new), protected.id).getOrThrow()
                    }
                    val delete = pool.submit {
                        check(start.await(5, TimeUnit.SECONDS))
                        val editor = SessionStore(main)
                        editor.recoveryPage(0, 32)
                        editor.saveRecovered(emptyList(), protected.id, setOf(dropping.id)).getOrThrow()
                    }
                    if (rng.nextBoolean()) Thread.yield()
                    start.countDown()
                    add.get(5, TimeUnit.SECONDS)
                    delete.get(5, TimeUnit.SECONDS)
                    val reopened = SessionStore(main)
                    assertEquals("seed=$seed round=$round", protected, reopened.loadRecovered(protected.id))
                    assertNull("seed=$seed round=$round", reopened.loadRecovered(dropping.id))
                    assertEquals("seed=$seed round=$round", listOf(new.id),
                        reopened.recoveryTitleSearch(new.title, 0, 12).entries.map { it.id })
                    val cancellable = SessionStore(legacy).prepareLegacyMigrationBatch(1) { true }
                    assertTrue(cancellable.isFailure)
                    assertFalse(File(legacyDir, "sessions.txt.legacy-staging/sessions.txt").exists())
                }
                println("recovery seed $seed: 6 committed filesystem rounds")
            } finally { pool.shutdownNow() }
        }
    }
}
