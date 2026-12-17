package com.folio.launcher.phone

import android.content.Context
import android.graphics.Bitmap
import android.view.PixelCopy
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * A picture of Opagent's own window right now, plus one line naming the screen. It captures only
 * this app's window through [PixelCopy] (no permission, no other app) and never stores or logs
 * the image.
 */
internal class ScreenTool(@Suppress("UNUSED_PARAMETER") app: Context) : PhoneTool {
    override val name: String = "screen"
    override val title: String = "Screen"
    override val description: String =
        "Takes a picture of what Opagent itself is showing right now (its home, pass, docket or settings) and returns it as an image with one line naming the screen. It cannot see other apps."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("additionalProperties", false)
    }
    override val needs: List<String> = emptyList()

    override suspend fun call(args: JsonObject): PhoneToolResult {
        val shot = try {
            capture()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return CAPTURE_FAILED
        }
        return when (shot) {
            null -> PhoneToolResult("Opagent is not showing right now.", isError = true)
            Capture.Failed -> CAPTURE_FAILED
            is Capture.Ok -> PhoneToolResult(
                text = "${shot.label} · ${shot.width}×${shot.height}",
                image = PhoneImage(shot.bytes, "image/jpeg"),
            )
        }
    }

    private sealed interface Capture {
        class Ok(val label: String, val width: Int, val height: Int, val bytes: ByteArray) : Capture
        data object Failed : Capture
    }

    private suspend fun capture(): Capture? {
        val snapshot = ScreenSource.snapshot() ?: return null
        val activity = snapshot.activity
        if (activity.isFinishing || activity.isDestroyed) return null
        return withContext(Dispatchers.Main.immediate) {
            val window = activity.window
            if (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) return@withContext Capture.Failed
            val decor = window.decorView
            val width = decor.width
            val height = decor.height
            if (width <= 0 || height <= 0) return@withContext null
            val bitmap = try {
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            } catch (e: Throwable) {
                return@withContext Capture.Failed
            }
            val copied = try {
                withTimeoutOrNull(COPY_TIMEOUT_MS) {
                    suspendCancellableCoroutine<Int> { continuation ->
                        PixelCopy.request(
                            window,
                            bitmap,
                            { result -> continuation.resumeWith(Result.success(result)) },
                            Handler(Looper.getMainLooper()),
                        )
                    }
                }
            } catch (e: CancellationException) {
                bitmap.recycle()
                throw e
            } catch (e: Throwable) {
                bitmap.recycle()
                return@withContext Capture.Failed
            }
            if (copied != PixelCopy.SUCCESS) {
                bitmap.recycle()
                return@withContext Capture.Failed
            }
            try {
                withContext(Dispatchers.Default) {
                    val encoded = scaleAndEncode(bitmap)
                    Capture.Ok(snapshot.label, encoded.width, encoded.height, encoded.bytes)
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    private class Encoded(val width: Int, val height: Int, val bytes: ByteArray)

    /** Scales so the longest side is at most [MAX_SIDE] and compresses to JPEG; recycles every bitmap it makes. */
    private fun scaleAndEncode(source: Bitmap): Encoded {
        val w = source.width
        val h = source.height
        val scaled = if (maxOf(w, h) > MAX_SIDE) {
            val scale = MAX_SIDE.toFloat() / maxOf(w, h)
            Bitmap.createScaledBitmap(
                source,
                (w * scale).roundToInt().coerceAtLeast(1),
                (h * scale).roundToInt().coerceAtLeast(1),
                true,
            )
        } else {
            source
        }
        try {
            val out = ByteArrayOutputStream()
            val ok = scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            if (!ok) throw IllegalStateException()
            return Encoded(scaled.width, scaled.height, out.toByteArray())
        } finally {
            if (scaled !== source && !scaled.isRecycled) scaled.recycle()
        }
    }

    private companion object {
        const val MAX_SIDE = 1280
        const val JPEG_QUALITY = 70
        const val COPY_TIMEOUT_MS = 3_000L
        val CAPTURE_FAILED = PhoneToolResult("The screen couldn't be captured.", isError = true)
    }
}
