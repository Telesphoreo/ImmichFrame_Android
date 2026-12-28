package com.immichframe.immichframe.frame

import android.graphics.Bitmap
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.scale
import java.text.SimpleDateFormat
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoField
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * What the user has switched off on this frame ("What's shown"). These only hide things: the
 * server still decides what's available. [photosOnly] hides every overlay.
 */
data class LocalVisibility(
    val photosOnly: Boolean = false,
    val clock: Boolean = true,
    val weather: Boolean = true,
    val photoDate: Boolean = true,
    val location: Boolean = true,
    val description: Boolean = true,
    val people: Boolean = true,
    val tags: Boolean = true,
    val album: Boolean = true,
)

/** Server settings with the same defaults the web client falls back to, minus local hides. */
class FrameSettings(dto: ClientSettingsDto, local: LocalVisibility = LocalVisibility()) {
    private val shown = !local.photosOnly
    val intervalSeconds: Double = (dto.interval ?: 45.0).coerceAtLeast(1.0)
    val transitionSeconds: Double = (dto.transitionDuration ?: 1.0).coerceAtLeast(0.0)
    val showClock = shown && local.clock && (dto.showClock ?: true)
    /** The web always shows weather when the server has it; this frame can turn it off. */
    val showWeather = shown && local.weather
    val clockFormat = dto.clockFormat?.takeIf { it.isNotBlank() } ?: "HH:mm:ss"

    /** [clockFormat] in the device's 12/24-hour time (Android's "Use 24-hour format"). */
    fun clockFormat(use24Hour: Boolean): String = FrameFormat.withHourCycle(clockFormat, use24Hour)
    val clockDateFormat = dto.clockDateFormat?.takeIf { it.isNotBlank() } ?: "eee, MMM d"
    val showProgressBar = shown && (dto.showProgressBar ?: false)
    val showPhotoDate = shown && local.photoDate && (dto.showPhotoDate ?: true)
    val photoDateFormat = dto.photoDateFormat?.takeIf { it.isNotBlank() } ?: "dd.MM.yyyy"
    val showImageDesc = shown && local.description && (dto.showImageDesc ?: true)
    val showPeopleDesc = shown && local.people && (dto.showPeopleDesc ?: true)
    val showTagsDesc = shown && local.tags && (dto.showTagsDesc ?: true)
    val showAlbumName = shown && local.album && (dto.showAlbumName ?: true)
    val showImageLocation = shown && local.location && (dto.showImageLocation ?: true)
    val imageLocationFormat = dto.imageLocationFormat?.takeIf { it.isNotBlank() } ?: "City,State,Country"
    val primaryColor: Int = parseCssColor(dto.primaryColor) ?: 0xFFF5DEB3.toInt()
    val secondaryColor: Int = parseCssColor(dto.secondaryColor) ?: 0xFF000000.toInt()
    val style: String = dto.style?.trim()?.lowercase(Locale.ROOT) ?: "none"
    val baseFontPx: Float = FrameFormat.cssFontSizeToPx(dto.baseFontSize)
    val showWeatherDescription = dto.showWeatherDescription ?: true
    val weatherIconUrl: String? = dto.weatherIconUrl?.takeIf { it.isNotBlank() }
    val imageZoom = dto.imageZoom ?: false
    val imagePan = dto.imagePan ?: false
    val imageFill = dto.imageFill ?: false
    val playAudio = dto.playAudio ?: false
    val splitView = dto.layout?.trim()?.lowercase(Locale.ROOT) == "splitview"
    val locale: Locale = dto.language?.takeIf { it.isNotBlank() }
        ?.let { Locale.forLanguageTag(it.replace('_', '-')) } ?: Locale.getDefault()
    /** Changes when any setting that affects the slideshow does. */
    val signature: String = dto.toString()

    val showAnyInfo: Boolean
        get() = showPhotoDate || showImageLocation || showImageDesc || showPeopleDesc ||
                showTagsDesc || showAlbumName
}

/** Accepts the CSS color forms the server config allows: #rgb, #rrggbb, #rrggbbaa, rgb()/rgba(). */
fun parseCssColor(value: String?): Int? {
    val v = value?.trim()?.lowercase(Locale.ROOT) ?: return null
    if (v.isEmpty()) return null
    try {
        if (v.startsWith("#")) {
            val hex = v.substring(1)
            return when (hex.length) {
                3 -> (0xFF shl 24) or hex.map { "$it$it" }.joinToString("").toInt(16)
                6 -> (0xFF shl 24) or hex.toInt(16)
                8 -> {
                    val rgb = hex.substring(0, 6).toInt(16)
                    val a = hex.substring(6, 8).toInt(16)
                    (a shl 24) or rgb
                }
                else -> null
            }
        }
        if (v.startsWith("rgb")) {
            val parts = v.substringAfter("(").substringBefore(")").split(',', ' ', '/')
                .filter { it.isNotBlank() }
            if (parts.size < 3) return null
            val r = parts[0].toFloat().toInt().coerceIn(0, 255)
            val g = parts[1].toFloat().toInt().coerceIn(0, 255)
            val b = parts[2].toFloat().toInt().coerceIn(0, 255)
            val a = parts.getOrNull(3)?.let {
                if (it.endsWith("%")) it.dropLast(1).toFloat() / 100f else it.toFloat()
            } ?: 1f
            return ((a.coerceIn(0f, 1f) * 255).toInt() shl 24) or (r shl 16) or (g shl 8) or b
        }
        return android.graphics.Color.parseColor(v)
    } catch (_: Exception) {
        return null
    }
}

object FrameFormat {
    /**
     * CSS font size → CSS px. In a WebView one CSS px is one dp, so callers use the result as
     * dp directly. The web client's default root size is 17px.
     */
    fun cssFontSizeToPx(css: String?): Float {
        val s = css?.trim()?.lowercase(Locale.ROOT)
        if (s.isNullOrEmpty()) return 17f
        val keyword = mapOf(
            "xx-small" to 9f, "x-small" to 10f, "small" to 13f, "medium" to 16f,
            "large" to 18f, "x-large" to 24f, "xx-large" to 32f, "xxx-large" to 48f,
        )[s]
        if (keyword != null) return keyword
        val match = Regex("^([0-9]*\\.?[0-9]+)\\s*([a-z%]*)$").find(s) ?: return 17f
        val n = match.groupValues[1].toFloatOrNull() ?: return 17f
        val px = when (match.groupValues[2]) {
            "", "px" -> n
            "pt" -> n * 96f / 72f
            "pc" -> n * 16f
            "em", "rem" -> n * 16f
            "%" -> n * 16f / 100f
            "in" -> n * 96f
            "cm" -> n * 96f / 2.54f
            "mm" -> n * 96f / 25.4f
            else -> 17f
        }
        return px.coerceIn(4f, 200f)
    }

    fun formatLocation(format: String, exif: ExifInfoDto?): String {
        if (exif == null) return ""
        return format.split(',').mapNotNull { part ->
            when (part.trim().lowercase(Locale.ROOT)) {
                "city" -> exif.city
                "state" -> exif.state
                "country" -> exif.country
                else -> null
            }?.takeIf { it.isNotBlank() }
        }.joinToString(", ")
    }

    /** EXIF dateTimeOriginal is ISO-8601 with an offset; the web shows it in local time. */
    fun parseExifDate(value: String?): ZonedDateTime? {
        if (value.isNullOrBlank()) return null
        return try {
            OffsetDateTime.parse(value).atZoneSameInstant(ZoneId.systemDefault())
        } catch (_: Exception) {
            try {
                java.time.LocalDateTime.parse(value.take(19)).atZone(ZoneId.systemDefault())
            } catch (_: Exception) {
                null
            }
        }
    }

    private val formatterCache = HashMap<Pair<String, Locale>, DateFnsFormatter>()

    /**
     * Makes a date-fns time pattern follow the device's 12/24-hour setting, whatever the server
     * used. 12-hour: hours become h (no leading zero) and an am/pm marker is added if missing,
     * so "HH:mm" and "hh:mm" both show "7:21 PM". 24-hour: hours become HH and am/pm markers
     * are dropped, so "h:mm a" shows "19:21". Quoted text is left alone; patterns without hours
     * come back as-is.
     */
    fun withHourCycle(pattern: String, use24Hour: Boolean): String {
        val out = StringBuilder()
        var hasHour = false
        var hasMarker = false
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i]
            if (c == '\'') {
                // Copy a quoted literal through unchanged; '' is an escaped quote
                val start = i++
                while (i < pattern.length) {
                    if (pattern[i] == '\'') {
                        if (i + 1 < pattern.length && pattern[i + 1] == '\'') {
                            i += 2; continue
                        }
                        i++; break
                    }
                    i++
                }
                out.append(pattern, start, i)
                continue
            }
            var j = i
            while (j < pattern.length && pattern[j] == c) j++
            when (c) {
                'H', 'k', 'h', 'K' -> {
                    out.append(if (use24Hour) "HH" else "h"); hasHour = true
                }
                'a', 'b', 'B' -> {
                    hasMarker = true
                    // Drop the marker (and the space before it) for 24-hour time
                    if (use24Hour) {
                        while (out.isNotEmpty() && out.last() == ' ') out.setLength(out.length - 1)
                    } else {
                        out.append(pattern, i, j)
                    }
                }
                else -> out.append(pattern, i, j)
            }
            i = j
        }
        if (!hasHour) return pattern
        if (use24Hour) return out.toString().trim()
        if (!hasMarker) out.append(" a")
        return out.toString()
    }

    /** Formats with a date-fns pattern, as the web client does. */
    fun format(time: ZonedDateTime, pattern: String, locale: Locale): String {
        val formatter = synchronized(formatterCache) {
            formatterCache.getOrPut(pattern to locale) { DateFnsFormatter(pattern, locale) }
        }
        return formatter.format(time)
    }

    /**
     * A heavily blurred copy of [bitmap] at a small size, for the frosted "blur" overlay style
     * (backdrop-blur needs API 31). Downscaling then box-blurring is cheap and, once scaled back
     * up with bilinear filtering, looks like CSS backdrop-blur-lg.
     */
    fun blurredCopy(bitmap: Bitmap): Bitmap? = try {
        val w = 96
        val h = (bitmap.height * w / bitmap.width.toFloat()).toInt().coerceAtLeast(1)
        val small = bitmap.scale(w, h)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        repeat(3) { boxBlur(px, w, h, 3) }
        small.setPixels(px, 0, w, 0, 0, w, h)
        small
    } catch (_: Exception) {
        null
    }

    private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(px.size)
        fun pass(src: IntArray, dst: IntArray, horizontal: Boolean) {
            val len = if (horizontal) w else h
            val lines = if (horizontal) h else w
            for (line in 0 until lines) {
                for (i in 0 until len) {
                    var a = 0; var rr = 0; var g = 0; var b = 0; var n = 0
                    for (k in -r..r) {
                        val j = (i + k).coerceIn(0, len - 1)
                        val c = if (horizontal) src[line * w + j] else src[j * w + line]
                        a += c ushr 24; rr += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF; n++
                    }
                    val out = ((a / n) shl 24) or ((rr / n) shl 16) or ((g / n) shl 8) or (b / n)
                    if (horizontal) dst[line * w + i] = out else dst[i * w + line] = out
                }
            }
        }
        pass(px, tmp, true)
        pass(tmp, px, false)
    }

    /** WCAG relative luminance of an sRGB color (0 = black, 1 = white). */
    fun luminance(color: Int): Float {
        fun lin(c: Int): Float {
            val v = c / 255f
            return if (v <= 0.04045f) v / 12.92f else Math.pow(((v + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
        }
        return 0.2126f * lin((color shr 16) and 0xFF) + 0.7152f * lin((color shr 8) and 0xFF) +
                0.0722f * lin(color and 0xFF)
    }

    /**
     * How bright the photo is behind an overlay: the 75th percentile of luminance over [region]
     * (fractions of the pane), mapped through the same crop/fit the screen uses. Bright patches
     * are what wash text out, so a high percentile beats the mean. Points that fall outside a
     * fitted image sample the blurred background (or black when it is off).
     */
    fun regionLuminance(
        image: Bitmap,
        background: Bitmap?,
        paneW: Int,
        paneH: Int,
        fill: Boolean,
        region: android.graphics.RectF,
    ): Float {
        if (paneW <= 0 || paneH <= 0) return 0f
        val bw = image.width.toFloat()
        val bh = image.height.toFloat()
        val scale = if (fill) max(paneW / bw, paneH / bh) else min(paneW / bw, paneH / bh)
        val offX = (paneW - bw * scale) / 2f
        val offY = (paneH - bh * scale) / 2f
        val samples = ArrayList<Float>(24 * 12)
        for (iy in 0 until 12) {
            for (ix in 0 until 24) {
                val vx = (region.left + (region.width()) * (ix + 0.5f) / 24f) * paneW
                val vy = (region.top + (region.height()) * (iy + 0.5f) / 12f) * paneH
                val px = ((vx - offX) / scale).toInt()
                val py = ((vy - offY) / scale).toInt()
                val color = if (px in 0 until image.width && py in 0 until image.height) {
                    image.getPixel(px, py)
                } else if (background != null) {
                    background.getPixel(
                        (vx / paneW * background.width).toInt().coerceIn(0, background.width - 1),
                        (vy / paneH * background.height).toInt().coerceIn(0, background.height - 1),
                    )
                } else {
                    0xFF000000.toInt()
                }
                samples.add(luminance(color))
            }
        }
        samples.sort()
        return samples[(samples.size * 0.75f).toInt().coerceAtMost(samples.size - 1)]
    }

    /**
     * Opacity of the dark shading needed behind text of [textColor] to reach [targetContrast]
     * against a background of luminance [backgroundLum]. 0 when the photo is already dark enough.
     */
    fun shadeFor(textColor: Int, backgroundLum: Float, targetContrast: Float = 3f, maxAlpha: Float = 0.6f): Float {
        val text = luminance(textColor)
        // Darkest background that still gives the target contrast with light text
        val wanted = (text + 0.05f) / targetContrast - 0.05f
        if (backgroundLum <= wanted || backgroundLum <= 0f) return 0f
        // Shading with black at opacity a scales the background luminance by (1 - a)
        val alpha = 1f - (wanted.coerceAtLeast(0.01f) / backgroundLum)
        return alpha.coerceIn(0f, maxAlpha)
    }

    /**
     * A light tint of the photo's strongest hue, for the optional adaptive text color.
     * Returns null for near-grey photos so the configured color is used instead.
     */
    fun adaptiveAccent(bitmap: Bitmap): Int? {
        val small = try {
            bitmap.scale(48, 48)
        } catch (_: Exception) {
            return null
        }
        val bins = DoubleArray(36)
        val hueSumX = DoubleArray(36)
        val hueSumY = DoubleArray(36)
        val hsl = FloatArray(3)
        var total = 0.0
        for (y in 0 until small.height) {
            for (x in 0 until small.width) {
                ColorUtils.colorToHSL(small.getPixel(x, y), hsl)
                val sat = hsl[1]
                val light = hsl[2]
                if (light < 0.12f || light > 0.92f || sat < 0.2f) continue
                // Favour saturated mid-tones, as they define how a photo "feels"
                val weight = sat * (1f - kotlin.math.abs(light - 0.5f) * 1.6f).coerceAtLeast(0.05f)
                val bin = ((hsl[0] / 10f).toInt()).coerceIn(0, 35)
                bins[bin] += weight.toDouble()
                val rad = Math.toRadians(hsl[0].toDouble())
                hueSumX[bin] += kotlin.math.cos(rad) * weight
                hueSumY[bin] += kotlin.math.sin(rad) * weight
                total += weight
            }
        }
        if (small !== bitmap) small.recycle()
        if (total < 48 * 48 * 0.04) return null
        // Smooth across neighbouring bins so a hue split over two bins still wins
        var best = 0
        var bestScore = -1.0
        for (i in 0 until 36) {
            val score = bins[i] + 0.5 * (bins[(i + 35) % 36] + bins[(i + 1) % 36])
            if (score > bestScore) {
                bestScore = score; best = i
            }
        }
        var hue = Math.toDegrees(kotlin.math.atan2(hueSumY[best], hueSumX[best])).toFloat()
        if (hue < 0) hue += 360f
        return ColorUtils.HSLToColor(floatArrayOf(hue, 0.72f, 0.84f))
    }
}

/**
 * Translates date-fns format tokens to java.time. The two mostly agree; the differences the web
 * client's defaults hit are handled here: ordinals (do), lowercase am/pm (aaa), ISO weekdays (i),
 * and localized formats (P, p).
 */
private class DateFnsFormatter(pattern: String, private val locale: Locale) {
    private sealed interface Part
    private data class Literal(val text: String) : Part
    private data class Fixed(val formatter: DateTimeFormatter) : Part
    private data class Custom(val fn: (ZonedDateTime) -> String) : Part

    private val parts: List<Part> = try {
        parse(pattern)
    } catch (_: Exception) {
        listOf(Custom { t -> legacy(pattern, t) })
    }

    fun format(time: ZonedDateTime): String = try {
        parts.joinToString("") { part ->
            when (part) {
                is Literal -> part.text
                is Fixed -> part.formatter.format(time)
                is Custom -> part.fn(time)
            }
        }
    } catch (_: Exception) {
        legacy(pattern = null, time = time)
    }

    private val rawPattern = pattern

    private fun legacy(pattern: String?, time: ZonedDateTime): String = try {
        SimpleDateFormat(pattern ?: rawPattern, locale).format(Date.from(time.toInstant()))
    } catch (_: Exception) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale).format(time)
    }

    private fun parse(pattern: String): List<Part> {
        val out = ArrayList<Part>()
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                c == '\'' -> {
                    // Quoted literal; '' is an escaped quote
                    val sb = StringBuilder()
                    i++
                    while (i < pattern.length) {
                        if (pattern[i] == '\'') {
                            if (i + 1 < pattern.length && pattern[i + 1] == '\'') {
                                sb.append('\''); i += 2; continue
                            }
                            i++; break
                        }
                        sb.append(pattern[i]); i++
                    }
                    if (sb.isEmpty()) sb.append('\'')
                    out.add(Literal(sb.toString()))
                }

                c.isLetter() -> {
                    var j = i
                    while (j < pattern.length && pattern[j] == c) j++
                    val count = j - i
                    // "do" = day of month with ordinal
                    if (c == 'd' && j < pattern.length && pattern[j] == 'o') {
                        out.add(Custom { t -> ordinal(t.dayOfMonth) })
                        i = j + 1
                        continue
                    }
                    out.add(token(c, count))
                    i = j
                }

                else -> {
                    out.add(Literal(c.toString())); i++
                }
            }
        }
        return out
    }

    private fun fixed(p: String) = Fixed(DateTimeFormatter.ofPattern(p, locale))

    private fun token(c: Char, n: Int): Part = when (c) {
        'a', 'b', 'B' -> when {
            n <= 2 -> fixed("a")
            n == 3 -> Custom { t -> DateTimeFormatter.ofPattern("a", locale).format(t).lowercase(locale) }
            n == 4 -> Custom { t ->
                DateTimeFormatter.ofPattern("a", locale).format(t).lowercase(locale)
                    .toCharArray().joinToString(".", postfix = ".")
            }
            else -> Custom { t -> DateTimeFormatter.ofPattern("a", locale).format(t).take(1).lowercase(locale) }
        }

        'i' -> when (n) {
            1, 2 -> Custom { t -> t.get(ChronoField.DAY_OF_WEEK).toString().padStart(n, '0') }
            3 -> fixed("EEE")
            4 -> fixed("EEEE")
            else -> fixed("EEEEE")
        }

        'P' -> Fixed(
            DateTimeFormatter.ofLocalizedDate(
                when (n) { 1 -> FormatStyle.SHORT; 2 -> FormatStyle.MEDIUM; 3 -> FormatStyle.LONG; else -> FormatStyle.FULL }
            ).withLocale(locale)
        )

        'p' -> Fixed(
            DateTimeFormatter.ofLocalizedTime(if (n == 1) FormatStyle.SHORT else FormatStyle.MEDIUM)
                .withLocale(locale)
        )

        't' -> Custom { t -> t.toEpochSecond().toString() }
        'T' -> Custom { t -> t.toInstant().toEpochMilli().toString() }
        // date-fns "R"/"r" are ISO week year / extended year
        'R' -> fixed("Y".repeat(n))
        'r' -> fixed("u".repeat(n))
        else -> fixed(c.toString().repeat(n))
    }

    private fun ordinal(n: Int): String {
        if (locale.language != "en") return "$n."
        val suffix = if (n % 100 in 11..13) "th" else when (n % 10) {
            1 -> "st"; 2 -> "nd"; 3 -> "rd"; else -> "th"
        }
        return "$n$suffix"
    }
}
