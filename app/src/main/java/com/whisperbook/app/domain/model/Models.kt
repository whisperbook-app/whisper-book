package com.whisperbook.app.domain.model

import android.net.Uri
import androidx.compose.runtime.Immutable
import com.whisperbook.app.domain.NarrationTextChunker

@Immutable
data class Book(
    val id: String,
    val title: String,
    val author: String?,
    val format: BookFormat,
    val sourceUri: Uri?,
    val privateSourcePath: String?,
    val coverPath: String?,
    val preparation: PreparationState,
    val currentChapterId: String?,
    val currentPassageId: String?,
    val progressFraction: Float,
    val lastOpenedAtEpochMs: Long,
    val chapterCount: Int = 0,
    val currentChapterOrdinal: Int? = null,
    val narrationLanguageCode: String = NarrationLanguage.ENGLISH.code,
    val narrationProfileRevision: Long = 0L,
    val narrationProfileSeeded: Boolean = true,
    val preferredNarratorVoiceId: String? = null,
    val narrationSetupConfirmed: Boolean = true,
    /** False only between whole-book attribution and the listener's story review. */
    val storyReviewConfirmed: Boolean = true,
    val voicePace: Float = VoicePace.DEFAULT,
    val phrasingChars: Int = NarrationTextChunker.TARGET_CHARS,
    /** Null = Automatic pauses. */
    val pauses: PauseProfile? = null,
) {
    val narrationProfile: NarrationProfile
        get() = NarrationProfile(narrationLanguageCode, preferredNarratorVoiceId, voicePace, phrasingChars, pauses)
}

enum class BookFormat { PDF, EPUB }

@Immutable
data class Chapter(
    val id: String,
    val bookId: String,
    val ordinal: Int,
    val title: String,
    val passages: List<Passage> = emptyList(),
    val passageCount: Int = passages.size,
    val unattributedPassageCount: Int = passages.count { passage ->
        passage.attributionRule == PREPARATION_UNATTRIBUTED_RULE
    },
) {
    val isAttributed: Boolean
        get() = passageCount > 0 && unattributedPassageCount == 0
}

/** A parsed chapter together with its durable, book-scoped listening-plan state. */
@Immutable
data class ChapterPlanEntry(
    val chapter: Chapter,
    val isSelected: Boolean,
    val customPosition: Int,
) {
    init {
        require(customPosition >= 0) { "Chapter plan positions must be non-negative" }
    }
}

@Immutable
data class Passage(
    val id: String,
    val chapterId: String,
    val ordinal: Int,
    val text: String,
    val speakerId: String,
    val confidence: Float,
    val attributionRule: String,
)

private const val PREPARATION_UNATTRIBUTED_RULE = "preparation-unattributed"

@Immutable
data class StoryCharacter(
    val id: String,
    val bookId: String,
    val displayName: String,
    val aliases: Set<String>,
    val colorRole: CharacterColorRole,
    val dialogueLineCount: Int,
    val gender: CharacterGender = CharacterGender.UNKNOWN,
    val genderConfidence: Float = 0f,
    val ageGroup: CharacterAgeGroup = CharacterAgeGroup.UNKNOWN,
    val ageConfidence: Float = 0f,
    val narrationPerspective: NarrationPerspective = NarrationPerspective.UNKNOWN,
    val perspectiveConfidence: Float = 0f,
    val narratorIdentity: String? = null,
)

enum class CharacterColorRole { NARRATOR, ELARA_BURGUNDY, FOX_ORANGE, BLUE, BURGUNDY, ORANGE }

/** Textual identity evidence used only to improve automatic casting. */
enum class CharacterGender { FEMALE, MALE, NON_BINARY, UNKNOWN }

/** Broad story-age bands; exact ages are deliberately not persisted. */
enum class CharacterAgeGroup { CHILD, TEEN, YOUNG_ADULT, ADULT, OLDER_ADULT, UNKNOWN }

enum class NarrationPerspective { FIRST_PERSON, THIRD_PERSON, UNKNOWN }

/** Vocal timbre category exposed by an embedded voice preset. */
enum class VocalAge { YOUTHFUL, ADULT, MATURE, UNKNOWN }

@Immutable
data class VoiceDescriptor(
    val id: String,
    val displayName: String,
    val speakerIndex: Int,
    val localeTag: String = "en-US",
    val embedded: Boolean = true,
    val gender: CharacterGender = CharacterGender.UNKNOWN,
    val vocalAge: VocalAge = VocalAge.UNKNOWN,
    /** Language codes this speaker preset can synthesize with its local model. */
    val supportedLanguageCodes: Set<String> = NarrationLanguage.supportedCodes,
) {
    fun supportsLanguage(languageCode: String): Boolean {
        val requestedLanguage = languageCode.substringBefore('-').substringBefore('_').lowercase()
        return supportedLanguageCodes.any { supported ->
            supported.substringBefore('-').substringBefore('_').lowercase() == requestedLanguage
        }
    }
}

@Immutable
data class CharacterVoiceAssignment(
    val characterId: String,
    val voiceId: String,
    val modelVersion: String,
    val speed: Float = 1f,
)

@Immutable
data class ChapterVoiceSet(
    val bookId: String,
    val chapterId: String,
    val assignments: Map<String, CharacterVoiceAssignment>,
) {
    init {
        require(bookId.isNotBlank())
        require(chapterId.isNotBlank())
        require(assignments.all { (characterId, assignment) ->
            characterId.isNotBlank() && assignment.characterId == characterId
        })
    }
}

enum class PreparationStage {
    COPY_AND_VALIDATE,
    READING_CHAPTERS,
    AWAITING_CHAPTER_SELECTION,
    AWAITING_NARRATION_SETUP,
    FINDING_CHARACTERS,
    AWAITING_STORY_REVIEW,
    ASSIGNING_VOICES,
    PREPARING_AUDIO,
    READY,
    FAILED,
}

enum class PreparationRunState {
    RUNNING,
    PAUSED,
    CANCELLED,
}

@Immutable
data class PreparationState(
    val stage: PreparationStage,
    val completedUnits: Int = 0,
    val totalUnits: Int = 0,
    val progressFraction: Float = 0f,
    val message: String? = null,
    val retryable: Boolean = false,
    val runState: PreparationRunState = PreparationRunState.RUNNING,
    /** True after the user has accepted the selected chapters and their playback order. */
    val chapterPlanConfirmed: Boolean = true,
    /** Monotonic book-scoped revision used by workers and playback at chapter boundaries. */
    val planRevision: Long = 0L,
    /** Chapter currently owned by an atomic preparation step, if any. */
    val activeChapterId: String? = null,
) {
    companion object {
        val Ready = PreparationState(PreparationStage.READY, progressFraction = 1f)
    }
}

enum class AudioSegmentState { PENDING, GENERATING, READY, FAILED }

@Immutable
data class AudioSegment(
    val id: String,
    val passageId: String,
    val cacheKey: String,
    val state: AudioSegmentState,
    val path: String?,
    val durationMs: Long,
    val sampleRate: Int = 24_000,
)

@Immutable
data class PlaybackCursor(
    val bookId: String,
    val chapterId: String,
    val passageId: String,
    val segmentId: String,
    val segmentPositionMs: Long,
    val chapterPositionMs: Long,
    val chapterDurationMs: Long,
    val isPlaying: Boolean,
    val speed: Float,
    val segmentDurationMs: Long = 0L,
    /** False while [chapterDurationMs] describes only the currently playable queue prefix. */
    val chapterDurationIsFinal: Boolean = true,
)

@Immutable
data class PlaybackPreparationProgress(
    val bookId: String,
    val chapterId: String,
    val completedSegments: Int,
    val totalSegments: Int,
) {
    init {
        require(bookId.isNotBlank())
        require(chapterId.isNotBlank())
        require(totalSegments > 0)
        require(completedSegments in 0..totalSegments)
    }

    val progressFraction: Float
        get() = completedSegments.toFloat() / totalSegments
}

@Immutable
data class PlaybackNarrationReload(
    val bookId: String,
    val chapterId: String,
    val passageId: String,
    val wasPlaying: Boolean,
)

@Immutable
data class AppSettings(
    val onboardingComplete: Boolean = false,
    val installedLanguagePackCodes: Set<String> = setOf(NarrationLanguage.ENGLISH.code),
    val defaultPhrasingChars: Int = NarrationTextChunker.TARGET_CHARS,
    /** Seeds new books; baked into audio through voice assignments. */
    val defaultVoicePace: Float = VoicePace.DEFAULT,
    /** Player time-stretch only; never affects generated audio. */
    val playbackSpeed: Float = PlaybackSpeed.DEFAULT,
    /** Missing key = built-in language default; null value = Automatic (model pauses). */
    val pauseDefaults: Map<String, PauseProfile?> =
        NarrationLanguage.entries.associate { it.code to it.defaultPauses },
    val sleepTimerMinutes: Int = 30,
    val keepScreenAwake: Boolean = false,
    val largerText: Boolean = false,
    val autoScroll: Boolean = true,
    val audioCacheLimitBytes: Long = 2L * 1024 * 1024 * 1024,
) {
    fun pausesFor(languageCode: String): PauseProfile? =
        if (pauseDefaults.containsKey(languageCode)) {
            pauseDefaults[languageCode]?.normalized()
        } else {
            NarrationLanguage.fromCode(languageCode)?.defaultPauses
        }
}

/** Languages which Whisperbook exposes from the shared embedded Supertonic 3 model. */
enum class NarrationLanguage(
    val code: String,
    val displayName: String,
    val nativeName: String,
    val defaultPauses: PauseProfile,
) {
    ENGLISH("en", "English", "English", PauseProfile(200, 450)),
    FRENCH("fr", "French", "Français", PauseProfile(250, 500)),
    ARABIC("ar", "Arabic", "العربية", PauseProfile(250, 550)),
    ;

    companion object {
        val supportedCodes: Set<String> = entries.mapTo(linkedSetOf()) { it.code }

        fun fromCode(code: String): NarrationLanguage? = entries.firstOrNull { it.code == code }
    }
}

object BuiltInCharacters {
    const val NARRATOR_ID = "narrator"
}
