# Implementation

## Layout

```
app/src/main/java/com/thomaswcode/dictationapp/
  DictationApp.kt              Application + AppGraph (the object graph; the Windows Generic Host)
  core/                        pure Kotlin port of DictationApp.Core
    Logger.kt
    audio/     AudioFrame, AudioCapture(+Factory), AudioSink(+Factory), WavFileSink, WavData, WavReplayAudioCapture
    cleanup/   CleanupLevel/Tone, SpokenCommandNormaliser, ListFormatter, OutputValidator, PromptBuilder,
               WritingRules, DetailGuard, TextPostProcessor + Passthrough + Router, LlmPostProcessor, LunaClient
    dictionary/ DictionaryTerm, KeytermsSelector, CorrectionDiffer
    history/   DictationRecord, RecordStatus, RetentionPolicy, HistoryRepository, CostEstimator
    insertion/ InsertMethod, ForegroundContext(+Provider), TextInserter, Clipboard, Notifier, InsertionTextFormatter
    rules/     AppRule, AppRulesResolver, LegacyAppRules (settings migration)
    session/   DictationStateMachine, DictationStatus, StatusHub, DictationOrchestrator, WritingOptions
    settings/  AppSettings, JsonSettingsStore, SecretStore, SettingsApiKeyProvider, AppPaths, WritingProfile, Corrections
    transcription/ SessionOptions, Messages (+parser), TranscriptAssembler, StreamingTranscriber,
               AssemblyAiStreamingTranscriber (OkHttp WebSocket)
  platform/
    access/    DictationAccessibilityService, AccessibilityBridge (capture + insert), FieldInspector
    overlay/   BubbleView (Canvas), SnoozeTargetView, BubbleController (window, gestures, position)
    audio/     MicrophoneCapture (AudioRecord), InputDevices, WavPlayer
    AppLog, KeystoreSecretStore, SqliteHistoryRepository, AndroidServices (clipboard, notifier, retention)
  ui/          MainActivity + navigation, Home, History (+detail), Settings screens, rules/dictionary/correction,
               theme and shared components
app/src/debug/ DebugReceiver (adb hooks)
```

## Port of the core

Each Windows class became a Kotlin file with the same responsibilities and constants. Differences worth knowing:

- **Regexes** use `(?i)` only: Android's ICU engine rejects `(?U)` (its `\w` and `\b` are Unicode-aware
  already), and named groups are avoided; a unit test scans the sources for both. The "scratch that" marker is a
  private-use character rather than the word `SCRATCH`, so dictated text can never collide with it.
- **Settings** are an immutable `@Serializable data class`; `update { it.copy(...) }` replaces the Windows
  `Clone()` + mutate pattern. A write goes to a temp file that is synced to disk and then renamed over the old one
  in a single step (`Files.move` with `ATOMIC_MOVE`); a failed write keeps the settings as they were and reports to
  a toast. A corrupt file is renamed `.corrupt-<time>` and unknown keys and enum values fall back to defaults
  (`coerceInputValues`).
- **WritingProfile** serialises version 1 JSON with `terms`, `replacements` and `rules`.
  Import reads up to one million characters. It merges terms and corrections without regard to case.
  Matching rules keep their position. Android skips Windows process targets.
- **WritingRules** handles local formatting and applies substitutions to validated model edits.
  Global corrections come first, then package and website corrections. The last matching source wins.
  The router can finish confirmed simple replies locally within 16 words and 120 characters.
  A reconnect, open turn or marked pause excludes this shortcut. Shortening and re-cleaning request remote cleanup.
  Automatic shortening asks for full words and applies the app’s acronym and clipping preferences locally.
- `LlmPostProcessor` tries a model override first, then the primary model and ordered fallbacks.
  It removes duplicate IDs without regard to case. The default chain is `gpt-6-luna`, then `claude-haiku-5-5`.
  A missing key or HTTP 401 skips only that provider. The next eligible model can still run.
  Each attempt has four seconds within an eight-second total. Exhausting the chain returns locally formatted text.
- `LunaClient` posts to the fixed OpenAI Responses endpoint `https://api.openai.com/v1/responses`.
  It requests `stream: true`, `service_tier: "fast"`, `reasoning.effort: "none"` and `store: false`.
  Only the full response in the `response.completed` event goes through validation and token accounting.
  Partial text never reaches the editor. A broken stream uses the existing fallback chain.
  The four-second attempt limit includes reading the stream. Incoming events never reset the deadline.
  It accepts completed assistant messages with nonempty `output_text` and rejects incomplete responses and refusals.
  Responses includes cached reads in the input count. History subtracts them before pricing the two categories separately.
- The configurable endpoint applies only to Anthropic Messages. Its default is `https://api.anthropic.com`.
  The app selects the provider key by model ID. Only `gpt-6-luna` uses the OpenAI key.
  Both providers receive the same instructions and a transcript wrapped in `<transcript>` tags.
  Warm-up fetches Luna model metadata or requests an Anthropic token count without the transcript.
  Android uses OkHttp for Luna and the Anthropic Java SDK for Claude.
- Settings schema 4 upgrades the stock schema 3 configuration from Haiku alone to Luna Fast followed by Haiku.
  A different primary ID, a custom endpoint or an existing fallback list preserves the previous selection.
- Both clients use `OutputValidator` for introductions, length and word overlap.
  `DetailGuard` checks units, quantities, dates, negation and list items. It recognises English numbers through billions.
  An explicit correction can replace one word in a repeated dated phrase.
  “The smaller room on Tuesday? Sorry, I mean the larger room on Tuesday” keeps the second choice.
  A tone edit can retain both phrases. The validator compares the final choice on each side.
  The check preserves later references to the smaller room and checks their order against the dates.
- Settings schema 5 changes every saved `universal-3-5-pro` selection to Realtime Agent 3.7 manual once.
  Both new settings and new sessions default to manual. Other model choices survive migration.
- **Transcriber** uses an OkHttp WebSocket. Both Agent choices send `assemblyai-stt-3-7-realtime-agent`.
  Manual mode adds `mode=manual` and omits silence thresholds and the silence tail.
  Both use `ForceEndpoint` then `Terminate`. Rejected audio sends signal a fault.
- In manual mode the latest formatted final turn can start cleanup before the billing summary.
  It must answer `ForceEndpoint`. A prior partial transcript is optional. A duplicate closed turn does not qualify.
  Its last word needs a positive end timestamp within the audio sent before `ForceEndpoint`.
  The gap must be under nine seconds. This leaves one second of margin before the ten-second safety timeout.
  An uncertain turn or an audio backlog over 1.5 seconds makes the app wait for the summary.
  An unconfirmed ending goes to Retry.
  WAV replays can use the remaining 2.5 s shutdown budget for a late summary. Live dictation gives billing up to 1 s.
- `KeytermsSelector` ranks starred terms first. Within each group direct matches outrank filenames in technical contexts.
  Usage count, last use and addition time break ties. Only existing terms enter the selection.
  The app checks the selection once both the foreground lookup and stream connection finish.
  It updates the stream if the terms or their order changed. Ranking uses the app, title and host locally.
  Cleanup also ranks terms against the transcript.
- `TechnicalVocabulary` matches saved filenames across word boundaries, hyphens and spoken dots.
  It keeps the dot count and extension, skips ambiguous matches and recognises Wispr Flow, `pnpm build` and `pnpm dev`.
- `DetailGuard` recognises a corrected quantity across a dash or sentence break. Signs and decimals remain significant.
  `ListFormatter` joins a split count at the start of a bullet. A matching count alone cannot confirm the item survived.
- **Orchestrator**: a single-reader `Channel` of control events (Press, Release, HandsFree, Cancel, Interrupt);
  each session runs as a coroutine that `select`s on connect / release / cancel / fault / interrupt / cap, exactly
  like the Windows `Task.WhenAny`, and re-checks the discard after each select so it wins a tie with the release.
  The microphone starts before the field lookup; a release before `Begin` stops it and closes the frame channel at
  once. A discard is honoured only while recording; Interrupt (the service going away) saves a Failed record with
  the audio. The WAV is finished only after its record is saved, so a crash leaves an unfinished file that
  `InterruptedRecordings` repairs and lists at the next start. Live dictations and History's Insert go through one
  `deliver` step (rule, checks, toasts, a clipboard lock shared with Retry). Helper jobs (connect, sender,
  silent-mic watcher, cap timer) live in a per-session supervisor that is cancelled when the session ends; each
  dictation logs one line of phase times (no text).
- **Overlap** starts a second live bubble session after the first microphone stops.
  Each session has its own state machine. Only the current session controls the bubble.
  The second waits for the previous job before delivery. Caller requests, WAV simulations and retries stay exclusive.
- **History** stores the website host and serialised app options in SQLite. Schema 3 adds nullable `writing_options`.
  Retry reuses the saved style. History previews pass the raw transcript to cleanup without replaying the WAV.
  A confirmed turn can reach delivery before billing arrives. A later summary updates only the cost column.
  Reconnected streams use recording duration for the estimate.

## Accessibility service

- Config: focus, click, selection and window events; `flagRetrieveInteractiveWindows` (to see the keyboard
  window), `flagReportViewIds` (browser address bars), `canRetrieveWindowContent`, and `isAccessibilityTool`
  (Android 14+ hides views an app marks data-sensitive, such as Gmail's whole compose screen, from any other
  service). No package filter.
- Every relevant event schedules an evaluation, debounced by 80 ms: the keyboard's top edge comes from the
  `TYPE_INPUT_METHOD` window's bounds, the field from `findFocus(FOCUS_INPUT)` (ignoring fields inside the keyboard
  itself; for Compose, whose host View reports the focus, the focused editable virtual node underneath), and
  `FieldInspector` rules out non-editable, password and numeric fields. Each change of decision is logged at debug
  level ("Bubble: eligible=…").
- `AccessibilityBridge` is the orchestrator's `ForegroundContextProvider` and `TextInserter`. Capture records the
  package, app label, window title and the browser URL: the address bar by view id, focused window first,
  address-shaped text only; when the bar has scrolled away, the last address seen in the last three minutes
  (`UrlMemory`), which the service refreshes at every evaluation. Insertion runs on the main thread: refresh the
  node, read the text and selection (treating hint text as empty unless the field shows signs of real text),
  and format the spacing. The bridge checks focus, node identity, package and window before insertion.
  After `ACTION_SET_TEXT`, it reads immediately and retries the read after 16 and 80 ms if needed.
  A confirmed write moves the cursor. Only an explicit rejection with unchanged text permits a fallback paste.
  The bridge rechecks focus and contents before pasting. Uncertain writes leave a copy for manual review.
- Placeholders reported as text: WhatsApp's empty fields report their placeholder as the text, with no hint text
  and `isShowingHintText` false. The chat box is an EditText that reports "Message" but none of the cursor actions
  TextView adds whenever it holds real text (`ACTION_SET_SELECTION`, movement granularities), and no cursor
  (`FieldInspector.looksLikeStandIn`). That shape alone is no proof, since a custom field with a real draft can look
  the same: `reportsTextWithoutCursor` also needs Android's own sign that the field is empty (a TextView offers the
  rendering-info extra but not the character-location extra while it holds no text: `platformReportsEmpty`) or
  WhatsApp's chat-box id. Such a proven-empty field, which refuses a paste (TextView pastes only at a cursor), gets
  the dictation through `ACTION_SET_TEXT`. An unproven one keeps its text, gets the dictation at its end, and the
  dictation is also copied (`InsertionResult.leftOnClipboard`, an "Inserted and copied" toast). `DUMP_FOCUS` logs the
  extras so the marker can be checked on a device. The search bar holds
  one zero-width space with the cursor after it: `FieldInspector.showsPlaceholder` checks short,
  single-line text whose cursor is not at its end in fields that offer `ACTION_SET_SELECTION`: it moves the cursor
  to the end of the reported text, which a field refuses beyond its real text (TextView and Compose both do), and
  puts it back when accepted. A field that does not report its cursor is only checked when the text would be
  spliced in directly (at the end, where a missing cursor counts as being), never before a paste, which must land
  at the field's own cursor. A placeholder counts as an empty field and is pasted into rather than replaced.

## Bubble

- Two `TYPE_ACCESSIBILITY_OVERLAY` windows (bubble and hide target), `FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN |
  FLAG_LAYOUT_NO_LIMITS`, cut-out mode ALWAYS, positioned in screen coordinates (the same space as the keyboard
  window bounds). Hidden means `GONE` + `FLAG_NOT_TOUCHABLE`, so it never blocks touches.
- `BubbleView` draws the circle, microphone glyph, level bars (heights from `LevelMeter`, smoothed, with a slight
  wobble so a steady voice still looks alive), the hands-free pill and outcome rings on a Canvas, invalidating
  every frame only while animating.
- `LevelMeter` (in `core/audio`, fed each frame's peak by the orchestrator) scales the bars to the user's voice, in
  decibels: the noise is the third-quietest of the last 30 frames, a frame 10 dB above it is speech, and the
  average speaking level is a plain mean over the first 10 speech frames, then a moving average (8% per frame, each
  frame counted as at most 10 dB away, so a tap barely moves it). The bars are full 5 dB above the average speaking
  level and empty 6 dB above the noise, kept 12 to 25 dB below the speaking level: without the 12 dB limit, sustained
  speech without a quiet frame became the noise reading and emptied the bars mid-sentence. Frames at or
  below −80 dBFS are ignored, and the bars stay down until speech has been heard. Every step is relative, so the
  same speech shows the same bars at any microphone volume. The orchestrator keeps one meter for the microphone
  across dictations; a replayed test WAV gets a fresh one.
- `BubbleController` owns gesture handling (confirm-press timer, tap/hold threshold, slide-to-cancel, drag,
  snap animation, snooze drop target), visibility, idle shrink, opacity and haptics, and persists the side and
  height after a drag.

## Dictation for another app

- `ui/DictateActivity` (exported, action `com.thomaswcode.dictationapp.action.DICTATE`, translucent, never recreated
  for a configuration change) checks `callingPackage` against `CALLERS` and refuses anyone else, asks for the
  microphone if needed, then starts the session with `DictationOrchestrator.dictateFor(CallerRequest)`.
- `CallerRequest` carries a `ForegroundContext` made from the caller's package and label, so the field lookup is
  skipped and the caller's app rule applies. The session is hands-free from the start, and its status has
  `forCaller`, which keeps the bubble hidden. At the insertion step `handBack` completes `CallerRequest.text` with the
  cleaned text instead of calling the `TextInserter`, and counts it inserted only once the caller confirms it took it
  (`took`, within 5 s). If the caller abandoned the request first, or never confirms, the text is copied instead.
  `finish` completes it with null on every other ending. The accessibility service going away does not interrupt it.
- The activity returns the text as `RecognizerIntent.EXTRA_RESULTS`, the same result Android's speech screen gives.
  `onStop` finishes its dictation through `finishFor`, which goes through the orchestrator's queue, so it also
  reaches a dictation not yet started and never touches another (Android silences a background microphone).
  `onDestroy`, always after `onStop`, abandons the request.

## Microphone

`AudioRecord` with `VOICE_RECOGNITION` at 16 kHz mono PCM16, which is AssemblyAI's format, so there is no
resampling. A dedicated thread reads 50 ms frames. Silence fills any remaining space in the last frame.
`stop()` joins the thread (≤400 ms) so the final frame reaches the socket before the channel closes. The chosen
input device is set as preferred; without one, the phone's own microphone is preferred whenever another input is
connected. A chosen Bluetooth headset is brought up by selecting its output with the same address as the
communication device (`BluetoothRoute`; Android 11: `startBluetoothSco`, state from the sticky SCO broadcast);
the phone's microphone records until the link is up, then the recording switches devices between frames; after
2.5 s without the link it stays on the phone's microphone and the capture factory toasts once per run.

## Tests

`./gradlew testDebugUnitTest` (see decisions.md for what is covered). Robolectric runs the history repository
against Android's SQLite with FTS4, exercises the retention pass on real files, and drives the insertion routes and
microphone selection with shadowed accessibility nodes and audio devices.

### Silent microphone startup

When only the built-in microphone is available, the recorder leaves that route in place.
If its first 300 ms contain only zero samples, it restarts once during recording.
A non-zero sample ends this check. The restart excludes muted inputs, clients silenced by
Android and Bluetooth routing. If a recording of at least half a second ends without words
or a usable signal, a message asks the user to check microphone access.
