package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.toolbox.ReminderStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReminderOrganizerTest {
    private val event = ReminderItemUi(
        "a", "Gym", 10L, "", "UTC", 1, ReminderStatus.SCHEDULED, "", false, 1L,
    )
    private val source = ReminderListState(
        scheduled = listOf(event, event.copy(id = "b", title = "Boxing", updatedAtMs = 2L, paused = true)),
        actionableHistory = listOf(event.copy(id = "c", status = ReminderStatus.MISSED)),
        otherHistory = listOf(event.copy(id = "d", status = ReminderStatus.MISSED_NO_PERMISSION)),
        readinessIssues = emptyList(), reconciliationCount = 1,
    )

    @Test fun searchAndStatusKeepOriginalGroupsAndWarnings() {
        val result = source.organize(" gyM ", ReminderFilter.MISSED, ReminderOrder.DEFAULT)
        assertEquals(emptyList<ReminderItemUi>(), result.scheduled)
        assertEquals("c", result.actionableHistory.single().id)
        assertEquals("d", result.otherHistory.single().id)
        assertEquals(1, result.reconciliationCount)
        assertEquals("b", source.organize("", ReminderFilter.PAUSED, ReminderOrder.DEFAULT).scheduled.single().id)
    }

    @Test fun sortingDoesNotChangeTheOriginalSchedule() {
        for (order in listOf(ReminderOrder.TITLE, ReminderOrder.UPDATED)) {
            assertEquals("b", source.organize("", ReminderFilter.ALL, order).scheduled.first().id)
        }
        assertEquals("a", source.scheduled.first().id)
    }

    @Test fun editsOnlySendChangedFieldsAndRejectInvalidDelays() {
        assertEquals(ReminderEdit("Run", null), event.edit(" Run ", ""))
        assertEquals(ReminderEdit(null, 600_000L), event.edit("Gym", "10"))
        assertNull(event.edit("  ", "10"))
        assertNull(event.edit("Gym", ""))
        for (value in listOf("0", "-2", "1441", "x", "9999999999999999999")) {
            assertNull(event.edit("Gym", value))
        }
        assertNull(event.copy(status = ReminderStatus.CANCELLED).edit("Gym", "30"))
        assertEquals(ReminderEdit(null, 86_400_000L), event.copy(status = ReminderStatus.FIRED).edit("Gym", "1440"))
    }
}
