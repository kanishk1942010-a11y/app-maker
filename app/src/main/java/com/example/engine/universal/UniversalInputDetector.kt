package com.example.engine.universal

import com.example.model.UniversalDetectedSummary
import com.example.model.UniversalInputKind
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Classifies ANY input file by magic bytes, file extension, and inner archive structure so
 * every file type is routed to a complete, real native APK builder or re-signing pipeline.
 */
object UniversalInputDetector {

    private val TEXT_EXTENSIONS = setOf(
        "txt", "xml", "log", "ini", "cfg", "conf",
        "yaml", "yml", "toml", "properties", "gradle", "kts", "bat", "ps1", "env", "gitignore",
        "graphql", "gql", "proto", "sol", "asm", "s", "tex", "csv"
    )
    private val PYTHON_EXTENSIONS = setOf("py")
    private val JS_TS_EXTENSIONS = setOf("js", "mjs", "cjs", "ts", "mts", "jsx", "tsx")
    private val CSS_EXTENSIONS = setOf("css", "scss", "sass", "less")
    private val C_CPP_EXTENSIONS = setOf("c", "cpp", "cc", "cxx", "h", "hpp")
    private val GO_EXTENSIONS = setOf("go")
    private val RUST_EXTENSIONS = setOf("rs")
    private val CSHARP_EXTENSIONS = setOf("cs")
    private val PHP_EXTENSIONS = setOf("php")
    private val RUBY_EXTENSIONS = setOf("rb")
    private val DART_EXTENSIONS = setOf("dart")
    private val SWIFT_EXTENSIONS = setOf("swift")
    private val LUA_EXTENSIONS = setOf("lua")
    private val SHELL_EXTENSIONS = setOf("sh", "bash", "zsh")
    private val R_EXTENSIONS = setOf("r")
    private val PERL_EXTENSIONS = setOf("pl", "pm")
    private val SQL_EXTENSIONS = setOf("sql")
    private val MARKDOWN_EXTENSIONS = setOf("md", "markdown")
    private val DATA_EXTENSIONS = setOf("json", "csv", "tsv")

    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "svg")
    private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "ogg", "oga", "m4a", "aac", "flac", "opus")
    private val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "webm", "mkv", "3gp", "mov")
    private val HTML_EXTENSIONS = setOf("html", "htm", "xhtml")
    private val SPLIT_BUNDLE_EXTENSIONS = setOf("apks", "xapk", "apkm")

    data class WebArchiveInfo(
        val webRootRelative: String,
        val entryHtmlRelative: String,
        val appName: String?,
        val versionName: String?,
        val packageName: String?,
        val iconEntryName: String?,
        val frameworkHint: String
    )

    data class ClassificationResult(
        val summary: UniversalDetectedSummary,
        val isZipContainer: Boolean,
        val webInfo: WebArchiveInfo? = null,
        val codeInfo: SingleCodeFileInfo? = null
    )

    data class SingleCodeFileInfo(
        val language: String,
        val packageName: String?,
        val entryClassName: String?,
        val composableName: String?,
        val hasMainFunction: Boolean,
        val extendsActivity: Boolean
    )

    fun detectFromFile(file: File, displayName: String = file.name): ClassificationResult {
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)
        val header = readHeaderBytes(file, 32)
        val isZip = isZipMagic(header)
        val baseName = cleanDisplayTitle(displayName)
        val defaultPkg = buildSafePackageName(baseName)

        // 1. Existing APK (ZIP containing compiled binary AndroidManifest.xml + classes*.dex)
        if (isZip && (ext == "apk" || looksLikeCompiledApk(file))) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.EXISTING_APK,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Compiled APK archive ready for 16KB align & v1+v2+v3 re-signing",
                    detectedMimeType = "application/vnd.android.package-archive",
                    supportsCustomization = false
                ),
                isZipContainer = true
            )
        }

        // 2. Existing AAB (ZIP containing BundleConfig.pb + base/manifest/AndroidManifest.xml)
        if (isZip && (ext == "aab" || looksLikeAab(file))) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.EXISTING_AAB,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Android App Bundle (.aab) ready for Play Store repair, PKCS#7 re-signing & verification",
                    detectedMimeType = "application/octet-stream",
                    supportsCustomization = false
                ),
                isZipContainer = true
            )
        }

        // 3. Split APK Bundle (.apks / .xapk / .apkm or ZIP containing base.apk + split APKs)
        if (isZip && (ext in SPLIT_BUNDLE_EXTENSIONS || looksLikeSplitBundle(file))) {
            val apkCount = countZipApkEntries(file)
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.SPLIT_APK_BUNDLE,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Split APK bundle containing $apkCount APK file(s) — all will be re-signed with the same key",
                    detectedMimeType = "application/zip",
                    supportsCustomization = false
                ),
                isZipContainer = true
            )
        }

        // 4. ZIP container inspection (Gradle / Eclipse / Source-Only / Web / Generic)
        if (isZip) {
            return classifyZipArchive(file, baseName, defaultPkg)
        }

        // 5. Standalone HTML page
        if (ext in HTML_EXTENSIONS || looksLikeHtml(header)) {
            val title = runCatching { extractHtmlTitle(file.readText(Charsets.UTF_8)) }.getOrNull()
            val name = title?.takeIf { it.isNotBlank() } ?: baseName
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.SINGLE_HTML,
                    suggestedAppName = name,
                    suggestedPackageName = buildSafePackageName(name),
                    entryDetail = "Standalone HTML page wrapped into full native Android WebView app",
                    detectedMimeType = "text/html"
                ),
                isZipContainer = false
            )
        }

        // 6. Single Kotlin or Java file
        if (ext == "kt" || ext == "java") {
            val codeText = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
            val codeInfo = inspectSingleCodeFile(ext, codeText)
            val detail = when {
                codeInfo.extendsActivity -> "Native ${codeInfo.language} Activity (${codeInfo.entryClassName ?: "Activity"})"
                codeInfo.composableName != null -> "Jetpack Compose @Composable (${codeInfo.composableName})"
                codeInfo.hasMainFunction -> "Standalone ${codeInfo.language} main() wrapped in native Console UI"
                else -> "${codeInfo.language} source file wrapped in native Android template"
            }
            val pkg = codeInfo.packageName?.takeIf { isValidPackageName(it) } ?: defaultPkg
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.SINGLE_KOTLIN_OR_JAVA,
                    suggestedAppName = baseName,
                    suggestedPackageName = pkg,
                    entryDetail = detail,
                    detectedMimeType = if (ext == "kt") "text/x-kotlin" else "text/x-java-source"
                ),
                isZipContainer = false,
                codeInfo = codeInfo
            )
        }

        // 7. PDF Document (magic %PDF-)
        if (ext == "pdf" || isPdfMagic(header)) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.PDF_DOCUMENT,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "PDF document compiled with native Android PdfRenderer reader",
                    detectedMimeType = "application/pdf"
                ),
                isZipContainer = false
            )
        }

        // 8. Image file
        if (ext in IMAGE_EXTENSIONS || isImageMagic(header)) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.IMAGE_MEDIA,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = if (ext == "svg") "SVG graphic viewer with zoom & background toggle"
                    else "Image viewer APK with zoom, backdrop toggle & Share/Save",
                    detectedMimeType = guessMimeType(ext, header),
                    hasDetectedIcon = ext != "svg"
                ),
                isZipContainer = false
            )
        }

        // 9. Video file
        if (ext in VIDEO_EXTENSIONS || isVideoMagic(header)) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.VIDEO_MEDIA,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Native Android VideoView player APK with seek bar, loop & share",
                    detectedMimeType = guessMimeType(ext, header)
                ),
                isZipContainer = false
            )
        }

        // 10. Audio file
        if (ext in AUDIO_EXTENSIONS || isAudioMagic(header)) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.AUDIO_MEDIA,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Native Android MediaPlayer audio APK with play/pause, seek & loop",
                    detectedMimeType = guessMimeType(ext, header)
                ),
                isZipContainer = false
            )
        }

        // 10.5. Python script -> Real pure-Java in-APK Python engine!
        if (ext in PYTHON_EXTENSIONS) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.PYTHON_APP,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Python script executed natively inside APK (pure-Java MiniPython engine with input/print/math/lists/dicts)",
                    detectedMimeType = "text/x-python"
                ),
                isZipContainer = false
            )
        }

        // 10.6. JavaScript / TypeScript / JSX / TSX -> Real WebView V8 engine + TS/JSX transpiler!
        if (ext in JS_TS_EXTENSIONS) {
            val label = when (ext) {
                "ts", "mts" -> "TypeScript"
                "jsx" -> "React JSX"
                "tsx" -> "React TSX"
                else -> "JavaScript"
            }
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.JS_TS_APP,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "$label script executed live on Chromium/WebView JS engine with interactive console",
                    detectedMimeType = "application/javascript"
                ),
                isZipContainer = false
            )
        }

        // 10.7. SQL script -> Real on-device Android SQLite Database App!
        if (ext in SQL_EXTENSIONS) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.SQL_DATABASE_APP,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "SQL script executed on real Android SQLiteDatabase with table viewer & query box",
                    detectedMimeType = "application/sql"
                ),
                isZipContainer = false
            )
        }

        // 10.8. Markdown -> Rich rendered HTML document app!
        if (ext in MARKDOWN_EXTENSIONS) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.MARKDOWN_APP,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Rendered rich Markdown WebView app with tables, code blocks, Dark/Light & Raw toggle",
                    detectedMimeType = "text/markdown"
                ),
                isZipContainer = false
            )
        }

        // 10.9. JSON / CSV / TSV -> Interactive Native Data Explorer!
        if (ext in DATA_EXTENSIONS) {
            val desc = if (ext == "json") "Interactive JSON tree / pretty viewer with search & copy"
            else "Interactive searchable table viewer with column statistics"
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.DATA_EXPLORER_APP,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = desc,
                    detectedMimeType = guessMimeType(ext, header)
                ),
                isZipContainer = false
            )
        }

        // 10.95. Top-20 Coding Languages -> Real pure-Java in-APK engines!
        val polyglotSpec: Pair<UniversalInputKind, String>? = when {
            ext in CSS_EXTENSIONS -> UniversalInputKind.CSS_PREVIEW_APP to "Standalone stylesheet rendered with live HTML preview & source viewer"
            ext in C_CPP_EXTENSIONS -> UniversalInputKind.C_CPP_APP to "C/C++ source executed via pure-Java subset engine inside APK (printf/cout/scanf/cin/loops/functions/recursion)"
            ext in GO_EXTENSIONS -> UniversalInputKind.GO_APP to "Go program executed via pure-Java subset engine inside APK (fmt.Println/Printf/:= /range/slices/recursion)"
            ext in RUST_EXTENSIONS -> UniversalInputKind.RUST_APP to "Rust program executed via pure-Java subset engine inside APK (println!/let/mut/for..in/vec!/recursion)"
            ext in CSHARP_EXTENSIONS -> UniversalInputKind.CSHARP_APP to "C# program executed via pure-Java subset engine inside APK (Console.WriteLine/ReadLine/$\"\"/recursion)"
            ext in PHP_EXTENSIONS -> UniversalInputKind.PHP_APP to "PHP script & HTML template executed via pure-Java engine inside APK (echo/arrays/loops/WebView output)"
            ext in RUBY_EXTENSIONS -> UniversalInputKind.RUBY_APP to "Ruby script executed via pure-Java subset engine inside APK (puts/gets/#{}/times/each/recursion)"
            ext in DART_EXTENSIONS -> UniversalInputKind.DART_APP to "Dart script executed via pure-Java subset engine inside APK (print/interpolation/loops/recursion; Flutter UI noted honestly)"
            ext in SWIFT_EXTENSIONS -> UniversalInputKind.SWIFT_APP to "Swift script executed via pure-Java subset engine inside APK (print/interpolation/ranges/funcs/recursion)"
            ext in LUA_EXTENSIONS -> UniversalInputKind.LUA_APP to "Lua script executed via pure-Java subset engine inside APK (print/io.read/tables/math/recursion)"
            ext in SHELL_EXTENSIONS -> UniversalInputKind.SHELL_APP to "Shell/Bash script executed via safe in-APK sandbox engine (echo/if/for/math/seq/expr)"
            ext in R_EXTENSIONS -> UniversalInputKind.R_APP to "R statistical script executed via pure-Java subset engine inside APK (<- /c()/sum/mean/sqrt/loops)"
            ext in PERL_EXTENSIONS -> UniversalInputKind.PERL_APP to "Perl script executed via pure-Java subset engine inside APK (print/interpolation/loops/subs)"
            else -> null
        }
        if (polyglotSpec != null) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = polyglotSpec.first,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = polyglotSpec.second,
                    detectedMimeType = "text/plain"
                ),
                isZipContainer = false
            )
        }

        // 11. Text / Config / Other formats
        if (ext in TEXT_EXTENSIONS || looksLikePlainText(header)) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.TEXT_DOCUMENT,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Native code/text reader APK with line numbers, search, font size, dark mode, copy & share",
                    detectedMimeType = guessMimeType(ext, header)
                ),
                isZipContainer = false
            )
        }

        // 12. Literally any other file -> honest Native File Vault / Companion APK
        return ClassificationResult(
            summary = UniversalDetectedSummary(
                kind = UniversalInputKind.GENERIC_ANY_FILE,
                suggestedAppName = baseName,
                suggestedPackageName = defaultPkg,
                entryDetail = "Embedded inside native File Vault APK with SHA-256 check, Open With, Save & Share",
                detectedMimeType = guessMimeType(ext, header)
            ),
            isZipContainer = false
        )
    }

    /** Fast metadata preview from display name + optional small header/text before full extraction. */
    fun quickPreviewFromName(displayName: String): UniversalDetectedSummary {
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)
        val base = cleanDisplayTitle(displayName)
        val pkg = buildSafePackageName(base)
        val kind = when {
            ext == "apk" -> UniversalInputKind.EXISTING_APK
            ext == "aab" -> UniversalInputKind.EXISTING_AAB
            ext in SPLIT_BUNDLE_EXTENSIONS -> UniversalInputKind.SPLIT_APK_BUNDLE
            ext in HTML_EXTENSIONS -> UniversalInputKind.SINGLE_HTML
            ext == "kt" || ext == "java" -> UniversalInputKind.SINGLE_KOTLIN_OR_JAVA
            ext == "pdf" -> UniversalInputKind.PDF_DOCUMENT
            ext in IMAGE_EXTENSIONS -> UniversalInputKind.IMAGE_MEDIA
            ext in VIDEO_EXTENSIONS -> UniversalInputKind.VIDEO_MEDIA
            ext in AUDIO_EXTENSIONS -> UniversalInputKind.AUDIO_MEDIA
            ext in PYTHON_EXTENSIONS -> UniversalInputKind.PYTHON_APP
            ext in JS_TS_EXTENSIONS -> UniversalInputKind.JS_TS_APP
            ext in CSS_EXTENSIONS -> UniversalInputKind.CSS_PREVIEW_APP
            ext in C_CPP_EXTENSIONS -> UniversalInputKind.C_CPP_APP
            ext in GO_EXTENSIONS -> UniversalInputKind.GO_APP
            ext in RUST_EXTENSIONS -> UniversalInputKind.RUST_APP
            ext in CSHARP_EXTENSIONS -> UniversalInputKind.CSHARP_APP
            ext in PHP_EXTENSIONS -> UniversalInputKind.PHP_APP
            ext in RUBY_EXTENSIONS -> UniversalInputKind.RUBY_APP
            ext in DART_EXTENSIONS -> UniversalInputKind.DART_APP
            ext in SWIFT_EXTENSIONS -> UniversalInputKind.SWIFT_APP
            ext in LUA_EXTENSIONS -> UniversalInputKind.LUA_APP
            ext in SHELL_EXTENSIONS -> UniversalInputKind.SHELL_APP
            ext in R_EXTENSIONS -> UniversalInputKind.R_APP
            ext in PERL_EXTENSIONS -> UniversalInputKind.PERL_APP
            ext in SQL_EXTENSIONS -> UniversalInputKind.SQL_DATABASE_APP
            ext in MARKDOWN_EXTENSIONS -> UniversalInputKind.MARKDOWN_APP
            ext in DATA_EXTENSIONS -> UniversalInputKind.DATA_EXPLORER_APP
            ext in TEXT_EXTENSIONS -> UniversalInputKind.TEXT_DOCUMENT
            ext == "zip" -> UniversalInputKind.ANDROID_GRADLE_ZIP
            else -> UniversalInputKind.GENERIC_ANY_FILE
        }
        return UniversalDetectedSummary(
            kind = kind,
            suggestedAppName = base,
            suggestedPackageName = pkg,
            entryDetail = kind.displayTitle,
            detectedMimeType = guessMimeType(ext, ByteArray(0)),
            supportsCustomization = !kind.isResignPipeline
        )
    }

    private fun classifyZipArchive(
        zipFile: File,
        baseName: String,
        defaultPkg: String
    ): ClassificationResult {
        val entries = runCatching {
            ZipFile(zipFile).use { zf ->
                zf.entries().asSequence()
                    .filterNot { it.isDirectory }
                    .map { it.name.replace('\\', '/') }
                    .filterNot { it.startsWith("__MACOSX/") || it.contains("/__MACOSX/") }
                    .toList()
            }
        }.getOrDefault(emptyList())

        val hasGradle = entries.any {
            val n = it.substringAfterLast('/').lowercase(Locale.US)
            n == "settings.gradle" || n == "settings.gradle.kts" ||
                n == "build.gradle" || n == "build.gradle.kts"
        }
        if (hasGradle) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.ANDROID_GRADLE_ZIP,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Android Gradle project (${entries.size} entries)",
                    detectedMimeType = "application/zip",
                    supportsCustomization = false
                ),
                isZipContainer = true
            )
        }

        val hasManifest = entries.any {
            it.substringAfterLast('/').equals("AndroidManifest.xml", ignoreCase = true)
        }
        val hasCode = entries.any {
            val ext = it.substringAfterLast('.', "").lowercase(Locale.US)
            ext == "kt" || ext == "java"
        }
        if (hasManifest) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.ANDROID_ECLIPSE_ZIP,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Android project with AndroidManifest.xml (${entries.size} entries)",
                    detectedMimeType = "application/zip",
                    supportsCustomization = false
                ),
                isZipContainer = true
            )
        }

        val webInfo = detectWebArchiveInfo(zipFile, entries)
        if (webInfo != null) {
            val appName = webInfo.appName?.takeIf { it.isNotBlank() } ?: baseName
            val pkg = webInfo.packageName?.takeIf { isValidPackageName(it) } ?: buildSafePackageName(appName)
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.WEB_ARCHIVE_ZIP,
                    suggestedAppName = appName,
                    suggestedPackageName = pkg,
                    suggestedVersionName = webInfo.versionName?.takeIf { it.isNotBlank() } ?: "1.0.0",
                    entryDetail = "${webInfo.frameworkHint} (${webInfo.entryHtmlRelative})",
                    detectedMimeType = "application/zip",
                    hasDetectedIcon = webInfo.iconEntryName != null
                ),
                isZipContainer = true,
                webInfo = webInfo
            )
        }

        val pyCount = entries.count { it.substringAfterLast('.', "").lowercase(Locale.US) in PYTHON_EXTENSIONS }
        val jsTsCount = entries.count { it.substringAfterLast('.', "").lowercase(Locale.US) in JS_TS_EXTENSIONS }
        val cssCount = entries.count { it.substringAfterLast('.', "").lowercase(Locale.US) in CSS_EXTENSIONS }
        val sqlCount = entries.count { it.substringAfterLast('.', "").lowercase(Locale.US) in SQL_EXTENSIONS }

        // Multi-file Web coding ZIP containing CSS/JS/TS/JSX even with NO index.html!
        if (jsTsCount > 0 || cssCount > 0) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.WEB_ARCHIVE_ZIP,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Multi-file Web/JS/TS project ($jsTsCount scripts, $cssCount styles) — auto-linked HTML5 WebView app",
                    detectedMimeType = "application/zip"
                ),
                isZipContainer = true,
                webInfo = WebArchiveInfo(
                    webRootRelative = "",
                    entryHtmlRelative = "index.html",
                    appName = baseName,
                    versionName = "1.0.0",
                    packageName = defaultPkg,
                    iconEntryName = null,
                    frameworkHint = "Auto-Linked JS/CSS/TS Web Project"
                )
            )
        }

        // Multi-file Python project ZIP!
        if (pyCount > 0) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.PYTHON_APP,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Multi-file Python project ($pyCount .py file(s)) executed inside APK MiniPython engine",
                    detectedMimeType = "application/zip"
                ),
                isZipContainer = true
            )
        }

        // Multi-file SQL project ZIP!
        if (sqlCount > 0) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.SQL_DATABASE_APP,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "SQL project ($sqlCount .sql file(s)) executed on real Android SQLiteDatabase",
                    detectedMimeType = "application/zip"
                ),
                isZipContainer = true
            )
        }

        // Multi-file Top-20 coding ZIPs (PHP, C/C++, Go, Rust, C#, Ruby, Dart, Swift, Lua, Shell, R, Perl)
        val zipLangMatch = listOf(
            PHP_EXTENSIONS to UniversalInputKind.PHP_APP,
            C_CPP_EXTENSIONS to UniversalInputKind.C_CPP_APP,
            GO_EXTENSIONS to UniversalInputKind.GO_APP,
            RUST_EXTENSIONS to UniversalInputKind.RUST_APP,
            CSHARP_EXTENSIONS to UniversalInputKind.CSHARP_APP,
            RUBY_EXTENSIONS to UniversalInputKind.RUBY_APP,
            DART_EXTENSIONS to UniversalInputKind.DART_APP,
            SWIFT_EXTENSIONS to UniversalInputKind.SWIFT_APP,
            LUA_EXTENSIONS to UniversalInputKind.LUA_APP,
            SHELL_EXTENSIONS to UniversalInputKind.SHELL_APP,
            R_EXTENSIONS to UniversalInputKind.R_APP,
            PERL_EXTENSIONS to UniversalInputKind.PERL_APP
        ).firstOrNull { (exts, _) ->
            entries.any { it.substringAfterLast('.', "").lowercase(Locale.US) in exts }
        }
        if (zipLangMatch != null) {
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = zipLangMatch.second,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "${zipLangMatch.second.displayTitle} project (${entries.size} files)",
                    detectedMimeType = "application/zip"
                ),
                isZipContainer = true
            )
        }

        if (hasCode) {
            val ktCount = entries.count { it.endsWith(".kt", ignoreCase = true) }
            val javaCount = entries.count { it.endsWith(".java", ignoreCase = true) }
            return ClassificationResult(
                summary = UniversalDetectedSummary(
                    kind = UniversalInputKind.SOURCE_ONLY_ZIP,
                    suggestedAppName = baseName,
                    suggestedPackageName = defaultPkg,
                    entryDetail = "Source-only project ($ktCount .kt, $javaCount .java) — auto-generating Android scaffold",
                    detectedMimeType = "application/zip"
                ),
                isZipContainer = true
            )
        }

        return ClassificationResult(
            summary = UniversalDetectedSummary(
                kind = UniversalInputKind.ARCHIVE_GENERIC_ZIP,
                suggestedAppName = baseName,
                suggestedPackageName = defaultPkg,
                entryDetail = "ZIP archive (${entries.size} files) wrapped in native Embedded File Browser APK",
                detectedMimeType = "application/zip"
            ),
            isZipContainer = true
        )
    }

    private fun detectWebArchiveInfo(zipFile: File, entries: List<String>): WebArchiveInfo? {
        val htmlEntries = entries.filter {
            it.substringAfterLast('.', "").lowercase(Locale.US) in HTML_EXTENSIONS
        }
        if (htmlEntries.isEmpty()) return null

        // Prefer standard web dist roots first (React/Vite/Vue/Flutter/Cordova/Capacitor/PWA/WebGL).
        val preferredOrder = listOf(
            "index.html",
            "www/index.html",
            "dist/index.html",
            "build/web/index.html",
            "build/index.html",
            "public/index.html",
            "out/index.html",
            "web/index.html"
        )
        val entryHtml = preferredOrder.firstNotNullOfOrNull { suffix ->
            htmlEntries.filter {
                it.equals(suffix, ignoreCase = true) || it.endsWith("/$suffix", ignoreCase = true)
            }.minByOrNull { it.length }
        } ?: htmlEntries.firstOrNull {
            it.substringAfterLast('/').equals("index.html", ignoreCase = true)
        } ?: htmlEntries.minByOrNull { it.count { ch -> ch == '/' } * 1000 + it.length }
            ?: return null

        val webRoot = entryHtml.substringBeforeLast('/', "")
        val rootPrefix = if (webRoot.isEmpty()) "" else "$webRoot/"

        var appName: String? = null
        var versionName: String? = null
        var packageName: String? = null
        var iconEntry: String? = null
        var frameworkHint = "HTML5 / Web App"

        runCatching {
            ZipFile(zipFile).use { zf ->
                fun readEntryText(name: String): String? {
                    val e = zf.getEntry(name) ?: return null
                    if (e.size > 512 * 1024L) return null
                    return zf.getInputStream(e).bufferedReader(Charsets.UTF_8).use { it.readText() }
                }

                // Check framework markers
                val lowerSet = entries.map { it.lowercase(Locale.US) }.toSet()
                frameworkHint = when {
                    lowerSet.any { it.endsWith("flutter_bootstrap.js") || it.endsWith("flutter.js") } -> "Flutter Web App"
                    lowerSet.any { it.endsWith("config.xml") } -> "Cordova / PhoneGap App"
                    lowerSet.any { it.endsWith("capacitor.config.json") } -> "Capacitor Web App"
                    lowerSet.any { it.endsWith("unityloader.js") || it.endsWith(".loader.js") } -> "Unity WebGL Game"
                    lowerSet.any { it.endsWith(".pck") && it.endsWith(".wasm") || it.contains("godot") } -> "Godot HTML5 Game"
                    lowerSet.any { it.endsWith("manifest.json") || it.endsWith("manifest.webmanifest") } -> "Progressive Web App (PWA)"
                    lowerSet.any { it.contains("vite") || it.endsWith("dist/index.html") } -> "React / Vue / Vite Web App"
                    else -> "HTML5 / CSS / JS App"
                }

                // PWA manifest.json / manifest.webmanifest
                val manifestEntry = entries.firstOrNull {
                    it.equals("${rootPrefix}manifest.json", ignoreCase = true) ||
                        it.equals("${rootPrefix}manifest.webmanifest", ignoreCase = true) ||
                        it.substringAfterLast('/').equals("manifest.webmanifest", ignoreCase = true)
                }
                manifestEntry?.let { readEntryText(it) }?.let { jsonText ->
                    runCatching {
                        val obj = JSONObject(jsonText)
                        appName = obj.optString("name").takeIf { it.isNotBlank() }
                            ?: obj.optString("short_name").takeIf { it.isNotBlank() }
                        val icons = obj.optJSONArray("icons")
                        if (icons != null) {
                            var bestSize = -1
                            for (i in 0 until icons.length()) {
                                val ic = icons.optJSONObject(i) ?: continue
                                val src = ic.optString("src").removePrefix("./").removePrefix("/")
                                val sizes = ic.optString("sizes")
                                val sz = sizes.substringBefore('x').toIntOrNull() ?: 0
                                val candidate = entries.firstOrNull {
                                    it.equals("$rootPrefix$src", ignoreCase = true) ||
                                        it.equals(src, ignoreCase = true) ||
                                        it.endsWith("/$src", ignoreCase = true)
                                }
                                if (candidate != null && sz >= bestSize &&
                                    !candidate.endsWith(".svg", ignoreCase = true)
                                ) {
                                    bestSize = sz
                                    iconEntry = candidate
                                }
                            }
                        }
                    }
                }

                // Cordova config.xml
                val configXmlEntry = entries.firstOrNull {
                    it.substringAfterLast('/').equals("config.xml", ignoreCase = true)
                }
                configXmlEntry?.let { readEntryText(it) }?.let { xml ->
                    Regex("""\bid\s*=\s*["']([A-Za-z][A-Za-z0-9_.]+)["']""").find(xml)?.groupValues?.get(1)?.let {
                        if (isValidPackageName(it)) packageName = it
                    }
                    Regex("""\bversion\s*=\s*["']([^"']+)["']""").find(xml)?.groupValues?.get(1)?.let {
                        versionName = it
                    }
                    if (appName == null) {
                        Regex("""<name>\s*([^<]+?)\s*</name>""", RegexOption.IGNORE_CASE)
                            .find(xml)?.groupValues?.get(1)?.let { appName = it }
                    }
                }

                // package.json fallback
                val pkgJsonEntry = entries.firstOrNull {
                    it.substringAfterLast('/').equals("package.json", ignoreCase = true)
                }
                pkgJsonEntry?.let { readEntryText(it) }?.let { jsonText ->
                    runCatching {
                        val obj = JSONObject(jsonText)
                        if (appName == null) appName = obj.optString("displayName").takeIf { it.isNotBlank() }
                            ?: obj.optString("name").takeIf { it.isNotBlank() }
                        if (versionName == null) versionName = obj.optString("version").takeIf { it.isNotBlank() }
                    }
                }

                // HTML <title> fallback
                if (appName == null) {
                    readEntryText(entryHtml)?.let { html ->
                        appName = extractHtmlTitle(html)
                    }
                }

                // Icon image fallback
                if (iconEntry == null) {
                    iconEntry = entries.firstOrNull {
                        val n = it.substringAfterLast('/').lowercase(Locale.US)
                        n in setOf("icon.png", "app_icon.png", "apple-touch-icon.png", "logo.png", "favicon.png", "icon-512.png", "icon-192.png")
                    }
                }
            }
        }

        return WebArchiveInfo(
            webRootRelative = webRoot,
            entryHtmlRelative = entryHtml,
            appName = appName,
            versionName = versionName,
            packageName = packageName,
            iconEntryName = iconEntry,
            frameworkHint = frameworkHint
        )
    }

    fun inspectSingleCodeFile(ext: String, source: String): SingleCodeFileInfo {
        val isKotlin = ext.equals("kt", ignoreCase = true)
        val pkg = Regex("""(?m)^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)""")
            .find(source)?.groupValues?.get(1)
        val classMatch = Regex(
            """(?m)\bclass\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?:\([^)]*\))?\s*(?::|extends)\s*([A-Za-z0-9_.<>,\s]+)"""
        ).find(source)
        val entryClass = classMatch?.groupValues?.get(1)
        val superTypes = classMatch?.groupValues?.get(2).orEmpty()
        val extendsActivity = superTypes.contains("Activity")
        val composableName = if (isKotlin) {
            Regex("""@Composable\s+(?:private\s+|public\s+|internal\s+)?fun\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(\s*\)""")
                .find(source)?.groupValues?.get(1)
        } else null
        val hasMain = if (isKotlin) {
            Regex("""(?m)^\s*fun\s+main\s*\(""").containsMatchIn(source)
        } else {
            Regex("""public\s+static\s+void\s+main\s*\(""").containsMatchIn(source)
        }
        return SingleCodeFileInfo(
            language = if (isKotlin) "Kotlin" else "Java",
            packageName = pkg,
            entryClassName = entryClass,
            composableName = composableName,
            hasMainFunction = hasMain,
            extendsActivity = extendsActivity
        )
    }

    fun extractHtmlTitle(html: String): String? {
        val match = Regex("""<title[^>]*>\s*([^<]{1,80}?)\s*</title>""", RegexOption.IGNORE_CASE)
            .find(html) ?: return null
        return match.groupValues[1]
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .trim()
            .takeIf { it.isNotBlank() }
    }

    fun cleanDisplayTitle(fileName: String): String {
        val stem = fileName.substringAfterLast('/').substringAfterLast('\\')
            .substringBeforeLast('.')
            .replace(Regex("""[_-]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        return stem.take(30).ifBlank { "My App" }
    }

    fun buildSafePackageName(rawName: String): String {
        val slug = rawName.lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9]+"""), "")
            .let { if (it.isEmpty()) "myapp" else if (it[0].isDigit()) "app$it" else it }
            .take(24)
        return "com.zip2apk.app.$slug"
    }

    fun isValidPackageName(pkg: String): Boolean =
        Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$""").matches(pkg.trim())

    fun guessMimeType(ext: String, header: ByteArray): String = when (ext.lowercase(Locale.US)) {
        "apk" -> "application/vnd.android.package-archive"
        "pdf" -> "application/pdf"
        "html", "htm", "xhtml" -> "text/html"
        "txt", "log", "ini", "cfg", "conf", "env" -> "text/plain"
        "md", "markdown" -> "text/markdown"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "csv" -> "text/csv"
        "js", "mjs" -> "application/javascript"
        "css" -> "text/css"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "svg" -> "image/svg+xml"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg", "oga" -> "audio/ogg"
        "m4a" -> "audio/mp4"
        "flac" -> "audio/flac"
        "aac" -> "audio/aac"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "3gp" -> "video/3gpp"
        "zip" -> "application/zip"
        else -> when {
            isPdfMagic(header) -> "application/pdf"
            isPngMagic(header) -> "image/png"
            isJpegMagic(header) -> "image/jpeg"
            isZipMagic(header) -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    private fun looksLikeCompiledApk(file: File): Boolean = runCatching {
        ZipFile(file).use { zf ->
            val manifest = zf.getEntry("AndroidManifest.xml") ?: return false
            val head = ByteArray(4)
            val n = zf.getInputStream(manifest).use { it.read(head) }
            val isBinaryAxml = n >= 4 && head[0] == 0x03.toByte() && head[1] == 0x00.toByte()
            isBinaryAxml && zf.entries().asSequence().any { it.name.matches(Regex("""classes\d*\.dex""")) }
        }
    }.getOrDefault(false)

    private fun looksLikeAab(file: File): Boolean = runCatching {
        ZipFile(file).use { zf ->
            zf.getEntry("BundleConfig.pb") != null && zf.getEntry("base/manifest/AndroidManifest.xml") != null
        }
    }.getOrDefault(false)

    private fun looksLikeSplitBundle(file: File): Boolean = runCatching {
        ZipFile(file).use { zf ->
            val apkNames = zf.entries().asSequence()
                .filterNot { it.isDirectory }
                .map { it.name.lowercase(Locale.US) }
                .filter { it.endsWith(".apk") }
                .toList()
            apkNames.size >= 2 || apkNames.any { it.endsWith("base.apk") }
        }
    }.getOrDefault(false)

    private fun countZipApkEntries(file: File): Int = runCatching {
        ZipFile(file).use { zf ->
            zf.entries().asSequence().count { !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true) }
        }
    }.getOrDefault(0)

    private fun readHeaderBytes(file: File, maxLen: Int): ByteArray = runCatching {
        FileInputStream(file).use { inp ->
            val buf = ByteArray(maxLen)
            val read = inp.read(buf)
            if (read <= 0) ByteArray(0) else buf.copyOf(read)
        }
    }.getOrDefault(ByteArray(0))

    fun isZipMagic(b: ByteArray): Boolean = b.size >= 4 &&
        b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() &&
        ((b[2] == 0x03.toByte() && b[3] == 0x04.toByte()) ||
            (b[2] == 0x05.toByte() && b[3] == 0x06.toByte()) ||
            (b[2] == 0x07.toByte() && b[3] == 0x08.toByte()))

    private fun isPdfMagic(b: ByteArray): Boolean =
        b.size >= 5 && b[0] == '%'.code.toByte() && b[1] == 'P'.code.toByte() &&
            b[2] == 'D'.code.toByte() && b[3] == 'F'.code.toByte() && b[4] == '-'.code.toByte()

    private fun isPngMagic(b: ByteArray): Boolean =
        b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()

    private fun isJpegMagic(b: ByteArray): Boolean =
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()

    private fun isImageMagic(b: ByteArray): Boolean =
        isPngMagic(b) || isJpegMagic(b) ||
            (b.size >= 6 && String(b, 0, 4, Charsets.US_ASCII) == "GIF8") ||
            (b.size >= 12 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF" && String(b, 8, 4, Charsets.US_ASCII) == "WEBP") ||
            (b.size >= 2 && b[0] == 'B'.code.toByte() && b[1] == 'M'.code.toByte())

    private fun isVideoMagic(b: ByteArray): Boolean =
        (b.size >= 12 && String(b, 4, 4, Charsets.US_ASCII) == "ftyp") ||
            (b.size >= 4 && b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() && b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte())

    private fun isAudioMagic(b: ByteArray): Boolean =
        (b.size >= 3 && String(b, 0, 3, Charsets.US_ASCII) == "ID3") ||
            (b.size >= 4 && String(b, 0, 4, Charsets.US_ASCII) == "OggS") ||
            (b.size >= 4 && String(b, 0, 4, Charsets.US_ASCII) == "fLaC") ||
            (b.size >= 12 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF" && String(b, 8, 4, Charsets.US_ASCII) == "WAVE")

    private fun looksLikeHtml(b: ByteArray): Boolean {
        if (b.isEmpty()) return false
        val s = String(b, Charsets.UTF_8).trimStart().lowercase(Locale.US)
        return s.startsWith("<!doctype html") || s.startsWith("<html")
    }

    private fun looksLikePlainText(b: ByteArray): Boolean {
        if (b.isEmpty()) return false
        var controlCount = 0
        for (byte in b) {
            val v = byte.toInt() and 0xFF
            if (v == 0) return false
            if (v < 0x09 || (v in 0x0E..0x1F)) controlCount++
        }
        return controlCount == 0
    }
}
