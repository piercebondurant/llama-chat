package io.github.sigmasd.llamachat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A backup is checked whole before it touches anything, and a cut one gives what's before the cut. */
class RestoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var app: File
    private lateinit var into: File

    @Before
    fun folders() {
        app = tmp.newFolder("app")
        into = File(tmp.root, "in")
    }

    private fun File.put(path: String, text: String) = File(this, path).apply { parentFile!!.mkdirs(); writeText(text) }
    private val noise = java.util.Random(1).let { r -> (1..5000).joinToString("") { ('a' + r.nextInt(26)).toString() } }
    private fun chat(id: String, at: Long = 5) = JSONObject().put("id", id).put("task", "Chat").put("name", "Chat $id").put("named", true)
        .put("messages", JSONArray().put(JSONObject().put("role", "User").put("content", "hi $id $noise").put("at", at))).toString()
    private fun index(vararg ids: String) = JSONArray(ids.map { JSONObject().put("id", it).put("title", "Listed $it") }).toString()
    private fun listed(what: String = "chats") = JSONArray(File(app, "$what/index.json").readText()).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }
    private val info = BackupInfo(5, "0.4.24", 2, 3, 0, 0, 0).toJson().toString()

    private fun zip(vararg entries: Pair<String, String>) = File(tmp.root, "b.zip").apply {
        ZipOutputStream(outputStream()).use { z -> entries.forEach { (n, t) -> z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } }
    }

    private fun backup() = zip(
        Backup.INFO to info, "settings.json" to "{}", "chats/index.json" to index("a", "b", "c"), "chats/a.json" to chat("a"), "chats/b.json" to chat("b"), "chats/c.json" to chat("c"),
        "artifacts/index.json" to index("x", "y"), "artifacts/x/1/index.html" to noise, "artifacts/y/1/index.html" to noise, "artifacts/y/1/z.js" to noise, "files/n.md" to noise,
    )

    private fun File.cut(at: Int) = apply { writeBytes(readBytes().copyOf(at)) }

    /** Where an entry's name first is in the zip: its own header. */
    private fun File.at(name: String) = readBytes().toString(Charsets.ISO_8859_1).indexOf(name) - 30

    @Test
    fun aWholeBackupIsReadWhole() {
        assertEquals(Staged(BackupInfo.from(JSONObject(info)), true, 3, 2, 1), Restore.unpack(backup(), into))
        assertEquals(noise, File(into, "files/n.md").readText())
    }

    @Test
    fun aCutOneGivesWhatsBeforeTheCut() {
        val z = backup()
        val s = Restore.unpack(z.cut(z.at("chats/c.json") + 500), into)
        assertEquals(listOf(false, 2, 0, 0), listOf(s.whole, s.chats, s.artifacts, s.files))
        assertFalse(File(into, "chats/c.json").exists())
        assertEquals("2 chats", BackupInfo.from(JSONObject(File(into, Backup.INFO).readText())).text())
        assertFalse(File(into, "part").exists())
    }

    @Test
    fun oneCutBetweenTwoFilesOrInItsListIsntWhole() {
        val z = backup()
        assertFalse(Restore.unpack(z.cut(z.at("chats/b.json")), into).whole)
        into.deleteRecursively()
        val y = backup()
        val s = Restore.unpack(y.cut(y.length().toInt() - 30), into)
        assertEquals(listOf(false, 3, 2, 1), listOf(s.whole, s.chats, s.artifacts, s.files))
    }

    @Test
    fun anArtifactCutInTheMiddleIsLeftOut() {
        val z = backup()
        assertEquals(1, Restore.unpack(z.cut(z.at("artifacts/y/1/z.js") + 200), into).artifacts)
        assertFalse(File(into, "artifacts/y").exists())
    }

    @Test
    fun aDamagedByteIsFound() {
        val z = backup()
        z.writeBytes(z.readBytes().also { it[z.at("chats/b.json") + 900] = (it[z.at("chats/b.json") + 900] + 1).toByte() })
        assertFalse(Restore.unpack(z, into).whole)
    }

    @Test
    fun whatIsntABackupIsSaid() {
        assertTrue(assertThrows(IllegalStateException::class.java) { Restore.unpack(zip("a.txt" to "x"), into) }.message!!.contains("isn't a Llama Chat backup"))
        assertTrue(assertThrows(IllegalStateException::class.java) { Restore.unpack(zip().apply { writeBytes(ByteArray(0)) }, into) }.message!!.contains("empty"))
        assertThrows(IllegalStateException::class.java) { Restore.unpack(zip(Backup.INFO to JSONObject(info).put("format", 99).toString()), into) }
    }

    @Test
    fun replaceSwapsAll() {
        app.put("chats/old.json", "old"); app.put("files/f", "old"); into.put("chats/a.json", "new"); File(into, "files").mkdirs(); into.put("web/w", "new")
        val moves = listOf("chats", "files", "web").map { File(into, it) to File(app, it) }
        Restore.replace(moves, File(tmp.root, "aside"))
        assertEquals(listOf("a.json"), File(app, "chats").list()!!.toList())
        assertEquals(emptyList<String>(), File(app, "files").list()!!.toList())
        // Done again (the app was ended right after): nothing more happens.
        Restore.replace(moves, File(tmp.root, "aside"))
        assertEquals("new", File(app, "chats/a.json").readText())
        assertEquals("new", File(app, "web/w").readText())
    }

    @Test
    fun replaceThatFailsPutsEverythingBack() {
        app.put("chats/old.json", "old"); app.put("files/f", "old"); into.put("chats/a.json", "new"); into.put("web/w", "new"); into.put("files/g", "new")
        // (a file where the last one's folder should go)
        app.put("wall", "x")
        val moves = listOf(File(into, "chats") to File(app, "chats"), File(into, "web") to File(app, "web"), File(into, "files") to File(app, "wall/files"))
        assertThrows(IOException::class.java) { Restore.replace(moves, File(tmp.root, "aside")) }
        assertEquals("old", File(app, "chats/old.json").readText())
        assertFalse(File(app, "chats/a.json").exists())
        assertFalse(File(app, "web").exists())
        assertEquals("old", File(app, "files/f").readText())
    }

    @Test
    fun replaceGoesOnWhereItWasEnded() {
        app.put("chats/old.json", "old"); into.put("chats/a.json", "new")
        val aside = File(tmp.root, "aside").apply { mkdirs() }
        // Ended between the two moves: what was here is aside, the new one not yet in place.
        File(app, "chats").renameTo(File(aside, "0"))
        Restore.replace(listOf(File(into, "chats") to File(app, "chats")), aside)
        assertEquals("new", File(app, "chats/a.json").readText())
    }

    @Test
    fun addKeepsWhatsHereAndMendsWhatAFailedRestoreLeft() {
        app.put("chats/index.json", index("a")); app.put("chats/a.json", "mine")
        app.put("chats/b.json", chat("b").take(300)) // cut by a restore that failed, in no list
        app.put("artifacts/index.json", index("x")); app.put("artifacts/x/1/index.html", "mine"); app.put("artifacts/y/1/index.html", noise.take(9))
        app.put("files/n.md", noise.take(700)); app.put("files/own.md", "own")
        Restore.unpack(backup(), into)
        Restore.add(into, app)
        assertEquals(listOf("a", "b", "c"), listed())
        assertEquals("mine", File(app, "chats/a.json").readText())
        assertEquals(chat("b"), File(app, "chats/b.json").readText())
        assertEquals(listOf("x", "y"), listed("artifacts"))
        assertEquals("mine", File(app, "artifacts/x/1/index.html").readText())
        assertEquals(noise, File(app, "artifacts/y/1/index.html").readText())
        assertEquals(noise, File(app, "files/n.md").readText())
        assertEquals("own", File(app, "files/own.md").readText())
    }

    @Test
    fun addLeavesAFileThatIsntItsStart() {
        app.put("files/n.md", "changed here")
        Restore.unpack(backup(), into)
        Restore.add(into, app)
        assertEquals("changed here", File(app, "files/n.md").readText())
    }

    @Test
    fun chatsWithoutTheirListAreListed() {
        into.put("chats/b.json", chat("b", 10)); into.put("chats/c.json", chat("c", 20)); into.put("chats/d.json", chat("d").take(400))
        Restore.add(into, app)
        assertEquals(listOf("c", "b"), listed())
        assertEquals("Chat c", JSONArray(File(app, "chats/index.json").readText()).getJSONObject(0).getString("title"))
        assertEquals(0, Restore.relist(File(app, "chats")))
    }
}
