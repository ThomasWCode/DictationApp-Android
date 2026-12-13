package com.thomaswcode.dictationapp.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardTab
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.thomaswcode.dictationapp.DictationApp
import com.thomaswcode.dictationapp.core.insertion.ForegroundContext
import com.thomaswcode.dictationapp.core.insertion.ToastKind
import com.thomaswcode.dictationapp.core.session.CallerRequest
import com.thomaswcode.dictationapp.core.session.DictationState
import com.thomaswcode.dictationapp.core.session.DictationStatus
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * Dictation for another app: the same session as the bubble's ([CallerRequest]), started hands-free, shown on this
 * screen's pill (✕, the level bars, →| and ✓, the words as they are heard), with the cleaned-up text handed back to the
 * app that asked as RecognizerIntent.EXTRA_RESULTS, the same result Android's speech screen gives. Only the apps in
 * [CALLERS] may ask: anyone else gets nothing back.
 */
class DictateActivity : ComponentActivity() {
    private val graph by lazy { (application as DictationApp).graph }
    private var request: CallerRequest? = null

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) begin() else finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val caller = callingPackage
        // Recreated after the process was killed: the dictation it showed has gone with it.
        if (caller == null || caller !in CALLERS || savedInstanceState != null) {
            if (caller !in CALLERS) graph.logger.warn("Dictation asked for by ${caller ?: "an app that did not wait for a result"}; refused")
            finish()
            return
        }

        setContent {
            DictationTheme {
                val status by graph.hub.status.collectAsStateWithLifecycle()
                DictatePill(
                    status = status,
                    onDiscard = { graph.orchestrator.cancel() },
                    onShorten = { graph.orchestrator.releaseShortened() },
                    onFinish = { graph.orchestrator.release() },
                )
            }
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun begin() {
        val caller = callingPackage ?: return finish()
        val label = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(caller, 0)).toString() }.getOrDefault(caller)
        val r = CallerRequest(ForegroundContext(-1, caller, label, "", null, isEditable = true, isPassword = false, editableReason = "caller"))
        request = r
        graph.orchestrator.dictateFor(r)
        lifecycleScope.launch {
            val text = r.text.await()
            if (!text.isNullOrBlank()) {
                setResult(RESULT_OK, Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf(text)))
            } else if (graph.hub.current.badge == "Nothing heard") {
                graph.notifier.toast("Nothing heard", "No words were picked up.", ToastKind.Info)
            }
            finish()
        }
    }

    /** Leaving the screen while it records finishes the dictation (the words are kept): Android would silence the microphone. */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && recordingHere()) graph.orchestrator.release()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            if (recordingHere()) graph.orchestrator.cancel()
            request?.abandon()
        }
        super.onDestroy()
    }

    /** This screen's dictation is still recording (a ✕ or ✓ still applies to it). */
    private fun recordingHere(): Boolean {
        val r = request ?: return false
        val s = graph.hub.current
        return !r.text.isCompleted && s.forCaller && (s.state == DictationState.Arming || s.state == DictationState.Recording)
    }

    companion object {
        const val ACTION_DICTATE = "com.thomaswcode.dictationapp.action.DICTATE"

        /** The apps that may ask for a dictation and get its words. */
        val CALLERS = setOf("com.thomaswcode.decrastination")
    }
}

@Composable
private fun DictatePill(status: DictationStatus, onDiscard: () -> Unit, onShorten: () -> Unit, onFinish: () -> Unit) {
    val recording = status.forCaller && (status.state == DictationState.Arming || status.state == DictationState.Recording)
    // Back is ✕ while it records; once finishing, the dictation always ends with its text (as the bubble's does).
    BackHandler { if (recording) onDiscard() }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                val words = status.liveText.takeIf { status.forCaller && it.isNotBlank() }
                Text(
                    words ?: when {
                        !status.forCaller || status.state == DictationState.Arming -> "Listening…"
                        recording -> if (status.streamOffline) "Offline, still recording" else "Listening…"
                        else -> "Finishing…"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (words != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconButton(onClick = onDiscard, enabled = recording) { Icon(Icons.Rounded.Close, contentDescription = "Discard") }
                    LevelBars(
                        level = if (recording) status.level else 0f,
                        colour = when {
                            !recording -> Palette.Accent
                            status.streamOffline -> Palette.Warning
                            else -> Palette.Recording
                        },
                        modifier = Modifier.weight(1f).height(32.dp),
                    )
                    IconButton(onClick = onShorten, enabled = recording) { Icon(Icons.AutoMirrored.Rounded.KeyboardTab, contentDescription = "Finish shortened") }
                    FilledIconButton(
                        onClick = onFinish,
                        enabled = recording,
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = Palette.Accent, contentColor = Color.White),
                    ) { Icon(Icons.Rounded.Check, contentDescription = "Finish") }
                }
            }
        }
    }
}

/** The bubble's five level bars, eased towards the latest level. */
@Composable
private fun LevelBars(level: Float, colour: Color, modifier: Modifier = Modifier) {
    val shown by animateFloatAsState(level, label = "level")
    Canvas(modifier) {
        val barWidth = 6.dp.toPx()
        val gap = 6.dp.toPx()
        val total = BAR_WEIGHTS.size * barWidth + (BAR_WEIGHTS.size - 1) * gap
        var x = (size.width - total) / 2
        for (weight in BAR_WEIGHTS) {
            val h = max(barWidth, max(MIN_BAR, shown * weight) * size.height)
            drawRoundRect(colour, Offset(x, (size.height - h) / 2), Size(barWidth, h), CornerRadius(barWidth / 2))
            x += barWidth + gap
        }
    }
}

private const val MIN_BAR = 0.14f
private val BAR_WEIGHTS = floatArrayOf(0.55f, 0.82f, 1f, 0.82f, 0.55f)
