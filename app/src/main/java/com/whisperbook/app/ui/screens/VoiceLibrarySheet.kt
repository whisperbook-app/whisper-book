package com.whisperbook.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.whisperbook.app.engine.speech.SpeechLibrary
import com.whisperbook.app.engine.speech.VoiceLibraryProvider
import com.whisperbook.app.ui.components.PapercraftButton
import com.whisperbook.app.ui.components.ParchmentPanel
import com.whisperbook.app.ui.theme.WhisperbookTheme

internal val LocalSpeechLibrary = staticCompositionLocalOf<SpeechLibrary?> { null }

@Composable
internal fun cloudNarrationEnabled(): Boolean {
    val library = LocalSpeechLibrary.current ?: return false
    val state by library.state.collectAsStateWithLifecycle()
    return state.providers.any { it.enabled }
}

@Composable
internal fun VoiceLibrarySheet(library: SpeechLibrary, onDismiss: () -> Unit) {
    val state by library.state.collectAsStateWithLifecycle()
    var link by remember { mutableStateOf("") }
    var configuring by remember { mutableStateOf<VoiceLibraryProvider?>(null) }
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(library) { library.refresh() }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().background(WhisperbookTheme.colors.paper).safeDrawingPadding()
                .widthIn(max = 600.dp).testTag("voice-library"),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Voice library", color = WhisperbookTheme.colors.ink, style = WhisperbookTheme.typography.title)
                    TextButton(onClick = onDismiss) { Text("Done") }
                }
                LibraryText("Supertonic 3 is included and works offline. Choose additional voices for each book in Narration setup or Voice cast.")
            }
            state.message?.let { message -> item {
                ParchmentPanel(Modifier.fillMaxWidth()) {
                    LibraryText(message)
                    if (state.busyKey != null) {
                        val progress = state.progress
                        if (progress == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        TextButton(onClick = library::cancel) { Text("Stop") }
                    }
                }
            } }
            item { SectionHeading("Downloadable voices") }
            items(state.models, key = { it.key }) { model ->
                ParchmentPanel(Modifier.fillMaxWidth().testTag("model-${model.key}")) {
                    Text(model.name, color = WhisperbookTheme.colors.ink, style = WhisperbookTheme.typography.title)
                    LibraryText("${model.languages} · ${model.version} · ${megabytes(model.installedBytes)} on device")
                    LibraryText(if (model.trustedCatalogue) "Reviewed package · Voice tested during installation" else "Added from a link · Voice tested during installation")
                    LibraryText(model.license)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { uriHandler.openUri(model.source) }) { Text("Source & license") }
                        if (model.installed || model.resumable) TextButton(onClick = { library.remove(model.key) }, enabled = state.busyKey == null) { Text(if (model.installed) "Remove model" else "Discard download") }
                    }
                    if (model.installed) LibraryText("Ready offline · Saved book audio is kept if you remove this model.")
                    else PapercraftButton(
                        text = if (model.resumable) "Resume download" else "Download · ${megabytes(model.downloadBytes)}",
                        onClick = { library.install(model.key) }, enabled = state.busyKey == null, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            item {
                ParchmentPanel(Modifier.fillMaxWidth()) {
                    SectionHeading("Add from link")
                    LibraryText("Paste a Whisperbook model-pack description. It lists the voice files and the speech engine they need. A link to an arbitrary AI model will not work.")
                    OutlinedTextField(value = link, onValueChange = { link = it }, label = { Text("Model-pack HTTPS link") },
                        singleLine = true, modifier = Modifier.fillMaxWidth().testTag("model-pack-link"))
                    TextButton(onClick = { library.inspectLink(link) }, enabled = link.isNotBlank() && state.busyKey == null) { Text("Review download") }
                }
            }
            item { SectionHeading("Optional cloud voices") }
            item { LibraryText("Cloud voices send selected passages and test samples to the provider you choose. Your API account can be charged. No book is sent automatically and no cloud fallback is used. Generated audio is saved for offline listening. These are AI-generated voices.") }
            items(state.providers, key = { it.id }) { provider ->
                ParchmentPanel(Modifier.fillMaxWidth()) {
                    Text(provider.name, color = WhisperbookTheme.colors.ink, style = WhisperbookTheme.typography.title)
                    LibraryText(if (provider.enabled) "Enabled · Choose a voice for a book to use it" else "Off · Bring your own API key")
                    LibraryText(provider.model)
                    LibraryText("${provider.requests} requests attempted · ${provider.attemptedCharacters} characters attempted · ${provider.generatedSeconds}s of audio received")
                    LibraryText("This is local activity, not a bill. Retries and failed requests may affect provider usage. Set spending limits in your provider account.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(modifier = Modifier.testTag("setup-${provider.id}"), onClick = { configuring = provider }, enabled = state.busyKey == null) { Text(if (provider.enabled) "Replace key" else "Set up") }
                        TextButton(onClick = { uriHandler.openUri(provider.pricingUrl) }) { Text("Provider pricing") }
                    }
                    if (provider.enabled) TextButton(onClick = { library.disableCloud(provider.id) }) { Text("Disable & forget key") }
                }
            }
            item {
                SectionHeading("Android speech engines")
                LibraryText("Use offline voices from a speech engine already installed on your phone. That app handles its own voice downloads. Its publisher receives the text through Android; choose an engine you trust.")
                TextButton(onClick = library::refresh, enabled = state.busyKey == null) { Text("Refresh installed engines") }
                if (state.androidEngines.isEmpty()) LibraryText("No installed Android speech engines found.")
            }
            items(state.androidEngines, key = { it.id }) { engine ->
                ParchmentPanel(Modifier.fillMaxWidth()) {
                    LibraryText("${engine.name} · ${engine.voiceCount} offline voices")
                    TextButton(onClick = { library.discoverAndroid(engine.id) }, enabled = state.busyKey == null) { Text("Load offline voices") }
                }
            }
        }
    }
    state.reviewing?.let { model ->
        AlertDialog(onDismissRequest = library::dismissReview,
            title = { Text("Download ${model.name}?") },
            text = { Column {
                Text("${model.languages} · ${megabytes(model.downloadBytes)} download · ${megabytes(model.installedBytes)} installed")
                Text(model.license)
                Text("This pack was supplied through your link. Integrity checks verify its files, not the trustworthiness of its publisher.")
                TextButton(onClick = { uriHandler.openUri(model.source) }) { Text("Review source & license") }
            } },
            confirmButton = { TextButton(onClick = library::installReviewed, enabled = state.busyKey == null) { Text("Download") } },
            dismissButton = { TextButton(onClick = library::dismissReview) { Text("Cancel") } })
    }
    configuring?.let { provider ->
        CloudKeyDialog(provider, onDismiss = { configuring = null }, onSave = { key, consent ->
            library.saveCloud(provider.id, key, consent); configuring = null
        })
    }
}

@Composable private fun CloudKeyDialog(provider: VoiceLibraryProvider, onDismiss: () -> Unit, onSave: (String, Boolean) -> Unit) {
    // Never save secrets in Compose saved-state bundles or show them in a screenshot.
    var key by remember { mutableStateOf("") }
    var consent by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { key = ""; onDismiss() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Set up ${provider.name}") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Your key is encrypted on this device and excluded from backups. It is sent only to ${provider.name} to authenticate speech requests.")
            OutlinedTextField(value = key, onValueChange = { key = it }, label = { Text("Your API key") },
                visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth().testTag("cloud-api-key"),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(autoCorrectEnabled = false, keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
            Row {
                Checkbox(modifier = Modifier.testTag("cloud-consent"), checked = consent, onCheckedChange = { consent = it })
                Text("I understand that choosing ${provider.name} voices sends text to ${provider.name} and can incur charges on my account.")
            }
        } },
        confirmButton = { TextButton(modifier = Modifier.testTag("enable-cloud"), onClick = { val value = key; key = ""; onSave(value, consent) }, enabled = consent && key.isNotBlank()) { Text("Enable ${provider.name}") } },
        dismissButton = { TextButton(onClick = { key = ""; onDismiss() }) { Text("Cancel") } })
}

@Composable private fun LibraryText(text: String) {
    Text(text, color = WhisperbookTheme.colors.ink, style = WhisperbookTheme.typography.body, modifier = Modifier.padding(vertical = 4.dp))
}
private fun megabytes(bytes: Long) = String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1048576.0)
