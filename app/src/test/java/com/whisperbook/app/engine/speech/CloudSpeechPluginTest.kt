package com.whisperbook.app.engine.speech

import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.engine.audio.Pcm16WavWriter
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CloudSpeechPluginTest {
    private class Settings : CloudSettings {
        var consent = true
        var attempts = 0
        var receivedMs = 0L
        override fun key(provider: CloudProvider) = "test-key-never-real"
        override fun enabled(provider: CloudProvider) = consent
        override fun recordAttempt(provider: CloudProvider, characters: Int) { attempts++ }
        override fun recordAudio(provider: CloudProvider, durationMs: Long) { receivedMs += durationMs }
    }
    @Test fun openAiContractUsesPinnedModelHeaderAuthenticationAndPcm() = runTest {
        val settings = Settings()
        var sent: SpeechHttpRequest? = null
        val plugin = CloudSpeechPlugin(CloudProvider.OPENAI, settings) {
            sent = it; SpeechHttpResponse(200, ByteArray(48_000))
        }
        val voice = plugin.voices().first()
        val audio = plugin.synthesize(SynthesisRequest("Test sentence", voice, 1.2f, "key")).getOrThrow()
        val request = requireNotNull(sent)
        val json = Json.parseToJsonElement(requireNotNull(request.body).toString(Charsets.UTF_8)).jsonObject
        assertEquals(CloudProvider.OPENAI.model, json.string("model"))
        assertEquals("pcm", json.string("response_format")); assertEquals("Test sentence", json.string("input"))
        assertEquals("Bearer test-key-never-real", request.headers["Authorization"])
        assertFalse(request.url.contains("test-key")); assertFalse(request.toString().contains("test-key"))
        assertEquals(24_000, audio.sampleRate); assertEquals(1_000L, settings.receivedMs)
    }
    @Test fun geminiUsesStatelessInteractionAndRejectsMissingOrWrongAudio() = runTest {
        val settings = Settings()
        val wav = Pcm16WavWriter.encode(ShortArray(240), 24000)
        var request: SpeechHttpRequest? = null
        val response = buildJsonObject {
            put("status", "completed")
            putJsonArray("steps") { addJsonObject {
                put("type", "model_output"); putJsonArray("content") { addJsonObject {
                    put("type", "audio"); put("mime_type", "audio/wav"); put("data", Base64.getEncoder().encodeToString(wav))
                } }
            } }
        }.toString().toByteArray()
        val plugin = CloudSpeechPlugin(CloudProvider.GEMINI, settings) { request = it; SpeechHttpResponse(200, response) }
        val audio = plugin.synthesize(SynthesisRequest("Test sentence", plugin.voices().first(), 1f, "key")).getOrThrow()
        assertEquals(240, audio.pcm16.size)
        val json = Json.parseToJsonElement(requireNotNull(request?.body).toString(Charsets.UTF_8)).jsonObject
        assertEquals(false, json["store"]?.jsonPrimitive?.boolean)
        assertEquals("audio/wav", json.getValue("response_format").jsonObject.string("mime_type"))
        assertEquals("2026-05-20", request?.headers?.get("Api-Revision"))
        val invalid = CloudSpeechPlugin(CloudProvider.GEMINI, settings) { SpeechHttpResponse(200, "{\"status\":\"failed\"}".toByteArray()) }
        val error = invalid.synthesize(SynthesisRequest("Test", invalid.voices().first(), 1f, "key")).exceptionOrNull() as CloudSpeechException
        assertEquals(CloudSpeechException.Kind.INVALID_AUDIO, error.kind)
    }
    @Test fun disabledProviderMakesNoRequest() = runTest {
        val settings = Settings().apply { consent = false }
        val plugin = CloudSpeechPlugin(CloudProvider.OPENAI, settings) { fail("No consent"); error("unreachable") }
        assertTrue(plugin.synthesize(SynthesisRequest("Secret book", plugin.voices().first(), 1f, "key")).isFailure)
        assertEquals(0, settings.attempts)
    }
    @Test fun boundedRateLimitRetryHonorsRetryAfterButQuotaAndServerFailureDoNotRetry() = runTest {
        val settings = Settings()
        val plugin = CloudSpeechPlugin(CloudProvider.OPENAI, settings) {
            if (settings.attempts < 3) SpeechHttpResponse(429, "rate_limit".toByteArray(), 2) else SpeechHttpResponse(200, byteArrayOf(1, 0))
        }
        plugin.synthesize(SynthesisRequest("Test", plugin.voices().first(), 1f, "key")).getOrThrow()
        assertEquals(3, settings.attempts)
        for ((status, body, kind) in listOf(Triple(429, "insufficient_quota", CloudSpeechException.Kind.QUOTA), Triple(503, "provider echoed Secret book test-key", CloudSpeechException.Kind.UNAVAILABLE))) {
            settings.attempts = 0
            val failing = CloudSpeechPlugin(CloudProvider.OPENAI, settings) { SpeechHttpResponse(status, body.toByteArray()) }
            val error = failing.synthesize(SynthesisRequest("Secret book", failing.voices().first(), 1f, "key")).exceptionOrNull() as CloudSpeechException
            assertEquals(kind, error.kind); assertEquals(1, settings.attempts)
            assertFalse(error.message.orEmpty().contains("Secret book")); assertFalse(error.message.orEmpty().contains("test-key"))
        }
    }
    @Test fun cancellationStopsRequestWithoutRetryAndRevocationCancelsActiveWork() = runTest {
        val settings = Settings()
        val started = CompletableDeferred<Unit>()
        val plugin = CloudSpeechPlugin(CloudProvider.OPENAI, settings) { started.complete(Unit); awaitCancellation() }
        val job = launch { plugin.synthesize(SynthesisRequest("Test", plugin.voices().first(), 1f, "key")); fail("Cancellation swallowed") }
        started.await(); plugin.cancelRequests(); job.join()
        assertTrue(job.isCancelled); assertEquals(1, settings.attempts)
    }
}
