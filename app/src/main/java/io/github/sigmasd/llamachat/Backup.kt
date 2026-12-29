package io.github.sigmasd.llamachat

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What a backup holds, from its [Backup.INFO]. */
data class BackupInfo(
    val created: Long,
    val version: String,
    val artifacts: Int,
    val chats: Int,
    val skills: Int,
    val reminders: Int,
    val tasks: Int,
) {
    fun text() = listOfNotNull(
        count(artifacts, "artifact"), count(chats, "chat"), count(skills, "skill"), count(reminders, "reminder"), count(tasks, "scheduled task"),
    ).joinToString(", ").ifEmpty { "nothing yet" }

    private fun count(n: Int, what: String) = if (n == 0) null else "$n $what" + if (n == 1) "" else "s"

    fun toJson(): JSONObject = JSONObject().put("format", Backup.FORMAT).put("created", created).put("version", version)
        .put("artifacts", artifacts).put("chats", chats).put("skills", skills).put("reminders", reminders).put("tasks", tasks)

    companion object {
        fun from(j: JSONObject) = BackupInfo(
            j.optLong("created"), j.optString("version"), j.optInt("artifacts"), j.optInt("chats"), j.optInt("skills"),
            j.optInt("reminders"), j.optInt("tasks"),
        )
    }
}

/**
 * Everything the user made, in one .zip: chats, artifacts (with what their pages kept in their own storage),
 * the files and skills, reminders and scheduled tasks, and the settings without their secrets (server keys,
 * the email password). It's written in the app's own storage and checked, then copied to where the user wants it
 * ([deliver]). Restoring unpacks and checks the file beside what's here ([stage]), then restarts the app, which puts
 * it in place before anything is loaded ([applyPending]), so nothing open in memory writes over it.
 */
object Backup {
    const val FORMAT = 1

    /** The backup's own description, at the zip's top. */
    const val INFO = "llama-chat-backup.json"
    private const val SETTINGS = "settings.json"

    /** The folders and files kept, as they are under the app's files folder. */
    private val DIRS = listOf("chats", "artifacts", "files")
    private const val SCHEDULES = "schedules.json"

    /** Each artifact's localStorage and IndexedDB: WebView's own folders (only Replace puts them back). */
    private val WEB = listOf("Local Storage", "IndexedDB")
    private const val WEB_IN_ZIP = "webview"

    private fun web(context: Context) = File(context.dataDir, "app_webview/Default")

    /** What's here now, for the backup's description. */
    fun info(context: Context) = BackupInfo(
        System.currentTimeMillis(), BuildConfig.VERSION_NAME, Artifacts.list.size, History.chats.size,
        runCatching { Skills.list().size }.getOrDefault(0), Schedules.reminders.size, Schedules.list.count { !it.isPage },
    )

    /** Writes the backup to [out]. Returns what it holds and how many bytes. */
    fun write(context: Context, out: OutputStream): Pair<BackupInfo, Long> {
        val info = info(context)
        var bytes = 0L
        ZipOutputStream(out.buffered()).use { zip ->
            fun put(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
                bytes += data.size
            }
            fun putFile(name: String, f: File) {
                val from = try {
                    f.inputStream()
                } catch (e: java.io.FileNotFoundException) {
                    if (f.exists()) throw e else return // deleted meanwhile
                }
                from.use {
                    zip.putNextEntry(ZipEntry(name).apply { time = f.lastModified() })
                    bytes += it.copyTo(zip)
                    zip.closeEntry()
                }
            }
            put(INFO, info.toJson().toString(2).toByteArray())
            put(SETTINGS, withoutSecrets(Prefs.current.toJson()).toString(2).toByteArray())
            File(context.filesDir, SCHEDULES).takeIf { it.isFile }?.let { putFile(SCHEDULES, it) }
            for (d in DIRS) {
                val dir = File(context.filesDir, d)
                // Its list first: should the file get cut on its way, what's before the cut can still be named.
                val index = File(dir, "index.json").takeIf { it.isFile && d != "files" }
                index?.let { putFile("$d/index.json", it) }
                dir.walkTopDown().filter { it.isFile && it != index && !it.name.endsWith(".tmp") }.forEach { putFile("$d/" + it.relativeTo(dir).invariantSeparatorsPath, it) }
            }
            for (d in WEB) {
                val dir = File(web(context), d)
                // LOCK is WebView's own while it runs: a new one is made when it starts.
                dir.walkTopDown().filter { it.isFile && it.name != "LOCK" }.forEach {
                    runCatching { putFile("$WEB_IN_ZIP/$d/" + it.relativeTo(dir).invariantSeparatorsPath, it) }
                }
            }
        }
        return info to bytes
    }

    private val writing = Any()

    /**
     * Makes a backup in the document at [to] (just created), or leaves none: it's whole and checked in the app's own
     * storage before a byte goes there. Android may end the app during the copy: [cleanUp] then deletes it.
     */
    fun deliver(context: Context, to: Uri): Pair<BackupInfo, Long> = synchronized(writing) {
        val zip = File(context.cacheDir, "backup.zip")
        val cr = context.contentResolver
        try {
            val made = zip.outputStream().use { write(context, it) }
            if (Restore.listed(zip) == null) throw IllegalStateException("it couldn't be read back: is the phone full?")
            prefs(context).edit().putString("writing", to.toString()).commit()
            cr.openOutputStream(to)?.use { out -> zip.inputStream().use { it.copyTo(out) } } ?: throw IllegalStateException("the file can't be written")
            // Some places (a cloud's folder) don't give it back at once: only one that reads differently is bad.
            val back = runCatching { cr.openInputStream(to)?.use(::sum) }.getOrNull()
            if (back != null && back != zip.inputStream().use(::sum)) throw IllegalStateException("only part of it was written: is there room left?")
            made
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(cr, to) }
            throw e
        } finally {
            prefs(context).edit().remove("writing").commit()
            zip.delete()
        }
    }

    private fun sum(input: InputStream): Pair<Long, Long> {
        val crc = java.util.zip.CRC32()
        val b = ByteArray(64 * 1024)
        var size = 0L
        while (true) {
            val n = input.read(b)
            if (n < 0) return size to crc.value
            crc.update(b, 0, n)
            size += n
        }
    }

    /** At start: a backup the app was ended in the middle of copying looks like a good one, so it's deleted, and said. */
    fun cleanUp(context: Context) {
        val cut = prefs(context).getString("writing", null)?.let(Uri::parse) ?: return
        prefs(context).edit().remove("writing").putString("error", "Llama Chat was closed before it was done").apply()
        CoroutineScope(Dispatchers.IO).launch {
            val gone = runCatching { DocumentsContract.deleteDocument(context.contentResolver, cut) }.getOrDefault(false)
            launch(Dispatchers.Main) {
                Toast.makeText(context, "The last backup wasn't finished" + if (gone) ", so it was deleted. Back up again in Settings." else ": don't use its file. Back up again in Settings.", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Where a backup waits to be put in place: unpacked in "in", and how in "mode", once the user chose. */
    private fun pending(context: Context) = File(context.filesDir, "restore")

    /**
     * Copies the backup at [uri] here, unpacks it and checks all of it, touching nothing else ([Restore.unpack]).
     * [progress] is told the bytes copied. Throws when it isn't a backup, or can't be read.
     */
    suspend fun stage(context: Context, uri: Uri, progress: (Long) -> Unit): Staged = withContext(Dispatchers.IO) {
        val dir = pending(context).apply { deleteRecursively(); mkdirs() }
        val alive = { ensureActive() }
        try {
            val zip = File(dir, "backup.zip")
            context.contentResolver.openInputStream(uri)?.use { i ->
                zip.outputStream().use { o ->
                    val b = ByteArray(256 * 1024)
                    var copied = 0L
                    while (true) {
                        alive()
                        val n = i.read(b)
                        if (n < 0) break
                        o.write(b, 0, n)
                        copied += n
                        progress(copied)
                    }
                }
            } ?: throw IllegalStateException("couldn't read the file")
            Restore.unpack(zip, File(dir, "in"), alive).also { zip.delete() }
        } catch (e: Throwable) {
            dir.deleteRecursively()
            throw e
        }
    }

    /** The user said no to the backup [stage] unpacked. */
    fun drop(context: Context) {
        val dir = pending(context)
        CoroutineScope(Dispatchers.IO).launch { dir.deleteRecursively() }
    }

    /**
     * Restarts the app, which puts the backup [stage] unpacked in place. [replace]: this phone ends up like the backup;
     * else what's here stays and what's only in the backup is added.
     */
    fun restore(context: Context, replace: Boolean) {
        File(pending(context), "mode").writeText(if (replace) "replace" else "add")
        val start = context.packageManager.getLaunchIntentForPackage(context.packageName)!!.component!!
        context.startActivity(Intent.makeRestartActivityTask(start))
        Runtime.getRuntime().exit(0)
    }

    /** At start, before anything is loaded (after [Prefs]): puts a backup the user chose to restore in place. Returns what it held. */
    fun applyPending(context: Context): BackupInfo? {
        val dir = pending(context)
        if (!dir.exists()) return null
        val from = File(dir, "in")
        val mode = runCatching { File(dir, "mode").readText() }.getOrNull()
        val info = runCatching { BackupInfo.from(JSONObject(File(from, INFO).readText())) }.getOrNull()
        if (mode == null || info == null) {
            dir.deleteRecursively() // one the user hadn't chosen yet when the app was closed
            return null
        }
        val replace = mode == "replace"
        return try {
            if (replace) {
                val moves = DIRS.map { File(from, it) to File(context.filesDir, it) } +
                    (File(from, SCHEDULES) to File(context.filesDir, SCHEDULES)) +
                    WEB.map { File(from, "$WEB_IN_ZIP/$it") to File(web(context), it) }
                // What the backup hasn't is emptied here too; said once, as one gone is one already in place.
                val ready = File(dir, "ready")
                if (!ready.exists()) {
                    moves.forEach { (f) -> if (f.name == SCHEDULES) { if (!f.exists()) f.writeText("{}") } else f.mkdirs() }
                    ready.createNewFile()
                }
                Restore.replace(moves, File(dir, "aside"))
            } else {
                Restore.add(from, context.filesDir)
            }
            runCatching { JSONObject(File(from, SETTINGS).readText()) }.getOrNull()?.let { runCatching { Prefs.restore(it, replace) } }
            dir.deleteRecursively()
            info
        } catch (e: Exception) {
            // (what was here and couldn't be put back is still in there: tried again at the next start)
            if (File(dir, "aside").list().isNullOrEmpty()) dir.deleteRecursively()
            val what = if (replace) "Couldn't restore the backup, so everything is as it was" else "Couldn't restore all of the backup"
            Toast.makeText(context, "$what: ${e.message}", Toast.LENGTH_LONG).show()
            null
        }
    }

    /** Once: the chats a restore that failed in an earlier version left here without listing them are listed. */
    fun relist(context: Context) {
        if (prefs(context).getBoolean("relisted", false)) return
        runCatching { Restore.relist(File(context.filesDir, "chats")) }
        prefs(context).edit().putBoolean("relisted", true).apply()
    }

    /**
     * Settings to keep in a backup or in the clear: the same, with the server keys and the email password empty.
     * What a provider was given stays by name, so that it's known to miss a key ([Providers.unkeyed]).
     */
    fun withoutSecrets(j: JSONObject): JSONObject {
        val out = JSONObject(j.toString())
        out.optJSONArray("servers")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.put("apiKey", "")?.optJSONObject("settings")?.let { given -> given.keys().asSequence().toList().forEach { given.put(it, "") } } }
        out.put("mailPassword", "")
        return out
    }

    /** The folder daily backups go to, if the user chose one, and when the last was made. */
    private fun prefs(context: Context) = context.getSharedPreferences("backup", Context.MODE_PRIVATE)

    fun folder(context: Context): Uri? = prefs(context).getString("folder", null)?.let(Uri::parse)
    fun last(context: Context): Long = prefs(context).getLong("last", 0)
    fun lastError(context: Context): String? = prefs(context).getString("error", null)

    private const val JOB = 1_811_000_001
    private const val KEEP = 7
    private const val DAY = 24 * 3600_000L

    /** The user said "Not now" to the card asking for a backup folder: it doesn't come back. */
    fun declined(context: Context) = prefs(context).getBoolean("declined", false)
    fun decline(context: Context) = prefs(context).edit().putBoolean("declined", true).apply()

    /**
     * Time to ask for a backup folder: there's something to lose (a few chats, or an artifact), no folder yet,
     * and the user didn't say no.
     */
    fun shouldAsk(context: Context, chats: Int, artifacts: Int) =
        folder(context) == null && !declined(context) && (chats >= 3 || artifacts > 0)

    /** Backs up into [folder] about once a day (null: no more). */
    fun setDaily(context: Context, folder: Uri?) {
        val js = context.getSystemService(JobScheduler::class.java)
        val old = folder(context)
        if (old != null && old != folder) {
            runCatching { context.contentResolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        }
        prefs(context).edit().putString("folder", folder?.toString()).remove("error").apply()
        if (folder == null) return js.cancel(JOB)
        context.contentResolver.takePersistableUriPermission(folder, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        js.schedule(
            JobInfo.Builder(JOB, ComponentName(context, DailyBackup::class.java))
                .setPeriodic(DAY, 6 * 3600_000L)
                .setRequiresBatteryNotLow(true)
                .setPersisted(true)
                .build(),
        )
    }

    /** At start: a folder chosen when backups were weekly gets the daily job. */
    fun keepDaily(context: Context) {
        val folder = folder(context) ?: return
        val job = context.getSystemService(JobScheduler::class.java).getPendingJob(JOB)
        if (job == null || job.intervalMillis != DAY) runCatching { setDaily(context, folder) }
    }

    /** Writes a backup into the daily folder and keeps the last [KEEP] there. */
    fun toFolder(context: Context) {
        val tree = folder(context) ?: return
        try {
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            // the time too: a second one the same day (the folder just chosen) doesn't replace the first
            val name = "llama-chat-" + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.ROOT).format(Date()) + ".zip"
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
            fun ours() = mutableListOf<Pair<String, String>>().also { list ->
                context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val n = c.getString(1) ?: continue
                        if (n.startsWith("llama-chat-") && n.endsWith(".zip")) list += c.getString(0) to n
                    }
                }
            }
            val doc = DocumentsContract.createDocument(context.contentResolver, parent, "application/zip", name)
                ?: throw IllegalStateException("the folder can't be written to")
            deliver(context, doc)
            ours().sortedByDescending { it.second }.drop(KEEP).forEach { (id, _) ->
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, id)) }
            }
            prefs(context).edit().putLong("last", System.currentTimeMillis()).remove("error").apply()
        } catch (e: Exception) {
            prefs(context).edit().putString("error", e.message ?: e.toString()).apply()
        }
    }
}

/** A JSON list (by "id") with the entries of [from] it doesn't have added after its own. */
fun mergeById(here: JSONArray, from: JSONArray): JSONArray {
    val ids = (0 until here.length()).mapNotNull { here.optJSONObject(it)?.optString("id") }.toMutableSet()
    val out = JSONArray(here.toString())
    for (i in 0 until from.length()) {
        val o = from.optJSONObject(i) ?: continue
        if (ids.add(o.optString("id"))) out.put(o)
    }
    return out
}

/** The daily backup, run by Android about once a day. */
class DailyBackup : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        scope.launch {
            Backup.toFolder(applicationContext)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = true
}
