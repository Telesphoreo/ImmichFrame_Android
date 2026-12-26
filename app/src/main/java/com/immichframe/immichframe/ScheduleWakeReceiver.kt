package com.immichframe.immichframe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Fired by AlarmManager (RTC_WAKEUP) at the next scheduled active-start time. Wakes the device by
 * bringing MainActivity to the foreground; MainActivity then re-evaluates the schedule and powers
 * the screen back on. Needed because the device may be in deep sleep, where the in-app Handler loop
 * is suspended.
 */
class ScheduleWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // Turn the screen on directly: Android 10+ may block starting an activity from the
        // background, but the frame's screen-on handler resumes the schedule either way.
        try {
            val power = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            @Suppress("DEPRECATION")
            power.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        android.os.PowerManager.ON_AFTER_RELEASE,
                "immichframe:scheduleWake",
            ).acquire(10_000L)
        } catch (e: Exception) {
            android.util.Log.w("ScheduleWakeReceiver", "Couldn't wake the screen: ${e.message}")
        }
        val launch = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        try {
            context.startActivity(launch)
        } catch (e: Exception) {
            android.util.Log.w("ScheduleWakeReceiver", "Couldn't bring the frame forward: ${e.message}")
        }
    }

    companion object {
        const val ACTION_WAKE = "com.immichframe.immichframe.ACTION_SCHEDULE_WAKE"
        const val REQUEST_CODE = 4711
    }
}
