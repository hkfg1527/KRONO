package com.example.myapplication.agent.terminal

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePtyCompatibilityGuardTest {
    private val source = readProjectFile("src/main/cpp/krono_pty.c")

    @Test
    fun androidPtyUsesDescriptorLoopInsteadOfUnverifiedCloseRangeSyscall() {
        val androidGuard = Regex(
            """(?s)#if defined\(SYS_close_range\) && !defined\(__ANDROID__\).*?syscall\(SYS_close_range.*?#endif"""
        )
        assertTrue(
            "Android PTY startup must use the portable descriptor-close fallback",
            androidGuard.containsMatchIn(source) &&
                source.contains("for (unsigned int fd = 3; fd < limit; ++fd)")
        )
    }

    @Test
    fun pipeEofDoesNotAcceptAChildThatExitedBeforeShellStartup() {
        val handshakeChecksChild = Regex(
            """(?s)handshake_result == 0.*?waitpid\(child, NULL, WNOHANG\).*?child_exited"""
        )
        assertTrue(
            "close-on-exec EOF must be distinguished from a child that died before exec",
            handshakeChecksChild.containsMatchIn(source)
        )
    }
}
