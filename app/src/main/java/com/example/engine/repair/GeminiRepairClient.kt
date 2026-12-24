package com.example.engine.repair

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sends a build error log and affected source files to the Gemini REST API ONLY after explicit
 * user permission, using the user's encrypted API key stored in Settings.
 *
 * Never hardcodes or logs the API key. Rejects edits that delete files, escape the project copy,
 * or drastically strip existing source code/functions.
 */
class GeminiRepairClient(
    private val endpointUrl: String = DEFAULT_ENDPOINT,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 60_000
) {

    data class ProposedEdit(
        val relativePath: String,
        val updatedContent: String
    )

    data class RepairProposal(
        val summary: String,
        val edits: List<ProposedEdit>
    )

    data class ValidationResult(
        val accepted: List<ProposedEdit>,
        val rejectedReasons: List<String>
    )

    companion object {
        const val DEFAULT_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"
        private const val MAX_FILE_CHARS = 24_000
        private const val MAX_LOG_CHARS = 18_000
        private val FUN_DECL_REGEX by lazy { Regex("""\bfun\s+[A-Za-z_][A-Za-z0-9_]*\s*\(""") }
    }

    fun requestRepair(
        apiKey: String,
        errorLog: String,
        affectedFiles: Map<String, String>
    ): Result<RepairProposal> {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return Result.failure(IllegalStateException("Gemini API key is missing. Add it in Settings."))
        }
        if (affectedFiles.isEmpty()) {
            return Result.failure(IllegalArgumentException("No affected source files identified to send for repair."))
        }

        val prompt = buildPrompt(errorLog, affectedFiles)
        val requestJson = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", prompt))
                    )
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.1)
                    put("responseMimeType", "application/json")
                }
            )
        }.toString()

        return runCatching {
            val url = URL(endpointUrl)
            val protocol = url.protocol.lowercase()
            val host = url.host.lowercase()
            val isLocal = host == "127.0.0.1" || host == "localhost"
            require(protocol == "https" || (protocol == "http" && isLocal)) {
                "Only HTTPS Gemini API endpoints are allowed."
            }
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", cleanKey)
            }
            try {
                conn.outputStream.use { out ->
                    out.write(requestJson.toByteArray(Charsets.UTF_8))
                }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }
                    .orEmpty()
                if (code !in 200..299) {
                    val msg = extractErrorMessage(body).ifBlank { "HTTP $code from Gemini API" }
                    error("Gemini API error: $msg")
                }
                parseProposalFromResponse(body)
            } finally {
                conn.disconnect()
            }
        }
    }

    internal fun buildPrompt(errorLog: String, affectedFiles: Map<String, String>): String {
        val sb = StringBuilder()
        sb.appendLine("You are an expert Android Kotlin/Java build engineer fixing a failing on-device APK build.")
        sb.appendLine("STRICT RULES:")
        sb.appendLine("1. Fix ONLY the root cause of the build error.")
        sb.appendLine("2. NEVER delete features, files, classes, or functions just to pass the build.")
        sb.appendLine("3. Keep all existing behavior and public APIs intact.")
        sb.appendLine("4. Return ONLY valid JSON matching this schema:")
        sb.appendLine("""{"summary":"short explanation","edits":[{"path":"relative/path/to/File.kt","content":"full updated file content"}]}""")
        sb.appendLine()
        sb.appendLine("=== FULL BUILD ERROR LOG ===")
        sb.appendLine(errorLog.take(MAX_LOG_CHARS))
        sb.appendLine()
        sb.appendLine("=== AFFECTED FILES ===")
        affectedFiles.entries.take(6).forEach { (path, content) ->
            sb.appendLine("--- FILE: $path ---")
            sb.appendLine(content.take(MAX_FILE_CHARS))
            sb.appendLine("--- END FILE ---")
        }
        return sb.toString()
    }

    internal fun parseProposalFromResponse(responseBody: String): RepairProposal {
        val root = JSONObject(responseBody)
        val candidates = root.optJSONArray("candidates") ?: error("Gemini returned no candidates.")
        val first = candidates.optJSONObject(0) ?: error("Gemini returned an empty candidate.")
        val content = first.optJSONObject("content") ?: error("Gemini candidate missing content.")
        val parts = content.optJSONArray("parts") ?: error("Gemini content missing parts.")
        val rawText = buildString {
            for (i in 0 until parts.length()) {
                append(parts.optJSONObject(i)?.optString("text").orEmpty())
            }
        }.trim()
        val cleanedJson = rawText
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val parsed = JSONObject(cleanedJson)
        val summary = parsed.optString("summary", "Applied Gemini-suggested fix").trim()
        val editsArray = parsed.optJSONArray("edits") ?: JSONArray()
        val edits = mutableListOf<ProposedEdit>()
        for (i in 0 until editsArray.length()) {
            val item = editsArray.optJSONObject(i) ?: continue
            val path = item.optString("path").trim()
            val updated = item.optString("content")
            if (path.isNotBlank()) {
                edits.add(ProposedEdit(path, updated))
            }
        }
        return RepairProposal(summary = summary, edits = edits)
    }

    /**
     * Validates proposed edits before touching any file inside the project COPY directory.
     */
    fun validateProposal(
        projectCopyRoot: File,
        proposal: RepairProposal
    ): ValidationResult {
        val accepted = mutableListOf<ProposedEdit>()
        val rejected = mutableListOf<String>()
        val rootCanonical = projectCopyRoot.canonicalPath + File.separator

        for (edit in proposal.edits) {
            val rel = edit.relativePath.replace('\\', '/').trimStart('/')
            if (rel.isBlank() || rel.contains("..") || rel.startsWith("/") || edit.relativePath.startsWith("/")) {
                rejected.add("Blocked unsafe path '${edit.relativePath}'.")
                continue
            }
            val target = File(projectCopyRoot, rel)
            val targetCanonical = runCatching { target.canonicalPath }.getOrDefault("")
            if (!targetCanonical.startsWith(rootCanonical)) {
                rejected.add("Blocked path outside project copy: '${edit.relativePath}'.")
                continue
            }
            if (edit.updatedContent.isBlank()) {
                rejected.add("Blocked empty/delete edit on '$rel'.")
                continue
            }
            if (target.isFile) {
                val original = target.readText(Charsets.UTF_8)
                val origLen = original.length.coerceAtLeast(1)
                val newLen = edit.updatedContent.length
                if (origLen > 120 && newLen < origLen * 0.6) {
                    rejected.add("Blocked destructive shrink on '$rel' (${origLen} -> ${newLen} chars).")
                    continue
                }
                val origFuns = FUN_DECL_REGEX.findAll(original).count()
                val newFuns = FUN_DECL_REGEX.findAll(edit.updatedContent).count()
                if (origFuns > 0 && newFuns < origFuns) {
                    rejected.add("Blocked edit removing function(s) in '$rel' ($origFuns -> $newFuns functions).")
                    continue
                }
            }
            accepted.add(ProposedEdit(rel, edit.updatedContent))
        }
        return ValidationResult(accepted, rejected)
    }

    private fun extractErrorMessage(body: String): String {
        return runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault("")
    }
}
