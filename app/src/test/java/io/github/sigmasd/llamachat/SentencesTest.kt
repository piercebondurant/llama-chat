package io.github.sigmasd.llamachat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SentencesTest {
    /** [text] as it's read when it comes in pieces of [size] characters; the same whatever the size. */
    private fun read(text: String, size: Int): List<String> {
        val s = Sentences()
        val out = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            i = minOf(i + size, text.length)
            out += s.take(text.substring(0, i))
        }
        // (the answer's own text loses the blank lines around it at its end)
        return out + s.take(text.trim(), done = true)
    }

    private fun says(text: String, vararg sentences: String) {
        for (size in listOf(1, 2, 3, 7, 50, 10_000)) assertEquals("in pieces of $size", sentences.toList(), read(text, size))
    }

    @Test
    fun `cuts at the end of sentences`() {
        says("Hello there. This is fine! Is it? Yes", "Hello there.", "This is fine!", "Is it?", "Yes")
        says("\n\nFirst one. Second without end", "First one.", "Second without end")
        says("He said “stop.” Then he left… Why?! No idea.", "He said “stop.”", "Then he left…", "Why?!", "No idea.")
        says("هل أنت بخير؟ نعم، شكرا. مع السلامة", "هل أنت بخير؟", "نعم، شكرا.", "مع السلامة")
        says("你好。今天很好！", "你好。", "今天很好！")
    }

    @Test
    fun `a dot inside a number, an address or an abbreviation isn't an end`() {
        says("Pi is 3.14 and it costs 12.50 today.", "Pi is 3.14 and it costs 12.50 today.")
        says("Use a tool, e.g. a hammer, for it. Dr. Smith agrees.", "Use a tool, e.g. a hammer, for it.", "Dr. Smith agrees.")
        says("J. R. Tolkien wrote it. So did I. Really.", "J. R. Tolkien wrote it.", "So did I.", "Really.")
        says("It was 2024. Then came 2025.", "It was 2024.", "Then came 2025.")
        says("See https://www.example.com/docs/page.html?a=1.2 for more. Done.", "See example.com for more.", "Done.")
    }

    @Test
    fun `code and formulas are left out, and what follows is read`() {
        says("Try this:\n```sh\nls\npwd\n```\nThat lists files. Then stop.", "Try this:", "That lists files.", "Then stop.")
        says("Try this:\n\n```python\ndef f():\n    x = 1. \n\n    return x\n```\n\nThat returns one. All good.", "Try this:", "That returns one.", "All good.")
        says("1. Run:\n   ```\n   make it. Now\n   ```\n2. Wait.", "1. Run:", "2. Wait.")
        says("So:\n$$\na = b. C\n$$\nDone.", "So:", "Done.")
        says("Never closed:\n```\nx = 1", "Never closed:")
        says("Use `ls -la` here.", "Use ls -la here.")
    }

    @Test
    fun `the Markdown isn't said`() {
        says("# Title\n\n- **One**: a *nice* thing\n- [x] [Two](https://a.b/c) ok\n\n---\n\n> Quote", "Title", "One: a nice thing", "Two ok", "Quote")
        says("**First. Second.** Third.", "First.", "Second.", "Third.")
        says("| Name | Size |\n|---|---:|\n| Kokoro | 270 MB |", "Name, Size", "Kokoro, 270 MB")
        says("Set my_var to 2*3 in _this_ file. Great 😀 work 🚀✅.", "Set my var to 2*3 in this file.", "Great work.")
        says("A → B, as said [1].", "A, B, as said.")
        assertNull(Sentences.clean("🎉"))
        // nothing is put in another language's words
        says("Le taux est de 5 % & c'est tout.", "Le taux est de 5 % & c'est tout.")
    }

    @Test
    fun `a sentence that never ends is cut where it pauses`() {
        val long = (1..200).joinToString(", ") { "part number $it" }
        val said = read(long, 5)
        assertTrue(said.all { it.length <= 300 } && said.size > 5)
        assertTrue(said.dropLast(1).all { it.endsWith(",") })
        assertEquals(long, said.joinToString(" "))
        assertTrue("cut early where there are commas", said.all { it.length <= 200 })
        // no comma: whole up to 300
        val plain = "word ".repeat(50).trim() + "."
        assertEquals(listOf(plain), read(plain, 7))
        assertEquals(1000, read("x".repeat(1000), 9).sumOf { it.length })
    }

    @Test
    fun `small words that tell their language`() {
        assertEquals("fr", Sentences.words("Bonjour, je pense que le train arrive demain matin."))
        assertEquals("en", Sentences.words("The train is late, and I think it will arrive tomorrow."))
        assertEquals("es", Sentences.words("El tren llega mañana por la mañana."))
        assertEquals("de", Sentences.words("Der Zug ist nicht pünktlich."))
        assertNull(Sentences.words("Kokoro 82M"))
    }

    @Test
    fun `letters that tell their language`() {
        assertEquals("ar", Sentences.script("مرحبا بك في Llama"))
        assertEquals("ja", Sentences.script("今日はいい天気"))
        assertEquals("zh", Sentences.script("今天天气很好"))
        assertNull(Sentences.script("Bonjour"))
        assertNull(Sentences.script("12 %"))
    }
}
