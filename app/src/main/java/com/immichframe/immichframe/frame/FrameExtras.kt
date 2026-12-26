package com.immichframe.immichframe.frame

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.immichframe.immichframe.R
import java.time.LocalDate
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** Immich's public redirect service, the same link the web client's QR code uses. */
fun immichLink(assetId: String) = "https://my.immich.app/photos/$assetId"

/**
 * Photo details, opened with a long press: file, camera, description, rating, people, tags,
 * albums, and a QR code to open the photo in Immich on a phone. Mirrors the web's info overlay.
 */
@Composable
fun InfoScreen(pane: Pane, accent: Color, onClose: () -> Unit) {
    val asset = pane.asset
    val exif = asset.exifInfo
    val header = TextStyle(color = accent, fontFamily = Overpass, fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
    val body = TextStyle(color = Color.White.copy(alpha = 0.85f), fontFamily = Overpass, fontSize = 16.sp)

    @Composable
    fun Item(icon: Int, title: String?, lines: List<String> = emptyList()) {
        if (title.isNullOrBlank() && lines.isEmpty()) return
        Row(verticalAlignment = Alignment.Top, modifier = Modifier.padding(vertical = 6.dp)) {
            Image(
                ImageVector.vectorResource(icon), contentDescription = null,
                colorFilter = ColorFilter.tint(accent), modifier = Modifier.padding(top = 2.dp).size(24.dp),
            )
            Spacer(Modifier.width(14.dp))
            Column {
                if (!title.isNullOrBlank()) BasicText(title, style = header)
                lines.forEach { BasicText(it, style = body) }
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.72f)),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(48.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(32.dp),
        ) {
            Column(Modifier.widthIn(max = 520.dp)) {
                val size = exif?.fileSizeInByte?.let { String.format(Locale.ROOT, "Size: %.1f MB", it / (1024 * 1024)) }
                val dims = if (exif?.exifImageWidth != null && exif.exifImageHeight != null) {
                    "Dimensions: ${exif.exifImageWidth.toInt()} x ${exif.exifImageHeight.toInt()}"
                } else null
                Item(R.drawable.ic_mdi_file, asset.originalFileName, listOfNotNull(size, dims))
                val camera = listOfNotNull(exif?.make, exif?.model).joinToString(" ").trim()
                val settings = listOfNotNull(
                    exif?.fNumber?.let { "ƒ/${trimNumber(it)}" },
                    exif?.exposureTime?.takeIf { it.isNotBlank() }?.let { "$it s" },
                    exif?.focalLength?.let { "${trimNumber(it)} mm" },
                    exif?.iso?.let { "ISO ${it.toInt()}" },
                )
                if (camera.isNotEmpty() || settings.isNotEmpty()) {
                    Item(R.drawable.ic_mdi_camera, camera.ifEmpty { null }, listOf(settings.joinToString("  ·  ")).filter { it.isNotEmpty() })
                }
                Item(R.drawable.ic_mdi_text, exif?.description?.trim())
                exif?.rating?.takeIf { it > 0 }?.let { r ->
                    Item(R.drawable.ic_mdi_star, "Rating", listOf("★".repeat(r.toInt().coerceIn(1, 5))))
                }
                asset.people.orEmpty().mapNotNull { it.name?.takeIf(String::isNotBlank) }.takeIf { it.isNotEmpty() }
                    ?.let { Item(R.drawable.ic_mdi_account, "People", listOf(it.joinToString(", "))) }
                asset.tags.orEmpty().mapNotNull { it.name?.takeIf(String::isNotBlank) }.takeIf { it.isNotEmpty() }
                    ?.let { Item(R.drawable.ic_mdi_tag, "Tags", listOf(it.joinToString(", "))) }
                pane.albums.takeIf { it.isNotEmpty() }
                    ?.let { Item(R.drawable.ic_mdi_image_album, "Album", listOf(it.joinToString(", "))) }
                FrameFormat.formatLocation("City,State,Country", exif).takeIf { it.isNotEmpty() }
                    ?.let { Item(R.drawable.ic_mdi_map_marker, it) }
            }
            val qr = remember(asset.id) { qrBitmap(immichLink(asset.id), 512)?.asImageBitmap() }
            if (qr != null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Image(
                        qr, contentDescription = "QR code to open this photo in Immich",
                        filterQuality = FilterQuality.None,
                        modifier = Modifier
                            .size(200.dp)
                            .border(4.dp, Color.White, RoundedCornerShape(8.dp))
                            .padding(4.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    BasicText(
                        "Scan to open in Immich",
                        style = body.copy(textAlign = TextAlign.Center, color = accent),
                    )
                }
            }
        }
        Image(
            ImageVector.vectorResource(R.drawable.ic_mdi_close), contentDescription = "Close",
            colorFilter = ColorFilter.tint(accent),
            modifier = Modifier.align(Alignment.TopEnd).padding(20.dp).size(30.dp),
        )
        BasicText(
            "Tap anywhere to close",
            style = body.copy(fontSize = 13.sp, color = Color.White.copy(alpha = 0.5f)),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
        )
    }
}

private fun trimNumber(v: Double): String =
    if (v == v.toLong().toDouble()) v.toLong().toString() else String.format(Locale.ROOT, "%.1f", v)

/** A QR code with a white quiet zone, or null if encoding fails. */
fun qrBitmap(text: String, size: Int): Bitmap? = try {
    val matrix = QRCodeWriter().encode(
        text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1),
    )
    val pixels = IntArray(size * size) { i ->
        if (matrix.get(i % size, i / size)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    }
    Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
} catch (_: Exception) {
    null
}

/** True when someone named in these photos has their birthday today, like the web client. */
fun hasBirthdayToday(panes: List<Pane>): Boolean {
    val today = LocalDate.now()
    return panes.any { pane ->
        pane.asset.people.orEmpty().any { person ->
            val date = person.birthDate?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            date != null && date.month == today.month && date.dayOfMonth == today.dayOfMonth
        }
    }
}

private class Piece(
    val x: Float, val delayMs: Long, val speed: Float, val sway: Float, val phase: Float,
    val spin: Float, val color: Color, val w: Float, val h: Float,
)

/**
 * Falling confetti for birthday photos. Loops for as long as the photo is shown; pieces start
 * staggered over two seconds, as in the web client.
 */
@Composable
fun Confetti(modifier: Modifier = Modifier) {
    val colors = remember {
        listOf(0xFFF94144, 0xFFF8961E, 0xFFF9C74F, 0xFF90BE6D, 0xFF43AA8B, 0xFF577590, 0xFFB5179E)
            .map { Color(it) }
    }
    val pieces = remember {
        List(120) {
            Piece(
                x = Random.nextFloat(),
                delayMs = Random.nextLong(500, 2500),
                speed = Random.nextFloat() * 0.08f + 0.14f, // screen heights per second
                sway = Random.nextFloat() * 0.03f + 0.01f,
                phase = Random.nextFloat() * 2f * PI.toFloat(),
                spin = Random.nextFloat() * 360f + 120f,
                color = colors[Random.nextInt(colors.size)],
                w = Random.nextFloat() * 6f + 6f,
                h = Random.nextFloat() * 4f + 4f,
            )
        }
    }
    var start by remember { mutableLongStateOf(-1L) }
    var now by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            withFrameMillis { t ->
                if (start < 0) start = t
                now = t - start
            }
        }
    }
    Canvas(modifier.fillMaxSize()) {
        val density = this.density
        pieces.forEach { p ->
            val t = (now - p.delayMs) / 1000f
            if (t < 0) return@forEach
            // Loop each piece: fall from just above the top to just below the bottom
            val travel = 1.1f
            val progress = (t * p.speed) % travel - 0.05f
            val y = progress * size.height
            val x = (p.x + sin(t * 2f + p.phase) * p.sway) * size.width
            rotate(degrees = t * p.spin, pivot = Offset(x, y)) {
                drawRect(
                    p.color,
                    topLeft = Offset(x - p.w * density / 2, y - p.h * density / 2),
                    size = Size(p.w * density, p.h * density),
                )
            }
        }
    }
}
