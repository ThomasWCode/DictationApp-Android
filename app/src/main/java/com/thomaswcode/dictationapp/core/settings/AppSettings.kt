package com.thomaswcode.dictationapp.core.settings

import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.Tone
import com.thomaswcode.dictationapp.core.dictionary.DictionaryTerm
import com.thomaswcode.dictationapp.core.history.RetentionPolicy
import com.thomaswcode.dictationapp.core.insertion.InsertMethod
import com.thomaswcode.dictationapp.core.rules.AppRule
import kotlinx.serialization.Serializable

@Serializable
enum class BubbleSide { Left, Right }

/**
 * Everything the user can configure, serialised to `files/settings.json`. The same settings as the Windows
 * app, except that the hotkey, Flow bar mode, autostart and updater have no Android counterpart; the bubble
 * settings take their place.
 */
@Serializable
data class AppSettings(
    val schemaVersion: Int = CURRENT_SCHEMA,

    /** AssemblyAI key (transcription), encrypted with an Android Keystore key. Never the plaintext. */
    val apiKeyProtected: String? = null,

    /** Anthropic key (cleanup and tone), encrypted with an Android Keystore key. */
    val anthropicApiKeyProtected: String? = null,

    /** OpenAI key, encrypted independently of the Anthropic key. */
    val openAiApiKeyProtected: String? = null,

    val speechModel: String = SPEECH_MODEL_AGENT_MANUAL,

    /** Preferred input device key (see MicrophoneCapture.deviceKey), or null for the default microphone. */
    val microphoneDevice: String? = null,

    val defaultTone: Tone = Tone.Neutral,
    val defaultCleanupLevel: CleanupLevel = CleanupLevel.Light,

    /** Anthropic endpoint only. OpenAI uses its own API. */
    val llmBaseUrl: String = DEFAULT_LLM_BASE_URL,
    // Older settings can omit fields that matched the defaults at the time.
    val llmModel: String = if (schemaVersion < 4) DEFAULT_FALLBACK_MODEL else DEFAULT_LLM_MODEL,

    /** Tried in order when the primary model is unavailable. */
    val llmFallbackModels: List<String> = if (schemaVersion < 4) emptyList() else listOf(DEFAULT_FALLBACK_MODEL),

    val storeAudio: Boolean = true,
    val historyRetention: RetentionPolicy = RetentionPolicy.Days14,
    val audioRetention: RetentionPolicy = RetentionPolicy.Days14,

    /** Default way of getting text into a field; app rules can override it. */
    val insertMethod: InsertMethod = InsertMethod.Direct,

    val maxDictationMinutes: Int = 20,

    /** Comma-separated language codes for the streaming session, or null for automatic. */
    val languageCodes: String? = null,

    val firstRunCompleted: Boolean = false,

    // Bubble
    /** Bubble diameter as a percentage of 44 dp. */
    val bubbleSizePercent: Int = 100,
    /** Bubble opacity while idle; it is fully opaque while dictating. */
    val bubbleOpacityPercent: Int = 80,
    /** Shrink the idle bubble after five seconds without use. */
    val bubbleShrinkWhenIdle: Boolean = false,
    /** Show the bubble only while the on-screen keyboard is open (Wispr Flow's behaviour). */
    val bubbleOnlyWithKeyboard: Boolean = true,
    val bubbleSide: BubbleSide = BubbleSide.Right,
    /** Gap between the bubble and the top of the keyboard, in dp. */
    val bubbleOffsetDp: Int = 12,
    /** Vertical position (fraction of screen height) used when no keyboard is showing. */
    val bubbleYFraction: Float = 0.62f,
    val hapticFeedback: Boolean = true,
    /** Package names where the bubble never appears. */
    val hiddenInPackages: List<String> = emptyList(),

    val dictionary: List<DictionaryTerm> = emptyList(),
    /** Per-app overrides. Empty by default: every app follows the Style defaults until the user adds one. */
    val appRules: List<AppRule> = emptyList(),
    /** User-approved corrections, one "from => to" per line. App and website rules take precedence. */
    val replacements: String = "",
) {
    val hasApiKey: Boolean get() = !apiKeyProtected.isNullOrEmpty()

    val hasAnthropicKey: Boolean get() = !anthropicApiKeyProtected.isNullOrEmpty()

    val hasOpenAiKey: Boolean get() = !openAiApiKeyProtected.isNullOrEmpty()

    val hasCleanupKey: Boolean
        get() = (listOf(llmModel) + llmFallbackModels).any {
            it.isNotBlank() && (if (isOpenAiModel(it)) hasOpenAiKey else hasAnthropicKey)
        }

    val maxDictationMs: Long get() = maxDictationMinutes.coerceIn(1, 180) * 60_000L

    companion object {
        /**
         * 2: app rules start empty; the rules 0.1.0 seeded are removed on upgrade. 3: cleanup moved from Groq to Anthropic;
         * the Groq endpoint and models are replaced by the defaults (the Groq key is dropped with its field).
         * Version 4 adds the OpenAI key and upgrades the stock Haiku-only chain.
         * Version 5 switches the previous stock speech model to manual turns.
         */
        const val CURRENT_SCHEMA = 5
        const val SPEECH_MODEL_PRO = "universal-3-5-pro"
        const val SPEECH_MODEL_STANDARD = "universal-streaming"
        const val SPEECH_MODEL_AGENT = "assemblyai-stt-3-7-realtime-agent"
        const val SPEECH_MODEL_AGENT_MANUAL = "$SPEECH_MODEL_AGENT:manual"
        const val DEFAULT_LLM_BASE_URL = "https://api.anthropic.com"
        const val DEFAULT_LLM_MODEL = "gpt-6-luna"
        const val DEFAULT_FALLBACK_MODEL = "claude-haiku-5-5"

        fun isOpenAiModel(model: String): Boolean = model.trim().equals(DEFAULT_LLM_MODEL, ignoreCase = true)

        const val BUBBLE_BASE_DP = 44
        const val BUBBLE_MIN_PERCENT = 50
        const val BUBBLE_MAX_PERCENT = 160
        const val OPACITY_MIN_PERCENT = 20
    }
}
