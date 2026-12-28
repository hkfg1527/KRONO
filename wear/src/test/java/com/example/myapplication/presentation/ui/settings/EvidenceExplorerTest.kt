package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.agent.runtime.ToolOutcomeStage
import org.junit.Assert.*
import org.junit.Test

class EvidenceExplorerTest {
    @Test fun drilldownPreservesOriginalOrdinalsAndSeparatesSources() {
        val live = InvocationEvidenceRow("read", null, ToolOutcomeStage.SUCCEEDED, true, "ok", InvocationEvidenceSource.LIVE_RESULT)
        val error = live.copy(stage = ToolOutcomeStage.FAILED, verified = false, source = InvocationEvidenceSource.HISTORY)
        val rows = listOf(live, error, live.copy(toolName = "list"))
        assertEquals(listOf(2), EvidenceSelection(onlyProblems = true).select(rows).map { it.ordinal })
        assertEquals(listOf(3), EvidenceSelection(tool = "read", source = live.source).select(rows).map { it.ordinal })
        assertEquals(1, rankEvidence(rows).first().failures)
        assertEquals(1, rankEvidence(rows).first().unverified)
    }

    @Test fun missingResourceValuesNeverProduceFalseDeltas() {
        val base = DeviceResourceSummary(ramAvailableMb = 128)
        assertEquals(listOf("RAM −8 MiB"), resourceChanges(base, DeviceResourceSummary(ramAvailableMb = 120), false))
        assertTrue(resourceChanges(base, DeviceResourceSummary(failed = true), false).isEmpty())
    }
}
