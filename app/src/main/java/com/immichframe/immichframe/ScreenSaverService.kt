package com.immichframe.immichframe

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.dreams.DreamService
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.net.toUri
import androidx.compose.ui.platform.ComposeView
import com.immichframe.immichframe.frame.ComposeHostOwner
import com.immichframe.immichframe.frame.FrameController
import com.immichframe.immichframe.frame.FrameScreen
import com.immichframe.immichframe.frame.LocalFrameConfig

class ScreenSaverService : DreamService() {
    private var webViewRetryScope: CoroutineScope? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var webView: WebView
    private lateinit var frameView: ComposeView
    private var useWebView = true
    private var frameController: FrameController? = null
    private val composeOwner = ComposeHostOwner()
    private var webRecovery: WebViewRecovery? = null
    private var networkMonitor: NetworkMonitor? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onDreamingStarted() {
        super.onDreamingStarted()
        webViewRetryScope = CoroutineScope(Dispatchers.Main + Job())
        isFullscreen = true
        isInteractive = true
        setContentView(R.layout.screen_saver_view)
        webView = findViewById(R.id.webView)
        webView.setBackgroundColor(Color.BLACK)
        webView.webViewClient = WebViewRecovery.guardClient { finish() }
        webView.loadUrl("about:blank")
        frameView = findViewById(R.id.frameView)
        composeOwner.attach(frameView)

        webView.setOnTouchListener { _, _ ->
            finish()
            true
        }

        acquireWakeLock()
        networkMonitor = NetworkMonitor(this) { connected ->
            if (connected) {
                frameController?.onNetworkAvailable()
                webRecovery?.checkNow()
            }
        }.also { it.start() }
        loadSettings()
    }

    override fun onDreamingStopped() {
        super.onDreamingStopped()
        webRecovery?.stop()
        webRecovery = null
        networkMonitor?.stop()
        networkMonitor = null
        webViewRetryScope?.cancel()
        webViewRetryScope = null
        frameController?.stop()
        frameController = null
        composeOwner.destroy()
        releaseWakeLock()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    previousAction()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    nextAction()
                    return true
                }
                else -> {
                    finish()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun previousAction() {
        if (useWebView) {
            // Simulate a key press
            webView.requestFocus()
            val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)
            webView.dispatchKeyEvent(event)
        } else {
            frameController?.previous()
        }
    }

    private fun nextAction() {
        if (useWebView) {
            // Simulate a key press
            webView.requestFocus()
            val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)
            webView.dispatchKeyEvent(event)
        } else {
            frameController?.next()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun loadSettings() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        var savedUrl = prefs.getString("webview_url", "") ?: ""
        useWebView = prefs.getBoolean("useWebView", true)
        val authSecret = prefs.getString("authSecret", "") ?: ""

        webView.visibility = if (useWebView) View.VISIBLE else View.GONE
        frameView.visibility = if (useWebView) View.GONE else View.VISIBLE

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
            val scope = webViewRetryScope ?: return
            webRecovery?.stop()
            webRecovery = WebViewRecovery(
                webView = webView,
                scope = scope,
                url = { pageUrl },
                isSuspended = { false },
                // A screensaver can simply end; the system starts a fresh one next time
                onRendererGone = { finish() },
            ).also { it.start() }
        } else {
            val controller = FrameController(applicationContext, LocalFrameConfig.fromPrefs(applicationContext))
            frameController = controller
            // In the screensaver any touch ends the dream, so taps aren't routed to the frame
            frameView.setOnTouchListener { _, _ ->
                finish()
                true
            }
            frameView.setContent { FrameScreen(controller) }
            controller.start()
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "ImmichFrame::ScreenSaverWakeLock"
            )
            wakeLock?.acquire(120 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
            }
        }
        wakeLock = null
    }
}
