package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerProductionWiringTest {
    @Test fun bothSettingsShellsReachTheThreeRealLocalActions() {
        val path = "src/main/java/com/example/myapplication/presentation/ui/settings/"
        val about = readProjectFile(path + "AboutPage.kt")
        assertTrue("About must expose the shared local-owner menu", "OwnerToolsPage(" in about)
        for (surface in listOf("M3ESettingsScreen.kt", "TerminalSettingsScreen.kt")) {
            assertTrue("Both settings styles must use About", "AboutPage(" in readProjectFile(path + surface))
        }

        val ui = readProjectFile(path + "OwnerToolsPage.kt")
        assertTrue("A picker result must only select a file; the affirmative button consumes a permit",
            "ActivityResultContracts.OpenDocument()" in ui && "runner.run(permit)" in ui)
        val effects = readProjectFile(path + "AndroidOwnerOperations.kt")
        assertTrue("The importer must use the real verified installer", "extensions.importArchive(" in effects)
        assertTrue("The diagnostic must acquire a real bounded PTY lease", "PtyTerminal.withConfirmedTerminal(" in effects)
        assertTrue("Review must enter the existing owner runtime without starting a listener",
            "owner.startTaskWithModels(" in effects && "loopback = false" in effects)
    }
}
