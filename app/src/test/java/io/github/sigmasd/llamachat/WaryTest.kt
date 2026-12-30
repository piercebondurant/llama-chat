package io.github.sigmasd.llamachat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a chat read that others wrote (email, notifications), after which what reaches the web waits for a tap. */
class WaryTest {
    private fun read(name: String, state: ToolCall.State) =
        Conversation(Task.Chat).apply { messages += Msg(Role.Assistant).also { it.toolCalls += ToolCall("1", name, "{}").also { c -> c.state = state } } }

    @Test
    fun theUserSaysWhetherNotificationsCount() {
        val on = Settings()
        val off = on.copy(guardNotes = false)
        assertNull(Tools.wary(mail = false, notes = false, on))
        assertEquals("your notifications", Tools.wary(mail = false, notes = true, on))
        assertNull(Tools.wary(mail = false, notes = true, off))
        assertEquals("your email", Tools.wary(mail = true, notes = true, off)) // email always does
        assertEquals("your email and your notifications", Tools.wary(mail = true, notes = true, on))
    }

    @Test
    fun itIsOnUntilTurnedOff() {
        assertTrue(settingsFrom(JSONObject("{}")).guardNotes)
        assertFalse(settingsFrom(Settings(guardNotes = false).toJson()).guardNotes)
    }

    @Test
    fun aChatKnowsWhatItRead() {
        assertTrue(read(Tools.NOTES, ToolCall.State.Done).run { readNotes && !readMail })
        assertFalse(read(Tools.NOTES, ToolCall.State.Declined).readNotes)
        assertTrue(read("read_email", ToolCall.State.Done).run { readMail && !readNotes })
        // one that goes on from such a chat, kept in the history
        val c = Conversation(Task.Chat).apply { noted = true; messages += Msg(Role.User, "a") }
        assertTrue(History.from(JSONObject(History.json(c).toString()), "x").readNotes)
    }

    @Test
    fun aCardThatWaitsIsSaidAnAgentsToo() {
        fun step(state: ToolCall.State, agent: Conversation? = null) = Msg(Role.Assistant).also { it.toolCalls += ToolCall("1", "x", "{}").also { c -> c.state = state; c.agent = agent } }
        assertTrue(step(ToolCall.State.Confirm).asks)
        assertFalse(step(ToolCall.State.Running).asks)
        assertTrue(step(ToolCall.State.Running, Conversation(Task.Agent).apply { messages += step(ToolCall.State.Confirm) }).asks)
    }

    @Test
    fun aLostConnectionIsSaidInWords() {
        val s = Server("pc", "http://pc:8080/v1", "")
        val said = "The connection to pc:8080 was lost before the answer was done"
        listOf(java.io.EOFException(), java.net.SocketException("Connection reset"), java.io.IOException("unexpected end of stream on http://pc:8080/..."), java.io.IOException("stream was reset: CANCEL"))
            .forEach { assertEquals(said, Gateway.cut(s, it)?.message) }
        assertNull(Gateway.cut(s, GatewayError("model not found")))
        assertNull(Gateway.cut(s, java.io.IOException("Trust anchor for certification path not found")))
    }

    @Test
    fun aNotificationDecidesOnlyWhatItShowsWhole() {
        assertTrue(Tools.fitsNotification("Termux: ls -la ~/storage/downloads"))
        assertFalse("a long command's end would go unread", Tools.fitsNotification("Termux: echo " + "a".repeat(300) + "; rm -rf ~"))
        assertFalse(Tools.fitsNotification("Termux: a\nb\nc\nd\ne\nrm -rf ~"))
    }
}
