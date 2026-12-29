package io.github.sigmasd.llamachat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How long an answer goes on by itself, and a model going in circles. */
class StepsTest {
    private fun call(result: String, args: String = "{}", images: List<String> = emptyList()) =
        ToolCall("1", "read_page", args).apply { this.result = result; this.images = images }

    @Test
    fun theSameCallWithTheSameResultGetsANoteTheThirdTime() {
        val r = Repeats()
        assertNull(r.note(call("a")))
        assertNull(r.note(call("a")))
        assertNull(r.note(call("b")))
        assertNull(r.note(call("a", """{"page":2}""")))
        assertTrue(r.note(call("a"))!!.startsWith("[You made this same call 3 times"))
    }

    @Test
    fun anotherPictureOrALongWhileBetweenIsNoCircle() {
        val shots = Repeats()
        for (i in 1..5) assertNull(shots.note(call("Shown", images = listOf("$i"))))
        val far = Repeats()
        for (i in 0 until 30) assertNull(far.note(call(if (i % 6 == 0) "same" else "$i")))
    }

    @Test
    fun stepsAreCountedSinceTheUsersLastMessage() {
        val m = listOf(
            Msg(Role.User, "a"), Msg(Role.Assistant), Msg(Role.Tool),
            Msg(Role.User, "b"), Msg(Role.Assistant), Msg(Role.Tool), Msg(Role.User, "[The screenshot]", auto = true), Msg(Role.Assistant), Msg(Role.Tool),
        )
        assertEquals(2, Steps.taken(m))
        assertEquals(0, Steps.taken(m + Msg(Role.User, "c")))
    }

    @Test
    fun aPausedChatOpensPaused() {
        val c = Conversation(Task.Chat).apply { messages += Msg(Role.User, "a") }
        assertFalse(History.json(c).has("paused"))
        c.paused = true
        assertTrue(History.from(JSONObject(History.json(c).toString()), "x").paused)
    }

    @Test
    fun aFileReadAgainIsStillKnownWithTheNoteAfterIt() {
        val read = ToolCall("1", "read_file", """{"path":"a.txt"}""").apply { state = ToolCall.State.Done }
        val h = listOf(Msg(Role.Assistant).apply { toolCalls += read }, Msg(Role.Tool, "text\n\n${Repeats.NOTE} 3 times lately…]", toolCallId = "1"))
        assertEquals("read", Rereads.seen(h, "a.txt", "text", "text") { it })
    }

    @Test
    fun aCallThatWasCutDoesntRun() {
        assertEquals(listOf(true, true, true, false, false, false), listOf("length", "content_filter", Steps.UNFINISHED, "stop", "tool_calls", null).map(Steps::cut))
        val half = ToolCall("a", "write_file", "{\"path\": \"x.txt\", \"content\": \"Dear")
        assertTrue(half.broken)
        assertEquals("{}", Tools.sent(half)) // a server refuses half a call
        assertEquals(listOf(false, false), listOf("", "{\"a\": 1}").map { ToolCall("b", "x", it).broken })
        val said = kotlinx.coroutines.runBlocking { Tools.run(half, local = true) }
        assertTrue(said, said.startsWith("Not run") && half.state == ToolCall.State.Failed)
    }

    @Test
    fun aCallAndItsResultStayTogether() {
        fun chat(result: Boolean) = Conversation(Task.Chat).apply {
            messages += Msg(Role.User, "a")
            messages += Msg(Role.Assistant).also { it.toolCalls += ToolCall("1", "write_file", "{\"half"); it.toolCalls += ToolCall("2", "remind", "{}") }
            if (result) messages += Msg(Role.Tool, Steps.CUT, toolCallId = "1")
            mend()
        }.messages
        chat(true).let { m -> assertEquals(listOf("1", "2"), m[1].toolCalls.map { it.id }); assertEquals(setOf("1", "2"), m.drop(2).map { it.toolCallId }.toSet()) }
        chat(false).let { m -> assertEquals(listOf("2"), m[1].toolCalls.map { it.id }); assertEquals(listOf("2"), m.drop(2).map { it.toolCallId }) }
    }

    @Test
    fun aTaskForLocalModelsStaysOne() {
        val s = Schedule("local-task", "x", 7, 0, local = true)
        Schedules.list += s
        try {
            fun only(args: String) = Tools.onlyLocal(org.json.JSONObject(args))
            assertTrue(only("{\"id\": \"local-task\", \"model\": \"opus\"}"))
            assertEquals(listOf(false, false, true), listOf("{\"id\": \"local-task\", \"local\": false}", "{}", "{\"local\": true}").map(::only))
        } finally {
            Schedules.list -= s
        }
    }
}
