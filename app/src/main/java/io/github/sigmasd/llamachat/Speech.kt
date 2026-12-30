package io.github.sigmasd.llamachat

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The phone's text-to-speech, for the web's speechSynthesis in the model's pages (WebView has none): started
 * when a page bridge is made, so its voices are there by the time a page asks.
 */
object Speech {
    private var tts: TextToSpeech? = null

    @Volatile
    private var ready = false

    /** Each utterance's listener: "start", then "end" or "error". */
    private val waiting = ConcurrentHashMap<String, (String, String?) -> Unit>()

    fun warm(context: Context) {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String) {
                    waiting[id]?.invoke("start", null)
                }

                override fun onDone(id: String) {
                    waiting.remove(id)?.invoke("end", null)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(id: String) {
                    waiting.remove(id)?.invoke("error", "synthesis-failed")
                }

                override fun onError(id: String, errorCode: Int) {
                    waiting.remove(id)?.invoke("error", "synthesis-failed")
                }

                override fun onStop(id: String, interrupted: Boolean) {
                    waiting.remove(id)?.invoke("end", null)
                }
            })
        }
    }

    /** The installed languages, one voice each, as JSON ({name, lang}); empty until the engine is ready. */
    fun voices(): String {
        val t = tts?.takeIf { ready } ?: return "[]"
        val locales = runCatching {
            t.voices.orEmpty().filter { !it.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty() }.map { it.locale }
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: runCatching { t.availableLanguages.orEmpty().toList() }.getOrDefault(emptyList())
        val default = runCatching { t.voice?.locale }.getOrNull()
        return JSONArray(
            locales.distinctBy { it.toLanguageTag() }.sortedBy { if (it == default) "" else it.toLanguageTag() }
                .map { JSONObject().put("name", it.getDisplayName(Locale.ENGLISH)).put("lang", it.toLanguageTag()) },
        ).toString()
    }

    /** Says [text] after what's already being said; [lang] like "en-US", or empty for the phone's voice. */
    fun speak(id: String, text: String, lang: String, rate: Float, pitch: Float, listener: (String, String?) -> Unit) {
        val t = tts?.takeIf { ready } ?: return listener("error", "not-allowed")
        if (lang.isNotBlank()) {
            val asked = Locale.forLanguageTag(lang.replace('_', '-'))
            if (t.isLanguageAvailable(asked) >= TextToSpeech.LANG_AVAILABLE) t.language = asked
        } else {
            t.language = t.defaultVoice?.locale ?: Locale.getDefault()
        }
        t.setSpeechRate(rate.coerceIn(0.1f, 4f))
        t.setPitch(pitch.coerceIn(0.1f, 2f))
        waiting[id] = listener
        if (t.speak(text, TextToSpeech.QUEUE_ADD, Bundle(), id) != TextToSpeech.SUCCESS) waiting.remove(id)?.invoke("error", "synthesis-failed")
    }

    /** Stops speaking and drops what's waiting (each utterance ends). */
    fun stop() {
        tts?.stop()
        waiting.keys.toList().forEach { waiting.remove(it)?.invoke("end", null) }
    }
}

/**
 * Reads the chat's answers aloud with the phone's voice: a message's speaker button, or [Settings.speakAnswers]
 * reading each answer as it finishes. Built on [Speech]'s text-to-speech.
 */
object Speaker {
    fun init(context: Context) {
        Speech.warm(context)
    }

    /** Whether something is being read now: the speaking message's button shows the stop. */
    var speaking by mutableStateOf(false)
        private set

    private val scope = MainScope()
    private var player: android.media.MediaPlayer? = null

    /**
     * Reads [text] aloud, quieting whatever was being read: the server's TTS model when one lists one
     * ([Gateway.synthesize]), else the phone's own voice ([Speech]).
     */
    fun speak(text: String) {
        if (text.isBlank()) return
        stop()
        speaking = true
        val plain = spoken(text)
        val tts = Models.tts
        if (tts == null) {
            Speech.speak("answer", plain, "", 1f, 1f) { event, _ -> if (event != "start") speaking = false }
            return
        }
        scope.launch {
            try {
                val wav = Gateway.synthesize(plain)
                if (!speaking) return@launch
                val p = android.media.MediaPlayer()
                player = p
                p.setDataSource(object : android.media.MediaDataSource() {
                    override fun getSize(): Long = wav.size.toLong()
                    override fun readAt(position: Long, buffer: ByteArray?, offset: Int, readLength: Int): Int {
                        if (buffer == null || position >= wav.size) return -1
                        val n = minOf(readLength, wav.size - position.toInt())
                        wav.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
                        return n
                    }
                    override fun close() {}
                })
                p.prepare()
                p.setOnCompletionListener { stop() }
                p.start()
            } catch (e: Exception) {
                if (speaking) Speech.speak("answer", plain, "", 1f, 1f) { event, _ -> if (event != "start") speaking = false }
            }
        }
    }

    /** A message's speaker button: reads it aloud, or quiets what's being read. */
    fun toggle(text: String) {
        if (speaking) stop() else speak(text)
    }

    fun stop() {
        Speech.stop()
        player?.let { runCatching { it.stop(); it.release() } }
        player = null
        speaking = false
    }

    /** [text] as it should be said: the Markdown gone, so the voice doesn't read out asterisks and brackets. */
    fun spoken(text: String): String = text
        .replace(Regex("```[^`]*```")) { it.value.removePrefix("```").removeSuffix("```").trim() }
        .replace(Regex("`([^`]*)`"), "$1")
        .replace(Regex("!\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        .replace(Regex("\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s+"), "")
        .replace(Regex("(?m)^\\s{0,3}>\\s?"), "")
        .replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
        .replace(Regex("(?m)^\\s{0,3}([-*_]\\s*){3,}$"), "")
        .replace(Regex("(\\*{1,3}|_{1,3}|~~)(?=\\S)"), "")
        .replace(Regex("(?<=\\S)(\\*{1,3}|_{1,3}|~~)"), "")
        .replace(Regex(" {2,}"), " ")
        .trim()
}
