package com.immichframe.immichframe

import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import java.io.File

/**
 * The status LED some Allwinner A133 frames have on the back. The vendor kernel exposes it as
 * /dev/kb_pwr: reading gives "1" (on) or "0" (off) and writing either value sets it. Android's
 * own power-key handler toggles it on a short press, so the frame re-applies the user's choice
 * whenever it wakes. Frames without the node simply don't offer the setting.
 */
object BackLed {
    private const val NODE = "/dev/kb_pwr"
    private const val TAG = "BackLed"

    const val MODE_DEFAULT = "default"
    const val MODE_ON = "on"
    const val MODE_OFF = "off"

    val isAvailable: Boolean
        get() = File(NODE).let { it.exists() && it.canWrite() }

    fun read(): Boolean? = try {
        File(NODE).readText().trim().let {
            when (it) {
                "1" -> true
                "0" -> false
                else -> null
            }
        }
    } catch (e: Exception) {
        null
    }

    /** When we last wrote the node, so the power-button watcher can ignore our own changes. */
    @Volatile
    private var lastWriteAt = 0L

    fun wroteRecently(): Boolean =
        android.os.SystemClock.elapsedRealtime() - lastWriteAt < 2_000L

    fun set(on: Boolean): Boolean {
        if (!isAvailable) return false
        return try {
            lastWriteAt = android.os.SystemClock.elapsedRealtime()
            File(NODE).writeText(if (on) "1" else "0")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not set LED: ${e.message}")
            false
        }
    }

    fun mode(context: Context): String =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getString("backLed", MODE_ON) ?: MODE_ON

    /** Applies the setting for when the frame is showing photos. */
    fun applyForActiveFrame(context: Context) {
        when (mode(context)) {
            MODE_ON -> set(true)
            MODE_OFF -> set(false)
        }
    }

    /** The frame is asleep (Active Times): the LED goes off unless the user leaves it alone. */
    fun applyForSleepingFrame(context: Context) {
        if (mode(context) != MODE_DEFAULT) set(false)
    }
}
