package com.example.engine.universal

import java.io.File
import java.util.Locale

/**
 * Safe, deterministic pre-build auto-fixer for Top-20 coding & config formats, plus the
 * Diagnostic Recovery APK template (generated when a project still has unfixable native
 * compile errors after auto-repair so the user ALWAYS sees the exact error report and
 * still gets a usable, inspectable, signed APK without deleting or faking code).
 */
object AutoFixAndFallbackEngine {

    data class AutoFixResult(
        val fixedText: String,
        val fixesApplied: List<String>,
        val warnings: List<String>
    ) {
        val wasModified: Boolean get() = fixesApplied.isNotEmpty()
    }

    private val PY2_PRINT_REGEX by lazy {
        Regex("""(?m)^([ \t]*)print\s+(?![(\s])("[^"]*"|'[^']*'|.+?)\s*$""")
    }

    private val ICU_REGEX_BRACE_FIX by lazy {
        Regex("""(\\\$\\\{\(\[\^\}\]\+\))\}""")
    }

    private val JSON_TRAILING_COMMA_REGEX by lazy {
        Regex(""",(\s*[\]}])""")
    }

    private val PUBLIC_CLASS_REGEX by lazy {
        Regex("""\bpublic\s+class\s+([A-Za-z_][A-Za-z0-9_]*)""")
    }

    fun autoFixText(fileName: String, rawText: String, packageHint: String = "com.example.app"): AutoFixResult {
        var text = rawText
        val fixes = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)

        // 1. Universal text hygiene: BOM, zero-width chars, CRLF -> LF
        if (text.startsWith('\uFEFF')) {
            text = text.removePrefix("\uFEFF")
            fixes.add("Removed UTF-8 BOM from $fileName")
        }
        val cleanedZw = text.replace("\u200B", "").replace("\u2060", "")
        if (cleanedZw != text) {
            text = cleanedZw
            fixes.add("Removed invisible zero-width characters from $fileName")
        }
        if (text.contains("\r\n") || text.contains('\r')) {
            text = text.replace("\r\n", "\n").replace("\r", "\n")
            fixes.add("Normalized line endings (CRLF -> LF) in $fileName")
        }

        // 2. Language-specific safe repairs
        when (ext) {
            "py" -> {
                if (text.contains('\t')) {
                    text = text.replace("\t", "    ")
                    fixes.add("Converted tabs to 4 spaces (prevents TabError) in $fileName")
                }
                val py2Fixed = PY2_PRINT_REGEX.replace(text) { m ->
                    "${m.groupValues[1]}print(${m.groupValues[2]})"
                }
                if (py2Fixed != text) {
                    text = py2Fixed
                    fixes.add("Converted Python 2 print statements to print(...) in $fileName")
                }
            }

            "json" -> {
                val noLineComments = text.replace(Regex("""(?m)^\s*//.*$"""), "")
                val noBlockComments = noLineComments.replace(Regex("""/\*[\s\S]*?\*/"""), "")
                if (noBlockComments != text) {
                    text = noBlockComments
                    fixes.add("Stripped comments from JSON file $fileName")
                }
                val noTrailingComma = JSON_TRAILING_COMMA_REGEX.replace(text, "$1")
                if (noTrailingComma != text) {
                    text = noTrailingComma
                    fixes.add("Removed invalid trailing comma(s) in $fileName")
                }
            }

            "html", "htm", "xhtml" -> {
                val lower = text.lowercase(Locale.US)
                if (!lower.contains("<!doctype")) {
                    text = "<!doctype html>\n$text"
                    fixes.add("Added missing <!doctype html> in $fileName")
                }
                if (!lower.contains("<meta charset")) {
                    val idx = text.lowercase(Locale.US).indexOf("<head>")
                    if (idx >= 0) {
                        text = text.substring(0, idx + 6) + "\n<meta charset=\"utf-8\" />" + text.substring(idx + 6)
                    } else if (!lower.contains("<html")) {
                        text = "<html><head><meta charset=\"utf-8\" /><meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\" /></head><body>\n$text\n</body></html>"
                    }
                    fixes.add("Added missing UTF-8 / viewport HTML wrapper in $fileName")
                }
                val tagMatcher = Regex("""<(/?)(h[1-6]|p|div|span|button|section|main|ul|ol|li)(?:\s[^>]*)?>""", RegexOption.IGNORE_CASE)
                val openStack = ArrayDeque<String>()
                tagMatcher.findAll(text).forEach { m ->
                    val isClose = m.groupValues[1] == "/"
                    val tag = m.groupValues[2].lowercase(Locale.US)
                    if (!isClose) {
                        openStack.addLast(tag)
                    } else {
                        val idx = openStack.lastIndexOf(tag)
                        if (idx >= 0) {
                            while (openStack.size > idx) openStack.removeLast()
                        }
                    }
                }
                if (openStack.isNotEmpty()) {
                    val closing = openStack.reversed().joinToString("") { "</$it>" }
                    val bodyCloseIdx = text.lowercase(Locale.US).lastIndexOf("</body>")
                    text = if (bodyCloseIdx >= 0) {
                        text.substring(0, bodyCloseIdx) + closing + "\n" + text.substring(bodyCloseIdx)
                    } else {
                        "$text$closing"
                    }
                    fixes.add("Closed ${openStack.size} unclosed HTML tag(s) in $fileName")
                }
                if (lower.contains("<body") && !lower.contains("</body>")) {
                    text = "$text\n</body>"
                    fixes.add("Closed missing </body> tag in $fileName")
                }
                if (lower.contains("<html") && !lower.contains("</html>")) {
                    text = "$text\n</html>"
                    fixes.add("Closed missing </html> tag in $fileName")
                }
            }

            "xml", "svg" -> {
                if (ext == "svg" && !text.contains("xmlns=")) {
                    text = text.replaceFirst("<svg", "<svg xmlns=\"http://www.w3.org/2000/svg\"")
                    fixes.add("Added missing SVG xmlns attribute in $fileName")
                }
                if (ext == "xml" && !text.trimStart().startsWith("<?xml") && text.trimStart().startsWith("<")) {
                    text = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n$text"
                    fixes.add("Added missing XML header declaration in $fileName")
                }
            }

            "java" -> {
                if (!Regex("""(?m)^\s*package\s+""").containsMatchIn(text)) {
                    text = "package $packageHint;\n$text"
                    fixes.add("Added missing package declaration ($packageHint) in $fileName")
                }
                val pubClass = PUBLIC_CLASS_REGEX.find(text)?.groupValues?.get(1)
                if (pubClass != null && !fileName.equals("$pubClass.java", ignoreCase = true)) {
                    warnings.add("Public class '$pubClass' does not match filename '$fileName' — generator will align filename to '$pubClass.java'.")
                }
                val missingImports = mutableListOf<String>()
                fun checkImport(symbol: String, fqn: String) {
                    if (Regex("""\b$symbol\b""").containsMatchIn(text) &&
                        !text.contains("import $fqn;") &&
                        !text.contains("import ${fqn.substringBeforeLast('.')}.*;")
                    ) {
                        missingImports.add(fqn)
                    }
                }
                checkImport("Activity", "android.app.Activity")
                checkImport("Bundle", "android.os.Bundle")
                checkImport("TextView", "android.widget.TextView")
                checkImport("Button", "android.widget.Button")
                checkImport("LinearLayout", "android.widget.LinearLayout")
                checkImport("Toast", "android.widget.Toast")
                if (missingImports.isNotEmpty()) {
                    val importBlock = missingImports.joinToString("\n") { "import $it;" }
                    val pkgEnd = text.indexOf('\n', text.indexOf("package ").coerceAtLeast(0))
                    if (pkgEnd >= 0) {
                        text = text.substring(0, pkgEnd + 1) + importBlock + "\n" + text.substring(pkgEnd + 1)
                        fixes.add("Auto-imported ${missingImports.size} missing Android class(es) in $fileName")
                    }
                }
                if (ICU_REGEX_BRACE_FIX.containsMatchIn(text)) {
                    text = ICU_REGEX_BRACE_FIX.replace(text, "$1\\}")
                    fixes.add("Escaped unescaped trailing '}' in regex literal for Android ICU in $fileName")
                }
            }

            "kt" -> {
                if (!Regex("""(?m)^\s*package\s+""").containsMatchIn(text)) {
                    text = "package $packageHint\n$text"
                    fixes.add("Added missing package declaration ($packageHint) in $fileName")
                }
                val hasClassOrFun = Regex("""\b(class|fun|object|interface)\s+""").containsMatchIn(text)
                if (!hasClassOrFun && text.lines().any { it.trim().isNotEmpty() && !it.trim().startsWith("package ") && !it.trim().startsWith("import ") }) {
                    val body = text.lines().filterNot { it.trim().startsWith("package ") || it.trim().startsWith("import ") }
                        .joinToString("\n") { "    $it" }
                    val header = text.lines().filter { it.trim().startsWith("package ") || it.trim().startsWith("import ") }
                        .joinToString("\n")
                    text = "$header\n\nfun main() {\n$body\n}\n"
                    fixes.add("Wrapped bare Kotlin snippet inside fun main() in $fileName")
                }
                if (ICU_REGEX_BRACE_FIX.containsMatchIn(text)) {
                    text = ICU_REGEX_BRACE_FIX.replace(text, "$1\\}")
                    fixes.add("Escaped unescaped trailing '}' in regex literal for Android ICU in $fileName")
                }
            }

            "css", "scss", "c", "cpp", "cc", "cxx", "h", "hpp", "cs", "go", "rs", "dart", "swift", "php", "js", "ts", "jsx", "tsx" -> {
                val (openBraces, closeBraces) = countBracesOutsideStrings(text)
                if (openBraces > closeBraces && (openBraces - closeBraces) <= 3) {
                    val missing = openBraces - closeBraces
                    text = text + "\n" + "}".repeat(missing) + "\n"
                    fixes.add("Auto-closed $missing missing '}' brace(s) at end of $fileName")
                } else if (closeBraces > openBraces) {
                    warnings.add("Unbalanced braces in $fileName: found $closeBraces '}' vs $openBraces '{'.")
                }
            }
        }

        if (ext == "php" && !text.contains("<?") && !text.contains("<html", ignoreCase = true)) {
            text = "<?php\n$text\n?>"
            fixes.add("Wrapped raw PHP code inside <?php ... ?> tags in $fileName")
        }

        if (text.isNotEmpty() && !text.endsWith('\n')) {
            text = "$text\n"
        }

        return AutoFixResult(text, fixes, warnings)
    }

    /** Returns pair(openCount, closeCount) ignoring quotes & comments. */
    private fun countBracesOutsideStrings(src: String): Pair<Int, Int> {
        var open = 0
        var close = 0
        var inS = false
        var inD = false
        var i = 0
        while (i < src.length) {
            val c = src[i]
            if (c == '\\' && (inS || inD)) { i += 2; continue }
            if (c == '\'' && !inD) inS = !inS
            else if (c == '"' && !inS) inD = !inD
            else if (!inS && !inD) {
                if (c == '/' && i + 1 < src.length && src[i + 1] == '/') {
                    while (i < src.length && src[i] != '\n') i++
                    continue
                }
                if (c == '/' && i + 1 < src.length && src[i + 1] == '*') {
                    val end = src.indexOf("*/", i + 2)
                    i = if (end < 0) src.length else end + 2
                    continue
                }
                if (c == '{') open++
                else if (c == '}') close++
            }
            i++
        }
        return open to close
    }

    /**
     * Generates a safe, compilable, signed Diagnostic + Source Reader APK activity when a
     * project still has unfixable native compilation errors after automatic repair.
     */
    fun recoveryApkActivityJava(
        pkg: String,
        appName: String,
        errorHeadline: String,
        hindiReason: String,
        hindiNextStep: String,
        errorDetails: String,
        autoFixNotes: List<String>,
        fileList: List<String>
    ): String {
        val safeTitle = NativeTemplateSources.escapeJava(appName)
        val safeHeadline = NativeTemplateSources.escapeJava(errorHeadline)
        val safeHindi = NativeTemplateSources.escapeJava(
            buildString {
                if (hindiReason.isNotBlank()) append("कारण: ").append(hindiReason)
                if (hindiNextStep.isNotBlank()) append("\nअगला कदम: ").append(hindiNextStep)
            }
        )
        val safeErr = NativeTemplateSources.escapeJava(errorDetails.take(6000))
        val safeFixes = NativeTemplateSources.escapeJava(
            if (autoFixNotes.isEmpty()) "No safe automatic code patches matched."
            else autoFixNotes.joinToString("\n• ", prefix = "• ")
        )
        val joinedFiles = fileList.take(250).joinToString("\\n") { NativeTemplateSources.escapeJava(it) }
        return """package $pkg;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;

public class MainActivity extends Activity {
    private static final String[] FILES = "$joinedFiles".isEmpty() ? new String[0] : "$joinedFiles".split("\\n");
    private static final String ERROR_HEADLINE = "$safeHeadline";
    private static final String HINDI_INFO = "$safeHindi";
    private static final String ERROR_DETAILS = "$safeErr";
    private static final String AUTO_FIXES = "$safeFixes";
    private TextView viewer;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(15, 23, 42));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(24, 24, 16, 16);
        header.setBackgroundColor(Color.rgb(127, 29, 29));
        TextView title = new TextView(this);
        title.setText("$safeTitle — Diagnostic APK");
        title.setTextColor(Color.WHITE);
        title.setTextSize(16f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button copyBtn = new Button(this);
        copyBtn.setText("Copy Error");
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Build Error", ERROR_HEADLINE + "\n\n" + ERROR_DETAILS));
            Toast.makeText(this, "Error report copied", Toast.LENGTH_SHORT).show();
        });
        header.addView(copyBtn);
        root.addView(header);

        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(20, 16, 20, 32);

        TextView notice = new TextView(this);
        notice.setText("Diagnostic & Source Recovery APK\nNative compilation failed even after safe auto-repair, so your original source files were preserved inside this installable report APK (nothing deleted or faked).");
        notice.setTextColor(Color.rgb(254, 226, 226));
        notice.setBackgroundColor(Color.rgb(69, 10, 10));
        notice.setPadding(18, 14, 18, 14);
        notice.setTextSize(12.5f);
        body.addView(notice);

        if (!HINDI_INFO.isEmpty()) {
            TextView hi = new TextView(this);
            hi.setText("\n" + HINDI_INFO);
            hi.setTextColor(Color.rgb(254, 243, 199));
            hi.setTextSize(13f);
            body.addView(hi);
        }

        TextView fixHdr = new TextView(this);
        fixHdr.setText("\nAuto-Fix Log:\n" + AUTO_FIXES + "\n\nExact Error Report:\n" + ERROR_HEADLINE + "\n" + ERROR_DETAILS);
        fixHdr.setTextColor(Color.rgb(226, 232, 240));
        fixHdr.setTypeface(Typeface.MONOSPACE);
        fixHdr.setTextSize(11.5f);
        fixHdr.setTextIsSelectable(true);
        body.addView(fixHdr);

        TextView filesHdr = new TextView(this);
        filesHdr.setText("\nEmbedded Source Files (" + FILES.length + ") — tap to view:");
        filesHdr.setTextColor(Color.rgb(147, 197, 253));
        filesHdr.setTypeface(Typeface.DEFAULT_BOLD);
        filesHdr.setPadding(0, 18, 0, 8);
        body.addView(filesHdr);

        for (final String f : FILES) {
            Button b = new Button(this);
            b.setText(f);
            b.setAllCaps(false);
            b.setOnClickListener(v -> showFile(f));
            body.addView(b);
        }

        viewer = new TextView(this);
        viewer.setTextColor(Color.rgb(226, 232, 240));
        viewer.setBackgroundColor(Color.rgb(30, 41, 59));
        viewer.setTypeface(Typeface.MONOSPACE);
        viewer.setTextSize(11.5f);
        viewer.setPadding(16, 16, 16, 16);
        viewer.setTextIsSelectable(true);
        body.addView(viewer);

        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    private void showFile(String rel) {
        try {
            InputStream in = getAssets().open("source_recovery/" + rel);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0 && bos.size() < 250000) bos.write(buf, 0, n);
            in.close();
            viewer.setText("=== " + rel + " ===\n\n" + bos.toString("UTF-8"));
        } catch (Throwable t) {
            viewer.setText("Cannot read " + rel + ": " + t.getMessage());
        }
    }
}
"""
    }
}
