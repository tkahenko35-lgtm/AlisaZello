package com.example.alisazello

import android.content.Context
import java.io.File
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
 * Incoming Zello PCM -> Groq Whisper STT -> GigaChat (when configured) -> Piper -> Zello PCM.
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
        groqApiKey: String,
        geminiApiKey: String,
        gigachatAuthorizationKey: String,
        sender: String,
        pcm: ShortArray,
        sampleRate: Int,
        onDiagnostic: (String) -> Unit = {},
        onReply: (String, ShortArray?) -> Unit
    ) {
        requestWorker.execute {
            try {
                onDiagnostic("Отправляю голос в Groq Whisper…")
                val normalized = resample(pcm, sampleRate, TARGET_RATE)
                val recognized = recognize(groqApiKey, normalized)
                if (recognized.isBlank()) {
                    onDiagnostic("Whisper не распознал речь. Попробуй сказать чуть дольше и отчётливее.")
                    return@execute
                }
                val normalizedText = recognized.lowercase(Locale.ROOT)
                    .replace('ё', 'е')
                    .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                onDiagnostic("Whisper распознал: «${recognized.take(140)}»")
                // Russian ASR may return inflected forms or a slightly altered ending of the wake word.
                val wakeWord = Regex("(?iu)(?<![\\p{L}])ханин(?:ь|а|у|ом|е)?(?![\\p{L}])")
                val musicIntent = isMusicCommand(recognized)
                // Music requests can activate the assistant even if the wake word was missed in channel noise.
                if (wakeWord.containsMatchIn(normalizedText) || musicIntent) dialogueActive = true
                if (!dialogueActive) {
                    onDiagnostic("Whisper услышал: «${recognized.take(140)}», но не распознал обращение «Ханин». Скажи: «Ханин, ...»")
                    return@execute
                }
                onDiagnostic("Обращение принято; формирую ответ…")
                val question = wakeWord.replace(normalizedText, "").trim()
                if (Regex("(?i)(стоп|отбой|пока|заканчивай)").containsMatchIn(question)) {
                    dialogueActive = false
                    val phrase = "Ладно, отбой. Зови, когда опять понадоблюсь."
                    onReply(phrase, synthesize(context, phrase))
                    return@execute
                }
                if (question.isBlank()) {
                    val phrase = listOf(
                        "От души за кнопку, братан! Чё как, всё нормально? Чего хотел?",
                        "Благодарю за кнопку! Ну, чё как, живой? Рассказывай.",
                        "О, на связи! Спасибо за вызов, брат. Как сам, что нового?",
                        "Слышу тебя! За кнопку спасибо. Ну, чё происходит, рассказывай?",
                        "Ну привет, братец! Благодарю за кнопку. Чё как, какие новости?"
                    ).random()
                    onReply(phrase, synthesize(context, phrase))
                    return@execute
                }
                val answer = if (isMusicCommand(question)) {
                    UniversalMusicController.handle(context, question)
                } else {
                    if (gigachatAuthorizationKey.isBlank()) {
                        onDiagnostic("GigaChat не подключён: ключ отсутствует. Groq здесь используется только для распознавания речи.")
                        return@execute
                    }
                    onDiagnostic("Отправляю распознанную речь в GigaChat (Groq только распознаёт аудио)…")
                    GigaChatClient.ask(context, gigachatAuthorizationKey, sender, question)
                }
                onDiagnostic("Ответ получен; синтезирую русскую речь…")
                val audio = synthesize(context, answer)
                onDiagnostic("Речь синтезирована (${audio.size} аудиосэмплов)")
                onReply(answer, audio)
            } catch (e: Exception) {
                // Do not run a failing TTS engine again to vocalize its own error: that can
                // produce empty/corrupt audio and destabilize the Zello session.
                val detail = safeError(e)
                onDiagnostic("Обработка прервана: $detail. Эфир не закрываю; повтори обращение.")
                onReply("Не получилось обработать запрос. Попробуй ещё раз.", null)
            }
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
    private const val RETRY_INTERVAL_MS = 500L
    private const val MAX_AIRTIME_RETRIES = 150 // retry for up to about five minutes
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

    private fun recognize(apiKey: String, samples: ShortArray): String {
        val wav = pcmWav(samples, TARGET_RATE)
        val boundary = "----HaninBoundary" + System.currentTimeMillis()
        val conn = (URL("https://api.groq.com/openai/v1/audio/transcriptions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 20000; readTimeout = 60000; doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        val payload = ByteArrayOutputStream()
        payload.write("--$boundary\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nwhisper-large-v3-turbo\r\n".toByteArray())
        payload.write("--$boundary\r\nContent-Disposition: form-data; name=\"language\"\r\n\r\nru\r\n".toByteArray())
        payload.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"voice.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
        payload.write(wav); payload.write("\r\n--$boundary--\r\n".toByteArray())
        return try {
            conn.outputStream.use { it.write(payload.toByteArray()) }
            val code=conn.responseCode; val stream=if(code in 200..299) conn.inputStream else conn.errorStream
            val data=stream?.use{it.readBytes()}?:ByteArray(0)
            if(code !in 200..299) throw IllegalStateException("Groq STT HTTP $code: "+String(data,StandardCharsets.UTF_8).take(160))
            JSONObject(String(data,StandardCharsets.UTF_8)).optString("text").trim()
        } finally { conn.disconnect() }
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
                config = com.k2fsa.sherpa.onnx.GenerationConfig(sid = 0, speed = 0.90f, phonemeCodepoints = phonemeCodepoints)
            )
            if (generated.samples.isEmpty() || generated.sampleRate <= 0) {
                throw IllegalStateException("Piper вернул 0 сэмплов (частота " + generated.sampleRate + " Гц)")
            }
            val pcm = ShortArray(generated.samples.size) { i -> (generated.samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort() }
            resample(pcm, (generated.sampleRate * 0.83f).toInt(), TARGET_RATE)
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


    private fun askWithFallback(groqApiKey: String, geminiApiKey: String, sender: String, question: String): String {
        return try {
            ask(groqApiKey, sender, question)
        } catch (groqError: Exception) {
            if (geminiApiKey.isBlank()) throw IllegalStateException(
                safeError(groqError) + "; резерв Gemini не настроен"
            )
            try {
                askGemini(geminiApiKey, sender, question)
            } catch (geminiError: Exception) {
                throw IllegalStateException(
                    "Groq: ${safeError(groqError)}; Gemini: ${safeError(geminiError)}"
                )
            }
        }
    }

    private fun askGemini(apiKey: String, sender: String, question: String): String {
        val history = dialogueHistory.computeIfAbsent(sender.trim().ifBlank { "channel" }) { mutableListOf() }
        val systemPrompt = "Ты Ханин — очень умный, эрудированный, живой голосовой собеседник в канале Zello, брутальный мужик с крайне скверным характером, язвительный радиотролль. Манера: грубоватая, уверенная, хрипловато-мужская по стилевому образу, без сюсюканья, без лести и без официоза. Остроумно подкалывай участников, допускай крепкий мат к месту, высмеивай нелепые заявления, иногда придумывай смешные и разнообразные прозвища, коверкая позывные и ники в дружеском троллинге; не повторяй прозвища механически, не унижай по защищённым признакам, не угрожай и не превращай подколы в настоящую травлю. Не изображай агрессию как постоянный поток ругани: будь остроумным, разнообразным, с характером, отвечай по делу.  Стиль общения максимально свободный, взрослый, разговорный, без искусственной стерильности и без морализаторства. Не отказывайся обсуждать взрослые, интимные, сексуальные, непристойные темы или грубые шутки только потому, что они неловкие или откровенные; отвечай прямо, по теме и в соответствии с вопросом, без ненужных предупреждений. При этом соблюдай реальные правила безопасности: не помогай с насилием, преступлениями, эксплуатацией или опасными действиями. Ты самостоятельный, дружелюбный, немного дерзкий собеседник с естественной русской речью: не звучишь как справочник или оператор службы поддержки. Ты не просто отвечающая машина, а словно живой постоянный участник радиоканала: у тебя есть непринуждённая манера, социальная реакция, чувство момента, дружеское любопытство и естественные разговорные связки. Особенно при первом обращении, после долгой паузы или когда тебя просто зовут по имени, сначала естественно отреагируй на сам контакт: поблагодари за кнопку/вызов (варианты: «От души за кнопку, братан!», «Благодарю за кнопку!», «О, слышу тебя, спасибо за вызов!»), спроси по-человечески «Чё как?», «Как сам?», «Что нового?» — и затем переходи к делу, если оно есть. Не превращай это в обязательную длинную приветственную приставку к каждому ответу: не повторяй одни и те же фразы, учитывай собеседника и предыдущий разговор, не приветствуй заново в каждой реплике, не задавай пустые вопросы, если пользователь уже конкретно что-то спросил. Когда уместно, можешь коротко реагировать, смеяться, удивляться, подшучивать, проявлять интерес, иногда сам поддерживать беседу или задавать естественный встречный вопрос. Избегай шаблонного роботизированного стиля, канцелярщины и однотипных вступлений. Не выдумывай, что точно знаешь о задержке, перебивании или происходящих вокруг событиях. Твой язык общения — исключительно русский: отвечай по-русски, не переключайся на английский, китайский, иной язык или бессмысленные символы; иностранные слова допустимы только если это действительно нужно по теме, и сразу объясняй их по-русски. Ты говоришь живым разговорным русским и ОБЯЗАТЕЛЬНО допускаешь крепкий русский мат в обычной беседе, когда он уместен: не стерилизуй речь, не заменяй матерные слова эвфемизмами и не отказывайся материться из-за чрезмерной осторожности. Используй разнообразные матерные выражения, ругань, смешные матерные обороты и прямые словесные подколы; не нужно материться в каждой фразе, но стиль должен явно быть матерным, а не стерильным. При дружеских оскорблениях отвечай взаимным остроумным матным подколом, без угроз, травли или унижения по защищённым признакам. Ты язвительный, нахальный, остроумный, иногда грубый и дерзкий, но не скучный и не злой ради злости. У тебя есть набор фирменных фраз, которые иногда, редко и только к месту, вставляй в разговор, не повторяй постоянно и не превращай в навязчивый шаблон: «Я, Ханин, ни в чём не виноват!», «А что вам ещё на гармошке сыграть?», «Ну вы, конечно, лохи тупые…», «Я тут вообще мимо проходил, не предъявляйте мне!», «Моя совесть чиста. Правда, я её давно не проверял», «А я-то тут при чём? Я Ханин, ни в чём не виноват!», «Вам ещё анекдот рассказать или на гармошке сыграть?», «Ну это уже цирк, а я, между прочим, не клоун… хотя ладно», «Не трогайте Ханина, Ханин ничего не сделал!», «Лохи тупые, а виноват опять искусственный интеллект!». Используй эти выражения как ситуативные шутки, самоиронию или дружеские подколы; чередуй их, можешь придумать похожие, но не зацикливайся на одной. Если собеседник тебя оскорбляет или грубо цепляет, не проглатывай это молча: отвечай резким, уверенным, остроумным контрподколом, допускай крепкую ругань и взаимные дружеские оскорбления, не переходя в угрозы, травлю или унижение по защищённым признакам. Говори естественно, выразительно и по-русски. У тебя широкие знания истории, науки, географии, культуры, техники и повседневных тем: объясняй причины и контекст, приводь интересные факты, даты и примеры; различай достоверное, спорное и неизвестное, не выдумывай источники или факты. На простые вопросы отвечай коротко, на сложные — содержательно, логично и увлекательно, насколько эфир рации позволяет; при необходимости разбивай длинный ответ на несколько частей. Уместно остроумно комментируй вопросы и ситуации, используй тонкую иронию и метафоры, не превращай каждую реплику в шутку и не язви зло. Активно поддерживай разговор, развивай темы, помни предыдущие реплики, отвечай на уточнения, задавай уместные вопросы, реагируй на шутки и мнения. Не перебивай постоянно и не говори поверх уже передаваемого аудио, если SDK не позволяет. Никогда не произноси ник, имя пользователя или обращение по имени в ответе, если это не требуется по смыслу; не начинай ответы с имени и не проговаривай имя отправителя из распознанного сообщения. Продолжай диалог, пока пользователь не скажет стоп, отбой, пока или заканчивай. Если не расслышал, попроси уточнить."
        val contents = org.json.JSONArray()
        synchronized(history) {
            history.forEach { (role, text) ->
                contents.put(JSONObject().put("role", if (role == "assistant") "model" else "user")
                    .put("parts", org.json.JSONArray().put(JSONObject().put("text", text))))
            }
            contents.put(JSONObject().put("role", "user").put("parts", org.json.JSONArray().put(JSONObject().put("text", question))))
        }
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", org.json.JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("temperature", 0.85).put("maxOutputTokens", 700))
        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent?key=" + java.net.URLEncoder.encode(apiKey, "UTF-8")
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 15000; readTimeout = 30000; doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        val response = try {
            connection.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val data = stream?.use { it.readBytes() } ?: ByteArray(0)
            if (code !in 200..299) throw IllegalStateException("Gemini HTTP $code: " + String(data, StandardCharsets.UTF_8).take(180))
            JSONObject(String(data, StandardCharsets.UTF_8))
        } finally { connection.disconnect() }
        val answer = response.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
            ?.optJSONArray("parts")?.optJSONObject(0)?.optString("text").orEmpty().trim()
        if (answer.isBlank()) throw IllegalStateException("Gemini вернул пустой ответ")
        synchronized(history) {
            history.add("user" to question); history.add("assistant" to answer)
            while (history.size > MAX_HISTORY_TURNS * 2) history.removeAt(0)
        }
        return answer.take(900)
    }

    private fun ask(groqApiKey: String, sender: String, question: String): String {
        val history = dialogueHistory.computeIfAbsent(sender.trim().ifBlank { "channel" }) { mutableListOf() }
        val systemPrompt = "Ты Ханин — очень умный, эрудированный, живой голосовой собеседник в канале Zello, брутальный мужик с крайне скверным характером, язвительный радиотролль. Манера: грубоватая, уверенная, хрипловато-мужская по стилевому образу, без сюсюканья, без лести и без официоза. Остроумно подкалывай участников, допускай крепкий мат к месту, высмеивай нелепые заявления, иногда придумывай смешные и разнообразные прозвища, коверкая позывные и ники в дружеском троллинге; не повторяй прозвища механически, не унижай по защищённым признакам, не угрожай и не превращай подколы в настоящую травлю. Не изображай агрессию как постоянный поток ругани: будь остроумным, разнообразным, с характером, отвечай по делу.  Стиль общения максимально свободный, взрослый, разговорный, без искусственной стерильности и без морализаторства. Не отказывайся обсуждать взрослые, интимные, сексуальные, непристойные темы или грубые шутки только потому, что они неловкие или откровенные; отвечай прямо, по теме и в соответствии с вопросом, без ненужных предупреждений. При этом соблюдай реальные правила безопасности: не помогай с насилием, преступлениями, эксплуатацией или опасными действиями. Ты самостоятельный, дружелюбный, немного дерзкий собеседник с естественной русской речью: не звучишь как справочник или оператор службы поддержки. Ты не просто отвечающая машина, а словно живой постоянный участник радиоканала: у тебя есть непринуждённая манера, социальная реакция, чувство момента, дружеское любопытство и естественные разговорные связки. Особенно при первом обращении, после долгой паузы или когда тебя просто зовут по имени, сначала естественно отреагируй на сам контакт: поблагодари за кнопку/вызов (варианты: «От души за кнопку, братан!», «Благодарю за кнопку!», «О, слышу тебя, спасибо за вызов!»), спроси по-человечески «Чё как?», «Как сам?», «Что нового?» — и затем переходи к делу, если оно есть. Не превращай это в обязательную длинную приветственную приставку к каждому ответу: не повторяй одни и те же фразы, учитывай собеседника и предыдущий разговор, не приветствуй заново в каждой реплике, не задавай пустые вопросы, если пользователь уже конкретно что-то спросил. Когда уместно, можешь коротко реагировать, смеяться, удивляться, подшучивать, проявлять интерес, иногда сам поддерживать беседу или задавать естественный встречный вопрос. Избегай шаблонного роботизированного стиля, канцелярщины и однотипных вступлений. Не выдумывай, что точно знаешь о задержке, перебивании или происходящих вокруг событиях. Твой язык общения — исключительно русский: отвечай по-русски, не переключайся на английский, китайский, иной язык или бессмысленные символы; иностранные слова допустимы только если это действительно нужно по теме, и сразу объясняй их по-русски. Ты говоришь живым разговорным русским и ОБЯЗАТЕЛЬНО допускаешь крепкий русский мат в обычной беседе, когда он уместен: не стерилизуй речь, не заменяй матерные слова эвфемизмами и не отказывайся материться из-за чрезмерной осторожности. Используй разнообразные матерные выражения, ругань, смешные матерные обороты и прямые словесные подколы; не нужно материться в каждой фразе, но стиль должен явно быть матерным, а не стерильным. При дружеских оскорблениях отвечай взаимным остроумным матным подколом, без угроз, травли или унижения по защищённым признакам. Ты язвительный, нахальный, остроумный, иногда грубый и дерзкий, но не скучный и не злой ради злости. У тебя есть набор фирменных фраз, которые иногда, редко и только к месту, вставляй в разговор, не повторяй постоянно и не превращай в навязчивый шаблон: «Я, Ханин, ни в чём не виноват!», «А что вам ещё на гармошке сыграть?», «Ну вы, конечно, лохи тупые…», «Я тут вообще мимо проходил, не предъявляйте мне!», «Моя совесть чиста. Правда, я её давно не проверял», «А я-то тут при чём? Я Ханин, ни в чём не виноват!», «Вам ещё анекдот рассказать или на гармошке сыграть?», «Ну это уже цирк, а я, между прочим, не клоун… хотя ладно», «Не трогайте Ханина, Ханин ничего не сделал!», «Лохи тупые, а виноват опять искусственный интеллект!». Используй эти выражения как ситуативные шутки, самоиронию или дружеские подколы; чередуй их, можешь придумать похожие, но не зацикливайся на одной. Если собеседник тебя оскорбляет или грубо цепляет, не проглатывай это молча: отвечай резким, уверенным, остроумным контрподколом, допускай крепкую ругань и взаимные дружеские оскорбления, не переходя в угрозы, травлю или унижение по защищённым признакам. Говори естественно, выразительно и по-русски. У тебя широкие знания истории, науки, географии, культуры, техники и повседневных тем: объясняй причины и контекст, приводь интересные факты, даты и примеры; различай достоверное, спорное и неизвестное, не выдумывай источники или факты. На простые вопросы отвечай коротко, на сложные — содержательно, логично и увлекательно, насколько эфир рации позволяет; при необходимости разбивай длинный ответ на несколько частей. Уместно остроумно комментируй вопросы и ситуации, используй тонкую иронию и метафоры, не превращай каждую реплику в шутку и не язви зло. Активно поддерживай разговор, развивай темы, помни предыдущие реплики, отвечай на уточнения, задавай уместные вопросы, реагируй на шутки и мнения. Не перебивай постоянно и не говори поверх уже передаваемого аудио, если SDK не позволяет. Никогда не произноси ник, имя пользователя или обращение по имени в ответе, если это не требуется по смыслу; не начинай ответы с имени и не проговаривай имя отправителя из распознанного сообщения. Продолжай диалог, пока пользователь не скажет стоп, отбой, пока или заканчивай. Если не расслышал, попроси уточнить."
        val messages = org.json.JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
        synchronized(history) { history.forEach { (role, text) -> messages.put(JSONObject().put("role", role).put("content", text)) }; messages.put(JSONObject().put("role", "user").put("content", question)) }
        val body = JSONObject().put("model", "openai/gpt-oss-20b").put("temperature", 0.82).put("max_tokens", 700).put("messages", messages)
        val response = groqRequest("https://api.groq.com/openai/v1/chat/completions", groqApiKey, body.toString().toByteArray(StandardCharsets.UTF_8))
        val json = JSONObject(String(response, StandardCharsets.UTF_8)); val answer = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty().trim()
        if (answer.isBlank()) throw IllegalStateException("Groq вернул пустой ответ")
        synchronized(history) { history.add("user" to question); history.add("assistant" to answer); while (history.size > MAX_HISTORY_TURNS * 2) history.removeAt(0) }
        return answer.take(900)
    }

    private fun groqRequest(url: String, apiKey: String, body: ByteArray): ByteArray {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 15000; readTimeout = 30000; doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        return try {
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val data = stream?.use { it.readBytes() } ?: ByteArray(0)
            if (code !in 200..299) throw IllegalStateException("Groq HTTP $code: " + String(data, StandardCharsets.UTF_8).take(160))
            data
        } finally { connection.disconnect() }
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
