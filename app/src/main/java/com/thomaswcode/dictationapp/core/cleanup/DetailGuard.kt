package com.thomaswcode.dictationapp.core.cleanup

/** Compare concrete details after removing commands, numbering and explicit corrections. */
internal object DetailGuard {
    private val marker = Regex("""(?m)^[ \t]*(?:[-*•]|[0-9]{1,2}[.)])[ \t]+""")
    private val correction = Regex("""(?i)\b[\p{L}\d]+[, ]+(?:no,? i mean|i mean|sorry|correction|no,|(?<=, )no|no(?= \d)|(?:actually[, ]+)?make that)[, ]+(?=[\p{L}\d])""")
    // Allow a pause or dash around the correction, but never consume a minus sign on the revised value.
    private val revisedQuantity = Regex(
        """(?<![\p{L}\d])[$£€]?[+\-−]?\d+(?:[.,:/]\d+)*(?: *([\p{L}]+|%|°[cf]))?""" +
            """[.!?,:;—– ]+(?:actually[, ]+)?(?:make that|no(?:,? i mean)?|sorry|i mean|correction)[.!?,:;—– ]+""" +
            """([$£€]?[+\-−]?\d+(?:[.,:/]\d+)*)(?= *([\p{L}]+|%|°[cf])|[.!?,:;—– ]|$)""",
    )
    private const val DATE_PATTERN = """\b(?:monday|tuesday|wednesday|thursday|friday|saturday|sunday|today|tomorrow|yesterday|tonight|noon|midnight)\b"""
    private val dateWord = Regex(DATE_PATTERN, RegexOption.IGNORE_CASE)
    private val revisedPhrase = Regex(
        """\b(?:the|an?) +([\p{L}]+) +((?:[\p{L}]+ +){1,3}""" + DATE_PATTERN +
            """)[.?!,]+ +(?:sorry[, ]+)?(?:i mean|make that|correction)[, ]+(?:the|an?) +([\p{L}]+) +\2\b""",
    )
    private val negative = Regex("""\b(?:no|not|never|nothing|neither|nobody|none|without|nowhere|nor)\b""")
    private val small = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split(' ')
    private val tens = "twenty thirty forty fifty sixty seventy eighty ninety".split(' ')
    private val numberWords = Regex("""\b(?:(${tens.joinToString("|")})(?:[ -](${small.subList(1, 10).joinToString("|")}))?|${small.joinToString("|")})\b""")
    private val groupedDigits = Regex("""(?<![\d.,])[1-9]\d{0,2}(?:,\d{3})+(?!\d|,\d)""")
    private val sign = Regex("""\b(negative|minus|plus) +(?=\d)""")
    private val article = Regex("""\ba (?=(?:hundred|thousand|million|billion)\b)""")
    private val scales = listOf(
        scale("hundred", 100, 2), scale("thousand", 1_000, 3),
        scale("million", 1_000_000, 6), scale("billion", 1_000_000_000, 9),
    )
    private val units = "mg milligram milligrams|g gram grams|kg kilogram kilograms kilo kilos|lb lbs pound pounds|km kilometre kilometres kilometer kilometers|m metre metres meter meters|cm centimetre centimetres centimeter centimeters|mm millimetre millimetres millimeter millimeters|mi mile miles|ml millilitre millilitres milliliter milliliters|l litre litres liter liters|s sec secs second seconds|min mins minute minutes|h hr hrs hour hours|day days|week weeks|month months|year years|% percent|am|pm|°c celsius|°f fahrenheit|mb|gb|tb|mph|kph|usd dollars dollar|euros euro"
        .split('|').flatMap { g -> g.split(' ').map { it to g.substringBefore(' ') } }.toMap()
    private val quantity = Regex("""([$£€]?[+\-−]?\d+(?:[.,:/]\d+)*)(?:\s*(${units.keys.joinToString("|")})(?![\p{L}]))?""")

    fun hasNumber(text: String): Boolean = text.any { it.isDigit() } || numberWords.containsMatchIn(text.lowercase())

    fun canonical(text: String, revisedTerms: MutableSet<String>? = null): String {
        // Resolve the whole quantity before the single-word correction can leave its old number behind.
        val revised = revisedQuantity.replace(normaliseNumbers(text)) {
            if (it.groups[3] != null) it.groupValues[2] else (it.groupValues[2] + " " + it.groupValues[1]).trimEnd()
        }
        // Only retract a repeated dated phrase when the correction repeats the same noun and date.
        val phrases = revisedPhrase.replace(revised) {
            revisedTerms?.add(it.groupValues[1])
            revisedTerms?.add(it.groupValues[3])
            it.groupValues[3] + " " + it.groupValues[2]
        }
        val corrected = correction.replace(phrases, "")
        return if (isList(corrected)) marker.replace(corrected, "") else corrected
    }

    private fun isList(text: String): Boolean {
        val first = marker.find(text) ?: return false
        val prefix = first.value.trim()
        return prefix in listOf("-", "*", "•") ||
            (prefix in listOf("1.", "1)") && first.next()?.value?.trim() in listOf("2.", "2)"))
    }

    fun check(source: String, answer: String): String? {
        // Only the speaker can retract a quantity. A model reply must already contain the final value.
        if (revisedQuantity.containsMatchIn(normaliseNumbers(answer))) return "unresolved-correction"

        val revisedTerms = mutableSetOf<String>()
        val before = canonical(source, revisedTerms)
        val after = canonical(answer)
        if (quantities(before) != quantities(after)) return "changed-quantity"
        if (dates(before) != dates(after)) return "changed-date"
        if (revisedTerms.isNotEmpty()) {
            // The retracted word may still be correct for another date. Keep both words in date order.
            fun relevant(word: String) = word in revisedTerms || dateWord.matches(word)
            if (OutputValidator.words(before).filter(::relevant) != OutputValidator.words(after).filter(::relevant)) {
                return "changed-correction"
            }
        }
        if (negatives(before) != negatives(after)) return "changed-negation"

        if (isList(source)) {
            val items = marker.findAll(source).toList()
            val output = marker.findAll(answer).toList()
            if (output.size != items.size) return "missing-item"
            fun item(text: String, match: MatchResult): List<String> {
                val start = match.range.last + 1
                val end = text.indexOf('\n', start)
                // A matching count cannot prove that the item itself survived.
                return OutputValidator.words(canonical(text.substring(start, if (end < 0) text.length else end)))
                    .filter { word -> word.any { it.isLetter() } }
            }

            val input = items.map { item(source, it) }
            val counts = input.flatMap { it.distinct() }.groupingBy { it }.eachCount()
            for ((i, words) in input.withIndex()) {
                // A shared verb such as "buy" cannot prove the right item survived at this position.
                val expected = words.filter { counts[it] == 1 }.ifEmpty { words }
                if (expected.isNotEmpty() && item(answer, output[i]).none { it in expected }) return "missing-item"
            }
        }
        return null
    }

    private fun dates(text: String) = dateWord.findAll(text.lowercase()).map { it.value }.toList()

    private fun negatives(text: String) =
        negative.findAll(OutputValidator.words(text).joinToString(" ")).map { it.value }.toList()

    private fun scale(name: String, factor: Long, digits: Int) =
        Regex("""(?<![\p{L}\d.,])([1-9][0-9]{0,2})[ -]$name(?:[ -](?:and )?([1-9][0-9]{0,${digits - 1}})(?!\d|[.,]\d|[ -]$name\b))?\b""") to factor

    private fun normaliseNumbers(text: String): String {
        val grouped = groupedDigits.replace(text.lowercase()) { it.value.replace(",", "") }
        var converted = numberWords.replace(article.replace(grouped, "one ")) { m ->
            val n = if (m.groups[1] != null) {
                10 * (tens.indexOf(m.groupValues[1]) + 2) + maxOf(0, small.indexOf(m.groupValues[2]))
            } else {
                small.indexOf(m.value)
            }
            n.toString()
        }
        // Fold smaller scales first. Only a scale word can join groups, so "one two" stays two numbers.
        for ((pattern, factor) in scales) {
            converted = pattern.replace(converted) { m ->
                val leading = m.groupValues[1].toLong()
                val trailing = m.groupValues[2].toLongOrNull() ?: 0L
                (leading * factor + trailing).toString()
            }
        }

        return sign.replace(converted) { if (it.groupValues[1] == "plus") "+" else "-" }
    }

    private fun quantities(text: String): List<String> =
        quantity.findAll(text).map { it.groupValues[1].replace('−', '-') + units[it.groupValues[2]].orEmpty() }.toList()
}
