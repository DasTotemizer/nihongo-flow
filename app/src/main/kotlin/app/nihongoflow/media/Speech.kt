package app.nihongoflow.media

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/** App preferences that only affect this device's display and sound, not learning data. */
object DevicePrefs {
    private fun prefs(context: Context) = context.getSharedPreferences("device_prefs", Context.MODE_PRIVATE)

    /** Read the Japanese aloud with the phone's voice when a card has no recording. */
    fun speakWithoutRecording(context: Context) = prefs(context).getBoolean("speak_without_recording", true)
    fun setSpeakWithoutRecording(context: Context, on: Boolean) = prefs(context).edit().putBoolean("speak_without_recording", on).apply()
}

/**
 * The phone's own Japanese voice, for cards without a recording. If the phone has no
 * Japanese voice, [available] stays false and nothing is spoken.
 */
class JapaneseVoice(context: Context) {
    @Volatile var available = false
        private set
    private var pending: String? = null
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
            val result = runCatching { tts.setLanguage(Locale.JAPANESE) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            available = result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
            pending?.takeIf { available }?.let { speak(it) }
            pending = null
        }
    }

    fun speak(text: String) {
        if (text.isBlank()) return
        if (!available) { pending = text; return }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "card")
    }

    fun stop() { pending = null; runCatching { tts.stop() } }

    fun shutdown() = runCatching { tts.shutdown() }
}
