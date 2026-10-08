package com.whisperbook.app.engine.speech

import android.content.Context
import com.whisperbook.app.BuildConfig
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.model.VoiceDescriptor
import com.whisperbook.app.engine.tts.SherpaKittenTtsEngine
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Public UI values contain no credential material or book text. */
data class VoiceLibraryModel(val key: String, val name: String, val version: String, val languages: String,
    val downloadBytes: Long, val installedBytes: Long, val license: String, val source: String,
    val installed: Boolean, val resumable: Boolean, val trustedCatalogue: Boolean)
data class VoiceLibraryProvider(val id: String, val name: String, val model: String, val enabled: Boolean,
    val attemptedCharacters: Long, val generatedSeconds: Long, val requests: Long, val pricingUrl: String)
data class VoiceLibraryAndroidEngine(val id: String, val name: String, val voiceCount: Int)
data class VoiceLibraryState(
    val models: List<VoiceLibraryModel> = emptyList(), val providers: List<VoiceLibraryProvider> = emptyList(),
    val androidEngines: List<VoiceLibraryAndroidEngine> = emptyList(), val reviewing: VoiceLibraryModel? = null,
    val busyKey: String? = null, val message: String? = null, val progress: Float? = null,
)

class SpeechLibrary(context: Context) : AutoCloseable {
    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = SpeechHttp()
    private val credentials = CloudCredentials(context)
    private val packs = java.util.concurrent.CopyOnWriteArrayList<ModelPack>()
    private val trusted = mutableSetOf<String>()
    private var reviewed: ModelPack? = null
    private var operation: Job? = null
    private val mutableState = MutableStateFlow(VoiceLibraryState())
    val state: StateFlow<VoiceLibraryState> = mutableState.asStateFlow()
    private val mutableVoices = MutableStateFlow<List<VoiceDescriptor>>(SherpaKittenTtsEngine.KITTEN_VOICES)
    val voices: StateFlow<List<VoiceDescriptor>> = mutableVoices.asStateFlow()
    val registry = NarrationEngineRegistry()
    private val runtimeClient = KittenRuntimeClient(context)
    private val installer = ModelPackInstaller(File(context.noBackupFilesDir, "whisperbook/model-packs"), http) { pack, directory ->
        val audio = runtimeClient.generate(pack, directory,
            SynthesisRequest("A little voice can tell a wonderful story.", pack.descriptors(true).first(), 1f, "installation-test"))
        check(audio.durationMs > 500 && audio.pcm16.any { kotlin.math.abs(it.toInt()) > 100 }) {
            "The model did not produce a usable voice sample. It was not installed."
        }
        runtimeClient.unload()
    }
    private val kitten = KittenPackPlugin({ packs.toList() }, installer, runtimeClient)
    private val clouds = CloudProvider.entries.associateWith { CloudSpeechPlugin(it, credentials, http) }
    private val android = linkedMapOf<String, AndroidSpeechPlugin>()

    init {
        registry.register(BundledNarrationPlugin(SherpaKittenTtsEngine(context), SherpaKittenTtsEngine.KITTEN_VOICES))
        context.assets.list("model-catalogue").orEmpty().filter { it.endsWith(".json") }.forEach { file ->
            val pack = ModelPack.parse(context.assets.open("model-catalogue/$file").bufferedReader().use { it.readText() }, BuildConfig.VERSION_CODE)
            packs += pack; trusted += pack.key
        }
        installer.retainedManifests().forEach { file ->
            runCatching { ModelPack.parse(file.readText(), BuildConfig.VERSION_CODE) }.getOrNull()?.let { pack ->
                if (packs.none { it.key == pack.key }) packs += pack
            }
        }
        registry.register(kitten)
        clouds.values.forEach(registry::register)
        discoverAndroidPackages()
        publish()
    }
    @Synchronized private fun discoverAndroidPackages() {
        AndroidSpeechPlugin.discoverPackages(context).forEach { (name, label) ->
            if (name !in android) AndroidSpeechPlugin(context, name, label).let { plugin -> android[name] = plugin; registry.register(plugin) }
        }
    }
    fun refresh() { scope.launch { discoverAndroidPackages(); publish() } }
    private fun row(pack: ModelPack) = VoiceLibraryModel(pack.key, pack.name, pack.version,
        pack.languages.joinToString().replace("en", "English"), pack.downloadBytes, pack.installedBytes,
        pack.license, pack.provenance, installer.installed(pack), installer.pending(pack), pack.key in trusted)
    @Synchronized private fun publish(message: String? = mutableState.value.message, busy: String? = null, progress: Float? = null) {
        mutableVoices.value = registry.catalog()
        mutableState.value = VoiceLibraryState(
            models = packs.map(::row),
            providers = CloudProvider.entries.map { provider ->
                val usage = credentials.usage(provider)
                VoiceLibraryProvider(provider.id, provider.label, provider.model, credentials.enabled(provider), usage.first, usage.second / 1000, usage.third, provider.pricingUrl)
            },
            androidEngines = android.values.map { VoiceLibraryAndroidEngine(it.packageName, it.label, it.voices().count { voice -> voice.available }) },
            reviewing = reviewed?.let(::row), busyKey = busy, message = message, progress = progress,
        )
    }
    private fun start(key: String, block: suspend () -> Unit) {
        if (operation?.isCompleted == false) return
        operation = scope.launch {
            publish("Working…", key)
            try { block(); publish()
            } catch (cancelled: CancellationException) {
                publish("Stopped. Completed audio is kept; interrupted model downloads can be resumed.")
                throw cancelled
            } catch (_: LinkageError) {
                publish("This speech runtime could not load on this device. The model was not installed.")
            } catch (failure: Exception) {
                publish(when (failure) {
                    is kotlinx.serialization.SerializationException, is NoSuchElementException, is ClassCastException -> "This link is not a compatible Whisperbook model description."
                    else -> failure.message?.take(300) ?: "This operation could not be completed. Try again."
                })
            }
        }
    }
    fun inspectLink(url: String) = start("link") {
        reviewed = ModelPack.parse(http.manifest(url.trim()), BuildConfig.VERSION_CODE)
        publish("Review the model's source, size and license before downloading.", "link")
    }
    fun dismissReview() { reviewed = null; publish() }
    fun installReviewed() { val pack = reviewed ?: return; reviewed = null
        if (packs.none { it.key == pack.key }) packs += pack
        install(pack.key)
    }
    fun install(key: String) = start(key) {
        val pack = packs.first { it.key == key }
        installer.install(pack) { phase, done, total ->
            // StateFlow coalesces progress. No text or URLs are logged.
            mutableState.value = mutableState.value.copy(message = "${pack.name}: $phase", busyKey = key, progress = (done.toDouble() / total).toFloat())
        }
        publish("${pack.name} is ready. Choose its voices in Narration setup or Voice cast.")
    }
    fun remove(key: String) = start(key) {
        val pack = packs.first { it.key == key }
        kitten.remove(pack)
        publish("${pack.name} removed. Saved audiobook audio is kept. Restore this model to generate more with its voices.")
    }
    fun cancel() { operation?.cancel() }
    fun discoverAndroid(packageName: String) = start(packageName) {
        android.getValue(packageName).discover()
        publish("Offline Android voices are ready in the narrator picker.")
    }
    fun saveCloud(providerId: String, key: String, consent: Boolean) = start(providerId) {
        val provider = CloudProvider.entries.first { it.id == providerId }
        clouds.getValue(provider).cancelRequests()
        credentials.save(provider, key.trim(), consent)
        publish("${provider.label} enabled. Only books and previews where you choose its voices send text. Key saved; live access has not been tested.")
    }
    fun disableCloud(providerId: String, removeKey: Boolean = true) {
        scope.launch {
            val provider = CloudProvider.entries.first { it.id == providerId }
            credentials.disable(provider, removeKey)
            clouds.getValue(provider).cancelRequests()
            val current = mutableState.value
            publish("${provider.label} disabled. Its cached narration stays on this device.", current.busyKey, current.progress)
        }
    }
    override fun close() { scope.cancel(); registry.shutdown() }
}
