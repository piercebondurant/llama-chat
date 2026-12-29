package io.github.sigmasd.llamachat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The app's end of the providers library, with the library itself: the script the app ships, run by Node here instead of
 * a hidden page, and a small server standing for the provider. Skipped where there's no Node.
 */
class ProvidersTest {
    /** The script in a Node process, a line for each message. */
    private class NodePage {
        val process: Process = ProcessBuilder("node", "-e", RUN, asset("webview.js").path, asset("catalog.json").path).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val out = process.outputStream.bufferedWriter()

        fun open(receive: (String) -> Unit, lost: () -> Unit): (String) -> Unit {
            thread(isDaemon = true) {
                process.inputStream.bufferedReader().forEachLine(receive)
                lost()
            }
            return { text -> synchronized(out) { runCatching { out.write(text + "\n"); out.flush() } } }
        }

        companion object {
            const val RUN = "const fs=require('fs'),[,script,catalog]=process.argv;(0,eval)(fs.readFileSync(script,'utf8'));" +
                "const port={onmessage:null,postMessage:t=>process.stdout.write(t+'\\n')};AIProviders.start(port,fs.readFileSync(catalog,'utf8'));" +
                "require('readline').createInterface({input:process.stdin}).on('line',data=>port.onmessage({data}))"

            fun asset(name: String) = listOf("src/main/assets/providers", "app/src/main/assets/providers").map { File(it, name) }.first { it.exists() }
        }
    }

    private val pages = CopyOnWriteArrayList<NodePage>()
    private val seen = CopyOnWriteArrayList<Pair<String, String>>()
    private var answer: (Socket) -> Unit = {}
    private lateinit var server: ServerSocket
    /** The provider's address, answered by [server]. */
    private val http = Gateway.http.newBuilder().addInterceptor { c ->
        val r = c.request()
        check(r.url.isHttps && r.url.host == "neon.invalid") { "asked ${r.url}" }
        c.proceed(r.newBuilder().url(r.url.newBuilder().scheme("http").host("127.0.0.1").port(server.localPort).build()).build())
    }.build()
    private val bridge = ProviderBridge(http, CoroutineScope(Dispatchers.IO)) { receive, lost -> NodePage().also { pages += it }.open(receive, lost) }
    private val settings get() = JSONObject().put("NEON_AI_GATEWAY_BASE_URL", "https://neon.invalid").put("NEON_AI_GATEWAY_TOKEN", "sk-very-secret")

    @Before
    fun start() {
        assumeTrue(runCatching { ProcessBuilder("node", "--version").start().waitFor() == 0 }.getOrDefault(false))
        server = ServerSocket(0)
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    s.use {
                        val input = s.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                        val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                        seen += head.toString() to input.readNBytes(length).toString(Charsets.UTF_8)
                        runCatching { answer(s) }
                    }
                }
            }
        }
    }

    @After
    fun stop() {
        if (::server.isInitialized) server.close()
        pages.forEach { it.process.destroy() }
    }

    private fun Socket.say(text: String) = getOutputStream().run { write(text.toByteArray()); flush() }

    private fun chunk(delta: String, finish: String = "null") = "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":$delta,\"finish_reason\":$finish}]}\n\n"

    private fun streamed(vararg parts: String): (Socket) -> Unit = { s ->
        s.say("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
        for (p in parts) s.say(p)
        s.say("data: [DONE]\n\n")
    }

    private fun ask(vararg messages: JSONObject) = bridge.call("chat", "neon", settings, JSONObject().put("model", "glm-5-2").put("messages", JSONArray(messages.toList())))

    private fun user(text: String) = JSONObject().put("role", "user").put("content", text)

    private fun List<Any>.deltas() = map { (it as JSONObject).getJSONArray("choices").getJSONObject(0).getJSONObject("delta") }

    @Test
    fun `an answer comes in pieces, the key and the request having gone to the provider`() = runBlocking {
        answer = streamed(chunk("{\"content\":\"Ça va \"}"), chunk("{\"content\":\"bien 😀\"}"), chunk("{}", "\"stop\""))
        val got = withTimeout(20_000) { ask(user("Salut 😀")).toList() }.deltas()
        assertEquals(listOf("Ça va ", "bien 😀"), got.map { it.optString("content") }.filter { it.isNotEmpty() })
        val (head, body) = seen.single()
        assertTrue(head.startsWith("POST /v1/chat/completions "))
        assertTrue(Regex("(?i)authorization: Bearer sk-very-secret").containsMatchIn(head))
        assertTrue(body.contains("Salut 😀"))
    }

    @Test
    fun `a step with tools goes back with what the provider wants back, saved chats included`() = runBlocking {
        answer = streamed(
            chunk("{\"reasoning_content\":\"Look it up.\"}"),
            chunk("{\"tool_calls\":[{\"index\":0,\"id\":\"t1\",\"type\":\"function\",\"function\":{\"name\":\"web_search\",\"arguments\":\"{\\\"query\\\":\\\"x\\\"}\"}}]}"),
            chunk("{}", "\"tool_calls\""),
        )
        val got = withTimeout(20_000) { ask(user("Search x")).toList() }.deltas()
        val m = Msg(Role.Assistant).apply {
            model = "glm-5-2"
            reasoning = "Look it up."
            toolCalls += ToolCall("t1", "web_search", "{\"query\":\"x\"}")
            providerState = got.last().getString("provider_state")
        }
        assertNull(m.toJson("glm-5-2").opt("provider_state")) // not to other servers
        assertNull(m.toJson("another", state = true).opt("provider_state"))
        answer = streamed(chunk("{\"content\":\"Done\"}"), chunk("{}", "\"stop\""))
        val result = JSONObject().put("role", "tool").put("tool_call_id", "t1").put("content", "found")
        withTimeout(20_000) { ask(user("Search x"), m.toJson("glm-5-2", state = true), result).toList() }
        val sent = seen.last().second
        assertTrue(sent, sent.contains("Look it up.") && sent.contains("found") && sent.contains("\"t1\""))
    }

    @Test
    fun `stopping an answer hangs up on the provider`() = runBlocking {
        var hungUp = false
        answer = { s ->
            s.say("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
            try {
                while (true) {
                    s.say(chunk("{\"content\":\"la \"}"))
                    Thread.sleep(20)
                }
            } catch (_: Exception) {
                hungUp = true
            }
        }
        withTimeout(20_000) { ask(user("Sing")).first { (it as JSONObject).toString().contains("la ") } }
        withTimeout(10_000) { while (!hungUp) delay(20) }
    }

    @Test
    fun `answers at once each keep to themselves, a long one whole`() = runBlocking {
        val long = "é".repeat(200_000)
        answer = { s -> streamed(chunk("{\"content\":\"${if (seen.last().second.contains("long")) long else "short"}\"}"), chunk("{}", "\"stop\""))(s) }
        val texts = withTimeout(30_000) {
            listOf("long").map { async(Dispatchers.IO) { ask(user(it)).toList().deltas().joinToString("") { d -> d.optString("content") } } }.awaitAll()
        }
        assertEquals(long, texts[0])
        answer = streamed(chunk("{\"content\":\"short\"}"), chunk("{}", "\"stop\""))
        val many = withTimeout(30_000) { (1..8).map { async(Dispatchers.IO) { ask(user("n$it")).toList().deltas().joinToString("") { d -> d.optString("content") } } }.awaitAll() }
        assertEquals(List(8) { "short" }, many)
    }

    @Test
    fun `failures are told apart and said in words`() = runBlocking {
        val s = Server("Neon", "provider:neon", settings = mapOf("a" to "b"))
        suspend fun failure(status: Int, message: String): ProviderFailure {
            answer = { it.say("HTTP/1.1 $status X\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n{\"error\":{\"message\":\"$message\"}}") }
            return try {
                withTimeout(40_000) { ask(user("Hi")).toList() }
                throw AssertionError("answered")
            } catch (e: ProviderFailure) {
                e
            }
        }
        failure(401, "bad key sk-very-secret given").let { assertEquals("authentication", it.code); assertEquals("Neon refused the key: check it in Settings. (bad key [key] given)", Providers.said(s, it)) }
        // known by the words Conversation looks for, to make room and ask again
        assertTrue(Providers.said(s, failure(400, "prompt is too long: 300000 tokens > 200000 maximum")).contains("maximum context length"))
        server.close()
        try {
            withTimeout(40_000) { ask(user("Hi")).toList() }
            fail("answered")
        } catch (e: ProviderFailure) {
            assertEquals("network", e.code)
            assertEquals("Can't reach Neon: is this phone online?", Providers.said(s, e))
        }
    }

    @Test
    fun `the page taken back by Android fails what was asked, and the next call starts another`() = runBlocking {
        answer = { Thread.sleep(30_000) }
        val asked = CoroutineScope(Dispatchers.IO).async { runCatching { ask(user("Hi")).toList() }.exceptionOrNull() }
        withTimeout(20_000) { while (seen.isEmpty()) delay(20) }
        pages.single().process.destroy()
        assertEquals("lost", (withTimeout(10_000) { asked.await() } as ProviderFailure).code)
        assertTrue((withTimeout(20_000) { bridge.call("providers").first() } as JSONArray).length() > 300)
        assertEquals(2, pages.size)
    }

    @Test
    fun `a page gone without a word is replaced, and the call answered`() = runBlocking {
        var opened = 0
        val again = ProviderBridge(Gateway.http, CoroutineScope(Dispatchers.IO)) { receive, lost ->
            val page = NodePage().also { pages += it }.open(receive, lost)
            // the first takes one call, then says nothing any more
            var taken = 0
            if (++opened == 1) ({ text -> if (taken++ == 0) page(text) }) else page
        }
        again.SILENT = 2_000
        assertTrue((withTimeout(20_000) { again.call("providers").first() } as JSONArray).length() > 300)
        // several at once, as when the models are listed
        val lists = withTimeout(20_000) { (1..3).map { async(Dispatchers.IO) { again.call("models", "kilo", JSONObject(), false).first() as JSONArray } }.awaitAll() }
        assertTrue(lists.all { it.length() > 5 })
        assertEquals(2, opened)
    }

    @Test
    fun `models come as the app's, with their efforts, and free ones only without a key`() = runBlocking {
        val claude = Server("Anthropic", "provider:anthropic", settings = mapOf("ANTHROPIC_API_KEY" to "KEY"))
        val list = Providers.modelsFrom(withTimeout(20_000) { bridge.call("models", "anthropic", JSONObject(claude.settings), false).first() } as JSONArray, claude)
        val haiku = list.first { it.id == "claude-haiku-4-5" }
        assertEquals("provider:anthropic", haiku.server)
        assertEquals(200_000, haiku.context)
        assertEquals(listOf("", "low", "medium", "high", "off"), Thinking.choices(haiku))
        assertEquals("none", Thinking.quick(haiku).effort)
        assertFalse(Local.of(claude, haiku.id, haiku))
        val kilo = Server("Kilo free", Providers.address(Providers.FREE))
        val free = Providers.modelsFrom(withTimeout(20_000) { bridge.call("models", "kilo", JSONObject(), false).first() } as JSONArray, kilo)
        assertEquals("kilo-auto/free", free.first().id)
        assertTrue(free.all { it.id.endsWith("free") })
    }

    @Test
    fun `a provider is cloud whatever it's called, and gets what the user leaves to cloud models`() {
        val kilo = Server("Kilo free", Providers.address(Providers.FREE))
        assertFalse(Local.of(kilo, "kilo-auto/free"))
        assertFalse(Local.of(kilo.copy(local = true, owner = "llamatop"), "kilo-auto/free"))
        fun given(p: Settings) = Tools.definitions(agent = true, newChat = true, local = false, settings = p).toString()
        assertTrue(given(Settings()).contains("\"web_search\""))
        assertFalse(given(Settings(toolsLocal = setOf("web_search"))).contains("\"web_search\""))
    }

    @Test
    fun `a provider's settings are kept, and stay out of backups`() {
        val s = Settings(servers = listOf(Server("Groq", "provider:groq", settings = mapOf("GROQ_API_KEY" to "SECRET")), Server("Kilo free", "provider:kilo")))
        assertEquals(s.servers, settingsFrom(JSONObject(s.toJson().toString())).servers)
        val saved = Backup.withoutSecrets(s.toJson())
        assertFalse(saved.toString().contains("SECRET"))
        // back from a backup, one that had a key asks for it: never used without one instead, on what others may read
        val keyed = Server("Kilo Gateway", "provider:kilo", settings = mapOf("KILO_API_KEY" to "SECRET"))
        val back = settingsFrom(Backup.withoutSecrets(Settings(servers = listOf(keyed, s.servers[0])).toJson())).servers
        for (b in back) {
            assertTrue(Providers.unkeyed(b) && !Providers.keyless(b))
            for (f in listOf<suspend () -> Any>({ Providers.models(b) }, { Providers.chat(b, JSONObject()).toList() })) {
                assertTrue(runBlocking { runCatching { f() } }.exceptionOrNull()!!.message!!.startsWith("${b.name}'s key is missing"))
            }
        }
        assertTrue(settingsFrom(saved).servers[1].let { Providers.keyless(it) && !Providers.unkeyed(it) })
        assertFalse(Tailscale.through("provider:groq"))
    }

    @Test
    fun `the newer of the kept list and the app's own is used, and a broken one never`() {
        val kept = File.createTempFile("providers", ".json")
        try {
            fun list(day: String) = "{\"updated\":\"$day\",\"providers\":[]}"
            val shipped = list("2026-12-29")
            assertEquals(shipped, Providers.catalog(shipped, File(kept.path + "-none")))
            kept.writeText(list("2027-01-05"))
            assertEquals(list("2027-01-05"), Providers.catalog(shipped, kept))
            // the app was updated since, with a newer list (and maybe other addresses)
            assertEquals(list("2027-02-01"), Providers.catalog(list("2027-02-01"), kept))
            for (broken in listOf("", "<html>", "{\"updated\":\"soon\"")) assertEquals(shipped, Providers.catalog(shipped, kept.apply { writeText(broken) }))
            assertEquals("2026", NodePage.asset("catalog.json").readText().let { Providers.dayOf(it)!!.year.toString() })
        } finally {
            kept.delete()
        }
    }

    @Test
    fun `the providers people know come first, and a search finds the others`() = runBlocking {
        fun p(id: String, name: String) = Providers.Info(id, name, "", emptyList(), 1, 0, false)
        val all = listOf(p("abacus", "Abacus"), p("openai", "OpenAI"), p("kilo", "Kilo Gateway"), p("moonshotai", "Moonshot AI"))
        assertEquals(listOf("kilo", "openai", "abacus", "moonshotai"), found(all, "").map { it.id })
        assertEquals(listOf("moonshotai"), found(all, "moon ai").map { it.id })
    }

    @Test
    fun `free models can be shown alone, plans that are paid for not among them`() = runBlocking {
        val list = withTimeout(20_000) { bridge.call("models", "openrouter", JSONObject(), false).first() } as JSONArray
        val router = Providers.modelsFrom(list, Server("OpenRouter", "provider:openrouter"))
        val mine = Model("Qwen4", server = "http://pc/v1")
        val free = Picker.free(router + mine, local = { it == mine })
        assertTrue(mine in free && free.size in 5..60)
        assertTrue(free.all { it == mine || it.id.endsWith("free") || it.free })
        assertFalse(free.any { it.id == "openrouter/auto" })
        // (some can't call tools: they get none)
        assertTrue(router.any { it.tools } && router.any { !it.tools })
        fun p(id: String, models: Int, free: Int, plan: Boolean = false) = Providers.Info(id, id, "", emptyList(), models, free, id == "kilo", plan)
        val all = listOf(p("kilo", 460, 17), p("groq", 7, 1), p("openai", 37, 0), p("nvidia", 18, 18), p("kimi", 7, 0, plan = true))
        assertEquals(listOf("kilo", "groq", "nvidia"), found(all, "", freeOnly = true).map { it.id })
        assertEquals(listOf("460 models · 17 free, no key needed", "7 models · 1 free", "37 models", "18 models · free", "7 models · with its paid plan"), all.map(::offer))
        assertTrue(settingsFrom(Settings(freeOnly = true).toJson()).freeOnly)
    }

    /** A page of the test's own: what it's sent, and a way to speak as it. */
    private class FakePage(val receive: (String) -> Unit) {
        val got = CopyOnWriteArrayList<JSONObject>()

        fun say(t: String, id: String, more: JSONObject.() -> Unit = {}) = receive(JSONObject().put("t", t).put("id", id).apply(more).toString())

        fun fetch(id: String, call: String, url: String) = say("fetch", id) { put("call", call).put("url", url).put("method", "GET").put("headers", JSONArray()).put("body", JSONObject.NULL) }
    }

    private val fakes = CopyOnWriteArrayList<FakePage>()

    private fun faked(does: FakePage.(JSONObject) -> Unit) = ProviderBridge(http, CoroutineScope(Dispatchers.IO)) { receive, _ ->
        val page = FakePage(receive).also { fakes += it };
        { text -> JSONObject(text).let { page.got += it; page.does(it) } }
    }

    @Test
    fun `a redirect isn't followed, so the key goes nowhere else`() = runBlocking {
        for (status in listOf(302, 307, 308)) {
            seen.clear()
            answer = { it.say("HTTP/1.1 $status Moved\r\nLocation: https://neon.invalid/elsewhere\r\nContent-Length: 0\r\nConnection: close\r\n\r\n") }
            val e = withTimeout(40_000) { runCatching { ask(user("Hi")).toList() } }.exceptionOrNull()
            assertTrue("$e", e is ProviderFailure)
            assertTrue(seen.isNotEmpty() && seen.none { it.first.contains("/elsewhere") })
        }
    }

    @Test
    fun `a request the library makes for a call that was stopped isn't sent, nor one that isn't encrypted`() = runBlocking {
        answer = { it.say("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n") }
        val b = faked { m ->
            when (m.getString("t")) {
                "call" -> {
                    say("started", m.getString("id"))
                    if (m.getString("method") == "plain") fetch("p", m.getString("id"), "http://neon.invalid/") else say("chunk", m.getString("id")) { put("value", "a") }
                }
                "cancel" -> fetch("late", m.getString("id"), "https://neon.invalid/late")
                "fail" -> say("value", "2") { put("value", m.getString("message")) }
            }
        }
        withTimeout(5_000) { b.call("chat").first() }
        assertEquals("cancel", fakes.single().got.last().getString("t"))
        assertEquals("Its address isn't https", withTimeout(5_000) { b.call("plain").first() })
        delay(300)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `a page that freezes during an answer fails it, and what it says later reaches no other call`() = runBlocking {
        val b = faked { m ->
            val id = m.getString("id")
            // the first page takes the call, writes a word, then says nothing more
            if (this === fakes[0]) { if (m.getString("t") == "call" && m.getString("method") == "chat") { say("started", id); say("chunk", id) { put("value", "old") } } }
            else if (m.getString("t") == "call") {
                say("started", id)
                fakes[0].say("chunk", id) { put("value", "old") }
                fakes[0].fetch("f", id, "https://neon.invalid/old")
                say("chunk", id) { put("value", "new") }
                say("done", id)
            }
        }
        b.QUIET = 200
        b.SILENT = 200
        val first = mutableListOf<Any>()
        val e = withTimeout(10_000) { runCatching { b.call("chat").collect { first += it } } }.exceptionOrNull()
        assertEquals("lost", (e as ProviderFailure).code)
        assertEquals(listOf<Any>("old"), first)
        assertEquals(listOf<Any>("new"), withTimeout(5_000) { b.call("chat").toList() })
        delay(200)
        assertTrue(seen.isEmpty())
        assertEquals(2, fakes.size)
    }

    @Test
    fun `a slow provider isn't a frozen page, and one that never starts isn't waited for`() = runBlocking {
        val b = faked { m ->
            val id = m.getString("id")
            if (m.getString("t") == "call") say("started", id)
            if (m.optString("method") == "ping") say("value", id) { put("value", true) }
            if (m.optString("method") == "chat") thread { Thread.sleep(1_500); say("chunk", id) { put("value", "at last") }; say("done", id) }
        }
        b.QUIET = 100
        b.SILENT = 100
        assertEquals(listOf<Any>("at last"), withTimeout(10_000) { b.call("chat").toList() })
        assertEquals(1, fakes.size)
        assertTrue(fakes[0].got.count { it.optString("method") == "ping" } > 3)
        val never = ProviderBridge(http, CoroutineScope(Dispatchers.IO)) { _, _ -> kotlinx.coroutines.awaitCancellation() }
        never.START = 200
        assertEquals("lost", (withTimeout(5_000) { runCatching { never.call("providers").first() } }.exceptionOrNull() as ProviderFailure).code)
    }

    @Test
    fun `the licenses of what the script holds come with it`() {
        assertTrue(NodePage.asset("webview.LICENSES.txt").readText().contains("@opencode/ai"))
        for (f in listOf("LICENSE.txt", "catalog.LICENSE.txt")) assertTrue(NodePage.asset(f).readText().contains("MIT License"))
    }
}
