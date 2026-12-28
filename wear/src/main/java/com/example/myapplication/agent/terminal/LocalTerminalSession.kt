package com.example.myapplication.agent.terminal

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** The stream accepts a closed set of commands, not shell input from the caller. */
internal sealed interface LocalTerminalInput {
    val command: String?
}

internal enum class LocalTerminalAction(override val command: String?) : LocalTerminalInput {
    PrintDirectory("pwd\n"), ListDirectory("/system/bin/ls -la .\n"), Clock("/system/bin/date\n"),
    AppUser("/system/bin/id -u\n"), Exit(null),
}

private class TerminalEcho(literal: String) : LocalTerminalInput {
    override val command = "printf '%s\\n' '$literal'\n"
}

internal fun parseLocalTerminalInput(line: String): LocalTerminalInput? {
    if (line.length !in 1..160 || line.any(Char::isISOControl)) return null
    val input = line.trim(' ')
    return when (input) {
        "pwd" -> LocalTerminalAction.PrintDirectory
        "ls" -> LocalTerminalAction.ListDirectory
        "date" -> LocalTerminalAction.Clock
        "id" -> LocalTerminalAction.AppUser
        "exit" -> LocalTerminalAction.Exit
        else -> {
            if (!input.startsWith("echo ")) return null
            val literal = input.substring(5)
            // Disallow all shell syntax, including quotes, control chars, expansions and paths.
            if (literal.isBlank() || !literal.all { it.isLetterOrDigit() || it in " .,!?_-:" }) return null
            TerminalEcho(literal)
        }
    }
}

internal enum class LocalTerminalEnd { Closed, Expired, OutputLimit, WriteFailed, Unavailable }

internal suspend fun runLocalTerminal(
    actions: ReceiveChannel<LocalTerminalInput>,
    read: suspend () -> ByteArray?,
    write: suspend (ByteArray) -> Int,
    output: (ByteArray) -> Unit,
    lifetimeMs: Long = 90_000,
    maxBytes: Int = 48 * 1024,
    elapsedClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
): LocalTerminalEnd {
    require(lifetimeMs > 0 && maxBytes > 0)
    val startedAt = elapsedClockMs()
    fun expired() = elapsedClockMs() - startedAt >= lifetimeMs
    suspend fun run(): LocalTerminalEnd {
        var left = maxBytes
        while (true) {
            currentCoroutineContext().ensureActive()
            if (expired()) return LocalTerminalEnd.Expired
            // Bound the number of writes between two reads, even with rapid button presses.
            repeat(4) {
                val result = actions.tryReceive()
                if (result.isClosed) return LocalTerminalEnd.Closed
                val action = result.getOrNull() ?: return@repeat
                val command = action.command ?: return LocalTerminalEnd.Closed
                val bytes = command.toByteArray(Charsets.UTF_8)
                if (expired()) return LocalTerminalEnd.Expired
                if (write(bytes) != bytes.size) return LocalTerminalEnd.WriteFailed
            }
            val chunk = read()
            currentCoroutineContext().ensureActive()
            if (expired()) return LocalTerminalEnd.Expired
            if (chunk == null) return LocalTerminalEnd.Closed
            if (chunk.isEmpty()) {
                delay(15)
                continue
            }
            val allowed = minOf(chunk.size, left)
            output(if (allowed == chunk.size) chunk else chunk.copyOf(allowed))
            left -= allowed
            if (left == 0) return LocalTerminalEnd.OutputLimit
        }
    }
    return withTimeoutOrNull(lifetimeMs) { run() } ?: LocalTerminalEnd.Expired
}
