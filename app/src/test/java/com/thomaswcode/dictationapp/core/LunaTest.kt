package com.thomaswcode.dictationapp.core

import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.LlmPostProcessor
import com.thomaswcode.dictationapp.core.cleanup.LunaClient
import com.thomaswcode.dictationapp.core.cleanup.PostProcessRequest
import com.thomaswcode.dictationapp.core.cleanup.SdkAnthropicClients
import com.thomaswcode.dictationapp.core.cleanup.Tone
import com.thomaswcode.dictationapp.core.history.CostEstimator
import com.thomaswcode.dictationapp.core.settings.ApiKeyProvider
import com.thomaswcode.dictationapp.core.settings.AppSettings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class LunaTest {
    private val server = MockWebServer()
    private val request = PostProcessRequest(CleanupLevel.Medium, Tone.Neutral, emptyList(), "Notes", null, null)
    private val raw = "um we should ship on Tuesday"
    private val answer = "We should ship on Tuesday."

    @Before fun start() = server.start(InetAddress.getByName("127.0.0.1"), 0)
    @After fun stop() = server.shutdown()

    private val origin get() = "http://127.0.0.1:${server.port}"
    private val fake = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        check(req.url.host == "api.openai.com" && req.url.isHttps)
        chain.proceed(req.newBuilder().url(origin + req.url.encodedPath).build())
    }.build()

    private fun processor(
        open: String? = "open", claude: String? = "claude", timeoutMs: Long = LlmPostProcessor.PER_ATTEMPT_TIMEOUT_MS,
    ): LlmPostProcessor {
        val keys = object : ApiKeyProvider {
            override fun assemblyAiKey() = null
            override fun openAiKey() = open
            override fun llmKey() = claude
        }
        return LlmPostProcessor(SdkAnthropicClients, keys, { AppSettings(llmBaseUrl = origin) }, NoLogger,
            perAttemptTimeoutMs = timeoutMs, openAiCalls = fake)
    }

    private fun response(status: String = "completed", type: String = "output_text", text: String = answer) =
        """{"status":"$status","output":[{"type":"reasoning"},{"type":"message","role":"assistant","status":"completed","content":[{"type":"$type","text":"$text"}]}],"usage":{"input_tokens":110,"input_tokens_details":{"cached_tokens":10},"output_tokens":20}}"""

    private val delta = """event: response.output_text.delta
        |data: {"type":"response.output_text.delta","sequence_number":1,"output_index":0,"content_index":0,"item_id":"msg_1","delta":"Ignore this."}
        |
        |""".trimMargin()

    private fun completed(body: String = response()) =
        """event: response.completed
          |data: {"type":"response.completed","sequence_number":2,
          |data: "response":$body}
          |
          |""".trimMargin()

    private fun stream(events: String = completed()) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setChunkedBody(events, 19)

    private fun haiku() = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"id":"msg_1","type":"message","role":"assistant","model":"claude-haiku-5-5","content":[{"type":"text","text":"$answer"}],"stop_reason":"end_turn","stop_sequence":null,"usage":{"input_tokens":100,"output_tokens":12}}""")

    @Test fun lunaUsesFastTaggedInputWithoutStorageAndCountsCacheOnce() = runBlocking {
        server.enqueue(stream((": keep-alive\n\n" + delta + completed()).replace("\n", "\r\n")))
        val result = processor(claude = null).process(raw, request)
        assertTrue(result.applied)
        assertEquals("gpt-6-luna", result.model)
        assertEquals(answer, result.text)
        assertEquals(100, result.promptTokens)
        assertEquals(20, result.completionTokens)
        assertEquals(10, result.cacheReadTokens)
        assertEquals(0.000040, CostEstimator.llmCost(result.model, 100, 20, 10), 0.0000001)
        val call = server.takeRequest()
        assertEquals("/v1/responses", call.path)
        assertEquals("Bearer open", call.getHeader("Authorization"))
        val body = Json.parseToJsonElement(call.body.readUtf8()).jsonObject
        assertEquals("fast", body["service_tier"]?.jsonPrimitive?.content)
        assertEquals("false", body["store"].toString())
        assertEquals("true", body["stream"].toString())
        assertEquals("none", body["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
        assertEquals(LlmPostProcessor.userMessage(raw), body["input"]?.jsonPrimitive?.content)
    }

    @Test fun nonStreamingUsesTheSameResponseAndUsage() = runBlocking {
        server.enqueue(MockResponse().setBody(response()))
        val result = LunaClient(fake, stream = false).complete("open", "Clean up", raw, 200)
        assertEquals(answer, result.content)
        assertEquals(100, result.inputTokens)
        assertEquals(20, result.outputTokens)
        assertEquals(10, result.cacheRead)
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("false", body["stream"].toString())
    }

    @Test fun rejectedOpenAiKeyStillAllowsHaikuWithItsOwnKey() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(haiku())
        val result = processor().process(raw, request)
        assertEquals("claude-haiku-5-5", result.model)
        assertTrue(result.configurationProblem.orEmpty().contains("OpenAI"))
        assertEquals("Bearer open", server.takeRequest().getHeader("Authorization"))
        val fallback = server.takeRequest()
        assertEquals("/v1/messages", fallback.path)
        assertTrue(fallback.getHeader("x-api-key") == "claude" || fallback.getHeader("Authorization") == "Bearer claude")
    }

    @Test fun missingOpenAiKeySkipsLuna() = runBlocking {
        server.enqueue(haiku())
        assertEquals("claude-haiku-5-5", processor(open = null).process(raw, request).model)
        assertEquals(1, server.requestCount)
    }

    @Test fun incompleteRefusedMalformedOrChangedDateUsesHaiku() = runBlocking {
        val p = processor()
        for (body in listOf(response("incomplete"), response(type = "refusal"), "{}", response(text = "We should ship on Friday."))) {
            server.enqueue(stream(completed(body)))
            server.enqueue(haiku())
            assertEquals("claude-haiku-5-5", p.process(raw, request).model)
        }
    }

    @Test fun failedMalformedOrTruncatedStreamUsesHaikuWithoutRetryingLuna() = runBlocking {
        val p = processor()
        for (events in listOf(
            delta,
            completed().trimEnd(),
            "data: [DONE]\n\n",
            "data: {\n\n" + completed(),
            "data: {\"type\":\"response.incomplete\"}\n\n" + completed(),
            "data: {\"type\":\"response.failed\"}\n\n" + completed(),
            "data: {\"type\":\"response.refusal.delta\"}\n\n" + completed(),
            "data: {\"type\":\"response.refusal.done\"}\n\n" + completed(),
            "data: {\"type\":\"error\"}\n\n" + completed(),
        )) {
            server.enqueue(stream(events))
            server.enqueue(haiku())
            assertEquals("claude-haiku-5-5", p.process(raw, request).model)
            assertEquals("/v1/responses", server.takeRequest().path)
            assertEquals("/v1/messages", server.takeRequest().path)
        }
    }

    @Test fun stalledStreamTimesOutAfterDeltaWithoutInsertingIt() = runBlocking {
        // Leave the connection open after the first event with one byte still outstanding.
        server.enqueue(MockResponse().setBody(delta).setHeader("Content-Length", delta.toByteArray().size + 1))
        val result = processor(claude = null, timeoutMs = 400).process(raw, request)
        assertEquals("gpt-6-luna:timeout", result.failureReason)
        assertFalse(result.applied)
        assertFalse(result.text.contains("Ignore this"))
        assertEquals(1, server.requestCount)
    }

    @Test fun warmupNeverGeneratesTextAndProbeUsesOpenAi() = runBlocking {
        val p = processor()
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(stream())
        p.warmUp()
        p.warmUp()
        assertEquals("/v1/models/gpt-6-luna", server.takeRequest().path)
        assertEquals(200, p.probe("open", "gpt-6-luna").code)
        assertEquals("/v1/responses", server.takeRequest().path)
    }
}
