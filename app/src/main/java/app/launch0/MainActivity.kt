package app.launch0

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.IntentCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavController
import androidx.navigation.findNavController
import app.launch0.data.Constants
import app.launch0.data.NotesStore
import app.launch0.data.Prefs
import app.launch0.databinding.ActivityMainBinding
import app.launch0.helper.Reminders
import app.launch0.helper.getColorFromAttr
import app.launch0.helper.hasBeenHours
import app.launch0.helper.hasBeenMinutes
import app.launch0.helper.isDarkThemeOn
import app.launch0.helper.isDefaultLauncher
import app.launch0.helper.isEinkDisplay
import app.launch0.helper.isTablet
import app.launch0.helper.resetLauncherViaFakeActivity
import app.launch0.helper.setPlainWallpaper
import app.launch0.helper.showLauncherSelector
import app.launch0.helper.showToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val EXTRA_SHARE_HANDLED = "app.launch0.SHARE_HANDLED"
private const val EXTRA_REMINDER_HANDLED = "app.launch0.REMINDER_HANDLED"

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var navController: NavController
    private lateinit var viewModel: MainViewModel
    private lateinit var binding: ActivityMainBinding
    private var timerJob: Job? = null
    private var appReminderDialog: AlertDialog? = null

    /**
     * Set when we intentionally launch another activity (e.g. the image picker for notes) and expect
     * to come back to the same screen. While true, the launcher's usual "snap back to the home
     * screen when backgrounded" behavior is suppressed so the current fragment — and its pending
     * activity result — survive the trip. Reset on the next [onStart].
     */
    private var awaitingActivityResult = false

//    override fun onBackPressed() {
//        if (navController.currentDestination?.id != R.id.mainFragment)
//            super.onBackPressed()
//    }

    override fun attachBaseContext(context: Context) {
        val newConfig = Configuration(context.resources.configuration)
        newConfig.fontScale = Prefs(context).textSizeScale
        applyOverrideConfiguration(newConfig)
        super.attachBaseContext(context)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = Prefs(this)
        if (isEinkDisplay()) prefs.appTheme = AppCompatDelegate.MODE_NIGHT_NO
        AppCompatDelegate.setDefaultNightMode(prefs.appTheme)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        navController = this.findNavController(R.id.nav_host_fragment)
        viewModel = ViewModelProvider(this)[MainViewModel::class.java]

        val onBackPressedCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (navController.currentDestination?.id != R.id.mainFragment) {
                    // then we might want to finish the activity or disable this callback.
                    if (navController.popBackStack()) {
                        // Successfully popped back
                    } else {
                        // if you want other system/activity level handling
                    }
                } else {
                    binding.messageLayout.visibility = View.GONE
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, onBackPressedCallback)

        if (prefs.firstOpen) {
            viewModel.firstOpen(true)
            prefs.firstOpen = false
            prefs.firstOpenTime = System.currentTimeMillis()
            viewModel.setDefaultClockApp()
            viewModel.setDefaultHomeApps()
            viewModel.resetLauncherLiveData.call()
        }

        initClickListeners()
        initObservers(viewModel)
        viewModel.getAppList()
        setupOrientation()

        window.addFlags(FLAG_LAYOUT_NO_LIMITS)

        handleShareIntent(intent)
        handleReminderIntent(intent)

        // Alarms are lost on reboot, force-stop and when "Alarms & reminders" is revoked; re-arm
        // reminders whenever the launcher starts so none are silently dropped.
        lifecycleScope.launch(Dispatchers.IO) { Reminders.rescheduleAll(applicationContext) }
    }

    override fun onStart() {
        super.onStart()
        // Returning from an activity we launched ourselves (e.g. the notes image picker): keep the
        // current screen and skip the periodic restart/theme check so we land back where we left.
        if (awaitingActivityResult) {
            awaitingActivityResult = false
            return
        }
        restartLauncherOrCheckTheme()
    }

    override fun onStop() {
        appReminderDialog?.dismiss()
        if (!awaitingActivityResult) backToHomeScreen()
        super.onStop()
    }

    override fun onUserLeaveHint() {
        if (!awaitingActivityResult) backToHomeScreen()
        super.onUserLeaveHint()
    }

    /**
     * Called by fragments right before launching an activity whose result they need (e.g. the notes
     * image picker), so backgrounding doesn't snap the user back to the home screen and discard the
     * pending result.
     */
    fun setAwaitingActivityResult() {
        awaitingActivityResult = true
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isShareIntent(intent))
            handleShareIntent(intent)
        else if (!handleReminderIntent(intent))
            backToHomeScreen()
    }

    /** Opens Notes when a reminder notification is tapped. Returns true if [intent] was one. */
    private fun handleReminderIntent(intent: Intent?): Boolean {
        if (intent?.action != Reminders.ACTION_OPEN_NOTES) return false
        // Don't reopen Notes when the activity is recreated with the same intent.
        if (intent.getBooleanExtra(EXTRA_REMINDER_HANDLED, false)) return true
        intent.putExtra(EXTRA_REMINDER_HANDLED, true)
        openNotesScreen()
        return true
    }

    private fun isShareIntent(intent: Intent?): Boolean =
        intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE

    /**
     * Captures content shared into Launch0 via Android's share sheet and drops it onto the personal
     * notes page. Supports plain text and one or more images. Runs the copy/persist work off the main
     * thread, then surfaces the notes page so the user sees what landed.
     */
    private fun handleShareIntent(intent: Intent?) {
        if (!isShareIntent(intent) || intent == null) return
        if (intent.getBooleanExtra(EXTRA_SHARE_HANDLED, false)) return
        intent.putExtra(EXTRA_SHARE_HANDLED, true)

        val type = intent.type.orEmpty()
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        val imageUris = collectImageUris(intent)

        lifecycleScope.launch {
            val added = withContext(Dispatchers.IO) {
                val store = NotesStore(this@MainActivity)
                var count = 0
                imageUris.forEach { uri ->
                    if (store.addImageFromUri(uri) != null) count++
                }
                if (!text.isNullOrBlank() && !type.startsWith("image/")) {
                    if (store.addText(text) != null) count++
                }
                count
            }
            if (added > 0) {
                viewModel.notesUpdated.call()
                openNotesScreen()
            } else {
                showToast(getString(R.string.couldnt_add_image))
            }
        }
    }

    private fun collectImageUris(intent: Intent): List<Uri> {
        val type = intent.type.orEmpty()
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                if (type.startsWith("image/"))
                    listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
                else emptyList()
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                if (type.startsWith("image/"))
                    IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                        ?.filterNotNull() ?: emptyList()
                else emptyList()
            }

            else -> emptyList()
        }
    }

    private fun openNotesScreen() {
        try {
            if (navController.currentDestination?.id == R.id.notesFragment) return
            if (navController.currentDestination?.id != R.id.mainFragment)
                navController.popBackStack(R.id.mainFragment, false)
            navController.navigate(R.id.notesFragment)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AppCompatDelegate.setDefaultNightMode(prefs.appTheme)
        if (prefs.hourlyWallpaper && AppCompatDelegate.getDefaultNightMode() == AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM) {
            setPlainWallpaper()
            viewModel.setWallpaperWorker()
            recreate()
        }
    }

    private fun initClickListeners() {
        binding.ivClose.setOnClickListener {
            binding.messageLayout.visibility = View.GONE
        }
    }

    private fun initObservers(viewModel: MainViewModel) {
        viewModel.launcherResetFailed.observe(this) {
            openLauncherChooser(it)
        }
        viewModel.resetLauncherLiveData.observe(this) {
            if (isDefaultLauncher() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q)
                resetLauncherViaFakeActivity()
            else
                showLauncherSelector(Constants.REQUEST_CODE_LAUNCHER_SELECTOR)
        }
        viewModel.checkForMessages.observe(this) {
            checkForMessages()
        }
        viewModel.appReminder.observe(this) {
            showAppReminder(it)
        }
        viewModel.showDialog.observe(this) {
            when (it) {
                Constants.Dialog.DIGITAL_WELLBEING -> {
                    showMessageDialog(R.string.screen_time, R.string.app_usage_message, R.string.permission) {
                        startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    }
                }

            }
        }
    }

    /**
     * "Before you open X": shows the notes waiting for this app. Opening the app uses those
     * reminders up; cancelling keeps them (and doesn't open the app).
     */
    private fun showAppReminder(prompt: AppReminderPrompt) {
        appReminderDialog?.dismiss()
        val label = prompt.app.appLabel
        val summaries = prompt.entries.map { Reminders.entrySummary(this, it) }
        val message = if (summaries.size == 1) summaries.first()
        else summaries.joinToString("\n\n") { "• $it" }
        appReminderDialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.reminder_before_opening, label))
            .setMessage(message)
            .setPositiveButton(getString(R.string.reminder_open_app, label)) { _, _ ->
                val ids = prompt.entries.map { it.id }
                lifecycleScope.launch(Dispatchers.IO) {
                    Reminders.consumeAppReminders(applicationContext, ids)
                }
                viewModel.selectedApp(prompt.app, prompt.flag, skipReminders = true)
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { appReminderDialog = null }
            .show()
    }

    private fun showMessageDialog(title: Int, message: Int, action: Int, clickListener: () -> Unit) {
        binding.tvTitle.text = getString(title)
        binding.tvMessage.text = getString(message)
        binding.tvAction.text = getString(action)
        binding.tvAction.setOnClickListener {
            clickListener()
            binding.messageLayout.visibility = View.GONE
        }
        binding.messageLayout.visibility = View.VISIBLE
    }

    private fun checkForMessages() {
        if (prefs.firstOpenTime == 0L)
            prefs.firstOpenTime = System.currentTimeMillis()

        when (prefs.userState) {
            Constants.UserState.START -> {
                if (prefs.firstOpenTime.hasBeenMinutes(10))
                    prefs.userState = Constants.UserState.DONE
            }

            Constants.UserState.WALLPAPER,
            Constants.UserState.REVIEW,
            Constants.UserState.RATE -> {
                prefs.userState = Constants.UserState.DONE
            }
        }
    }

    @SuppressLint("SourceLockedOrientationActivity")
    private fun setupOrientation() {
        if (isTablet(this) || Build.VERSION.SDK_INT == Build.VERSION_CODES.O)
            return
        // In Android 8.0, windowIsTranslucent cannot be used with screenOrientation=portrait
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    private fun backToHomeScreen() {
        binding.messageLayout.visibility = View.GONE
        if (navController.currentDestination?.id != R.id.mainFragment)
            navController.popBackStack(R.id.mainFragment, false)
    }

    private fun setPlainWallpaper() {
        if (this.isDarkThemeOn())
            setPlainWallpaper(this, android.R.color.black)
        else setPlainWallpaper(this, android.R.color.white)
    }

    private fun openLauncherChooser(resetFailed: Boolean) {
        if (resetFailed) {
            val intent = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
            startActivity(intent)
        }
    }

    private fun restartLauncherOrCheckTheme(forceRestart: Boolean = false) {
        if (forceRestart || prefs.launcherRestartTimestamp.hasBeenHours(4)) {
            prefs.launcherRestartTimestamp = System.currentTimeMillis()
            cacheDir.deleteRecursively()
            recreate()
        } else
            checkTheme()
    }

    private fun checkTheme() {
        timerJob?.cancel()
        timerJob = lifecycleScope.launch {
            delay(200)
            if ((prefs.appTheme == AppCompatDelegate.MODE_NIGHT_YES && getColorFromAttr(R.attr.primaryColor) != getColor(R.color.white))
                || (prefs.appTheme == AppCompatDelegate.MODE_NIGHT_NO && getColorFromAttr(R.attr.primaryColor) != getColor(R.color.black))
            )
                restartLauncherOrCheckTheme(true)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            Constants.REQUEST_CODE_ENABLE_ADMIN -> {
                if (resultCode == Activity.RESULT_OK)
                    prefs.lockModeOn = true
            }

            Constants.REQUEST_CODE_LAUNCHER_SELECTOR -> {
                if (resultCode == Activity.RESULT_OK)
                    resetLauncherViaFakeActivity()
            }
        }
    }
}