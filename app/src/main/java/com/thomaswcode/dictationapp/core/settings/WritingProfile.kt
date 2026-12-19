package com.thomaswcode.dictationapp.core.settings

import com.thomaswcode.dictationapp.core.dictionary.DictionaryTerm
import com.thomaswcode.dictationapp.core.rules.AppRule
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Shared with Windows. Only these fields travel, never API credentials, history or usage statistics. */
@Serializable
data class WritingProfile(
    val version: Int,
    val terms: List<Term>,
    val replacements: String,
    val rules: List<AppRule>,
) {
    @Serializable
    data class Term(val term: String, val starred: Boolean = false)

    private val androidRules get() = rules.filter { it.packageGlob?.isNotBlank() == true || it.urlHost?.isNotBlank() == true }

    val skipped get() = rules.size - androidRules.size

    /** Import replaces matching targets in place. Existing rule order, term usage and stars survive. */
    fun merge(settings: AppSettings): AppSettings {
        val dictionary = settings.dictionary.associateByTo(linkedMapOf()) { it.term.lowercase() }
        for (entry in terms) {
            val key = entry.term.trim().lowercase()
            val existing = dictionary[key] ?: DictionaryTerm(entry.term.trim())
            dictionary[key] = existing.copy(starred = existing.starred || entry.starred)
        }
        fun target(rule: AppRule) = rule.packageGlob?.trim()?.lowercase() to rule.urlHost?.trim()?.lowercase()
        val merged = settings.appRules.toMutableList()
        for (rule in androidRules) {
            val index = merged.indexOfFirst { target(it) == target(rule) }
            if (index == -1) merged.add(rule) else merged[index] = rule
        }
        return settings.copy(
            dictionary = dictionary.values.toList(),
            replacements = Corrections.merge(settings.replacements, replacements),
            appRules = merged,
        )
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun encode(settings: AppSettings): String {
            val profile = WritingProfile(1, settings.dictionary.map { Term(it.term, it.starred) }, settings.replacements, settings.appRules)
            return JsonSettingsStore.json.encodeToString(serializer(), profile)
        }

        fun decode(text: String): WritingProfile {
            val profile = json.decodeFromString(serializer(), text.removePrefix("\uFEFF"))
            require(profile.version == 1)
            require(profile.terms.all { it.term.isNotBlank() && it.term.length <= DictionaryTerm.MAX_LENGTH })
            require(Corrections.valid(profile.replacements))
            require(profile.androidRules.all {
                (it.packageGlob.isNullOrBlank() || it.urlHost.isNullOrBlank()) && Corrections.valid(it.replacements)
            })
            return profile
        }
    }
}

/** Later corrections override earlier ones, including when importing a second profile. */
object Corrections {
    private fun lines(text: String) = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }

    fun valid(text: String): Boolean = lines(text).all {
        it.contains("=>") && it.substringBefore("=>").isNotBlank() && it.substringAfter("=>").isNotBlank()
    }

    fun merge(existing: String, added: String): String =
        (lines(existing) + lines(added)).associateBy {
            it.substringBefore("=>").trim().replace('’', '\'').replace('‘', '\'').lowercase()
        }.values.joinToString("\n")
}
