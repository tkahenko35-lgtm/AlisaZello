package com.example.alisazello

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.provider.MediaStore
import android.app.SearchManager
import android.view.KeyEvent
import android.os.Handler
import android.os.Looper

/**
 * Best-effort control of the user's installed Yandex Music client.
 * Track search uses Android's standard play-from-search contract, explicitly addressed
 * to the official Yandex Music package. Actual support is verified on the target phone.
 */
internal object YandexMusicController {
    private const val PACKAGE = "ru.yandex.music"

    fun handle(context: Context, command: String): String {
        val text = command.trim()
        val lower = text.lowercase()
        return when {
            Regex("(?i)(следующ|дальше|следующий трек)").containsMatchIn(text) -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
                "Передала Яндекс Музыке команду «следующий трек»."
            }
            Regex("(?i)(предыдущ|назад)").containsMatchIn(text) -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                "Передала команду вернуться к предыдущему треку."
            }
            Regex("(?i)(пауза|останови|выключи музыку|стоп музыка)").containsMatchIn(text) -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
                "Отправила Яндекс Музыке команду паузы."
            }
            Regex("(?i)(продолжи|возобнови|играй дальше)").containsMatchIn(text) -> {
                sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
                "Отправила команду продолжить воспроизведение."
            }
            Regex("(?i)(громче|увеличь громкость)").containsMatchIn(text) -> {
                adjustVolume(context, AudioManager.ADJUST_RAISE)
                "Сделала громче системную громкость мультимедиа."
            }
            Regex("(?i)(тише|уменьши громкость)").containsMatchIn(text) -> {
                adjustVolume(context, AudioManager.ADJUST_LOWER)
                "Сделала тише системную громкость мультимедиа."
            }
            else -> {
                val query = text.replace(Regex("(?i)^(пожалуйста[, ]*)?(найди и включи|включи|поставь|запусти|сыграй|воспроизведи)(?:\\s+(?:музыку|песню|трек|композицию))?\\s*"), "").trim()
                if (query.isBlank()) {
                    val musicIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                        setPackage(PACKAGE)
                        putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                        putExtra(SearchManager.QUERY, "музыка")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (musicIntent.resolveActivity(context.packageManager) != null) {
                        context.startActivity(musicIntent)
                        return "Запускаю поиск музыки в Яндекс Музыке."
                    }
                    val launch = context.packageManager.getLaunchIntentForPackage(PACKAGE)
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(launch)
                        return "Открыла Яндекс Музыку. Название песни можно попросить отдельно."
                    }
                    return "Не нашла установленное приложение Яндекс Музыка."
                }
                val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                    setPackage(PACKAGE)
                    putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                    putExtra(SearchManager.QUERY, query)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val canHandle = intent.resolveActivity(context.packageManager) != null
                if (canHandle) {
                    context.startActivity(intent)
                    // Some client versions open search but do not honor play-from-search playback.
                    // Follow with media play after the app has had time to foreground.
                    Handler(Looper.getMainLooper()).postDelayed({ sendMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY) }, 1400L)
                    "Открыла поиск в Яндекс Музыке и отправила дополнительную команду воспроизведения: $query."
                } else {
                    val launch = context.packageManager.getLaunchIntentForPackage(PACKAGE)
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(launch)
                        "Открыла Яндекс Музыку, но её версия не объявила поддержку системного поиска по песням. Самостоятельно выбрать трек из каталога пока не могу."
                    } else {
                        "Не нашла установленное приложение Яндекс Музыка на этом телефоне."
                    }
                }
            }
        }
    }

    private fun sendMediaKey(context: Context, keyCode: Int) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun adjustVolume(context: Context, direction: Int) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
    }
}
