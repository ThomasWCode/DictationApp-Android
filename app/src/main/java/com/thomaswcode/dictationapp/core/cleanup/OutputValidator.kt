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

    fun validate(rawInput: String, modelOutput: String?): ValidationResult {
        if (modelOutput == null) {
            return ValidationResult(false, "", "empty")
        }

        val text = strip(modelOutput)
        if (text.isEmpty()) {
            return ValidationResult(false, text, "empty")
        }

        // Curly apostrophes count as straight ones ("I’m sorry" got through once), and an opening the speaker said
        // themselves ("Sorry I'm late") is theirs, not the model's.
        val lower = normalise(text)
        val spoken = " " + words(rawInput).joinToString(" ") + " "
        for (prefix in bannedPrefixes) {
            if (lower.startsWith(prefix) && !spoken.contains(" " + words(prefix).joinToString(" ") + " ")) {
                return ValidationResult(false, text, "banned-prefix:$prefix")
            }
        }

        val inputLen = maxOf(1, rawInput.trim().length)
        val ratio = text.length.toDouble() / inputLen
        if (inputLen >= 20 && ratio > MAX_LENGTH_RATIO) {
            return ValidationResult(false, text, "too-long:" + String.format(Locale.ROOT, "%.2f", ratio))
        }

        if (inputLen >= 20 && ratio < MIN_LENGTH_RATIO) {
            return ValidationResult(false, text, "too-short:" + String.format(Locale.ROOT, "%.2f", ratio))
        }

        val overlap = wordOverlap(rawInput, text)
        if (overlap != null && overlap < MIN_WORD_OVERLAP) {
            return ValidationResult(false, text, "not-the-transcript:" + String.format(Locale.ROOT, "%.2f", overlap))
        }

        return ValidationResult(true, text, null)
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

    private fun normalise(s: String): String = s.lowercase(Locale.ROOT).replace('’', '\'').replace('‘', '\'')

    private fun words(s: String): List<String> = word.findAll(normalise(s).replace("'", "")).map { it.value }.toList()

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
