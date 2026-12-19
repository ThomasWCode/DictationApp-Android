package com.thomaswcode.dictationapp.core.dictionary

/** Context changes the order of saved terms. No text from the context becomes a term. */
internal object TechnicalVocabulary {
    private const val START = """(?<![\p{L}\p{N}_/.@:#=+\x5c-])"""
    private const val END = """(?![\p{L}\p{N}_/@=+\x5c(-]|[.:][\p{L}\p{N}_])"""
    private val fileName = Regex("""^[\p{L}\p{N}_-]+(?:\.[\p{L}\p{N}_-]+)*\.[a-zA-Z][a-zA-Z0-9]*$""")
    private val boundary = Regex("""(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|[-_]+""")
    private val dot = Regex("""(?i)[ \t]+dot[ \t]+""")
    private val separator = Regex("""[^\p{L}\p{N}]+""")
    private val codeContext = Regex("""(?i)\b(?:code|vscode|cursor|studio|terminal|powershell|pwsh|termux|github|gitlab|pnpm|gradle|filename)\b""")
    private val builtIn = Regex(
        START + """(?:(?:p[ .-]*n[ .-]*p[ .-]*m|pmpn)[ \t-]*(build|dev)|(?:whisper|wispr)[ \t-]*flow)""" + END,
        RegexOption.IGNORE_CASE,
    )

    private fun words(text: String) =
        " " + separator.replace(boundary.replace(dot.replace(text, "."), " "), " ").trim() + " "

    fun ranker(context: String?): (String) -> Int {
        if (context.isNullOrBlank()) return { 0 }
        val tokens = words(context)
        val technical = codeContext.containsMatchIn(tokens)
        return { term ->
            when {
                tokens.contains(words(term), ignoreCase = true) -> 2
                technical && fileName.matches(term) -> 1
                else -> 0
            }
        }
    }

    // Preserve the dot count and extension. A spoken alias that fits two saved names stays as dictated.
    private val joins = Regex("""[ \t_-]+""")
    private fun fileKey(text: String) = joins.replace(dot.replace(text, "."), "").lowercase()

    private fun filePattern(file: String): String {
        val parts = file.split('.')
        val patterns = parts.map { part ->
            part.split(boundary).joinToString("""[ \t_-]*""") { Regex.escape(it) }
        }.toMutableList()
        if (parts.last().length in 2..4) {
            patterns[patterns.lastIndex] = parts.last().toList().joinToString("""[ \t]*""")
        }
        return patterns.joinToString("""(?:\.|[ \t]+dot[ \t]+)""")
    }

    // The model sometimes adds backticks around a single reference. Leave the speaker's code untouched.
    fun restoreInline(literal: String, local: String?, exact: Map<String, String>): String {
        if (local == null || literal[0] != '`' || literal[1] == '`' || literal in local) return literal
        val reference = protect(literal.drop(1).dropLast(1), exact) { it }
        return if (reference in local) "`$reference`" else literal
    }

    fun protect(text: String, exact: Map<String, String>, mask: (String) -> String): String {
        var result = text
        if ('.' in text || dot.containsMatchIn(text)) {
            val files = exact.values.filter(fileName::matches).groupBy(::fileKey).filterValues { it.size == 1 }
                .mapValues { it.value.single() }
            if (files.isNotEmpty()) {
                val pattern = files.values.sortedByDescending { it.length }.joinToString("|", transform = ::filePattern)
                result = Regex(START + "(?:" + pattern + ")" + END, RegexOption.IGNORE_CASE).replace(result) { m ->
                    mask(exact[m.value.lowercase()] ?: files[fileKey(m.value)] ?: m.value)
                }
            }
        }

        return builtIn.replace(result) { m ->
            val canonical = if (m.groups[1] != null) "pnpm " + m.groupValues[1].lowercase() else "Wispr Flow"
            mask(exact[m.value.lowercase()] ?: exact[canonical.lowercase()] ?: canonical)
        }
    }

    fun preservesReferences(before: String, after: String, terms: List<String>): Boolean {
        val names = terms.filter { fileName.matches(it) || builtIn.containsMatchIn(it) } + listOf("pnpm build", "pnpm dev") +
            if ("Wispr Flow" in before) listOf("Wispr Flow") else emptyList()
        val pattern = Regex(START + "(?:" + names.joinToString("|") { Regex.escape(it) } + ")" + END)
        fun references(text: String) = pattern.findAll(text).map { it.value }.toList()
        return references(before) == references(after)
    }
}
