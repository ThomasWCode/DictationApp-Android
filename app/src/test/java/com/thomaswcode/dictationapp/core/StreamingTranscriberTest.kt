package com.thomaswcode.dictationapp.core

import com.thomaswcode.dictationapp.core.settings.AppSettings
import com.thomaswcode.dictationapp.core.transcription.AssemblyAiStreamingTranscriber
import com.thomaswcode.dictationapp.core.transcription.SessionOptions
import com.thomaswcode.dictationapp.core.transcription.TranscriptAssembler
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * The real transcriber against a scripted AssemblyAI over a local WebSocket. Each test sends 2 s of audio, so with the
 * 300 ms silence tail ForceEndpoint goes out at 2.3 s; the session asks for a 1 s min_turn_silence.
 */
class StreamingTranscriberTest {
    private val server = MockWebServer()

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.shutdown()

    /** A Turn message; [endMs] gives it one word ending there, as the server times words. */
    private fun turn(order: Int, text: String, endOfTurn: Boolean, formatted: Boolean, endMs: Int? = null): String {
        val words = endMs?.let { ""","words":[{"text":"x","start":${it - 100},"end":$it,"confidence":0.9,"word_is_final":true}]""" } ?: ""
        return """{"type":"Turn","turn_order":$order,"turn_is_formatted":$formatted,"end_of_turn":$endOfTurn,"transcript":"$text","utterance":"$text"$words}"""
    }

    /**
     * Answers the first audio with [onAudio]'s turns and ForceEndpoint with [onForceEndpoint]'s (a pause between each),
     * then Terminate with the summary.
     */
    private fun scriptedServer(onAudio: List<String>, onForceEndpoint: List<String>, pauseMs: Long = 150) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        private var heard = false

        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("""{"type":"Begin","id":"s1","expires_at":0}""")
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (heard) return
            heard = true
            onAudio.forEach { webSocket.send(it) }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            when {
                text.contains("ForceEndpoint") -> onForceEndpoint.forEach {
                    webSocket.send(it)
                    Thread.sleep(pauseMs)
                }
                text.contains("Terminate") -> {
                    webSocket.send("""{"type":"Termination","audio_duration_seconds":2.3,"session_duration_seconds":3.0}""")
                    webSocket.close(1000, "done")
                }
            }
        }
    })

    /** Connects, sends 2 s of audio and waits until the server's answer to it is in the transcript. */
    private suspend fun connected(heard: String, manual: Boolean = false): Pair<AssemblyAiStreamingTranscriber, TranscriptAssembler> {
        val t = AssemblyAiStreamingTranscriber(OkHttpClient(), StaticKeys(), NoLogger, server.url("/ws").toString().replace("http", "ws"))
        val assembler = TranscriptAssembler()
        t.onTurn = { synchronized(assembler) { assembler.ingest(it) } }
        t.connect(SessionOptions(speechModel = if (manual) AppSettings.SPEECH_MODEL_AGENT_MANUAL else AppSettings.SPEECH_MODEL_PRO, minTurnSilenceMs = 1000))
        t.sendAudio(ByteArray(64_000))
        val deadline = System.currentTimeMillis() + 3_000
        while (text(assembler) != heard) {
            check(System.currentTimeMillis() < deadline) { "the server's first turns never arrived" }
            Thread.sleep(10)
        }
        return t to assembler
    }

    private fun text(assembler: TranscriptAssembler) = synchronized(assembler) { assembler.finalText }

    @Test
    fun replayCanReceiveASummaryAfterTheLiveBillingTimeout() = runBlocking {
        server.enqueue(scriptedServer(listOf(turn(0, "hello", false, false)),
            listOf(turn(0, "Hello.", true, true, 1800)), pauseMs = 1_150))
        val (t, _) = connected("hello", manual = true)
        assertNotNull(t.shutdown(2_500))
    }

    @Test
    fun manualFinalAfterAPauseStartsCleanupEvenWithoutAPartial() = runBlocking {
        for (partial in listOf(true, false)) {
            val audio = if (partial) listOf(turn(0, "hello", false, false)) else emptyList()
            server.enqueue(scriptedServer(audio, listOf(turn(0, "Hello, world.", true, true, 300))))
            val (t, assembler) = connected(if (partial) "hello" else "", manual = true)
            var atSignal: String? = null
            val summary = t.shutdown(2_500) { atSignal = text(assembler) }
            assertEquals("Hello, world.", atSignal)
            assertNotNull(summary)
        }
    }

    @Test
    fun manualUncertainFinalWaitsForTheTail() = runBlocking {
        for ((durationMs, firstEnd) in listOf(11_000 to 500, 2_000 to null, 2_000 to 3_000)) {
            val force = listOf(turn(0, "Start.", true, true, firstEnd), turn(1, "Tail.", true, true, durationMs - 100))
            server.enqueue(scriptedServer(listOf(turn(0, "start", false, false)), force))
            val (t, assembler) = connected("start", manual = true)
            repeat((durationMs - 2_000) / 1_000) { t.sendAudio(ByteArray(32_000)) }
            var atSignal: String? = null
            val summary = t.shutdown(2_500) { atSignal = text(assembler) }
            assertNull(atSignal)
            assertNotNull(summary)
            assertEquals("Start. Tail.", text(assembler))
        }
    }

    @Test
    fun theClosingTurnIsSignalledInItsFormattedFormOnceTheTranscriptHasIt() = runBlocking {
        server.enqueue(scriptedServer(listOf(turn(0, "hello", false, false)), listOf(turn(0, "hello world", true, false, 1_900), turn(0, "Hello, world.", true, true, 1_900))))
        val (t, assembler) = connected("hello")

        var atSignal: String? = null
        val termination = t.shutdown(2_500) { atSignal = text(assembler) }

        // Not at the unformatted turn, and not before the transcript holds the turn that closed it.
        assertEquals("Hello, world.", atSignal)
        assertNotNull(termination)
    }

    @Test
    fun anEarlierTurnsLateFormattedCopyDoesNotCloseTheTurnStillOpen() = runBlocking {
        // Turn 0 ended at a pause (its formatted copy still on the way) and turn 1 is being spoken at the release.
        val audio = listOf(turn(0, "first part", true, false, 300), turn(1, "and", false, false))
        val force = listOf(turn(0, "First part.", true, true, 300), turn(1, "and the rest", true, false, 1_900), turn(1, "And the rest.", true, true, 1_900))
        server.enqueue(scriptedServer(audio, force))
        val (t, assembler) = connected("first part and")

        var atSignal: String? = null
        t.shutdown(2_500) { atSignal = text(assembler) }

        assertEquals("First part. And the rest.", atSignal)
    }

    @Test
    fun aTurnOpenAtTheReleaseThatTheServerEndedByItselfWaitsForTheSummary() = runBlocking {
        // Turn 0 was open at the release, but the audio already held a pause after it and more words: the server ends
        // turn 0 by itself (its last word 2 s before the end of the audio) and only then reaches turn 1.
        val force = listOf(
            turn(0, "first part", true, false, 300),
            turn(0, "First part.", true, true, 300),
            turn(1, "and", false, false),
            turn(1, "And the rest.", true, true, 1_900),
        )
        server.enqueue(scriptedServer(listOf(turn(0, "first part", false, false)), force))
        val (t, assembler) = connected("first part")

        var atSignal: String? = null
        val termination = t.shutdown(2_500) { atSignal = text(assembler) }

        assertNull(atSignal)
        assertNotNull(termination)
        assertEquals("First part. And the rest.", text(assembler))
    }

    @Test
    fun withNoTurnOpenAtTheReleaseTheCallerWaitsForTheSummary() = runBlocking {
        // The turn had closed (its formatted copy comes after the release): the client cannot tell a finished
        // transcript from a server still behind.
        server.enqueue(scriptedServer(listOf(turn(0, "all said", true, false, 300)), listOf(turn(0, "All said.", true, true, 300))))
        val (t, _) = connected("all said")

        var signalled: Boolean? = null
        val termination = t.shutdown(2_500) { signalled = true }

        assertNull(signalled)
        assertNotNull(termination)
    }
}
