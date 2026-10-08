package com.whisperbook.app.data.local.db

import android.net.Uri
import com.whisperbook.app.domain.model.AudioSegment
import com.whisperbook.app.domain.model.AudioSegmentState
import com.whisperbook.app.domain.model.Book
import com.whisperbook.app.domain.model.BookFormat
import com.whisperbook.app.domain.model.Chapter
import com.whisperbook.app.domain.model.ChapterPlanEntry
import com.whisperbook.app.domain.model.CharacterColorRole
import com.whisperbook.app.domain.model.CharacterAgeGroup
import com.whisperbook.app.domain.model.CharacterGender
import com.whisperbook.app.domain.model.CharacterVoiceAssignment
import com.whisperbook.app.domain.model.NarrationPerspective
import com.whisperbook.app.domain.model.Passage
import com.whisperbook.app.domain.model.PlaybackCursor
import com.whisperbook.app.domain.model.PreparationStage
import com.whisperbook.app.domain.model.PreparationRunState
import com.whisperbook.app.domain.model.PreparationState
import com.whisperbook.app.domain.NarrationTextChunker
import com.whisperbook.app.domain.model.NarrationProfile
import com.whisperbook.app.domain.model.StoryCharacter
import com.whisperbook.app.domain.model.VoicePace
import com.whisperbook.app.domain.model.pausesFromColumns

fun BookAggregate.toDomain(): Book {
    val preparation = preparationJobs.firstOrNull()?.toDomain()
        ?: PreparationState(
            stage = PreparationStage.COPY_AND_VALIDATE,
            message = "Waiting to prepare",
        )
    return Book(
        id = book.id,
        title = book.title,
        author = book.author,
        format = enumValueOrDefault(book.format, BookFormat.EPUB),
        sourceUri = book.sourceUri?.takeIf(String::isNotBlank)?.let(Uri::parse),
        privateSourcePath = book.privateSourcePath,
        coverPath = book.coverPath,
        preparation = preparation,
        currentChapterId = book.currentChapterId,
        currentPassageId = book.currentPassageId,
        progressFraction = book.progressFraction.normalized(default = 0f, minimum = 0f, maximum = 1f),
        lastOpenedAtEpochMs = book.lastOpenedAtEpochMs,
        chapterCount = chapterCount.coerceAtLeast(0),
        currentChapterOrdinal = currentChapterOrdinal?.coerceAtLeast(0),
        narrationLanguageCode = book.narrationLanguageCode,
        narrationProfileRevision = book.narrationProfileRevision.coerceAtLeast(0L),
        narrationProfileSeeded = book.narrationProfileSeeded,
        preferredNarratorVoiceId = book.preferredNarratorVoiceId,
        narrationSetupConfirmed = book.narrationSetupConfirmed,
        storyReviewConfirmed = book.storyReviewConfirmed,
        voicePace = VoicePace.snap(book.voicePace),
        phrasingChars = NarrationTextChunker.normalizeMaxChars(book.phrasingChars),
        pauses = pausesFromColumns(book.clausePauseMs, book.sentencePauseMs),
    )
}

fun BookEntity.toNarrationProfile(): NarrationProfile = NarrationProfile(
    languageCode = narrationLanguageCode,
    narratorVoiceId = preferredNarratorVoiceId,
    voicePace = VoicePace.snap(voicePace),
    phrasingChars = NarrationTextChunker.normalizeMaxChars(phrasingChars),
    pauses = pausesFromColumns(clausePauseMs, sentencePauseMs),
)

fun Book.toEntity(sourceSha256: String? = null): BookEntity = BookEntity(
    id = id,
    title = title,
    author = author,
    format = format.name,
    sourceUri = sourceUri?.toString(),
    privateSourcePath = privateSourcePath,
    sourceSha256 = sourceSha256,
    coverPath = coverPath,
    currentChapterId = currentChapterId,
    currentPassageId = currentPassageId,
    progressFraction = progressFraction.normalized(default = 0f, minimum = 0f, maximum = 1f),
    lastOpenedAtEpochMs = lastOpenedAtEpochMs,
    narrationLanguageCode = narrationLanguageCode,
    narrationProfileRevision = narrationProfileRevision,
    narrationProfileSeeded = narrationProfileSeeded,
    preferredNarratorVoiceId = preferredNarratorVoiceId,
    narrationSetupConfirmed = narrationSetupConfirmed,
    storyReviewConfirmed = storyReviewConfirmed,
    voicePace = voicePace,
    phrasingChars = phrasingChars,
    clausePauseMs = pauses?.clauseMs,
    sentencePauseMs = pauses?.sentenceMs,
)

fun PreparationJobEntity.toDomain(): PreparationState = PreparationState(
    stage = enumValueOrDefault(stage, PreparationStage.COPY_AND_VALIDATE),
    completedUnits = completedUnits.coerceAtLeast(0),
    totalUnits = totalUnits.coerceAtLeast(0),
    progressFraction = progressFraction.normalized(default = 0f, minimum = 0f, maximum = 1f),
    message = message,
    retryable = retryable,
    runState = enumValueOrDefault(runState, PreparationRunState.RUNNING),
    chapterPlanConfirmed = chapterPlanConfirmed,
    planRevision = planRevision.coerceAtLeast(0L),
    activeChapterId = activeChapterId,
)

fun PreparationState.toEntity(
    bookId: String,
    attemptCount: Int = 0,
    updatedAtEpochMs: Long,
): PreparationJobEntity = PreparationJobEntity(
    bookId = bookId,
    stage = stage.name,
    completedUnits = completedUnits.coerceAtLeast(0),
    totalUnits = totalUnits.coerceAtLeast(0),
    progressFraction = progressFraction.normalized(default = 0f, minimum = 0f, maximum = 1f),
    message = message,
    retryable = retryable,
    runState = runState.name,
    chapterPlanConfirmed = chapterPlanConfirmed,
    planRevision = planRevision.coerceAtLeast(0L),
    activeChapterId = activeChapterId,
    attemptCount = attemptCount.coerceAtLeast(0),
    updatedAtEpochMs = updatedAtEpochMs,
)

fun ChapterAggregate.toDomain(): Chapter {
    val mappedPassages = passages.sortedBy(PassageEntity::ordinal).map(PassageEntity::toDomain)
    return Chapter(
        id = chapter.id,
        bookId = chapter.bookId,
        ordinal = chapter.ordinal,
        title = chapter.title,
        passages = mappedPassages,
        passageCount = mappedPassages.size,
        unattributedPassageCount = mappedPassages.count { passage ->
            passage.attributionRule == PREPARATION_UNATTRIBUTED_RULE
        },
    )
}

fun ChapterHeaderProjection.toDomain(): Chapter = Chapter(
    id = chapter.id,
    bookId = chapter.bookId,
    ordinal = chapter.ordinal,
    title = chapter.title,
    passages = emptyList(),
    passageCount = passageCount.coerceAtLeast(0),
    unattributedPassageCount = unattributedPassageCount.coerceAtLeast(0),
)

fun ChapterPlanProjection.toDomain(): ChapterPlanEntry = ChapterPlanEntry(
    chapter = Chapter(
        id = chapterId,
        bookId = bookId,
        ordinal = ordinal,
        title = title,
        passages = emptyList(),
        passageCount = passageCount.coerceAtLeast(0),
        unattributedPassageCount = unattributedPassageCount.coerceAtLeast(0),
    ),
    isSelected = isSelected,
    customPosition = customPosition.coerceAtLeast(0),
)

fun ChapterEntity.toHeaderDomain(): Chapter = Chapter(
    id = id,
    bookId = bookId,
    ordinal = ordinal,
    title = title,
)

fun Chapter.toEntity(): ChapterEntity = ChapterEntity(
    id = id,
    bookId = bookId,
    ordinal = ordinal,
    title = title,
)

fun PassageEntity.toDomain(): Passage = Passage(
    id = id,
    chapterId = chapterId,
    ordinal = ordinal,
    text = text,
    speakerId = speakerId,
    confidence = confidence.normalized(default = 0f, minimum = 0f, maximum = 1f),
    attributionRule = attributionRule,
)

fun Passage.toEntity(): PassageEntity = PassageEntity(
    id = id,
    chapterId = chapterId,
    ordinal = ordinal,
    text = text,
    speakerId = speakerId,
    confidence = confidence.normalized(default = 0f, minimum = 0f, maximum = 1f),
    attributionRule = attributionRule,
)

fun CharacterAggregate.toDomain(): StoryCharacter = character.toDomain(
    aliases = aliases.map(CharacterAliasEntity::alias).sorted().toSet(),
)

fun StoryCharacterEntity.toDomain(aliases: Set<String> = emptySet()): StoryCharacter = StoryCharacter(
    id = id,
    bookId = bookId,
    displayName = displayName,
    aliases = aliases,
    colorRole = enumValueOrDefault(colorRole, CharacterColorRole.BLUE),
    dialogueLineCount = dialogueLineCount.coerceAtLeast(0),
    gender = enumValueOrDefault(gender, CharacterGender.UNKNOWN),
    genderConfidence = genderConfidence.normalized(default = 0f, minimum = 0f, maximum = 1f),
    ageGroup = enumValueOrDefault(ageGroup, CharacterAgeGroup.UNKNOWN),
    ageConfidence = ageConfidence.normalized(default = 0f, minimum = 0f, maximum = 1f),
    narrationPerspective = enumValueOrDefault(narrationPerspective, NarrationPerspective.UNKNOWN),
    perspectiveConfidence = perspectiveConfidence.normalized(default = 0f, minimum = 0f, maximum = 1f),
    narratorIdentity = narratorIdentity?.trim()?.takeIf(String::isNotBlank),
)

fun StoryCharacter.toEntity(): StoryCharacterEntity = StoryCharacterEntity(
    id = id,
    bookId = bookId,
    displayName = displayName,
    colorRole = colorRole.name,
    dialogueLineCount = dialogueLineCount.coerceAtLeast(0),
    gender = gender.name,
    genderConfidence = genderConfidence.normalized(default = 0f, minimum = 0f, maximum = 1f),
    ageGroup = ageGroup.name,
    ageConfidence = ageConfidence.normalized(default = 0f, minimum = 0f, maximum = 1f),
    narrationPerspective = narrationPerspective.name,
    perspectiveConfidence = perspectiveConfidence.normalized(default = 0f, minimum = 0f, maximum = 1f),
    narratorIdentity = narratorIdentity?.trim()?.takeIf(String::isNotBlank),
)

fun StoryCharacter.toAliasEntities(): List<CharacterAliasEntity> = aliases
    .filter(String::isNotBlank)
    .distinct()
    .sorted()
    .map { alias -> CharacterAliasEntity(characterId = id, alias = alias) }

fun VoiceAssignmentEntity.toDomain(): CharacterVoiceAssignment = CharacterVoiceAssignment(
    characterId = characterId,
    voiceId = voiceId,
    modelVersion = modelVersion,
    speed = speed.normalized(default = 1f, minimum = MIN_SPEAKING_SPEED, maximum = MAX_SPEAKING_SPEED),
)

fun CharacterVoiceAssignment.toEntity(): VoiceAssignmentEntity = VoiceAssignmentEntity(
    characterId = characterId,
    voiceId = voiceId,
    modelVersion = modelVersion,
    speed = speed.normalized(default = 1f, minimum = MIN_SPEAKING_SPEED, maximum = MAX_SPEAKING_SPEED),
)

fun ChapterVoiceAssignmentEntity.toDomain(): CharacterVoiceAssignment = CharacterVoiceAssignment(
    characterId = characterId,
    voiceId = voiceId,
    modelVersion = modelVersion,
    speed = speed.normalized(default = 1f, minimum = MIN_SPEAKING_SPEED, maximum = MAX_SPEAKING_SPEED),
)

fun CharacterVoiceAssignment.toChapterEntity(bookId: String, chapterId: String): ChapterVoiceAssignmentEntity =
    ChapterVoiceAssignmentEntity(
        bookId = bookId,
        chapterId = chapterId,
        characterId = characterId,
        voiceId = voiceId,
        modelVersion = modelVersion,
        speed = speed.normalized(default = 1f, minimum = MIN_SPEAKING_SPEED, maximum = MAX_SPEAKING_SPEED),
    )

fun AudioSegmentEntity.toDomain(): AudioSegment = AudioSegment(
    id = id,
    passageId = passageId,
    cacheKey = cacheKey,
    state = enumValueOrDefault(state, AudioSegmentState.PENDING),
    path = path,
    durationMs = durationMs.coerceAtLeast(0L),
    sampleRate = sampleRate.coerceAtLeast(1),
)

fun AudioSegment.toEntity(): AudioSegmentEntity = AudioSegmentEntity(
    id = id,
    passageId = passageId,
    cacheKey = cacheKey,
    state = state.name,
    path = path,
    durationMs = durationMs.coerceAtLeast(0L),
    sampleRate = sampleRate.coerceAtLeast(1),
)

fun PlaybackCheckpointEntity.toDomain(): PlaybackCursor = PlaybackCursor(
    bookId = bookId,
    chapterId = chapterId,
    passageId = passageId,
    segmentId = segmentId,
    segmentPositionMs = segmentPositionMs.coerceAtLeast(0L),
    chapterPositionMs = chapterPositionMs.coerceAtLeast(0L),
    chapterDurationMs = chapterDurationMs.coerceAtLeast(0L),
    isPlaying = isPlaying,
    speed = speed.normalized(default = 1f, minimum = MIN_SPEAKING_SPEED, maximum = MAX_SPEAKING_SPEED),
)

fun PlaybackCursor.toEntity(updatedAtEpochMs: Long): PlaybackCheckpointEntity =
    PlaybackCheckpointEntity(
        bookId = bookId,
        chapterId = chapterId,
        passageId = passageId,
        segmentId = segmentId,
        segmentPositionMs = segmentPositionMs.coerceAtLeast(0L),
        chapterPositionMs = chapterPositionMs.coerceAtLeast(0L),
        chapterDurationMs = chapterDurationMs.coerceAtLeast(0L),
        isPlaying = isPlaying,
        speed = speed.normalized(default = 1f, minimum = MIN_SPEAKING_SPEED, maximum = MAX_SPEAKING_SPEED),
        updatedAtEpochMs = updatedAtEpochMs,
    )

private inline fun <reified T : Enum<T>> enumValueOrDefault(value: String, default: T): T =
    enumValues<T>().firstOrNull { candidate -> candidate.name == value } ?: default

private fun Float.normalized(default: Float, minimum: Float, maximum: Float): Float =
    if (isFinite()) coerceIn(minimum, maximum) else default

private const val PREPARATION_UNATTRIBUTED_RULE = "preparation-unattributed"

private const val MIN_SPEAKING_SPEED = 0.5f
private const val MAX_SPEAKING_SPEED = 2f
