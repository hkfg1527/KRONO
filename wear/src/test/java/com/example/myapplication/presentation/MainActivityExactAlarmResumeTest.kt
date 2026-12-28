package com.example.myapplication.presentation

import android.Manifest
import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.myapplication.agent.toolbox.ReminderReceiver
import com.example.myapplication.agent.toolbox.ReminderStore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityExactAlarmResumeTest {
    @Test
    fun returningToForegroundReschedulesReminderAfterExactAlarmPermissionRevoked() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val store = ReminderReceiver.createReminderStore(app)
        val id = store.add(
            title = "resume-permission-${System.nanoTime()}",
            dueAtMs = System.currentTimeMillis() + 60 * 60_000L,
            zoneId = "UTC",
        ).getString("id")
        assertNotNull(id)
        val reminderId = requireNotNull(id)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()

        try {
            val initiallyScheduled = store.list().getJSONArray("items")
                .let { items -> (0 until items.length()).map(items::getJSONObject) }
                .single { it.getString("id") == reminderId }
            assertEquals("exact", initiallyScheduled.getString("delivery_mode"))

            controller.pause()
            ShadowAlarmManager.setCanScheduleExactAlarms(false)
            controller.resume()

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var afterResume = reminderFor(store, reminderId)
            while (afterResume.getString("delivery_mode") != "inexact" && System.nanoTime() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
                afterResume = reminderFor(store, reminderId)
            }
            assertEquals("inexact", afterResume.getString("delivery_mode"))
        } finally {
            controller.pause().stop().destroy()
            store.cancel(reminderId)
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
        }
    }

    private fun reminderFor(store: ReminderStore, reminderId: String) =
        store.list().getJSONArray("items")
            .let { items -> (0 until items.length()).map(items::getJSONObject) }
            .single { it.getString("id") == reminderId }
}
