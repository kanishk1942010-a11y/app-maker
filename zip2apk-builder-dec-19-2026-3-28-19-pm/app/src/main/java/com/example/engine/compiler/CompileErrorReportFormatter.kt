package com.example.engine.compiler

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Formats Kotlin (`K2JVMCompiler`) and Eclipse ECJ diagnostics into human-readable reports that:
 *  - Distinguish `"ERRORS IN YOUR PROJECT'S SOURCE (n errors)"` from `"BUILDER/TOOLCHAIN CRASH (exception)"`.
 *  - Show the first 5 `file:line:column: message` entries inline plus total count.
 *  - Save the complete list to `logs/compile_errors.txt`.
 *  - Append actionable hints for `"unresolved reference"` diagnostics mentioning the member name,
 *    active version substitutions, and missing unbundled libraries (`"Download & Continue"`).
 */
object CompileErrorReportFormatter {

    data class ParsedError(
        val location: String,
        val message: String
    ) {
        fun formatLine(): String = if (location.isNotBlank()) "$location: $message" else message
    }

    data class FormattedCompileReport(
        val isToolchainCrash: Boolean,
        val header: String,
        val totalErrors: Int,
        val previewErrors: List<ParsedError>,
        val fullText: String,
        val summaryText: String
    )

    private val KOTLIN_ERROR_REGEX = Regex("""^(.+?:\d+(?::\d+)?):\s*error:\s*(.+)$""")
    private val KOTLIN_ERROR_NO_LOC_REGEX = Regex("""^error:\s*(.+)$""")
    private val ECJ_ERROR_HEADER_REGEX = Regex("""^\d+\.\s*ERROR\s+in\s+(.+?)\s*\(at line (\d+)\)\s*$""")
    private val UNRESOLVED_REF_REGEX = Regex("""unresolved reference(?:\s*[:'"]|\s+)'?([A-Za-z0-9_$.<>]+)'?""", RegexOption.IGNORE_CASE)

    fun parseKotlinErrors(rawLog: String): List<ParsedError> {
        val errors = mutableListOf<ParsedError>()
        rawLog.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            val match = KOTLIN_ERROR_REGEX.matchEntire(line)
            if (match != null) {
                errors.add(ParsedError(match.groupValues[1].trim(), match.groupValues[2].trim()))
            } else {
                val noLoc = KOTLIN_ERROR_NO_LOC_REGEX.matchEntire(line)
                if (noLoc != null) {
                    errors.add(ParsedError("", noLoc.groupValues[1].trim()))
                }
            }
        }
        return errors
    }

    fun parseEcjErrors(rawLog: String): List<ParsedError> {
        val lines = rawLog.lines()
        val errors = mutableListOf<ParsedError>()
        var i = 0
        while (i < lines.size) {
            val headerMatch = ECJ_ERROR_HEADER_REGEX.matchEntire(lines[i].trim())
            if (headerMatch != null) {
                val file = headerMatch.groupValues[1].trim()
                val lineNo = headerMatch.groupValues[2].trim()
                var msg = ""
                var col = ""
                var j = i + 1
                while (j < lines.size && !lines[j].trim().startsWith("----------")) {
                    val candidate = lines[j].trim()
                    if (candidate.contains('^') && col.isEmpty()) {
                        val caretIdx = lines[j].indexOf('^')
                        if (caretIdx >= 0) col = ":${caretIdx + 1}"
                    } else if (candidate.isNotEmpty() &&
                        msg.isEmpty() &&
                        j > i + 1 &&
                        !candidate.startsWith("at ")
                    ) {
                        msg = candidate
                    }
                    j++
                }
                if (msg.isEmpty()) {
                    msg = lines.getOrNull(i + 1)?.trim().orEmpty().ifBlank { "ECJ compilation error" }
                }
                errors.add(ParsedError("$file:$lineNo$col", msg))
                i = j
            } else {
                i++
            }
        }
        return errors
    }

    fun formatSourceErrors(
        toolName: String,
        rawLog: String,
        isKotlin: Boolean,
        versionSubstitutions: List<String> = emptyList(),
        missingUnbundledLibraries: List<String> = emptyList(),
        fallbackMessage: String = "$toolName compilation failed."
    ): FormattedCompileReport {
        val parsed = if (isKotlin) parseKotlinErrors(rawLog) else parseEcjErrors(rawLog)
        val effectiveErrors = if (parsed.isNotEmpty()) parsed else listOf(ParsedError("", fallbackMessage))
        val count = effectiveErrors.size
        val header = "ERRORS IN YOUR PROJECT'S SOURCE ($count ${if (count == 1) "error" else "errors"})"
        val preview = effectiveErrors.take(5)

        val hints = buildList {
            val unresolvedMembers = linkedSetOf<String>()
            effectiveErrors.forEach { err ->
                UNRESOLVED_REF_REGEX.find(err.message)?.groupValues?.getOrNull(1)?.let { member ->
                    unresolvedMembers.add(member)
                }
            }
            if (unresolvedMembers.isNotEmpty()) {
                val sampleMembers = unresolvedMembers.take(5).joinToString(", ")
                add("Hint: unresolved reference ($sampleMembers) — check imports, API version, or library classpath.")
                if (missingUnbundledLibraries.isNotEmpty()) {
                    missingUnbundledLibraries.take(3).forEach { missingLib ->
                        add("Library $missingLib classpath me nahi hai. 'Download & Continue' dabao.")
                    }
                }
                if (versionSubstitutions.isNotEmpty()) {
                    add("Active version substitutions (${versionSubstitutions.size}): ${versionSubstitutions.take(5).joinToString("; ")}")
                }
            }
        }

        val summaryText = buildString {
            appendLine(header)
            preview.forEachIndexed { idx, err ->
                appendLine("${idx + 1}. ${err.formatLine()}")
            }
            if (count > preview.size) {
                appendLine("... and ${count - preview.size} more error(s). Full list saved to logs/compile_errors.txt")
            }
            hints.forEach { appendLine(it) }
        }.trim()

        val fullText = buildString {
            appendLine(header)
            appendLine("Tool: $toolName")
            appendLine()
            effectiveErrors.forEachIndexed { idx, err ->
                appendLine("${idx + 1}. ${err.formatLine()}")
            }
            if (hints.isNotEmpty()) {
                appendLine()
                appendLine("Hints:")
                hints.forEach { appendLine("  - $it") }
            }
            if (rawLog.isNotBlank()) {
                appendLine()
                appendLine("=== Raw $toolName Output ===")
                appendLine(rawLog.trim())
            }
        }.trim()

        return FormattedCompileReport(
            isToolchainCrash = false,
            header = header,
            totalErrors = count,
            previewErrors = preview,
            fullText = fullText,
            summaryText = summaryText
        )
    }

    fun formatToolchainCrash(
        toolName: String,
        rootSummary: String,
        rawDetail: String
    ): FormattedCompileReport {
        val header = "BUILDER/TOOLCHAIN CRASH (exception)"
        val summaryText = "$header\n$toolName crashed on device: $rootSummary"
        val fullText = buildString {
            appendLine(header)
            appendLine("Tool: $toolName")
            appendLine("Summary: $rootSummary")
            if (rawDetail.isNotBlank()) {
                appendLine()
                appendLine(rawDetail.trim())
            }
        }.trim()
        return FormattedCompileReport(
            isToolchainCrash = true,
            header = header,
            totalErrors = 1,
            previewErrors = listOf(ParsedError("", "$toolName: $rootSummary")),
            fullText = fullText,
            summaryText = summaryText
        )
    }

    fun saveCompileErrorsFile(logsDir: File, report: FormattedCompileReport): File {
        logsDir.mkdirs()
        val file = File(logsDir, "compile_errors.txt")
        file.writeText(report.fullText + "\n", StandardCharsets.UTF_8)
        return file
    }
}
