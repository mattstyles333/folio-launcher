package com.folio.launcher.notebook

import android.content.Context
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.compose.runtime.*
import com.folio.launcher.data.FolioBuzz
import java.io.File

/** Main thread only. Release, pause, disposal and MediaRecorder callbacks can race to stop. */
internal class NotesRecorder(private val context: Context, private val queue: NotesOutbox) {
    private var device: MediaRecorder? = null
    private lateinit var file: File
    private var startMs = 0L
    var active by mutableStateOf(false)
        private set
    var message by mutableStateOf("")

    fun start() {
        if (active) return
        message = ""
        file = runCatching { queue.begin() }.getOrElse {
            message = "Couldn’t start recording"
            return
        }
        try {
            val mic = MediaRecorder(context)
            device = mic
            mic.setAudioSource(MediaRecorder.AudioSource.MIC)
            // ADTS frames survive process death without a final MP4 index. Mux on upload.
            mic.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
            mic.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mic.setAudioChannels(1)
            mic.setAudioSamplingRate(44100)
            mic.setAudioEncodingBitRate(64000)
            mic.setMaxDuration(600_000)
            mic.setOutputFile(file)
            mic.setOnInfoListener { source, what, _ ->
                if (source === device && what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) stop()
            }
            mic.setOnErrorListener { source, _, _ -> if (source === device) stop() }
            mic.prepare()
            mic.start()
            startMs = SystemClock.elapsedRealtime()
            active = true
            runCatching { FolioBuzz.play(context) }
        } catch (_: Exception) {
            runCatching { device?.release() }
            device = null
            file.delete()
            queue.finish()
            message = "Couldn’t start the microphone"
        }
    }

    fun stop() {
        val mic = device ?: return
        device = null
        val short = SystemClock.elapsedRealtime() - startMs < 1000
        val stopped = runCatching { mic.stop() }.isSuccess
        runCatching { mic.release() }
        active = false
        if (short) {
            file.delete()
            message = "Hold for at least a second"
        } else if (!stopped) message = "Recording interrupted"
        queue.finish()
        FolioBuzz.play(context)
    }
}
