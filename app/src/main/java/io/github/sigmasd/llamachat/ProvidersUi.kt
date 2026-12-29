package io.github.sigmasd.llamachat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.speech.SpeechRecognizer
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Saves a provider, and lists its models. The first of all with no server: dictation is the phone's own, as no server does it. */
private fun keep(context: Context, server: Server): String? {
    val first = Prefs.current.servers.isEmpty()
    Prefs.saveServer(server)?.let { return it }
    if (first && SpeechRecognizer.isRecognitionAvailable(context)) Prefs.update { it.copy(voice = "phone") }
    Models.load()
    return null
}

/** The start with nothing to set up: a free provider's models, once the user has read what that means. */
@Composable
fun TryFree(done: () -> Unit) {
    val context = LocalContext.current
    var asking by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Try it free", style = MaterialTheme.typography.titleMedium)
            Text("Free models through Kilo: no account, no key, nothing to install.", style = MaterialTheme.typography.bodyMedium)
            Button(onClick = { asking = true }) { Text("Start") }
        }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Before you start") },
        text = {
            Text(
                "What you write goes to Kilo (kilo.ai) and to the maker of the model that answers. Free models' makers may keep it and train on it: don't send anything private.\n\n" +
                    "That includes what the model reads for you when you ask, like your email, calendar or location. Settings → Tools can keep any of these from cloud models.\n\n" +
                    "The number of free requests is limited.",
            )
        },
        confirmButton = {
            TextButton(onClick = {
                asking = false
                if (keep(context, Server("Kilo free", Providers.address(Providers.FREE))) == null) done()
            }) { Text("Start") }
        },
        dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancel") } },
    )
}

/** The list of providers to choose from, then the chosen one's form; [change]: the provider whose settings are changed. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProvidersScreen(change: Server?, close: () -> Unit) {
    val context = LocalContext.current
    var chosen by rememberSaveable { mutableStateOf(change?.let { Providers.idOf(it.baseUrl) }) }
    var failed by remember { mutableStateOf<String?>(null) }
    val all by produceState<List<Providers.Info>?>(null) {
        value = try {
            Providers.all()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = e.message ?: e.toString()
            null
        }
    }
    val back = { if (change == null && chosen != null) chosen = null else close() }
    BackHandler { back() }
    val info = all?.firstOrNull { it.id == chosen }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(info?.name ?: "Add a provider") },
                navigationIcon = { IconButton(onClick = back) { Ic(R.drawable.ic_back, "Back") } },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).imePadding()) {
            when {
                failed != null -> Text("The providers couldn't be listed: $failed", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                all == null -> Text("Loading…", Modifier.padding(16.dp))
                info != null -> Form(context, info, change ?: Prefs.current.servers.firstOrNull { it.baseUrl == Providers.address(info.id) }, close)
                else -> Choice(all!!) { chosen = it.id }
            }
        }
    }
}

/** Those most people have heard of first, then the others by name. */
private val KNOWN = listOf("kilo", "openrouter", "openai", "anthropic", "google", "mistral", "groq", "deepseek", "xai")

internal fun found(all: List<Providers.Info>, search: String, freeOnly: Boolean = false): List<Providers.Info> {
    val words = search.lowercase().split(' ').filter { it.isNotBlank() }
    return all.filter { p -> (!freeOnly || p.free > 0) && words.all { it in p.name.lowercase() || it in p.id } }
        .sortedWith(compareBy({ KNOWN.indexOf(it.id).let { i -> if (i < 0) KNOWN.size else i } }, { it.name.lowercase() }))
}

/** What a provider has, in a line. */
internal fun offer(p: Providers.Info): String = "${p.models} model${if (p.models == 1) "" else "s"}" + when {
    p.plan -> " · with its paid plan"
    p.keyless -> " · ${p.free} free, no key needed"
    p.free == p.models -> " · free"
    p.free > 0 -> " · ${p.free} free"
    else -> ""
}

@Composable
private fun Choice(all: List<Providers.Info>, choose: (Providers.Info) -> Unit) {
    var search by rememberSaveable { mutableStateOf("") }
    OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), label = { Text("Search ${all.size} providers") }, singleLine = true)
    var freeOnly by rememberSaveable { mutableStateOf(false) }
    FilterChip(
        freeOnly, { freeOnly = !freeOnly }, label = { Text("With free models (${all.count { it.free > 0 }})") },
        leadingIcon = if (freeOnly) ({ Ic(R.drawable.ic_check, null, Modifier.size(18.dp)) }) else null,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
    val shown = remember(all, search, freeOnly) { found(all, search, freeOnly) }
    LazyColumn(Modifier.fillMaxSize()) {
        items(shown, key = { it.id }) { p ->
            Column(Modifier.fillMaxWidth().clickable { choose(p) }.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(p.name, style = MaterialTheme.typography.bodyLarge)
                Text(
                    offer(p),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline,
                )
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun Form(context: Context, info: Providers.Info, was: Server?, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    // (not saved with the screen's state: these are keys)
    var values by remember { mutableStateOf(was?.settings.orEmpty()) }
    var shown by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    LaunchedEffect(values) { error = null }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        info.fields.forEach { f ->
            OutlinedTextField(
                values[f.name].orEmpty(), { values = values + (f.name to it) }, Modifier.fillMaxWidth(), label = { Text(f.label) }, singleLine = true,
                visualTransformation = if (f.secret && !shown) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = if (f.secret) KeyboardType.Password else KeyboardType.Uri),
                trailingIcon = if (f.secret) ({ TextButton(onClick = { shown = !shown }) { Text(if (shown) "Hide" else "Show") } }) else null,
                supportingText = if (f.optional) ({ Text("Leave it empty to use its free models only") }) else null,
            )
        }
        if (info.plan) Text("Its models come with a subscription you pay there.", style = MaterialTheme.typography.bodyMedium)
        else if (info.free > 0 && !info.keyless) Text(
            "${if (info.free == info.models) "Its models are" else "${info.free} of its ${info.models} models ${if (info.free == 1) "is" else "are"}"} listed as free. You still need its key, and it may limit how many requests you get.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            "What you write goes to ${info.name}, under its own terms and prices. The key stays on this phone, encrypted." +
                if (info.keyless) " Without a key you get free models only: their makers may keep what you write and train on it, so don't send anything private." else "",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = !checking, onClick = {
                val given = values.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }
                info.fields.firstOrNull { !it.optional && it.name !in given }?.let {
                    error = "${it.label} is missing"
                    return@Button
                }
                val server = Server(if (info.keyless && given.isEmpty()) "Kilo free" else info.name, Providers.address(info.id), settings = given)
                checking = true
                scope.launch {
                    try {
                        error = Providers.refused(server) ?: keep(context, server)
                        if (error == null) close()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = e.message ?: e.toString()
                    } finally {
                        checking = false
                    }
                }
            }) { Text(if (was != null) "Save" else "Add") }
            if (info.doc.startsWith("https://")) TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.doc))) } }) { Text("Its website") }
            if (checking) Text("Checking…")
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

/** What the providers library is made of, and the licenses it comes with: they must go with it. */
private val LICENSES = listOf(
    "ai-providers, the library that talks to AI providers" to "LICENSE.txt",
    "Its list of providers and models, from models.dev" to "catalog.LICENSE.txt",
    "The packages the library holds" to "webview.LICENSES.txt",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicensesScreen(close: () -> Unit) {
    val context = LocalContext.current
    BackHandler(onBack = close)
    // (in pieces: it's long, and only what's on screen is laid out)
    val parts by produceState(emptyList<Pair<Boolean, String>>()) {
        value = withContext(Dispatchers.IO) {
            LICENSES.flatMap { (title, file) -> listOf(true to title) + context.assets.open("providers/$file").use { it.readBytes().toString(Charsets.UTF_8) }.split("\n\n").filter { it.isNotBlank() }.map { false to it.trim('\n') } }
        }
    }
    Scaffold(
        topBar = { TopAppBar(title = { Text("Licenses") }, navigationIcon = { IconButton(onClick = close) { Ic(R.drawable.ic_back, "Back") } }) },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(parts) { (title, text) -> Text(text, style = if (title) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodySmall) }
        }
    }
}
