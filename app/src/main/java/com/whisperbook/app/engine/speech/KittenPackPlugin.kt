package com.whisperbook.app.engine.speech

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKittenModelConfig
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.SynthesisResult
import com.whisperbook.app.engine.tts.floatsToPcm16
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

internal class KittenPackPlugin(
    private val packs: () -> List<ModelPack>,
    private val installer: ModelPackInstaller,
    private val client: KittenRuntimeClient,
) : NarrationPlugin {
    override val descriptor = NarrationEngineDescriptor("sherpa-kitten", "Kitten", ModelPack.RUNTIME,
        NarrationCapabilities(offline = true, supportsModelPacks = true))
    private val gate = Mutex()
    private var validated: String? = null
    override fun voices() = packs().flatMap { it.descriptors(installer.installed(it)) }
    override suspend fun synthesize(request: SynthesisRequest): Result<SynthesisResult> = speechResult {
        withContext(Dispatchers.Default) {
            gate.withLock {
                val pack = packs().firstOrNull { it.key == request.voice.modelId } ?: error("Restore the selected model in Voice library.")
                check(installer.installed(pack)) { "Restore the selected model in Voice library." }
                if (validated != pack.key) {
                    installer.validateFiles(pack, installer.directory(pack))
                    validated = pack.key
                }
                client.generate(pack, installer.directory(pack), request)
            }
        }
    }
    suspend fun remove(pack: ModelPack) = gate.withLock {
        client.unload(); validated = null
        installer.remove(pack)
    }
    override fun close() { client.close(); validated = null }
}

internal fun createKittenRuntime(pack: ModelPack, root: File): OfflineTts {
    fun resource(role: String) = safePackFile(root, pack.resources.getValue(role)).absolutePath
    return OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(
        kitten = OfflineTtsKittenModelConfig(model = resource("model"), voices = resource("voices"),
            tokens = resource("tokens"), dataDir = resource("phonemizer")),
        numThreads = 2, debug = false, provider = "cpu",
    ), maxNumSentences = 1, silenceScale = 1f)).also { runtime ->
        if (runtime.sampleRate() != pack.sampleRate || pack.voices.any { it.speaker >= runtime.numSpeakers() }) {
            runtime.release(); error("This model's audio format or voice list is incompatible.")
        }
    }
}
internal suspend fun generateKitten(runtime: OfflineTts, pack: ModelPack, request: SynthesisRequest): SynthesisResult {
    val coroutine = currentCoroutineContext()
    coroutine.ensureActive()
    val audio = runtime.generateWithCallback(request.text, request.voice.speakerIndex, request.speed,
        KittenCancellationCallback(coroutine))
    coroutine.ensureActive()
    check(audio.sampleRate == pack.sampleRate && audio.samples.isNotEmpty()) { "The model did not produce valid speech." }
    return SynthesisResult(floatsToPcm16(audio.samples), audio.sampleRate, audio.samples.size.toLong() * 1000 / audio.sampleRate)
}

// Sherpa JNI resolves invoke(float[]): Integer by its concrete signature. An indy
// lambda only exposes the erased invoke(Object) bridge on newer Kotlin compilers.
internal class KittenCancellationCallback(private val coroutine: CoroutineContext) : (FloatArray) -> Int {
    override fun invoke(samples: FloatArray): Int = if (coroutine.isActive) 1 else 0
}
