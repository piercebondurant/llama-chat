package io.github.sigmasd.llamachat

import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** A backup unpacked beside what's here, before the user says how to restore it ([Restore.unpack]). */
data class Staged(
    val info: BackupInfo,
    /** All of it could be read. False: the file is cut or damaged, and what came before that is unpacked. */
    val whole: Boolean,
    /** What was read of it. */
    val chats: Int,
    val artifacts: Int,
    val files: Int,
)

/**
 * The files' part of [Backup]'s restore, in plain folders (tested in RestoreTest). A backup is first unpacked whole
 * into a folder of its own ([unpack]): what's here is only touched once all of it was read and checked. Then it's put
 * in place by renames at the next start: [replace], which puts everything back if one fails, or [add]. Both can be
 * done again from where they were if Android ends the app in the middle.
 */
object Restore {
    private const val INDEX = "index.json"

    /**
     * Unpacks the backup [zip] into [into], checking every entry. A cut or damaged one gives what's before the damage
     * ([Staged.whole] false), without the artifact it stopped in. Throws when it isn't a backup. [alive] throws to stop.
     */
    fun unpack(zip: File, into: File, alive: () -> Unit = {}): Staged {
        if (zip.length() == 0L) throw IllegalStateException("the file is empty: copy it from the other device again")
        var info: BackupInfo? = null
        var entries = 0
        var last = ""
        var cut = false
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                alive()
                val e = try {
                    z.nextEntry
                } catch (_: EOFException) {
                    cut = true
                    null
                } catch (_: ZipException) {
                    cut = true
                    null
                } ?: break
                entries++
                if (e.isDirectory || e.name.split('/').any { it == ".." || it.isEmpty() }) continue
                last = e.name
                val to = File(into, e.name)
                val part = File(into, "part")
                into.mkdirs()
                if (!part.outputStream().use { read(z, it, alive) }) {
                    part.delete()
                    cut = true
                    break
                }
                to.parentFile?.mkdirs()
                if (!part.renameTo(to)) throw IOException("couldn't unpack ${e.name}")
                if (e.name == Backup.INFO) {
                    val j = JSONObject(to.readText())
                    if (j.optInt("format") > Backup.FORMAT) throw IllegalStateException("it's from a newer Llama Chat: update this one first")
                    info = BackupInfo.from(j)
                }
            }
        }
        val found = info ?: throw IllegalStateException(if (cut) "the file is damaged from its start" else "it isn't a Llama Chat backup")
        // A zip ends with the list of what's in it: one cut between two files reads fine up to there.
        val whole = !cut && entries == listed(zip)
        val artifacts = File(into, "artifacts")
        if (!whole && last.startsWith("artifacts/") && last != "artifacts/$INDEX") File(artifacts, last.split('/')[1]).deleteRecursively()
        val s = Staged(
            found, whole, chatFiles(File(into, "chats")).size, entries(File(artifacts, INDEX)).count { File(artifacts, it.optString("id")).isDirectory },
            File(into, "files").walkTopDown().count { it.isFile },
        )
        // What's said once it's restored: what there was of it.
        if (!whole) File(into, Backup.INFO).writeText(BackupInfo(found.created, found.version, s.artifacts, s.chats, 0, 0, 0).toJson().toString())
        return s
    }

    /** How many entries the list at [zip]'s end has; null when it has none (cut). */
    fun listed(zip: File): Int? = try {
        ZipFile(zip).use { it.size() }
    } catch (_: IOException) {
        null
    }

    /** Copies the entry [z] is at; false when it's cut or damaged. An error writing (a full phone) is thrown. */
    private fun read(z: InputStream, out: java.io.OutputStream, alive: () -> Unit): Boolean {
        val b = ByteArray(64 * 1024)
        while (true) {
            alive()
            val n = try {
                z.read(b)
            } catch (_: EOFException) {
                return false
            } catch (_: ZipException) {
                return false
            }
            if (n < 0) return true
            out.write(b, 0, n)
        }
    }

    /**
     * Puts each of [moves] (unpacked, to where it goes) in place of what's there, which is kept in [aside] meanwhile:
     * when one can't be, all are as they were, and it throws. Each one unpacked must exist: one gone was put in place
     * before the app was ended, and isn't done twice.
     */
    fun replace(moves: List<Pair<File, File>>, aside: File) {
        aside.mkdirs()
        fun kept(i: Int) = File(aside, "$i")
        try {
            moves.forEachIndexed { i, (from, to) ->
                if (!from.exists()) return@forEachIndexed
                if (to.exists()) {
                    if (kept(i).exists()) to.deleteRecursively() else move(to, kept(i))
                }
                to.parentFile?.mkdirs()
                move(from, to)
            }
        } catch (e: IOException) {
            moves.forEachIndexed { i, (from, to) ->
                if (!from.exists() || kept(i).exists()) to.deleteRecursively()
                if (kept(i).exists()) move(kept(i), to)
            }
            throw e
        }
    }

    private fun move(from: File, to: File) {
        if (!from.renameTo(to)) throw IOException("couldn't move ${to.name}")
    }

    /**
     * Adds what's unpacked in [from] to the app's [files]: what's here stays as it is. A chat or an artifact that's here
     * but in no list was left by a restore that failed: the backup's is taken. So is a file here that is only the start
     * of the backup's.
     */
    fun add(from: File, files: File) {
        val chats = File(files, "chats")
        val listed = ids(File(chats, INDEX))
        chatFiles(File(from, "chats")).filter { it.nameWithoutExtension !in listed }.forEach { put(it, File(chats, it.name)) }
        merge(File(chats, INDEX), entries(File(from, "chats/$INDEX")).filter { File(chats, it.optString("id") + ".json").isFile })
        relist(chats)

        val artifacts = File(files, "artifacts")
        val have = ids(File(artifacts, INDEX))
        val theirs = entries(File(from, "artifacts/$INDEX")).filter { it.optString("id").isNotEmpty() && it.optString("id") !in have }
        theirs.forEach {
            val folder = File(from, "artifacts/" + it.optString("id"))
            if (folder.isDirectory) put(folder, File(artifacts, folder.name))
        }
        merge(File(artifacts, INDEX), theirs.filter { File(artifacts, it.optString("id")).isDirectory })

        val root = File(from, "files")
        root.walkTopDown().filter { it.isFile }.toList().forEach {
            val to = File(files, "files/" + it.relativeTo(root).path)
            if (!to.exists() || startOf(to, it)) put(it, to)
        }

        val schedules = File(from, "schedules.json")
        if (schedules.isFile) {
            val to = File(files, "schedules.json")
            val here = runCatching { JSONObject(to.readText()) }.getOrNull() ?: JSONObject()
            val there = runCatching { JSONObject(schedules.readText()) }.getOrNull() ?: JSONObject()
            for (key in listOf("schedules", "reminders")) here.put(key, mergeById(here.optJSONArray(key) ?: JSONArray(), there.optJSONArray(key) ?: JSONArray()))
            write(to, here.toString())
        }
    }

    private fun put(from: File, to: File) {
        to.parentFile?.mkdirs()
        if (to.isDirectory) to.deleteRecursively()
        move(from, to)
    }

    /** Whether [file] is [whole]'s first part, and no more. */
    private fun startOf(file: File, whole: File): Boolean {
        if (!file.isFile || file.length() >= whole.length()) return false
        file.inputStream().buffered().use { a ->
            whole.inputStream().buffered().use { b ->
                while (true) {
                    val x = a.read()
                    if (x < 0) return true
                    if (x != b.read()) return false
                }
            }
        }
    }

    /**
     * Lists the chats in [dir] that its index doesn't have, at the end, the newest first: ones a failed restore put
     * there, or whose list wasn't in a cut backup. Returns how many.
     */
    fun relist(dir: File): Int {
        val listed = ids(File(dir, INDEX))
        val found = chatFiles(dir).filter { it.nameWithoutExtension !in listed }.mapNotNull { f ->
            // (one that was cut doesn't read)
            runCatching {
                val c = History.from(JSONObject(f.readText()), f.nameWithoutExtension)
                if (c.messages.none { it.role == Role.User }) null else ChatInfo(c.id, c.title, c.messages.maxOf { it.at }.takeIf { it > 0 } ?: f.lastModified())
            }.getOrNull()
        }.sortedByDescending { it.updated }
        val a = JSONArray(ChatOrder.indexJson(found))
        merge(File(dir, INDEX), (0 until a.length()).map(a::getJSONObject))
        return found.size
    }

    private fun chatFiles(dir: File) = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") && it.name != INDEX }.orEmpty()

    private fun entries(index: File): List<JSONObject> = runCatching { JSONArray(index.readText()) }.getOrNull()
        ?.let { a -> (0 until a.length()).mapNotNull(a::optJSONObject) }.orEmpty()

    private fun ids(index: File) = entries(index).map { it.optString("id") }.toSet()

    /** The list in [index] with those of [more] it doesn't have added after its own. */
    private fun merge(index: File, more: List<JSONObject>) {
        if (more.isEmpty()) return
        index.parentFile?.mkdirs()
        write(index, mergeById(JSONArray(entries(index)), JSONArray(more)).toString())
    }

    private fun write(file: File, text: String) {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        move(tmp, file)
    }
}
