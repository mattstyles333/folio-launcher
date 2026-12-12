package com.folio.launcher.data

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager

object FolioBuzz {
    fun play(context: Context) = vibrate(
        context,
        longArrayOf(0, 34, 42, 34),
        intArrayOf(0, 220, 0, 180),
    )

    /** Three crisp descending ticks as an answered ticket tears off the pass. */
    fun tear(context: Context) = vibrate(
        context,
        longArrayOf(0, 10, 18, 8, 18, 6),
        intArrayOf(0, 140, 0, 110, 0, 80),
    )

    /** Two-part gentle pulse for the once-a-day "Service." inbox-zero clear. */
    fun serviceClear(context: Context) = vibrate(
        context,
        longArrayOf(0, 16, 64, 24),
        intArrayOf(0, 130, 0, 180),
    )

    /** Crisp detent snap when an 800 ms approve/stop hold completes. */
    fun holdSnap(context: Context) = vibrate(
        context,
        longArrayOf(0, 14),
        intArrayOf(0, 200),
    )

    private fun vibrate(context: Context, timings: LongArray, amplitudes: IntArray) {
        runCatching {
            val vibrator = context.getSystemService(VibratorManager::class.java)?.defaultVibrator
                ?: return
            if (!vibrator.hasVibrator()) return
            val effect = VibrationEffect.createWaveform(timings, amplitudes, -1)
            if (Build.VERSION.SDK_INT >= 33) {
                vibrator.vibrate(
                    effect,
                    VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_TOUCH)
                        .build(),
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(
                    effect,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
            }
        }
    }
}
