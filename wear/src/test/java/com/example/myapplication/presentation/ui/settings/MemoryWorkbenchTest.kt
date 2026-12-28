package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.contract.MemoryEntry
import com.example.myapplication.agent.contract.MemoryFactBook
import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryWorkbenchTest {
    private val rows = listOf(
        MemoryEntry("a", "Tea at 8", updatedAt = 4, category = "Food"),
        MemoryEntry("b", "Chinese reply", updatedAt = 6),
        MemoryEntry("c", "Water", updatedAt = 8, category = "Food"),
    )

    @Test fun bodyAndCategorySearchCanBeCombinedWithUncategorizedFilter() {
        assertEquals(listOf("a", "c"), rows.selectMemories(" foOd ", null, MemoryOrder.ORIGINAL).map { it.id })
        assertEquals("b", rows.selectMemories("reply", "", MemoryOrder.ORIGINAL).single().id)
        assertEquals(emptyList<MemoryEntry>(), rows.selectMemories("reply", "Food", MemoryOrder.ORIGINAL))
    }

    @Test fun sortingPreservesEntryIdentitiesAndBackingOrder() {
        assertEquals("c", rows.selectMemories("", null, MemoryOrder.RECENT).first().id)
        assertEquals("b", rows.selectMemories("", null, MemoryOrder.LONGEST).first().id)
        assertEquals("a", rows.first().id)
    }

    @Test fun preflightUsesTheSameDuplicateAndLengthRulesAsSaving() {
        assertEquals(MemoryFactBook.Status.DUPLICATE, rows.checkMemoryDraft("tea AT 8!", 40))
        assertEquals(MemoryFactBook.Status.INVALID, rows.checkMemoryDraft("x".repeat(41), 40))
        assertEquals(MemoryFactBook.Status.ADDED, rows.checkMemoryDraft("new fact", 40))
    }
}
