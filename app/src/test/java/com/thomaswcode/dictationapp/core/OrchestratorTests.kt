package com.thomaswcode.dictationapp.core

import com.thomaswcode.dictationapp.core.audio.AudioCapture
import com.thomaswcode.dictationapp.core.audio.AudioCaptureFactory
import com.thomaswcode.dictationapp.core.audio.AudioFrame
import com.thomaswcode.dictationapp.core.audio.AudioSink
import com.thomaswcode.dictationapp.core.audio.AudioSinkFactory
import com.thomaswcode.dictationapp.core.audio.WavFileSink
import com.thomaswcode.dictationapp.core.audio.WavReplayAudioCapture
import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.PostProcessRequest
import com.thomaswcode.dictationapp.core.cleanup.PostProcessResult
import com.thomaswcode.dictationapp.core.cleanup.TextPostProcessor
import com.thomaswcode.dictationapp.core.cleanup.Tone
import com.thomaswcode.dictationapp.core.dictionary.DictionaryTerm
import com.thomaswcode.dictationapp.core.history.CostEstimator
import com.thomaswcode.dictationapp.core.history.DictationRecord
import com.thomaswcode.dictationapp.core.history.HistoryRepository
import com.thomaswcode.dictationapp.core.history.HistoryStats
import com.thomaswcode.dictationapp.core.history.RecordStatus
import com.thomaswcode.dictationapp.core.insertion.Clipboard
import com.thomaswcode.dictationapp.core.insertion.ForegroundContext
import com.thomaswcode.dictationapp.core.insertion.ForegroundContextProvider
import com.thomaswcode.dictationapp.core.insertion.InsertMethod
import com.thomaswcode.dictationapp.core.insertion.InsertionOutcome
import com.thomaswcode.dictationapp.core.insertion.InsertionResult
import com.thomaswcode.dictationapp.core.insertion.Notifier
import com.thomaswcode.dictationapp.core.insertion.TextInserter
import com.thomaswcode.dictationapp.core.insertion.ToastKind
import com.thomaswcode.dictationapp.core.rules.AppRule
import com.thomaswcode.dictationapp.core.session.CallerRequest
import com.thomaswcode.dictationapp.core.session.DictationOrchestrator
import com.thomaswcode.dictationapp.core.session.DictationState
import com.thomaswcode.dictationapp.core.session.DictationStateMachine
import com.thomaswcode.dictationapp.core.session.DictationTrigger
import com.thomaswcode.dictationapp.core.session.RetryResult
import com.thomaswcode.dictationapp.core.session.RetryScheduler
import com.thomaswcode.dictationapp.core.session.StatusHub
import com.thomaswcode.dictationapp.core.settings.AppPaths
import com.thomaswcode.dictationapp.core.settings.AppSettings
import com.thomaswcode.dictationapp.core.transcription.BeginMessage
import com.thomaswcode.dictationapp.core.transcription.SessionOptions
import com.thomaswcode.dictationapp.core.transcription.StreamingTranscriber
import com.thomaswcode.dictationapp.core.transcription.StreamingTranscriberFactory
import com.thomaswcode.dictationapp.core.transcription.TerminationMessage
import com.thomaswcode.dictationapp.core.transcription.TurnMessage
import com.thomaswcode.dictationapp.core.transcription.WordInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

// ---------------------------------------------------------------- fakes

class FakeCapture : AudioCapture {
    override var onFrame: ((AudioFrame) -> Unit)? = null
    override var onFault: ((Throwable) -> Unit)? = null
    override var onCompleted: (() -> Unit)? = null

    @Volatile var running = false

    override fun start() {
        running = true
    }

    override fun stop() {
        running = false
    }

    override fun close() = stop()

    /** A frame from the microphone; like a real one, nothing arrives once it is stopped. */
    fun emit(fill: Byte, peak: Float = 0.4f) {
        if (running) onFrame?.invoke(AudioFrame(ByteArray(AudioFrame.FRAME_BYTES) { fill }, peak, 0))
    }
}

class FakeSink(override val path: String, private val probe: (() -> Int)? = null) : AudioSink {
    @Volatile override var bytesWritten = 0L

    @Volatile var completed = false

    /** What the probe said when the recording was finished (the number of saved records, say). */
    @Volatile var probeAtComplete: Int? = null

    @Volatile var discarded = false

    override fun write(pcm16: ByteArray) {
        bytesWritten += pcm16.size
    }

    override fun complete() {
        completed = true
        probeAtComplete = probe?.invoke()
    }

    override fun discard() {
        discarded = true
    }

    override fun close() = Unit
}

class FakeTranscriber(private val autoConnect: Boolean = false, private val autoTurnText: String? = null) : StreamingTranscriber {
    private val begin = CompletableDeferred<BeginMessage>()
    val frames = AtomicInteger()

    /** The fill byte of every frame sent, in order. */
    val sent = CopyOnWriteArrayList<Byte>()

    @Volatile var shutdownCalled = false

    /** When set, shutdown fails like a socket that dropped during the handshake. */
    @Volatile var shutdownError: Throwable? = null

    /** When false, shutdown returns no Termination summary. */
    @Volatile var sendTermination = true

    /** Raise a socket fault after the release, when the session no longer selects on it, then return no summary. */
    @Volatile var faultBeforeShutdown = false

    /** The billed session length the Termination summary reports (0: not reported). */
    @Volatile var sessionSeconds = 0.0

    /** The audio the Termination summary says was processed. */
    @Volatile var processedSeconds = 3.0

    /** When set, connecting ends in a TimeoutCancellationException, as a withTimeout around it does. */
    @Volatile var connectTimesOut = false

    @Volatile var aborted = false
    override var onTurn: ((TurnMessage) -> Unit)? = null
    override var onFault: ((Throwable) -> Unit)? = null
    override val isConnected: Boolean get() = begin.isCompleted && !aborted
    override val connectLatencyMs: Long? = 5

    @Volatile var keyterms: List<String>? = null

    override suspend fun connect(options: SessionOptions): BeginMessage {
        keyterms = options.keyterms
        if (connectTimesOut) withTimeout(1) { awaitCancellation() }
        if (autoConnect) begin.complete(BeginMessage("auto"))
        return begin.await()
    }

    override fun sendAudio(pcm16: ByteArray) {
        sent += pcm16[0]
        if (frames.incrementAndGet() == 1 && autoTurnText != null) onTurn?.invoke(TurnMessage(0, true, true, autoTurnText, autoTurnText))
    }

    override fun updateConfiguration(keyterms: List<String>?, prompt: String?) {
        this.keyterms = keyterms
    }

    /** When set, the closing turn is reported at once and the summary waits for this gate (the real order). */
    @Volatile var summaryGate: CompletableDeferred<Unit>? = null

    override suspend fun shutdown(hardCapMs: Long, onTurnsClosed: (() -> Unit)?): TerminationMessage? {
        summaryGate?.let { gate ->
            shutdownCalled = true
            onTurnsClosed?.invoke()
            gate.await()
            return TerminationMessage(audioDurationSeconds = 3.0, sessionDurationSeconds = sessionSeconds)
        }

        shutdownCalled = true
        shutdownError?.let { throw it }
        if (faultBeforeShutdown) {
            onFault?.invoke(IOException("socket dropped"))
            return null
        }

        return if (sendTermination) TerminationMessage(audioDurationSeconds = processedSeconds, sessionDurationSeconds = sessionSeconds) else null
    }

    override fun abort() {
        aborted = true
        begin.completeExceptionally(IOException("aborted"))
    }

    fun completeConnect() = begin.complete(BeginMessage("s1"))

    fun failConnect(e: Throwable) = begin.completeExceptionally(e)

    fun raiseTurn(order: Int, text: String, endOfTurn: Boolean, formatted: Boolean = false, endMs: Double? = null) =
        onTurn?.invoke(TurnMessage(order, formatted, endOfTurn, text, text, words = endMs?.let { listOf(WordInfo(0.0, it, text)) }))

    /** The connection drops, as a network fault would. */
    fun drop() = onFault?.invoke(IOException("socket dropped"))
}

class FakeInserter : TextInserter {
    val inserted = CopyOnWriteArrayList<Pair<String, InsertMethod>>()
    var outcome = InsertionOutcome.Inserted

    /** Inserted, but not sure it landed as intended, so also left on the clipboard. */
    var leftOnClipboard = false

    override suspend fun insert(text: String, target: ForegroundContext, method: InsertMethod): InsertionResult {
        inserted += text to method
        return InsertionResult(outcome, if (outcome == InsertionOutcome.Inserted) null else "nope", text, leftOnClipboard)
    }
}

class FakeClipboard : Clipboard {
    val texts = CopyOnWriteArrayList<String>()

    override suspend fun setText(text: String) {
        texts += text
    }
}

class FakeNotifier : Notifier {
    val toasts = CopyOnWriteArrayList<Triple<String, String, ToastKind>>()

    @Volatile var micRequested = false

    override fun toast(title: String, message: String, kind: ToastKind) {
        toasts += Triple(title, message, kind)
    }

    override fun requestMicrophonePermission() {
        micRequested = true
    }
}

class FakePostProcessor : TextPostProcessor {
    val requests = CopyOnWriteArrayList<PostProcessRequest>()

    @Volatile var gate: CompletableDeferred<Unit>? = null

    @Volatile var respond: (String) -> PostProcessResult = { raw -> PostProcessResult(raw.uppercase(), true, "test-model", null) }

    override suspend fun process(rawTranscript: String, request: PostProcessRequest): PostProcessResult {
        requests += request
        gate?.await()
        return respond(rawTranscript)
    }
}

class InMemoryHistory : HistoryRepository {
    val records = CopyOnWriteArrayList<DictationRecord>()
    private var nextId = 1L

    override suspend fun initialise() = Unit

    override suspend fun insert(record: DictationRecord): Long {
        record.id = nextId++
        records += record.copy()
        return record.id
    }

    override suspend fun update(record: DictationRecord) {
        records.replaceAll { if (it.id == record.id) record.copy() else it }
    }

    override suspend fun updateCost(id: Long, cost: Double) {
        records.replaceAll { if (it.id == id) it.copy(costEstimate = cost) else it }
    }

    override suspend fun get(id: Long) = records.firstOrNull { it.id == id }?.copy()

    override suspend fun search(query: String?, limit: Int) = records.sortedByDescending { it.createdAt }.take(limit)

    override suspend fun latest() = records.maxByOrNull { it.createdAt }

    override suspend fun delete(id: Long) {
        records.removeIf { it.id == id }
    }

    override suspend fun deleteOlderThan(olderThan: Long) = emptyList<String>()

    override suspend fun clearAudioOlderThan(olderThan: Long) = emptyList<String>()

    override suspend fun stats() = HistoryStats(records.size, 0.0, 0, 0)

    override suspend fun deleteAll() = emptyList<String>().also { records.clear() }

    override suspend fun referencedAudioPaths() = records.mapNotNull { it.audioPath }.toSet()
}

// ---------------------------------------------------------------- tests

class DictationStateMachineTest {
    @Test
    fun fullHappyPath() {
        val m = DictationStateMachine()
        assertEquals(DictationState.Arming, m.fire(DictationTrigger.Press))
        assertEquals(DictationState.Recording, m.fire(DictationTrigger.BeginReceived))
        assertEquals(DictationState.Finalising, m.fire(DictationTrigger.Release))
        assertEquals(DictationState.PostProcessing, m.fire(DictationTrigger.HandshakeComplete))
        assertEquals(DictationState.Inserting, m.fire(DictationTrigger.PostProcessed))
        assertEquals(DictationState.Idle, m.fire(DictationTrigger.Inserted))
    }

    @Test
    fun releaseBeforeBeginFinalisesInsteadOfCancelling() {
        val m = DictationStateMachine()
        m.fire(DictationTrigger.Press)
        assertEquals(DictationState.Finalising, m.fire(DictationTrigger.Release))
    }

    @Test
    fun armingFailurePathsReturnToIdle() {
        for (t in listOf(DictationTrigger.ConnectTimeout, DictationTrigger.SocketFault, DictationTrigger.Cancel, DictationTrigger.Failed)) {
            val m = DictationStateMachine()
            m.fire(DictationTrigger.Press)
            assertEquals(t.name, DictationState.Idle, m.fire(t))
        }
    }

    @Test
    fun cancelIsIgnoredOnceTheDictationStoppedRecording() {
        // A discard is only possible while recording; after the release the dictation always finishes.
        val m = DictationStateMachine()
        m.fire(DictationTrigger.Press)
        m.fire(DictationTrigger.BeginReceived)
        m.fire(DictationTrigger.Release)
        assertEquals(DictationState.Finalising, m.fire(DictationTrigger.Cancel))
        m.fire(DictationTrigger.HandshakeComplete)
        assertEquals(DictationState.PostProcessing, m.fire(DictationTrigger.Cancel))
        m.fire(DictationTrigger.PostProcessed)
        assertEquals(DictationState.Inserting, m.fire(DictationTrigger.Cancel))
    }

    @Test
    fun capReachedFinalisesAndNothingHeardGoesIdle() {
        val m = DictationStateMachine()
        m.fire(DictationTrigger.Press)
        m.fire(DictationTrigger.BeginReceived)
        assertEquals(DictationState.Finalising, m.fire(DictationTrigger.CapReached))
        assertEquals(DictationState.Idle, m.fire(DictationTrigger.NothingHeard))
    }

    @Test
    fun pressWhileBusyIsIgnoredAndFlashes() {
        var flashes = 0
        val m = DictationStateMachine(onPressIgnored = { flashes++ })
        m.fire(DictationTrigger.Press)
        m.fire(DictationTrigger.BeginReceived)
        assertEquals(DictationState.Recording, m.fire(DictationTrigger.Press))
        assertEquals(1, flashes)
    }

    @Test
    fun irrelevantTriggersAreIgnoredInEveryState() {
        for (state in DictationState.entries) {
            for (trigger in DictationTrigger.entries) {
                // Every pair either has a defined target or is ignored; nothing throws.
                DictationStateMachine.next(state, trigger)
            }
        }

        val m = DictationStateMachine()
        assertEquals(DictationState.Idle, m.fire(DictationTrigger.Inserted))
        assertEquals(DictationState.Idle, m.fire(DictationTrigger.Release))
    }
}

/** End-to-end orchestration with in-memory fakes for every platform seam (ported from the Windows tests). */
class DictationOrchestratorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val capture = FakeCapture()
    private val sinks = CopyOnWriteArrayList<FakeSink>()
    private val transcribers = CopyOnWriteArrayList<FakeTranscriber>()
    private var transcriberFactory: () -> FakeTranscriber = { FakeTranscriber() }
    private var replayPath: String? = null
    @Volatile private var replaySpeed: Double? = null
    private var sinkProbe: (() -> Int)? = null
    private var lookupGate: CompletableDeferred<Unit>? = null
    private var lookupTimeoutMs = DictationOrchestrator.LOOKUP_TIMEOUT_MS
    private val scheduledRetries = CopyOnWriteArrayList<Long>()
    private val editable = ForegroundContext(7, "com.whatsapp", "WhatsApp", "Chat", null, true, false, "EditText")
    private var context = editable
    private val inserter = FakeInserter()
    private val clipboard = FakeClipboard()
    private val notifier = FakeNotifier()
    private val post = FakePostProcessor()
    private val history = InMemoryHistory()
    private val settings = FixedSettings(AppSettings(appRules = listOf(AppRule(packageGlob = "com.whatsapp", tone = Tone.Casual, level = CleanupLevel.Light, hint = "chat"))))
    private val hub = StatusHub()
    private var micGranted = true
    private val flashes = AtomicInteger()
    private val lookups = AtomicInteger()
    private lateinit var orchestrator: DictationOrchestrator

    /** The session creates these asynchronously after press(); wait for them rather than racing. */
    private val transcriber: FakeTranscriber
        get() {
            waitFor("transcriber created") { transcribers.isNotEmpty() }
            return transcribers.last()
        }

    private val sink: FakeSink
        get() {
            waitFor("sink created") { sinks.isNotEmpty() }
            return sinks.last()
        }

    private fun start() {
        orchestrator = DictationOrchestrator(
            captures = object : AudioCaptureFactory {
                override fun createMicrophone(deviceKey: String?) = capture

                override fun createWavReplay(path: String, speed: Double): AudioCapture {
                    replaySpeed = speed
                    return if (replayPath != null) WavReplayAudioCapture(path, 50.0) else capture
                }
            },
            sinks = AudioSinkFactory { path -> FakeSink(path, sinkProbe).also { sinks += it } },
            transcribers = StreamingTranscriberFactory { transcriberFactory().also { transcribers += it } },
            foreground = ForegroundContextProvider {
                lookups.incrementAndGet()
                lookupGate?.await()
                context
            },
            inserter = inserter,
            clipboard = clipboard,
            notifier = notifier,
            postProcessor = post,
            history = history,
            settings = settings,
            hub = hub,
            paths = AppPaths(tmp.root),
            logger = NoLogger,
            hasMicrophonePermission = { micGranted },
            lookupTimeoutMs = lookupTimeoutMs,
            retries = RetryScheduler { scheduledRetries += it },
            connectTimeoutMs = 300,
            releaseGraceMs = 400,
        )
        orchestrator.start(scope)
        scope.launch { hub.flashed.collect { flashes.incrementAndGet() } }
    }

    @After
    fun stop() = scope.cancel()

    private fun waitFor(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(5)
        }
    }

    private fun waitForState(state: DictationState) = waitFor("state $state") { orchestrator.state == state }

    /**
     * Arming is entered as soon as the press is dispatched, but the session job attaches the frame handler and
     * starts the microphone a moment later; frames emitted before that would be dropped.
     */
    private fun waitForArmed() {
        waitForState(DictationState.Arming)
        waitFor("microphone started") { capture.running }
    }

    private fun waitForIdleSession() {
        waitFor("idle") { orchestrator.state == DictationState.Idle }
        runBlocking { orchestrator.currentSessionJob?.join() }
    }

    private fun dictate(text: String, handsFree: Boolean = false) {
        val previousStreams = transcribers.size
        orchestrator.press()
        if (handsFree) orchestrator.enterHandsFree()
        waitForArmed()
        capture.emit(1)
        // The microphone can start while the previous recording is still the last entry.
        waitFor("new transcriber") { transcribers.size > previousStreams }
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(2)
        transcriber.raiseTurn(0, text, endOfTurn = true, formatted = true)
        orchestrator.release()
        waitForIdleSession()
    }

    @Test
    fun aSecondRecordingCanStartWhileCleanupRunsAndResultsStayOrdered() {
        val gate = CompletableDeferred<Unit>()
        post.gate = gate
        start()
        orchestrator.press()
        waitForArmed()
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        transcriber.raiseTurn(0, "First.", true, true)
        orchestrator.release()
        waitFor("first cleanup") { post.requests.size == 1 }
        orchestrator.press()
        waitFor("second stream") { transcribers.size == 2 }
        post.gate = null
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        transcriber.raiseTurn(0, "Second.", true, true)
        orchestrator.release()
        waitForState(DictationState.Inserting)
        assertTrue(inserter.inserted.isEmpty())
        gate.complete(Unit)
        waitForIdleSession()
        assertEquals(listOf("First.", "Second."), history.records.map { it.rawTranscript })
    }

    @Test
    fun aMissingSummaryWithoutAConfirmedTurnKeepsTheRecording() {
        transcriberFactory = { FakeTranscriber().also { it.sendTermination = false } }
        start()
        dictate("Possibly incomplete.")
        assertTrue(inserter.inserted.isEmpty())
        assertEquals(RecordStatus.Failed, history.records.single().status)
        assertEquals(1, scheduledRetries.size)
    }

    @Test
    fun recleanUsesTheSavedAppRuleWithoutChangingHistory() {
        start()
        dictate("By the way.")
        settings.update { it.copy(appRules = emptyList()) }
        val record = history.records.single()
        runBlocking { orchestrator.reclean(record, true) }
        assertTrue(post.requests.last().acronyms)
        assertTrue(post.requests.last().concise)
        assertTrue(post.requests.last().forceRemote)
        assertEquals("chat", post.requests.last().appHint)
        assertFalse(record.shortened)
        assertEquals("By the way.", record.rawTranscript)
    }

    @Test
    fun holdInsertsCleanedTextAndRecordsHistory() {
        start()
        orchestrator.press()
        waitForArmed()
        waitFor("hub arming") { hub.current.state == DictationState.Arming }

        // Audio captured before the socket is ready must be buffered, not lost.
        capture.emit(1)
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        waitFor("buffered frame flushed") { transcriber.frames.get() == 1 }

        capture.emit(2)
        transcriber.raiseTurn(0, "hello world", endOfTurn = false)
        waitFor("live text") { hub.current.liveText == "hello world" }
        transcriber.raiseTurn(0, "Hello world.", endOfTurn = true, formatted = true)
        orchestrator.release()
        waitForIdleSession()

        assertEquals(listOf("HELLO WORLD." to InsertMethod.Direct), inserter.inserted.toList())
        assertTrue(transcriber.shutdownCalled)
        assertTrue(sink.completed)
        val record = history.records.single()
        assertEquals(RecordStatus.Inserted, record.status)
        assertEquals("Hello world.", record.rawTranscript)
        assertEquals("HELLO WORLD.", record.cleanedText)
        assertEquals("com.whatsapp", record.packageName)
        assertEquals(Tone.Casual, record.tone)
        assertEquals(sink.path, record.audioPath)
        assertTrue(record.costEstimate!! > 0)
        assertEquals("chat", post.requests.single().appHint)
        assertEquals("WhatsApp", post.requests.single().appName)
        assertEquals(DictationState.Idle, hub.current.state)
        assertNull(hub.current.badge)
    }

    @Test
    fun manualSpeechModeUsesTheAgentWithNoAutomaticSilenceOverride() {
        val query = SessionOptions(speechModel = AppSettings.SPEECH_MODEL_AGENT_MANUAL, minTurnSilenceMs = 1000, maxTurnSilenceMs = 3600).buildQueryString()
        assertTrue(query.contains("speech_model=assemblyai-stt-3-7-realtime-agent&mode=manual"))
        assertFalse(query.contains("turn_silence"))
    }

    @Test
    fun theConciseRuleAppliesOnNormalReleaseEvenAtLevelNone() {
        settings.update { it.copy(appRules = listOf(AppRule(packageGlob = "com.whatsapp", concise = true)), defaultCleanupLevel = CleanupLevel.None) }
        start()
        orchestrator.press()
        orchestrator.enterHandsFree()
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        transcriber.raiseTurn(0, "A long message.", true, true)
        orchestrator.release()
        waitForIdleSession()
        val request = post.requests.single()
        assertTrue(request.concise)
        assertEquals(CleanupLevel.Medium, request.level)
        assertEquals("A LONG MESSAGE.", inserter.inserted.single().first)
        assertTrue(history.records.single().shortened)
    }

    @Test
    fun tapStartsHandsFreeAndReleaseStopsIt() {
        start()
        orchestrator.press()
        orchestrator.enterHandsFree()
        waitFor("hands-free published") { hub.current.handsFree && hub.current.isActive }
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        assertTrue(hub.current.handsFree)
        capture.emit(1)
        transcriber.raiseTurn(0, "Hands free.", true, true)
        orchestrator.release()
        waitForIdleSession()
        assertEquals("HANDS FREE.", inserter.inserted.single().first)
        assertFalse(hub.current.handsFree)
    }

    @Test
    fun releaseBeforeBeginWaitsForTheConnectionThenFlushes() {
        start()
        orchestrator.press()
        waitForArmed()
        capture.emit(1)
        capture.emit(2)
        orchestrator.release()
        waitForState(DictationState.Finalising)
        transcriber.raiseTurn(0, "Late start.", true, true)
        transcriber.completeConnect()
        waitForIdleSession()
        assertEquals(2, transcriber.frames.get())
        assertEquals("LATE START.", inserter.inserted.single().first)
    }

    @Test
    fun cancelDiscardsTheDictation() {
        start()
        orchestrator.press()
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        transcriber.raiseTurn(0, "Never mind.", true, true)
        orchestrator.cancel()
        waitForIdleSession()
        assertTrue(inserter.inserted.isEmpty())
        assertTrue(history.records.isEmpty())
        assertTrue(sink.discarded)
        assertTrue(transcriber.aborted)
        assertEquals("Discarded", hub.current.badge)
    }

    @Test
    fun silentCancelLeavesNoBadge() {
        start()
        orchestrator.press()
        waitForArmed()
        orchestrator.cancel(silent = true)
        waitForIdleSession()
        assertNull(hub.current.badge)
        assertTrue(history.records.isEmpty())
    }

    @Test
    fun noTextFieldGoesToClipboardWithToast() {
        context = editable.copy(isEditable = false, editableReason = "no-input-focus")
        start()
        dictate("Copy me.")
        assertTrue(inserter.inserted.isEmpty())
        assertEquals(listOf("COPY ME."), clipboard.texts.toList())
        assertEquals(RecordStatus.CopiedOnly, history.records.single().status)
        assertTrue(notifier.toasts.any { it.first == "Copied to clipboard" })
    }

    @Test
    fun passwordFieldIsNeverTypedInto() {
        context = editable.copy(isPassword = true)
        start()
        dictate("secret words")
        assertTrue(inserter.inserted.isEmpty())
        assertEquals(RecordStatus.CopiedOnly, history.records.single().status)
        assertTrue(notifier.toasts.any { it.first == "Copied to clipboard" && it.second.contains("password") })
    }

    @Test
    fun anInsertionThatFailsIsCopiedAndReported() {
        inserter.outcome = InsertionOutcome.Failed
        start()
        dictate("Keep me.")
        val record = history.records.single()
        assertEquals(RecordStatus.Failed, record.status)
        assertEquals("nope", record.failureReason)
        assertEquals(listOf("KEEP ME."), clipboard.texts.toList())
        assertTrue(notifier.toasts.any { it.first == "Could not insert" && it.second.endsWith("Text copied to the clipboard.") })
    }

    @Test
    fun anInsertionThatMayNotHaveLandedAsIntendedSaysItWasAlsoCopied() {
        inserter.leftOnClipboard = true
        start()
        dictate("Maybe.")
        assertEquals(RecordStatus.Inserted, history.records.single().status)
        assertEquals("also copied", hub.current.badge)
        assertEquals("Inserted and copied", notifier.toasts.single().first)
    }

    @Test
    fun historyInsertGoesThroughTheSameDeliveryWithTheDestinationRule() {
        settings.update { it.copy(appRules = listOf(AppRule(packageGlob = "com.google.android.gm", insertMethod = InsertMethod.Paste))) }
        context = editable.copy(packageName = "com.google.android.gm", appLabel = "Gmail")
        start()

        // The stored text's joining space belonged to the field it first went into.
        val result = runBlocking { orchestrator.reinsert(" Stored words.") }
        assertEquals(InsertionOutcome.Inserted, result.outcome)
        assertEquals(listOf("Stored words." to InsertMethod.Paste), inserter.inserted.toList())
        assertTrue(history.records.isEmpty())

        context = editable.copy(isEditable = false, editableReason = "no-input-focus")
        assertEquals(InsertionOutcome.CopiedOnly, runBlocking { orchestrator.reinsert(" Stored words.") }.outcome)
        assertEquals(listOf("Stored words."), clipboard.texts.toList())
        assertTrue(notifier.toasts.any { it.first == "Copied to clipboard" })
    }

    @Test
    fun historyInsertWaitsForTheDictationToFinish() {
        start()
        orchestrator.press()
        waitForArmed()
        assertEquals(InsertionOutcome.Failed, runBlocking { orchestrator.reinsert("Stored words.") }.outcome)
        assertTrue(inserter.inserted.isEmpty())
        assertTrue(notifier.toasts.any { it.second == "Finish the current dictation first." })
        orchestrator.cancel()
        waitForIdleSession()
    }

    @Test
    fun aConnectionThatNeverComesKeepsRecordingAndSavesTheDictationForARetry() {
        start()
        orchestrator.press()
        waitForArmed()
        capture.emit(1)
        transcriber.failConnect(IOException("no network"))
        waitFor("offline shown") { hub.current.streamOffline }
        // Still recording: the microphone goes on and its frames are written.
        assertTrue(capture.running)
        capture.emit(2)
        waitFor("second frame written") { sink.bytesWritten == 2L * AudioFrame.FRAME_BYTES }
        orchestrator.release()
        waitForIdleSession()
        val record = history.records.single()
        assertEquals(RecordStatus.Failed, record.status)
        assertTrue(record.failureReason!!.startsWith(DictationOrchestrator.OFFLINE_REASON))
        assertEquals(sink.path, record.audioPath)
        assertTrue(sink.completed)
        assertEquals(listOf(record.id), scheduledRetries.toList())
        assertTrue(notifier.toasts.any { it.first == "Network dropped" && it.second.contains("when you are back online") })
        assertEquals("Saved for retry", hub.current.badge)
        assertTrue(inserter.inserted.isEmpty())
    }

    @Test
    fun aDropMidRecordingKeepsTheWordsAndTheAudioEvenWithStoreAudioOff() {
        settings.update { it.copy(storeAudio = false) }
        start()
        orchestrator.press()
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        transcriber.raiseTurn(0, "Half a sentence.", endOfTurn = true)
        transcriber.drop()
        capture.emit(2)
        orchestrator.release()
        waitForIdleSession()
        val record = history.records.single()
        assertEquals(RecordStatus.Failed, record.status)
        assertEquals("Half a sentence.", record.rawTranscript)
        // Kept for the retry even with "Store audio" off; it goes once the retry has transcribed it.
        assertEquals(sinks.first().path, record.audioPath)
        assertEquals(listOf(record.id), scheduledRetries.toList())
    }

    @Test
    fun offlineWithNothingRecordedOnlySaysSo() {
        start()
        orchestrator.press()
        waitForArmed()
        transcriber.failConnect(IOException("no network"))
        waitFor("offline shown") { hub.current.streamOffline }
        orchestrator.release()
        waitForIdleSession()
        assertTrue(history.records.isEmpty())
        assertTrue(scheduledRetries.isEmpty())
        assertTrue(notifier.toasts.any { it.first == "Network dropped" && it.second == "Nothing was recorded." })
    }

    @Test
    fun aDroppedConnectionReconnectsSendsTheUnheardAudioAgainAndJoinsTheTurns() {
        start()
        orchestrator.press()
        val first = transcriber
        first.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        waitFor("frame 1 sent") { first.sent.size == 1 }
        // Turn 0 closes over frame 1 (0-100 ms); frame 2 belongs to the open turn 1 when the connection drops.
        first.raiseTurn(0, "Hello.", endOfTurn = true, formatted = true, endMs = 100.0)
        capture.emit(2)
        waitFor("frame 2 sent") { first.sent.size == 2 }
        first.raiseTurn(1, "wor", endOfTurn = false)
        first.drop()
        waitFor("offline shown") { hub.current.streamOffline }
        capture.emit(3) // said during the outage
        waitFor("reconnecting") { transcribers.size == 2 }
        val second = transcribers.last()
        second.completeConnect()
        waitFor("back online") { !hub.current.streamOffline }
        capture.emit(4)
        // Frame 1 is covered by a closed turn; frames 2 and 3 are sent again, then the live frame 4.
        waitFor("frames sent again") { second.sent.toList() == listOf<Byte>(2, 3, 4) }
        second.raiseTurn(0, "World.", endOfTurn = true, formatted = true)
        orchestrator.release()
        waitForIdleSession()
        assertEquals("HELLO. WORLD.", inserter.inserted.single().first)
        assertEquals("Hello. World.", history.records.single().rawTranscript)
        assertTrue(scheduledRetries.isEmpty())
    }

    @Test
    fun aBacklogTheServerDidNotProcessIsSavedForARetryNotInserted() {
        start()
        orchestrator.press()
        waitForArmed()
        repeat(20) { capture.emit((it + 1).toByte()) } // 2 s said while offline
        transcriber.failConnect(IOException("no network"))
        waitFor("offline shown") { hub.current.streamOffline }
        // The connection comes back at the release: the 2 s go out at once, and the summary says only 0.2 s was processed.
        transcriberFactory = { FakeTranscriber(autoTurnText = "Only the start.").apply { processedSeconds = 0.2 } }
        orchestrator.release()
        waitFor("reconnecting") { transcribers.size == 2 }
        transcribers.last().completeConnect()
        waitForIdleSession()
        assertTrue(inserter.inserted.isEmpty())
        assertEquals(RecordStatus.Failed, history.records.single().status)
        assertTrue(history.records.single().failureReason!!.contains("catch up"))
    }

    @Test
    fun aConnectionThatComesBackJustAfterTheReleaseStillInserts() {
        start()
        orchestrator.press()
        waitForArmed()
        capture.emit(1)
        capture.emit(2)
        transcriber.failConnect(IOException("no network"))
        waitFor("offline shown") { hub.current.streamOffline }
        // The next connection hears the words as soon as the audio reaches it, before the shutdown handshake.
        transcriberFactory = { FakeTranscriber(autoTurnText = "Back in time.") }
        orchestrator.release()
        waitFor("reconnecting") { transcribers.size == 2 }
        val second = transcribers.last()
        second.completeConnect()
        waitForIdleSession()
        assertEquals(listOf<Byte>(1, 2), second.sent.toList())
        assertEquals("BACK IN TIME.", inserter.inserted.single().first)
    }

    @Test
    fun nothingHeardWritesNoRecordAndRemovesAudio() {
        start()
        orchestrator.press()
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        orchestrator.release()
        waitForIdleSession()
        assertTrue(history.records.isEmpty())
        assertTrue(sink.discarded)
        assertTrue(post.requests.isEmpty())
        assertEquals("Nothing heard", hub.current.badge)
    }

    @Test
    fun cleanupFailureInsertsRawTextWithBadge() {
        post.respond = { raw -> PostProcessResult(raw, false, null, "a:http-429") }
        start()
        dictate("Raw words.")
        assertEquals("Raw words.", inserter.inserted.single().first)
        val record = history.records.single()
        assertEquals("", record.cleanedText)
        assertEquals("a:http-429", record.failureReason)
        assertEquals("cleanup skipped", hub.current.badge)
    }

    @Test
    fun aThirdRecordingCannotOvertakeTwoPendingDeliveries() {
        val gate = CompletableDeferred<Unit>()
        post.gate = gate
        start()
        orchestrator.press()
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        transcriber.raiseTurn(0, "Busy.", true, true)
        orchestrator.release()
        waitForState(DictationState.PostProcessing)
        orchestrator.press()
        waitFor("second stream") { transcribers.size == 2 }
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        transcriber.raiseTurn(0, "Next.", true, true)
        orchestrator.release()
        waitForState(DictationState.PostProcessing)
        orchestrator.press()
        waitFor("flash") { flashes.get() == 1 }
        gate.complete(Unit)
        waitForIdleSession()
        assertEquals(2, transcribers.size)
        assertEquals(2, history.records.size)
    }

    @Test
    fun missingMicrophonePermissionAsksForItAndRecordsNothing() {
        micGranted = false
        start()
        orchestrator.press()
        waitFor("microphone permission requested") { notifier.micRequested }
        waitForIdleSession()
        assertTrue(notifier.micRequested)
        assertTrue(notifier.toasts.any { it.first == "Microphone blocked" })
        assertTrue(history.records.isEmpty())
        assertFalse(capture.running)
    }

    @Test
    fun socketFailureDuringShutdownKeepsAudioAsFailedInsteadOfInserting() {
        start()
        orchestrator.press()
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        transcriber.raiseTurn(0, "The start of a longer", endOfTurn = false)
        transcriber.shutdownError = IOException("Streaming connection lost during shutdown")
        orchestrator.release()
        waitForIdleSession()
        assertTrue(inserter.inserted.isEmpty())
        val record = history.records.single()
        assertEquals(RecordStatus.Failed, record.status)
        assertEquals(sink.path, record.audioPath)
        assertTrue(notifier.toasts.any { it.first == "Network dropped" })
        assertEquals(listOf(record.id), scheduledRetries.toList())
    }

    @Test
    fun faultAfterReleaseWithoutSummaryIsNotInserted() {
        start()
        orchestrator.press()
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        transcriber.raiseTurn(0, "Cut off", endOfTurn = false)
        transcriber.faultBeforeShutdown = true
        orchestrator.release()
        waitForIdleSession()
        assertTrue(inserter.inserted.isEmpty())
        assertEquals(RecordStatus.Failed, history.records.single().status)
    }

    @Test
    fun insertMethodFollowsTheAppTheTextLandsIn() {
        settings.update { it.copy(appRules = listOf(AppRule(packageGlob = "com.google.android.gm", insertMethod = InsertMethod.Paste, tone = Tone.Neutral))) }
        start()
        orchestrator.press()
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        transcriber.raiseTurn(0, "Moved apps.", true, true)
        context = editable.copy(windowId = 9, packageName = "com.google.android.gm", appLabel = "Gmail")
        orchestrator.release()
        waitForIdleSession()
        // Paste from Gmail's rule; the tone chosen where the dictation started (no WhatsApp rule: default) is kept.
        assertEquals(InsertMethod.Paste, inserter.inserted.single().second)
        assertEquals(Tone.Neutral, post.requests.single().tone)
    }

    @Test
    fun changingToAnAppWithADifferentStyleCopiesForReview() {
        start()
        orchestrator.press()
        waitForArmed()
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        waitFor("rule resolved") { hub.current.tone == Tone.Casual }
        transcriber.raiseTurn(0, "Moved apps.", true, true)
        context = editable.copy(windowId = 9, packageName = "other")
        orchestrator.release()
        waitForIdleSession()
        assertTrue(inserter.inserted.isEmpty())
        assertEquals(RecordStatus.CopiedOnly, history.records.single().status)
    }

    @Test
    fun anAddressThatCannotBeReadAtInsertionIsNoMove() {
        // Gmail on the web pastes; the address bar scrolled away while the email was dictated.
        settings.update { it.copy(appRules = listOf(AppRule(urlHost = "mail.google.com", insertMethod = InsertMethod.Paste))) }
        context = editable.copy(packageName = "com.android.chrome", appLabel = "Chrome", url = "mail.google.com/mail/u/0")
        start()
        orchestrator.press()
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        transcriber.raiseTurn(0, "Dear Sam.", true, true)
        context = context.copy(url = null, urlSource = "none")
        orchestrator.release()
        waitForIdleSession()
        assertEquals(InsertMethod.Paste, inserter.inserted.single().second)
    }

    @Test
    fun appRuleInsertMethodIsPassedToTheInserter() {
        settings.update { it.copy(appRules = listOf(AppRule(packageGlob = "com.whatsapp", insertMethod = InsertMethod.Paste))) }
        start()
        dictate("Paste this.")
        assertEquals(InsertMethod.Paste, inserter.inserted.single().second)
    }

    @Test
    fun rankedTermsFollowTheWindowAndTranscriptWithoutAddingTheTitle() {
        val frequent = (1..100).map { DictionaryTerm("unused$it", useCount = 10) }
        settings.update { it.copy(dictionary = frequent + DictionaryTerm("DailyBoard") + DictionaryTerm("ProjectLog")) }
        context = editable.copy(windowTitle = "DailyBoard private title")
        start()
        dictate("Open ProjectLog.")
        val speech = transcriber.keyterms.orEmpty()
        assertEquals(100, speech.size)
        assertTrue("DailyBoard" in speech)
        assertFalse("DailyBoard private title" in speech)
        val selected = post.requests.single().keyterms
        assertTrue("DailyBoard" in selected)
        assertTrue("ProjectLog" in selected)
        assertFalse("DailyBoard private title" in selected)
    }

    @Test
    fun dictionaryUsageIsCounted() {
        settings.update { it.copy(dictionary = listOf(DictionaryTerm("LSHTM", addedAt = 2), DictionaryTerm("unused", addedAt = 1))) }
        start()
        dictate("I work at LSHTM.")
        val terms = settings.current.dictionary.associateBy { it.term }
        assertEquals(1, terms.getValue("LSHTM").useCount)
        assertEquals(0, terms.getValue("unused").useCount)
        assertEquals(listOf("LSHTM", "unused"), post.requests.single().keyterms)
    }

    @Test
    fun releaseBeforeBeginStopsTheMicrophoneAtOnce() {
        // Nothing said after the release is recorded or uploaded, even while the connection is still being set up.
        transcriberFactory = { FakeTranscriber(autoTurnText = "Pre-release words.") }
        start()
        orchestrator.press()
        waitForArmed()
        capture.emit(1)
        orchestrator.release()
        waitFor("microphone stopped at the release") { !capture.running }
        assertFalse(transcriber.isConnected)
        capture.emit(2) // a real microphone delivers nothing after stop
        transcriber.completeConnect()
        waitForIdleSession()

        assertEquals(1, transcriber.frames.get())
        assertEquals(AudioFrame.FRAME_BYTES.toLong(), sink.bytesWritten)
        assertEquals("PRE-RELEASE WORDS.", inserter.inserted.single().first)
    }

    @Test
    fun theMicrophoneStartsBeforeTheFieldLookup() {
        lookupGate = CompletableDeferred()
        start()
        orchestrator.press()
        waitFor("microphone started while the lookup is still running") { capture.running }
        waitFor("transcriber created") { transcribers.isNotEmpty() }
        lookupGate!!.complete(Unit)
        orchestrator.cancel()
        waitForIdleSession()
    }

    @Test
    fun aReleaseDuringASlowFieldLookupStopsTheMicrophoneAtOnce() {
        lookupGate = CompletableDeferred()
        start()
        orchestrator.press()
        waitFor("microphone started") { capture.running }

        orchestrator.release()
        waitFor("microphone stopped while the lookup is still running") { !capture.running }

        lookupGate!!.complete(Unit)
        transcriber.completeConnect()
        waitForIdleSession()
    }

    @Test
    fun aPressWhileARetryStreamsFlashesBusyAndStartsNothing() {
        val wav = File(tmp.root, "failed.wav").path
        WavFileSink(wav).apply {
            write(ByteArray(AudioFrame.FRAME_BYTES * 4) { 3 })
            complete()
        }
        replayPath = wav
        transcriberFactory = { FakeTranscriber(autoConnect = true, autoTurnText = "Recovered text.") }
        post.gate = CompletableDeferred()
        start()
        val id = runBlocking { history.insert(DictationRecord(createdAt = 1, updatedAt = 1, status = RecordStatus.Failed, audioPath = wav)) }

        val retry = scope.async { orchestrator.retry(id) }
        waitFor("the retry is cleaning up") { post.requests.size == 1 }
        orchestrator.press()
        waitFor("busy flash") { flashes.get() == 1 }
        assertEquals(DictationState.Idle, orchestrator.state)
        assertEquals(1, transcribers.size)

        post.gate!!.complete(Unit)
        assertTrue(runBlocking { retry.await() })
    }

    @Test
    fun aFieldLookupThatNeverReturnsDoesNotHoldTheDictation() {
        // A hung app must not keep a hands-free dictation recording before its time limit is even running.
        lookupGate = CompletableDeferred() // never answered
        lookupTimeoutMs = 200
        start()
        orchestrator.press()
        orchestrator.enterHandsFree()
        waitFor("microphone started") { capture.running }
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        transcriber.raiseTurn(0, "Still here.", endOfTurn = true, formatted = true)
        orchestrator.release()
        waitForIdleSession()

        // Neither lookup answered, so there was no field to type into: the text is on the clipboard.
        assertEquals(listOf("STILL HERE."), clipboard.texts.toList())
    }

    @Test
    fun deletingADictationStopsItsRetry() {
        val wav = File(tmp.root, "failed.wav").path
        WavFileSink(wav).apply {
            write(ByteArray(AudioFrame.FRAME_BYTES * 4) { 3 })
            complete()
        }
        replayPath = wav
        transcriberFactory = { FakeTranscriber(autoConnect = true, autoTurnText = "Deleted text.") }
        post.gate = CompletableDeferred()
        start()
        val id = runBlocking { history.insert(DictationRecord(createdAt = 1, updatedAt = 1, status = RecordStatus.Failed, audioPath = wav)) }
        val retry = scope.async { orchestrator.retry(id) }
        waitFor("the retry is cleaning up") { post.requests.size == 1 }

        orchestrator.cancelRetry(id)

        assertFalse(runBlocking { withTimeout(5_000) { retry.await() } })
        assertTrue(clipboard.texts.isEmpty())
        assertTrue(notifier.toasts.none { it.first.startsWith("Retry") })
        // The orchestrator is free again (this fake transcriber connects at once, so the dictation is soon recording).
        orchestrator.press()
        waitFor("a new dictation started") { orchestrator.state != DictationState.Idle }
        orchestrator.cancel()
        waitForIdleSession()
    }

    @Test
    fun aRetryWhoseConnectionTimesOutReportsAFailure() {
        val wav = File(tmp.root, "failed.wav").path
        WavFileSink(wav).apply {
            write(ByteArray(AudioFrame.FRAME_BYTES * 4) { 3 })
            complete()
        }
        replayPath = wav
        transcriberFactory = { FakeTranscriber().apply { connectTimesOut = true } }
        start()
        val id = runBlocking { history.insert(DictationRecord(createdAt = 1, updatedAt = 1, status = RecordStatus.Failed, audioPath = wav)) }

        // A timeout is a failure the user is told about, not a cancellation that ends the Retry without a word.
        assertFalse(runBlocking { withTimeout(5_000) { orchestrator.retry(id) } })
        assertTrue(notifier.toasts.any { it.first == "Retry failed" })
        assertEquals("retry: Connection timed out", runBlocking { history.get(id) }!!.failureReason)
    }

    @Test
    fun aDiscardWinsOverAReleaseThatArrivedWithIt() {
        lookupGate = CompletableDeferred()
        start()
        orchestrator.press()
        waitFor("microphone started") { capture.running }
        orchestrator.cancel()
        orchestrator.release()
        Thread.sleep(50)
        lookupGate!!.complete(Unit)
        waitForIdleSession()

        // Discarded, not failed: had the release won, the unconnected session would have timed out into "Failed".
        assertEquals("Discarded", hub.current.badge)
        assertTrue(notifier.toasts.none { it.first == "Dictation failed" || it.first == "Network error" })
        assertTrue(sink.discarded)
        assertTrue(inserter.inserted.isEmpty())
        assertTrue(history.records.isEmpty())
        assertTrue(transcriber.aborted)
    }

    @Test
    fun cancelAfterTheCheckMarkIsIgnoredAndTheDictationFinishes() {
        // A discard is only possible while recording: after ✓ the dictation always finishes.
        post.gate = CompletableDeferred()
        start()
        orchestrator.press()
        orchestrator.enterHandsFree()
        waitForArmed()
        capture.emit(1)
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        transcriber.raiseTurn(0, "Keep me.", endOfTurn = true, formatted = true)
        orchestrator.release()
        waitFor("hub shows the dictation finishing") { hub.current.state == DictationState.PostProcessing }
        orchestrator.cancel()
        Thread.sleep(50)
        post.gate!!.complete(Unit)
        waitForIdleSession()

        assertEquals("KEEP ME.", inserter.inserted.single().first)
        assertEquals(RecordStatus.Inserted, history.records.single().status)
    }

    @Test
    fun serviceTeardownWhileRecordingKeepsTheDictationForRetry() {
        start()
        orchestrator.press()
        waitForArmed()
        capture.emit(1)
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        transcriber.raiseTurn(0, "half a thought", endOfTurn = false)
        orchestrator.interrupt()
        waitForIdleSession()

        val record = history.records.single()
        assertEquals(RecordStatus.Failed, record.status)
        assertEquals(DictationOrchestrator.INTERRUPTED_REASON, record.failureReason)
        assertEquals("half a thought", record.rawTranscript)
        assertTrue(record.audioPath != null && sink.completed)
        assertTrue(inserter.inserted.isEmpty())
        assertTrue(transcriber.aborted)
    }

    @Test
    fun serviceTeardownAfterTheReleaseLetsTheDictationFinish() {
        post.gate = CompletableDeferred()
        start()
        orchestrator.press()
        waitForArmed()
        capture.emit(1)
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        transcriber.raiseTurn(0, "Finish me.", endOfTurn = true, formatted = true)
        orchestrator.release()
        waitFor("cleaning up") { hub.current.state == DictationState.PostProcessing }
        orchestrator.interrupt()
        post.gate!!.complete(Unit)
        waitForIdleSession()

        assertEquals(RecordStatus.Inserted, history.records.single().status)
    }

    @Test
    fun theRecordingIsFinishedOnlyAfterItsRecordIsSaved() {
        // Until then its header keeps the "unfinished" marker, so a crash during cleanup or insertion leaves a file the
        // next start recovers into History instead of an orphan the sweep deletes.
        sinkProbe = { history.records.size }
        start()
        dictate("Saved first.")
        assertEquals(1, sink.probeAtComplete)
    }

    @Test
    fun anErrorInTheSessionStillKeepsTheDictation() {
        // An Error escaped the old catch and lost the dictation (the ICU regex crash): it is caught and saved now.
        post.respond = { throw ExceptionInInitializerError("boom") }
        start()
        dictate("Kept anyway.")

        val record = history.records.single()
        assertEquals(RecordStatus.Failed, record.status)
        assertTrue(record.audioPath != null)
    }

    @Test
    fun aBusyMicrophoneIsNotReportedAsBlocked() {
        start()
        orchestrator.press()
        waitForArmed()
        capture.onFault?.invoke(com.thomaswcode.dictationapp.core.audio.MicrophoneUnavailableException("The microphone did not start; another app may be using it."))
        waitForIdleSession()

        assertTrue(notifier.toasts.any { it.first == "Microphone unavailable" })
        assertFalse(notifier.micRequested)
    }

    @Test
    fun costIsEstimatedFromTheBilledSession() {
        transcriberFactory = { FakeTranscriber().also { it.sessionSeconds = 4.0 } }
        start()
        dictate("Billed.")
        // The fake session reports 3 s of audio in a 4 s session: AssemblyAI bills the session.
        assertEquals(com.thomaswcode.dictationapp.core.history.CostEstimator.sttCost(settings.current.speechModel, 4.0), history.records.single().costEstimate!!, 1e-9)
    }

    @Test
    fun aReplayedTestRecordingDoesNotTeachTheBarsItsLevel() {
        // A test recording peaks near full scale, far above a voice; had the microphone's meter learned it, the next
        // dictation's quiet voice would show empty bars.
        val room = 0.0013f // -58 dBFS
        val voice = 0.01f // -40 dBFS
        start()

        /** Records until the bubble shows the recording (after which only frames change its level), feeds [frames], and finishes. */
        fun session(n: Int, wavPath: String?, frames: () -> Unit) {
            if (wavPath == null) orchestrator.press() else orchestrator.simulateDictationFromWav(wavPath)
            waitForArmed()
            waitFor("transcriber $n") { transcribers.size == n }
            transcribers[n - 1].completeConnect()
            waitFor("bubble recording") { hub.current.state == DictationState.Recording }
            frames()
            transcribers[n - 1].raiseTurn(0, "Words.", endOfTurn = true, formatted = true)
            orchestrator.release()
            waitForIdleSession()
        }

        var learned = 0f
        session(1, null) {
            repeat(5) { capture.emit(1, room) }
            repeat(15) {
                capture.emit(1, voice)
                capture.emit(1, voice * 1.4f)
            }
            capture.emit(1, voice)
            learned = hub.current.level
        }
        assertTrue("the voice fills the bars: $learned", learned >= 0.5f)

        session(2, File(tmp.root, "test.wav").path) {
            repeat(3) { capture.emit(1, room) }
            repeat(30) { capture.emit(1, 0.9f) }
        }

        var shown = 0f
        session(3, null) {
            repeat(2) { capture.emit(1, room) }
            capture.emit(1, voice)
            shown = hub.current.level
        }
        assertEquals(learned, shown, 0.05f)
    }

    @Test
    fun aRecurringCleanupProblemIsReportedOncePerRun() {
        post.respond = { raw -> PostProcessResult(raw.uppercase(), true, "b", null, configurationProblem = "The Anthropic key may not use a.") }
        start()
        dictate("One.")
        dictate("Two.")
        assertEquals(1, notifier.toasts.count { it.second == "The Anthropic key may not use a." })
    }

    @Test
    fun retryThatEndsWithoutASummaryKeepsTheEarlierWords() {
        val wav = File(tmp.root, "failed.wav").path
        WavFileSink(wav).apply {
            write(ByteArray(AudioFrame.FRAME_BYTES * 4) { 3 })
            complete()
        }
        replayPath = wav
        transcriberFactory = { FakeTranscriber(autoConnect = true, autoTurnText = "Recov").also { it.sendTermination = false } }
        start()
        val id = runBlocking {
            history.insert(DictationRecord(createdAt = 1, updatedAt = 1, status = RecordStatus.Failed, audioPath = wav, rawTranscript = "the earlier, longer words"))
        }
        val ok = runBlocking { orchestrator.retry(id) }

        assertFalse(ok)
        val record = history.records.single()
        assertEquals(RecordStatus.Failed, record.status)
        assertEquals("the earlier, longer words", record.rawTranscript)
        assertTrue(record.failureReason!!.contains("did not finish"))
        assertTrue(clipboard.texts.isEmpty())
    }

    @Test
    fun theCleanupStartsOnceTheClosingTurnIsInBeforeTheSummary() {
        start()
        orchestrator.press()
        val t = transcriber
        t.summaryGate = CompletableDeferred()
        t.sessionSeconds = 4.0
        t.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(1)
        t.raiseTurn(0, "Early words.", endOfTurn = true, formatted = true)
        orchestrator.release()
        // Inserted while the summary is still on its way.
        waitFor("inserted before the summary") { inserter.inserted.isNotEmpty() }
        t.summaryGate!!.complete(Unit)
        waitForIdleSession()
        val record = history.records.single()
        assertEquals("Early words.", record.rawTranscript)
        // The summary still sets the billed length, once it arrives.
        assertEquals(CostEstimator.sttCost(settings.current.speechModel, 4.0), record.costEstimate!!, 1e-9)
    }

    @Test
    fun anAutomaticRetryCopiesTheTextAndDropsAudioKeptOnlyForIt() {
        settings.update { it.copy(storeAudio = false) }
        val wav = File(tmp.root, "kept.wav").also { f -> WavFileSink(f.path).apply { write(ByteArray(AudioFrame.FRAME_BYTES * 4) { 3 }); complete() } }
        transcriberFactory = { FakeTranscriber(autoConnect = true, autoTurnText = "Saved words.") }
        replayPath = wav.path
        start()
        val id = runBlocking {
            history.insert(DictationRecord(createdAt = System.currentTimeMillis(), updatedAt = 1, status = RecordStatus.Failed, audioPath = wav.path, failureReason = DictationOrchestrator.OFFLINE_REASON + "x"))
        }
        assertEquals(RetryResult.Done, runBlocking { orchestrator.retryAutomatically(id, lastAttempt = false) })
        assertEquals("SAVED WORDS.", clipboard.texts.single())
        assertTrue(notifier.toasts.any { it.first == "Saved dictation transcribed" })
        assertNull(history.records.single().audioPath)
        assertFalse(wav.exists())
    }

    @Test
    fun aRetryOfAShortenedDictationShortensItAgain() {
        val wav = File(tmp.root, "short.wav").also { f -> WavFileSink(f.path).apply { write(ByteArray(AudioFrame.FRAME_BYTES * 4) { 3 }); complete() } }
        transcriberFactory = { FakeTranscriber(autoConnect = true, autoTurnText = "Saved words.") }
        replayPath = wav.path
        start()
        val id = runBlocking {
            history.insert(DictationRecord(createdAt = System.currentTimeMillis(), updatedAt = 1, status = RecordStatus.Failed, audioPath = wav.path, level = CleanupLevel.None, shortened = true))
        }
        assertEquals(RetryResult.Done, runBlocking { orchestrator.retryAutomatically(id, lastAttempt = false) })
        val request = post.requests.single()
        assertTrue(request.concise)
        assertEquals(CleanupLevel.Medium, request.level)
    }

    @Test
    fun anAutomaticRetryLongAfterTheDictationTranscribesWithoutCopying() {
        val wav = File(tmp.root, "late.wav").also { f -> WavFileSink(f.path).apply { write(ByteArray(AudioFrame.FRAME_BYTES * 4) { 3 }); complete() } }
        transcriberFactory = { FakeTranscriber(autoConnect = true, autoTurnText = "Late words.") }
        replayPath = wav.path
        start()
        // Ended (created at 1, 0 ms long) long before now: over the 90 s window.
        val id = runBlocking { history.insert(DictationRecord(createdAt = 1, updatedAt = 1, status = RecordStatus.Failed, audioPath = wav.path)) }
        assertEquals(RetryResult.Done, runBlocking { orchestrator.retryAutomatically(id, lastAttempt = false) })
        assertTrue(clipboard.texts.isEmpty())
        val record = history.records.single()
        assertEquals(RecordStatus.Transcribed, record.status)
        assertEquals("LATE WORDS.", record.insertedText)
        assertTrue(notifier.toasts.any { it.first == "Saved dictation transcribed" && it.second.contains("in History") })
    }

    @Test
    fun anAutomaticRetryOfADictationAlreadyRetriedGivesUpQuietly() {
        start()
        val id = runBlocking { history.insert(DictationRecord(createdAt = 1, updatedAt = 1, status = RecordStatus.CopiedOnly, audioPath = File(tmp.root, "x.wav").path)) }
        assertEquals(RetryResult.GiveUp, runBlocking { orchestrator.retryAutomatically(id, lastAttempt = false) })
        assertTrue(notifier.toasts.isEmpty())
        assertTrue(transcribers.isEmpty())
    }

    @Test
    fun anAutomaticRetryThatCannotConnectTriesLaterQuietly() {
        val wav = File(tmp.root, "kept.wav").also { f -> WavFileSink(f.path).apply { write(ByteArray(AudioFrame.FRAME_BYTES * 4) { 3 }); complete() } }
        transcriberFactory = { FakeTranscriber().apply { connectTimesOut = true } }
        replayPath = wav.path
        start()
        val id = runBlocking { history.insert(DictationRecord(createdAt = 1, updatedAt = 1, status = RecordStatus.Failed, audioPath = wav.path)) }
        assertEquals(RetryResult.TryLater, runBlocking { orchestrator.retryAutomatically(id, lastAttempt = false) })
        assertTrue(notifier.toasts.isEmpty())
        assertEquals(RetryResult.TryLater, runBlocking { orchestrator.retryAutomatically(id, lastAttempt = true) })
        assertTrue(notifier.toasts.single().second.contains("Use Retry in History"))
    }

    @Test
    fun retryReStreamsAudioAndCopiesResult() {
        val wav = File(tmp.root, "failed.wav").path
        WavFileSink(wav).apply {
            write(ByteArray(AudioFrame.FRAME_BYTES * 4) { 3 })
            complete()
        }
        replayPath = wav
        transcriberFactory = { FakeTranscriber(autoConnect = true, autoTurnText = "Recovered text.") }
        start()
        val id = runBlocking {
            history.insert(DictationRecord(createdAt = 1, updatedAt = 1, status = RecordStatus.Failed, audioPath = wav, tone = Tone.Formal, level = CleanupLevel.Medium))
        }
        val ok = runBlocking { orchestrator.retry(id) }
        assertTrue(ok)
        assertEquals(listOf("RECOVERED TEXT."), clipboard.texts.toList())
        val record = history.records.single()
        assertEquals(RecordStatus.CopiedOnly, record.status)
        assertEquals("Recovered text.", record.rawTranscript)
        assertEquals(Tone.Formal, post.requests.single().tone)
        assertTrue(notifier.toasts.any { it.first == "Retry complete" })
        // Paced at real time: AssemblyAI cannot keep up with a faster stream.
        assertEquals(DictationOrchestrator.RETRY_REPLAY_SPEED, replaySpeed!!, 0.0)
        assertEquals(1.0, DictationOrchestrator.RETRY_REPLAY_SPEED, 0.0)
    }

    private val callerContext = ForegroundContext(-1, "com.example.caller", "Caller", "", null, true, false, "caller")

    /**
     * Starts a dictation for a caller and records [text] through it, up to the moment before it is finished. The caller
     * takes the text when given it, as the activity does, unless [take] is false.
     */
    private fun dictateForCaller(text: String, take: Boolean = true): CallerRequest {
        val caller = CallerRequest(callerContext)
        if (take) scope.launch { if (caller.text.await() != null) caller.took() }
        val before = transcribers.size
        orchestrator.dictateFor(caller)
        waitForArmed()
        capture.emit(1)
        waitFor("this dictation's transcriber") { transcribers.size > before }
        transcriber.completeConnect()
        waitForState(DictationState.Recording)
        capture.emit(2)
        transcriber.raiseTurn(0, text, endOfTurn = true, formatted = true)
        return caller
    }

    @Test
    fun aCallersDictationHandsItsTextBackInsteadOfInsertingIt() {
        settings.update { it.copy(appRules = listOf(AppRule(packageGlob = "com.example.caller", tone = Tone.Formal, level = CleanupLevel.Medium))) }
        start()
        val caller = dictateForCaller(" Hello there.")
        // Hands-free from the start, and shown on the caller's screen rather than the bubble.
        assertTrue(hub.current.handsFree)
        assertTrue(hub.current.forCaller)
        orchestrator.release()
        waitForIdleSession()

        assertEquals("HELLO THERE.", runBlocking { caller.text.await() })
        assertTrue(inserter.inserted.isEmpty())
        assertTrue(clipboard.texts.isEmpty())
        assertEquals(0, lookups.get())
        val record = history.records.single()
        assertEquals(RecordStatus.Inserted, record.status)
        assertEquals("com.example.caller", record.packageName)
        assertEquals("HELLO THERE.", record.insertedText)
        // The caller's app rule applies, as a field's app's would.
        assertEquals(Tone.Formal, post.requests.single().tone)
        assertEquals(CleanupLevel.Medium, post.requests.single().level)
        assertFalse(hub.current.forCaller)
    }

    @Test
    fun aCallersDictationEndsWithNothingWhenDiscardedOrNothingIsHeard() {
        start()
        val discarded = dictateForCaller("Never mind.")
        orchestrator.cancel()
        waitForIdleSession()
        assertNull(runBlocking { discarded.text.await() })

        val silent = dictateForCaller("")
        orchestrator.release()
        waitForIdleSession()
        assertNull(runBlocking { silent.text.await() })
        assertTrue(inserter.inserted.isEmpty())
    }

    @Test
    fun aCallerIsRefusedWhileAnotherDictationRuns() {
        start()
        orchestrator.press()
        waitForArmed()
        val caller = CallerRequest(callerContext)
        orchestrator.dictateFor(caller)
        assertNull(runBlocking { withTimeout(2_000) { caller.text.await() } })
        assertTrue(notifier.toasts.any { it.first == "Dictation busy" })
        // The bubble's dictation goes on.
        assertEquals(DictationState.Arming, orchestrator.state)
    }

    @Test
    fun aCallersTextGoesOntoTheClipboardWhenTheCallerHasStoppedWaiting() {
        val gate = CompletableDeferred<Unit>()
        post.gate = gate
        start()
        val caller = dictateForCaller("Keep this.")
        orchestrator.release()
        waitForState(DictationState.PostProcessing)
        caller.abandon()
        gate.complete(Unit)
        waitForIdleSession()

        assertEquals(listOf("KEEP THIS."), clipboard.texts.toList())
        assertEquals(RecordStatus.CopiedOnly, history.records.single().status)
        assertTrue(notifier.toasts.any { it.first == "Copied to clipboard" })
    }

    @Test
    fun theAccessibilityServiceGoingAwayDoesNotStopACallersDictation() {
        start()
        val caller = dictateForCaller("Still here.")
        orchestrator.interrupt()
        orchestrator.release()
        waitForIdleSession()
        assertEquals("STILL HERE.", runBlocking { caller.text.await() })
    }

    @Test
    fun aCallersTextNotTakenBeforeItStopsWaitingGoesOntoTheClipboard() {
        start()
        val caller = dictateForCaller("Keep this too.", take = false)
        orchestrator.release()
        // The text is given, but the caller's screen closes before it takes it.
        assertEquals("KEEP THIS TOO.", runBlocking { withTimeout(5_000) { caller.text.await() } })
        caller.abandon()
        waitForIdleSession()

        assertEquals(listOf("KEEP THIS TOO."), clipboard.texts.toList())
        assertEquals(RecordStatus.CopiedOnly, history.records.single().status)
    }

    @Test
    fun finishingForACallerReachesADictationNotYetStarted() {
        transcriberFactory = { FakeTranscriber(autoConnect = true) }
        start()
        val caller = CallerRequest(callerContext)
        orchestrator.dictateFor(caller)
        // Sent before the session has published anything: it still ends it, rather than leaving it to the cap.
        orchestrator.finishFor(caller, discard = false)
        assertNull(runBlocking { withTimeout(5_000) { caller.text.await() } })
        waitForIdleSession()
    }

    @Test
    fun finishingForARefusedCallerLeavesTheBubblesDictationAlone() {
        start()
        orchestrator.press()
        waitForArmed()
        val caller = CallerRequest(callerContext)
        orchestrator.dictateFor(caller)
        orchestrator.finishFor(caller, discard = false)
        orchestrator.finishFor(caller, discard = true)
        assertNull(runBlocking { withTimeout(2_000) { caller.text.await() } })
        Thread.sleep(100)
        assertEquals(DictationState.Arming, orchestrator.state)
    }
}
