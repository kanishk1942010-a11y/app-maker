package com.example.engine.compiler

import com.android.tools.r8.CompilationMode
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.Diagnostic
import com.android.tools.r8.DiagnosticsHandler
import com.android.tools.r8.OutputMode
import com.android.tools.r8.R8
import com.android.tools.r8.R8Command
import com.android.tools.r8.origin.Origin
import com.example.engine.gradle.OfflineDependencyResolver
import com.example.model.BuildConfigFieldSpec
import com.example.model.BuildOptions
import com.example.model.BuildStage
import com.example.model.DetectedProjectInfo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.eclipse.jdt.internal.compiler.batch.Main
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.PrintStream
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Pure on-device offline compiler pipeline:
 * AAPT2 (nativeLibraryDir Bionic/static ELF) -> K2JVMCompiler (Kotlin) -> ECJ (Java)
 * -> D8 (Debug DEX) / R8 (shrunk Release DEX) -> 4-byte/16KB-aligned Debug & Release APKs + AAB.
 */
class InProcessAndroidCompiler {

    companion object {
        /** Preferred stack size for K2JVMCompiler / ECJ on 64-bit devices (64 MB virtual). */
        const val COMPILER_STACK_SIZE_BYTES = 64L * 1024L * 1024L
        private val STACK_SIZES_64BIT_BYTES = longArrayOf(
            64L * 1024L * 1024L,
            32L * 1024L * 1024L,
            16L * 1024L * 1024L,
            8L * 1024L * 1024L
        )
        private val STACK_SIZES_32BIT_OR_LOW_RAM_BYTES = longArrayOf(
            16L * 1024L * 1024L,
            8L * 1024L * 1024L
        )
        /** Item #12: stack sizes tried (in order) only AFTER a StackOverflowError on 64-bit, non-low-heap devices. */
        private val STACK_ESCALATION_BYTES = longArrayOf(
            128L * 1024L * 1024L,
            256L * 1024L * 1024L
        )
        const val PAGE_ALIGNMENT_4B = 4
        const val PAGE_ALIGNMENT_16KB = 16 * 1024
        private const val ALIGN_STREAM_BUFFER = 64 * 1024
        const val COMPILER_LOG_PREVIEW_LINES = 120
        const val BUNDLED_KOTLIN_VERSION = "2.4.21"
        const val BUNDLED_COMPOSE_PLUGIN_VERSION = "2.4.21"
        const val DEFAULT_JVM_TARGET = "11"
        const val DEFAULT_COMPILER_TIMEOUT_MS = 5L * 60_000L
        private const val COMPILER_HEARTBEAT_INTERVAL_MS = 15_000L
        private const val LOW_HEAP_THRESHOLD_BYTES = 256L * 1024L * 1024L
        private const val EXTRA_FIELD_ZIPALIGN_ID = 0xD935
        private val compilerProcessMutex = Mutex()
    }

    internal data class ComposePluginMatch(
        val jar: File,
        val version: String,
        val isFallbackMismatch: Boolean
    )

    internal data class KotlinLanguageCompat(
        val languageVersionFlag: String?,
        val apiVersionFlag: String?,
        val warning: String?
    )

    internal data class ComposeRuntimeCompat(
        val compilerVersion: String,
        val runtimeVersion: String?,
        val warning: String?
    )

    data class NativeCompilationResult(
        val success: Boolean,
        val failedStage: BuildStage? = null,
        val errorMessage: String? = null,
        val unsignedDebugApk: File? = null,
        val unsignedReleaseApk: File? = null,
        val unsignedReleaseAab: File? = null,
        val compilerLogFiles: Map<String, File> = emptyMap(),
        val usedDebugDexFallbackForRelease: Boolean = false,
        val releaseDexWarning: String? = null,
        val aabWarning: String? = null
    )

    suspend fun compileProject(
        projectInfo: DetectedProjectInfo,
        dependencyBundle: OfflineDependencyResolver.InProcessDependencyBundle,
        androidJar: File,
        aapt2Executable: File,
        zipalignExecutable: File?,
        workDir: File,
        options: BuildOptions,
        onStageStart: (BuildStage, String) -> Unit,
        onStageDone: (BuildStage, String) -> Unit,
        onLogLine: (String) -> Unit,
        m2RepositoryDir: File? = null,
        persistentLogsDir: File? = null
    ): NativeCompilationResult = compilerProcessMutex.withLock {
        compileProjectInternal(
            projectInfo = projectInfo,
            dependencyBundle = dependencyBundle,
            androidJar = androidJar,
            aapt2Executable = aapt2Executable,
            zipalignExecutable = zipalignExecutable,
            workDir = workDir,
            options = options,
            onStageStart = onStageStart,
            onStageDone = onStageDone,
            onLogLine = onLogLine,
            m2RepositoryDir = m2RepositoryDir,
            persistentLogsDir = persistentLogsDir
        )
    }

    private suspend fun compileProjectInternal(
        projectInfo: DetectedProjectInfo,
        dependencyBundle: OfflineDependencyResolver.InProcessDependencyBundle,
        androidJar: File,
        aapt2Executable: File,
        zipalignExecutable: File?,
        workDir: File,
        options: BuildOptions,
        onStageStart: (BuildStage, String) -> Unit,
        onStageDone: (BuildStage, String) -> Unit,
        onLogLine: (String) -> Unit,
        m2RepositoryDir: File? = null,
        persistentLogsDir: File? = null
    ): NativeCompilationResult {
        val projectRoot = File(projectInfo.projectRootPath)
        val moduleDir = projectInfo.appModuleName?.let { File(projectRoot, it) } ?: File(projectRoot, "app")
        val compileRoot = File(workDir, "native_compile").apply {
            deleteRecursively()
            mkdirs()
        }
        val logsDir = (persistentLogsDir ?: File(compileRoot, "logs")).apply { mkdirs() }
        val savedLogFiles = linkedMapOf<String, File>()

        val effectiveNamespace = projectInfo.namespace
            ?: projectInfo.applicationId
            ?: "com.example.compiled"
        val effectiveAppId = projectInfo.applicationId ?: effectiveNamespace
        val minSdk = (projectInfo.minSdk ?: 24).coerceAtLeast(21)
        val targetSdk = (projectInfo.targetSdk ?: 36).coerceAtLeast(minSdk)
        val effectiveJvmTarget = normalizeJvmTarget(projectInfo.jvmTarget)
        val effectiveEcjLevel = toEcjLevelFlag(effectiveJvmTarget)
        onLogLine("Compiler target: jvm-target=$effectiveJvmTarget (project config: ${projectInfo.jvmTarget ?: "unspecified, default 11"})")

        // Stage 6: Resource Compilation via AAPT2
        onStageStart(BuildStage.RESOURCE_COMPILATION, "Compiling XML resources and AndroidManifest.xml with AAPT2…")
        val resFlatDir = File(compileRoot, "res_flat").apply { mkdirs() }
        val genJavaDir = File(compileRoot, "gen_src").apply { mkdirs() }
        val resourcesApk = File(compileRoot, "resources.apk")
        val aapt2LogBuilder = StringBuilder()

        val manifestFile = listOf(
            File(moduleDir, "src/main/AndroidManifest.xml"),
            File(projectRoot, "src/main/AndroidManifest.xml"),
            File(projectRoot, "AndroidManifest.xml")
        ).firstOrNull { it.isFile }
            ?: return failure(
                BuildStage.RESOURCE_COMPILATION,
                "Primary AndroidManifest.xml not found.",
                savedLogFiles
            )

        val extraModuleDirs = projectInfo.modules
            .map { mod -> File(projectRoot, mod.removePrefix(":").replace(':', File.separatorChar)) }
            .filter { it.isDirectory && it.canonicalPath != moduleDir.canonicalPath && it.canonicalPath != projectRoot.canonicalPath }

        val libraryManifestFiles = buildList {
            addAll(dependencyBundle.aarManifestFiles)
            extraModuleDirs.forEach { subDir ->
                File(subDir, "src/main/AndroidManifest.xml").takeIf { it.isFile }?.let { add(it) }
            }
        }.distinctBy { it.canonicalPath }

        val stagedManifest = File(compileRoot, "AndroidManifest_staged.xml")
        val mergeCount = prepareStagedManifest(
            sourceManifest = manifestFile,
            destManifest = stagedManifest,
            namespace = effectiveNamespace,
            applicationId = effectiveAppId,
            libraryManifestFiles = libraryManifestFiles,
            onLogLine = onLogLine
        )
        if (mergeCount > 0) {
            onLogLine("Merged $mergeCount element(s) from ${libraryManifestFiles.size} library/sub-module manifest(s).")
        }

        val compiledResArchives = mutableListOf<File>()
        val extraPackages = linkedSetOf<String>()

        // Compile AAR resources first (overlays)
        dependencyBundle.aarResources.forEachIndexed { index, aarRes ->
            currentCoroutineContext().ensureActive()
            if (!aarRes.packageName.isNullOrBlank()) {
                extraPackages.add(aarRes.packageName)
            }
            val aarFlatZip = File(resFlatDir, "aar_$index.zip")
            val (ok, log) = runExec(
                aapt2Executable,
                listOf("compile", "--dir", aarRes.resDir.absolutePath, "-o", aarFlatZip.absolutePath),
                compileRoot
            )
            if (log.isNotBlank()) aapt2LogBuilder.appendLine("--- aar_$index ---").appendLine(log)
            if (!ok) {
                val aaptLogFile = saveLogFile(logsDir, "aapt2.log", aapt2LogBuilder.toString(), savedLogFiles)
                emitLogWithLimit("aapt2", log, aaptLogFile, onLogLine)
                return failure(
                    BuildStage.RESOURCE_COMPILATION,
                    "AAPT2 failed compiling AAR resources: ${extractPrimaryError(log, "AAPT2 error")}",
                    savedLogFiles
                )
            }
            if (aarFlatZip.isFile) compiledResArchives.add(aarFlatZip)
        }

        // Pre-compute source roots & ViewBinding interface availability for DataBinding / ViewBinding codegen
        val bindingSourceRoots = buildList {
            add(File(moduleDir, "src/main/java"))
            add(File(moduleDir, "src/main/kotlin"))
            extraModuleDirs.forEach { subDir ->
                add(File(subDir, "src/main/java"))
                add(File(subDir, "src/main/kotlin"))
            }
            add(File(projectRoot, "src/main/java"))
            add(File(projectRoot, "src/main/kotlin"))
        }.filter { it.isDirectory }.distinctBy { it.canonicalPath }
        val implViewBindingInterface = ViewBindingGenerator.hasViewBindingInterfaceOnClasspath(dependencyBundle.classpathJars)

        // Compile sub-module res/ before app res/ so app resources override overlays
        extraModuleDirs.forEachIndexed { idx, subDir ->
            val subRes = File(subDir, "src/main/res")
            if (subRes.isDirectory && subRes.listFiles()?.isNotEmpty() == true) {
                currentCoroutineContext().ensureActive()
                val subPkg = detectModulePackageName(subDir)
                if (subPkg != null) {
                    extraPackages.add(subPkg)
                }
                val effectiveSubRes = if (projectInfo.usesDataBinding || DataBindingGenerator.hasDataBindingLayouts(subRes)) {
                    val dbResult = DataBindingGenerator.process(
                        resDir = subRes,
                        namespace = subPkg ?: effectiveNamespace,
                        stagedResDir = File(compileRoot, "staged_db_res_submod_$idx"),
                        outJavaDir = genJavaDir,
                        implementViewBindingInterface = implViewBindingInterface,
                        sourceRoots = bindingSourceRoots
                    )
                    dbResult.warnings.forEach { onLogLine("[databinding-WARN] $it") }
                    dbResult.unsupportedFeatures.forEach { onLogLine("[databinding-WARN] $it") }
                    if (dbResult.dataBoundLayoutCount > 0) {
                        onLogLine("DataBinding (${subDir.name}): stripped ${dbResult.dataBoundLayoutCount} <layout> XML(s) and generated ${dbResult.bindingsGeneratedCount} *Binding.java class(es) on-device.")
                    }
                    dbResult.stagedResDir ?: subRes
                } else {
                    subRes
                }
                val subFlatZip = File(resFlatDir, "submod_${idx}_res.zip")
                val (ok, log) = runExec(
                    aapt2Executable,
                    listOf("compile", "--dir", effectiveSubRes.absolutePath, "-o", subFlatZip.absolutePath),
                    compileRoot
                )
                if (log.isNotBlank()) aapt2LogBuilder.appendLine("--- submod_${subDir.name} ---").appendLine(log)
                if (!ok) {
                    val aaptLogFile = saveLogFile(logsDir, "aapt2.log", aapt2LogBuilder.toString(), savedLogFiles)
                    emitLogWithLimit("aapt2", log, aaptLogFile, onLogLine)
                    return failure(
                        BuildStage.RESOURCE_COMPILATION,
                        "AAPT2 compile failed in ${subDir.name}: ${extractPrimaryError(log, "AAPT2 error")}",
                        savedLogFiles
                    )
                }
                if (subFlatZip.isFile) compiledResArchives.add(subFlatZip)
            }
        }

        // Generate Firebase string resources from google-services.json when present.
        GoogleServicesJsonGenerator.findGoogleServicesJson(moduleDir, projectRoot)?.let { gsFile ->
            val gsResDir = File(compileRoot, "generated_google_services_res")
            val gsResult = GoogleServicesJsonGenerator.generateValuesXml(gsFile, effectiveAppId, gsResDir)
            gsResult.warning?.let { onLogLine("[google-services-WARN] $it") }
            if (gsResult.generatedXmlFile != null && gsResult.resourceCount > 0) {
                val gsFlatZip = File(resFlatDir, "google_services_res.zip")
                val (ok, log) = runExec(
                    aapt2Executable,
                    listOf("compile", "--dir", gsResDir.absolutePath, "-o", gsFlatZip.absolutePath),
                    compileRoot
                )
                if (log.isNotBlank()) aapt2LogBuilder.appendLine("--- google_services_res ---").appendLine(log)
                if (ok && gsFlatZip.isFile) {
                    compiledResArchives.add(gsFlatZip)
                    onLogLine("Generated ${gsResult.resourceCount} Firebase resource(s) from ${gsFile.name} (${gsResult.matchedPackageName ?: effectiveAppId}).")
                } else {
                    onLogLine("[google-services-WARN] AAPT2 failed compiling generated values.xml: ${extractPrimaryError(log, "AAPT2 error")}")
                }
            }
        }

        // Compile app res/
        val appResDir = listOf(
            File(moduleDir, "src/main/res"),
            File(projectRoot, "src/main/res")
        ).firstOrNull { it.isDirectory && it.listFiles()?.isNotEmpty() == true }

        if (appResDir != null) {
            currentCoroutineContext().ensureActive()
            val effectiveAppResDir = if (projectInfo.usesDataBinding || DataBindingGenerator.hasDataBindingLayouts(appResDir)) {
                val dbResult = DataBindingGenerator.process(
                    resDir = appResDir,
                    namespace = effectiveNamespace,
                    stagedResDir = File(compileRoot, "staged_db_res_app"),
                    outJavaDir = genJavaDir,
                    implementViewBindingInterface = implViewBindingInterface,
                    sourceRoots = bindingSourceRoots
                )
                dbResult.warnings.forEach { onLogLine("[databinding-WARN] $it") }
                dbResult.unsupportedFeatures.forEach { onLogLine("[databinding-WARN] $it") }
                if (dbResult.dataBoundLayoutCount > 0) {
                    onLogLine(
                        "DataBinding: stripped ${dbResult.dataBoundLayoutCount} <layout> XML(s) and generated " +
                            "${dbResult.bindingsGeneratedCount} *Binding.java class(es) on-device" +
                            (if (implViewBindingInterface) " [implements ViewBinding]" else " [standalone]")
                    )
                }
                dbResult.stagedResDir ?: appResDir
            } else {
                appResDir
            }
            val appFlatZip = File(resFlatDir, "app_res.zip")
            val (ok, log) = runExec(
                aapt2Executable,
                listOf("compile", "--dir", effectiveAppResDir.absolutePath, "-o", appFlatZip.absolutePath),
                compileRoot
            )
            if (log.isNotBlank()) aapt2LogBuilder.appendLine("--- app_res ---").appendLine(log)
            if (!ok) {
                val aaptLogFile = saveLogFile(logsDir, "aapt2.log", aapt2LogBuilder.toString(), savedLogFiles)
                emitLogWithLimit("aapt2", log, aaptLogFile, onLogLine)
                return failure(
                    BuildStage.RESOURCE_COMPILATION,
                    "AAPT2 compile failed: ${extractPrimaryError(log, "AAPT2 error")}",
                    savedLogFiles
                )
            }
            if (appFlatZip.isFile) compiledResArchives.add(appFlatZip)
        }

        // If navigation XMLs exist without androidx.navigation AAR attr declarations, emit minimal
        // fallback <attr> definitions so AAPT2 link succeeds cleanly on standalone Safe Args projects.
        val navResDirs = buildList {
            if (appResDir != null && SafeArgsGenerator.hasNavigationGraphs(appResDir)) add(appResDir)
            extraModuleDirs.forEach { subDir ->
                val subRes = File(subDir, "src/main/res")
                if (SafeArgsGenerator.hasNavigationGraphs(subRes)) add(subRes)
            }
        }
        if (navResDirs.isNotEmpty()) {
            val allExistingResDirs = buildList {
                dependencyBundle.aarResources.forEach { add(it.resDir) }
                extraModuleDirs.forEach { add(File(it, "src/main/res")) }
                if (appResDir != null) add(appResDir)
            }
            val (fallbackNavAttrDir, fallbackAttrs) = SafeArgsGenerator.generateMissingNavAttrsResXml(
                navResDirs = navResDirs,
                existingResDirs = allExistingResDirs,
                outResDir = File(compileRoot, "generated_safeargs_nav_attrs_res")
            )
            if (fallbackNavAttrDir != null && fallbackAttrs.isNotEmpty()) {
                val navAttrFlatZip = File(resFlatDir, "safeargs_nav_attrs_res.zip")
                val (ok, log) = runExec(
                    aapt2Executable,
                    listOf("compile", "--dir", fallbackNavAttrDir.absolutePath, "-o", navAttrFlatZip.absolutePath),
                    compileRoot
                )
                if (log.isNotBlank()) aapt2LogBuilder.appendLine("--- safeargs_nav_attrs_res ---").appendLine(log)
                if (ok && navAttrFlatZip.isFile) {
                    compiledResArchives.add(navAttrFlatZip)
                    onLogLine("SafeArgs: synthesized ${fallbackAttrs.size} missing navigation XML <attr> declaration(s) (${fallbackAttrs.joinToString(", ")}) for standalone AAPT2 link.")
                } else {
                    onLogLine("[safeargs-WARN] AAPT2 failed compiling fallback navigation attrs: ${extractPrimaryError(log, "AAPT2 error")}")
                }
            }
        }

        // Link resources.apk + R.java (+ ProGuard keep rules for R8 shrinking)
        val aaptProguardFile = File(compileRoot, "aapt_rules.pro")
        val shouldEmitAaptProguard = (options.buildReleaseApk || options.buildReleaseAab) && options.enableR8Shrink
        val linkArgs = mutableListOf(
            "link",
            "-I", androidJar.absolutePath,
            "--manifest", stagedManifest.absolutePath,
            "-o", resourcesApk.absolutePath,
            "--java", genJavaDir.absolutePath,
            "--min-sdk-version", minSdk.toString(),
            "--target-sdk-version", targetSdk.toString(),
            "--version-code", (projectInfo.versionCode ?: 1).toString(),
            "--version-name", projectInfo.versionName ?: "1.0",
            "--auto-add-overlay"
        )
        if (shouldEmitAaptProguard) {
            linkArgs.add("--proguard")
            linkArgs.add(aaptProguardFile.absolutePath)
        }
        extraPackages.remove(effectiveNamespace)
        extraPackages.remove(effectiveAppId)
        if (extraPackages.isNotEmpty()) {
            linkArgs.add("--extra-packages")
            linkArgs.add(extraPackages.joinToString(":"))
        }
        if (effectiveAppId != effectiveNamespace) {
            linkArgs.add("--rename-manifest-package")
            linkArgs.add(effectiveAppId)
            // Keep R.java in the source namespace so `R.xxx` references in app code still resolve.
            linkArgs.add("--custom-package")
            linkArgs.add(effectiveNamespace)
        }
        compiledResArchives.forEach { linkArgs.add(it.absolutePath) }

        currentCoroutineContext().ensureActive()
        val (linkOk, linkLog) = runExec(aapt2Executable, linkArgs, compileRoot)
        if (linkLog.isNotBlank()) aapt2LogBuilder.appendLine("--- aapt2 link ---").appendLine(linkLog)
        if (aapt2LogBuilder.isNotEmpty()) {
            saveLogFile(logsDir, "aapt2.log", aapt2LogBuilder.toString(), savedLogFiles)
        }
        if (!linkOk || !resourcesApk.isFile) {
            val aaptLogFile = saveLogFile(logsDir, "aapt2.log", aapt2LogBuilder.toString(), savedLogFiles)
            emitLogWithLimit("aapt2-link", linkLog, aaptLogFile, onLogLine)
            return failure(
                BuildStage.RESOURCE_COMPILATION,
                "AAPT2 link failed: ${extractPrimaryError(linkLog, "unknown error")}",
                savedLogFiles
            )
        }
        onLogLine("AAPT2 linked resources.apk (${resourcesApk.length() / 1024} KB) and generated R.java")

        // Also link proto-format resources for real Android App Bundle (.aab) generation.
        // Strip android:debuggable="true" / android:testOnly="true" so Play Console accepts the release AAB.
        val resourcesProtoApk = File(compileRoot, "resources_proto.apk")
        val releaseProtoManifest = File(compileRoot, "AndroidManifest_release_proto.xml")
        var aabWarning: String? = null
        val protoReleaseAppId = effectiveAppId + projectInfo.releaseApplicationIdSuffix.orEmpty()
        val protoReleaseVersionName = (projectInfo.versionName ?: "1.0") + projectInfo.releaseVersionNameSuffix.orEmpty()
        val protoLinkArgs = if (options.buildReleaseAab) {
            val rawManifestXml = runCatching { stagedManifest.readText(StandardCharsets.UTF_8) }.getOrNull().orEmpty()
            val sanitizedXml = rawManifestXml
                .replace(Regex("""\bandroid:debuggable\s*=\s*"true""""), "android:debuggable=\"false\"")
                .replace(Regex("""\bandroid:debuggable\s*=\s*'true'"""), "android:debuggable='false'")
                .replace(Regex("""\bandroid:testOnly\s*=\s*"true""""), "android:testOnly=\"false\"")
                .replace(Regex("""\bandroid:testOnly\s*=\s*'true'"""), "android:testOnly='false'")
            val effectiveProtoManifest = if (sanitizedXml.isNotEmpty() && sanitizedXml != rawManifestXml) {
                releaseProtoManifest.writeText(sanitizedXml, StandardCharsets.UTF_8)
                onLogLine("[aab] Cleared android:debuggable/testOnly=true from Release AAB manifest for Play Console compatibility.")
                releaseProtoManifest
            } else {
                stagedManifest
            }
            buildList {
                add("link")
                add("--proto-format")
                add("-I")
                add(androidJar.absolutePath)
                add("--manifest")
                add(effectiveProtoManifest.absolutePath)
                add("-o")
                add(resourcesProtoApk.absolutePath)
                add("--min-sdk-version")
                add(minSdk.toString())
                add("--target-sdk-version")
                add(targetSdk.toString())
                add("--version-code")
                add((projectInfo.versionCode ?: 1).toString())
                add("--version-name")
                add(protoReleaseVersionName)
                add("--auto-add-overlay")
                val filteredExtra = extraPackages.filter { it != effectiveNamespace && it != protoReleaseAppId }
                if (filteredExtra.isNotEmpty()) {
                    add("--extra-packages")
                    add(filteredExtra.joinToString(":"))
                }
                if (protoReleaseAppId != effectiveNamespace) {
                    add("--rename-manifest-package")
                    add(protoReleaseAppId)
                    add("--custom-package")
                    add(effectiveNamespace)
                }
                compiledResArchives.forEach { add(it.absolutePath) }
            }
        } else {
            emptyList()
        }
        val protoReady = if (options.buildReleaseAab) {
            currentCoroutineContext().ensureActive()
            val (pOk, pLog) = runExec(aapt2Executable, protoLinkArgs, compileRoot)
            if (pLog.isNotBlank()) {
                saveLogFile(logsDir, "aapt2_proto.log", pLog, savedLogFiles)
            }
            if (!pOk || !resourcesProtoApk.isFile) {
                val errDetail = extractPrimaryError(pLog, "aapt2 --proto-format failed")
                aabWarning = "AAB proto resource link failed: $errDetail"
                onLogLine("[aab-WARN] $aabWarning")
                false
            } else {
                onLogLine("AAPT2 linked proto-format resources_proto.apk (${resourcesProtoApk.length() / 1024} KB) for AAB")
                true
            }
        } else {
            false
        }
        onStageDone(BuildStage.RESOURCE_COMPILATION, "Compiled resources.arsc, R.java${if (protoReady) " & proto AAB resources" else ""} via AAPT2")

        // Generate ViewBinding Java classes on-device when enabled (zero API keys / zero KSP/kapt).
        if (projectInfo.usesViewBinding) {
            val implInterface = ViewBindingGenerator.hasViewBindingInterfaceOnClasspath(dependencyBundle.classpathJars)
            var totalGeneratedBindings = 0
            var totalIgnoredBindings = 0
            val vbWarnings = mutableListOf<String>()
            if (appResDir != null) {
                val res = ViewBindingGenerator.generate(
                    resDir = appResDir,
                    namespace = effectiveNamespace,
                    outJavaDir = genJavaDir,
                    implementViewBindingInterface = implInterface
                )
                totalGeneratedBindings += res.generatedFiles.size
                totalIgnoredBindings += res.skippedIgnoredCount
                vbWarnings.addAll(res.warnings)
            }
            extraModuleDirs.forEach { subDir ->
                val subRes = File(subDir, "src/main/res")
                if (subRes.isDirectory) {
                    val subPkg = detectModulePackageName(subDir) ?: effectiveNamespace
                    val res = ViewBindingGenerator.generate(
                        resDir = subRes,
                        namespace = subPkg,
                        outJavaDir = genJavaDir,
                        implementViewBindingInterface = implInterface
                    )
                    totalGeneratedBindings += res.generatedFiles.size
                    totalIgnoredBindings += res.skippedIgnoredCount
                    vbWarnings.addAll(res.warnings)
                }
            }
            vbWarnings.forEach { onLogLine("[viewbinding-WARN] $it") }
            onLogLine(
                "ViewBinding: generated $totalGeneratedBindings *Binding.java class(es) on-device" +
                    (if (totalIgnoredBindings > 0) " (skipped $totalIgnoredBindings ignored)" else "") +
                    (if (implInterface) " [implements ViewBinding]" else " [standalone]")
            )
        }

        // Generate Navigation Safe Args (*Directions.java / *Args.java) on-device when enabled or nav graphs exist.
        val hasAnyNavGraph = (appResDir != null && SafeArgsGenerator.hasNavigationGraphs(appResDir)) ||
            extraModuleDirs.any { SafeArgsGenerator.hasNavigationGraphs(File(it, "src/main/res")) }
        if (projectInfo.usesSafeArgs || hasAnyNavGraph) {
            val navDirsOnCp = SafeArgsGenerator.hasNavDirectionsOnClasspath(dependencyBundle.classpathJars)
            var totalDirections = 0
            var totalArgs = 0
            val saWarnings = mutableListOf<String>()
            if (appResDir != null && SafeArgsGenerator.hasNavigationGraphs(appResDir)) {
                val saRes = SafeArgsGenerator.generate(
                    resDir = appResDir,
                    namespace = effectiveNamespace,
                    outJavaDir = genJavaDir,
                    navDirectionsOnClasspath = navDirsOnCp
                )
                totalDirections += saRes.directionsCount
                totalArgs += saRes.argsCount
                saWarnings.addAll(saRes.warnings)
            }
            extraModuleDirs.forEach { subDir ->
                val subRes = File(subDir, "src/main/res")
                if (SafeArgsGenerator.hasNavigationGraphs(subRes)) {
                    val subPkg = detectModulePackageName(subDir) ?: effectiveNamespace
                    val saRes = SafeArgsGenerator.generate(
                        resDir = subRes,
                        namespace = subPkg,
                        outJavaDir = genJavaDir,
                        navDirectionsOnClasspath = navDirsOnCp
                    )
                    totalDirections += saRes.directionsCount
                    totalArgs += saRes.argsCount
                    saWarnings.addAll(saRes.warnings)
                }
            }
            saWarnings.forEach { onLogLine("[safeargs-WARN] $it") }
            if (totalDirections > 0 || totalArgs > 0 || projectInfo.usesSafeArgs) {
                onLogLine(
                    "SafeArgs: generated $totalDirections *Directions.java and $totalArgs *Args.java class(es) on-device" +
                        (if (navDirsOnCp) " [uses classpath NavDirections]" else " [standalone NavDirections]")
                )
            }
        }

        // Generate non-inlined BuildConfig.java (shared compile placeholder; Debug & Release variants get
        // separate compiled BuildConfig.class files before D8 so BuildConfig.DEBUG & BUILD_TYPE stay accurate).
        val wantDebugApk = options.buildDebugApk || (!options.buildReleaseApk && !options.buildReleaseAab)
        val wantReleaseVariant = options.buildReleaseApk || options.buildReleaseAab
        val wantReleaseApk = options.buildReleaseApk
        val baseVersionName = projectInfo.versionName ?: "1.0"
        val debugAppId = effectiveAppId + projectInfo.debugApplicationIdSuffix.orEmpty()
        val releaseAppId = effectiveAppId + projectInfo.releaseApplicationIdSuffix.orEmpty()
        val debugVersionName = baseVersionName + projectInfo.debugVersionNameSuffix.orEmpty()
        val releaseVersionName = baseVersionName + projectInfo.releaseVersionNameSuffix.orEmpty()
        val mergedDebugFields = mergeBuildConfigFields(projectInfo.buildConfigFields, projectInfo.debugBuildConfigFields)
        val mergedReleaseFields = mergeBuildConfigFields(projectInfo.buildConfigFields, projectInfo.releaseBuildConfigFields)
        val placeholderCustomFields = if (wantDebugApk) {
            mergeBuildConfigFields(mergedReleaseFields, mergedDebugFields)
        } else {
            mergeBuildConfigFields(mergedDebugFields, mergedReleaseFields)
        }
        val generatedBuildConfigFile = generateBuildConfigJava(
            genJavaDir = genJavaDir,
            namespace = effectiveNamespace,
            applicationId = if (wantDebugApk) debugAppId else releaseAppId,
            isDebug = wantDebugApk,
            versionCode = projectInfo.versionCode ?: 1,
            versionName = if (wantDebugApk) debugVersionName else releaseVersionName,
            customFields = placeholderCustomFields
        )

        // Stage 7: Kotlin & Java Compilation (on dedicated 256 MB stack thread)
        onStageStart(BuildStage.KOTLIN_JAVA_COMPILATION, "Compiling Kotlin (.kt) and Java (.java) sources on-device…")
        val classesDir = File(compileRoot, "classes").apply { mkdirs() }

        val srcRoots = buildList {
            add(File(moduleDir, "src/main/java"))
            add(File(moduleDir, "src/main/kotlin"))
            extraModuleDirs.forEach { subDir ->
                add(File(subDir, "src/main/java"))
                add(File(subDir, "src/main/kotlin"))
            }
            add(File(projectRoot, "src/main/java"))
            add(File(projectRoot, "src/main/kotlin"))
        }.filter { it.isDirectory }.distinctBy { it.canonicalPath }

        val kotlinFiles = srcRoots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension.equals("kt", ignoreCase = true) }.toList()
        }.distinctBy { it.canonicalPath }

        val userJavaFiles = srcRoots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension.equals("java", ignoreCase = true) }.toList()
        }.distinctBy { it.canonicalPath }

        val generatedJavaFiles = genJavaDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("java", ignoreCase = true) }
            .toList()

        val allJavaFiles = (generatedJavaFiles + userJavaFiles).distinctBy { it.canonicalPath }
        val compileClasspath = (listOf(androidJar) + dependencyBundle.classpathJars).distinctBy { it.canonicalPath }
        val compileJob = currentCoroutineContext()[kotlinx.coroutines.Job]
        val isBuildCancelled: () -> Boolean = { compileJob?.isActive == false }

        // Check Java 9+ syntax/API compatibility BEFORE Stage 7a so kotlinc doesn't fail with cryptic
        // parser errors when a Kotlin+Java project contains Java 9+ syntax (var, record, switch ->, etc.).
        if (userJavaFiles.isNotEmpty()) {
            val java9Findings = detectJava9PlusSyntax(userJavaFiles)
            if (java9Findings.isNotEmpty()) {
                val msg = formatJava9PlusError(java9Findings)
                onLogLine("[ecj-ERROR] $msg")
                return failure(BuildStage.KOTLIN_JAVA_COMPILATION, msg, savedLogFiles)
            }
            val java9ApiFindings = detectJava9PlusApis(userJavaFiles, minSdk)
            if (java9ApiFindings.isNotEmpty()) {
                onLogLine("[java-api-WARN] ${formatJava9PlusApiWarning(java9ApiFindings, minSdk)}")
            }
        }

        // 7a. Kotlin Compiler (K2JVMCompiler on adaptive large-stack thread with scoped system properties)
        if (kotlinFiles.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            onStageStart(BuildStage.KOTLIN_JAVA_COMPILATION, "Compiling ${kotlinFiles.size} Kotlin source(s) via K2JVMCompiler…")
            onLogLine("Running K2JVMCompiler on ${kotlinFiles.size} Kotlin source(s)…")
            val compilerTmp = File(compileRoot, "tmp").apply { mkdirs() }
            val kotlinHomeDir = File(compileRoot, "kotlin_home").apply {
                mkdirs()
                File(this, "lib").mkdirs()
                File(this, "kotlinc/lib").mkdirs()
            }
            val scopedKotlinProps = linkedMapOf(
                "kotlin.environment.keepalive" to "false",
                "kotlin.dist.path" to kotlinHomeDir.absolutePath,
                "idea.use.native.fs.for.win" to "false",
                "jna.nosys" to "true",
                "jna.nounpack" to "true",
                "idea.ignore.disabled.plugins" to "true",
                "java.awt.headless" to "true",
                "kotlin.colors.enabled" to "false",
                "idea.io.use.nio2" to "true",
                "java.io.tmpdir" to compilerTmp.absolutePath,
                "idea.home.path" to compileRoot.absolutePath
            )
            val existingUserHome = runCatching { System.getProperty("user.home") }.getOrNull()
            if (existingUserHome.isNullOrBlank() || existingUserHome == "/") {
                scopedKotlinProps["user.home"] = compileRoot.absolutePath
            }

            val langCompat = resolveKotlinLanguageCompat(projectInfo.kotlinPluginVersion)
            langCompat.warning?.let { onLogLine("[kotlin-WARN] $it") }
            if (langCompat.languageVersionFlag != null) {
                onLogLine(
                    "Kotlin compatibility flags: -language-version ${langCompat.languageVersionFlag} " +
                        "-api-version ${langCompat.apiVersionFlag} (project Kotlin: ${projectInfo.kotlinPluginVersion}, " +
                        "bundled compiler: $BUNDLED_KOTLIN_VERSION)"
                )
            }

            val kotlincOut = ByteArrayOutputStream()
            // On Android ART, URLClassLoader cannot execute raw JVM .class bytecode from m2repository JARs.
            // Prefer the service-descriptor JAR pointing at the DEX'd Compose compiler plugin classes bundled
            // inside this app APK; only fall back to an external JAR if those classes are unavailable.
            val bundledComposeJar = if (projectInfo.usesCompose) {
                createBundledComposeServiceJar(compilerTmp)
            } else {
                null
            }
            val composeMatch = if (projectInfo.usesCompose && bundledComposeJar == null) {
                findComposeCompilerPlugin(m2RepositoryDir, projectInfo.kotlinPluginVersion)
            } else {
                null
            }
            val composePlugin = bundledComposeJar ?: composeMatch?.jar
            if (projectInfo.usesCompose) {
                if (composePlugin != null) {
                    val activeComposePluginVer = composeMatch?.version ?: BUNDLED_COMPOSE_PLUGIN_VERSION
                    if (bundledComposeJar != null) {
                        onLogLine("Compose compiler plugin: ${bundledComposeJar.name} (DEX'd bundled plugin $BUNDLED_COMPOSE_PLUGIN_VERSION)")
                        if (!projectInfo.kotlinPluginVersion.isNullOrBlank() &&
                            projectInfo.kotlinPluginVersion != BUNDLED_COMPOSE_PLUGIN_VERSION
                        ) {
                            onLogLine(
                                "[compose-WARN] Project specifies Kotlin ${projectInfo.kotlinPluginVersion}; " +
                                    "using bundled Compose compiler plugin ($BUNDLED_COMPOSE_PLUGIN_VERSION)."
                            )
                        }
                    } else if (composeMatch != null) {
                        onLogLine("Compose compiler plugin: ${composeMatch.jar.name} (external JAR fallback, version ${composeMatch.version})")
                        if (composeMatch.isFallbackMismatch) {
                            onLogLine(
                                "[compose-WARN] Project specifies Kotlin ${projectInfo.kotlinPluginVersion}, " +
                                    "but offline repo does not contain a matching Compose compiler plugin; " +
                                    "falling back to version ${composeMatch.version}."
                            )
                        }
                    }
                    val runtimeCompat = inspectComposeRuntimeCompatibility(
                        classpathJars = dependencyBundle.classpathJars,
                        composePluginVersion = activeComposePluginVer
                    )
                    runtimeCompat.warning?.let { onLogLine("[compose-INFO] $it") }
                } else {
                    return failure(
                        BuildStage.KOTLIN_JAVA_COMPILATION,
                        "Compose compiler plugin could not be initialized.",
                        savedLogFiles
                    )
                }
            }
            val kotlincArgs = mutableListOf(
                "-no-jdk",
                "-no-stdlib",
                "-kotlin-home", kotlinHomeDir.absolutePath,
                "-jvm-target", effectiveJvmTarget,
                "-module-name", projectInfo.appModuleName ?: "app",
                "-classpath", compileClasspath.joinToString(File.pathSeparator),
                "-d", classesDir.absolutePath
            ).apply {
                langCompat.languageVersionFlag?.let {
                    add("-language-version")
                    add(it)
                }
                langCompat.apiVersionFlag?.let {
                    add("-api-version")
                    add(it)
                }
                composePlugin?.let { add("-Xplugin=${it.absolutePath}") }
                addAll(kotlinFiles.map { it.absolutePath })
                addAll(allJavaFiles.map { it.absolutePath })
            }
            onLogLine("Kotlin home for ART PathUtil safety: ${kotlinHomeDir.absolutePath}")

            val exitCode = try {
                withTemporarySystemProperties(scopedKotlinProps) {
                    runOnLargeStackThread(
                        threadName = "zip2apk-kotlinc",
                        timeoutMs = DEFAULT_COMPILER_TIMEOUT_MS,
                        isCancelled = isBuildCancelled,
                        onLogLine = onLogLine
                    ) {
                        kotlincOut.reset()
                        val ec = PrintStream(kotlincOut, true, "UTF-8").use { ps ->
                            withCompilerClassLoader {
                                K2JVMCompiler().exec(ps, *kotlincArgs.toTypedArray())
                            }
                        }
                        // K2JVMCompiler swallows Throwables and reports INTERNAL_ERROR; surface a
                        // StackOverflowError so runOnLargeStackThread can retry with a bigger stack.
                        if (ec == ExitCode.INTERNAL_ERROR && kotlincOut.toString("UTF-8").contains("StackOverflowError")) {
                            throw StackOverflowError("kotlinc reported StackOverflowError (internal error)")
                        }
                        ec
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (oom: OutOfMemoryError) {
                throw oom
            } catch (t: Throwable) {
                val partialLog = kotlincOut.toString("UTF-8").trim()
                val fullTrace = formatThrowableDetail(t)
                val combinedLog = buildString {
                    if (partialLog.isNotBlank()) {
                        appendLine("=== kotlinc stdout/stderr ===")
                        appendLine(partialLog)
                        appendLine()
                    }
                    appendLine("=== Uncaught Exception / Root Cause ===")
                    appendLine(fullTrace)
                }
                val logFile = saveLogFile(logsDir, "kotlinc.log", combinedLog, savedLogFiles)
                val rootSummary = extractRootCauseSummary(t)
                val crashReport = CompileErrorReportFormatter.formatToolchainCrash("K2JVMCompiler", rootSummary, combinedLog)
                val errFile = CompileErrorReportFormatter.saveCompileErrorsFile(logsDir, crashReport)
                savedLogFiles["compile_errors.txt"] = errFile
                emitLogWithLimit("kotlinc-error", combinedLog, logFile, onLogLine)
                onLogLine("Full Kotlin compiler log saved: ${logFile.absolutePath}")
                return failure(
                    BuildStage.KOTLIN_JAVA_COMPILATION,
                    "${crashReport.summaryText} (full log: ${logFile.name}, ${errFile.name})",
                    savedLogFiles
                )
            }

            val kotlincLog = kotlincOut.toString("UTF-8").trim()
            val kotlincLogFile = if (kotlincLog.isNotBlank()) {
                saveLogFile(logsDir, "kotlinc.log", kotlincLog, savedLogFiles)
            } else null

            if (kotlincLog.isNotBlank()) {
                emitLogWithLimit("kotlinc", kotlincLog, kotlincLogFile, onLogLine)
                onLogLine("Full Kotlin compiler log saved: ${kotlincLogFile?.absolutePath}")
            }
            if (exitCode.code != 0) {
                val report = CompileErrorReportFormatter.formatSourceErrors(
                    toolName = "K2JVMCompiler",
                    rawLog = kotlincLog,
                    isKotlin = true,
                    versionSubstitutions = dependencyBundle.versionSubstitutions,
                    missingUnbundledLibraries = dependencyBundle.missingKnownUnbundled,
                    fallbackMessage = extractPrimaryError(kotlincLog, "Kotlin compilation exited with ${exitCode.name}")
                )
                val errFile = CompileErrorReportFormatter.saveCompileErrorsFile(logsDir, report)
                savedLogFiles["compile_errors.txt"] = errFile
                val suffix = kotlincLogFile?.let { " (full log: ${it.name}, ${errFile.name})" } ?: " (full log: ${errFile.name})"
                return failure(
                    BuildStage.KOTLIN_JAVA_COMPILATION,
                    "${report.summaryText}$suffix",
                    savedLogFiles
                )
            }
        }

        // 7b. Java Compiler (Eclipse ECJ on large-stack thread with -bootclasspath android.jar for ART)
        if (allJavaFiles.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            onStageStart(BuildStage.KOTLIN_JAVA_COMPILATION, "Compiling ${allJavaFiles.size} Java source(s) via Eclipse ECJ…")
            onLogLine("Running Eclipse ECJ on ${allJavaFiles.size} Java source(s) (incl. R.java & BuildConfig.java)…")
            val ecjOut = StringWriter()
            val ecjErr = StringWriter()
            val lambdaStubsDir = if (userJavaFiles.isNotEmpty()) {
                ensureLambdaStubsDir(compileRoot, androidJar, onLogLine)
            } else null
            val bootCpEntries = buildList {
                add(androidJar)
                lambdaStubsDir?.let { add(it) }
            }
            val javaCp = (listOf(classesDir) + dependencyBundle.classpathJars).distinctBy { it.canonicalPath }
            if (effectiveJvmTarget != "1.8") {
                onLogLine(
                    "[ecj-INFO] Using ECJ -1.8 with -bootclasspath android.jar (Android ART has no JDK jrt-fs; " +
                        "ECJ 3.33.0 rejects -bootclasspath at compliance >= 9)."
                )
            }
            val ecjArgs = buildEcjArgs(
                bootclasspathEntries = bootCpEntries,
                classpathEntries = javaCp,
                outputDir = classesDir,
                sourceFiles = allJavaFiles,
                requestedJvmTarget = effectiveJvmTarget,
                forceAndroidBootclasspath = true
            )

            val ecjOk = try {
                runOnLargeStackThread(
                    threadName = "zip2apk-ecj",
                    timeoutMs = DEFAULT_COMPILER_TIMEOUT_MS,
                    isCancelled = isBuildCancelled,
                    onLogLine = onLogLine
                ) {
                    ecjOut.buffer.setLength(0)
                    ecjErr.buffer.setLength(0)
                    withCompilerClassLoader {
                        Main.compile(
                            ecjArgs.toTypedArray(),
                            PrintWriter(ecjOut),
                            PrintWriter(ecjErr),
                            null
                        )
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (oom: OutOfMemoryError) {
                throw oom
            } catch (t: Throwable) {
                val partialErr = buildString {
                    val outText = ecjOut.toString().trim()
                    val errText = ecjErr.toString().trim()
                    if (outText.isNotBlank()) appendLine("=== ecj stdout ===").appendLine(outText)
                    if (errText.isNotBlank()) appendLine("=== ecj stderr ===").appendLine(errText)
                    appendLine("=== Uncaught Exception / Root Cause ===")
                    appendLine(formatThrowableDetail(t))
                }
                val logFile = saveLogFile(logsDir, "ecj.log", partialErr, savedLogFiles)
                val rootSummary = extractRootCauseSummary(t)
                val crashReport = CompileErrorReportFormatter.formatToolchainCrash("Java ECJ", rootSummary, partialErr)
                val errFile = CompileErrorReportFormatter.saveCompileErrorsFile(logsDir, crashReport)
                savedLogFiles["compile_errors.txt"] = errFile
                emitLogWithLimit("ecj-error", partialErr, logFile, onLogLine)
                onLogLine("Full ECJ compiler log saved: ${logFile.absolutePath}")
                return failure(
                    BuildStage.KOTLIN_JAVA_COMPILATION,
                    "${crashReport.summaryText} (full log: ${logFile.name}, ${errFile.name})",
                    savedLogFiles
                )
            }

            val combinedEcj = buildString {
                val errText = ecjErr.toString().trim()
                val outText = ecjOut.toString().trim()
                if (errText.isNotBlank()) appendLine(errText)
                if (outText.isNotBlank()) {
                    if (isNotEmpty()) appendLine("--- stdout ---")
                    appendLine(outText)
                }
            }.trim()

            val ecjLogFile = if (combinedEcj.isNotBlank()) {
                saveLogFile(logsDir, "ecj.log", combinedEcj, savedLogFiles)
            } else null

            if (combinedEcj.isNotBlank()) {
                emitLogWithLimit("ecj", combinedEcj, ecjLogFile, onLogLine)
            }
            if (!ecjOk) {
                val report = CompileErrorReportFormatter.formatSourceErrors(
                    toolName = "Java ECJ",
                    rawLog = combinedEcj,
                    isKotlin = false,
                    versionSubstitutions = dependencyBundle.versionSubstitutions,
                    missingUnbundledLibraries = dependencyBundle.missingKnownUnbundled,
                    fallbackMessage = extractPrimaryError(combinedEcj, "Java ECJ compilation failed.")
                )
                val errFile = CompileErrorReportFormatter.saveCompileErrorsFile(logsDir, report)
                savedLogFiles["compile_errors.txt"] = errFile
                val suffix = ecjLogFile?.let { " (full log: ${it.name}, ${errFile.name})" } ?: " (full log: ${errFile.name})"
                return failure(
                    BuildStage.KOTLIN_JAVA_COMPILATION,
                    "${report.summaryText}$suffix",
                    savedLogFiles
                )
            }
        }

        val compiledClassFiles = classesDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("class", ignoreCase = true) }
            .toList()
        if (compiledClassFiles.isEmpty()) {
            return failure(
                BuildStage.KOTLIN_JAVA_COMPILATION,
                "No .class files produced by Kotlin/Java compilers.",
                savedLogFiles
            )
        }
        // Compile variant-specific BuildConfig.class files so Debug and Release APKs have accurate
        // BuildConfig.DEBUG and BuildConfig.BUILD_TYPE values instead of sharing one class.
        val buildConfigRelPath = "${effectiveNamespace.replace('.', File.separatorChar)}${File.separator}BuildConfig.class"
        val buildConfigInnerPrefix = "${effectiveNamespace.replace('.', File.separatorChar)}${File.separator}BuildConfig$"
        val baseCompiledClasses = if (generatedBuildConfigFile != null) {
            compiledClassFiles.filterNot { classFile ->
                val rel = classFile.relativeTo(classesDir).path
                rel == buildConfigRelPath || rel.startsWith(buildConfigInnerPrefix)
            }
        } else {
            compiledClassFiles
        }

        if (generatedBuildConfigFile != null && (wantDebugApk || wantReleaseVariant)) {
            onStageStart(BuildStage.KOTLIN_JAVA_COMPILATION, "Compiling variant BuildConfig classes…")
        }
        val debugBuildConfigClasses = if (generatedBuildConfigFile != null && wantDebugApk) {
            compileVariantBuildConfig(
                compileRoot = compileRoot,
                variantName = "debug",
                isDebug = true,
                namespace = effectiveNamespace,
                applicationId = debugAppId,
                versionCode = projectInfo.versionCode ?: 1,
                versionName = debugVersionName,
                ecjLevel = effectiveEcjLevel,
                androidJar = androidJar,
                onLogLine = onLogLine,
                customFields = mergedDebugFields
            )
        } else emptyList()

        val releaseBuildConfigClasses = if (generatedBuildConfigFile != null && wantReleaseVariant) {
            compileVariantBuildConfig(
                compileRoot = compileRoot,
                variantName = "release",
                isDebug = false,
                namespace = effectiveNamespace,
                applicationId = releaseAppId,
                versionCode = projectInfo.versionCode ?: 1,
                versionName = releaseVersionName,
                ecjLevel = effectiveEcjLevel,
                androidJar = androidJar,
                onLogLine = onLogLine,
                customFields = mergedReleaseFields
            )
        } else emptyList()

        if (generatedBuildConfigFile != null) {
            val parts = buildList {
                if (debugBuildConfigClasses.isNotEmpty()) {
                    add("debug (DEBUG=true, BUILD_TYPE=debug, id=$debugAppId, ver=$debugVersionName, custom=${mergedDebugFields.size})")
                }
                if (releaseBuildConfigClasses.isNotEmpty()) {
                    add("release (DEBUG=false, BUILD_TYPE=release, id=$releaseAppId, ver=$releaseVersionName, custom=${mergedReleaseFields.size})")
                }
            }
            if (parts.isNotEmpty()) {
                onLogLine("Variant BuildConfig.class prepared: ${parts.joinToString(" & ")}")
            }
        }

        onStageDone(BuildStage.KOTLIN_JAVA_COMPILATION, "Compiled ${compiledClassFiles.size} JVM .class file(s)")

        // Stage 8: DEX Generation via in-process D8 (Debug) and R8 / D8 RELEASE (Release)
        val runtime = Runtime.getRuntime()
        val maxHeapMb = runtime.maxMemory() / (1024L * 1024L)
        val usedHeapMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)
        onLogLine("Heap status before DEX/R8: ${(maxHeapMb - usedHeapMb).coerceAtLeast(0L)} MB headroom ($usedHeapMb MB used / $maxHeapMb MB max)")
        onStageStart(BuildStage.DEX_GENERATION, "Translating bytecode to classes.dex via in-process D8/R8…")
        currentCoroutineContext().ensureActive()

        val dexDebugDir = File(compileRoot, "dex_debug").apply { mkdirs() }
        val dupScan = com.example.engine.gradle.DuplicateClassScanner.scanAndFilter(dependencyBundle.classpathJars)
        dupScan.exclusionReasons.forEach { reason -> onLogLine("[deps-dedupe] $reason") }
        if (dupScan.hasConflicts) {
            val report = com.example.engine.gradle.DuplicateClassScanner.formatConflictReport(dupScan)
            val dupLog = saveLogFile(logsDir, "duplicate_classes.txt", report, savedLogFiles)
            onLogLine("[d8-preflight-ERROR] $report (full log: ${dupLog.name})")
            return failure(BuildStage.DEX_GENERATION, "$report (full log: ${dupLog.name})", savedLogFiles)
        }
        val sharedDepPaths: List<Path> = dupScan.filteredJars.map { it.toPath() }
        val debugProgramPaths: List<Path> = (
            baseCompiledClasses.map { it.toPath() } +
                debugBuildConfigClasses.ifEmpty {
                    compiledClassFiles.filter {
                        val rel = it.relativeTo(classesDir).path
                        rel == buildConfigRelPath || rel.startsWith(buildConfigInnerPrefix)
                    }
                }.map { it.toPath() } +
                sharedDepPaths
            ).distinct()
        val releaseProgramPaths: List<Path> = (
            baseCompiledClasses.map { it.toPath() } +
                releaseBuildConfigClasses.ifEmpty {
                    compiledClassFiles.filter {
                        val rel = it.relativeTo(classesDir).path
                        rel == buildConfigRelPath || rel.startsWith(buildConfigInnerPrefix)
                    }
                }.map { it.toPath() } +
                sharedDepPaths
            ).distinct()

        val debugD8Errors = mutableListOf<String>()
        val debugDiagnosticsHandler = object : DiagnosticsHandler {
            override fun error(error: Diagnostic) {
                val msg = error.diagnosticMessage
                debugD8Errors.add(msg)
                onLogLine("[d8-debug-error] $msg")
            }

            override fun warning(warning: Diagnostic) {
                // Keep log concise
            }
        }

        // Item #10: tree-shake the debug DEX as well (no obfuscation, no optimization) so unused
        // library classes are not dexed. Any failure falls back to the plain D8 debug path below.
        var debugShrunk = false
        if (options.shrinkDebugApk) {
            val debugR8Errors = mutableListOf<String>()
            try {
                val debugR8Handler = object : DiagnosticsHandler {
                    override fun error(error: Diagnostic) {
                        debugR8Errors.add(error.diagnosticMessage)
                    }
                    override fun warning(warning: Diagnostic) {}
                }
                val debugRuleFiles = buildList {
                    if (aaptProguardFile.isFile && aaptProguardFile.length() > 0L) add(aaptProguardFile.toPath())
                    listOf(File(moduleDir, "proguard-rules.pro"), File(projectRoot, "proguard-rules.pro"))
                        .firstOrNull { it.isFile && it.length() > 0L }?.let { add(it.toPath()) }
                    dependencyBundle.aarProguardFiles.filter { it.isFile && it.length() > 0L }.forEach { add(it.toPath()) }
                }
                val debugR8Builder = R8Command.builder(debugR8Handler)
                    .setMinApiLevel(minSdk)
                    .setMode(CompilationMode.DEBUG)
                    .addLibraryFiles(androidJar.toPath())
                    .addProgramFiles(debugProgramPaths)
                    .addProguardConfiguration(buildDefaultR8KeepRules() + listOf("-dontoptimize"), Origin.unknown())
                    .setDisableTreeShaking(false)
                    .setDisableMinification(true)
                    .setOutput(dexDebugDir.toPath(), OutputMode.DexIndexed)
                if (debugRuleFiles.isNotEmpty()) debugR8Builder.addProguardConfigurationFiles(debugRuleFiles)
                com.example.engine.build.BuildLogDeduper.runWithHeartbeat(
                    label = "R8 Debug",
                    intervalMs = COMPILER_HEARTBEAT_INTERVAL_MS,
                    onHeartbeat = onLogLine
                ) {
                    withCompilerClassLoader { R8.run(debugR8Builder.build()) }
                }
                debugShrunk = dexDebugDir.listFiles()?.any { it.isFile && it.name.endsWith(".dex") } == true
                if (debugShrunk) onLogLine("Debug DEX tree-shaken with R8 (-dontobfuscate -dontoptimize).")
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException || t is OutOfMemoryError) throw t
                onLogLine(
                    "[r8-debug-WARN] Debug tree-shaking failed (${debugR8Errors.firstOrNull() ?: extractRootCauseSummary(t)}); " +
                        "using plain D8 debug instead."
                )
            }
            if (!debugShrunk) dexDebugDir.listFiles()?.forEach { it.deleteRecursively() }
        }

        if (!debugShrunk) try {
            val d8DebugCmd = D8Command.builder(debugDiagnosticsHandler)
                .setMinApiLevel(minSdk)
                .setMode(CompilationMode.DEBUG)
                .addLibraryFiles(androidJar.toPath())
                .addProgramFiles(debugProgramPaths)
                .setOutput(dexDebugDir.toPath(), OutputMode.DexIndexed)
                .build()
            com.example.engine.build.BuildLogDeduper.runWithHeartbeat(
                label = "D8 Debug",
                intervalMs = COMPILER_HEARTBEAT_INTERVAL_MS,
                onHeartbeat = onLogLine
            ) {
                withCompilerClassLoader {
                    D8.run(d8DebugCmd)
                }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException || t is OutOfMemoryError) throw t
            val fullTrace = buildString {
                if (debugD8Errors.isNotEmpty()) {
                    appendLine("=== D8 Debug Diagnostics ===")
                    debugD8Errors.forEach { appendLine(it) }
                    appendLine()
                }
                appendLine("=== Exception / Root Cause ===")
                appendLine(formatThrowableDetail(t))
            }
            val d8LogFile = saveLogFile(logsDir, "d8_debug.log", fullTrace, savedLogFiles)
            val detail = debugD8Errors.firstOrNull() ?: extractRootCauseSummary(t)
            onLogLine("[d8-debug-error] $detail (full log: ${d8LogFile.absolutePath})")
            return failure(BuildStage.DEX_GENERATION, "D8 Debug DEX failed: $detail", savedLogFiles)
        }

        val debugDexFiles = dexDebugDir.listFiles()?.filter { it.isFile && it.name.endsWith(".dex") }.orEmpty()
        if (debugDexFiles.isEmpty()) {
            return failure(
                BuildStage.DEX_GENERATION,
                "D8 finished without producing classes.dex.",
                savedLogFiles
            )
        }
        onLogLine("Generated ${debugDexFiles.size} Debug DEX file(s): ${debugDexFiles.joinToString { it.name }}")

        val debugDexTotalBytes = debugDexFiles.sumOf { it.length() }
        var usedDebugDexFallbackForRelease = false
        var releaseDexWarning: String? = null
        var releaseUsedR8Shrink = false
        var releaseDexTotalBytes = 0L
        var releaseDexFiles: List<File> = emptyList()

        if (wantReleaseVariant) {
            val dexReleaseDir = File(compileRoot, "dex_release").apply { mkdirs() }
            val releaseD8Errors = mutableListOf<String>()
            val releaseD8Warnings = mutableListOf<String>()
            val releaseDiagnosticsHandler = object : DiagnosticsHandler {
                override fun error(error: Diagnostic) {
                    val msg = error.diagnosticMessage
                    releaseD8Errors.add(msg)
                    onLogLine("[r8/d8-release-error] $msg")
                }

                override fun warning(warning: Diagnostic) {
                    releaseD8Warnings.add(warning.diagnosticMessage)
                }
            }

            // 8b. Attempt real R8 tree-shaking / shrinking first when enabled
            var r8DexFiles: List<File>? = null
            if (options.enableR8Shrink) {
                currentCoroutineContext().ensureActive()
                val r8OutDir = File(compileRoot, "dex_release_r8").apply { mkdirs() }
                val r8Errors = mutableListOf<String>()
                val r8Warnings = mutableListOf<String>()
                val r8Handler = object : DiagnosticsHandler {
                    override fun error(error: Diagnostic) {
                        val msg = error.diagnosticMessage
                        r8Errors.add(msg)
                        onLogLine("[r8-release-error] $msg")
                    }

                    override fun warning(warning: Diagnostic) {
                        r8Warnings.add(warning.diagnosticMessage)
                    }
                }
                val r8ConfigFiles = buildList {
                    if (aaptProguardFile.isFile && aaptProguardFile.length() > 0L) {
                        add(aaptProguardFile.toPath())
                    }
                    listOf(
                        File(moduleDir, "proguard-rules.pro"),
                        File(projectRoot, "proguard-rules.pro")
                    ).firstOrNull { it.isFile && it.length() > 0L }?.let { add(it.toPath()) }
                    // Item #2: AAR consumer rules (proguard.txt) so libraries keep what they need.
                    dependencyBundle.aarProguardFiles
                        .filter { it.isFile && it.length() > 0L }
                        .forEach { add(it.toPath()) }
                }
                val defaultKeepRules = buildDefaultR8KeepRules()
                onLogLine(
                    "Running in-process R8 shrinking for Release (rules: ${r8ConfigFiles.size} file(s) " +
                        "incl. ${dependencyBundle.aarProguardFiles.size} AAR consumer rule file(s) + safe defaults)…"
                )

                // Item #2: pass 1 is strict (missing-class warnings are real errors); if it fails, pass 2
                // retries with -ignorewarnings and every warning is logged instead of silently swallowed.
                // Lenient from the start (a strict first pass doubles R8 time/RAM on phones); every warning is logged.
                var r8Lenient = true
                while (true) {
                try {
                    r8Errors.clear()
                    r8Warnings.clear()
                    r8OutDir.listFiles()?.forEach { it.deleteRecursively() }
                    val r8CmdBuilder = R8Command.builder(r8Handler)
                        .setMinApiLevel(minSdk)
                        .setMode(CompilationMode.RELEASE)
                        .addLibraryFiles(androidJar.toPath())
                        .addProgramFiles(releaseProgramPaths)
                        .addProguardConfiguration(defaultKeepRules, Origin.unknown())
                        .setDisableTreeShaking(false)
                        .setDisableMinification(true)
                        .setOutput(r8OutDir.toPath(), OutputMode.DexIndexed)
                    if (r8Lenient) {
                        r8CmdBuilder.addProguardConfiguration(listOf("-ignorewarnings"), Origin.unknown())
                    }
                    if (r8ConfigFiles.isNotEmpty()) {
                        r8CmdBuilder.addProguardConfigurationFiles(r8ConfigFiles)
                    }
                    withCompilerClassLoader {
                    com.example.engine.build.BuildLogDeduper.runWithHeartbeat(
                        label = "R8 Release",
                        intervalMs = COMPILER_HEARTBEAT_INTERVAL_MS,
                        onHeartbeat = onLogLine
                    ) {
                        R8.run(r8CmdBuilder.build())
                    }
                    }
                    if (r8Warnings.isNotEmpty()) {
                        val warnLog = saveLogFile(
                            logsDir, "r8_release_warnings.log",
                            r8Warnings.joinToString("\n"), savedLogFiles
                        )
                        onLogLine(
                            "[r8-release-WARN] ${r8Warnings.size} R8 warning(s)" +
                                (if (r8Lenient) " (-ignorewarnings active, warnings only logged)" else "") +
                                ", first: ${r8Warnings.first().lineSequence().first().take(200)} (log: ${warnLog.name})"
                        )
                    }
                    val produced = r8OutDir.listFiles()?.filter { it.isFile && it.name.endsWith(".dex") }.orEmpty()
                    if (produced.isNotEmpty()) {
                        r8DexFiles = produced
                        releaseUsedR8Shrink = true
                    } else {
                        val msg = "R8 completed without error but produced no classes*.dex files."
                        val r8Log = saveLogFile(logsDir, "r8_release.log", msg, savedLogFiles)
                        onLogLine("[r8-release-WARN] $msg Falling back to D8 RELEASE mode (log: ${r8Log.name}).")
                    }
                    break
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException || t is OutOfMemoryError) throw t
                    if (!r8Lenient) {
                        r8Lenient = true
                        onLogLine(
                            "[r8-release-WARN] Strict R8 pass failed: ${r8Errors.firstOrNull() ?: extractRootCauseSummary(t)} " +
                                "— retrying once with -ignorewarnings (warnings will be logged)."
                        )
                        continue
                    }
                    val errSummary = r8Errors.firstOrNull() ?: extractRootCauseSummary(t)
                    val fullR8Trace = buildString {
                        appendLine("=== R8 Release Shrink Failure Details ===")
                        if (r8Errors.isNotEmpty()) {
                            appendLine("Diagnostics errors:")
                            r8Errors.forEach { appendLine("  - $it") }
                        }
                        if (r8Warnings.isNotEmpty()) {
                            appendLine("Diagnostics warnings (${r8Warnings.size}):")
                            r8Warnings.take(40).forEach { appendLine("  - $it") }
                        }
                        appendLine()
                        appendLine("Exception / Root Cause:")
                        appendLine(formatThrowableDetail(t))
                    }
                    val r8Log = saveLogFile(logsDir, "r8_release.log", fullR8Trace, savedLogFiles)
                    onLogLine("[r8-release-WARN] R8 shrinking failed: $errSummary — falling back to D8 RELEASE mode (log: ${r8Log.name}).")
                    break
                }
                }
            } else {
                onLogLine("R8 shrinking disabled by build option; running D8 RELEASE mode directly.")
            }

            // 8c. If R8 wasn't used or failed, compile with real D8 RELEASE mode (no silent Debug fallback!)
            val releaseDexOutcome: Result<List<File>> = if (r8DexFiles != null) {
                Result.success(r8DexFiles)
            } else {
                try {
                    val cmd = D8Command.builder(releaseDiagnosticsHandler)
                        .setMinApiLevel(minSdk)
                        .setMode(CompilationMode.RELEASE)
                        .addLibraryFiles(androidJar.toPath())
                        .addProgramFiles(releaseProgramPaths)
                        .setOutput(dexReleaseDir.toPath(), OutputMode.DexIndexed)
                        .build()
                    withCompilerClassLoader {
                    com.example.engine.build.BuildLogDeduper.runWithHeartbeat(
                        label = "D8 Release",
                        intervalMs = COMPILER_HEARTBEAT_INTERVAL_MS,
                        onHeartbeat = onLogLine
                    ) {
                        D8.run(cmd)
                    }
                    }
                    val produced = dexReleaseDir.listFiles()?.filter { it.isFile && it.name.endsWith(".dex") }.orEmpty()
                    if (produced.isEmpty()) {
                        val msg = "Release D8 exited without error but produced no classes*.dex files."
                        Result.failure(IllegalStateException(msg))
                    } else {
                        Result.success(produced)
                    }
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException || t is OutOfMemoryError) throw t
                    Result.failure(t)
                }
            }

            releaseDexFiles = releaseDexOutcome.getOrElse { err ->
                val errSummary = releaseD8Errors.firstOrNull() ?: extractRootCauseSummary(err)
                val fullTrace = buildString {
                    appendLine("=== Release D8 Failure Details ===")
                    if (releaseD8Errors.isNotEmpty()) {
                        appendLine("Diagnostics errors:")
                        releaseD8Errors.forEach { appendLine("  - $it") }
                    }
                    if (releaseD8Warnings.isNotEmpty()) {
                        appendLine("Diagnostics warnings (${releaseD8Warnings.size}):")
                        releaseD8Warnings.take(40).forEach { appendLine("  - $it") }
                    }
                    appendLine()
                    appendLine("Exception / Root Cause:")
                    appendLine(formatThrowableDetail(err))
                }
                val relLogFile = saveLogFile(logsDir, "d8_release.log", fullTrace, savedLogFiles)
                if (!options.allowDebugDexFallbackForRelease) {
                    val fatalMsg = "Release DEX (D8 RELEASE mode) failed: $errSummary (full log: ${relLogFile.name}). " +
                        "Silent Debug DEX fallback is disabled so Release APK/AAB stays genuine."
                    onLogLine("[d8-release-ERROR] $fatalMsg")
                    return failure(BuildStage.DEX_GENERATION, fatalMsg, savedLogFiles)
                }
                usedDebugDexFallbackForRelease = true
                val warningMsg = "Release DEX (D8 RELEASE mode) failed: $errSummary — fell back to Debug DEX (${debugDexFiles.size} file(s)) because opt-in fallback is enabled. Full log: ${relLogFile.name}"
                releaseDexWarning = warningMsg
                onLogLine("[d8-release-ERROR] Release D8 failed: $errSummary")
                onLogLine("[d8-release-WARN] Using opt-in Debug DEX fallback (${debugDexFiles.joinToString { it.name }}) for Release APK/AAB. Full log saved: ${relLogFile.absolutePath}")
                debugDexFiles
            }

            releaseDexTotalBytes = releaseDexFiles.sumOf { it.length() }
            if (!usedDebugDexFallbackForRelease) {
                val relKb = releaseDexTotalBytes / 1024L
                val dbgKb = debugDexTotalBytes / 1024L
                val savedPct = if (debugDexTotalBytes > 0L && releaseDexTotalBytes < debugDexTotalBytes) {
                    val pct = ((debugDexTotalBytes - releaseDexTotalBytes) * 100.0) / debugDexTotalBytes
                    " (-${"%.1f".format(pct)}% vs Debug ${dbgKb} KB)"
                } else {
                    " (vs Debug ${dbgKb} KB)"
                }
                val engineLabel = if (releaseUsedR8Shrink) "R8 shrunk Release DEX" else "D8 Release DEX"
                onLogLine("Generated ${releaseDexFiles.size} $engineLabel file(s): ${relKb} KB$savedPct [${releaseDexFiles.joinToString { it.name }}]")
            }
        }

        val dexStageDetail = when {
            usedDebugDexFallbackForRelease ->
                "Debug DEX (${debugDexFiles.size} file(s)); Release D8 failed — opt-in Debug DEX fallback (see log)"
            wantReleaseVariant && releaseUsedR8Shrink ->
                "Debug DEX (${debugDexTotalBytes / 1024} KB) + R8 shrunk Release DEX (${releaseDexTotalBytes / 1024} KB)"
            wantReleaseVariant ->
                "Debug DEX (${debugDexTotalBytes / 1024} KB) + D8 Release DEX (${releaseDexTotalBytes / 1024} KB)"
            else ->
                "Generated ${debugDexFiles.size} classes*.dex file(s)"
        }
        onStageDone(BuildStage.DEX_GENERATION, dexStageDetail)

        // Stage 9: APK & AAB Packaging & 16KB page alignment (runs strictly after Stage 8 DEX finishes)
        onStageStart(BuildStage.APK_PACKAGING, "Packaging unsigned APK/AAB & aligning ZIP entries…")
        currentCoroutineContext().ensureActive()

        val appAssetsDirs = buildList {
            listOf(File(moduleDir, "src/main/assets"), File(projectRoot, "src/main/assets"))
                .firstOrNull { it.isDirectory }
                ?.let { add(it) }
            extraModuleDirs.forEach { subDir ->
                File(subDir, "src/main/assets").takeIf { it.isDirectory }?.let { add(it) }
            }
            addAll(dependencyBundle.aarAssetDirs)
        }.distinctBy { it.canonicalPath }
        val jniLibDirs = buildList {
            listOf(File(moduleDir, "src/main/jniLibs"), File(projectRoot, "src/main/jniLibs"))
                .firstOrNull { it.isDirectory }
                ?.let { add(it) }
            extraModuleDirs.forEach { subDir ->
                File(subDir, "src/main/jniLibs").takeIf { it.isDirectory }?.let { add(it) }
            }
            addAll(dependencyBundle.aarJniDirs)
        }.distinctBy { it.canonicalPath }
        val javaResourceDirs = buildList {
            listOf(File(moduleDir, "src/main/resources"), File(projectRoot, "src/main/resources"))
                .firstOrNull { it.isDirectory }
                ?.let { add(it) }
            extraModuleDirs.forEach { subDir ->
                File(subDir, "src/main/resources").takeIf { it.isDirectory }?.let { add(it) }
            }
        }.distinctBy { it.canonicalPath }
        val mergedServicesMap = collectMergedServiceProviders(dependencyBundle.classpathJars, javaResourceDirs)
        if (mergedServicesMap.isNotEmpty()) {
            onLogLine("Collected ${mergedServicesMap.size} merged META-INF/services provider file(s) for ServiceLoader/coroutines.")
        }

        // If a variant defines applicationIdSuffix, link a dedicated manifest+resources APK for that variant
        // so ${applicationId} authorities/permissions and package name match BuildConfig.APPLICATION_ID.
        val debugResourcesApk = if (wantDebugApk && debugAppId != effectiveAppId) {
            linkVariantResourcesApk(
                compileRoot = compileRoot,
                variantName = "debug",
                variantAppId = debugAppId,
                namespace = effectiveNamespace,
                sourceManifest = manifestFile,
                libraryManifestFiles = libraryManifestFiles,
                androidJar = androidJar,
                aapt2Executable = aapt2Executable,
                minSdk = minSdk,
                targetSdk = targetSdk,
                versionCode = projectInfo.versionCode ?: 1,
                versionName = debugVersionName,
                extraPackages = extraPackages,
                compiledResArchives = compiledResArchives,
                onLogLine = onLogLine
            ) ?: resourcesApk
        } else resourcesApk

        val releaseResourcesApk = if (wantReleaseApk && releaseAppId != effectiveAppId) {
            linkVariantResourcesApk(
                compileRoot = compileRoot,
                variantName = "release",
                variantAppId = releaseAppId,
                namespace = effectiveNamespace,
                sourceManifest = manifestFile,
                libraryManifestFiles = libraryManifestFiles,
                androidJar = androidJar,
                aapt2Executable = aapt2Executable,
                minSdk = minSdk,
                targetSdk = targetSdk,
                versionCode = projectInfo.versionCode ?: 1,
                versionName = releaseVersionName,
                extraPackages = extraPackages,
                compiledResArchives = compiledResArchives,
                onLogLine = onLogLine
            ) ?: resourcesApk
        } else resourcesApk

        val moduleName = projectInfo.appModuleName ?: "app"
        var unsignedDebugApk: File? = null
        var unsignedReleaseApk: File? = null
        var unsignedReleaseAab: File? = null

        if (options.abiFilters.isNotEmpty()) {
            onLogLine("ABI filter active: packaging only [${options.abiFilters.sorted().joinToString()}] native libraries.")
        } else {
            onLogLine("ABI mode: universal (all available native ABIs included).")
        }

        if (wantDebugApk) {
            val rawApk = File(compileRoot, "$moduleName-debug-unaligned.apk")
            val alignedApk = File(compileRoot, "$moduleName-debug-unsigned.apk")
            assembleApkArchive(
                resourcesApk = debugResourcesApk,
                dexFiles = debugDexFiles,
                assetsDirs = appAssetsDirs,
                jniLibDirs = jniLibDirs,
                destApk = rawApk,
                abiFilters = options.abiFilters,
                javaResourceDirs = javaResourceDirs,
                mergedServices = mergedServicesMap
            )
            val alignMethod = alignApk(rawApk, alignedApk, zipalignExecutable, onLogLine)
            onLogLine("Packaged & 16KB-aligned Debug APK ($alignMethod): ${alignedApk.name} (${alignedApk.length() / 1024} KB)")
            unsignedDebugApk = alignedApk
        }

        if (wantReleaseVariant) {
            if (wantReleaseApk) {
                val rawRel = File(compileRoot, "$moduleName-release-unaligned.apk")
                val alignedRel = File(compileRoot, "$moduleName-release-unsigned.apk")
                assembleApkArchive(
                    resourcesApk = releaseResourcesApk,
                    dexFiles = releaseDexFiles,
                    assetsDirs = appAssetsDirs,
                    jniLibDirs = jniLibDirs,
                    destApk = rawRel,
                    abiFilters = options.abiFilters,
                    javaResourceDirs = javaResourceDirs,
                    mergedServices = mergedServicesMap
                )
                val alignMethod = alignApk(rawRel, alignedRel, zipalignExecutable, onLogLine)
                val modeTag = when {
                    usedDebugDexFallbackForRelease -> " (DEBUG DEX fallback!)"
                    releaseUsedR8Shrink -> " (R8 shrunk)"
                    else -> " (D8 RELEASE)"
                }
                onLogLine("Packaged & 16KB-aligned Release APK ($alignMethod): ${alignedRel.name} (${alignedRel.length() / 1024} KB)$modeTag")
                unsignedReleaseApk = alignedRel
            }

            if (options.buildReleaseAab && protoReady && resourcesProtoApk.isFile) {
                val aabUnsignedFile = File(compileRoot, "$moduleName-release-unsigned.aab")
                try {
                    com.example.engine.aab.LocalAabBuilder().buildUnsignedAab(
                        protoResourcesZip = resourcesProtoApk,
                        dexFiles = releaseDexFiles,
                        assetsDirs = appAssetsDirs,
                        jniLibDirs = jniLibDirs,
                        outputUnsignedAab = aabUnsignedFile,
                        abiFilters = options.abiFilters,
                        javaResourceDirs = javaResourceDirs,
                        mergedServices = mergedServicesMap
                    )
                    onLogLine("Packaged unsigned Release AAB: ${aabUnsignedFile.name} (${aabUnsignedFile.length() / 1024} KB)")
                    unsignedReleaseAab = aabUnsignedFile
                    if (usedDebugDexFallbackForRelease && aabWarning == null) {
                        aabWarning = "Release AAB used opt-in Debug DEX fallback because D8 RELEASE mode failed (see d8_release.log)."
                    }
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException || t is OutOfMemoryError) throw t
                    val detail = extractRootCauseSummary(t)
                    val aabLog = saveLogFile(logsDir, "aab.log", formatThrowableDetail(t), savedLogFiles)
                    aabWarning = "Release AAB packaging failed: $detail (full log: ${aabLog.name})"
                    onLogLine("[aab-ERROR] $aabWarning")
                }
            }
        }

        val pkgSummary = buildList {
            if (unsignedDebugApk != null) add("Debug APK")
            if (unsignedReleaseApk != null) add("Release APK")
            if (unsignedReleaseAab != null) add("Release AAB")
        }.joinToString(" + ").ifBlank { "APK archive" }
        onStageDone(BuildStage.APK_PACKAGING, "Packaged $pkgSummary (16KB page aligned)")

        return NativeCompilationResult(
            success = true,
            unsignedDebugApk = unsignedDebugApk,
            unsignedReleaseApk = unsignedReleaseApk,
            unsignedReleaseAab = unsignedReleaseAab,
            compilerLogFiles = savedLogFiles,
            usedDebugDexFallbackForRelease = usedDebugDexFallbackForRelease,
            releaseDexWarning = releaseDexWarning,
            aabWarning = aabWarning
        )
    }

    /**
     * Temporarily applies [overrides] to JVM [System.getProperties] and guarantees every modified
     * or newly added key is restored (or cleared) in `finally` so builds never leak global state.
     */
    internal fun <T> withTemporarySystemProperties(
        overrides: Map<String, String?>,
        block: () -> T
    ): T {
        val previous = LinkedHashMap<String, String?>(overrides.size)
        overrides.forEach { (key, value) ->
            previous[key] = runCatching { System.getProperty(key) }.getOrNull()
            runCatching {
                if (value == null) System.clearProperty(key) else System.setProperty(key, value)
            }
        }
        return try {
            block()
        } finally {
            previous.forEach { (key, oldValue) ->
                runCatching {
                    if (oldValue == null) System.clearProperty(key) else System.setProperty(key, oldValue)
                }
            }
        }
    }

    internal fun buildDefaultR8KeepRules(): List<String> = listOf(
        "-dontobfuscate",
        // Item #2: no blanket "-dontwarn **" / "-ignorewarnings". Only well-known compile-time-only packages.
        "-dontwarn javax.annotation.**",
        "-dontwarn org.jetbrains.annotations.**",
        "-dontwarn org.checkerframework.**",
        "-dontwarn com.google.errorprone.annotations.**",
        "-dontwarn kotlin.Metadata",
        "-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable",
        "-keep class kotlin.Metadata { *; }",
        "-keep class * extends android.app.Activity { <init>(...); }",
        "-keep class * extends android.app.Application { <init>(...); }",
        "-keep class * extends android.app.Service { <init>(...); }",
        "-keep class * extends android.content.BroadcastReceiver { <init>(...); }",
        "-keep class * extends android.content.ContentProvider { <init>(...); }",
        "-keep class * extends android.view.View { public <init>(android.content.Context); public <init>(android.content.Context, android.util.AttributeSet); public <init>(android.content.Context, android.util.AttributeSet, int); public void set*(...); }",
        "-keepclassmembers class * extends java.lang.Enum { public static **[] values(); public static ** valueOf(java.lang.String); }",
        "-keepclassmembers class * implements android.os.Parcelable { public static final ** CREATOR; }",
        "-keepclassmembers class **.R\$* { public static <fields>; }",
        "-keepclassmembers class **.BuildConfig { public static <fields>; }"
    )

    internal fun resolveAdaptiveStackSizes(): LongArray {
        val arch = runCatching { System.getProperty("os.arch") }.getOrNull().orEmpty().lowercase()
        val is64Bit = arch.contains("64") || arch.contains("aarch64") || arch.contains("x86_64") || arch.contains("amd64")
        val maxHeapBytes = Runtime.getRuntime().maxMemory()
        return if (!is64Bit || maxHeapBytes in 1L..LOW_HEAP_THRESHOLD_BYTES) {
            STACK_SIZES_32BIT_OR_LOW_RAM_BYTES
        } else {
            STACK_SIZES_64BIT_BYTES
        }
    }

    internal fun isStackOverflow(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 16) {
            if (cur is StackOverflowError) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    /**
     * Executes [block] on a dedicated worker thread sized adaptively by CPU architecture and heap
     * (64 MB -> 32 MB -> 16 MB -> 8 MB on 64-bit; 16 MB -> 8 MB on 32-bit or low-heap devices),
     * preventing both ART 1 MB StackOverflowError and aggressive 256 MB virtual-space OOM failures.
     */
    internal fun <T> runOnLargeStackThread(
        threadName: String,
        preferredStackBytes: Long? = null,
        timeoutMs: Long = DEFAULT_COMPILER_TIMEOUT_MS,
        isCancelled: () -> Boolean = { false },
        onLogLine: (String) -> Unit = {},
        block: () -> T
    ): T {
        val adaptive = resolveAdaptiveStackSizes()
        val sizesToTry = buildList {
            if (preferredStackBytes != null) {
                add(preferredStackBytes)
                adaptive.filter { it < preferredStackBytes }.forEach { add(it) }
            } else {
                addAll(adaptive.toList())
            }
        }
        val group = ThreadGroup("zip2apk-compiler-group")
        var lastOom: OutOfMemoryError? = null
        var lastStackOverflow: Throwable? = null
        val maxHeapBytes = Runtime.getRuntime().maxMemory()
        val escalation = when {
            adaptive !== STACK_SIZES_64BIT_BYTES -> LongArray(0)
            maxHeapBytes >= 768L * 1024L * 1024L -> STACK_ESCALATION_BYTES
            maxHeapBytes >= 512L * 1024L * 1024L -> longArrayOf(128L * 1024L * 1024L)
            else -> LongArray(0)
        }
        val queue = ArrayDeque(sizesToTry)
        var escalated = false

        while (queue.isNotEmpty()) {
            val stackBytes = queue.removeFirst()
            var outcome: T? = null
            var failure: Throwable? = null
            val worker = Thread(
                group,
                Runnable {
                    try {
                        outcome = block()
                    } catch (t: Throwable) {
                        failure = t
                    }
                },
                threadName,
                stackBytes
            ).apply {
                isDaemon = true
            }
            try {
                worker.start()
            } catch (oom: OutOfMemoryError) {
                lastOom = oom
                val requestedMb = stackBytes / (1024L * 1024L)
                onLogLine("[compiler-thread-WARN] Could not allocate ${requestedMb} MB thread stack (${oom.message ?: "OOM"}); trying smaller stack…")
                continue
            }
            val allocatedMb = stackBytes / (1024L * 1024L)
            onLogLine("Compiler thread '$threadName' started with ${allocatedMb} MB stack")
            val startedAtMs = System.currentTimeMillis()
            var lastHeartbeatMs = startedAtMs
            while (worker.isAlive) {
                if (isCancelled()) {
                    worker.interrupt()
                    runCatching { worker.join(500L) }
                    throw kotlinx.coroutines.CancellationException("Compiler thread '$threadName' cancelled.")
                }
                val now = System.currentTimeMillis()
                val elapsedMs = now - startedAtMs
                if (timeoutMs > 0L && elapsedMs >= timeoutMs) {
                    worker.interrupt()
                    runCatching { worker.join(1_500L) }
                    val sec = elapsedMs / 1000L
                    throw java.util.concurrent.TimeoutException(
                        "Compiler thread '$threadName' timed out after ${sec}s on a ${allocatedMb} MB stack."
                    )
                }
                if (now - lastHeartbeatMs >= COMPILER_HEARTBEAT_INTERVAL_MS) {
                    lastHeartbeatMs = now
                    onLogLine("Still running '$threadName' (${elapsedMs / 1000L}s elapsed, ${allocatedMb} MB stack)…")
                }
                worker.join(500L)
            }
            val err = failure
            if (err != null && isStackOverflow(err)) {
                lastStackOverflow = err
                // Item #12: retry the same work with a bigger stack (128 MB, then 256 MB).
                if (!escalated) {
                    escalated = true
                    queue.clear()
                    queue.addAll(escalation.filter { it > stackBytes }.toList())
                }
                if (queue.isNotEmpty()) {
                    onLogLine(
                        "[compiler-thread-WARN] StackOverflowError on a ${allocatedMb} MB stack; " +
                            "retrying '$threadName' with a ${queue.first() / (1024L * 1024L)} MB stack."
                    )
                    continue
                }
            }
            err?.let { throw it }
            @Suppress("UNCHECKED_CAST")
            return outcome as T
        }

        throw lastStackOverflow ?: lastOom ?: OutOfMemoryError("Unable to start compiler thread '$threadName'.")
    }

    private fun saveLogFile(
        logsDir: File,
        fileName: String,
        content: String,
        registry: MutableMap<String, File>
    ): File {
        logsDir.mkdirs()
        val file = File(logsDir, fileName)
        runCatching {
            file.writeText(content, StandardCharsets.UTF_8)
            registry[fileName] = file
        }
        return file
    }

    private fun emitLogWithLimit(
        tag: String,
        text: String,
        savedFile: File?,
        onLogLine: (String) -> Unit
    ) {
        val lines = text.lines()
        lines.take(COMPILER_LOG_PREVIEW_LINES).forEach { onLogLine("[$tag] $it") }
        if (lines.size > COMPILER_LOG_PREVIEW_LINES) {
            val remaining = lines.size - COMPILER_LOG_PREVIEW_LINES
            val fileNote = savedFile?.let { "; full log saved to ${it.absolutePath}" }.orEmpty()
            onLogLine("[$tag] ... ($remaining more line(s) not shown$fileNote)")
        }
    }

    internal fun formatOomDetail(t: Throwable): String? {
        val hasOom = buildThrowableChain(t).any { it is OutOfMemoryError }
        if (!hasOom) return null
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        return "Low device memory (heap ${usedMb} MB / ${maxMb} MB). Close background apps and retry with a smaller project."
    }

    internal fun extractRootCauseSummary(t: Throwable): String {
        val chain = buildThrowableChain(t)
        val outer = chain.first()
        val root = chain.last()
        val outerDesc = "${outer::class.java.name}: ${outer.message ?: "(no message)"}"
        val base = if (root !== outer) {
            val rootDesc = "${root::class.java.name}: ${root.message ?: "(no message)"}"
            "$outerDesc | Root cause: $rootDesc"
        } else {
            outerDesc
        }
        val oomHint = formatOomDetail(t)
        return if (oomHint != null) "$base — $oomHint" else base
    }

    internal fun formatThrowableDetail(t: Throwable): String = buildString {
        formatOomDetail(t)?.let { appendLine("Memory: $it") }
        val chain = buildThrowableChain(t)
        chain.forEachIndexed { idx, ex ->
            if (idx > 0) append("Caused by: ")
            appendLine("${ex::class.java.name}: ${ex.message ?: "(no message)"}")
            val frameLimit = if (idx == chain.lastIndex) 20 else 10
            ex.stackTrace.take(frameLimit).forEach { frame ->
                appendLine("    at $frame")
            }
            if (ex.stackTrace.size > frameLimit) {
                appendLine("    ... (${ex.stackTrace.size - frameLimit} more frame(s))")
            }
        }
    }

    private fun buildThrowableChain(t: Throwable): List<Throwable> {
        val chain = mutableListOf<Throwable>()
        val seen = java.util.IdentityHashMap<Throwable, Boolean>()
        var current: Throwable? = t
        while (current != null && seen.put(current, true) == null && chain.size < 10) {
            chain.add(current)
            current = current.cause
        }
        return chain
    }

    /**
     * Picks the real diagnostic or exception header + deepest `Caused by:` instead of
     * returning the last line of a stack trace (e.g. `... 12 more` or `Thread.run`).
     */
    internal fun extractPrimaryError(logText: String, fallback: String): String {
        val nonBlank = logText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (nonBlank.isEmpty()) return fallback

        val errorDiagRegex = Regex("""(?<![A-Za-z0-9_])error:\s""", RegexOption.IGNORE_CASE)
        val compilerDiag = nonBlank.firstOrNull { line ->
            !line.startsWith("at ") &&
                !line.startsWith("Caused by:", ignoreCase = true) &&
                (errorDiagRegex.containsMatchIn(line) ||
                    line.startsWith("e: ") ||
                    Regex("""^\d+\.\s+ERROR\s+in\b""").containsMatchIn(line))
        }
        if (compilerDiag != null) return compilerDiag

        val exceptionHeader = nonBlank.firstOrNull { line ->
            !line.startsWith("at ") &&
                !line.startsWith("===") &&
                (line.contains("Exception") || line.contains("Error:") || line.contains("OutOfMemoryError") || line.contains("StackOverflowError"))
        }
        val deepestCause = nonBlank.lastOrNull { it.startsWith("Caused by:", ignoreCase = true) }
        if (exceptionHeader != null) {
            return if (deepestCause != null && deepestCause != exceptionHeader) {
                "$exceptionHeader | $deepestCause"
            } else {
                exceptionHeader
            }
        }

        // Fall back to the first meaningful non-stack-frame line instead of the trailing line
        return nonBlank.firstOrNull { !it.startsWith("at ") && !it.startsWith("... ") }
            ?: nonBlank.first()
    }

    internal fun detectModulePackageName(moduleDir: File): String? {
        for (gradleName in listOf("build.gradle.kts", "build.gradle")) {
            val gradleFile = File(moduleDir, gradleName)
            if (!gradleFile.isFile) continue
            val text = runCatching { gradleFile.readText(StandardCharsets.UTF_8) }.getOrNull().orEmpty()
            val nsMatch = Regex("""\bnamespace\s*=?\s*["']([A-Za-z0-9_.]+)["']""").find(text)
            if (nsMatch != null) return nsMatch.groupValues[1]
        }
        val manifestFile = File(moduleDir, "src/main/AndroidManifest.xml")
        if (manifestFile.isFile) {
            val xml = runCatching { manifestFile.readText(StandardCharsets.UTF_8) }.getOrNull().orEmpty()
            val pkgMatch = Regex("""<manifest\b[^>]*\bpackage\s*=\s*["']([A-Za-z0-9_.]+)["']""").find(xml)
            if (pkgMatch != null) return pkgMatch.groupValues[1]
        }
        return null
    }

    internal fun prepareStagedManifest(
        sourceManifest: File,
        destManifest: File,
        namespace: String,
        applicationId: String,
        libraryManifestFiles: List<File> = emptyList(),
        onLogLine: (String) -> Unit = {}
    ): Int {
        var xml = sourceManifest.readText(StandardCharsets.UTF_8)
        // aapt2 does not resolve Gradle manifest placeholders, so do the common ones here.
        xml = xml.replace("\${applicationId}", applicationId)
            .replace("\${packageName}", applicationId)
        val hasManifestPkg = Regex("""<manifest\b[^>]*\bpackage\s*=""").containsMatchIn(xml)
        if (!hasManifestPkg) {
            xml = xml.replaceFirst("<manifest", "<manifest package=\"$namespace\"")
        }
        if (libraryManifestFiles.isEmpty() && !xml.contains("tools:")) {
            destManifest.writeText(xml, StandardCharsets.UTF_8)
            return 0
        }

        val mergedResult = runCatching {
            val dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            val builder = dbf.newDocumentBuilder()
            val androidNs = "http://schemas.android.com/apk/res/android"
            val toolsNs = "http://schemas.android.com/tools"

            fun parseXml(raw: String): org.w3c.dom.Document {
                val substituted = raw
                    .replace("\${applicationId}", applicationId)
                    .replace("\${packageName}", applicationId)
                return builder.parse(org.xml.sax.InputSource(java.io.StringReader(substituted)))
            }

            fun childElements(parent: org.w3c.dom.Element): List<org.w3c.dom.Element> {
                val out = mutableListOf<org.w3c.dom.Element>()
                val nodes = parent.childNodes
                for (i in 0 until nodes.length) {
                    val n = nodes.item(i)
                    if (n is org.w3c.dom.Element) out.add(n)
                }
                return out
            }

            fun elementKey(el: org.w3c.dom.Element): String {
                val tag = el.localName ?: el.tagName
                val name = el.getAttributeNS(androidNs, "name").ifBlank { el.getAttribute("android:name") }
                if (name.isNotBlank()) return "$tag:$name"
                val glEs = el.getAttributeNS(androidNs, "glEsVersion").ifBlank { el.getAttribute("android:glEsVersion") }
                if (glEs.isNotBlank()) return "$tag:glEs:$glEs"
                return ""
            }

            fun stripToolsAttributes(el: org.w3c.dom.Element) {
                val attrs = el.attributes
                val toRemove = mutableListOf<String>()
                for (i in 0 until attrs.length) {
                    val a = attrs.item(i)
                    if (a.namespaceURI == toolsNs || a.nodeName.startsWith("tools:")) {
                        toRemove.add(a.nodeName)
                    }
                }
                toRemove.forEach { el.removeAttribute(it) }
                childElements(el).forEach { stripToolsAttributes(it) }
            }

            val appDoc = parseXml(xml)
            val appManifest = appDoc.documentElement
            if (!appManifest.hasAttribute("xmlns:android")) {
                appManifest.setAttribute("xmlns:android", androidNs)
            }
            if (!appManifest.hasAttribute("package")) {
                appManifest.setAttribute("package", namespace)
            }

            val rootMergeTags = setOf(
                "uses-permission",
                "uses-permission-sdk-23",
                "permission",
                "permission-group",
                "permission-tree",
                "uses-feature",
                "queries",
                "uses-library"
            )
            val appMergeTags = setOf("activity", "activity-alias", "service", "receiver", "provider", "meta-data", "property", "uses-library")
            val componentChildMergeTags = setOf("meta-data", "property")

            val seenRootKeys = mutableMapOf<String, org.w3c.dom.Element>()
            val removedRootKeys = mutableSetOf<String>()
            val replacedRootKeys = mutableSetOf<String>()
            var hasQueries = false
            val seenQueriesKeys = mutableSetOf<String>()

            fun queriesChildKey(el: org.w3c.dom.Element): String {
                val qTag = el.localName ?: el.tagName
                val pkg = el.getAttributeNS(androidNs, "name").ifBlank { el.getAttribute("android:name") }
                val auth = el.getAttributeNS(androidNs, "authorities").ifBlank { el.getAttribute("android:authorities") }
                return when (qTag) {
                    "package" -> if (pkg.isNotBlank()) "package:$pkg" else ""
                    "provider" -> if (auth.isNotBlank()) "provider:$auth" else ""
                    "intent" -> {
                        val action = childElements(el).firstOrNull { (it.localName ?: it.tagName) == "action" }
                            ?.let { it.getAttributeNS(androidNs, "name").ifBlank { it.getAttribute("android:name") } }.orEmpty()
                        val data = childElements(el).firstOrNull { (it.localName ?: it.tagName) == "data" }
                            ?.let { it.getAttributeNS(androidNs, "scheme").ifBlank { it.getAttribute("android:scheme") } }.orEmpty()
                        val mime = childElements(el).firstOrNull { (it.localName ?: it.tagName) == "data" }
                            ?.let { it.getAttributeNS(androidNs, "mimeType").ifBlank { it.getAttribute("android:mimeType") } }.orEmpty()
                        if (action.isNotBlank() || data.isNotBlank() || mime.isNotBlank()) "intent:$action|$data|$mime" else ""
                    }
                    else -> ""
                }
            }

            childElements(appManifest).forEach { el ->
                val tag = el.localName ?: el.tagName
                if (tag == "queries") {
                    hasQueries = true
                    childElements(el).forEach { q ->
                        val qk = queriesChildKey(q)
                        if (qk.isNotEmpty()) seenQueriesKeys.add(qk)
                    }
                }
                val key = elementKey(el)
                val nodeAction = el.getAttributeNS(toolsNs, "node").ifBlank { el.getAttribute("tools:node") }
                if (key.isNotEmpty()) {
                    if (nodeAction == "remove" || nodeAction == "removeAll") {
                        removedRootKeys.add(key)
                    } else if (nodeAction == "replace") {
                        replacedRootKeys.add(key)
                        seenRootKeys.putIfAbsent(key, el)
                    } else {
                        seenRootKeys.putIfAbsent(key, el)
                    }
                }
            }

            var appElement = childElements(appManifest).firstOrNull { (it.localName ?: it.tagName) == "application" }
            val existingAppElements = mutableMapOf<String, org.w3c.dom.Element>()
            val removedAppKeys = mutableSetOf<String>()
            val replacedAppKeys = mutableSetOf<String>()
            appElement?.let { appEl ->
                childElements(appEl).forEach { el ->
                    val key = elementKey(el)
                    val nodeAction = el.getAttributeNS(toolsNs, "node").ifBlank { el.getAttribute("tools:node") }
                    if (key.isNotEmpty()) {
                        if (nodeAction == "remove" || nodeAction == "removeAll") {
                            removedAppKeys.add(key)
                        } else if (nodeAction == "replace") {
                            replacedAppKeys.add(key)
                            existingAppElements.putIfAbsent(key, el)
                        } else {
                            existingAppElements.putIfAbsent(key, el)
                        }
                    }
                }
            }

            var mergedCount = 0
            for (libFile in libraryManifestFiles) {
                if (!libFile.isFile) continue
                val libDoc = runCatching { parseXml(libFile.readText(StandardCharsets.UTF_8)) }.getOrElse { err ->
                    onLogLine("[manifest-WARN] Skipping unreadable library manifest ${libFile.name}: ${err.message}")
                    continue
                }
                val libRoot = libDoc.documentElement ?: continue
                childElements(libRoot).forEach { child ->
                    val tag = child.localName ?: child.tagName
                    // Always ignore library <uses-sdk>; app minSdk/targetSdk passed to aapt2 wins.
                    if (tag == "uses-sdk") return@forEach
                    val libNodeAction = child.getAttributeNS(toolsNs, "node").ifBlank { child.getAttribute("tools:node") }
                    if (libNodeAction == "remove" || libNodeAction == "removeAll") return@forEach

                    if (tag in rootMergeTags) {
                        val key = elementKey(child)
                        if (tag == "queries") {
                            if (hasQueries) {
                                val existingQueries = childElements(appManifest).first { (it.localName ?: it.tagName) == "queries" }
                                childElements(child).forEach { qChild ->
                                    val qk = queriesChildKey(qChild)
                                    if (qk.isEmpty() || seenQueriesKeys.add(qk)) {
                                        val imported = appDoc.importNode(qChild, true) as org.w3c.dom.Element
                                        stripToolsAttributes(imported)
                                        existingQueries.appendChild(imported)
                                        mergedCount++
                                    }
                                }
                            } else {
                                val imported = appDoc.importNode(child, true) as org.w3c.dom.Element
                                stripToolsAttributes(imported)
                                childElements(imported).forEach { q ->
                                    val qk = queriesChildKey(q)
                                    if (qk.isNotEmpty()) seenQueriesKeys.add(qk)
                                }
                                appManifest.insertBefore(imported, appElement)
                                hasQueries = true
                                mergedCount++
                            }
                        } else if (key.isEmpty() || (key !in seenRootKeys && key !in removedRootKeys)) {
                            val imported = appDoc.importNode(child, true) as org.w3c.dom.Element
                            stripToolsAttributes(imported)
                            appManifest.insertBefore(imported, appElement)
                            if (key.isNotEmpty()) seenRootKeys[key] = imported
                            mergedCount++
                        } else if (libNodeAction == "replace" && key !in replacedRootKeys && key !in removedRootKeys) {
                            val oldEl = seenRootKeys[key]
                            if (oldEl != null) {
                                val imported = appDoc.importNode(child, true) as org.w3c.dom.Element
                                stripToolsAttributes(imported)
                                appManifest.replaceChild(imported, oldEl)
                                seenRootKeys[key] = imported
                                mergedCount++
                            }
                        }
                    } else if (tag == "application") {
                        val libAppChildren = childElements(child).filter { (it.localName ?: it.tagName) in appMergeTags }
                        if (libAppChildren.isNotEmpty() && appElement == null) {
                            appElement = appDoc.createElement("application")
                            appManifest.appendChild(appElement)
                        }
                        val targetApp = appElement ?: return@forEach
                        libAppChildren.forEach { appChild ->
                            val key = elementKey(appChild)
                            val childAction = appChild.getAttributeNS(toolsNs, "node").ifBlank { appChild.getAttribute("tools:node") }
                            if (childAction == "remove" || childAction == "removeAll") return@forEach
                            if (key.isNotEmpty() && key in removedAppKeys) {
                                return@forEach
                            }
                            val existing = if (key.isNotEmpty()) existingAppElements[key] else null
                            if (existing == null) {
                                val imported = appDoc.importNode(appChild, true) as org.w3c.dom.Element
                                stripToolsAttributes(imported)
                                targetApp.appendChild(imported)
                                if (key.isNotEmpty()) existingAppElements[key] = imported
                                mergedCount++
                            } else if (childAction == "replace" && key !in replacedAppKeys) {
                                val imported = appDoc.importNode(appChild, true) as org.w3c.dom.Element
                                stripToolsAttributes(imported)
                                targetApp.replaceChild(imported, existing)
                                existingAppElements[key] = imported
                                mergedCount++
                            } else {
                                // Merge missing child <meta-data>/<property> entries (e.g. androidx.startup.InitializationProvider)
                                val libSubChildren = childElements(appChild).filter {
                                    (it.localName ?: it.tagName) in componentChildMergeTags
                                }
                                if (libSubChildren.isNotEmpty()) {
                                    val existingChildKeys = mutableSetOf<String>()
                                    val removedChildKeys = mutableSetOf<String>()
                                    childElements(existing).forEach { ec ->
                                        val ck = elementKey(ec)
                                        val cAction = ec.getAttributeNS(toolsNs, "node").ifBlank { ec.getAttribute("tools:node") }
                                        if (ck.isNotEmpty()) {
                                            if (cAction == "remove" || cAction == "removeAll") removedChildKeys.add(ck)
                                            existingChildKeys.add(ck)
                                        }
                                    }
                                    libSubChildren.forEach { sc ->
                                        val scAction = sc.getAttributeNS(toolsNs, "node").ifBlank { sc.getAttribute("tools:node") }
                                        if (scAction == "remove" || scAction == "removeAll") return@forEach
                                        val ck = elementKey(sc)
                                        if (ck.isEmpty() || (ck !in existingChildKeys && ck !in removedChildKeys)) {
                                            val importedSub = appDoc.importNode(sc, true) as org.w3c.dom.Element
                                            stripToolsAttributes(importedSub)
                                            existing.appendChild(importedSub)
                                            if (ck.isNotEmpty()) existingChildKeys.add(ck)
                                            mergedCount++
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (mergedCount == 0 && !xml.contains("tools:")) {
                destManifest.writeText(xml, StandardCharsets.UTF_8)
                0
            } else {
                // Drop merge-only tools:node="remove" directives from the final manifest and strip remaining tools:* attrs.
                childElements(appManifest).forEach { el ->
                    val act = el.getAttributeNS(toolsNs, "node").ifBlank { el.getAttribute("tools:node") }
                    if (act == "remove" || act == "removeAll") {
                        appManifest.removeChild(el)
                    }
                }
                appElement?.let { appEl ->
                    childElements(appEl).forEach { el ->
                        val act = el.getAttributeNS(toolsNs, "node").ifBlank { el.getAttribute("tools:node") }
                        if (act == "remove" || act == "removeAll") {
                            appEl.removeChild(el)
                        }
                    }
                }
                stripToolsAttributes(appManifest)
                val transformer = javax.xml.transform.TransformerFactory.newInstance().newTransformer().apply {
                    setOutputProperty(javax.xml.transform.OutputKeys.ENCODING, "UTF-8")
                    setOutputProperty(javax.xml.transform.OutputKeys.INDENT, "yes")
                    setOutputProperty(javax.xml.transform.OutputKeys.OMIT_XML_DECLARATION, "no")
                }
                val sw = StringWriter()
                transformer.transform(
                    javax.xml.transform.dom.DOMSource(appDoc),
                    javax.xml.transform.stream.StreamResult(sw)
                )
                destManifest.writeText(sw.toString(), StandardCharsets.UTF_8)
                mergedCount
            }
        }
        return mergedResult.getOrElse { err ->
            onLogLine("[manifest-WARN] Manifest merge failed (${err.message}); using app manifest only.")
            destManifest.writeText(xml, StandardCharsets.UTF_8)
            0
        }
    }

    /**
     * Item #1: ECJ 3.33.0 rejects `-bootclasspath` at compliance >= 9 and Android ART has no jrt-fs,
     * so ECJ always runs at `-1.8`. Instead of letting ECJ print a cryptic parse error, we scan the
     * user's Java sources for Java 9+ *language* syntax first and report the exact file:line.
     * (Library API use such as `List.of` is not syntax and is reported by ECJ as a missing symbol.)
     */
    internal data class JavaSyntaxFinding(val file: String, val line: Int, val feature: String)

    private val java9PlusSyntaxRules: List<Pair<Regex, String>> by lazy {
        listOf(
            Regex("""\bvar\s+[A-Za-z_$][\w$]*\s*(=|:)""") to "local variable type inference 'var' (Java 10)",
            Regex("""\b(?:public\s+|private\s+|protected\s+|static\s+|final\s+|abstract\s+)*record\s+[A-Z][\w$]*\s*(<[^>]*>)?\s*\(""") to "record class (Java 16)",
            Regex("""\bsealed\s+(?:abstract\s+)?(?:class|interface)\b""") to "sealed class/interface (Java 17)",
            Regex("""\bpermits\s+[A-Z]""") to "'permits' clause (Java 17)",
            Regex("""\binstanceof\s+(?:final\s+)?[A-Z][\w$.]*(?:<[^>]*>)?\s+[a-z_][\w$]*\s*(?:\)|&&|\|\||;|\?)""") to "pattern matching for instanceof (Java 16)",
            Regex("""\bcase\s+[^:;{}\n]*->""") to "switch expression / arrow-case (Java 14)",
            Regex("""\byield\s+[^;=]+;""") to "'yield' in switch expression (Java 14)",
            Regex("""\btry\s*\(\s*[a-z_][\w$]*\s*\)""") to "try-with-resources on existing variable (Java 9)"
        )
    }

    /** Removes comments and string/char literals (keeping newlines) so regexes do not match inside them. */
    internal fun stripJavaCommentsAndStrings(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                src.startsWith("//", i) -> {
                    while (i < n && src[i] != '\n') i++
                }
                src.startsWith("/*", i) -> {
                    i += 2
                    while (i < n && !src.startsWith("*/", i)) { if (src[i] == '\n') out.append('\n'); i++ }
                    i = minOf(n, i + 2)
                }
                src.startsWith("\"\"\"", i) -> {
                    out.append("\"\"\"")
                    i += 3
                    while (i < n && !src.startsWith("\"\"\"", i)) { if (src[i] == '\n') out.append('\n'); i++ }
                    i = minOf(n, i + 3)
                    out.append("\"\"\"")
                }
                c == '"' -> {
                    out.append('"'); i++
                    while (i < n && src[i] != '"' && src[i] != '\n') { if (src[i] == '\\') i++; i++ }
                    out.append('"'); i = minOf(n, i + 1)
                }
                c == '\'' -> {
                    out.append('\''); i++
                    while (i < n && src[i] != '\'' && src[i] != '\n') { if (src[i] == '\\') i++; i++ }
                    out.append('\''); i = minOf(n, i + 1)
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    internal fun detectJava9PlusSyntax(files: List<File>, maxFindings: Int = 8): List<JavaSyntaxFinding> {
        val findings = mutableListOf<JavaSyntaxFinding>()
        for (f in files) {
            if (findings.size >= maxFindings) break
            val text = runCatching { f.readText(StandardCharsets.UTF_8) }.getOrNull() ?: continue
            val cleaned = stripJavaCommentsAndStrings(text)
            if (cleaned.length > 2_000_000) continue
            for ((regex, label) in java9PlusSyntaxRules) {
                val m = regex.find(cleaned) ?: continue
                // Text blocks are detected on the raw text (strip keeps the """ markers, so look for the opening one).
                val line = cleaned.substring(0, m.range.first).count { it == '\n' } + 1
                findings += JavaSyntaxFinding(f.name, line, label)
                if (findings.size >= maxFindings) break
            }
            if (findings.size < maxFindings && Regex("\"\"\"\\s*\\n").containsMatchIn(cleaned)) {
                val idx = Regex("\"\"\"\\s*\\n").find(cleaned)!!.range.first
                findings += JavaSyntaxFinding(f.name, cleaned.substring(0, idx).count { it == '\n' } + 1, "text block (Java 15)")
            }
        }
        return findings
    }

    internal fun formatJava9PlusError(findings: List<JavaSyntaxFinding>): String = buildString {
        append("Java source uses syntax newer than Java 8, which the on-device ECJ (-1.8 + android.jar) cannot compile: ")
        append(findings.joinToString("; ") { "${it.file}:${it.line} ${it.feature}" })
        append(". Rewrite those lines with Java 8 syntax (or convert the file to Kotlin).")
    }

    /**
     * Checks user Java sources for Java 9+ stdlib APIs against the actual bundled
     * `platforms/android-36/android.jar` surface:
     * - `Files.readString` / `Files.writeString` are missing even in android-36 (compile error).
     * - `List.of`/`Map.of`/`Set.of` require API 30+, `Optional.isEmpty`/`String.isBlank`/`strip`/
     *   `repeat`/`lines` require API 33+, and `Path.of` requires API 34+ at runtime (NoSuchMethodError
     *   on older devices without core library desugaring).
     */
    private data class JavaApiRule(val regex: Regex, val label: String, val requiredAndroidApi: Int?)

    private val java9PlusApiRules: List<JavaApiRule> by lazy {
        listOf(
            JavaApiRule(Regex("""\bFiles\.(?:readString|writeString)\s*\("""), "Files.readString/writeString (missing from android-36.jar)", null),
            JavaApiRule(Regex("""\bList\.(?:of|copyOf)\s*\("""), "List.of/copyOf (needs Android API 30+)", 30),
            JavaApiRule(Regex("""\bSet\.(?:of|copyOf)\s*\("""), "Set.of/copyOf (needs Android API 30+)", 30),
            JavaApiRule(Regex("""\bMap\.(?:of|ofEntries|entry)\s*\("""), "Map.of/ofEntries/entry (needs Android API 30+)", 30),
            JavaApiRule(Regex("""\.isEmpty\s*\(\s*\)"""), "Optional.isEmpty (needs Android API 33+ if called on Optional)", 33),
            JavaApiRule(Regex("""\.(?:isBlank|strip|stripLeading|stripTrailing|repeat|lines)\s*\("""), "String Java 11+ API (needs Android API 33+)", 33),
            JavaApiRule(Regex("""\bPath\.of\s*\("""), "Path.of (needs Android API 34+)", 34)
        )
    }

    internal fun detectJava9PlusApis(files: List<File>, minSdk: Int, maxFindings: Int = 10): List<JavaSyntaxFinding> {
        val findings = mutableListOf<JavaSyntaxFinding>()
        for (f in files) {
            if (findings.size >= maxFindings) break
            val text = runCatching { f.readText(StandardCharsets.UTF_8) }.getOrNull() ?: continue
            val cleaned = stripJavaCommentsAndStrings(text)
            if (cleaned.length > 2_000_000) continue
            for (rule in java9PlusApiRules) {
                if (rule.requiredAndroidApi != null && minSdk >= rule.requiredAndroidApi) continue
                // Avoid false-positives on Collection.isEmpty() / String.isEmpty()
                if (rule.label.startsWith("Optional.isEmpty")) {
                    if (!cleaned.contains("Optional")) continue
                    val optMatch = Regex("""\boptional\w*\.isEmpty\s*\(\s*\)|\bOptional\.[^(]+\.isEmpty\s*\(\s*\)""", RegexOption.IGNORE_CASE).find(cleaned)
                        ?: continue
                    val line = cleaned.substring(0, optMatch.range.first).count { it == '\n' } + 1
                    findings += JavaSyntaxFinding(f.name, line, rule.label)
                    if (findings.size >= maxFindings) break
                    continue
                }
                val m = rule.regex.find(cleaned) ?: continue
                val line = cleaned.substring(0, m.range.first).count { it == '\n' } + 1
                findings += JavaSyntaxFinding(f.name, line, rule.label)
                if (findings.size >= maxFindings) break
            }
        }
        return findings
    }

    internal fun formatJava9PlusApiWarning(findings: List<JavaSyntaxFinding>, minSdk: Int): String = buildString {
        append("Java 9+ API usage detected (minSdk=$minSdk, no core library desugaring offline): ")
        append(findings.joinToString("; ") { "${it.file}:${it.line} ${it.feature}" })
        append(". These may fail to compile or throw NoSuchMethodError on older Android devices.")
    }

    internal fun normalizeJvmTarget(raw: String?): String = when (raw?.trim()?.removePrefix("JVM_")) {
        "1.8", "1_8", "8" -> "1.8"
        "11" -> "11"
        "17" -> "17"
        "21" -> "21"
        else -> DEFAULT_JVM_TARGET
    }

    internal fun toEcjLevelFlag(jvmTarget: String): String = when (normalizeJvmTarget(jvmTarget)) {
        "1.8" -> "-1.8"
        "11" -> "-11"
        "17" -> "-17"
        // ECJ 3.33.0 does not recognize -21; cap at -17.
        "21" -> "-17"
        else -> "-11"
    }

    internal fun hasUsableJdkJrt(javaHome: String? = runCatching { System.getProperty("java.home") }.getOrNull()): Boolean {
        if (javaHome.isNullOrBlank()) return false
        val home = File(javaHome)
        return File(home, "release").isFile && File(home, "lib/modules").isFile
    }

    /**
     * Builds ECJ arguments. On Android ART there is no JDK `lib/modules` (`jrt-fs`), so ECJ MUST
     * receive `-bootclasspath <android.jar>`. Because ECJ 3.33.0 rejects `-bootclasspath` at
     * compliance level >= 9, we pass `-1.8 -bootclasspath <android.jar>` whenever
     * [forceAndroidBootclasspath] is true or no JDK jrt-fs exists.
     */
    internal fun buildEcjArgs(
        bootclasspathEntries: List<File>,
        classpathEntries: List<File>,
        outputDir: File,
        sourceFiles: List<File>,
        requestedJvmTarget: String,
        forceAndroidBootclasspath: Boolean = !hasUsableJdkJrt()
    ): MutableList<String> {
        val useBootCp = forceAndroidBootclasspath || !hasUsableJdkJrt()
        val levelFlag = if (useBootCp) "-1.8" else toEcjLevelFlag(requestedJvmTarget)
        val args = mutableListOf(
            levelFlag,
            "-nowarn",
            "-proc:none",
            "-encoding", "UTF-8"
        )
        if (useBootCp && bootclasspathEntries.isNotEmpty()) {
            args.add("-bootclasspath")
            args.add(bootclasspathEntries.joinToString(File.pathSeparator) { it.absolutePath })
        }
        val effectiveCp = if (useBootCp) {
            classpathEntries
        } else {
            (bootclasspathEntries + classpathEntries).distinctBy { it.canonicalPath }
        }
        if (effectiveCp.isNotEmpty()) {
            args.add("-classpath")
            args.add(effectiveCp.joinToString(File.pathSeparator) { it.absolutePath })
        }
        args.add("-d")
        args.add(outputDir.absolutePath)
        args.addAll(sourceFiles.map { it.absolutePath })
        return args
    }

    /**
     * Generates and compiles a minimal `java.lang.invoke.LambdaMetafactory` stub against
     * `android.jar` so ECJ `-1.8 -bootclasspath android.jar` can compile Java 8 lambdas and
     * method references on Android ART (where `android.jar` omits `LambdaMetafactory`).
     */
    internal fun ensureLambdaStubsDir(
        compileRoot: File,
        androidJar: File,
        onLogLine: (String) -> Unit
    ): File? {
        val stubOutDir = File(compileRoot, "lambda_stubs_classes")
        val stubClass = File(stubOutDir, "java/lang/invoke/LambdaMetafactory.class")
        if (stubClass.isFile) return stubOutDir
        val stubSrcDir = File(compileRoot, "lambda_stubs_src/java/lang/invoke").apply { mkdirs() }
        stubOutDir.mkdirs()
        val stubSrc = File(stubSrcDir, "LambdaMetafactory.java")
        stubSrc.writeText(
            """
            package java.lang.invoke;
            public class LambdaMetafactory {
                public static final int FLAG_SERIALIZABLE = 1;
                public static final int FLAG_MARKERS = 2;
                public static final int FLAG_BRIDGES = 4;
                public static CallSite metafactory(
                    MethodHandles.Lookup caller,
                    String invokedName,
                    MethodType invokedType,
                    MethodType samMethodType,
                    MethodHandle implMethod,
                    MethodType instantiatedMethodType
                ) throws LambdaConversionException {
                    throw new LambdaConversionException("compile-time stub");
                }
                public static CallSite altMetafactory(
                    MethodHandles.Lookup caller,
                    String invokedName,
                    MethodType invokedType,
                    Object... args
                ) throws LambdaConversionException {
                    throw new LambdaConversionException("compile-time stub");
                }
            }
            """.trimIndent(),
            StandardCharsets.UTF_8
        )
        val outWriter = StringWriter()
        val errWriter = StringWriter()
        val ok = runCatching {
            runOnLargeStackThread(
                threadName = "zip2apk-lambda-stubs",
                timeoutMs = DEFAULT_COMPILER_TIMEOUT_MS,
                onLogLine = onLogLine
            ) {
                withCompilerClassLoader {
                    Main.compile(
                        arrayOf(
                            "-1.8",
                            "-nowarn",
                            "-proc:none",
                            "-encoding", "UTF-8",
                            "-bootclasspath", androidJar.absolutePath,
                            "-d", stubOutDir.absolutePath,
                            stubSrc.absolutePath
                        ),
                        PrintWriter(outWriter),
                        PrintWriter(errWriter),
                        null
                    )
                }
            }
        }.getOrElse { false }
        return if (ok && stubClass.isFile) {
            stubOutDir
        } else {
            onLogLine("[ecj-WARN] Could not prepare LambdaMetafactory stub; Java lambdas may fail to compile.")
            null
        }
    }

    /**
     * Resolves `-language-version` and `-api-version` flags supported by the embedded
     * K2JVMCompiler. Queries [org.jetbrains.kotlin.config.LanguageVersion] directly so
     * projects declaring Kotlin < 2.0 (e.g. 1.9.24) are clamped safely to `FIRST_SUPPORTED`
     * (2.0) with an explicit warning instead of failing on removed K1 support.
     */
    internal fun resolveKotlinLanguageCompat(projectKotlinVersion: String?): KotlinLanguageCompat {
        val raw = projectKotlinVersion?.trim()?.takeIf { it.isNotEmpty() }
            ?: return KotlinLanguageCompat(null, null, null)
        val match = Regex("""^(\d+)\.(\d+)""").find(raw)
            ?: return KotlinLanguageCompat(null, null, null)
        val reqMajor = match.groupValues[1].toIntOrNull() ?: return KotlinLanguageCompat(null, null, null)
        val reqMinor = match.groupValues[2].toIntOrNull() ?: return KotlinLanguageCompat(null, null, null)

        val (firstMaj, firstMin) = runCatching {
            val lv = org.jetbrains.kotlin.config.LanguageVersion.FIRST_SUPPORTED
            lv.major to lv.minor
        }.getOrDefault(2 to 0)
        val (latestMaj, latestMin) = runCatching {
            val lv = org.jetbrains.kotlin.config.LanguageVersion.LATEST_STABLE
            lv.major to lv.minor
        }.getOrDefault(2 to 4)

        val reqScore = reqMajor * 100 + reqMinor
        val firstScore = firstMaj * 100 + firstMin
        val latestScore = latestMaj * 100 + latestMin

        return when {
            reqScore < firstScore -> {
                val clamped = "$firstMaj.$firstMin"
                KotlinLanguageCompat(
                    languageVersionFlag = clamped,
                    apiVersionFlag = clamped,
                    warning = "Project declares Kotlin $raw, which is older than embedded K2JVMCompiler $BUNDLED_KOTLIN_VERSION " +
                        "(minimum supported K2 language/API version is $clamped). Compiling with -language-version $clamped " +
                        "-api-version $clamped; some deprecated Kotlin 1.x APIs may need updates."
                )
            }
            reqScore > latestScore -> {
                val clamped = "$latestMaj.$latestMin"
                KotlinLanguageCompat(
                    languageVersionFlag = clamped,
                    apiVersionFlag = clamped,
                    warning = "Project declares Kotlin $raw, which is newer than embedded K2JVMCompiler $BUNDLED_KOTLIN_VERSION. " +
                        "Clamping to -language-version $clamped -api-version $clamped."
                )
            }
            else -> {
                val exact = "$reqMajor.$reqMinor"
                KotlinLanguageCompat(
                    languageVersionFlag = exact,
                    apiVersionFlag = exact,
                    warning = null
                )
            }
        }
    }

    internal fun inspectComposeRuntimeCompatibility(
        classpathJars: List<File>,
        composePluginVersion: String
    ): ComposeRuntimeCompat {
        val runtimeVerRegex = Regex("""runtime-(?:android|release)[-_/]([0-9]+\.[0-9]+(?:\.[0-9]+)?)""")
        val runtimeVersion = classpathJars.firstNotNullOfOrNull { jar ->
            val path = jar.invariantSeparatorsPath
            if (path.contains("compose") && path.contains("runtime")) {
                runtimeVerRegex.find(path)?.groupValues?.getOrNull(1)
                    ?: Regex("""/([0-9]+\.[0-9]+(?:\.[0-9]+)?)/""").find(path)?.groupValues?.getOrNull(1)
            } else null
        }
        val note = if (runtimeVersion != null) {
            "Compose compiler plugin $composePluginVersion paired with bundled Compose runtime $runtimeVersion " +
                "(Kotlin 2.0+ Compose compiler targets Compose runtime 1.6+ binary ABI)."
        } else {
            "Compose compiler plugin $composePluginVersion active (Compose runtime version not detected from classpath paths)."
        }
        return ComposeRuntimeCompat(
            compilerVersion = composePluginVersion,
            runtimeVersion = runtimeVersion,
            warning = note
        )
    }

    internal fun findComposeCompilerPlugin(
        m2RepositoryDir: File?,
        preferredKotlinVersion: String? = null
    ): ComposePluginMatch? {
        val dir = m2RepositoryDir?.let {
            File(it, "org/jetbrains/kotlin/kotlin-compose-compiler-plugin-embeddable")
        } ?: return null
        val versionDirs = dir.listFiles().orEmpty().filter { it.isDirectory }
        if (versionDirs.isEmpty()) return null

        val preferred = preferredKotlinVersion?.trim()?.takeIf { it.isNotEmpty() }
        val preferredDir = preferred?.let { ver -> versionDirs.firstOrNull { it.name == ver } }
        val bundledDir = versionDirs.firstOrNull { it.name == BUNDLED_COMPOSE_PLUGIN_VERSION }
        val remaining = versionDirs
            .filter { it !== preferredDir && it !== bundledDir }
            .sortedByDescending { it.name }
        val orderedDirs = listOfNotNull(preferredDir, bundledDir) + remaining

        return orderedDirs.firstNotNullOfOrNull { ver ->
            val jar = ver.listFiles()?.firstOrNull {
                it.extension == "jar" && !it.name.endsWith("-sources.jar") && !it.name.endsWith("-javadoc.jar")
            } ?: return@firstNotNullOfOrNull null
            ComposePluginMatch(
                jar = jar,
                version = ver.name,
                isFallbackMismatch = preferred != null && ver.name != preferred
            )
        }
    }

    /**
     * Generates a lightweight service-descriptor JAR that delegates directly to the
     * Compose compiler plugin classes already bundled into this app's DEX classpath.
     */
    internal fun createBundledComposeServiceJar(tmpDir: File): File? {
        return runCatching {
            Class.forName("androidx.compose.compiler.plugins.kotlin.ComposePluginRegistrar")
            Class.forName("androidx.compose.compiler.plugins.kotlin.ComposeCommandLineProcessor")
            val serviceJar = File(tmpDir, "bundled-compose-compiler-plugin.jar")
            val services = mapOf(
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor" to
                    "androidx.compose.compiler.plugins.kotlin.ComposeCommandLineProcessor\n",
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar" to
                    "androidx.compose.compiler.plugins.kotlin.ComposePluginRegistrar\n"
            )
            ZipOutputStream(FileOutputStream(serviceJar)).use { zos ->
                services.forEach { (path, content) ->
                    zos.putNextEntry(ZipEntry(path))
                    zos.write(content.toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                }
            }
            serviceJar
        }.getOrNull()
    }

    private fun generateBuildConfigJava(
        genJavaDir: File,
        namespace: String,
        applicationId: String,
        isDebug: Boolean,
        versionCode: Int,
        versionName: String,
        customFields: List<BuildConfigFieldSpec> = emptyList()
    ): File? {
        val pkgDir = File(genJavaDir, namespace.replace('.', File.separatorChar)).apply { mkdirs() }
        val file = File(pkgDir, "BuildConfig.java")
        if (file.isFile) return null
        writeBuildConfigSource(
            targetFile = file,
            namespace = namespace,
            applicationId = applicationId,
            isDebug = isDebug,
            versionCode = versionCode,
            versionName = versionName,
            customFields = customFields
        )
        return file
    }

    internal fun mergeBuildConfigFields(
        defaultFields: List<BuildConfigFieldSpec>,
        variantFields: List<BuildConfigFieldSpec>
    ): List<BuildConfigFieldSpec> {
        val builtInNames = setOf("DEBUG", "APPLICATION_ID", "BUILD_TYPE", "VERSION_CODE", "VERSION_NAME")
        val merged = linkedMapOf<String, BuildConfigFieldSpec>()
        defaultFields.forEach { field ->
            if (field.name !in builtInNames) merged[field.name] = field
        }
        variantFields.forEach { field ->
            if (field.name !in builtInNames) merged[field.name] = field
        }
        return merged.values.toList()
    }

    internal fun formatBuildConfigFieldLine(spec: BuildConfigFieldSpec): String? {
        val name = spec.name.trim()
        val type = spec.type.trim()
        val rawValue = spec.value.trim()
        if (!Regex("""^[A-Za-z_][A-Za-z0-9_]*$""").matches(name)) return null
        if (!Regex("""^[A-Za-z_][A-Za-z0-9_.]*(\[\])?$""").matches(type)) return null
        if (rawValue.isEmpty()) return null

        val javaValue = when (type) {
            "String", "java.lang.String" -> {
                if (rawValue.length >= 2 && rawValue.startsWith('"') && rawValue.endsWith('"')) {
                    rawValue
                } else {
                    val escaped = rawValue.replace("\\", "\\\\").replace("\"", "\\\"")
                    "\"$escaped\""
                }
            }
            "boolean" -> {
                val lower = rawValue.lowercase()
                if (lower == "true" || lower == "false") lower else return null
            }
            "int", "long", "float", "double", "short", "byte" -> rawValue
            else -> rawValue
        }
        return "  public static final $type $name = $javaValue;"
    }

    internal fun buildBuildConfigSource(
        namespace: String,
        applicationId: String,
        isDebug: Boolean,
        versionCode: Int,
        versionName: String,
        customFields: List<BuildConfigFieldSpec> = emptyList()
    ): String {
        val escapedVersion = versionName.replace("\\", "\\\\").replace("\"", "\\\"")
        val escapedAppId = applicationId.replace("\\", "\\\\").replace("\"", "\\\"")
        val buildType = if (isDebug) "debug" else "release"
        val customLines = mergeBuildConfigFields(customFields, emptyList())
            .mapNotNull { formatBuildConfigFieldLine(it) }
        // Use Boolean.parseBoolean(...) and new String(...) so neither K2JVMCompiler nor ECJ
        // constant-inlines DEBUG or BUILD_TYPE into callers; that lets Debug & Release APKs swap
        // variant-specific BuildConfig.class safely at DEX time.
        return buildString {
            appendLine("package $namespace;")
            appendLine()
            appendLine("public final class BuildConfig {")
            appendLine("  public static final boolean DEBUG = Boolean.parseBoolean(\"${if (isDebug) "true" else "false"}\");")
            appendLine("  public static final String APPLICATION_ID = \"$escapedAppId\";")
            appendLine("  public static final String BUILD_TYPE = new String(\"$buildType\");")
            appendLine("  public static final int VERSION_CODE = $versionCode;")
            appendLine("  public static final String VERSION_NAME = \"$escapedVersion\";")
            customLines.forEach { appendLine(it) }
            append("}")
        }
    }

    private fun writeBuildConfigSource(
        targetFile: File,
        namespace: String,
        applicationId: String,
        isDebug: Boolean,
        versionCode: Int,
        versionName: String,
        customFields: List<BuildConfigFieldSpec> = emptyList()
    ) {
        targetFile.parentFile?.mkdirs()
        targetFile.writeText(
            buildBuildConfigSource(namespace, applicationId, isDebug, versionCode, versionName, customFields),
            StandardCharsets.UTF_8
        )
    }

    private fun compileVariantBuildConfig(
        compileRoot: File,
        variantName: String,
        isDebug: Boolean,
        namespace: String,
        applicationId: String,
        versionCode: Int,
        versionName: String,
        ecjLevel: String,
        androidJar: File,
        onLogLine: (String) -> Unit,
        customFields: List<BuildConfigFieldSpec> = emptyList()
    ): List<File> {
        val variantSrcDir = File(compileRoot, "gen_bc_$variantName").apply {
            deleteRecursively()
            mkdirs()
        }
        val variantOutDir = File(compileRoot, "classes_bc_$variantName").apply {
            deleteRecursively()
            mkdirs()
        }
        val pkgDir = File(variantSrcDir, namespace.replace('.', File.separatorChar)).apply { mkdirs() }
        val srcFile = File(pkgDir, "BuildConfig.java")
        writeBuildConfigSource(srcFile, namespace, applicationId, isDebug, versionCode, versionName, customFields)

        val outWriter = StringWriter()
        val errWriter = StringWriter()
        val ecjArgs = buildEcjArgs(
            bootclasspathEntries = listOf(androidJar),
            classpathEntries = emptyList(),
            outputDir = variantOutDir,
            sourceFiles = listOf(srcFile),
            requestedJvmTarget = "1.8",
            forceAndroidBootclasspath = true
        ).toTypedArray()
        val ok = try {
            runOnLargeStackThread("zip2apk-bc-$variantName", onLogLine = onLogLine) {
                withCompilerClassLoader {
                    Main.compile(ecjArgs, PrintWriter(outWriter), PrintWriter(errWriter), null)
                }
            }
        } catch (t: Throwable) {
            onLogLine("[buildconfig-WARN] Failed compiling $variantName BuildConfig.java: ${extractRootCauseSummary(t)}")
            false
        }
        if (!ok) {
            val detail = errWriter.toString().trim().ifBlank { outWriter.toString().trim() }
            onLogLine("[buildconfig-WARN] Variant $variantName BuildConfig.class compile failed: ${extractPrimaryError(detail, "ECJ error")}")
            return emptyList()
        }
        return variantOutDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("class", ignoreCase = true) }
            .toList()
    }

    private fun linkVariantResourcesApk(
        compileRoot: File,
        variantName: String,
        variantAppId: String,
        namespace: String,
        sourceManifest: File,
        libraryManifestFiles: List<File>,
        androidJar: File,
        aapt2Executable: File,
        minSdk: Int,
        targetSdk: Int,
        versionCode: Int,
        versionName: String,
        extraPackages: Set<String>,
        compiledResArchives: List<File>,
        onLogLine: (String) -> Unit
    ): File? {
        val stagedManifest = File(compileRoot, "AndroidManifest_$variantName.xml")
        val outApk = File(compileRoot, "resources_$variantName.apk")
        prepareStagedManifest(
            sourceManifest = sourceManifest,
            destManifest = stagedManifest,
            namespace = namespace,
            applicationId = variantAppId,
            libraryManifestFiles = libraryManifestFiles,
            onLogLine = onLogLine
        )
        val args = buildList {
            add("link")
            add("-I"); add(androidJar.absolutePath)
            add("--manifest"); add(stagedManifest.absolutePath)
            add("-o"); add(outApk.absolutePath)
            add("--min-sdk-version"); add(minSdk.toString())
            add("--target-sdk-version"); add(targetSdk.toString())
            add("--version-code"); add(versionCode.toString())
            add("--version-name"); add(versionName)
            add("--auto-add-overlay")
            val filteredExtra = extraPackages.filter { it != namespace && it != variantAppId }
            if (filteredExtra.isNotEmpty()) {
                add("--extra-packages"); add(filteredExtra.joinToString(":"))
            }
            if (variantAppId != namespace) {
                add("--rename-manifest-package"); add(variantAppId)
                add("--custom-package"); add(namespace)
            }
            compiledResArchives.forEach { add(it.absolutePath) }
        }
        val (ok, log) = runExec(aapt2Executable, args, compileRoot)
        return if (ok && outApk.isFile) {
            onLogLine("Linked variant resources ($variantName) with applicationId=$variantAppId")
            outApk
        } else {
            onLogLine("[aapt2-WARN] Variant resource link ($variantName) failed (${extractPrimaryError(log, "aapt2 error")}); using base resources.apk.")
            null
        }
    }

    /**
     * Collects and merges `META-INF/services` entries from classpath JARs and app/sub-module
     * `src/main/resources/` so `ServiceLoader` (e.g. kotlinx.coroutines `MainDispatcherFactory`)
     * works reliably on Android devices without losing providers across JAR boundaries.
     */
    internal fun collectMergedServiceProviders(
        classpathJars: List<File>,
        javaResourceDirs: List<File>
    ): Map<String, ByteArray> {
        val merged = linkedMapOf<String, LinkedHashSet<String>>()
        fun addLines(path: String, text: String) {
            val providers = merged.getOrPut(path) { linkedSetOf() }
            text.lineSequence()
                .map { it.substringBefore('#').trim() }
                .filter { it.isNotEmpty() }
                .forEach { providers.add(it) }
        }
        for (jar in classpathJars) {
            if (!jar.isFile || !jar.extension.equals("jar", ignoreCase = true)) continue
            runCatching {
                ZipFile(jar).use { zf ->
                    val entries = zf.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        val name = entry.name.replace('\\', '/')
                        if (name.startsWith("META-INF/services/") && name.length > "META-INF/services/".length) {
                            val text = zf.getInputStream(entry).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                            addLines(name, text)
                        }
                    }
                }
            }
        }
        for (resDir in javaResourceDirs) {
            val servicesDir = File(resDir, "META-INF/services")
            if (!servicesDir.isDirectory) continue
            servicesDir.listFiles().orEmpty().filter { it.isFile }.forEach { f ->
                val text = runCatching { f.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return@forEach
                addLines("META-INF/services/${f.name}", text)
            }
        }
        return merged.mapValues { (_, lines) ->
            (lines.joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
        }
    }

    internal fun assembleApkArchive(
        resourcesApk: File,
        dexFiles: List<File>,
        assetsDirs: List<File>,
        jniLibDirs: List<File>,
        destApk: File,
        abiFilters: Set<String> = emptySet(),
        javaResourceDirs: List<File> = emptyList(),
        mergedServices: Map<String, ByteArray> = emptyMap()
    ) {
        val written = HashSet<String>()
        val ioBuf = ByteArray(ALIGN_STREAM_BUFFER)
        ZipOutputStream(BufferedOutputStream(FileOutputStream(destApk), ALIGN_STREAM_BUFFER)).use { zos ->
            ZipFile(resourcesApk).use { resZip ->
                val entries = resZip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !written.add(entry.name)) continue
                    val storeUncompressed = entry.name == "resources.arsc" || entry.method == ZipEntry.STORED
                    if (storeUncompressed) {
                        val (size, crc) = computeStreamSizeAndCrc(resZip, entry, ioBuf)
                        writeZipStreamStored(zos, entry.name, size, crc) { out ->
                            resZip.getInputStream(entry).use { copyBuffered(it, out, ioBuf) }
                        }
                    } else {
                        resZip.getInputStream(entry).use { ins ->
                            writeZipStreamDeflated(zos, entry.name, ins, ioBuf)
                        }
                    }
                }
            }

            for (dex in dexFiles.sortedBy { it.name }) {
                if (written.add(dex.name)) {
                    FileInputStream(dex).use { ins ->
                        writeZipStreamDeflated(zos, dex.name, ins, ioBuf)
                    }
                }
            }

            for (assetsDir in assetsDirs) {
                assetsDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = "assets/" + f.relativeTo(assetsDir).invariantSeparatorsPath
                    if (written.add(rel)) {
                        FileInputStream(f).use { ins ->
                            writeZipStreamDeflated(zos, rel, ins, ioBuf)
                        }
                    }
                }
            }

            for (jniDir in jniLibDirs) {
                jniDir.walkTopDown().filter { it.isFile && it.extension.equals("so", ignoreCase = true) }.forEach { f ->
                    val subPath = f.relativeTo(jniDir).invariantSeparatorsPath
                    val slashIdx = subPath.indexOf('/')
                    val abi = if (slashIdx > 0) subPath.substring(0, slashIdx) else ""
                    if (abiFilters.isNotEmpty() && abi.isNotEmpty() && abi !in abiFilters) {
                        return@forEach
                    }
                    val rel = "lib/$subPath"
                    if (written.add(rel)) {
                        val (size, crc) = computeFileSizeAndCrc(f, ioBuf)
                        writeZipStreamStored(zos, rel, size, crc) { out ->
                            FileInputStream(f).use { copyBuffered(it, out, ioBuf) }
                        }
                    }
                }
            }

            for ((servicePath, bytes) in mergedServices) {
                if (written.add(servicePath)) {
                    writeZipBytes(zos, servicePath, bytes, compress = true)
                }
            }

            for (resDir in javaResourceDirs) {
                resDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.relativeTo(resDir).invariantSeparatorsPath
                    if (rel.startsWith("META-INF/services/")) return@forEach
                    if (rel.equals("META-INF/MANIFEST.MF", ignoreCase = true)) return@forEach
                    if (written.add(rel)) {
                        FileInputStream(f).use { ins ->
                            writeZipStreamDeflated(zos, rel, ins, ioBuf)
                        }
                    }
                }
            }
        }
    }

    private fun copyBuffered(ins: java.io.InputStream, out: java.io.OutputStream, buf: ByteArray) {
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
    }

    private fun computeFileSizeAndCrc(file: File, buf: ByteArray): Pair<Long, Long> {
        val crc = CRC32()
        var size = 0L
        FileInputStream(file).use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                crc.update(buf, 0, n)
                size += n
            }
        }
        return size to crc.value
    }

    private fun computeStreamSizeAndCrc(zf: ZipFile, entry: ZipEntry, buf: ByteArray): Pair<Long, Long> {
        val crc = CRC32()
        var size = 0L
        zf.getInputStream(entry).use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                crc.update(buf, 0, n)
                size += n
            }
        }
        return size to crc.value
    }

    private fun writeZipStreamDeflated(
        zos: ZipOutputStream,
        name: String,
        ins: java.io.InputStream,
        buf: ByteArray
    ) {
        val entry = ZipEntry(name).apply { method = ZipEntry.DEFLATED }
        zos.putNextEntry(entry)
        copyBuffered(ins, zos, buf)
        zos.closeEntry()
    }

    private fun writeZipStreamStored(
        zos: ZipOutputStream,
        name: String,
        size: Long,
        crc: Long,
        writer: (java.io.OutputStream) -> Unit
    ) {
        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            this.size = size
            this.compressedSize = size
            this.crc = crc
        }
        zos.putNextEntry(entry)
        writer(zos)
        zos.closeEntry()
    }

    /**
     * Aligns an unsigned APK to 4 bytes for uncompressed entries (e.g. `resources.arsc`) and
     * 16 KB (`16384` bytes) for uncompressed native libraries (`lib/<abi>/` `.so` files, Android 15+ /
     * targetSdk 35+ requirement).
     *
     * Note: `libzipalign.so` explicitly forbids combining `-P 16` with `-p`; `-P 16 -f 4` handles
     * both 4-byte general alignment and 16 KB `.so` page alignment. When native `zipalign` is
     * absent, fails, or fails post-verification, falls back to our deterministic pure-JVM aligner.
     */
    private fun alignApk(
        rawApk: File,
        destApk: File,
        zipalignExecutable: File?,
        onLogLine: (String) -> Unit
    ): String {
        if (zipalignExecutable != null && zipalignExecutable.canExecute()) {
            val (ok, out) = runExec(
                zipalignExecutable,
                listOf("-P", "16", "-f", "4", rawApk.absolutePath, destApk.absolutePath),
                rawApk.parentFile ?: File(".")
            )
            if (ok && destApk.isFile && destApk.length() > 0L && verifyApkPageAlignment(destApk)) {
                rawApk.delete()
                return "zipalign -P 16"
            }
            if (out.isNotBlank()) {
                onLogLine("[zipalign-WARN] Native zipalign failed or unaligned (${out.trim().lineSequence().firstOrNull()}); using pure-JVM 16KB aligner.")
            } else {
                onLogLine("[zipalign-WARN] Native zipalign unavailable/unaligned; using pure-JVM 16KB aligner.")
            }
        }
        alignApkPureJvm(rawApk, destApk)
        if (!verifyApkPageAlignment(destApk)) {
            onLogLine("[zipalign-WARN] Pure-JVM alignment verification reported an unaligned entry in ${destApk.name}.")
        }
        rawApk.delete()
        return "pure-JVM 16KB aligner"
    }

    /**
     * Pure-JVM deterministic ZIP aligner writing Local File Headers with exact PKWARE `0xD935`
     * alignment padding so uncompressed `.so` payloads under `lib/` begin on 16 KB boundaries and
     * other `STORED` entries (such as `resources.arsc`) begin on 4-byte boundaries.
     */
    internal fun alignApkPureJvm(rawApk: File, destApk: File) {
        data class CdRecord(
            val nameBytes: ByteArray,
            val method: Int,
            val crc: Long,
            val compressedSize: Long,
            val uncompressedSize: Long,
            val lfhOffset: Long
        )

        val records = ArrayList<CdRecord>()
        var offset = 0L
        destApk.parentFile?.mkdirs()

        ZipFile(rawApk).use { src ->
            DataOutputStream(BufferedOutputStream(FileOutputStream(destApk))).use { out ->
                val entries = src.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val name = entry.name
                    val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
                    val isSo = name.startsWith("lib/") && name.endsWith(".so", ignoreCase = true)
                    val storeUncompressed = entry.method == ZipEntry.STORED || name == "resources.arsc" || isSo

                    // Item #11: streaming. Pass 1 computes CRC32 + exact size with a small buffer; deflated
                    // payloads go to a temp file. No entry is ever held fully in RAM.
                    val ioBuf = ByteArray(ALIGN_STREAM_BUFFER)
                    val crcCalc = CRC32()
                    var rawSize = 0L
                    src.getInputStream(entry).use { ins ->
                        while (true) {
                            val n = ins.read(ioBuf)
                            if (n < 0) break
                            crcCalc.update(ioBuf, 0, n)
                            rawSize += n
                        }
                    }
                    val crc = crcCalc.value
                    val method: Int
                    val payloadTmp: File?
                    val payloadSize: Long
                    if (storeUncompressed) {
                        method = ZipEntry.STORED
                        payloadTmp = null
                        payloadSize = rawSize
                    } else {
                        method = ZipEntry.DEFLATED
                        val tmp = File.createTempFile("zip2apk-align-", ".bin", destApk.parentFile)
                        payloadTmp = tmp
                        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
                        try {
                            java.util.zip.DeflaterOutputStream(BufferedOutputStream(FileOutputStream(tmp)), deflater).use { dos ->
                                src.getInputStream(entry).use { ins ->
                                    while (true) {
                                        val n = ins.read(ioBuf)
                                        if (n < 0) break
                                        dos.write(ioBuf, 0, n)
                                    }
                                }
                            }
                        } finally {
                            deflater.end()
                        }
                        payloadSize = tmp.length()
                    }
                    require(rawSize <= Int.MAX_VALUE && payloadSize <= Int.MAX_VALUE) {
                        "ZIP entry $name is larger than 2 GB, which the on-device aligner does not support."
                    }

                    val alignment = when {
                        storeUncompressed && isSo -> PAGE_ALIGNMENT_16KB
                        storeUncompressed -> PAGE_ALIGNMENT_4B
                        else -> 1
                    }
                    val extra = buildAlignmentExtra(
                        headerEndOffset = offset + 30L + nameBytes.size,
                        alignment = alignment
                    )

                    val lfhOffset = offset
                    // Local File Header (30 bytes)
                    out.writeIntLE(0x04034B50)
                    out.writeShortLE(20) // version needed to extract
                    out.writeShortLE(0x0800) // UTF-8 filename flag; no data descriptor (exact sizes written)
                    out.writeShortLE(method)
                    out.writeShortLE(0) // mod time
                    out.writeShortLE(0x0021) // mod date (1980-01-01)
                    out.writeIntLE(crc.toInt())
                    out.writeIntLE(payloadSize.toInt())
                    out.writeIntLE(rawSize.toInt())
                    out.writeShortLE(nameBytes.size)
                    out.writeShortLE(extra.size)
                    out.write(nameBytes)
                    if (extra.isNotEmpty()) out.write(extra)
                    if (payloadTmp != null) {
                        try {
                            FileInputStream(payloadTmp).use { ins ->
                                while (true) {
                                    val n = ins.read(ioBuf)
                                    if (n < 0) break
                                    out.write(ioBuf, 0, n)
                                }
                            }
                        } finally {
                            payloadTmp.delete()
                        }
                    } else {
                        src.getInputStream(entry).use { ins ->
                            while (true) {
                                val n = ins.read(ioBuf)
                                if (n < 0) break
                                out.write(ioBuf, 0, n)
                            }
                        }
                    }

                    offset += 30L + nameBytes.size + extra.size + payloadSize
                    records.add(
                        CdRecord(
                            nameBytes = nameBytes,
                            method = method,
                            crc = crc,
                            compressedSize = payloadSize,
                            uncompressedSize = rawSize,
                            lfhOffset = lfhOffset
                        )
                    )
                }

                val cdStartOffset = offset
                for (rec in records) {
                    // Central Directory File Header (46 bytes)
                    out.writeIntLE(0x02014B50)
                    out.writeShortLE(20) // version made by
                    out.writeShortLE(20) // version needed
                    out.writeShortLE(0x0800) // UTF-8 flag
                    out.writeShortLE(rec.method)
                    out.writeShortLE(0)
                    out.writeShortLE(0x0021)
                    out.writeIntLE(rec.crc.toInt())
                    out.writeIntLE(rec.compressedSize.toInt())
                    out.writeIntLE(rec.uncompressedSize.toInt())
                    out.writeShortLE(rec.nameBytes.size)
                    out.writeShortLE(0) // extra length
                    out.writeShortLE(0) // comment length
                    out.writeShortLE(0) // disk number
                    out.writeShortLE(0) // internal attrs
                    out.writeIntLE(0) // external attrs
                    out.writeIntLE(rec.lfhOffset.toInt())
                    out.write(rec.nameBytes)
                    offset += 46L + rec.nameBytes.size
                }

                val cdSize = offset - cdStartOffset
                // End of Central Directory (22 bytes)
                out.writeIntLE(0x06054B50)
                out.writeShortLE(0)
                out.writeShortLE(0)
                out.writeShortLE(records.size)
                out.writeShortLE(records.size)
                out.writeIntLE(cdSize.toInt())
                out.writeIntLE(cdStartOffset.toInt())
                out.writeShortLE(0)
            }
        }
    }

    /**
     * Verifies directly against raw ZIP Local File Headers that every `STORED` `.so` library starts
     * on a 16 KB boundary and every other `STORED` entry (including `resources.arsc`) starts on a
     * 4-byte boundary.
     */
    internal fun verifyApkPageAlignment(apkFile: File): Boolean {
        if (!apkFile.isFile || apkFile.length() < 22L) return false
        return runCatching {
            RandomAccessFile(apkFile, "r").use { raf ->
                val len = raf.length()
                var pos = 0L
                var sawAnyEntry = false
                while (pos + 30L <= len) {
                    raf.seek(pos)
                    val sig = readIntLE(raf)
                    if (sig == 0x02014B50 || sig == 0x06054B50) break
                    if (sig != 0x04034B50) return false
                    sawAnyEntry = true
                    readShortLE(raf) // version needed
                    val flags = readShortLE(raf)
                    val method = readShortLE(raf)
                    readShortLE(raf) // mod time
                    readShortLE(raf) // mod date
                    readIntLE(raf) // crc
                    val compressedSize = readIntLE(raf).toLong() and 0xFFFFFFFFL
                    readIntLE(raf) // uncompressed size
                    val nameLen = readShortLE(raf)
                    val extraLen = readShortLE(raf)
                    val nameBytes = ByteArray(nameLen)
                    raf.readFully(nameBytes)
                    val name = String(nameBytes, StandardCharsets.UTF_8)
                    val dataOffset = pos + 30L + nameLen + extraLen
                    if (method == ZipEntry.STORED) {
                        val isSo = name.startsWith("lib/") && name.endsWith(".so", ignoreCase = true)
                        val required = if (isSo) PAGE_ALIGNMENT_16KB.toLong() else PAGE_ALIGNMENT_4B.toLong()
                        if (dataOffset % required != 0L) return false
                    }
                    var nextPos = dataOffset + compressedSize
                    if ((flags and 0x08) != 0) {
                        // Skip optional 12- or 16-byte data descriptor if present
                        if (nextPos + 4L <= len) {
                            raf.seek(nextPos)
                            nextPos += if (readIntLE(raf) == 0x08074B50) 16L else 12L
                        }
                    }
                    pos = nextPos
                }
                sawAnyEntry
            }
        }.getOrDefault(false)
    }

    private fun buildAlignmentExtra(headerEndOffset: Long, alignment: Int): ByteArray {
        if (alignment <= 1) return ByteArray(0)
        val remainder = (headerEndOffset % alignment).toInt()
        var pad = if (remainder == 0) 0 else alignment - remainder
        if (pad == 0) return ByteArray(0)
        // Use valid PKWARE TLV padding record (0xD935) when possible so strict ZIP parsers agree.
        if (pad in 1..3) {
            pad += alignment
        }
        val dataLen = pad - 4
        return ByteArray(pad).also { buf ->
            buf[0] = (EXTRA_FIELD_ZIPALIGN_ID and 0xFF).toByte()
            buf[1] = ((EXTRA_FIELD_ZIPALIGN_ID ushr 8) and 0xFF).toByte()
            buf[2] = (dataLen and 0xFF).toByte()
            buf[3] = ((dataLen ushr 8) and 0xFF).toByte()
        }
    }

    private fun deflateRaw(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        return try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size.coerceAtLeast(64))
            val buf = ByteArray(8192)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count > 0) out.write(buf, 0, count)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun DataOutputStream.writeShortLE(value: Int) {
        writeByte(value and 0xFF)
        writeByte((value ushr 8) and 0xFF)
    }

    private fun DataOutputStream.writeIntLE(value: Int) {
        writeByte(value and 0xFF)
        writeByte((value ushr 8) and 0xFF)
        writeByte((value ushr 16) and 0xFF)
        writeByte((value ushr 24) and 0xFF)
    }

    private fun readShortLE(raf: RandomAccessFile): Int {
        val b0 = raf.readUnsignedByte()
        val b1 = raf.readUnsignedByte()
        return b0 or (b1 shl 8)
    }

    private fun readIntLE(raf: RandomAccessFile): Int {
        val b0 = raf.readUnsignedByte()
        val b1 = raf.readUnsignedByte()
        val b2 = raf.readUnsignedByte()
        val b3 = raf.readUnsignedByte()
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    private fun writeZipBytes(
        zos: ZipOutputStream,
        name: String,
        bytes: ByteArray,
        stored: Boolean = false,
        compress: Boolean = !stored
    ) {
        val entry = ZipEntry(name)
        if (stored || !compress) {
            entry.method = ZipEntry.STORED
            entry.size = bytes.size.toLong()
            entry.compressedSize = bytes.size.toLong()
            val crc = CRC32().apply { update(bytes) }
            entry.crc = crc.value
        } else {
            entry.method = ZipEntry.DEFLATED
        }
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun runExec(binary: File, args: List<String>, workDir: File): Pair<Boolean, String> {
        return runCatching {
            val proc = ProcessBuilder(listOf(binary.absolutePath) + args)
                .directory(workDir)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            val finished = proc.waitFor(5, TimeUnit.MINUTES)
            if (!finished) {
                proc.destroyForcibly()
                return@runCatching false to "Process ${binary.name} timed out."
            }
            (proc.exitValue() == 0) to out
        }.getOrElse { err ->
            false to (err.message ?: "Execution failed")
        }
    }

    private inline fun <T> withCompilerClassLoader(block: () -> T): T {
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        val target = InProcessAndroidCompiler::class.java.classLoader
        if (target != null) {
            thread.contextClassLoader = target
        }
        return try {
            block()
        } finally {
            thread.contextClassLoader = previous
        }
    }

    private fun failure(
        stage: BuildStage,
        msg: String,
        logFiles: Map<String, File> = emptyMap()
    ) = NativeCompilationResult(
        success = false,
        failedStage = stage,
        errorMessage = msg,
        compilerLogFiles = logFiles
    )
}
