package com.klischa.llmnotes

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.klischa.llmnotes.ui.LLMNotesTheme
import com.klischa.llmnotes.llm.LLMFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Explicit, metadata-only GGUF chat-template inspector.
 *
 * Selecting a SAF document does not load a model. The native inspector loads
 * only vocabulary/metadata, uses fixed placeholders, frees that temporary
 * model, and never creates a context or runs inference. This activity does not
 * call the normal chat formatting or generation APIs.
 */
class GGUFDiagnosticsActivity : ComponentActivity() {

    private var selectedPath by mutableStateOf("")
    private var selectedName by mutableStateOf("No GGUF selected")
    private var outputText by mutableStateOf("")
    private var rawJsonText by mutableStateOf("")
    private var saveMessage by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var saving by mutableStateOf(false)
    private var openPfd: ParcelFileDescriptor? = null

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
            // The descriptor remains valid for this activity even when the
            // provider does not offer persistable permission.
        }
        try {
            val descriptor = contentResolver.openFileDescriptor(uri, "r")
                ?: error("Unable to open GGUF descriptor")
            openPfd?.close()
            openPfd = descriptor
            // b3600 can read this path without copying the GGUF. Keep the
            // original ParcelFileDescriptor open until the inspection ends.
            selectedPath = "/proc/self/fd/${descriptor.fd}"
            selectedName = uri.lastPathSegment ?: "GGUF model"
            outputText = "Selected $selectedName\nNo model loaded; no inference.\n"
            rawJsonText = ""
            saveMessage = ""
        } catch (error: Exception) {
            selectedPath = ""
            selectedName = "Unable to open GGUF"
            outputText = "File error: ${error.message}\n"
            rawJsonText = ""
            saveMessage = ""
        }
    }

    private val saveRawJsonLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) {
            saveMessage = "Save cancelled; no file was created."
            return@registerForActivityResult
        }
        saveRawJson(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!LLMFlags.LOCAL_GGUF_ENABLED) {
            finish()
            return
        }
        setContent {
            LLMNotesTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            "GGUF diagnostics",
                            style = androidx.compose.material3.MaterialTheme.typography.headlineSmall
                        )
                        Text(
                            "Select a SAF GGUF, then explicitly inspect its chat template. " +
                                "Inspection uses vocab_only=true and fixed redacted placeholders; " +
                                "it does not load weights into a context or run inference.",
                            fontSize = 12.sp
                        )
                        OutlinedTextField(
                            value = selectedName,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("SAF GGUF file") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = { openDocumentLauncher.launch(arrayOf("*/*")) },
                            enabled = !busy && !saving,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Select GGUF (does not load)")
                        }
                        OutlinedButton(
                            onClick = { inspectChatTemplate() },
                            enabled = selectedPath.isNotBlank() && !busy && !saving,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Inspect chat template (vocab only, no inference)")
                        }
                        OutlinedButton(
                            onClick = {
                                saveRawJsonLauncher.launch("gguf-diagnostics.json")
                            },
                            enabled = rawJsonText.isNotBlank() && !busy && !saving,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Save RAW JSON")
                        }
                        if (busy) Text("Native metadata inspection in progress…", fontSize = 12.sp)
                        if (saving) Text("Saving RAW JSON…", fontSize = 12.sp)
                        if (saveMessage.isNotBlank()) Text(saveMessage, fontSize = 12.sp)
                        Text(
                            text = outputText.ifBlank {
                                "Run the inspector after selecting a GGUF. The raw JSON is shown below."
                            },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }

    private fun inspectChatTemplate() {
        if (!LLMFlags.LOCAL_GGUF_ENABLED) return
        if (busy || saving || selectedPath.isBlank()) return
        busy = true
        rawJsonText = ""
        saveMessage = ""
        lifecycleScope.launch {
            try {
                val json: JSONObject = withContext(Dispatchers.IO) {
                    error("Local GGUF diagnostics are disabled in stage C")
                }
                rawJsonText = json.toString(2)
                outputText = buildString {
                    if (!json.optBoolean("ok", false)) {
                        append("\nCHAT TEMPLATE inspection failed: ")
                        append(json.optString("errorCode", "unknown"))
                        append('\n')
                    } else {
                        append("\nCHAT TEMPLATE (metadata/vocabulary only; no inference)\n")
                        append("modelLoaded=").append(json.optBoolean("modelLoaded")).append('\n')
                        append("modelVocabOnly=").append(json.optBoolean("modelVocabOnly")).append('\n')
                        append("inferenceRun=").append(json.optBoolean("inferenceRun")).append('\n')
                        append("effectiveNativeAvailable=")
                            .append(json.optBoolean("effectiveNativeAvailable")).append('\n')
                        append("templatePresent=").append(json.optBoolean("templatePresent")).append('\n')
                        append("templateRequiredBytes=")
                            .append(json.optLong("templateRequiredBytes", -1)).append('\n')
                        append("truncatedByB3600Buffer=")
                            .append(json.optBoolean("truncatedByB3600Buffer")).append('\n')
                        append("templateFnv1a64=").append(json.optString("templateFnv1a64")).append('\n')
                        append("selectedTemplate=").append(json.optString("selectedTemplate")).append('\n')
                        append("apiResult=").append(json.optInt("apiResult")).append('\n')
                        val template = json.optString("templateText", "")
                        if (template.isNotEmpty()) {
                            append("\nFULL GGUF TEMPLATE (model metadata):\n")
                                .append(template).append('\n')
                        }
                        append("\nRAW API REDACTED PROMPT:\n")
                            .append(json.optString("apiRedactedPrompt")).append('\n')
                        append("\nEFFECTIVE NATIVE REDACTED PROMPT:\n")
                            .append(
                                if (json.optBoolean("effectiveNativeAvailable")) {
                                    json.optString("redactedPrompt")
                                } else {
                                    "<unavailable: no fallback or template substitution>"
                                }
                            ).append('\n')
                        append("\nSPECIAL TOKENS (IDs/EOG only):\n")
                            .append(json.optJSONArray("specialTokens")?.toString(2) ?: "")
                            .append('\n')
                        append("\nSTOP MARKER TOKENIZATION:\n")
                            .append(json.optJSONArray("stopTokens")?.toString(2) ?: "")
                            .append('\n')
                        append("eomTokenId=").append(json.optInt("eomTokenId", -1)).append('\n')
                        append("eomIsEog=").append(json.optBoolean("eomIsEog")).append('\n')
                    }
                    append("\nRAW JSON (fixed placeholders only; no user prompt):\n")
                    append(rawJsonText).append('\n')
                }
            } catch (error: Throwable) {
                outputText += "\nDiagnostic error: ${error.message ?: error.javaClass.simpleName}\n"
            } finally {
                busy = false
            }
        }
    }

    private fun saveRawJson(uri: Uri) {
        // Capture the exact JSON shown by the inspector, not the surrounding
        // human-readable diagnostics or a previously selected model's result.
        val json = rawJsonText
        if (json.isBlank()) {
            saveMessage = "Save error: no RAW JSON available."
            return
        }
        saving = true
        saveMessage = ""
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val stream = contentResolver.openOutputStream(uri, "w")
                        ?: error("Unable to open output URI")
                    stream.use { output ->
                        output.write(json.toByteArray(Charsets.UTF_8))
                        output.flush()
                    }
                }
                val fileName = uri.lastPathSegment ?: "gguf-diagnostics.json"
                saveMessage = "Saved RAW JSON as $fileName. " +
                    "Check the folder you chose in SAF (for example, Downloads)."
            } catch (error: Exception) {
                saveMessage = "Save error: ${error.message ?: error.javaClass.simpleName}"
            } finally {
                saving = false
            }
        }
    }

    override fun onDestroy() {
        // The temporary native model has already been freed by the inspector.
        // Do not unload or stop the normal chat model from this diagnostic UI.
        try {
            openPfd?.close()
        } catch (_: Exception) {
        }
        openPfd = null
        super.onDestroy()
    }
}
