package com.thomaswcode.dictationapp.core.cleanup

/**
 * Pure. Turns spoken enumerations into a numbered list, one item per line. Recognised markers are
 * "1." / "1)" / "1:" at a word boundary and the phrases "number one", "point one", "item one" (words or
 * digits). A list needs at least two markers in ascending order starting at 1, so "version 1.2" and a lone
 * "number one priority" are left alone. Trailing "and" / "then" / "," before the next item is dropped.
 */
object ListFormatter {
    private val words = mapOf(
        "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
        "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12,
    )

    private val marker = Regex(
        """(?i)(?<![\w.,])(?:(\d{1,2})[.):](?=\s)|\b(?:number|point|item)\s+(one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|\d{1,2})\b(?![.,]?\d))""",
    )

    private val trailingJoiner = Regex("""(?i)[\s,]*\b(?:and then|and|then)\b[\s,]*$|[\s,]+$""")

    private data class Marker(val index: Int, val length: Int, val value: Int)

    private val ordinals = "first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth|eleventh|twelfth".split('|')
    private val natural = Regex("""(?i)\b(${(ordinals + words.keys).joinToString("|")})\b[,:]?(?=\s+\S)""")
    private val introduction = Regex("""(?i)(?:[.:!?]|\b(?:list|steps|things|items|points|tasks|reasons|options))\s*$""")
    private val rank = Regex("""(?i)^\s+(?:place|prize|class|name|time|day|year|person|choice|floor|half|attempt|priority|item|point)\b""")

    // Bare counts need punctuation after the markers. Ordinals also work with a clear lead-in or a third item.
    private fun naturalMarkers(text: String): List<Marker> {
        val markers = mutableListOf<Marker>()
        for (m in natural.findAll(text)) {
            val word = m.groupValues[1].lowercase()
            val ordinal = ordinals.indexOf(word) + 1
            val value = if (ordinal > 0) ordinal else words.getValue(word)
            if (value != markers.size + 1 || (ordinal == 0 && m.value.last() !in ",:")) continue
            if (value == 1 && m.range.first > 0 && !introduction.containsMatchIn(text.substring(0, m.range.first))) continue
            if (ordinal > 0 && m.value.last() !in ",:" && rank.containsMatchIn(text.substring(m.range.last + 1))) continue
            markers.add(Marker(m.range.first, m.value.length, value))
        }
        if (markers.size == 2 && markers.first().index == 0 && text.substring(0, markers[1].index).none { it in ",:.!?" }) return emptyList()
        return markers
    }

    // A transcriber can end a turn between the count and the item ("- 2. Cables.").
    // Join only a count at the start of a bullet. Keep decimals, numbered lists and mixed-case names.
    private val splitBullet = Regex("""(?m)^([ \t]*[-*•][ \t]+[0-9]+)\.[ \t]+([\p{L}][\p{L}\p{N}'’\-]*|\uE001)(?:\.(?=[ \t]*\r?$))?""")

    internal fun joinBulletQuantities(text: String): String = splitBullet.replace(text) { m ->
        val item = m.groupValues[2]
        val capitalised = item.length > 1 && item.first().isUpperCase() && item.drop(1).all { it.isLowerCase() }
        m.groupValues[1] + " " + if (capitalised) item.lowercase() else item
    }

    fun format(text: String): String {
        if (text.isBlank()) {
            return text
        }

        val joined = joinBulletQuantities(text)
        var markers = marker.findAll(joined)
            .map { Marker(it.range.first, it.value.length, valueOf(it)) }
            .filter { it.value > 0 }
            .toList()
        if (markers.size < 2) {
            markers = naturalMarkers(joined)
            if (markers.size < 2) return joined
        }

        // Collect ascending runs 1, 2, 3, ... in text order; a run of at least two markers is a list.
        val runs = mutableListOf<MutableList<Marker>>()
        var current: MutableList<Marker>? = null
        for (m in markers) {
            if (m.value == 1) {
                current = mutableListOf(m)
                runs.add(current)
            } else if (current != null && m.value == current.last().value + 1) {
                current.add(m)
            } else {
                current = null
            }
        }

        val listMarkers = runs.filter { it.size >= 2 }.flatten().sortedBy { it.index }
        if (listMarkers.isEmpty()) {
            return joined
        }

        val sb = StringBuilder(joined.length + listMarkers.size * 4)
        var pos = 0
        for (m in listMarkers) {
            sb.append(trailingJoiner.replace(joined.substring(pos, m.index), ""))
            if (sb.isNotEmpty() && sb[sb.length - 1] != '\n') {
                sb.append('\n')
            }

            sb.append(m.value).append(". ")
            pos = m.index + m.length
            // Skip whitespace and a stray punctuation mark right after the marker ("number one, buy milk").
            while (pos < joined.length && (joined[pos].isWhitespace() || joined[pos] == ',' || joined[pos] == ':')) {
                pos++
            }
        }

        sb.append(joined.substring(pos))
        return sb.toString().trim()
    }

    private fun valueOf(m: MatchResult): Int {
        // Numbered groups: named-group lookup is not supported by Kotlin's regex on every Android version.
        m.groups[1]?.let { return it.value.toInt() }
        val w = m.groups[2]?.value ?: return 0
        return w.toIntOrNull() ?: words[w.lowercase()] ?: 0
    }
}
