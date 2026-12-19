package com.thomaswcode.dictationapp.core

import com.thomaswcode.dictationapp.core.audio.AudioFrame
import com.thomaswcode.dictationapp.core.audio.WavData
import com.thomaswcode.dictationapp.core.audio.WavFileSink
import com.thomaswcode.dictationapp.core.audio.WavReplayAudioCapture
import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.LlmPostProcessor
import com.thomaswcode.dictationapp.core.cleanup.PostProcessRequest
import com.thomaswcode.dictationapp.core.cleanup.SdkAnthropicClients
import com.thomaswcode.dictationapp.core.cleanup.Tone
import com.thomaswcode.dictationapp.core.dictionary.DictionaryTerm
import com.thomaswcode.dictationapp.core.history.RetentionPolicy
import com.thomaswcode.dictationapp.core.settings.ApiKeyProvider
import com.thomaswcode.dictationapp.core.settings.AppSettings
import com.thomaswcode.dictationapp.core.settings.BubbleSide
import com.thomaswcode.dictationapp.core.settings.JsonSettingsStore
import com.thomaswcode.dictationapp.core.settings.SecretStore
import com.thomaswcode.dictationapp.core.settings.SettingsApiKeyProvider
import com.thomaswcode.dictationapp.core.settings.SettingsStore
import com.thomaswcode.dictationapp.core.transcription.SessionOptions
import com.thomaswcode.dictationapp.ui.testCleanupKeys
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class FixedSettings(initial: AppSettings) : SettingsStore {
    private val state = MutableStateFlow(initial)
    override val flow: StateFlow<AppSettings> = state

    override fun update(transform: (AppSettings) -> AppSettings): AppSettings = transform(state.value).also { state.value = it }
}

class StaticKeys(private val assembly: String? = "aai", private val llm: String? = "sk-ant-test") : ApiKeyProvider {
    override fun assemblyAiKey() = assembly

    override fun llmKey() = llm
}

/** Ported from the Windows LlmPostProcessorTests, with MockWebServer standing in for Anthropic's Messages API. */
class LlmPostProcessorTest {
    private val server = MockWebServer()
    private val request = PostProcessRequest(CleanupLevel.Medium, Tone.Formal, listOf("LSHTM"), "Gmail", null, "This is an email.")
    private val raw = "so um I think we should ship on tuesday"

    // One address, by number: "localhost" can also mean ::1 (Linux CI), and after a call given up on a connection that
    // never finished an exchange OkHttp tries the other address first, where nothing listens ("Connection refused").
    @Before
    fun start() = server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)

    @After
    fun stop() = server.shutdown()

    private fun settings(model: String = "a", fallbacks: List<String> = listOf("b", "c")) =
        FixedSettings(AppSettings(llmBaseUrl = "http://127.0.0.1:${server.port}/", llmModel = model, llmFallbackModels = fallbacks))

    private fun processor(s: SettingsStore = settings(), keys: ApiKeyProvider = StaticKeys(), perAttempt: Long = 4_000, total: Long = 8_000) =
        LlmPostProcessor(SdkAnthropicClients, keys, { s.current }, NoLogger, perAttempt, total)

    private fun message(content: String, stop: String = "end_turn", input: Int = 100, output: Int = 12) = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(
            """{"id":"msg_1","type":"message","role":"assistant","model":"m","content":[{"type":"text","text":${kotlinx.serialization.json.JsonPrimitive(content)}}],""" +
                """"stop_reason":"$stop","stop_sequence":null,"usage":{"input_tokens":$input,"output_tokens":$output}}""",
        )

    private fun ok(content: String) = message(content)

    private fun error(code: Int, type: String, text: String = "x") = MockResponse().setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody("""{"type":"error","error":{"type":"$type","message":"$text"}}""")

    @Test
    fun anAnswerCutOffAtTheTokenLimitIsNotUsedAndTheNextModelIsTried() = runBlocking {
        // Half the text passes the length check, so only the stop reason shows it is incomplete.
        server.enqueue(message("So I think we should", "max_tokens"))
        server.enqueue(message("So I think we should ship on Tuesday."))
        val result = processor().process(raw, request)
        assertTrue(result.applied)
        assertEquals("b", result.model)
        assertEquals("So I think we should ship on Tuesday.", result.text)
    }

    @Test
    fun whenEveryModelIsCutOffTheRawTextIsUsedAndTheTrailKept() = runBlocking {
        repeat(3) { server.enqueue(message("So I think we", "max_tokens")) }
        val result = processor().process(raw, request)
        assertFalse(result.applied)
        assertEquals("a:incomplete-max_tokens; b:incomplete-max_tokens; c:incomplete-max_tokens", result.failureReason)
        assertNull(result.configurationProblem)
    }

    @Test
    fun aRefusalStopIsNeverInsertedAndTheNextModelIsTried() = runBlocking {
        server.enqueue(message("", "refusal"))
        server.enqueue(ok("I think we should ship on Tuesday."))
        val result = processor().process(raw, request)
        assertTrue(result.applied)
        assertEquals("b", result.model)
    }

    @Test
    fun aReplyToADictatedPromptIsRejectedAndTheWordsKept() = runBlocking {
        val prompt = "give me a list of the um the best ways to revise for an exam in two weeks"
        repeat(3) { server.enqueue(ok("I'm sorry, but I can't help with that here. My role is limited to cleaning up dictated text.")) }
        val result = processor().process(prompt, request)
        assertFalse(result.applied)
        assertEquals(prompt.replaceFirstChar { it.uppercase() }, result.text)
        assertTrue(result.failureReason!!, result.failureReason!!.startsWith("a:invalid-banned-prefix"))
    }

    @Test
    fun aModelTheKeyMayNotUseMovesToTheNextAndIsReported() = runBlocking {
        server.enqueue(error(403, "permission_error", "model blocked"))
        server.enqueue(ok("I think we should ship on Tuesday."))
        val result = processor().process(raw, request)
        assertTrue(result.applied)
        assertEquals("b", result.model)
        assertTrue(result.configurationProblem!!.contains("may not use a"))
    }

    @Test
    fun anUnknownModelIsAConfigurationProblemButOverloadIsNot() = runBlocking {
        server.enqueue(error(404, "not_found_error", "model: a"))
        server.enqueue(ok("I think we should ship on Tuesday."))
        assertTrue(processor().process(raw, request).configurationProblem!!.contains("a is not available"))

        server.enqueue(error(529, "overloaded_error", "Overloaded"))
        server.enqueue(ok("I think we should ship on Tuesday."))
        assertNull(processor().process(raw, request).configurationProblem)
    }

    @Test
    fun callsTheMessagesApiWithTheKeyAndReturnsCleanedText() = runBlocking {
        server.enqueue(ok("I think we should ship on Tuesday."))
        val result = processor(settings(model = "claude-haiku-5-5")).process(raw, request)
        assertTrue(result.applied)
        assertEquals("I think we should ship on Tuesday.", result.text)
        assertEquals("claude-haiku-5-5", result.model)
        assertEquals(100, result.promptTokens)
        val call = server.takeRequest()
        // The SDK sends the key as a bearer token (API version 2026-10-21) or, on older versions, as x-api-key.
        assertEquals("sk-ant-test", call.getHeader("x-api-key") ?: call.getHeader("Authorization")?.removePrefix("Bearer "))
        assertNotNull(call.getHeader("anthropic-version"))
        assertEquals("/v1/messages", call.path)
        val body = call.body.readUtf8()
        // Haiku 5.5 rejects temperature with a 400; thinking off and effort low keep it fast.
        assertFalse(body, body.contains("temperature"))
        assertTrue(body, body.contains("\"thinking\":{\"type\":\"disabled\"}"))
        assertTrue(body, body.contains("\"effort\":\"low\""))
        assertTrue(body.contains("LSHTM"))
        // The transcript is data in tags, never a bare request the model could answer.
        assertTrue(body, body.contains("<transcript>\\n$raw\\n</transcript>"))
    }

    @Test
    fun eachModelIsAskedNotToThinkInTheWayItAccepts() {
        assertEquals(LlmPostProcessor.Companion.Thinking.Disabled, LlmPostProcessor.thinkingFor("claude-haiku-5-5"))
        assertEquals(LlmPostProcessor.Companion.Thinking.BetweenTools, LlmPostProcessor.thinkingFor("claude-sonnet-5-5"))
        assertEquals(LlmPostProcessor.Companion.Thinking.EffortOnly, LlmPostProcessor.thinkingFor("claude-opus-5-5"))
        assertEquals(LlmPostProcessor.Companion.Thinking.Default, LlmPostProcessor.thinkingFor("claude-haiku-4-5"))
    }

    @Test
    fun theModelSeesThePausesAndNoMarkerReachesTheText() = runBlocking {
        server.enqueue(ok("Typing into the box [pause] still adds a space."))
        val marked = request.copy(level = CleanupLevel.Light, tone = Tone.Neutral, pauseMarkedTranscript = "Typing into the box [pause] still adds a space.")
        val result = processor().process("Typing into the box. Still adds a space.", marked)
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body, body.contains("Typing into the box [pause] still adds a space."))
        assertTrue(body.contains("marks where the speaker stopped"))
        assertEquals("Typing into the box still adds a space.", result.text)
    }

    @Test
    fun outputIsValidatedAfterPauseMarkersAreRemoved() = runBlocking {
        // A banned prefix hidden behind a marker, then a reply that is nothing but markers: both fall back.
        server.enqueue(ok("[pause] Sure! Here is your text."))
        server.enqueue(ok("[pause] [pause] [pause] [pause] [pause] [pause] [pause] [pause]"))
        server.enqueue(ok("[pause] [pause] [pause] [pause] [pause] [pause] [pause] [pause]"))
        val marked = request.copy(level = CleanupLevel.Light, tone = Tone.Neutral, pauseMarkedTranscript = "Typing into the box [pause] still adds a space.")
        val result = processor().process("Typing into the box. Still adds a space.", marked)
        assertFalse(result.applied)
        assertEquals("Typing into the box. Still adds a space.", result.text)
    }

    @Test
    fun literalPauseMarkersInTheSpeakersWordsAreKept() = runBlocking {
        server.enqueue(ok("Type [pause] where the recording stops."))
        server.enqueue(ok("Type [pause] here. Then stop."))
        val light = request.copy(level = CleanupLevel.Light, tone = Tone.Neutral)
        // One turn: nothing was joined, so the marked text equals the transcript and the words are left alone.
        val result = processor().process("Type [pause] where the recording stops.", light.copy(pauseMarkedTranscript = "Type [pause] where the recording stops."))
        assertEquals("Type [pause] where the recording stops.", result.text)
        assertFalse(server.takeRequest().body.readUtf8().contains("marks where the speaker stopped"))
        // Several turns, but the speaker said the marker: no markers are used at all.
        processor().process("Type [pause] here. Then stop.", light.copy(pauseMarkedTranscript = "Type [pause] here [pause] then stop."))
        assertFalse(server.takeRequest().body.readUtf8().contains("marks where the speaker stopped"))
    }

    @Test
    fun levelNoneKeepsTheTranscriptPunctuation() = runBlocking {
        server.enqueue(ok("Typing into the box. Still adds a space."))
        val none = request.copy(level = CleanupLevel.None, tone = Tone.Formal, pauseMarkedTranscript = "Typing into the box [pause] still adds a space.")
        processor().process("Typing into the box. Still adds a space.", none)
        assertFalse(server.takeRequest().body.readUtf8().contains("[pause]"))
    }

    @Test
    fun rateLimitAndOverloadMoveToTheNextModel() = runBlocking {
        server.enqueue(error(429, "rate_limit_error"))
        server.enqueue(error(529, "overloaded_error"))
        server.enqueue(ok("I think we should ship on Tuesday."))
        val result = processor().process(raw, request)
        assertTrue(result.applied)
        assertEquals("c", result.model)
        assertEquals(listOf("a", "b", "c"), (1..3).map { Regex("\"model\":\"(\\w)\"").find(server.takeRequest().body.readUtf8())!!.groupValues[1] })
    }

    @Test
    fun unauthorizedStopsTheChainAndReturnsRaw() = runBlocking {
        server.enqueue(error(401, "authentication_error"))
        val result = processor().process("raw period", request)
        assertFalse(result.applied)
        assertEquals("Raw.", result.text)
        assertEquals(1, server.requestCount)
        assertTrue(result.failureReason!!.contains("http-401"))
        assertTrue(result.configurationProblem!!.contains("Anthropic key was rejected"))
    }

    @Test
    fun invalidOutputIsRejectedAndNextModelTried() = runBlocking {
        server.enqueue(ok("Sure! Here is your text."))
        server.enqueue(ok("I think we should ship on Tuesday."))
        val result = processor().process(raw, request)
        assertTrue(result.applied)
        assertEquals("b", result.model)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun allModelsFailingReturnsNormalisedRawWithReason() = runBlocking {
        repeat(3) { server.enqueue(error(500, "api_error")) }
        val result = processor().process("hello new line world", request)
        assertFalse(result.applied)
        assertEquals("Hello\nWorld", result.text)
        assertTrue(result.failureReason!!.contains("http-500"))
    }

    @Test
    fun missingKeyShortCircuits() = runBlocking {
        val result = processor(keys = StaticKeys(llm = null)).process(raw, request)
        assertFalse(result.applied)
        assertEquals("no-llm-key", result.failureReason)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun perAttemptTimeoutMovesToNextModel() = runBlocking {
        // Answered by model, not in arrival order: on a busy CI runner model a's request can reach the server after it
        // was given up, and then took the next model's answer.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.body.readUtf8().contains("\"model\":\"a\"")) ok("slow").setHeadersDelay(5, TimeUnit.SECONDS)
                else ok("I think we should ship on Tuesday.")
        }
        val warnings = java.util.Collections.synchronizedList(mutableListOf<String>())
        val logger = object : Logger by NoLogger {
            override fun warn(message: String, error: Throwable?) {
                warnings.add(message + (error?.let { " ($it, cause ${it.cause})" } ?: ""))
            }
        }
        val result = LlmPostProcessor(SdkAnthropicClients, StaticKeys(), { settings().current }, logger, 3_000, 8_000).process(raw, request)
        assertTrue("${result.failureReason}: $warnings", result.applied)
        assertEquals("b", result.model)
    }

    @Test
    fun totalTimeoutGivesUpWithRawText() = runBlocking {
        repeat(3) { server.enqueue(ok("slow").setHeadersDelay(2, TimeUnit.SECONDS)) }
        val result = processor(perAttempt = 1_500, total = 600).process("some words to clean up", request)
        assertFalse(result.applied)
        assertEquals("Some words to clean up", result.text)
        assertEquals("total-timeout", result.failureReason)
    }

    @Test
    fun probeSaysOkOrWhatWentWrong() = runBlocking {
        server.enqueue(ok("OK"))
        server.enqueue(error(404, "not_found_error", "model: nope"))
        val p = processor()
        assertEquals(200, p.probe("sk-ant-test", "claude-haiku-5-5").code)
        val missing = p.probe("sk-ant-test", "nope")
        assertEquals(404, missing.code)
        assertTrue(missing.text.contains("not found"))
    }

    @Test
    fun maxTokensIsClamped() {
        assertEquals(200, LlmPostProcessor.maxTokensFor("hi"))
        assertEquals(4000, LlmPostProcessor.maxTokensFor("x".repeat(40_000)))
        assertEquals(2 * 100 + 100, LlmPostProcessor.maxTokensFor("x".repeat(400)))
    }

    @Test
    fun modelChainDedupesAndHonoursOverride() {
        val p = processor(settings(model = "a", fallbacks = listOf("b", "A", "c", " ")))
        assertEquals(listOf("z", "a", "b", "c"), p.modelChain("z"))
        assertEquals(listOf("a", "b", "c"), p.modelChain(null))
    }
}

class SettingsStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun roundTripsAndPublishes() {
        val file = File(tmp.root, "settings.json")
        val store = JsonSettingsStore(file, NoLogger)
        store.update {
            it.copy(
                defaultTone = Tone.Formal,
                bubbleSizePercent = 130,
                bubbleSide = BubbleSide.Left,
                historyRetention = RetentionPolicy.Forever,
                dictionary = listOf(DictionaryTerm("LSHTM", starred = true)),
            )
        }
        assertEquals(Tone.Formal, store.current.defaultTone)
        val reloaded = JsonSettingsStore(file, NoLogger).current
        assertEquals(Tone.Formal, reloaded.defaultTone)
        assertEquals(130, reloaded.bubbleSizePercent)
        assertEquals(BubbleSide.Left, reloaded.bubbleSide)
        assertEquals(RetentionPolicy.Forever, reloaded.historyRetention)
        assertEquals("LSHTM", reloaded.dictionary.single().term)
        assertEquals(AppSettings().appRules, reloaded.appRules)
        assertTrue(file.readText().contains("\"defaultTone\": \"Formal\""))
    }

    @Test
    fun schema1SeededRulesAreRemovedAndUserRulesKept() {
        val file = File(tmp.root, "settings.json").apply {
            writeText(
                """{"schemaVersion":1,"appRules":[
                  {"packageGlob":"com.google.android.gm","tone":"Formal","level":"Medium","insertMethod":"Paste","hint":"This is an email."},
                  {"packageGlob":"com.whatsapp","tone":"Formal","level":"High","hint":"This is a chat message."},
                  {"urlHost":"docs.google.com","tone":"Formal","level":"Medium","hint":"This is a document."},
                  {"packageGlob":"com.Slack","tone":"Casual","level":"Light","insertMethod":"Paste","hint":"This is a chat message."},
                  {"packageGlob":"com.termux","tone":"Neutral","level":"None","hint":"This is a terminal.","enabled":false},
                  {"packageGlob":"com.example.notes","tone":"Casual"}
                ]}""",
            )
        }
        val store = JsonSettingsStore(file, NoLogger)
        assertEquals(AppSettings.CURRENT_SCHEMA, store.current.schemaVersion)
        // Seeds go (WhatsApp's tone/level changed, which does not count); customised seeds and user rules stay.
        assertEquals(listOf("com.Slack", "com.termux", "com.example.notes"), store.current.appRules.map { it.packageGlob })
        // Persisted, so the migration runs once.
        assertTrue(file.readText().contains("\"schemaVersion\": ${AppSettings.CURRENT_SCHEMA}"))
        assertFalse(file.readText().contains("com.whatsapp"))
    }

    @Test
    fun schema2RulesAreNotMigratedAgain() {
        val file = File(tmp.root, "settings.json").apply { writeText("""{"schemaVersion":2,"appRules":[{"packageGlob":"com.whatsapp","tone":"Casual"}]}""") }
        assertEquals(listOf("com.whatsapp"), JsonSettingsStore(file, NoLogger).current.appRules.map { it.packageGlob })
    }

    @Test
    fun legacyGroqSettingsMoveToTheCurrentCleanupDefaults() {
        val file = File(tmp.root, "settings.json").apply {
            writeText("""{"schemaVersion":2,"groqApiKeyProtected":"old","llmBaseUrl":"https://api.groq.com/openai/v1/","llmModel":"openai/gpt-oss-120b","llmFallbackModels":["qwen/qwen3.8-27b"],"defaultTone":"Formal"}""")
        }
        val s = JsonSettingsStore(file, NoLogger).current
        assertEquals(AppSettings.CURRENT_SCHEMA, s.schemaVersion)
        assertEquals("https://api.anthropic.com", s.llmBaseUrl)
        assertEquals("gpt-6-luna", s.llmModel)
        assertEquals(listOf("claude-haiku-5-5"), s.llmFallbackModels)
        assertFalse(s.hasAnthropicKey)
        assertEquals(Tone.Formal, s.defaultTone)
        assertFalse(file.readText().contains("groq"))
    }

    @Test
    fun schema4UpgradesOnlyTheStockHaikuChainAndPreservesTheStoredKey() {
        val file = File(tmp.root, "settings.json").apply {
            writeText("""{"schemaVersion":3,"anthropicApiKeyProtected":"protected","llmModel":"claude-haiku-5-5","llmFallbackModels":[]}""")
        }
        val store = JsonSettingsStore(file, NoLogger)
        assertEquals(AppSettings(anthropicApiKeyProtected = "protected"), store.current)
        assertTrue(store.current.hasCleanupKey)
        assertFalse(store.current.hasOpenAiKey)

        // A deliberate switch back to Haiku in schema 4 must survive the next launch.
        store.update { it.copy(llmModel = "claude-haiku-5-5", llmFallbackModels = emptyList()) }
        assertEquals(store.current, JsonSettingsStore(file, NoLogger).current)
    }

    @Test
    fun customModelsFallbacksAndEndpointsSurviveSchema4() {
        val file = File(tmp.root, "settings.json")
        fun load(json: String): AppSettings {
            file.writeText(json)
            val migrated = JsonSettingsStore(file, NoLogger).current
            assertEquals(AppSettings.CURRENT_SCHEMA, migrated.schemaVersion)
            return migrated
        }
        val custom = load("""{"schemaVersion":3,"llmModel":"custom-primary"}""")
        assertEquals("custom-primary", custom.llmModel)
        assertTrue(custom.llmFallbackModels.isEmpty())
        val chain = load("""{"schemaVersion":3,"llmFallbackModels":["custom-fallback"]}""")
        assertEquals("claude-haiku-5-5", chain.llmModel)
        assertEquals(listOf("custom-fallback"), chain.llmFallbackModels)
        val proxy = load("""{"schemaVersion":3,"llmBaseUrl":"https://example.invalid"}""")
        assertEquals("https://example.invalid", proxy.llmBaseUrl)
        assertEquals("claude-haiku-5-5", proxy.llmModel)
        assertTrue(proxy.llmFallbackModels.isEmpty())
    }

    @Test
    fun newSettingsAndSessionsUseManualTurns() {
        val store = JsonSettingsStore(File(tmp.root, "settings.json"), NoLogger)
        assertEquals(AppSettings.SPEECH_MODEL_AGENT_MANUAL, store.current.speechModel)
        assertTrue(SessionOptions().manual)
    }

    @Test
    fun schema5MovesOnlyTheOldStockSpeechModelAndRunsOnce() {
        val file = File(tmp.root, "settings.json")
        val models = listOf(AppSettings.SPEECH_MODEL_PRO, AppSettings.SPEECH_MODEL_STANDARD,
            AppSettings.SPEECH_MODEL_AGENT, AppSettings.SPEECH_MODEL_AGENT_MANUAL, "custom")
        for (model in models) {
            file.writeText("""{"schemaVersion":4,"speechModel":"$model","llmModel":"custom","llmFallbackModels":[]}""")
            val store = JsonSettingsStore(file, NoLogger)
            val expected = if (model == AppSettings.SPEECH_MODEL_PRO) AppSettings.SPEECH_MODEL_AGENT_MANUAL else model
            assertEquals(5, store.current.schemaVersion)
            assertEquals(expected, store.current.speechModel)
            assertEquals("custom", store.current.llmModel)
            assertTrue(store.current.llmFallbackModels.isEmpty())
            assertTrue(file.readText().contains("\"schemaVersion\": 5"))
            store.update { it.copy(speechModel = AppSettings.SPEECH_MODEL_PRO) }
            assertEquals(AppSettings.SPEECH_MODEL_PRO, JsonSettingsStore(file, NoLogger).current.speechModel)
        }
    }

    @Test
    fun cleanupOnlyNeedsOneConfiguredProvider() {
        val openAi = AppSettings(openAiApiKeyProtected = "protected")
        assertTrue(openAi.hasCleanupKey)
        assertTrue(openAi.hasOpenAiKey)
        assertFalse(openAi.hasAnthropicKey)
        assertFalse(openAi.copy(llmModel = "claude-haiku-5-5").hasCleanupKey)
        assertFalse(AppSettings().hasCleanupKey)
        assertTrue(AppSettings.isOpenAiModel(" GPT-6-LUNA "))
        assertFalse(AppSettings.isOpenAiModel("gpt-6-luna-other"))
    }

    @Test
    fun testKeysRoutesEachModelIndependentlyAndDoesNotExposeErrors() = runBlocking {
        val models = listOf("gpt-6-luna", "claude-haiku-5-5", " GPT-6-LUNA ", "custom")
        val calls = mutableListOf<Pair<String, String>>()
        val results = testCleanupKeys(models, "one", "two") { key, model ->
            calls += key to model
            if (key == "one") 401 else 200
        }
        assertEquals(listOf("one" to "gpt-6-luna", "two" to "claude-haiku-5-5", "two" to "custom"), calls)
        assertTrue(results.first().contains("rejected"))
        assertTrue(results.last().contains("OK"))
        val failed = testCleanupKeys(models.reversed(), "one", "two") { key, _ ->
            if (key == "two") error("sensitive error detail") else 200
        }
        assertTrue(failed.any { "OpenAI" in it && "OK" in it })
        assertTrue(failed.none { "sensitive" in it })
        val skipped = testCleanupKeys(models, "one", "") { key, _ ->
            assertEquals("one", key)
            200
        }
        assertEquals(2, skipped.count { "no key" in it })
    }

    @Test
    fun aSaveReplacesTheFileInOneStepAndLeavesNoTempFile() {
        val file = File(tmp.root, "settings.json")
        val store = JsonSettingsStore(file, NoLogger)
        store.update { it.copy(defaultTone = Tone.Formal) }
        store.update { it.copy(defaultTone = Tone.Casual) }
        assertEquals(Tone.Casual, JsonSettingsStore(file, NoLogger).current.defaultTone)
        assertEquals(listOf("settings.json"), tmp.root.list()!!.toList())
    }

    @Test
    fun aSaveThatFailsKeepsTheSettingsAndSaysWhy() {
        // The settings folder is a file, so nothing can be written there (like a full disk).
        val blocked = File(tmp.root, "blocked").apply { writeText("") }
        val failures = mutableListOf<Exception>()
        val store = JsonSettingsStore(File(blocked, "settings.json"), NoLogger) { failures += it }

        val result = store.update { it.copy(defaultTone = Tone.Formal) }

        assertEquals(AppSettings(), result)
        assertEquals(AppSettings(), store.current)
        assertEquals(1, failures.size)
    }

    @Test
    fun corruptFileIsMovedAsideAndDefaultsUsed() {
        val file = File(tmp.root, "settings.json").apply { writeText("{ not json") }
        val store = JsonSettingsStore(file, NoLogger)
        assertEquals(AppSettings(), store.current)
        assertFalse(file.exists())
        assertTrue(tmp.root.listFiles()!!.any { it.name.startsWith("settings.json.corrupt-") })
    }

    @Test
    fun unknownKeysAndEnumValuesFallBackToDefaults() {
        val file = File(tmp.root, "settings.json").apply { writeText("""{"defaultTone":"Pirate","someFutureSetting":true,"bubbleOpacityPercent":55}""") }
        val s = JsonSettingsStore(file, NoLogger).current
        assertEquals(Tone.Neutral, s.defaultTone)
        assertEquals(55, s.bubbleOpacityPercent)
    }

    @Test
    fun keyProviderUnprotectsStoredKeysSeparately() {
        val secrets = object : SecretStore {
            override fun protect(plaintext: String) = "enc:" + plaintext.reversed()

            override fun unprotect(protectedValue: String) = if (protectedValue.startsWith("enc:")) protectedValue.removePrefix("enc:").reversed() else null
        }
        val store = FixedSettings(AppSettings(apiKeyProtected = secrets.protect(" aai-key "), anthropicApiKeyProtected = "garbage"))
        val keys = SettingsApiKeyProvider(store, secrets)
        assertEquals("aai-key", keys.assemblyAiKey())
        assertNull(keys.llmKey())
        assertNull(keys.openAiKey())
        store.update { it.copy(anthropicApiKeyProtected = secrets.protect("claude"), openAiApiKeyProtected = secrets.protect(" luna ")) }
        assertEquals("luna", keys.openAiKey())
        assertEquals("claude", keys.llmKey())
        store.update { it.copy(anthropicApiKeyProtected = null, openAiApiKeyProtected = "garbage") }
        assertNull(keys.llmKey())
        assertNull(keys.openAiKey())
    }
}

class WavTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun sinkWritesAValidHeaderAndReadsBack() {
        val path = File(tmp.root, "a/b/test.wav").path
        val sink = WavFileSink(path)
        val pcm = ByteArray(AudioFrame.FRAME_BYTES) { (it % 7).toByte() }
        sink.write(pcm)
        sink.write(pcm)
        sink.complete()
        assertEquals(2L * pcm.size, sink.bytesWritten)
        assertEquals(44L + 2 * pcm.size, File(path).length())
        val wav = WavData.read(path)
        assertEquals(16_000, wav.sampleRate)
        assertEquals(1, wav.channels)
        assertEquals(200L, wav.durationMs)
        assertArrayEquals(pcm + pcm, wav.pcm16)
    }

    @Test
    fun discardDeletesTheFile() {
        val path = File(tmp.root, "d.wav").path
        val sink = WavFileSink(path)
        sink.write(ByteArray(10))
        sink.discard()
        assertFalse(File(path).exists())
    }

    @Test
    fun replayDeliversAllAudioInWholeFramesThenCompletes() {
        // The last 100 bytes (3 ms) go out zero-padded to a whole frame: AssemblyAI takes chunks of 50 ms or more.
        val path = File(tmp.root, "r.wav").path
        WavFileSink(path).apply {
            write(ByteArray(AudioFrame.FRAME_BYTES * 3 + 100) { 1 })
            complete()
        }
        val capture = WavReplayAudioCapture(path, 20.0)
        val frames = mutableListOf<ByteArray>()
        val done = CountDownLatch(1)
        capture.onFrame = { synchronized(frames) { frames.add(it.pcm16) } }
        capture.onCompleted = { done.countDown() }
        capture.start()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(4, frames.size)
        assertTrue(frames.all { it.size == AudioFrame.FRAME_BYTES })
        assertEquals(AudioFrame.FRAME_BYTES * 3 + 100, frames.sumOf { f -> f.count { it == 1.toByte() } })
    }

    @Test
    fun replayReadsAnUnfinishedRecordingToItsEnd() {
        // A recording left by a crash still says its data is empty; the replay (Retry) reads what the file holds.
        val path = File(tmp.root, "u.wav").path
        val sink = WavFileSink(path)
        sink.write(ByteArray(AudioFrame.FRAME_BYTES * 2) { 1 })
        sink.close()
        val capture = WavReplayAudioCapture(path, 20.0)
        var bytes = 0
        val done = CountDownLatch(1)
        capture.onFrame = { f -> bytes += f.pcm16.count { it == 1.toByte() } }
        capture.onCompleted = { done.countDown() }
        capture.start()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(AudioFrame.FRAME_BYTES * 2, bytes)
    }

    @Test
    fun peakIsScaledToUnitRange() {
        assertEquals(0f, AudioFrame.peakOf(ByteArray(8)), 0f)
        val loud = byteArrayOf(0x00, 0x80.toByte(), 0xFF.toByte(), 0x7F) // -32768, 32767
        assertEquals(1f, AudioFrame.peakOf(loud), 0.001f)
        assertNotNull(AudioFrame.peakOf(ByteArray(1)))
    }
}
