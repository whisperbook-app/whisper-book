package com.whisperbook.app.engine.speech

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.tts.TextToSpeech
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.SynthesisResult
import com.whisperbook.app.domain.model.VoiceDescriptor
import com.whisperbook.app.engine.tts.PlatformTtsEngine
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal class AndroidSpeechPlugin(private val context: Context, val packageName: String, val label: String) : NarrationPlugin {
    override val descriptor = NarrationEngineDescriptor("android:$packageName", label, "android-tts-v1", NarrationCapabilities(offline = true))
    private val snapshot = File(context.noBackupFilesDir, "whisperbook/android-engines/$packageName.json")
    private var catalog: List<VoiceDescriptor> = runCatching {
        Json.parseToJsonElement(snapshot.readText()).jsonArray.map { node -> node.jsonObject.let { j ->
            VoiceDescriptor(id = j.string("id"), displayName = j.string("name"), speakerIndex = j.int("speaker"),
                localeTag = j.string("locale"), embedded = false, engineId = descriptor.id,
                modelId = packageName, modelVersion = j.string("version"),
                languages = j.getValue("languages").jsonArray.map { it.jsonPrimitive.content }.toSet(), sourceLabel = "$label · Android offline voice")
        } }
    }.getOrDefault(emptyList())
    private var engine: PlatformTtsEngine? = null
    private var engineVersion: String? = null
    private val gate = Mutex()
    private fun packageVersion(): String? = runCatching {
        @Suppress("DEPRECATION") val info = context.packageManager.getPackageInfo(packageName, 0)
        @Suppress("DEPRECATION") (if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()).toString()
    }.getOrNull()
    override fun voices(): List<VoiceDescriptor> {
        val version = packageVersion()
        return catalog.map { it.copy(available = version != null && it.modelVersion == "android:$packageName/$version/pcm44100-v1") }
    }
    suspend fun discover() = gate.withLock {
        val version = packageVersion() ?: error("This Android speech engine has been removed.")
        val loaded = runtime(version).voices().map { it.copy(sourceLabel = "$label · Android offline voice") }
        check(loaded.isNotEmpty()) { "This engine has no installed offline voices. Install voices in its Android settings, then refresh." }
        catalog = (catalog + loaded).distinctBy { it.id }
        atomicText(snapshot, buildJsonArray {
            catalog.forEach { v -> addJsonObject {
                put("id", v.id); put("name", v.displayName); put("speaker", v.speakerIndex)
                put("locale", v.localeTag); put("version", v.modelVersion)
                putJsonArray("languages") { v.languages.forEach { add(it) } }
            } }
        }.toString())
    }
    private fun runtime(version: String): PlatformTtsEngine {
        if (engine == null || engineVersion != version) {
            engine?.close()
            engine = PlatformTtsEngine(context, packageName, version)
            engineVersion = version
        }
        return requireNotNull(engine)
    }
    override suspend fun synthesize(request: SynthesisRequest): Result<SynthesisResult> = speechResult {
        gate.withLock {
            val version = packageVersion() ?: error("This Android speech engine was removed. Cached audio is still available.")
            check(voices().any { it.id == request.voice.id && it.available }) { "The Android speech engine changed. Refresh its voices and choose a new voice." }
            runtime(version).synthesize(request).getOrThrow()
        }
    }
    override fun close() { engine?.close(); engine = null }
    companion object {
        fun discoverPackages(context: Context): Map<String, String> {
            @Suppress("DEPRECATION")
            val installed = context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), PackageManager.MATCH_ALL)
                .associate { it.serviceInfo.packageName to it.loadLabel(context.packageManager).toString() }
            val remembered = File(context.noBackupFilesDir, "whisperbook/android-engines").listFiles().orEmpty()
                .filter { it.extension == "json" }.associate { it.nameWithoutExtension to it.nameWithoutExtension }
            return remembered + installed
        }
    }
}
