package com.thomaswcode.dictationapp.debug

import com.thomaswcode.dictationapp.core.NoLogger
import com.thomaswcode.dictationapp.core.settings.AppSettings
import com.thomaswcode.dictationapp.core.settings.JsonSettingsStore
import com.thomaswcode.dictationapp.core.settings.SecretStore
import com.thomaswcode.dictationapp.core.settings.SettingsApiKeyProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DebugKeyImportTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val secrets = object : SecretStore {
        override fun protect(plaintext: String) = plaintext.reversed()
        override fun unprotect(protectedValue: String) = protectedValue.reversed()
    }

    @Test
    fun openAiOnlyImportLeavesOtherKeysAndRemovesTheTemporaryFile() {
        val settings = File(tmp.root, "settings.json")
        val store = JsonSettingsStore(settings, NoLogger)
        store.update { it.copy(apiKeyProtected = secrets.protect("speech"), anthropicApiKeyProtected = secrets.protect("fallback")) }
        val file = tmp.newFile("keys.json").apply { writeText("""{"openai":" primary ","anthropic":""}""") }
        assertTrue(importDebugKeys(file, store, secrets))
        assertFalse(file.exists())
        assertFalse(settings.readText().contains("primary"))
        val keys = SettingsApiKeyProvider(JsonSettingsStore(settings, NoLogger), secrets)
        assertEquals("speech", keys.assemblyAiKey())
        assertEquals("primary", keys.openAiKey())
        assertEquals("fallback", keys.llmKey())
    }

    @Test
    fun malformedInputLeavesNoTemporaryFileAndNoChangedSettings() {
        val store = JsonSettingsStore(File(tmp.root, "settings.json"), NoLogger)
        val file = tmp.newFile("keys.json").apply { writeText("{") }
        assertTrue(runCatching { importDebugKeys(file, store, secrets) }.isFailure)
        assertFalse(file.exists())
        assertEquals(AppSettings(), store.current)
    }
}
