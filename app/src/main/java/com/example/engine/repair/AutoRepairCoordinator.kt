package com.example.engine.repair

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Coordinates the bounded auto-repair loop (max 5 attempts) strictly on a COPY of the project.
 *
 * 1. Applies safe rule-based fixes first (no API key / no network required).
 * 2. Only when explicitly approved by the user, calls Gemini API with full error log + affected files.
 * 3. Stops immediately if the same normalized error repeats or max attempts (5) are reached.
 * 4. Produces a unified diff of every modified file and packages the repaired copy as an exportable ZIP.
 */
class AutoRepairCoordinator(
    private val ruleRepairer: RuleBasedCodeRepairer = RuleBasedCodeRepairer(),
    private val geminiClient: GeminiRepairClient = GeminiRepairClient(),
    private val maxAttempts: Int = MAX_ATTEMPTS
) {

    data class AttemptRecord(
        val attemptNumber: Int,
        val source: String,
        val summary: String,
        val errorFingerprint: String,
        val editedFiles: List<String>
    )

    data class RepairSessionResult(
        val succeeded: Boolean,
        val attemptsRun: Int,
        val stopReason: String,
        val combinedDiff: String,
        val perFileDiffs: Map<String, String>,
        val editsApplied: List<RuleBasedCodeRepairer.RepairEdit>,
        val unresolvedDiagnostics: List<RuleBasedCodeRepairer.UnresolvedDiagnostic>,
        val attemptRecords: List<AttemptRecord>,
        val repairedProjectDir: File,
        val fixedZipFile: File?,
        val lastErrorLog: String
    )

    data class RebuildOutcome(
        val succeeded: Boolean,
        val errorLog: String
    )

    companion object {
        const val MAX_ATTEMPTS = 5
        private val PATH_PREFIX_NORMALIZE_REGEX by lazy { Regex("""/[^\s:]+/src/main/""") }
        private val LINE_COL_NORMALIZE_REGEX by lazy { Regex(""":\d+(?::\d+)?""") }
    }

    fun runRepairLoop(
        projectCopyDir: File,
        initialErrorLog: String,
        fixedZipOutput: File?,
        allowGeminiApi: Boolean,
        geminiApiKey: String?,
        rebuildOnCopy: (copyDir: File) -> RebuildOutcome,
        onStatus: (String) -> Unit = {}
    ): RepairSessionResult {
        val originalSnapshots = mutableMapOf<String, String>()
        val perFileDiffs = linkedMapOf<String, String>()
        val allEdits = mutableListOf<RuleBasedCodeRepairer.RepairEdit>()
        val allDiagnostics = mutableListOf<RuleBasedCodeRepairer.UnresolvedDiagnostic>()
        val attemptRecords = mutableListOf<AttemptRecord>()
        val seenErrorFingerprints = mutableSetOf<String>()

        var currentErrorLog = initialErrorLog
        var succeeded = false
        var stopReason = "Maximum auto-repair attempts ($maxAttempts) reached."
        var attempt = 0

        fun snapshotOriginal(relPath: String, file: File) {
            if (relPath !in originalSnapshots && file.isFile) {
                originalSnapshots[relPath] = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
            }
        }

        fun recordDiff(relPath: String, updatedContent: String) {
            val orig = originalSnapshots[relPath] ?: return
            val diff = UnifiedDiffBuilder.buildUnifiedDiff(relPath, orig, updatedContent)
            if (diff.isNotBlank()) {
                perFileDiffs[relPath] = diff
            }
        }

        val initialFp = normalizeErrorFingerprint(initialErrorLog)
        seenErrorFingerprints.add(initialFp)

        while (attempt < maxAttempts) {
            attempt++
            onStatus("Auto-repair attempt $attempt/$maxAttempts…")

            val editedThisAttempt = mutableListOf<String>()
            var attemptSource = "RULE_BASED"
            var attemptSummary = ""

            // Pre-snapshot affected files if possible so diffs remain accurate against original content.
            val ruleResult = ruleRepairer.applySafeRepairs(projectCopyDir, currentErrorLog)
            // Keep diagnostics informative (latest pass).
            allDiagnostics.clear()
            allDiagnostics.addAll(ruleResult.diagnostics)

            if (ruleResult.appliedAnyFix) {
                ruleResult.edits.forEach { edit ->
                    allEdits.add(edit)
                    editedThisAttempt.add(edit.relativePath)
                    perFileDiffs[edit.relativePath] = edit.unifiedDiff
                }
                attemptSummary = ruleResult.edits.joinToString("; ") { it.description }
            } else if (allowGeminiApi && !geminiApiKey.isNullOrBlank()) {
                attemptSource = "GEMINI_AI"
                val affectedContent = loadAffectedFileContents(projectCopyDir, ruleResult.affectedFiles, currentErrorLog)
                if (affectedContent.isEmpty()) {
                    stopReason = "No affected source files could be loaded for Gemini repair."
                    attemptRecords.add(AttemptRecord(attempt, attemptSource, stopReason, normalizeErrorFingerprint(currentErrorLog), emptyList()))
                    break
                }
                onStatus("Sending error log & ${affectedContent.size} file(s) to Gemini API (attempt $attempt/$maxAttempts)…")
                val proposalRes = geminiClient.requestRepair(
                    apiKey = geminiApiKey,
                    errorLog = currentErrorLog,
                    affectedFiles = affectedContent
                )
                val proposal = proposalRes.getOrElse { err ->
                    stopReason = err.message ?: "Gemini API request failed."
                    attemptRecords.add(AttemptRecord(attempt, attemptSource, stopReason, normalizeErrorFingerprint(currentErrorLog), emptyList()))
                    break
                }
                val validation = geminiClient.validateProposal(projectCopyDir, proposal)
                if (validation.accepted.isEmpty()) {
                    stopReason = validation.rejectedReasons.joinToString("; ")
                        .ifBlank { "Gemini returned no safe edits to apply." }
                    attemptRecords.add(AttemptRecord(attempt, attemptSource, stopReason, normalizeErrorFingerprint(currentErrorLog), emptyList()))
                    break
                }
                val rootCanonical = projectCopyDir.canonicalPath + File.separator
                for (edit in validation.accepted) {
                    val target = File(projectCopyDir, edit.relativePath)
                    if (!target.canonicalPath.startsWith(rootCanonical)) continue
                    snapshotOriginal(edit.relativePath, target)
                    target.parentFile?.mkdirs()
                    target.writeText(edit.updatedContent, Charsets.UTF_8)
                    val diff = UnifiedDiffBuilder.buildUnifiedDiff(
                        edit.relativePath,
                        originalSnapshots[edit.relativePath].orEmpty(),
                        edit.updatedContent
                    )
                    allEdits.add(
                        RuleBasedCodeRepairer.RepairEdit(
                            relativePath = edit.relativePath,
                            ruleId = "GEMINI_AI",
                            description = proposal.summary,
                            unifiedDiff = diff
                        )
                    )
                    recordDiff(edit.relativePath, edit.updatedContent)
                    editedThisAttempt.add(edit.relativePath)
                }
                attemptSummary = proposal.summary + if (validation.rejectedReasons.isNotEmpty()) {
                    " (blocked unsafe edits: ${validation.rejectedReasons.joinToString(", ")})"
                } else ""
            } else {
                stopReason = if (ruleResult.diagnostics.isNotEmpty()) {
                    "Rule-based repair found ${ruleResult.diagnostics.size} issue(s) needing user-approved Gemini AI repair."
                } else {
                    "No safe rule-based fix matched this error."
                }
                attemptRecords.add(AttemptRecord(attempt, attemptSource, stopReason, normalizeErrorFingerprint(currentErrorLog), emptyList()))
                break
            }

            if (editedThisAttempt.isEmpty()) {
                stopReason = "No safe edits were applied on attempt $attempt."
                attemptRecords.add(AttemptRecord(attempt, attemptSource, stopReason, normalizeErrorFingerprint(currentErrorLog), emptyList()))
                break
            }

            onStatus("Rebuilding repaired copy (attempt $attempt/$maxAttempts)…")
            val rebuild = rebuildOnCopy(projectCopyDir)
            if (rebuild.succeeded) {
                succeeded = true
                stopReason = "Build succeeded on auto-repair attempt $attempt ($attemptSource)."
                attemptRecords.add(AttemptRecord(attempt, attemptSource, attemptSummary, "", editedThisAttempt))
                currentErrorLog = ""
                break
            }

            val nextFp = normalizeErrorFingerprint(rebuild.errorLog)
            attemptRecords.add(AttemptRecord(attempt, attemptSource, attemptSummary, nextFp, editedThisAttempt))
            currentErrorLog = rebuild.errorLog

            if (nextFp.isNotBlank() && !seenErrorFingerprints.add(nextFp)) {
                stopReason = "Stopped auto-repair: the same build error repeated after attempt $attempt."
                break
            }
        }

        val combinedDiff = perFileDiffs.values.filter { it.isNotBlank() }.joinToString("\n\n")
        val exportedZip = if (fixedZipOutput != null && perFileDiffs.isNotEmpty()) {
            runCatching { zipDirectory(projectCopyDir, fixedZipOutput) }.getOrNull()
        } else null

        return RepairSessionResult(
            succeeded = succeeded,
            attemptsRun = attempt,
            stopReason = stopReason,
            combinedDiff = combinedDiff,
            perFileDiffs = perFileDiffs,
            editsApplied = allEdits,
            unresolvedDiagnostics = allDiagnostics,
            attemptRecords = attemptRecords,
            repairedProjectDir = projectCopyDir,
            fixedZipFile = exportedZip,
            lastErrorLog = currentErrorLog
        )
    }

    internal fun normalizeErrorFingerprint(errorLog: String): String {
        val coreLines = errorLog.lineSequence()
            .map { it.trim() }
            .filter {
                it.isNotEmpty() && (
                    it.contains("error:", ignoreCase = true) ||
                        it.contains("ERROR", ignoreCase = true) ||
                        it.contains("Unresolved reference", ignoreCase = true) ||
                        it.contains("Duplicate class", ignoreCase = true) ||
                        it.contains("actual type is", ignoreCase = true)
                    )
            }
            .take(10)
            .joinToString("|")
        val base = coreLines.ifBlank { errorLog.trim().take(400) }
        return base
            .replace(PATH_PREFIX_NORMALIZE_REGEX, "src/main/")
            .replace(LINE_COL_NORMALIZE_REGEX, "")
            .lowercase()
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun loadAffectedFileContents(
        projectCopyDir: File,
        affectedPaths: List<String>,
        errorLog: String
    ): Map<String, String> {
        val out = linkedMapOf<String, String>()
        val rootCanonical = projectCopyDir.canonicalPath + File.separator
        for (rel in affectedPaths) {
            val f = File(projectCopyDir, rel)
            if (f.isFile && f.canonicalPath.startsWith(rootCanonical)) {
                out[rel] = runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
            }
            if (out.size >= 6) break
        }
        if (out.isEmpty()) {
            projectCopyDir.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .firstOrNull { f -> errorLog.contains(f.name) }
                ?.let { f ->
                    val rel = f.relativeTo(projectCopyDir).invariantSeparatorsPath
                    out[rel] = runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
                }
        }
        return out
    }

    fun zipDirectory(sourceDir: File, destZip: File): File {
        destZip.parentFile?.mkdirs()
        if (destZip.exists()) destZip.delete()
        val srcCanonical = sourceDir.canonicalPath + File.separator
        ZipOutputStream(FileOutputStream(destZip)).use { zos ->
            sourceDir.walkTopDown()
                .filter { it.isFile && it.canonicalPath.startsWith(srcCanonical) }
                .sortedBy { it.relativeTo(sourceDir).invariantSeparatorsPath }
                .forEach { file ->
                    val entryName = file.relativeTo(sourceDir).invariantSeparatorsPath
                    zos.putNextEntry(ZipEntry(entryName))
                    FileInputStream(file).use { input -> input.copyTo(zos, bufferSize = 16 * 1024) }
                    zos.closeEntry()
                }
        }
        return destZip
    }
}
