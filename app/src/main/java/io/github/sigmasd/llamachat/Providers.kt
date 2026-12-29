package io.github.sigmasd.llamachat

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * AI providers (OpenAI, Anthropic, Google, OpenRouter, Kilo…), without a server of the user's own between: the
 * ai-providers library knows each one's API, and takes and gives what every other server here does. In Settings, one is
 * a [Server] whose address is "provider:" and its id, with what it needs (its key) in [Server.settings]; so chats, the
 * model list, pages and scheduled tasks use it as any server.
 */
object Providers {
    private const val SCHEME = "provider:"

    /** The provider that answers without an account, for a start with nothing to set up. */
    const val FREE = "kilo"

    fun address(id: String) = SCHEME + id

    /** The provider's id when [address] is one's, else null. */
    fun idOf(address: String): String? = address.takeIf { it.startsWith(SCHEME) }?.removePrefix(SCHEME)

    /**
     * Used without a key: its free models, whose makers may keep what they're sent. Only when it was added so: one whose
     * key is missing (it came back from a backup, which has none) asks for the key.
     */
    fun keyless(s: Server) = idOf(s.baseUrl) == FREE && s.settings.isEmpty()

    /** It had a key, which is missing. */
    fun unkeyed(s: Server) = idOf(s.baseUrl) != null && s.settings.isNotEmpty() && s.settings.values.all { it.isBlank() }

    /** Something to ask the user for. */
    data class Field(val name: String, val label: String, val secret: Boolean, val optional: Boolean)

    data class Info(val id: String, val name: String, val doc: String, val fields: List<Field>, val models: Int, val free: Int, val keyless: Boolean, /** Its models come with a subscription. */ val plan: Boolean = false)

    private lateinit var app: Context

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** Starts the library: in a hidden page; the tests, which have none, put a Node process here. */
    internal var start: suspend (receive: (String) -> Unit, lost: () -> Unit) -> (String) -> Unit = { receive, lost -> ProviderPage.open(app, receive, lost) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val bridge by lazy { ProviderBridge(Gateway.http, scope) { receive, lost -> start(receive, lost) } }

    /** The list the library starts with: the one last taken from models.dev, unless the app came with a newer one. */
    internal fun catalog(shipped: String, kept: File): String {
        val own = runCatching { kept.readText() }.getOrNull() ?: return shipped
        return if ((dayOf(own) ?: return shipped) > (dayOf(shipped) ?: LocalDate.MIN)) own else shipped
    }

    /** The day a list was taken: it begins with it. */
    internal fun dayOf(list: String): LocalDate? =
        Regex("^\\{\"updated\":\"(\\d{4}-\\d\\d-\\d\\d)\"").find(list.take(60))?.let { runCatching { LocalDate.parse(it.groupValues[1]) }.getOrNull() }

    internal val keptList get() = File(app.filesDir, "providers.json")

    private const val EVERY_DAYS = 7
    private const val AGAIN_MS = 6 * 3600_000L
    private var day: LocalDate? = null
    @Volatile private var tried = 0L

    /** Told the list the library started with. */
    internal fun started(list: String) {
        day = dayOf(list)
    }

    /**
     * Takes the models and their prices from models.dev again when the list is a week old (600 KB), aside: what's
     * asked meanwhile is answered from the list there is, which also stays when this fails (tried again hours later).
     * The library keeps to the addresses it came with: the list can't have a key sent elsewhere.
     */
    private fun refreshIfOld() {
        val from = day ?: return
        val now = System.currentTimeMillis()
        if (ChronoUnit.DAYS.between(from, LocalDate.now(ZoneOffset.UTC)) < EVERY_DAYS || now - tried < AGAIN_MS) return
        tried = now
        scope.launch {
            try {
                val list = withTimeout(120_000) { bridge.call("refresh").first() } as String
                val part = File(keptList.path + ".part")
                part.writeText(list)
                if (!part.renameTo(keptList)) throw IOException("The list couldn't be kept")
                day = dayOf(list)
                listed.clear()
                withContext(Dispatchers.Main) { Models.load() }
            } catch (e: IOException) {
                Log.i("Providers", "The list of models stays as it was: ${e.message}")
            } catch (e: TimeoutCancellationException) {
                Log.i("Providers", "The list of models stays as it was: models.dev is too slow")
            }
        }
    }

    /** Every provider that can be used, by name. Not the programs of a computer (LM Studio…): those are servers, with an address. */
    suspend fun all(): List<Info> = (bridge.call("providers").first() as JSONArray)
        .let { a -> (0 until a.length()).map(a::getJSONObject) }.filter { it.optString("kind") != "local" }.map(::info).also { refreshIfOld() }

    private fun info(j: JSONObject): Info {
        val fields = j.getJSONArray("fields")
        return Info(
            j.getString("id"), j.getString("name"), j.optString("doc"),
            (0 until fields.length()).map { fields.getJSONObject(it) }.map { Field(it.getString("name"), it.getString("label"), it.optBoolean("secret"), it.optBoolean("optional")) },
            j.optInt("models"), j.optInt("free"), j.optBoolean("keyless"), j.optString("kind") == "plan",
        )
    }

    private class Listed(val settings: Map<String, String>, val at: Long, val models: List<Model>)

    private val listed = java.util.concurrent.ConcurrentHashMap<String, Listed>()

    /**
     * A provider's models. From the list the app keeps ([refreshIfOld]); the free ones used without a key come and go, so
     * those are asked for (kept ten minutes), and the app's list stands in when that fails.
     */
    suspend fun models(s: Server): List<Model> {
        needsKey(s)
        if (!keyless(s)) return models(s, live = false)
        listed[s.baseUrl]?.takeIf { it.settings == s.settings && System.currentTimeMillis() - it.at < 600_000 }?.let { return it.models }
        val live = try {
            withTimeoutOrNull(8_000) { models(s, live = true) }
        } catch (_: GatewayError) {
            null
        }
        if (live.isNullOrEmpty()) return models(s, live = false)
        listed[s.baseUrl] = Listed(s.settings, System.currentTimeMillis(), live)
        return live
    }

    private suspend fun models(s: Server, live: Boolean): List<Model> =
        modelsFrom(bridge.call("models", idOf(s.baseUrl), JSONObject(s.settings), live).explained(s).first() as JSONArray, s).also { refreshIfOld() }

    internal fun modelsFrom(a: JSONArray, s: Server): List<Model> = (0 until a.length()).map { a.getJSONObject(it) }.map { m ->
        val efforts = m.optJSONArray("efforts")?.let { e -> (0 until e.length()).map(e::getString) }.orEmpty()
        Model(m.getString("id"), context = m.optInt("context"), server = s.baseUrl, where = s.name, efforts = Thinking.sorted(efforts), owner = "provider", tools = m.opt("tools") != false, free = m.optBoolean("free"))
    }

    /** Asks the provider itself with these settings: why it refuses them, or null (it takes them, or can't say). */
    suspend fun refused(s: Server): String? = try {
        withTimeoutOrNull(10_000) { bridge.call("check", idOf(s.baseUrl), JSONObject(s.settings)).first() }
        null
    } catch (e: ProviderFailure) {
        e.takeIf { it.code == "authentication" || it.code == "missing_setting" }?.let { if (it.code == "authentication") "${s.name} refused this key" else said(s, it) }
    }

    private fun needsKey(s: Server) {
        if (unkeyed(s)) throw GatewayError("${s.name}'s key is missing (a backup doesn't hold keys): add it in Settings")
    }

    /** Asks a model: [body] and the chunks that come are the usual chat API's. */
    fun chat(s: Server, body: JSONObject): Flow<JSONObject> = if (unkeyed(s)) flow { needsKey(s) } else bridge.call("chat", idOf(s.baseUrl), JSONObject(s.settings), body).explained(s).map { it as JSONObject }

    private fun <T> Flow<T>.explained(s: Server): Flow<T> = catch { e -> throw if (e is ProviderFailure) GatewayError(said(s, e)) else e }

    /** A failure in words that say what to do. */
    internal fun said(s: Server, e: ProviderFailure): String {
        val words = e.message.orEmpty()
        return when (e.code) {
            "network" -> "Can't reach ${s.name}: is this phone online?"
            "timeout" -> "${s.name} didn't answer in time"
            "authentication" -> "${s.name} refused the key: check it in Settings. ($words)"
            "rate_limit" -> if (keyless(s)) "${s.name}'s free models have had enough requests from here for now. Wait a little, pick another one, or add your own key in Settings." else "${s.name}: too many requests for now. ($words)"
            "quota" -> "${s.name}: your account there has nothing left to spend. ($words)"
            // (the words a chat that's too long is known by)
            "context_overflow" -> if (Regex("maximum context length", RegexOption.IGNORE_CASE).containsMatchIn(words)) words else "The chat is over the model's maximum context length. ($words)"
            "missing_setting" -> "$words: add it in Settings"
            "invalid_setting" -> "$words: change it in Settings"
            "lost" -> words
            else -> "${s.name}: $words"
        }
    }
}

/**
 * The page the library runs in: hidden, and with no network (the app makes its requests, [ProviderBridge]). It stays for
 * as long as the app does; if Android takes it back, the next request makes another.
 */
private object ProviderPage {
    private const val ORIGIN = "https://providers.invalid"
    private val main = Handler(Looper.getMainLooper())

    /** The page, held for as long as it serves: Android takes back one that nothing holds, silently. */
    private var page: WebView? = null
    private val reader by lazy { Handler(HandlerThread("providers").apply { start() }.looper) }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun open(app: Context, receive: (String) -> Unit, lost: () -> Unit): (String) -> Unit {
        fun asset(name: String) = app.assets.open("providers/$name").use { it.readBytes().toString(Charsets.UTF_8) }
        val (script, catalog) = withContext(Dispatchers.IO) { asset("webview.js") to Providers.catalog(asset("catalog.json"), Providers.keptList).also(Providers::started) }
        return withContext(Dispatchers.Main) {
            var gone = false
            val loaded = CompletableDeferred<Unit>()
            val ran = CompletableDeferred<String?>()
            this@ProviderPage.page?.destroy() // one that went silent
            val page = WebView(app).also { this@ProviderPage.page = it }
            page.settings.javaScriptEnabled = true
            page.settings.blockNetworkLoads = true
            page.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    loaded.complete(Unit)
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    gone = true
                    view.destroy()
                    if (this@ProviderPage.page === view) this@ProviderPage.page = null
                    val why = ProviderFailure("lost", "Android closed the page that talks to the provider")
                    loaded.completeExceptionally(why)
                    ran.completeExceptionally(why)
                    lost()
                    return true // (else Android closes the whole app)
                }
            }
            try {
                page.loadDataWithBaseURL("$ORIGIN/", "<!DOCTYPE html><title>providers</title>", "text/html", "utf-8", null)
                loaded.await()
                page.evaluateJavascript("$script\n;typeof AIProviders") { ran.complete(it) }
                if (withTimeoutOrNull(20_000) { ran.await() } != "\"object\"") {
                    throw ProviderFailure("failed", "This phone's Android System WebView is too old for providers: update it in the Play Store")
                }
            } catch (e: Exception) {
                if (!gone) page.destroy()
                this@ProviderPage.page = null
                throw e
            }
            val (here, there) = page.createWebMessageChannel()
            here.setWebMessageCallback(
                object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(port: WebMessagePort, message: WebMessage) = receive(message.data.orEmpty())
                },
                reader,
            )
            page.postWebMessage(WebMessage("", arrayOf(there)), Uri.parse(ORIGIN))
            here.postMessage(WebMessage(catalog))
            val send: (String) -> Unit = { text -> main.post { if (!gone) runCatching { here.postMessage(WebMessage(text)) } } }
            send
        }
    }
}
