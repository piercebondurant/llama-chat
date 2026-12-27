package io.github.sigmasd.llamachat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** The tools for people, by what they touch: each one's name and what it lets the model do. */
object ToolList {
    val groups: List<Pair<String, List<Pair<String, String>>>> = listOf(
        "Your private things" to listOf(
            "search_email" to "Search your Gmail",
            "read_email" to "Read an email, and save its attachments",
            "read_notifications" to "Read the notifications the phone got",
            "read_calendar" to "Read your calendar",
            "read_contacts" to "Look up your contacts",
            "get_location" to "Get your approximate location",
        ),
        "Files" to listOf(
            "read_file" to "Read its files and notes",
            "write_file" to "Write files, notes and pages",
            "edit_file" to "Change part of a file",
            "delete_file" to "Delete a file (you confirm)",
        ),
        "Web" to listOf(
            "web_search" to "Search the web",
            "read_page" to "Read a web page",
            "browse" to "Open a page in its browser",
            "browser_click" to "Click on the browser's page",
            "browser_type" to "Type on the browser's page",
            "browser_screenshot" to "See the browser's page as a picture",
            "open_page" to "Open a site or one of its own pages in the app",
            "open_url" to "Open a link in your browser app (you confirm)",
            "ping" to "Ping a computer or a site",
        ),
        "Messages and calls" to listOf(
            "draft_message" to "Prepare a text or WhatsApp message (you send it)",
            "draft_email" to "Prepare an email (you send it)",
            "call" to "Open the dialer with a number",
        ),
        "Reminders and scheduled tasks" to listOf(
            "remind" to "Set reminders (you confirm)",
            "delete_reminders" to "Delete reminders (you confirm)",
            "set_alarm" to "Set an alarm in the Clock app (you confirm)",
            "set_timer" to "Start a timer (you confirm)",
            "add_calendar_event" to "Prepare a calendar event (you save it)",
            "schedule_task" to "Schedule a request to run by itself (you confirm)",
            "list_scheduled_tasks" to "List the scheduled tasks and reminders",
            "delete_scheduled_task" to "Delete a scheduled task (you confirm)",
        ),
        "The phone" to listOf(
            "open_app" to "Open an app",
            "directions" to "Show a place in the maps app (you confirm)",
            "media" to "Play, pause and skip what's playing",
            "do_not_disturb" to "Turn Do Not Disturb on or off (you confirm)",
            "flashlight" to "Turn the flashlight on or off",
            "copy_text" to "Copy text to the clipboard",
        ),
        "Terminal" to listOf(
            "termux" to "Run commands in the Termux app, a Linux terminal (you confirm)",
        ),
        "Artifacts, skills and agents" to listOf(
            "save_artifact" to "Keep a page it made as an artifact",
            "artifacts" to "List your artifacts, change or publish one, and look in the gallery",
            "publish_artifact" to "Get an artifact ready for the gallery (you publish it)",
            "publish_skill" to "Get a skill ready for the gallery (you publish it)",
            "install_skill" to "Add a skill (you confirm)",
            "agent" to "Hand a task to an agent",
            "list_models" to "See which models there are, to hand work to one",
            "wait" to "Wait a moment, or for background work",
            "new_chat" to "Go on in a new chat",
            "calculate" to "Run a calculation",
        ),
    )

    /** What's off and what's kept for local models, for Settings: "39 on, 2 off, 5 for local models only, 1 for cloud models only". */
    fun summary(p: Settings): String {
        val all = groups.flatMap { it.second }.map { it.first }
        val off = all.count { !p.has(it) }
        val local = all.count { it in p.toolsLocal && p.has(it) }
        val cloud = all.count { it in p.toolsCloud && p.has(it) }
        return "${all.size - off} on" + (if (off > 0) ", $off off" else "") + (if (local > 0) ", $local for local models only" else "") +
            if (cloud > 0) ", $cloud for cloud models only" else ""
    }

    /** What the tools weigh at the start of a chat, for the top of the screen. */
    fun weight(p: Settings): String {
        val local = Tools.tokens(p, local = true)
        val cloud = Tools.tokens(p, local = false)
        val total = if (local == cloud) "about ${tokens(local)}" else "about ${tokens(local)} for a local model and ${tokens(cloud)} for a cloud one"
        return "Every chat starts with the descriptions of the tools that are on: $total. A local model can take a while to read them before its first answer."
    }

    /** "1,320 tokens": rounded, as it's worked out from the text's length. */
    fun tokens(n: Int): String = "%,d tokens".format(java.util.Locale.ENGLISH, (n + 5) / 10 * 10)

    /** From here on a tool's size stands out: the few that weigh the most. */
    const val BIG = 300
}

/** Each tool and its size, to turn off or keep for local or cloud models. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ToolsScreen(close: () -> Unit) {
    val s by Prefs.state.collectAsState()
    val colors = MaterialTheme.colorScheme
    fun keep(names: List<String>, local: Boolean?) = Prefs.update { it.keep(names, local) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Tools") },
                navigationIcon = { IconButton(onClick = close) { Ic(R.drawable.ic_back, "Back") } },
            )
        },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Text(ToolList.weight(s), Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodyMedium)
                Text(
                    "“Local only” tools go only to models running on your own computers (Settings → Servers says which), and “Cloud only” tools only to the others. " +
                        "What a local chat saves to a file can still be read by a cloud model.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.outline,
                )
            }
            ToolList.groups.forEach { (title, tools) ->
                val names = tools.map { it.first }
                item(key = title) {
                    Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        val all = names.all { it in s.toolsLocal }
                        Pill(if (all) "None local only" else "All local only") { keep(names, if (all) null else true) }
                    }
                }
                items(tools.size, key = { names[it] }) { i ->
                    val (name, about) = tools[i]
                    val on = s.has(name)
                    Column(Modifier.fillMaxWidth().border(1.dp, colors.outlineVariant, RoundedCornerShape(14.dp)).padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(Tools.title(name), style = MaterialTheme.typography.bodyLarge, color = if (on) colors.onSurface else colors.outline)
                                Text(about, style = MaterialTheme.typography.bodySmall, color = colors.outline)
                                val size = Tools.tokens(name)
                                Text(ToolList.tokens(size), style = MaterialTheme.typography.labelSmall, color = if (on && size >= ToolList.BIG) colors.primary else colors.outline)
                            }
                            Switch(
                                checked = on,
                                onCheckedChange = { v -> Prefs.update { it.with(name, v) } },
                                modifier = Modifier.semantics { contentDescription = Tools.title(name) },
                            )
                        }
                        if (on) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(true to "Local only", false to "Cloud only").forEach { (local, label) ->
                                    val kept = name in if (local) s.toolsLocal else s.toolsCloud
                                    FilterChip(
                                        selected = kept,
                                        onClick = { keep(listOf(name), if (kept) null else local) },
                                        label = { Text(label) },
                                        leadingIcon = if (kept) ({ Ic(R.drawable.ic_check, null) }) else null,
                                    )
                                }
                            }
                            if (name == Tools.NOTES) {
                                FilterChip(
                                    selected = s.guardNotes,
                                    onClick = { Prefs.update { it.copy(guardNotes = !it.guardNotes) } },
                                    label = { Text("Then ask before using the web") },
                                    leadingIcon = if (s.guardNotes) ({ Ic(R.drawable.ic_check, null) }) else null,
                                )
                                Text(
                                    if (s.guardNotes) "Anyone can send you a message that tells the model to pass on what your notifications say, like a login code. Once a chat has read them, what it sends to the web waits for your tap. A scheduled task can't use the web after reading them."
                                    else "A message someone sends you could make the model pass on what your notifications say, like a login code, without asking you.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (s.guardNotes) colors.outline else colors.error,
                                )
                            }
                            if (name == "termux") TermuxSetup()
                        }
                    }
                }
            }
            item { Text("", Modifier.padding(bottom = 24.dp)) }
        }
    }
}
