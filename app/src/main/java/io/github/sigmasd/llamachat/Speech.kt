package io.github.sigmasd.llamachat

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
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
 * Reads the chat's answers aloud: a message's speaker button, or [Settings.speakAnswers] reading every
 * answer. The server's TTS model speaks when the server lists one, else the phone's voice ([Speech]).
 *
 * While an answer is still being written, [Conversation] calls [begin] and then [feed] with each streamed
 * token, so completed sentences are queued as they arrive and [start] reads them out — synthesizing the next
 * sentence while the current one plays, so reading starts while the answer is still being written. The
 * server's TTS model is used when one lists one ([Gateway.synthesize]), else the phone's own voice ([Speech]).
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
    private var worker: Job? = null
    /** Bumped on every stop, so a worker from an earlier reading knows to end. */
    private var gen = 0
    /** Whether an answer is being streamed into [feed]. */
    private var active = false
    /** How much of the fed text has been queued. */
    private var fed = 0
    private val queue = ArrayDeque<String>()

    /** Start listening to the answer being streamed: [feed] its text as it arrives, then [finish]. */
    fun begin() {
        stop()
        active = true
        fed = 0
    }

    /** Queues each completed sentence of the streamed answer as it arrives. */
    fun feed(text: String) {
        if (!active) return
        if (text.length < fed) fed = 0
        var s = text.substring(fed)
        // A code block is not read until it is closed.
        if (Regex("```").findAll(s).count() % 2 == 1) s = s.substring(0, s.lastIndexOf("```"))
        var cut = -1
        var i = s.length - 1
        while (i >= 0) {
            val c = s[i]
            if ((c == '.' || c == '!' || c == '?' || c == '\u2026' || c == '\n') &&
                (i + 1 == s.length || s[i + 1].isWhitespace())
            ) { cut = i + 1; break }
            i--
        }
        if (cut < 0 && s.length > 400) cut = s.lastIndexOf(' ').takeIf { it > 0 }?.plus(1) ?: -1
        if (cut <= 0) return
        fed += cut
        enqueue(spoken(s.substring(0, cut)))
    }

    /** A round ended before the answer was done (it called a tool): queue its remainder and keep reading. */
    fun flush(text: String) {
        if (!active || text.length <= fed) return
        var rest = text.substring(fed)
        // As in feed: an unfinished code block is not read.
        if (Regex("```").findAll(rest).count() % 2 == 1) rest = rest.substring(0, rest.lastIndexOf("```"))
        if (rest.isNotBlank()) enqueue(spoken(rest))
        fed = text.length
    }

    /** The answer is done: queue whatever is left of [text] and stop listening. */
    fun finish(text: String = "") {
        if (!active) return
        active = false
        if (text.length > fed) enqueue(spoken(text.substring(fed)))
        start()
    }

    /** Reads [text] aloud now (a message's speaker button), quieting whatever was being read. */
    fun speak(text: String) {
        if (text.isBlank()) return
        stop()
        begin()
        feed(text)
        finish(text)
    }

    /** A message's speaker button: reads it aloud, or quiets what's being read. */
    fun toggle(text: String) {
        if (speaking) stop() else speak(text)
    }

    fun stop() {
        gen++
        active = false
        fed = 0
        queue.clear()
        worker?.cancel()
        worker = null
        Speech.stop()
        player?.let { runCatching { it.stop(); it.release() } }
        player = null
        speaking = false
    }

    private fun enqueue(text: String) {
        if (text.isBlank()) return
        synchronized(queue) { queue.addLast(text) }
        start()
    }

    /** Reads the queued sentences one by one: the next is being synthesized while the current one plays. */
    private fun start() {
        if (worker?.isActive == true) return
        val myGen = gen
        worker = scope.launch {
            speaking = true
            var synth: Deferred<Pair<String, ByteArray?>>? = null
            while (myGen == gen) {
                if (synth == null) {
                    val next = synchronized(queue) { if (queue.isEmpty()) null else queue.removeFirst() }
                    if (next == null) {
                        if (!active) break
                        delay(200)
                        continue
                    }
                    synth = synthesize(next)
                }
                val (plain, wav) = synth.await()
                // Start the next sentence's synthesis while this one plays.
                synth = if (synchronized(queue) { queue.isEmpty() }) null else synthesize(synchronized(queue) { queue.removeFirst() })
                if (myGen != gen) break
                if (wav != null) { if (!play(wav)) break } else say(plain)
            }
            if (myGen == gen) speaking = false
        }
    }

    /** [plain] to the server's voice, when it has one; a null WAV means the phone's voice should say it. */
    private fun synthesize(plain: String) = scope.async {
        val wav = runCatching { if (Models.tts != null) Gateway.synthesize(plain) else null }.getOrNull()
        plain to wav
    }

    /** Plays [wav] (the server's voice) to the end; false when it was stopped midway. */
    private suspend fun play(wav: ByteArray): Boolean = suspendCancellableCoroutine { cont ->
        val p = android.media.MediaPlayer()
        player = p
        fun done() { if (cont.isActive) cont.resume(true) }
        runCatching {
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
            p.setOnCompletionListener {
                p.release()
                if (player === p) player = null
                done()
            }
            p.start()
        }.onFailure {
            p.release()
            if (player === p) player = null
            done()
        }
        cont.invokeOnCancellation {
            runCatching { p.stop(); p.release() }
            if (player === p) player = null
        }
    }

    /** Says [plain] with the phone's voice, waiting until it is done. */
    private suspend fun say(plain: String) {
        suspendCancellableCoroutine { cont ->
            Speech.speak("answer", plain, "", 1f, 1f) { event, _ ->
                if (event != "start" && cont.isActive) cont.resume(Unit)
            }
            cont.invokeOnCancellation { Speech.stop() }
        }
    }

    /** [text] as it should be said: the Markdown gone, and the things a plain voice reads poorly fixed —
     * code blocks and URLs dropped, symbols and abbreviations spelled out. */
    fun spoken(text: String): String = text
        .replace(Regex("(?s)```.*?```"), " ")
        .replace("```", " ")
        .replace(Regex("`([^`]*)`"), "$1")
        .replace(Regex("!\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        .replace(Regex("\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        .replace(Regex("https?://\\S+|www\\.\\S+"), " ")
        .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s+"), "")
        .replace(Regex("(?m)^\\s{0,3}>\\s?"), "")
        .replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
        .replace(Regex("(?m)^\\s{0,3}([-*_]\\s*){3,}$"), "")
        .replace(Regex("(?m)^\\s*\\|[\\s:|-]+\\|\\s*$"), "")
        .replace(Regex("(?m)^\\s*\\|"), "")
        .replace(Regex("(?m)\\|\\s*$"), "")
        .replace("|", ", ")
        .replace(Regex("(\\*{1,3}|_{1,3}|~~)(?=\\S)"), "")
        .replace(Regex("(?<=\\S)(\\*{1,3}|_{1,3}|~~)"), "")
        .replace(Regex("(?i)\\be\\.g\\.,?"), "for example")
        .replace(Regex("(?i)\\bi\\.e\\.,?"), "that is")
        .replace(Regex("(?i)\\bvs\\."), "versus")
        .replace(Regex("(?<=\\W|^)\\$(\\d[\\d.,]*)"), "$1 dollars")
        .replace(Regex("(?<=\\W|^)\u00a3(\\d[\\d.,]*)"), "$1 pounds")
        .replace(Regex("(?<=\\W|^)\u20ac(\\d[\\d.,]*)"), "$1 euros")
        .replace(Regex("(\\d)\\s*%"), "$1 percent")
        .replace(Regex("(\\d[\\d.,]*)\\s*\u00b0\\s*C"), "$1 degrees Celsius")
        .replace(Regex("(\\d[\\d.,]*)\\s*\u00b0\\s*F"), "$1 degrees Fahrenheit")
        .replace("\u2265", " at least ")
        .replace("\u2264", " at most ")
        .replace("\u2248", " about ")
        .replace("\u2192", " to ")
        .replace("\u00b1", " plus or minus ")
        .replace("&", " and ")
        .replace(Regex("[\u2022\u25e6\u2023\u2605\u2606\u2713\u2714\u2717\u2718\u25cf\u25cb]"), "")
        .replace(Regex("[\u2600-\u27BF\u2B00-\u2BFF\uFE0F\u200D]"), "")
        .replace(Regex("[\uD800-\uDBFF][\uDC00-\uDFFF]"), "")
        .replace(Regex("([^.!?\u2026])\\s*\\n\\s*"), "$1. ")
        .replace(Regex("\\s*\n\\s*"), " ")
        .replace(Regex(" {2,}"), " ")
        .trim()
}
