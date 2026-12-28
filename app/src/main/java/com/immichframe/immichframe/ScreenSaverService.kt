package com.immichframe.immichframe

import android.annotation.SuppressLint
import android.os.PowerManager
import android.service.dreams.DreamService
import android.view.KeyEvent
import androidx.compose.ui.platform.ComposeView
import com.immichframe.immichframe.frame.ComposeHostOwner
import com.immichframe.immichframe.frame.FrameController
import com.immichframe.immichframe.frame.FrameScreen
import com.immichframe.immichframe.frame.LocalFrameConfig

class ScreenSaverService : DreamService() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var frameController: FrameController? = null
    private val composeOwner = ComposeHostOwner()
    private var networkMonitor: NetworkMonitor? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onDreamingStarted() {
        super.onDreamingStarted()
        isFullscreen = true
        isInteractive = true
        setContentView(R.layout.screen_saver_view)
        val frameView = findViewById<ComposeView>(R.id.frameView)
        composeOwner.attach(frameView)

        acquireWakeLock()
        networkMonitor = NetworkMonitor(this) { connected ->
            if (connected) frameController?.onNetworkAvailable()
        }.also { it.start() }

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

    override fun onDreamingStopped() {
        super.onDreamingStopped()
        networkMonitor?.stop()
        networkMonitor = null
        frameController?.stop()
        frameController = null
        composeOwner.destroy()
        releaseWakeLock()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> frameController?.previous()
                KeyEvent.KEYCODE_DPAD_RIGHT -> frameController?.next()
                else -> finish()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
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
