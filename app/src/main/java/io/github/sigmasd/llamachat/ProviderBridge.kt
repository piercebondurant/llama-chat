package io.github.sigmasd.llamachat

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Why a provider didn't answer: [code] as the library names it ("authentication", "rate_limit", "network"…). */
class ProviderFailure(val code: String, message: String) : IOException(message)

/**
 * The app's end of the providers library (ai-providers' src/bridge.ts says what goes through): calls to it, and the
 * requests it wants made, which the app makes, so nothing leaves the phone but through here. [open] starts the library
 * and gives a way to talk to it: a hidden page in the app ([ProviderPage]), a Node process in the tests.
 */
internal class ProviderBridge(
    http: OkHttpClient,
    private val scope: CoroutineScope,
    private val open: suspend (receive: (String) -> Unit, lost: () -> Unit) -> (String) -> Unit,
) {
    // A redirect isn't followed: some of the headers that hold a key would go along, wherever it leads.
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val ids = AtomicLong()
    private val opening = Mutex()

    /** In milliseconds: how long the library may take to say it has taken a call (it does at once, a slow phone allowed for)… */
    internal var SILENT = 5_000L

    /** …how long it may say nothing during a call before it's asked whether it's still there… */
    internal var QUIET = 15_000L

    /** …and how long it may take to start. */
    internal var START = 45_000L

    /** The page in use; null: none yet, or it stopped. */
    @Volatile private var page: Page? = null

    private class Request(val of: String, val call: Call)

    /** One start of the library, with its own calls and requests: nothing one that stopped still says reaches those of the next. */
    private inner class Page {
        lateinit var send: (String) -> Unit
        private val calls = ConcurrentHashMap<String, Channel<JSONObject>>()
        private val requests = ConcurrentHashMap<String, Request>()
        private val asking = Mutex()

        @Volatile private var heard = 0L

        @Volatile var gone = false
            private set

        private fun say(t: String, id: String, more: JSONObject.() -> Unit = {}) {
            if (!gone) send(JSONObject().put("t", t).put("id", id).apply(more).toString())
        }

        /** What comes of a call to the library. */
        fun ask(id: String, method: String, args: JSONArray): Channel<JSONObject> {
            val box = Channel<JSONObject>(Channel.UNLIMITED)
            calls[id] = box
            if (gone) box.close(cut()) // (it stopped just now, maybe before it could see this one)
            say("call", id) { put("method", method).put("args", args) }
            return box
        }

        /** The call is over, or stopped: its requests with it, at once, whatever the library still has to do. */
        fun end(id: String, stopped: Boolean) {
            calls.remove(id)
            requests.values.filter { it.of == id }.forEach { it.call.cancel() }
            if (stopped) say("cancel", id)
        }

        /** Whether it still answers, once it has said nothing for a while: a page can stop without a word. */
        suspend fun check() = asking.withLock {
            // (twice: the phone may have slept through the first)
            repeat(2) {
                if (gone || System.nanoTime() - heard < QUIET * 1_000_000) return@withLock
                val id = ids.incrementAndGet().toString()
                try {
                    val box = ask(id, "ping", JSONArray())
                    withTimeoutOrNull(SILENT) { box.receive() }
                } catch (_: ProviderFailure) {
                } finally {
                    calls.remove(id)
                }
            }
            if (System.nanoTime() - heard >= QUIET * 1_000_000) lost()
        }

        private fun cut() = ProviderFailure("lost", "The answer was cut: Android closed the page that talks to the provider")

        /** It stopped (Android took its page back): what was asked fails, and the next call starts another. */
        fun lost() {
            gone = true
            if (page === this) page = null
            calls.values.forEach { it.close(cut()) }
            requests.values.forEach { it.call.cancel() }
        }

        fun received(text: String) {
            if (gone) return
            heard = System.nanoTime()
            try {
                val m = JSONObject(text)
                val id = m.getString("id")
                when (m.getString("t")) {
                    "fetch" -> request(id, m)
                    "abort" -> requests.remove(id)?.call?.cancel()
                    else -> calls[id]?.trySend(m)
                }
            } catch (e: JSONException) {
                Log.w("Providers", "The library said something that isn't understood: ${e.message}")
            }
        }

        private fun request(id: String, m: JSONObject) {
            val of = m.getString("call")
            if (!calls.containsKey(of)) return // stopped while the library was making it
            val call = try {
                val b = okhttp3.Request.Builder().url(m.getString("url"))
                val headers = m.getJSONArray("headers")
                for (i in 0 until headers.length()) {
                    val h = headers.getJSONArray(i)
                    // (OkHttp unpacks what it asked for itself only)
                    if (!h.getString(0).equals("accept-encoding", ignoreCase = true)) b.header(h.getString(0), h.getString(1))
                }
                val method = m.getString("method")
                val body = if (m.isNull("body")) null else Base64.getDecoder().decode(m.getString("body")).toRequestBody()
                b.method(method, body ?: ByteArray(0).toRequestBody().takeIf { method != "GET" && method != "HEAD" })
                val made = b.build()
                // (the tests' provider is on this computer)
                require(made.url.isHttps || made.url.host == "127.0.0.1") { "Its address isn't https" }
                http.newCall(made)
            } catch (e: IllegalArgumentException) {
                say("fail", id) { put("message", e.message) }
                return
            }
            requests[id] = Request(of, call)
            if (gone || !calls.containsKey(of)) call.cancel() // (stopped meanwhile)
            scope.launch(Dispatchers.IO) {
                try {
                    call.execute().use { r ->
                        say("head", id) { put("status", r.code).put("headers", JSONArray(r.headers.map { (k, v) -> JSONArray(listOf(k, v)) })) }
                        val source = r.body!!.source()
                        val some = okio.Buffer()
                        while (source.read(some, 32_768) >= 0) say("data", id) { put("data", Base64.getEncoder().encodeToString(some.readByteArray())) }
                        say("end", id)
                    }
                } catch (e: IOException) {
                    if (!call.isCanceled()) say("fail", id) { put("message", e.message ?: e.toString()) }
                } finally {
                    requests.remove(id)
                }
            }
        }
    }

    private suspend fun started(): Page = opening.withLock {
        page ?: Page().also { p ->
            p.send = withTimeoutOrNull(START) { open(p::received, p::lost) } ?: throw silent()
            page = p
            if (p.gone) page = null
        }
    }

    private fun silent() = ProviderFailure("lost", "The part of the app that talks to providers doesn't start. Close the app and open it again.")

    /** Asks the library: a "value" comes alone, chunks come until it's done. Stopping the collection stops the call. */
    fun call(method: String, vararg args: Any?): Flow<Any> = flow {
        val given = JSONArray(args.map { it ?: JSONObject.NULL })
        repeat(2) {
            val id = ids.incrementAndGet().toString()
            val at = started()
            var over = false
            try {
                val box = at.ask(id, method, given)
                // It says at once that it has taken the call. One that doesn't is gone without a word: another is asked.
                val taken = try {
                    withTimeoutOrNull(SILENT) { box.receive() }?.getString("t") == "started"
                } catch (_: ProviderFailure) {
                    false
                }
                if (!taken) {
                    at.lost()
                    return@repeat
                }
                while (true) {
                    val m = withTimeoutOrNull(QUIET) { box.receive() }
                    if (m == null) {
                        at.check()
                        continue
                    }
                    when (m.getString("t")) {
                        "chunk" -> emit(m.get("value"))
                        "value" -> {
                            over = true
                            emit(m.get("value"))
                            return@flow
                        }
                        "done" -> {
                            over = true
                            return@flow
                        }
                        "error" -> {
                            over = true
                            val e = m.getJSONObject("error")
                            throw ProviderFailure(e.optString("code"), e.optString("message"))
                        }
                    }
                }
            } finally {
                at.end(id, stopped = !over)
            }
        }
        throw silent()
    }
}
