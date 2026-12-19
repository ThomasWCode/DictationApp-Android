package com.thomaswcode.dictationapp.core

import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.PostProcessRequest
import com.thomaswcode.dictationapp.core.cleanup.Tone
import com.thomaswcode.dictationapp.core.cleanup.WritingRules
import com.thomaswcode.dictationapp.core.dictionary.DictionaryTerm
import com.thomaswcode.dictationapp.core.dictionary.KeytermsSelector
import com.thomaswcode.dictationapp.core.dictionary.TechnicalVocabulary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TechnicalVocabularyTest {
    private val request = PostProcessRequest(
        CleanupLevel.None, Tone.Neutral,
        listOf("PanelItem.astro", "preparePanelRows.spec.ts", "tile-map.json", "UIKit", "API"), "editor", null, null,
    )

    @Test
    fun localFormattingRestoresOnlyKnownReferences() {
        for ((raw, expected) in listOf(
            "Open panel-item.astro." to "Open PanelItem.astro.",
            "Now try panel item dot astro." to "Now try PanelItem.astro.",
            "Check prepare-panel-rows.spec.ts and panelitem.ASTRO." to "Check preparePanelRows.spec.ts and PanelItem.astro.",
            "Review prepare panel rows dot spec dot t s." to "Review preparePanelRows.spec.ts.",
            "Open tileMap.json." to "Open tile-map.json.",
            "Use uiKit and API." to "Use UIKit and API.",
            "Run pmpnBuild and pmpnDev in Whisper Flow." to "Run pnpm build and pnpm dev in Wispr Flow.",
            "P N P M build and P N P M dev." to "pnpm build and pnpm dev.",
            "Try WisprFlow." to "Try Wispr Flow.",
            "We have a panel item and a dot on the map." to "We have a panel item and a dot on the map.",
            "Check panel-item.txt and other-file.ts." to "Check panel-item.txt and other-file.ts.",
            "Open panel-item.astro.bak and panel-item.astro2." to "Open panel-item.astro.bak and panel-item.astro2.",
            "Use `panel-item.astro` or \"Whisper Flow\" here." to "Use `panel-item.astro` or \"Whisper Flow\" here.",
            "Use https://example.org/panel-item.astro or src/panel-item.astro." to "Use https://example.org/panel-item.astro or src/panel-item.astro.",
            "Use pmpnDev() and my-pmpnBuild-value." to "Use pmpnDev() and my-pmpnBuild-value.",
            "Open panel-item.astro. Scratch that. Use tile map dot json." to "Use tile-map.json.",
        )) assertEquals(raw, expected, WritingRules.format(raw, request))
    }

    @Test
    fun theUserDecidesAmbiguousSpellingsAndCanOverrideBuiltins() {
        val edited = request.copy(
            keyterms = listOf("PanelItem.astro", "panel-item.astro", "Whisper Flow"),
            replacements = "pmpnDev => custom command",
        )
        assertEquals("Use panel item dot astro and Whisper Flow.", WritingRules.format("Use panel item dot astro and Whisper Flow.", edited))
        assertEquals("Run custom command.", WritingRules.format("Run pmpnDev.", edited))
    }

    @Test
    fun codePathsAndAddressesSurviveExplicitReplacements() {
        val raw = "Keep read(panel-item.astro), C:\\tmp\\panel-item.astro and pmpnDev@example.org."
        val edited = request.copy(replacements = "panel-item.astro => Wrong\npmpnDev => wrong")
        assertEquals(raw, WritingRules.format(raw, edited))
        assertEquals("Open `PanelItem.astro`.", WritingRules.finish("Open PanelItem.astro.", "Open `panel-item.astro`.", request))
        assertTrue(TechnicalVocabulary.preservesReferences("Try the speech app.", "Try Wispr Flow.", request.keyterms))
    }

    @Test
    fun modelCleanupMustKeepTheSameFilesAndCommands() {
        val local = "Open PanelItem.astro and run pnpm build."
        val cleaned = WritingRules.finish(local, "Open panel-item.astro and run pmpnBuild.", request)
        assertEquals(local, cleaned)
        assertTrue(TechnicalVocabulary.preservesReferences(local, cleaned, request.keyterms))
        assertFalse(TechnicalVocabulary.preservesReferences(local, "Open tile-map.json and run pnpm build.", request.keyterms))
        assertFalse(TechnicalVocabulary.preservesReferences(local, "Open PanelItem.astro and run pnpm dev.", request.keyterms))
    }

    @Test
    fun contextRanksOnlySavedTermsWithinTheLimit() {
        val terms = listOf(
            DictionaryTerm("Frequent", useCount = 42), DictionaryTerm("Pinned", starred = true),
            DictionaryTerm("PanelItem.astro"), DictionaryTerm("OtherView.kt", useCount = 7),
        )
        assertEquals(listOf("Pinned", "Frequent"), KeytermsSelector.select(terms, maxTerms = 2))
        assertEquals(listOf("Pinned", "PanelItem.astro", "OtherView.kt"), KeytermsSelector.select(
            terms, maxTerms = 3, context = "Code scratch-window panel item dot astro",
        ))
        assertEquals(listOf("Pinned", "PanelItem.astro", "Frequent"), KeytermsSelector.select(
            terms, maxTerms = 3, context = "chat panel-item.astro",
        ))
    }
}
