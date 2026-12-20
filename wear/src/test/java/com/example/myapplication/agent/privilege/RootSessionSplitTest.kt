package com.example.myapplication.agent.privilege

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

class RootSessionSplitTest {

    @Test
    fun buildCommandDoesNotMergeStderrIntoStdoutAndPreservesExitSentinel() {
        val cmd = RootShellProtocol.buildCommand("echo out; echo err >&2", "dsh1234567890abcdef")
        assertFalse("buildCommand must not merge stderr via 2>&1: $cmd", cmd.contains("2>&1"))
        assertTrue("sentinel must stay compatible with exit capture: $cmd", cmd.contains("dsh1234567890abcdef:\$__rc"))
    }

    @Test
    fun rootSessionSeparatesStdoutAndStderrAndPreservesExitCode() {
        val token = "dsh1234567890abcdef"
        val emitted = ArrayDeque(
            listOf(
                "hello stdout",
                "$token:__ERR_START__",
                "hello stderr",
                "$token:7"
            )
        )
        val session = RootSession(
            write = {},
            readLine = { if (emitted.isEmpty()) null else emitted.removeFirst() },
            token = token
        )
        val result = session.run("echo hello stdout; echo hello stderr >&2; exit 7")
        assertEquals(7, result.exitCode)
        assertEquals("hello stdout", result.stdout)
        assertEquals("hello stderr", result.stderr)
    }
}
