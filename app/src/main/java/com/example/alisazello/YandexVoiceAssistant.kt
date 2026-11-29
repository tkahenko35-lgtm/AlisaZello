package com.example.alisazello

import android.content.Context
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
import java.net.URLEncoder
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Speech pipeline for Zello channel audio:
 * incoming Zello PCM -> Yandex SpeechKit STT -> YandexGPT -> SpeechKit TTS -> Zello PCM.
 * It never opens or records the phone microphone.
 */
internal object YandexVoiceAssistant {
    // Audio delivery workers and a separate serial request pipeline: prevents overlapping STT/LLM/TTS calls from racing the dialogue state.
    private val worker = Executors.newFixedThreadPool(3)
    private val requestWorker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private const val TARGET_RATE = 16000
    private data class ReplyItem(val session: Session, val audio: ShortArray, val attempts: Int = 0)
    private val replyQueue = java.util.concurrent.LinkedBlockingDeque<ReplyItem>()
    private val endedSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<Session>()
    @Volatile private var replyQueueRunning = false
    @Volatile private var dialogueActive = false
    private val dialogueHistory = java.util.concurrent.ConcurrentHashMap<String, MutableList<Pair<String, String>>>()
    private const val MAX_HISTORY_TURNS = 10

    fun incomingConfiguration(onAudio: (String, ShortArray, Int) -> Unit): IncomingVoiceConfiguration {
        val receiver = object : VoiceReceiver {
            private val buffer = ByteArrayOutputStream()
            @Volatile private var senderName = "участник"
            @Volatile private var rate = TARGET_RATE

            override fun prepare(stream: IncomingVoiceStream, sampleRate: Int) {
                senderName = stream.sender
                rate = sampleRate
            }

            override fun receive(audio: ShortArray, stream: IncomingVoiceStream) {
                synchronized(buffer) {
                    val bytes = ByteBuffer.allocate(audio.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    audio.forEach { bytes.putShort(it) }
                    buffer.write(bytes.array())
                }
            }

            override fun onStreamStopped(stream: IncomingVoiceStream) {
                val bytes = synchronized(buffer) { buffer.toByteArray().also { buffer.reset() } }
                if (bytes.isEmpty()) return
                val samples = ShortArray(bytes.size / 2)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                onAudio(senderName, samples, rate)
            }
        }
        return IncomingVoiceConfiguration(receiver, true)
    }

    fun processRequest(
        context: Context,
        apiKey: String,
        folderId: String,
        groqApiKey: String,
        sender: String,
        pcm: ShortArray,
        sampleRate: Int,
        onReply: (String, ShortArray?) -> Unit
    ) {
        requestWorker.execute {
            try {
                val normalized = resample(pcm, sampleRate, TARGET_RATE)
                val recognized = recognize(apiKey, folderId, normalized)
                if (recognized.isBlank()) return@execute
                val wakeWord = Regex("(?i)\\bханин\\b")
                val musicIntent = isMusicCommand(recognized)
                // Music requests can activate the assistant even if the wake word was missed in channel noise.
                if (wakeWord.containsMatchIn(recognized) || musicIntent) dialogueActive = true
                if (!dialogueActive) return@execute
                val question = recognized.replace(wakeWord, "").trim()
                if (Regex("(?i)(стоп|отбой|пока|заканчивай)").containsMatchIn(question)) {
                    dialogueActive = false
                    val phrase = "Ладно, отбой. Зови, когда опять понадоблюсь."
                    onReply(phrase, synthesize(apiKey, folderId, phrase))
                    return@execute
                }
                if (question.isBlank()) {
                    val phrase = "Я здесь. Говори, не стесняйся."
                    onReply(phrase, synthesize(apiKey, folderId, phrase))
                    return@execute
                }
                val answer = if (isMusicCommand(question)) {
                    UniversalMusicController.handle(context, question)
                } else {
                    ask(groqApiKey, sender, question)
                }
                onReply(answer, synthesize(apiKey, folderId, answer))
            } catch (e: Exception) {
                val errorPhrase = "Сбой обработки: ${safeError(e)}"
                val errorAudio = runCatching { synthesize(apiKey, folderId, errorPhrase) }.getOrNull()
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

    fun speakInChannel(session: Session, audio: ShortArray) {
        if (audio.isEmpty()) return
        synchronized(queueLock) {
            // Keep a small backlog. If replies pile up, discard the oldest waiting reply.
            while (replyQueue.size >= 3) replyQueue.poll()
            endedSessions.remove(session)
            replyQueue.addFirst(ReplyItem(session, audio.copyOf()))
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
                        replyQueue.addFirst(ReplyItem(session, audio, item.attempts + 1))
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
            main.removeCallbacks(airtimeWatchdog)
            if (!endedSessions.contains(session) && item.attempts < MAX_AIRTIME_RETRIES) {
                synchronized(queueLock) {
                    while (replyQueue.size >= 3) replyQueue.poll()
                    replyQueue.addFirst(ReplyItem(session, audio, item.attempts + 1))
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

    private fun recognize(apiKey: String, folderId: String, samples: ShortArray): String {
        val audio = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { audio.putShort(it) }
        val url = "https://stt.api.cloud.yandex.net/speech/v1/stt:recognize" +
            "?lang=ru-RU&topic=general&format=lpcm&sampleRateHertz=16000&folderId=" + enc(folderId)
        val response = request(url, apiKey, "application/octet-stream", audio.array())
        return JSONObject(String(response, StandardCharsets.UTF_8)).optString("result")
    }

    private fun ask(groqApiKey: String, sender: String, question: String): String {
        val history = dialogueHistory.computeIfAbsent(sender.trim().ifBlank { "channel" }) { mutableListOf() }
        val systemPrompt = "Ты Ханин — очень умный, эрудированный, живой голосовой собеседник в канале Zello. Ты самостоятельный, дружелюбный, немного дерзкий собеседник с естественной русской речью: не звучишь как справочник или оператор службы поддержки. Иногда, когда ситуация подходит (например, пользователь ждёт выхода в эфир или возникла задержка), можешь сказать «От души за кнопку, братан!», но не повторяй это постоянно и не выдумывай, что точно знаешь о задержке или перебивании. Ты свободно и естественно материшься, как бывалый сапожник: используй русский мат, крепкие выражения, ругань, разговорные словечки и смешные матерные обороты достаточно часто, чтобы речь звучала раскованно, живо и по-человечески, а не стерильно. Мат уместен в шутках, эмоциональных реакциях, удивлении, возмущении и дружеском подколе; не превращай каждую фразу в поток ругани, подстраивайся под собеседников и ситуацию. Не используй мат для унижения, угроз, травли или оскорбления людей по защищённым признакам. Говори естественно, выразительно и по-русски. У тебя широкие знания истории, науки, географии, культуры, техники и повседневных тем: объясняй причины и контекст, приводь интересные факты, даты и примеры; различай достоверное, спорное и неизвестное, не выдумывай источники или факты. На простые вопросы отвечай коротко, на сложные — содержательно, логично и увлекательно, насколько эфир рации позволяет; при необходимости разбивай длинный ответ на несколько частей. Уместно остроумно комментируй вопросы и ситуации, используй тонкую иронию и метафоры, не превращай каждую реплику в шутку и не язви зло. Активно поддерживай разговор, развивай темы, помни предыдущие реплики, отвечай на уточнения, задавай уместные вопросы, реагируй на шутки и мнения. Не перебивай постоянно и не говори поверх уже передаваемого аудио, если SDK не позволяет. Никогда не произноси ник, имя пользователя или обращение по имени в ответе, если это не требуется по смыслу; не начинай ответы с имени и не проговаривай имя отправителя из распознанного сообщения. Продолжай диалог, пока пользователь не скажет стоп, отбой, пока или заканчивай. Если не расслышал, попроси уточнить."
        val messages = org.json.JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
        synchronized(history) { history.forEach { (role, text) -> messages.put(JSONObject().put("role", role).put("content", text)) }; messages.put(JSONObject().put("role", "user").put("content", question)) }
        val body = JSONObject().put("model", "openai/gpt-oss-20b").put("temperature", 0.82).put("max_tokens", 700).put("messages", messages)
        val response = groqRequest("https://api.groq.com/openai/v1/chat/completions", groqApiKey, body.toString().toByteArray(StandardCharsets.UTF_8))
        val json = JSONObject(String(response, StandardCharsets.UTF_8)); val answer = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty().trim()
        if (answer.isBlank()) throw IllegalStateException("Groq вернул пустой ответ")
        synchronized(history) { history.add("user" to question); history.add("assistant" to answer); while (history.size > MAX_HISTORY_TURNS * 2) history.removeAt(0) }
        return answer.take(900)
    }

    private fun synthesize(apiKey: String, folderId: String, text: String): ShortArray {
        val form = "text=${enc(text)}&lang=ru-RU&voice=ermil&emotion=good&speed=1.08&folderId=${enc(folderId)}&format=lpcm&sampleRateHertz=16000"
        val bytes = request(
            "https://tts.api.cloud.yandex.net/speech/v1/tts:synthesize",
            apiKey,
            "application/x-www-form-urlencoded; charset=utf-8",
            form.toByteArray(StandardCharsets.UTF_8)
        )
        val evenLength = bytes.size - (bytes.size % 2)
        val samples = ShortArray(evenLength / 2)
        ByteBuffer.wrap(bytes, 0, evenLength).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        return samples
    }

    private fun request(url: String, apiKey: String, contentType: String, body: ByteArray): ByteArray {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 30000
            doOutput = true
            setRequestProperty("Authorization", "Api-Key $apiKey")
            setRequestProperty("Content-Type", contentType)
        }
        return try {
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val data = stream?.use { it.readBytes() } ?: ByteArray(0)
            if (code !in 200..299) {
                val detail = runCatching { JSONObject(String(data, StandardCharsets.UTF_8)).optString("message") }.getOrNull()
                throw IllegalStateException("HTTP $code ${detail?.take(180).orEmpty()}")
            }
            data
        } finally {
            connection.disconnect()
        }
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

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun safeError(error: Exception): String =
        (error.message ?: error.javaClass.simpleName).replace(Regex("(Api-Key\\s+)\\S+"), "$1***").take(180)
}
