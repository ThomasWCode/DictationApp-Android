package com.thomaswcode.dictationapp.core.cleanup

internal object BritishSpelling {
    private val word = Regex("""(?<![\p{L}\p{N}_/.@:#=+\x5c-])[a-zA-Z]+(?![\p{L}\p{N}_/@=+\x5c(-]|\.[\p{L}\p{N}_]|[ \t]*[=:])""")

    // Only known word forms. Leave context-dependent choices such as program and licence to the model.
    private val spellings = buildMap {
        fun add(us: String, uk: String, vararg endings: String) {
            for (ending in endings) put(us + ending, uk + ending)
        }

        add("armor", "armour", "", "ed")
        add("odor", "odour", "", "s")
        add("harbor", "harbour", "", "s", "ed", "ing")
        add("jewelry", "jewellery", "")
        add("plow", "plough", "", "s", "ed", "ing")
        add("catalog", "catalogue", "", "s")
        add("dialog", "dialogue", "", "s")
        add("aluminum", "aluminium", "")
        add("cozy", "cosy", "")
        add("color", "colour", "", "s", "ed", "ing", "ful", "less")
        add("favor", "favour", "", "s", "ed", "ing", "ite", "ites", "able", "ably")
        add("behavior", "behaviour", "", "s", "al")
        add("neighbor", "neighbour", "", "s", "ing", "hood", "hoods")
        add("honor", "honour", "", "s", "ed", "ing", "able")
        add("labor", "labour", "", "s", "ed", "ing")
        add("flavor", "flavour", "", "s", "ed", "ing")
        add("humor", "humour", "", "s", "ed", "ing")
        add("rumor", "rumour", "", "s", "ed")
        add("center", "centre", "", "s")
        add("center", "centr", "ed", "ing")
        add("theater", "theatre", "", "s")
        add("liter", "litre", "", "s")
        add("kilometer", "kilometre", "", "s")
        add("centimeter", "centimetre", "", "s")
        add("millimeter", "millimetre", "", "s")
        add("defense", "defence", "", "s")
        add("offense", "offence", "", "s")
        add("gray", "grey", "", "s")
        add("travel", "travell", "ed", "ing", "er", "ers")
        add("cancel", "cancell", "ed", "ing")
        add("model", "modell", "ed", "ing")
        add("label", "labell", "ed", "ing")
        add("analyz", "analys", "e", "es", "ed", "ing")
        add("organiz", "organis", "er", "ers", "ation", "ations", "ational")
        add("synchronization", "synchronisation", "")
        add("optimization", "optimisation", "")
        add("customization", "customisation", "")
        add("initialization", "initialisation", "")
        for (stem in "apolog author capital categor character critic custom emphas final initial local maxim memor minim normal optim organ priorit real recogn reorgan special standard styl summar synchron util visual".split(' ')) {
            add(stem + "iz", stem + "is", "e", "es", "ed", "ing")
        }
    }

    // These pairs need context. Accept either spelling during validation without changing the text.
    private val equivalents = spellings + mapOf(
        "license" to "licence",
        "licenses" to "licences",
        "practice" to "practise",
        "practices" to "practises",
        "practiced" to "practised",
        "practicing" to "practising",
        "program" to "programme",
        "programs" to "programmes",
        "tire" to "tyre",
        "tires" to "tyres",
        "meter" to "metre",
        "meters" to "metres",
    )

    fun forComparison(text: String): String = word.replace(text) { equivalents[it.value.lowercase()] ?: it.value }

    // When the transcriber omits the language, require evidence of English before changing shared words.
    private val englishContext = Regex("""\b(?:the|this|that|these|those|my|your|our|their|his|her|its|we|you|they|it|is|are|was|were|has|have|been|does|did|can|could|would|should|will|please|and|with|for|from|what|how|why|where|love|like|need|want|favorite|colors|organize|realize|traveling)\b""", RegexOption.IGNORE_CASE)

    fun apply(text: String, isEnglish: Boolean?): String {
        if (!(isEnglish ?: englishContext.containsMatchIn(text))) return text
        return word.replace(text) { match ->
            val original = match.value
            val spelling = spellings[original.lowercase()] ?: return@replace original
            if (original.all(Char::isUpperCase)) return@replace spelling.uppercase()

            // Preserve mixed case and possible names such as Gray and Pearl Harbor.
            if (original.drop(1).any(Char::isUpperCase)) return@replace original
            if (original.first().isUpperCase()) {
                var previous = match.range.first - 1
                while (previous >= 0 && text[previous] in " \t") previous--
                if (original == "Gray" || (previous >= 0 && text[previous] !in ".!?\n")) return@replace original
            }
            original.first() + spelling.drop(1)
        }
    }
}
