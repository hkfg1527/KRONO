package com.example.myapplication.presentation.ui.settings

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "zh-rCN-w192dp-h192dp-round")
class BackgroundTaskNotificationsTest {
    @get:Rule val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test fun android11UsesNotificationSwitchAndExplainsBlockedRequests() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = shadowOf(checkNotNull(app.getSystemService(NotificationManager::class.java)))
        val changes = mutableListOf<Boolean>()
        lateinit var toggle: (Boolean) -> Unit
        compose.setContent { toggle = rememberBackgroundTaskNotifications { changes.add(it) } }
        compose.runOnIdle {
            manager.setNotificationsEnabled(true)
            toggle(true)
            assertEquals(listOf(true), changes)
            manager.setNotificationsEnabled(false)
            toggle(false)
            toggle(true)
            assertEquals(listOf(true, false, false), changes)
            assertEquals(app.getString(R.string.settings_background_denied), ShadowToast.getTextOfLatestToast())
        }
    }
}
