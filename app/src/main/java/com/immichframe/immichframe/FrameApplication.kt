package com.immichframe.immichframe

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import kotlin.system.exitProcess

/**
 * Brings the frame back after a crash, so an unattended frame doesn't sit on the launcher (or a
 * black screen) until someone notices. Stops after [MAX_CRASHES] crashes within
 * [CRASH_WINDOW_MS] so a crash on startup can't turn into a restart loop.
 */
class FrameApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                Log.e("FrameApplication", "Crash, scheduling restart", error)
                if (recordCrashAndShouldRestart()) scheduleRestart()
            } catch (_: Throwable) {
            }
            if (previous != null) previous.uncaughtException(thread, error) else exitProcess(2)
        }
    }

    private fun recordCrashAndShouldRestart(): Boolean {
        val prefs = getSharedPreferences("crash_recovery", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val recent = (prefs.getString("crashes", "") ?: "").split(',')
            .mapNotNull { it.toLongOrNull() }
            .filter { now - it < CRASH_WINDOW_MS } + now
        // commit(), not apply(): the process is about to die
        prefs.edit().putString("crashes", recent.joinToString(",")).commit()
        return recent.size <= MAX_CRASHES
    }

    private fun scheduleRestart() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val pending = PendingIntent.getActivity(
            this, RESTART_REQUEST, intent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val alarms = getSystemService(ALARM_SERVICE) as AlarmManager
        alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + RESTART_DELAY_MS, pending)
    }

    companion object {
        private const val RESTART_REQUEST = 7301
        private const val RESTART_DELAY_MS = 3_000L
        private const val MAX_CRASHES = 3
        private const val CRASH_WINDOW_MS = 10 * 60 * 1000L
    }
}
