package com.whisperbook.app.integration

import com.whisperbook.app.data.local.db.AudioSegmentEntity
import com.whisperbook.app.data.local.db.StoryCharacterEntity
import com.whisperbook.app.data.local.db.WhisperBookDatabase
import com.whisperbook.app.data.local.db.toDomain
import com.whisperbook.app.data.local.db.toEntity
import com.whisperbook.app.domain.LocalTtsEngine
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.model.AudioSegment
import com.whisperbook.app.domain.model.AudioSegmentState
import com.whisperbook.app.domain.model.AppSettings
import com.whisperbook.app.domain.model.CharacterVoiceAssignment
import com.whisperbook.app.domain.model.VoiceDescriptor
import com.whisperbook.app.engine.audio.AppPrivateAudioSegmentStore
import com.whisperbook.app.engine.audio.LocalAudioGenerationCoordinator
import com.whisperbook.app.engine.audio.NarrationSynthesisPlanner
import com.whisperbook.app.engine.tts.SherpaKittenTtsEngine
import com.whisperbook.app.playback.PlayableSegment
import com.whisperbook.app.playback.PlaybackChapterQueue
import com.whisperbook.app.playback.PlaybackQueueSource
import java.io.File
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext

/**
 * Resolves a Media3 queue entirely from local storage and fills any missing chapter audio on demand.
 * This makes every prepared chapter playable even when WorkManager only prefetched its opening.
 */
class LocalPlaybackQueueSource(
    private val database: WhisperBookDatabase,
    private val audioStore: AppPrivateAudioSegmentStore,
    private val ttsEngineFactory: () -> LocalTtsEngine,
    private val voices: List<VoiceDescriptor> = SherpaKittenTtsEngine.KITTEN_VOICES,
    private val modelVersion: String = SherpaKittenTtsEngine.MODEL_VERSION,
    private val expectedSampleRate: Int = SherpaKittenTtsEngine.EXPECTED_SAMPLE_RATE,
    private val settingsFlow: Flow<AppSettings> = flowOf(AppSettings()),
    private val awaitNarrationProfiles: suspend () -> Unit = {},
    private val voiceCatalog: () -> List<VoiceDescriptor> = { voices },
) : PlaybackQueueSource {
    override suspend fun load(bookId: String, chapterId: String?): Result<PlaybackChapterQueue> =
        withContext(Dispatchers.IO) {
            try {
                Result.success(buildQueue(bookId, chapterId))
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                Result.failure(failure)
            }
        }

    override suspend fun loadProgressively(
        bookId: String,
        chapterId: String?,
        onProgress: suspend (
            readyQueue: PlaybackChapterQueue?,
            completedSegments: Int,
            totalSegments: Int,
        ) -> Unit,
    ): Result<PlaybackChapterQueue> = withContext(Dispatchers.IO) {
        try {
            Result.success(buildQueue(bookId, chapterId, onProgress))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            Result.failure(failure)
        }
    }

    override suspend fun loadNext(
        bookId: String,
        chapterId: String,
    ): Result<PlaybackChapterQueue?> = withContext(Dispatchers.IO) {
        try {
            val chapterPlanDao = database.chapterPlanDao()
            val chapters = chapterPlanDao.getSelectedChapterHeaders(bookId)
            val currentIndex = chapters.indexOfFirst { it.id == chapterId }
            val nextChapterId = if (currentIndex >= 0) {
                chapters.getOrNull(currentIndex + 1)?.id
            } else {
                chapterPlanDao.getCustomPosition(bookId, chapterId)
                    ?.let { position -> chapterPlanDao.getFirstSelectedAfter(bookId, position)?.id }
            }
            Result.success(nextChapterId?.let { buildQueue(bookId, it) })
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            Result.failure(failure)
        }
    }

    private suspend fun buildQueue(
        bookId: String,
        requestedChapterId: String?,
        onProgress: (suspend (PlaybackChapterQueue?, Int, Int) -> Unit)? = null,
    ): PlaybackChapterQueue {
        awaitNarrationProfiles()
        val book = database.bookDao().getById(bookId)
            ?: error("This book is no longer in the library")
        val expectedProfileRevision = book.narrationProfileRevision
        check(book.narrationProfileSeeded && expectedProfileRevision >= 0) {
            "This book's narration profile is still being migrated"
        }
        val chapterPlanDao = database.chapterPlanDao()
        val chapters = chapterPlanDao.getSelectedChapterHeaders(bookId)
        check(chapters.isNotEmpty()) { "Select at least one chapter before listening" }
        val checkpoint = database.playbackCheckpointDao().getForBook(bookId)
        val preferredChapterId = requestedChapterId ?: book.currentChapterId ?: checkpoint?.chapterId
        val chapterHeader = preferredChapterId
            ?.let { id -> chapters.firstOrNull { it.id == id } }
            ?: preferredChapterId
                ?.let { id -> chapterPlanDao.getCustomPosition(bookId, id) }
                ?.let { position -> chapterPlanDao.getFirstSelectedAfter(bookId, position) }
            ?: chapters.first()
        val chapter = database.chapterDao().getById(chapterHeader.id)
            ?: error("This chapter is no longer available")
        val passages = chapter.passages.sortedBy { it.ordinal }
        check(passages.isNotEmpty()) { "This chapter has no readable passages" }
        check(passages.all { it.attributionRule != UNATTRIBUTED_RULE }) {
            "This chapter's voices are still being prepared"
        }

        val characters = database.storyCharacterDao().getEntitiesForBook(bookId).associateBy { it.id }
        check(passages.all { it.speakerId in characters }) {
            "This chapter's character catalog is still being prepared"
        }
        val characterNames = characters.mapValues { it.value.displayName }
        val sourcePassages = passages.map { passage ->
            SourcePassage(
                passageId = passage.id,
                text = passage.text,
                speakerId = passage.speakerId,
            )
        }
        check(sourcePassages.isNotEmpty()) { "This chapter has no narratable passages" }
        val settings = settingsFlow.first()
        val resolvedVoices = resolveVoices(
            bookId = bookId,
            chapterId = chapterHeader.id,
            speakerIds = sourcePassages.map(SourcePassage::speakerId).distinct(),
            characters = characters,
        )
        val resolvedPassages = sourcePassages.flatMap { passage ->
            val resolvedVoice = resolvedVoices.getValue(passage.speakerId)
            NarrationSynthesisPlanner.plan(
                passageId = passage.passageId,
                text = passage.text,
                voice = resolvedVoice.voice,
                speed = resolvedVoice.assignment.speed,
                modelVersion = resolvedVoice.assignment.modelVersion,
                sampleRate = expectedSampleRate,
                languageCode = book.narrationLanguageCode,
                maxChars = settings.narrationChunkChars,
            ).map { unit ->
                ResolvedPassage(
                    queued = QueuedPassage(
                        sourcePassageId = passage.passageId,
                        passageId = unit.passageId,
                        speakerId = passage.speakerId,
                    ),
                    request = unit.request,
                )
            }
        }
        check(resolvedPassages.isNotEmpty()) { "This chapter has no narratable passages" }
        val persistedSegments = resolvedPassages
            .chunked(SQL_QUERY_BATCH_SIZE)
            .flatMap { batch -> database.audioSegmentDao().findByCacheKeys(batch.map { it.request.cacheKey }) }
            .associateBy(AudioSegmentEntity::cacheKey)
        val chapterCheckpoint = checkpoint?.takeIf { it.chapterId == chapterHeader.id }
        val resumeTarget = resolvePlaybackResumeTarget(
            checkpoint = chapterCheckpoint?.let { saved ->
                SavedPlaybackResume(
                    passageId = saved.passageId,
                    segmentId = saved.segmentId,
                    segmentPositionMs = saved.segmentPositionMs,
                )
            },
            currentPassageId = book.currentPassageId,
            plannedSegments = resolvedPassages.map { passage ->
                PlannedPlaybackSegment(
                    passageId = passage.queued.passageId,
                    sourcePassageId = passage.queued.sourcePassageId,
                    segmentId = passage.request.cacheKey,
                )
            },
        )
        val queueSnapshot: (List<PlayableSegment>) -> PlaybackChapterQueue = { readySegments ->
            val resumeSegment = readySegments.firstOrNull { segment ->
                segment.passageId == resumeTarget.passageId &&
                    segment.audioSegment.id == resumeTarget.segmentId
            }
            PlaybackChapterQueue(
                bookId = bookId,
                chapterId = chapterHeader.id,
                bookTitle = book.title,
                chapterTitle = chapterHeader.title,
                segments = readySegments,
                startPassageId = resumeTarget.passageId,
                // Reuse an offset only for the exact cached segment it was recorded against.
                // Older checkpoints used larger chunks and must restart at the mapped microsegment.
                startSegmentPositionMs = resumeSegment?.let { resumeTarget.segmentPositionMs } ?: 0L,
            )
        }
        onProgress?.invoke(null, 0, resolvedPassages.size)
        var engine: LocalTtsEngine? = null
        try {
            val segments = ArrayList<PlayableSegment>(resolvedPassages.size)
            resolvedPassages.forEachIndexed { passageOrdinal, passage ->
                requireNarrationProfileRevision(bookId, expectedProfileRevision)
                val ready = resolvePassageAudio(
                    bookId = bookId,
                    expectedProfileRevision = expectedProfileRevision,
                    passage = passage,
                    persisted = persistedSegments[passage.request.cacheKey],
                    engineProvider = {
                        engine ?: ttsEngineFactory().also {
                            it.warmUp().getOrThrow()
                            engine = it
                        }
                    },
                )
                requireNarrationProfileRevision(bookId, expectedProfileRevision)
                segments += PlayableSegment(
                    passageId = passage.queued.passageId,
                    passageOrdinal = passageOrdinal,
                    speakerName = characterNames[passage.queued.speakerId] ?: "Narrator",
                    audioSegment = ready,
                )
                val startPassageIsReady = resumeTarget.passageId == null ||
                    segments.any { it.passageId == resumeTarget.passageId }
                onProgress?.invoke(
                    queueSnapshot(segments.toList()).takeIf { startPassageIsReady },
                    segments.size,
                    resolvedPassages.size,
                )
            }
            return queueSnapshot(segments)
        } finally {
            engine?.close()
        }
    }

    private suspend fun resolveVoices(
        bookId: String,
        chapterId: String,
        speakerIds: List<String>,
        characters: Map<String, StoryCharacterEntity>,
    ): Map<String, ResolvedVoice> {
        val voices = voiceCatalog()
        check(voices.isNotEmpty()) { "No embedded voices are available" }
        check(characters.values.all { it.bookId == bookId }) {
            "This chapter references a character outside its book"
        }
        val chapterAssignments = database.chapterVoiceAssignmentDao()
            .getForChapter(bookId, chapterId)
            .associate { assignment -> assignment.characterId to assignment.toDomain() }
        check(chapterAssignments.keys.containsAll(speakerIds)) {
            "This chapter's complete voice set is still being prepared"
        }
        return speakerIds.associateWith { speakerId ->
            val assignment = chapterAssignments.getValue(speakerId)
            val voice = voices.firstOrNull { it.id == assignment.voiceId }
                ?: error("An assigned local voice is unavailable")
            ResolvedVoice(voice, assignment)
        }
    }

    private suspend fun resolvePassageAudio(
        bookId: String,
        expectedProfileRevision: Long,
        passage: ResolvedPassage,
        persisted: AudioSegmentEntity?,
        engineProvider: suspend () -> LocalTtsEngine,
    ): AudioSegment {
        requireNarrationProfileRevision(bookId, expectedProfileRevision)
        val cacheKey = passage.request.cacheKey
        persisted
            ?.takeIf { it.state == AudioSegmentState.READY.name }
            ?.toDomain()
            ?.takeIf { it.path?.let(::File)?.isFile == true }
            ?.let { return it }
        return LocalAudioGenerationCoordinator.run(passage.request) {
            requireNarrationProfileRevision(bookId, expectedProfileRevision)
            val completed = database.audioSegmentDao().findByCacheKey(cacheKey)
                ?.takeIf { it.state == AudioSegmentState.READY.name }
                ?.toDomain()
                ?.takeIf { it.path?.let(::File)?.isFile == true }
                ?: audioStore.find(cacheKey)
                    ?.takeIf { it.path?.let(::File)?.isFile == true }
            if (completed != null) {
                requireNarrationProfileRevision(bookId, expectedProfileRevision)
                database.audioSegmentDao().upsert(completed.toEntity())
                return@run completed
            }
            try {
                requireNarrationProfileRevision(bookId, expectedProfileRevision)
                database.audioSegmentDao().upsert(
                    AudioSegmentEntity(
                        id = cacheKey,
                        passageId = passage.queued.sourcePassageId,
                        cacheKey = cacheKey,
                        state = AudioSegmentState.GENERATING.name,
                        path = null,
                        durationMs = 0L,
                        sampleRate = expectedSampleRate,
                    ),
                )
                val engine = engineProvider()
                val result = engine.synthesize(passage.request).getOrThrow()
                check(result.sampleRate == expectedSampleRate) {
                    "The embedded voice returned an unexpected sample rate"
                }
                requireNarrationProfileRevision(bookId, expectedProfileRevision)
                audioStore.writeForPassage(
                    passage.queued.sourcePassageId,
                    passage.queued.speakerId,
                    passage.request,
                    result,
                )
                    .also {
                        requireNarrationProfileRevision(bookId, expectedProfileRevision)
                        database.audioSegmentDao().upsert(it.toEntity())
                    }
            } catch (cancellation: CancellationException) {
                // A newer chapter selection canceled this request. Do not present that intentional
                // interruption as a synthesis failure. Reset only our unfinished row so a later
                // request can resume it without carrying a permanently GENERATING state.
                withContext(NonCancellable) {
                    database.audioSegmentDao().findByCacheKey(cacheKey)
                        ?.takeIf { it.state == AudioSegmentState.GENERATING.name }
                        ?.let {
                            database.audioSegmentDao().updateState(
                                cacheKey,
                                AudioSegmentState.PENDING.name,
                                null,
                            )
                        }
                }
                throw cancellation
            } catch (failure: Throwable) {
                database.audioSegmentDao().updateState(cacheKey, AudioSegmentState.FAILED.name, null)
                if (passage.request.voice.requiresNetwork) throw com.whisperbook.app.engine.speech.CloudNarrationPausedException(failure)
                throw failure
            }
        }
    }

    private suspend fun requireNarrationProfileRevision(bookId: String, expectedRevision: Long) {
        val actualRevision = database.bookDao().getById(bookId)?.narrationProfileRevision
        if (actualRevision != expectedRevision) {
            throw CancellationException("The book narration profile changed during audio generation")
        }
    }

    private data class QueuedPassage(
        val sourcePassageId: String,
        val passageId: String,
        val speakerId: String,
    )

    private data class SourcePassage(
        val passageId: String,
        val text: String,
        val speakerId: String,
    )

    private data class ResolvedVoice(
        val voice: VoiceDescriptor,
        val assignment: CharacterVoiceAssignment,
    )

    private data class ResolvedPassage(
        val queued: QueuedPassage,
        val request: SynthesisRequest,
    )

    private companion object {
        const val SQL_QUERY_BATCH_SIZE = 900
        const val UNATTRIBUTED_RULE = "preparation-unattributed"
    }
}
