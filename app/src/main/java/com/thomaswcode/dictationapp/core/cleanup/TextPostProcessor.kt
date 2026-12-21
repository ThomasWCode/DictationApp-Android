package com.thomaswcode.dictationapp.core.cleanup

data class PostProcessRequest(
    val level: CleanupLevel,
    val tone: Tone,
    val keyterms: List<String>,
    val appName: String,
    val url: String?,
    val appHint: String?,
    val modelOverride: String? = null,
    /** The transcript with pauses marked (TranscriptAssembler.pauseMarkedText), sent to the LLM instead when set. */
    val pauseMarkedTranscript: String? = null,
    /** Finished with the bubble's shorten button: cut what speaking added, keep every detail (PromptBuilder.conciseInstruction). */
    val concise: Boolean = false,
    val fast: Boolean = false,
    val acronyms: Boolean = false,
    val clipWords: Boolean = false,
    val omitPeriod: Boolean = false,
    val replacements: String = "",
    val forceRemote: Boolean = false,
    val ruleShortening: Boolean = false,
    val isEnglish: Boolean? = null,
)

data class PostProcessResult(
    val text: String,
    val applied: Boolean,
    val model: String?,
    val failureReason: String?,
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    /**
     * A settings problem that will recur on every dictation (rejected key, a model the key may not use, an unknown or
     * retired model), set even when a fallback model covered for it, so the user can be told once.
     */
    val configurationProblem: String? = null,
    /** Prompt tokens read from the cache (billed at a tenth) and written to it (billed at 1.25 times). */
    val cacheReadTokens: Int? = null,
    val cacheWriteTokens: Int? = null,
    val local: Boolean = false,
) {
    companion object {
        fun passthrough(text: String) = PostProcessResult(text, false, null, null)
    }
}

interface TextPostProcessor {
    suspend fun process(rawTranscript: String, request: PostProcessRequest): PostProcessResult

    /** Makes the connection ready while the user speaks, so the call after the release does not pay for it. */
    suspend fun warmUp() = Unit
}

/** Spoken commands and writing rules, without a model call. */
class PassthroughPostProcessor : TextPostProcessor {
    override suspend fun process(rawTranscript: String, request: PostProcessRequest): PostProcessResult =
        PostProcessResult.passthrough(WritingRules.format(rawTranscript, request))
}

/** Keep None+Neutral and eligible fast replies local. Always send explicit re-cleans and shortening. */
class PostProcessorRouter(
    private val passthrough: TextPostProcessor,
    private val llm: TextPostProcessor,
) : TextPostProcessor {
    override suspend fun process(rawTranscript: String, request: PostProcessRequest): PostProcessResult =
        when {
            request.forceRemote || request.concise || WritingRules.hasCustomHint(request) -> llm.process(rawTranscript, request)
            !needsLlm(request.level, request.tone) -> passthrough.process(rawTranscript, request)
            WritingRules.canFinishLocally(rawTranscript, request) ->
                PostProcessResult(WritingRules.format(rawTranscript, request), false, null, null, local = true)
            else -> llm.process(rawTranscript, request)
        }

    /** Warmed whatever the style: the app rule that decides it is only known once the field lookup returns. */
    override suspend fun warmUp() = llm.warmUp()

    companion object {
        fun needsLlm(level: CleanupLevel, tone: Tone): Boolean = level != CleanupLevel.None || tone != Tone.Neutral
    }
}
