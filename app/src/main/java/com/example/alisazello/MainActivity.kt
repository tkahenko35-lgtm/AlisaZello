package com.example.alisazello

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zello.channel.sdk.*
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Background = Color(0xFF101522)
private val Panel = Color(0xFF1B2434)
private val Accent = Color(0xFF9B8CFF)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AlisaApp() }
    }
}

/** Groq API key encrypted locally with Android Keystore. */
private object GroqCredentialStore {
    private const val PREFS = "alisa_groq_secure"; private const val KEY_ALIAS = "alisa_groq_key"
    private fun key(): SecretKey {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }; (ks.getKey(KEY_ALIAS,null) as? SecretKey)?.let{return it}
        val gen=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings("NoPadding").setRandomizedEncryptionRequired(true).build()); return gen.generateKey()
    }
    fun save(context:android.content.Context,value:String){ val c=Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE,key()); val b=c.doFinal(value.trim().toByteArray(StandardCharsets.UTF_8)); context.getSharedPreferences(PREFS,0).edit().putString("iv",Base64.encodeToString(c.iv,Base64.NO_WRAP)).putString("data",Base64.encodeToString(b,Base64.NO_WRAP)).apply() }
    fun read(context:android.content.Context):String=runCatching{ val p=context.getSharedPreferences(PREFS,0); val iv=Base64.decode(p.getString("iv",null),Base64.NO_WRAP); val b=Base64.decode(p.getString("data",null),Base64.NO_WRAP); val c=Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,iv)); String(c.doFinal(b),StandardCharsets.UTF_8)}.getOrDefault("")
    fun clear(context:android.content.Context){context.getSharedPreferences(PREFS,0).edit().clear().apply()}
}

/** Encrypts the developer token with a key held by Android Keystore. */
private object SecureCredentialStore {
    private const val PREFS = "alisa_secure_credentials"
    private const val KEY_ALIAS = "alisa_zello_credentials_key"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings("NoPadding").setRandomizedEncryptionRequired(true).build())
        return gen.generateKey()
    }
    fun save(context: android.content.Context, username: String, password: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.doFinal((username + "\n" + password).toByteArray(StandardCharsets.UTF_8))
        context.getSharedPreferences(PREFS, 0).edit().putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP)).putString("data", Base64.encodeToString(bytes, Base64.NO_WRAP)).apply()
    }
    fun read(context: android.content.Context): Pair<String, String>? = runCatching {
        val p = context.getSharedPreferences(PREFS, 0); val iv = p.getString("iv", null) ?: return null; val data = p.getString("data", null) ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        val decoded = String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), StandardCharsets.UTF_8); val i = decoded.indexOf('\n')
        if (i <= 0) null else Pair(decoded.substring(0, i), decoded.substring(i + 1))
    }.getOrNull()
    fun clear(context: android.content.Context) { context.getSharedPreferences(PREFS, 0).edit().clear().apply() }
}

/** GigaChat authorization key encrypted locally with Android Keystore. */
private object GigaChatCredentialStore {
    private const val PREFS = "alisa_gigachat_secure"
    private const val KEY_ALIAS = "alisa_gigachat_key"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings("NoPadding")
            .setRandomizedEncryptionRequired(true).build())
        return gen.generateKey()
    }
    fun save(context: android.content.Context, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.doFinal(value.trim().toByteArray(StandardCharsets.UTF_8))
        context.getSharedPreferences(PREFS, 0).edit().putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("data", Base64.encodeToString(data, Base64.NO_WRAP)).apply()
    }
    fun read(context: android.content.Context): String = runCatching {
        val p = context.getSharedPreferences(PREFS, 0)
        val iv = Base64.decode(p.getString("iv", null), Base64.NO_WRAP)
        val data = Base64.decode(p.getString("data", null), Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        String(c.doFinal(data), StandardCharsets.UTF_8)
    }.getOrDefault("")
    fun clear(context: android.content.Context) { context.getSharedPreferences(PREFS, 0).edit().clear().apply() }
}

/** Gemini API key encrypted locally with Android Keystore. */
private object GeminiCredentialStore {
    private const val PREFS = "alisa_gemini_secure"
    private const val KEY_ALIAS = "alisa_gemini_key"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings("NoPadding")
            .setRandomizedEncryptionRequired(true).build())
        return gen.generateKey()
    }
    fun save(context: android.content.Context, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.doFinal(value.trim().toByteArray(StandardCharsets.UTF_8))
        context.getSharedPreferences(PREFS, 0).edit()
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("data", Base64.encodeToString(data, Base64.NO_WRAP)).apply()
    }
    fun read(context: android.content.Context): String = runCatching {
        val p = context.getSharedPreferences(PREFS, 0)
        val iv = Base64.decode(p.getString("iv", null), Base64.NO_WRAP)
        val data = Base64.decode(p.getString("data", null), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(data), StandardCharsets.UTF_8)
    }.getOrDefault("")
    fun clear(context: android.content.Context) { context.getSharedPreferences(PREFS, 0).edit().clear().apply() }
}

/** Stores Yandex AI Studio credentials encrypted with Android Keystore. */
private object YandexCredentialStore {
    private const val PREFS = "alisa_yandex_secure"
    private const val KEY_ALIAS = "alisa_yandex_credentials_key"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings("NoPadding")
            .setRandomizedEncryptionRequired(true).build())
        return gen.generateKey()
    }
    fun save(context: android.content.Context, apiKey: String, folderId: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.doFinal((apiKey.trim() + "\n" + folderId.trim()).toByteArray(StandardCharsets.UTF_8))
        context.getSharedPreferences(PREFS, 0).edit()
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("data", Base64.encodeToString(data, Base64.NO_WRAP)).apply()
    }
    fun read(context: android.content.Context): Pair<String, String>? = runCatching {
        val p = context.getSharedPreferences(PREFS, 0)
        val iv = Base64.decode(p.getString("iv", null) ?: return null, Base64.NO_WRAP)
        val data = Base64.decode(p.getString("data", null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        val value = String(cipher.doFinal(data), StandardCharsets.UTF_8)
        val split = value.indexOf('\n')
        if (split <= 0) null else Pair(value.substring(0, split), value.substring(split + 1))
    }.getOrNull()
    fun clear(context: android.content.Context) {
        context.getSharedPreferences(PREFS, 0).edit().clear().apply()
    }
}

private object SecureTokenStore {
    private const val PREFS = "alisa_secure"
    private const val KEY_ALIAS = "alisa_zello_token_key"
    private const val IV_KEY = "token_iv"
    private const val DATA_KEY = "token_data"

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings("NoPadding")
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    fun save(context: android.content.Context, token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(token.toByteArray(StandardCharsets.UTF_8))
        context.getSharedPreferences(PREFS, 0).edit()
            .putString(IV_KEY, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(DATA_KEY, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .apply()
    }

    fun read(context: android.content.Context): String {
        return runCatching {
            val prefs = context.getSharedPreferences(PREFS, 0)
            val iv = Base64.decode(prefs.getString(IV_KEY, null), Base64.NO_WRAP)
            val data = Base64.decode(prefs.getString(DATA_KEY, null), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(data), StandardCharsets.UTF_8)
        }.getOrDefault("")
    }

    fun clear(context: android.content.Context) {
        context.getSharedPreferences(PREFS, 0).edit().clear().apply()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AlisaApp() {
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("alisa_radio", 0) }
    var assistantEnabled by remember { mutableStateOf(preferences.getBoolean("assistant_enabled", false)) }
    val latestAssistantEnabled by rememberUpdatedState(assistantEnabled)
    var assistantDiagnostic by remember { mutableStateOf("Ожидание обращения «Ханин»") }
    var newChannel by remember { mutableStateOf("") }
    var tokenInput by remember { mutableStateOf(SecureTokenStore.read(context)) }
    var tokenSaved by remember { mutableStateOf(tokenInput.isNotBlank()) }
    var zelloUsername by remember { mutableStateOf(SecureCredentialStore.read(context)?.first.orEmpty()) }
    var zelloPassword by remember { mutableStateOf(SecureCredentialStore.read(context)?.second.orEmpty()) }
    var credentialsSaved by remember { mutableStateOf(SecureCredentialStore.read(context) != null) }
    var yandexApiKey by remember { mutableStateOf(YandexCredentialStore.read(context)?.first.orEmpty()) }
    var yandexFolderId by remember { mutableStateOf(YandexCredentialStore.read(context)?.second.orEmpty()) }
    var yandexSaved by remember { mutableStateOf(YandexCredentialStore.read(context) != null) }
    var groqApiKey by remember { mutableStateOf(GroqCredentialStore.read(context)) }
    var groqSaved by remember { mutableStateOf(groqApiKey.isNotBlank()) }
    var geminiApiKey by remember { mutableStateOf(GeminiCredentialStore.read(context)) }
    var geminiSaved by remember { mutableStateOf(geminiApiKey.isNotBlank()) }
    var gigaChatApiKey by remember { mutableStateOf(GigaChatCredentialStore.read(context)) }
    var gigaChatSaved by remember { mutableStateOf(gigaChatApiKey.isNotBlank()) }
    var connectionStatus by remember { mutableStateOf("Не подключено") }
    var connectedChannel by remember { mutableStateOf<String?>(null) }
    var zelloSession by remember { mutableStateOf<Session?>(null) }
    val reconnectHandler = remember { Handler(Looper.getMainLooper()) }
    var reconnectRunnable by remember { mutableStateOf<Runnable?>(null) }
    var reconnectAttempt by remember { mutableIntStateOf(0) }
    var musicRelay by remember { mutableStateOf<MusicRelay?>(null) }
    var musicStatus by remember { mutableStateOf("Музыка не передаётся") }
    val projectionManager = remember(context) { context.getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager }
    val projectionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK && result.data != null && zelloSession != null) {
            val projection = projectionManager.getMediaProjection(result.resultCode, result.data!!) ?: run { musicStatus = "Android не предоставил доступ к захвату звука."; return@rememberLauncherForActivityResult }
            val relay = MusicRelay(projection)
            if (relay.start(zelloSession!!)) {
                musicRelay = relay
                musicStatus = "Захват и передача запущены. Включи музыку в Яндекс Музыке."
            } else { relay.stop(); musicStatus = "Не удалось запустить передачу аудио." }
        } else musicStatus = "Разрешение не получено или Zello не подключён."
    }


    val voiceInputLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val recognized = result.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty()
        if (result.resultCode != android.app.Activity.RESULT_OK || recognized.isBlank()) {
            assistantDiagnostic = "Речь не распознана. Попробуй ещё раз."
        } else {
            val session = zelloSession
            val key = GigaChatCredentialStore.read(context)
            if (session == null) assistantDiagnostic = "Сначала подключись к каналу Zello."
            else if (key.isBlank()) assistantDiagnostic = "Сначала сохрани ключ авторизации GigaChat."
            else {
                assistantDiagnostic = "Распознано: «${recognized.take(100)}». Отправляю Ханину…"
                YandexVoiceAssistant.processTextRequest(context, key, "manual", recognized,
                    onDiagnostic = { message -> reconnectHandler.post { assistantDiagnostic = message } }
                ) { _, replyAudio ->
                    if (replyAudio != null) {
                        reconnectHandler.post { assistantDiagnostic = "Ответ готов; ставлю голос Ханина в очередь Zello…" }
                        YandexVoiceAssistant.speakInChannel(session, replyAudio, priority = true) { message -> reconnectHandler.post { assistantDiagnostic = message } }
                    }
                }
            }
        }
    }

    val channels = remember(context) {
        mutableStateListOf<String>().apply {
            val saved = preferences.getStringSet("channels", null)
            val obsoleteNames = setOf("~Моя Семья~", "~Мы Семья~", "Умныенелюди", "Умные не люди")
            addAll((saved ?: emptySet<String>()).distinct().filterNot { it in obsoleteNames })
            listOf("~Мы семья~", "Перелом", "Умные нелюди").forEach { defaultChannel ->
                if (!contains(defaultChannel)) add(defaultChannel)
            }
        }
    }
    LaunchedEffect(channels.toList()) {
        preferences.edit().putStringSet("channels", LinkedHashSet(channels)).apply()
    }

    DisposableEffect(Unit) {
        onDispose {
            reconnectRunnable?.let(reconnectHandler::removeCallbacks)
            reconnectRunnable = null
            zelloSession?.disconnect()
        }
    }

    fun disconnectZello(resetRetry: Boolean = true) {
        reconnectRunnable?.let(reconnectHandler::removeCallbacks)
        reconnectRunnable = null
        zelloSession?.let { oldSession ->
            YandexVoiceAssistant.onSessionEnded(oldSession)
            oldSession.disconnect()
        }
        zelloSession = null
        connectedChannel = null
        if (resetRetry) reconnectAttempt = 0
        connectionStatus = "Не подключено"
    }

    fun connectZello(channel: String, isAutomaticRetry: Boolean = false) {
        val token = SecureTokenStore.read(context)
        if (token.isBlank()) {
            connectionStatus = "Сначала сохрани токен Zello Developer"
            return
        }
        disconnectZello(resetRetry = !isAutomaticRetry)
        connectionStatus = "Подключаемся к «$channel»…"
        connectedChannel = channel
        val credentials = SecureCredentialStore.read(context)
        val builder = Session.Builder(context, "wss://zello.io/ws", token, channel)
        if (credentials != null) builder.setUsername(credentials.first, credentials.second)
        val newSession = builder.build()
        newSession.sessionListener = object : SessionListener {
            override fun onConnectStarted(session: Session) {
                connectionStatus = "Устанавливаем соединение с «$channel»…"
            }
            override fun onConnectFailed(session: Session, error: SessionConnectError) {
                connectionStatus = when (error.code) {
                    SessionConnectError.Code.BAD_CREDENTIALS -> "Zello отклонил токен. Проверь его срок действия."
                    SessionConnectError.Code.CONNECT_FAILED -> "Не удалось открыть соединение. Проверь интернет."
                    SessionConnectError.Code.INVALID_ADDRESS -> "Неверный адрес сервера Zello."
                    SessionConnectError.Code.NO_RESPONSE -> "Zello не ответил вовремя. Попробуй ещё раз."
                    else -> "Ошибка подключения Zello: $error"
                }
                connectedChannel = null
                zelloSession = null
                if (error.code != SessionConnectError.Code.BAD_CREDENTIALS &&
                    error.code != SessionConnectError.Code.INVALID_ADDRESS) {
                    val delayMs = minOf(5_000L * (1L shl reconnectAttempt.coerceAtMost(4)), 60_000L)
                    reconnectAttempt += 1
                    connectionStatus = "Не удалось подключиться. Повторная попытка через ${delayMs / 1000} сек…"
                    val retry = Runnable {
                        reconnectRunnable = null
                        if (zelloSession == null && connectedChannel == null && tokenSaved) {
                            connectZello(channel, isAutomaticRetry = true)
                        }
                    }
                    reconnectRunnable?.let(reconnectHandler::removeCallbacks)
                    reconnectRunnable = retry
                    reconnectHandler.postDelayed(retry, delayMs)
                }
            }
            override fun onConnectSucceeded(session: Session) {
                if (zelloSession !== session) return
                reconnectRunnable?.let(reconnectHandler::removeCallbacks)
                reconnectRunnable = null
                reconnectAttempt = 0
                connectionStatus = "Подключено к «$channel»"
                connectedChannel = channel
            }
            override fun onDisconnected(session: Session) {
                YandexVoiceAssistant.onSessionEnded(session)
                if (zelloSession !== session) return
                connectedChannel = null
                zelloSession = null
                val delayMs = minOf(5_000L * (1L shl reconnectAttempt.coerceAtMost(4)), 60_000L)
                reconnectAttempt += 1
                connectionStatus = "Связь потеряна. Повторное подключение через ${delayMs / 1000} сек…"
                val retry = Runnable {
                    reconnectRunnable = null
                    if (zelloSession == null && connectedChannel == null && tokenSaved) {
                        connectZello(channel, isAutomaticRetry = true)
                    }
                }
                reconnectRunnable?.let(reconnectHandler::removeCallbacks)
                reconnectRunnable = retry
                reconnectHandler.postDelayed(retry, delayMs)
            }
            override fun onSessionWillReconnect(session: Session, reason: ReconnectReason): Boolean {
                connectionStatus = "Связь потеряна. Zello переподключается…"
                return true
            }
            override fun onOutgoingVoiceError(session: Session, stream: OutgoingVoiceStream, error: OutgoingVoiceStreamError) {
                YandexVoiceAssistant.onOutgoingVoiceError(session, stream)
            }
            override fun onOutgoingVoiceStateChanged(session: Session, stream: OutgoingVoiceStream) {}
            override fun onOutgoingVoiceProgress(session: Session, stream: OutgoingVoiceStream, positionMs: Int) {}
            override fun onIncomingVoiceWillStart(session: Session, streamInfo: IncomingVoiceStreamInfo): IncomingVoiceConfiguration? {
                if (!latestAssistantEnabled) {
                    reconnectHandler.post { assistantDiagnostic = "Ханин выключен — включи помощника на главном экране" }
                    return null
                }
                val groq = GroqCredentialStore.read(context).takeIf { it.isNotBlank() } ?: run {
                    reconnectHandler.post { assistantDiagnostic = "Не найден Groq API-ключ. Сохрани ключ в настройках приложения." }
                    return null
                }
                reconnectHandler.post { assistantDiagnostic = "Zello передал входящий голосовой поток; ожидаю аудио…" }
                return YandexVoiceAssistant.incomingConfiguration(
                    onDiagnostic = { message -> reconnectHandler.post { assistantDiagnostic = message } }
                ) { sender, audio, sampleRate ->
                    YandexVoiceAssistant.processRequest(context, groq, GeminiCredentialStore.read(context), GigaChatCredentialStore.read(context), sender, audio, sampleRate,
                        onDiagnostic = { message -> reconnectHandler.post { assistantDiagnostic = message } }
                    ) { _, replyAudio ->
                        if (replyAudio != null && latestAssistantEnabled) {
                            reconnectHandler.post { assistantDiagnostic = "Ответ подготовлен; передаю голос в Zello…" }
                            YandexVoiceAssistant.speakInChannel(session, replyAudio) { message ->
                                reconnectHandler.post { assistantDiagnostic = message }
                            }
                        }
                    }
                }
            }
            override fun onIncomingVoiceStarted(session: Session, stream: IncomingVoiceStream) {}
            override fun onIncomingVoiceStopped(session: Session, stream: IncomingVoiceStream) {}
            override fun onIncomingVoiceProgress(session: Session, stream: IncomingVoiceStream, positionMs: Int) {}
            override fun onTextMessage(session: Session, sender: String, message: String) {}
            override fun onImageMessage(session: Session, imageInfo: ImageInfo) {}
            override fun onLocationMessage(session: Session, sender: String, location: Location) {}
        }
        zelloSession = newSession
        if (!newSession.connect()) {
            connectedChannel = null
            zelloSession = null
            val delayMs = minOf(5_000L * (1L shl reconnectAttempt.coerceAtMost(4)), 60_000L)
            reconnectAttempt += 1
            connectionStatus = "Не удалось запустить подключение. Повтор через ${delayMs / 1000} сек…"
            val retry = Runnable {
                reconnectRunnable = null
                if (zelloSession == null && connectedChannel == null && tokenSaved) {
                    connectZello(channel, isAutomaticRetry = true)
                }
            }
            reconnectRunnable?.let(reconnectHandler::removeCallbacks)
            reconnectRunnable = retry
            reconnectHandler.postDelayed(retry, delayMs)
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Background, surface = Panel)) {
        Scaffold(containerColor = Background, topBar = {
            TopAppBar(title = { Column {
                Text("АЛИСА", fontWeight = FontWeight.Bold)
                Text("Ханин · Zello", fontSize = 12.sp, color = Color.LightGray)
            } }, colors = TopAppBarDefaults.topAppBarColors(containerColor = Background, titleContentColor = Color.White))
        }) { padding ->
            LazyColumn(modifier = Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(24.dp)) {
                        Column(modifier = Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(modifier = Modifier.size(88.dp).background(Accent.copy(alpha = 0.18f), CircleShape), contentAlignment = Alignment.Center) {
                                Icon(if (assistantEnabled) Icons.Default.Mic else Icons.Default.MicOff, contentDescription = null, tint = Accent, modifier = Modifier.size(42.dp))
                            }
                            Spacer(Modifier.height(14.dp))
                            Text(if (assistantEnabled) "Ханин включён" else "Ханин выключен", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(6.dp))
                            Text(connectionStatus, color = Color.LightGray, fontSize = 13.sp)
                            Spacer(Modifier.height(18.dp))
                            Button(onClick = {
                                assistantEnabled = !assistantEnabled
                                preferences.edit().putBoolean("assistant_enabled", assistantEnabled).apply()
                                assistantDiagnostic = if (assistantEnabled) {
                                    if (GroqCredentialStore.read(context).isBlank()) "Включён, но сначала сохрани Groq API-ключ." else "Ханин включён. Скажи в канал: «Ханин, ты меня слышишь?»"
                                } else "Ханин выключен"
                            }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text(if (assistantEnabled) "Выключить" else "Включить") }
                            Button(onClick = {
                                val intent = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                                    putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                    putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
                                    putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Говори — Ханин тебя слушает")
                                    putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                                }
                                runCatching { voiceInputLauncher.launch(intent) }
                                    .onFailure { assistantDiagnostic = "Не удалось запустить распознавание речи: ${it.message}" }
                            }, modifier = Modifier.fillMaxWidth(), enabled = connectionStatus.startsWith("Подключено") && zelloSession != null && GigaChatCredentialStore.read(context).isNotBlank(), shape = RoundedCornerShape(16.dp)) {
                                Icon(Icons.Default.Mic, contentDescription = null); Spacer(Modifier.width(8.dp)); Text("Сказать Ханину")
                            }
                            Text("Скажи фразу в системном окне распознавания. В канал уйдёт только синтезированный голос Ханина.", color = Color.LightGray, fontSize = 11.sp)
                            Text(assistantDiagnostic, color = Color(0xFFB9C9FF), fontSize = 12.sp)
                        }
                    }
                }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Токен Zello Developer", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Text(if (tokenSaved) "Токен сохранён на этом телефоне." else "Вставь сюда свой Sample Development Token. Сам токен никому не отправляй.", color = Color.LightGray, fontSize = 12.sp)
                            OutlinedTextField(
                                value = tokenInput,
                                onValueChange = { tokenInput = it; tokenSaved = false },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Токен разработчика") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    val value = tokenInput.trim()
                                    if (value.isNotEmpty()) {
                                        runCatching { SecureTokenStore.save(context, value) }
                                            .onSuccess { tokenSaved = true }
                                            .onFailure { tokenSaved = false }
                                    }
                                }, modifier = Modifier.weight(1f), enabled = tokenInput.isNotBlank()) { Text("Сохранить токен") }
                                OutlinedButton(onClick = {
                                    SecureTokenStore.clear(context)
                                    tokenInput = ""
                                    tokenSaved = false
                                }) { Text("Очистить") }
                            }
                            Text("Токен хранится зашифрованным. Сохрани его, затем нажми «Подключить» у нужного канала. Без логина и пароля аккаунта доступно только прослушивание.", color = Color.LightGray, fontSize = 11.sp)
                        }
                    }
                }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Аккаунт Zello", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Text(if (credentialsSaved) "Данные аккаунта сохранены на телефоне." else "Для передачи голоса и музыки нужен вход в аккаунт. Без него доступно только прослушивание.", color = Color.LightGray, fontSize = 12.sp)
                            OutlinedTextField(value = zelloUsername, onValueChange = { zelloUsername = it; credentialsSaved = false }, modifier = Modifier.fillMaxWidth(), label = { Text("Имя пользователя Zello") }, singleLine = true)
                            OutlinedTextField(value = zelloPassword, onValueChange = { zelloPassword = it; credentialsSaved = false }, modifier = Modifier.fillMaxWidth(), label = { Text("Пароль Zello") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { val user = zelloUsername.trim(); if (user.isNotEmpty() && zelloPassword.isNotEmpty()) runCatching { SecureCredentialStore.save(context, user, zelloPassword) }.onSuccess { credentialsSaved = true }.onFailure { credentialsSaved = false } }, modifier = Modifier.weight(1f), enabled = zelloUsername.isNotBlank() && zelloPassword.isNotBlank()) { Text("Сохранить вход") }
                                OutlinedButton(onClick = { SecureCredentialStore.clear(context); zelloUsername = ""; zelloPassword = ""; credentialsSaved = false; if (connectedChannel != null) disconnectZello() }) { Text("Очистить") }
                            }
                            Text("Логин и пароль шифруются на телефоне. Не присылай их в чат. После сохранения переподключи канал.", color = Color.LightGray, fontSize = 11.sp)
                        }
                    }
                }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("GigaChat — основной мозг Ханина", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Text(if (gigaChatSaved) "Ключ GigaChat сохранён зашифрованным на телефоне." else "Вставь Authorization Key из кабинета GigaChat. Это ключ авторизации, не временный OAuth-токен.", color = Color.LightGray, fontSize = 12.sp)
                            OutlinedTextField(value = gigaChatApiKey, onValueChange = { gigaChatApiKey = it; gigaChatSaved = false }, modifier = Modifier.fillMaxWidth(), label = { Text("GigaChat Authorization Key") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { if (gigaChatApiKey.isNotBlank()) runCatching { GigaChatCredentialStore.save(context, gigaChatApiKey) }.onSuccess { gigaChatSaved = true }.onFailure { gigaChatSaved = false } }, modifier = Modifier.weight(1f), enabled = gigaChatApiKey.isNotBlank()) { Text("Сохранить GigaChat") }
                                OutlinedButton(onClick = { GigaChatCredentialStore.clear(context); gigaChatApiKey = ""; gigaChatSaved = false }) { Text("Очистить") }
                            }
                            Text("Ключ хранится в Android Keystore. В APK включён официальный корневой сертификат НУЦ Минцифры; проверка TLS остаётся включённой. Freemium и лимиты зависят от типа аккаунта и условий Сбера.", color = Color.LightGray, fontSize = 11.sp)
                        }
                    }
                }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Groq — распознавание входящего голоса", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Text(if (groqSaved) "Ключ Groq сохранён на телефоне." else "Groq пока нужен для распознавания речи, поступающей из канала Zello.", color = Color.LightGray, fontSize = 12.sp)
                            OutlinedTextField(value = groqApiKey, onValueChange = { groqApiKey = it; groqSaved = false }, modifier = Modifier.fillMaxWidth(), label = { Text("Groq API key") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { if (groqApiKey.isNotBlank()) runCatching { GroqCredentialStore.save(context, groqApiKey) }.onSuccess { groqSaved = true }.onFailure { groqSaved = false } }, modifier = Modifier.weight(1f), enabled = groqApiKey.isNotBlank()) { Text("Сохранить Groq") }
                                OutlinedButton(onClick = { GroqCredentialStore.clear(context); groqApiKey = ""; groqSaved = false }) { Text("Очистить") }
                            }
                            Text("Groq используется только для Whisper STT в автоматическом режиме. Ответы формирует GigaChat, голос синтезирует Piper.", color = Color.LightGray, fontSize = 11.sp)
                        }
                    }
                }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Gemini — резервный мозг Ханина", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                            Text(if (geminiSaved) "Ключ Gemini сохранён на телефоне." else "Добавь бесплатный API-ключ Google AI Studio. Он нужен как резерв, если Groq не отвечает или исчерпал квоту.", color = Color.LightGray, fontSize = 12.sp)
                            OutlinedTextField(value = geminiApiKey, onValueChange = { geminiApiKey = it; geminiSaved = false }, modifier = Modifier.fillMaxWidth(), label = { Text("Gemini API key") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { if (geminiApiKey.isNotBlank()) runCatching { GeminiCredentialStore.save(context, geminiApiKey) }.onSuccess { geminiSaved = true }.onFailure { geminiSaved = false } }, modifier = Modifier.weight(1f), enabled = geminiApiKey.isNotBlank()) { Text("Сохранить Gemini") }
                                OutlinedButton(onClick = { GeminiCredentialStore.clear(context); geminiApiKey = ""; geminiSaved = false }) { Text("Очистить") }
                            }
                            Text("Gemini автоматически включится, если Groq не сможет сформировать ответ. Ключ хранится зашифрованным на устройстве.", color = Color.LightGray, fontSize = 11.sp)
                        }
                    }
                }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Передача музыки в эфир", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                            Text(musicStatus, color = Color.LightGray, fontSize = 13.sp)
                            OutlinedButton(onClick = { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }, modifier = Modifier.fillMaxWidth()) { Text("Включить управление Яндекс Музыкой") }
                            Text("Один раз включи службу Alisa Radio в настройках специальных возможностей Android. Она поможет выбрать результат поиска.", color = Color.LightGray, fontSize = 11.sp)
                            Button(onClick = {
                                if (musicRelay != null) { musicRelay?.stop(); musicRelay = null; musicStatus = "Передача остановлена." }
                                else if (zelloSession == null || connectedChannel == null) musicStatus = "Сначала подключись к каналу."
                                else projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
                            }, modifier = Modifier.fillMaxWidth(), enabled = connectedChannel != null) {
                                Text(if (musicRelay == null) "Разрешить захват и передавать музыку" else "Остановить передачу музыки")
                            }
                            Text("После разрешения включи музыку в Яндекс Музыке. Захват зависит от разрешений источника.", color = Color.LightGray, fontSize = 11.sp)
                        }
                    }
                }
                item { Text("Мои каналы", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
                items(channels.toList().distinct(), key = { channel -> "channel-item-$channel" }) { channel ->
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(16.dp)) {
                        Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(channel, color = Color.White, fontWeight = FontWeight.Medium)
                                Text(if (connectedChannel == channel) connectionStatus else "Zello Friends & Family", color = Color.LightGray, fontSize = 12.sp)
                            }
                            Button(onClick = { connectZello(channel) }, enabled = tokenSaved && connectedChannel != channel) {
                                Text(if (connectedChannel == channel) "Подключено" else "Подключить")
                            }
                            TextButton(onClick = {
                                if (connectedChannel == channel) disconnectZello()
                                channels.remove(channel)
                            }) { Text("Удалить") }
                        }
                    }
                }
                item {
                    OutlinedTextField(value = newChannel, onValueChange = { newChannel = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Название канала Zello") }, singleLine = true)
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = {
                        val name = newChannel.trim()
                        if (name.isNotEmpty() && !channels.contains(name)) { channels.add(name); newChannel = "" }
                    }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Icon(Icons.Default.Add, contentDescription = null); Spacer(Modifier.width(8.dp)); Text("Добавить канал")
                    }
                }
                item { Text("Подключение без логина и пароля Zello работает только на прослушивание. Для передачи голоса и музыки потребуется авторизация аккаунта. Ответы Ханина передаются голосом Piper; музыкальный поток настраивается отдельно.", color = Color.LightGray, fontSize = 12.sp) }
            }
        }
    }
}
