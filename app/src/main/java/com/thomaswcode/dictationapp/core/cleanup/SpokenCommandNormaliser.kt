package com.thomaswcode.dictationapp.core.cleanup

/**
 * Pure regex pass that applies spoken formatting commands. Runs alone when cleanup is None; otherwise the
 * same commands are described to the LLM. Commands are matched as whole words, case-insensitively.
 */
object SpokenCommandNormaliser {
    // Only (?i): Android's ICU regex engine rejects the (?U) flag, and its \w and \b are Unicode-aware already.
    // A private-use character cannot collide with dictated text, unlike a word marker.
    private const val SCRATCH_MARKER = "\uE000"

    // A command used as a noun ("this bullet point", "a full stop") stays in the prose.
    private const val COMMAND = """(?<!\b(?:a|an|the|this|that|each|my|your|his|her|our|their|word|phrase|say|type|called|literal|about|of|first|second|last|next|another) )"""

    private val scratchThat = Regex("""(?i)${COMMAND}\bscratch that\b[.,]?""")
    private val newParagraph = Regex("""(?i)\s*[.,]?\s*${COMMAND}\bnew paragraph\b[.,]?\s*""")
    private val newLine = Regex("""(?i)\s*[.,]?\s*${COMMAND}\b(?:new line|newline)\b[.,]?\s*""")
    private val bulletPoint = Regex("""(?i)\n?[ \t]*[.,:]?[ \t]*${COMMAND}\bbullet point\b[.,:]?[ \t]*(?=\S)""")
    private val punctuation = Regex(
        """(?i)\s*${COMMAND}\b(period|full stop|comma|question mark|exclamation mark|exclamation point|colon|semicolon|semi colon|open paren|open parenthesis|open bracket|close paren|close parenthesis|close bracket)\b[.,]?""",
    )
    private val collapseSpacesBeforePunctuation = Regex("""\s+([.,?!:;)])""")
    private val spaceAfterNewline = Regex("""\n[ \t]+""")
    private val multiSpace = Regex("""[ \t]{2,}""")

    internal fun hasCommand(text: String): Boolean =
        scratchThat.containsMatchIn(text) || newParagraph.containsMatchIn(text) || newLine.containsMatchIn(text) ||
            bulletPoint.containsMatchIn(text) || punctuation.containsMatchIn(text)

    fun normalise(text: String): String {
        if (text.isBlank()) {
            return ""
        }

        var s = text.trim()
        s = scratchThat.replace(s) { SCRATCH_MARKER }
        s = newParagraph.replace(s) { "\n\n" }
        s = newLine.replace(s) { "\n" }
        val bullets = bulletPoint.findAll(s).count()
        if (bullets != 0) {
            s = bulletPoint.replace(s) { "\n- " }.trimStart()
            if (bullets > 1 && s.endsWith('.') && !s.endsWith("..")) s = s.dropLast(1)
        }
        s = punctuation.replace(s) { m -> punctuationFor(m.groupValues[1]) }
        s = ListFormatter.format(resolveScratches(s))
        s = collapseSpacesBeforePunctuation.replace(s) { m -> m.groupValues[1] }
        s = spaceAfterNewline.replace(s) { "\n" }
        s = multiSpace.replace(s) { " " }
        s = capitaliseAfterSentenceEnd(s)
        return s.trim()
    }

    private fun punctuationFor(command: String): String = when (command.lowercase()) {
        "period", "full stop" -> "."
        "comma" -> ","
        "question mark" -> "?"
        "exclamation mark", "exclamation point" -> "!"
        "colon" -> ":"
        "semicolon", "semi colon" -> ";"
        "open paren", "open parenthesis", "open bracket" -> " ("
        "close paren", "close parenthesis", "close bracket" -> ")"
        else -> command
    }

    /**
     * Drops what each "scratch that" retracts: the clause before it, back to the previous sentence boundary or line
     * start. When the transcriber already ended that clause with a full stop ("Send it to Bob. Scratch that."), that
     * sentence is the one retracted, so the search starts before its own terminator; otherwise nothing was dropped.
     */
    private fun resolveScratches(input: String): String {
        var s = input
        while (s.contains(SCRATCH_MARKER)) {
            val idx = s.indexOf(SCRATCH_MARKER)
            var before = s.substring(0, idx).trimEnd(' ', '\t')
            val after = s.substring(idx + SCRATCH_MARKER.length)
            if (before.endsWith('\n')) {
                // Right after "new line" or "new paragraph" the line break is the last thing said: only it is retracted.
                before = before.trimEnd('\n', ' ', '\t')
            } else {
                if (before.isNotEmpty() && before.last() in ".?!") before = before.dropLast(1)
                val cut = maxOf(maxOf(before.lastIndexOf('.'), before.lastIndexOf('?')), maxOf(before.lastIndexOf('!'), before.lastIndexOf('\n')))
                before = if (cut >= 0) before.substring(0, cut + 1) else ""
            }

            s = before.trimEnd() + if (after.isNotEmpty()) " " + after.trimStart() else ""
        }

        return s
    }

    private fun capitaliseAfterSentenceEnd(s: String): String {
        val sb = StringBuilder(s.length)
        var capitalise = true
        for (ch in s) {
            if (capitalise && ch.isLetter()) {
                sb.append(ch.uppercaseChar())
                capitalise = false
            } else {
                sb.append(ch)
                if (ch == '.' || ch == '?' || ch == '!' || ch == '\n') {
                    capitalise = true
                } else if (!ch.isWhitespace() && ch != '-' && ch != '"') {
                    capitalise = false
                }
            }
        }

        return sb.toString()
    }
}
