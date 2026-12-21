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

    fun apply(text: String): String = word.replace(text) { match ->
        val original = match.value
        val spelling = spellings[original.lowercase()] ?: return@replace original
        when {
            original.all(Char::isUpperCase) -> spelling.uppercase()
            original.drop(1).any(Char::isUpperCase) -> original
            else -> original.first() + spelling.drop(1)
        }
    }
}
