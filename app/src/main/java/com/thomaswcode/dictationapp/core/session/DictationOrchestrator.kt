package com.thomaswcode.dictationapp.core.session

import com.thomaswcode.dictationapp.core.Logger
import com.thomaswcode.dictationapp.core.audio.AudioCapture
import com.thomaswcode.dictationapp.core.audio.AudioCaptureFactory
import com.thomaswcode.dictationapp.core.audio.AudioFrame
import com.thomaswcode.dictationapp.core.audio.AudioSink
import com.thomaswcode.dictationapp.core.audio.AudioSinkFactory
import com.thomaswcode.dictationapp.core.audio.LevelMeter
import com.thomaswcode.dictationapp.core.audio.MicrophoneAccessDeniedException
import com.thomaswcode.dictationapp.core.audio.MicrophoneUnavailableException
import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.TextPostProcessor
import com.thomaswcode.dictationapp.core.cleanup.Tone
import com.thomaswcode.dictationapp.core.dictionary.KeytermsSelector
import com.thomaswcode.dictationapp.core.history.CostEstimator
import com.thomaswcode.dictationapp.core.history.DictationRecord
import com.thomaswcode.dictationapp.core.history.HistoryRepository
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
import com.thomaswcode.dictationapp.core.rules.AppRulesResolver
import com.thomaswcode.dictationapp.core.rules.ResolvedRule
import com.thomaswcode.dictationapp.core.settings.AppPaths
import com.thomaswcode.dictationapp.core.settings.AppSettings
import com.thomaswcode.dictationapp.core.settings.SettingsStore
import com.thomaswcode.dictationapp.core.transcription.BeginMessage
import com.thomaswcode.dictationapp.core.transcription.SessionOptions
import com.thomaswcode.dictationapp.core.transcription.StreamingTranscriber
import com.thomaswcode.dictationapp.core.transcription.StreamingTranscriberFactory
import com.thomaswcode.dictationapp.core.transcription.TerminationMessage
import com.thomaswcode.dictationapp.core.transcription.TranscriptAssembler
import com.thomaswcode.dictationapp.core.transcription.TurnMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns one recording and up to one earlier delivery. Bubble events arrive on the main
 * thread and are funnelled through a single-reader channel so every decision is made in order. Audio
 * frames flow through a per-session channel to the socket sender, buffering until the server's Begin.
 */
class DictationOrchestrator(
    private val captures: AudioCaptureFactory,
    private val sinks: AudioSinkFactory,
    private val transcribers: StreamingTranscriberFactory,
    private val foreground: ForegroundContextProvider,
    private val inserter: TextInserter,
    private val clipboard: Clipboard,
    private val notifier: Notifier,
    private val postProcessor: TextPostProcessor,
    private val history: HistoryRepository,
    private val settings: SettingsStore,
    private val hub: StatusHub,
    private val paths: AppPaths,
    private val logger: Logger,
    private val clock: () -> Long = System::currentTimeMillis,
    private val hasMicrophonePermission: () -> Boolean = { true },
    /** How long a field lookup may take before the session goes on without it (see [captureWithin]). */
    private val lookupTimeoutMs: Long = LOOKUP_TIMEOUT_MS,
    /** Transcribes a dictation the network let down again, by itself, once the phone is online (WorkManager on Android). */
    private val retries: RetryScheduler = RetryScheduler {},
    /** How long one connection attempt may take ([CONNECT_TIMEOUT_MS]; shorter in tests). */
    private val connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
    /** How long a stream that is down may take to come back once the user finishes ([RELEASE_RECONNECT_GRACE_MS]). */
    private val releaseGraceMs: Long = RELEASE_RECONNECT_GRACE_MS,
) {
    @Volatile var machine = newMachine()
        private set
    @Volatile private var finishing: Job? = null
    private val events = Channel<ControlEvent>(Channel.UNLIMITED)
    private val ownerLock = Any()
    private val replayGate = Mutex()

    // Clipboard writers take turns (an insertion, History's Insert, a Retry's copy), so a paste can never pick up
    // another writer's text.
    private val clipboardGate = Mutex()
    private lateinit var scope: CoroutineScope

    @Volatile private var session: DictationSession? = null

    @Volatile private var sessionJob: Job? = null
    private var billingOnly: Job? = null

    /**
     * Set while a Retry streams. A dictation and a Retry both stream to AssemblyAI and end on the clipboard, so one at a
     * time: a press meanwhile flashes busy, and a Retry during a dictation is refused. Guarded by [ownerLock].
     */
    @Volatile private var retrying = false

    /** The running Retry's own job and record, so deleting that record can stop it ([cancelRetry]). Guarded by [ownerLock]. */
    private var retryJob: Job? = null
    private var retryRecordId = 0L

    private var badgeSeq = 0

    /** Scales the microphone's level to the user's speaking volume for the bubble's bars, learning across dictations. */
    private val microphoneLevels = LevelMeter()

    /** Cleanup settings problems already shown this run (one toast each). */
    private val reportedCleanupProblems = HashSet<String>()

    /** Until when new streaming connections are refused, as if offline (debug hook, [simulateNetworkOutage]). */
    @Volatile private var simulatedOutageUntil = 0L

    private fun newMachine() = DictationStateMachine(
        onPressIgnored = { hub.flash() },
        onTransition = { from, trigger, to -> logger.debug("State $from --$trigger--> $to") },
    )

    val state: DictationState get() = machine.state

    /** The job running the current session, if any (tests use it to wait for completion). */
    val currentSessionJob: Job? get() = sessionJob

    fun start(scope: CoroutineScope): Job {
        this.scope = scope
        publishIdle(null)
        scope.launch {
            // Editing the dictionary during a dictation pushes the new list mid-session.
            settings.flow.map { it.dictionary }.distinctUntilChanged().drop(1).collect {
                val s = session
                if (s != null && machine.state == DictationState.Recording) refreshKeyterms(s)
            }
        }
        return scope.launch {
            try {
                history.initialise()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logger.error("History database could not be initialised; dictations will not be recorded", e)
            }

            for (ev in events) {
                try {
                    dispatch(ev)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    logger.error("Unhandled error dispatching $ev", e)
                }
            }
        }
    }

    /** Finger down on the bubble (confirmed as a press, not a drag), or a tap. */
    fun press() = events.trySend(ControlEvent.Press(null))

    /** Hold released, or the check mark tapped in hands-free mode: finish and insert. */
    fun release() = events.trySend(ControlEvent.Release)

    /** The press was a quick tap: keep dictating with nothing held until [release] or [cancel]. */
    fun enterHandsFree() = events.trySend(ControlEvent.HandsFree)

    /**
     * Discard the dictation. Only possible while it records: once released (✓ or letting go) it always finishes into the
     * field or onto the clipboard. [silent] skips the "Discarded" badge (used when a press turns into a drag).
     */
    fun cancel(silent: Boolean = false) = events.trySend(ControlEvent.Cancel(silent))

    /**
     * The accessibility service is going away (switched off, or stopped by the system). A dictation still recording is
     * stopped and kept in History as Failed with its audio, for Retry; one already released finishes as usual (onto
     * the clipboard, as there is no field to type into any more). Not a discard: that is only the user's choice.
     */
    fun interrupt() = events.trySend(ControlEvent.Interrupt)

    /**
     * Runs a full dictation (context capture, streaming, cleanup, insertion) with a WAV file standing in for
     * the microphone. The session releases itself when the file ends. Debug hook, like --simulate on Windows.
     */
    fun simulateDictationFromWav(wavPath: String) = events.trySend(ControlEvent.Press(wavPath))

    /**
     * Starts a dictation for another app ([CallerRequest]): hands-free from the start, finished with [release]
     * or [cancel] like the bubble's, its text handed back to the caller instead of typed into a field.
     * Refused, with [CallerRequest.text] null, while another dictation or a Retry runs.
     */
    fun dictateFor(caller: CallerRequest) = events.trySend(ControlEvent.Press(null, caller))

    /**
     * Finishes [caller]'s dictation ([discard] false, as ✓) or discards it, and no other: it goes through the same queue
     * as [dictateFor], so it also reaches a dictation not yet started, and leaves alone one of the bubble's that refused it.
     */
    fun finishFor(caller: CallerRequest, discard: Boolean) = events.trySend(ControlEvent.CallerDone(caller, discard))

    // A second microphone session can overlap delivery, but a third may not overtake either.
    private fun canOverlap(ev: ControlEvent.Press): Boolean {
        val current = session ?: return false
        return finishing?.isCompleted != false && ev.wavPath == null && ev.caller == null &&
            current.caller == null && current.simulatedWavPath == null && current.recordingEnded.isCompleted
    }

    private fun dispatch(ev: ControlEvent) {
        when (ev) {
            is ControlEvent.Press -> synchronized(ownerLock) {
                if (retrying) {
                    hub.flash() // a Retry is streaming (see retrying)
                    ev.caller?.let(::refuse)
                } else if ((machine.isIdle && session == null) || canOverlap(ev)) {
                    val overlap = session != null
                    if (overlap) {
                        finishing = sessionJob
                    }
                    if (sessionJob != null) machine = newMachine()
                    machine.fire(DictationTrigger.Press)
                    // A test recording gets a meter of its own: it is far louder than a voice, and teaching the
                    // microphone's meter its level would leave the bars barely moving in the next dictation.
                    val s = DictationSession(clock(), ev.wavPath, if (ev.wavPath == null) microphoneLevels else LevelMeter(), ev.caller, machine, finishing)
                    s.handsFree = ev.caller != null
                    val previous = sessionJob?.takeUnless { it === billingOnly }
                    billingOnly = null
                    session = s
                    sessionJob = scope.launch {
                        // A new press can arrive while the previous session is still releasing the microphone
                        // and socket. Chain behind it instead of refusing.
                        if (!overlap && previous != null && !previous.isCompleted) {
                            withTimeoutOrNull(3_000) { previous.join() }
                        }

                        runSession(s)
                    }
                } else {
                    machine.fire(DictationTrigger.Press) // ignored + flash
                    ev.caller?.let(::refuse)
                }
            }
            ControlEvent.Release -> session?.release()
            ControlEvent.HandsFree -> session?.let { s ->
                s.handsFree = true
                hub.update { it.copy(handsFree = true) }
            }
            is ControlEvent.Cancel -> session?.cancel(ev.silent)
            is ControlEvent.CallerDone -> session?.takeIf { it.caller === ev.caller }?.let { s -> if (ev.discard) s.cancel(false) else s.release() }
            // A caller's dictation does not need the accessibility service: it records on while the service is away.
            ControlEvent.Interrupt -> session?.takeIf { it.caller == null }?.interrupt()
        }
    }

    /** Another dictation or a Retry is running: the caller is told there is nothing for it. */
    private fun refuse(caller: CallerRequest) {
        notifier.toast("Dictation busy", "Finish the current dictation first.", ToastKind.Warning)
        caller.text.complete(null)
    }

    private suspend fun runSession(s: DictationSession) {
        val settings = settings.current
        var capture: AudioCapture? = null
        var sink: AudioSink? = null
        val jobs = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
        val record = DictationRecord(createdAt = s.startedAt, updatedAt = s.startedAt, status = RecordStatus.Pending)
        try {
            // 1. Microphone first: anything said before it starts is lost. Frames buffer in the channel until the
            // socket is ready; the field lookup below comes after, so it cannot delay the recording. The recording is
            // always written to a file, whatever the network does: with "Store audio" off it is deleted once the
            // dictation is safely in, and kept until then so a dictation the network let down can be transcribed again.
            if (s.simulatedWavPath == null && !hasMicrophonePermission()) {
                throw MicrophoneAccessDeniedException("Microphone permission has not been granted.")
            }

            sink = sinks.create(paths.newAudioPath(s.startedAt))
            val activeSink = sink
            capture = if (s.simulatedWavPath == null) captures.createMicrophone(settings.microphoneDevice) else captures.createWavReplay(s.simulatedWavPath, 1.0)
            if (s.simulatedWavPath != null) capture.onCompleted = { s.release() }
            capture.onFrame = { frame ->
                activeSink.write(frame.pcm16)
                s.frames.trySend(frame)
                s.onFrame(frame)
                hub.update { it.copy(level = s.lastLevel) }
            }
            capture.onFault = { s.fault(it) }
            capture.start()
            s.mark("mic")
            publishSession(s, DictationState.Arming, "Listening")
            // The cleanup's connection (and, the first time, its client) is made ready while the user speaks.
            jobs.launch { postProcessor.warmUp() }

            // 2. The stream to AssemblyAI: it connects (its TLS and session setup overlaps the field lookup below) and
            // reconnects whenever the connection cannot be made or drops, while the microphone keeps recording. A
            // network problem never ends the recording; it is told when the user finishes (see [stream]).
            val stream = jobs.async { stream(s, settings) }
            jobs.launch { watchForSilentMicrophone(s) }

            // 3. Where the user is: the focused field, its app and website, and the app rule (tone and level). The lookup
            // can be slow (an app that answers accessibility queries late), so a release, a discard, a fault or the
            // service going away meanwhile stops the microphone at once rather than when the lookup returns: nothing said
            // after the release is recorded.
            // Bounded too: an app that never answers (hung) must not hold the session, and its microphone, before the
            // duration cap is even running; the insertion looks at the field again anyway.
            val deadline = jobs.async { delay(lookupTimeoutMs) }
            // A caller's dictation has no field to look up: the caller stands for it.
            val lookup = jobs.async { s.caller?.context ?: safeCapture() }
            val endedDuringLookup = select<Boolean> {
                lookup.onAwait { false }
                deadline.onAwait { false }
                s.released.onJoin { true }
                s.cancelled.onJoin { true }
                s.faulted.onJoin { true }
                s.interrupted.onJoin { true }
            }
            if (endedDuringLookup) capture.stop()
            s.context = select {
                lookup.onAwait { it }
                deadline.onAwait {
                    lookup.cancel()
                    logger.warn("Field lookup took over $lookupTimeoutMs ms; going on without it")
                    ForegroundContext.Unknown
                }
            }
            deadline.cancel()
            s.mark("lookup")
            refreshKeyterms(s)
            s.rule = AppRulesResolver.resolve(s.context, settings.appRules, settings.defaultTone, settings.defaultCleanupLevel, settings.insertMethod)
            s.tone = s.rule.tone
            s.level = s.rule.level
            record.packageName = s.context.packageName.ifEmpty { null }
            record.appLabel = s.context.appLabel.ifEmpty { null }
            record.windowTitle = s.context.windowTitle.ifEmpty { null }
            record.url = s.context.urlHost
            record.writingOptions = WritingOptions.from(s.rule).save()
            logger.info("Dictation started in ${s.context.packageName} rule=${s.rule.matchedBy.substringBefore(':')} editable=${s.context.isEditable}/${s.context.editableReason} url=${s.context.urlSource}")
            publishSession(s, s.machine.state, if (s.machine.state == DictationState.Arming) "Listening" else null)

            // 4. Recording, until the user finishes or discards it, the cap, a microphone fault or the service going away.
            val cap = CompletableDeferred<Unit>()
            val capJob = jobs.launch {
                delay(settings.maxDictationMs)
                cap.complete(Unit)
            }
            val end = select<Outcome> {
                s.released.onJoin { Outcome.Released }
                s.cancelled.onJoin { Outcome.Cancelled }
                s.faulted.onJoin { Outcome.Faulted }
                s.interrupted.onJoin { Outcome.Interrupted }
                cap.onJoin { Outcome.Cap }
            }
            capJob.cancel()
            s.mark("release")
            // A discard wins over a release that arrived with it.
            if (s.cancelled.isCompleted) return discard(s, capture, sink, s.transcriber, if (s.cancelled.await()) null else "Discarded")
            when (end) {
                Outcome.Interrupted -> return saveInterrupted(s, record, capture, sink, s.transcriber)
                Outcome.Faulted -> return fail(s, record, capture, sink, s.transcriber, s.faulted.await())
                Outcome.Cap -> {
                    s.machine.fire(DictationTrigger.CapReached)
                    notifier.toast("Dictation limit", "Stopped after ${settings.maxDictationMinutes} minutes.", ToastKind.Info)
                }
                else -> Unit
            }
            // Released (or capped before the stream ever connected): the dictation finishes.
            s.machine.fire(DictationTrigger.Release)

            // 5. Finalising. The pill and its ✕ go at once: from here the dictation finishes (a discard is only possible
            // while recording). Nothing said after the release is recorded; the stream sends what is left, reconnecting
            // for a short while if it is down.
            publishSession(s, DictationState.Finalising, "Finishing")
            capture.stop()
            s.frames.close()
            s.endRecording(clock(), releaseGraceMs)
            val ended = withTimeoutOrNull(releaseGraceMs + connectTimeoutMs + TAIL_DRAIN_MS) { stream.await() }
            if (ended !is StreamEnd.Drained) {
                stream.cancel()
                return saveForRetry(s, record, capture, sink, s.transcriber, (ended as? StreamEnd.Lost)?.error ?: TimeoutException("The connection did not come back"))
            }

            val t = ended.transcriber
            // The handshake runs on while the cleanup starts: once the closing turn is in, the transcript is whole and only
            // the Termination summary (the billed length) is still to come. Without a closing turn in time, the whole
            // handshake is waited for as before, so a tail still on its way is not lost.
            val turnsClosed = CompletableDeferred<Unit>()
            s.mark("drained")
            val handshake = jobs.async { runCatching { t.shutdown(HANDSHAKE_CAP_MS) { turnsClosed.complete(Unit) } } }
            // Not with a backlog: its summary must be read before the transcript can be trusted (see below).
            val early = ended.backlogMs <= BACKLOG_TOLERANCE_MS && select<Boolean> {
                turnsClosed.onJoin { true }
                handshake.onJoin { false }
            }
            var termination: TerminationMessage? = null
            if (early) {
                s.mark("turns")
            } else {
                val shut = handshake.await()
                when (val e = shut.exceptionOrNull()) {
                    null -> termination = shut.getOrNull()
                    is IOException -> return saveForRetry(s, record, capture, sink, t, e)
                    else -> throw e
                }
                s.mark("handshake")
                // A socket fault after the last frame went out: without a Termination summary the transcript may be
                // missing its tail, so it is kept for a retry rather than inserted.
                if (termination == null && ended.fault.isCompleted) return saveForRetry(s, record, capture, sink, t, ended.fault.await())
            }
            // A connection that came back late was sent the outage's audio at network speed, faster than the server works
            // through it: unless its summary shows all of that audio processed, the end of the transcript may be missing.
            if (ended.backlogMs > BACKLOG_TOLERANCE_MS) {
                val processedMs = termination?.audioDurationSeconds?.let { (it * 1000).toLong() }
                if (processedMs == null || processedMs + BACKLOG_TOLERANCE_MS < ended.segmentAudioMs) {
                    return saveForRetry(s, record, capture, sink, t, IOException("The transcriber could not catch up with the audio sent after the connection came back"))
                }
            }
            // Audio sent again after a long outage could not all be kept: words may be missing, so the whole recording
            // is transcribed again instead.
            if (s.lostAudio) return saveForRetry(s, record, capture, sink, t, IOException("The connection was down too long to send the recording again"))
            if (termination == null && !early) {
                return saveForRetry(s, record, capture, sink, t, IOException("The last words could not be confirmed"))
            }
            record.durationMs = s.audioDurationMs.toInt()
            val rawText = s.assembler.finalText
            record.rawTranscript = rawText

            // The recording is finished (complete) only once its record is saved: until then its header keeps the
            // "unfinished" marker, so a crash or kill during cleanup or insertion leaves a file the next start
            // recovers into History instead of an orphan the sweep deletes.
            record.audioPath = if (settings.storeAudio) sink.path else null

            if (rawText.isBlank()) {
                logger.info("Empty recording: ${s.audioDurationMs} ms, signal above silence=${s.maxPeak >= 1e-4f}")
                sink.discard()
                record.audioPath = null
                if (s.maxPeak < 1e-4f && s.audioDurationMs >= 500 && s.simulatedWavPath == null) {
                    notifier.toast("No microphone signal", "Check microphone access and try again.", ToastKind.Warning)
                }
                logger.info("Nothing heard (ms since the press: ${s.timings()})")
                finish(s, DictationTrigger.NothingHeard, "Nothing heard")
                return
            }

            s.machine.fire(DictationTrigger.HandshakeComplete)

            // 6. Post-processing.
            publishSession(s, DictationState.PostProcessing, "Cleaning up")
            record.tone = s.tone
            record.level = s.level
            record.shortened = s.rule.concise
            val keyterms = cleanupTerms(settings, record, rawText)
            val request = WritingOptions.from(s.rule).request(
                record, settings, keyterms, s.assembler.pauseMarkedText, record.shortened,
                confirmed = !s.assembler.hasOpenTurn && s.connections == 1,
            ).copy(isEnglish = s.assembler.isEnglish)
            s.mark("cleanupStart")
            val result = postProcessor.process(rawText, request)
            s.mark("cleanup")
            reportCleanupProblem(result.configurationProblem, result.applied)
            record.cleanedText = if (result.applied) result.text else ""
            record.llmModel = result.model
            record.failureReason = if (result.applied) null else result.failureReason
            val badge = if (result.applied || result.local || result.failureReason == null) null else "cleanup skipped"
            s.machine.fire(DictationTrigger.PostProcessed)

            // 7. Inserting. Re-check the focused field; if focus moved to another field, insert there but keep
            // the tone chosen at the start. If focus went nowhere, the original field is tried.
            publishSession(s, DictationState.Inserting, "Inserting")
            s.previous?.join()
            val current = if (s.caller != null) s.context else captureWithin(jobs)
            var target = if (session === s && current.isEditable) current else s.context
            if (session !== s && current.urlHost != null && current.urlHost != s.context.urlHost) {
                target = target.copy(isEditable = false, editableReason = "style changed")
            }
            // Tone and cleanup stay as chosen at the start, but how the text goes in depends on where it lands:
            // finishing in Gmail after starting in a plain editor must use Gmail's rule (e.g. Paste). An address that
            // cannot be read now (the bar scrolled away) is no sign of a move.
            val insertMethod = if (target.packageName != s.context.packageName || (target.urlHost != null && target.urlHost != s.context.urlHost)) {
                logger.info("Focus moved during dictation: ${s.context.packageName} -> ${target.packageName}")
                val destination = AppRulesResolver.resolve(target, settings.appRules, settings.defaultTone, settings.defaultCleanupLevel, settings.insertMethod)
                if (session !== s || destination.tone != s.rule.tone || destination.level != s.rule.level ||
                    destination.concise != s.rule.concise || WritingOptions.from(destination) != WritingOptions.from(s.rule)
                ) {
                    target = target.copy(isEditable = false, editableReason = "style changed")
                }
                destination.insertMethod
            } else {
                s.rule.insertMethod
            }

            s.mark("deliver")
            val insertion = s.caller?.let { handBack(it, result.text) } ?: deliver(result.text, target, insertMethod)
            s.mark("insert")
            record.insertedText = insertion.insertedText ?: result.text
            var endBadge = badge
            val trigger = when (insertion.outcome) {
                InsertionOutcome.Inserted -> {
                    record.status = RecordStatus.Inserted
                    if (insertion.leftOnClipboard) endBadge = listOfNotNull(badge, "also copied").joinToString(" · ")
                    DictationTrigger.Inserted
                }
                InsertionOutcome.CopiedOnly -> {
                    record.status = RecordStatus.CopiedOnly
                    DictationTrigger.CopiedOnly
                }
                InsertionOutcome.Failed -> {
                    record.status = RecordStatus.Failed
                    record.failureReason = appendReason(record.failureReason, insertion.reason)
                    DictationTrigger.Failed
                }
            }

            // A local reply can be inserted before the billing summary arrives.
            if (early && handshake.isCompleted) termination = handshake.await().getOrNull()
            val audioSeconds = termination?.audioDurationSeconds ?: (s.audioDurationMs / 1000.0)
            // After a reconnection the last session's summary covers only its part: the recording's length is the estimate.
            val cleanupCost = CostEstimator.llmCost(result.model, result.promptTokens, result.completionTokens, result.cacheReadTokens, result.cacheWriteTokens)
            record.costEstimate = CostEstimator.sttCost(settings.speechModel, if (s.connections > 1) s.audioDurationMs / 1000.0 else billedSeconds(termination, audioSeconds)) + cleanupCost
            record.updatedAt = clock()
            val saved = saveRecord(record)
            if (saved) {
                if (record.audioPath != null) sink.complete() else sink.discard()
            }
            bumpDictionaryUsage(keyterms, rawText)
            s.mark("ready")
            val reconcile = early && termination == null
            synchronized(ownerLock) {
                if (session === s && reconcile) billingOnly = sessionJob
                finish(s, trigger, endBadge)
            }
            if (reconcile) {
                try {
                    val summary = withTimeoutOrNull(TERMINATION_AFTER_TURNS_MS) { handshake.await().getOrNull() }
                    if (saved && summary != null && record.status != RecordStatus.Failed && s.connections == 1) {
                        history.updateCost(record.id, CostEstimator.sttCost(settings.speechModel, billedSeconds(summary, audioSeconds)) + cleanupCost)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    logger.warn("Kept estimated cost after insertion", e)
                }
            }
            logger.info("Dictation ${record.status}: ${countWords(record.insertedText)} words, ${"%.1f".format(audioSeconds)}s audio, ${s.connections} connection(s), llm=${result.model ?: "none"} (ms since the press: ${s.timings()})")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Errors too (an ExceptionInInitializerError once escaped this and lost the dictation): keep what was heard.
            logger.error("Dictation session crashed in state ${s.machine.state}", e)
            withContext(NonCancellable) { runCatching { fail(s, record, capture, sink, s.transcriber, e) } }
        } finally {
            jobs.cancel()
            runCatching { capture?.close() }
            runCatching { sink?.close() }
            runCatching { s.transcriber?.abort() }
            finish(s, DictationTrigger.Failed, null)
        }
    }

    /**
     * Streams the recording to AssemblyAI for as long as it lasts, reconnecting whenever the connection cannot be made
     * or drops: the microphone never waits for the network. Audio not yet covered by a closed turn is kept, so a new
     * connection is sent it again and nothing said during an outage is lost; the new session's turns go after the
     * closed ones. Ends [StreamEnd.Drained] once every frame of the finished recording is sent, or [StreamEnd.Lost] when
     * the recording has ended and no connection came within the release grace ([RELEASE_RECONNECT_GRACE_MS]).
     */
    private suspend fun stream(s: DictationSession, settings: AppSettings): StreamEnd {
        var backoff = RECONNECT_FIRST_DELAY_MS
        var lastError: Throwable? = null
        while (true) {
            // While no connection takes the frames, they go into the bounded buffer, not an unbounded queue.
            s.drainToKept()
            val budget = s.reconnectBudgetMs(clock())
            if (budget != null && budget <= 0) return StreamEnd.Lost(lastError ?: TimeoutException("No connection"))
            val t = transcribers.create()
            s.sentTerms = null
            s.transcriber = t
            val fault = CompletableDeferred<Throwable>()
            var segmentStartMs = 0L
            t.onTurn = { turn ->
                if (s.assembler.ingest(turn) && session === s) hub.update { it.copy(liveText = s.assembler.liveText) }
                // The words a closed turn covers will not be needed again after a reconnection.
                if (turn.endOfTurn) turn.words?.lastOrNull()?.let { s.confirmUntil(segmentStartMs + it.end.toLong()) }
            }
            t.onFault = { fault.complete(it) }
            s.dropStream = { e -> fault.complete(e) }
            val connected = try {
                if (clock() < simulatedOutageUntil) throw IOException("Simulated outage")
                val options = sessionOptions(settings, termContext(s.context))
                withTimeout(budget?.coerceAtMost(connectTimeoutMs) ?: connectTimeoutMs) { t.connect(options) }
                s.sentTerms = options.keyterms
                refreshKeyterms(s)
                true
            } catch (e: TimeoutCancellationException) {
                lastError = TimeoutException("Connection timed out")
                false
            } catch (e: CancellationException) {
                t.abort()
                throw e
            } catch (e: Throwable) {
                lastError = e
                false
            }

            if (!connected) {
                t.abort()
                goOffline(s, lastError)
                // The user finishing cuts a wait in progress short: the grace is better spent trying again at once. Once
                // finished, a failed attempt still waits, so one that fails at once does not spin.
                val wait = minOf(backoff, s.reconnectBudgetMs(clock()) ?: backoff).coerceAtLeast(0)
                if (s.recordingEnded.isCompleted) delay(wait) else withTimeoutOrNull(wait) { s.recordingEnded.await() }
                backoff = (backoff * 2).coerceAtMost(RECONNECT_MAX_DELAY_MS)
                continue
            }

            segmentStartMs = s.startSegment(clock())
            if (s.connections == 1) {
                s.mark("begin")
                logger.info("Connect latency ${t.connectLatencyMs ?: -1} ms")
                if (s.machine.state == DictationState.Arming) {
                    s.machine.fire(DictationTrigger.BeginReceived)
                    publishSession(s, DictationState.Recording, null)
                }
            } else {
                logger.info("Reconnected (connection ${s.connections}); sending again from ${segmentStartMs} ms")
            }
            if (s.offline) {
                s.offline = false
                if (session === s) hub.update { it.copy(streamOffline = false) }
            }
            backoff = RECONNECT_FIRST_DELAY_MS
            if (sendAll(s, t, fault)) return StreamEnd.Drained(t, fault, s.audioSentSinceSegmentMs(), s.backlogMs(clock()))
            lastError = fault.await()
            t.abort()
            goOffline(s, lastError)
        }
    }

    /** Sends the audio a new connection needs (kept from before an outage), then every frame as it comes. False on a fault. */
    private suspend fun sendAll(s: DictationSession, t: StreamingTranscriber, fault: CompletableDeferred<Throwable>): Boolean {
        for (frame in s.keptFrames()) {
            if (fault.isCompleted) return false
            t.sendAudio(frame.pcm16)
        }

        while (true) {
            val next = select<ChannelResult<AudioFrame>?> {
                fault.onAwait { null }
                s.frames.onReceiveCatching { it }
            } ?: return false
            val frame = next.getOrNull() ?: return !fault.isCompleted // closed and empty: everything was sent
            s.keep(frame)
            t.sendAudio(frame.pcm16)
        }
    }

    /** The bubble tints the recording amber while the stream is down; the user is told what happened when they finish. */
    private fun goOffline(s: DictationSession, error: Throwable?) {
        if (!s.offline) {
            s.offline = true
            logger.warn("Streaming connection down (${error?.message ?: "unknown"}); still recording, reconnecting")
            if (session === s) hub.update { it.copy(streamOffline = true) }
        }
    }

    /**
     * Debug hook: drops the current dictation's connection as a network fault would, and refuses new connections for
     * [outageMs], so the reconnection and the retry after the dictation can be tried on a phone without touching its
     * network settings.
     */
    fun simulateNetworkOutage(outageMs: Long) {
        simulatedOutageUntil = clock() + outageMs
        session?.dropStream?.invoke(IOException("Simulated network fault"))
    }

    /**
     * The recording is whole but its transcript is not (the connection was down when the user finished and did not
     * come back in time, or dropped at the very end): keep it as a Failed record with its audio and the words heard so
     * far, say so now that the user has finished, and transcribe it again by itself once the phone is online.
     */
    private suspend fun saveForRetry(s: DictationSession, record: DictationRecord, capture: AudioCapture?, sink: AudioSink?, transcriber: StreamingTranscriber?, error: Throwable) {
        logger.warn("Dictation kept for a retry: ${error.message}")
        capture?.stop()
        s.frames.close()
        transcriber?.abort()
        if (sink != null && sink.bytesWritten > 0) record.audioPath = sink.path else sink?.discard()
        record.status = RecordStatus.Failed
        record.failureReason = OFFLINE_REASON + (error.message ?: error.javaClass.simpleName)
        record.rawTranscript = s.assembler.finalText
        record.tone = s.tone
        record.level = s.level
        record.shortened = s.rule.concise
        record.durationMs = s.audioDurationMs.toInt()
        if (s.connections > 0) record.costEstimate = CostEstimator.sttCost(settings.current.speechModel, s.audioDurationMs / 1000.0)
        record.updatedAt = clock()
        when {
            record.audioPath != null -> if (saveRecord(record)) {
                sink?.complete()
                retries.schedule(record.id)
                notifier.toast("Network dropped", "Your recording is saved. It will be transcribed and copied to the clipboard when you are back online.", ToastKind.Warning)
            } else {
                // Left unfinished on purpose: the next start recovers it into History for Retry.
                notifier.toast("Network dropped", "History could not be written; the recording is kept and will be listed after a restart.", ToastKind.Warning)
            }
            record.rawTranscript.isNotBlank() -> {
                val saved = saveRecord(record)
                notifier.toast("Network dropped", if (saved) "What was heard so far is saved in History." else "History could not be written.", ToastKind.Warning)
            }
            else -> notifier.toast("Network dropped", "Nothing was recorded.", ToastKind.Warning)
        }

        finish(s, DictationTrigger.Failed, "Saved for retry")
    }

    /**
     * History's Insert: into the field that has focus now, with the same checks, insertion method (the destination
     * app's rule) and outcome toasts as a live dictation. The record itself is not changed.
     */
    suspend fun reinsert(text: String): InsertionResult {
        if (finishing?.isCompleted == false || !machine.isIdle) {
            notifier.toast("Insert", "Finish the current dictation first.", ToastKind.Warning)
            return InsertionResult(InsertionOutcome.Failed, "A dictation is running")
        }

        val target = safeCapture()
        return try {
            // The stored text carries the spacing of where it first went; the field it goes into now decides afresh.
            val insertion = deliver(text.trimStart(), target, insertMethodFor(target, settings.current))
            logger.info("History Insert into ${target.packageName}: ${insertion.outcome}")
            insertion
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("History Insert failed", e)
            notifier.toast("Could not insert", e.message ?: e.javaClass.simpleName, ToastKind.Warning)
            InsertionResult(InsertionOutcome.Failed, e.message)
        }
    }

    /**
     * Delivers [text] into [target]: through the inserter when it is an editable field that is not a password field,
     * onto the clipboard otherwise, and onto the clipboard as well when the insertion fails. Shows the toast for a copy
     * or a failure. Clipboard writers take turns, and a delivery, once started, is never cancelled half-way: it is the
     * commit point of a dictation.
     */
    private suspend fun deliver(text: String, target: ForegroundContext, method: InsertMethod): InsertionResult = withContext(NonCancellable) {
        var copiedAfterFailure = false
        val insertion = clipboardGate.withLock {
            val result = when {
                target.editableReason == "style changed" -> copy(text, "Destination changed. Check the wording before pasting.")
                !target.isEditable -> copy(text, "No text field has focus, text copied")
                target.isPassword -> copy(text, "Not typing into a password field, text copied")
                else -> inserter.insert(text, target, method)
            }

            if (result.outcome == InsertionOutcome.Failed && target.isEditable && !target.isPassword) {
                copiedAfterFailure = copy(result.insertedText ?: text, null).outcome == InsertionOutcome.CopiedOnly
            }

            result
        }

        when (insertion.outcome) {
            InsertionOutcome.CopiedOnly -> notifier.toast("Copied to clipboard", insertion.reason ?: "Paste it where you need it.", ToastKind.Info)
            InsertionOutcome.Failed -> notifier.toast(
                "Could not insert",
                (insertion.reason ?: "Unknown error") + if (copiedAfterFailure) ". Text copied to the clipboard." else ". Use Copy in History.",
                ToastKind.Warning,
            )
            // The bubble cannot show text, so an uncertain insertion is told by a toast.
            InsertionOutcome.Inserted -> if (insertion.leftOnClipboard) {
                notifier.toast("Inserted and copied", insertion.reason ?: "The text is on the clipboard as well.", ToastKind.Info)
            }
        }

        insertion
    }

    /**
     * A caller's dictation ends here: its text goes back to the app that asked, without a joining space (the caller places
     * it), or onto the clipboard, with a toast, if that app has stopped waiting.
     */
    private suspend fun handBack(caller: CallerRequest, text: String): InsertionResult = withContext(NonCancellable) {
        val words = text.trim()
        val taken = caller.text.complete(words) && withTimeoutOrNull(CALLER_TAKE_TIMEOUT_MS) { caller.taken.await() } == true
        if (taken) return@withContext InsertionResult(InsertionOutcome.Inserted, insertedText = words)
        val copied = clipboardGate.withLock { copy(words, "The app that asked for it has closed") }
        when (copied.outcome) {
            InsertionOutcome.CopiedOnly -> notifier.toast("Copied to clipboard", "The app that asked for it has closed.", ToastKind.Info)
            else -> notifier.toast("Could not insert", (copied.reason ?: "Unknown error") + ". Use Copy in History.", ToastKind.Warning)
        }
        copied
    }

    /** Puts [text] on the clipboard without a joining space: it will be pasted by hand somewhere else. */
    private suspend fun copy(text: String, reason: String?): InsertionResult {
        val copied = text.trimStart()
        return try {
            clipboard.setText(copied)
            InsertionResult(InsertionOutcome.CopiedOnly, reason, copied)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not put the text on the clipboard", e)
            InsertionResult(InsertionOutcome.Failed, appendReason(reason, "the clipboard could not be set: ${e.message}"), copied)
        }
    }

    /** Hands the orchestrator back to Idle, but only if [s] still owns it (a new press may already have started). */
    private fun finish(s: DictationSession, trigger: DictationTrigger, badge: String?) = synchronized(ownerLock) {
        if (session === s) {
            if (!machine.isIdle) machine.fire(trigger)
            if (!machine.isIdle) machine.fire(DictationTrigger.Failed)
            session = null
            publishIdle(badge)
        }
        // A caller still waiting has had all it will get (a text handed back has already completed it).
        s.caller?.text?.complete(null)
    }

    private fun discard(s: DictationSession, capture: AudioCapture?, sink: AudioSink?, transcriber: StreamingTranscriber?, badge: String?) {
        capture?.stop()
        s.frames.close()
        sink?.discard()
        transcriber?.abort()
        finish(s, DictationTrigger.Cancel, badge)
    }

    /**
     * The accessibility service went away while the dictation was still recording: keep what was recorded as a Failed
     * record with its audio and the words heard, for Retry. No network call, no insertion.
     */
    private suspend fun saveInterrupted(s: DictationSession, record: DictationRecord, capture: AudioCapture?, sink: AudioSink?, transcriber: StreamingTranscriber?) {
        logger.warn("Accessibility service stopped during a dictation; keeping it for Retry")
        capture?.stop()
        s.frames.close()
        transcriber?.abort()
        if (sink != null && sink.bytesWritten > 0) record.audioPath = sink.path else sink?.discard()
        record.status = RecordStatus.Failed
        record.failureReason = INTERRUPTED_REASON
        record.rawTranscript = s.assembler.finalText
        record.tone = s.tone
        record.level = s.level
        record.shortened = s.rule.concise
        record.durationMs = s.audioDurationMs.toInt()
        record.updatedAt = clock()
        if ((record.audioPath != null || record.rawTranscript.isNotBlank()) && saveRecord(record) && record.audioPath != null) sink?.complete()
        finish(s, DictationTrigger.Failed, null)
    }

    private suspend fun fail(s: DictationSession, record: DictationRecord, capture: AudioCapture?, sink: AudioSink?, transcriber: StreamingTranscriber?, error: Throwable) {
        logger.warn("Dictation failed: ${error.message}", error)
        capture?.stop()
        s.frames.close()
        transcriber?.abort()
        if (sink != null && sink.bytesWritten > 0) {
            record.audioPath = sink.path // finished below once the record is saved
        } else {
            sink?.discard()
        }

        val message = error.message ?: error.javaClass.simpleName
        record.status = RecordStatus.Failed
        record.failureReason = message
        record.rawTranscript = s.assembler.finalText
        record.tone = s.tone
        record.level = s.level
        record.shortened = s.rule.concise
        record.durationMs = s.audioDurationMs.toInt()
        if (transcriber?.connectLatencyMs != null && record.costEstimate == null) {
            // The streaming session was open and billed; no summary, so the audio sent is the best estimate.
            record.costEstimate = CostEstimator.sttCost(settings.current.speechModel, s.audioDurationMs / 1000.0)
        }

        record.updatedAt = clock()
        val isNetwork = error is IOException || error is TimeoutException || error.cause is IOException
        when {
            error is MicrophoneAccessDeniedException -> {
                notifier.toast("Microphone blocked", "Allow microphone access for DictationApp.", ToastKind.Error)
                notifier.requestMicrophonePermission()
            }
            error is MicrophoneUnavailableException -> notifier.toast("Microphone unavailable", message, ToastKind.Warning)
            record.audioPath != null -> {
                if (saveRecord(record)) {
                    sink?.complete()
                    if (isNetwork) {
                        notifier.toast("Network error", "Saved to history. Use Retry when you are back online.", ToastKind.Warning)
                    } else {
                        notifier.toast("Dictation failed", "$message The recording is saved in History.", ToastKind.Warning)
                    }
                } else {
                    // Left unfinished on purpose: the next start recovers it into History for Retry.
                    notifier.toast("Dictation failed", "$message History could not be written; the recording is kept and will be listed after a restart.", ToastKind.Warning)
                }
            }
            // No audio ("Store audio" off, or nothing recorded) but some words were heard: keep them in History,
            // where they can still be copied. Retry needs audio, so it stays unavailable for this record.
            record.rawTranscript.isNotBlank() -> {
                val saved = saveRecord(record)
                notifier.toast("Dictation failed", message + if (saved) " What was heard so far is saved in History." else " History could not be written.", ToastKind.Warning)
            }
            else -> notifier.toast("Dictation failed", message, ToastKind.Error)
        }

        finish(s, DictationTrigger.Failed, "Failed")
    }

    /** False when History could not be written (logged); callers then say so instead of "saved". */
    private suspend fun saveRecord(record: DictationRecord): Boolean = try {
        if (record.id == 0L) record.id = history.insert(record) else history.update(record)
        true
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        logger.error("Could not write history record", e)
        false
    }

    /**
     * A cleanup settings problem that will recur (rejected key, a model the key may not use, a retired model) is shown
     * once per run, even when a fallback model covered for it.
     */
    private fun reportCleanupProblem(problem: String?, applied: Boolean) {
        if (problem == null || !synchronized(reportedCleanupProblems) { reportedCleanupProblems.add(problem) }) return
        notifier.toast(if (applied) "Cleanup model problem" else "Cleanup skipped", problem, ToastKind.Warning)
    }

    private fun bumpDictionaryUsage(keyterms: List<String>, text: String) {
        if (keyterms.isEmpty() || text.isEmpty()) return
        val used = keyterms.filter { text.contains(it, ignoreCase = true) }.map { it.lowercase() }.toSet()
        if (used.isEmpty()) return
        val now = clock()
        runCatching {
            settings.update { s ->
                s.copy(dictionary = s.dictionary.map { t -> if (t.term.trim().lowercase() in used) t.copy(useCount = t.useCount + 1, lastUsedAt = now) else t })
            }
        }.onFailure { logger.debug("Could not update dictionary usage: ${it.message}") }
    }

    private suspend fun watchForSilentMicrophone(s: DictationSession) {
        delay(SILENT_MIC_WARNING_MS)
        val st = machine.state
        if ((st == DictationState.Arming || st == DictationState.Recording) && session === s && s.frameCount > 10 && s.maxPeak < 1e-4f) {
            logger.warn("Microphone delivered ${s.frameCount} silent frames")
            notifier.toast("No sound from microphone", "Another app may be using the microphone, or access is blocked.", ToastKind.Warning)
        }
    }

    // Ranking never adds words from the window title or transcript to the provider's dictionary.
    private fun termContext(target: ForegroundContext) =
        listOfNotNull(target.packageName, target.appLabel, target.urlHost, target.windowTitle).joinToString(" ")

    private fun termContext(record: DictationRecord, text: String) =
        listOfNotNull(record.packageName, record.appLabel, record.url, record.windowTitle, text).joinToString(" ")

    private fun cleanupTerms(settings: AppSettings, record: DictationRecord, text: String) =
        KeytermsSelector.select(settings.dictionary, context = termContext(record, text))

    // Lookup and Begin race by design. Recheck the selection when both are ready.
    private fun refreshKeyterms(s: DictationSession) {
        val sent = s.sentTerms ?: return
        val t = s.transcriber?.takeIf { it.isConnected } ?: return
        val terms = KeytermsSelector.select(settings.current.dictionary, context = termContext(s.context))
        if (terms != sent) {
            s.sentTerms = terms
            runCatching { t.updateConfiguration(terms, null) }
                .onFailure { logger.warn("Could not update keyterms") }
        }
    }

    /** The field with focus now, or [ForegroundContext.Unknown] after [lookupTimeoutMs] (an app that does not answer). */
    private suspend fun captureWithin(jobs: CoroutineScope): ForegroundContext {
        val lookup = jobs.async { safeCapture() }
        return withTimeoutOrNull(lookupTimeoutMs) { lookup.await() } ?: ForegroundContext.Unknown.also {
            lookup.cancel()
            logger.warn("Field lookup took over $lookupTimeoutMs ms; going on without it")
        }
    }

    private suspend fun safeCapture(): ForegroundContext = try {
        foreground.capture()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        logger.warn("Focus capture failed; treating as no text field", e)
        ForegroundContext.Unknown
    }

    private fun publishSession(s: DictationSession, state: DictationState, badge: String?) {
        if (session !== s) return
        hub.publish(
            DictationStatus(
                state = state,
                liveText = s.assembler.liveText,
                level = s.lastLevel,
                tone = s.tone,
                cleanupLevel = s.level,
                badge = badge,
                badgeSeq = badgeSeq,
                startedAt = s.startedAt,
                appName = s.context.appName,
                handsFree = s.handsFree,
                streamOffline = s.offline,
                forCaller = s.caller != null,
            ),
        )
    }

    private fun publishIdle(badge: String?) {
        val st = settings.current
        if (badge != null) badgeSeq++
        hub.publish(DictationStatus(tone = st.defaultTone, cleanupLevel = st.defaultCleanupLevel, badge = badge, badgeSeq = badgeSeq))
    }

    /**
     * Re-streams a stored WAV through the transcriber (at [RETRY_REPLAY_SPEED]), cleans it up and copies the result to
     * the clipboard. Used by Retry in History for failed and pending records. A retry whose streaming session ended
     * without its Termination summary may be missing its end, so it counts as failed: the record keeps its earlier
     * words and stays retryable.
     */
    suspend fun retry(recordId: Long): Boolean = retryRecord(recordId, automatic = false) == RetryResult.Done

    /**
     * The automatic retry of a dictation the network let down ([saveForRetry]), run by a background job once the phone is
     * online: the same as Retry in History, but quiet about failures it will try again ([RetryResult.TryLater]: busy, the
     * network, an unfinished transcription); [lastAttempt] says so when it gives up.
     */
    suspend fun retryAutomatically(recordId: Long, lastAttempt: Boolean): RetryResult {
        val result = retryRecord(recordId, automatic = true)
        if (result == RetryResult.TryLater && lastAttempt) {
            notifier.toast("Saved dictation", "It could not be transcribed yet. Use Retry in History.", ToastKind.Warning)
        }

        return result
    }

    private suspend fun retryRecord(recordId: Long, automatic: Boolean): RetryResult {
        val record = history.get(recordId)
        // Already transcribed (Retry in History got there first): the automatic retry must not copy and bill it again.
        if (automatic && record != null && record.status != RecordStatus.Failed) return RetryResult.GiveUp
        val audio = record?.audioPath
        if (record == null || audio.isNullOrEmpty() || !File(audio).exists()) {
            if (!automatic) notifier.toast("Retry", "No audio is stored for this dictation.", ToastKind.Warning)
            return RetryResult.GiveUp
        }

        var reserved = false
        return try {
            // Its own scope, taken in the same step as the reservation: cancelRetry (the record is being deleted) ends
            // the retry however soon after the start it comes, without cancelling the caller.
            coroutineScope {
                val busy = synchronized(ownerLock) {
                    when {
                        retrying -> "A retry is already running."
                        finishing?.isCompleted == false || !machine.isIdle || session != null -> "Finish the current dictation first."
                        else -> {
                            retrying = true // until this retry ends; it outlives the History screen
                            reserved = true
                            retryJob = coroutineContext[Job]
                            retryRecordId = recordId
                            null
                        }
                    }
                }
                if (busy == null) {
                    retryStreaming(record, audio, recordId, automatic)
                } else {
                    if (!automatic) notifier.toast("Retry", busy, ToastKind.Warning)
                    RetryResult.TryLater
                }
            }
        } catch (e: RetryStopped) {
            logger.info("Retry of record $recordId stopped: the dictation is being deleted")
            RetryResult.GiveUp
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Retry of record $recordId failed", e)
            record.failureReason = (if (automatic) OFFLINE_REASON else "") + "retry: ${e.message}"
            runCatching { history.update(record) }
            val network = e is IOException || e is TimeoutException || e.cause is IOException
            if (!automatic) notifier.toast("Retry failed", e.message ?: e.javaClass.simpleName, ToastKind.Error)
            if (network) RetryResult.TryLater else RetryResult.GiveUp
        } finally {
            if (reserved) {
                synchronized(ownerLock) {
                    retrying = false
                    retryJob = null
                }
            }
        }
    }

    /**
     * Stops a running Retry of [recordId] (any Retry when null) before its record or recording is deleted: otherwise it
     * would keep streaming the deleted audio and then put the deleted dictation on the clipboard.
     */
    fun cancelRetry(recordId: Long? = null) {
        val job = synchronized(ownerLock) { retryJob.takeIf { retrying && (recordId == null || recordId == retryRecordId) } }
        job?.cancel(RetryStopped())
    }

    /** How [cancelRetry] ends a Retry: told apart from a cancellation of the Retry's caller, which goes on up. */
    private class RetryStopped : CancellationException("the dictation is being deleted")

    /** Preview a fresh cleanup without replaying audio or modifying the saved record. */
    suspend fun reclean(record: DictationRecord, concise: Boolean): String? {
        if (record.rawTranscript.isBlank()) return null
        val current = settings.current
        val request = WritingOptions.saved(record).request(
            record, current, cleanupTerms(current, record, record.rawTranscript), null, concise, force = true,
        )
        val result = postProcessor.process(record.rawTranscript, request)
        reportCleanupProblem(result.configurationProblem, result.applied)
        return result.text.takeIf { result.applied }
    }

    private suspend fun retryStreaming(record: DictationRecord, audio: String, recordId: Long, automatic: Boolean): RetryResult {
        val settings = settings.current
        val transcript = transcribeWav(audio, RETRY_REPLAY_SPEED, termContext(record, record.rawTranscript), null)
        record.costEstimate = (record.costEstimate ?: 0.0) + CostEstimator.sttCost(settings.speechModel, billedSeconds(transcript.termination, transcript.wallClockMs / 1000.0))
        record.updatedAt = clock()
        if (transcript.termination == null) {
            logger.warn("Retry of record $recordId ended without a Termination summary; keeping the earlier transcript")
            record.failureReason = (if (automatic) OFFLINE_REASON else "") + "retry: the transcription did not finish"
            history.update(record)
            if (!automatic) notifier.toast("Retry failed", "The transcription did not finish. The recording is kept; try Retry again.", ToastKind.Warning)
            return RetryResult.TryLater
        }

        if (transcript.text.isBlank()) {
            record.failureReason = "retry: nothing heard"
            history.update(record)
            notifier.toast(if (automatic) "Saved dictation" else "Retry", "Nothing was heard in the recording.", ToastKind.Warning)
            return RetryResult.GiveUp
        }

        val request = WritingOptions.saved(record).request(
            record, settings, cleanupTerms(settings, record, transcript.text), transcript.pauseMarkedText, record.shortened,
        ).copy(isEnglish = transcript.isEnglish)
        val result = postProcessor.process(transcript.text, request)
        reportCleanupProblem(result.configurationProblem, result.applied)
        // An automatic retry takes over the clipboard only soon after the dictation: later, the user has moved on and
        // the text waits in History instead.
        val copy = !automatic || clock() - (record.createdAt + record.durationMs) <= AUTO_COPY_WINDOW_MS
        if (copy) clipboardGate.withLock { clipboard.setText(result.text) }
        record.rawTranscript = transcript.text
        record.cleanedText = if (result.applied) result.text else ""
        record.insertedText = result.text
        record.llmModel = result.model
        record.status = if (copy) RecordStatus.CopiedOnly else RecordStatus.Transcribed
        record.failureReason = if (result.applied) null else result.failureReason
        record.updatedAt = clock()
        record.costEstimate = (record.costEstimate ?: 0.0) + CostEstimator.llmCost(result.model, result.promptTokens, result.completionTokens, result.cacheReadTokens, result.cacheWriteTokens)
        // The recording was kept only so it could be transcribed: with "Store audio" off it goes now that it has been.
        val dropAudio = !settings.storeAudio
        if (dropAudio) record.audioPath = null
        history.update(record)
        if (dropAudio) runCatching { File(audio).delete() }
        if (automatic) {
            notifier.toast(
                "Saved dictation transcribed",
                if (copy) "The dictation recorded while offline is on the clipboard." else "The dictation recorded while offline is in History.",
                ToastKind.Success,
            )
        } else {
            notifier.toast("Retry complete", "Text copied to the clipboard.", ToastKind.Success)
        }
        return RetryResult.Done
    }

    /** Streams a WAV file through a fresh transcriber session. Used by Retry and the debug stream test. */
    suspend fun transcribeWav(wavPath: String, speed: Double, onTurn: ((TurnMessage) -> Unit)?): WavTranscription =
        transcribeWav(wavPath, speed, null, onTurn)

    private suspend fun transcribeWav(wavPath: String, speed: Double, context: String?, onTurn: ((TurnMessage) -> Unit)?): WavTranscription = replayGate.withLock {
        val settings = settings.current
        val assembler = TranscriptAssembler()
        val capture = captures.createWavReplay(wavPath, speed)
        val transcriber = transcribers.create()
        val frames = Channel<AudioFrame>(Channel.UNLIMITED)
        val done = CompletableDeferred<Unit>()
        val bytes = AtomicLong()
        capture.onFrame = { f ->
            bytes.addAndGet(f.pcm16.size.toLong())
            frames.trySend(f)
        }
        capture.onCompleted = {
            frames.close()
            done.complete(Unit)
        }
        capture.onFault = { e ->
            frames.close(e)
            done.completeExceptionally(e)
        }
        transcriber.onTurn = { t ->
            assembler.ingest(t)
            onTurn?.invoke(t)
        }
        transcriber.onFault = { e -> done.completeExceptionally(e) }
        try {
            val started = clock()
            try {
                withTimeout(CONNECT_TIMEOUT_MS + 2_000) { transcriber.connect(sessionOptions(settings, context)) }
            } catch (e: TimeoutCancellationException) {
                // A failure Retry reports, as in a dictation; left as a cancellation it would end the Retry without a word.
                throw TimeoutException("Connection timed out")
            }
            capture.start()
            coroutineScope {
                val sender = launch { for (frame in frames) transcriber.sendAudio(frame.pcm16) }
                done.await()
                sender.join()
            }

            val termination = transcriber.shutdown(HANDSHAKE_CAP_MS)
            WavTranscription(assembler.finalText, bytes.get() * 1000 / (AudioFrame.SAMPLE_RATE * 2), transcriber.connectLatencyMs, termination, clock() - started, assembler.pauseMarkedText, assembler.isEnglish)
        } finally {
            capture.close()
            transcriber.abort()
        }
    }

    private enum class Outcome { Released, Cancelled, Faulted, Interrupted, Cap }

    /** How [stream] ended: every frame sent on [transcriber] (whose [fault] may still come), or no connection in time. */
    private sealed interface StreamEnd {
        /**
         * [segmentAudioMs]: the audio this connection was sent; [backlogMs]: how much of it the server had not yet been
         * able to process when the last frame went out (it keeps up with about 1.25x real time).
         */
        class Drained(val transcriber: StreamingTranscriber, val fault: CompletableDeferred<Throwable>, val segmentAudioMs: Long, val backlogMs: Long) : StreamEnd

        class Lost(val error: Throwable) : StreamEnd
    }

    private sealed interface ControlEvent {
        data class Press(val wavPath: String?, val caller: CallerRequest? = null) : ControlEvent

        data object Release : ControlEvent


        data object HandsFree : ControlEvent

        data class Cancel(val silent: Boolean) : ControlEvent

        data object Interrupt : ControlEvent

        data class CallerDone(val caller: CallerRequest, val discard: Boolean) : ControlEvent
    }

    /** Mutable per-dictation state shared between the control loop and the session job. */
    private class DictationSession(val startedAt: Long, val simulatedWavPath: String?, private val levels: LevelMeter,
        val caller: CallerRequest?, val machine: DictationStateMachine, val previous: Job?,
    ) {
        val released = CompletableDeferred<Unit>()

        /** Completes with true for a silent cancel (no badge). */
        val cancelled = CompletableDeferred<Boolean>()

        /** The microphone failed. A network fault never ends the recording (see [stream]). */
        val faulted = CompletableDeferred<Throwable>()

        /** The accessibility service went away (see [DictationOrchestrator.interrupt]). */
        val interrupted = CompletableDeferred<Unit>()
        private val started = System.nanoTime()
        private val marks = mutableListOf<Pair<String, Long>>()
        val frames = Channel<AudioFrame>(Channel.UNLIMITED)
        val assembler = TranscriptAssembler()
        private val bytes = AtomicLong()

        @Volatile var context: ForegroundContext = ForegroundContext.Unknown
        @Volatile var sentTerms: List<String>? = null

        @Volatile var rule = ResolvedRule(Tone.Neutral, CleanupLevel.Light, InsertMethod.Direct, null, "default")

        @Volatile var tone: Tone = Tone.Neutral

        @Volatile var level: CleanupLevel = CleanupLevel.Light

        @Volatile var handsFree = false

        @Volatile var transcriber: StreamingTranscriber? = null

        /** Drops the current connection as a network fault would (the debug outage). */
        @Volatile var dropStream: ((Throwable) -> Unit)? = null

        /** The stream is down and reconnecting; the recording goes on. */
        @Volatile var offline = false

        /** Streaming connections made so far (more than one after a reconnection). */
        @Volatile var connections = 0

        /** Audio that could not be kept for sending again was needed after a reconnection: words may be missing. */
        @Volatile var lostAudio = false

        @Volatile private var recordingEndedAt: Long? = null

        /** Completes when the microphone stops (see [endRecording]). */
        val recordingEnded = CompletableDeferred<Unit>()
        @Volatile private var graceMs = RELEASE_RECONNECT_GRACE_MS

        /** Frames sent but not yet covered by a closed turn, with their start (ms into the recording). */
        private val kept = ArrayDeque<Pair<Long, AudioFrame>>()
        private var keptBytes = 0L
        private var sentBytes = 0L
        private var keptOverflowed = false

        /** The bubble's bar height for the latest frame (see [LevelMeter]). */
        @Volatile var lastLevel = 0f

        @Volatile var maxPeak = 0f

        @Volatile var frameCount = 0

        val audioDurationMs: Long get() = bytes.get() * 1000 / (AudioFrame.SAMPLE_RATE * 2)

        fun release() = released.complete(Unit)

        fun cancel(silent: Boolean) = cancelled.complete(silent)

        fun fault(e: Throwable) = faulted.complete(e)

        fun interrupt() = interrupted.complete(Unit)

        /** The microphone stopped (released, capped): from now a connection has [grace] ms to come. */
        fun endRecording(now: Long, grace: Long) {
            graceMs = grace
            recordingEndedAt = now
            recordingEnded.complete(Unit)
        }

        /** Null while recording (reconnect for as long as it lasts); afterwards what is left of the grace. */
        fun reconnectBudgetMs(now: Long): Long? = recordingEndedAt?.let { graceMs - (now - it) }

        /** A frame about to be sent: kept until a closed turn covers it, the oldest dropped past [MAX_KEPT_AUDIO_MS]. */
        fun keep(frame: AudioFrame) = synchronized(kept) {
            kept.addLast(sentBytes * 1000 / BYTES_PER_SECOND to frame)
            sentBytes += frame.pcm16.size
            keptBytes += frame.pcm16.size
            while (keptBytes > MAX_KEPT_AUDIO_MS * BYTES_PER_SECOND / 1000 && kept.size > 1) {
                keptBytes -= kept.removeFirst().second.pcm16.size
                keptOverflowed = true
            }
        }

        /** A closed turn ends at [ms] into the recording: the frames before it will not be needed again. */
        fun confirmUntil(ms: Long) = synchronized(kept) {
            while (kept.isNotEmpty()) {
                val (start, frame) = kept.first()
                if (start + frame.pcm16.size * 1000L / BYTES_PER_SECOND > ms) break
                keptBytes -= kept.removeFirst().second.pcm16.size
            }
            // Everything before the turn's end is covered, so older drops no longer matter.
            if (kept.isEmpty() || kept.first().first <= ms) keptOverflowed = false
        }

        fun keptFrames(): List<AudioFrame> = synchronized(kept) { kept.map { it.second } }

        /**
         * A connection was made: returns where its audio starts in the recording. A reconnection sends the kept frames
         * again, so the transcript drops its open turn (heard again) and numbers the new session's turns after the closed ones.
         */
        fun startSegment(now: Long): Long = synchronized(kept) {
            connections++
            if (connections > 1) assembler.startSegment()
            // Audio dropped from the buffer (an outage longer than it holds) never reaches this connection.
            if (keptOverflowed) lostAudio = true
            segmentConnectedAt = now
            segmentStartMs = kept.firstOrNull()?.first ?: (sentBytes * 1000 / BYTES_PER_SECOND)
            segmentStartMs
        }

        private var segmentConnectedAt = 0L
        private var segmentStartMs = 0L

        /** Frames waiting in the queue go into the bounded buffer (while no connection is taking them). */
        fun drainToKept() {
            while (true) keep(frames.tryReceive().getOrNull() ?: return)
        }

        /** The audio the current connection has been sent. */
        fun audioSentSinceSegmentMs(): Long = synchronized(kept) { sentBytes * 1000 / BYTES_PER_SECOND - segmentStartMs }

        /** What the current connection was sent beyond what the server can have processed by [now] (about 1.25x real time). */
        fun backlogMs(now: Long): Long = synchronized(kept) {
            (audioSentSinceSegmentMs() - (1.25 * (now - segmentConnectedAt)).toLong()).coerceAtLeast(0)
        }

        /** Notes when a phase was reached, for the one timing line logged per dictation (no text). */
        fun mark(phase: String) = synchronized(marks) {
            if (marks.none { it.first == phase }) marks.add(phase to (System.nanoTime() - started) / 1_000_000)
        }

        /** For example "mic 21, lookup 180, begin 902, release 3410, handshake 4120, cleanup 4800, insert 5130". */
        fun timings(): String = synchronized(marks) { marks.joinToString(", ") { "${it.first} ${it.second}" } }

        fun onFrame(frame: AudioFrame) {
            bytes.addAndGet(frame.pcm16.size.toLong())
            lastLevel = levels.add(frame.peak)
            if (frame.peak > maxPeak) maxPeak = frame.peak
            frameCount++
        }
    }

    companion object {
        /** The insertion method the app rules give [target] (used when text lands somewhere other than where it started). */
        fun insertMethodFor(target: ForegroundContext, settings: AppSettings): InsertMethod =
            AppRulesResolver.resolve(target, settings.appRules, settings.defaultTone, settings.defaultCleanupLevel, settings.insertMethod).insertMethod

        fun sessionOptions(settings: AppSettings, context: String? = null) = SessionOptions(
            speechModel = settings.speechModel,
            keyterms = KeytermsSelector.select(settings.dictionary, context = context),
            languageCodes = settings.languageCodes?.takeIf { it.isNotBlank() },
            minTurnSilenceMs = DICTATION_MIN_TURN_SILENCE_MS,
            maxTurnSilenceMs = DICTATION_MAX_TURN_SILENCE_MS,
        )

        /**
         * Silence before AssemblyAI may end a turn at terminal punctuation. Its default (100 ms) suits voice agents:
         * a pause to think mid-sentence became a full stop and a new capitalised sentence. Dictation needs no early
         * turn ends, because finishing the dictation force-ends the last turn at once.
         */
        const val DICTATION_MIN_TURN_SILENCE_MS = 1_000

        /** Silence after which a turn ends even without terminal punctuation (default 1000 ms). */
        const val DICTATION_MAX_TURN_SILENCE_MS = 3_600

        const val CONNECT_TIMEOUT_MS = 3_000L

        /** After the user finishes, how long a stream that is down may take to come back before the dictation is saved for a retry. */
        const val RELEASE_RECONNECT_GRACE_MS = 3_000L

        /** Reconnection delays: from this, doubling up to [RECONNECT_MAX_DELAY_MS]. */
        const val RECONNECT_FIRST_DELAY_MS = 500L
        const val RECONNECT_MAX_DELAY_MS = 4_000L

        /** The most audio kept for sending again after a reconnection (about 9.6 MB). */
        const val MAX_KEPT_AUDIO_MS = 5 * 60_000L
        private const val BYTES_PER_SECOND = AudioFrame.SAMPLE_RATE * 2L

        /** Failure reason of a dictation saved for a retry because the network let it down. */
        const val OFFLINE_REASON = "Offline: "

        /** Audio a connection may still have to process when the dictation finishes without the summary being checked. */
        const val BACKLOG_TOLERANCE_MS = 1_500L

        /** An automatic retry copies its text only within this long of the dictation's end; later it goes to History alone. */
        const val AUTO_COPY_WINDOW_MS = 90_000L

        /** A field lookup normally takes tens of milliseconds; one that takes this long is given up. */
        const val LOOKUP_TIMEOUT_MS = 5_000L

        /** How long a caller has to take its text once given it; a caller that does not is treated as gone. */
        const val CALLER_TAKE_TIMEOUT_MS = 5_000L
        const val HANDSHAKE_CAP_MS = 2_500L

        /** How long the Termination summary is still awaited after an insertion that went ahead at the closing turn. */
        const val TERMINATION_AFTER_TURNS_MS = 1_000L

        /**
         * Replay pace for Retry: real time. AssemblyAI processes streamed audio at about 1.25x real time at most and then
         * ends the session with a short handshake, so the old 4x replay left the end of any recording longer than a few
         * seconds unprocessed and the retry came back silently cut off. A retry therefore takes about as long as the
         * recording.
         */
        const val RETRY_REPLAY_SPEED = 1.0

        /** Failure reason of a dictation still recording when the accessibility service went away. */
        const val INTERRUPTED_REASON = "Interrupted: the accessibility service stopped during the dictation"

        /**
         * What AssemblyAI bills: the time the streaming session was open, from its Termination summary; otherwise the
         * measured fallback. The audio length alone misses the connection and handshake time.
         */
        fun billedSeconds(termination: TerminationMessage?, fallbackSeconds: Double): Double =
            termination?.sessionDurationSeconds?.takeIf { it > 0 } ?: fallbackSeconds

        /** A failure reason added after another (cleanup, then insertion) is appended, never overwrites it. */
        fun appendReason(existing: String?, added: String?): String? = when {
            existing.isNullOrEmpty() -> added
            added.isNullOrEmpty() -> existing
            else -> "$existing; $added"
        }
        const val SILENT_MIC_WARNING_MS = 2_000L
        const val TAIL_DRAIN_MS = 1_500L

        private fun countWords(s: String) = s.split(Regex("\\s+")).count { it.isNotEmpty() }
    }
}

data class WavTranscription(
    val text: String,
    val audioDurationMs: Long,
    val connectLatencyMs: Long?,
    val termination: TerminationMessage?,
    val wallClockMs: Long,
    val pauseMarkedText: String? = null,
    val isEnglish: Boolean? = null,
)
