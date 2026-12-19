package com.thomaswcode.dictationapp.core.cleanup

/** Compare concrete details after removing commands, numbering and explicit corrections. */
internal object DetailGuard {
    private val marker = Regex("""(?m)^[ \t]*(?:[-*•]|[0-9]{1,2}[.)])[ \t]+""")
    private val correction = Regex("""(?i)\b[\p{L}\d]+[, ]+(?:no,? i mean|i mean|sorry|correction|no,|(?<=, )no|no(?= \d)|(?:actually[, ]+)?make that)[, ]+(?=[\p{L}\d])""")
    private val revisedQuantity = Regex("""(?i)\b\d+(?:[.,]\d+)?(?: +([\p{L}]+))?[.!?, ]+(?:actually[, ]+)?make that +(\d+(?:[.,]\d+)?)(?: +\1)?(?=[.,!? ]|$)""")
    private val dateWord = Regex("""(?i)\b(?:monday|tuesday|wednesday|thursday|friday|saturday|sunday|today|tomorrow|yesterday|tonight|noon|midnight)\b""")
    private val negative = Regex("""\b(?:no|not|never|nothing|neither|nobody|none|without|nowhere|nor)\b""")
    private val small = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split(' ')
    private val tens = "twenty thirty forty fifty sixty seventy eighty ninety".split(' ')
    private val numberWords = Regex("""\b(?:(${tens.joinToString("|")})(?:[ -](${small.subList(1, 10).joinToString("|")}))?|${small.joinToString("|")})\b""")
    private val units = "mg milligram milligrams|g gram grams|kg kilogram kilograms kilo kilos|lb lbs pound pounds|km kilometre kilometres kilometer kilometers|m metre metres meter meters|cm centimetre centimetres centimeter centimeters|mm millimetre millimetres millimeter millimeters|mi mile miles|ml millilitre millilitres milliliter milliliters|l litre litres liter liters|s sec secs second seconds|min mins minute minutes|h hr hrs hour hours|day days|week weeks|month months|year years|% percent|am|pm|°c celsius|°f fahrenheit|mb|gb|tb|mph|kph|usd dollars dollar|euros euro"
        .split('|').flatMap { g -> g.split(' ').map { it to g.substringBefore(' ') } }.toMap()
    private val quantity = Regex("""([$£€]?[+\-−]?\d+(?:[.,:/]\d+)*)(?:\s*(${units.keys.joinToString("|")})(?![\p{L}]))?""")

    fun hasNumber(text: String): Boolean = text.any { it.isDigit() } || numberWords.containsMatchIn(text.lowercase())

    fun canonical(text: String): String {
        // "45 boxes. Actually, make that 54 [boxes]." Keep the unit even if only the number was repeated.
        val revised = revisedQuantity.replace(text) { (it.groupValues[2] + " " + it.groupValues[1]).trimEnd() }
        val corrected = correction.replace(revised, "")
        return if (isList(corrected)) marker.replace(corrected, "") else corrected
    }

    private fun isList(text: String): Boolean {
        val first = marker.find(text) ?: return false
        val prefix = first.value.trim()
        return prefix in listOf("-", "*", "•") ||
            (prefix in listOf("1.", "1)") && first.next()?.value?.trim() in listOf("2.", "2)"))
    }

    fun check(source: String, answer: String): String? {
        val before = canonical(source)
        val after = canonical(answer)
        if (quantities(before) != quantities(after)) return "changed-quantity"
        if (dates(before) != dates(after)) return "changed-date"
        if (negatives(before) != negatives(after)) return "changed-negation"

        if (isList(source)) {
            val items = marker.findAll(source).toList()
            val output = marker.findAll(answer).toList()
            if (output.size != items.size) return "missing-item"
            fun item(text: String, match: MatchResult): List<String> {
                val start = match.range.last + 1
                val end = text.indexOf('\n', start)
                return OutputValidator.words(canonical(text.substring(start, if (end < 0) text.length else end)))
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

    private fun quantities(text: String): List<String> {
        val converted = numberWords.replace(text.lowercase()) { m ->
            val n = if (m.groups[1] != null) {
                10 * (tens.indexOf(m.groupValues[1]) + 2) + maxOf(0, small.indexOf(m.groupValues[2]))
            } else {
                small.indexOf(m.value)
            }
            n.toString()
        }
        return quantity.findAll(converted).map { it.groupValues[1].replace('−', '-') + units[it.groupValues[2]].orEmpty() }.toList()
    }
}
