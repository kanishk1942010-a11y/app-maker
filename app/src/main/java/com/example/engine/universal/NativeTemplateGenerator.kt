package com.example.engine.universal

import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
import com.example.model.UniversalAppConfig
import com.example.model.UniversalInputKind
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Synthesizes a complete, real, compilable Android Gradle project from ANY non-Gradle input file
 * (Web/HTML5/PWA/React/Vue/Vite, single .kt/.java, source-only ZIP, PDF, text/code, image/SVG,
 * audio, video, generic ZIP, or any arbitrary file) so it compiles natively through the real
 * 11-stage on-device pipeline (AAPT2 -> ECJ/K2JVMCompiler -> D8/R8 -> zipalign -> apksig).
 */
class NativeTemplateGenerator {

    data class GeneratedProject(
        val projectRoot: File,
        val projectInfo: DetectedProjectInfo,
        val effectiveAppName: String,
        val effectivePackageName: String,
        val autoFixNotes: List<String> = emptyList()
    )

    fun generateFromInput(
        inputFile: File,
        originalDisplayName: String,
        extractedZipRoot: File?,
        classification: UniversalInputDetector.ClassificationResult,
        userConfig: UniversalAppConfig,
        outputProjectDir: File,
        customIconBytes: ByteArray? = null
    ): GeneratedProject {
        outputProjectDir.deleteRecursively()
        outputProjectDir.mkdirs()

        val summary = classification.summary
        val appName = userConfig.appName.trim().ifBlank { summary.suggestedAppName }.take(40).ifBlank { "My App" }
        val pkgName = userConfig.packageName.trim()
            .takeIf { UniversalInputDetector.isValidPackageName(it) }
            ?: summary.suggestedPackageName
        val versionName = userConfig.versionName.trim().ifBlank { summary.suggestedVersionName }
        val versionCode = userConfig.versionCode.coerceAtLeast(1)
        val minSdk = userConfig.minSdk.coerceIn(21, 35)
        val targetSdk = userConfig.targetSdk.coerceIn(minSdk, 36)

        val appModuleDir = File(outputProjectDir, "app").apply { mkdirs() }
        val mainDir = File(appModuleDir, "src/main").apply { mkdirs() }
        val resDir = File(mainDir, "res").apply { mkdirs() }
        val assetsDir = File(mainDir, "assets").apply { mkdirs() }
        val javaPkgDir = File(mainDir, "java/${pkgName.replace('.', '/')}").apply { mkdirs() }
        val kotlinPkgDir = File(mainDir, "kotlin/${pkgName.replace('.', '/')}")

        val permissions = linkedSetOf<String>()
        if (userConfig.requestInternet && summary.kind.usesWebViewTemplate) {
            permissions.add("android.permission.INTERNET")
            permissions.add("android.permission.ACCESS_NETWORK_STATE")
        }
        if (userConfig.requestCamera) permissions.add("android.permission.CAMERA")
        if (userConfig.requestMicrophone) permissions.add("android.permission.RECORD_AUDIO")
        if (userConfig.requestLocation) {
            permissions.add("android.permission.ACCESS_FINE_LOCATION")
            permissions.add("android.permission.ACCESS_COARSE_LOCATION")
        }
        if (userConfig.requestVibrate) permissions.add("android.permission.VIBRATE")
        if (userConfig.requestWakeLock) permissions.add("android.permission.WAKE_LOCK")

        var resolvedLauncherActivity = "$pkgName.MainActivity"
        var usesCompose = false
        var iconBytesToUse = customIconBytes
        var projectType = ProjectType.NATIVE_VIEWER_APP
        val extraDeps = mutableListOf<String>()
        val autoFixNotes = mutableListOf<String>()

        when (summary.kind) {
            UniversalInputKind.WEB_ARCHIVE_ZIP -> {
                projectType = ProjectType.WEB_NATIVE_WRAPPER
                val webInfo = classification.webInfo
                val wwwTarget = File(assetsDir, "www").apply { mkdirs() }
                if (extractedZipRoot != null && webInfo != null) {
                    val webSourceRoot = if (webInfo.webRootRelative.isBlank()) {
                        extractedZipRoot
                    } else {
                        File(extractedZipRoot, webInfo.webRootRelative)
                    }
                    if (webSourceRoot.isDirectory) {
                        webSourceRoot.copyRecursively(wwwTarget, overwrite = true)
                    } else {
                        extractedZipRoot.copyRecursively(wwwTarget, overwrite = true)
                    }
                    if (iconBytesToUse == null && webInfo.iconEntryName != null) {
                        iconBytesToUse = runCatching {
                            ZipFile(inputFile).use { zf ->
                                zf.getEntry(webInfo.iconEntryName)?.let { zf.getInputStream(it).readBytes() }
                            }
                        }.getOrNull()
                    }
                    val relEntry = if (webInfo.webRootRelative.isBlank()) {
                        webInfo.entryHtmlRelative
                    } else {
                        webInfo.entryHtmlRelative.removePrefix("${webInfo.webRootRelative}/")
                    }
                    val targetEntryFile = File(wwwTarget, relEntry)
                    if (!targetEntryFile.isFile) {
                        val allRel = wwwTarget.walkTopDown().filter { it.isFile }
                            .map { it.relativeTo(wwwTarget).invariantSeparatorsPath }
                            .sorted()
                            .toList()
                        val cssFiles = allRel.filter { it.endsWith(".css", true) || it.endsWith(".scss", true) }
                        val jsFiles = allRel.filter {
                            val l = it.lowercase()
                            l.endsWith(".js") || l.endsWith(".mjs") || l.endsWith(".cjs") ||
                                l.endsWith(".ts") || l.endsWith(".jsx") || l.endsWith(".tsx")
                        }
                        targetEntryFile.parentFile?.mkdirs()
                        targetEntryFile.writeText(
                            CodingRuntimeTemplates.buildAutoLinkedWebIndexHtml(appName, cssFiles, jsFiles),
                            Charsets.UTF_8
                        )
                    }
                    File(javaPkgDir, "MainActivity.java").writeText(
                        NativeTemplateSources.webViewActivityJava(pkgName, "www/$relEntry", userConfig)
                    )
                } else {
                    File(wwwTarget, "index.html").writeText("<html><body><h2>Missing web assets</h2></body></html>")
                    File(javaPkgDir, "MainActivity.java").writeText(
                        NativeTemplateSources.webViewActivityJava(pkgName, "www/index.html", userConfig)
                    )
                }
            }

            UniversalInputKind.SINGLE_HTML -> {
                projectType = ProjectType.WEB_NATIVE_WRAPPER
                val wwwTarget = File(assetsDir, "www").apply { mkdirs() }
                val rawHtml = runCatching { inputFile.readText(Charsets.UTF_8) }.getOrDefault("")
                val fixed = AutoFixAndFallbackEngine.autoFixText(originalDisplayName, rawHtml, pkgName)
                autoFixNotes.addAll(fixed.fixesApplied)
                autoFixNotes.addAll(fixed.warnings)
                File(wwwTarget, "index.html").writeText(fixed.fixedText, Charsets.UTF_8)
                File(javaPkgDir, "MainActivity.java").writeText(
                    NativeTemplateSources.webViewActivityJava(pkgName, "www/index.html", userConfig)
                )
            }

            UniversalInputKind.SINGLE_KOTLIN_OR_JAVA -> {
                projectType = ProjectType.SOURCE_SYNTHESIZED_ANDROID
                val codeInfo = classification.codeInfo
                val isKt = originalDisplayName.endsWith(".kt", ignoreCase = true)
                val rawSource = inputFile.readText(Charsets.UTF_8)
                val safeFileName = originalDisplayName.substringAfterLast('/').replace(Regex("""[^A-Za-z0-9._-]"""), "_")

                if (codeInfo?.extendsActivity == true && !codeInfo.entryClassName.isNullOrBlank()) {
                    val srcPkg = codeInfo.packageName ?: pkgName
                    val targetDir = File(mainDir, "${if (isKt) "kotlin" else "java"}/${srcPkg.replace('.', '/')}").apply { mkdirs() }
                    val finalSource = if (codeInfo.packageName == null) "package $srcPkg;\n$rawSource" else rawSource
                    File(targetDir, safeFileName).writeText(finalSource)
                    resolvedLauncherActivity = "$srcPkg.${codeInfo.entryClassName}"
                } else if (isKt && codeInfo?.composableName != null) {
                    usesCompose = true
                    kotlinPkgDir.mkdirs()
                    val srcPkg = codeInfo.packageName ?: pkgName
                    val targetDir = File(mainDir, "kotlin/${srcPkg.replace('.', '/')}").apply { mkdirs() }
                    val finalSource = if (codeInfo.packageName == null) "package $srcPkg\n$rawSource" else rawSource
                    File(targetDir, safeFileName).writeText(finalSource)
                    val callExpr = if (srcPkg == pkgName) "${codeInfo.composableName}()" else "$srcPkg.${codeInfo.composableName}()"
                    File(kotlinPkgDir, "MainActivity.kt").writeText(
                        """package $pkgName

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface {
                    $callExpr
                }
            }
        }
    }
}
"""
                    )
                    extraDeps.addAll(
                        listOf(
                            "androidx.activity:activity-compose:1.9.3",
                            "androidx.compose.material3:material3:1.3.1",
                            "androidx.compose.runtime:runtime:1.7.6",
                            "androidx.compose.ui:ui:1.7.6"
                        )
                    )
                } else if (codeInfo?.hasMainFunction == true) {
                    val srcPkg = codeInfo.packageName ?: pkgName
                    val targetDir = File(mainDir, "${if (isKt) "kotlin" else "java"}/${srcPkg.replace('.', '/')}").apply { mkdirs() }
                    val finalSource = if (codeInfo.packageName == null) {
                        if (isKt) "package $srcPkg\n$rawSource" else "package $srcPkg;\n$rawSource"
                    } else rawSource
                    File(targetDir, safeFileName).writeText(finalSource)
                    val invokeExpr = if (isKt) {
                        val fileKtClass = "${safeFileName.removeSuffix(".kt").replaceFirstChar { it.uppercaseChar() }}Kt"
                        "$srcPkg.$fileKtClass.main();"
                    } else {
                        val javaClass = codeInfo.entryClassName ?: safeFileName.removeSuffix(".java")
                        "$srcPkg.$javaClass.main(new String[0]);"
                    }
                    File(javaPkgDir, "MainActivity.java").writeText(
                        NativeTemplateSources.consoleRunnerActivityJava(pkgName, appName, invokeExpr)
                    )
                } else {
                    // Fallback: display source file natively in reader so it still produces a useful APK.
                    val contentDir = File(assetsDir, "content").apply { mkdirs() }
                    inputFile.copyTo(File(contentDir, safeFileName), overwrite = true)
                    File(javaPkgDir, "MainActivity.java").writeText(
                        NativeTemplateSources.textReaderActivityJava(pkgName, appName, safeFileName, userConfig.darkTheme)
                    )
                }
            }

            UniversalInputKind.SOURCE_ONLY_ZIP -> {
                projectType = ProjectType.SOURCE_SYNTHESIZED_ANDROID
                val srcRoot = extractedZipRoot ?: error("Missing extracted source directory")
                var foundActivityClass: String? = null
                srcRoot.walkTopDown().filter { it.isFile }.forEach { f ->
                    val ext = f.extension.lowercase()
                    when {
                        ext == "kt" || ext == "java" -> {
                            val text = runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
                            val pkg = Regex("""(?m)^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)""").find(text)?.groupValues?.get(1) ?: pkgName
                            val destDir = File(mainDir, "${if (ext == "kt") "kotlin" else "java"}/${pkg.replace('.', '/')}").apply { mkdirs() }
                            val patched = if (Regex("""(?m)^\s*package\s+""").containsMatchIn(text)) text
                            else if (ext == "kt") "package $pkg\n$text" else "package $pkg;\n$text"
                            File(destDir, f.name).writeText(patched)
                            if (foundActivityClass == null) {
                                val m = Regex("""(?m)\bclass\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?:\([^)]*\))?\s*(?::|extends)\s*[^{]*Activity""").find(text)
                                if (m != null) foundActivityClass = "$pkg.${m.groupValues[1]}"
                            }
                        }
                        f.path.contains("${File.separator}res${File.separator}") -> {
                            val rel = f.path.substringAfter("${File.separator}res${File.separator}")
                            File(resDir, rel).apply { parentFile?.mkdirs(); f.copyTo(this, overwrite = true) }
                        }
                        f.path.contains("${File.separator}assets${File.separator}") -> {
                            val rel = f.path.substringAfter("${File.separator}assets${File.separator}")
                            File(assetsDir, rel).apply { parentFile?.mkdirs(); f.copyTo(this, overwrite = true) }
                        }
                    }
                }
                if (foundActivityClass != null) {
                    resolvedLauncherActivity = foundActivityClass!!
                } else {
                    File(javaPkgDir, "MainActivity.java").writeText(
                        NativeTemplateSources.genericFileVaultActivityJava(
                            pkgName, appName, originalDisplayName, "application/zip",
                            inputFile.length(), sha256Of(inputFile)
                        )
                    )
                    val embDir = File(assetsDir, "embedded").apply { mkdirs() }
                    inputFile.copyTo(File(embDir, sanitizeAssetFileName(originalDisplayName)), overwrite = true)
                }
            }

            UniversalInputKind.PDF_DOCUMENT -> {
                val safeName = sanitizeAssetFileName(originalDisplayName)
                val contentDir = File(assetsDir, "content").apply { mkdirs() }
                inputFile.copyTo(File(contentDir, safeName), overwrite = true)
                File(javaPkgDir, "MainActivity.java").writeText(
                    NativeTemplateSources.pdfReaderActivityJava(pkgName, appName, safeName)
                )
            }

            UniversalInputKind.PYTHON_APP -> {
                projectType = ProjectType.SOURCE_SYNTHESIZED_ANDROID
                val pyDir = File(assetsDir, "py").apply { mkdirs() }
                val entryRel: String
                if (extractedZipRoot != null && extractedZipRoot.isDirectory) {
                    val pyFiles = extractedZipRoot.walkTopDown()
                        .filter { it.isFile && it.extension.equals("py", ignoreCase = true) }
                        .sortedBy { it.relativeTo(extractedZipRoot).invariantSeparatorsPath }
                        .toList()
                    pyFiles.forEach { f ->
                        val rel = f.relativeTo(extractedZipRoot).invariantSeparatorsPath
                        val dst = File(pyDir, rel)
                        dst.parentFile?.mkdirs()
                        f.copyTo(dst, overwrite = true)
                    }
                    val chosen = pyFiles.firstOrNull { it.name.equals("main.py", true) }
                        ?: pyFiles.firstOrNull { it.name.equals("app.py", true) }
                        ?: pyFiles.firstOrNull { it.name.equals("run.py", true) }
                        ?: pyFiles.firstOrNull()
                    entryRel = chosen?.relativeTo(extractedZipRoot)?.invariantSeparatorsPath ?: "main.py"
                    if (pyFiles.isEmpty()) {
                        File(pyDir, "main.py").writeText("print('No .py files found')\n", Charsets.UTF_8)
                    }
                } else {
                    val safeName = sanitizeAssetFileName(originalDisplayName).let {
                        if (it.endsWith(".py", true)) it else "$it.py"
                    }
                    inputFile.copyTo(File(pyDir, safeName), overwrite = true)
                    entryRel = safeName
                }
                File(javaPkgDir, "MiniPythonEngine.java").writeText(
                    MiniPythonSources.miniPythonEngineJava(pkgName),
                    Charsets.UTF_8
                )
                File(javaPkgDir, "MainActivity.java").writeText(
                    MiniPythonSources.pythonRunnerActivityJava(pkgName, appName, "py/$entryRel"),
                    Charsets.UTF_8
                )
            }

            UniversalInputKind.JS_TS_APP -> {
                projectType = ProjectType.WEB_NATIVE_WRAPPER
                val wwwTarget = File(assetsDir, "www").apply { mkdirs() }
                val rawCode = runCatching { inputFile.readText(Charsets.UTF_8) }.getOrDefault("")
                val ext = originalDisplayName.substringAfterLast('.', "js").lowercase()
                File(wwwTarget, "index.html").writeText(
                    CodingRuntimeTemplates.buildJsTsRunnerHtml(appName, rawCode, ext, userConfig.darkTheme),
                    Charsets.UTF_8
                )
                File(javaPkgDir, "MainActivity.java").writeText(
                    NativeTemplateSources.webViewActivityJava(pkgName, "www/index.html", userConfig)
                )
            }

            UniversalInputKind.SQL_DATABASE_APP -> {
                projectType = ProjectType.SOURCE_SYNTHESIZED_ANDROID
                val sqlDir = File(assetsDir, "sql").apply { mkdirs() }
                val assetPaths = mutableListOf<String>()
                if (extractedZipRoot != null && extractedZipRoot.isDirectory) {
                    val sqlFiles = extractedZipRoot.walkTopDown()
                        .filter { it.isFile && it.extension.equals("sql", ignoreCase = true) }
                        .sortedBy { it.relativeTo(extractedZipRoot).invariantSeparatorsPath }
                        .toList()
                    sqlFiles.forEach { f ->
                        val rel = f.relativeTo(extractedZipRoot).invariantSeparatorsPath
                        val dst = File(sqlDir, rel)
                        dst.parentFile?.mkdirs()
                        f.copyTo(dst, overwrite = true)
                        assetPaths.add("sql/$rel")
                    }
                } else {
                    val safeName = sanitizeAssetFileName(originalDisplayName).let {
                        if (it.endsWith(".sql", true)) it else "$it.sql"
                    }
                    inputFile.copyTo(File(sqlDir, safeName), overwrite = true)
                    assetPaths.add("sql/$safeName")
                }
                File(javaPkgDir, "MainActivity.java").writeText(
                    CodingRuntimeTemplates.sqlDatabaseActivityJava(pkgName, appName, assetPaths),
                    Charsets.UTF_8
                )
            }

            UniversalInputKind.MARKDOWN_APP -> {
                projectType = ProjectType.WEB_NATIVE_WRAPPER
                val wwwTarget = File(assetsDir, "www").apply { mkdirs() }
                val md = runCatching { inputFile.readText(Charsets.UTF_8) }.getOrDefault("")
                File(wwwTarget, "index.html").writeText(
                    CodingRuntimeTemplates.markdownToHtml(appName, md, userConfig.darkTheme),
                    Charsets.UTF_8
                )
                File(javaPkgDir, "MainActivity.java").writeText(
                    NativeTemplateSources.webViewActivityJava(pkgName, "www/index.html", userConfig)
                )
            }

            UniversalInputKind.CSS_PREVIEW_APP -> {
                projectType = ProjectType.WEB_NATIVE_WRAPPER
                val wwwTarget = File(assetsDir, "www").apply { mkdirs() }
                val rawCss = runCatching { inputFile.readText(Charsets.UTF_8) }.getOrDefault("")
                val fixed = AutoFixAndFallbackEngine.autoFixText(originalDisplayName, rawCss, pkgName)
                autoFixNotes.addAll(fixed.fixesApplied)
                autoFixNotes.addAll(fixed.warnings)
                File(wwwTarget, "index.html").writeText(
                    CodingRuntimeTemplates.buildCssPreviewHtml(appName, fixed.fixedText, userConfig.darkTheme),
                    Charsets.UTF_8
                )
                File(javaPkgDir, "MainActivity.java").writeText(
                    NativeTemplateSources.webViewActivityJava(pkgName, "www/index.html", userConfig)
                )
            }

            UniversalInputKind.C_CPP_APP,
            UniversalInputKind.GO_APP,
            UniversalInputKind.RUST_APP,
            UniversalInputKind.CSHARP_APP,
            UniversalInputKind.PHP_APP,
            UniversalInputKind.RUBY_APP,
            UniversalInputKind.DART_APP,
            UniversalInputKind.SWIFT_APP,
            UniversalInputKind.LUA_APP,
            UniversalInputKind.SHELL_APP,
            UniversalInputKind.R_APP,
            UniversalInputKind.PERL_APP -> {
                projectType = if (summary.kind == UniversalInputKind.PHP_APP) {
                    ProjectType.WEB_NATIVE_WRAPPER
                } else {
                    ProjectType.SOURCE_SYNTHESIZED_ANDROID
                }
                val isCLike = summary.kind in setOf(
                    UniversalInputKind.C_CPP_APP,
                    UniversalInputKind.GO_APP,
                    UniversalInputKind.RUST_APP,
                    UniversalInputKind.CSHARP_APP,
                    UniversalInputKind.PHP_APP,
                    UniversalInputKind.DART_APP,
                    UniversalInputKind.SWIFT_APP
                )
                val extLower = originalDisplayName.substringAfterLast('.', "").lowercase()
                val langId = when (summary.kind) {
                    UniversalInputKind.C_CPP_APP -> if (extLower in setOf("cpp", "cc", "cxx", "hpp")) "cpp" else "c"
                    UniversalInputKind.GO_APP -> "go"
                    UniversalInputKind.RUST_APP -> "rust"
                    UniversalInputKind.CSHARP_APP -> "csharp"
                    UniversalInputKind.PHP_APP -> "php"
                    UniversalInputKind.RUBY_APP -> "ruby"
                    UniversalInputKind.DART_APP -> "dart"
                    UniversalInputKind.SWIFT_APP -> "swift"
                    UniversalInputKind.LUA_APP -> "lua"
                    UniversalInputKind.SHELL_APP -> "shell"
                    UniversalInputKind.R_APP -> "r"
                    UniversalInputKind.PERL_APP -> "perl"
                    else -> "c"
                }
                val langDisplay = summary.kind.badgeLabel
                val codeDir = File(assetsDir, "code").apply { mkdirs() }
                val entryRel: String
                if (extractedZipRoot != null && extractedZipRoot.isDirectory) {
                    val allFiles = extractedZipRoot.walkTopDown().filter { it.isFile }.toList()
                    allFiles.forEach { f ->
                        val rel = f.relativeTo(extractedZipRoot).invariantSeparatorsPath
                        val dst = File(codeDir, rel)
                        dst.parentFile?.mkdirs()
                        if (f.length() < 512_000L && f.extension.lowercase() in setOf(
                                "c", "cpp", "cc", "cxx", "h", "hpp", "go", "rs", "cs", "php",
                                "rb", "dart", "swift", "lua", "sh", "bash", "zsh", "r", "pl", "pm"
                            )
                        ) {
                            val raw = runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
                            val fx = AutoFixAndFallbackEngine.autoFixText(f.name, raw, pkgName)
                            autoFixNotes.addAll(fx.fixesApplied)
                            autoFixNotes.addAll(fx.warnings)
                            dst.writeText(fx.fixedText, Charsets.UTF_8)
                        } else {
                            f.copyTo(dst, overwrite = true)
                        }
                    }
                    val chosen = allFiles.firstOrNull {
                        val n = it.nameWithoutExtension.lowercase()
                        n == "main" || n == "index" || n == "app" || n == "program"
                    } ?: allFiles.firstOrNull()
                    entryRel = chosen?.relativeTo(extractedZipRoot)?.invariantSeparatorsPath ?: "main.$extLower"
                } else {
                    val safeName = sanitizeAssetFileName(originalDisplayName)
                    val raw = runCatching { inputFile.readText(Charsets.UTF_8) }.getOrDefault("")
                    val fx = AutoFixAndFallbackEngine.autoFixText(safeName, raw, pkgName)
                    autoFixNotes.addAll(fx.fixesApplied)
                    autoFixNotes.addAll(fx.warnings)
                    File(codeDir, safeName).writeText(fx.fixedText, Charsets.UTF_8)
                    entryRel = safeName
                }

                File(javaPkgDir, "PolyglotRuntime.java").writeText(
                    PolyglotCoreSources.polyglotRuntimeJava(pkgName),
                    Charsets.UTF_8
                )
                val engineClass = if (isCLike) {
                    File(javaPkgDir, "CLikeEngine.java").writeText(
                        CLikeRuntimeSources.cLikeEngineJava(pkgName),
                        Charsets.UTF_8
                    )
                    "CLikeEngine"
                } else {
                    File(javaPkgDir, "ScriptingEngine.java").writeText(
                        ScriptingRuntimeSources.scriptingEngineJava(pkgName),
                        Charsets.UTF_8
                    )
                    "ScriptingEngine"
                }
                File(javaPkgDir, "MainActivity.java").writeText(
                    PolyglotCoreSources.polyglotRunnerActivityJava(
                        pkg = pkgName,
                        appName = appName,
                        langId = langId,
                        langDisplay = langDisplay,
                        entryAssetPath = "code/$entryRel",
                        engineClassName = engineClass,
                        autoFixNotes = autoFixNotes,
                        preferWebOutput = summary.kind == UniversalInputKind.PHP_APP
                    ),
                    Charsets.UTF_8
                )
            }

            UniversalInputKind.DATA_EXPLORER_APP -> {
                val safeName = sanitizeAssetFileName(originalDisplayName)
                val contentDir = File(assetsDir, "content").apply { mkdirs() }
                val isJson = safeName.endsWith(".json", ignoreCase = true)
                if (isJson) {
                    val raw = runCatching { inputFile.readText(Charsets.UTF_8) }.getOrDefault("")
                    val fx = AutoFixAndFallbackEngine.autoFixText(safeName, raw, pkgName)
                    autoFixNotes.addAll(fx.fixesApplied)
                    autoFixNotes.addAll(fx.warnings)
                    File(contentDir, safeName).writeText(fx.fixedText, Charsets.UTF_8)
                } else {
                    inputFile.copyTo(File(contentDir, safeName), overwrite = true)
                }
                File(javaPkgDir, "MainActivity.java").writeText(
                    CodingRuntimeTemplates.dataExplorerActivityJava(pkgName, appName, safeName, isJson),
                    Charsets.UTF_8
                )
            }

            UniversalInputKind.TEXT_DOCUMENT -> {
                val safeName = sanitizeAssetFileName(originalDisplayName)
                val contentDir = File(assetsDir, "content").apply { mkdirs() }
                inputFile.copyTo(File(contentDir, safeName), overwrite = true)
                File(javaPkgDir, "MainActivity.java").writeText(
                    NativeTemplateSources.textReaderActivityJava(pkgName, appName, safeName, userConfig.darkTheme)
                )
            }

            UniversalInputKind.IMAGE_MEDIA -> {
                val safeName = sanitizeAssetFileName(originalDisplayName)
                val isSvg = safeName.endsWith(".svg", ignoreCase = true)
                val contentDir = File(assetsDir, "content").apply { mkdirs() }
                inputFile.copyTo(File(contentDir, safeName), overwrite = true)
                if (iconBytesToUse == null && !isSvg && inputFile.length() < 12 * 1024 * 1024L) {
                    iconBytesToUse = runCatching { inputFile.readBytes() }.getOrNull()
                }
                File(javaPkgDir, "MainActivity.java").writeText(
                    NativeTemplateSources.imageViewerActivityJava(pkgName, appName, safeName, summary.detectedMimeType, isSvg)
                )
            }

            UniversalInputKind.AUDIO_MEDIA -> {
                val safeName = sanitizeAssetFileName(originalDisplayName)
                val contentDir = File(assetsDir, "content").apply { mkdirs() }
                inputFile.copyTo(File(contentDir, safeName), overwrite = true)
                File(javaPkgDir, "MainActivity.java").writeText(
                    NativeTemplateSources.mediaPlayerActivityJava(pkgName, appName, safeName, summary.detectedMimeType, isVideo = false)
                )
            }

            UniversalInputKind.VIDEO_MEDIA -> {
                val safeName = sanitizeAssetFileName(originalDisplayName)
                val contentDir = File(assetsDir, "content").apply { mkdirs() }
                inputFile.copyTo(File(contentDir, safeName), overwrite = true)
                File(javaPkgDir, "MainActivity.java").writeText(
                    NativeTemplateSources.mediaPlayerActivityJava(pkgName, appName, safeName, summary.detectedMimeType, isVideo = true)
                )
            }

            UniversalInputKind.ARCHIVE_GENERIC_ZIP -> {
                val bundleDir = File(assetsDir, "bundle").apply { mkdirs() }
                val entriesList = mutableListOf<String>()
                if (extractedZipRoot != null && extractedZipRoot.isDirectory) {
                    extractedZipRoot.walkTopDown().filter { it.isFile }.take(300).forEach { f ->
                        val rel = f.relativeTo(extractedZipRoot).invariantSeparatorsPath
                        val dst = File(bundleDir, rel)
                        dst.parentFile?.mkdirs()
                        f.copyTo(dst, overwrite = true)
                        entriesList.add(rel)
                    }
                }
                File(javaPkgDir, "MainActivity.java").writeText(
                    NativeTemplateSources.archiveBrowserActivityJava(pkgName, appName, entriesList)
                )
            }

            else -> {
                val safeName = sanitizeAssetFileName(originalDisplayName)
                val embDir = File(assetsDir, "embedded").apply { mkdirs() }
                inputFile.copyTo(File(embDir, safeName), overwrite = true)
                File(javaPkgDir, "MainActivity.java").writeText(
                    NativeTemplateSources.genericFileVaultActivityJava(
                        pkgName, appName, safeName, summary.detectedMimeType,
                        inputFile.length(), sha256Of(inputFile)
                    )
                )
            }
        }

        // Always emit zero-dependency ExportProvider for safe Share / Open With on API 24-36+.
        File(javaPkgDir, "ExportProvider.java").writeText(
            NativeTemplateSources.exportProviderJava(pkgName)
        )

        // Generate real multi-density PNG launcher icons (+ adaptive XML for monograms).
        AndroidIconGenerator.generateLauncherIcons(
            resDir = resDir,
            appName = appName,
            sourceImageBytes = iconBytesToUse
        )

        // Generate strings.xml and theme.xml.
        val valuesDir = File(resDir, "values").apply { mkdirs() }
        val escapedAppName = escapeXml(appName)
        File(valuesDir, "strings.xml").writeText(
            """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">$escapedAppName</string>
</resources>
"""
        )
        val themeParent = if (userConfig.darkTheme) {
            "android:Theme.Material.NoActionBar"
        } else {
            "android:Theme.Material.Light.NoActionBar"
        }
        File(valuesDir, "styles.xml").writeText(
            """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <style name="AppTheme" parent="$themeParent" />
</resources>
"""
        )

        // Generate AndroidManifest.xml.
        val permXml = permissions.joinToString("\n") {
            """    <uses-permission android:name="$it" />"""
        }
        val orientationAttr = userConfig.orientation.manifestValue
        File(mainDir, "AndroidManifest.xml").writeText(
            """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="$pkgName"
    android:versionCode="$versionCode"
    android:versionName="${escapeXml(versionName)}">

    <uses-sdk android:minSdkVersion="$minSdk" android:targetSdkVersion="$targetSdk" />
$permXml

    <application
        android:allowBackup="true"
        android:hardwareAccelerated="true"
        android:icon="@mipmap/ic_launcher"
        android:label="@string/app_name"
        android:roundIcon="@mipmap/ic_launcher_round"
        android:supportsRtl="true"
        android:theme="@style/AppTheme"
        android:usesCleartextTraffic="true">
        <activity
            android:name="$resolvedLauncherActivity"
            android:configChanges="orientation|screenSize|keyboardHidden|smallestScreenSize|screenLayout"
            android:exported="true"
            android:screenOrientation="$orientationAttr">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <provider
            android:name="$pkgName.ExportProvider"
            android:authorities="$pkgName.exportprovider"
            android:exported="false"
            android:grantUriPermissions="true" />
    </application>
</manifest>
"""
        )

        // Generate minimal Gradle scripts so the project is also valid to export or inspect.
        File(outputProjectDir, "settings.gradle.kts").writeText(
            """rootProject.name = "${NativeTemplateSources.escapeJava(appName)}"
include(":app")
"""
        )
        val depsBlock = extraDeps.joinToString("\n") { """    implementation("$it")""" }
        File(appModuleDir, "build.gradle.kts").writeText(
            """plugins {
    id("com.android.application")
}

android {
    namespace = "$pkgName"
    compileSdk = 36
    defaultConfig {
        applicationId = "$pkgName"
        minSdk = $minSdk
        targetSdk = $targetSdk
        versionCode = $versionCode
        versionName = "${NativeTemplateSources.escapeJava(versionName)}"
    }
    buildFeatures {
        compose = $usesCompose
    }
}

dependencies {
$depsBlock
}
"""
        )

        val ktCount = mainDir.walkTopDown().count { it.isFile && it.extension.equals("kt", true) }
        val javaCount = mainDir.walkTopDown().count { it.isFile && it.extension.equals("java", true) }
        val xmlCount = resDir.walkTopDown().count { it.isFile && it.extension.equals("xml", true) }
        val assetCount = assetsDir.walkTopDown().count { it.isFile }

        val info = DetectedProjectInfo(
            projectType = projectType,
            projectRootPath = outputProjectDir.absolutePath,
            appModuleName = "app",
            applicationId = pkgName,
            namespace = pkgName,
            minSdk = minSdk,
            targetSdk = targetSdk,
            compileSdk = 36,
            versionName = versionName,
            versionCode = versionCode,
            kotlinFileCount = ktCount,
            javaFileCount = javaCount,
            xmlResourceCount = xmlCount,
            assetFileCount = assetCount,
            localLibCount = 0,
            gradleWrapperVersion = null,
            agpVersion = null,
            kotlinPluginVersion = if (usesCompose) "2.4.21" else null,
            jvmTarget = "11",
            usesCompose = usesCompose,
            modules = listOf(":app"),
            declaredDependencies = extraDeps,
            manifestPermissions = permissions.toList(),
            warnings = autoFixNotes.toList()
        )
        return GeneratedProject(outputProjectDir, info, appName, pkgName, autoFixNotes.toList())
    }

    /**
     * Synthesizes a valid, installable Diagnostic & Source Recovery APK when native compilation
     * still fails after automatic repair, preserving every source file and showing the exact error.
     */
    fun generateRecoveryProject(
        originalDisplayName: String,
        sourceRoot: File?,
        singleInputFile: File?,
        errorHeadline: String,
        hindiReason: String,
        hindiNextStep: String,
        errorDetails: String,
        autoFixNotes: List<String>,
        userConfig: UniversalAppConfig,
        outputProjectDir: File
    ): GeneratedProject {
        outputProjectDir.deleteRecursively()
        outputProjectDir.mkdirs()

        val appName = userConfig.appName.trim()
            .ifBlank { UniversalInputDetector.cleanDisplayTitle(originalDisplayName) }
            .take(36)
            .ifBlank { "Recovered App" }
        val pkgName = userConfig.packageName.trim()
            .takeIf { UniversalInputDetector.isValidPackageName(it) }
            ?: UniversalInputDetector.buildSafePackageName(appName)
        val minSdk = userConfig.minSdk.coerceIn(21, 35)
        val targetSdk = userConfig.targetSdk.coerceIn(minSdk, 36)

        val appModuleDir = File(outputProjectDir, "app").apply { mkdirs() }
        val mainDir = File(appModuleDir, "src/main").apply { mkdirs() }
        val resDir = File(mainDir, "res").apply { mkdirs() }
        val assetsDir = File(mainDir, "assets").apply { mkdirs() }
        val javaPkgDir = File(mainDir, "java/${pkgName.replace('.', '/')}").apply { mkdirs() }
        val recoveryDir = File(assetsDir, "source_recovery").apply { mkdirs() }

        val embeddedList = mutableListOf<String>()
        if (sourceRoot != null && sourceRoot.isDirectory) {
            sourceRoot.walkTopDown()
                .filter { it.isFile && it.length() < 512_000L }
                .filterNot { f ->
                    val p = f.invariantSeparatorsPath
                    p.contains("/build/") || p.contains("/.gradle/") || p.contains("/.git/")
                }
                .take(150)
                .forEach { f ->
                    val rel = f.relativeTo(sourceRoot).invariantSeparatorsPath
                    val dst = File(recoveryDir, rel)
                    dst.parentFile?.mkdirs()
                    runCatching { f.copyTo(dst, overwrite = true); embeddedList.add(rel) }
                }
        } else if (singleInputFile != null && singleInputFile.isFile) {
            val safeName = sanitizeAssetFileName(originalDisplayName)
            singleInputFile.copyTo(File(recoveryDir, safeName), overwrite = true)
            embeddedList.add(safeName)
        }

        File(javaPkgDir, "MainActivity.java").writeText(
            AutoFixAndFallbackEngine.recoveryApkActivityJava(
                pkg = pkgName,
                appName = appName,
                errorHeadline = errorHeadline,
                hindiReason = hindiReason,
                hindiNextStep = hindiNextStep,
                errorDetails = errorDetails,
                autoFixNotes = autoFixNotes,
                fileList = embeddedList
            ),
            Charsets.UTF_8
        )
        File(javaPkgDir, "ExportProvider.java").writeText(
            NativeTemplateSources.exportProviderJava(pkgName),
            Charsets.UTF_8
        )
        AndroidIconGenerator.generateLauncherIcons(resDir, appName, null)

        val valuesDir = File(resDir, "values").apply { mkdirs() }
        File(valuesDir, "strings.xml").writeText(
            """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">${escapeXml(appName)}</string>
</resources>
"""
        )
        File(valuesDir, "styles.xml").writeText(
            """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <style name="AppTheme" parent="android:Theme.Material.NoActionBar" />
</resources>
"""
        )
        File(mainDir, "AndroidManifest.xml").writeText(
            """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="$pkgName"
    android:versionCode="1"
    android:versionName="1.0.0-diagnostic">
    <uses-sdk android:minSdkVersion="$minSdk" android:targetSdkVersion="$targetSdk" />
    <application
        android:allowBackup="true"
        android:icon="@mipmap/ic_launcher"
        android:label="@string/app_name"
        android:roundIcon="@mipmap/ic_launcher_round"
        android:theme="@style/AppTheme">
        <activity
            android:name="$pkgName.MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
        <provider
            android:name="$pkgName.ExportProvider"
            android:authorities="$pkgName.exportprovider"
            android:exported="false"
            android:grantUriPermissions="true" />
    </application>
</manifest>
"""
        )
        File(outputProjectDir, "settings.gradle.kts").writeText("rootProject.name = \"RecoveredApp\"\ninclude(\":app\")\n")
        File(appModuleDir, "build.gradle.kts").writeText(
            """plugins { id("com.android.application") }
android {
    namespace = "$pkgName"
    compileSdk = 36
    defaultConfig { applicationId = "$pkgName"; minSdk = $minSdk; targetSdk = $targetSdk; versionCode = 1; versionName = "1.0.0-diagnostic" }
}
"""
        )

        val info = DetectedProjectInfo(
            projectType = ProjectType.NATIVE_VIEWER_APP,
            projectRootPath = outputProjectDir.absolutePath,
            appModuleName = "app",
            applicationId = pkgName,
            namespace = pkgName,
            minSdk = minSdk,
            targetSdk = targetSdk,
            compileSdk = 36,
            versionName = "1.0.0-diagnostic",
            versionCode = 1,
            kotlinFileCount = 0,
            javaFileCount = 2,
            xmlResourceCount = 3,
            assetFileCount = embeddedList.size,
            localLibCount = 0,
            gradleWrapperVersion = null,
            agpVersion = null,
            kotlinPluginVersion = null,
            usesCompose = false,
            modules = listOf(":app"),
            declaredDependencies = emptyList(),
            manifestPermissions = emptyList(),
            warnings = autoFixNotes + listOf("Diagnostic recovery APK: $errorHeadline")
        )
        return GeneratedProject(outputProjectDir, info, appName, pkgName, autoFixNotes)
    }

    private fun sanitizeAssetFileName(name: String): String =
        name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .trim('_')
            .ifBlank { "file.bin" }

    private fun escapeXml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
