package com.example.myapplication.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.contract.AgentMemory
import com.example.myapplication.presentation.ui.settings.MemoryEntryEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class MemoryEntryEditAdapterTest {

    @Test
    @Config(sdk = [35])
    fun updateDelegatesToAgentMemoryAndPreservesIdentityMetadata() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("memory-edit-adapter", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val memory = AgentMemory(context, prefs = prefs)
        val created = memory.addEntry("原始内容") ?: error("entry must be created")
        val editor = MemoryEntryEditor(memory, maxLength = 120)

        assertTrue(editor.update(created.id, "修改后的内容"))

        val updated = memory.listEntries().single()
        assertEquals(created.id, updated.id)
        assertEquals(created.createdAt, updated.createdAt)
        assertEquals(created.category, updated.category)
        assertEquals(0, updated.index)
        assertEquals("修改后的内容", updated.content)
    }

    @Test
    @Config(sdk = [35])
    fun invalidOrUnknownUpdateDoesNotChangeTheStoredEntry() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("memory-edit-adapter-invalid", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val memory = AgentMemory(context, prefs = prefs)
        val created = memory.addEntry("保留这条") ?: error("entry must be created")
        val editor = MemoryEntryEditor(memory, maxLength = 120)

        assertFalse(editor.update(created.id, "   "))
        assertFalse(editor.update("missing-id", "不应写入"))

        val unchanged = memory.listEntries().single()
        assertEquals(created.id, unchanged.id)
        assertEquals("保留这条", unchanged.content)
    }
}
