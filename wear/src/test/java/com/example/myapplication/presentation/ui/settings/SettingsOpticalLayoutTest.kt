package com.example.myapplication.presentation.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
class SettingsOpticalLayoutTest {
    @get:Rule val ui = createComposeRule()
    @Test @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun compactLabelsCenterInTheirOwnRows() = verifyRows()
    @Test @Config(sdk = [35], qualifiers = "zh-rCN-w233dp-h233dp-round-xhdpi")
    fun wideLabelsCenterInTheirOwnRows() = verifyRows()

    private fun verifyRows() {
        ui.setContent {
            Column {
                SettingsNavRow("模型管理", "", onClick = {}, modifier = Modifier.testTag("nav"))
                SettingsOptionRow("Flash", selected = true, onClick = {}, modifier = Modifier.testTag("choice"))
                SettingsInfoRow("当前模型", modifier = Modifier.testTag("info"))
            }
        }
        for ((key, label) in listOf("nav" to "模型管理", "choice" to "Flash", "info" to "当前模型")) {
            val row = ui.onNodeWithTag(key).fetchSemanticsNode().boundsInRoot
            val text = ui.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val shift = abs(row.center.y - text.center.y) / ui.density.density
            assertTrue("$key shifted by $shift dp", shift <= 1f)
        }
    }
}
