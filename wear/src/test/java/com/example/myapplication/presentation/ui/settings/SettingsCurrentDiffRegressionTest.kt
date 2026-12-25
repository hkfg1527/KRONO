package com.example.myapplication.presentation.ui.settings

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsCurrentDiffRegressionTest {
    @get:Rule val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w192dp-h192dp-round-mdpi")
    fun longValuesAtLargeFontStayVisibleInsideStackedNavigationAndInfoRows() {
        val navTitle = "Provider configuration"
        val navValue = "primary-provider-route-with-a-long-model-identifier"
        val infoTitle = "Current model route"
        val infoValue = "deepseek-reasoner/provider-profile-with-a-long-name"

        compose.setContent {
            WearMaterialTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale = 1.3f),
                    LocalAnimationsEnabled provides false,
                ) {
                    Column(Modifier.width(176.dp)) {
                        SettingsNavRow(
                            title = navTitle,
                            value = navValue,
                            onClick = {},
                            modifier = Modifier.testTag("large-font-nav-row"),
                        )
                        SettingsInfoRow(
                            title = infoTitle,
                            value = infoValue,
                            modifier = Modifier.testTag("large-font-info-row"),
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val checks = listOf(
            Triple("large-font-nav-row", navTitle, navValue),
            Triple("large-font-info-row", infoTitle, infoValue),
        )
        for ((rowTag, title, value) in checks) {
            val row = compose.onNodeWithTag(rowTag).fetchSemanticsNode().boundsInRoot
            val titleBounds = compose.onNodeWithText(title, useUnmergedTree = true)
                .assertExists().fetchSemanticsNode().boundsInRoot
            val valueBounds = compose.onNodeWithText(value, useUnmergedTree = true)
                .assertExists().fetchSemanticsNode().boundsInRoot

            assertTrue("$rowTag title must have visible bounds", titleBounds.width > 0f && titleBounds.height > 0f)
            assertTrue("$rowTag long value must have visible bounds", valueBounds.width > 0f && valueBounds.height > 0f)
            assertTrue("$rowTag title must stay within row bounds: row=$row title=$titleBounds", titleBounds.left >= row.left - 1f && titleBounds.right <= row.right + 1f)
            assertTrue("$rowTag value must stay within row bounds: row=$row value=$valueBounds", valueBounds.left >= row.left - 1f && valueBounds.right <= row.right + 1f)
            assertTrue("$rowTag stacked value must render below the title: title=$titleBounds value=$valueBounds", valueBounds.top >= titleBounds.bottom - 1f)
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w192dp-h192dp-round-mdpi")
    fun stackedHomeDoesNotShowSectionCountOrPassItIntoTheMorph() {
        val (store, count, sectionTitle) = connectionSectionFixture()
        showHome(store, fontScale = 1f)
        compose.waitForIdle()

        compose.onAllNodesWithText(count, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText(sectionTitle).assertExists().performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.onAllNodesWithText(count, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w233dp-h233dp-round-xhdpi")
    fun nonStackedHomeShowsOneCountAndKeepsItInTheSectionMorph() {
        val (store, count, sectionTitle) = connectionSectionFixture()
        showHome(store, fontScale = 1f)
        compose.waitForIdle()

        compose.onAllNodesWithText(count, useUnmergedTree = true).assertCountEquals(1)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText(sectionTitle).performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        // The source badge and morph origin must share the same count. During the morph,
        // the overlay keeps this count available while the destination section header lands.
        compose.onAllNodesWithText(count, useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    @Config(sdk = [35], qualifiers = "zh-rCN-w233dp-h233dp-round-xhdpi")
    fun largeFontHidesTheNonStackedHomeCountAndItsMorphSnapshot() {
        val (store, count, sectionTitle) = connectionSectionFixture()
        showHome(store, fontScale = 1.3f)
        compose.waitForIdle()

        compose.onAllNodesWithText(count, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText(sectionTitle).assertExists().performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.onAllNodesWithText(count, useUnmergedTree = true).assertCountEquals(0)
    }

    private fun showHome(store: SettingsStore, fontScale: Float) {
        compose.setContent {
            WearMaterialTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale = fontScale),
                    LocalAnimationsEnabled provides true,
                ) {
                    M3ESettingsScreen(store = store, onBack = {})
                }
            }
        }
    }

    private fun connectionSectionFixture(): Triple<SettingsStore, String, String> {
        val store = SettingsStore(app)
        val section = buildSettingsSections(store.snapshot())
            .first { it.id == SettingsSectionId.CONNECTION }
        return Triple(
            store,
            consolidatedM3eItems(section).size.toString(),
            app.getString(section.titleRes),
        )
    }
}
