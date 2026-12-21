package com.thomaswcode.dictationapp.core

import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.OutputValidator
import com.thomaswcode.dictationapp.core.cleanup.PassthroughPostProcessor
import com.thomaswcode.dictationapp.core.cleanup.PostProcessRequest
import com.thomaswcode.dictationapp.core.cleanup.PostProcessResult
import com.thomaswcode.dictationapp.core.cleanup.PostProcessorRouter
import com.thomaswcode.dictationapp.core.cleanup.PromptBuilder
import com.thomaswcode.dictationapp.core.cleanup.PromptContext
import com.thomaswcode.dictationapp.core.cleanup.SpokenCommandNormaliser
import com.thomaswcode.dictationapp.core.cleanup.TextPostProcessor
import com.thomaswcode.dictationapp.core.cleanup.Tone
import com.thomaswcode.dictationapp.core.cleanup.WritingRules
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WritingRulesTest {
    private val chat = PostProcessRequest(
        CleanupLevel.Light, Tone.Casual, listOf("FYI"), "chat", null, "This is a chat message.",
        fast = true, acronyms = true, omitPeriod = true, clipWords = true,
        replacements = "test word => old\nTest word => $1\nword => changed\nold => new",
    )

    @Test
    fun ruleShorteningOnlyAppliesEnabledOptions() {
        val raw = "By the way, probably tomorrow evening."
        val rule = chat.copy(concise = true, ruleShortening = true, acronyms = false, clipWords = false)
        assertEquals("By the way, probably tomorrow evening", WritingRules.format(raw, rule))
        assertEquals("btw, probably tomorrow evening", WritingRules.format(raw, rule.copy(acronyms = true)))
        assertEquals("By the way, prob tmrw eve", WritingRules.format(raw, rule.copy(clipWords = true)))
        assertEquals("btw, prob tmrw eve", WritingRules.format(raw, rule.copy(acronyms = true, clipWords = true)))
        assertTrue(WritingRules.introducesDisabledShortening(raw, "BTW, probably tomorrow evening.", rule))
        assertTrue(WritingRules.introducesDisabledShortening(raw, "By the way, prob tmrw eve.", rule))
        assertFalse(WritingRules.introducesDisabledShortening("FYI, see you.", "FYI, see you.", rule))
        assertFalse(WritingRules.introducesDisabledShortening(raw, "btw, prob tmrw eve.", rule.copy(ruleShortening = false)))
    }

    @Test
    fun ruleShorteningKeepsWordsWholeInThePromptAndExample() {
        val ctx = PromptContext(CleanupLevel.Light, Tone.Casual, emptyList(), "chat", null, null, concise = true)
        val manual = PromptBuilder.buildSystemPrompt(ctx)
        assertEquals(manual, PromptBuilder.buildSystemPrompt(ctx.copy(ruleShortening = false)))
        assertTrue("Output: omg, could you bring the speakers on Saturday eve?" in manual)
        val automatic = PromptBuilder.buildSystemPrompt(ctx.copy(ruleShortening = true))
        assertTrue("Keep EVERY detail" in automatic)
        assertTrue("Output: Oh my god, could you bring the speakers on Saturday evening?" in automatic)
        assertFalse("omg" in automatic)
        assertFalse("tmrw" in automatic)
    }

    @Test
    fun recognisesListsAndLiteralMentions() {
        val cases = listOf(
            "Bullet point tea. Bullet point milk." to "- Tea\n- Milk",
            "This bullet point needs a full stop." to "This bullet point needs a full stop.",
            "Add a comma after the last word." to "Add a comma after the last word.",
            "First, buy milk. Second, post the letter." to "1. Buy milk.\n2. Post the letter.",
            "I won first prize and second place." to "I won first prize and second place.",
            "First prize is a book. Second prize is a pen." to "First prize is a book. Second prize is a pen.",
            "One, buy milk. Two, get bread." to "1. Buy milk.\n2. Get bread.",
            "I want one pen and two pencils." to "I want one pen and two pencils.",
            "Heading new line bullet point tea bullet point milk" to "Heading\n- Tea\n- Milk",
        )
        for ((raw, expected) in cases) assertEquals(raw, expected, SpokenCommandNormaliser.normalise(raw))
    }

    @Test
    fun appliesRulesOnceAndRespectsProtectedText() {
        val cases = listOf(
            "By the way, I don’t know. To be honest, oh my god." to "btw, idk. tbh, omg",
            "OMG! Probably tomorrow evening." to "omg! prob tmrw eve",
            "Are we going tomorrow?" to "Are we going tmrw?",
            "Well..." to "Well...",
            "Use `I don't know` or \"by the way\" here." to "Use `I don't know` or \"by the way\" here",
            "Meet FYI at https://example.org/OMG with my-IDK-id and user@OMG.example today." to "Meet FYI at https://example.org/OMG with my-IDK-id and user@OMG.example today",
            "Test word and wordsmith." to "$1 and wordsmith",
        )
        for ((raw, expected) in cases) assertEquals(raw, expected, WritingRules.format(raw, chat))
        assertEquals("Tomorrow", WritingRules.format("Tomorrow.", chat.copy(tone = Tone.Neutral)))
        assertEquals("Tomorrow", WritingRules.format("Tomorrow.", chat.copy(clipWords = false)))
    }

    @Test
    fun checksDetailsAfterAccountingForListMarkersAndContractions() {
        val bad = listOf(
            "Send one hundred boxes." to "Send 1 box.",
            "Send one and two boxes." to "Send 3 boxes.",
            "Send one two boxes." to "Send 12 boxes.",
            "Send one hundred and two hundred boxes." to "Send 102 boxes.",
            "Send 100 and 20 boxes." to "Send 120 boxes.",
            "Ship 0,125 kg." to "Ship 125 kg.",
            "Ship 1,25 kg." to "Ship 125 kg.",
            "Pay £12,345.67 today." to "Pay £1234567 today.",
            "Use negative one hundred milligrams." to "Use 100 mg.",
            "Use 1000 mg." to "Use 1,000 g.",
            "Send 45 boxes, no, 54 boxes." to "Send 45 boxes.",
            "Send 45 boxes, no, 54 boxes." to "Send 55 boxes.",
            "Ship 45 kg, sorry, 54 kg." to "Ship 54 g.",
            "Send 45 boxes, no, 54 boxes." to "Send 45 and 54 boxes.",
            "Please do not send the order for 45 boxes." to "Please send the order for 54 boxes.",
            "Do not ship the small box." to "Do ship the small box.",
            "We will send the boxes." to "We won't send the boxes.",
            "Use 45 mg of powder." to "Use 45 g of powder.",
            "Meet on Monday." to "Meet on Tuesday.",
            "Monday, no, Tuesday." to "Monday.",
            "45. Keep the rest." to "54. Keep the rest.",
            "First, buy milk. Second, buy eggs. Third, buy bread." to "1. Buy milk.\n2. Buy bread.",
            "Please pay 15.20 today." to "Please pay 15.02 today.",
            "Send 15, sorry 45 boxes." to "Send 15 boxes.",
            "First, buy milk. Second, post the letter." to "1. Buy milk.",
            "Bullet point tea. Bullet point milk. Bullet point sugar." to "- Tea\n- Sugar",
        )
        for ((raw, answer) in bad) assertFalse(raw, OutputValidator.validate(raw, answer).isValid)
        val good = listOf(
            "Send one hundred boxes." to "Send 100 boxes.",
            "Send 1000 boxes." to "Send 1,000 boxes.",
            "Ship one hundred and twenty-three kilograms." to "Ship 123 kg.",
            "Pack one thousand and five boxes." to "Pack 1,005 boxes.",
            "Send two billion three hundred million forty thousand and six boxes." to "Send 2,300,040,006 boxes.",
            "Pay £12,345.67 today." to "Pay £12345.67 today.",
            "Use negative one hundred milligrams." to "Use -100 mg.",
            "Send 45 boxes, no, 54 boxes." to "Send 54 boxes.",
            "Send forty five boxes, sorry, fifty four boxes." to "Send 54 boxes.",
            "Send 45 kg, I mean 54 kg." to "Send 54 kg.",
            "Use 45mg, no, 54g." to "Use 54 g.",
            "Send 45 kilograms, make that 54." to "Send 54 kg.",
            "Use one hundred kilograms, no, two hundred kilograms." to "Use 200 kg.",
            "Send one and two boxes." to "Send 1 and 2 boxes.",
            "Send one two boxes." to "Send 1 2 boxes.",
            "Send one hundred and two hundred boxes." to "Send 100 and 200 boxes.",
            "Do not ship the small box." to "Don't ship the small box.",
            "Use forty five kilograms of flour." to "Use 45 kg of flour.",
            "Monday, no, Tuesday." to "Tuesday.",
            "Please send 15, sorry 45 boxes." to "Please send 45 boxes.",
            "First, buy milk. Second, post the letter." to "1. Buy milk.\n2. Post the letter.",
            "Bullet point tea. Bullet point milk." to "1. Tea\n2. Milk",
            "Send 4 boxes. Scratch that. Send 7 boxes." to "Send 7 boxes.",
        )
        for ((raw, answer) in good) assertTrue(raw, OutputValidator.validate(raw, answer).isValid)
    }

    @Test
    fun datedCorrectionOnlyRetractsTheRepeatedPhrase() {
        val rest = " We still need the smaller room on Wednesday, though, so please don't cancel that booking." +
            " There are going to be 18 people on Tuesday and only 6 on Wednesday." +
            " If the larger room is unavailable on Tuesday, I'd rather move the meeting online than change the date."
        val raw = "For the meeting, can we use the smaller room on Tuesday? Sorry, I mean the larger room on Tuesday." + rest
        val corrected = "For the meeting, can we use the larger room on Tuesday?" + rest

        assertTrue(OutputValidator.validate(raw, corrected).isValid)
        assertTrue(OutputValidator.validate(raw, raw).isValid)
        assertTrue(OutputValidator.validate(raw, raw.replace("don't", "do not")).isValid)
        assertFalse(OutputValidator.validate(raw, raw.replace("larger room on Tuesday.", "smaller room on Tuesday.")).isValid)
        assertFalse(OutputValidator.validate(raw, "For the meeting, can we use the smaller room on Tuesday?" + rest).isValid)
        assertFalse(OutputValidator.validate(raw, corrected.replace("smaller room", "larger room")).isValid)
        assertFalse(OutputValidator.validate(raw, corrected.replace("18 people on Tuesday", "18 people")).isValid)
        assertFalse(OutputValidator.validate(raw, corrected.replace("6 on Wednesday", "8 on Wednesday")).isValid)
        assertFalse(OutputValidator.validate("Meet on Tuesday. Call on Tuesday.", "Meet on Tuesday. Call.").isValid)
        assertFalse(OutputValidator.validate("Use the smaller room on Tuesday. Sorry, I mean the later train on Tuesday.",
            "Use the later train on Tuesday.").isValid)
    }

    @Test
    fun spokenCorrectionReplacesTheQuantityButAnUnspokenChangeIsRejected() {
        val raw = "By the way, please send the order for 45 boxes. Actually, make that 54 boxes."
        assertFalse(OutputValidator.validate("First, buy milk. Second, buy eggs.", "1. Buy eggs.\n2. Buy milk.").isValid)
        assertEquals("btw, please send the order for 54 boxes", WritingRules.finish(WritingRules.format(raw, chat), "Please send the order for 54 boxes.", chat))
        assertTrue(OutputValidator.validate(raw, "By the way, please send the order for 54 boxes.").isValid)
        assertTrue(OutputValidator.validate(raw, "btw, please send the order for 54 boxes.", abbreviations = true).isValid)
        assertFalse(OutputValidator.validate(raw, "By the way, please send the order for 45 boxes.").isValid)
        assertFalse(OutputValidator.validate("By the way, please send the order for 45 boxes.", "By the way, please send the order for 54 boxes.").isValid)
    }

    @Test
    fun onlyFastFinishedRepliesSkipTheModel() = runBlocking {
        val router = PostProcessorRouter(PassthroughPostProcessor(), object : TextPostProcessor {
            override suspend fun process(rawTranscript: String, request: PostProcessRequest) =
                PostProcessResult(rawTranscript, true, "model", null)
        })
        val reply = router.process("That’s my favorite color.", chat)
        assertTrue(reply.local)
        assertEquals("That’s my favourite colour", reply.text)

        for (raw in listOf("Thanks!", "Yes", "By the way, I don't know.", "See you tomorrow.", "No problem", "Is that all?")) {
            assertTrue(raw, router.process(raw, chat).local)
        }
        for (raw in listOf(
            "I was thinking about", "Um, what do you mean?", "See you at 6, sorry, 7.", "First, check. Second, send.",
            "Yes. Let's go.", "No, I mean tomorrow.", "I I like it.", "Because that’s not the whole story.",
            "Monday, no, Tuesday.", "Red, no, blue.", "Meet on Friday.", "Meet at 7.",
            "Meet at ten.", "Item one, file it.", "Point one, file it.", "Heading colon next.",
            "Test semi colon done.", "Test open bracket done.", "Go to the bank, make that the shop.",
        )) {
            assertTrue(raw, router.process(raw, chat).applied)
        }
        for (request in listOf(
            chat.copy(level = CleanupLevel.None, tone = Tone.Neutral, appHint = "Use a greeting."),
            chat.copy(level = CleanupLevel.None, tone = Tone.Neutral, forceRemote = true),
            chat.copy(fast = false), chat.copy(forceRemote = true), chat.copy(concise = true),
            chat.copy(tone = Tone.Formal), chat.copy(level = CleanupLevel.High),
            chat.copy(pauseMarkedTranscript = "See [pause] you."), chat.copy(appHint = "Use a greeting."),
        )) {
            assertTrue(router.process("See you.", request).applied)
        }
    }
}
