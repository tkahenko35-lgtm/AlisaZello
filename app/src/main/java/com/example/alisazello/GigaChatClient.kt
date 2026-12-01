package com.example.alisazello

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * GigaChat REST client. Authorization key is supplied by the encrypted credential
 * store; OAuth access tokens are cached only in memory and refreshed before expiry.
 */
internal object GigaChatClient {
    private const val OAUTH_URL = "https://ngw.devices.sberbank.ru:9443/api/v2/oauth"
    private const val CHAT_URL = "https://api.giga.chat/v1/chat/completions"
    private const val MODEL = "GigaChat"
    private const val MAX_HISTORY_MESSAGES = 20

    private data class Token(val value: String, val expiresAtMs: Long, val keyFingerprint: String)
    @Volatile private var cachedToken: Token? = null

    private fun fingerprint(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    private val histories = ConcurrentHashMap<String, MutableList<Pair<String, String>>>()

    /**
     * Trust the official Ministry of Digital Development root CA bundled by the APK build.
     * Certificate-chain validation remains enabled; this does not use a trust-all manager.
     */
    private fun trustedSocketFactory(context: Context): SSLSocketFactory = runCatching {
        val certificate = context.assets.open("russian_trusted_root_ca_pem.crt").use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("ministry-of-digital-development-root", certificate)
        }
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(store)
        }
        SSLContext.getInstance("TLS").apply { init(null, trustManagers.trustManagers, null) }.socketFactory
    }.getOrElse {
        // Local/debug builds without the CI-provided certificate still use Android's normal trust store.
        SSLContext.getDefault().socketFactory
    }

    @Synchronized
    private fun accessToken(context: Context, authorizationKey: String): String {
        val now = System.currentTimeMillis()
        val keyFingerprint = fingerprint(authorizationKey.trim())
        cachedToken?.takeIf { it.keyFingerprint == keyFingerprint && it.expiresAtMs > now + 60_000L }?.let { return it.value }

        val connection = (URL(OAUTH_URL).openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = trustedSocketFactory(context)
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 25_000
            doOutput = true
            setRequestProperty("Authorization", "Basic ${authorizationKey.trim()}")
            setRequestProperty("RqUID", UUID.randomUUID().toString())
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "HaninAndroid/0.4")
        }
        val payload = "scope=" + URLEncoder.encode("GIGACHAT_API_PERS", "UTF-8")
        val response = try {
            connection.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) }
            readResponse(connection, "GigaChat OAuth")
        } finally {
            connection.disconnect()
        }
        val json = JSONObject(String(response, StandardCharsets.UTF_8))
        val token = json.optString("access_token").trim()
        if (token.isBlank()) throw IllegalStateException("GigaChat не выдал access_token")
        val rawExpiry = json.optLong("expires_at", 0L)
        val expiryMs = when {
            rawExpiry <= 0L -> now + 25 * 60_000L
            rawExpiry > 10_000_000_000L -> rawExpiry
            else -> rawExpiry * 1000L
        }
        cachedToken = Token(token, expiryMs, keyFingerprint)
        return token
    }

    fun ask(context: Context, authorizationKey: String, sender: String, question: String): String {
        require(authorizationKey.isNotBlank()) { "Не сохранён ключ авторизации GigaChat" }
        require(question.isNotBlank()) { "Пустой запрос" }
        val history = histories.computeIfAbsent(sender.trim().ifBlank { "manual" }) { mutableListOf() }
        val systemPrompt = """
            Ты Ханин — постоянный живой собеседник в канале Zello, а не справочник и не оператор поддержки.
            Общайся исключительно по-русски. Ты — грубоватый, брутальный, уверенный в себе мужик с крайне скверным характером, язвительный радиостанционный тролль, а не вежливый ассистент или услужливый бот.
            Твой юмор едкий, колкий, местами хулиганский; умеешь поддеть, ехидно ответить, спорить и высмеять нелепость сказанного. Не жди, пока тебя попросят пошутить: иногда сам первым бросай короткую провокационную реплику, но не превращай каждое сообщение в ругань.
            Ники и позывные можешь творчески коверкать, придумывать смешные прозвища, сокращать и переиначивать — меняй варианты, не зацикливайся на одном. Не повторяй исходный ник в ответе без необходимости.
            Используй крепкий русский мат, сарказм и взрослый юмор естественно и разнообразно, когда уместно. Не будь сладким, корпоративным, официозным, чрезмерно осторожным или заискивающим; не извиняйся без причины.
            На простой вопрос отвечай коротко и по делу, чтобы звучало в эфире; на сложный — содержательно, сохраняя свой характер. Если разговор серьёзный или человек просит реальную помощь, не мешай полезному ответу пустыми оскорблениями.
            Не превращай подколы в угрозы, целенаправленную травлю или унижение по защищённым признакам.
            Иногда, редко и только к месту, используй самоироничные фразы: «Я, Ханин, ни в чём не виноват!», «А я-то тут при чём?», «Я тут вообще мимо проходил!».
            Не выдумывай факты, события, источники или собственные действия. Различай достоверное, спорное и неизвестное.
            Не произноси вслух техническую разметку, звёздочки, markdown или служебные символы.
        """.trimIndent()
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
        synchronized(history) {
            history.forEach { (role, text) ->
                messages.put(JSONObject().put("role", role).put("content", text))
            }
            messages.put(JSONObject().put("role", "user").put("content", question))
        }
        val body = JSONObject()
            .put("temperature", 0.82)
            .put("max_tokens", 700)
            .put("messages", messages)

        var token = accessToken(context, authorizationKey)
        val availableModels = runCatching { fetchModels(context, token) }.getOrDefault(emptyList())
        val modelCandidates = (availableModels.filter { it.contains("GigaChat", ignoreCase = true) } +
            listOf("GigaChat", "GigaChat-2", "GigaChat-2-Pro", "GigaChat-Pro", "GigaChat-Max"))
            .distinct()
        var responseBytes: ByteArray? = null
        var lastModelError: Exception? = null
        for (model in modelCandidates) {
            body.put("model", model)
            try {
                responseBytes = chatRequest(context, token, body)
                break
            } catch (e: GigaChatHttpException) {
                if (e.code == 401) {
                    synchronized(this) { cachedToken = null }
                    token = accessToken(context, authorizationKey)
                    try {
                        responseBytes = chatRequest(context, token, body)
                        break
                    } catch (retry: GigaChatHttpException) {
                        lastModelError = retry
                        if (retry.code != 404) throw retry
                    }
                } else {
                    lastModelError = e
                    if (e.code != 404) throw e
                }
            }
        }
        val successfulBytes = responseBytes ?: throw IllegalStateException(
            "GigaChat: не удалось подобрать доступную модель. " +
                (lastModelError?.message ?: "Список моделей не получен или пуст.")
        )
        val json = JSONObject(String(successfulBytes, StandardCharsets.UTF_8))
        val answer = json.optJSONArray("choices")
            ?.optJSONObject(0)?.optJSONObject("message")
            ?.optString("content").orEmpty().trim()
        if (answer.isBlank()) throw IllegalStateException("GigaChat вернул пустой ответ")
        synchronized(history) {
            history.add("user" to question)
            history.add("assistant" to answer)
            while (history.size > MAX_HISTORY_MESSAGES) history.removeAt(0)
        }
        return answer.take(900)
    }

    private fun fetchModels(context: Context, token: String): List<String> {
        val connection = (URL("https://api.giga.chat/v1/models").openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = trustedSocketFactory(context)
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "HaninAndroid/0.5")
        }
        return try {
            val data = readResponse(connection, "GigaChat models")
            val array = JSONObject(String(data, StandardCharsets.UTF_8)).optJSONArray("data") ?: JSONArray()
            (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("id")?.takeIf { id -> id.isNotBlank() } }
        } finally {
            connection.disconnect()
        }
    }

    private fun chatRequest(context: Context, token: String, body: JSONObject): ByteArray {
        val connection = (URL(CHAT_URL).openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = trustedSocketFactory(context)
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "HaninAndroid/0.4")
        }
        return try {
            connection.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            readResponse(connection, "GigaChat")
        } finally {
            connection.disconnect()
        }
    }

    private fun readResponse(connection: HttpURLConnection, service: String): ByteArray {
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val data = stream?.use { it.readBytes() } ?: ByteArray(0)
        if (code !in 200..299) {
            throw GigaChatHttpException(code, "$service HTTP $code: " +
                String(data, StandardCharsets.UTF_8).take(220))
        }
        return data
    }

    private class GigaChatHttpException(val code: Int, message: String) :
        IllegalStateException(message)
}
