package com.folio.launcher.notebook

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/** Copy complete AAC frames, without re-encoding, even when the recorder never closed normally. */
internal fun packageAudio(source: File, destination: File) {
    val extractor = MediaExtractor()
    try {
        source.inputStream().use { extractor.setDataSource(it.fd) }
        extractor.selectTrack(0)
        val format = extractor.getTrackFormat(0)
        check(format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC)
        format.removeKey(MediaFormat.KEY_IS_ADTS)
        val muxer = MediaMuxer(destination.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val track = muxer.addTrack(format)
            muxer.start()
            val buffer = ByteBuffer.allocateDirect(16 * 1024)
            val info = MediaCodec.BufferInfo()
            var frames = 0L
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size <= 0) break
                info.set(0, size, frames * 1024_000_000L / 44100, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(track, buffer, info)
                frames++
                if (!extractor.advance()) break
            }
            check(frames > 0)
            muxer.stop()
        } finally {
            muxer.release()
        }
    } finally {
        extractor.release()
    }
}
