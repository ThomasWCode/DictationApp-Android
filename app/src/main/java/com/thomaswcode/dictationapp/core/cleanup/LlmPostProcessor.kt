package com.thomaswcode.dictationapp.core.cleanup

import com.anthropic.client.AnthropicClientAsync
import com.anthropic.client.okhttp.AnthropicOkHttpClientAsync
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCountTokensParams
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.TextBlockParam
import com.anthropic.models.messages.ThinkingConfigBetweenTools
import com.anthropic.models.messages.ThinkingConfigDisabled
import com.thomaswcode.dictationapp.core.transcription.TranscriptAssembler
import com.thomaswcode.dictationapp.core.Logger
import com.thomaswcode.dictationapp.core.settings.ApiKeyProvider
import com.thomaswcode.dictationapp.core.settings.AppSettings
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.time.Duration
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Builds the Anthropic client for a key and base URL (tests point it at a MockWebServer). */
fun interface AnthropicClients {
    fun create(apiKey: String, baseUrl: String, timeoutMs: Long): AnthropicClientAsync
}

/** The SDK's OkHttp client, with its own retries off: the model chain and its time budget decide what happens next. */
object SdkAnthropicClients : AnthropicClients {
    override fun create(apiKey: String, baseUrl: String, timeoutMs: Long): AnthropicClientAsync =
        AnthropicOkHttpClientAsync.builder()
            .apiKey(apiKey)
            .baseUrl(baseUrl)
            .maxRetries(0)
            .timeout(Duration.ofMillis(timeoutMs))
            .build()
}

/**
 * Anthropic Messages call (Claude Haiku 5.5 by default) through the official SDK, with a per-model fallback chain.
 * Budget: 4 s per attempt, 8 s total. Rate limits (429), overload (529), a model the key may not use (403), unknown
 * models and other failures move to the next model; only a rejected key (401) stops the chain. An answer the model did
 * not finish (stop reason other than "end_turn", for example "max_tokens" or "refusal") is never used: the next model is
 * tried. Any total failure returns the normalised raw transcript so the user always gets their words. Thinking is
 * turned off and effort set low, otherwise the model spends the budget thinking about a transcript it only tidies.
 *
 * The transcript goes in `<transcript>` tags, never as a bare request: a dictated prompt for another AI ("give me a list
 * of...") sent bare reads as a request to this model, which then answered or refused it ("Sorry, I can't help with that")
 * and the reply was inserted in place of the user's words.
 */
class LlmPostProcessor(
    private val clients: AnthropicClients,
    private val keys: ApiKeyProvider,
    private val settings: () -> AppSettings,
    private val logger: Logger,
    private val perAttemptTimeoutMs: Long = PER_ATTEMPT_TIMEOUT_MS,
    private val totalTimeoutMs: Long = TOTAL_TIMEOUT_MS,
) : TextPostProcessor {
    private val clientLock = Any()
    private var cachedClient: Pair<String, AnthropicClientAsync>? = null

    /** When a call last went out (System.nanoTime), 0 for never: its connection is still pooled for a while. */
    @Volatile private var lastCallAt = 0L

    /**
     * Makes the connection to the API ready while the user speaks: a token count (free, no model run) on the client the
     * cleanup will use, so the call after the release finds the TLS connection open and, the first time, the SDK
     * loaded (the first call on the phone took 1.6 s against 0.8 s warm). Skipped when a call went out in the last
     * [WARM_WINDOW_MS] or without a key; failures are ignored.
     */
    override suspend fun warmUp() {
        val key = keys.llmKey() ?: return
        val model = modelChain(null).firstOrNull() ?: return
        val last = lastCallAt
        if (last != 0L && (System.nanoTime() - last) / 1_000_000 < WARM_WINDOW_MS) return
        lastCallAt = System.nanoTime()
        try {
            withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                client(key).messages().countTokens(MessageCountTokensParams.builder().model(model).addUserMessage("warm up").build()).await()
            }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException || e is VirtualMachineError) throw e
            logger.debug("Warming the cleanup connection failed: ${e.message}")
        }
    }

    fun modelChain(overrideModel: String?): List<String> {
        val s = settings()
        val chain = mutableListOf<String>()
        if (!overrideModel.isNullOrBlank()) chain.add(overrideModel.trim())
        if (s.llmModel.isNotBlank()) chain.add(s.llmModel.trim())
        chain.addAll(s.llmFallbackModels.filter { it.isNotBlank() }.map { it.trim() })
        val seen = HashSet<String>()
        return chain.filter { seen.add(it.lowercase()) }
    }

    val baseUrl: String
        get() = settings().llmBaseUrl.trim().trimEnd('/').ifEmpty { AppSettings.DEFAULT_LLM_BASE_URL }

    /** One client per key and endpoint, kept so its connections are reused between dictations. */
    private fun client(key: String): AnthropicClientAsync = synchronized(clientLock) {
        val id = "$baseUrl\n$key"
        cachedClient?.takeIf { it.first == id }?.second ?: clients.create(key, baseUrl, perAttemptTimeoutMs).also { created ->
            cachedClient?.second?.let { old -> runCatching { old.close() } }
            cachedClient = id to created
        }
    }

    override suspend fun process(rawTranscript: String, request: PostProcessRequest): PostProcessResult {
        val fallback = WritingRules.format(rawTranscript, request)
        val key = keys.llmKey() ?: return PostProcessResult(fallback, false, null, "no-llm-key")
        val models = modelChain(request.modelOverride)
        if (models.isEmpty()) {
            return PostProcessResult(fallback, false, null, "no-model")
        }

        // The model sees where the speaker paused, so it can rejoin a sentence the transcriber ended at a pause to think.
        // Not at None, which keeps the transcript's punctuation even when a tone runs the LLM.
        val marked = request.pauseMarkedTranscript
        // Marked only when turns were actually joined (the texts differ), and never when the speaker's own words contain
        // the marker, which would otherwise be treated as a pause and removed.
        val input = if (request.level != CleanupLevel.None && marked != null && marked != rawTranscript &&
            !rawTranscript.contains(TranscriptAssembler.PAUSE_MARKER, ignoreCase = true)
        ) marked else rawTranscript
        val pauseMarkers = input !== rawTranscript
        val systemPrompt = PromptBuilder.buildSystemPrompt(
            PromptContext(request.level, request.tone, request.keyterms, request.appName, request.url, request.appHint, pauseMarkers, request.concise, request.ruleShortening),
        )
        val started = System.nanoTime()
        val attempts = mutableListOf<String>() // one reason per failed attempt: the trail kept when every model fails
        var configurationProblem: String? = null

        try {
            return withTimeout(totalTimeoutMs) {
                for (model in models) {
                    try {
                        val message = withTimeoutOrNull(perAttemptTimeoutMs) {
                            client(key).messages().create(requestParams(model, systemPrompt, input)).await()
                        }
                        if (message == null) {
                            attempts.add("$model:timeout")
                            logger.warn("LLM $model took over $perAttemptTimeoutMs ms")
                            continue
                        }

                        val parsed = parse(message)
                        val stop = parsed.stopReason
                        if (stop != null && stop != StopReason.END_TURN.toString()) {
                            // Cut off ("max_tokens"), refused ("refusal") or otherwise unfinished: the text may be missing
                            // its end or not be the user's words, which the length check cannot tell, so it is never inserted.
                            attempts.add("$model:incomplete-$stop")
                            logger.warn("LLM output from $model not finished ($stop, ${parsed.outputTokens} output tokens, ${parsed.content.length} chars); trying the next model")
                            continue
                        }

                        // Markers removed first, so the checks see exactly the text that would be inserted.
                        var validation = OutputValidator.validate(rawTranscript, if (pauseMarkers) TranscriptAssembler.removePauseMarkers(parsed.content) else parsed.content, request.concise, request.acronyms || request.clipWords)
                        if (validation.isValid && WritingRules.introducesDisabledShortening(rawTranscript, validation.text, request)) {
                            validation = ValidationResult(false, validation.text, "disabled-shortening")
                        }

                        if (!validation.isValid) {
                            attempts.add("$model:invalid-${validation.reason}")
                            // Reason and size only: log files outlive the history retention, so no dictated text.
                            logger.warn("LLM output from $model rejected (${validation.reason}, ${parsed.content.length} chars)")
                            continue
                        }

                        val elapsed = (System.nanoTime() - started) / 1_000_000
                        lastCallAt = System.nanoTime()
                        logger.info("LLM cleanup via $model in $elapsed ms (level=${request.level}, tone=${request.tone}, pauses=$pauseMarkers, stop=${stop ?: "none"}, tokens=${parsed.inputTokens}+${parsed.outputTokens}, cache read ${parsed.cacheRead} write ${parsed.cacheWrite})")
                        val text = WritingRules.finish(fallback, validation.text, request)
                        return@withTimeout PostProcessResult(text, true, model, null, parsed.inputTokens, parsed.outputTokens, configurationProblem, parsed.cacheRead, parsed.cacheWrite)
                    } catch (e: AnthropicServiceException) {
                        val code = e.statusCode()
                        val body = runCatching { e.body().toString() }.getOrNull()
                        attempts.add("$model:http-$code")
                        logger.warn("LLM $model returned $code: ${truncate(body, 300)}")
                        configurationProblem = configurationProblem ?: configurationProblemFor(model, code, body)
                        if (code == 401) {
                            // The key itself is rejected: every other model would refuse it too.
                            return@withTimeout PostProcessResult(fallback, false, null, attempts.joinToString("; "), configurationProblem = configurationProblem)
                        }
                        // 403 model not allowed for this key, 429 rate limit, 404 unknown model, 5xx and 529 overload: next model
                    } catch (e: AnthropicIoException) {
                        attempts.add(if (e.causes().any { it is InterruptedIOException }) "$model:timeout" else "$model:${e.javaClass.simpleName}")
                        logger.warn("LLM $model failed: ${e.message}")
                    } catch (e: IOException) {
                        attempts.add(if (e is InterruptedIOException) "$model:timeout" else "$model:${e.javaClass.simpleName}")
                        logger.warn("LLM $model failed: ${e.message}")
                    } catch (e: IllegalArgumentException) {
                        attempts.add("$model:${e.javaClass.simpleName}")
                        logger.warn("LLM $model returned an unexpected shape", e)
                    } catch (e: IllegalStateException) {
                        if (e is kotlinx.coroutines.CancellationException) throw e // the total budget ran out (TimeoutCancellationException)
                        attempts.add("$model:${e.javaClass.simpleName}")
                        logger.warn("LLM $model returned an unexpected shape", e)
                    } catch (e: Throwable) {
                        // Anything else the SDK throws, Errors included (a class missing after shrinking surfaced as
                        // KotlinReflectionInternalError): the user still gets their words. Not out-of-memory.
                        if (e is kotlinx.coroutines.CancellationException || e is VirtualMachineError) throw e
                        attempts.add("$model:${e.javaClass.simpleName}")
                        logger.warn("LLM $model failed unexpectedly", e)
                    }
                }

                PostProcessResult(fallback, false, null, attempts.joinToString("; ").ifEmpty { "unknown" }, configurationProblem = configurationProblem)
            }
        } catch (e: TimeoutCancellationException) {
            logger.warn("LLM chain hit the $totalTimeoutMs ms total budget")
            attempts.add("total-timeout")
            return PostProcessResult(fallback, false, null, attempts.joinToString("; "), configurationProblem = configurationProblem)
        }
    }

    /**
     * A tiny request to [model] with [key] at [endpoint] (as typed in Settings, saved or not), for Settings' "Test keys":
     * "OK", or what went wrong in a few words. Proves the key and each model of the chain together, so a fallback that
     * would fail is found now rather than mid-dictation.
     */
    suspend fun probe(key: String, model: String, endpoint: String = baseUrl): ProbeResult = try {
        val params = MessageCreateParams.builder()
            .model(model)
            .maxTokens(16)
            .addUserMessage("Reply OK")
            .apply { applyThinking(this, model) }
            .build()
        val message = withTimeoutOrNull(PROBE_TIMEOUT_MS) { clients.create(key, endpoint.trim().trimEnd('/').ifEmpty { AppSettings.DEFAULT_LLM_BASE_URL }, PROBE_TIMEOUT_MS).let { c -> try { c.messages().create(params).await() } finally { c.close() } } }
        if (message == null) ProbeResult(null, "timed out") else ProbeResult(200, "OK")
    } catch (e: AnthropicServiceException) {
        val code = e.statusCode()
        ProbeResult(
            code,
            when (code) {
                401 -> "key rejected"
                403 -> "this key may not use the model (check the key's workspace in the Claude Console, or pick another)"
                404 -> "model not found or retired; pick another"
                429 -> "rate limited; try again later"
                529 -> "Anthropic is overloaded; try again later"
                else -> "HTTP $code ${truncate(runCatching { e.body().toString() }.getOrNull(), 100)}"
            },
        )
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        ProbeResult(null, e.message ?: e.javaClass.simpleName)
    }

    data class ProbeResult(val code: Int?, val text: String)

    private data class ChatResult(val content: String, val inputTokens: Int?, val outputTokens: Int?, val stopReason: String?, val cacheRead: Int = 0, val cacheWrite: Int = 0)

    private fun parse(message: Message): ChatResult {
        // Read by type, never by position: a thinking block can come first.
        val content = message.content().mapNotNull { block -> block.text().orElse(null)?.text() }.joinToString("")
        val usage = message.usage()
        return ChatResult(
            content,
            usage.inputTokens().toInt(),
            usage.outputTokens().toInt(),
            message.stopReason().orElse(null)?.toString(),
            usage.cacheReadInputTokens().orElse(0L).toInt(),
            usage.cacheCreationInputTokens().orElse(0L).toInt(),
        )
    }

    private fun requestParams(model: String, systemPrompt: String, transcript: String): MessageCreateParams =
        MessageCreateParams.builder()
            .model(model)
            .maxTokens(maxTokensFor(transcript).toLong())
            // Cached: the same app and settings send the same prompt, so the next dictation reads it at a tenth of the
            // price and a little faster (about 1,000 tokens, over Haiku 5.5's 512-token minimum).
            .systemOfTextBlockParams(listOf(TextBlockParam.builder().text(systemPrompt).cacheControl(CacheControlEphemeral.builder().build()).build()))
            .addUserMessage(userMessage(transcript))
            .apply { applyThinking(this, model) }
            .build()

    companion object {
        const val PER_ATTEMPT_TIMEOUT_MS = 4_000L
        const val TOTAL_TIMEOUT_MS = 8_000L
        private const val PROBE_TIMEOUT_MS = 15_000L

        /** How long a connection stays warm after a call (connections idle longer may have been closed). */
        const val WARM_WINDOW_MS = 30_000L

        /** The transcript as the model receives it: data between tags, with no request of ours around it to answer. */
        fun userMessage(transcript: String): String = "<transcript>\n$transcript\n</transcript>"

        /** Clamped completion budget: roughly 2x the input plus headroom. */
        fun maxTokensFor(input: String): Int {
            val approxTokens = maxOf(1, input.length / 4)
            return (2 * approxTokens + 100).coerceIn(200, 4000)
        }

        /**
         * How each model is asked not to think. Haiku 5.5 and most current models accept thinking "disabled" with effort
         * low; Sonnet 5.5 rejects "disabled" and takes "between_tools" instead; Opus 5.5 and the Fable models cannot turn
         * thinking off, so only effort is lowered; older models (Haiku 4.5, Sonnet 4.5, Claude 3) think only when asked
         * and reject effort, so neither is sent.
         */
        fun thinkingFor(model: String): Thinking {
            val m = model.lowercase()
            return when {
                LEGACY_MODELS.any { m.startsWith(it) } -> Thinking.Default
                m.contains("sonnet-5-5") -> Thinking.BetweenTools
                m.contains("opus-5-5") || m.contains("fable") || m.contains("mythos") -> Thinking.EffortOnly
                else -> Thinking.Disabled
            }
        }

        enum class Thinking { Disabled, BetweenTools, EffortOnly, Default }

        private val LEGACY_MODELS = listOf("claude-3", "claude-haiku-4", "claude-sonnet-4-5", "claude-sonnet-4-0", "claude-opus-4-0", "claude-opus-4-1", "claude-sonnet-4-2", "claude-opus-4-2")

        private fun applyThinking(builder: MessageCreateParams.Builder, model: String) {
            when (thinkingFor(model)) {
                Thinking.Disabled -> builder.thinking(ThinkingConfigDisabled.builder().build())
                Thinking.BetweenTools -> builder.thinking(ThinkingConfigBetweenTools.builder().build())
                Thinking.EffortOnly, Thinking.Default -> Unit
            }
            if (thinkingFor(model) != Thinking.Default) builder.outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
        }

        /**
         * A failure that will repeat on every dictation until the settings change: the key is rejected (401), the key
         * may not use this model (403), or the model does not exist or was retired (404, or 400 naming the model). Worth
         * telling the user once even when a fallback model covered for it. Null for passing trouble (429, 529, timeouts, 5xx).
         */
        fun configurationProblemFor(model: String, code: Int, body: String?): String? = when {
            code == 401 -> "The Anthropic key was rejected. Check it in Settings › API & models."
            code == 403 -> "The Anthropic key may not use $model. Check the key's workspace in the Claude Console or pick another model in Settings › API & models."
            code == 404 -> "$model is not available (unknown or retired). Pick another model in Settings › API & models."
            code == 400 && body != null && body.contains("model", ignoreCase = true) &&
                (body.contains("decommission", ignoreCase = true) || body.contains("not_found", ignoreCase = true) || body.contains("does not exist", ignoreCase = true)) ->
                "$model is not available (unknown or retired). Pick another model in Settings › API & models."
            else -> null
        }

        private fun AnthropicIoException.causes(): Sequence<Throwable> = generateSequence(this as Throwable) { it.cause }

        private fun truncate(s: String?, max: Int): String = when {
            s == null -> ""
            s.length <= max -> s
            else -> s.substring(0, max) + "…"
        }
    }
}

/** Suspends on an OkHttp call; cancelling the coroutine cancels the call. */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, value, _ -> value.close() }
        }
    })
}
