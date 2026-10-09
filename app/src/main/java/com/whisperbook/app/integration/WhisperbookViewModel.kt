package com.whisperbook.app.integration

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.whisperbook.app.domain.NarrationTextChunker
import com.whisperbook.app.domain.model.AppSettings
import com.whisperbook.app.domain.model.BookMp3ExportProgress
import com.whisperbook.app.domain.model.BookMp3ExportStage
import com.whisperbook.app.domain.model.NarrationLanguage
import com.whisperbook.app.domain.model.Book
import com.whisperbook.app.domain.model.PauseProfile
import com.whisperbook.app.domain.model.VoicePace
import com.whisperbook.app.domain.model.BookVoiceDefaults
import com.whisperbook.app.domain.model.Chapter
import com.whisperbook.app.domain.model.ChapterPlanEntry
import com.whisperbook.app.domain.model.CharacterVoiceAssignment
import com.whisperbook.app.domain.model.PlaybackSpeed
import com.whisperbook.app.domain.model.PlaybackCursor
import com.whisperbook.app.domain.model.PlaybackPreparationProgress
import com.whisperbook.app.domain.model.PreparationStage
import com.whisperbook.app.domain.model.PreparationRunState
import com.whisperbook.app.domain.model.PreparationState
import com.whisperbook.app.domain.model.RevertibleVoiceChange
import com.whisperbook.app.domain.model.StoryCharacter
import com.whisperbook.app.domain.model.SpeakerCorrectionScope
import com.whisperbook.app.domain.model.VoiceRegenerationRequest
import com.whisperbook.app.domain.model.VoiceRegenerationScope
import com.whisperbook.app.diagnostics.BetaDiagnostics
import com.whisperbook.app.integration.flux.FluxStore
import com.whisperbook.app.integration.flux.OperationKind
import com.whisperbook.app.integration.flux.OperationState
import com.whisperbook.app.integration.flux.WhisperbookAction
import com.whisperbook.app.integration.flux.WhisperbookFluxState
import com.whisperbook.app.integration.flux.WhisperbookMutation
import com.whisperbook.app.integration.flux.whisperbookReducer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@OptIn(ExperimentalCoroutinesApi::class)
class WhisperbookViewModel(
    private val services: WhisperbookServices,
) : ViewModel() {
    private val store: FluxStore<WhisperbookFluxState, WhisperbookMutation> =
        FluxStore(WhisperbookFluxState(), whisperbookReducer)
    private val storeState: StateFlow<WhisperbookFluxState> = store.state
    private val currentStoreState: WhisperbookFluxState get() = store.currentState
    private fun reduce(action: WhisperbookMutation) = store.dispatch(action)
    private fun updateOperation(state: OperationState) =
        reduce(WhisperbookMutation.OperationChanged(state))
    private val selectedBookId: Flow<String?> = storeState.map { state -> state.selectedBookId }
        .distinctUntilChanged()
    private val selectedChapterId: Flow<String?> = storeState.map { state -> state.selectedChapterId }
        .distinctUntilChanged()
    private val storageRefreshVersion: Flow<Long> = storeState.map { state -> state.storageRefreshVersion }
        .distinctUntilChanged()
    private val voiceRetentionRefreshVersion: Flow<Long> = storeState
        .map { state -> state.voiceRetentionRefreshVersion }
        .distinctUntilChanged()
    private var voicePreviewJob: Job? = null
    private var bookExportJob: Job? = null
    private var chapterSelectionJob: Job? = null
    private var chapterSelectionRequest = 0L
    private val selectedChapterIdsByBook = mutableMapOf<String, String>()
    private val reconciledPreparationBookIds = mutableSetOf<String>()
    private val booksPendingDeletion = mutableSetOf<String>()
    private val preparationSchedulingMutex = Mutex()

    private val books = services.libraryRepository.observeBooks().stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = emptyList(),
    )
    private val selectedBook: Flow<Book?> = combine(books, selectedBookId) { allBooks, bookId ->
        bookId?.let { id -> allBooks.firstOrNull { it.id == id } }
    }.distinctUntilChanged()
    private val selectedBookChapterData: SharedFlow<SelectedBookChapterData> =
        selectedBookId.flatMapLatest { bookId ->
            if (bookId == null) {
                flowOf(SelectedBookChapterData())
            } else {
                combine(
                    services.libraryRepository.observeChapterHeaders(bookId),
                    services.libraryRepository.observeChapterPlan(bookId),
                ) { headers, plan -> SelectedBookChapterData(headers, plan) }
            }
        }.shareIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            replay = 1,
        )
    private val chapterHeaders: SharedFlow<List<Chapter>> = selectedBookChapterData.map { it.headers }
        .shareIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            replay = 1,
        )
    private val chapterPlan: SharedFlow<List<ChapterPlanEntry>> = selectedBookChapterData.map { it.plan }
        .shareIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            replay = 1,
        )
    private val selectedChapterHeaders: SharedFlow<List<Chapter>> = selectedBookChapterData.map { data ->
        val headers = data.headers
        val plan = data.plan
        if (plan.isEmpty()) {
            headers
        } else {
            val headersById = headers.associateBy(Chapter::id)
            plan.asSequence()
                .filter(ChapterPlanEntry::isSelected)
                .sortedBy(ChapterPlanEntry::customPosition)
                .map { entry -> headersById[entry.chapter.id] ?: entry.chapter }
                .toList()
        }
    }.shareIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        replay = 1,
    )
    private val selectedChapter: StateFlow<Chapter?> = combine(
        selectedBookId,
        selectedChapterHeaders,
        selectedChapterId,
    ) { bookId, headers, requestedChapterId ->
        bookId to (requestedChapterId?.takeIf { requested -> headers.any { it.id == requested } }
            ?: headers.firstOrNull()?.id)
    }
        .distinctUntilChanged()
        .flatMapLatest { (bookId, chapterId) ->
            if (bookId == null || chapterId == null) {
                flowOf(null)
            } else {
                services.libraryRepository.observeChapter(bookId, chapterId)
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = null,
        )
    private val chapters: Flow<List<Chapter>> = combine(
        selectedChapterHeaders,
        selectedChapter,
    ) { headers, selected ->
        headers.map { header ->
            selected?.takeIf { chapter -> chapter.id == header.id } ?: header
        }
    }
    /**
     * Every selected chapter with its passages, in listening order. The full book is observed only
     * while the selected book waits at the story review; otherwise readers load one chapter.
     */
    private val storyChapters: Flow<List<Chapter>> = selectedBook
        .map { book -> book?.id?.takeIf { book.awaitsStoryReview() } }
        .distinctUntilChanged()
        .flatMapLatest { bookId ->
            if (bookId == null) {
                flowOf(emptyList())
            } else {
                combine(
                    services.libraryRepository.observeChapters(bookId),
                    selectedChapterHeaders,
                ) { all, selected ->
                    val chaptersById = all.associateBy(Chapter::id)
                    selected.mapNotNull { header -> chaptersById[header.id] }
                }
            }
        }
        .distinctUntilChanged()
    private val characters: Flow<List<StoryCharacter>> = selectedBookId.flatMapLatest { bookId ->
        if (bookId == null) flowOf(emptyList()) else services.libraryRepository.observeCharacters(bookId)
    }
    private val preparation: Flow<PreparationState?> = selectedBookId.flatMapLatest { bookId ->
        if (bookId == null) flowOf(null) else services.preparationCoordinator.observe(bookId)
    }
    private val voiceAssignments: Flow<Map<String, CharacterVoiceAssignment>> = combine(
        selectedBookId,
        selectedChapterId,
    ) { bookId, chapterId -> bookId to chapterId }
        .flatMapLatest { (bookId, chapterId) ->
            if (bookId == null || chapterId == null) {
                flowOf(emptyMap())
            } else {
                services.observeChapterVoiceAssignments(bookId, chapterId)
            }
        }
    private val revertibleVoiceChange: Flow<RevertibleVoiceChange?> = combine(
        selectedBookId,
        characters,
        voiceRetentionRefreshVersion,
    ) { bookId, cast, revision ->
        VoiceRetentionLookup(bookId, cast.map(StoryCharacter::id), revision)
    }
        .mapLatest { lookup ->
            val bookId = lookup.bookId ?: return@mapLatest null
            services.retainedVoiceChanges(bookId, lookup.characterIds)
                .maxByOrNull(RevertibleVoiceChange::expiresAtEpochMs)
        }
        .distinctUntilChanged()
    private val storageBytes: Flow<Long> = combine(books, storageRefreshVersion) { allBooks, revision ->
        StorageRefreshRequest(
            books = allBooks.map { book ->
                BookStorageState(book.id, book.privateSourcePath, book.preparation.stage)
            },
            revision = revision,
        )
    }
        .distinctUntilChanged()
        .mapLatest { runCatching { services.localStorageBytes() }.getOrDefault(0L) }
        .distinctUntilChanged()

    private val selectedBookPlanState = combine(selectedBook, chapterPlan) { book, plan ->
        SelectedBookPlanState(book, plan)
    }
    private val libraryState = combine(
        books,
        selectedBookPlanState,
        chapters,
        selectedChapter,
        characters,
    ) { allBooks, bookPlan, allChapters, chapter, cast ->
        LibraryState(allBooks, bookPlan.book, bookPlan.chapterPlan, allChapters, chapter, cast)
    }
    private val operationState = combine(
        storeState,
        services.playbackGateway.preparationProgress,
    ) { fluxState, audioProgress ->
        PendingOperationState(fluxState.operation, fluxState.loadingChapterId, audioProgress)
    }
    private val voiceState = combine(voiceAssignments, revertibleVoiceChange) { assignments, change ->
        VoiceState(assignments, change)
    }
    private val sessionState = combine(
        preparation,
        services.settingsRepository.settings,
        services.playbackGateway.cursor,
        voiceState,
        operationState,
    ) { prep, settings, playback, voice, pendingOperation ->
        SessionState(prep, settings, playback, voice.assignments, voice.revertibleChange, pendingOperation)
    }

    val uiState: StateFlow<WhisperbookUiSnapshot> = combine(
        libraryState,
        sessionState,
        storageBytes,
        storeState,
        storyChapters,
    ) { library, session, bytes, fluxState, story ->
        val selectedBookId = library.selectedBook?.id
        val selectedPlayback = session.playback?.takeIf { it.bookId == selectedBookId }
        val selectedAudioProgress = session.pendingOperation.audioProgress
            ?.takeIf { it.bookId == selectedBookId }
        val foregroundOperation = session.pendingOperation.operation
        val selectedBookExport = foregroundOperation.takeIf {
            it.kind == OperationKind.BOOK_MP3_EXPORT && it.targetBookId == selectedBookId
        }
        WhisperbookUiSnapshot(
            books = library.books,
            selectedBook = library.selectedBook,
            chapterPlan = library.chapterPlan,
            chapters = library.chapters,
            selectedChapter = library.selectedChapter,
            storyChapters = story,
            characters = library.characters,
            voiceAssignments = session.voiceAssignments,
            voices = services.availableVoices,
            preparation = session.preparation,
            settings = session.settings,
            // The Media3 service has one active queue, while every book has its own persisted
            // checkpoint. Never project another book's live cursor onto the selected book's UI.
            playback = selectedPlayback,
            loadingChapterId = session.pendingOperation.chapterId,
            isBusy = foregroundOperation.isBusy ||
                selectedAudioProgress != null,
            statusMessage = selectedAudioProgress?.let { progress ->
                progress.statusMessage(library.chapters, selectedPlayback)
            } ?: foregroundOperation.statusMessage,
            backgroundProgressFraction = selectedAudioProgress?.progressFraction
                ?: foregroundOperation.progressFraction,
            errorMessage = foregroundOperation.errorMessage
                ?: selectedBookId
                    ?.let(fluxState.preparationSchedulingErrors::get)
                    .takeUnless { foregroundOperation.isBusy },
            isExportingBook = selectedBookExport?.isBusy == true,
            bookExportMessage = selectedBookExport?.let { it.errorMessage ?: it.statusMessage },
            localStorageBytes = bytes,
            canRevertVoiceChange = session.revertibleVoiceChange != null,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
        initialValue = WhisperbookUiSnapshot(voices = services.availableVoices),
    )

    init {
        viewModelScope.launch {
            books.collect { currentBooks ->
                val selected = currentStoreState.selectedBookId
                if (selected == null || currentBooks.none { it.id == selected }) {
                    val next = currentBooks.firstOrNull()
                    reduce(
                        WhisperbookMutation.BookSelected(
                            bookId = next?.id,
                            chapterId = next?.let(::rememberedChapterId),
                        ),
                    )
                }
                preparationSchedulingMutex.withLock {
                    val currentBookIds = currentBooks.mapTo(hashSetOf(), Book::id)
                    reconciledPreparationBookIds.retainAll(currentBookIds)
                    booksPendingDeletion.retainAll(currentBookIds)
                    reduce(WhisperbookMutation.SchedulingErrorsRetained(currentBookIds))
                    currentBooks.asSequence()
                        .filter { book -> book.preparation.stage.isUserConfirmationGate() }
                        .mapTo(hashSetOf(), Book::id)
                        .let(reconciledPreparationBookIds::removeAll)
                }
                currentBooks.asSequence()
                    .filter(Book::shouldReconcilePreparation)
                    .forEach { book ->
                        try {
                            ensurePreparationScheduled(book.id)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (failure: Throwable) {
                            BetaDiagnostics.error("preparation_reconciliation_failed", failure)
                        }
                    }
            }
        }
        viewModelScope.launch {
            // The stored speed must reach the player at startup and after any controller reconnect,
            // not only when the user cycles it.
            services.settingsRepository.settings
                .map { it.playbackSpeed }
                .distinctUntilChanged()
                .collect { speed ->
                    try {
                        services.playbackGateway.setSpeed(speed)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: Throwable) {
                        BetaDiagnostics.error("playback_speed_apply_failed", failure)
                    }
                }
        }
        viewModelScope.launch {
            selectedChapterHeaders.collect { currentChapters ->
                val selected = currentStoreState.selectedChapterId
                if (selected == null || currentChapters.none { it.id == selected }) {
                    currentChapters.firstOrNull()?.id.also { chapterId ->
                        reduce(WhisperbookMutation.ChapterSelected(chapterId))
                        val bookId = currentStoreState.selectedBookId
                        if (bookId != null && chapterId != null) {
                            selectedChapterIdsByBook[bookId] = chapterId
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            services.playbackGateway.cursor.collect { cursor ->
                cursor ?: return@collect
                // Playback may keep publishing while the user browses another book. It must not
                // pull navigation back to the active queue or replace that book's chapter choice.
                if (cursor.bookId != currentStoreState.selectedBookId) return@collect
                currentStoreState.loadingChapterId?.let { pendingChapterId ->
                    if (cursor.chapterId != pendingChapterId) {
                        return@collect
                    }
                    reduce(WhisperbookMutation.ChapterLoadingChanged(null))
                }
                selectedChapterIdsByBook[cursor.bookId] = cursor.chapterId
                if (currentStoreState.selectedChapterId != cursor.chapterId) {
                    reduce(WhisperbookMutation.ChapterSelected(cursor.chapterId))
                }
            }
        }
    }

    /** Central Flux dispatcher. Effects call ports and reduce their results back into the store. */
    fun dispatch(action: WhisperbookAction) {
        when (action) {
            is WhisperbookAction.ImportBook -> importBook(action.uri)
            is WhisperbookAction.SetChapterSelected ->
                setChapterSelected(action.chapterId, action.selected)
            is WhisperbookAction.MoveChapter ->
                moveChapter(action.chapterId, action.targetSelectedPosition)
            WhisperbookAction.SelectAllChapters -> selectAllChapters()
            WhisperbookAction.DeselectAllChapters -> deselectAllChapters()
            WhisperbookAction.RestoreOriginalChapterOrder -> restoreOriginalChapterOrder()
            WhisperbookAction.ResetChapterPlan -> resetChapterPlan()
            WhisperbookAction.ConfirmChapterPlan -> confirmChapterPlan()
            is WhisperbookAction.ConfirmNarrationSetup ->
                confirmNarrationSetup(action.languageCode, action.narratorVoiceId)
            WhisperbookAction.ConfirmStoryReview -> confirmStoryReview()
            WhisperbookAction.RetryPreparation -> retryPreparation()
            WhisperbookAction.PausePreparation -> pausePreparation()
            WhisperbookAction.ResumePreparation -> resumePreparation()
            WhisperbookAction.CancelPreparation -> cancelPreparation()
            WhisperbookAction.DeleteSelectedBook -> deleteSelectedBook()
            is WhisperbookAction.ExportSelectedBook -> exportSelectedBook(action.destination)
            is WhisperbookAction.SelectBook -> selectBook(action.bookId)
            is WhisperbookAction.SelectChapter -> selectChapter(action.chapterId)
            WhisperbookAction.PlayPreviousChapter -> playPreviousChapter()
            WhisperbookAction.PlayNextChapter -> playNextChapter()
            WhisperbookAction.PlaySelectedChapter -> playSelectedChapter()
            WhisperbookAction.PlayOrPause -> playOrPause()
            is WhisperbookAction.SeekBy -> seekBy(action.deltaMs)
            is WhisperbookAction.SeekToFraction -> seekToFraction(action.fraction)
            is WhisperbookAction.SeekToPassage -> seekToPassage(action.passageId)
            is WhisperbookAction.CorrectPassageSpeaker -> correctPassageSpeaker(
                action.passageId,
                action.speakerId,
                action.scope,
            )
            is WhisperbookAction.CorrectPassageSpeakers -> correctPassageSpeakers(
                action.passageIds,
                action.speakerId,
                action.scope,
            )
            WhisperbookAction.CycleSpeed -> cycleSpeed()
            is WhisperbookAction.SetBookVoicePace -> setBookVoicePace(action.pace)
            is WhisperbookAction.SetBookPhrasing -> setBookPhrasing(action.chars)
            is WhisperbookAction.SetBookPauses -> setBookPauses(action.pauses)
            is WhisperbookAction.ResetBookPauses -> resetBookPauses(action.languageCode)
            is WhisperbookAction.ReseedBookPausesForLanguage ->
                reseedBookPausesForLanguage(action.previousCode, action.nextCode)
            is WhisperbookAction.SetDefaultVoicePace -> setDefaultVoicePace(action.pace)
            is WhisperbookAction.SetDefaultPhrasing -> setDefaultPhrasing(action.chars)
            is WhisperbookAction.SetPauseDefault -> setPauseDefault(action.languageCode, action.pauses)
            is WhisperbookAction.SetPlaybackSpeed -> setPlaybackSpeed(action.speed)
            is WhisperbookAction.DownloadLanguagePack -> downloadLanguagePack(action.languageCode)
            is WhisperbookAction.SelectNarrationLanguage -> selectNarrationLanguage(action.languageCode)
            WhisperbookAction.CycleSleepTimer -> cycleSleepTimer()
            is WhisperbookAction.CycleVoice -> cycleVoice(action.characterId)
            is WhisperbookAction.AssignVoice -> assignVoice(
                action.characterId,
                action.voiceId,
                action.regenerationScope,
            )
            WhisperbookAction.RevertVoiceChange -> revertVoiceChange()
            is WhisperbookAction.PreviewCharacter -> previewCharacter(action.characterId)
            is WhisperbookAction.PreviewVoice -> previewVoice(action.voiceId, action.characterName)
            is WhisperbookAction.PreviewNarrationSetupVoice ->
                previewNarrationSetupVoice(action.voiceId, action.languageCode)
            is WhisperbookAction.SetAutoScroll -> setAutoScroll(action.enabled)
            is WhisperbookAction.SetKeepScreenAwake -> setKeepScreenAwake(action.enabled)
            is WhisperbookAction.SetLargerText -> setLargerText(action.enabled)
            WhisperbookAction.CompleteOnboarding -> completeOnboarding()
            WhisperbookAction.ClearMessage -> clearMessage()
        }
    }

    fun selectBook(bookId: String) {
        if (bookId.isBlank() || currentStoreState.selectedBookId == bookId) return
        cancelChapterSelection()
        reduce(
            WhisperbookMutation.BookSelected(
                bookId = bookId,
                chapterId = books.value
                    .firstOrNull { it.id == bookId }
                    ?.let(::rememberedChapterId),
            ),
        )
    }

    fun selectChapter(chapterId: String) {
        if (chapterId.isBlank() || chapterId == currentStoreState.selectedChapterId) return
        val bookId = currentStoreState.selectedBookId ?: return
        if (uiState.value.chapters.none { it.id == chapterId }) return
        selectedChapterIdsByBook[bookId] = chapterId
        reduce(WhisperbookMutation.ChapterSelected(chapterId))
        openChapter(bookId, chapterId)
    }

    fun playPreviousChapter() = playAdjacentChapter(-1)

    fun playNextChapter() = playAdjacentChapter(1)

    fun importBook(uri: Uri) = launchOperation("Importing your book", "book_import") {
        val languageCode = NarrationLanguage.ENGLISH.code
        val bookId = services.libraryRepository.importBook(
            uri,
            languageCode,
            voiceDefaults = uiState.value.settings.let { settings ->
                BookVoiceDefaults(
                    voicePace = settings.defaultVoicePace,
                    phrasingChars = settings.defaultPhrasingChars,
                    pauses = settings.pausesFor(languageCode),
                )
            },
        ).getOrThrow()
        selectedChapterIdsByBook.remove(bookId)
        reduce(WhisperbookMutation.BookSelected(bookId, null))
        scheduleImportedParsing(bookId)
        "Book imported. Reading its chapters on this device."
    }

    fun setChapterSelected(chapterId: String, selected: Boolean) = launchOperation {
        val bookId = currentStoreState.selectedBookId ?: error("Open a book before choosing chapters")
        services.libraryRepository.setChapterSelected(bookId, chapterId, selected)
        null
    }

    fun moveChapter(chapterId: String, targetSelectedPosition: Int) = launchOperation {
        val bookId = currentStoreState.selectedBookId ?: error("Open a book before reordering chapters")
        services.libraryRepository.moveChapter(bookId, chapterId, targetSelectedPosition)
        null
    }

    fun selectAllChapters() = launchOperation {
        val bookId = currentStoreState.selectedBookId ?: error("Open a book before choosing chapters")
        services.libraryRepository.selectAllChapters(bookId)
        null
    }

    fun deselectAllChapters() = launchOperation {
        val bookId = currentStoreState.selectedBookId ?: error("Open a book before choosing chapters")
        services.libraryRepository.deselectAllChapters(bookId)
        null
    }

    fun restoreOriginalChapterOrder() = launchOperation {
        val bookId = currentStoreState.selectedBookId ?: error("Open a book before reordering chapters")
        services.libraryRepository.restoreOriginalChapterOrder(bookId)
        null
    }

    fun resetChapterPlan() = launchOperation {
        val bookId = currentStoreState.selectedBookId ?: error("Open a book before choosing chapters")
        services.libraryRepository.resetChapterPlan(bookId)
        null
    }

    fun confirmChapterPlan() = launchOperation("Saving chapter choices", "chapter_plan_confirm") {
        val snapshot = uiState.value
        val book = snapshot.selectedBook ?: error("Open a book before choosing chapters")
        if (snapshot.chapterPlan.none(ChapterPlanEntry::isSelected)) {
            error("Select at least one chapter to continue")
        }
        services.libraryRepository.confirmChapterPlan(book.id)
        if (book.narrationSetupConfirmed) {
            ensurePreparationScheduled(book.id, force = true, knownConfirmed = true)
            "Chapter choices saved. Updating your audiobook."
        } else {
            "Chapter choices saved. Choose the language and narrator next."
        }
    }

    fun confirmNarrationSetup(languageCode: String, narratorVoiceId: String) = launchOperation(
        "Saving narration choices",
        "narration_setup",
    ) {
        val bookId = currentStoreState.selectedBookId ?: error("Open a book before choosing its narration")
        val book = books.value.firstOrNull { it.id == bookId }
            ?: error("Open a book before choosing its narration")
        if (!book.preparation.chapterPlanConfirmed) {
            error("Choose at least one chapter before setting up narration")
        }
        if (book.narrationSetupConfirmed) return@launchOperation null
        val language = NarrationLanguage.fromCode(languageCode)
            ?: error("Choose a supported narration language")
        val voice = services.availableVoices.firstOrNull {
            it.id == narratorVoiceId && it.supportsLanguage(language.code)
        } ?: error("Choose a narrator that supports ${language.displayName}")
        if (language.code !in uiState.value.settings.installedLanguagePackCodes) {
            services.settingsRepository.update { current ->
                current.copy(installedLanguagePackCodes = current.installedLanguagePackCodes + language.code)
            }
        }
        services.libraryRepository.confirmNarrationSetup(book.id, language.code, voice.id)
        ensurePreparationScheduled(book.id, force = true, knownConfirmed = true)
        "Generating ${language.displayName} narration with ${voice.displayName} on this device."
    }

    fun confirmStoryReview() = launchOperation("Saving the story review", "story_review_confirm") {
        val bookId = currentStoreState.selectedBookId ?: error("Open a book before reviewing its story")
        val book = books.value.firstOrNull { it.id == bookId }
            ?: error("Open a book before reviewing its story")
        if (book.storyReviewConfirmed) return@launchOperation null
        if (book.preparation.stage != PreparationStage.AWAITING_STORY_REVIEW) {
            error("The story is still being read. Review it once every chapter is ready.")
        }
        services.libraryRepository.confirmStoryReview(book.id)
        ensurePreparationScheduled(book.id, force = true, knownConfirmed = true)
        "Generating voices for ${book.title} on this device."
    }

    fun retryPreparation() {
        val bookId = currentStoreState.selectedBookId ?: return
        val book = books.value.firstOrNull { it.id == bookId } ?: return
        if (book.preparation.stage == PreparationStage.AWAITING_CHAPTER_SELECTION) {
            launchOperation { error("Choose at least one chapter before continuing") }
            return
        }
        if (!book.preparation.stage.isParsingStage() && !book.preparation.chapterPlanConfirmed) {
            launchOperation { error("Choose at least one chapter before continuing") }
            return
        }
        if (!book.preparation.stage.isParsingStage() && !book.narrationSetupConfirmed) {
            launchOperation { error("Choose a language and narrator before preparing voices") }
            return
        }
        launchOperation("Restarting preparation", "preparation_retry") {
            ensurePreparationScheduled(book.id, force = true)
            "Preparation restarted in the background."
        }
    }

    fun pausePreparation() {
        val bookId = currentStoreState.selectedBookId ?: return
        launchOperation("Pausing preparation", "preparation_pause") {
            preparationSchedulingMutex.withLock {
                services.preparationCoordinator.pause(bookId)
                reconciledPreparationBookIds.remove(bookId)
                reduce(WhisperbookMutation.SchedulingErrorCleared(bookId))
            }
            "Preparation paused. Your progress is saved on this device."
        }
    }

    fun resumePreparation() {
        val bookId = currentStoreState.selectedBookId ?: return
        launchOperation("Resuming preparation", "preparation_resume") {
            preparationSchedulingMutex.withLock {
                services.preparationCoordinator.resume(bookId)
                reconciledPreparationBookIds.add(bookId)
                reduce(WhisperbookMutation.SchedulingErrorCleared(bookId))
            }
            "Preparation resumed from your saved progress."
        }
    }

    fun cancelPreparation() {
        val bookId = currentStoreState.selectedBookId ?: return
        launchOperation("Stopping preparation", "preparation_cancel") {
            preparationSchedulingMutex.withLock {
                services.preparationCoordinator.cancel(bookId)
                reconciledPreparationBookIds.remove(bookId)
                reduce(WhisperbookMutation.SchedulingErrorCleared(bookId))
            }
            "Preparation stopped."
        }
    }

    private suspend fun ensurePreparationScheduled(
        bookId: String,
        force: Boolean = false,
        knownConfirmed: Boolean = false,
    ) {
        preparationSchedulingMutex.withLock {
            val currentBook = books.value.firstOrNull { it.id == bookId }
            if (currentBook == null || bookId in booksPendingDeletion) {
                reconciledPreparationBookIds.remove(bookId)
                reduce(WhisperbookMutation.SchedulingErrorCleared(bookId))
                return@withLock
            }
            val stage = currentBook.preparation.stage
            if (stage == PreparationStage.AWAITING_CHAPTER_SELECTION) return@withLock
            if (stage == PreparationStage.AWAITING_NARRATION_SETUP && !knownConfirmed) return@withLock
            if (stage == PreparationStage.AWAITING_STORY_REVIEW && !knownConfirmed) return@withLock
            if (!stage.isParsingStage() && !currentBook.preparation.chapterPlanConfirmed) return@withLock
            if (!stage.isParsingStage() && !knownConfirmed && !currentBook.narrationSetupConfirmed) {
                return@withLock
            }
            if (!force && currentBook.preparation.runState != PreparationRunState.RUNNING) {
                reduce(WhisperbookMutation.SchedulingErrorCleared(bookId))
                return@withLock
            }
            if (
                !force &&
                currentBook.preparation.stage in setOf(PreparationStage.READY, PreparationStage.FAILED)
            ) {
                reduce(WhisperbookMutation.SchedulingErrorCleared(bookId))
                return@withLock
            }
            if (force) reconciledPreparationBookIds.remove(bookId)
            if (!reconciledPreparationBookIds.add(bookId)) return@withLock
            try {
                services.preparationCoordinator.enqueue(bookId)
                reduce(WhisperbookMutation.SchedulingErrorCleared(bookId))
            } catch (failure: Throwable) {
                reconciledPreparationBookIds.remove(bookId)
                reduce(
                    WhisperbookMutation.SchedulingErrorRecorded(
                        bookId = bookId,
                        message = userFacingOperationError(
                        failure,
                        fallback = "Preparation could not start. Please try again.",
                        ),
                    ),
                )
                throw failure
            }
        }
    }

    /** Imports are persisted before the books flow necessarily emits, so schedule from the ID. */
    private suspend fun scheduleImportedParsing(bookId: String) {
        preparationSchedulingMutex.withLock {
            if (bookId in booksPendingDeletion || !reconciledPreparationBookIds.add(bookId)) return@withLock
            try {
                services.preparationCoordinator.enqueue(bookId)
                reduce(WhisperbookMutation.SchedulingErrorCleared(bookId))
            } catch (failure: Throwable) {
                reconciledPreparationBookIds.remove(bookId)
                reduce(
                    WhisperbookMutation.SchedulingErrorRecorded(
                        bookId = bookId,
                        message = userFacingOperationError(
                        failure,
                        fallback = "Parsing could not start. Please try again.",
                        ),
                    ),
                )
                throw failure
            }
        }
    }

    fun deleteSelectedBook() = launchOperation("Removing book", "book_remove") {
        val bookId = currentStoreState.selectedBookId ?: return@launchOperation null
        if (uiState.value.playback?.bookId == bookId) {
            services.playbackGateway.pause()
        }
        preparationSchedulingMutex.withLock {
            booksPendingDeletion.add(bookId)
            try {
                services.preparationCoordinator.cancel(bookId)
                services.libraryRepository.deleteBook(bookId)
                reconciledPreparationBookIds.remove(bookId)
                reduce(WhisperbookMutation.SchedulingErrorCleared(bookId))
            } catch (failure: Throwable) {
                booksPendingDeletion.remove(bookId)
                throw failure
            }
        }
        selectedChapterIdsByBook.remove(bookId)
        reduce(WhisperbookMutation.BookSelected(null, null))
        "Book removed from this device."
    }

    fun exportSelectedBook(destination: Uri): Job {
        bookExportJob?.takeIf(Job::isActive)?.let { return it }
        val book = uiState.value.selectedBook
            ?: return launchOperation { error("Choose a book to export") }
        return viewModelScope.launch {
            val startedAtMs = monotonicNowMs()
            BetaDiagnostics.info("book_mp3_export_started")
            updateOperation(OperationState(
                isBusy = true,
                statusMessage = "Preparing ${book.title} for MP3 export",
                progressFraction = 0f,
                kind = OperationKind.BOOK_MP3_EXPORT,
                targetBookId = book.id,
            ))
            try {
                val exported = services.bookMp3Exporter.export(book.id, destination) { progress ->
                    updateOperation(OperationState(
                        isBusy = true,
                        statusMessage = progress.exportStatus(book.title),
                        progressFraction = progress.progressFraction,
                        kind = OperationKind.BOOK_MP3_EXPORT,
                        targetBookId = book.id,
                    ))
                }
                updateOperation(OperationState(
                    statusMessage = "Exported ${book.title} as MP3 (${exported.bytesWritten.toFileSize()}).",
                    progressFraction = 1f,
                    kind = OperationKind.BOOK_MP3_EXPORT,
                    targetBookId = book.id,
                ))
                BetaDiagnostics.performance(
                    "book_mp3_export_completed",
                    mapOf(
                        "elapsed_ms" to (monotonicNowMs() - startedAtMs),
                        "bytes_written" to exported.bytesWritten,
                    ),
                )
            } catch (cancellation: CancellationException) {
                updateOperation(OperationState())
                throw cancellation
            } catch (failure: Throwable) {
                BetaDiagnostics.error(
                    "book_mp3_export_failed",
                    failure,
                    mapOf("elapsed_ms" to (monotonicNowMs() - startedAtMs)),
                )
                updateOperation(OperationState(
                    errorMessage = userFacingOperationError(
                        failure,
                        fallback = "The book could not be exported as MP3. Please try again.",
                    ),
                    kind = OperationKind.BOOK_MP3_EXPORT,
                    targetBookId = book.id,
                ))
            }
        }.also { bookExportJob = it }
    }

    fun playOrPause(): Job {
        val cursor = uiState.value.playback
        val selectedBook = uiState.value.selectedBook
            ?: return launchOperation { error("Choose a book to listen to") }
        return if (cursor?.bookId != selectedBook.id) {
            val chapterId = uiState.value.selectedChapter?.id
                ?: return launchOperation { error("Choose a chapter to listen to") }
            openChapter(selectedBook.id, chapterId)
        } else {
            launchOperation {
                if (cursor.isPlaying) services.playbackGateway.pause() else services.playbackGateway.play()
                null
            }
        }
    }

    fun playSelectedChapter() {
        val book = uiState.value.selectedBook
        val chapter = uiState.value.selectedChapter
        if (book == null || chapter == null) {
            launchOperation { error("Choose a book to listen to") }
            return
        }
        openChapter(book.id, chapter.id)
    }

    fun previewCharacter(characterId: String): Job {
        stopVoicePreview()
        return launchOperation("Preparing voice preview", "voice_preview") {
            val snapshot = uiState.value
            val character = snapshot.characters.firstOrNull { it.id == characterId }
                ?: error("That character is no longer available")
            val languageCode = snapshot.selectedBook?.narrationLanguageCode
                ?: NarrationLanguage.ENGLISH.code
            val voices = services.availableVoices.filter { it.supportsLanguage(languageCode) }
            val assignedVoiceId = snapshot.voiceAssignments[characterId]?.voiceId
            val fallbackIndex = snapshot.characters.indexOf(character).coerceAtLeast(0)
            val voice = voices.firstOrNull { it.id == assignedVoiceId }
                ?: voices.getOrNull(fallbackIndex % voices.size.coerceAtLeast(1))
                ?: error("No embedded voices are available")
            if (snapshot.playback?.isPlaying == true) services.playbackGateway.pause()
            services.voicePreviewPlayer.play(
                text = voicePreviewText(
                    character.displayName,
                    languageCode,
                ),
                voice = voice,
                speed = snapshot.selectedBook?.voicePace ?: snapshot.settings.defaultVoicePace,
                languageCode = languageCode,
                pauses = snapshot.selectedBook?.pauses,
            ).getOrThrow()
            "Played ${voice.displayName} for ${character.displayName}."
        }.also { voicePreviewJob = it }
    }

    fun previewVoice(voiceId: String, characterName: String): Job {
        val languageCode = uiState.value.selectedBook?.narrationLanguageCode
            ?: NarrationLanguage.ENGLISH.code
        return previewVoice(voiceId, characterName, languageCode)
    }

    fun previewNarrationSetupVoice(voiceId: String, languageCode: String): Job =
        previewVoice(voiceId, "Narrator", languageCode)

    private fun previewVoice(voiceId: String, characterName: String, languageCode: String): Job {
        stopVoicePreview()
        return launchOperation("Preparing voice preview", "voice_preview") {
            val snapshot = uiState.value
            val language = NarrationLanguage.fromCode(languageCode) ?: NarrationLanguage.ENGLISH
            val voice = services.availableVoices.firstOrNull {
                it.id == voiceId && it.supportsLanguage(language.code)
            } ?: error("That voice does not support ${language.displayName}")
            if (snapshot.playback?.isPlaying == true) services.playbackGateway.pause()
            services.voicePreviewPlayer.play(
                text = voicePreviewText(characterName, language.code),
                voice = voice,
                speed = snapshot.selectedBook?.voicePace ?: snapshot.settings.defaultVoicePace,
                languageCode = language.code,
                pauses = snapshot.selectedBook?.pauses,
            ).getOrThrow()
            "Played ${voice.displayName} preview."
        }.also { voicePreviewJob = it }
    }

    fun seekBy(deltaMs: Long) = launchOperation {
        if (uiState.value.playback == null) return@launchOperation null
        services.playbackGateway.seekBy(deltaMs)
        null
    }

    fun seekToFraction(fraction: Float) = launchOperation {
        val playback = uiState.value.playback ?: return@launchOperation null
        val target = (playback.chapterDurationMs * fraction.coerceIn(0f, 1f)).toLong()
        services.playbackGateway.seekBy(target - playback.chapterPositionMs)
        null
    }

    fun seekToPassage(passageId: String) = launchOperation {
        if (uiState.value.playback == null) return@launchOperation null
        services.playbackGateway.seekToPassage(passageId)
        null
    }

    fun correctPassageSpeaker(
        passageId: String,
        speakerId: String,
        scope: SpeakerCorrectionScope,
    ): Job = correctPassageSpeakers(listOf(passageId), speakerId, scope)

    fun correctPassageSpeakers(
        passageIds: List<String>,
        speakerId: String,
        scope: SpeakerCorrectionScope,
    ): Job = launchOperation("Correcting the attributed voice", "speaker_correction") {
        val snapshot = uiState.value
        val book = snapshot.selectedBook ?: error("Choose a book before correcting a voice")
        val distinctPassageIds = passageIds.distinct()
        // The story review corrects passages in any selected chapter, not only the reader's.
        val passages = (
            snapshot.selectedChapter?.passages.orEmpty().asSequence() +
                snapshot.storyChapters.asSequence().flatMap { it.passages.asSequence() }
            )
            .filter { it.id in distinctPassageIds }
            .distinctBy { it.id }
            .toList()
        if (passages.size != distinctPassageIds.size) error("That section is no longer available")
        val speaker = snapshot.characters.firstOrNull { it.id == speakerId }
            ?: error("That voice is no longer available in this book")
        if (passages.all { it.speakerId == speaker.id }) return@launchOperation null
        val correctedCount = services.applySpeakerCorrections(
            book.id,
            distinctPassageIds,
            speaker.id,
            scope,
        )
        refreshStorageUsage()
        when (correctedCount) {
            0 -> null
            1 -> "This section will now be read by ${speaker.displayName}."
            else -> "$correctedCount sections will now be read by ${speaker.displayName}."
        }
    }

    fun cycleSpeed() {
        val current = uiState.value.settings.playbackSpeed
        val speeds = PlaybackSpeed.VALUES
        val index = speeds.indexOfFirst { kotlin.math.abs(it - current) < 0.01f }.coerceAtLeast(0)
        setPlaybackSpeed(speeds[(index + 1) % speeds.size])
    }

    fun setPlaybackSpeed(speed: Float) = launchOperation {
        val normalized = PlaybackSpeed.normalize(speed)
        services.settingsRepository.update { it.copy(playbackSpeed = normalized) }
        null
    }

    private fun updateSelectedBookVoiceSettings(
        transform: (Book) -> Triple<Float, Int, PauseProfile?>,
    ) = launchOperation(diagnosticEvent = "book_voice_settings") {
        val bookId = currentStoreState.selectedBookId ?: error("Open a book first")
        // Serialized, and read from the repository (not the lagging books StateFlow), so
        // back-to-back writes such as en -> fr -> ar each see the previous one's result.
        voiceSettingsMutex.withLock {
            val book = services.libraryRepository.observeBook(bookId).first() ?: error("Open a book first")
            check(!book.storyReviewConfirmed) { "Voice settings are fixed once voices are generated" }
            val (pace, phrasing, pauses) = transform(book)
            services.libraryRepository.updateBookVoiceSettings(bookId, pace, phrasing, pauses)
        }
        null
    }

    private val voiceSettingsMutex = Mutex()

    fun setBookVoicePace(pace: Float) =
        updateSelectedBookVoiceSettings { Triple(VoicePace.snap(pace), it.phrasingChars, it.pauses) }

    fun setBookPhrasing(chars: Int) = updateSelectedBookVoiceSettings {
        Triple(it.voicePace, NarrationTextChunker.normalizeMaxChars(chars), it.pauses)
    }

    fun setBookPauses(pauses: PauseProfile?) =
        updateSelectedBookVoiceSettings { Triple(it.voicePace, it.phrasingChars, pauses?.normalized()) }

    /** Restores the book's pauses to the settings default for [languageCode] (the setup language). */
    fun resetBookPauses(languageCode: String) = updateSelectedBookVoiceSettings { book ->
        Triple(book.voicePace, book.phrasingChars, uiState.value.settings.pausesFor(languageCode))
    }

    fun reseedBookPausesForLanguage(previousCode: String, nextCode: String) =
        updateSelectedBookVoiceSettings { book ->
            val settings = uiState.value.settings
            val pauses = if (book.pauses == settings.pausesFor(previousCode)) {
                settings.pausesFor(nextCode)
            } else {
                book.pauses
            }
            Triple(book.voicePace, book.phrasingChars, pauses)
        }

    fun setDefaultVoicePace(pace: Float) = launchOperation {
        services.settingsRepository.update { it.copy(defaultVoicePace = VoicePace.snap(pace)) }
        null
    }

    fun setDefaultPhrasing(chars: Int) = launchOperation {
        services.settingsRepository.update {
            it.copy(defaultPhrasingChars = NarrationTextChunker.normalizeMaxChars(chars))
        }
        null
    }

    fun setPauseDefault(languageCode: String, pauses: PauseProfile?) = launchOperation {
        services.settingsRepository.update {
            it.copy(pauseDefaults = it.pauseDefaults + (languageCode to pauses?.normalized()))
        }
        null
    }

    fun downloadLanguagePack(languageCode: String): Job {
        val language = NarrationLanguage.fromCode(languageCode) ?: return launchOperation {
            error("That language pack is unavailable")
        }
        return changeNarrationLanguage(language, install = true)
    }

    fun selectNarrationLanguage(languageCode: String): Job {
        val language = NarrationLanguage.fromCode(languageCode) ?: return launchOperation {
            error("That language pack is unavailable")
        }
        if (language.code !in uiState.value.settings.installedLanguagePackCodes) {
            return launchOperation { error("Download the ${language.displayName} language pack first") }
        }
        return changeNarrationLanguage(language, install = false)
    }

    fun cycleSleepTimer() {
        val current = uiState.value.settings.sleepTimerMinutes
        val timers = listOf(15, 30, 45, 60, 0)
        val index = timers.indexOf(current).coerceAtLeast(0)
        setSleepTimer(timers[(index + 1) % timers.size])
    }

    fun setSleepTimer(minutes: Int) = launchOperation {
        val normalized = minutes.coerceIn(0, 24 * 60)
        services.settingsRepository.update { it.copy(sleepTimerMinutes = normalized) }
        services.playbackGateway.setSleepTimer(normalized.takeIf { it > 0 })
        null
    }

    fun assignVoice(
        characterId: String,
        voiceId: String,
        regenerationScope: VoiceRegenerationScope = VoiceRegenerationScope.WHOLE_BOOK,
    ): Job {
        stopVoicePreview()
        return launchOperation("Updating the cast", "voice_assignment") {
            val snapshot = uiState.value
            val book = snapshot.selectedBook ?: error("Choose a book before changing its cast")
            val language = NarrationLanguage.fromCode(book.narrationLanguageCode)
                ?: error("Choose a supported narration language")
            val voice = services.availableVoices.firstOrNull {
                it.id == voiceId && it.supportsLanguage(language.code)
            } ?: error("That voice does not support ${language.displayName}")
            val previous = snapshot.voiceAssignments[characterId]
                ?: error("The current voice assignment is unavailable")
            if (previous.voiceId == voice.id) return@launchOperation null
            val currentChapter = snapshot.selectedChapter ?: snapshot.chapters.firstOrNull()
                ?: error("This book has no prepared chapters")
            val requestChapter = when (regenerationScope) {
                VoiceRegenerationScope.WHOLE_BOOK -> snapshot.chapters.first()
                VoiceRegenerationScope.THIS_CHAPTER,
                VoiceRegenerationScope.FROM_THIS_CHAPTER,
                -> currentChapter
            }
            val fromChapterOrdinal = requestChapter.ordinal
            val speed = previous.speed
            services.applyVoiceRegeneration(
                VoiceRegenerationRequest(
                    bookId = book.id,
                    characterId = characterId,
                    assignment = CharacterVoiceAssignment(
                        characterId = characterId,
                        voiceId = voice.id,
                        modelVersion = services.ttsModelVersion,
                        speed = speed,
                    ),
                    scope = regenerationScope,
                    selectedChapterId = requestChapter.id,
                    fromChapterOrdinal = fromChapterOrdinal,
                ),
            )
            reduce(WhisperbookMutation.VoiceRetentionRefreshRequested)
            refreshStorageUsage()
            val boundary = when (regenerationScope) {
                VoiceRegenerationScope.WHOLE_BOOK -> "the whole book"
                VoiceRegenerationScope.THIS_CHAPTER -> "Chapter ${fromChapterOrdinal + 1} only"
                VoiceRegenerationScope.FROM_THIS_CHAPTER -> "Chapter ${fromChapterOrdinal + 1} onward"
            }
            "${voice.displayName} will narrate from $boundary. The previous audio is kept for 24 hours."
        }
    }

    fun revertVoiceChange(): Job = launchOperation("Restoring the previous voice", "voice_assignment_revert") {
        val snapshot = uiState.value
        val book = snapshot.selectedBook ?: error("Choose a book before reverting its cast")
        val change = services.retainedVoiceChanges(book.id, snapshot.characters.map(StoryCharacter::id))
            .maxByOrNull(RevertibleVoiceChange::expiresAtEpochMs)
            ?: error("The previous voice is no longer available")
        check(services.revertVoiceChange(change)) { "The previous voice is no longer available" }
        reduce(WhisperbookMutation.VoiceRetentionRefreshRequested)
        refreshStorageUsage()
        "Previous narration restored. Missing chapters will finish in the background."
    }

    fun cycleVoice(characterId: String) {
        val languageCode = uiState.value.selectedBook?.narrationLanguageCode
            ?: NarrationLanguage.ENGLISH.code
        val voices = services.availableVoices.filter { it.supportsLanguage(languageCode) }
        if (voices.isEmpty()) return
        val currentId = uiState.value.voiceAssignments[characterId]?.voiceId
        val index = voices.indexOfFirst { it.id == currentId }
        val nextIndex = if (index >= 0) (index + 1) % voices.size else 0
        assignVoice(characterId, voices[nextIndex].id)
    }

    fun completeOnboarding() = updateSettings { it.copy(onboardingComplete = true) }
    fun setAutoScroll(enabled: Boolean) = updateSettings { it.copy(autoScroll = enabled) }
    fun setKeepScreenAwake(enabled: Boolean) = updateSettings { it.copy(keepScreenAwake = enabled) }
    fun setLargerText(enabled: Boolean) = updateSettings { it.copy(largerText = enabled) }

    fun setAudioCacheLimit(bytes: Long) = launchOperation("Optimizing local audio storage", "audio_cache_update") {
        services.settingsRepository.update { it.copy(audioCacheLimitBytes = bytes) }
        services.audioSegmentStore.trimTo(bytes)
        refreshStorageUsage()
        null
    }

    fun clearMessage() {
        updateOperation(OperationState())
    }

    override fun onCleared() {
        cancelChapterSelection()
        stopVoicePreview()
        super.onCleared()
    }

    private fun openChapter(bookId: String, chapterId: String): Job {
        selectedChapterIdsByBook[bookId] = chapterId
        val chapterNumber = uiState.value.chapters.indexOfFirst { it.id == chapterId }
            .takeIf { it >= 0 }
            ?.plus(1)
        val status = chapterNumber
            ?.let { "Preparing Chapter $it audio on this device. You can keep using Whisperbook." }
            ?: "Preparing chapter audio on this device. You can keep using Whisperbook."
        val request = ++chapterSelectionRequest
        chapterSelectionJob?.cancel()
        reduce(WhisperbookMutation.ChapterLoadingChanged(chapterId))
        return viewModelScope.launch {
            updateOperation(OperationState(isBusy = true, statusMessage = status))
            try {
                services.playbackGateway.playBook(bookId, chapterId)
                if (request == chapterSelectionRequest) {
                    refreshStorageUsage()
                    updateOperation(OperationState())
                }
            } catch (cancellation: CancellationException) {
                if (request == chapterSelectionRequest) {
                    reduce(WhisperbookMutation.ChapterLoadingChanged(null))
                    updateOperation(OperationState())
                }
                throw cancellation
            } catch (failure: Throwable) {
                if (request == chapterSelectionRequest) {
                    reduce(WhisperbookMutation.ChapterLoadingChanged(null))
                    updateOperation(OperationState(
                        errorMessage = userFacingOperationError(
                            failure,
                            fallback = "This chapter could not be prepared.",
                        ),
                    ))
                }
            }
        }.also { chapterSelectionJob = it }
    }

    private fun playAdjacentChapter(offset: Int) {
        val snapshot = uiState.value
        val currentChapterId = currentStoreState.selectedChapterId ?: snapshot.selectedChapter?.id ?: return
        val currentIndex = snapshot.chapters.indexOfFirst { it.id == currentChapterId }
        val targetChapter = snapshot.chapters.getOrNull(currentIndex + offset) ?: return
        selectChapter(targetChapter.id)
    }

    private fun cancelChapterSelection() {
        chapterSelectionRequest += 1
        chapterSelectionJob?.cancel()
        chapterSelectionJob = null
        reduce(WhisperbookMutation.ChapterLoadingChanged(null))
        updateOperation(OperationState())
    }

    private fun rememberedChapterId(book: Book): String? =
        selectedChapterIdsByBook[book.id] ?: book.currentChapterId

    private fun stopVoicePreview() {
        voicePreviewJob?.cancel()
        voicePreviewJob = null
        services.voicePreviewPlayer.stop()
    }

    private fun refreshStorageUsage() {
        reduce(WhisperbookMutation.StorageRefreshRequested)
    }

    private fun changeNarrationLanguage(
        language: NarrationLanguage,
        install: Boolean,
    ) = launchOperation(
        if (install) "Adding ${language.displayName} for this book" else "Changing this book's language",
    ) {
        val snapshot = uiState.value
        val book = snapshot.selectedBook ?: error("Choose a book before changing its language")
        if (install && language.code !in snapshot.settings.installedLanguagePackCodes) {
            services.settingsRepository.update { current ->
                current.copy(installedLanguagePackCodes = current.installedLanguagePackCodes + language.code)
            }
        }
        if (book.narrationLanguageCode == language.code) {
            return@launchOperation if (install) {
                "${language.displayName} is ready for ${book.title}."
            } else {
                null
            }
        }
        services.applyNarrationLanguageToBook(book.id, language.code)
        refreshStorageUsage()
        "${book.title} now uses ${language.displayName}. Other books are unchanged."
    }

    private fun updateSettings(transform: (AppSettings) -> AppSettings) = launchOperation {
        services.settingsRepository.update(transform)
        null
    }

    private fun launchOperation(
        status: String? = null,
        diagnosticEvent: String? = null,
        block: suspend () -> String?,
    ) = viewModelScope.launch {
        val startedAtMs = monotonicNowMs()
        val isUserVisibleWork = status != null
        diagnosticEvent?.let { BetaDiagnostics.info("${it}_started") }
        if (isUserVisibleWork) {
            updateOperation(OperationState(isBusy = true, statusMessage = status))
        }
        try {
            val resultMessage = block()
            if (isUserVisibleWork || resultMessage != null) {
                updateOperation(OperationState(statusMessage = resultMessage))
            }
            diagnosticEvent?.let { event ->
                BetaDiagnostics.performance(
                    "${event}_completed",
                    mapOf("elapsed_ms" to (monotonicNowMs() - startedAtMs)),
                )
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            BetaDiagnostics.error(
                event = diagnosticEvent?.let { "${it}_failed" } ?: "ui_operation_failed",
                failure = failure,
                details = mapOf("elapsed_ms" to (monotonicNowMs() - startedAtMs)),
            )
            updateOperation(OperationState(
                errorMessage = userFacingOperationError(failure),
            ))
        }
    }

    class Factory(private val services: WhisperbookServices) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(WhisperbookViewModel::class.java))
            return WhisperbookViewModel(services) as T
        }
    }
}

private fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

internal fun voicePreviewText(characterName: String, languageCode: String = "en"): String {
    val name = characterName.trim().take(48).ifBlank { "this character" }
    val narrator = name.equals("Narrator", ignoreCase = true)
    return when (languageCode) {
        "fr" -> if (narrator) {
            "Il était une fois, chaque histoire commençait par une voix. Puis la page se tourna."
        } else {
            "Bonjour mes chers amis, je suis $name. Voici ma voix dans votre histoire."
        }
        "ar" -> if (narrator) {
            "كان يا ما كان في قديم الزمان، كل حكاية تبدأ بصوت. ثم انقلبت الصفحة."
        } else {
            "مرحبًا يا صديقي العزيز، أنا $name. هكذا سيكون صوتي في حكايتك."
        }
        else -> if (narrator) {
            "Once upon a time, every story began with a voice. Then the page turned."
        } else {
            "Hello there, my friend, I am $name. This is my voice in your story."
        }
    }
}

private data class LibraryState(
    val books: List<Book>,
    val selectedBook: Book?,
    val chapterPlan: List<ChapterPlanEntry>,
    val chapters: List<Chapter>,
    val selectedChapter: Chapter?,
    val characters: List<StoryCharacter>,
)

private data class SelectedBookPlanState(
    val book: Book?,
    val chapterPlan: List<ChapterPlanEntry>,
)

private data class SelectedBookChapterData(
    val headers: List<Chapter> = emptyList(),
    val plan: List<ChapterPlanEntry> = emptyList(),
)

private data class SessionState(
    val preparation: PreparationState?,
    val settings: AppSettings,
    val playback: PlaybackCursor?,
    val voiceAssignments: Map<String, CharacterVoiceAssignment>,
    val revertibleVoiceChange: RevertibleVoiceChange?,
    val pendingOperation: PendingOperationState,
)

private data class VoiceState(
    val assignments: Map<String, CharacterVoiceAssignment>,
    val revertibleChange: RevertibleVoiceChange?,
)

private data class VoiceRetentionLookup(
    val bookId: String?,
    val characterIds: List<String>,
    val revision: Long,
)

private data class PendingOperationState(
    val operation: OperationState,
    val chapterId: String?,
    val audioProgress: PlaybackPreparationProgress?,
)

private fun BookMp3ExportProgress.exportStatus(bookTitle: String): String = when (stage) {
    BookMp3ExportStage.PREPARING_AUDIO ->
        "Preparing chapter ${chapterNumber.coerceAtLeast(1)} of $totalChapters for $bookTitle"
    BookMp3ExportStage.ENCODING_MP3 -> "Encoding $bookTitle as MP3"
    BookMp3ExportStage.SAVING -> "Saving $bookTitle.mp3"
}

private fun Long.toFileSize(): String = when {
    this >= 1024L * 1024L -> "%.1f MB".format(this / (1024.0 * 1024.0))
    this >= 1024L -> "%.1f KB".format(this / 1024.0)
    else -> "$this bytes"
}

internal fun userFacingOperationError(
    failure: Throwable,
    fallback: String = "The local operation could not finish. Please try again.",
): String {
    val detail = failure.message?.trim()?.takeIf(String::isNotBlank)
    val exposesDatabaseDetails = generateSequence(failure) { it.cause }
        .any { it.javaClass.name.startsWith("android.database.sqlite.") } ||
        detail?.let { message ->
            message.contains("SQLITE_", ignoreCase = true) ||
                message.contains("while compiling:", ignoreCase = true) ||
                message.contains("too many SQL variables", ignoreCase = true) ||
                message.contains("database is locked", ignoreCase = true)
        } == true
    return detail?.takeIf { message ->
        !exposesDatabaseDetails && message.length <= MAX_USER_FACING_ERROR_LENGTH
    } ?: fallback
}

private const val MAX_USER_FACING_ERROR_LENGTH = 240

private fun PlaybackPreparationProgress.statusMessage(
    chapters: List<Chapter>,
    playback: PlaybackCursor?,
): String {
    val chapterNumber = chapters.indexOfFirst { it.id == chapterId }
        .takeIf { it >= 0 }
        ?.plus(1)
    val chapterLabel = chapterNumber?.let { "Chapter $it" } ?: "this chapter"
    val nextSegment = (completedSegments + 1).coerceAtMost(totalSegments)
    return if (
        playback?.isPlaying == true &&
        playback.bookId == bookId &&
        playback.chapterId == chapterId
    ) {
        "Playing $chapterLabel now. Preparing passage $nextSegment of $totalSegments in the background."
    } else {
        "Preparing passage $nextSegment of $totalSegments for $chapterLabel on this device."
    }
}

private data class StorageRefreshRequest(
    val books: List<BookStorageState>,
    val revision: Long,
)

private data class BookStorageState(
    val id: String,
    val privateSourcePath: String?,
    val preparationStage: com.whisperbook.app.domain.model.PreparationStage,
)

private fun PreparationStage.isParsingStage(): Boolean =
    this == PreparationStage.COPY_AND_VALIDATE || this == PreparationStage.READING_CHAPTERS

private fun PreparationStage.isUserConfirmationGate(): Boolean =
    this == PreparationStage.AWAITING_CHAPTER_SELECTION ||
        this == PreparationStage.AWAITING_NARRATION_SETUP ||
        this == PreparationStage.AWAITING_STORY_REVIEW

private fun Book.awaitsStoryReview(): Boolean =
    !storyReviewConfirmed && preparation.stage == PreparationStage.AWAITING_STORY_REVIEW

private fun Book.shouldReconcilePreparation(): Boolean {
    val state = preparation
    if (state.runState != PreparationRunState.RUNNING) return false
    if (state.stage == PreparationStage.READY || state.stage == PreparationStage.FAILED) return false
    if (state.stage.isUserConfirmationGate()) return false
    return state.stage.isParsingStage() ||
        (state.chapterPlanConfirmed && narrationSetupConfirmed)
}
