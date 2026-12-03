package app.launch0.helper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives reminder alarms and the reminder notification's buttons, and re-arms every reminder
 * after events that wipe or shift alarms (reboot, app update, clock or time zone change, and the
 * "Alarms & reminders" permission being granted).
 *
 * Not exported: only Launch0's own PendingIntents and the system can reach it.
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Reminders.ACTION_FIRE -> Reminders.entryIdFrom(intent)?.let { Reminders.onAlarm(context, it) }
            Reminders.ACTION_DONE -> Reminders.entryIdFrom(intent)?.let { Reminders.markDone(context, it) }
            Reminders.ACTION_SNOOZE -> Reminders.entryIdFrom(intent)?.let { Reminders.snooze(context, it) }

            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            ACTION_EXACT_ALARM_PERMISSION_CHANGED -> Reminders.rescheduleAll(context)
        }
    }

    private companion object {
        // AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED (API 31), spelled out so
        // the constant isn't inlined from a newer API level.
        const val ACTION_EXACT_ALARM_PERMISSION_CHANGED =
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
    }
}
