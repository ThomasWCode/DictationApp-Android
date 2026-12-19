package com.thomaswcode.dictationapp.core

import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.LlmPostProcessor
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

    private fun processor(open: String? = "open", claude: String? = "claude"): LlmPostProcessor {
        val keys = object : ApiKeyProvider {
            override fun assemblyAiKey() = null
            override fun openAiKey() = open
            override fun llmKey() = claude
        }
        val origin = "http://127.0.0.1:${server.port}"
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            check(req.url.host == "api.openai.com" && req.url.isHttps)
            chain.proceed(req.newBuilder().url(origin + req.url.encodedPath).build())
        }.build()
        return LlmPostProcessor(SdkAnthropicClients, keys, { AppSettings(llmBaseUrl = origin) }, NoLogger, openAiCalls = fake)
    }

    private fun reply(status: String = "completed", type: String = "output_text", text: String = answer) = MockResponse()
        .setBody("""{"status":"$status","output":[{"type":"reasoning"},{"type":"message","role":"assistant","status":"completed","content":[{"type":"$type","text":"$text"}]}],"usage":{"input_tokens":110,"input_tokens_details":{"cached_tokens":10},"output_tokens":20}}""")

    private fun haiku() = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"id":"msg_1","type":"message","role":"assistant","model":"claude-haiku-5-5","content":[{"type":"text","text":"$answer"}],"stop_reason":"end_turn","stop_sequence":null,"usage":{"input_tokens":100,"output_tokens":12}}""")

    @Test fun lunaUsesFastTaggedInputWithoutStorageAndCountsCacheOnce() = runBlocking {
        server.enqueue(reply())
        val result = processor(claude = null).process(raw, request)
        assertTrue(result.applied)
        assertEquals("gpt-6-luna", result.model)
        assertEquals(answer, result.text)
        assertEquals(100, result.promptTokens)
        assertEquals(10, result.cacheReadTokens)
        assertEquals(0.000040, CostEstimator.llmCost(result.model, 100, 20, 10), 0.0000001)
        val call = server.takeRequest()
        assertEquals("/v1/responses", call.path)
        assertEquals("Bearer open", call.getHeader("Authorization"))
        val body = Json.parseToJsonElement(call.body.readUtf8()).jsonObject
        assertEquals("fast", body["service_tier"]?.jsonPrimitive?.content)
        assertEquals("false", body["store"].toString())
        assertEquals("none", body["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
        assertEquals(LlmPostProcessor.userMessage(raw), body["input"]?.jsonPrimitive?.content)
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
        for (response in listOf(reply("incomplete"), reply(type = "refusal"), MockResponse().setBody("{}"), reply(text = "We should ship on Friday."))) {
            server.enqueue(response)
            server.enqueue(haiku())
            assertEquals("claude-haiku-5-5", p.process(raw, request).model)
        }
    }

    @Test fun warmupNeverGeneratesTextAndProbeUsesOpenAi() = runBlocking {
        val p = processor()
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(reply())
        p.warmUp()
        p.warmUp()
        assertEquals("/v1/models/gpt-6-luna", server.takeRequest().path)
        assertEquals(200, p.probe("open", "gpt-6-luna").code)
        assertEquals("/v1/responses", server.takeRequest().path)
    }
}
