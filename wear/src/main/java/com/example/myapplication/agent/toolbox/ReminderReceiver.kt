package com.example.myapplication.agent.toolbox

import android.Manifest
import android.annotation.SuppressLint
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
import androidx.core.app.RemoteInput
import com.example.myapplication.R
import com.example.myapplication.presentation.MainActivity

data class ReminderNotificationReadiness(
    val postNotificationsGranted: Boolean,
    val appNotificationsEnabled: Boolean,
    val channelExists: Boolean,
    val channelImportance: String,
    val notificationsReady: Boolean,
    val exactAlarmAllowed: Boolean
)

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
    @SuppressLint("MissingPermission")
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
            .addAction(
                R.mipmap.ic_launcher,
                context.getString(R.string.reminder_snooze_5_minutes),
                snoozeIntent(context, record.id, record.revision)
            )
            .addAction(customSnoozeAction(context, record.id, record.revision))
            .build()
        return runCatching {
            NotificationManagerCompat.from(context).notify(record.id.hashCode(), notification)
            true
        }.getOrDefault(false)
    }

    companion object {
        const val CHANNEL_ID = "wrist_reminders"
        const val ACTION_SNOOZE = "dev.ghr.wristagent.action.SNOOZE_REMINDER"
        const val ACTION_SNOOZE_CUSTOM = "dev.ghr.wristagent.action.SNOOZE_REMINDER_CUSTOM"
        const val EXTRA_SNOOZE_REPLY = "reminder_snooze_minutes"
        private val CUSTOM_SNOOZE_PATTERN =
            Regex("^\\s*(\\d{1,4})\\s*(?:m|min|mins|minute|minutes|分|分钟)?\\s*$", RegexOption.IGNORE_CASE)

        fun parseCustomSnoozeDelayMs(raw: CharSequence?): Long? {
            val text = raw?.toString() ?: return null
            val match = CUSTOM_SNOOZE_PATTERN.matchEntire(text) ?: return null
            val minutes = match.groupValues[1].toLongOrNull() ?: return null
            val delayMs = minutes * 60_000L
            return delayMs.takeIf { it in ReminderStore.MIN_SNOOZE_MS..ReminderStore.MAX_SNOOZE_MS }
        }

        fun readiness(context: Context): ReminderNotificationReadiness {
            val postGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
            val appEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
            val nm = context.getSystemService(NotificationManager::class.java)
            val channel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm?.getNotificationChannel(CHANNEL_ID)
            } else {
                null
            }
            val channelImportance = when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.O -> "default"
                channel == null -> "missing"
                channel.importance == NotificationManager.IMPORTANCE_NONE -> "none"
                channel.importance == NotificationManager.IMPORTANCE_MIN -> "min"
                channel.importance == NotificationManager.IMPORTANCE_LOW -> "low"
                channel.importance == NotificationManager.IMPORTANCE_DEFAULT -> "default"
                channel.importance == NotificationManager.IMPORTANCE_HIGH -> "high"
                else -> "other"
            }
            val alarmManager = context.getSystemService(AlarmManager::class.java)
            val exactAlarmAllowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                alarmManager != null && runCatching { alarmManager.canScheduleExactAlarms() }.getOrDefault(false)
            } else {
                true
            }
            return ReminderNotificationReadiness(
                postNotificationsGranted = postGranted,
                appNotificationsEnabled = appEnabled,
                channelExists = channel != null,
                channelImportance = channelImportance,
                notificationsReady = hasNotificationPermission(context),
                exactAlarmAllowed = exactAlarmAllowed
            )
        }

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

        private fun snoozeIntent(context: Context, id: String, revision: Int): PendingIntent {
            val intent = Intent(context, ReminderReceiver::class.java).apply {
                action = ACTION_SNOOZE
                `package` = context.packageName
                // Extras do not distinguish PendingIntents. Use the id and revision as the key.
                identifier = id
                putExtra(AlarmManagerReminderScheduler.EXTRA_ID, id)
                putExtra(AlarmManagerReminderScheduler.EXTRA_REVISION, revision)
            }
            return PendingIntent.getBroadcast(
                context,
                revision,
                intent,
                PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun customSnoozeAction(
            context: Context,
            id: String,
            revision: Int
        ): NotificationCompat.Action {
            val remoteInput = RemoteInput.Builder(EXTRA_SNOOZE_REPLY)
                .setLabel(context.getString(R.string.reminder_snooze_custom_prompt))
                .setChoices(context.resources.getStringArray(R.array.reminder_snooze_custom_choices))
                .setAllowFreeFormInput(true)
                .build()
            val intent = Intent(context, ReminderReceiver::class.java).apply {
                action = ACTION_SNOOZE_CUSTOM
                `package` = context.packageName
                identifier = "custom:$id"
                putExtra(AlarmManagerReminderScheduler.EXTRA_ID, id)
                putExtra(AlarmManagerReminderScheduler.EXTRA_REVISION, revision)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val pending = PendingIntent.getBroadcast(context, revision, intent, flags)
            return NotificationCompat.Action.Builder(
                R.mipmap.ic_launcher,
                context.getString(R.string.reminder_snooze_custom_action),
                pending
            ).addRemoteInput(remoteInput).build()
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
            AndroidReminderNotifier.ACTION_SNOOZE -> {
                val id = intent.getStringExtra(AlarmManagerReminderScheduler.EXTRA_ID) ?: return
                val revision = intent.getIntExtra(AlarmManagerReminderScheduler.EXTRA_REVISION, -1)
                if (revision > 0 && store.snoozeFromNotification(id, revision)) {
                    NotificationManagerCompat.from(context).cancel(id.hashCode())
                }
            }
            AndroidReminderNotifier.ACTION_SNOOZE_CUSTOM -> {
                val id = intent.getStringExtra(AlarmManagerReminderScheduler.EXTRA_ID) ?: return
                val revision = intent.getIntExtra(AlarmManagerReminderScheduler.EXTRA_REVISION, -1)
                val raw = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(AndroidReminderNotifier.EXTRA_SNOOZE_REPLY)
                val delayMs = AndroidReminderNotifier.parseCustomSnoozeDelayMs(raw) ?: return
                if (revision > 0 && store.snoozeFromNotification(id, revision, delayMs)) {
                    NotificationManagerCompat.from(context).cancel(id.hashCode())
                }
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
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
                notificationGranted = { AndroidReminderNotifier.hasNotificationPermission(appCtx) },
                ledger = SqliteReminderLedger.forApplication(
                    context = appCtx,
                    legacyPrefs = appCtx.getSharedPreferences(ReminderStore.PREFS_NAME, Context.MODE_PRIVATE)
                )
            )
        }
    }
}
