package com.example.myapplication.agent.runtime.ipc

import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.runtime.RuntimeController
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeLocalHandoffTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun delayedPhysicalLockAndFailedConstructionDoNotCacheUnavailableForever() = runTest {
        val old = checkNotNull(RuntimeOwnerLock.acquire(temp.root))
        var creations = 0
        var attempts = 0
        var sends = 0
        val delegate = object : RuntimeController by UnavailableRuntime {
            override val acceptsCalls: Boolean get() = true
            override fun startTask(sessionId: String, prompt: String, imageDataUrls: List<String>): Boolean {
                sends++
                return true
            }
            override fun createSession(title: String) = ChatSession(id = "real", title = title)
        }
        val proxy = RuntimeLocalHandoff(backgroundScope, {
            attempts++
            RuntimeOwnedLocal.open(temp.root, {
                creations++
                if (creations == 1) throw IOException("startup fixture")
                delegate
            }, {})
        }, waits = listOf(0, 100, 100))
        runCurrent()
        assertFalse(proxy.acceptsCalls)
        assertFalse(proxy.startTask("old", "do not resubmit", emptyList()))
        advanceTimeBy(150)
        runCurrent()
        assertEquals(0, creations)
        old.close()
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, creations)
        // Failure was after acquisition, so another writer can claim and release.
        checkNotNull(RuntimeOwnerLock.acquire(temp.root)).close()
        assertFalse(proxy.acceptsCalls)
        val beforeIdle = attempts
        advanceTimeBy(60_000)
        assertEquals(beforeIdle, attempts)
        assertFalse(proxy.startTask("old", "still not sent", emptyList()))
        runCurrent()
        assertTrue(proxy.acceptsCalls)
        assertEquals("real", proxy.createSession("intent after recovery").id)
        assertEquals(0, sends)
        assertNull(RuntimeOwnerLock.acquire(temp.root))
    }
}
