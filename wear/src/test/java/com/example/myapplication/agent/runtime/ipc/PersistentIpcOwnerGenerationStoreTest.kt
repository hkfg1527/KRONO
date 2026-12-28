package com.example.myapplication.agent.runtime.ipc

import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersistentIpcOwnerGenerationStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun firstTakeoverCreatesStableGenerationAndReopenReadsIt() {
        val file = File(temp.root, "owner-generation.bin")
        val store = PersistentIpcOwnerGenerationStore(file)

        assertEquals(null, store.current())
        val generation = store.advance()
        assertEquals("owner-1", generation)
        assertEquals(generation, store.current())
        assertEquals(generation, PersistentIpcOwnerGenerationStore(file).current())
    }

    @Test fun eachOwnerTakeoverAdvancesWithoutChangingThePersistedPreviousToken() {
        val file = File(temp.root, "owner-generation.bin")
        val store = PersistentIpcOwnerGenerationStore(file)

        val first = store.advance()
        val second = store.advance()

        assertNotEquals(first, second)
        assertEquals("owner-2", second)
        assertEquals(second, store.current())
        assertTrue(first != store.current())
    }

    @Test fun corruptGenerationFailsClosedInsteadOfResetting() {
        val file = File(temp.root, "owner-generation.bin")
        file.writeText("krono-ipc-owner-generation-v1\towner-9\ncorrupt")
        val store = PersistentIpcOwnerGenerationStore(file)

        assertThrows(IOException::class.java) { store.current() }
        assertThrows(IOException::class.java) { store.advance() }
    }

    @Test fun directoryAtGenerationPathFailsClosedInsteadOfBeingTreatedAsFirstBoot() {
        val path = temp.newFolder("owner-generation.bin")
        val store = PersistentIpcOwnerGenerationStore(path)

        assertThrows(IOException::class.java) { store.current() }
        assertThrows(IOException::class.java) { store.advance() }
    }

    @Test fun concurrentAdvancesAreSerializedAndNeverReuseGeneration() {
        val file = File(temp.root, "owner-generation.bin")
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..8).map {
                pool.submit(Callable { PersistentIpcOwnerGenerationStore(file).advance() })
            }
            val generations = futures.map { it.get() }.toSet()
            assertEquals(8, generations.size)
            assertEquals("owner-8", PersistentIpcOwnerGenerationStore(file).current())
            assertNotNull(generations.single { it == "owner-1" })
        } finally {
            pool.shutdownNow()
        }
    }
}
