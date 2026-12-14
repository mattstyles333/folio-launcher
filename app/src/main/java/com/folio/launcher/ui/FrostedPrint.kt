package com.folio.launcher.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max

/**
 * The frosted print (brief fp-1): the day's print, shrunk to [FROST_WIDTH] px across and box-blurred
 * three times, made once per print off the main thread. Drawn stretched to the screen under a dark
 * scrim, it is the ground of the pass and of Settings, so they carry the print's colour instead of
 * black. A 72 px image stretched bilinearly is already soft; the blur takes out the last edges, and
 * it costs nothing per frame because the bitmap is never redrawn, only composited.
 */
private const val FROST_WIDTH = 72
private const val FROST_RADIUS = 3
private const val FROST_PASSES = 3

/**
 * The brightest a frosted pixel may be, as sRGB luma out of 255. A pixel above it is scaled down
 * whole, so it keeps its hue and only loses light; a print of snow or sky becomes a dark tint of
 * itself and the pass's muted words stay readable on it, while a dark print keeps its colour.
 */
private const val FROST_LUMA_CAP = 128

/**
 * How dark the scrim over the frosted print is, top to bottom. With [FROST_LUMA_CAP], on the worst
 * case, a pure white print, [Pass] keeps PrintMute at 4.0–4.8:1 on a plate (5.5:1 on VoidBlack),
 * [FrostMute] at 4.9:1 on the counts line and PrintInk above 8:1; [Page] keeps Settings'
 * PrintInk-at-0.4 subtitles at 3.0:1, as on black (3.1:1). Real prints are darker than white.
 */
enum class FrostScrim(val top: Float, val middle: Float, val bottom: Float) {
    Pass(0.48f, 0.60f, 0.78f),
    Page(0.70f, 0.78f, 0.88f),
}

/** A ground of glass on the frosted print: tickets and row groups sit on it (brief fp-1). */
val FrostGlass = Color(0xFF0E0F12).copy(alpha = 0.55f)

/**
 * The pass's muted ink where it stands on the frost itself, off any plate (the counts line's DONE
 * and its dots, the link's quiet line, the HOLD pill, "Nothing on the pass"): PrintMute is too faint
 * there on a pale print.
 */
val FrostMute = PrintInk.copy(alpha = 0.70f)

/** The glass's hairline: PrintInk at a twelfth, so a plate has an edge on a dark print too. */
val FrostEdge = PrintInk.copy(alpha = 0.08f)

/** The plate's corners: round enough to read as glass, small enough that a row's line still meets them. */
val FrostCorner: Dp = 12.dp

/** A plate of [FrostGlass] with its hairline and [FrostCorner] corners; the content is clipped to it. */
fun Modifier.frostPlate(): Modifier {
    val shape = RoundedCornerShape(FrostCorner)
    return this
        .clip(shape)
        .background(FrostGlass)
        .border(1.dp, FrostEdge, shape)
}

/**
 * The frosted print for [photo], or null while it is being made, when there is no photo, or when
 * the photo couldn't be read (the caller draws its plain ground then). Keyed on the bitmap itself,
 * so a new print makes a new frost once and nothing else does.
 */
@Composable
fun rememberFrostedPrint(photo: ImageBitmap?): State<ImageBitmap?> =
    produceState<ImageBitmap?>(initialValue = null, photo) {
        value = photo?.let { source ->
            withContext(Dispatchers.Default) {
                runCatching { frost(source.asAndroidBitmap()).asImageBitmap() }.getOrNull()
            }
        }
    }

/**
 * The frosted ground: the frosted print graded to the ringer's [saturation] (1 full colour, 0.5
 * Vibrate, 0 Silent: the print's own grades) under the [scrim], or the old VoidBlack ground while
 * there is no frost. One image and one gradient, no layer, no per-frame work.
 */
@Composable
fun FrostedGround(
    frost: ImageBitmap?,
    saturation: Float,
    scrim: FrostScrim,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize().background(VoidBlack)) {
        if (frost == null) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Brush.verticalGradient(0f to Color(0xFF0B0C0E), 1f to VoidBlack)),
            )
            return@Box
        }
        val grade = remember(saturation) {
            if (saturation >= 0.999f) null else ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(saturation) })
        }
        Image(
            bitmap = frost,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            filterQuality = FilterQuality.Low,
            colorFilter = grade,
            modifier = Modifier.fillMaxSize(),
        )
        // Made once per scrim: the ground recomposes with the ringer's develop, frame by frame.
        val shade = remember(scrim) {
            Brush.verticalGradient(
                0f to VoidBlack.copy(alpha = scrim.top),
                0.55f to VoidBlack.copy(alpha = scrim.middle),
                1f to VoidBlack.copy(alpha = scrim.bottom),
            )
        }
        Box(Modifier.fillMaxSize().background(shade))
    }
}

/** Shrinks [source] to [FROST_WIDTH] across, then blurs it: pure pixels, no Android drawing. */
private fun frost(source: Bitmap): Bitmap {
    // A hardware bitmap can't be read back; the print is decoded in software, but stay safe.
    val readable = if (source.config == Bitmap.Config.HARDWARE) source.copy(Bitmap.Config.ARGB_8888, false) else source
    val width = FROST_WIDTH
    val height = max(1, (readable.height.toLong() * width / max(1, readable.width)).toInt())
    // Two steps, not one: a bilinear shrink reads four pixels per output, so going 16× down at
    // once samples a sixteenth of the print and a stray highlight can colour a whole patch.
    val midWidth = width * 4
    val mid = if (readable.width > midWidth * 2) {
        Bitmap.createScaledBitmap(readable, midWidth, height * 4, true)
    } else {
        readable
    }
    val small = Bitmap.createScaledBitmap(mid, width, height, true)
    if (mid !== readable && mid !== small) mid.recycle()
    val pixels = IntArray(width * height)
    small.getPixels(pixels, 0, width, 0, 0, width, height)
    if (small !== readable) small.recycle()
    val scratch = IntArray(pixels.size)
    repeat(FROST_PASSES) {
        boxBlur(pixels, scratch, width, height, horizontal = true)
        boxBlur(scratch, pixels, width, height, horizontal = false)
    }
    capLuma(pixels)
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
}

/** Scales every pixel brighter than [FROST_LUMA_CAP] down to it, all three channels alike. */
private fun capLuma(pixels: IntArray) {
    for (i in pixels.indices) {
        val p = pixels[i]
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        // Rec. 709 weights in 1/256ths (54 + 183 + 19 = 256).
        val luma = (54 * r + 183 * g + 19 * b) shr 8
        if (luma <= FROST_LUMA_CAP) continue
        pixels[i] = (0xFF shl 24) or
            ((r * FROST_LUMA_CAP / luma) shl 16) or
            ((g * FROST_LUMA_CAP / luma) shl 8) or
            (b * FROST_LUMA_CAP / luma)
    }
}

/**
 * One box-blur pass of radius [FROST_RADIUS] along one axis, from [src] into [dst], edges clamped.
 * Three passes each way are close to a Gaussian; on 72 × 156 pixels it is well under a millisecond.
 */
private fun boxBlur(src: IntArray, dst: IntArray, width: Int, height: Int, horizontal: Boolean) {
    val lines = if (horizontal) height else width
    val length = if (horizontal) width else height
    val window = FROST_RADIUS * 2 + 1
    for (line in 0 until lines) {
        var r = 0
        var g = 0
        var b = 0
        fun at(i: Int): Int {
            val clamped = i.coerceIn(0, length - 1)
            return if (horizontal) src[line * width + clamped] else src[clamped * width + line]
        }
        for (i in -FROST_RADIUS..FROST_RADIUS) {
            val p = at(i)
            r += (p shr 16) and 0xFF
            g += (p shr 8) and 0xFF
            b += p and 0xFF
        }
        for (i in 0 until length) {
            val index = if (horizontal) line * width + i else i * width + line
            dst[index] = (0xFF shl 24) or ((r / window) shl 16) or ((g / window) shl 8) or (b / window)
            val out = at(i - FROST_RADIUS)
            val inn = at(i + FROST_RADIUS + 1)
            r += ((inn shr 16) and 0xFF) - ((out shr 16) and 0xFF)
            g += ((inn shr 8) and 0xFF) - ((out shr 8) and 0xFF)
            b += (inn and 0xFF) - (out and 0xFF)
        }
    }
}
