package com.thomaswcode.dictationapp.core

import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.ListFormatter
import com.thomaswcode.dictationapp.core.cleanup.OutputValidator
import com.thomaswcode.dictationapp.core.cleanup.PostProcessRequest
import com.thomaswcode.dictationapp.core.cleanup.SpokenCommandNormaliser
import com.thomaswcode.dictationapp.core.cleanup.Tone
import com.thomaswcode.dictationapp.core.cleanup.WritingRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuantityCleanupTest {
    private val packing = "Packing list: New line. Bullet point 2. Cables. New line. Bullet point 1. Charger. New line. Bullet point 3. Adapters."
    private val expected = "Packing list:\n- 2 cables\n- 1 charger\n- 3 adapters"

    @Test
    fun pauseAroundCorrectionKeepsRevisedCountAndLaterNegation() {
        val cases = listOf(
            "Send 45 boxes— no, 54 boxes— to a depot on Friday. Do not send any on Thursday.",
            "Send forty-five boxes. No. Fifty-four boxes to a depot on Friday. Do not send any on Thursday.",
            "Send 45 boxes – sorry, 54 boxes – to a depot on Friday. Do not send any on Thursday.",
        )
        val answer = "Send 54 boxes to a depot on Friday. Do not send any on Thursday."
        for (raw in cases) {
            assertTrue(raw, OutputValidator.validate(raw, answer).isValid)
            assertFalse(raw, OutputValidator.validate(raw, raw).isValid)
            assertFalse(raw, OutputValidator.validate(raw, answer.replace("54 boxes", "45 boxes, no, 54 boxes")).isValid)
            assertFalse(raw, OutputValidator.validate(raw, answer.replace("54", "45")).isValid)
            assertFalse(raw, OutputValidator.validate(raw, answer.replace("54", "55")).isValid)
            assertFalse(raw, OutputValidator.validate(raw, answer.replace("Do not send", "Send")).isValid)
        }
    }

    @Test
    fun correctionsDoNotSwallowASignOrDecimal() {
        val raw = "Set the reading to 4.5 mg. No. -5.4 mg."
        assertTrue(OutputValidator.validate(raw, "Set the reading to -5.4 mg.").isValid)
        assertFalse(OutputValidator.validate(raw, "Set the reading to 5.4 mg.").isValid)
        assertFalse(OutputValidator.validate(raw, "Set the reading to -54 mg.").isValid)
    }

    @Test
    fun fastListsRequireSimpleCountedItems() {
        val request = PostProcessRequest(CleanupLevel.Medium, Tone.Neutral, emptyList(), "editor", null, null, fast = true)
        assertTrue(WritingRules.canFinishLocally(packing, request))
        assertFalse(WritingRules.canFinishLocally(packing, request.copy(fast = false)))
        assertFalse(WritingRules.canFinishLocally(packing, request.copy(tone = Tone.Formal)))
        assertFalse(WritingRules.canFinishLocally(packing + " Actually, make that four.", request))
        assertFalse(WritingRules.canFinishLocally("Bullet point two or three chargers. Bullet point 4 cables.", request))
    }

    @Test
    fun bulletCountsSurviveLocalAndRemoteCleanup() {
        val request = PostProcessRequest(CleanupLevel.Light, Tone.Neutral, emptyList(), "editor", null, null)
        assertEquals(expected, WritingRules.format(packing, request))
        assertEquals("- 1 charger\n- 2 cables", SpokenCommandNormaliser.normalise("Bullet point 1. Charger. Bullet point 2. Cables."))
        assertTrue(OutputValidator.validate(packing, expected).isValid)
        val model = OutputValidator.validate(packing, "Packing list:\n- 2. Cables.\n- 1. Charger.\n- 3. Adapters.")
        assertTrue(model.isValid)
        assertEquals(expected, model.text)
        assertFalse(OutputValidator.validate(packing, expected.replace("2 cables", "2 adapters")).isValid)
        assertFalse(OutputValidator.validate(packing, expected.replace("1 charger", "charger")).isValid)
        assertFalse(OutputValidator.validate(packing, expected.replace("3 adapters", "4 adapters")).isValid)
    }

    @Test
    fun bulletRepairLeavesOtherNumbersAlone() {
        for (text in listOf("- 2.5 metres\n- 1.5 metres", "1. First step\n2. Second step", "We bought 2. Cables were cheaper.")) {
            assertEquals(text, ListFormatter.format(text))
        }
    }

    @Test
    fun inlineNumberedListsKeepDecimalQuantities() {
        val raw = "1. Buy 2.5 metres. 2. Cut 1.5 metres."
        val formatted = "1. Buy 2.5 metres.\n2. Cut 1.5 metres."
        assertEquals(formatted, ListFormatter.format(raw))
        assertTrue(OutputValidator.validate(raw, formatted).isValid)
        assertFalse(OutputValidator.validate(raw, formatted.replace("2.5", "25")).isValid)
    }
}
