package io.github.sigmasd.llamachat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Work left beside a chat: how it's kept, what the model reads, and when it stops going on by itself. */
class BackgroundTest {
    private fun back(w: Work) = Work.from(JSONObject(w.toJson().toString()))!!

    @Test
    fun aJobIsKeptAsItWas() {
        val w = back(Work(3, "c", Work.Kind.Termux, "nmap -sT x", 5L, 60, "key", local = true))
        assertTrue(w.running && w.local && w.on == null)
        assertEquals(listOf(3, "c", "nmap -sT x", 5L, 60, "key"), listOf(w.id, w.chat, w.what, w.at, w.seconds, w.key))
        val a = back(Work(4, "c", Work.Kind.Agent, "find", 5L, on = ModelRef("http://pc/v1", "m"), reportsToCloud = true).apply { result = "done"; took = 9; mailed = true; noted = true })
        assertEquals(ModelRef("http://pc/v1", "m"), a.on)
        assertTrue(!a.running && a.mailed && a.noted && a.reportsToCloud && a.took == 9L)
        assertNull(Work.from(JSONObject("{}")))
    }

    @Test
    fun theModelIsToldItsOutputIsntTheUser() {
        val r = Work(3, "c", Work.Kind.Termux, "make\nmore", 0).apply { result = "ok"; took = 125_000 }.report()
        assertTrue(r.startsWith("[Background job 3 ended after 2 min: the command “make”.") && "not a message from the user" in r && r.endsWith("]\nok"))
        assertEquals("1 h 5 min", Work.span(3_900_000))
    }

    @Test
    fun itsReportsAreShownButCountAsNoWordFromTheUser() {
        fun wake() = Msg(Role.User, "r", shown = "Background work is done: x", auto = true)
        val m = listOf(Msg(Role.User, "a"), Msg(Role.Assistant), wake(), Msg(Role.Assistant), Msg(Role.User, "shot", auto = true), wake())
        assertEquals(2, Steps.wakes(m))
        assertEquals(0, Steps.wakes(m + Msg(Role.User, "b")))
        val c = Conversation(Task.Chat).apply { messages += m }
        val kept = History.from(JSONObject(History.json(c).toString()), "x").messages
        assertEquals(2, Steps.wakes(kept))
    }

    @Test
    fun onlyAChatInTheHistoryCanLeaveWorkBeside() {
        fun params(c: Conversation, tool: String) = Tools.definitions(agent = c.task != Task.Agent, newChat = c.persist, local = true).let { l ->
            (0 until l.length()).map { l.getJSONObject(it).getJSONObject("function") }.single { it.getString("name") == tool }.getJSONObject("parameters").getJSONObject("properties")
        }
        val chat = Conversation(Task.Chat).apply { persist = true }
        val agent = Conversation(Task.Agent)
        fun page(c: Conversation) = params(c, "open_page").getJSONObject("test").getString("description")
        assertTrue(params(chat, "agent").has("background") && "job number" in page(chat))
        assertFalse(params(Conversation(Task.Share), "agent").has("background"))
        assertFalse("job number" in page(agent))
        assertTrue(params(agent, "browser_screenshot").has("seconds"))
        assertFalse("wait" in Tools.definitions(agent = true, newChat = true, local = true).toString().substringBefore("\"parameters\""))
    }

    @Test
    fun testsOfItsPagesMayWakeItMoreOften() {
        fun wake(test: Boolean) = Msg(Role.User, "r", shown = (if (test) Steps.TEST else "Background work is done: ") + "x", auto = true)
        val start = listOf(Msg(Role.User, "a"))
        assertFalse(Steps.enough(start + List(29) { wake(true) } + List(9) { wake(false) }))
        assertTrue(Steps.enough(start + List(30) { wake(true) }))
        assertTrue(Steps.enough(start + List(10) { wake(false) }))
        assertFalse(Steps.enough(start + List(30) { wake(true) } + Msg(Role.User, "go on")))
    }

    @Test
    fun theModelReadsWhatATestCameTo() {
        val ok = PageTests.report("t/run.html", "3 of 3", false, 4, "", emptyList(), emptyList())
        assertEquals("The test t/run.html ended after 4 s with:\n3 of 3", ok)
        val late = PageTests.report("t/run.html", null, false, 60, "running", listOf("x is not defined"), emptyList())
        assertTrue("didn't call llamachat.done(result) in 60 s" in late && "running" in late && late.endsWith("Errors on its pages:\n- x is not defined"))
        assertTrue("crashed" in PageTests.report("t/run.html", null, true, 2, "", emptyList(), emptyList()))
        val w = back(Work(5, "c", Work.Kind.Page, "t/run.html", 0).apply { result = ok; took = 4000 })
        assertTrue("the test “t/run.html”" in w.report())
    }
}
