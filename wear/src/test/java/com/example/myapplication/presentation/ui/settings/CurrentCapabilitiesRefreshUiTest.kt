package com.example.myapplication.presentation.ui.settings

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w240dp-h240dp-round-mdpi")
class CurrentCapabilitiesRefreshUiTest {
    @get:Rule val compose = createComposeRule()

    private val snapshot = CurrentCapabilitiesSnapshot(
        detached = false,
        supportsTools = true,
        catalog = listOf(
            CapabilityCatalogEntry(
                name = "web_search",
                category = CapabilityCategory.SEARCH,
                explicitRule = null,
            ),
        ),
    )

    @Test
    fun initialStateIsLoadingWithoutInventedCapabilityData() {
        val state = CurrentCapabilitiesUiState(CurrentCapabilitiesLoadPhase.LOADING)

        assertEquals(CurrentCapabilitiesLoadPhase.LOADING, state.phase)
        assertNull(state.snapshot)
        assertFalse(state.staleAfterError)
    }

    @Test
    fun refreshFailureRetainsLastSnapshotAndMarksItStale() {
        val state = reduceCurrentCapabilitiesLoad(
            previous = snapshot,
            result = CurrentCapabilitiesLoadResult.Failure,
        )

        assertEquals(CurrentCapabilitiesLoadPhase.ERROR, state.phase)
        assertSame(snapshot, state.snapshot)
        assertTrue(state.staleAfterError)
    }

    @Test
    fun initialFailureHasNoSnapshotOrSensitiveErrorPayload() {
        val state = reduceCurrentCapabilitiesLoad(
            previous = null,
            result = CurrentCapabilitiesLoadResult.Failure,
        )

        assertEquals(CurrentCapabilitiesLoadPhase.ERROR, state.phase)
        assertNull(state.snapshot)
        assertFalse(state.staleAfterError)
    }

    @Test
    fun emptySuccessfulSnapshotUsesExplicitEmptyPhase() {
        val state = reduceCurrentCapabilitiesLoad(
            previous = null,
            result = CurrentCapabilitiesLoadResult.Success(
                CurrentCapabilitiesSnapshot(detached = false, supportsTools = true, catalog = emptyList()),
            ),
        )

        assertEquals(CurrentCapabilitiesLoadPhase.EMPTY, state.phase)
        assertEquals(emptyList<CapabilityCatalogEntry>(), state.snapshot?.catalog)
        assertFalse(state.staleAfterError)
    }

    @Test
    fun loadingStatusShowsGenericProgressAndDisablesRefresh() {
        compose.setContent {
            WearMaterialTheme {
                CurrentCapabilitiesStatusContent(
                    CurrentCapabilitiesUiState(CurrentCapabilitiesLoadPhase.LOADING),
                    onRefresh = {},
                )
            }
        }

        compose.onNodeWithText("Loading the local capability snapshot…").assertExists()
        compose.onNodeWithText("Refresh snapshot").assertIsNotEnabled()
    }

    @Test
    fun refreshErrorShowsGenericMessageAndKeepsSnapshotVisible() {
        val state = reduceCurrentCapabilitiesLoad(snapshot, CurrentCapabilitiesLoadResult.Failure)
        var refreshRequested = false
        compose.setContent {
            WearMaterialTheme {
                CurrentCapabilitiesStatusContent(state) { refreshRequested = true }
            }
        }

        compose.onNodeWithText("Showing the last local snapshot; refresh failed.").assertExists()
        compose.onNodeWithText("Refresh snapshot").assertIsEnabled().performClick()
        assertTrue(refreshRequested)
        assertSame(snapshot, state.snapshot)
    }

    @Test
    fun initialFailureNeverRendersThrowableText() {
        val state = reduceCurrentCapabilitiesLoad(null, CurrentCapabilitiesLoadResult.Failure)
        compose.setContent {
            WearMaterialTheme {
                CurrentCapabilitiesStatusContent(state, onRefresh = {})
            }
        }

        compose.onNodeWithText("The capability snapshot could not be loaded.").assertExists()
        assertNull(state.snapshot)
    }
}
