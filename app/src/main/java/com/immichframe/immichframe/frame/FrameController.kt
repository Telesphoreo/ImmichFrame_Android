package com.immichframe.immichframe.frame

import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.RectF
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import retrofit2.HttpException
import java.util.UUID
import kotlin.math.max
import kotlin.random.Random

/** Settings that live on the device rather than the server. */
data class LocalFrameConfig(
    val serverUrl: String,
    val authSecret: String,
    val blurredBackground: Boolean,
    val showCurrentDate: Boolean,
    val clockScale: Float,
    val infoScale: Float,
    val adaptiveColor: Boolean,
    val readabilityShading: Boolean,
    /** "off", "shift" (drift overlays a few px) or "move" (drift + alternate top/bottom). */
    val burnInProtection: String,
    val visibility: LocalVisibility,
    val clientId: String,
) {
    companion object {
        fun fromPrefs(context: Context): LocalFrameConfig {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            var clientId = prefs.getString("clientIdentifier", null)
            if (clientId.isNullOrBlank()) {
                clientId = UUID.randomUUID().toString()
                prefs.edit().putString("clientIdentifier", clientId).apply()
            }
            return LocalFrameConfig(
                serverUrl = prefs.getString("webview_url", "")?.trim() ?: "",
                authSecret = prefs.getString("authSecret", "") ?: "",
                blurredBackground = prefs.getBoolean("blurredBackground", true),
                showCurrentDate = prefs.getBoolean("showCurrentDate", true),
                clockScale = prefs.getInt("clockScale", 100).coerceIn(25, 300) / 100f,
                infoScale = prefs.getInt("infoScale", 100).coerceIn(25, 300) / 100f,
                adaptiveColor = prefs.getBoolean("adaptiveColor", true),
                readabilityShading = prefs.getBoolean("readabilityShading", true),
                burnInProtection = prefs.getString("burnInProtection", "shift") ?: "shift",
                visibility = LocalVisibility(
                    photosOnly = prefs.getBoolean("photosOnly", false),
                    clock = prefs.getBoolean("showClockLocal", true),
                    weather = prefs.getBoolean("showWeatherLocal", true),
                    photoDate = prefs.getBoolean("showPhotoDateLocal", true),
                    location = prefs.getBoolean("showLocationLocal", true),
                    description = prefs.getBoolean("showDescriptionLocal", true),
                    people = prefs.getBoolean("showPeopleLocal", true),
                    tags = prefs.getBoolean("showTagsLocal", true),
                    album = prefs.getBoolean("showAlbumLocal", true),
                ),
                clientId = clientId,
            )
        }
    }
}

enum class PanDirection { LEFT, RIGHT, UP, DOWN }

/** Text lines for one photo's info overlay, in the web client's order. */
data class PaneInfo(
    val date: String?,
    val description: String?,
    val albums: String?,
    val people: String?,
    val tags: String?,
    val location: String?,
) {
    val isEmpty: Boolean
        get() = listOf(date, description, albums, people, tags, location).all { it.isNullOrEmpty() }
}

class Pane(
    val asset: AssetDto,
    val image: ImageBitmap?,
    val thumb: ImageBitmap?,
    /** First named face, as fractions of the image, used as the zoom origin like the web. */
    val faceOrigin: Offset?,
    val zoomIn: Boolean,
    val pan: PanDirection,
    val accent: Int?,
    val info: PaneInfo,
    val albums: List<String>,
    /** Blurred copy of the photo, only for the "blur" overlay style. */
    val blurred: ImageBitmap?,
    /** Opacity of the soft shading behind the clock / info so light text stays readable. */
    val clockShade: Float,
    val infoShade: Float,
    /** The same, for when burn-in protection has moved the overlays to the top. */
    val clockShadeTop: Float,
    val infoShadeTop: Float,
    /** Extra rotation for a video whose file lost its rotation (0, 90, 180, 270). */
    val videoRotation: Int,
)

class Slide(
    val key: Long,
    val panes: List<Pane>,
    /** Set when this slide is a video; it plays to the end instead of using the interval. */
    val videoUrl: String?,
) {
    val isSplit get() = panes.size > 1
}

/** Drives the progress bar: elapsed time is frozen while [runningSinceUptime] is null. */
data class SlideTimer(val durationMs: Long, val elapsedMs: Long, val runningSinceUptime: Long?)

sealed interface FrameStatus {
    data object Connecting : FrameStatus
    data object Ready : FrameStatus
    data class Error(val message: String) : FrameStatus
    /** The server can't be reached, so the frame is cycling photos saved on the device. */
    data object Offline : FrameStatus
}

/**
 * Native slideshow engine. Mirrors the web client's flow: a backlog from api/Asset, a history for
 * "previous", portrait pairs in splitview, videos played to completion, and the next slide
 * preloaded while the current one shows.
 */
class FrameController(private val context: Context, val config: LocalFrameConfig) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val api = FrameApi(config.serverUrl, config.authSecret, config.clientId)
    private val offline = OfflineCache(context, config.serverUrl)
    /**
     * Wakes every retry wait early, e.g. when the network comes back. A counter rather than a
     * channel so that all waiting loops (slides, settings, weather, calendar) see each wake.
     */
    private val wake = MutableStateFlow(0)

    private val _settings = MutableStateFlow<FrameSettings?>(null)
    val settings: StateFlow<FrameSettings?> = _settings.asStateFlow()
    private val _slide = MutableStateFlow<Slide?>(null)
    val slide: StateFlow<Slide?> = _slide.asStateFlow()
    private val _weather = MutableStateFlow<WeatherDto?>(null)
    val weather: StateFlow<WeatherDto?> = _weather.asStateFlow()
    private val _weatherIcon = MutableStateFlow<ImageBitmap?>(null)
    val weatherIcon: StateFlow<ImageBitmap?> = _weatherIcon.asStateFlow()
    private val _appointments = MutableStateFlow<List<AppointmentDto>>(emptyList())
    val appointments: StateFlow<List<AppointmentDto>> = _appointments.asStateFlow()
    private val _status = MutableStateFlow<FrameStatus>(FrameStatus.Connecting)
    val status: StateFlow<FrameStatus> = _status.asStateFlow()
    private val _paused = MutableStateFlow(false)
    val paused: StateFlow<Boolean> = _paused.asStateFlow()
    private val _timer = MutableStateFlow<SlideTimer?>(null)
    val timer: StateFlow<SlideTimer?> = _timer.asStateFlow()
    private val _use24Hour = MutableStateFlow(DateFormat.is24HourFormat(context))
    /** Android's "Use 24-hour format" setting, kept current so the clock switches right away. */
    val use24Hour: StateFlow<Boolean> = _use24Hour.asStateFlow()
    private val timeFormatObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            _use24Hour.value = DateFormat.is24HourFormat(context)
        }
    }

    init {
        context.contentResolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.TIME_12_24), false, timeFormatObserver,
        )
    }

    private val backlog = ArrayDeque<AssetDto>()
    private val history = ArrayList<AssetDto>()
    private var displaying: List<AssetDto> = emptyList()
    private var slideJob: Job? = null
    private var weatherJob: Job? = null
    private var slideCounter = 0L
    private var prefetch: Pair<List<String>, Deferred<List<Pane>>>? = null
    private var videoDone: CompletableDeferred<Unit>? = null
    private var videoStarted: CompletableDeferred<Unit>? = null

    /** Decode target, in px; updated from the layout so split panes get half-width images. */
    @Volatile
    var viewportWidth: Int = context.resources.displayMetrics.widthPixels
    @Volatile
    var viewportHeight: Int = context.resources.displayMetrics.heightPixels

    fun start() {
        if (slideJob != null) return
        slideJob = scope.launch {
            val settings = loadSettings() ?: return@launch
            _settings.value = settings
            startWeather(settings)
            startCalendar()
            startSettingsRefresh()
            runSlides(Direction.NEXT)
        }
    }

    /** The network is back: stop waiting and retry the server right away. */
    fun onNetworkAvailable() {
        wake.update { it + 1 }
    }

    /** Waits [ms], or less if [onNetworkAvailable] fires first. */
    private suspend fun waitOrWake(ms: Long) {
        val seen = wake.value
        withTimeoutOrNull(ms) { wake.first { it != seen } }
    }

    fun stop() {
        context.contentResolver.unregisterContentObserver(timeFormatObserver)
        scope.cancel()
        prefetch = null
    }

    fun next() = jump(Direction.NEXT)
    fun previous() = jump(Direction.PREVIOUS)

    fun togglePause() {
        _paused.value = !_paused.value
    }

    fun setPaused(paused: Boolean) {
        _paused.value = paused
    }

    fun onVideoStarted() {
        videoStarted?.complete(Unit)
    }

    fun onVideoPrepared(durationMs: Long) {
        if (durationMs > 0) {
            _timer.value = SlideTimer(durationMs, 0, SystemClock.uptimeMillis())
        }
    }

    fun onVideoEnded() {
        videoDone?.complete(Unit)
    }

    fun videoHeaders(): Map<String, String> = api.authHeaders

    private enum class Direction { NEXT, PREVIOUS }

    private fun jump(direction: Direction) {
        if (_settings.value == null) return
        _paused.value = false
        slideJob?.cancel()
        slideJob = scope.launch { runSlides(direction) }
    }

    private suspend fun loadSettings(): FrameSettings? {
        var attempt = 0
        while (scope.isActive) {
            try {
                val dto = api.service.config(config.clientId)
                withContext(Dispatchers.IO) { offline.saveSettings(dto) }
                _status.value = FrameStatus.Ready
                return FrameSettings(dto, config.visibility)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attempt++
                // Start from the last known settings and saved photos rather than a blank
                // screen; the slideshow keeps trying the server and switches back by itself.
                val cached = withContext(Dispatchers.IO) {
                    offline.loadSettings()?.takeIf { offline.hasImages }
                }
                if (cached != null) {
                    Log.w(TAG, "Server unreachable at start, using saved settings: ${e.message}")
                    _status.value = FrameStatus.Offline
                    return FrameSettings(cached, config.visibility)
                }
                _status.value = FrameStatus.Error(describe(e, "Can't reach the ImmichFrame server"))
                waitOrWake(if (attempt < 12) 5_000 else 30_000)
            }
        }
        return null
    }

    /**
     * Picks up server setting changes (e.g. a new interval or layout) without a restart, and
     * replaces cached settings the frame started with while offline.
     */
    private fun startSettingsRefresh() {
        scope.launch {
            while (isActive) {
                waitOrWake(if (_status.value == FrameStatus.Offline) 60_000 else 30 * 60_000L)
                refreshSettings()
            }
        }
    }

    /** Fetches the server's settings and applies any change. False if the server can't be reached. */
    private suspend fun refreshSettings(): Boolean {
        return try {
            val dto = api.service.config(config.clientId)
            withContext(Dispatchers.IO) { offline.saveSettings(dto) }
            val fresh = FrameSettings(dto, config.visibility)
            val current = _settings.value
            if (current == null || current.signature != fresh.signature) {
                _settings.value = fresh
                startWeather(fresh)
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Shows a saved photo for its interval while checking the server in the background. Once the
     * server answers, the offline badge clears straight away instead of staying up until the
     * next slide (e.g. after a boot, when Wi-Fi connects a few seconds after the frame starts).
     */
    private suspend fun awaitOfflineInterval(settings: FrameSettings) = coroutineScope {
        val probe = launch {
            while (isActive) {
                waitOrWake(OFFLINE_PROBE_MS)
                if (refreshSettings()) {
                    _status.value = FrameStatus.Ready
                    break
                }
            }
        }
        awaitInterval(settings)
        probe.cancel()
    }

    private fun startWeather(settings: FrameSettings) {
        weatherJob?.cancel()
        _weather.value = null
        if (!settings.showClock || !settings.showWeather) return
        weatherJob = scope.launch {
            while (isActive) {
                var ok = true
                try {
                    val response = api.service.weather(config.clientId)
                    val body = response.body()
                    // The server answers 204/empty when no weather provider is configured
                    _weather.value = if (response.isSuccessful && body?.location != null) body else null
                    _weatherIcon.value = body?.let { loadWeatherIcon(settings, it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Keep showing the last weather through a short outage
                    Log.w(TAG, "Weather failed: ${e.message}")
                    ok = false
                }
                if (ok) delay(10 * 60 * 1000L) else waitOrWake(60_000)
            }
        }
    }

    /** Upcoming appointments from the server's calendars, refreshed like the web (10 min). */
    private fun startCalendar() {
        scope.launch {
            while (isActive) {
                try {
                    _appointments.value = api.service.calendar(config.clientId)
                        .sortedBy { FrameFormat.parseExifDate(it.startTime)?.toEpochSecond() ?: Long.MAX_VALUE }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Calendar failed: ${e.message}")
                    waitOrWake(60_000)
                    continue
                }
                delay(10 * 60 * 1000L)
            }
        }
    }

    private suspend fun loadWeatherIcon(settings: FrameSettings, weather: WeatherDto): ImageBitmap? {
        val template = settings.weatherIconUrl ?: return null
        // OpenWeatherMap codes use the built-in icons, so there's nothing to download
        if (weatherIconRes(weather.iconId) != null) return null
        val id = weather.iconId?.split(',')?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val url = template.replace("{IconId}", java.net.URLEncoder.encode(id, "UTF-8"))
        return withContext(Dispatchers.IO) {
            try {
                api.http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    val bytes = r.body.bytes()
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private suspend fun runSlides(first: Direction) {
        var direction = first
        var failures = 0
        while (scope.isActive) {
            val settings = _settings.value ?: return
            val slide = try {
                buildSlide(settings, direction)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load slide: ${e.message}")
                failures++
                direction = Direction.NEXT
                // Out of reach: keep the frame alive with saved photos until the server returns
                val saved = if (isConnectionProblem(e)) offlineSlide(settings) else null
                if (saved != null) {
                    _status.value = FrameStatus.Offline
                    show(saved)
                    awaitOfflineInterval(settings)
                    continue
                }
                if (failures >= 5) {
                    _status.value = FrameStatus.Error(describe(e, "Couldn't load photos"))
                    waitOrWake(30_000)
                    failures = 0
                } else {
                    waitOrWake(1_000L * failures)
                }
                continue
            }
            if (slide == null) {
                if (direction == Direction.PREVIOUS) {
                    // Nothing earlier to show: keep the current slide for another interval
                    direction = Direction.NEXT
                    if (_slide.value != null) awaitInterval(settings)
                    continue
                }
                _status.value = FrameStatus.Error("No photos found. Check the server's configuration.")
                waitOrWake(30_000)
                continue
            }
            failures = 0
            _status.value = FrameStatus.Ready
            show(slide)
            startPrefetch(settings)
            direction = Direction.NEXT
            if (slide.videoUrl != null) awaitVideo() else awaitInterval(settings)
        }
    }

    private fun isConnectionProblem(e: Exception): Boolean = when (e) {
        is java.io.IOException -> true
        is HttpException -> e.code() >= 500
        is HttpStatusException -> e.code >= 500
        else -> false
    }

    /** A slide from photos saved on the device, for when the server can't be reached. */
    private suspend fun offlineSlide(settings: FrameSettings): Slide? {
        val onScreen = _slide.value?.panes?.map { it.asset.id }?.toSet().orEmpty()
        val (asset, bytes) = withContext(Dispatchers.IO) { offline.randomImage(onScreen) } ?: return null
        val pane = try {
            withContext(Dispatchers.IO) {
                buildPane(settings, asset, decodeImage(asset, bytes, viewportWidth, viewportHeight),
                    viewportWidth, viewportHeight, split = false, index = 0, online = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        return Slide(key = ++slideCounter, panes = listOf(pane), videoUrl = null)
    }

    private fun show(slide: Slide) {
        videoDone = if (slide.videoUrl != null) CompletableDeferred() else null
        videoStarted = if (slide.videoUrl != null) CompletableDeferred() else null
        _slide.value = slide
    }

    private suspend fun awaitInterval(settings: FrameSettings) {
        val total = (settings.intervalSeconds * 1000).toLong()
        var elapsed = 0L
        while (elapsed < total) {
            if (_paused.value) {
                _timer.value = SlideTimer(total, elapsed, null)
                _paused.first { !it }
                continue
            }
            val since = SystemClock.uptimeMillis()
            _timer.value = SlideTimer(total, elapsed, since)
            val pausedMidway = withTimeoutOrNull(total - elapsed) { _paused.first { it } } != null
            elapsed += SystemClock.uptimeMillis() - since
            if (!pausedMidway) break
        }
    }

    private suspend fun awaitVideo() {
        _timer.value = null
        val started = withTimeoutOrNull(VIDEO_STALL_MS) { videoStarted?.await() }
        if (started == null) {
            Log.w(TAG, "Video did not start in time, skipping")
            return
        }
        videoDone?.await()
    }

    private val backlogLock = Mutex()

    private suspend fun ensureBacklog(minSize: Int) = backlogLock.withLock {
        if (backlog.size >= minSize) return@withLock
        val onScreen = displaying.map { it.id }.toSet()
        // Batches are random, so a new one can open with the photo that is on screen right now
        val assets = api.service.assets(config.clientId).filter { it.isImage || it.isVideo }
            .dropWhile { it.id in onScreen }
        backlog.addAll(assets)
    }

    private fun shouldSplit(settings: FrameSettings, assets: List<AssetDto>): Boolean =
        settings.splitView && assets.size > 1 &&
                assets[0].isImage && assets[1].isImage &&
                assets[0].isPortrait && assets[1].isPortrait

    /**
     * Loads the next (or previous) slide. The backlog and history only change once the slide has
     * loaded, so a skip that cancels a load midway doesn't lose or misrecord any assets.
     */
    private suspend fun buildSlide(settings: FrameSettings, direction: Direction): Slide? {
        val next: List<AssetDto>
        val commit: () -> Unit
        if (direction == Direction.PREVIOUS) {
            if (history.isEmpty()) return null
            val count = if (shouldSplit(settings, history.takeLast(2))) 2 else 1
            next = history.takeLast(count)
            commit = {
                repeat(count) { history.removeAt(history.lastIndex) }
                // What was on screen goes back to the front of the queue
                displaying.asReversed().forEach { backlog.addFirst(it) }
                prefetch?.second?.cancel()
                prefetch = null
            }
        } else {
            ensureBacklog(2)
            if (backlog.isEmpty()) return null
            val count = if (shouldSplit(settings, backlog.take(2))) 2 else 1
            next = backlog.take(count)
            commit = {
                repeat(count) { backlog.removeFirst() }
                history.addAll(displaying)
                if (history.size > 250) history.subList(0, history.size - 250).clear()
            }
        }

        val ids = next.map { it.id }
        prefetch?.takeIf { it.first != ids }?.let {
            it.second.cancel()
            prefetch = null
        }
        val pending = prefetch
        val panes = try {
            pending?.second?.let {
                try {
                    it.await()
                } catch (e: CancellationException) {
                    if (!scope.isActive) throw e
                    null
                } catch (_: Exception) {
                    null
                }
            } ?: loadPanes(settings, next)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Skip assets that can't be loaded rather than retrying them forever
            if (direction == Direction.NEXT) repeat(next.size) { backlog.removeFirstOrNull() }
            throw e
        }
        if (pending != null) prefetch = null
        commit()
        displaying = next

        val video = next.singleOrNull()?.takeIf { it.isVideo }
        return Slide(
            key = ++slideCounter,
            panes = panes,
            videoUrl = video?.let { api.assetUrl(it.id, it.type ?: "video") },
        )
    }

    private fun startPrefetch(settings: FrameSettings) {
        scope.launch {
            try {
                ensureBacklog(2)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            if (backlog.isEmpty() || prefetch != null) return@launch
            val upcoming = backlog.take(if (shouldSplit(settings, backlog.take(2))) 2 else 1)
            prefetch = upcoming.map { it.id } to scope.async { loadPanes(settings, upcoming) }
        }
    }

    private suspend fun loadPanes(settings: FrameSettings, assets: List<AssetDto>): List<Pane> {
        val split = assets.size > 1
        val targetW = if (split) viewportWidth / 2 else viewportWidth
        val targetH = viewportHeight
        return withContext(Dispatchers.IO) {
            assets.mapIndexed { index, asset ->
                async { loadPane(settings, asset, targetW, targetH, split, index) }
            }.awaitAll()
        }
    }

    private suspend fun loadPane(
        settings: FrameSettings,
        asset: AssetDto,
        targetW: Int,
        targetH: Int,
        split: Boolean,
        index: Int,
    ): Pane {
        val bitmap = if (asset.isVideo) null else {
            val bytes = downloadImage(asset)
            val decoded = decodeImage(asset, bytes, targetW, targetH)
            // Only photos that decoded fine are worth keeping for offline use
            offline.saveImage(asset, bytes)
            decoded
        }
        return buildPane(settings, asset, bitmap, targetW, targetH, split, index, online = true)
    }

    /**
     * Everything about a pane besides the pixels. With [online] false (photos saved for offline
     * use) the extra server lookups, faces and albums, are skipped.
     */
    private suspend fun buildPane(
        settings: FrameSettings,
        asset: AssetDto,
        bitmap: Bitmap?,
        targetW: Int,
        targetH: Int,
        split: Boolean,
        index: Int,
        online: Boolean,
    ): Pane {
        val thumb = ThumbHash.decodeBase64(asset.thumbhash)
        val hasNamedPerson = asset.people.orEmpty().any { !it.name.isNullOrBlank() }
        val faceOrigin = if (online && settings.imageZoom && hasNamedPerson && !asset.isVideo) {
            try {
                api.service.faces(asset.id, config.clientId)
                    .firstOrNull { !it.person?.name.isNullOrBlank() }
                    ?.let { f ->
                        Offset(
                            ((f.boundingBoxX1 + f.boundingBoxX2) / 2 / f.imageWidth.coerceAtLeast(1.0)).toFloat(),
                            ((f.boundingBoxY1 + f.boundingBoxY2) / 2 / f.imageHeight.coerceAtLeast(1.0)).toFloat(),
                        )
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } else null
        val albums = if (online && settings.showAlbumName) {
            try {
                api.service.albums(asset.id, config.clientId).mapNotNull { it.albumName }
                    .filter { it.isNotBlank() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        } else emptyList()
        val accent = if (config.adaptiveColor) {
            (bitmap ?: thumb)?.let { FrameFormat.adaptiveAccent(it) }
        } else null
        val textColor = accent ?: settings.primaryColor
        val source = bitmap ?: thumb
        val background = if (config.blurredBackground) thumb else null
        fun shade(region: RectF, contrast: Float): Float =
            if (!config.readabilityShading || source == null) 0f
            else FrameFormat.shadeFor(
                textColor,
                FrameFormat.regionLuminance(source, background, targetW, targetH, settings.imageFill, region),
                targetContrast = contrast,
                maxAlpha = 0.7f,
            )
        // Approximate areas the overlays cover, as fractions of this pane
        // Small info text aims for 4.5:1 (WCAG body text); the large clock for 3.5:1
        val infoShade = shade(if (split) RectF(0.25f, 0.8f, 1f, 1f) else RectF(0.55f, 0.82f, 1f, 1f), 4.5f)
        val clockShade = if (index == 0 && settings.showClock) {
            shade(if (split) RectF(0f, 0.55f, 0.6f, 1f) else RectF(0f, 0.55f, 0.3f, 1f), 3.5f)
        } else 0f
        val canMove = config.burnInProtection == "move"
        val infoShadeTop = if (canMove) {
            shade(if (split) RectF(0.25f, 0f, 1f, 0.2f) else RectF(0.55f, 0f, 1f, 0.18f), 4.5f)
        } else 0f
        val clockShadeTop = if (canMove && index == 0 && settings.showClock) {
            shade(if (split) RectF(0f, 0f, 0.6f, 0.45f) else RectF(0f, 0f, 0.3f, 0.45f), 3.5f)
        } else 0f
        // A softly blurred copy of the photo for the "blur" overlay style
        val blurred = if (settings.style == "blur" && bitmap != null) FrameFormat.blurredCopy(bitmap) else null
        return Pane(
            asset = asset,
            image = bitmap?.asImageBitmap(),
            thumb = thumb?.asImageBitmap(),
            blurred = blurred?.asImageBitmap(),
            faceOrigin = faceOrigin,
            zoomIn = Random.nextBoolean(),
            pan = PanDirection.entries[Random.nextInt(PanDirection.entries.size)],
            accent = accent,
            info = buildInfo(settings, asset, albums),
            albums = albums,
            clockShade = clockShade,
            infoShade = infoShade,
            clockShadeTop = clockShadeTop,
            infoShadeTop = infoShadeTop,
            // Immich's transcodes can drop the phone's rotation flag, leaving a portrait clip
            // stored sideways. The player shows tagged files upright on its own; the view only
            // applies this when the clip arrives landscape but EXIF says it was shot otherwise.
            videoRotation = if (asset.isVideo) exifRotation(asset.exifInfo?.orientation) else 0,
        )
    }

    private fun exifRotation(orientation: String?): Int =
        when (orientation?.trim()?.toDoubleOrNull()?.toInt()) {
            3, 4 -> 180
            5, 6 -> 90
            7, 8 -> 270
            else -> 0
        }

    private fun buildInfo(settings: FrameSettings, asset: AssetDto, albums: List<String>): PaneInfo {
        val exif = asset.exifInfo
        val date = if (settings.showPhotoDate) {
            FrameFormat.parseExifDate(exif?.dateTimeOriginal)?.let {
                FrameFormat.format(it, settings.photoDateFormat, settings.locale)
            }
        } else null
        return PaneInfo(
            date = date,
            description = exif?.description?.trim()?.takeIf { settings.showImageDesc && it.isNotEmpty() },
            albums = albums.joinToString(", ").takeIf { settings.showAlbumName && it.isNotEmpty() },
            people = asset.people.orEmpty().mapNotNull { it.name?.takeIf(String::isNotBlank) }
                .joinToString(", ").takeIf { settings.showPeopleDesc && it.isNotEmpty() },
            tags = asset.tags.orEmpty().mapNotNull { it.name?.takeIf(String::isNotBlank) }
                .joinToString(", ").takeIf { settings.showTagsDesc && it.isNotEmpty() },
            location = FrameFormat.formatLocation(settings.imageLocationFormat, exif)
                .takeIf { settings.showImageLocation && it.isNotEmpty() },
        )
    }

    private fun downloadImage(asset: AssetDto): ByteArray {
        val request = Request.Builder().url(api.assetUrl(asset.id, asset.type ?: "image")).build()
        return api.http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            response.body.bytes()
        }
    }

    /** Decodes an image no larger than needed to cover [targetW]x[targetH], upright. */
    private fun decodeImage(asset: AssetDto, bytes: ByteArray, targetW: Int, targetH: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("Undecodable image ${asset.id}")
        val orientation = readExifOrientation(bytes)
        // Compare in display orientation: a 90° photo is stored with width and height swapped
        val quarterTurn = orientation in QUARTER_TURN_ORIENTATIONS
        val srcW = if (quarterTurn) bounds.outHeight else bounds.outWidth
        val srcH = if (quarterTurn) bounds.outWidth else bounds.outHeight
        // Leave headroom for the zoom effect (up to 1.35x)
        val needW = max(1, (targetW * 1.2f).toInt())
        val needH = max(1, (targetH * 1.2f).toInt())
        var sample = 1
        while (srcW / (sample * 2) >= needW && srcH / (sample * 2) >= needH) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: error("Undecodable image ${asset.id}")
        // Browsers honour the EXIF orientation of the served preview; BitmapFactory doesn't
        val oriented = applyExifOrientation(decoded, orientation)
        oriented.prepareToDraw()
        return oriented
    }

    private fun readExifOrientation(bytes: ByteArray): Int = try {
        ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(270f)
            else -> return bitmap
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    private class HttpStatusException(val code: Int) : Exception("HTTP $code")

    private fun describe(e: Exception, fallback: String): String {
        val code = when (e) {
            is HttpException -> e.code()
            is HttpStatusException -> e.code
            else -> null
        }
        return when (code) {
            401, 403 -> "The server rejected the authorization secret."
            null -> "$fallback (${e.message ?: e.javaClass.simpleName})"
            else -> "$fallback (HTTP $code)"
        }
    }

    companion object {
        private const val TAG = "FrameController"
        private const val VIDEO_STALL_MS = 20_000L
        /** How often an offline frame checks whether the server is back. */
        private const val OFFLINE_PROBE_MS = 10_000L
        private val QUARTER_TURN_ORIENTATIONS = setOf(
            ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_TRANSVERSE, ExifInterface.ORIENTATION_ROTATE_270,
        )
    }
}
