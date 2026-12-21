package com.thomaswcode.dictationapp.core.cleanup

import com.thomaswcode.dictationapp.core.dictionary.TechnicalVocabulary

object WritingRules {
    private val acronyms = mapOf(
        "by the way" to "btw", "oh my god" to "omg", "to be honest" to "tbh", "i don't know" to "idk",
        "i do not know" to "idk", "in my opinion" to "imo", "for your information" to "fyi",
        "not going to lie" to "ngl", "to be fair" to "tbf", "laughing out loud" to "lol",
    )

    fun isAcronym(word: String): Boolean = word.lowercase() in acronyms.values

    // A cleaner can mistake the chosen opening for filler. Use the local result after spoken retractions.
    internal fun finish(local: String, answer: String, request: PostProcessRequest, raw: String? = null): String {
        val text = apply(answer, request, local = local, raw = raw)
        val opening = local.substringBefore(", ", "")
        if (!request.acronyms || opening !in listOf("btw", "fyi", "imo", "tbh", "omg", "ngl", "tbf") ||
            '\n' in text || opening in OutputValidator.words(text)
        ) return text
        val rest = local.substringAfter(", ")
        val body = if (rest.firstOrNull()?.isLowerCase() == true && text.startsWith(rest.substringBefore(' '), ignoreCase = true)) {
            rest[0] + text.drop(1)
        } else text
        return "$opening, $body"
    }

    // A model can ignore the instruction to write phrases out. Keep abbreviations the speaker actually used.
    internal fun introducesDisabledShortening(raw: String, answer: String, request: PostProcessRequest): Boolean {
        if (!request.concise || !request.ruleShortening) return false
        fun disabled(word: String): Boolean = when (word) {
            "eve", "tmrw", "prob" -> !request.clipWords || request.tone != Tone.Casual
            else -> !request.acronyms && isAcronym(word)
        }

        val spoken = OutputValidator.words(raw).filter(::disabled).toMutableList()
        return OutputValidator.words(answer).any { disabled(it) && !spoken.remove(it) }
    }

    private val simple = Regex("""(?i)^(?:yes|no|thanks|thank you|thanks very much|thank you very much|no problem|ok(?:ay)?|sure|sounds good|see you(?: later| tomorrow)?|on my way|got it|that works|all good|good morning|good night|i[’']m here|by the way|i (?:do not|don[’']t) know|oh my god|to be honest)$""")
    private val complex = Regex(
        """(?i)\b(?:u+m+|u+h+|erm+|er|ah|actually|sorry|wait|instead|rather|i mean|you know|correction|make that|""" +
            """bullet|first|second|third|because|although|unless|however)\b|(?:\S\s+no\b|\bno,)|""" +
            """\b([\p{L}]+)\s+\1\b|[.!?]\s+\S|[;:\r\n…]|\.{2}|[-—]\s""",
    )
    private val specificDateOrCount = Regex("""(?i)\b(?:mon(?:day)?|tue(?:sday)?|wed(?:nesday)?|thu(?:rsday)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?|jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?|hundred|thousand|million|billion)\b""")
    private val keepPeriod = Regex("""(?i)(?:\.{2,}|\b(?:[a-z]\.){2,}|\b(?:mr|mrs|dr|ms|prof|etc|vs|inc|jr|sr)\.)$""")
    private val literalSpan = Regex("""(?i)```[\s\S]*?```|`[^`\n]+`|"[^"\n]+"|“[^”\n]+”|(?<![\p{L}\p{N}])[‘'][^'’\n]+[’'](?![\p{L}\p{N}])|(?<!\S)\S*[/@#=\x5c]\S+|(?:https?://|www\.|[@#])\S+|\b[\p{L}_][\p{L}\p{N}_]*\([^()\n]*\)""")
    private val protectedSpan = Regex("""(?i)(?<![\p{L}\p{N}])(?:[\p{L}\p{N}]+[.:_/@=+\x5c\-])+[\p{L}\p{N}_]+(?:\S*?[\p{L}\p{N}/])?(?=\s|[,.!?;:)]|$)""")

    internal fun hasCustomHint(request: PostProcessRequest): Boolean =
        request.appHint?.trim() !in listOf(null, "", "This is a chat message.", "This is an email.", "This is a document.", "This is a code editor.", "This is a terminal.")

    // A short heading and a count plus a single item per bullet need no remote rewrite.
    private val countedBullets = Regex("""(?:[\p{L} -]{1,48}:\n)?- [0-9]{1,6} [\p{L}-]+(?:\n- [0-9]{1,6} [\p{L}-]+){1,11}""")

    // The transcriber has already punctuated a short reply. Let the model handle rewrites and joined turns.
    internal fun canFinishLocally(text: String, request: PostProcessRequest): Boolean {
        if (!request.fast || request.tone == Tone.Formal || request.level == CleanupLevel.High ||
            request.appHint?.trim() !in listOf(null, "", "This is a chat message.") ||
            (request.pauseMarkedTranscript != null && request.pauseMarkedTranscript != text)
        ) return false

        val reply = text.trim()
        if (reply.length <= 512 && reply.contains("bullet point", ignoreCase = true)) {
            return countedBullets.matches(format(reply, request))
        }

        return reply.length in 2..120 && (reply.last() in ".!?" || simple.matches(reply)) && reply.any { it.isLetter() } &&
            reply.split(' ').count { it.isNotEmpty() } <= 16 && !complex.containsMatchIn(reply) &&
            !specificDateOrCount.containsMatchIn(reply) && !DetailGuard.hasNumber(reply) && !SpokenCommandNormaliser.hasCommand(reply)
    }

    fun format(text: String, request: PostProcessRequest): String = apply(text, request, normalise = true)

    // Never interpret the model's punctuation a second time. Both paths use the same literal, single-pass replacements.
    internal fun apply(text: String, request: PostProcessRequest, normalise: Boolean = false, local: String? = null, raw: String? = null): String {
        val pairs = mutableMapOf<String, String>()
        if (request.acronyms || (request.concise && !request.ruleShortening)) {
            for ((phrase, acronym) in acronyms) {
                pairs[phrase] = acronym
                pairs[acronym] = acronym
            }
        }

        if (request.clipWords && request.tone == Tone.Casual) {
            pairs["evening"] = "eve"
            pairs["tomorrow"] = "tmrw"
            pairs["probably"] = "prob"
        }

        val corrections = mutableMapOf<String, String>()
        for (line in request.replacements.lineSequence()) {
            val parts = line.split("=>", limit = 2).map { it.trim() }
            if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
                corrections[key(parts[0])] = parts[1]
            }
        }

        // The model can respell a correction source. Only add aliases for phrases actually dictated.
        // An explicit correction for the British spelling always wins.
        if (raw != null && corrections.isNotEmpty() && request.isEnglish != false) {
            val prose = literalSpan.replace(raw, " ")
            for (match in phrasePattern(corrections.keys).findAll(prose)) {
                val source = key(match.value)
                val replacement = corrections[source] ?: continue
                corrections.putIfAbsent(BritishSpelling.forComparison(source), replacement)
            }
        }

        // Mask code, links, quotes and dictionary terms before commands, capitalisation or phrase substitution.
        var marker = "\uE001"
        while (text.contains(marker) || request.replacements.contains(marker) || request.keyterms.any { marker in it }) marker += "\uE001"
        val spans = mutableListOf<String>()
        fun restore(value: String): String = if (marker !in value) value else Regex(marker + "_([0-9]+)_" + marker).replace(value) {
            spans[it.groupValues[1].toInt()]
        }

        fun protect(value: String): String {
            spans.add(restore(value))
            return marker + "_" + spans.lastIndex + "_" + marker
        }

        val terms = request.keyterms.filter { it.isNotBlank() }.associateBy { it.lowercase() }
        var s = literalSpan.replace(text) { protect(TechnicalVocabulary.restoreInline(it.value, local, terms)) }
        if (corrections.isNotEmpty()) {
            s = phrasePattern(corrections.keys).replace(s) { protect(corrections[key(it.value)] ?: it.value) }
        }
        s = TechnicalVocabulary.protect(s, terms) { protect(corrections[key(it)] ?: it) }
        s = protectedSpan.replace(s) { protect(terms[it.value.lowercase()] ?: it.value) }
        if (terms.isNotEmpty()) s = phrasePattern(terms.keys).replace(s) { protect(terms[it.value.lowercase()] ?: it.value) }
        if (normalise) s = BritishSpelling.apply(SpokenCommandNormaliser.normalise(s), request.isEnglish)
        if (pairs.isNotEmpty()) s = phrasePattern(pairs.keys).replace(s) { pairs[key(it.value)] ?: it.value }
        if (request.omitPeriod && s.length > 1 && s.endsWith('.') && !keepPeriod.containsMatchIn(s)) s = s.dropLast(1)
        return restore(s)
    }

    private fun key(text: String): String = text.replace('’', '\'').replace('‘', '\'').lowercase()

    private fun phrasePattern(keys: Collection<String>): Regex {
        val phrases = keys.sortedByDescending { it.length }.joinToString("|") { phrase ->
            key(phrase).split('\'').joinToString("['’‘]") { Regex.escape(it) }
        }
        return Regex("""(?<![\p{L}\p{N}_/.@:#=\-])(?:$phrases)(?![\p{L}\p{N}_/@=\-]|[.:][\p{L}\p{N}_])""", RegexOption.IGNORE_CASE)
    }
}
