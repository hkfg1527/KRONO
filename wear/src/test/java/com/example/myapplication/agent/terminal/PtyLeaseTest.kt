package com.example.myapplication.agent.terminal

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PtyLeaseTest {
    @Test fun noConfirmationNoOpenAndSlotsAreBounded() {
        val backend = FakeBackend()
        val pool = PtyLeasePool(backend, capacity = 2)
        assertNull(pool.open(false, ".", 24, 80))
        assertEquals(0, backend.opens)
        val first = pool.open(true, ".", 24, 80)!!
        val second = pool.open(true, ".", 24, 80)!!
        assertNull(pool.open(true, ".", 24, 80))
        first.close()
        first.close()
        assertEquals(listOf(1L), backend.closed)
        val third = pool.open(true, ".", 24, 80)!!
        second.close()
        third.close()
        assertEquals(listOf(1L, 2L, 3L), backend.closed)
    }

    @Test fun frameLimitAndEofCloseOnlyTheOwnedHandle() {
        val backend = FakeBackend()
        val pool = PtyLeasePool(backend)
        val first = pool.open(true, ".", 24, 80)!!
        val second = pool.open(true, ".", 24, 80)!!
        assertEquals(4096, first.readChunk(50_000, 9000)!!.size)
        assertEquals(250, backend.wait)
        assertThrows(IllegalArgumentException::class.java) { first.writeChunk(ByteArray(4097)) }
        assertEquals(0, first.writeChunk(byteArrayOf()))
        backend.eof = true
        assertNull(first.readChunk())
        assertEquals(listOf(1L), backend.closed)
        second.close()
    }

    @Test fun impossibleDimensionsAndNativeStartFailureConsumeNoSlot() {
        val backend = FakeBackend()
        val pool = PtyLeasePool(backend, capacity = 1)
        assertNull(pool.open(true, ".", 0, 80))
        backend.fail = true
        assertNull(pool.open(true, ".", 24, 80))
        backend.fail = false
        pool.open(true, ".", 24, 80)!!.close()
        assertEquals(listOf(2L), backend.closed)
    }

    @Test fun cancellingTerminalOwnerClosesItsLeaseWithoutTouchingSibling() = runTest {
        val backend = FakeBackend()
        val pool = PtyLeasePool(backend)
        val sibling = pool.open(true, ".", 24, 80)!!
        val started = CompletableDeferred<Unit>()
        val terminal = launch {
            usingPtyLease(
                worker = StandardTestDispatcher(testScheduler),
                acquire = { pool.open(true, ".", 24, 80) },
            ) {
                started.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        started.await()
        terminal.cancelAndJoin()
        assertEquals(listOf(2L), backend.closed)
        assertTrue(sibling.resize(30, 90))
        sibling.close()
    }

    private class FakeBackend : PtyBackend {
        var opens = 0
        var wait = 0
        var eof = false
        var fail = false
        val closed = mutableListOf<Long>()
        override fun open(directory: String, rows: Int, cols: Int): Long = (++opens).toLong().takeUnless { fail } ?: 0L
        override fun read(id: Long, buffer: ByteArray, waitMs: Int): Int {
            wait = waitMs
            return if (eof) -1 else buffer.size
        }
        override fun write(id: Long, buffer: ByteArray, waitMs: Int): Int = buffer.size
        override fun resize(id: Long, rows: Int, cols: Int) = true
        override fun close(id: Long) { closed += id }
    }
}
