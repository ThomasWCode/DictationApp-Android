package com.thomaswcode.dictationapp.core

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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test

/** The real transcriber against a scripted AssemblyAI over a local WebSocket. */
class StreamingTranscriberTest {
    private val server = MockWebServer()

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.shutdown()

    /** Answers ForceEndpoint with an unformatted closing turn, then its formatted version, then the Termination summary. */
    private fun scriptedServer() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("""{"type":"Begin","id":"s1","expires_at":0}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            when {
                text.contains("ForceEndpoint") -> {
                    webSocket.send("""{"type":"Turn","turn_order":0,"turn_is_formatted":false,"end_of_turn":true,"transcript":"hello world","utterance":"hello world"}""")
                    Thread.sleep(150)
                    webSocket.send("""{"type":"Turn","turn_order":0,"turn_is_formatted":true,"end_of_turn":true,"transcript":"Hello, world.","utterance":"Hello, world."}""")
                }
                text.contains("Terminate") -> {
                    webSocket.send("""{"type":"Termination","audio_duration_seconds":1.0,"session_duration_seconds":2.0}""")
                    webSocket.close(1000, "done")
                }
            }
        }
    })

    @Test
    fun theClosingTurnIsSignalledInItsFormattedFormOnceTheTranscriptHasIt() = runBlocking {
        server.enqueue(scriptedServer())
        val t = AssemblyAiStreamingTranscriber(OkHttpClient(), StaticKeys(), NoLogger, server.url("/ws").toString().replace("http", "ws"))
        val assembler = TranscriptAssembler()
        t.onTurn = { assembler.ingest(it) }
        t.connect(SessionOptions(speechModel = "universal-3-5-pro"))
        t.sendAudio(ByteArray(3200))

        var atSignal: String? = null
        val termination = t.shutdown(2_500) { atSignal = assembler.finalText }

        // Not at the unformatted turn, and not before the transcript holds the turn that closed it.
        assertEquals("Hello, world.", atSignal)
        assertNotNull(termination)
    }
}
