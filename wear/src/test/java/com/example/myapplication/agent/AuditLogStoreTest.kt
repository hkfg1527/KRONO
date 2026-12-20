package com.example.myapplication.agent

import com.example.myapplication.agent.privilege.PrivilegeBackend
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AuditLogStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val file get() = File(temp.root, "audit.jsonl")

    @Test
    fun writesOnlyStructuredMetadataAsOneJsonObjectPerLine() {
        val entry = AuditRecord(
            timestampMs = 123L,
            operation = AuditOperation.SHELL_COMMAND,
            toolName = "run_shell",
            backend = PrivilegeBackend.ROOT,
            risk = ShellDanger.SAFE,
            outcome = AuditOutcome.SUCCEEDED,
            exitCode = 0,
        )
        AuditLogStore(file).append(entry).getOrThrow()

        val lines = file.readLines()
        assertEquals(1, lines.size)
        val json = JSONObject(lines.single())
        assertEquals(lines.single(), "ROOT", json.getString("backend"))
        assertEquals("SAFE", json.getString("risk"))
        assertEquals(0, json.getInt("exitCode"))
        assertFalse(json.has("command"))
        assertFalse(json.has("arguments"))
        assertFalse(json.has("output"))
        assertEquals(listOf(entry), AuditLogStore(file).readAll().getOrThrow())
    }

    @Test
    fun concurrentStoreInstancesAppendWithoutLosingOrCombiningRecords() {
        val count = 24
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(6)
        try {
            val writers = (1..count).map { index ->
                pool.submit {
                    start.await()
                    AuditLogStore(file).append(
                        AuditRecord(
                            timestampMs = index.toLong(),
                            operation = AuditOperation.TOOL_CALL,
                            toolName = "tool_$index",
                            outcome = AuditOutcome.SUCCEEDED,
                        )
                    ).getOrThrow()
                }
            }
            start.countDown()
            writers.forEach { it.get(5, TimeUnit.SECONDS) }
            val entries = AuditLogStore(file).readAll().getOrThrow()
            assertEquals(count, entries.size)
            assertEquals((1..count).map { "tool_$it" }.toSet(), entries.map { it.toolName }.toSet())
            assertTrue(file.readLines().all { runCatching { JSONObject(it) }.isSuccess })
        } finally {
            pool.shutdownNow()
        }
    }
}
