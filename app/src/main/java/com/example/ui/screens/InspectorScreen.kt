package com.example.ui.screens

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.engine.inspect.ArtifactAndElfInspector
import com.example.engine.inspect.BuildErrorClassifier
import com.example.engine.inspect.KeystoreInspector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun InspectorScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun run(block: () -> String) {
        busy = true
        scope.launch {
            report = withContext(Dispatchers.IO) {
                try { block() } catch (e: Exception) { "Error: ${e.message}" }
            }
            busy = false
        }
    }

    fun inspectArtifact(uri: Uri) = run {
        var name = "file.apk"
        var size = 0L
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val s = c.getColumnIndex(OpenableColumns.SIZE)
                if (n >= 0) name = c.getString(n)
                if (s >= 0) size = c.getLong(s)
            }
        }
        val stream = context.contentResolver.openInputStream(uri)
            ?: return@run "Unable to open selected file stream."
        val r = stream.use {
            ArtifactAndElfInspector.inspectStream(name, it, size)
        }
        buildString {
            appendLine("${r.fileName} (${r.kind}, ${r.sizeBytes / 1024} KB)")
            appendLine("Entries: ${r.entryCount}, DEX: ${r.dexCount}")
            appendLine("Manifest: ${r.hasManifest}, Resources: ${r.hasResources}, V1 signature: ${r.hasV1Signature}")
            appendLine("ABIs: ${r.abis.joinToString().ifEmpty { "none" }}")
            appendLine("16 KB page size: ${r.is16KbCompatible ?: "not applicable"}")
            r.nativeLibs.forEach { appendLine("• ${it.path}: ${if (it.is16KbAligned) "OK" else "NOT aligned"}") }
            appendLine(r.summaryNote)
        }
    }

    fun inspectKeystore(uri: Uri) {
        val pwd = password
        run {
            val stream = context.contentResolver.openInputStream(uri)
                ?: return@run "Unable to open selected keystore stream."
            val bytes = stream.use { input ->
                KeystoreInspector.inspectStream(input, pwd)
            }
            bytes.fold(
                onSuccess = { r ->
                    buildString {
                        appendLine("Type: ${r.storeType}, Debug certificate: ${r.isDebugCertificate}")
                        r.certificates.forEach {
                            appendLine("\nAlias: ${it.alias}\nSubject: ${it.subject}\nSHA-256: ${it.sha256Fingerprint}")
                            appendLine("Valid until: ${it.validUntil} (expired: ${it.isExpired})")
                        }
                    }
                },
                onFailure = { "Keystore open nahi hua: ${it.message}" }
            )
        }
    }

    val artifactPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(::inspectArtifact) }
    val keystorePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(::inspectKeystore) }

    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(
            onClick = onBackClick,
            modifier = Modifier.heightIn(min = 48.dp).testTag("inspector_back_button")
        ) { Text("← Back") }
        Text("Inspector", style = MaterialTheme.typography.headlineSmall)
        Button(
            onClick = { artifactPicker.launch(arrayOf("*/*")) },
            enabled = !busy,
            modifier = Modifier.heightIn(min = 48.dp).testTag("inspector_check_artifact_button")
        ) { Text("APK / AAB check karein") }
        OutlinedTextField(
            value = password, onValueChange = { password = it }, label = { Text("Keystore password") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("inspector_keystore_password_input")
        )
        Button(
            onClick = { keystorePicker.launch(arrayOf("*/*")) },
            enabled = !busy && password.isNotEmpty(),
            modifier = Modifier.heightIn(min = 48.dp).testTag("inspector_check_keystore_button")
        ) { Text("Keystore check karein") }
        OutlinedTextField(
            value = errorText, onValueChange = { errorText = it }, label = { Text("Build error yahan paste karein") },
            maxLines = 6, modifier = Modifier.fillMaxWidth().testTag("inspector_error_input")
        )
        Button(
            onClick = {
                val c = BuildErrorClassifier.classify(errorText)
                report = buildString {
                    appendLine(c.category.label)
                    c.failedTask?.let { appendLine("Task: $it") }
                    if (c.filePath != null) {
                        val linePart = c.lineNumber?.let { ":$it" }.orEmpty()
                        appendLine("Location: ${c.filePath}$linePart")
                    }
                    c.reason?.let { appendLine("Reason: $it") }
                    appendLine()
                    appendLine(c.summary)
                    appendLine()
                    append("Fix: ${c.remediation}")
                }
            },
            enabled = !busy && errorText.isNotBlank(),
            modifier = Modifier.heightIn(min = 48.dp).testTag("inspector_classify_error_button")
        ) { Text("Error samjhein") }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        SelectionContainer { Text(report, modifier = Modifier.testTag("inspector_report_text")) }
    }
}
