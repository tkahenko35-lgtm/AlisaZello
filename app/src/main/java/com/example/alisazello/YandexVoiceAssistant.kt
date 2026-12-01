package com.example.alisazello

import android.content.Context
import java.io.File
import org.vosk.Model
import org.vosk.Recognizer
import java.util.Locale
import android.os.Handler
import android.os.Looper
import com.zello.channel.sdk.IncomingVoiceConfiguration
import com.zello.channel.sdk.IncomingVoiceStream
import com.zello.channel.sdk.OutgoingVoiceConfiguration
import com.zello.channel.sdk.OutgoingVoiceStream
import com.zello.channel.sdk.Session
import com.zello.channel.sdk.VoiceReceiver
import com.zello.channel.sdk.VoiceSink
import com.zello.channel.sdk.VoiceSource
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import org.json.JSONObject
import com.github.csukuangfj.piper.phonemize.piperPhonemizeInitialize
import com.github.csukuangfj.piper.phonemize.piperPhonemizeText

/**
 * Speech pipeline for Zello channel audio:
 * Incoming Zello PCM -> offline Vosk Russian STT -> GigaChat -> Piper -> Zello PCM.
 * Manual phone speech is recognized by Android, then sent to GigaChat and the same Piper/Zello output path.
 */
internal object YandexVoiceAssistant {
    // Audio delivery workers and a separate serial request pipeline: prevents overlapping STT/LLM/TTS calls from racing the dialogue state.
    private val worker = Executors.newFixedThreadPool(3)
    private val requestWorker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private const val TARGET_RATE = 16000
    private data class ReplyItem(
        val session: Session,
        val audio: ShortArray,
        val attempts: Int = 0,
        val onDiagnostic: (String) -> Unit = {},
        val priority: Boolean = false
    )
    private val replyQueue = java.util.concurrent.LinkedBlockingDeque<ReplyItem>()
    private val endedSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<Session>()
    @Volatile private var replyQueueRunning = false
    @Volatile private var dialogueActive = false
    private val dialogueHistory = java.util.concurrent.ConcurrentHashMap<String, MutableList<Pair<String, String>>>()
    private const val MAX_HISTORY_TURNS = 10
    @Volatile private var offlineModel: Model? = null
    private val modelLock = Any()

    fun incomingConfiguration(
        onDiagnostic: (String) -> Unit = {},
        onAudio: (String, ShortArray, Int) -> Unit
    ): IncomingVoiceConfiguration {
        val receiver = object : VoiceReceiver {
            private val buffer = ByteArrayOutputStream()
            @Volatile private var senderName = "участник"
            @Volatile private var rate = TARGET_RATE

            override fun prepare(stream: IncomingVoiceStream, sampleRate: Int) {
                senderName = stream.sender
                rate = sampleRate
                onDiagnostic("Приёмник Zello подготовлен; частота ${sampleRate} Гц")
            }

            override fun receive(audio: ShortArray, stream: IncomingVoiceStream) {
                synchronized(buffer) {
                    if (buffer.size() == 0) onDiagnostic("Получены аудиоданные Zello; идёт накопление записи…")
                    val bytes = ByteBuffer.allocate(audio.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    audio.forEach { bytes.putShort(it) }
                    buffer.write(bytes.array())
                }
            }

            override fun onStreamStopped(stream: IncomingVoiceStream) {
                val bytes = synchronized(buffer) { buffer.toByteArray().also { buffer.reset() } }
                if (bytes.isEmpty()) {
                    onDiagnostic("Zello завершил поток, но аудиоданных не поступило")
                    return
                }
                onDiagnostic("Аудио получено: ${bytes.size} байт; отправляю на распознавание…")
                val samples = ShortArray(bytes.size / 2)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                onAudio(senderName, samples, rate)
            }
        }
        return IncomingVoiceConfiguration(receiver, true)
    }

    fun processRequest(
        context: Context,
        gigachatAuthorizationKey: String,
        sender: String,
        pcm: ShortArray,
        sampleRate: Int,
        onDiagnostic: (String) -> Unit = {},
        onReply: (String, ShortArray?) -> Unit
    ) {
        requestWorker.execute {
            try {
                onDiagnostic("Распознаю входящую речь локально (Vosk)…")
                val text = recognizeOffline(context, pcm, sampleRate)
                if (text.isBlank()) { onDiagnostic("Vosk не распознал речь."); return@execute }
                onDiagnostic("Распознано: «" + text.take(120) + "»")
                val cleaned = normalizeSpeechText(text)
                val wakeMatch = findWakeWord(cleaned)
                if (wakeMatch == null && !isMusicCommand(cleaned)) {
                    onDiagnostic("Речь распознана, но имя Ханина не найдено. Распознано: «${text.take(100)}»")
                    return@execute
                }
                dialogueActive = true
                val question = if (wakeMatch != null) {
                    cleaned.replaceRange(wakeMatch.first, wakeMatch.last + 1, " ").replace(Regex("\\s+"), " ").trim()
                } else cleaned
                if (Regex("(?i)(стоп|отбой|пока|заканчивай)").containsMatchIn(question)) {
                    dialogueActive = false
                    val phrase = "Ладно, отбой. Зови, когда опять понадоблюсь."
                    onReply(phrase, synthesize(context, phrase)); return@execute
                }
                onDiagnostic("Передаю запрос в GigaChat…")
                val answer = if (isMusicCommand(question)) UniversalMusicController.handle(context, question)
                    else GigaChatClient.ask(context, gigachatAuthorizationKey, sender, question.ifBlank { "Привет, Ханин!" })
                onDiagnostic("Синтезирую ответ…")
                onReply(answer, synthesize(context, answer))
            } catch (e: Exception) {
                onDiagnostic("Автоматическая обработка: " + safeError(e))
            }
        }
    }

    private fun normalizeSpeechText(value: String): String =
        value.lowercase(Locale.ROOT).replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ").trim()

    /** Returns the token range for a likely spoken form of "Ханин". */
    private fun findWakeWord(text: String): IntRange? {
        val tokens = Regex("[\\p{L}]+").findAll(text)
        val accepted = setOf("ханин", "ханина", "ханину", "ханином", "ханине", "ханинь", "хани", "ханя", "хэнин", "канин")
        for (match in tokens) {
            val token = match.value
            if (token in accepted || (token.length in 4..6 && editDistanceAtMostOne(token, "ханин"))) {
                return match.range
            }
        }
        return null
    }

    private fun editDistanceAtMostOne(a: String, b: String): Boolean {
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { i++; j++ } else {
                edits++
                if (edits > 1) return false
                if (a.length > b.length) i++ else if (b.length > a.length) j++ else { i++; j++ }
            }
        }
        if (i < a.length || j < b.length) edits++
        return edits <= 1
    }

    private fun recognizeOffline(context: Context, pcm: ShortArray, sampleRate: Int): String {
        val samples = resample(pcm, sampleRate, TARGET_RATE)
        val model = offlineModelFor(context)
        val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            samples.forEach { putShort(it) }
        }.array()
        val recognizer = Recognizer(model, TARGET_RATE.toFloat())
        return try {
            recognizer.acceptWaveForm(bytes, bytes.size)
            JSONObject(recognizer.finalResult).optString("text").trim()
        } finally { recognizer.close() }
    }

    private fun offlineModelFor(context: Context): Model = synchronized(modelLock) {
        offlineModel ?: run {
            val modelDir = File(context.filesDir, "vosk-model-small-ru-0.22")
            if (!File(modelDir, "am").exists()) copyAssetTree(context, "vosk-model-small-ru-0.22", modelDir)
            Model(modelDir.absolutePath).also { offlineModel = it }
        }
    }

    /** Records from the device microphone and recognizes locally with the bundled Vosk model. */
    fun startManualRecognition(
        context: Context,
        onDiagnostic: (String) -> Unit = {},
        onResult: (String?) -> Unit
    ) {
        worker.execute {
            var recorder: android.media.AudioRecord? = null
            var recognizer: Recognizer? = null
            try {
                val rate = TARGET_RATE
                val minBytes = android.media.AudioRecord.getMinBufferSize(
                    rate, android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBytes <= 0) throw IllegalStateException("AudioRecord не поддерживает запись 16 кГц")
                val bufferBytes = maxOf(minBytes, 4096)
                recorder = android.media.AudioRecord(
                    android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    rate, android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT, bufferBytes
                )
                if (recorder.state != android.media.AudioRecord.STATE_INITIALIZED)
                    throw IllegalStateException("Не удалось открыть микрофон")
                recognizer = Recognizer(offlineModelFor(context), rate.toFloat())
                onDiagnostic("Vosk слушает микрофон; говори сразу после сигнала…")
                recorder.startRecording()
                val buffer = ShortArray(2048)
                val startedAt = System.currentTimeMillis()
                var speechDetected = false
                var lastSpeechAt = startedAt
                while (System.currentTimeMillis() - startedAt < 10_000L) {
                    val count = recorder.read(buffer, 0, buffer.size)
                    if (count < 0) throw IllegalStateException("Ошибка чтения микрофона: $count")
                    if (count == 0) continue
                    var peak = 0
                    for (i in 0 until count) peak = maxOf(peak, kotlin.math.abs(buffer[i].toInt()))
                    if (peak > 420) {
                        speechDetected = true
                        lastSpeechAt = System.currentTimeMillis()
                    }
                    val pcmBytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
                        .apply { for (i in 0 until count) putShort(buffer[i]) }.array()
                    recognizer.acceptWaveForm(pcmBytes, pcmBytes.size)
                    if (speechDetected && System.currentTimeMillis() - lastSpeechAt > 1_700L) break
                }
                val result = JSONObject(recognizer.finalResult).optString("text").trim()
                if (result.isBlank()) {
                    onDiagnostic("Vosk не услышал фразу. Нажми кнопку и попробуй ещё раз.")
                    onResult(null)
                } else {
                    onDiagnostic("Распознано локально: «${result.take(100)}»")
                    onResult(result)
                }
            } catch (e: Exception) {
                onDiagnostic("Ошибка встроенного распознавания: ${safeError(e)}")
                onResult(null)
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                runCatching { recognizer?.close() }
            }
        }
    }

    private fun copyAssetTree(context: Context, assetPath: String, destination: File) {
        destination.mkdirs()
        val children = context.assets.list(assetPath) ?: emptyArray()
        for (child in children) {
            val path = assetPath + "/" + child
            val target = File(destination, child)
            val sub = context.assets.list(path) ?: emptyArray()
            if (sub.isEmpty()) {
                context.assets.open(path).use { input -> target.outputStream().use { output -> input.copyTo(output) } }
            } else copyAssetTree(context, path, target)
        }
    }

    /** Manual phone-microphone text request: GigaChat -> existing Piper -> existing Zello queue. */
    fun processTextRequest(
        context: Context,
        gigachatAuthorizationKey: String,
        sender: String,
        question: String,
        onDiagnostic: (String) -> Unit = {},
        onReply: (String, ShortArray?) -> Unit
    ) {
        requestWorker.execute {
            try {
                if (question.isBlank()) throw IllegalArgumentException("Не удалось распознать речь")
                onDiagnostic("Отправляю распознанную фразу в GigaChat…")
                val answer = if (isMusicCommand(question)) {
                    UniversalMusicController.handle(context, question)
                } else {
                    GigaChatClient.ask(context, gigachatAuthorizationKey, sender, question)
                }
                onDiagnostic("GigaChat ответил; синтезирую голос Ханина через Piper…")
                val audio = synthesize(context, answer)
                onDiagnostic("Голос Ханина готов (${audio.size} аудиосэмплов)")
                onReply(answer, audio)
            } catch (e: Exception) {
                val detail = safeError(e)
                onDiagnostic("Голосовой запрос не выполнен: $detail")
                onReply("Не получилось обработать запрос. Попробуй ещё раз.", null)
            }
        }
    }

    /** Replies are serialized. Failed/blocked streams are forcibly released so one item cannot wedge the queue. */
    private const val RETRY_INTERVAL_MS = 3_000L
    private const val MAX_AIRTIME_RETRIES = 100 // retry every 3 seconds for up to about five minutes
    private val queueLock = Any()
    @Volatile private var activeSession: Session? = null
    @Volatile private var activeStream: OutgoingVoiceStream? = null
    @Volatile private var activeWatchdog: Runnable? = null
    @Volatile private var activeCompleted: java.util.concurrent.atomic.AtomicBoolean? = null

    fun speakInChannel(
        session: Session,
        audio: ShortArray,
        priority: Boolean = false,
        onDiagnostic: (String) -> Unit = {}
    ) {
        if (audio.isEmpty()) return
        synchronized(queueLock) {
            // Manual user requests are placed ahead of waiting automatic replies.
            while (replyQueue.size >= 3) {
                if (priority) replyQueue.pollLast() else replyQueue.poll()
            }
            endedSessions.remove(session)
            val item = ReplyItem(session, audio.copyOf(), onDiagnostic = onDiagnostic, priority = priority)
            if (priority) replyQueue.addFirst(item) else replyQueue.addLast(item)
        }
        main.post { drainReplyQueue() }
    }

    /** Called by SessionListener when Zello reports a failed outgoing transmission. */
    fun onOutgoingVoiceError(session: Session, stream: OutgoingVoiceStream) {
        main.post {
            if (activeSession === session && activeStream === stream) {
                activeWatchdog?.let(main::removeCallbacks)
                runCatching { stream.stop() }
                activeCompleted?.let { finishOnce(it) }
            }
        }
    }

    /** Called on disconnect/channel replacement to discard that session's pending replies. */
    fun onSessionEnded(session: Session) {
        endedSessions.add(session)
        main.post {
            synchronized(queueLock) {
                val retained = replyQueue.filter { it.session !== session }
                replyQueue.clear()
                retained.forEach(replyQueue::addLast)
            }
            if (activeSession === session) {
                activeWatchdog?.let(main::removeCallbacks)
                runCatching { activeStream?.stop() }
                activeCompleted?.let { finishOnce(it) }
            }
        }
    }

    private fun drainReplyQueue() {
        if (replyQueueRunning) return
        val item = replyQueue.poll() ?: return
        if (endedSessions.contains(item.session)) {
            main.postDelayed({ drainReplyQueue() }, 100L)
            return
        }
        replyQueueRunning = true
        val session = item.session
        val audio = item.audio
        val onDiagnostic = item.onDiagnostic
        onDiagnostic("Ханин ожидает свободного эфира Zello; очередь передачи активна…")
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        val acquired = java.util.concurrent.atomic.AtomicBoolean(false)
        activeSession = session
        activeCompleted = completed
        val airtimeWatchdog = Runnable {
            if (!acquired.get() && !completed.get()) {
                runCatching { activeStream?.stop() }
                if (!endedSessions.contains(session) && item.attempts < MAX_AIRTIME_RETRIES) {
                    synchronized(queueLock) {
                        while (replyQueue.size >= 3) { if (item.priority) replyQueue.pollLast() else replyQueue.poll() }
                        replyQueue.addFirst(ReplyItem(session, audio, item.attempts + 1, onDiagnostic, item.priority))
                    }
                }
                finishOnce(completed)
            }
        }
        activeWatchdog = airtimeWatchdog
        main.postDelayed(airtimeWatchdog, RETRY_INTERVAL_MS)
        val source = object : VoiceSource {
            @Volatile private var cancelled = false
            override fun startProvidingAudio(sink: VoiceSink, sampleRate: Int, stream: OutgoingVoiceStream) {
                acquired.set(true)
                activeStream = stream
                onDiagnostic("Zello принял исходящий поток; отправляю аудио…")
                main.removeCallbacks(airtimeWatchdog)
                val durationWatchdog = Runnable {
                    if (!completed.get()) runCatching { stream.stop() }
                    finishOnce(completed)
                }
                activeWatchdog = durationWatchdog
                val durationMs = audio.size.toLong() * 1000L / TARGET_RATE
                main.postDelayed(durationWatchdog, (durationMs + 20_000L).coerceIn(25_000L, 90_000L))
                worker.execute {
                    try {
                        var offset = 0
                        while (!cancelled && offset < audio.size && !completed.get()) {
                            val end = minOf(offset + 320, audio.size)
                            sink.provideAudio(audio.copyOfRange(offset, end))
                            offset = end
                            Thread.sleep(20)
                        }
                    } catch (_: Exception) {
                    } finally {
                        main.post {
                            runCatching { stream.stop() }
                            main.removeCallbacks(durationWatchdog)
                            onDiagnostic("Передача голосового ответа в Zello завершена")
                            finishOnce(completed)
                        }
                    }
                }
            }
            override fun stopProvidingAudio(sink: VoiceSink) { cancelled = true }
        }
        val stream = runCatching {
            session.startVoiceMessage(OutgoingVoiceConfiguration(source, TARGET_RATE))
        }.getOrNull()
        if (stream == null) {
            onDiagnostic("Эфир Zello занят или недоступен; Ханин ждёт и повторит попытку…")
            main.removeCallbacks(airtimeWatchdog)
            if (!endedSessions.contains(session) && item.attempts < MAX_AIRTIME_RETRIES) {
                synchronized(queueLock) {
                    while (replyQueue.size >= 3) { if (item.priority) replyQueue.pollLast() else replyQueue.poll() }
                    replyQueue.addFirst(ReplyItem(session, audio, item.attempts + 1, onDiagnostic, item.priority))
                }
            }
            main.postDelayed({ finishOnce(completed) }, RETRY_INTERVAL_MS)
        } else {
            activeStream = stream
        }
    }

    private fun finishOnce(completed: java.util.concurrent.atomic.AtomicBoolean) {
        if (!completed.compareAndSet(false, true)) return
        activeWatchdog?.let(main::removeCallbacks)
        activeSession = null
        activeStream = null
        activeWatchdog = null
        activeCompleted = null
        finishReplyQueue()
    }

    private fun finishReplyQueue() {
        replyQueueRunning = false
        main.post { drainReplyQueue() }
    }

    private fun cleanForSpeech(input: String): String {
        var cleaned = input
            .replace(Regex("\\u0060{3}[^\\n]*"), " ")
            .replace(Regex("\\u0060+"), " ")
            .replace(Regex("!\\[[^]]*]\\([^)]*\\)"), " ")
            .replace(Regex("\\[([^]]+)]\\([^)]*\\)"), "$1")
            .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
            .replace(Regex("(?m)^\\s*[-+*]\\s+"), "")
            .replace(Regex("(?m)^\\s*\\d+[.)]\\s+"), "")
            .replace(Regex("(?m)^\\s*>\\s*"), "")
            .replace(Regex("[*_~]{1,3}"), "")
            .replace(Regex("\\[[^]]*]"), " ")
            .replace(Regex("[<>|{}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned
    }

    private fun synthesize(context: Context, text: String): ShortArray {
        val spokenText = cleanForSpeech(text)
        if (spokenText.isBlank()) throw IllegalStateException("После очистки текста для синтеза ничего не осталось")
        return synchronized(piperLock) {
            val engine = piperEngine ?: run {
                com.github.csukuangfj.piper.phonemize.piperPhonemizeInitialize(context.applicationContext)
                val vitsConfig = com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig(
                    model = "tts/ru_RU-dmitri-medium.onnx",
                    tokens = "tts/tokens.txt"
                )
                val config = com.k2fsa.sherpa.onnx.OfflineTtsConfig(
                    model = com.k2fsa.sherpa.onnx.OfflineTtsModelConfig(vits = vitsConfig, numThreads = 2, provider = "cpu"),
                    maxNumSentences = 1
                )
                com.k2fsa.sherpa.onnx.OfflineTts(context.assets, config).also { piperEngine = it }
            }
            val language = engine.lang().ifBlank { "ru" }
            val phonemes = com.github.csukuangfj.piper.phonemize.piperPhonemizeText(spokenText, language)
                ?: throw IllegalStateException("Piper-phonemize не смог преобразовать текст в фонемы")
            val phonemeCodepoints = try {
                Array(phonemes.numSentences) { i -> phonemes.getPhonemes(i) }
            } finally {
                phonemes.close()
            }
            val generated = engine.generateWithConfig(
                text = "",
                config = com.k2fsa.sherpa.onnx.GenerationConfig(sid = 0, speed = 0.96f, phonemeCodepoints = phonemeCodepoints)
            )
            if (generated.samples.isEmpty() || generated.sampleRate <= 0) {
                throw IllegalStateException("Piper вернул 0 сэмплов (частота " + generated.sampleRate + " Гц)")
            }
            val pcm = ShortArray(generated.samples.size) { i -> (generated.samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort() }
            resample(pcm, (generated.sampleRate * 0.90f).toInt(), TARGET_RATE)
        }
    }

    private val piperLock = Any()
    @Volatile private var piperEngine: com.k2fsa.sherpa.onnx.OfflineTts? = null

    private data class ParsedWav(val sampleRate:Int,val samples:ShortArray)

    private fun parsePcmWav(bytes:ByteArray):ParsedWav {
        if(bytes.size<12 || String(bytes,0,4,StandardCharsets.US_ASCII)!="RIFF" ||
            String(bytes,8,4,StandardCharsets.US_ASCII)!="WAVE") throw IllegalStateException("Invalid WAV header")
        var pos=12; var rate=0; var channels=0; var bits=0; var dataStart=-1; var dataSize=0
        while(pos+8<=bytes.size){
            val id=String(bytes,pos,4,StandardCharsets.US_ASCII)
            val size=ByteBuffer.wrap(bytes,pos+4,4).order(ByteOrder.LITTLE_ENDIAN).int
            if(size<0 || pos+8L+size>bytes.size) throw IllegalStateException("Invalid WAV chunk size")
            val chunk=pos+8
            if(id=="fmt " && size>=16){
                val fmt=ByteBuffer.wrap(bytes,chunk,size).order(ByteOrder.LITTLE_ENDIAN)
                val format=fmt.short.toInt() and 0xffff
                channels=fmt.short.toInt() and 0xffff
                rate=fmt.int
                fmt.int; fmt.short; bits=fmt.short.toInt() and 0xffff
                if(format!=1) throw IllegalStateException("TTS WAV is not PCM")
            } else if(id=="data"){dataStart=chunk;dataSize=size}
            pos=chunk+size+(size and 1)
        }
        if(rate<=0 || channels!=1 || bits!=16 || dataStart<0) throw IllegalStateException("Unsupported TTS WAV format")
        val usable=dataSize-dataSize%2
        val samples=ShortArray(usable/2)
        ByteBuffer.wrap(bytes,dataStart,usable).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        return ParsedWav(rate,samples)
    }

    private fun pcmWav(samples:ShortArray,rate:Int):ByteArray {
        val dataSize=samples.size*2
        val out=ByteBuffer.allocate(44+dataSize).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray());out.putInt(36+dataSize);out.put("WAVE".toByteArray())
        out.put("fmt ".toByteArray());out.putInt(16);out.putShort(1);out.putShort(1)
        out.putInt(rate);out.putInt(rate*2);out.putShort(2);out.putShort(16)
        out.put("data".toByteArray());out.putInt(dataSize);samples.forEach{out.putShort(it)}
        return out.array()
    }


    private fun resample(input: ShortArray, sourceRate: Int, targetRate: Int): ShortArray {
        if (sourceRate <= 0 || sourceRate == targetRate || input.isEmpty()) return input
        val outputSize = (input.size.toLong() * targetRate / sourceRate).toInt().coerceAtLeast(1)
        return ShortArray(outputSize) { i ->
            val position = i.toDouble() * sourceRate / targetRate
            val left = position.toInt().coerceIn(0, input.lastIndex)
            val right = (left + 1).coerceAtMost(input.lastIndex)
            val fraction = position - left
            (input[left] * (1.0 - fraction) + input[right] * fraction).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private fun isMusicCommand(text: String): Boolean =
        Regex("(?i)(включи|поставь|запусти|сыграй|воспроизведи|найди и включи|найди\\s+.{2,}|следующ|предыдущ|дальше|назад|пауза|останови|стоп музы|выключи музы|продолжи|возобнови|играй дальше|громче|тише|музык|ютуб|youtube|яндекс музы|радио|из файла|mp3)").containsMatchIn(text)


    private fun safeError(error: Exception): String =
        (error.message ?: error.javaClass.simpleName).replace(Regex("(Api-Key\\s+)\\S+"), "$1***").take(180)
}
