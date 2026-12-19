package com.thomaswcode.dictationapp.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.thomaswcode.dictationapp.core.settings.Corrections
import com.thomaswcode.dictationapp.core.settings.WritingProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CorrectionField(value: String, onChange: (String) -> Unit) {
    val valid = Corrections.valid(value)
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text("Corrections") },
        placeholder = { Text("git hub => GitHub") },
        supportingText = { Text(if (valid) "One from => to per line. Delete a line to remove it." else "Add text on both sides of => on every line.") },
        isError = !valid,
        minLines = 3,
        maxLines = 8,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun WritingProfileControls(replacements: String) {
    val settings = LocalGraph.current.settings
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<WritingProfile?>(null) }
    var message by remember { mutableStateOf("") }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            message = try {
                withContext(Dispatchers.IO) {
                    val text = WritingProfile.encode(settings.current)
                    requireNotNull(resolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(text) }
                }
                "Export complete."
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "Could not write the file. Try another location."
            }
        }
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            message = try {
                pending = withContext(Dispatchers.IO) {
                    requireNotNull(resolver.openInputStream(uri)).bufferedReader().use { reader ->
                        val text = StringBuilder()
                        val buffer = CharArray(8192)
                        while (true) {
                            val count = reader.read(buffer)
                            if (count < 0) break
                            require(text.length + count <= 1_000_000)
                            text.append(buffer, 0, count)
                        }
                        WritingProfile.decode(text.toString())
                    }
                }
                ""
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "Could not read this file. Choose a DictationApp JSON export under one million characters."
            }
        }
    }

    SectionHeader("Corrections")
    Hint("Replace misheard words in every app. Website and app rules take priority.")
    Buttons {
        OutlinedButton(onClick = { editing = replacements }) { Text("Edit corrections (${replacements.lineSequence().count { it.isNotBlank() }})") }
    }
    editing?.let { draft ->
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("Edit corrections") },
            text = { CorrectionField(draft) { editing = it } },
            confirmButton = {
                TextButton(enabled = Corrections.valid(draft), onClick = {
                    settings.update { it.copy(replacements = Corrections.merge("", draft)) }
                    editing = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } },
        )
    }

    SectionHeader("Import and export")
    Hint("The JSON file contains terms, corrections and rules in plain text. Keep it private. API keys and history stay on this device.")
    Buttons {
        OutlinedButton(onClick = { load.launch(arrayOf("application/json", "text/plain")) }) { Text("Import") }
        OutlinedButton(onClick = { export.launch("dictation-rules.json") }) { Text("Export") }
    }
    if (message.isNotBlank()) Hint(message)
    pending?.let { profile ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Merge dictionary and rules?") },
            text = {
                val count = profile.replacements.lineSequence().count { it.isNotBlank() }
                Text("Import ${profile.terms.size} terms, $count corrections and ${profile.rules.size - profile.skipped} rules. " +
                    "Matching corrections and rules will be replaced. Skipping ${profile.skipped} unsupported app rules.")
            },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) {
                            var expected = settings.current
                            val actual = settings.update { profile.merge(it).also { merged -> expected = merged } }
                            actual == expected
                        }
                        message = if (saved) "Import complete." else "Could not save the import. Your settings are unchanged."
                    }
                }) { Text("Import") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } },
        )
    }
}
