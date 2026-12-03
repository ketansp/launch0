package app.launch0.ui

import android.Manifest
import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.launch0.MainActivity
import app.launch0.MainViewModel
import app.launch0.NotesSearchActivity
import app.launch0.R
import app.launch0.data.AppModel
import app.launch0.data.Constants
import app.launch0.data.NoteReminder
import app.launch0.data.NotesEntry
import app.launch0.data.NotesStore
import app.launch0.data.Prefs
import app.launch0.databinding.FragmentNotesBinding
import app.launch0.helper.Reminders
import app.launch0.helper.dpToPx
import app.launch0.helper.getAppsList
import app.launch0.helper.getColorFromAttr
import app.launch0.helper.showToast
import app.launch0.listener.OnSwipeTouchListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar
import java.util.Locale

/**
 * The personal "notes" page — a chat-with-yourself screen reached by swiping left on the home
 * screen. It holds quick text notes (which double as to-dos), images and voice memos, either typed
 * here or received via Android's share sheet (see [app.launch0.MainActivity]).
 */
class NotesFragment : androidx.fragment.app.Fragment() {

    private val viewModel: MainViewModel by activityViewModels()
    private lateinit var notesStore: NotesStore
    private lateinit var adapter: NotesAdapter
    private var imageViewerBackCallback: OnBackPressedCallback? = null

    private var editingId: Long? = null

    /**
     * The action/reminder dialog currently showing, if any. The launcher pops back to the home
     * screen whenever it is backgrounded, which destroys this fragment but not dialogs attached to
     * the activity; they are dismissed in [onDestroyView] so none can call back into a detached
     * fragment. The flows open one dialog at a time, so tracking the latest is enough.
     */
    private var activeDialog: Dialog? = null

    // Recording state
    private var recorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var recordStartTime = 0L
    private var recordingTimerJob: Job? = null
    private val isRecording get() = recorder != null

    // Playback state
    private var player: MediaPlayer? = null

    private var _binding: FragmentNotesBinding? = null
    private val binding get() = _binding!!

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            uri?.let { addImage(it) }
        }

    private val requestMicPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startRecording()
            else requireContext().showToast(getString(R.string.notes_mic_permission))
        }

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val ctx = context ?: return@registerForActivityResult
            if (granted) maybeAskForExactAlarms()
            else ctx.showToast(getString(R.string.reminder_notifications_off), Toast.LENGTH_LONG)
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentNotesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        notesStore = NotesStore(requireContext())

        applyWindowInsets()
        initRecyclerView()
        initBackSwipe()
        initInput()
        initImageViewer()
        initObservers()
        loadEntries(scrollToBottom = true)
    }

    override fun onResume() {
        super.onResume()
        // Refresh when a reminder fires, or its notification is snoozed or marked done, while open.
        Reminders.onChanged = { if (_binding != null) loadEntries(scrollToBottom = false) }
        // Reflect anything added via the share sheet while we were away.
        loadEntries(scrollToBottom = true)
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.notesRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.updatePadding(
                top = bars.top,
                bottom = maxOf(bars.bottom, ime.bottom),
            )
            insets
        }
    }

    private fun initRecyclerView() {
        adapter = NotesAdapter(
            onItemLongClick = { onItemLongClick(it) },
            onImageClick = { showFullImage(it) },
            onAudioClick = { togglePlayback(it) },
            onToggleDone = { entry -> modifyEntry(entry.id) { it.copy(done = !entry.done) } },
            onToggleUrgent = { entry -> modifyEntry(entry.id) { it.copy(urgent = !entry.urgent) } },
            onReminderClick = { showReminderOptions(it) },
        )
        binding.recyclerView.layoutManager =
            LinearLayoutManager(requireContext()).apply { stackFromEnd = true }
        binding.recyclerView.adapter = adapter
    }

    /**
     * Notes slides in from the right (swipe-left on home), so swiping back to the right returns
     * home. Swiping further left opens the dedicated notes search page. The same gesture listener is
     * fed the list's touches via an item-touch listener so the swipes also work while the finger is
     * over the (otherwise touch-consuming) RecyclerView.
     */
    private fun initBackSwipe() {
        val swipeListener = object : OnSwipeTouchListener(requireContext()) {
            override fun onSwipeRight() {
                super.onSwipeRight()
                goHome()
            }

            override fun onSwipeLeft() {
                super.onSwipeLeft()
                openSearch()
            }
        }
        binding.notesRoot.setOnTouchListener(swipeListener)
        binding.recyclerView.addOnItemTouchListener(object : RecyclerView.OnItemTouchListener {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                swipeListener.onTouch(rv, e)
                return false
            }

            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {}
            override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
        })
    }

    private fun goHome() {
        if (_binding == null) return
        try {
            findNavController().popBackStack()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @Suppress("DEPRECATION")
    private fun openSearch() {
        if (_binding == null) return
        try {
            // Keep the launcher from snapping back to home while the search activity is in front.
            (activity as? MainActivity)?.setAwaitingActivityResult()
            startActivity(Intent(requireContext(), NotesSearchActivity::class.java))
            // Slide in from the right, matching the home → notes transition.
            requireActivity().overridePendingTransition(R.anim.slide_in_right, R.anim.slide_out_left)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun initImageViewer() {
        binding.notesImageViewer.setOnClickListener { hideFullImage() }
        // Let the back gesture/button close the viewer before leaving the screen.
        imageViewerBackCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = hideFullImage()
        }.also {
            requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, it)
        }
    }

    private fun showFullImage(entry: NotesEntry) {
        val path = entry.mediaPath ?: return
        binding.notesImageViewer.visibility = View.VISIBLE
        imageViewerBackCallback?.isEnabled = true
        viewLifecycleOwner.lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                decodeSampledBitmap(path, FULL_IMAGE_DIMEN, FULL_IMAGE_DIMEN)
            }
            if (_binding == null) return@launch
            if (bitmap != null) {
                binding.notesFullImage.setImageBitmap(bitmap)
            } else {
                hideFullImage()
                requireContext().showToast(getString(R.string.couldnt_add_image))
            }
        }
    }

    private fun hideFullImage() {
        if (_binding == null) return
        binding.notesImageViewer.visibility = View.GONE
        binding.notesFullImage.setImageDrawable(null)
        imageViewerBackCallback?.isEnabled = false
    }

    private fun initInput() {
        binding.notesBack.setOnClickListener { goHome() }
        binding.notesSearch.setOnClickListener { openSearch() }
        binding.notesSend.setOnClickListener { onSend() }
        binding.notesRecord.setOnClickListener { onRecordTapped() }
        binding.notesBannerClear.setOnClickListener { clearBanner() }
        binding.notesAttach.setOnClickListener {
            // Tell the launcher we're leaving for a result, so it doesn't snap back to the home
            // screen (which would destroy this fragment and drop the picked image).
            (activity as? MainActivity)?.setAwaitingActivityResult()
            pickImage.launch("image/*")
        }
    }

    private fun initObservers() {
        viewModel.notesUpdated.observe(viewLifecycleOwner) {
            loadEntries(scrollToBottom = true)
        }
    }

    // region Send / edit

    private fun onSend() {
        val text = binding.notesInput.text?.toString().orEmpty().trim()
        if (text.isEmpty()) return
        val editId = editingId
        binding.notesInput.setText("")
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                if (editId != null) {
                    notesStore.getEntries().firstOrNull { it.id == editId }
                        ?.let { notesStore.update(it.copy(text = text)) }
                } else {
                    notesStore.addText(text)
                }
            }
            editingId = null
            updateBanner()
            loadEntries(scrollToBottom = true)
        }
    }

    private fun startEditing(entry: NotesEntry) {
        editingId = entry.id
        binding.notesInput.setText(entry.text)
        binding.notesInput.setSelection(entry.text.length)
        binding.notesInput.requestFocus()
        updateBanner()
    }

    /**
     * Applies [transform] to the latest stored copy of the entry, so a toggle never overwrites a
     * change made meanwhile by a reminder (a one-off reminder clears itself once it has fired).
     */
    private fun modifyEntry(id: Long, transform: (NotesEntry) -> NotesEntry) {
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { notesStore.modify(id, transform) }
            loadEntries(scrollToBottom = false)
        }
    }

    // endregion

    // region Editing banner

    private fun clearBanner() {
        editingId = null
        binding.notesInput.setText("")
        updateBanner()
    }

    private fun updateBanner() {
        if (_binding == null) return
        val editing = editingId != null
        binding.notesBanner.isVisible = editing
        if (editing) binding.notesBannerText.text = getString(R.string.notes_editing)
        binding.notesSend.setImageResource(
            if (editing) R.drawable.ic_lucide_check else R.drawable.ic_lucide_send
        )
        binding.notesSend.contentDescription =
            getString(if (editing) R.string.notes_save else R.string.notes_send)
    }

    // endregion

    private fun addImage(uri: android.net.Uri) {
        viewLifecycleOwner.lifecycleScope.launch {
            val entry = withContext(Dispatchers.IO) { notesStore.addImageFromUri(uri) }
            if (entry == null) {
                requireContext().showToast(getString(R.string.couldnt_add_image))
            } else {
                loadEntries(scrollToBottom = true)
            }
        }
    }

    private fun loadEntries(scrollToBottom: Boolean) {
        viewLifecycleOwner.lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) { notesStore.getEntries() }
            if (_binding == null) return@launch
            binding.notesCount.text =
                resources.getQuantityString(R.plurals.notes_entry_count, all.size, all.size)
            val rows = buildNotesRows(requireContext(), all)
            binding.notesEmpty.isVisible = all.isEmpty()
            binding.notesEmpty.text = getString(R.string.notes_empty_hint)
            adapter.submitList(rows) {
                if (scrollToBottom && rows.isNotEmpty())
                    binding.recyclerView.scrollToPosition(rows.size - 1)
            }
        }
    }

    // region Long-press actions

    /** Copy/share/edit for text, then reminder and delete for every kind of entry. */
    private fun onItemLongClick(entry: NotesEntry) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (entry.isText) {
            actions += getString(R.string.notes_copy) to { copyText(entry.text) }
            actions += getString(R.string.notes_share) to { shareText(entry.text) }
            actions += getString(R.string.notes_edit) to { startEditing(entry) }
        }
        val reminderLabel = if (entry.reminder != null) R.string.reminder_change else R.string.reminder_set
        actions += getString(reminderLabel) to { showReminderOptions(entry) }
        actions += getString(R.string.notes_delete) to { confirmDelete(entry) }
        showActions(null, actions)
    }

    private fun showActions(title: String?, actions: List<Pair<String, () -> Unit>>) {
        val ctx = context ?: return
        track(
            AlertDialog.Builder(ctx)
                .setTitle(title)
                .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
                .create()
        )
    }

    /** Shows [dialog] and remembers it so [onDestroyView] can dismiss it. */
    private fun track(dialog: Dialog) {
        activeDialog = dialog
        dialog.show()
    }

    private fun copyText(text: String) {
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("note", text))
        requireContext().showToast(getString(R.string.notes_copied))
    }

    private fun shareText(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        (activity as? MainActivity)?.setAwaitingActivityResult()
        startActivity(Intent.createChooser(intent, getString(R.string.notes_share)))
    }

    // endregion

    // region Reminders

    private fun showReminderOptions(entry: NotesEntry) {
        val ctx = context ?: return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        Constants.Reminder.IN_MINUTES_OPTIONS.forEach { minutes ->
            val label = if (minutes % 60 == 0)
                resources.getQuantityString(R.plurals.reminder_in_hours, minutes / 60, minutes / 60)
            else
                resources.getQuantityString(R.plurals.reminder_in_minutes, minutes, minutes)
            actions += label to {
                setReminder(entry, NoteReminder.once(System.currentTimeMillis() + minutes * 60_000L))
            }
        }
        actions += getString(R.string.reminder_pick_time) to { pickDateTime(entry) }
        actions += getString(R.string.reminder_repeat) to { pickRepeat(entry) }
        actions += getString(R.string.reminder_on_app_open) to { pickReminderApp(entry) }
        if (entry.reminder != null)
            actions += getString(R.string.reminder_remove) to { setReminder(entry, null) }
        // The title shows the reminder that's already set, if any.
        showActions(entry.reminder?.let { Reminders.describe(ctx, it) }, actions)
    }

    private fun pickDateTime(entry: NotesEntry) {
        val ctx = context ?: return
        val today = Calendar.getInstance()
        val dialog = DatePickerDialog(ctx, { _, year, month, day ->
            pickTime { hour, minute ->
                val at = Calendar.getInstance().apply {
                    set(year, month, day, hour, minute, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                if (at <= System.currentTimeMillis())
                    context?.showToast(getString(R.string.reminder_time_passed))
                else
                    setReminder(entry, NoteReminder.once(at))
            }
        }, today.get(Calendar.YEAR), today.get(Calendar.MONTH), today.get(Calendar.DAY_OF_MONTH))
        dialog.datePicker.minDate = today.timeInMillis - 1000
        track(dialog)
    }

    /** A time picker that opens on the next whole hour, honouring the 12/24-hour setting. */
    private fun pickTime(onPicked: (hour: Int, minute: Int) -> Unit) {
        val ctx = context ?: return
        val nextHour = Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, 1) }
        track(
            TimePickerDialog(
                ctx,
                { _, hour, minute -> onPicked(hour, minute) },
                nextHour.get(Calendar.HOUR_OF_DAY),
                0,
                DateFormat.is24HourFormat(ctx),
            )
        )
    }

    private fun pickRepeat(entry: NotesEntry) {
        showActions(
            getString(R.string.reminder_repeat_title),
            listOf(
                getString(R.string.reminder_repeat_daily) to { pickRepeatTime(entry, NoteReminder.REPEAT_DAILY, 0) },
                getString(R.string.reminder_repeat_weekdays) to { pickRepeatTime(entry, NoteReminder.REPEAT_WEEKDAYS, 0) },
                getString(R.string.reminder_repeat_weekly) to { pickRepeatDay(entry) },
            )
        )
    }

    private fun pickRepeatDay(entry: NotesEntry) {
        // List the week from the locale's first day (Monday in most places, Sunday in some).
        val firstDay = Calendar.getInstance().firstDayOfWeek
        val days = (0 until 7).map { (firstDay - 1 + it) % 7 + 1 }
        showActions(
            getString(R.string.reminder_pick_day),
            days.map { day -> Reminders.dayName(day) to { pickRepeatTime(entry, NoteReminder.REPEAT_WEEKLY, day) } }
        )
    }

    private fun pickRepeatTime(entry: NotesEntry, repeat: String, dayOfWeek: Int) {
        pickTime { hour, minute ->
            setReminder(entry, NoteReminder.repeating(repeat, hour * 60 + minute, dayOfWeek))
        }
    }

    /** One app in the "when I open…" picker; [toString] is what the list shows and filters on. */
    private class AppChoice(val label: String, val packageName: String) {
        override fun toString() = label
    }

    private fun pickReminderApp(entry: NotesEntry) {
        if (_binding == null) return
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = context ?: return@launch
            // Visible apps only: hidden apps stay out of sight here too. One row per app, even
            // when it is installed in both the personal and work profile.
            val apps = getAppsList(ctx, Prefs(ctx), includeRegularApps = true, includeHiddenApps = false)
                .filterIsInstance<AppModel.App>()
                .filter { it.appPackage != ctx.packageName }
                .distinctBy { it.appPackage }
                .map { AppChoice(it.appLabel, it.appPackage) }
            if (_binding == null) return@launch
            showAppPicker(entry, apps)
        }
    }

    private fun showAppPicker(entry: NotesEntry, apps: List<AppChoice>) {
        val ctx = requireContext()
        val listAdapter = ArrayAdapter(ctx, android.R.layout.simple_list_item_1, apps.toMutableList())
        val search = EditText(ctx).apply {
            hint = getString(R.string.reminder_search_apps)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER
        }
        val list = ListView(ctx).apply { adapter = listAdapter }
        val padding = 20.dpToPx()
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
            addView(search, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 360.dpToPx()))
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.reminder_pick_app)
            .setView(content)
            .setNegativeButton(R.string.cancel, null)
            .create()
        search.doAfterTextChanged { listAdapter.filter.filter(it) }
        list.setOnItemClickListener { _, _, position, _ ->
            listAdapter.getItem(position)?.let { setReminder(entry, NoteReminder.onAppOpen(it.packageName, it.label)) }
            dialog.dismiss()
        }
        track(dialog)
    }

    /** Saves (or with null, removes) [entry]'s reminder, then asks for what a timed one needs. */
    private fun setReminder(entry: NotesEntry, reminder: NoteReminder?) {
        if (_binding == null) return
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                notesStore.modify(entry.id) {
                    // A done to-do's reminder never fires, so setting one reopens the to-do.
                    if (reminder != null) it.copy(reminder = reminder, done = false)
                    else it.copy(reminder = null)
                }
            }
            if (_binding == null) return@launch
            loadEntries(scrollToBottom = false)
            val ctx = requireContext()
            if (reminder == null) {
                ctx.showToast(getString(R.string.reminder_removed))
                return@launch
            }
            ctx.showToast(getString(R.string.reminder_saved, Reminders.describe(ctx, reminder)))
            // App-open reminders show inside the launcher and need no permission.
            if (!reminder.isAppTrigger) ensureReminderPermissions()
        }
    }

    /** Timed reminders need the notifications permission (Android 13+) to be able to alert. */
    private fun ensureReminderPermissions() {
        val ctx = context ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        if (!Reminders.canPostNotifications(ctx)) {
            ctx.showToast(getString(R.string.reminder_notifications_off), Toast.LENGTH_LONG)
            return
        }
        maybeAskForExactAlarms()
    }

    /**
     * Explains, once, that reminders can arrive a few minutes late unless the user turns on
     * "Alarms & reminders" for Launch0 (off by default on Android 14+), and offers that screen.
     */
    private fun maybeAskForExactAlarms() {
        val ctx = context ?: return
        if (Reminders.canScheduleExact(ctx)) return
        val prefs = Prefs(ctx)
        if (prefs.exactAlarmPromptShown) return
        prefs.exactAlarmPromptShown = true
        track(
            AlertDialog.Builder(ctx)
                .setTitle(R.string.reminder_exact_title)
                .setMessage(R.string.reminder_exact_message)
                .setPositiveButton(R.string.reminder_exact_allow) { _, _ -> openExactAlarmSettings() }
                .setNegativeButton(R.string.reminder_not_now, null)
                .create()
        )
    }

    private fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            // Keep the notes screen in place while the user is in system settings.
            (activity as? MainActivity)?.setAwaitingActivityResult()
            startActivity(
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                    .setData("package:${requireContext().packageName}".toUri())
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // endregion

    // region Voice recording

    private fun onRecordTapped() {
        if (isRecording) {
            stopRecording(save = true)
        } else if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startRecording()
        } else {
            requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startRecording() {
        if (isRecording) return
        val file = notesStore.newAudioFile()
        val newRecorder = createRecorder()
        try {
            newRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            newRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            newRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            newRecorder.setAudioEncodingBitRate(128000)
            newRecorder.setAudioSamplingRate(44100)
            newRecorder.setOutputFile(file.absolutePath)
            newRecorder.prepare()
            newRecorder.start()
        } catch (e: Exception) {
            e.printStackTrace()
            runCatching { newRecorder.release() }
            if (file.exists()) file.delete()
            requireContext().showToast(getString(R.string.notes_recording_failed))
            return
        }
        recorder = newRecorder
        recordingFile = file
        recordStartTime = SystemClock.elapsedRealtime()
        updateRecordingUi(recording = true)
        startRecordingTimer()
    }

    private fun stopRecording(save: Boolean) {
        val activeRecorder = recorder ?: return
        val file = recordingFile
        val duration = SystemClock.elapsedRealtime() - recordStartTime
        recorder = null
        recordingFile = null
        recordingTimerJob?.cancel()
        recordingTimerJob = null

        var stopped = false
        try {
            activeRecorder.stop()
            stopped = true
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            runCatching { activeRecorder.release() }
        }
        if (_binding != null) updateRecordingUi(recording = false)

        // A too-short or failed capture isn't worth keeping.
        val keep = save && stopped && file != null && duration >= MIN_RECORDING_MS && file.exists()
        if (keep) {
            viewLifecycleOwner.lifecycleScope.launch {
                val entry = withContext(Dispatchers.IO) { notesStore.addAudio(file!!, duration) }
                if (entry == null) {
                    requireContext().showToast(getString(R.string.notes_recording_failed))
                } else {
                    loadEntries(scrollToBottom = true)
                }
            }
        } else if (file?.exists() == true) {
            file.delete()
            if (save && _binding != null) requireContext().showToast(getString(R.string.notes_recording_failed))
        }
    }

    @Suppress("DEPRECATION")
    private fun createRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(requireContext())
        else MediaRecorder()

    private fun startRecordingTimer() {
        recordingTimerJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isRecording) {
                val elapsed = SystemClock.elapsedRealtime() - recordStartTime
                if (_binding != null) {
                    val seconds = (elapsed / 1000)
                    binding.notesRecording.text = getString(
                        R.string.notes_recording
                    ) + "  " + String.format(Locale.getDefault(), "%d:%02d", seconds / 60, seconds % 60)
                }
                delay(250)
            }
        }
    }

    private fun updateRecordingUi(recording: Boolean) {
        binding.notesRecording.isVisible = recording
        binding.notesInput.isVisible = !recording
        binding.notesAttach.isVisible = !recording
        binding.notesSearch.isVisible = !recording
        binding.notesSend.isVisible = !recording
        binding.notesRecord.setImageResource(
            if (recording) R.drawable.ic_lucide_square else R.drawable.ic_lucide_mic
        )
        // Red while recording; otherwise the theme's primary colour.
        binding.notesRecord.setColorFilter(
            if (recording) ContextCompat.getColor(requireContext(), R.color.notesUrgent)
            else requireContext().getColorFromAttr(R.attr.primaryColor)
        )
    }

    // endregion

    // region Voice playback

    private fun togglePlayback(entry: NotesEntry) {
        val path = entry.mediaPath ?: return
        val activePlayer = player
        // Tapping the note that's already loaded pauses or resumes it rather than restarting.
        if (activePlayer != null && currentPlayingId == entry.id) {
            try {
                if (activePlayer.isPlaying) {
                    activePlayer.pause()
                    adapter.setPlaybackState(entry.id, paused = true)
                } else {
                    activePlayer.start()
                    adapter.setPlaybackState(entry.id, paused = false)
                }
            } catch (e: IllegalStateException) {
                e.printStackTrace()
                stopPlayback()
            }
            return
        }
        stopPlayback()
        val newPlayer = MediaPlayer()
        try {
            newPlayer.setDataSource(path)
            newPlayer.setOnCompletionListener { stopPlayback() }
            newPlayer.prepare()
            newPlayer.start()
        } catch (e: Exception) {
            e.printStackTrace()
            runCatching { newPlayer.release() }
            requireContext().showToast(getString(R.string.notes_recording_failed))
            return
        }
        player = newPlayer
        currentPlayingId = entry.id
        adapter.setPlaybackState(entry.id, paused = false)
    }

    private fun stopPlayback() {
        player?.let { runCatching { it.release() } }
        player = null
        currentPlayingId = null
        if (_binding != null) adapter.setPlaybackState(null, paused = false)
    }

    private var currentPlayingId: Long? = null

    // endregion

    private fun confirmDelete(entry: NotesEntry) {
        AlertDialog.Builder(requireContext())
            .setMessage(R.string.notes_delete_confirm)
            .setPositiveButton(R.string.notes_delete) { _, _ ->
                if (currentPlayingId == entry.id) stopPlayback()
                if (editingId == entry.id) {
                    editingId = null
                    binding.notesInput.setText("")
                    updateBanner()
                }
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) { notesStore.delete(entry) }
                    loadEntries(scrollToBottom = false)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onPause() {
        super.onPause()
        Reminders.onChanged = null
        if (isRecording) stopRecording(save = true)
        stopPlayback()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        if (isRecording) stopRecording(save = false)
        stopPlayback()
        activeDialog?.dismiss()
        activeDialog = null
        imageViewerBackCallback = null
        _binding = null
    }

    companion object {
        private const val FULL_IMAGE_DIMEN = 2048
        private const val MIN_RECORDING_MS = 500L
    }
}
