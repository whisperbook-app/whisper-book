package com.whisperbook.app.engine.speech

import android.net.Uri
import androidx.room.Room
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.whisperbook.app.data.local.db.*
import com.whisperbook.app.domain.model.AppSettings
import com.whisperbook.app.engine.audio.AppPrivateAudioSegmentStore
import com.whisperbook.app.engine.export.FfmpegBookMp3Exporter
import com.whisperbook.app.integration.LocalPlaybackQueueSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.flowOf
import androidx.test.platform.app.InstrumentationRegistry
import com.whisperbook.app.WhisperbookApplication
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.engine.audio.Pcm16WavWriter
import com.whisperbook.app.engine.tts.PlatformTtsEngine
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpeechLibraryAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    @Test fun downloadableKittenInstallsAndNarratesThroughRegistry() = runBlocking {
        val library = (context.applicationContext as WhisperbookApplication).container.speechLibrary
        val model = library.state.value.models.first { it.name == "Kitten Nano" }
        if (model.installed && InstrumentationRegistry.getArguments().getString("reinstall") == "true") {
            library.remove(model.key)
            withTimeout(15_000) {
                while (library.state.value.models.first { it.key == model.key }.installed) delay(100)
            }
            while (library.state.value.busyKey != null) delay(100)
        }
        if (!library.state.value.models.first { it.key == model.key }.installed) {
            library.install(model.key)
            withTimeout(240_000) {
                while (!library.state.value.models.first { it.key == model.key }.installed) {
                    delay(200)
                    val state = library.state.value
                    check(state.busyKey != null || state.models.first { it.key == model.key }.installed) { state.message ?: "Installation stopped" }
                }
            }
        }
        library.refresh()
        val voices = library.registry.voices().filter { it.engineId == "sherpa-kitten" && it.available }
        assertEquals(8, voices.size)
        val output = File(context.noBackupFilesDir, "whisperbook/speech-test-evidence").apply { mkdirs() }
        for (voice in voices) {
            val started = System.nanoTime()
            val result = library.registry.synthesize(SynthesisRequest("A little voice can tell a wonderful story.", voice, 1f, "smoke-${voice.speakerIndex}")).getOrThrow()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            android.util.Log.i("WhisperbookSpeechTest", "voice=${voice.speakerIndex} elapsed_ms=$elapsedMs audio_ms=${result.durationMs} samples=${result.pcm16.size}")
            assertEquals(44_100, result.sampleRate)
            assertTrue(result.durationMs > 500)
            assertTrue(result.pcm16.any { kotlin.math.abs(it.toInt()) > 100 })
            Pcm16WavWriter.writeAtomic(File(output, "kitten-${voice.speakerIndex}.wav"), result.pcm16, result.sampleRate)

        }
        verifyBookPipeline(library)
        // The original model also remains loadable after the shared native runtime was changed.
        val original = library.registry.voices().first { it.id == "bella" }
        val result = library.registry.synthesize(SynthesisRequest("The original story continues.", original, 1f, "bundled-smoke")).getOrThrow()
        assertEquals(44100, result.sampleRate); assertTrue(result.pcm16.isNotEmpty())
    }
    private suspend fun verifyBookPipeline(library: SpeechLibrary) {
        val db = Room.inMemoryDatabaseBuilder(context, WhisperBookDatabase::class.java).build()
        val root = File(context.cacheDir, "kitten-book-test").apply { mkdirs() }
        val voices = library.registry.catalog().filter { it.engineId == "sherpa-kitten" && it.available }.take(2)
        try {
            db.bookDao().insert(BookEntity("kitten-book", "The Lantern", "Whisperbook test", "EPUB", null,
                null, null, null, "kitten-chapter", null, 0f, 0))
            db.chapterDao().insertAll(listOf(ChapterEntity("kitten-chapter", "kitten-book", 0, "A small beginning")))
            db.chapterPlanDao().initializeAllSelected("kitten-book", 0)
            db.storyCharacterDao().insertAll(listOf(
                StoryCharacterEntity("narrator", "kitten-book", "Narrator", "NARRATOR", 0),
                StoryCharacterEntity("traveler", "kitten-book", "Traveler", "ORANGE", 1)))
            db.passageDao().insertAll(listOf(
                PassageEntity("kitten-1", "kitten-chapter", 0, "The traveler carried a lantern.", "narrator", 1f, "narration-outside-dialogue:prose"),
                PassageEntity("kitten-2", "kitten-chapter", 1, "We will find our way home.", "traveler", 1f, "dialogue")))
            db.chapterVoiceAssignmentDao().upsertAll(voices.mapIndexed { i, voice ->
                ChapterVoiceAssignmentEntity("kitten-book", "kitten-chapter", if (i == 0) "narrator" else "traveler",
                    voice.id, requireNotNull(voice.modelVersion), 1f)
            })
            val generatedVoices = mutableListOf<String>()
            val recording = object : com.whisperbook.app.domain.LocalTtsEngine by library.registry {
                override suspend fun synthesize(request: SynthesisRequest): Result<com.whisperbook.app.domain.SynthesisResult> {
                    generatedVoices += request.voice.id
                    return library.registry.synthesize(request)
                }
            }
            val source = LocalPlaybackQueueSource(db, AppPrivateAudioSegmentStore(root), { recording },
                voices, "legacy-unused", 44_100, flowOf(AppSettings()), voiceCatalog = { voices })
            val counts = mutableListOf<Int>()
            val queue = source.loadProgressively("kitten-book", null) { _, done, _ -> counts += done }.getOrThrow()
            assertEquals(2, queue.segments.size)
            assertTrue(counts.contains(1)); assertTrue(counts.contains(2))
            assertEquals(listOf("Narrator", "Traveler"), queue.segments.map { it.speakerName })
            assertEquals(voices.map { it.id }, generatedVoices)
            withContext(Dispatchers.Main) {
                val player = ExoPlayer.Builder(context).build()
                try {
                    player.volume = 0f
                    player.setMediaItems(queue.segments.map { MediaItem.fromUri(Uri.fromFile(File(requireNotNull(it.audioSegment.path)))) })
                    player.prepare(); player.play()
                    withTimeout(30_000) { while (player.playbackState != Player.STATE_ENDED) {
                        check(player.playerError == null); delay(100)
                    } }
                } finally { player.release() }
            }
            // Simulates restart/removal/disabled provider: cached audiobook needs no engine at all.
            val cached = LocalPlaybackQueueSource(db, AppPrivateAudioSegmentStore(root), { error("Cached audio invoked synthesis") },
                voices.map { it.copy(available = false) }, "legacy-unused", 44_100)
            val replay = cached.load("kitten-book", null).getOrThrow()
            assertEquals(queue.segments.map { it.audioSegment.path }, replay.segments.map { it.audioSegment.path })
            val output = File(context.noBackupFilesDir, "whisperbook/speech-test-evidence/kitten-book.mp3")
            val export = FfmpegBookMp3Exporter(context, db, cached).export("kitten-book", Uri.fromFile(output)) {}
            assertEquals(1, export.chapterCount); assertTrue(export.bytesWritten > 1000)
            android.util.Log.i("WhisperbookSpeechTest", "book_pipeline=passed cast=2 media3=ended offline_cache=passed mp3_bytes=${export.bytesWritten}")
        } finally { db.close(); root.deleteRecursively() }
    }

    @Test fun incompatibleNativeModelDoesNotTerminateTheReader() = runBlocking {
        val raw = context.assets.open("model-catalogue/kitten-nano-en.json").bufferedReader().use { it.readText() }
        val pack = ModelPack.parse(raw.replace("\"id\": \"kitten-nano-en\"", "\"id\": \"invalid-test\""), com.whisperbook.app.BuildConfig.VERSION_CODE)
        val root = File(context.noBackupFilesDir, "whisperbook/model-packs/staging/${pack.key}").apply { mkdirs() }
        val client = KittenRuntimeClient(context)
        try {
            File(root, pack.resources.getValue("model")).writeText("invalid ONNX test data")
            File(root, pack.resources.getValue("tokens")).writeText("a 1")
            File(root, pack.resources.getValue("voices")).writeBytes(byteArrayOf(0))
            File(root, pack.resources.getValue("phonemizer")).mkdirs()
            val failed = withTimeout(45_000) { speechResult {
                client.generate(pack, root, SynthesisRequest("A public test.", pack.descriptors(true).first(), 1f, "invalid-test"))
            } }
            assertTrue(failed.isFailure)
            assertTrue((context.applicationContext as WhisperbookApplication).container.speechLibrary.registry.catalog().isNotEmpty())
        } finally { client.close(); root.deleteRecursively() }
    }

    @Test fun missingSelectedAndroidEngineCannotUseTheSystemDefault() = runBlocking {
        val engine = PlatformTtsEngine(context, "com.whisperbook.nonexistent.engine", "0")
        try {
            assertTrue(engine.warmUp().isFailure)
            assertTrue(engine.voices().isEmpty())
        } finally { engine.close() }
    }
    @Test fun credentialsAreEncryptedExcludedFromBackupAndForgettable() {
        // A clearly fake credential; no request is performed.
        val credentials = CloudCredentials(context)
        val provider = CloudProvider.OPENAI
        val existing = credentials.key(provider)
        if (existing != null) return // Never replace a user-configured credential in a device test.
        try {
            credentials.save(provider, "test-only-not-a-real-api-key", consent = true)
            assertTrue(credentials.enabled(provider))
            assertEquals("test-only-not-a-real-api-key", credentials.key(provider))
            val encrypted = File(context.noBackupFilesDir, "whisperbook/cloud/openai.key").readText()
            assertFalse(encrypted.contains("test-only"))
        } finally { credentials.disable(provider, removeKey = true) }
        assertNull(credentials.key(provider)); assertFalse(credentials.enabled(provider))
    }
}
