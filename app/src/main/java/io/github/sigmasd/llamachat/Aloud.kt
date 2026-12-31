package io.github.sigmasd.llamachat

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Reads answers aloud: one message when its speaker button is tapped, or each answer as it's written
 * ([Settings.speakAnswers]), sentence by sentence ([Sentences]), the next one made ready while one plays. The voice is
 * the phone's, or a model on the user's own computer ([Settings.speakWith]); never a cloud one, which would be sent what
 * a local model said. One reading at a time: a new one ends the one before. Main thread only.
 */
object Aloud {
    private lateinit var app: Context

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** The message being read, or about to be: its button stops it. */
    var reading by mutableStateOf<Msg?>(null)
        private set
    private var now: Reading? = null

    /** Whether [c]'s answers are read as they're written: those the user is there for, not an agent's or a scheduled run's. */
    private fun follows(c: Conversation) = Prefs.current.speakAnswers && c.onScreen && !c.unattended && c.task != Task.Agent

    /** The speaker button of [m]: reads it, or stops. */
    fun toggle(m: Msg) {
        if (reading === m) return stop()
        stop()
        val pieces = Sentences().take(m.content, done = true)
        if (pieces.isEmpty()) return say("There is nothing to read aloud in this answer")
        reading = m
        now = Reading(null, asked = true).also {
            it.add(pieces)
            it.end()
        }
    }

    /** [m], being written in [c], got longer; [done]: it's whole, and another may follow it (a tool ran). */
    fun heard(c: Conversation, m: Msg, done: Boolean = false) {
        val r = now?.takeIf { it.of === c } ?: run {
            if (!follows(c) || m.content.isBlank() || muted === c) return
            stop()
            Reading(c, asked = false).also { now = it }
        }
        val pieces = r.sentences(m).take(m.content, done)
        if (pieces.isEmpty()) return
        reading = m
        r.add(pieces)
    }

    /** [c] starts an answer: it's read, even if the reading of the one before was stopped. */
    fun begins(c: Conversation) {
        if (muted === c) muted = null
    }

    /** [c]'s answer is over: what was heard of it is read to its end. */
    fun over(c: Conversation) {
        begins(c)
        now?.takeIf { it.of === c }?.end()
    }

    /** The chat whose answer goes on, its reading stopped: not taken up again at the next word, nor at the next step. */
    private var muted: Conversation? = null

    /** Quiet; with [c], only when it's from [c] that something is read. */
    fun stop(c: Conversation? = null) {
        val r = now ?: return
        if (c != null && r.of !== c && c.messages.none { it === reading }) return
        now = null
        reading = null
        r.close()
        muted = r.of?.takeIf { it.busy }
    }

    private fun say(text: String) = Toast.makeText(app, text, Toast.LENGTH_LONG).show()

    /** A sentence to say, and its sound once asked for (null: the phone says it). */
    private class Piece(val text: String) {
        var sound: Deferred<ByteArray?>? = null
    }

    /** One reading, of [of]'s answer as it's written, or (null) of a message. [asked]: the user tapped for it, so what goes wrong is said. */
    private class Reading(val of: Conversation?, val asked: Boolean) {
        private val scope: CoroutineScope = MainScope()
        private val queue = ArrayDeque<Piece>()
        private val more = Channel<Unit>(Channel.CONFLATED)
        private var ended = false
        private var message: Msg? = null
        private var cutter = Sentences()
        /** The model that speaks, when the user chose the server's voice and one is there; null once it failed. */
        private var model: Model? = if (Prefs.current.speakWith == "server") Models.speaker else null
        private var player: MediaPlayer? = null
        private var phoneTalks = false
        private var language = ""
        private val audio = app.getSystemService(AudioManager::class.java)
        private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        // (another app took the sound, a call came: it's quiet for good, and the button reads again)
        private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { if (it == AudioManager.AUDIOFOCUS_LOSS || it == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) stop() }.build()
        private var focused = false

        init {
            Speech.warm(app)
            // Kept going like an answer, so that it's read to its end with the screen off.
            Answering.started()
            scope.launch {
                try {
                    run()
                } finally {
                    if (isActive && now === this@Reading) stop()
                }
            }
        }

        /** What cuts [m], a message of its own for each step of an answer. */
        fun sentences(m: Msg): Sentences {
            if (m !== message) {
                message = m
                cutter = Sentences()
            }
            return cutter
        }

        fun add(pieces: List<String>) {
            queue += pieces.map(::Piece)
            prepare()
            more.trySend(Unit)
        }

        fun end() {
            ended = true
            more.trySend(Unit)
        }

        private suspend fun run() {
            while (true) {
                val p = queue.removeFirstOrNull()
                if (p == null) {
                    if (ended) return
                    // The model works on: the music may play meanwhile.
                    release()
                    more.receive()
                    continue
                }
                val sound = (p.sound ?: ask(p))?.await()
                prepare()
                if (!focused) {
                    focused = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                    // (a call is going on)
                    if (!focused) return
                }
                if (sound == null || !play(sound)) {
                    if (!phone(p.text)) {
                        if (asked) say("This phone has no voice to read with: add one in Android's settings, under Text-to-speech")
                        return
                    }
                }
            }
        }

        /** The next sentence's sound is asked for while this one plays. */
        private fun prepare() {
            queue.firstOrNull()?.let { if (it.sound == null) ask(it) }
        }

        private fun ask(p: Piece): Deferred<ByteArray?>? {
            val m = model ?: return null
            return scope.async {
                val lang = languageOf(p.text)
                // One that doesn't speak it would make noise of it: the phone's voice does.
                // (llama-server doesn't say what a voice speaks: English then, the one its voices have in common)
                if (lang.isNotEmpty() && m.languages.ifEmpty { listOf("en") }.none { it.substringBefore('-') == lang }) return@async null
                try {
                    // (a voice is loaded at its first sentence, in seconds: one that takes longer isn't coming)
                    withTimeoutOrNull(60_000) { Gateway.speak(m, p.text, lang.takeIf { m.languages.size > 1 }) } ?: null.also { model = null }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    model = null // the phone reads the rest, rather than each sentence waiting for a server that's off
                    null
                }
            }.also { p.sound = it }
        }

        /** The language [text] is in ("fr"), or that of the sentences before when it's too short to tell; "" unknown. */
        private suspend fun languageOf(text: String): String {
            val found = Sentences.script(text) ?: if (text.length < 20 && language.isNotEmpty()) null else withContext(Dispatchers.Default) {
                runCatching {
                    val c = app.getSystemService(TextClassificationManager::class.java).textClassifier
                    val r = c.detectLanguage(TextLanguage.Request.Builder(text).build())
                    if (r.localeHypothesisCount == 0) null else r.getLocale(0).takeIf { r.getConfidenceScore(it) >= 0.6f }?.language
                }.getOrNull() ?: Sentences.words(text)
            }
            if (!found.isNullOrEmpty()) language = found
            return language
        }

        /** Plays [wav] to its end; false when this phone can't. */
        private suspend fun play(wav: ByteArray): Boolean = suspendCancellableCoroutine { cont ->
            val p = MediaPlayer()
            player = p
            fun over(ok: Boolean) {
                if (player === p) player = null
                p.release()
                if (cont.isActive) cont.resume(ok)
            }
            try {
                p.setAudioAttributes(attributes)
                p.setDataSource(Sound(wav))
                p.setOnCompletionListener { over(true) }
                p.setOnErrorListener { _, _, _ -> over(false); true }
                p.setOnPreparedListener { it.start() }
                p.prepareAsync()
            } catch (_: Exception) {
                over(false)
            }
        }

        /** The phone says [text]; false when it has no voice at all. */
        private suspend fun phone(text: String): Boolean {
            if (!Speech.waitReady()) return false
            val lang = languageOf(text)
            phoneTalks = true
            suspendCancellableCoroutine { cont ->
                Speech.speak("aloud-" + java.util.UUID.randomUUID(), text, lang.takeIf(Speech::knows).orEmpty(), 1f, 1f) { event, _ ->
                    if (event != "start" && cont.isActive) cont.resume(Unit)
                }
            }
            phoneTalks = false
            return true
        }

        private fun release() {
            if (focused) audio.abandonAudioFocusRequest(focus)
            focused = false
        }


        private var closed = false

        fun close() {
            if (closed) return
            closed = true
            scope.cancel()
            player?.let { runCatching { it.release() } }
            player = null
            if (phoneTalks) Speech.stop()
            release()
            Answering.ended()
        }
    }

    private class Sound(private val bytes: ByteArray) : android.media.MediaDataSource() {
        override fun getSize() = bytes.size.toLong()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= bytes.size) return -1
            val n = minOf(size, bytes.size - position.toInt())
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
            return n
        }
        override fun close() {}
    }
}
