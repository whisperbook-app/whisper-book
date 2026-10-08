package com.whisperbook.app.engine.speech

import com.whisperbook.app.domain.LocalTtsEngine
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.SynthesisResult
import com.whisperbook.app.domain.model.VoiceDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.roundToInt

/** Stable adapter boundary. Packs supply data; only application code supplies adapters. */
data class NarrationCapabilities(
    val offline: Boolean,
    val supportsModelPacks: Boolean = false,
    val supportsStreaming: Boolean = false,
    val maxInputCharacters: Int = 240,
    val concurrentRequests: Int = 1,
    val outputSampleRate: Int = 44_100,
)

data class NarrationEngineDescriptor(
    val id: String,
    val displayName: String,
    val runtimeVersion: String,
    val capabilities: NarrationCapabilities,
    val contractVersion: Int = 1,
)

data class NarrationModelDescriptor(val engineId: String, val id: String, val version: String?,
    val languages: Set<String>, val available: Boolean, val requiresNetwork: Boolean)

interface NarrationPlugin {
    val descriptor: NarrationEngineDescriptor
    /** Includes unavailable voices so existing cache identities remain resolvable. */
    fun voices(): List<VoiceDescriptor>
    suspend fun synthesize(request: SynthesisRequest): Result<SynthesisResult>
    /** Coroutine cancellation is per request; close releases the whole adapter. */
    fun close()
}

/** Shared by preview, background preparation, playback and export. No implicit fallback. */
class NarrationEngineRegistry : LocalTtsEngine {
    private data class Entry(val plugin: NarrationPlugin, val slots: Semaphore)
    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    fun register(plugin: NarrationPlugin) {
        require(plugin.descriptor.id.isNotBlank())
        check(entries.putIfAbsent(plugin.descriptor.id,
            Entry(plugin, Semaphore(plugin.descriptor.capabilities.concurrentRequests))) == null) {
            "Speech engine is already registered"
        }
    }
    fun descriptors(): List<NarrationEngineDescriptor> = entries.values.map { it.plugin.descriptor }.sortedBy { it.id }
    fun catalog(): List<VoiceDescriptor> = entries.values.flatMap { it.plugin.voices() }
        .sortedWith(compareBy({ it.engineId != "supertonic" }, { it.engineId }, { it.speakerIndex }))
    fun models(): List<NarrationModelDescriptor> = catalog().groupBy { Triple(it.engineId, it.modelId, it.modelVersion) }
        .map { (identity, voices) -> NarrationModelDescriptor(identity.first, identity.second, identity.third,
            voices.flatMap { it.languages }.toSet(), voices.any { it.available }, voices.any { it.requiresNetwork }) }
    override suspend fun voices(): List<VoiceDescriptor> = catalog()
    // Discovery does not initialize every native model or contact any provider.
    override suspend fun warmUp(): Result<Unit> = Result.success(Unit)
    override suspend fun synthesize(request: SynthesisRequest): Result<SynthesisResult> {
        val result = speechResult {
        val entry = entries[request.voice.engineId] ?: error("This speech engine is unavailable. Open Voice library.")
        entry.slots.withPermit {
            val voice = entry.plugin.voices().firstOrNull { it.id == request.voice.id }
                ?: error("This voice is unavailable. Restore its model or choose another voice.")
            check(voice.available) { "This voice is unavailable. Open Voice library to restore it." }
            check(voice.modelVersion == request.voice.modelVersion) { "The selected voice version changed." }
            require(request.languageCode in voice.languages) { "This voice does not support the book's language." }
            require(request.text.isNotBlank() && request.text.length <= entry.plugin.descriptor.capabilities.maxInputCharacters) {
                "This passage is too long for the selected voice."
            }
            require(request.speed.isFinite() && request.speed in 0.5f..2f) { "Choose a speaking speed between 0.5 and 2." }
            normalizeAudio(entry.plugin.synthesize(request.copy(voice = voice)).getOrThrow(),
                entry.plugin.descriptor.capabilities.outputSampleRate)
        }
    }
        return if (request.voice.requiresNetwork) result.recoverCatching { throw CloudNarrationPausedException(it) } else result
    }
    // Borrowers share this registry for the process lifetime.
    override fun close() = Unit
    fun shutdown() { entries.values.forEach { it.plugin.close() }; entries.clear() }
}

class BundledNarrationPlugin(private val engine: LocalTtsEngine, private val catalog: List<VoiceDescriptor>) : NarrationPlugin {
    override val descriptor = NarrationEngineDescriptor("supertonic", "Supertonic 3", "ort-1.28.0", NarrationCapabilities(offline = true))
    override fun voices() = catalog
    override suspend fun synthesize(request: SynthesisRequest) = engine.synthesize(request)
    override fun close() = engine.close()
}

/** All adapters hand mono PCM16 to the existing WAV/Media3/export pipeline. */
internal fun normalizeAudio(audio: SynthesisResult, targetRate: Int = 44_100): SynthesisResult {
    require(audio.sampleRate in 8_000..96_000 && audio.pcm16.isNotEmpty()) { "The voice returned invalid audio." }
    require(audio.pcm16.size <= audio.sampleRate * 120) { "The voice response is too long." }
    if (audio.sampleRate == targetRate) return audio
    val count = (audio.pcm16.size.toLong() * targetRate / audio.sampleRate).toInt()
    val samples = ShortArray(count) { i ->
        val at = i.toDouble() * audio.sampleRate / targetRate
        val left = at.toInt().coerceAtMost(audio.pcm16.lastIndex)
        val right = (left + 1).coerceAtMost(audio.pcm16.lastIndex)
        (audio.pcm16[left] + (audio.pcm16[right] - audio.pcm16[left]) * (at - left)).roundToInt().toShort()
    }
    return SynthesisResult(samples, targetRate, samples.size.toLong() * 1000 / targetRate)
}

internal suspend inline fun <T> speechResult(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) { throw cancelled
} catch (failure: LinkageError) { Result.failure(IllegalStateException("This speech runtime could not load on this device.", failure))
} catch (failure: Exception) { Result.failure(failure) }

/** Prevents WorkManager and Media3 prefetch from repeating a possibly billable failed request. */
class CloudNarrationPausedException(cause: Throwable) : Exception(
    cause.message ?: "Cloud narration paused. Review the provider settings before trying again.", cause,
)
