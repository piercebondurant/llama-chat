package io.github.sigmasd.llamachat

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import kotlin.coroutines.resume

/**
 * The model's test pages: each runs out of sight in a WebView of its own, so neither the model nor the user takes it
 * away by opening something in the browser, until it calls `llamachat.done(result)`. A chat leaves it to work beside
 * it ([Background.page]).
 */
object PageTests {
    private lateinit var app: Context

    /** The longest a test may take, and when the model doesn't say, in seconds. */
    const val MAX = 600
    const val SECONDS = 60

    /** The most of its result the model gets. */
    private const val LONG = 12_000

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** Why the file at [path] can't be a test, or null. */
    fun refusal(path: String): String? = when {
        Files.mime(java.io.File(path)) != "text/html" -> "a test is an HTML page that calls llamachat.done(result)"
        Outside.limits(path) != null -> "only a page of your own can be a test (this one is from someone else, or a copy for the gallery): open it without test"
        else -> null
    }

    /** Runs the page at [path] until it's done, or for [seconds]; what the model reads of it. */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun run(path: String, seconds: Int): String = withContext(Dispatchers.Main) {
        refusal(path)?.let { throw IllegalStateException(it) }
        val limit = seconds.coerceIn(1, MAX)
        val from = android.os.SystemClock.elapsedRealtime()
        val done = CompletableDeferred<String?>()
        val errors = LinkedHashSet<String>()
        val notes = LinkedHashSet<String>()
        fun error(text: String) { if (errors.size < 15) errors += text.take(300) }
        fun where(url: String) = Files.pathOf(url) ?: url
        var gone = false
        val w = WebView(app)
        val bridge = Files.Bridge({ true }, told = { main -> if (notes.size < 15) notes += main.take(300) }).also {
            it.web = w
            it.onDone = { text -> done.complete(text) }
        }
        try {
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.addJavascriptInterface(bridge, "llamachatNative")
            w.webViewClient = object : WebViewClient() {
                // It stays on the model's pages: a site would find the bridge there.
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    if (request.url.host in Files.HOSTS) Files.serve(request.url.toString()) else if (request.isForMainFrame) Files.refused() else null

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = request.isForMainFrame && request.url.host !in Files.HOSTS

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) =
                    error("Couldn't load ${where(request.url.toString())} (${response.statusCode} ${response.reasonPhrase.orEmpty()})")

                override fun onReceivedError(view: WebView, request: WebResourceRequest, e: WebResourceError) =
                    error("Couldn't load ${where(request.url.toString())}: ${e.description}")

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    gone = true
                    done.complete(null)
                    return true
                }
            }
            w.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                    if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) error(m.message() + m.sourceId()?.takeIf { it.isNotBlank() }?.let { " (${where(it)} line ${m.lineNumber()})" }.orEmpty())
                    return true
                }

                // Nobody to answer its dialogs.
                override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult) = true.also { result.cancel() }
                override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult) = true.also { result.cancel() }
                override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult) = true.also { result.cancel() }
                override fun onPermissionRequest(request: android.webkit.PermissionRequest) = request.deny()
            }
            // Laid out as a phone screen, like the browser when nothing shows it.
            val m = app.resources.displayMetrics
            w.measure(
                View.MeasureSpec.makeMeasureSpec(minOf(m.widthPixels, m.heightPixels), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxOf(m.widthPixels, m.heightPixels), View.MeasureSpec.EXACTLY),
            )
            w.layout(0, 0, w.measuredWidth, w.measuredHeight)
            w.loadUrl(Files.url(path))
            val said = withTimeoutOrNull(limit * 1000L) { done.await() }
            val text = if (said != null || gone) "" else withTimeoutOrNull(3_000) {
                suspendCancellableCoroutine { c -> w.evaluateJavascript("(document.body&&document.body.innerText||'').slice(0,2000)") { if (c.isActive) c.resume(it ?: "") } }
            }?.let { runCatching { JSONArray("[$it]").getString(0) }.getOrNull() }.orEmpty()
            report(path, said, gone, (android.os.SystemClock.elapsedRealtime() - from) / 1000, text.trim(), errors, notes)
        } finally {
            bridge.close()
            w.destroy()
        }
    }

    /** What the model reads: what the page gave ([said]; null: it never did, with its [text] then), and what went wrong. */
    fun report(path: String, said: String?, gone: Boolean, seconds: Long, text: String, errors: Collection<String>, notes: Collection<String>) = buildString {
        when {
            gone -> append("The test $path crashed its page after $seconds s.")
            said == null -> append("The test $path didn't call llamachat.done(result) in $seconds s, so it was stopped." + if (text.isEmpty()) " Its page is empty." else " Its page says:\n$text")
            else -> append("The test $path ended after $seconds s with:\n").append(if (said.length > LONG) said.take(LONG) + "\n[Cut: ${said.length} characters in all]" else said.ifBlank { "(nothing)" })
        }
        if (errors.isNotEmpty()) append("\n\nErrors on its pages:\n").append(errors.joinToString("\n") { "- $it" })
        if (notes.isNotEmpty()) append("\n\nWhat they did that happens only when the user opens the page as an artifact:\n").append(notes.joinToString("\n") { "- $it" })
    }
}
