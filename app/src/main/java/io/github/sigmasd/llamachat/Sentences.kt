package io.github.sigmasd.llamachat

/**
 * An answer's text as it's read aloud ([Aloud]), cut into sentences while it's still being written: [take] is given all
 * of it so far and gives the sentences that ended since, each cleaned of its Markdown ([clean]). A sentence counts as
 * ended once what follows its mark is known: "3." may go on as "3.14", and "e.g." isn't an end. Code and formulas on
 * lines of their own are left out.
 */
class Sentences {
    /** How much of the text was taken. */
    private var at = 0

    /** The sentences [text] has beyond those already taken; [done]: nothing more comes, so what's left is one too. */
    fun take(text: String, done: Boolean = false): List<String> {
        val t = text.trimStart()
        val out = mutableListOf<String>()
        while (at < t.length) {
            if (at == 0 || t[at - 1] == '\n') {
                val line = t.substring(at).trimStart(' ', '\t')
                // Too little of the line to tell whether it opens a block.
                if (!done && line.length < 3 && line.all { it in "`~$\\[" }) break
                val open = BLOCKS.keys.firstOrNull(line::startsWith)
                if (open != null) {
                    at = after(t, open) ?: if (done) t.length else break
                    continue
                }
            }
            val end = end(t, done) ?: break
            clean(t.substring(at, end))?.let(out::add)
            at = end
        }
        return out
    }

    /** Where the text goes on after the block that [open] opens at [at]; null: it isn't closed yet. */
    private fun after(t: String, open: String): Int? {
        val close = BLOCKS.getValue(open)
        val from = t.indexOf(open, at) + open.length
        // A formula may close on its own line; code closes with a line of its own.
        val i = if (open == "$$" || open == "\\[") t.indexOf(close, from).takeIf { it >= 0 }?.plus(close.length)
        else Regex("\\n[ \\t]*${Regex.escape(close)}[`~]*[ \\t]*(?=\\n|$)").find(t, from)?.range?.last?.plus(1)
        return i?.let { if (it < t.length && t[it] == '\n') it + 1 else it }
    }

    /** Where the sentence that starts at [at] ends; null: not yet. */
    private fun end(t: String, done: Boolean): Int? {
        var i = at
        while (i < t.length) {
            val c = t[i]
            if (c == '\n') return i + 1
            if (c in WIDE) return i + 1
            if (i - at >= LONG) pause(t, i)?.let { return it }
            if (c !in MARKS) {
                i++
                continue
            }
            var j = i + 1
            while (j < t.length && (t[j] in MARKS || t[j] in CLOSING)) j++
            if (j == t.length) return if (done) j else null
            if (t[j].isWhitespace()) {
                if (c != '.' || j > i + 1 && t[i + 1] in MARKS) return j
                val next = (j until t.length).firstOrNull { t[it] == '\n' || !t[it].isWhitespace() } ?: return if (done) t.length else null
                if (!(t[next].isLowerCase() || abbreviated(t, i))) return j
            }
            i = j
        }
        return if (done) t.length else null
    }

    /** The dot at [i] ends a number at the start of a line ("1. "), an initial or an abbreviation. */
    private fun abbreviated(t: String, i: Int): Boolean {
        var k = i
        while (k > at && (t[k - 1].isLetterOrDigit() || t[k - 1] == '.')) k--
        val word = t.substring(k, i)
        if (word.isNotEmpty() && word.all(Char::isDigit)) return t.substring(at, k).all { it.isWhitespace() || it in "#>*_" }
        return word.length == 1 && word[0].isUpperCase() && word != "I" || word.lowercase() in SHORT
    }

    /** A sentence that goes on too long is cut where it pauses, before [to]; null: it hasn't, and may go on up to [MOST]. */
    private fun pause(t: String, to: Int): Int? {
        val part = t.substring(at, to)
        val comma = part.indices.lastOrNull { it > LONG / 4 && part[it].isWhitespace() && part[it - 1] in ",;:،؛" }
        if (comma == null && part.length < MOST) return null
        return at + ((comma ?: part.lastIndexOf(' ').takeIf { it > 0 })?.plus(1) ?: part.length)
    }

    companion object {
        /** A longer sentence is cut at a comma: a voice model says nothing of it before it has made all of it (5 s for 300 characters). */
        private const val LONG = 200
        /** The most characters read in one go, comma or not. */
        private const val MOST = 300
        private const val MARKS = ".!?…؟"
        /** Marks that end a sentence with no space after them. */
        private const val WIDE = "。！？"
        private const val CLOSING = "\"'”’»)]*_"
        private val BLOCKS = mapOf("```" to "```", "~~~" to "~~~", "$$" to "$$", "\\[" to "\\]")
        private val SHORT = setOf("mr", "mrs", "ms", "dr", "prof", "st", "vs", "cf", "e.g", "i.e", "mme", "mlle", "ex", "fig", "approx")

        private val RULE = Regex("^\\s*\\|?[\\s:|*_-]*[-*_][\\s:|*_-]*$")
        private val START = Regex("^\\s*(?:>\\s?|#{1,6}\\s+|[-*+•]\\s+(?:\\[[ xX]]\\s+)?)")
        private val URL = Regex("(?:https?://|www\\.)[^\\s<>()\\[\\]]*[^\\s<>()\\[\\].,;:!?'\"»*_]")
        private val EMOJI = Regex("[\\x{1F000}-\\x{1FAFF}\\x{E0020}-\\x{E007F}\\u2600-\\u27BF\\u2B00-\\u2BFF\\uFE0F\\u200D\\u20E3]")

        /** [piece] as it's said: its Markdown gone, an address by its site's name; null when there's nothing to say. */
        fun clean(piece: String): String? {
            if (RULE.matches(piece)) return null
            var s = piece.trim()
            while (START.containsMatchIn(s)) s = START.replaceFirst(s, "")
            if (s.startsWith("|")) s = s.trim('|', ' ').split("|").joinToString(", ") { it.trim() }
            s = s.replace(Regex("!?\\[([^\\]]*)]\\([^)\\s]*(?:\\s+\"[^\"]*\")?\\)"), "$1")
                .replace(Regex("\\[\\^?\\d+]"), "")
                .replace(URL) { it.value.substringAfter("://").removePrefix("www.").split('/', '?', '#', ':').first() }
                .replace(Regex("</?[a-zA-Z][^<>]*>"), " ")
                .replace("`", "")
                .replace("~~", "")
                // (2*3 and my_file keep their sense: marks count only at a word's edge)
                .replace(Regex("(?<![\\w*])\\*{1,3}(?=\\S)|(?<=\\S)\\*{1,3}(?![\\w*])"), "")
                .replace(Regex("(?<!\\w)_{1,3}(?=\\S)|(?<=\\S)_{1,3}(?!\\w)"), "")
                .replace(Regex("(?<=\\w)_(?=\\w)"), " ")
                .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace(EMOJI, "")
                .replace(Regex("\\s*[→⇒➜]\\s*"), ", ")
                .replace(Regex("\\s+"), " ")
                .replace(Regex(" (?=[.,])"), "")
                .trim()
            return s.takeIf { it.any(Char::isLetterOrDigit) }
        }

        /** Small words that are common in one of these languages, and not in the others. */
        private val COMMON = mapOf(
            "en" to "the and is are was were of to that this it with for you your have not they from which what can will",
            "fr" to "le les des est et une du dans pour que qui pas sur avec vous je il elle nous sont ce cette au aux être",
            "es" to "el los las y es una del por con para está son pero como más muy su al lo hay",
            "de" to "der die das und ist nicht ein eine ich sie wir mit auf für den dem zu von auch sind",
            "it" to "il gli è di che per non una sono della nel più anche con questo questa ho",
            "pt" to "o os as é uma não do da em para com você são mais isso ao mas",
            "nl" to "de het een en van niet dat zijn voor met ook wij je maar op",
        ).mapValues { it.value.split(" ").toSet() }

        /** The language [text]'s small words tell, for a phone that can't detect it; null when they don't. */
        fun words(text: String): String? {
            val said = text.lowercase().split(Regex("[^\\p{L}]+"))
            val counts = COMMON.mapValues { (_, w) -> said.count(w::contains) }.entries.sortedByDescending { it.value }
            return counts[0].key.takeIf { counts[0].value > counts[1].value }
        }

        /** The language [text]'s letters tell by themselves, or null (Latin and Cyrillic ones are shared by many). */
        fun script(text: String): String? {
            val letters = text.filter(Char::isLetter)
            fun most(vararg of: Character.UnicodeBlock) = letters.count { Character.UnicodeBlock.of(it) in of } * 2 > letters.length
            return when {
                letters.isEmpty() -> null
                most(Character.UnicodeBlock.ARABIC, Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_A, Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_B) -> "ar"
                most(Character.UnicodeBlock.HEBREW) -> "he"
                most(Character.UnicodeBlock.GREEK) -> "el"
                most(Character.UnicodeBlock.DEVANAGARI) -> "hi"
                most(Character.UnicodeBlock.THAI) -> "th"
                most(Character.UnicodeBlock.HANGUL_SYLLABLES) -> "ko"
                letters.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.HIRAGANA || Character.UnicodeBlock.of(it) == Character.UnicodeBlock.KATAKANA } -> "ja"
                most(Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS) -> "zh"
                else -> null
            }
        }
    }
}
