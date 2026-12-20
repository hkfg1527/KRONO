package com.example.myapplication.presentation.ui.settings

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.R
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "zh-rCN-w480dp-h900dp")
class Android11BackgroundTaskPermissionTest {
    @get:Rule val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = RuntimeDependencies.from(app).preferences

    private fun showSettings() {
        val store = SettingsStore(app)
        compose.setContent { WearMaterialTheme {
            M3ESettingsScreen(store, onBack = {}, initialSection = SettingsSectionId.RUNTIME)
        } }
    }

    @Test fun android11UsesSystemNotificationSwitchWithoutRuntimePermission() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = checkNotNull(app.getSystemService(NotificationManager::class.java))
        shadowOf(notifications).setNotificationsEnabled(true)
        showSettings()
        compose.onNodeWithText("任务状态通知").performClick()
        compose.waitForIdle()
        assertTrue(prefs.backgroundTasksEnabled)

        shadowOf(notifications).setNotificationsEnabled(false)
        compose.onNodeWithText("任务状态通知").performClick()
        compose.waitForIdle()
        assertFalse(prefs.backgroundTasksEnabled)
        compose.onNodeWithText("任务状态通知").performClick()
        compose.waitForIdle()
        assertFalse(prefs.backgroundTasksEnabled)
        assertEquals(app.getString(R.string.settings_background_denied), ShadowToast.getTextOfLatestToast())
    }
}
