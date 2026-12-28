package com.example.myapplication.presentation.ui

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** M3E 的主题角色和选择语义不能在后续视觉迭代中悄悄回退。 */
class M3eThemeTokenGuardTest {

    @Test
    fun reasoningEffortPillsExposeSelectedRadioState() {
        val source = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/M3EDetailPages.kt")
        assertTrue(source.contains("selectableGroup()"))
        assertTrue(source.contains("this.selected = isSelected"))
        assertTrue(source.contains("role = Role.RadioButton"))
    }

    @Test
    fun thirdLevelPagesUseTheirOwnHeroHeaderWithoutChangingTheSectionList() {
        val details = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/M3EDetailPages.kt")
        val sections = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/M3ESettingsScreen.kt")
        assertTrue(details.contains("private fun M3EDetailHeader"))
        assertTrue(details.contains("containerColor = MaterialTheme.colorScheme.primaryContainer"))
        assertTrue(details.contains("private fun SettingsDetailHint"))
        assertTrue(details.contains("containerColor = if (error) dangerContainerColor()"))
        assertFalse(details.contains("SettingsHeaderRow(title = stringResource(item.titleRes)"))
        assertTrue(sections.contains("SettingsHeaderRow("))
    }
}
