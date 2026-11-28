package com.example.alisazello

import com.zello.channel.sdk.OutgoingVoiceConfiguration
import com.zello.channel.sdk.OutgoingVoiceStream
import com.zello.channel.sdk.Session
import com.zello.channel.sdk.VoiceSink
import com.zello.channel.sdk.VoiceSource
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Bridges captured media PCM to Zello. Queue is bounded to prevent latency/memory growth. */
internal class MusicRelay(private val projection: android.media.projection.MediaProjection) {
    private val queue = ArrayBlockingQueue<ShortArray>(40)
    private val active = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private var capture: PlaybackCapture? = null
    private var stream: OutgoingVoiceStream? = null
    @Volatile private var sink: VoiceSink? = null
    @Volatile private var worker: Thread? = null

    private val source = object : VoiceSource {
        override fun startProvidingAudio(sink: VoiceSink, sampleRate: Int, stream: OutgoingVoiceStream) {
            this@MusicRelay.sink = sink
            this@MusicRelay.stream = stream
            active.set(true)
            worker = Thread({
                while (active.get()) {
                    val chunk = try { queue.take() } catch (_: InterruptedException) { break }
                    if (active.get()) {
                        val ok = runCatching { sink.provideAudio(chunk) }.isSuccess
                        if (!ok) break
                    }
                }
            }, "AlisaMusicRelay").apply { start() }
        }
        override fun stopProvidingAudio(sink: VoiceSink) {
            active.set(false)
            queue.clear()
            worker?.interrupt()
        }
    }

    fun start(session: Session): Boolean {
        if (active.get()) return true
        if (stopped.get()) return false
        val relayCapture = PlaybackCapture(projection, { pcm, rate ->
            if (active.get()) {
                val converted = resampleTo16k(pcm, rate)
                // Drop the oldest buffered audio under pressure to keep the stream near real time.
                if (!queue.offer(converted)) { queue.poll(); queue.offer(converted) }
            }
        }, {
            active.set(false)
            queue.clear()
            worker?.interrupt()
        })
        capture = relayCapture
        val outgoing = runCatching {
            session.startVoiceMessage(OutgoingVoiceConfiguration(source, 16000))
        }.getOrNull() ?: return false
        stream = outgoing
        val started = runCatching { relayCapture.start() }.getOrDefault(false)
        if (!started) {
            active.set(false)
            runCatching { outgoing.stop() }
            stream = null
            capture = null
        }
        return started
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        active.set(false)
        capture?.stop()
        capture = null
        queue.clear()
        worker?.interrupt()
        worker = null
        sink?.let { runCatching { it.stop() } }
        sink = null
        stream?.let { runCatching { it.stop() } }
        stream = null
    }

    private fun resampleTo16k(input: ShortArray, rate: Int): ShortArray {
        if (rate == 16000 || input.isEmpty() || rate <= 0) return input
        val outSize = (input.size.toLong() * 16000 / rate).toInt().coerceAtLeast(1)
        return ShortArray(outSize) { i ->
            val idx = (i.toLong() * rate / 16000).toInt().coerceIn(input.indices)
            input[idx]
        }
    }
}
