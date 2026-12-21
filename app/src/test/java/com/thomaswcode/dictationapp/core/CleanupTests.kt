package com.thomaswcode.dictationapp.core

import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.ListFormatter
import com.thomaswcode.dictationapp.core.cleanup.OutputValidator
import com.thomaswcode.dictationapp.core.cleanup.PassthroughPostProcessor
import com.thomaswcode.dictationapp.core.cleanup.PostProcessRequest
import com.thomaswcode.dictationapp.core.cleanup.PostProcessorRouter
import com.thomaswcode.dictationapp.core.cleanup.PromptBuilder
import com.thomaswcode.dictationapp.core.cleanup.PromptContext
import com.thomaswcode.dictationapp.core.cleanup.SpokenCommandNormaliser
import com.thomaswcode.dictationapp.core.cleanup.Tone
import com.thomaswcode.dictationapp.core.cleanup.WritingRules
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ported from the Windows CleanupTests; same inputs, same expected outputs. */
class SpokenCommandNormaliserTest {
    @Test
    fun appliesSpokenCommands() {
        val cases = listOf(
            "send it by friday period thanks" to "Send it by friday. Thanks",
            "first item new line second item" to "First item\nSecond item",
            "intro new paragraph body" to "Intro\n\nBody",
            "shopping bullet point milk bullet point eggs" to "Shopping\n- Milk\n- Eggs",
            "really question mark" to "Really?",
            "wait comma no" to "Wait, no",
            "one exclamation mark two" to "One! Two",
        )
        for ((input, expected) in cases) assertEquals(input, expected, SpokenCommandNormaliser.normalise(input))
    }

    @Test
    fun scratchThatAfterANewLineRetractsOnlyTheLineBreak() {
        // The line break is the last thing said, so it is what "scratch that" takes back; the sentence before it stays.
        assertEquals("Thanks", SpokenCommandNormaliser.normalise("Thanks new line scratch that"))
        assertEquals("Dear Sam see you", SpokenCommandNormaliser.normalise("Dear Sam new paragraph scratch that see you"))

        // The full stop said before "new paragraph" went with the line break, but the sentence itself stays.
        assertEquals("Dear Sam See you.", SpokenCommandNormaliser.normalise("Dear Sam. New paragraph. Scratch that. See you."))
    }

    @Test
    fun scratchThatAfterAFullStopDropsTheSentenceItFollows() {
        // The transcriber often ends the retracted sentence with a full stop; that sentence is the one retracted.
        assertEquals("Send it to Alice.", SpokenCommandNormaliser.normalise("Send it to Bob. Scratch that. Send it to Alice."))
        assertEquals("First point. Third point.", SpokenCommandNormaliser.normalise("First point. Second point. Scratch that. Third point."))
        assertEquals("Hello there. Send it to Alice.", SpokenCommandNormaliser.normalise("Hello there. Send it to Bob, scratch that, send it to Alice."))
    }

    @Test
    fun scratchThatDropsPrecedingClause() {
        assertEquals("Meet on monday. Actually tuesday", SpokenCommandNormaliser.normalise("meet on monday. we said wednesday scratch that actually tuesday"))
        assertEquals("Tuesday", SpokenCommandNormaliser.normalise("monday scratch that tuesday"))
    }

    @Test
    fun commandsAreCaseInsensitiveAndWholeWords() {
        assertEquals("A periodic table", SpokenCommandNormaliser.normalise("a periodic table"))
        assertEquals("Done.", SpokenCommandNormaliser.normalise("done PERIOD"))
    }

    @Test
    fun emptyInputGivesEmptyOutput() = assertEquals("", SpokenCommandNormaliser.normalise("   "))

    @Test
    fun capitalisesSentenceStarts() = assertEquals("Hello. How are you?", SpokenCommandNormaliser.normalise("hello. how are you?"))
}

class ListFormatterTest {
    @Test
    fun numericMarkersBecomeANumberedList() {
        val input = "Three things to do. 1. Buy milk. 2. Call mum. 3. Write the report."
        assertEquals("Three things to do.\n1. Buy milk.\n2. Call mum.\n3. Write the report.", ListFormatter.format(input))
    }

    @Test
    fun spokenNumberWordsBecomeANumberedListAndJoinersAreDropped() {
        val input = "shopping list number one buy milk and number two call mum, then number three write the report"
        assertEquals("shopping list\n1. buy milk\n2. call mum\n3. write the report", ListFormatter.format(input))
    }

    @Test
    fun proseWithNumbersIsLeftAlone() {
        for (input in listOf("version 1.2 is out and 3.4 follows", "my number one priority is sleep", "I have 2. They have 3.", "point one five percent")) {
            assertEquals(input, ListFormatter.format(input))
        }
    }

    @Test
    fun requiresARunStartingAtOne() = assertEquals("see 2. and 3. below", ListFormatter.format("see 2. and 3. below"))

    @Test
    fun worksThroughTheNormaliserWithCapitalisation() =
        assertEquals("To do.\n1. Buy milk\n2. Call mum", SpokenCommandNormaliser.normalise("to do period number one buy milk number two call mum"))

    @Test
    fun parenthesisAndColonMarkersAreAccepted() {
        assertEquals("Steps\n1. open\n2. close", ListFormatter.format("Steps 1) open 2) close"))
        assertEquals("1. first\n2. second", ListFormatter.format("1: first 2: second"))
    }

    @Test
    fun promptMentionsListFormatting() {
        val prompt = PromptBuilder.buildSystemPrompt(PromptContext(CleanupLevel.Light, Tone.Neutral, emptyList(), "app", null, null))
        assertTrue(prompt.contains("numbered list"))
        assertTrue(prompt.contains("one item per line"))
    }
}

class PromptBuilderTest {
    private fun ctx(level: CleanupLevel = CleanupLevel.Light, tone: Tone = Tone.Neutral, vararg terms: String) =
        PromptContext(level, tone, terms.toList(), "Gmail", "https://mail.google.com/mail/u/0/", "This is an email.")

    @Test
    fun promptAsksToRejoinSentencesSplitAtPauses() {
        assertTrue(PromptBuilder.buildSystemPrompt(ctx()).contains("cut where the speaker paused"))
        // None keeps the transcript's punctuation even when a tone sends it to the LLM.
        assertFalse(PromptBuilder.buildSystemPrompt(ctx(CleanupLevel.None, Tone.Formal)).contains("cut where the speaker paused"))
    }

    @Test
    fun promptExplainsPauseMarkersWhenTheTranscriptHasThem() {
        val marked = PromptBuilder.buildSystemPrompt(ctx().copy(pauseMarkers = true))
        assertTrue(marked.contains("\"[pause]\" marks where the speaker stopped"))
        assertTrue(marked.contains("Never output [pause]"))
        assertFalse(PromptBuilder.buildSystemPrompt(ctx()).contains("\"[pause]\" marks"))
        assertFalse(PromptBuilder.buildSystemPrompt(ctx(CleanupLevel.None, Tone.Formal).copy(pauseMarkers = true)).contains("\"[pause]\" marks"))
    }

    @Test
    fun sessionsWaitForARealPauseBeforeEndingATurn() {
        // AssemblyAI's 100 ms default split sentences at every pause to think.
        val query = com.thomaswcode.dictationapp.core.session.DictationOrchestrator
            .sessionOptions(com.thomaswcode.dictationapp.core.settings.AppSettings(speechModel = "universal-3-5-pro")).buildQueryString()
        assertTrue(query, query.contains("min_turn_silence=1000"))
        assertTrue(query, query.contains("max_turn_silence=3600"))
    }

    @Test
    fun promptContainsLevelToneKeytermsAndContext() {
        val prompt = PromptBuilder.buildSystemPrompt(ctx(CleanupLevel.Medium, Tone.Formal, "LSHTM", "isoniazid"))
        listOf(
            PromptBuilder.levelInstruction(CleanupLevel.Medium),
            PromptBuilder.toneInstruction(Tone.Formal),
            "LSHTM, isoniazid",
            "Gmail",
            "mail.google.com",
            "This is an email.",
            "Never add information",
            "Example:",
        ).forEach { assertTrue(it, prompt.contains(it)) }
    }

    @Test
    fun noKeytermsSaysNone() = assertTrue(PromptBuilder.buildSystemPrompt(ctx()).contains("(none)"))

    @Test
    fun shortenKeepsEveryDetailAndClipsWordsOnlyInCasual() {
        val neutral = PromptBuilder.buildSystemPrompt(ctx(CleanupLevel.Medium, Tone.Neutral).copy(concise = true))
        listOf("Keep EVERY detail", "\"oh my god\" -> \"omg\"", "always in lowercase", "Do not clip ordinary words", "never drop a detail")
            .forEach { assertTrue(it, neutral.contains(it)) }
        assertFalse(neutral.contains("Cleanup level:"))
        assertFalse(neutral.contains("±20%"))
        assertFalse(neutral.contains("\"evening\" -> \"eve\""))
        val casual = PromptBuilder.buildSystemPrompt(ctx(CleanupLevel.Medium, Tone.Casual).copy(concise = true))
        assertTrue(casual.contains("\"evening\" -> \"eve\""))
        assertTrue(casual.contains("Saturday eve?"))
        assertTrue(casual.contains("\"you\", not \"u\""))
    }

    @Test
    fun shortenedAbbreviationsAreAlwaysLowercase() = assertEquals(
        "btw, the train is late. tbh I'm glad. omg! Bob and Tbilisi stay.",
        PromptBuilder.lowercaseAbbreviations("Btw, the train is late. TBH I'm glad. OMG! Bob and Tbilisi stay."),
    )

    @Test
    fun lowercasingLeavesUrlsIdentifiersAndDictionaryTermsAlone() = assertEquals(
        "See https://example.com/FYI and FYI.txt, user@OMG.org, my-IDK-id. FYI stays; btw goes.",
        PromptBuilder.lowercaseAbbreviations("See https://example.com/FYI and FYI.txt, user@OMG.org, my-IDK-id. FYI stays; BTW goes.", listOf("FYI")),
    )

    /**
     * The golden copy of the prompt, word for word, shared with the Windows app's test: a change to the wording shows up
     * here and must be made in both apps. To update it after a deliberate change, copy build/golden/system-prompt.txt
     * over the resource.
     */
    @Test
    fun promptMatchesTheGoldenCopy() {
        val actual = PromptBuilder.buildSystemPrompt(
            PromptContext(CleanupLevel.Medium, Tone.Formal, listOf("Kubernetes", "isoniazid"), "Gmail", "https://mail.google.com/", "This is an email.", pauseMarkers = true),
        )
        java.io.File("build/golden").mkdirs()
        java.io.File("build/golden/system-prompt.txt").writeText(actual)
        val golden = javaClass.getResource("/golden/system-prompt.txt")?.readText()
        assertNotNull("golden/system-prompt.txt is missing from the test resources", golden)
        assertEquals(golden!!.replace("\r\n", "\n"), actual)
    }

    @Test
    fun everyLevelHasAnInstructionAndExample() {
        for (level in CleanupLevel.entries) {
            val prompt = PromptBuilder.buildSystemPrompt(ctx(level))
            assertTrue(prompt.contains("Cleanup level: "))
            assertTrue(prompt.contains("Input:"))
            assertTrue(prompt.contains("Output:"))
        }
    }
}

class PostProcessorRouterTest {
    @Test
    fun shorteningAlwaysGoesToTheModel() = kotlinx.coroutines.runBlocking {
        val llm = FakePostProcessor()
        PostProcessorRouter(PassthroughPostProcessor(), llm).process("words", PostProcessRequest(CleanupLevel.None, Tone.Neutral, emptyList(), "app", null, null, concise = true))
        assertEquals(1, llm.requests.size)
    }

    @Test
    fun noneNeutralNeedsNoLlm() {
        assertFalse(PostProcessorRouter.needsLlm(CleanupLevel.None, Tone.Neutral))
        assertTrue(PostProcessorRouter.needsLlm(CleanupLevel.None, Tone.Formal))
        assertTrue(PostProcessorRouter.needsLlm(CleanupLevel.Light, Tone.Neutral))
    }

    @Test
    fun passthroughNormalisesCommandsWithoutNetwork() = runBlocking {
        val result = PassthroughPostProcessor().process("hello period new line bye", PostProcessRequest(CleanupLevel.None, Tone.Neutral, emptyList(), "app", null, null))
        assertEquals("Hello.\nBye", result.text)
        assertFalse(result.applied)
        assertNull(result.model)
    }
}

class BritishSpellingTest {
    private val request = PostProcessRequest(CleanupLevel.None, Tone.Neutral, emptyList(), "Notes", null, null)

    @Test
    fun localProseUsesBritishSpellingWithoutGuessingTheMeaning() {
        assertEquals(
            "Organise the favourite COLOURS by centre. I travelled and synchronised the program.",
            WritingRules.format("organize the favorite COLORS by center. I traveled and synchronized the program.", request),
        )
        assertEquals("Check the meter and the prize size.", WritingRules.format("Check the meter and the prize size.", request))
    }

    @Test
    fun localSpellingRespectsLanguageAndPossibleNames() {
        assertEquals("Es un honor.", WritingRules.format("Es un honor.", request))
        assertEquals("Das Theater.", WritingRules.format("Das Theater.", request))
        assertEquals("The color.", WritingRules.format("The color.", request.copy(isEnglish = false)))
        assertEquals("Colour.", WritingRules.format("Color.", request.copy(isEnglish = true)))
        assertEquals(
            "Ask Gray about Pearl Harbor and the colour.",
            WritingRules.format("Ask Gray about Pearl Harbor and the color.", request),
        )
    }

    @Test
    fun onlyValidationEquatesContextDependentVariants() {
        val raw = "- License\n- Color\n- Program"
        assertTrue(OutputValidator.validate(raw, "- Licence\n- Colour\n- Programme").isValid)
        assertTrue(OutputValidator.validate("- Tires\n- Licenses", "- Tyres\n- Licences").isValid)
        assertEquals("License the program.", WritingRules.format("License the program.", request))
    }

    @Test
    fun remoteSpellingKeepsSpokenCorrectionsAndRespectsExplicitOverrides() {
        val options = request.copy(replacements = "color => hue")
        val raw = "I like this color."
        val reply = "I like this colour."
        val local = WritingRules.format(raw, options)
        assertEquals("I like this hue.", WritingRules.finish(local, reply, options, raw))
        assertEquals(reply, WritingRules.finish(reply, reply, options, reply))
        val specific = options.copy(replacements = "color => hue\ncolour => shade")
        assertEquals("I like this shade.", WritingRules.finish(local, reply, specific, raw))
    }

    @Test
    fun explicitSpellingsAndLiteralsTakePriority() {
        val options = request.copy(keyterms = listOf("Color Studio"), replacements = "nickname => Favorite")
        val literals = "Color Studio, “color”, `color`, color.css, --color, myColor, https://example.com/color"
        assertEquals("Use colour with $literals and Favorite.", WritingRules.format("Use color with $literals and nickname.", options))
    }

    @Test
    fun validationAcceptsEquivalentSpellingsButStillChecksListItems() {
        val raw = "- Color\n- Flavor\n- Behavior\n- Center"
        val reply = "- Colour\n- Flavour\n- Behaviour\n- Centre"
        val result = OutputValidator.validate(raw, reply)
        assertTrue(result.reason, result.isValid)
        assertEquals(reply, result.text)
        assertEquals("missing-item", OutputValidator.validate(raw, reply.replace("Flavour", "Colour")).reason)
    }
}

class OutputValidatorTest {
    private val input = "so um I think we should ship on tuesday what do you think"

    @Test
    fun acceptsCleanOutput() = assertTrue(OutputValidator.validate(input, "I think we should ship on Tuesday. What do you think?").isValid)

    @Test
    fun rejectsBannedPrefixesAndEmpty() {
        for (output in listOf("Here is the cleaned text: I think we should ship.", "Sure! I think we should ship on Tuesday.", "", "   ")) {
            assertFalse(output, OutputValidator.validate(input, output).isValid)
        }
    }

    @Test
    fun rejectsNull() = assertFalse(OutputValidator.validate(input, null).isValid)

    @Test
    fun stripsFencesAndQuotes() {
        assertEquals("Ship on Tuesday.", OutputValidator.strip("```text\nShip on Tuesday.\n```"))
        assertEquals("Ship on Tuesday.", OutputValidator.strip("\"Ship on Tuesday.\""))
        assertEquals("Ship on Tuesday.", OutputValidator.strip("“Ship on Tuesday.”"))
    }

    @Test
    fun rejectsRunawayLengthAndTruncation() {
        assertFalse(OutputValidator.validate(input, List(80) { "word" }.joinToString(" ")).isValid)
        assertFalse(OutputValidator.validate(input, "Ship.").isValid)
    }

    @Test
    fun shortInputsSkipRatioChecks() = assertTrue(OutputValidator.validate("hi there um", "Hi there, there.").isValid)

    @Test
    fun shorteningMayGoFurtherThanACleanupButNotIntoAnAnswer() {
        val rambling = "so um basically what I wanted to say was that you know the meeting is moved to thursday at three " +
            "and I mean it is in the same room as before so yeah that is pretty much it really I think"
        val short = "The meeting is moved to Thursday at 3, same room as before."
        assertFalse(OutputValidator.validate(rambling, short).isValid)
        assertTrue(OutputValidator.validate(rambling, short, concise = true).isValid)
        assertFalse(OutputValidator.validate(rambling, "Sure, I can help you reschedule the meeting.", concise = true).isValid)
    }

    @Test
    fun shortenedAbbreviationsCountAsTheSpeakersWords() {
        val raw = "Oh my god, I don't know about tomorrow evening."
        assertFalse(OutputValidator.validate(raw, "omg, idk about tmrw eve.").isValid)
        assertTrue(OutputValidator.validate(raw, "omg, idk about tmrw eve.", concise = true).isValid)
        assertFalse(OutputValidator.validate(raw, "Sure, I can help you plan tomorrow evening.", concise = true).isValid)
    }

    @Test
    fun aTranscriptThatAlreadyAbbreviatesOrNamesEveStillMatches() {
        val raw = "um so Eve texted omg omg omg back to Eve"
        assertTrue(OutputValidator.validate(raw, "Eve texted omg omg omg back to Eve.", concise = true).isValid)
    }

    @Test
    fun anAnswerToAShortInputIsStillCaughtByItsWords() =
        assertFalse(OutputValidator.validate("hi", "Hello there, how are you doing today?").isValid)

    // The shapes that reached History before 0.3.0, with made-up words: a refusal with a curly apostrophe, a refusal
    // starting "I cannot", and an answer in the model's own words.
    @Test
    fun refusalsAndAnswersToADictatedPromptAreRejected() {
        val prompt = "give me a list of the um the best ways to revise for an exam in two weeks"
        for (output in listOf(
            "I’m sorry, but I can’t help with that here.",
            "I cannot generate specific questions without more context about the topic.",
            "Sorry, I can't help with that.",
            "Unfortunately that is outside what I can do.",
            "Start with past papers, then make flashcards for every formula and review them daily.",
        )) {
            assertFalse(output, OutputValidator.validate(prompt, output).isValid)
        }
        assertTrue(OutputValidator.validate(prompt, "Give me a list of the best ways to revise for an exam in two weeks.").isValid)
    }

    @Test
    fun anOpeningTheSpeakerSaidIsKept() {
        assertTrue(OutputValidator.validate("sorry I'm late the train was delayed again", "Sorry I'm late, the train was delayed again.").isValid)
        assertTrue(OutputValidator.validate("here is the plan for the trip on monday", "Here is the plan for the trip on Monday.").isValid)
        // A banned opening is only the speaker's as a whole word: "measure" does not excuse "Sure".
        assertFalse(OutputValidator.validate("measure the room twice before we buy it", "Sure! Measure the room twice before we buy it.").isValid)
        // Past the fillers they started with.
        assertTrue(OutputValidator.validate("um sorry I'm running late again today", "Sorry, I'm running late again today.").isValid)
    }

    @Test
    fun aBannedWordLaterInTheDictationDoesNotExcuseItAsTheOpening() =
        assertFalse(OutputValidator.validate("make sure the report is ready by Friday", "Sure, here is the cleaned text: make sure the report is ready by Friday.").isValid)

    @Test
    fun chineseAndJapaneseAreComparedCharacterByCharacter() {
        // No spaces between words: punctuation added by the cleanup must not make the whole passage a different word.
        assertTrue(OutputValidator.validate("我明天不能参加会议因为我生病了", "我明天不能参加会议，因为我生病了。").isValid)
        assertTrue(OutputValidator.validate("明日の会議には参加できませんすみません", "明日の会議には参加できません。すみません。").isValid)
        assertFalse(OutputValidator.validate("我明天不能参加会议因为我生病了", "好的，这是一份复习计划和学习建议。").isValid)
    }

    @Test
    fun formalToneWritingOutAContractionIsNotARefusal() {
        assertTrue(OutputValidator.validate("I can't attend the meeting tomorrow", "I cannot attend the meeting tomorrow.").isValid)
        assertTrue(OutputValidator.validate("I'm unable to come on monday", "I am unable to come on Monday.").isValid)
        assertTrue(OutputValidator.validate("we won't ship it on friday", "We will not ship it on Friday.").isValid)
    }

    @Test
    fun wordOverlapComparesWordsNotSpellingOfApostrophes() {
        assertEquals(1.0, OutputValidator.wordOverlap("we don't ship on tuesday", "We don’t ship on Tuesday.")!!, 0.0)
        assertNull(OutputValidator.wordOverlap("anything at all", "Ok then."))
    }
}
