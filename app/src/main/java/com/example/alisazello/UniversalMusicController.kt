package com.example.alisazello

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.provider.MediaStore
import android.view.KeyEvent
import android.net.Uri

/** Best-effort universal source launcher and system media controls. Actual capture is source-policy dependent. */
internal object UniversalMusicController {
    private const val YANDEX = "ru.yandex.music"
    private const val YOUTUBE = "com.google.android.youtube"

    fun handle(context: Context, command: String): String {
        val text = command.trim()
        when {
            Regex("(?i)(следующ|дальше)").containsMatchIn(text) -> { key(context, KeyEvent.KEYCODE_MEDIA_NEXT); return "Пробую переключить трек." }
            Regex("(?i)(предыдущ|назад)").containsMatchIn(text) -> { key(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS); return "Пробую вернуть предыдущий трек." }
            Regex("(?i)(пауза|останови|выключи музы|стоп музы)").containsMatchIn(text) -> { key(context, KeyEvent.KEYCODE_MEDIA_PAUSE); return "Отправила команду паузы." }
            Regex("(?i)(продолжи|возобнови|играй дальше)").containsMatchIn(text) -> { key(context, KeyEvent.KEYCODE_MEDIA_PLAY); return "Отправила команду Play." }
            Regex("(?i)(громче|увеличь громкость)").containsMatchIn(text) -> { volume(context, AudioManager.ADJUST_RAISE); return "Подняла системную громкость." }
            Regex("(?i)(тише|уменьши громкость)").containsMatchIn(text) -> { volume(context, AudioManager.ADJUST_LOWER); return "Уменьшила системную громкость." }
        }
        val query = text.replace(Regex("(?i)^(ханин[, ]*)?(пожалуйста[, ]*)?(найди и включи|включи|поставь|запусти|сыграй|воспроизведи|найди)(?:\\s+(?:музыку|песню|трек|композицию))?\\s*"), "").trim()
        if (query.isBlank()) return "Назови исполнителя или песню."
        val youtube = Regex("(?i)(youtube|ютуб)").containsMatchIn(text)
        val yandex = Regex("(?i)(яндекс)").containsMatchIn(text)
        val local = Regex("(?i)(из файла|локальн|mp3)").containsMatchIn(text)
        if (local) {
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { type = "audio/*"; addCategory(Intent.CATEGORY_OPENABLE); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            return try { context.startActivity(picker); "Открываю выбор аудиофайла. После выбора можно попробовать передать звук в эфир." } catch (_:Exception) { "Не получилось открыть выбор аудиофайла." }
        }
        if (youtube) return launchSearch(context, YOUTUBE, query, "YouTube")
        if (yandex) return launchSearch(context, YANDEX, query, "Яндекс Музыка")
        val preferred = launchSearch(context, YANDEX, query, "Яндекс Музыка", quiet = true)
        if (preferred.startsWith("Запрос")) return preferred
        val yt = launchSearch(context, YOUTUBE, query, "YouTube", quiet = true)
        if (yt.startsWith("Запрос")) return yt
        val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return try { context.startActivity(web); "Открыла поиск музыки в браузере. Сам запуск песни и захват аудио зависят от сайта и разрешений Android." } catch (_:Exception) { "Не удалось открыть музыкальный поиск." }
    }

    private fun launchSearch(context: Context, packageName: String, query: String, label: String, quiet: Boolean = false): String {
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            setPackage(packageName); putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            putExtra(android.app.SearchManager.QUERY, query); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intent.resolveActivity(context.packageManager) == null) return if (quiet) "" else "Приложение $label не найдено или не поддерживает такой поиск."
        return try {
            context.startActivity(intent)
            keyDelayed(context)
            "Запрос «$query» отправлен в $label. Запуск воспроизведения и захват звука не гарантированы — это зависит от приложения."
        } catch (_:Exception) { if (quiet) "" else "Не удалось открыть $label." }
    }
    private fun keyDelayed(context: Context) { android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ key(context, KeyEvent.KEYCODE_MEDIA_PLAY) }, 3000L) }
    private fun key(context: Context, code: Int) { val audio=context.getSystemService(Context.AUDIO_SERVICE) as AudioManager; runCatching { audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,code)); audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP,code)) } }
    private fun volume(context: Context, direction: Int) { (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).adjustStreamVolume(AudioManager.STREAM_MUSIC,direction,0) }
}
