package com.example.myapplication.agent.toolbox

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.example.myapplication.R
import com.example.myapplication.presentation.MainActivity

class AlarmManagerReminderScheduler(private val context: Context) : ReminderScheduler {
    override fun schedule(record: ReminderRecord): ScheduleOutcome {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return ScheduleOutcome.UNSCHEDULED
        val pending = pendingIntent(context, record.id, record.revision) ?: return ScheduleOutcome.UNSCHEDULED
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { manager.canScheduleExactAlarms() }.getOrDefault(false)
        } else {
            true
        }
        if (canExact) {
            try {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, record.dueAtMs, pending)
                return ScheduleOutcome.EXACT
            } catch (_: SecurityException) {
                // Fall through to inexact scheduling when exact alarm access is revoked.
            }
        }
        return try {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, record.dueAtMs, pending)
            ScheduleOutcome.INEXACT
        } catch (_: Throwable) {
            ScheduleOutcome.UNSCHEDULED
        }
    }

    override fun cancel(id: String) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = pendingIntent(context, id, revision = 0, flags = PendingIntent.FLAG_NO_CREATE) ?: return
        manager.cancel(pending)
        pending.cancel()
    }

    companion object {
        const val ACTION_FIRE = "dev.ghr.wristagent.action.FIRE_REMINDER"
        const val EXTRA_ID = "reminder_id"
        const val EXTRA_REVISION = "reminder_revision"

        fun pendingIntent(
            context: Context,
            id: String,
            revision: Int,
            flags: Int = PendingIntent.FLAG_UPDATE_CURRENT
        ): PendingIntent? {
            val intent = Intent(context, ReminderReceiver::class.java).apply {
                action = ACTION_FIRE
                `package` = context.packageName
                putExtra(EXTRA_ID, id)
                putExtra(EXTRA_REVISION, revision)
            }
            return PendingIntent.getBroadcast(
                context,
                id.hashCode(),
                intent,
                flags or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}

class AndroidReminderNotifier(private val context: Context) : ReminderNotifier {
    override fun notify(record: ReminderRecord): Boolean {
        if (!hasNotificationPermission(context)) return false
        ensureChannel(context)
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            record.id.hashCode(),
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(record.title)
            .setContentText(ReminderRecord.formatDueLocal(record.dueAtMs, record.zoneId))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        return runCatching {
            NotificationManagerCompat.from(context).notify(record.id.hashCode(), notification)
            true
        }.getOrDefault(false)
    }

    companion object {
        const val CHANNEL_ID = "wrist_reminders"

        fun hasNotificationPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                return false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(NotificationManager::class.java)
                val channel = manager?.getNotificationChannel(CHANNEL_ID)
                if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
                    return false
                }
            }
            return true
        }

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Reminders",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = createReminderStore(context)
        when (intent.action) {
            AlarmManagerReminderScheduler.ACTION_FIRE -> {
                val id = intent.getStringExtra(AlarmManagerReminderScheduler.EXTRA_ID) ?: return
                val rev = intent.getIntExtra(AlarmManagerReminderScheduler.EXTRA_REVISION, -1)
                if (rev > 0) store.onTrigger(id, rev)
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                store.rescheduleAll()
            }
        }
    }

    companion object {
        fun createReminderStore(context: Context): ReminderStore {
            val appCtx = context.applicationContext ?: context
            return ReminderStore(
                prefs = appCtx.getSharedPreferences(ReminderStore.PREFS_NAME, Context.MODE_PRIVATE),
                scheduler = AlarmManagerReminderScheduler(appCtx),
                notifier = AndroidReminderNotifier(appCtx),
                notificationGranted = { AndroidReminderNotifier.hasNotificationPermission(appCtx) }
            )
        }
    }
}
