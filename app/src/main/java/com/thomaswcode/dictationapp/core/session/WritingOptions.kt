package com.thomaswcode.dictationapp.core.session

import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.PostProcessRequest
import com.thomaswcode.dictationapp.core.history.DictationRecord
import com.thomaswcode.dictationapp.core.insertion.ForegroundContext
import com.thomaswcode.dictationapp.core.rules.ResolvedRule
import com.thomaswcode.dictationapp.core.settings.AppSettings
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Persist app-specific choices for replay. Personal vocabulary stays in Settings. */
@Serializable
internal data class WritingOptions(
    val hint: String? = null,
    val acronyms: Boolean = false,
    val clipWords: Boolean = false,
    val omitPeriod: Boolean = false,
    val fast: Boolean = false,
    val replacements: String = "",
    val ruleShortening: Boolean = false,
) {
    fun save(): String = Json.encodeToString(serializer(), this)

    fun request(
        record: DictationRecord,
        settings: AppSettings,
        terms: List<String>,
        pauses: String?,
        concise: Boolean,
        force: Boolean = false,
        confirmed: Boolean = true,
    ): PostProcessRequest {
        val level = if (concise && record.level == CleanupLevel.None) CleanupLevel.Medium else record.level
        val host = ForegroundContext.Unknown.copy(url = record.url).urlHost
        return PostProcessRequest(
            level, record.tone, terms, record.appName, host, hint, pauseMarkedTranscript = pauses,
            concise = concise, fast = confirmed && fast, acronyms = acronyms, clipWords = clipWords,
            omitPeriod = omitPeriod, replacements = listOf(settings.replacements, replacements).filter { it.isNotBlank() }.joinToString("\n"),
            forceRemote = force, ruleShortening = ruleShortening,
        )
    }

    companion object {
        fun from(rule: ResolvedRule) = WritingOptions(rule.hint, rule.acronyms, rule.clipWords, rule.omitPeriod, rule.fast, rule.replacements, rule.concise)

        fun saved(record: DictationRecord) = record.writingOptions?.let {
            try {
                Json.decodeFromString(serializer(), it)
            } catch (_: IllegalArgumentException) {
                null
            }
        } ?: WritingOptions()
    }
}
