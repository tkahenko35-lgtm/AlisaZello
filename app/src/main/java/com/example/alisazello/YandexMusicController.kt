package com.example.alisazello

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.provider.MediaStore
import android.app.SearchManager
import android.view.KeyEvent
import android.os.Handler
import android.os.Looper

/** Best-effort control of Yandex Music; Android does not guarantee playback-from-search. */
internal object YandexMusicController {
    private const val PACKAGE = "ru.yandex.music"

    fun handle(context: Context, command: String): String {
        val text = command.trim()
        return when {
            Regex("(?i)(следующ|дальше|следующий трек)").containsMatchIn(text) -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
                "Отправила команду следующего трека. Если Яндекс её услышал, переключит песню."
            }
            Regex("(?i)(предыдущ|назад)").containsMatchIn(text) -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                "Отправила команду предыдущего трека."
            }
            Regex("(?i)(пауза|останови|выключи музыку|стоп музыка)").containsMatchIn(text) -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
                "Отправила команду паузы."
            }
            Regex("(?i)(продолжи|возобнови|играй дальше)").containsMatchIn(text) -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
                "Отправила команду воспроизведения."
            }
            Regex("(?i)(громче|увеличь громкость)").containsMatchIn(text) -> {
                adjustVolume(context, AudioManager.ADJUST_RAISE)
                "Увеличила системную громкость мультимедиа."
            }
            Regex("(?i)(тише|уменьши громкость)").containsMatchIn(text) -> {
                adjustVolume(context, AudioManager.ADJUST_LOWER)
                "Уменьшила системную громкость мультимедиа."
            }
            else -> startSearch(context, text)
        }
    }

    private fun startSearch(context: Context, raw: String): String {
        val query = raw.replace(Regex("(?i)^(пожалуйста[, ]*)?(найди и включи|включи|поставь|запусти|сыграй|воспроизведи)(?:\\s+(?:музыку|песню|трек|композицию))?\\s*"), "").trim()
        if (query.isBlank()) return "Скажи название песни или исполнителя."
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            setPackage(PACKAGE)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            putExtra(SearchManager.QUERY, query)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intent.resolveActivity(context.packageManager) != null) {
            context.getSharedPreferences("alisa_music_accessibility", Context.MODE_PRIVATE).edit().putString("pending_query", query).putLong("pending_since", System.currentTimeMillis()).apply()
            runCatching { context.startActivity(intent) }.onFailure {
                return "Не удалось открыть поиск Яндекс Музыки: ${it.message ?: "ошибка"}"
            }
            Handler(Looper.getMainLooper()).postDelayed({ sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY) }, 3500L)
            return "Отправила запрос «$query» в Яндекс Музыку и попробовала дать команду Play. Android не сообщает надёжно, начала ли песня играть."
        }
        val launch = context.packageManager.getLaunchIntentForPackage(PACKAGE)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            return "Открыла Яндекс Музыку, но её версия не поддерживает системный поиск с запуском трека."
        }
        return "Не нашла установленное приложение Яндекс Музыка."
    }

    private fun sendMediaKey(context: Context, keyCode: Int) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    private fun adjustVolume(context: Context, direction: Int) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
    }
}
