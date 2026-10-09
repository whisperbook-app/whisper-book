# Whisperbook implementation map

The selected direction is the blue **Woodland Paper Theatre** system. The visual pack contains nine portrait mobile screens plus a deterministic navigation graph.

## Shared visual contract

- Deep midnight-blue layered paper for global surfaces.
- Warm cream paper for readable content and controls.
- Terracotta curtains, tan wood, and restrained brass as supporting accents.
- Tactile papercraft depth with gentle contact shadows; controls remain visually conventional and large enough for touch.
- Storybook serif for titles, readable sans serif for actions and metadata.
- Persistent bottom navigation: **Library**, **Listen**, **Settings**.
- Offline and on-device processing are always communicated as reassurance, never as a warning.

## Screen inventory

| ID | Screen | Primary purpose | Main destinations |
| --- | --- | --- | --- |
| 01 | Welcome | Explain the private, offline promise and start first import | Library, Import book |
| 02 | Library | Browse books, resume listening, or add a file | Import book, Book details, Now playing, Settings |
| 03 | Import book | Select a PDF or EPUB and confirm local processing | Processing, Library |
| 04 | Processing | Show extraction, character detection, and voice-assignment progress | Story preview, Book details, Library |
| 04b | Story preview | Review the character bible and each chapter's speaker-labelled passages, correct attributions, adjust voice settings in a sheet, then generate voices | Processing, Library |
| 05 | Now playing | Listen, seek, change chapter, set sleep controls, or open synchronized reading | Book details, Voice cast, Current chapter, Library, Settings |
| 06 | Book details | Show progress, chapters and the locked voice settings; start or resume playback | Now playing, Voice cast, Library |
| 07 | Voice cast | Preview and override automatic character-to-voice assignments | Book details, Now playing |
| 08 | Settings | Manage local voices, storage, listening and new-book defaults, pause defaults, and accessibility | Library, Now playing |
| 09 | Current chapter | Read along with speaker-colored passages synchronized to narration | Now playing, Voice cast, Library, Settings |

## State and implementation notes

- Import and processing should survive app backgrounding and expose resumable state.
- Processing stages: chapter extraction, dialogue/character detection, story review, voice assignment, and audio preparation.
- Journey: Import → Parsing → Chapter review → Narration setup → Processing (reading the story) → Story preview → Generate voices → Processing → Now playing.
- The story preview reuses the read-along passage cards without playback controls; it has no approved screen asset yet.
- `VoiceConfigPanel` (`ui/screens/VoiceConfigPanel.kt`) is the stateless panel for narrator, voice pace, phrasing and an Advanced pauses row (clause and sentence sliders via `PauseSliderPair`, **Automatic (model)**, **Use `<language>` defaults**) plus a Test button. It appears in three places:
  - **Narration Setup**: under Language, replacing the old Narrator panel. Edits save straight to the book.
  - **Story Preview**: a summary line above **Generate voices** with an **Edit** action that opens `VoiceConfigSheet`, a `ModalBottomSheet` hosting the same panel with the language read-only.
  - **Book Details**: the same panel, locked and read-only, with "Set when voices were generated". Pace, phrasing and pauses lock once `storyReviewConfirmed` is true.
- Settings is grouped into **Listening** (Playback speed, Sleep timer, Keep screen awake), **New books** (Default voice pace, Default phrasing) and **Advanced: pauses** (one row per language with the two sliders, Automatic and reset). Playback speed changes only the player; voice pace is baked into new audio.
- Screens keep their content clear of the floating background-status card: the shell measures the card (`onSizeChanged`) and passes its height plus its offset as bottom `contentPadding`, so the confirm and **Generate voices** actions stay reachable while the card is visible, even when it is expanded or the text is large.
- The voice-cast screen must expose automatic assignments without implying perfect detection; every assignment is editable.
- The player streams chapter audio from locally generated/cached segments and preloads the next segment.
- The current-chapter screen follows the same segment timeline as audio playback and scrolls the active passage into view.
- Speaker identity uses a text label and colored rail in addition to tint, so the distinction never depends on color alone.
- Passage colors remain stable across playback and voice editing: Narrator blue, Elara burgundy, Fox orange.
- The Library and Book Details screens own durable reading/listening progress.
- All network-dependent controls are intentionally absent from the core flow.

## Assets

- `screens/01-welcome.png`
- `screens/02-library.png`
- `screens/03-import-book.png`
- `screens/04-processing.png`
- `screens/05-now-playing.png`
- `screens/06-book-details.png`
- `screens/07-voice-cast.png`
- `screens/08-settings.png`
- `screens/09-current-chapter.png`
- `navigation/navigation-graph.svg`
- `navigation/navigation-graph.png`
