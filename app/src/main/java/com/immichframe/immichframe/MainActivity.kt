package com.immichframe.immichframe

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.WebView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.WindowCompat
import androidx.preference.PreferenceManager
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import java.util.Calendar
import kotlinx.coroutines.*
import androidx.lifecycle.lifecycleScope
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.compose.ui.platform.ComposeView
import com.immichframe.immichframe.frame.FrameController
import com.immichframe.immichframe.frame.FrameScreen
import com.immichframe.immichframe.frame.LocalFrameConfig
import com.immichframe.immichframe.frame.TapZone

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var frameView: ComposeView
    private lateinit var dimOverlay: View
    private lateinit var swipeRefreshLayout: View
    private lateinit var rcpServer: RpcHttpServer
    private var useWebView = true
    private var frameController: FrameController? = null
    private var webRecovery: WebViewRecovery? = null
    private lateinit var networkMonitor: NetworkMonitor
    private lateinit var noConnectionPrompt: View
    private val showNoConnectionPrompt = Runnable { noConnectionPrompt.visibility = View.VISIBLE }
    private var rpcStartAttempts = 0
    private val activeCheckRunnable = object : Runnable {
        override fun run() {
            checkActiveTime()
            handler.postDelayed(this, 30000)
        }
    }
    private val handler = Handler(Looper.getMainLooper())
    private var isFrameInactive: Boolean? = null
    private var isManualOverride = false
    /** Woken by RPC /on during off hours: stays on until /off or the schedule next changes. */
    private var isRemoteOverride = false
    private var lastScheduleActive: Boolean? = null
    private var isInForeground = false
    /** The frame's settings screen is open (or Android settings opened from it). */
    private var isSettingsOpen = false
    private val endPeekRunnable = Runnable { endPeek() }
    /** Put to sleep with the power button: stays asleep until the next press. */
    private var isUserSleep = false
    private var lastLedState: Boolean? = null
    /**
     * On these frames a short press of the power button doesn't sleep the device: the vendor's
     * firmware only toggles the back LED. Watch for that toggle (one we didn't make) and treat
     * it as "turn the frame off", so the button does what people expect.
     */
    private val powerButtonWatcher = object : Runnable {
        override fun run() {
            val power = getSystemService(POWER_SERVICE) as PowerManager
            if (power.isInteractive) {
                val state = BackLed.read()
                if (state != null) {
                    val previous = lastLedState
                    lastLedState = state
                    if (previous != null && previous != state && !BackLed.wroteRecently()) {
                        onPowerButtonPressed()
                    }
                }
            } else {
                lastLedState = null
            }
            handler.postDelayed(this, 400)
        }
    }
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> onScreenTurnedOn()
                Intent.ACTION_SCREEN_OFF -> onScreenTurnedOff()
            }
        }
    }

    private val settingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            isSettingsOpen = false
            // Opening settings stops the frame, so restart it however settings were left: the
            // Back button too, which used to leave the screen black until someone noticed.
            loadSettings()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        //force dark mode
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.main_view)
        hideSystemUI()

        // Clean up settings of the removed Screen Dimming feature (replaced by Active Times)
        PreferenceManager.getDefaultSharedPreferences(applicationContext).edit()
            .remove("screenDim")
            .remove("dim_time_range")
            .remove("dimStartHour")
            .remove("dimStartMinute")
            .remove("dimEndHour")
            .remove("dimEndMinute")
            .apply()

        webView = findViewById(R.id.webView)
        webView.setBackgroundColor(Color.BLACK)
        webView.webViewClient = WebViewRecovery.guardClient(::recreateWebView)
        webView.loadUrl("about:blank")
        frameView = findViewById(R.id.frameView)
        dimOverlay = findViewById(R.id.dimOverlay)
        swipeRefreshLayout = findViewById(R.id.swipeRefreshLayout)

        val swipeRefreshLayout = findViewById<SwipeRefreshLayout>(R.id.swipeRefreshLayout)
        swipeRefreshLayout.setOnRefreshListener {
            swipeRefreshLayout.isRefreshing = false
            settingsAction()
        }

        noConnectionPrompt = findViewById(R.id.noConnectionPrompt)
        findViewById<View>(R.id.btnWifiSettings).setOnClickListener {
            Helpers.openSystemSettings(this, Settings.ACTION_WIFI_SETTINGS)
        }
        networkMonitor = NetworkMonitor(this) { connected -> onNetworkChanged(connected) }
        networkMonitor.start()
        // No callback fires when there's no network at all, so arm the prompt up front
        onNetworkChanged(false)

        rcpServer = RpcHttpServer(
            onFrameActiveCommand = { active -> runOnUiThread { remoteSetActive(active) } },
            onNextCommand = { runOnUiThread { nextAction() } },
            onPreviousCommand = { runOnUiThread { previousAction() } },
            onPauseCommand = { runOnUiThread { pauseAction() } },
            onSettingsCommand = { runOnUiThread { settingsAction() } },
            onBrightnessCommand = { brightness -> runOnUiThread { screenBrightnessAction(brightness) } },
        )
        startRpcServer()
        startUpdateChecks()
        if (BackLed.isAvailable) handler.post(powerButtonWatcher)

        registerReceiver(
            screenStateReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
        )

        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        val savedUrl = prefs.getString("webview_url", "") ?: ""

        if (savedUrl.isBlank()) {
            val intent = Intent(this@MainActivity, SettingsActivity::class.java)
            settingsLauncher.launch(intent)
        } else {
            loadSettings()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun loadSettings() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        // Apply the LED choice right away (e.g. just changed in settings), not at the next wake
        if (isFrameInactive == false || isManualOverride) BackLed.applyForActiveFrame(this)
        var savedUrl = prefs.getString("webview_url", "") ?: ""
        useWebView = prefs.getBoolean("useWebView", true)
        val authSecret = prefs.getString("authSecret", "") ?: ""
        val settingsLock = prefs.getBoolean("settingsLock", false)
        val activeTimes = prefs.getBoolean("activeTimes", false)

        // Guard: Exit immediately if the URL hasn't been set yet
        if (savedUrl.isBlank()) {
            return
        }

        webView.visibility = if (useWebView) View.VISIBLE else View.GONE
        frameView.visibility = if (useWebView) View.GONE else View.VISIBLE
        swipeRefreshLayout.isEnabled = !settingsLock
        stopNativeFrame()

        if (activeTimes) {
            handler.removeCallbacks(activeCheckRunnable)
            handler.post(activeCheckRunnable)
        } else {
            handler.removeCallbacks(activeCheckRunnable)
            if (isFrameInactive != false) {
                setFrameActive(true)
            }
        }
        if (useWebView) {
            savedUrl = if (authSecret.isNotEmpty()) {
                savedUrl.toUri()
                    .buildUpon()
                    .appendQueryParameter("authsecret", authSecret)
                    .build()
                    .toString()
            } else {
                savedUrl
            }
            val pageUrl = savedUrl
            webRecovery?.stop()
            webRecovery = WebViewRecovery(
                webView = webView,
                scope = lifecycleScope,
                url = { pageUrl },
                isSuspended = { isFrameInactive == true && !isManualOverride },
                onRendererGone = ::recreateWebView,
            ).also { it.start() }
        } else {
            webRecovery?.stop()
            webRecovery = null
            webView.webViewClient = WebViewRecovery.guardClient(::recreateWebView)
            webView.loadUrl("about:blank")
            startNativeFrame()
        }
    }

    private fun startNativeFrame() {
        stopNativeFrame()
        val controller = FrameController(applicationContext, LocalFrameConfig.fromPrefs(applicationContext))
        frameController = controller
        frameView.setContent {
            FrameScreen(controller, onTap = { zone ->
                when (zone) {
                    TapZone.PREVIOUS -> previousAction()
                    TapZone.PAUSE -> pauseAction()
                    TapZone.NEXT -> nextAction()
                }
            })
        }
        controller.start()
    }

    private fun stopNativeFrame() {
        frameController?.stop()
        frameController = null
        frameView.setContent {}
    }

    /**
     * The WebView's renderer crashed or was killed (e.g. low memory or a WebView update). A dead
     * WebView can't be reused, so swap in a fresh one at the same spot and reload the frame.
     */
    private fun recreateWebView() {
        if (isDestroyed) return
        webRecovery?.stop()
        webRecovery = null
        val old = webView
        val parent = old.parent as? android.view.ViewGroup ?: return
        val index = parent.indexOfChild(old)
        val params = old.layoutParams
        parent.removeView(old)
        try {
            old.destroy()
        } catch (_: Exception) {
        }
        webView = WebView(this).apply {
            id = R.id.webView
            setBackgroundColor(Color.BLACK)
            visibility = old.visibility
            webViewClient = WebViewRecovery.guardClient(::recreateWebView)
        }
        parent.addView(webView, index, params)
        // Native mode only keeps the WebView idle, so the slideshow carries on untouched
        if (useWebView) loadSettings() else webView.loadUrl("about:blank")
    }

    /**
     * Network came or went. Connected: retry the server right away instead of waiting out a
     * backoff, and hide the prompt. Gone for 10s: offer the Wi-Fi settings (the delay lets the
     * Wi-Fi connect after boot, or reconnect after a blip, without flashing the prompt).
     */
    private fun onNetworkChanged(connected: Boolean) {
        handler.removeCallbacks(showNoConnectionPrompt)
        if (connected) {
            noConnectionPrompt.visibility = View.GONE
            frameController?.onNetworkAvailable()
            webRecovery?.checkNow()
        } else {
            handler.postDelayed(showNoConnectionPrompt, NO_CONNECTION_PROMPT_DELAY_MS)
        }
    }

    /** Look for a newer build now and then; see AppUpdater. */
    private fun startUpdateChecks() {
        lifecycleScope.launch {
            // Let the frame settle after starting (and avoid update loops right after one)
            delay(2 * 60_000L)
            while (true) {
                // Not while someone is in settings. Asleep is fine (the best time, really):
                // after updating, the frame relaunches and goes straight back to sleep.
                if (isSettingsOpen) {
                    delay(30 * 60_000L)
                    continue
                }
                AppUpdater.updateIfAvailable(this@MainActivity)
                delay(6 * 60 * 60_000L)
            }
        }
    }

    /** The RPC port can still be held briefly after a restart; retry instead of crashing. */
    private fun startRpcServer() {
        try {
            rcpServer.start()
            rpcStartAttempts = 0
        } catch (e: java.io.IOException) {
            rpcStartAttempts++
            Log.w("MainActivity", "RPC server couldn't start (${e.message}), retrying")
            if (rpcStartAttempts < 10) handler.postDelayed({ startRpcServer() }, 5_000L * rpcStartAttempts)
        }
    }

    private fun previousAction() {
        if (useWebView) {
            // Simulate a key press
            webView.requestFocus()
            val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)
            dispatchKeyEvent(event)
        } else {
            frameController?.previous()
        }
    }

    private fun nextAction() {
        if (useWebView) {
            // Simulate a key press
            webView.requestFocus()
            val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)
            dispatchKeyEvent(event)
        } else {
            frameController?.next()
        }
    }

    private fun pauseAction() {
        if (useWebView) {
            // Simulate a key press
            webView.requestFocus()
            val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE)
            dispatchKeyEvent(event)
        } else {
            frameController?.togglePause()
        }
    }

    private fun settingsAction() {
        val intent = Intent(this, SettingsActivity::class.java)
        isSettingsOpen = true
        stopNativeFrame()
        settingsLauncher.launch(intent)
    }

    private fun screenBrightnessAction(brightness: Float) {
        val lp = window.attributes
        if (brightness < 0) {
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        } else {
            lp.screenBrightness = brightness
        }
        window.attributes = lp
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    settingsAction()
                    return true
                }

                KeyEvent.KEYCODE_DPAD_CENTER -> {
                    // With the no-network prompt up, OK opens the Wi-Fi settings
                    if (noConnectionPrompt.isVisible && !dimOverlay.isVisible) {
                        Helpers.openSystemSettings(this, Settings.ACTION_WIFI_SETTINGS)
                    } else {
                        pauseAction()
                    }
                    return true
                }
            }
            if (!useWebView) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        previousAction()
                        return true
                    }

                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        nextAction()
                        return true
                    }

                    KeyEvent.KEYCODE_SPACE -> {
                        pauseAction()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    @SuppressLint("NewApi")
    @Suppress("DEPRECATION")
    private fun hideSystemUI() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // For API 30 and above
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            // For API 21 to 29
            window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            or View.SYSTEM_UI_FLAG_FULLSCREEN
                            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    )
        }
    }

    private fun checkActiveTime() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        val schedule = Helpers.parseActiveSchedule(prefs.getString("activeSchedule", null))
        val shouldBeActive = Helpers.isActiveNow(schedule, Calendar.getInstance())

        // Put to sleep with the power button: stay asleep until the next press (or until the
        // schedule turns the frame off anyway, after which it resumes normally)
        if (isUserSleep) {
            if (!shouldBeActive) isUserSleep = false
            lastScheduleActive = shouldBeActive
            return
        }

        // A remote /on holds until the schedule itself next changes (or /off)
        if (isRemoteOverride) {
            if (lastScheduleActive == null || lastScheduleActive == shouldBeActive) {
                lastScheduleActive = shouldBeActive
                return
            }
            isRemoteOverride = false
        }
        lastScheduleActive = shouldBeActive

        if (shouldBeActive && isFrameInactive != false) {
            setFrameActive(true)
        } else if (!shouldBeActive) {
            // First check after starting, with the screen already on: someone turned it on
            // (the power button, or a restart they caused), so show photos for a while rather
            // than going dark under their nose. Automatic restarts at night keep the screen off.
            val power = getSystemService(POWER_SERVICE) as PowerManager
            if (isFrameInactive == null && !isManualOverride && power.isInteractive) {
                startPeek()
                return
            }
            if (isFrameInactive != true) {
                setFrameActive(false)
            } else {
                // Already inactive: re-arm in case the schedule changed and the
                // existing wake alarm now points at a stale time.
                scheduleWakeAlarm()
            }
        }
    }

    private fun setFrameActive(active: Boolean) {
        if (active) {
            isFrameInactive = false
            cancelWakeAlarm()
            // Power the screen back on and show over the keyguard
            wakeScreen()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(true)
                setTurnScreenOn(true)
                val keyguardManager = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
                keyguardManager.requestDismissKeyguard(this, null)
            }
            window.addFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                        or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
            val lp = window.attributes
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
            BackLed.applyForActiveFrame(this)
            if (dimOverlay.isVisible) {
                dimOverlay.animate()
                    .alpha(0f)
                    .setDuration(500L)
                    .withEndAction {
                        dimOverlay.visibility = View.GONE
                        loadSettings()
                    }
                    .start()
            } else {
                loadSettings()
            }
        } else {
            isFrameInactive = true
            BackLed.applyForSleepingFrame(this)
            // Stop refreshing content while inactive
            stopNativeFrame()
            if (useWebView) {
                webView.loadUrl("about:blank")
            }
            dimOverlay.apply {
                visibility = View.VISIBLE
                alpha = 0.99f
            }
            val lp = window.attributes
            lp.screenBrightness = 0f
            window.attributes = lp
            // Stop forcing the screen to stay on and allow it to power off
            // Clear the wake flags too: a FLAG_TURN_SCREEN_ON left on the window turns the
            // screen straight back on when the activity next becomes visible (e.g. returning
            // from settings), which kept the frame awake all night.
            @Suppress("DEPRECATION")
            window.clearFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                        or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(false)
                setTurnScreenOn(false)
            }
            handler.removeCallbacks(endPeekRunnable)
            // Wake the device back up at the next scheduled active time
            scheduleWakeAlarm()
            // Actively turn the screen off and sleep the device (requires device admin)
            lockDeviceIfPossible()
        }
    }

    private fun onScreenTurnedOn() {
        // Manual power-button override: when the schedule has put the frame to sleep and the
        // user turns the screen on, temporarily show the frame without forcing it to stay on.
        if (isFrameInactive == true && !isManualOverride) {
            isUserSleep = false
            // The screen came on inside active hours (e.g. the morning wake alarm): resume
            // the frame properly rather than starting a temporary peek
            val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
            val schedule = Helpers.parseActiveSchedule(prefs.getString("activeSchedule", null))
            if (!prefs.getBoolean("activeTimes", false) || Helpers.isActiveNow(schedule, Calendar.getInstance())) {
                setFrameActive(true)
                return
            }
            startPeek()
        }
    }

    /** A short press of the power button while the frame is on: turn it off. */
    private fun onPowerButtonPressed() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        if (!prefs.getBoolean("powerButtonSleeps", true)) return
        if (isFrameInactive == true && !isManualOverride) return
        Log.i("MainActivity", "Power button pressed: putting the frame to sleep")
        handler.removeCallbacks(endPeekRunnable)
        isManualOverride = false
        isRemoteOverride = false
        isUserSleep = true
        setFrameActive(false)
    }

    /** Someone woke the frame outside active hours: show photos for a while, then sleep. */
    private fun startPeek() {
        Log.i("MainActivity", "Woken outside active hours: showing photos for a while")
        isFrameInactive = true
        isManualOverride = true
        scheduleWakeAlarm()
        showFrameTemporarily()
        // Don't rely on the system screen timeout: frames often set it to "never"
        handler.removeCallbacks(endPeekRunnable)
        handler.postDelayed(endPeekRunnable, peekDurationMs())
    }

    private fun peekDurationMs(): Long {
        val minutes = PreferenceManager.getDefaultSharedPreferences(applicationContext)
            .getString("wakePeekMinutes", "5")?.toLongOrNull() ?: 5L
        return minutes.coerceIn(1, 120) * 60_000L
    }

    /** A power-button peek during off hours is over: back to the schedule. */
    private fun endPeek() {
        if (!isManualOverride) return
        // Someone is in settings: wait until they're back on the frame
        if (!isInForeground) {
            handler.postDelayed(endPeekRunnable, 60_000L)
            return
        }
        isManualOverride = false
        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        val activeTimes = prefs.getBoolean("activeTimes", false)
        val schedule = Helpers.parseActiveSchedule(prefs.getString("activeSchedule", null))
        val shouldBeActive = !activeTimes || Helpers.isActiveNow(schedule, Calendar.getInstance())
        setFrameActive(shouldBeActive)
    }

    /**
     * RPC /on and /off. During off hours, /on keeps the frame on until /off or the schedule's
     * next change, instead of the schedule putting it straight back to sleep.
     */
    private fun remoteSetActive(active: Boolean) {
        handler.removeCallbacks(endPeekRunnable)
        isManualOverride = false
        if (!active) {
            isRemoteOverride = false
            setFrameActive(false)
            return
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        if (prefs.getBoolean("activeTimes", false)) {
            val schedule = Helpers.parseActiveSchedule(prefs.getString("activeSchedule", null))
            val scheduledOn = Helpers.isActiveNow(schedule, Calendar.getInstance())
            isRemoteOverride = !scheduledOn
            lastScheduleActive = scheduledOn
        }
        setFrameActive(true)
    }

    private fun onScreenTurnedOff() {
        // The manual override ended (screen timed out or was turned off); re-evaluate the
        // current schedule before deciding whether to sleep again. The user may have disabled
        // Active Times or a new active period may have started while they were viewing.
        if (isManualOverride) {
            isManualOverride = false
            handler.removeCallbacks(endPeekRunnable)
            val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
            val activeTimes = prefs.getBoolean("activeTimes", false)
            val schedule = Helpers.parseActiveSchedule(prefs.getString("activeSchedule", null))
            val shouldBeActive =
                !activeTimes || Helpers.isActiveNow(schedule, Calendar.getInstance())
            setFrameActive(shouldBeActive)
        }
    }

    private fun showFrameTemporarily() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val keyguardManager = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
            keyguardManager.requestDismissKeyguard(this, null)
        }
        // Show over the keyguard but do NOT add FLAG_KEEP_SCREEN_ON, so the device's normal
        // screen timeout still applies and the schedule resumes once the screen turns off.
        window.addFlags(
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        )
        val lp = window.attributes
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        if (dimOverlay.isVisible) {
            dimOverlay.animate()
                .alpha(0f)
                .setDuration(500L)
                .withEndAction {
                    dimOverlay.visibility = View.GONE
                    loadSettings()
                }
                .start()
        } else {
            loadSettings()
        }
    }

    private fun wakeScreen() {
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager

        @Suppress("DEPRECATION")
        val wakeLock = powerManager.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    or PowerManager.ACQUIRE_CAUSES_WAKEUP
                    or PowerManager.ON_AFTER_RELEASE,
            "immichframe:activeWake",
        )
        // Briefly wake the screen, then auto-release; FLAG_KEEP_SCREEN_ON keeps it on after
        wakeLock.acquire(3000L)
    }

    private fun lockDeviceIfPossible() {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (dpm.isAdminActive(FrameDeviceAdminReceiver.componentName(this))) {
            try {
                dpm.lockNow()
            } catch (e: SecurityException) {
                Log.w("MainActivity", "Unable to lock device: ${e.message}")
            }
        } else {
            Log.i(
                "MainActivity",
                "Device admin not enabled; screen will only dim. Enable it in Settings to fully sleep.",
            )
        }
    }

    private fun wakeAlarmPendingIntent(): PendingIntent {
        val intent = Intent(this, ScheduleWakeReceiver::class.java).apply {
            action = ScheduleWakeReceiver.ACTION_WAKE
        }
        return PendingIntent.getBroadcast(
            this,
            ScheduleWakeReceiver.REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun scheduleWakeAlarm() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        val schedule = Helpers.parseActiveSchedule(prefs.getString("activeSchedule", null))
        val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
        val pendingIntent = wakeAlarmPendingIntent()
        // Always clear any previous alarm first so a stale wake time is dropped even when the
        // schedule no longer has an upcoming active start.
        alarmManager.cancel(pendingIntent)
        val next = Helpers.nextActiveStart(schedule, Calendar.getInstance()) ?: return
        try {
            // setExactAndAllowWhileIdle is available since API 23 (minSdk) and wakes from Doze
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                next.timeInMillis,
                pendingIntent,
            )
        } catch (e: SecurityException) {
            // Exact alarms not permitted (API 31+); fall back to an inexact wake (may fire a bit late)
            alarmManager.set(AlarmManager.RTC_WAKEUP, next.timeInMillis, pendingIntent)
            Log.w("MainActivity", "Exact alarm denied, using inexact wake: ${e.message}")
        }
    }

    private fun cancelWakeAlarm() {
        val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
        alarmManager.cancel(wakeAlarmPendingIntent())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemUI()
        }
    }

    override fun onPause() {
        super.onPause()
        isInForeground = false
    }

    override fun onResume() {
        super.onResume()
        isInForeground = true
        hideSystemUI()
        Helpers.cancelPendingSettingsReturn(this)
        // The power key toggles the LED behind our back; put it back how the user wants it
        if (isFrameInactive == false) BackLed.applyForActiveFrame(this)
        // Re-evaluate the schedule whenever the activity returns to the foreground. This is
        // essential when the wake alarm brings an already-running instance forward (which does
        // not re-run onCreate), so the screen powers on immediately instead of waiting for the
        // next periodic check.
        if (isManualOverride) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        if (prefs.getBoolean("activeTimes", false)) {
            checkActiveTime()
        } else if (isFrameInactive != false) {
            // Active Times was turned off while the frame was asleep: restore it and drop any
            // pending wake alarm so disabling the feature fully clears its side effects.
            cancelWakeAlarm()
            setFrameActive(true)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        rcpServer.stop()
        stopNativeFrame()
        webRecovery?.stop()
        networkMonitor.stop()
        unregisterReceiver(screenStateReceiver)
        handler.removeCallbacksAndMessages(null)
    }

    companion object {
        // Give the Wi-Fi time to connect (after boot) or reconnect (after a blip) first
        private const val NO_CONNECTION_PROMPT_DELAY_MS = 10_000L
    }
}
