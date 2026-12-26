package com.immichframe.immichframe

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Keeps the frame up to date from the GitHub releases CI publishes (tag "build-<versionCode>",
 * one APK asset each), so nobody has to sideload updates onto a frame on the wall.
 *
 * Android only accepts an update signed with the same key as the installed app, so a release
 * can't replace the app with anything that wasn't built by this project's CI.
 *
 * On Android 12+ the install needs no tap once this app is its own installer of record (true
 * after its first self-update, or when installed with `adb install -i <package>`). Before
 * Android 12, Android always shows an "Install" confirmation that someone has to tap.
 */
object AppUpdater {
    private const val TAG = "AppUpdater"
    private const val ACTION_INSTALL_STATUS = "com.immichframe.immichframe.UPDATE_STATUS"

    data class Release(val versionCode: Int, val name: String, val apkUrl: String)

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    val currentVersion: Int get() = BuildConfig.VERSION_CODE

    fun isEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean("autoUpdate", true)

    /** The newest published build, or null if there's none or it can't be reached. */
    suspend fun latestRelease(): Release? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val json = JSONObject(response.body.string())
                val code = Regex("build-(\\d+)").find(json.optString("tag_name"))
                    ?.groupValues?.get(1)?.toIntOrNull() ?: return@use null
                val assets = json.optJSONArray("assets") ?: return@use null
                val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                    .firstOrNull { it.optString("name").endsWith(".apk") } ?: return@use null
                Release(code, json.optString("name"), apk.getString("browser_download_url"))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed: ${e.message}")
            null
        }
    }

    /** The newest build if it's newer than the one running. */
    suspend fun availableUpdate(): Release? =
        latestRelease()?.takeIf { it.versionCode > currentVersion }

    /**
     * Downloads [release] and hands it to Android's installer. The app is restarted by the
     * system once the update is in (see [PackageReplacedReceiver]).
     */
    suspend fun install(context: Context, release: Release): Boolean = withContext(Dispatchers.IO) {
        val apk = File(context.cacheDir, "update.apk")
        try {
            http.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                apk.outputStream().use { out -> response.body.byteStream().copyTo(out) }
            }
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                .apply {
                    setAppPackageName(context.packageName)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                }
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val status = PendingIntent.getBroadcast(
                    context, sessionId,
                    Intent(context, UpdateStatusReceiver::class.java).setAction(ACTION_INSTALL_STATUS),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),
                )
                Log.i(TAG, "Installing build ${release.versionCode} (running ${currentVersion})")
                session.commit(status.intentSender)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Update failed: ${e.message}")
            apk.delete()
            false
        }
    }

    /** Check and, if there's a newer build, install it. For the periodic background check. */
    suspend fun updateIfAvailable(context: Context): Boolean {
        if (!isEnabled(context)) return false
        val update = availableUpdate() ?: return false
        return install(context.applicationContext, update)
    }

    /** Result of an install session. Shows Android's confirmation when one is required. */
    class UpdateStatusReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    // Android < 12, or not yet the installer of record: someone taps "Install"
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    try {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        Log.w(TAG, "Couldn't show the install confirmation: ${e.message}")
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> Log.i(TAG, "Update installed")
                else -> Log.w(
                    TAG,
                    "Update not installed ($status): ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}",
                )
            }
        }
    }
}

/**
 * Brings the frame straight back after an update (or a reboot), so an unattended frame doesn't
 * sit on the launcher. Turns the screen on first, which Android allows from the background even
 * where starting an activity directly is restricted; MainActivity then applies Active Times.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            intent.action != Intent.ACTION_BOOT_COMPLETED
        ) return
        Log.i("PackageReplacedReceiver", "Relaunching the frame after ${intent.action}")
        // Outside active hours, relaunch with the screen left off: the frame starts asleep
        // (a frame that starts with the screen on assumes someone is looking at it)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val asleep = prefs.getBoolean("activeTimes", false) && !Helpers.isActiveNow(
            Helpers.parseActiveSchedule(prefs.getString("activeSchedule", null)),
            java.util.Calendar.getInstance(),
        )
        if (!asleep) try {
            val power = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            @Suppress("DEPRECATION")
            power.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "immichframe:relaunch",
            ).acquire(5_000L)
        } catch (_: Exception) {
        }
        try {
            context.startActivity(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.w("PackageReplacedReceiver", "Couldn't relaunch: ${e.message}")
        }
    }
}
