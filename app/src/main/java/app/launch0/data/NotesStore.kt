package app.launch0.data

import android.content.Context
import android.net.Uri
import app.launch0.helper.Reminders
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persistence for the personal notes page.
 *
 * Following the project convention of "no database", entries are stored as a JSON array string in
 * a dedicated [SharedPreferences] file. Shared/added images and recorded voice notes are copied
 * into app-private directories so they remain available even if the original is deleted.
 *
 * All mutating calls do disk + IO work and should be invoked off the main thread. They share one
 * process-wide lock, because the notes screen, the search screen and the reminder receiver each hold
 * their own [NotesStore] and would otherwise overwrite each other's changes.
 *
 * Every update or delete also brings the entry's reminder alarm in line (see [Reminders.sync]), so
 * callers never have to schedule or cancel alarms themselves.
 */
class NotesStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_FILENAME, Context.MODE_PRIVATE)

    private val imagesDir: File
        get() = File(appContext.filesDir, IMAGES_DIR_NAME).apply { if (!exists()) mkdirs() }

    private val audioDir: File
        get() = File(appContext.filesDir, AUDIO_DIR_NAME).apply { if (!exists()) mkdirs() }

    fun getEntries(): List<NotesEntry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val list = ArrayList<NotesEntry>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val mediaPath = obj.optString(KEY_MEDIA_PATH, "")
                list.add(
                    NotesEntry(
                        id = obj.getLong(KEY_ID),
                        type = obj.optString(KEY_TYPE, NotesEntry.TYPE_TEXT),
                        text = obj.optString(KEY_TEXT, ""),
                        mediaPath = mediaPath.ifEmpty { null },
                        timestamp = obj.optLong(KEY_TIMESTAMP, obj.getLong(KEY_ID)),
                        done = obj.optBoolean(KEY_DONE, false),
                        urgent = obj.optBoolean(KEY_URGENT, false),
                        durationMs = obj.optLong(KEY_DURATION, 0L),
                        reminder = reminderFromJson(obj.optJSONObject(KEY_REMINDER)),
                    )
                )
            }
            list
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    fun getEntry(id: Long): NotesEntry? = getEntries().firstOrNull { it.id == id }

    /**
     * Fast check, without parsing the JSON, for whether any entry might have an app-open reminder
     * for [packageName]. Runs on every app launch, so it must stay cheap; a true result is then
     * confirmed by actually reading the entries. Package names are plain `[A-Za-z0-9_.]` text,
     * which [JSONObject] writes out unescaped.
     */
    fun mightHaveAppReminderFor(packageName: String): Boolean {
        if (packageName.isEmpty()) return false
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return false
        return raw.contains("\"$KEY_REMINDER_APP\":\"$packageName\"")
    }

    fun addText(text: String): NotesEntry? {
        synchronized(LOCK) {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            val now = System.currentTimeMillis()
            val entry = NotesEntry(now, NotesEntry.TYPE_TEXT, trimmed, null, now)
            persist(getEntries() + entry)
            return entry
        }
    }

    fun addImageFromUri(uri: Uri): NotesEntry? {
        synchronized(LOCK) {
            val now = uniqueTimestamp()
            val file = File(imagesDir, "img_$now.${guessExtension(uri)}")
            return try {
                val copied = appContext.contentResolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                    true
                } ?: false
                if (!copied || file.length() == 0L) {
                    if (file.exists()) file.delete()
                    return null
                }
                val entry = NotesEntry(now, NotesEntry.TYPE_IMAGE, "", file.absolutePath, now)
                persist(getEntries() + entry)
                entry
            } catch (e: Exception) {
                e.printStackTrace()
                if (file.exists()) file.delete()
                null
            }
        }
    }

    /** A fresh file in the audio directory for a recorder to write into. */
    fun newAudioFile(): File = File(audioDir, "audio_${uniqueTimestamp()}.m4a")

    fun addAudio(file: File, durationMs: Long): NotesEntry? {
        synchronized(LOCK) {
            if (!file.exists() || file.length() == 0L) {
                if (file.exists()) file.delete()
                return null
            }
            val now = System.currentTimeMillis()
            val entry = NotesEntry(now, NotesEntry.TYPE_AUDIO, "", file.absolutePath, now, durationMs = durationMs)
            persist(getEntries() + entry)
            return entry
        }
    }

    /** Replaces the stored entry that shares [updated]'s id, leaving any media file untouched. */
    fun update(updated: NotesEntry) {
        synchronized(LOCK) {
            persist(getEntries().map { if (it.id == updated.id) updated else it })
            Reminders.sync(appContext, updated)
        }
    }

    /**
     * Applies [transform] to the stored entry with [id] under the store lock, so the change is made
     * against the latest saved state rather than a possibly stale copy. Returns the saved entry, or
     * null if there is no such entry.
     */
    fun modify(id: Long, transform: (NotesEntry) -> NotesEntry): NotesEntry? {
        synchronized(LOCK) {
            val current = getEntry(id) ?: return null
            val updated = transform(current)
            update(updated)
            return updated
        }
    }

    fun delete(entry: NotesEntry) {
        synchronized(LOCK) {
            persist(getEntries().filterNot { it.id == entry.id })
            Reminders.cancel(appContext, entry.id)
            val path = entry.mediaPath ?: return
            val file = File(path)
            // Only ever delete files we own inside our own media directories.
            val parent = file.parentFile?.absolutePath
            val owned = parent == imagesDir.absolutePath || parent == audioDir.absolutePath
            if (file.exists() && owned) file.delete()
        }
    }

    private fun persist(entries: List<NotesEntry>) {
        val array = JSONArray()
        entries.forEach { entry ->
            val obj = JSONObject()
            obj.put(KEY_ID, entry.id)
            obj.put(KEY_TYPE, entry.type)
            obj.put(KEY_TEXT, entry.text)
            obj.put(KEY_MEDIA_PATH, entry.mediaPath ?: "")
            obj.put(KEY_TIMESTAMP, entry.timestamp)
            obj.put(KEY_DONE, entry.done)
            obj.put(KEY_URGENT, entry.urgent)
            obj.put(KEY_DURATION, entry.durationMs)
            entry.reminder?.let { obj.put(KEY_REMINDER, reminderToJson(it)) }
            array.put(obj)
        }
        prefs.edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    private fun reminderToJson(reminder: NoteReminder) = JSONObject().apply {
        put(KEY_REMINDER_AT, reminder.at)
        put(KEY_REMINDER_REPEAT, reminder.repeat)
        put(KEY_REMINDER_MINUTE, reminder.minuteOfDay)
        put(KEY_REMINDER_DAY, reminder.dayOfWeek)
        put(KEY_REMINDER_APP, reminder.appPackage)
        put(KEY_REMINDER_APP_LABEL, reminder.appLabel)
        put(KEY_REMINDER_SNOOZED, reminder.snoozedUntil)
    }

    private fun reminderFromJson(obj: JSONObject?): NoteReminder? {
        if (obj == null) return null
        val reminder = NoteReminder(
            at = obj.optLong(KEY_REMINDER_AT, 0L),
            repeat = obj.optString(KEY_REMINDER_REPEAT, NoteReminder.REPEAT_NONE),
            minuteOfDay = obj.optInt(KEY_REMINDER_MINUTE, 0),
            dayOfWeek = obj.optInt(KEY_REMINDER_DAY, 0),
            appPackage = obj.optString(KEY_REMINDER_APP, ""),
            appLabel = obj.optString(KEY_REMINDER_APP_LABEL, ""),
            snoozedUntil = obj.optLong(KEY_REMINDER_SNOOZED, 0L),
        )
        return reminder.takeUnless { it.isEmpty }
    }

    /** Avoid two rapid adds colliding on the same millisecond-based id. */
    private fun uniqueTimestamp(): Long {
        var now = System.currentTimeMillis()
        val existing = getEntries().map { it.id }.toSet()
        while (existing.contains(now)) now++
        return now
    }

    private fun guessExtension(uri: Uri): String {
        return when (appContext.contentResolver.getType(uri)) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/heic", "image/heif" -> "heic"
            else -> "jpg"
        }
    }

    companion object {
        /** Guards read-modify-write across every [NotesStore] instance in the process. */
        private val LOCK = Any()

        private const val PREFS_FILENAME = "app.launch0.notes"
        private const val IMAGES_DIR_NAME = "notes_images"
        private const val AUDIO_DIR_NAME = "notes_audio"
        private const val KEY_ENTRIES = "NOTES_ENTRIES"
        private const val KEY_ID = "id"
        private const val KEY_TYPE = "type"
        private const val KEY_TEXT = "text"
        private const val KEY_MEDIA_PATH = "imagePath"
        private const val KEY_TIMESTAMP = "timestamp"
        private const val KEY_DONE = "done"
        private const val KEY_URGENT = "urgent"
        private const val KEY_DURATION = "duration"
        private const val KEY_REMINDER = "reminder"
        private const val KEY_REMINDER_AT = "at"
        private const val KEY_REMINDER_REPEAT = "repeat"
        private const val KEY_REMINDER_MINUTE = "minuteOfDay"
        private const val KEY_REMINDER_DAY = "dayOfWeek"
        private const val KEY_REMINDER_APP = "appPackage"
        private const val KEY_REMINDER_APP_LABEL = "appLabel"
        private const val KEY_REMINDER_SNOOZED = "snoozedUntil"
    }
}
