package com.example.myapplication.agent.terminal

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TerminalInputAndUtf8Test {
    @Test fun typedLiteralAndCommandsNeverForwardShellSyntax() = runTest {
        val actions = Channel<LocalTerminalInput>(4)
        actions.send(requireNotNull(parseLocalTerminalInput("echo 你好 World-1")))
        actions.send(requireNotNull(parseLocalTerminalInput("id")))
        actions.send(LocalTerminalAction.Exit)
        val sent = mutableListOf<String>()
        assertEquals(LocalTerminalEnd.Closed, runLocalTerminal(actions, { null },
            { bytes -> sent += bytes.toString(Charsets.UTF_8); bytes.size }, {}))
        assertEquals(listOf("printf '%s\\n' '你好 World-1'\n", "/system/bin/id -u\n"), sent)
    }

    @Test fun arbitraryExecutableExpansionPathsAndMultilineAreRefused() {
        for (line in listOf("", "su", "pwd;id", "ls /data", "echo \$(id)", "echo a\nb",
            "echo `id`", "echo a' b", "echo a|id", "echo a\\b", "echo \t", "echo " + "x".repeat(200))) {
            assertNull(line, parseLocalTerminalInput(line))
        }
    }

    @Test fun keepsEveryMultibyteCodepointAcrossOneByteFrames() {
        val decoder = TerminalUtf8Transcript()
        val pieces = "目录💡\r\nnext\u001b".toByteArray(Charsets.UTF_8)
        val text = buildString { pieces.forEach { append(decoder.push(byteArrayOf(it))) }; append(decoder.finish()) }
        assertEquals("目录💡\nnext", text)
    }

    @Test fun anIncompleteSequenceAtDisconnectEndsOnceAndBufferIsNotShared() {
        val decoder = TerminalUtf8Transcript()
        assertEquals("", decoder.push(byteArrayOf(0xE4.toByte(), 0xBD.toByte())))
        assertEquals("�", decoder.finish())
        assertEquals("", decoder.finish())
        assertEquals("new", TerminalUtf8Transcript().push("new".toByteArray()))
    }

    @Test fun textLimitDoesNotLeaveAnUnpairedSurrogate() {
        assertEquals("a", appendBoundedTerminalText("", "💡a", maxChars = 2))
    }

    @Test fun oldTerminalOutputIsClearedAndLateCallbacksCannotRefillAfterCloseOrRotation() {
        val old = EphemeralTerminalOutput()
        old.push("private output".toByteArray())
        assertEquals("private output", old.state.value)
        old.close()
        old.push("late callback".toByteArray())
        assertEquals("", old.state.value)
        val reopened = EphemeralTerminalOutput()
        reopened.push("new lease".toByteArray())
        old.push("stale lease".toByteArray())
        assertEquals("new lease", reopened.state.value)
        reopened.close()
        assertEquals("", reopened.state.value)
    }
}
