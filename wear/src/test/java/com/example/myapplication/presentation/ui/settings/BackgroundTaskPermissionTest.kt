package com.example.myapplication.presentation.ui.settings

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.RuntimeDependencies
import com.example.myapplication.agent.runtime.CONSOLE_NOTIFICATION_CHANNEL_ID
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w480dp-h900dp")
class BackgroundTaskPermissionTest {
    @get:Rule val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = RuntimeDependencies.from(app).preferences

    private fun showSettings() {
        val store = SettingsStore(app)
        compose.setContent { WearMaterialTheme {
            M3ESettingsScreen(store, onBack = {}, initialSection = SettingsSectionId.RUNTIME)
        } }
    }

    @Test fun cannotActivateBeforePermissionIsGranted() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        showSettings()
        compose.onNodeWithText("任务状态通知").performClick()
        compose.waitForIdle()
        assertFalse(prefs.backgroundTasksEnabled)
    }

    @Test fun enabledAfterGrantAndCanAlwaysTurnOff() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        showSettings()
        compose.onNodeWithText("任务状态通知").performClick()
        compose.waitForIdle()
        assertTrue(prefs.backgroundTasksEnabled)
        compose.onNodeWithText("任务状态通知").performClick()
        compose.waitForIdle()
        assertFalse(prefs.backgroundTasksEnabled)
    }

    @Test fun cannotEnableTaskCountsWhenTheNotificationChannelIsBlocked() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = checkNotNull(app.getSystemService(NotificationManager::class.java))
        notifications.createNotificationChannel(
            NotificationChannel(
                CONSOLE_NOTIFICATION_CHANNEL_ID,
                "网页控制台",
                NotificationManager.IMPORTANCE_NONE,
            )
        )
        showSettings()
        compose.onNodeWithText("任务状态通知").performClick()
        compose.waitForIdle()
        assertFalse("通知频道关闭时，任务状态通知开关必须保持关闭", prefs.backgroundTasksEnabled)
    }
}
