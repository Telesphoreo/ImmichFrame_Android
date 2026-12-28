package com.immichframe.immichframe.frame

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.immichframe.immichframe.R
import kotlin.random.Random
import androidx.compose.ui.composed
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import java.util.Locale
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.util.lerp

val Overpass = FontFamily(
    Font(R.font.overpass_100, FontWeight.Thin),
    Font(R.font.overpass_300, FontWeight.Light),
    Font(R.font.overpass_400, FontWeight.Normal),
    Font(R.font.overpass_600, FontWeight.SemiBold),
    Font(R.font.overpass_700, FontWeight.Bold),
)

enum class TapZone { PREVIOUS, PAUSE, NEXT }

/**
 * Root of the native frame. [onTap] is null in the screensaver, where any touch ends the dream.
 */
@Composable
fun FrameScreen(controller: FrameController, onTap: ((TapZone) -> Unit)? = null) {
    val settings by controller.settings.collectAsState()
    val slide by controller.slide.collectAsState()
    val status by controller.status.collectAsState()
    val paused by controller.paused.collectAsState()
    // Photo details opened with a long press; the slideshow holds while it's open
    var infoPane by remember { mutableStateOf<Pane?>(null) }
    var pausedBeforeInfo by remember { mutableStateOf(false) }
    fun closeInfo() {
        if (infoPane != null) {
            infoPane = null
            controller.setPaused(pausedBeforeInfo)
        }
    }
    LaunchedEffect(slide?.key) { if (infoPane != null && slide?.panes?.contains(infoPane) != true) closeInfo() }
    LaunchedEffect(infoPane) {
        // Don't leave the frame parked on the details if nobody closes them
        if (infoPane != null) {
            delay(INFO_AUTO_CLOSE_MS)
            closeInfo()
        }
    }

    val burnIn = remember(controller.config.burnInProtection) { BurnInState(controller.config.burnInProtection) }
    var driftTarget by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(burnIn) {
        if (!burnIn.drifts) return@LaunchedEffect
        while (true) {
            delay(BurnInState.DRIFT_EVERY_MS)
            // Small random step inside the drift box, never a jump across it
            fun step(v: Float) = (v + (Random.nextFloat() * 8f - 4f)).coerceIn(0f, BurnInState.MAX_DRIFT_DP)
            driftTarget = Offset(step(driftTarget.x), step(driftTarget.y))
        }
    }
    val driftX by animateFloatAsState(driftTarget.x, tween(4000), label = "driftX")
    val driftY by animateFloatAsState(driftTarget.y, tween(4000), label = "driftY")
    val drift = Offset(driftX, driftY)
    val appointments by controller.appointments.collectAsState()

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged {
                if (it.width > 0 && it.height > 0) {
                    controller.viewportWidth = it.width
                    controller.viewportHeight = it.height
                }
            }
            .then(
                if (onTap != null) Modifier.pointerInput(Unit) {
                    detectTapGestures(
                        onLongPress = { pos ->
                            val current = controller.slide.value ?: return@detectTapGestures
                            if (infoPane != null) return@detectTapGestures
                            // In splitview, show the photo that was pressed
                            val index = if (current.isSplit && pos.x > size.width / 2f) 1 else 0
                            pausedBeforeInfo = controller.paused.value
                            controller.setPaused(true)
                            infoPane = current.panes.getOrNull(index) ?: current.panes.first()
                        },
                        onTap = { pos ->
                            if (infoPane != null) {
                                closeInfo()
                                return@detectTapGestures
                            }
                            val third = size.width / 3f
                            onTap(
                                when {
                                    pos.x < third -> TapZone.PREVIOUS
                                    pos.x > third * 2 -> TapZone.NEXT
                                    else -> TapZone.PAUSE
                                }
                            )
                        },
                    )
                } else Modifier
            )
    ) {
        val s = settings
        val metrics = FrameMetrics(
            remPx = s?.baseFontPx ?: 17f,
            viewportWidthDp = maxWidth.value,
            clockScale = controller.config.clockScale,
            infoScale = controller.config.infoScale,
            density = LocalDensity.current,
            rootWidthPx = constraints.maxWidth.toFloat(),
            rootHeightPx = constraints.maxHeight.toFloat(),
        )

        if (s != null) {
            val accentTarget = slide?.panes?.firstNotNullOfOrNull { it.accent }
                ?.let { Color(it) } ?: Color(s.primaryColor)
            val accent by animateColorAsState(
                accentTarget,
                animationSpec = tween((s.transitionSeconds * 1000).toInt().coerceAtLeast(300)),
                label = "accent",
            )
            val transitionMs = (s.transitionSeconds * 1000).toInt()
            SlideStack(slide, transitionMs) { current ->
                val placement = burnIn.placementFor(current.key, appointmentsAtTop(appointments, maxWidth.value))
                SlideContent(current, s, controller, metrics, paused, placement, drift)
                if (remember(current.key) { hasBirthdayToday(current.panes) }) Confetti()
            }

            if (s.showClock) {
                val clockAtTop = slide?.let {
                    burnIn.placementFor(it.key, appointmentsAtTop(appointments, maxWidth.value)).clockAtTop
                } ?: false
                val firstPane = slide?.panes?.firstOrNull()
                val shade by animateFloatAsState(
                    (if (clockAtTop) firstPane?.clockShadeTop else firstPane?.clockShade) ?: 0f,
                    animationSpec = tween(transitionMs.coerceAtLeast(300)),
                    label = "clockShade",
                )
                // When burn-in protection moves the clock, it fades across with the photo
                androidx.compose.animation.Crossfade(
                    targetState = clockAtTop,
                    animationSpec = tween(transitionMs.coerceAtLeast(300)),
                    label = "clockPlacement",
                ) { top ->
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            Modifier
                                .align(if (top) Alignment.TopStart else Alignment.BottomStart)
                                .padding(
                                    start = drift.x.dp,
                                    top = if (top) drift.y.dp else 0.dp,
                                    bottom = if (top) 0.dp else drift.y.dp,
                                )
                                .cornerShade(shade, fromStart = true, fromTop = top)
                        ) {
                            ClockOverlay(controller, s, metrics, accent, firstPane?.blurred, slide?.isSplit == true, atTop = top)
                        }
                    }
                }
            }
            // Like the web, appointments only show on wide (lg) screens
            if (maxWidth.value >= 1024f) {
                Box(Modifier.align(Alignment.TopEnd)) {
                    AppointmentsOverlay(controller, s, metrics, accent)
                }
            }
            if (s.showProgressBar) {
                ProgressBar(controller, accent, Modifier.align(Alignment.BottomStart))
            }
        }

        StatusOverlay(status, hasSlide = slide != null, Modifier.align(Alignment.Center))
        OfflineBadge(status == FrameStatus.Offline, Modifier.align(Alignment.BottomCenter))
        TapFeedback(paused && infoPane == null, Modifier.align(Alignment.TopCenter))
        infoPane?.let { pane ->
            val color = pane.accent?.let { Color(it) } ?: Color(s?.primaryColor ?: 0xFFF5DEB3.toInt())
            InfoScreen(pane, color, onClose = ::closeInfo)
        }
    }
}

/**
 * Built-in icon for an OpenWeatherMap icon code ("01d" … "50n"), the codes the ImmichFrame
 * server reports. Replaces OWM's small, blurry 50px PNGs. Null for anything else.
 */
fun weatherIconRes(iconId: String?): Int? {
    val code = iconId?.split(',')?.firstOrNull()?.trim()?.lowercase() ?: return null
    if (!Regex("^\\d\\d[dn]$").matches(code)) return null
    val night = code.endsWith("n")
    return when (code.take(2)) {
        "01" -> if (night) R.drawable.ic_mdi_weather_night else R.drawable.ic_mdi_weather_sunny
        "02" -> if (night) R.drawable.ic_mdi_weather_night_partly_cloudy else R.drawable.ic_mdi_weather_partly_cloudy
        "03", "04" -> R.drawable.ic_mdi_weather_cloudy
        "09" -> R.drawable.ic_mdi_weather_pouring
        "10" -> if (night) R.drawable.ic_mdi_weather_rainy else R.drawable.ic_mdi_weather_partly_rainy
        "11" -> R.drawable.ic_mdi_weather_lightning_rainy
        "13" -> R.drawable.ic_mdi_weather_snowy
        "50" -> R.drawable.ic_mdi_weather_fog
        else -> null
    }
}

private const val INFO_AUTO_CLOSE_MS = 2 * 60 * 1000L

/** Appointments show at the top right on wide screens (as on the web). */
private fun appointmentsAtTop(appointments: List<AppointmentDto>, widthDp: Float) =
    appointments.isNotEmpty() && widthDp >= 1024f

/** A quiet note while the frame shows saved photos because the server can't be reached. */
@Composable
private fun OfflineBadge(visible: Boolean, modifier: Modifier) {
    AnimatedVisibility(visible = visible, enter = fadeIn(), exit = fadeOut(), modifier = modifier) {
        BasicText(
            "Offline, showing saved photos",
            style = TextStyle(
                color = Color.White.copy(alpha = 0.75f), fontFamily = Overpass,
                fontWeight = FontWeight.Normal, fontSize = 13.sp,
            ),
            modifier = Modifier
                .padding(12.dp)
                .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(50))
                .padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}

private class SlideLayer(val slide: Slide) {
    val alpha = androidx.compose.animation.core.Animatable(0f)
}

/**
 * Photos stacked with their own opacity. A normal advance uses the web client's timing: the old
 * photo fades out, then the new one fades in after the midpoint. If a skip interrupts a
 * transition, everything on screen fades out from wherever it is while the new photo fades in
 * at the same time, so a half-finished fade never snaps away or leaves a black gap.
 */
@Composable
private fun SlideStack(slide: Slide?, transitionMs: Int, content: @Composable (Slide) -> Unit) {
    val layers = remember { androidx.compose.runtime.mutableStateListOf<SlideLayer>() }
    LaunchedEffect(slide?.key) {
        val target = slide ?: return@LaunchedEffect
        if (layers.any { it.slide.key == target.key }) return@LaunchedEffect
        val half = (transitionMs / 2).coerceAtLeast(1)
        val previous = layers.toList()
        // Mid-transition if anything on screen is partly faded
        val interrupted = previous.size > 1 || previous.any { it.alpha.value < 0.999f }
        val layer = SlideLayer(target)
        layers.add(layer)
        kotlinx.coroutines.coroutineScope {
            previous.forEach { old ->
                launch {
                    // Fade out from the current opacity at the normal speed
                    old.alpha.animateTo(0f, tween((half * old.alpha.value).toInt().coerceAtLeast(1)))
                    layers.remove(old)
                }
            }
            launch {
                if (previous.isNotEmpty() && !interrupted) delay(half + 25L)
                layer.alpha.animateTo(1f, tween(half))
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        layers.forEach { layer ->
            androidx.compose.runtime.key(layer.slide.key) {
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = layer.alpha.value }) {
                    content(layer.slide)
                }
            }
        }
    }
}

/** Where the overlays sit for one slide, plus the slow drift (burn-in protection). */
data class OverlayPlacement(val clockAtTop: Boolean, val infoAtTop: Boolean)

/**
 * Burn-in protection for OLED frames. "shift": the clock and photo info drift within a small
 * box, a step every few minutes, eased over seconds so it isn't noticeable. "move": also swap
 * them between the bottom and the top every [MOVE_EVERY_MS], at a photo change so the move
 * hides in the crossfade. Placement is fixed per slide, so a photo fading out keeps its spot.
 */
class BurnInState(private val mode: String) {
    private val placements = HashMap<Long, OverlayPlacement>()
    private var atTop = false
    private var lastMove = android.os.SystemClock.uptimeMillis()

    val drifts: Boolean get() = mode == "shift" || mode == "move"

    fun placementFor(slideKey: Long, appointmentsAtTop: Boolean): OverlayPlacement =
        placements.getOrPut(slideKey) {
            if (mode == "move" && android.os.SystemClock.uptimeMillis() - lastMove >= MOVE_EVERY_MS) {
                atTop = !atTop
                lastMove = android.os.SystemClock.uptimeMillis()
            }
            if (placements.size > 8) placements.keys.sorted().take(placements.size - 8).forEach { placements.remove(it) }
            // Appointments own the top right, so the photo info stays at the bottom then
            OverlayPlacement(clockAtTop = atTop, infoAtTop = atTop && !appointmentsAtTop)
        }

    companion object {
        const val MOVE_EVERY_MS = 15 * 60 * 1000L
        const val DRIFT_EVERY_MS = 3 * 60 * 1000L
        const val MAX_DRIFT_DP = 12f
    }
}

/**
 * The web client's sizes come from Tailwind classes relative to the root font size, switching at
 * the md (768px) and lg (1024px) breakpoints. A WebView CSS px is a dp, so the same numbers apply.
 */
class FrameMetrics(
    val remPx: Float,
    val viewportWidthDp: Float,
    val clockScale: Float,
    val infoScale: Float,
    private val density: Density,
    val rootWidthPx: Float = 0f,
    val rootHeightPx: Float = 0f,
) {
    /** Where pane [index] sits on screen (root coordinates, px). */
    fun paneRect(index: Int, split: Boolean): androidx.compose.ui.geometry.Rect {
        val w = if (split) rootWidthPx / 2f else rootWidthPx
        return androidx.compose.ui.geometry.Rect(index * w, 0f, index * w + w, rootHeightPx)
    }

    private val lg = viewportWidthDp >= 1024f
    private val md = viewportWidthDp >= 768f

    // [size, line-height] in rem
    val clockDate = if (lg) 1.25f to 1.75f else 0.875f to 1.25f
    val clockTime = when {
        lg -> 6f to 6f
        md -> 3.75f to 3.75f
        else -> 2.25f to 2.5f
    }
    val clockWeather = when {
        lg -> 1.875f to 2.25f
        md -> 1.5f to 2f
        else -> 1.25f to 1.75f
    }
    val clockDesc = clockDate

    fun clockDp(rem: Float): Dp = (rem * remPx * clockScale).dp
    fun infoDp(rem: Float): Dp = (rem * remPx * infoScale).dp

    /** dp → sp that ignores the system font scale, so the frame looks like the web page. */
    fun sp(dp: Dp) = (dp.value / density.fontScale).sp

    fun shadowPx(cssPx: Float) = cssPx * density.density
}

private fun frameTextStyle(
    m: FrameMetrics,
    size: Dp,
    lineHeight: Dp,
    weight: FontWeight,
    color: Color,
    shadow: Shadow?,
) = TextStyle(
    color = color,
    fontFamily = Overpass,
    fontWeight = weight,
    fontSize = m.sp(size),
    lineHeight = m.sp(lineHeight),
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    shadow = shadow,
    textAlign = TextAlign.Center,
)

// text-shadow-sm: 2px 2px 4px rgb(0 0 0 / 0.8); text-shadow-lg: 3px 3px 6px rgb(0 0 0 / 0.5)
private fun shadowSm(m: FrameMetrics) =
    Shadow(Color.Black.copy(alpha = 0.8f), Offset(m.shadowPx(2f), m.shadowPx(2f)), m.shadowPx(4f) * 0.75f)

private fun shadowLg(m: FrameMetrics) =
    Shadow(Color.Black.copy(alpha = 0.5f), Offset(m.shadowPx(3f), m.shadowPx(3f)), m.shadowPx(6f) * 0.75f)

@Composable
private fun SlideContent(
    slide: Slide,
    settings: FrameSettings,
    controller: FrameController,
    metrics: FrameMetrics,
    paused: Boolean,
    placement: OverlayPlacement,
    drift: Offset,
) {
    if (slide.isSplit) {
        val border = Color(settings.primaryColor)
        Row(Modifier.fillMaxSize()) {
            slide.panes.forEachIndexed { index, pane ->
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .drawWithContent {
                            drawContent()
                            // border-r-2 / border-l-2 in the web layout: 2px each side of the seam
                            val w = 2.dp.toPx()
                            val x = if (index == 0) size.width - w else 0f
                            drawRect(border, topLeft = Offset(x, 0f), size = androidx.compose.ui.geometry.Size(w, size.height))
                        }
                ) {
                    PaneContent(pane, slide, settings, controller, metrics, paused, split = true, placement, drift)
                }
            }
        }
    } else {
        PaneContent(slide.panes.first(), slide, settings, controller, metrics, paused, split = false, placement, drift)
    }
}

@Composable
private fun PaneContent(
    pane: Pane,
    slide: Slide,
    settings: FrameSettings,
    controller: FrameController,
    metrics: FrameMetrics,
    paused: Boolean,
    split: Boolean,
    placement: OverlayPlacement,
    drift: Offset,
) {
    Box(Modifier.fillMaxSize().clipToBounds()) {
        if (controller.config.blurredBackground && pane.thumb != null) {
            Image(
                pane.thumb,
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                filterQuality = FilterQuality.Low,
                modifier = Modifier.fillMaxSize(),
            )
        }
        val videoUrl = slide.videoUrl
        if (videoUrl != null) {
            VideoContent(videoUrl, pane, settings, controller, paused)
        } else if (pane.image != null) {
            KenBurnsImage(pane, settings)
        }
        if (settings.showAnyInfo && !pane.info.isEmpty) {
            val top = placement.infoAtTop
            Box(
                Modifier
                    .align(if (top) Alignment.TopEnd else Alignment.BottomEnd)
                    .padding(
                        end = drift.x.dp,
                        top = if (top) drift.y.dp else 0.dp,
                        bottom = if (top) 0.dp else drift.y.dp,
                    )
                    .cornerShade(if (top) pane.infoShadeTop else pane.infoShade, fromStart = false, fromTop = top)
            ) {
                AssetInfoOverlay(
                    pane.info, settings, metrics, split, pane.accent?.let { Color(it) },
                    shadow = pane.infoShade > 0f,
                    blurred = pane.blurred,
                    paneIndex = slide.panes.indexOf(pane).coerceAtLeast(0),
                    atTop = top,
                )
            }
        }
    }
}

private const val KEN_BURNS_FRAME_MS = 33L

// CSS ease-out and ease-in-out
private val EaseOutCss = CubicBezierEasing(0f, 0f, 0.58f, 1f)
private val EaseInOutCss = CubicBezierEasing(0.42f, 0f, 0.58f, 1f)

@Composable
private fun KenBurnsImage(pane: Pane, settings: FrameSettings) {
    val image: ImageBitmap = pane.image ?: return
    val zoom = settings.imageZoom
    val pan = settings.imagePan
    var t by remember(pane) { mutableFloatStateOf(0f) }
    LaunchedEffect(pane) {
        if (!zoom && !pan) return@LaunchedEffect
        // The web animates over interval + 2s so motion never stops before the fade
        val durationMs = ((settings.intervalSeconds + 2) * 1000).toLong()
        val easing = if (zoom && !pan) EaseOutCss else EaseInOutCss
        val start = android.os.SystemClock.uptimeMillis()
        // The motion is only a few px per second, so 30 fps looks identical to 60 fps and
        // halves the redraw cost of a full-screen bitmap on slow tablets.
        while (true) {
            val linear = ((android.os.SystemClock.uptimeMillis() - start).toFloat() / durationMs).coerceIn(0f, 1f)
            t = easing.transform(linear)
            if (linear >= 1f) break
            delay(KEN_BURNS_FRAME_MS)
        }
    }
    val (startScale, endScale) = when {
        zoom && pan -> if (pane.zoomIn) 1.15f to 1.35f else 1.35f to 1.15f
        zoom -> if (pane.zoomIn) 1f to 1.3f else 1.3f to 1f
        pan -> 1.1f to 1.1f
        else -> 1f to 1f
    }
    val (panStart, panEnd) = if (!pan) Offset.Zero to Offset.Zero else when (pane.pan) {
        PanDirection.LEFT -> Offset(0.05f, 0f) to Offset(-0.05f, 0f)
        PanDirection.RIGHT -> Offset(-0.05f, 0f) to Offset(0.05f, 0f)
        PanDirection.UP -> Offset(0f, 0.05f) to Offset(0f, -0.05f)
        PanDirection.DOWN -> Offset(0f, -0.05f) to Offset(0f, 0.05f)
    }
    val origin = pane.faceOrigin?.let { TransformOrigin(it.x, it.y) } ?: TransformOrigin.Center
    Image(
        image,
        contentDescription = null,
        contentScale = if (settings.imageFill) ContentScale.Crop else ContentScale.Fit,
        filterQuality = FilterQuality.High,
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                val sc = lerp(startScale, endScale, t)
                scaleX = sc
                scaleY = sc
                transformOrigin = origin
                translationX = lerp(panStart.x, panEnd.x, t) * size.width
                translationY = lerp(panStart.y, panEnd.y, t) * size.height
            },
    )
}

@Composable
private fun VideoContent(
    url: String,
    pane: Pane,
    settings: FrameSettings,
    controller: FrameController,
    paused: Boolean,
) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            FrameVideoView(ctx, Uri.parse(url), controller.videoHeaders(), object : FrameVideoView.Listener {
                override fun onPrepared(durationMs: Long) = controller.onVideoPrepared(durationMs)
                override fun onRenderingStarted() = controller.onVideoStarted()
                override fun onEnded() = controller.onVideoEnded()
            }).apply {
                fill = settings.imageFill
                audio = settings.playAudio
                extraRotation = pane.videoRotation
            }
        },
        update = { it.paused = paused },
        onRelease = { it.release() },
    )
}

/**
 * Soft dark gradient spreading from the overlay's bottom corner, so light text stays readable
 * over bright photos. [alpha] comes from the measured brightness behind the overlay, so dark
 * photos get none and look exactly like the web client.
 */
private fun Modifier.cornerShade(alpha: Float, fromStart: Boolean, fromTop: Boolean = false): Modifier =
    if (alpha <= 0.01f) this else drawBehind {
        // Even shading over the whole overlay, feathering out past its edges. Centred a little
        // towards the screen corner, which hides the part that falls off-screen.
        val center = Offset(
            if (fromStart) size.width * 0.42f else size.width * 0.58f,
            if (fromTop) size.height * 0.44f else size.height * 0.56f,
        )
        val rx = size.width * 0.78f
        val ry = size.height * 0.82f
        scale(scaleX = 1f, scaleY = ry / rx, pivot = center) {
            drawCircle(
                Brush.radialGradient(
                    0f to Color.Black.copy(alpha = alpha),
                    0.6f to Color.Black.copy(alpha = alpha * 0.92f),
                    0.82f to Color.Black.copy(alpha = alpha * 0.45f),
                    1f to Color.Transparent,
                    center = center,
                    radius = rx,
                ),
                radius = rx,
                center = center,
            )
        }
    }

@Composable
private fun AppointmentsOverlay(controller: FrameController, settings: FrameSettings, m: FrameMetrics, accent: Color) {
    val appointments by controller.appointments.collectAsState()
    val use24Hour by controller.use24Hour.collectAsState()
    if (appointments.isEmpty()) return
    val small = frameTextStyle(m, m.clockDp(0.75f), m.clockDp(1f), FontWeight.Normal, accent, null)
        .copy(textAlign = TextAlign.Start)
    val light = small.copy(fontWeight = FontWeight.Light)
    val body = frameTextStyle(m, m.clockDp(1f), m.clockDp(1.5f), FontWeight.Normal, accent, null)
        .copy(textAlign = TextAlign.Start)
    // m-5, max-w-[20%], min-w-[10%]; cards are bg-gray-600/90 rounded-md p-3 mb-2
    Column(
        Modifier
            .padding(m.clockDp(1.25f))
            .widthIn(min = (m.viewportWidthDp * 0.10f).dp, max = (m.viewportWidthDp * 0.20f).dp)
            .width(IntrinsicSize.Max),
    ) {
        appointments.forEach { a ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = m.clockDp(0.5f))
                    .background(Color(0xE64B5563), RoundedCornerShape(m.clockDp(0.375f)))
                    .padding(m.clockDp(0.75f)),
            ) {
                BasicText(appointmentTimes(a, settings, use24Hour), style = small)
                a.summary?.let { BasicText(it, style = body) }
                a.description?.takeIf { it.isNotBlank() }?.let { BasicText(it, style = light) }
            }
        }
    }
}

/** Same rule as the web: times only for same-day events, otherwise date and time. */
private fun appointmentTimes(a: AppointmentDto, settings: FrameSettings, use24Hour: Boolean): String {
    val start = FrameFormat.parseExifDate(a.startTime) ?: return ""
    val end = FrameFormat.parseExifDate(a.endTime) ?: start
    val time = settings.clockFormat(use24Hour)
    val pattern = if (start.dayOfMonth == end.dayOfMonth) time
    else settings.clockDateFormat + " " + time
    return FrameFormat.format(start, pattern, settings.locale) + " - " +
            FrameFormat.format(end, pattern, settings.locale)
}

private fun Modifier.overlayBackground(
    style: String,
    secondary: Color,
    shape: Shape,
    gradientFromStart: Boolean,
    blurred: ImageBitmap? = null,
    paneRect: androidx.compose.ui.geometry.Rect? = null,
    fill: Boolean = true,
): Modifier = when (style) {
    "solid" -> background(secondary, shape)
    "transition" -> background(
        Brush.horizontalGradient(
            if (gradientFromStart) listOf(secondary, Color.Transparent)
            else listOf(Color.Transparent, secondary)
        )
    )
    "blur" -> if (blurred != null && paneRect != null) frosted(blurred, paneRect, fill, shape, secondary)
    else background(secondary.copy(alpha = 0.35f), shape) // e.g. videos: no still to blur
    else -> this
}

/**
 * Frosted glass like CSS backdrop-blur. Real backdrop blur needs API 31, so this draws a
 * pre-blurred copy of the photo inside the panel, lined up with where the photo sits on screen
 * (it ignores the slow zoom, which the blur hides).
 */
private fun Modifier.frosted(
    blurred: ImageBitmap,
    paneRect: androidx.compose.ui.geometry.Rect,
    fill: Boolean,
    shape: Shape,
    tint: Color,
): Modifier = composed {
    var origin by remember { mutableStateOf(Offset.Zero) }
    onGloballyPositioned { origin = it.positionInRoot() }
        .drawBehind {
            val outline = shape.createOutline(size, layoutDirection, this)
            val path = androidx.compose.ui.graphics.Path().apply { addOutline(outline) }
            clipPath(path) {
                val bw = blurred.width.toFloat()
                val bh = blurred.height.toFloat()
                val scale = if (fill) maxOf(paneRect.width / bw, paneRect.height / bh)
                else minOf(paneRect.width / bw, paneRect.height / bh)
                val dw = bw * scale
                val dh = bh * scale
                val left = paneRect.left + (paneRect.width - dw) / 2f - origin.x
                val top = paneRect.top + (paneRect.height - dh) / 2f - origin.y
                drawImage(
                    blurred,
                    dstOffset = IntOffset(left.toInt(), top.toInt()),
                    dstSize = IntSize(dw.toInt(), dh.toInt()),
                    filterQuality = FilterQuality.Low,
                )
                drawRect(tint.copy(alpha = 0.18f))
            }
        }
}

@Composable
private fun ClockOverlay(
    controller: FrameController,
    settings: FrameSettings,
    m: FrameMetrics,
    accent: Color,
    blurred: ImageBitmap?,
    split: Boolean,
    atTop: Boolean = false,
) {
    val weather by controller.weather.collectAsState()
    val weatherIcon by controller.weatherIcon.collectAsState()
    val use24Hour by controller.use24Hour.collectAsState()
    val timePattern = remember(settings.clockFormat, use24Hour) { settings.clockFormat(use24Hour) }
    var now by remember { mutableStateOf(ZonedDateTime.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = ZonedDateTime.now()
            delay(1000L - System.currentTimeMillis() % 1000L)
        }
    }
    val radius = m.clockDp(1f)
    val pad = m.clockDp(0.75f)
    val gap = m.clockDp(0.5f)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(IntrinsicSize.Max)
            .overlayBackground(
                settings.style, Color(settings.secondaryColor),
                if (atTop) RoundedCornerShape(bottomEnd = radius) else RoundedCornerShape(topEnd = radius),
                gradientFromStart = true,
                blurred = blurred, paneRect = m.paneRect(0, split), fill = settings.imageFill,
            )
            .padding(
                start = pad, top = pad, bottom = pad,
                end = pad + if (settings.style == "transition") m.clockDp(2.5f) else 0.dp,
            ),
    ) {
        if (controller.config.showCurrentDate) {
            Spacer(Modifier.height(gap))
            BasicText(
                FrameFormat.format(now, settings.clockDateFormat, settings.locale),
                style = frameTextStyle(
                    m, m.clockDp(m.clockDate.first), m.clockDp(m.clockDate.second),
                    // The web uses weight 100; 300 stays elegant but reads far better at a distance
                    FontWeight.Light, accent, shadowSm(m),
                ),
                softWrap = false,
            )
        }
        Spacer(Modifier.height(gap))
        BasicText(
            FrameFormat.format(now, timePattern, settings.locale),
            style = frameTextStyle(
                m, m.clockDp(m.clockTime.first), m.clockDp(m.clockTime.second),
                FontWeight.Bold, accent, shadowLg(m),
            ),
            softWrap = false,
        )
        val w = weather?.takeIf { settings.showWeather }
        if (w != null) {
            val weatherStyle = frameTextStyle(
                m, m.clockDp(m.clockWeather.first), m.clockDp(m.clockWeather.second),
                FontWeight.SemiBold, accent, shadowSm(m),
            )
            // Centered like the date, time and description above and below it
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val builtIn = weatherIconRes(w.iconId)
                if (builtIn != null) {
                    // Crisp vector icon in the text color, with the same soft shadow as the text
                    val iconSize = m.clockDp(m.clockWeather.first) * 1.15f
                    val icon = ImageVector.vectorResource(builtIn)
                    Box(Modifier.padding(end = m.clockDp(m.clockWeather.first) * 0.35f)) {
                        Image(
                            icon, contentDescription = null,
                            colorFilter = ColorFilter.tint(Color.Black.copy(alpha = 0.55f)),
                            modifier = Modifier.size(iconSize).offset(x = 2.dp, y = 2.dp),
                        )
                        Image(
                            icon, contentDescription = w.description,
                            colorFilter = ColorFilter.tint(accent),
                            modifier = Modifier.size(iconSize),
                        )
                    }
                } else weatherIcon?.let {
                    // A custom icon set from the server's weatherIconUrl
                    val iconSize = (50f * m.clockScale).dp
                    Image(
                        it, contentDescription = w.description,
                        modifier = Modifier.size(iconSize).offset(y = (-4f * m.clockScale).dp),
                    )
                }
                BasicText("${w.location},", style = weatherStyle, softWrap = false)
                Spacer(Modifier.width(m.clockDp(m.clockWeather.first) * 0.25f))
                val temp = w.temperature?.let { String.format(Locale.ROOT, "%.1f°", it) } ?: ""
                BasicText(temp, style = weatherStyle, softWrap = false)
            }
            if (settings.showWeatherDescription && !w.description.isNullOrBlank()) {
                BasicText(
                    w.description,
                    style = frameTextStyle(
                        m, m.clockDp(m.clockDesc.first), m.clockDp(m.clockDesc.second),
                        FontWeight.Normal, accent, shadowSm(m),
                    ),
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun AssetInfoOverlay(
    info: PaneInfo,
    settings: FrameSettings,
    m: FrameMetrics,
    split: Boolean,
    paneAccent: Color?,
    shadow: Boolean,
    blurred: ImageBitmap?,
    paneIndex: Int,
    atTop: Boolean = false,
) {
    val color = paneAccent ?: Color(settings.primaryColor)
    val radius = m.infoDp(1f)
    // max-width: 40vw, or 22vw in splitview
    val maxText = (m.viewportWidthDp * if (split) 0.22f else 0.40f).dp
    val style = frameTextStyle(
        m, m.infoDp(1f), m.infoDp(1.5f), FontWeight.Normal, color,
        // The web has no shadow here; add one only on photos bright enough to need shading
        if (shadow) shadowSm(m) else null,
    ).copy(textAlign = TextAlign.Start)
    Column(
        modifier = Modifier
            .width(IntrinsicSize.Max)
            .overlayBackground(
                settings.style, Color(settings.secondaryColor),
                if (atTop) RoundedCornerShape(bottomStart = radius) else RoundedCornerShape(topStart = radius),
                gradientFromStart = false,
                blurred = blurred, paneRect = m.paneRect(paneIndex, split), fill = settings.imageFill,
            )
            .padding(
                start = m.infoDp(0.25f) + if (settings.style == "transition") m.infoDp(2.5f) else 0.dp,
                top = m.infoDp(0.25f), end = m.infoDp(0.25f), bottom = m.infoDp(0.25f),
            ),
    ) {
        @Composable
        fun item(icon: Int, text: String?) {
            if (text.isNullOrEmpty()) return
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(m.infoDp(0.5f)),
                modifier = Modifier.padding(horizontal = m.infoDp(0.5f), vertical = m.infoDp(0.2f)),
            ) {
                Image(
                    ImageVector.vectorResource(icon), contentDescription = null,
                    colorFilter = ColorFilter.tint(color),
                    modifier = Modifier.size(m.infoDp(1f)),
                )
                BasicText(
                    text, style = style, maxLines = 1, softWrap = false,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = maxText),
                )
            }
        }
        item(R.drawable.ic_mdi_calendar, info.date)
        item(R.drawable.ic_mdi_text, info.description)
        item(R.drawable.ic_mdi_image_album, info.albums)
        item(R.drawable.ic_mdi_account, info.people)
        item(R.drawable.ic_mdi_tag, info.tags)
        item(R.drawable.ic_mdi_map_marker, info.location)
    }
}

@Composable
private fun ProgressBar(controller: FrameController, color: Color, modifier: Modifier) {
    val timer by controller.timer.collectAsState()
    var fraction by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(timer) {
        val t = timer ?: run { fraction = 0f; return@LaunchedEffect }
        while (true) {
            val since = t.runningSinceUptime
            val elapsed = t.elapsedMs + if (since != null) android.os.SystemClock.uptimeMillis() - since else 0
            fraction = (elapsed.toFloat() / t.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)
            if (since == null || fraction >= 1f) break
            withFrameNanos { }
        }
    }
    Canvas(modifier.fillMaxWidth().height(3.dp)) {
        drawRect(color, size = size.copy(width = size.width * fraction))
    }
}

@Composable
private fun StatusOverlay(status: FrameStatus, hasSlide: Boolean, modifier: Modifier) {
    val text = when (status) {
        FrameStatus.Connecting -> if (hasSlide) null else "Connecting…"
        FrameStatus.Ready, FrameStatus.Offline -> null
        is FrameStatus.Error -> status.message
    } ?: return
    BasicText(
        text,
        style = TextStyle(
            color = Color.White.copy(alpha = 0.85f), fontFamily = Overpass,
            fontWeight = FontWeight.Normal, fontSize = 18.sp, textAlign = TextAlign.Center,
        ),
        modifier = modifier
            .padding(24.dp)
            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
            .padding(horizontal = 20.dp, vertical = 12.dp),
    )
}

/** Shows "Paused" while paused, replacing the old toasts. */
@Composable
private fun TapFeedback(paused: Boolean, modifier: Modifier) {
    AnimatedVisibility(visible = paused, enter = fadeIn(), exit = fadeOut(), modifier = modifier) {
        BasicText(
            "Paused",
            style = TextStyle(
                color = Color.White, fontFamily = Overpass, fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
            ),
            modifier = Modifier
                .padding(top = 20.dp)
                .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(50))
                .padding(horizontal = 18.dp, vertical = 8.dp),
        )
    }
}
