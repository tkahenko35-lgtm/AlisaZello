package com.example.alisazello

import com.zello.channel.sdk.OutgoingVoiceConfiguration
import com.zello.channel.sdk.OutgoingVoiceStream
import com.zello.channel.sdk.Session
import com.zello.channel.sdk.VoiceSink
import com.zello.channel.sdk.VoiceSource
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Bridges captured media PCM to a long-running Zello outgoing voice stream. */
internal class MusicRelay(private val projection: android.media.projection.MediaProjection) {
    private val queue = LinkedBlockingQueue<ShortArray>()
    private val active = AtomicBoolean(false)
    private var capture: PlaybackCapture? = null
    private var stream: OutgoingVoiceStream? = null
    private var sink: VoiceSink? = null

    private val source = object : VoiceSource {
        override fun startProvidingAudio(sink: VoiceSink, sampleRate: Int, stream: OutgoingVoiceStream) {
            this@MusicRelay.sink = sink
            this@MusicRelay.stream = stream
            active.set(true)
            Thread {
                while (active.get()) {
                    val chunk = try { queue.take() } catch (_: InterruptedException) { break }
                    if (active.get()) runCatching { sink.provideAudio(chunk) }
                }
            }.apply { name = "AlisaMusicRelay"; start() }
        }
        override fun stopProvidingAudio(sink: VoiceSink) { active.set(false); queue.clear() }
    }

    fun start(session: Session): Boolean {
        if (active.get()) return true
        val relayCapture = PlaybackCapture(projection, { pcm, rate ->
            if (active.get()) queue.offer(resampleTo16k(pcm, rate))
        })
        capture = relayCapture
        val outgoing = runCatching {
            session.startVoiceMessage(OutgoingVoiceConfiguration(source, 16000))
        }.getOrNull() ?: return false
        stream = outgoing
        val started = runCatching { relayCapture.start() }.getOrDefault(false)
        if (!started) { runCatching { outgoing.stop() }; stream = null }
        return started
    }

    fun stop() {
        active.set(false)
        capture?.stop()
        capture = null
        queue.clear()
        sink?.let { runCatching { it.stop() } }
        sink = null
        stream?.let { runCatching { it.stop() } }
        stream = null
    }

    private fun resampleTo16k(input: ShortArray, rate: Int): ShortArray {
        if (rate == 16000 || input.isEmpty()) return input
        val outSize = (input.size.toLong() * 16000 / rate).toInt().coerceAtLeast(1)
        return ShortArray(outSize) { i ->
            val idx = (i.toLong() * rate / 16000).toInt().coerceIn(input.indices)
            input[idx]
        }
    }
}
