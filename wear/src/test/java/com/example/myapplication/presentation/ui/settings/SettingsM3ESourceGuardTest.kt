package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-level guard kept separate from Compose tests so it does not require an
 * Espresso/Compose teardown environment or a Robolectric Android sandbox.
 */
class SettingsM3ESourceGuardTest {
    @Test
    fun homeBadgeAndMorphSnapshotShareTheSameVisibilityGate() {
        val source = readProjectFile(
            "src/main/java/com/example/myapplication/presentation/ui/settings/M3ESettingsScreen.kt",
        )
        assertTrue(source.contains("val showCount = !type.stackedValue && density.fontScale < 1.15f"))
        assertTrue(source.contains("countText = if (showCount) countText else \"\""))
        assertTrue(source.contains("trailing = if (showCount) countBadge else null"))
    }
}
