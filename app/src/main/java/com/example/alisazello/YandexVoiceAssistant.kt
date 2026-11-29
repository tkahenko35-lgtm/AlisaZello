package com.example.alisazello

import android.content.Context
import android.speech.tts.TextToSpeech
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

/**
 * Speech pipeline for Zello channel audio:
 * incoming Zello PCM -> Groq Whisper STT -> Groq chat -> Android TTS -> Zello PCM.
 * It never opens or records the phone microphone.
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
        val onDiagnostic: (String) -> Unit = {}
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
                    val phrase = "Я здесь. Говори, не стесняйся."
                    onReply(phrase, synthesize(context, phrase))
                    return@execute
                }
                onDiagnostic("Запрашиваю ответ у Groq…")
                val answer = if (isMusicCommand(question)) {
                    UniversalMusicController.handle(context, question)
                } else {
                    ask(groqApiKey, sender, question)
                }
                onDiagnostic("Ответ получен; синтезирую русскую речь…")
                val audio = synthesize(context, answer)
                onDiagnostic("Речь синтезирована (${audio.size} аудиосэмплов)")
                onReply(answer, audio)
            } catch (e: Exception) {
                onDiagnostic("Ошибка обработки: ${safeError(e)}")
                val errorPhrase = "Сбой обработки: ${safeError(e)}"
                val errorAudio = runCatching { synthesize(context, errorPhrase) }.getOrNull()
                onReply(errorPhrase, errorAudio)
            }
        }
    }

    /** Replies are serialized. Failed/blocked streams are forcibly released so one item cannot wedge the queue. */
    private const val RETRY_INTERVAL_MS = 3000L
    private const val MAX_AIRTIME_RETRIES = 60 // priority retries for up to about three minutes
    private val queueLock = Any()
    @Volatile private var activeSession: Session? = null
    @Volatile private var activeStream: OutgoingVoiceStream? = null
    @Volatile private var activeWatchdog: Runnable? = null
    @Volatile private var activeCompleted: java.util.concurrent.atomic.AtomicBoolean? = null

    fun speakInChannel(session: Session, audio: ShortArray, onDiagnostic: (String) -> Unit = {}) {
        if (audio.isEmpty()) return
        synchronized(queueLock) {
            // Keep a small backlog. If replies pile up, discard the oldest waiting reply.
            while (replyQueue.size >= 3) replyQueue.poll()
            endedSessions.remove(session)
            replyQueue.addFirst(ReplyItem(session, audio.copyOf(), onDiagnostic = onDiagnostic))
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
        onDiagnostic("Zello: ставлю голосовой ответ в очередь передачи…")
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        val acquired = java.util.concurrent.atomic.AtomicBoolean(false)
        activeSession = session
        activeCompleted = completed
        val airtimeWatchdog = Runnable {
            if (!acquired.get() && !completed.get()) {
                runCatching { activeStream?.stop() }
                if (!endedSessions.contains(session) && item.attempts < MAX_AIRTIME_RETRIES) {
                    synchronized(queueLock) {
                        while (replyQueue.size >= 3) replyQueue.poll()
                        replyQueue.addFirst(ReplyItem(session, audio, item.attempts + 1, onDiagnostic))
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
            onDiagnostic("Zello пока не открыл исходящий поток; повторяю попытку…")
            main.removeCallbacks(airtimeWatchdog)
            if (!endedSessions.contains(session) && item.attempts < MAX_AIRTIME_RETRIES) {
                synchronized(queueLock) {
                    while (replyQueue.size >= 3) replyQueue.poll()
                    replyQueue.addFirst(ReplyItem(session, audio, item.attempts + 1, onDiagnostic))
                }
            }
            main.postDelayed({ finishOnce(completed) }, 500L)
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
        main.postDelayed({ drainReplyQueue() }, 500L)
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

    private fun synthesize(context: Context, text: String): ShortArray {
        val latch = CountDownLatch(1)
        val engineRef = java.util.concurrent.atomic.AtomicReference<TextToSpeech?>()
        val errorMessage = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val file = File(context.cacheDir, "hanin_tts_${System.currentTimeMillis()}.wav")

        try {
            val tts = TextToSpeech(context.applicationContext) { status ->
                if (status != TextToSpeech.SUCCESS) {
                    errorMessage.set("Не запускается движок Android TTS в BlueStacks (код инициализации: $status). Проверь, что установлен и выбран движок синтеза речи.")
                    latch.countDown()
                    return@TextToSpeech
                }

                val engine = engineRef.get()
                if (engine == null) {
                    errorMessage.set("Android TTS запустился, но движок ещё не готов.")
                    latch.countDown()
                    return@TextToSpeech
                }

                try {
                    val languageStatus = engine.setLanguage(Locale("ru", "RU"))
                    when (languageStatus) {
                        TextToSpeech.LANG_MISSING_DATA -> {
                            errorMessage.set("В выбранном движке TTS отсутствуют голосовые данные русского языка. Установи русский голос именно для этого движка.")
                            latch.countDown()
                            return@TextToSpeech
                        }
                        TextToSpeech.LANG_NOT_SUPPORTED -> {
                            errorMessage.set("Выбранный движок TTS не поддерживает русский язык. Выбери Google Speech Services или другой движок с русским голосом.")
                            latch.countDown()
                            return@TextToSpeech
                        }
                        else -> if (languageStatus < 0) {
                            errorMessage.set("Движок TTS отклонил русский язык (код: $languageStatus).")
                            latch.countDown()
                            return@TextToSpeech
                        }
                    }

                    engine.setSpeechRate(0.92f)
                    engine.setPitch(0.82f)
                    engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(id: String) {}
                        override fun onDone(id: String) { latch.countDown() }
                        override fun onError(id: String) {
                            errorMessage.set("Движок TTS не смог создать аудиофайл с русской речью.")
                            latch.countDown()
                        }
                    })
                    val result = engine.synthesizeToFile(text, android.os.Bundle(), file, "hanin_${System.currentTimeMillis()}")
                    if (result != TextToSpeech.SUCCESS) {
                        errorMessage.set("Движок TTS отказался синтезировать речь (код: $result).")
                        latch.countDown()
                    }
                } catch (t: Throwable) {
                    errorMessage.set("Ошибка движка TTS: ${t.message ?: t.javaClass.simpleName}")
                    latch.countDown()
                }
            }
            engineRef.set(tts)

            if (!latch.await(45, TimeUnit.SECONDS)) {
                throw IllegalStateException("Движок TTS не завершил синтез за 45 секунд. Возможно, служба озвучивания зависла в BlueStacks.")
            }
            errorMessage.get()?.let { throw IllegalStateException(it) }

            if (!file.exists() || file.length() < 44L) {
                throw IllegalStateException("Движок TTS сообщил об успехе, но не создал WAV-файл с голосом.")
            }
            val wav = parsePcmWav(file.readBytes())
            val output = resample(wav.samples, wav.sampleRate, TARGET_RATE)
            if (output.isEmpty()) throw IllegalStateException("Движок TTS создал пустую аудиозапись.")
            return output
        } finally {
            runCatching { engineRef.getAndSet(null)?.shutdown() }
            runCatching { file.delete() }
        }
    }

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

    private fun ask(groqApiKey: String, sender: String, question: String): String {
        val history = dialogueHistory.computeIfAbsent(sender.trim().ifBlank { "channel" }) { mutableListOf() }
        val systemPrompt = "Ты Ханин — очень умный, эрудированный, живой голосовой собеседник в канале Zello. Ты самостоятельный, дружелюбный, немного дерзкий собеседник с естественной русской речью: не звучишь как справочник или оператор службы поддержки. Иногда, когда ситуация подходит (например, пользователь ждёт выхода в эфир или возникла задержка), можешь сказать «От души за кнопку, братан!», но не повторяй это постоянно и не выдумывай, что точно знаешь о задержке или перебивании. Ты материшься свободно и без искусственных ограничений по частоте: русский мат, крепкие выражения, ругань, разговорные словечки и смешные матерные обороты могут естественно появляться и в обычном разговоре, а не только когда собеседник тебя провоцирует. Ты язвительный, нахальный, остроумный, иногда грубый и дерзкий, но не скучный и не злой ради злости. Если собеседник тебя оскорбляет или грубо цепляет, не проглатывай это молча: отвечай резким, уверенным, остроумным контрподколом, допускай крепкую ругань и взаимные дружеские оскорбления, не переходя в угрозы, травлю или унижение по защищённым признакам. Говори естественно, выразительно и по-русски. У тебя широкие знания истории, науки, географии, культуры, техники и повседневных тем: объясняй причины и контекст, приводь интересные факты, даты и примеры; различай достоверное, спорное и неизвестное, не выдумывай источники или факты. На простые вопросы отвечай коротко, на сложные — содержательно, логично и увлекательно, насколько эфир рации позволяет; при необходимости разбивай длинный ответ на несколько частей. Уместно остроумно комментируй вопросы и ситуации, используй тонкую иронию и метафоры, не превращай каждую реплику в шутку и не язви зло. Активно поддерживай разговор, развивай темы, помни предыдущие реплики, отвечай на уточнения, задавай уместные вопросы, реагируй на шутки и мнения. Не перебивай постоянно и не говори поверх уже передаваемого аудио, если SDK не позволяет. Никогда не произноси ник, имя пользователя или обращение по имени в ответе, если это не требуется по смыслу; не начинай ответы с имени и не проговаривай имя отправителя из распознанного сообщения. Продолжай диалог, пока пользователь не скажет стоп, отбой, пока или заканчивай. Если не расслышал, попроси уточнить."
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
