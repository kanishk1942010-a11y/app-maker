package com.example.engine.repair

import java.io.File

/**
 * Applies strictly safe, deterministic rule-based code repairs on a COPY of the project directory.
 *
 * Never deletes files, functions, classes, or features. Only handles provably safe name-shadowing
 * and ambiguity fixes (plus emits structured diagnostics when a symbol truly needs human/AI help).
 */
class RuleBasedCodeRepairer {

    data class RepairEdit(
        val relativePath: String,
        val ruleId: String,
        val description: String,
        val unifiedDiff: String
    )

    data class UnresolvedDiagnostic(
        val symbol: String,
        val location: String,
        val reason: String,
        val candidateMatches: List<String>
    )

    data class RuleRepairResult(
        val edits: List<RepairEdit>,
        val diagnostics: List<UnresolvedDiagnostic>,
        val affectedFiles: List<String>
    ) {
        val appliedAnyFix: Boolean get() = edits.isNotEmpty()
    }

    companion object {
        private val JAVA_LANG_CHARACTER_MEMBERS = setOf(
            "getType",
            "isLetterOrDigit",
            "isLetter",
            "isDigit",
            "isWhitespace",
            "isUpperCase",
            "isLowerCase",
            "toUpperCase",
            "toLowerCase",
            "SURROGATE",
            "CONTROL",
            "FORMAT",
            "OTHER_SYMBOL",
            "PRIVATE_USE",
            "UNASSIGNED",
            "COMBINING_SPACING_MARK",
            "ENCLOSING_MARK",
            "NON_SPACING_MARK",
            "SPACE_SEPARATOR",
            "LINE_SEPARATOR",
            "PARAGRAPH_SEPARATOR",
            "DECIMAL_DIGIT_NUMBER",
            "LETTER_NUMBER",
            "OTHER_NUMBER",
            "UPPERCASE_LETTER",
            "LOWERCASE_LETTER",
            "TITLECASE_LETTER",
            "MODIFIER_LETTER",
            "OTHER_LETTER"
        )

        private val CHARACTER_SHADOW_REGEX by lazy {
            Regex("""\bCharacter\.([A-Za-z_][A-Za-z0-9_]*)\b""")
        }
        private val UNRESOLVED_REF_LINE_REGEX by lazy {
            Regex("""^(.+?):(\d+)(?::\d+)?:\s*error:\s*(.+)$""")
        }
        private val UNRESOLVED_NAME_REGEX by lazy {
            Regex("""[Uu]nresolved reference(?::|\s+)\s*'?([A-Za-z_][A-Za-z0-9_]*)'?""")
        }
        private val DISPLAY_VIEW_MISMATCH_REGEX by lazy {
            Regex("""actual type is (?:android\.view\.)?Display!?,?\s*but (?:android\.view\.)?View!? was expected""", RegexOption.IGNORE_CASE)
        }
        private val DISPLAY_FIELD_DECL_REGEX by lazy {
            Regex("""\b(private\s+|protected\s+|internal\s+|public\s+)?(lateinit\s+)?(var|val)\s+display(\s*:\s*[A-Za-z0-9_.<>?]+)?\b""")
        }
        private val PROJECT_CLASS_CHARACTER_REGEX by lazy {
            Regex("""\b(?:class|object|interface|enum\s+class|data\s+class)\s+Character\b""")
        }
    }

    fun applySafeRepairs(projectCopyRoot: File, errorLog: String): RuleRepairResult {
        val edits = mutableListOf<RepairEdit>()
        val diagnostics = mutableListOf<UnresolvedDiagnostic>()
        val affectedFiles = linkedSetOf<String>()

        if (!projectCopyRoot.isDirectory) {
            return RuleRepairResult(edits, diagnostics, emptyList())
        }

        val sourceFiles = projectCopyRoot.walkTopDown()
            .filter { it.isFile && (it.extension.equals("kt", true) || it.extension.equals("java", true)) }
            .toList()

        val hasProjectCharacterClass = sourceFiles.any { file ->
            runCatching { PROJECT_CLASS_CHARACTER_REGEX.containsMatchIn(file.readText(Charsets.UTF_8)) }.getOrDefault(false)
        }

        // Parse compiler error lines to identify exact files and issues.
        val parsedLines = parseCompilerErrorLines(errorLog)
        parsedLines.forEach { err ->
            resolveProjectFile(projectCopyRoot, err.rawPath)?.let { f ->
                affectedFiles.add(relativePath(projectCopyRoot, f))
            }
        }

        // ── Rule A: Project `Character` class shadowing `java.lang.Character` ──────────────────
        val characterMemberErrors = parsedLines.filter { err ->
            JAVA_LANG_CHARACTER_MEMBERS.any { member ->
                err.message.contains("Unresolved reference", ignoreCase = true) &&
                    err.message.contains(member)
            } || (err.message.contains("Character", ignoreCase = true) &&
                JAVA_LANG_CHARACTER_MEMBERS.any { err.message.contains(it) })
        }
        val characterErrorFiles = characterMemberErrors
            .mapNotNull { resolveProjectFile(projectCopyRoot, it.rawPath) }
            .distinctBy { it.canonicalPath }

        for (file in characterErrorFiles) {
            val original = file.readText(Charsets.UTF_8)
            val mentionsCharacterMember = JAVA_LANG_CHARACTER_MEMBERS.any { original.contains("Character.$it") }
            if (!mentionsCharacterMember) continue

            val reasonNote = if (hasProjectCharacterClass) {
                "Project class 'Character' shadowed java.lang.Character"
            } else {
                "Ambiguous 'Character' reference qualified to java.lang.Character"
            }
            val updated = qualifyCharacterReferences(original)
            if (updated != original) {
                val rel = relativePath(projectCopyRoot, file)
                file.writeText(updated, Charsets.UTF_8)
                edits.add(
                    RepairEdit(
                        relativePath = rel,
                        ruleId = "CHARACTER_SHADOWING",
                        description = "$reasonNote in $rel; qualified Character.<member> to java.lang.Character.<member> without deleting any class.",
                        unifiedDiff = UnifiedDiffBuilder.buildUnifiedDiff(rel, original, updated)
                    )
                )
                affectedFiles.add(rel)
            }
        }

        // ── Rule C: `Display!` vs `View!` clash (`View.display` / `Context.display`) ───────────
        val displayClashErrors = parsedLines.filter { err ->
            DISPLAY_VIEW_MISMATCH_REGEX.containsMatchIn(err.message)
        }
        val displayErrorByFile = displayClashErrors.mapNotNull { err ->
            resolveProjectFile(projectCopyRoot, err.rawPath)?.let { file -> file to err.line }
        }.groupBy({ it.first.canonicalPath }, { it })

        for ((_, entries) in displayErrorByFile) {
            val file = entries.first().first
            val rel = relativePath(projectCopyRoot, file)
            val original = file.readText(Charsets.UTF_8)
            val targetLines = entries.map { it.second }.toSet()

            val updated = fixDisplayVsViewClash(original, targetLines)
            if (updated != null && updated != original) {
                file.writeText(updated, Charsets.UTF_8)
                edits.add(
                    RepairEdit(
                        relativePath = rel,
                        ruleId = "DISPLAY_VIEW_CLASH",
                        description = "Resolved Display! vs View! clash in $rel (View.getDisplay() / Context.getDisplay() name collision) while preserving behavior.",
                        unifiedDiff = UnifiedDiffBuilder.buildUnifiedDiff(rel, original, updated)
                    )
                )
                affectedFiles.add(rel)
            } else {
                diagnostics.add(
                    UnresolvedDiagnostic(
                        symbol = "display",
                        location = "$rel:${targetLines.sorted().joinToString(",")}",
                        reason = "Identifier 'display' resolved to android.view.Display! (from View.getDisplay()) instead of android.view.View!. Needs manual or AI repair.",
                        candidateMatches = listOf("findViewById<android.view.View>(R.id.display)", "Rename variable 'display' to 'displayView'")
                    )
                )
            }
        }

        // ── Rule B (Diagnostic Only): Unresolved arbitrary symbols (e.g. "wing") ───────────────
        val handledSymbols = mutableSetOf<String>()
        if (characterErrorFiles.isNotEmpty()) {
            handledSymbols.addAll(JAVA_LANG_CHARACTER_MEMBERS)
        }
        val unresolvedErrors = parsedLines.filter { err ->
            UNRESOLVED_NAME_REGEX.containsMatchIn(err.message)
        }
        val seenDiagnostics = mutableSetOf<String>()
        for (err in unresolvedErrors) {
            val symbol = UNRESOLVED_NAME_REGEX.find(err.message)?.groupValues?.getOrNull(1) ?: continue
            if (symbol in handledSymbols) continue
            val file = resolveProjectFile(projectCopyRoot, err.rawPath)
            val loc = if (file != null) "${relativePath(projectCopyRoot, file)}:${err.line}" else "${err.rawPath}:${err.line}"
            val key = "$symbol@$loc"
            if (!seenDiagnostics.add(key)) continue

            val candidates = findCandidateSymbols(sourceFiles, symbol, excludeFile = file)
            diagnostics.add(
                UnresolvedDiagnostic(
                    symbol = symbol,
                    location = loc,
                    reason = "Unresolved symbol '$symbol' cannot be safely invented or deleted by rule-based repair. Use Gemini Auto-Repair (with permission) or define/import it.",
                    candidateMatches = candidates
                )
            )
            if (file != null) {
                affectedFiles.add(relativePath(projectCopyRoot, file))
            }
        }

        // ── Rule D (Safety): Fix unescaped trailing brace in dollar-brace regex literals ─────────
        val icuFixTargets = affectedFiles.mapNotNull { rel ->
            File(projectCopyRoot, rel).takeIf { it.isFile }
        }.ifEmpty { emptyList() }
        for (file in icuFixTargets) {
            val original = file.readText(Charsets.UTF_8)
            val broken = "\\\$" + "\\{([^}]+)}"
            if (original.contains(broken)) {
                val updated = original.replace(broken, "\\\$" + "\\{([^}]+)\\}")
                if (updated != original) {
                    val rel = relativePath(projectCopyRoot, file)
                    file.writeText(updated, Charsets.UTF_8)
                    edits.add(
                        RepairEdit(
                            relativePath = rel,
                            ruleId = "ICU_REGEX_ESCAPE",
                            description = "Escaped literal closing brace in regex pattern for Android ICU compatibility.",
                            unifiedDiff = UnifiedDiffBuilder.buildUnifiedDiff(rel, original, updated)
                        )
                    )
                }
            }
        }

        return RuleRepairResult(
            edits = edits,
            diagnostics = diagnostics,
            affectedFiles = affectedFiles.toList()
        )
    }

    internal fun qualifyCharacterReferences(source: String): String {
        val lines = source.split('\n')
        return lines.joinToString("\n") { line ->
            // Skip comments and imports.
            val trimmed = line.trimStart()
            if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*") || trimmed.startsWith("import ")) {
                return@joinToString line
            }
            CHARACTER_SHADOW_REGEX.replace(line) { match ->
                val member = match.groupValues[1]
                if (member in JAVA_LANG_CHARACTER_MEMBERS) {
                    val start = match.range.first
                    val prefix = if (start >= 10) line.substring(start - 10, start) else line.substring(0, start)
                    if (prefix.endsWith("java.lang.")) {
                        match.value
                    } else {
                        "java.lang.Character.$member"
                    }
                } else {
                    match.value
                }
            }
        }
    }

    internal fun fixDisplayVsViewClash(source: String, errorLines: Set<Int>): String? {
        // Strategy 1: If the file declares a property/local variable `display` (e.g., `lateinit var display: TextView`),
        // safely rename that declaration and bare references to `displayView` (leaving `R.id.display` and strings intact).
        val hasDisplayDeclaration = DISPLAY_FIELD_DECL_REGEX.containsMatchIn(source)
        if (hasDisplayDeclaration && !source.contains("displayView")) {
            val lines = source.split('\n')
            val updated = lines.joinToString("\n") { line ->
                val trimmed = line.trimStart()
                if (trimmed.startsWith("//") || trimmed.startsWith("import ")) return@joinToString line
                replaceBareDisplayOutsideStringsAndIds(line, "displayView")
            }
            if (updated != source) return updated
        }

        // Strategy 2: If the file references `R.id.display` (no conflicting local declaration), replace bare `display`
        // on the failing error line(s) with `findViewById<android.view.View>(R.id.display)`.
        if (source.contains("R.id.display") && errorLines.isNotEmpty()) {
            val lines = source.split('\n').toMutableList()
            var changed = false
            for (lineNo in errorLines) {
                val idx = lineNo - 1
                if (idx !in lines.indices) continue
                val orig = lines[idx]
                val fixed = replaceBareDisplayOutsideStringsAndIds(orig, "findViewById<android.view.View>(R.id.display)")
                if (fixed != orig) {
                    lines[idx] = fixed
                    changed = true
                }
            }
            if (changed) return lines.joinToString("\n")
        }

        return null
    }

    private fun replaceBareDisplayOutsideStringsAndIds(line: String, replacement: String): String {
        val out = StringBuilder(line.length + 32)
        var i = 0
        var inString = false
        var stringQuote = '"'
        while (i < line.length) {
            val ch = line[i]
            if (inString) {
                out.append(ch)
                if (ch == '\\' && i + 1 < line.length) {
                    out.append(line[i + 1])
                    i += 2
                    continue
                }
                if (ch == stringQuote) inString = false
                i++
                continue
            }
            if (ch == '"' || ch == '\'') {
                inString = true
                stringQuote = ch
                out.append(ch)
                i++
                continue
            }
            if (line.startsWith("//", i)) {
                out.append(line.substring(i))
                break
            }
            if (line.startsWith("display", i)) {
                val prev = if (i > 0) line[i - 1] else ' '
                val next = if (i + 7 < line.length) line[i + 7] else ' '
                val isPrevWordOrDot = prev.isLetterOrDigit() || prev == '_' || prev == '.'
                val isNextWord = next.isLetterOrDigit() || next == '_'
                if (!isPrevWordOrDot && !isNextWord) {
                    out.append(replacement)
                    i += 7
                    continue
                }
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    private data class ParsedErrorLine(
        val rawPath: String,
        val line: Int,
        val message: String
    )

    private fun parseCompilerErrorLines(errorLog: String): List<ParsedErrorLine> {
        val list = mutableListOf<ParsedErrorLine>()
        errorLog.lineSequence().forEach { raw ->
            val trimmed = raw.trim()
            val match = UNRESOLVED_REF_LINE_REGEX.matchEntire(trimmed)
            if (match != null) {
                list.add(
                    ParsedErrorLine(
                        rawPath = match.groupValues[1].trim(),
                        line = match.groupValues[2].toIntOrNull() ?: 1,
                        message = match.groupValues[3].trim()
                    )
                )
            }
        }
        return list
    }

    private fun resolveProjectFile(projectRoot: File, rawPath: String): File? {
        if (rawPath.isBlank()) return null
        val normalized = rawPath.replace('\\', '/')
        val rootCanonical = runCatching { projectRoot.canonicalPath + File.separator }.getOrNull() ?: return null

        // Direct path inside project root.
        val direct = File(normalized)
        if (direct.isFile && runCatching { direct.canonicalPath.startsWith(rootCanonical) }.getOrDefault(false)) {
            return direct
        }
        val relative = File(projectRoot, normalized.removePrefix("/"))
        if (relative.isFile && runCatching { relative.canonicalPath.startsWith(rootCanonical) }.getOrDefault(false)) {
            return relative
        }
        // Fallback: suffix match (for absolute paths from earlier build workspaces).
        val suffix = normalized.substringAfter("src/main/", "").takeIf { it.isNotBlank() }
        if (suffix != null) {
            return projectRoot.walkTopDown()
                .firstOrNull { it.isFile && it.invariantSeparatorsPath.endsWith("src/main/$suffix") }
        }
        val fileName = File(normalized).name
        return projectRoot.walkTopDown()
            .firstOrNull { it.isFile && it.name == fileName && normalized.endsWith(it.name) }
    }

    private fun relativePath(root: File, file: File): String =
        runCatching { file.relativeTo(root).invariantSeparatorsPath }.getOrDefault(file.name)

    private fun findCandidateSymbols(
        sourceFiles: List<File>,
        symbol: String,
        excludeFile: File?
    ): List<String> {
        val candidates = linkedSetOf<String>()
        val targetLower = symbol.lowercase()
        val declRegex = Regex("""\b(?:fun|val|var|class|object|interface)\s+([A-Za-z_][A-Za-z0-9_]*)\b""")
        for (file in sourceFiles) {
            if (excludeFile != null && file.canonicalPath == excludeFile.canonicalPath) continue
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
            declRegex.findAll(text).forEach { match ->
                val name = match.groupValues[1]
                val nameLower = name.lowercase()
                if (nameLower == targetLower || (targetLower.length >= 3 && nameLower.contains(targetLower))) {
                    candidates.add("$name (in ${file.name})")
                    if (candidates.size >= 5) return candidates.toList()
                }
            }
        }
        return candidates.toList()
    }
}
