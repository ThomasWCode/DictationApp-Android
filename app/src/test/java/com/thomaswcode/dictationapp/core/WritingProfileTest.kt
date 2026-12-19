package com.thomaswcode.dictationapp.core

import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.Tone
import com.thomaswcode.dictationapp.core.dictionary.DictionaryTerm
import com.thomaswcode.dictationapp.core.insertion.ForegroundContext
import com.thomaswcode.dictationapp.core.insertion.InsertMethod
import com.thomaswcode.dictationapp.core.insertion.InsertionTextFormatter
import com.thomaswcode.dictationapp.core.rules.AppRule
import com.thomaswcode.dictationapp.core.rules.AppRulesResolver
import com.thomaswcode.dictationapp.core.settings.AppSettings
import com.thomaswcode.dictationapp.core.settings.Corrections
import com.thomaswcode.dictationapp.core.settings.WritingProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WritingProfileTest {
    private val web = ForegroundContext.Unknown.copy(packageName = "app.browser", url = "https://web.whatsapp.com/")

    private fun resolve(context: ForegroundContext, rules: List<AppRule> = emptyList(), tone: Tone = Tone.Casual) =
        AppRulesResolver.resolve(context, rules, tone, CleanupLevel.Medium, InsertMethod.Direct)

    @Test
    fun whatsappDefaultsOnlyApplyToCasualAndRespectLabelBoundaries() {
        assertTrue(resolve(web).acronyms)
        assertTrue(resolve(ForegroundContext.Unknown.copy(packageName = "com.whatsapp.w4b")).acronyms)
        assertFalse(resolve(web.copy(url = "https://otherwhatsapp.com/")).acronyms)
        assertFalse(resolve(web, tone = Tone.Formal).acronyms)
        assertTrue(resolve(web).fast)
        assertFalse(resolve(web).clipWords)
        assertFalse(resolve(web).omitPeriod)
        assertFalse(resolve(web).concise)
    }

    @Test
    fun websiteTakesPrecedenceAndInheritsUnsetFlags() {
        val app = AppRule(packageGlob = "app.browser", clipWords = true, omitPeriod = true, fast = false, replacements = "one => 1")
        val site = AppRule(urlHost = "whatsapp.com", acronyms = false, omitPeriod = false, concise = true, replacements = "one => I")
        val rule = resolve(web, listOf(app, site))
        assertFalse(rule.acronyms)
        assertFalse(rule.omitPeriod)
        assertFalse(rule.fast)
        assertTrue(rule.concise)
        assertTrue(rule.clipWords)
        assertEquals("one => 1\none => I", rule.replacements)
    }

    @Test
    fun transferOnlyContainsVocabularyAndRules() {
        val settings = AppSettings(
            dictionary = listOf(DictionaryTerm("Widget", starred = true, useCount = 7)),
            appRules = listOf(AppRule(packageGlob = "app.*", label = "Example", fast = false, insertMethod = InsertMethod.Paste)),
            replacements = "widgets => Widgets",
            apiKeyProtected = "fake-protected-value", anthropicApiKeyProtected = "second-protected-value",
            openAiApiKeyProtected = "third-protected-value",
        )
        val text = WritingProfile.encode(settings)
        for (field in listOf("protected", "useCount", "addedAt", "llmBaseUrl", "speechModel")) {
            assertFalse(text.contains(field, ignoreCase = true))
        }
        assertEquals(settings, WritingProfile.decode(text).merge(settings))
        val copy = WritingProfile.decode(text).merge(AppSettings())
        assertEquals(settings.appRules, copy.appRules)
        assertTrue(copy.dictionary.single().starred)
        assertEquals(0, copy.dictionary.single().useCount)
        assertFalse(copy.hasApiKey)
        assertFalse(copy.hasAnthropicKey)
        assertFalse(copy.hasOpenAiKey)
    }

    @Test
    fun windowsWebsiteRulesMergeButProcessTargetsAreSkipped() {
        val profile = WritingProfile.decode(
            """{"version":1,"terms":[{"term":"widget","starred":true}],"replacements":"one => I",
               "rules":[{"processGlob":"example.exe"},{"urlHost":"example.com","tone":"Casual","pasteMode":"Auto","fast":false}]}""",
        )
        val merged = profile.merge(AppSettings(
            dictionary = listOf(DictionaryTerm("Widget", useCount = 2)),
            appRules = listOf(AppRule(urlHost = "EXAMPLE.COM")),
            replacements = "two => 2\nOne => 1",
        ))
        assertEquals(1, profile.skipped)
        assertEquals(AppRule(urlHost = "example.com", tone = Tone.Casual, fast = false), merged.appRules.single())
        assertEquals("two => 2\none => I", merged.replacements)
        assertEquals(2, merged.dictionary.single().useCount)
        assertTrue(merged.dictionary.single().starred)
    }

    @Test
    fun malformedProfilesAndBlankTargetsAreRejected() {
        assertFalse(Corrections.valid("word =>   "))
        assertThrows(IllegalArgumentException::class.java) { WritingProfile.decode("{}") }
        assertThrows(IllegalArgumentException::class.java) {
            WritingProfile.decode("""{"version":2,"terms":[],"replacements":"","rules":[]}""")
        }
    }

    @Test
    fun joinsListsAndPreservesAcronymsAndIdentifiers() {
        for (item in listOf("1. First\n2. Second", "- First", "• First", "2) Second")) {
            assertEquals("\n$item", InsertionTextFormatter.apply(item, ":"))
            assertEquals(item, InsertionTextFormatter.apply(item, "\n"))
        }
        for (word in listOf("btw,", "idk", "foo_bar", "iOS", "example.com", "version1", "https://example.com")) {
            assertEquals(" $word", InsertionTextFormatter.apply(word, "."))
        }
        assertEquals(" Hello", InsertionTextFormatter.apply("hello", "."))
    }
}
