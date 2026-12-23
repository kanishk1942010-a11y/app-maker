package com.example

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.regex.Pattern

/**
 * Guard test for Android ICU regex compatibility.
 *
 * JVM/Robolectric tests execute java.util.regex (which accepts some non-ICU syntax such as an
 * unescaped trailing '}' in `\$\{([^}]+)}`). Android ART uses ICU regex, which throws
 * PatternSyntaxException on those patterns at runtime.
 *
 * This test scans every static regex literal in `app/src/main/java` (.kt and .java) and validates
 * it against strict ICU-safe rules. Kotlin string-template patterns containing unescaped `${...}`
 * or `$ident` are skipped because their final text is constructed at runtime.
 *
 * NOTE: This static guard is NOT a substitute for testing on a real Android device.
 */
class AndroidRegexCompatUnitTest {

    private data class FoundRegex(
        val file: File,
        val line: Int,
        val kind: String,
        val pattern: String
    )

    private fun resolveMainJavaDir(): File {
        val candidates = listOf(
            File("src/main/java"),
            File("app/src/main/java")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/java from working dir ${File(".").absolutePath}")
    }

    private fun lineNumberAt(text: String, index: Int): Int {
        var line = 1
        val limit = index.coerceAtMost(text.length)
        for (i in 0 until limit) {
            if (text[i] == '\n') line++
        }
        return line
    }

    private fun readTripleQuotedString(text: String, contentStart: Int): Pair<String, Int>? {
        var end = text.indexOf("\"\"\"", contentStart)
        if (end < 0) return null
        while (end + 3 < text.length && text[end + 3] == '"') {
            end++
        }
        return text.substring(contentStart, end) to (end + 3)
    }

    private fun readNormalString(text: String, contentStart: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var i = contentStart
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                val next = text[i + 1]
                when (next) {
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    '\\' -> sb.append('\\')
                    '"' -> sb.append('"')
                    '$' -> sb.append('$')
                    '\'' -> sb.append('\'')
                    else -> {
                        sb.append('\\')
                        sb.append(next)
                    }
                }
                i += 2
            } else if (c == '"') {
                return sb.toString() to (i + 1)
            } else {
                sb.append(c)
                i++
            }
        }
        return null
    }

    private fun hasKotlinInterpolation(pattern: String): Boolean {
        val interpRegex = Regex("""(?<!\\)\$(?:\{|[A-Za-z_])""")
        for (match in interpRegex.findAll(pattern)) {
            var backslashes = 0
            var k = match.range.first - 1
            while (k >= 0 && pattern[k] == '\\') {
                backslashes++
                k--
            }
            if (backslashes % 2 == 0) return true
        }
        return false
    }

    private fun extractRegexLiterals(file: File): List<FoundRegex> {
        val text = file.readText(Charsets.UTF_8)
        val out = mutableListOf<FoundRegex>()

        val callPattern = Regex("""\b(Regex|Pattern\.compile)\s*\(""")
        for (m in callPattern.findAll(text)) {
            val kind = m.groupValues[1]
            var pos = m.range.last + 1
            while (pos < text.length && text[pos].isWhitespace()) pos++
            when {
                text.startsWith("\"\"\"", pos) -> {
                    readTripleQuotedString(text, pos + 3)?.let { (lit, _) ->
                        out += FoundRegex(file, lineNumberAt(text, m.range.first), kind, lit)
                    }
                }
                pos < text.length && text[pos] == '"' -> {
                    readNormalString(text, pos + 1)?.let { (lit, _) ->
                        out += FoundRegex(file, lineNumberAt(text, m.range.first), kind, lit)
                    }
                }
            }
        }

        val toRegexPattern = Regex("""\.toRegex\s*\(""")
        for (m in toRegexPattern.findAll(text)) {
            val pos = m.range.first
            if (pos >= 3 && text.substring(pos - 3, pos) == "\"\"\"") {
                val start = text.lastIndexOf("\"\"\"", pos - 6)
                if (start >= 0) {
                    out += FoundRegex(file, lineNumberAt(text, pos), "toRegex", text.substring(start + 3, pos - 3))
                }
            } else if (pos >= 1 && text[pos - 1] == '"') {
                var j = pos - 2
                while (j >= 0) {
                    if (text[j] == '"') {
                        var backslashes = 0
                        var k = j - 1
                        while (k >= 0 && text[k] == '\\') {
                            backslashes++
                            k--
                        }
                        if (backslashes % 2 == 0) {
                            readNormalString(text, j + 1)?.let { (lit, _) ->
                                out += FoundRegex(file, lineNumberAt(text, pos), "toRegex", lit)
                            }
                            break
                        }
                    }
                    j--
                }
            }
        }
        return out
    }

    internal fun checkIcuCompatibility(pattern: String): List<String> {
        val issues = mutableListOf<String>()
        val quantifierRegex = Regex("""^\{\d+(?:,\d*)?\}""")
        var inCharClass = false
        var charClassStart = -1
        var charClassFirst = false
        var inLookbehind = false
        var lookbehindDepth = 0

        var i = 0
        val n = pattern.length
        while (i < n) {
            val c = pattern[i]
            if (c == '\\') {
                if (i + 1 < n && pattern[i + 1] == 'Q') {
                    val endQ = pattern.indexOf("\\E", i + 2)
                    if (endQ < 0) {
                        issues += "Unterminated \\Q quote at index $i"
                        break
                    }
                    i = endQ + 2
                    continue
                }
                i += 2
                charClassFirst = false
                continue
            }

            if (inCharClass) {
                when {
                    c == '[' -> issues += "Unescaped nested '[' inside character class at index $i"
                    c == '&' && i + 1 < n && pattern[i + 1] == '&' ->
                        issues += "Character class intersection '&&' at index $i"
                    c == ']' && !charClassFirst -> inCharClass = false
                }
                charClassFirst = false
                i++
                continue
            }

            when (c) {
                '[' -> {
                    inCharClass = true
                    charClassStart = i
                    charClassFirst = true
                    i += if (i + 1 < n && pattern[i + 1] == '^') 2 else 1
                }
                ']' -> {
                    issues += "Unescaped literal ']' outside character class at index $i"
                    i++
                }
                '{' -> {
                    val qMatch = quantifierRegex.find(pattern.substring(i))
                    if (qMatch == null) {
                        issues += "Unescaped literal '{' at index $i"
                        i++
                    } else {
                        val q = qMatch.value
                        if (inLookbehind && q.contains(",}")) {
                            issues += "Unbounded quantifier '$q' inside lookbehind at index $i"
                        }
                        i += q.length
                    }
                }
                '}' -> {
                    issues += "Unescaped literal '}' at index $i"
                    i++
                }
                '(' -> {
                    if (i + 4 <= n && (pattern.substring(i, i + 4) == "(?<=" || pattern.substring(i, i + 4) == "(?<!")) {
                        inLookbehind = true
                        lookbehindDepth = 1
                        i += 4
                    } else {
                        if (inLookbehind) lookbehindDepth++
                        i++
                    }
                }
                ')' -> {
                    if (inLookbehind) {
                        lookbehindDepth--
                        if (lookbehindDepth == 0) inLookbehind = false
                    }
                    i++
                }
                '*', '+' -> {
                    if (inLookbehind) {
                        issues += "Unbounded quantifier '$c' inside lookbehind at index $i"
                    }
                    i++
                }
                else -> i++
            }
        }
        if (inCharClass) {
            issues += "Unterminated character class starting at index $charClassStart"
        }

        try {
            Pattern.compile(pattern)
        } catch (t: Throwable) {
            issues += "Pattern.compile failed: ${t.message}"
        }
        return issues
    }

    @Test
    fun `guard self-test catches old unescaped brace and accepts fixed and safe patterns`() {
        val oldBuggy = """\$\{([^}]+)}"""
        val fixed = """\$\{([^}]+)\}"""

        val oldIssues = checkIcuCompatibility(oldBuggy)
        assertTrue("Old pattern must FAIL ICU guard, got: $oldIssues", oldIssues.any { it.contains("'}'") })
        assertTrue("Fixed pattern must PASS ICU guard, got: ${checkIcuCompatibility(fixed)}", checkIcuCompatibility(fixed).isEmpty())

        assertFalse("Nested '[' must fail", checkIcuCompatibility("""[a[b]]""").isEmpty())
        assertFalse("Class intersection '&&' must fail", checkIcuCompatibility("""[a-z&&[^bc]]""").isEmpty())
        assertFalse("Unbounded lookbehind '*' must fail", checkIcuCompatibility("""(?<=a*)b""").isEmpty())
        assertFalse("Unbounded lookbehind '+' must fail", checkIcuCompatibility("""(?<!\s+)x""").isEmpty())
        assertFalse("Unbounded lookbehind '{1,}' must fail", checkIcuCompatibility("""(?<=a{1,})b""").isEmpty())
        assertFalse("Unescaped literal '{' must fail", checkIcuCompatibility("""foo{bar""").isEmpty())
        assertFalse("Unescaped literal ']' must fail", checkIcuCompatibility("""foo]bar""").isEmpty())

        assertTrue("Valid quantifiers must pass", checkIcuCompatibility("""a{2}b{1,}c{2,5}""").isEmpty())
        assertTrue("Escaped braces and brackets must pass", checkIcuCompatibility("""\{[A-Za-z0-9_]+\}\[\]""").isEmpty())
        assertTrue("Bounded lookbehind must pass", checkIcuCompatibility("""(?<![A-Za-z0-9_.])android\s*\{""").isEmpty())
    }

    @Test
    fun `all static regex literals in src main java pass Android ICU rules`() {
        val mainJava = resolveMainJavaDir()
        val sourceFiles = mainJava.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .sortedBy { it.path }
            .toList()

        assertTrue("Expected source files in $mainJava", sourceFiles.isNotEmpty())

        var totalFound = 0
        var staticChecked = 0
        var templatesSkipped = 0
        val failures = mutableListOf<String>()

        for (file in sourceFiles) {
            for (found in extractRegexLiterals(file)) {
                totalFound++
                if (hasKotlinInterpolation(found.pattern)) {
                    templatesSkipped++
                    continue
                }
                staticChecked++
                val issues = checkIcuCompatibility(found.pattern)
                if (issues.isNotEmpty()) {
                    failures += "${file.path}:${found.line} [${found.kind}] /${found.pattern}/ -> ${issues.joinToString("; ")}"
                }
            }
        }

        println("AndroidRegexCompatUnitTest: scanned ${sourceFiles.size} files, $totalFound regex sites ($staticChecked static checked, $templatesSkipped template skipped)")
        assertTrue("Expected at least 50 regex sites scanned, got $totalFound", totalFound >= 50)
        assertTrue(
            "Found ${failures.size} Android/ICU incompatible regex literal(s):\n${failures.joinToString("\n")}",
            failures.isEmpty()
        )
    }
}
