package com.example.myapplication.presentation

import com.example.myapplication.agent.runtime.RuntimeHistoryPage
import org.junit.Assert.*
import org.junit.Test

class HistoryDrawerRequestsTest {
    @Test fun onlyLatestPageInOpenGenerationCanUpdateList() {
        val gate = HistoryDrawerRequests()
        assertNull(gate.requestPage())
        gate.open()
        val initial = checkNotNull(gate.requestPage())
        val newer = checkNotNull(gate.requestPage())
        assertFalse(gate.acceptsPage(initial))
        assertTrue(gate.acceptsPage(newer))
        gate.invalidate()
        assertFalse(gate.acceptsPage(newer))
        gate.open()
        assertFalse(gate.acceptsPage(newer))
    }

    @Test fun staleSelectionCannotDismissAfterNewerSelectionOrReopen() {
        val gate = HistoryDrawerRequests()
        gate.open()
        val first = checkNotNull(gate.requestSelection())
        val second = checkNotNull(gate.requestSelection())
        assertFalse(gate.acceptsSelection(first))
        assertTrue(gate.acceptsSelection(second))
        gate.invalidate()
        gate.open()
        assertFalse(gate.acceptsSelection(second))
        val third = checkNotNull(gate.requestSelection())
        assertTrue(gate.acceptsSelection(third))
    }

    @Test fun navigationAndSelectionTrackDifferentCompletions() {
        val gate = HistoryDrawerRequests()
        gate.open()
        val page = checkNotNull(gate.requestPage())
        val selection = checkNotNull(gate.requestSelection())
        assertTrue(gate.acceptsPage(page))
        assertTrue(gate.acceptsSelection(selection))
        val secondPage = checkNotNull(gate.requestPage())
        assertFalse(gate.acceptsPage(page))
        assertTrue(gate.acceptsPage(secondPage))
        assertTrue(gate.acceptsSelection(selection))
    }

    @Test fun previousUsesExactOffsetAfterShortRecoveryPages() {
        val offsets = HistoryDrawerOffsets()
        fun record(offset: Int) = offsets.record(RuntimeHistoryPage(
            sessions = emptyList(), offset = offset, previousOffset = (offset - 12).takeIf { it >= 0 },
        )).previousOffset
        assertNull(record(0))
        assertEquals(0, record(5))
        assertEquals(5, record(17))
        assertEquals(0, record(5))
        assertNull(record(0))
        assertEquals(0, record(3))
        offsets.reset()
        assertNull(record(0))
    }
}
