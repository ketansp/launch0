package app.launch0.data

import java.util.Calendar

/**
 * An optional reminder attached to a [NotesEntry]. A reminder has exactly one trigger:
 *
 * - **A time** ([at] > 0). A one-off reminder fires once at [at] and is then cleared. A repeating
 *   reminder ([repeat] set) fires every day, every weekday or every week at [minuteOfDay] (local
 *   time; [dayOfWeek] picks the day for weekly), and [at] always holds its next occurrence.
 * - **Opening an app from Launch0** ([appPackage] set). Before that app opens, Launch0 shows the
 *   note; the reminder is used up once the user goes ahead and opens the app.
 *
 * [snoozedUntil] is an extra one-off alert time set by the notification's snooze action. It sits
 * alongside [at] so snoozing a repeating reminder doesn't disturb its schedule.
 *
 * Everything is stored locally inside the note's JSON (see [NotesStore]).
 */
data class NoteReminder(
    val at: Long = 0L,
    val repeat: String = REPEAT_NONE,
    val minuteOfDay: Int = 0,
    val dayOfWeek: Int = 0,
    val appPackage: String = "",
    val appLabel: String = "",
    val snoozedUntil: Long = 0L,
) {
    val isAppTrigger: Boolean get() = appPackage.isNotEmpty()
    val isRepeating: Boolean get() = repeat != REPEAT_NONE

    /** True when nothing is left to fire: no time, no snooze and no app trigger. */
    val isEmpty: Boolean get() = at <= 0L && snoozedUntil <= 0L && appPackage.isEmpty()

    /** The earliest time this reminder should alert, or 0 when no alarm is needed. */
    val nextAlertAt: Long
        get() = listOf(at, snoozedUntil).filter { it > 0L }.minOrNull() ?: 0L

    /**
     * The first time strictly after [after] that matches this repeating rule, at [minuteOfDay]
     * local time. Recomputed from the wall clock each time, so the reminder keeps its local time
     * across daylight-saving and time zone changes.
     */
    fun nextOccurrenceAfter(after: Long): Long {
        // Eight days covers every rule: a weekly slot that already passed today is 7 days out.
        for (dayOffset in 0..7) {
            val candidate = Calendar.getInstance().apply {
                timeInMillis = after
                add(Calendar.DAY_OF_YEAR, dayOffset)
                set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
                set(Calendar.MINUTE, minuteOfDay % 60)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (candidate.timeInMillis > after && matchesDay(candidate.get(Calendar.DAY_OF_WEEK)))
                return candidate.timeInMillis
        }
        return 0L
    }

    private fun matchesDay(day: Int): Boolean = when (repeat) {
        REPEAT_WEEKDAYS -> day != Calendar.SATURDAY && day != Calendar.SUNDAY
        REPEAT_WEEKLY -> day == dayOfWeek
        else -> true
    }

    companion object {
        const val REPEAT_NONE = ""
        const val REPEAT_DAILY = "daily"
        const val REPEAT_WEEKDAYS = "weekdays"
        const val REPEAT_WEEKLY = "weekly"

        fun once(at: Long) = NoteReminder(at = at)

        fun repeating(
            repeat: String,
            minuteOfDay: Int,
            dayOfWeek: Int = 0,
            now: Long = System.currentTimeMillis(),
        ): NoteReminder {
            val rule = NoteReminder(repeat = repeat, minuteOfDay = minuteOfDay, dayOfWeek = dayOfWeek)
            return rule.copy(at = rule.nextOccurrenceAfter(now))
        }

        fun onAppOpen(appPackage: String, appLabel: String) =
            NoteReminder(appPackage = appPackage, appLabel = appLabel)
    }
}
