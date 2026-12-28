package com.example.myapplication.presentation.ui.settings

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-level guard enforcing official Wear Compose Material 3 controls on L3 settings
 * detail pages and TerminalSettingsScreen, and preventing legacy border / inline size drift.
 */
class SettingsL3OfficialM3GuardTest {

    @Test
    fun terminalSettingsUsesOfficialWearM3ChromeWithoutRawClickableOrBorders() {
        val source = clean("src/main/java/com/example/myapplication/presentation/ui/settings/TerminalSettingsScreen.kt")
        assertTrue("TerminalSettingsScreen 必须使用 SettingsScreenScaffold", source.contains("SettingsScreenScaffold("))
        assertTrue("TerminalSettingsScreen 必须使用 ListHeader", source.contains("ListHeader("))
        assertTrue("TerminalSettingsScreen 必须使用 Button", source.contains("Button("))
        assertTrue("TerminalSettingsScreen 必须使用 FilledTonalButton", source.contains("FilledTonalButton("))
        assertTrue("TerminalSettingsScreen 必须使用 OutlinedButton", source.contains("OutlinedButton("))
        assertTrue("TerminalSettingsScreen 必须使用 SwitchButton", source.contains("SwitchButton("))
        assertTrue("TerminalSettingsScreen 必须使用 RadioButton", source.contains("RadioButton("))
        assertTrue("TerminalSettingsScreen 必须使用 Card", source.contains("Card("))
        assertFalse("TerminalSettingsScreen 不得残留原始 .clickable(", source.contains(".clickable("))
        assertFalse("TerminalSettingsScreen 不得残留原始 .background(", source.contains(".background("))
        assertFalse("TerminalSettingsScreen 不得使用 Wear.Palette.Border", source.contains("Wear.Palette.Border"))
    }

    @Test
    fun detailPagesRemoveLegacyBordersSmallInlineButtonsAndUseTonalTextField() {
        val source = clean("src/main/java/com/example/myapplication/presentation/ui/settings/M3EDetailPages.kt")
        assertFalse("M3EDetailPages 不得使用 Wear.Palette.Border", source.contains("Wear.Palette.Border"))
        assertFalse("M3EDetailPages 不得残留 heightIn(min = 40.dp)", source.contains("heightIn(min = 40.dp)"))
        assertFalse("M3EDetailPages 不得残留 size(40.dp)", source.contains("size(40.dp)"))
        assertFalse("M3EDetailPages 不得残留 ProfileMetaBadge 自绘徽标", source.contains("ProfileMetaBadge"))

        val header = source.substringAfter("private fun M3EDetailHeader(")
            .substringBefore("internal fun M3ESettingsTextField(")
        assertFalse("M3EDetailHeader 不得嵌套原始 .background( 圆形底托", header.contains(".background("))

        val textField = source.substringAfter("internal fun M3ESettingsTextField(")
            .substringBefore("private fun BrandMarkIcon(")
        assertTrue(
            "M3ESettingsTextField 必须使用官方 surfaceContainerHigh 容器色",
            textField.contains("MaterialTheme.colorScheme.surfaceContainerHigh"),
        )
        assertFalse(
            "M3ESettingsTextField 未聚焦态不得残留 outline 细边框",
            textField.contains("MaterialTheme.colorScheme.outline"),
        )
        assertTrue(
            "M3ESettingsTextField 聚焦/错误态应使用 1.5.dp 描边",
            textField.contains("Modifier.border(1.5.dp, borderColor, shape)"),
        )
        assertTrue(
            "M3ESettingsTextField 聚焦态必须使用 primary 描边色",
            textField.contains("focused -> MaterialTheme.colorScheme.primary"),
        )
        assertTrue(
            "M3ESettingsTextField 错误态必须使用 error 描边色",
            textField.contains("isError -> MaterialTheme.colorScheme.error"),
        )

        val hint = source.substringAfter("private fun SettingsDetailHint(")
            .substringBefore("fun M3ETextPage(")
        assertFalse("SettingsDetailHint 不得保留自绘 .background( 左侧竖条", hint.contains(".background("))
    }

    private fun clean(path: String): String =
        readProjectFile(path)
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")
}
