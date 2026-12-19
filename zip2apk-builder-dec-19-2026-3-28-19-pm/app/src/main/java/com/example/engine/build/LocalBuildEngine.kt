package com.example.engine.build

import android.content.Context
import android.net.Uri
import com.example.engine.aab.LocalAabBuilder
import com.example.engine.analyzer.AndroidProjectAnalyzer
import com.example.engine.compiler.InProcessAndroidCompiler
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.gradle.NetworkConnectivityHelper
import com.example.engine.gradle.OfflineDependencyResolver
import com.example.engine.gradle.OnlineMavenFetcher
import com.example.engine.signing.LocalApkSigner
import com.example.engine.signing.LocalSigningKeyManager
import com.example.engine.toolchain.LocalToolchainManager
import com.example.engine.zip.SecureZipProcessor
import com.example.model.ArtifactVariant
import com.example.model.BuildArtifact
import com.example.model.BuildOptions
import com.example.model.BuildResult
import com.example.model.BuildStage
import com.example.model.BuildStatusState
import com.example.model.DetectedProjectInfo
import com.example.model.SelectedZipInfo
import com.example.model.StageProgress
import com.example.model.StageStatus
import com.example.model.ToolchainAssessment
import com.example.model.defaultStageList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

data class BuildPipelineSnapshot(
    val stages: List<StageProgress> = defaultStageList(),
    val statusState: BuildStatusState = BuildStatusState.Idle,
    val detectedProject: DetectedProjectInfo? = null,
    val toolchainAssessment: ToolchainAssessment? = null,
    val logs: List<String> = emptyList()
)

class LocalBuildEngine(
    private val context: Context,
    private val zipProcessor: SecureZipProcessor = SecureZipProcessor(),
    private val projectAnalyzer: AndroidProjectAnalyzer = AndroidProjectAnalyzer(),
    private val signingKeyManager: LocalSigningKeyManager = LocalSigningKeyManager(),
    private val toolchainManager: LocalToolchainManager = LocalToolchainManager(
        context = context,
        signingKeyManager = signingKeyManager
    ),
    private val dependencyResolver: OfflineDependencyResolver = OfflineDependencyResolver(),
    private val onlineMavenFetcher: OnlineMavenFetcher = OnlineMavenFetcher(),
    private val inProcessCompiler: InProcessAndroidCompiler = InProcessAndroidCompiler(),
    private val apkSigner: LocalApkSigner = LocalApkSigner(),
    private val aabBuilder: LocalAabBuilder = LocalAabBuilder(),
    private val artifactVerifier: ArtifactVerifier = ArtifactVerifier()
) {
    private val customKeystoreFile: File
        get() = File(context.filesDir, "keystore/custom_upload.keystore")

    val onlineM2CacheDir: File
        get() = File(context.filesDir, "online_m2_cache")

    fun getOnlineCacheStats(): OnlineMavenFetcher.CacheStats =
        OnlineMavenFetcher.computeCacheStats(onlineM2CacheDir)

    fun clearOnlineCache(): Boolean =
        OnlineMavenFetcher.clearCache(onlineM2CacheDir)

    private val _snapshot = MutableStateFlow(BuildPipelineSnapshot())
    val snapshot: StateFlow<BuildPipelineSnapshot> = _snapshot.asStateFlow()

    fun getCustomKeystoreSummary(): LocalSigningKeyManager.CustomKeystoreSummary? =
        signingKeyManager.getCustomKeystoreSummary(customKeystoreFile)

    suspend fun importCustomKeystore(
        uri: Uri,
        storePassword: String,
        alias: String?,
        keyPassword: String?,
        displayName: String
    ): Result<LocalSigningKeyManager.CustomKeystoreSummary> = withContext(Dispatchers.IO) {
        val tmpFile = File(context.cacheDir, "keystore_import_${UUID.randomUUID().toString().take(8)}.ks")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmpFile.outputStream().use { output -> input.copyTo(output, bufferSize = 8192) }
            } ?: return@withContext Result.failure(IllegalArgumentException("Unable to read selected keystore file."))
            signingKeyManager.importCustomKeystore(
                sourceFile = tmpFile,
                destFile = customKeystoreFile,
                storePassword = storePassword,
                alias = alias,
                keyPassword = keyPassword,
                displayName = displayName
            ).map { id ->
                LocalSigningKeyManager.CustomKeystoreSummary(
                    fileName = displayName,
                    alias = id.alias,
                    sha256Fingerprint = id.sha256Fingerprint
                )
            }
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            tmpFile.delete()
        }
    }

    fun clearCustomKeystore() {
        signingKeyManager.clearCustomKeystore(customKeystoreFile)
    }

    suspend fun refreshDiagnostics(): ToolchainAssessment = withContext(Dispatchers.IO) {
        val assessment = toolchainManager.inspectEnvironment()
        _snapshot.update { it.copy(toolchainAssessment = assessment) }
        assessment
    }

    suspend fun resetPipeline(reInspectToolchain: Boolean = false) {
        val assessment = if (reInspectToolchain) {
            withContext(Dispatchers.IO) { toolchainManager.inspectEnvironment() }
        } else {
            _snapshot.value.toolchainAssessment
        }
        _snapshot.value = BuildPipelineSnapshot(
            stages = defaultStageList(),
            statusState = BuildStatusState.Idle,
            detectedProject = null,
            toolchainAssessment = assessment,
            logs = emptyList()
        )
    }

    suspend fun importToolchainPack(uri: Uri): Result<ToolchainAssessment> = withContext(Dispatchers.IO) {
        runCatching {
            val tmpZip = File(context.cacheDir, "toolchain_import_${UUID.randomUUID().toString().take(8)}.zip")
            val stagingDir = File(context.cacheDir, "toolchain_import_stage_${UUID.randomUUID().toString().take(8)}")
            val backupDir = File(context.filesDir, "toolchain_backup_${UUID.randomUUID().toString().take(8)}")
            val targetDir = toolchainManager.toolchainRootDir
            try {
                zipProcessor.copyAndValidateFromUri(
                    contentResolver = context.contentResolver,
                    uri = uri,
                    destArchiveFile = tmpZip,
                    expectedTotalBytes = null
                )
                zipProcessor.extractSafely(tmpZip, stagingDir)
                val manifestFile = File(stagingDir, "manifest.json")
                if (!manifestFile.isFile) {
                    throw IllegalArgumentException("Toolchain pack ZIP is missing manifest.json at root.")
                }
                val parsedManifest = com.example.engine.toolchain.ToolchainPackManifestParser()
                    .parse(manifestFile)
                    .getOrElse { err ->
                        throw IllegalArgumentException("Toolchain pack manifest.json is invalid: ${err.message}")
                    }
                for (spec in parsedManifest.components) {
                    val compFile = File(stagingDir, spec.relativePath)
                    if (!compFile.exists()) {
                        throw SecurityException("Toolchain pack missing component '${spec.id}' (${spec.relativePath}).")
                    }
                    val expectedSha = spec.expectedSha256?.trim()?.lowercase()
                    if (!expectedSha.isNullOrEmpty() && compFile.isFile) {
                        val actualSha = toolchainManager.computeFileSha256(compFile).lowercase()
                        if (actualSha != expectedSha) {
                            throw SecurityException(
                                "Toolchain pack SHA-256 mismatch for '${spec.id}' (${spec.relativePath}). Existing toolchain preserved."
                            )
                        }
                    }
                }
                if (targetDir.exists()) {
                    targetDir.renameTo(backupDir)
                }
                val moved = stagingDir.renameTo(targetDir) || run {
                    stagingDir.copyRecursively(targetDir, overwrite = true)
                    true
                }
                if (!moved) {
                    if (backupDir.exists()) backupDir.renameTo(targetDir)
                    throw IllegalStateException("Failed to install imported toolchain pack.")
                }
                backupDir.deleteRecursively()
                toolchainManager.inspectEnvironment().also { assessment ->
                    _snapshot.update { it.copy(toolchainAssessment = assessment) }
                }
            } catch (t: Throwable) {
                if (!targetDir.exists() && backupDir.exists()) {
                    backupDir.renameTo(targetDir)
                }
                throw t
            } finally {
                tmpZip.delete()
                stagingDir.deleteRecursively()
                backupDir.deleteRecursively()
            }
        }
    }

    suspend fun runBuild(
        selectedZip: SelectedZipInfo,
        options: BuildOptions = BuildOptions(),
        allowOnlineDownload: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val jobId = "job_${UUID.randomUUID().toString().take(8)}"
        val buildsRoot = File(context.filesDir, "builds").apply { mkdirs() }
        cleanupOldBuilds(buildsRoot, keepCount = 5, activeJobId = jobId)
        val jobDir = File(buildsRoot, jobId).apply { mkdirs() }
        val workZip = File(jobDir, "input.zip")
        val extractedDir = File(jobDir, "project")
        val compileWorkDir = File(jobDir, "compile_work")
        val aarExtractDir = File(jobDir, "aar_work")
        val outputFolder = File(jobDir, "APK_Outputs").apply { mkdirs() }
        val logsDir = File(outputFolder, "logs").apply { mkdirs() }
        val fullLogFile = File(outputFolder, "BUILD_LOG.txt")

        val logBuffer = mutableListOf<String>()

        fun appendLog(line: String) {
            val stamped = line.trimEnd()
            synchronized(logBuffer) {
                logBuffer.add(stamped)
                runCatching { fullLogFile.appendText(stamped + "\n", StandardCharsets.UTF_8) }
            }
            _snapshot.update { current ->
                current.copy(logs = current.logs + stamped)
            }
        }

        fun updateStage(
            stage: BuildStage,
            status: StageStatus,
            detail: String,
            progressFraction: Float? = null
        ) {
            _snapshot.update { current ->
                val updatedStages = current.stages.map { item ->
                    if (item.stage == stage) {
                        item.copy(
                            status = status,
                            detail = detail,
                            progressFraction = progressFraction
                        )
                    } else {
                        item
                    }
                }
                val newStatus = when (status) {
                    StageStatus.ACTIVE -> BuildStatusState.Running(stage, detail)
                    else -> current.statusState
                }
                current.copy(stages = updatedStages, statusState = newStatus)
            }
        }

        fun failBuild(stage: BuildStage, headline: String, message: String) {
            appendLog("[FAILED] [${stage.label}] $headline — $message")
            updateStage(stage, StageStatus.FAILED, message)
            _snapshot.update { current ->
                current.copy(
                    statusState = BuildStatusState.Failed(
                        stage = stage,
                        headline = headline,
                        errorMessage = message,
                        logFilePath = fullLogFile.takeIf { it.isFile }?.absolutePath
                    )
                )
            }
        }

        _snapshot.value = BuildPipelineSnapshot(
            stages = defaultStageList(),
            statusState = BuildStatusState.Running(BuildStage.ZIP_VALIDATION, "Preparing build job $jobId…"),
            toolchainAssessment = _snapshot.value.toolchainAssessment,
            logs = emptyList()
        )
        appendLog(
            "Starting ${if (allowOnlineDownload) "hybrid online-enabled" else "offline-first"} build $jobId for ${selectedZip.displayName}"
        )

        try {
            // Stage 1: ZIP Validation
            updateStage(BuildStage.ZIP_VALIDATION, StageStatus.ACTIVE, "Copying and validating ZIP archive…")
            val uri = Uri.parse(selectedZip.uriString)
            val validation = zipProcessor.copyAndValidateFromUri(
                contentResolver = context.contentResolver,
                uri = uri,
                destArchiveFile = workZip,
                expectedTotalBytes = selectedZip.sizeBytes.takeIf { it > 0L }
            )
            if (!validation.hasZipEntries) {
                failBuild(
                    BuildStage.ZIP_VALIDATION,
                    "Invalid ZIP Archive",
                    "Selected file contains no readable ZIP entries."
                )
                return@withContext
            }
            appendLog("ZIP validated: ${validation.entryCount} entries (${formatBytes(validation.sizeBytes)})")
            updateStage(BuildStage.ZIP_VALIDATION, StageStatus.DONE, "${validation.entryCount} entries verified")

            // Stage 2: Extraction (with Zip-Slip protection)
            updateStage(BuildStage.EXTRACTION, StageStatus.ACTIVE, "Extracting project files safely…")
            val extraction = zipProcessor.extractSafely(
                archiveFile = workZip,
                destinationDir = extractedDir,
                totalEntriesHint = validation.entryCount
            ) { done, _, _ ->
                val frac = if (validation.entryCount > 0) done.toFloat() / validation.entryCount.toFloat() else null
                updateStage(BuildStage.EXTRACTION, StageStatus.ACTIVE, "Extracted $done/${validation.entryCount} entries…", frac)
            }
            appendLog("Extracted ${extraction.fileCount} file(s) safely (${formatBytes(extraction.totalBytesWritten)})")
            updateStage(BuildStage.EXTRACTION, StageStatus.DONE, "${extraction.fileCount} file(s) extracted")

            // Stage 3: Project Analysis
            updateStage(BuildStage.PROJECT_ANALYSIS, StageStatus.ACTIVE, "Inspecting Gradle, manifest, and sources…")
            val projectInfo = projectAnalyzer.analyze(extractedDir)
            _snapshot.update { it.copy(detectedProject = projectInfo) }
            if (!projectInfo.projectType.isSupportedNativeAndroid) {
                failBuild(
                    BuildStage.PROJECT_ANALYSIS,
                    projectInfo.projectType.title,
                    "ZIP2APK Builder compiles native Android Kotlin/Java Gradle projects only."
                )
                return@withContext
            }
            appendLog(
                "Detected ${projectInfo.projectType.title}: id=${projectInfo.applicationId ?: projectInfo.namespace}, " +
                    "kotlin=${projectInfo.kotlinPluginVersion ?: "?"}, jvmTarget=${projectInfo.jvmTarget ?: "11 (default)"}, " +
                    "compose=${projectInfo.usesCompose}, .kt=${projectInfo.kotlinFileCount}, .java=${projectInfo.javaFileCount}"
            )
            projectInfo.warnings.forEach { appendLog("[analyzer-WARN] $it") }
            updateStage(
                BuildStage.PROJECT_ANALYSIS,
                StageStatus.DONE,
                "${projectInfo.applicationId ?: projectInfo.namespace ?: "Android app"} (${projectInfo.kotlinFileCount} .kt, ${projectInfo.javaFileCount} .java)"
            )

            // Stage 4: Toolchain Preparation
            updateStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.ACTIVE, "Checking on-device offline toolchain…")
            val assessment = toolchainManager.inspectEnvironment()
            _snapshot.update { it.copy(toolchainAssessment = assessment) }
            val paths = toolchainManager.resolveRunnablePaths()
            val androidJar = paths.androidJar
            val aapt2Exec = paths.aapt2Executable
            if (androidJar == null || !androidJar.isFile || aapt2Exec == null || !aapt2Exec.canExecute()) {
                val reason = assessment.blockerReason
                    ?: "Offline Android SDK (android.jar) or AAPT2 executable is missing or not executable on this device ABI."
                appendLog("[BLOCKED] $reason")
                updateStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.BLOCKED, reason)
                _snapshot.update {
                    it.copy(
                        statusState = BuildStatusState.Blocked(
                            stage = BuildStage.TOOLCHAIN_PREPARATION,
                            headline = assessment.blockerTitle ?: "Offline Toolchain Not Ready",
                            explanation = reason,
                            detectedProject = projectInfo,
                            toolchainAssessment = assessment
                        )
                    )
                }
                return@withContext
            }
            appendLog("Toolchain ready: aapt2=${aapt2Exec.name}, android.jar=${formatBytes(androidJar.length())}, m2=${paths.m2RepositoryDir?.name ?: "none"}")
            updateStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.DONE, "AAPT2, K2JVMCompiler, ECJ, D8 & apksig ready")

            // Stage 5: Offline-First Dependency Resolution (+ On-Demand Online Fetch if needed)
            updateStage(BuildStage.DEPENDENCY_RESOLUTION, StageStatus.ACTIVE, "Resolving offline & cached Maven/AAR dependencies…")
            val extraM2Dirs = listOf(onlineM2CacheDir).filter { it.isDirectory }
            var depBundle = dependencyResolver.resolveForInProcessBuild(
                projectInfo = projectInfo,
                m2RepositoryDir = paths.m2RepositoryDir,
                projectRootDir = File(projectInfo.projectRootPath),
                aarExtractDir = aarExtractDir,
                extraM2Dirs = extraM2Dirs
            )
            var preflightIssues = BuildPreflight.runAll(
                info = projectInfo,
                versionSubstitutions = depBundle.versionSubstitutions,
                missingKnownUnbundled = depBundle.missingKnownUnbundled,
                resolvedCoordinates = depBundle.resolvedCoordinates,
                unsupportedPlugins = depBundle.unsupportedPlugins,
                resolverSummary = depBundle.summary
            )
            // Block immediately for features internet cannot solve on-device (KSP/kapt, ViewBinding, Parcelize, flavors, etc.)
            val nonNetworkBlockers = preflightIssues.filter {
                it.severity == BuildPreflight.Severity.BLOCK &&
                    it.code != "UNSUPPORTED_LIBRARY" &&
                    it.code != "VERSION_MAJOR_MISMATCH"
            }
            if (nonNetworkBlockers.isNotEmpty()) {
                nonNetworkBlockers.forEach { issue ->
                    appendLog("[preflight-ERROR] ${issue.code}: ${issue.message}")
                }
                failBuild(
                    BuildStage.DEPENDENCY_RESOLUTION,
                    "Project Not Supported On-Device",
                    BuildPreflight.formatBlockMessage(nonNetworkBlockers)
                )
                return@withContext
            }

            // Collect genuinely downloadable missing coordinates (including major-version mismatches).
            val majorMismatchCoords = extractMajorMismatchCoordinates(depBundle.versionSubstitutions, preflightIssues)
            val neededOnlineCoords = (depBundle.missingCoordinates + majorMismatchCoords)
                .filter { it.isNotBlank() && !it.startsWith("com.android.tools.build:") }
                .distinct()

            if (neededOnlineCoords.isNotEmpty()) {
                val internetOn = NetworkConnectivityHelper.isInternetAvailable(context)
                if (!allowOnlineDownload) {
                    val msg = if (internetOn) {
                        "${neededOnlineCoords.size} library artifact(s) are not bundled offline. Internet is ON—tap Download & Continue to fetch and cache them for offline reuse."
                    } else {
                        "${neededOnlineCoords.size} library artifact(s) are not bundled offline. Please turn on Wi-Fi or mobile data, then tap Download & Continue. Downloaded libraries are cached for future offline builds."
                    }
                    appendLog("[deps-NET] $msg")
                    neededOnlineCoords.take(10).forEach { appendLog("[deps-NET] Missing: $it") }
                    updateStage(BuildStage.DEPENDENCY_RESOLUTION, StageStatus.BLOCKED, "Internet required for ${neededOnlineCoords.size} missing librar${if (neededOnlineCoords.size == 1) "y" else "ies"}")
                    _snapshot.update { current ->
                        current.copy(
                            statusState = BuildStatusState.NeedsInternet(
                                stage = BuildStage.DEPENDENCY_RESOLUTION,
                                headline = if (internetOn) "Download Missing Libraries?" else "Internet Required for Missing Libraries",
                                message = msg,
                                missingCoordinates = neededOnlineCoords,
                                unbundledHints = depBundle.missingKnownUnbundled,
                                isInternetCurrentlyOn = internetOn,
                                detectedProject = projectInfo
                            )
                        )
                    }
                    return@withContext
                } else if (!internetOn) {
                    val msg = "Internet is still turned off. Please enable Wi-Fi or mobile data and tap Download & Continue again."
                    appendLog("[deps-NET] $msg")
                    updateStage(BuildStage.DEPENDENCY_RESOLUTION, StageStatus.BLOCKED, "Waiting for internet connection")
                    _snapshot.update { current ->
                        current.copy(
                            statusState = BuildStatusState.NeedsInternet(
                                stage = BuildStage.DEPENDENCY_RESOLUTION,
                                headline = "Internet Connection Off",
                                message = msg,
                                missingCoordinates = neededOnlineCoords,
                                unbundledHints = depBundle.missingKnownUnbundled,
                                isInternetCurrentlyOn = false,
                                detectedProject = projectInfo
                            )
                        )
                    }
                    return@withContext
                } else {
                    appendLog("[online] Fetching ${neededOnlineCoords.size} missing dependency coordinate(s) into local cache…")
                    updateStage(
                        BuildStage.DEPENDENCY_RESOLUTION,
                        StageStatus.ACTIVE,
                        "Downloading missing libraries (0/${neededOnlineCoords.size})…"
                    )
                    val fetchResult = onlineMavenFetcher.fetchMissingArtifacts(
                        missingCoordinates = neededOnlineCoords,
                        cacheDir = onlineM2CacheDir,
                        existingLocalM2Dirs = listOfNotNull(paths.m2RepositoryDir),
                        minSdk = projectInfo.minSdk ?: 24,
                        onProgress = { done, total, currentCoord ->
                            val frac = if (total > 0) done.toFloat() / total.toFloat() else null
                            updateStage(
                                BuildStage.DEPENDENCY_RESOLUTION,
                                StageStatus.ACTIVE,
                                "Downloading $done/$total: $currentCoord",
                                frac.takeIf { it != null && it > 0f && it < 1f }
                            )
                        },
                        onLog = ::appendLog
                    )
                    appendLog(
                        "[online] Downloaded ${fetchResult.downloadedCoordinates.size} artifact(s) " +
                            "(${formatBytes(fetchResult.totalBytesDownloaded)}) in ${fetchResult.elapsedMs} ms; " +
                            "skipped ${fetchResult.skippedAlreadyLocal} already local; " +
                            "${fetchResult.failedCoordinates.size} failed."
                    )
                    // Re-resolve locally with bundled m2repository + updated online cache overlay.
                    depBundle = dependencyResolver.resolveForInProcessBuild(
                        projectInfo = projectInfo,
                        m2RepositoryDir = paths.m2RepositoryDir,
                        projectRootDir = File(projectInfo.projectRootPath),
                        aarExtractDir = aarExtractDir,
                        extraM2Dirs = listOf(onlineM2CacheDir).filter { it.isDirectory }
                    )
                    preflightIssues = BuildPreflight.runAll(
                        info = projectInfo,
                        versionSubstitutions = depBundle.versionSubstitutions,
                        missingKnownUnbundled = depBundle.missingKnownUnbundled,
                        resolvedCoordinates = depBundle.resolvedCoordinates,
                        unsupportedPlugins = depBundle.unsupportedPlugins,
                        resolverSummary = depBundle.summary
                    )
                    if (depBundle.missingCoordinates.isNotEmpty() && fetchResult.failedCoordinates.isNotEmpty()) {
                        val failSummary = "Could not download ${fetchResult.failedCoordinates.size} required artifact(s) from Google Maven, Maven Central, or JitPack."
                        appendLog("[online-ERROR] $failSummary")
                        updateStage(BuildStage.DEPENDENCY_RESOLUTION, StageStatus.BLOCKED, failSummary)
                        _snapshot.update { current ->
                            current.copy(
                                statusState = BuildStatusState.NeedsInternet(
                                    stage = BuildStage.DEPENDENCY_RESOLUTION,
                                    headline = "Some Libraries Could Not Download",
                                    message = "$failSummary Check your internet connection or repository coordinates, then retry.",
                                    missingCoordinates = depBundle.missingCoordinates,
                                    unbundledHints = depBundle.missingKnownUnbundled,
                                    isInternetCurrentlyOn = NetworkConnectivityHelper.isInternetAvailable(context),
                                    detectedProject = projectInfo,
                                    failedDetails = fetchResult.failedCoordinates
                                )
                            )
                        }
                        return@withContext
                    }
                }
            }

            if (depBundle.versionSubstitutions.isNotEmpty()) {
                depBundle.versionSubstitutions.forEach { sub ->
                    appendLog("[deps-WARN] Version substituted: $sub")
                }
            }
            if (depBundle.ignoredDependencies.isNotEmpty()) {
                depBundle.ignoredDependencies.forEach { ign ->
                    appendLog("[deps-INFO] $ign")
                }
            }
            if (depBundle.missingKnownUnbundled.isNotEmpty()) {
                appendLog(
                    "[deps-WARN] Unbundled library not cached locally: " +
                        depBundle.missingKnownUnbundled.joinToString(", ")
                )
            }
            if (depBundle.missingCoordinates.isNotEmpty()) {
                val preview = depBundle.missingCoordinates.take(10).joinToString(", ")
                val more = if (depBundle.missingCoordinates.size > 10) " (+${depBundle.missingCoordinates.size - 10} more)" else ""
                appendLog("[deps-WARN] Still missing ${depBundle.missingCoordinates.size} artifact(s): $preview$more")
            }
            preflightIssues.forEach { issue ->
                val tag = if (issue.severity == BuildPreflight.Severity.BLOCK) "preflight-ERROR" else "preflight-WARN"
                appendLog("[$tag] ${issue.code}: ${issue.message}")
            }
            if (preflightIssues.any { it.severity == BuildPreflight.Severity.BLOCK }) {
                failBuild(
                    BuildStage.DEPENDENCY_RESOLUTION,
                    "Project Not Supported On-Device",
                    BuildPreflight.formatBlockMessage(preflightIssues)
                )
                return@withContext
            }
            appendLog(
                "Resolved ${depBundle.classpathJars.size} classpath JAR(s) and ${depBundle.aarResources.size} AAR resource overlay(s)" +
                    if (depBundle.versionSubstitutions.isNotEmpty()) " (${depBundle.versionSubstitutions.size} version substitution(s))" else ""
            )
            updateStage(
                BuildStage.DEPENDENCY_RESOLUTION,
                StageStatus.DONE,
                "${depBundle.classpathJars.size} JAR(s), ${depBundle.aarResources.size} AAR overlay(s)" +
                    if (depBundle.versionSubstitutions.isNotEmpty()) " • ${depBundle.versionSubstitutions.size} ver swapped" else ""
            )

            // Stages 6-9: AAPT2 (binary + proto) -> K2JVMCompiler -> ECJ -> D8 -> APK & AAB packaging
            val compileResult = inProcessCompiler.compileProject(
                projectInfo = projectInfo,
                dependencyBundle = depBundle,
                androidJar = androidJar,
                aapt2Executable = aapt2Exec,
                zipalignExecutable = paths.zipalignExecutable,
                workDir = compileWorkDir,
                options = options,
                onStageStart = { st, detail -> updateStage(st, StageStatus.ACTIVE, detail) },
                onStageDone = { st, detail -> updateStage(st, StageStatus.DONE, detail) },
                onLogLine = ::appendLog,
                m2RepositoryDir = paths.m2RepositoryDir,
                persistentLogsDir = logsDir
            )
            if (!compileResult.success) {
                val failedStage = compileResult.failedStage ?: BuildStage.KOTLIN_JAVA_COMPILATION
                failBuild(
                    failedStage,
                    "${failedStage.label} Failed",
                    compileResult.errorMessage ?: "Compilation failed without a detailed message."
                )
                return@withContext
            }

            // Stage 10: Signing (Debug APK, Release APK, Release AAB)
            updateStage(BuildStage.APK_SIGNING, StageStatus.ACTIVE, "Signing Debug/Release APK & Release AAB…")
            val moduleName = (projectInfo.appModuleName ?: "app").replace(Regex("[^A-Za-z0-9._-]"), "_")
            val customIdentity = signingKeyManager.loadCustomKeystore(customKeystoreFile)
            val uploadIdentity = if (customIdentity != null) {
                appendLog(
                    "Using imported custom release keystore: alias=${customIdentity.alias}, " +
                        "sha256=${customIdentity.sha256Fingerprint.take(16)}…"
                )
                customIdentity
            } else {
                val ksFile = toolchainManager.keystoreFile
                if (!options.reuseSavedSigningKey && ksFile.exists()) {
                    ksFile.delete()
                    appendLog("Signing key reset requested; generating a fresh upload keystore.")
                }
                signingKeyManager.ensureLocalUploadJks(ksFile).also { id ->
                    appendLog(
                        "Upload keystore ${if (id.reusedExisting) "reused (updates preserved)" else "generated"}: " +
                            "alias=${id.alias}, sha256=${id.sha256Fingerprint.take(16)}…"
                    )
                }
            }

            var signedDebugApk: BuildArtifact? = null
            var signedReleaseApk: BuildArtifact? = null
            var signedReleaseAab: BuildArtifact? = null
            var aabWarning = compileResult.aabWarning
            val minSdk = (projectInfo.minSdk ?: 24).coerceAtLeast(21)

            compileResult.unsignedDebugApk?.let { unsigned ->
                val outFile = File(outputFolder, "$moduleName-debug-signed.apk")
                val sig = apkSigner.signAndVerifyApk(unsigned, outFile, uploadIdentity, minSdk)
                if (!sig.verified) {
                    failBuild(
                        BuildStage.SIGNATURE_VERIFICATION,
                        "Debug APK Verification Failed",
                        sig.errors.joinToString("; ").ifBlank { "Invalid APK signature." }
                    )
                    return@withContext
                }
                appendLog("Signed Debug APK: ${outFile.name} (${formatBytes(outFile.length())})")
                val verify = artifactVerifier.verifyApk(outFile)
                if (!verify.isValid) {
                    failBuild(BuildStage.SIGNATURE_VERIFICATION, "Debug APK Verification Failed", verify.reason)
                    return@withContext
                }
                appendLog("Signed & verified Debug APK: ${outFile.name} [${sig.schemeSummary}]")
                signedDebugApk = BuildArtifact(
                    fileName = outFile.name,
                    filePath = outFile.absolutePath,
                    sizeBytes = outFile.length(),
                    sha256 = toolchainManager.computeFileSha256(outFile),
                    variant = ArtifactVariant.DEBUG_APK,
                    isSigned = true,
                    signatureVerified = true,
                    signatureScheme = sig.schemeSummary,
                    signerSha256 = sig.signerSha256 ?: uploadIdentity.sha256Fingerprint
                )
            }

            compileResult.unsignedReleaseApk?.let { unsigned ->
                val outFile = File(outputFolder, "$moduleName-release-signed.apk")
                val sig = apkSigner.signAndVerifyApk(unsigned, outFile, uploadIdentity, minSdk)
                if (!sig.verified) {
                    failBuild(
                        BuildStage.SIGNATURE_VERIFICATION,
                        "Release APK Verification Failed",
                        sig.errors.joinToString("; ").ifBlank { "Invalid APK signature." }
                    )
                    return@withContext
                }
                appendLog("Signed Release APK: ${outFile.name} (${formatBytes(outFile.length())})")
                val verify = artifactVerifier.verifyApk(outFile)
                if (!verify.isValid) {
                    failBuild(BuildStage.SIGNATURE_VERIFICATION, "Release APK Verification Failed", verify.reason)
                    return@withContext
                }
                appendLog("Signed & verified Release APK: ${outFile.name} [${sig.schemeSummary}]")
                signedReleaseApk = BuildArtifact(
                    fileName = outFile.name,
                    filePath = outFile.absolutePath,
                    sizeBytes = outFile.length(),
                    sha256 = toolchainManager.computeFileSha256(outFile),
                    variant = ArtifactVariant.RELEASE_APK,
                    isSigned = true,
                    signatureVerified = true,
                    signatureScheme = sig.schemeSummary,
                    signerSha256 = sig.signerSha256 ?: uploadIdentity.sha256Fingerprint
                )
            }

            compileResult.unsignedReleaseAab?.let { unsignedAab ->
                val outAab = File(outputFolder, "$moduleName-release-signed.aab")
                try {
                    val sig = aabBuilder.signAab(unsignedAab, outAab, uploadIdentity)
                    val verify = artifactVerifier.verifyAab(outAab)
                    if (!verify.isValid) {
                        aabWarning = "Signed AAB failed integrity verification: ${verify.reason}"
                        appendLog("[aab-WARN] $aabWarning")
                        outAab.delete()
                    } else {
                        appendLog("Signed & verified AAB bundle: ${outAab.name} (${formatBytes(outAab.length())}) [${sig.signatureScheme}]")
                        signedReleaseAab = BuildArtifact(
                            fileName = outAab.name,
                            filePath = outAab.absolutePath,
                            sizeBytes = outAab.length(),
                            sha256 = toolchainManager.computeFileSha256(outAab),
                            variant = ArtifactVariant.RELEASE_AAB,
                            isSigned = true,
                            signatureVerified = true,
                            signatureScheme = sig.signatureScheme,
                            signerSha256 = sig.signerSha256 ?: uploadIdentity.sha256Fingerprint
                        )
                    }
                } catch (t: Throwable) {
                    val detail = "${t::class.java.simpleName}: ${t.message ?: "AAB signing error"}"
                    aabWarning = "Release AAB signing failed: $detail"
                    appendLog("[aab-WARN] $aabWarning")
                }
            }

            val signedSummary = buildList {
                if (signedDebugApk != null) add("Debug APK")
                if (signedReleaseApk != null) add("Release APK")
                if (signedReleaseAab != null) add("Release AAB")
            }.joinToString(", ")

            if (signedSummary.isBlank()) {
                failBuild(
                    BuildStage.APK_SIGNING,
                    "No Output Produced",
                    aabWarning ?: "Build finished without producing any signed APK or AAB artifact."
                )
                return@withContext
            }

            updateStage(BuildStage.APK_SIGNING, StageStatus.DONE, "Signed: $signedSummary")
            updateStage(BuildStage.SIGNATURE_VERIFICATION, StageStatus.DONE, "Verified: $signedSummary")

            val durationMs = System.currentTimeMillis() - startedAt
            val finalLogs = synchronized(logBuffer) { logBuffer.toList() }
            val depWarnings = buildList {
                if (depBundle.missingKnownUnbundled.isNotEmpty()) {
                    add("Unbundled libraries not included offline: ${depBundle.missingKnownUnbundled.joinToString(", ")}")
                }
                if (depBundle.missingCoordinates.isNotEmpty()) {
                    add("Missing ${depBundle.missingCoordinates.size} offline artifact(s): ${depBundle.missingCoordinates.take(6).joinToString(", ")}")
                }
                val processorDeps = projectInfo.annotationProcessors.filterNot { it.startsWith("plugin:") }
                if (processorDeps.isNotEmpty()) {
                    add("Annotation processing skipped (-proc:none; no KSP/kapt): ${processorDeps.take(6).joinToString(", ")}")
                }
                if (projectInfo.customGradleTasks.isNotEmpty()) {
                    add("Custom Gradle tasks not executed offline: ${projectInfo.customGradleTasks.take(6).joinToString(", ")}")
                }
                preflightIssues
                    .filter { it.severity == BuildPreflight.Severity.WARN && it.code != "CUSTOM_GRADLE_TASKS_IGNORED" && it.code != "ANNOTATION_PROCESSING_SKIPPED" }
                    .forEach { add(it.message) }
            }
            val result = BuildResult(
                jobId = jobId,
                sourceZipName = selectedZip.displayName,
                projectInfo = projectInfo,
                debugApk = signedDebugApk,
                releaseApk = signedReleaseApk,
                releaseAab = signedReleaseAab,
                buildDurationMs = durationMs,
                logLines = finalLogs,
                outputFolderPath = outputFolder.absolutePath,
                logFilePath = fullLogFile.absolutePath,
                releaseDexFallbackWarning = compileResult.releaseDexWarning,
                aabWarning = aabWarning,
                versionSubstitutions = depBundle.versionSubstitutions,
                dependencyWarnings = depWarnings
            )

            runCatching {
                File(outputFolder, "BUILD_INFO.txt").writeText(
                    ResultBundlePackager.buildBuildInfoText(result),
                    StandardCharsets.UTF_8
                )
            }
            appendLog("Saved signed APKs inside folder: ${outputFolder.absolutePath}")
            appendLog("Build succeeded in ${durationMs} ms. Outputs saved to ${outputFolder.absolutePath}")
            _snapshot.update { current ->
                current.copy(statusState = BuildStatusState.Succeeded(result))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val detail = inProcessCompiler.extractRootCauseSummary(t)
            failBuild(
                _snapshot.value.stages.firstOrNull { it.status == StageStatus.ACTIVE }?.stage
                    ?: BuildStage.KOTLIN_JAVA_COMPILATION,
                "Unexpected Build Error",
                detail
            )
        } finally {
            runCatching { workZip.delete() }
            runCatching { extractedDir.deleteRecursively() }
            runCatching { compileWorkDir.deleteRecursively() }
            runCatching { aarExtractDir.deleteRecursively() }
        }
    }

    private fun extractMajorMismatchCoordinates(
        substitutions: List<String>,
        issues: List<BuildPreflight.Issue>
    ): List<String> {
        if (issues.none { it.severity == BuildPreflight.Severity.BLOCK && it.code == "VERSION_MAJOR_MISMATCH" }) {
            return emptyList()
        }
        val regex = Regex("""^(.+?):(.+?): requested (\S+) -> using bundled (\S+)$""")
        val out = linkedSetOf<String>()
        substitutions.forEach { sub ->
            val m = regex.find(sub.trim()) ?: return@forEach
            val (group, artifact, requested, bundled) = m.destructured
            val reqMajor = BuildPreflight.majorOf(requested)
            val bunMajor = BuildPreflight.majorOf(bundled)
            if (reqMajor != null && bunMajor != null && reqMajor != bunMajor) {
                out.add("$group:$artifact:$requested")
            }
        }
        return out.toList()
    }

    private fun cleanupOldBuilds(buildsRoot: File, keepCount: Int, activeJobId: String) {
        runCatching {
            val dirs = buildsRoot.listFiles()
                ?.filter { it.isDirectory && it.name != activeJobId }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            dirs.drop(keepCount).forEach { oldDir ->
                oldDir.deleteRecursively()
            }
        }
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format(java.util.Locale.US, "%.2f MB", mb)
}
