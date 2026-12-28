package com.example.myapplication.agent.remote

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.example.myapplication.agent.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsoleServiceAutoStartTest {

    private class MemoryContext(
        private val store: SharedPreferences,
    ) : ContextWrapper(null) {
        var lastPrefsName: String? = null
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            lastPrefsName = name
            return store
        }
    }

    @Test
    fun freshInstallDefaultsToAutoStartEnabled() {
        val prefs = FakeSharedPreferences()
        val context = MemoryContext(prefs)
        assertFalse(ConsoleService.isUserStopped(prefs))
        assertTrue(ConsoleService.shouldAutoStart(context))
        assertEquals(ConsoleTokenStore.PREFS_NAME, context.lastPrefsName)
    }

    @Test
    fun stopFlagPersistsAndDisablesAutoStartUntilExplicitStartClearsIt() {
        val prefs = FakeSharedPreferences()
        val context = MemoryContext(prefs)

        ConsoleService.setUserStopped(prefs, true)
        assertTrue(ConsoleService.isUserStopped(prefs))
        assertTrue(prefs.getBoolean(ConsoleService.KEY_USER_STOPPED, false))
        assertFalse(ConsoleService.shouldAutoStart(context))

        ConsoleService.setUserStopped(prefs, false)
        assertFalse(ConsoleService.isUserStopped(prefs))
        assertFalse(prefs.getBoolean(ConsoleService.KEY_USER_STOPPED, true))
        assertTrue(ConsoleService.shouldAutoStart(context))
    }

    @Test
    fun userStoppedFlagLivesOutsideAgentPreferences() {
        assertEquals(ConsoleTokenStore.PREFS_NAME, ConsoleService.PREFS_NAME)
        assertFalse(ConsoleService.PREFS_NAME.isBlank())
    }
}
