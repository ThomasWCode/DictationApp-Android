package com.thomaswcode.dictationapp.core.history

import com.thomaswcode.dictationapp.core.cleanup.CleanupLevel
import com.thomaswcode.dictationapp.core.cleanup.Tone
import kotlinx.serialization.Serializable
import kotlin.math.roundToLong

/** [Transcribed]: an automatic retry finished too long after the dictation to take over the clipboard; the text is in History. */
enum class RecordStatus { Pending, Inserted, CopiedOnly, Failed, Transcribed }

@Serializable
enum class RetentionPolicy(val label: String, val millis: Long?) {
    Hours24("24 hours", 24L * 60 * 60 * 1000),
    Days14("14 days", 14L * 24 * 60 * 60 * 1000),
    Forever("Forever", null),
}

/** One dictation. Mirrors the Windows record; [packageName] is the Android counterpart of the process name. */
data class DictationRecord(
    var id: Long = 0,
    var createdAt: Long = 0,
    var updatedAt: Long = 0,
    var rawTranscript: String = "",
    /** LLM output, or empty when cleanup did not run or was skipped. */
    var cleanedText: String = "",
    /** What actually went into the field (cleaned text, or raw when cleanup was skipped or undone). */
    var insertedText: String = "",
    var tone: Tone = Tone.Neutral,
    var level: CleanupLevel = CleanupLevel.Light,
    var packageName: String? = null,
    var appLabel: String? = null,
    var windowTitle: String? = null,
    var url: String? = null,
    var durationMs: Int = 0,
    var audioPath: String? = null,
    var costEstimate: Double? = null,
    var status: RecordStatus = RecordStatus.Pending,
    var llmModel: String? = null,
    var failureReason: String? = null,
    var aiEditUndone: Boolean = false,
    /** A retry of a concise dictation keeps its shortening instruction. */
    var shortened: Boolean = false,
    var writingOptions: String? = null,
) {
    val hasAudio: Boolean get() = !audioPath.isNullOrEmpty()

    val canUndoAiEdit: Boolean get() = !aiEditUndone && cleanedText.isNotEmpty() && cleanedText != rawTranscript

    val displayText: String get() = insertedText.ifEmpty { rawTranscript }

    /**
     * What History's Copy puts on the clipboard: [displayText] without the joining space it was inserted with after
     * existing text, since it may be pasted into an empty field (Insert drops it too, and spaces the new field afresh).
     */
    val copyText: String get() = displayText.trimStart()

    val appName: String get() = appLabel?.takeIf { it.isNotBlank() } ?: packageName.orEmpty()
}

data class HistoryStats(val count: Int, val totalCost: Double, val totalAudioBytes: Long, val withAudio: Int)

interface HistoryRepository {
    suspend fun initialise()

    suspend fun insert(record: DictationRecord): Long

    suspend fun update(record: DictationRecord)

    /** Reconcile delayed billing without changing edits made since delivery. */
    suspend fun updateCost(id: Long, cost: Double)

    suspend fun get(id: Long): DictationRecord?

    /** Newest first. A null or blank query lists everything; otherwise prefix full-text search. */
    suspend fun search(query: String?, limit: Int = 200): List<DictationRecord>

    suspend fun latest(): DictationRecord?

    suspend fun delete(id: Long)

    /** Deletes records created before [olderThan]; returns the audio paths they referenced. */
    suspend fun deleteOlderThan(olderThan: Long): List<String>

    /** Clears the audio path on records created before [olderThan]; returns the paths cleared. */
    suspend fun clearAudioOlderThan(olderThan: Long): List<String>

    suspend fun stats(): HistoryStats

    /** Deletes every record; returns the audio paths they referenced. */
    suspend fun deleteAll(): List<String>

    /** Every audio path still referenced (for the orphaned-file sweep). */
    suspend fun referencedAudioPaths(): Set<String>
}

/**
 * Best-effort USD estimate shown in History. Streaming is billed per audio hour; cleanup per token at Anthropic's
 * list prices (prompts under 100K tokens). Unknown models estimate as zero.
 */
object CostEstimator {
    private val sttPerHour = mapOf("assemblyai-stt-3-7-realtime-agent" to 0.45, "universal-3-5-pro" to 0.45, "universal-streaming" to 0.15)

    // (input, output) USD per 1M tokens.
    private val llmPerMillion = mapOf(
        "claude-haiku-5-5" to (0.10 to 0.50),
        "claude-sonnet-5-5" to (2.0 to 10.0),
        "claude-opus-5-5" to (4.0 to 20.0),
        "claude-haiku-4-5" to (1.0 to 5.0),
    )

    fun sttCost(speechModel: String, audioSeconds: Double): Double {
        val rate = sttPerHour[speechModel.substringBefore(':').lowercase()] ?: 0.45
        return round6(rate * audioSeconds / 3600.0)
    }

    /** Cache reads are billed at a tenth of the input price, cache writes at 1.25 times. */
    fun llmCost(model: String?, promptTokens: Int?, completionTokens: Int?, cacheReadTokens: Int? = null, cacheWriteTokens: Int? = null): Double {
        val price = llmPerMillion[model?.lowercase() ?: return 0.0] ?: return 0.0
        val input = (promptTokens ?: 0) + 0.1 * (cacheReadTokens ?: 0) + 1.25 * (cacheWriteTokens ?: 0)
        return round6((input * price.first + (completionTokens ?: 0) * price.second) / 1_000_000.0)
    }

    private fun round6(v: Double): Double = (v * 1_000_000).roundToLong() / 1_000_000.0
}
