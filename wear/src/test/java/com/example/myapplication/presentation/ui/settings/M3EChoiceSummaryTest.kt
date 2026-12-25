package com.example.myapplication.presentation.ui.settings

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.R
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class M3EChoiceSummaryTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun choiceSummaryIsShownOnceAndRemainsVisible() {
        val item = SettingItem(
            key = SettingsKey.ACCENT_PRESET,
            titleRes = R.string.settings_row_accent_preset,
            summaryRes = R.string.settings_summary_accent_preset,
            control = SettingControl.Choice(
                current = "MONET",
                options = listOf(ChoiceOption("MONET", R.string.settings_accent_monet)),
            ),
        )
        val summary = ApplicationProvider.getApplicationContext<Context>()
            .getString(R.string.settings_summary_accent_preset)

        compose.setContent {
            WearMaterialTheme {
                M3EChoicePage(item = item, control = item.control as SettingControl.Choice, onPick = {}, onBack = {})
            }
        }

        compose.waitForIdle()
        compose.onAllNodesWithText(summary, useUnmergedTree = true).assertCountEquals(1)
    }
}
