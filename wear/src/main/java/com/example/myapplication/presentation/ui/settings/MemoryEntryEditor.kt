package com.example.myapplication.presentation.ui.settings

import android.content.Context
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.SettingsChangeBus
import com.example.myapplication.agent.contract.AgentMemory
import com.example.myapplication.agent.contract.MemoryFactBook

/**
 * Thin UI adapter for editing an existing memory entry.
 *
 * Validation, deduplication and persistence stay in [AgentMemory]. The adapter only
 * supplies the same configured length limit as the settings store and publishes the
 * normal settings change signal after a durable write. It never logs the entry text.
 */
internal class MemoryEntryEditor(
    private val memory: AgentMemory,
    private val maxLength: Int,
) {
    fun update(id: String, content: String): Boolean {
        val updated = memory.updateEntry(id, content, maxLength = maxLength)
        if (updated) SettingsChangeBus.bump()
        return updated
    }

    companion object {
        fun from(context: Context): MemoryEntryEditor {
            val dependencies = RuntimeDependencies.from(context.applicationContext ?: context)
            return MemoryEntryEditor(
                memory = dependencies.memory,
                maxLength = dependencies.preferences.memoryMaxFactLength
                    .coerceIn(MemoryFactBook.MIN_FACT_LENGTH, MemoryFactBook.MAX_FACT_LENGTH_LIMIT),
            )
        }
    }
}
