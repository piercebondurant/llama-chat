package io.github.sigmasd.llamachat

/** How long an answer goes on by itself: a step is one turn of the model, with the tools it calls in it. */
object Steps {
    /** In a chat: it pauses there, tools kept, until the user lets it go on ([Conversation.goOn]). */
    const val PAUSE = 100

    /** With nobody to ask (agents, scheduled runs): the last one has no tools, so it ends in an answer. */
    const val ALONE = 50

    /** Background work that ends lets the model go on by itself: this many times in a row, until the user says something. */
    const val WAKES = 10

    /** The same for tests of its own pages: building an app takes many. */
    const val TESTS = 30

    /** How a test's result is headed in the chat: what tells it from other background work. */
    const val TEST = "Page test is done: "

    /** The times background work made the model go on since the user's last message. */
    fun wakes(messages: List<Msg>): Int = woken(messages).count { !it.startsWith(TEST) }

    private fun woken(messages: List<Msg>) = messages.takeLastWhile { it.role != Role.User || it.auto }.filter { it.auto && !it.compact }.mapNotNull { it.shown }

    /** It went on by itself often enough: the user is asked. */
    fun enough(messages: List<Msg>) = wakes(messages) >= WAKES || woken(messages).size - wakes(messages) >= TESTS

    const val LAST = "[The steps for this answer are used up, so it has no more tools: answer now with what you have, and say what is left undone.]"

    /** What a call made without tools gets. */
    const val NOT_RUN = "Not run: this answer has no more tools."

    /** The steps taken since the user's last message. */
    fun taken(messages: List<Msg>): Int = messages.takeLastWhile { it.role != Role.User || it.auto }.count { it.role == Role.Assistant }
}

/** The latest calls of an answer, to tell a model that goes in circles: same call, same result, again and again. */
class Repeats {
    private val seen = ArrayDeque<List<Any>>()

    /** What to add to the result of [call], once it's the [TIMES]th time among the last [WINDOW] calls; null before. */
    fun note(call: ToolCall): String? {
        val key = listOf(call.name, call.arguments.trim(), call.result, call.images.toList())
        seen += key
        if (seen.size > WINDOW) seen.removeFirst()
        val times = seen.count { it == key }
        if (times < TIMES) return null
        return "$NOTE $times times lately and got the same result each time. Don't make it again: try something else, or answer with what you have.]"
    }

    companion object {
        const val NOTE = "[You made this same call"
        const val TIMES = 3
        const val WINDOW = 10
    }
}
