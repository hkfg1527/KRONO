package com.example.myapplication.agent.terminal

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalTerminalSessionTest {
    @Test fun explicitLocalActionsWriteOnlyFixedInputAndExitCloses() = runTest {
        val sent = mutableListOf<String>()
        val actions = Channel<LocalTerminalAction>(4)
        actions.send(LocalTerminalAction.PrintDirectory)
        actions.send(LocalTerminalAction.Exit)
        val end = runLocalTerminal(actions,
            read = { error("exit shouldn't read again") },
            write = { sent += it.toString(Charsets.UTF_8); it.size },
            output = {})
        assertEquals(listOf("pwd\n"), sent)
        assertEquals(LocalTerminalEnd.Closed, end)
    }

    @Test fun neverExceedsOutputCapOrWaitsWithoutDeadline() = runTest {
        var count = 0
        val actions = Channel<LocalTerminalAction>(1)
        assertEquals(LocalTerminalEnd.OutputLimit, runLocalTerminal(actions,
            read = { ByteArray(4096) }, write = { it.size }, output = { count += it.size },
            maxBytes = 7_000))
        assertEquals(7_000, count)
        val readCalls = AtomicInteger()
        val lease = async {
            runLocalTerminal(actions, read = {
                readCalls.incrementAndGet()
                CompletableDeferred<ByteArray?>().await()
            }, write = { it.size }, output = {}, lifetimeMs = 100)
        }
        runCurrent()
        advanceTimeBy(101)
        assertEquals(LocalTerminalEnd.Expired, lease.await())
        assertEquals(1, readCalls.get())
    }

    @Test fun partialWriteStopsRatherThanEnqueuingAnotherLine() = runTest {
        val actions = Channel<LocalTerminalAction>(4)
        actions.send(LocalTerminalAction.PrintDirectory)
        actions.send(LocalTerminalAction.ListDirectory)
        val writes = AtomicInteger()
        val end = runLocalTerminal(actions, read = { null }, write = {
            writes.incrementAndGet()
            it.size - 1
        }, output = {})
        assertEquals(LocalTerminalEnd.WriteFailed, end)
        assertEquals(1, writes.get())
    }

    @Test fun sleepBeyondAbsoluteLeaseDoesNotEmitInFlightOutputOrWriteAgain() = runTest {
        var time = 0L
        val actions = Channel<LocalTerminalInput>(4)
        val output = mutableListOf<ByteArray>()
        val end = runLocalTerminal(actions,
            read = {
                time = 90_000L
                actions.trySend(LocalTerminalAction.PrintDirectory)
                "late private output".toByteArray()
            },
            write = { error("expired command") }, output = output::add,
            elapsedClockMs = { time })
        assertEquals(LocalTerminalEnd.Expired, end)
        assertTrue(output.isEmpty())
    }
}
