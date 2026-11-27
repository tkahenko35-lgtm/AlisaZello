package com.example.alisazello

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.AudioPlaybackCaptureConfiguration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjection.Callback
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures eligible app playback using Android's user-approved MediaProjection.
 * This is a standalone capture layer; it does not yet transmit to Zello.
 * The source app must permit playback capture (Android usage MEDIA).
 */
internal class PlaybackCapture(
    private val projection: MediaProjection,
    private val onPcm: (ShortArray, Int) -> Unit,
    private val onStopped: () -> Unit = {}
) {
    companion object {
        const val SAMPLE_RATE = 48000
    }

    private val running = AtomicBoolean(false)
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private val callbackHandler = Handler(Looper.getMainLooper())
    private val projectionCallback = object : Callback() {
        override fun onStop() { stop() }
    }

    fun start(): Boolean {
        if (running.get()) return true
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val bufferBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (bufferBytes <= 0) return false
        val record = runCatching {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(bufferBytes * 2)
                .build()
        }.getOrNull() ?: return false
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        recorder = record
        projection.registerCallback(projectionCallback, callbackHandler)
        running.set(true)
        record.startRecording()
        thread = Thread {
            val chunk = ShortArray((bufferBytes / 2).coerceAtLeast(1024))
            while (running.get()) {
                val count = record.read(chunk, 0, chunk.size)
                if (count > 0 && running.get()) onPcm(chunk.copyOf(count), SAMPLE_RATE)
            }
        }.apply { name = "AlisaPlaybackCapture"; start() }
        return true
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        thread = null
        runCatching { projection.unregisterCallback(projectionCallback) }
        callbackHandler.post { onStopped() }
    }
}
