package com.thomaswcode.dictationapp.core.cleanup

import java.util.Locale

data class ValidationResult(val isValid: Boolean, val text: String, val reason: String?)

/**
 * Pure. Guards against the classic small-model failures: wrapping output in quotes or fences, prefacing
 * with "Here is", answering or refusing instead of cleaning, or truncating. Rejected output falls back to raw text.
 */
object OutputValidator {
    const val MAX_LENGTH_RATIO = 2.5
    const val MIN_LENGTH_RATIO = 0.4

    /** With the shorten button, a long rambling dictation may legitimately come back much shorter. */
    const val MIN_LENGTH_RATIO_CONCISE = 0.15

    /**
     * Below this share of the output's words found in the transcript, the output is an answer or a refusal, not a
     * cleanup. Real cleanups keep at least 80% (328 of them on the phone, Medium); the answers and refusals that were
     * inserted kept 20-56%.
     */
    const val MIN_WORD_OVERLAP = 0.5

    /** Outputs shorter than this many words are not judged by overlap: one changed word swings it too far. */
    const val MIN_WORDS_FOR_OVERLAP = 4

    private val bannedPrefixes = listOf(
        "here is", "here's", "here are", "sure", "certainly", "of course", "okay, here", "ok, here",
        "the cleaned", "cleaned text:", "cleaned transcript", "output:", "as an ai", "i'm sorry", "i am sorry",
        "sorry", "i can't", "i cannot", "i'm unable", "i am unable", "unfortunately", "i won't",
    )

    private val codeFence = Regex("""^```[a-zA-Z]*\s*\n([\s\S]*?)\n?```\s*$""")
    private val word = Regex("""[\p{L}\p{N}]+""")

    /** Chinese and Japanese characters, each counted as a word: those scripts have no spaces between words. */
    private val cjk = Regex("""([\u3040-\u30FF\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF])""")

    fun validate(rawInput: String, modelOutput: String?, concise: Boolean = false, abbreviations: Boolean = false): ValidationResult {
        if (modelOutput == null) {
            return ValidationResult(false, "", "empty")
        }

        val text = ListFormatter.joinBulletQuantities(strip(modelOutput))
        if (text.isEmpty()) {
            return ValidationResult(false, text, "empty")
        }

        // Curly apostrophes count as straight ones ("I’m sorry" got through once), and an opening the speaker began
        // with themselves ("Sorry I'm late", "I can't make it" written out as "I cannot") is theirs, not the model's.
        val output = words(text)
        val spoken = words(rawInput)
        for (prefix in bannedPrefixes) {
            val phrase = words(prefix)
            if (startsWith(output, phrase) && !speakerOpensWith(spoken, phrase)) {
                return ValidationResult(false, text, "banned-prefix:$prefix")
            }
        }

        // Compare equivalent spellings for word overlap and list items. Keep the actual reply intact.
        var source = BritishSpelling.forComparison(SpokenCommandNormaliser.normalise(rawInput))
        var answer = BritishSpelling.forComparison(text)
        if (concise || abbreviations) {
            source = expandShortenings(source)
            answer = expandShortenings(answer)
        }

        val before = DetailGuard.canonical(source)
        val after = DetailGuard.canonical(answer)
        val inputLen = maxOf(1, before.length)
        val ratio = after.length.toDouble() / inputLen
        if (inputLen >= 20 && ratio > MAX_LENGTH_RATIO) {
            return ValidationResult(false, text, "too-long:" + String.format(Locale.ROOT, "%.2f", ratio))
        }

        if (inputLen >= 20 && ratio < (if (concise) MIN_LENGTH_RATIO_CONCISE else MIN_LENGTH_RATIO)) {
            return ValidationResult(false, text, "too-short:" + String.format(Locale.ROOT, "%.2f", ratio))
        }

        // Shortened, the speaker's "oh my god" may come back as "omg": both sides are compared written out, so a
        // transcript that already says "omg" or names Eve still matches itself.
        val overlap = wordOverlap(before, after)
        if (overlap != null && overlap < MIN_WORD_OVERLAP) {
            return ValidationResult(false, text, "not-the-transcript:" + String.format(Locale.ROOT, "%.2f", overlap))
        }

        val issue = DetailGuard.check(source, answer)
        return ValidationResult(issue == null, text, issue)
    }

    /**
     * The share of [output]'s words that appear in [rawInput], or null when the output is too short to judge. An answer
     * or a refusal is in the model's own words; a cleanup keeps the speaker's.
     */
    fun wordOverlap(rawInput: String, output: String): Double? {
        val out = words(output)
        if (out.size < MIN_WORDS_FOR_OVERLAP) return null
        val spoken = words(rawInput).toHashSet()
        return out.count { it in spoken }.toDouble() / out.size
    }

    /** Words that may come before what the speaker meant to start with ("um, sorry I'm late"). */
    private val openingFillers = setOf("um", "umm", "uh", "er", "erm", "ah", "oh", "so", "well", "like", "okay", "ok")

    /** True when the transcript, past its opening fillers (or with them), starts with [phrase]. */
    private fun speakerOpensWith(spoken: List<String>, phrase: List<String>): Boolean =
        startsWith(spoken, phrase) || startsWith(spoken.dropWhile { it in openingFillers }, phrase)

    private fun startsWith(words: List<String>, phrase: List<String>): Boolean =
        phrase.isNotEmpty() && words.size >= phrase.size && words.subList(0, phrase.size) == phrase

    private fun normalise(s: String): String = s.lowercase(Locale.ROOT).replace('’', '\'').replace('‘', '\'')

    /** Contractions written out, so "can't" and "cannot" (Formal tone's rewrite) are the same words. */
    private val contractions = listOf(
        Regex("""\bcan'?t\b|\bcannot\b""") to "can not",
        Regex("""\bwon'?t\b""") to "will not",
        Regex("""\bshan'?t\b""") to "shall not",
        Regex("""\b(\w+)n't\b""") to "$1 not",
        Regex("""\bi'?m\b""") to "i am",
        Regex("""\b(\w+)'re\b""") to "$1 are",
        Regex("""\b(\w+)'ve\b""") to "$1 have",
        Regex("""\b(\w+)'ll\b""") to "$1 will",
        Regex("""\b(\w+)'d\b""") to "$1 would",
    )

    /**
     * The abbreviations and clipped words the shorten prompt asks for, and ones the model was seen to use. Not those
     * that are also words ("sat", "sun", "min"): written out, a faithful answer would look less like the transcript.
     */
    private val shortenings = mapOf(
        "omg" to "oh my god", "btw" to "by the way", "tbh" to "to be honest", "idk" to "i do not know",
        "imo" to "in my opinion", "fyi" to "for your information", "ngl" to "not going to lie", "tbf" to "to be fair",
        "eve" to "evening", "tmrw" to "tomorrow", "prob" to "probably", "mins" to "minutes", "tues" to "tuesday",
        "weds" to "wednesday", "thurs" to "thursday",
    )
    private val shortening = Regex("""\b(?i:${shortenings.keys.joinToString("|")})\b""")

    /** [text] with each shortening written out, for comparing a shortened answer with the transcript. */
    fun expandShortenings(text: String): String = shortening.replace(text) { shortenings.getValue(it.value.lowercase(Locale.ROOT)) }

    internal fun words(s: String): List<String> {
        var text = normalise(s)
        for ((pattern, replacement) in contractions) text = pattern.replace(text, replacement)
        return word.findAll(cjk.replace(text.replace("'", ""), " $1 ")).map { it.value }.toList()
    }

    /** Removes code fences, surrounding quotes and Windows line endings. */
    fun strip(output: String): String {
        var text = output.trim()
        codeFence.find(text)?.let { text = it.groupValues[1].trim() }
        if (text.length >= 2) {
            val first = text.first()
            val last = text.last()
            if ((first == '"' && last == '"') || (first == '“' && last == '”') || (first == '\'' && last == '\'')) {
                text = text.substring(1, text.length - 1).trim()
            }
        }

        return text.replace("\r\n", "\n")
    }
}
