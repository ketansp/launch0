package app.launch0.helper

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.text.format.DateFormat
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.launch0.MainActivity
import app.launch0.R
import app.launch0.data.Constants
import app.launch0.data.NoteReminder
import app.launch0.data.NotesEntry
import app.launch0.data.NotesStore
import java.text.DateFormatSymbols
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Reminders on notes: scheduling, delivery and the notification actions.
 *
 * Time-based reminders are delivered through [AlarmManager] to [ReminderReceiver], which posts a
 * notification. When the user has allowed "Alarms & reminders" (Android 12+), alarms are exact;
 * otherwise Android may deliver them a few minutes late. Alarms do not survive a reboot, so
 * [rescheduleAll] runs on boot, app update, clock/time zone changes, when the exact-alarm
 * permission changes, and whenever the launcher starts.
 *
 * App-open reminders need no alarm: the launcher checks [pendingForApp] right before it opens an
 * app (see [app.launch0.MainViewModel.selectedApp]).
 *
 * Nothing here touches the network; every reminder lives in the note's local JSON.
 */
object Reminders {

    const val ACTION_FIRE = "app.launch0.action.REMINDER_FIRE"
    const val ACTION_DONE = "app.launch0.action.REMINDER_DONE"
    const val ACTION_SNOOZE = "app.launch0.action.REMINDER_SNOOZE"
    const val ACTION_OPEN_NOTES = "app.launch0.action.OPEN_NOTES_FROM_REMINDER"

    private const val CHANNEL_ID = "reminders"
    private const val NOTIFICATION_TAG = "reminder"
    private const val URI_SCHEME = "launch0"
    private const val URI_HOST = "reminder"

    // AlarmManager never fires early, but allow a little slack when deciding what is due.
    private const val DUE_TOLERANCE_MS = 1_000L

    /**
     * Set by the visible notes screen so changes made from a notification or an alarm show up
     * straight away. Always invoked on the main thread (from [ReminderReceiver]).
     */
    @Volatile
    var onChanged: (() -> Unit)? = null

    // region Scheduling

    /** Schedules, moves or cancels [entry]'s alarm to match its current reminder and done state. */
    fun sync(context: Context, entry: NotesEntry) {
        val reminder = entry.reminder
        val alertAt = if (entry.done || reminder == null) 0L else reminder.nextAlertAt
        if (alertAt <= 0L) {
            cancelAlarm(context, entry.id)
            return
        }
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val pendingIntent = alarmIntent(context, entry.id, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        try {
            if (canScheduleExact(context))
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, alertAt, pendingIntent)
            else
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, alertAt, pendingIntent)
        } catch (e: SecurityException) {
            // The exact-alarm permission was revoked between the check and the call.
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, alertAt, pendingIntent)
        }
    }

    /** Cancels [entryId]'s alarm and removes any reminder notification it has showing. */
    fun cancel(context: Context, entryId: Long) {
        cancelAlarm(context, entryId)
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_TAG, notificationId(entryId))
    }

    /**
     * Re-arms every pending reminder. Reminders that came due while the phone was off fire right
     * away, and repeating ones are re-aligned to the current wall clock (after a time zone change,
     * "every day at 9:00" still means 9:00 local time).
     */
    fun rescheduleAll(context: Context) {
        val store = NotesStore(context)
        val now = System.currentTimeMillis()
        store.getEntries().forEach { entry ->
            val reminder = entry.reminder ?: return@forEach
            if (reminder.isRepeating && reminder.at > now) {
                val aligned = reminder.nextOccurrenceAfter(now)
                if (aligned > 0L && aligned != reminder.at) {
                    store.modify(entry.id) { it.copy(reminder = it.reminder?.copy(at = aligned)) }
                    return@forEach
                }
            }
            sync(context, entry)
        }
    }

    /** True when alarms can be exact: always before Android 12, otherwise when the user allowed it. */
    fun canScheduleExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
    }

    fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) return false
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    private fun cancelAlarm(context: Context, entryId: Long) {
        val pendingIntent = alarmIntent(context, entryId, PendingIntent.FLAG_NO_CREATE) ?: return
        context.getSystemService(AlarmManager::class.java)?.cancel(pendingIntent)
        pendingIntent.cancel()
    }

    private fun alarmIntent(context: Context, entryId: Long, flags: Int): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            0,
            receiverIntent(context, ACTION_FIRE, entryId),
            flags or PendingIntent.FLAG_IMMUTABLE
        )

    /** Each entry gets its own data URI so its PendingIntents never collide with another entry's. */
    private fun receiverIntent(context: Context, action: String, entryId: Long): Intent =
        Intent(context, ReminderReceiver::class.java)
            .setAction(action)
            .setData(Uri.Builder().scheme(URI_SCHEME).authority(URI_HOST).appendPath(entryId.toString()).build())

    fun entryIdFrom(intent: Intent): Long? = intent.data?.lastPathSegment?.toLongOrNull()

    // endregion

    // region Firing and notification actions

    /** Called when [entryId]'s alarm goes off: notifies, then advances or clears the reminder. */
    fun onAlarm(context: Context, entryId: Long) {
        val store = NotesStore(context)
        var dueEntry: NotesEntry? = null
        store.modify(entryId) { entry ->
            val reminder = entry.reminder
            if (entry.done || reminder == null) return@modify entry
            val now = System.currentTimeMillis()
            val atDue = reminder.at in 1..(now + DUE_TOLERANCE_MS)
            val snoozeDue = reminder.snoozedUntil in 1..(now + DUE_TOLERANCE_MS)
            if (!atDue && !snoozeDue) return@modify entry // stale alarm: update() re-arms it
            dueEntry = entry
            var next = reminder
            if (snoozeDue) next = next.copy(snoozedUntil = 0L)
            if (atDue) next = next.copy(at = if (reminder.isRepeating) reminder.nextOccurrenceAfter(now) else 0L)
            entry.copy(reminder = next.takeUnless { it.isEmpty })
        }
        dueEntry?.let { postNotification(context, it) }
        onChanged?.invoke()
    }

    /** Notification "Done": marks the to-do done, which also stops its reminder. */
    fun markDone(context: Context, entryId: Long) {
        NotesStore(context).modify(entryId) { it.copy(done = true) }
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_TAG, notificationId(entryId))
        onChanged?.invoke()
    }

    /** Notification "Snooze": alerts again in [Constants.Reminder.SNOOZE_MINUTES] minutes. */
    fun snooze(context: Context, entryId: Long) {
        val until = System.currentTimeMillis() + Constants.Reminder.SNOOZE_MINUTES * 60_000L
        NotesStore(context).modify(entryId) { entry ->
            val reminder = entry.reminder ?: NoteReminder()
            entry.copy(done = false, reminder = reminder.copy(snoozedUntil = until))
        }
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_TAG, notificationId(entryId))
        onChanged?.invoke()
    }

    private fun postNotification(context: Context, entry: NotesEntry) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.reminder_channel_name))
                .setDescription(context.getString(R.string.reminder_channel_description))
                .build()
        )

        val id = notificationId(entry.id)
        val openNotes = Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN_NOTES)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val contentIntent = PendingIntent.getActivity(
            context, id, openNotes, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val summary = entrySummary(context, entry)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_bell)
            .setContentTitle(context.getString(R.string.reminder_notification_title))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
        // "Done" would end a repeating series for good, which reads wrong on one day's alert, so
        // repeating reminders only offer snooze; they stop when the to-do is ticked in Notes.
        if (entry.reminder?.isRepeating != true)
            builder.addAction(0, context.getString(R.string.reminder_action_done), actionIntent(context, ACTION_DONE, entry.id))
        builder.addAction(0, context.getString(R.string.reminder_action_snooze), actionIntent(context, ACTION_SNOOZE, entry.id))

        try {
            manager.notify(NOTIFICATION_TAG, id, builder.build())
        } catch (e: SecurityException) {
            e.printStackTrace()
        }
    }

    private fun actionIntent(context: Context, action: String, entryId: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            0,
            receiverIntent(context, action, entryId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun notificationId(entryId: Long): Int = entryId.hashCode()

    // endregion

    // region App-open reminders

    /** Open (not done) notes waiting for [packageName] to be opened from the launcher. */
    fun pendingForApp(context: Context, packageName: String): List<NotesEntry> {
        val store = NotesStore(context)
        // Called on every launch; skip parsing the notes unless one names this app.
        if (!store.mightHaveAppReminderFor(packageName)) return emptyList()
        return store.getEntries().filter {
            !it.done && it.reminder?.appPackage == packageName
        }
    }

    /** Uses up the app-open reminders on [entryIds] once the user goes ahead and opens the app. */
    fun consumeAppReminders(context: Context, entryIds: Collection<Long>) {
        val store = NotesStore(context)
        entryIds.forEach { id ->
            store.modify(id) { entry ->
                if (entry.reminder?.isAppTrigger == true) entry.copy(reminder = null) else entry
            }
        }
    }

    // endregion

    // region Labels

    /** What the note says, or a stand-in for voice and image notes. */
    fun entrySummary(context: Context, entry: NotesEntry): String = when {
        entry.isAudio -> context.getString(R.string.reminder_voice_note)
        entry.isImage -> context.getString(R.string.reminder_image)
        else -> entry.text
    }

    /** A short, human label for [reminder], e.g. "Tomorrow, 9:00 AM" or "Weekdays, 8:30 AM". */
    fun describe(context: Context, reminder: NoteReminder, now: Long = System.currentTimeMillis()): String {
        val timeFormat = DateFormat.getTimeFormat(context)
        return when {
            reminder.isAppTrigger -> context.getString(R.string.reminder_label_app, reminder.appLabel)

            reminder.isRepeating -> {
                val time = timeFormat.format(Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, reminder.minuteOfDay / 60)
                    set(Calendar.MINUTE, reminder.minuteOfDay % 60)
                }.time)
                when (reminder.repeat) {
                    NoteReminder.REPEAT_WEEKDAYS -> context.getString(R.string.reminder_label_weekdays, time)
                    NoteReminder.REPEAT_WEEKLY -> context.getString(
                        R.string.reminder_label_weekly, dayName(reminder.dayOfWeek), time
                    )
                    else -> context.getString(R.string.reminder_label_daily, time)
                }
            }

            reminder.snoozedUntil > 0L && (reminder.at <= 0L || reminder.snoozedUntil < reminder.at) ->
                context.getString(R.string.reminder_label_snoozed, timeFormat.format(Date(reminder.snoozedUntil)))

            else -> {
                val time = timeFormat.format(Date(reminder.at))
                when (dayDifference(now, reminder.at)) {
                    0 -> context.getString(R.string.reminder_label_today, time)
                    1 -> context.getString(R.string.reminder_label_tomorrow, time)
                    else -> {
                        val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEE d MMM")
                        val date = SimpleDateFormat(pattern, Locale.getDefault()).format(Date(reminder.at))
                        context.getString(R.string.reminder_label_date, date, time)
                    }
                }
            }
        }
    }

    /** The localized weekday name for a [Calendar] day constant, e.g. "Monday". */
    fun dayName(dayOfWeek: Int): String =
        DateFormatSymbols.getInstance().weekdays.getOrNull(dayOfWeek).orEmpty()

    private fun dayDifference(from: Long, to: Long): Int {
        val start = Calendar.getInstance().apply {
            timeInMillis = from
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val target = Calendar.getInstance().apply { timeInMillis = to }
        var days = 0
        while (start.before(target) && days < 2) {
            start.add(Calendar.DAY_OF_YEAR, 1)
            if (!start.after(target)) days++
        }
        return days
    }

    // endregion
}
