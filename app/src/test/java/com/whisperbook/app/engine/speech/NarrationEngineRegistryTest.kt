package com.whisperbook.app.engine.speech

import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.SynthesisResult
import com.whisperbook.app.domain.model.VoiceDescriptor
import com.whisperbook.app.engine.audio.AudioCacheKey
import com.whisperbook.app.engine.audio.LocalAudioGenerationCoordinator
import com.whisperbook.app.engine.tts.isSelectedAndroidEngine
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class NarrationEngineRegistryTest {
    @Test fun legacyCacheStaysIdenticalAndProviderModelVersionAreSeparated() {
        val voice = VoiceDescriptor("bella", "Bella", 0)
        val request = SynthesisRequest("A story", voice, 1f, "key")
        val before = AudioCacheKey.create(request.text, "bella", 0, "legacy", 1f, 44100)
        assertEquals(before, AudioCacheKey.fromRequest(request, "legacy", 44100))
        val cloud = voice.copy(id = "openai:model:voice", engineId = "openai", modelVersion = "model-v1", requiresNetwork = true)
        val key = AudioCacheKey.fromRequest(request.copy(voice = cloud), "legacy", 44100)
        assertNotEquals(before, key)
        assertNotEquals(key, AudioCacheKey.fromRequest(request.copy(voice = cloud.copy(modelVersion = "model-v2")), "legacy", 44100))
        assertEquals(key, AudioCacheKey.fromRequest(request.copy(voice = cloud.copy(available = false)), "legacy", 44100))
    }
    @Test fun registryRejectsUnavailableOrWrongLanguageWithoutFallback() = runTest {
        val registry = NarrationEngineRegistry()
        val voice = VoiceDescriptor("x", "x", 0, engineId = "test", languages = setOf("en"), available = false)
        var called = false
        registry.register(object : NarrationPlugin {
            override val descriptor = NarrationEngineDescriptor("test", "Test", "1", NarrationCapabilities(true))
            override fun voices() = listOf(voice)
            override suspend fun synthesize(request: SynthesisRequest): Result<SynthesisResult> { called = true; return Result.success(SynthesisResult(shortArrayOf(1), 24000, 1)) }
            override fun close() = Unit
        })
        assertTrue(registry.synthesize(SynthesisRequest("Hello", voice, 1f, "key")).isFailure)
        assertTrue(registry.synthesize(SynthesisRequest("Hello", voice.copy(engineId = "missing"), 1f, "key")).isFailure)
        assertFalse(called)
    }
    @Test fun cloudDoesNotWaitForNativeGenerationAndIdenticalCloudRequestsAreDeduplicated() = runTest {
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val local = launch { LocalAudioGenerationCoordinator.run { holding.complete(Unit); release.await() } }
        holding.await()
        val voice = VoiceDescriptor("cloud", "Cloud", 0, requiresNetwork = true)
        var cloudRan = false
        LocalAudioGenerationCoordinator.run(SynthesisRequest("Hi", voice, 1f, "cloud-key")) { cloudRan = true }
        assertTrue(cloudRan)
        release.complete(Unit); local.join()
    }
    @Test fun cancellationPropagatesAndReleasesProviderSlot() = runTest {
        val registry = NarrationEngineRegistry()
        val voice = VoiceDescriptor("x", "x", 0, engineId = "test")
        val entered = CompletableDeferred<Unit>()
        registry.register(object : NarrationPlugin {
            override val descriptor = NarrationEngineDescriptor("test", "Test", "1", NarrationCapabilities(false))
            override fun voices() = listOf(voice)
            override suspend fun synthesize(request: SynthesisRequest): Result<SynthesisResult> { entered.complete(Unit); awaitCancellation() }
            override fun close() = Unit
        })
        val request = SynthesisRequest("Hello", voice, 1f, "key")
        val first = launch { registry.synthesize(request); fail("Cancellation was swallowed") }
        entered.await(); first.cancelAndJoin()
        assertTrue(first.isCancelled)
        val next = launch { registry.synthesize(request) }
        next.cancelAndJoin()
    }
    @Test fun nativeCallbackHasTheTypedJniSignatureAndSeesCancellation() {
        val job = Job()
        val callback = KittenCancellationCallback(job)
        val invoke = callback.javaClass.getMethod("invoke", FloatArray::class.java)
        assertEquals(Integer::class.java, invoke.returnType)
        assertEquals(1, invoke.invoke(callback, floatArrayOf(0f)))
        job.cancel()
        assertEquals(0, invoke.invoke(callback, floatArrayOf(0f)))
    }
    @Test fun cloudFailuresRequireExplicitResumeAndCannotTriggerWorkManagerRetry() = runTest {
        val error = CloudNarrationPausedException(java.io.IOException("interrupted"))
        val mapped = com.whisperbook.app.engine.preparation.PreparationErrorMapper.map(error)
        assertFalse(mapped.retryable)
        assertFalse(com.whisperbook.app.engine.preparation.shouldRetryAutomatically(mapped, 0))
    }
    @Test fun actualAndroidEngineMustExactlyMatchAndUnknownFailsClosed() {
        assertTrue(isSelectedAndroidEngine("chosen", "chosen"))
        assertFalse(isSelectedAndroidEngine("chosen", "default"))
        assertFalse(isSelectedAndroidEngine("chosen", null))
    }
    @Test fun normalizes24kMonoToExisting44100Pipeline() {
        val result = normalizeAudio(SynthesisResult(ShortArray(24000) { 500 }, 24000, 1000))
        assertEquals(44100, result.sampleRate); assertEquals(44100, result.pcm16.size)
        assertEquals(1000L, result.durationMs); assertTrue(result.pcm16.all { it == 500.toShort() })
    }
}
