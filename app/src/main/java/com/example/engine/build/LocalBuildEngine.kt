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
import com.example.engine.toolchain.ToolchainPackManifestParser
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BuildPipelineSnapshot(
    val stages: List<StageProgress> = defaultStageList(),
    val statusState: BuildStatusState = BuildStatusState.Idle,
    val detectedProject: DetectedProjectInfo? = null,
    val toolchainAssessment: ToolchainAssessment? = null,
    val logs: List<String> = emptyList()
)

/**
 * Orchestrates the complete 11-stage on-device native Android APK/AAB build pipeline with zero
 * cloud APIs or external build servers. Uses bundled Bionic aapt2/zipalign, in-process K2JVMCompiler
 * + Compose compiler plugin + ECJ + D8/R8, pure-Kotlin ViewBinding generation, AOSP apksig, and
 * RFC 5652 / PKCS#7 AAB JAR signing.
 */
class LocalBuildEngine(
    private val context: Context,
    private val zipProcessor: SecureZipProcessor = SecureZipProcessor(),
    private val projectAnalyzer: AndroidProjectAnalyzer = AndroidProjectAnalyzer(),
    private val signingKeyManager: LocalSigningKeyManager = LocalSigningKeyManager(),
    private val toolchainManager: LocalToolchainManager = LocalToolchainManager(context),
    private val dependencyResolver: OfflineDependencyResolver = OfflineDependencyResolver(),
    private val onlineMavenFetcher: OnlineMavenFetcher = OnlineMavenFetcher(),
    private val inProcessCompiler: InProcessAndroidCompiler = InProcessAndroidCompiler(),
    private val apkSigner: LocalApkSigner = LocalApkSigner(),
    private val aabBuilder: LocalAabBuilder = LocalAabBuilder(),
    private val artifactVerifier: ArtifactVerifier = ArtifactVerifier()
) {

    private val _snapshot = MutableStateFlow(BuildPipelineSnapshot())
    val snapshot: StateFlow<BuildPipelineSnapshot> = _snapshot.asStateFlow()

    val onlineM2CacheDir: File
        get() = File(context.filesDir, "online_m2_cache")

    private val customKeystoreFile: File
        get() = File(context.filesDir, "keystore/custom_upload.jks")

    fun getOnlineCacheStats(): OnlineMavenFetcher.CacheStats =
        OnlineMavenFetcher.computeCacheStats(onlineM2CacheDir)

    fun clearOnlineCache(): Boolean = OnlineMavenFetcher.clearCache(onlineM2CacheDir)

    fun getCustomKeystoreSummary(): LocalSigningKeyManager.CustomKeystoreSummary? =
        signingKeyManager.getCustomKeystoreSummary(customKeystoreFile)

    suspend fun importCustomKeystore(
        uri: Uri,
        storePassword: String,
        alias: String?,
        keyPassword: String?,
        displayName: String
    ): Result<LocalSigningKeyManager.CustomKeystoreSummary> = withContext(Dispatchers.IO) {
        val tempFile = File(context.cacheDir, "keystore_import_${System.nanoTime()}.tmp")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return@withContext Result.failure(IllegalArgumentException("Unable to open selected keystore file."))
            input.use { stream ->
                tempFile.outputStream().use { out -> stream.copyTo(out) }
            }
            val imported = signingKeyManager.importCustomKeystore(
                sourceFile = tempFile,
                destFile = customKeystoreFile,
                storePassword = storePassword,
                alias = alias,
                keyPassword = keyPassword,
                displayName = displayName
            )
            imported.map { id ->
                LocalSigningKeyManager.CustomKeystoreSummary(
                    fileName = displayName,
                    alias = id.alias,
                    sha256Fingerprint = id.sha256Fingerprint
                )
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            tempFile.delete()
        }
    }

    fun clearCustomKeystore() {
        signingKeyManager.clearCustomKeystore(customKeystoreFile)
    }

    suspend fun refreshDiagnostics(): ToolchainAssessment = withContext(Dispatchers.IO) {
        val assessment = toolchainManager.inspectEnvironment(initializeKeystore = true)
        _snapshot.update { it.copy(toolchainAssessment = assessment) }
        assessment
    }

    suspend fun resetPipeline(reInspectToolchain: Boolean = false) {
        val assessment = if (reInspectToolchain) {
            withContext(Dispatchers.IO) { toolchainManager.inspectEnvironment(initializeKeystore = true) }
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
        val stagingArchive = File(context.cacheDir, "toolchain_import_${System.nanoTime()}.zip")
        val stagingDir = File(context.filesDir, "toolchain_import_stage_${System.nanoTime()}")
        val backupDir = File(context.filesDir, "toolchain_backup_${System.nanoTime()}")
        val targetDir = toolchainManager.toolchainRootDir
        try {
            zipProcessor.copyAndValidateFromUri(
                contentResolver = context.contentResolver,
                uri = uri,
                destArchiveFile = stagingArchive,
                expectedTotalBytes = null
            )
            zipProcessor.extractSafely(
                archiveFile = stagingArchive,
                destinationDir = stagingDir
            )

            // Support packs wrapped inside a single top-level directory.
            val packRoot = if (File(stagingDir, "manifest.json").isFile) {
                stagingDir
            } else {
                stagingDir.listFiles()
                    ?.singleOrNull { it.isDirectory && File(it, "manifest.json").isFile }
                    ?: stagingDir
            }

            val device = toolchainManager.probeDeviceCapabilities()
            ToolchainPackManifestParser().validatePackDirectory(
                packRoot = packRoot,
                deviceAbis = device.supportedAbis,
                deviceApiLevel = device.androidApiLevel
            )

            var movedExisting = false
            try {
                if (targetDir.exists()) {
                    if (!targetDir.renameTo(backupDir)) {
                        targetDir.copyRecursively(backupDir, overwrite = true)
                        targetDir.deleteRecursively()
                    }
                    movedExisting = true
                }
                targetDir.parentFile?.mkdirs()
                val committed = if (packRoot == stagingDir) {
                    stagingDir.renameTo(targetDir) || run {
                        stagingDir.copyRecursively(targetDir, overwrite = true)
                        true
                    }
                } else {
                    packRoot.renameTo(targetDir) || run {
                        packRoot.copyRecursively(targetDir, overwrite = true)
                        true
                    }
                }
                check(committed) { "Unable to commit validated toolchain pack into app storage." }
                backupDir.deleteRecursively()
            } catch (commitErr: Throwable) {
                targetDir.deleteRecursively()
                if (movedExisting && backupDir.exists()) {
                    if (!backupDir.renameTo(targetDir)) {
                        backupDir.copyRecursively(targetDir, overwrite = true)
                        backupDir.deleteRecursively()
                    }
                }
                throw commitErr
            }

            val assessment = toolchainManager.inspectEnvironment(initializeKeystore = true)
            _snapshot.update { it.copy(toolchainAssessment = assessment) }
            Result.success(assessment)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            stagingArchive.delete()
            stagingDir.deleteRecursively()
            backupDir.deleteRecursively()
        }
    }

    suspend fun runBuild(
        selectedZip: SelectedZipInfo,
        options: BuildOptions = BuildOptions(),
        allowOnlineDownload: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val jobId = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + "_" + (startedAt % 1000)
        val workspaceDir = File(context.cacheDir, "build_jobs/$jobId")
        val inputZipFile = File(workspaceDir, "input.zip")
        val extractDir = File(workspaceDir, "source")
        val aarExtractDir = File(workspaceDir, "aars")
        val compilerWorkDir = File(workspaceDir, "compiler")
        val outputRootDir = File(context.filesDir, "builds/$jobId")
        val logsDir = File(outputRootDir, "logs")
        logsDir.mkdirs()

        val collectedLogs = ArrayList<String>(256)
        fun log(line: String) {
            val formatted = line.trimEnd()
            if (formatted.isEmpty()) return
            synchronized(collectedLogs) {
                collectedLogs.add(formatted)
                if (collectedLogs.size > 1500) {
                    collectedLogs.removeAt(0)
                }
            }
            _snapshot.update { current ->
                val updated = (current.logs + formatted).takeLast(1500)
                current.copy(logs = updated)
            }
        }

        fun persistLogs(): File {
            val logFile = File(logsDir, "build.log")
            runCatching {
                val content = synchronized(collectedLogs) { collectedLogs.joinToString("\n") }
                logFile.writeText(content)
            }
            return logFile
        }

        fun setStage(
            stage: BuildStage,
            status: StageStatus,
            detail: String = "",
            processed: Long = 0L,
            total: Long? = null,
            fraction: Float? = null
        ) {
            _snapshot.update { current ->
                val nextStages = current.stages.map { item ->
                    if (item.stage == stage) {
                        item.copy(
                            status = status,
                            detail = detail,
                            processedCount = processed,
                            totalCount = total,
                            progressFraction = fraction
                        )
                    } else {
                        item
                    }
                }
                val nextState = if (status == StageStatus.ACTIVE) {
                    BuildStatusState.Running(
                        currentStage = stage,
                        statusHeadline = detail.ifBlank { stage.label }
                    )
                } else {
                    current.statusState
                }
                current.copy(stages = nextStages, statusState = nextState)
            }
        }

        fun failBuild(stage: BuildStage, headline: String, message: String) {
            log("[FAILED] ${stage.label}: $message")
            setStage(stage, StageStatus.FAILED, headline)
            val logFile = persistLogs()
            _snapshot.update {
                it.copy(
                    statusState = BuildStatusState.Failed(
                        stage = stage,
                        headline = headline,
                        errorMessage = message,
                        logFilePath = logFile.absolutePath
                    )
                )
            }
        }

        _snapshot.value = BuildPipelineSnapshot(
            stages = defaultStageList(),
            statusState = BuildStatusState.Running(
                currentStage = BuildStage.ZIP_VALIDATION,
                statusHeadline = "Validating ${selectedZip.displayName}..."
            ),
            toolchainAssessment = _snapshot.value.toolchainAssessment
        )
        log("Starting on-device build job $jobId for '${selectedZip.displayName}'")

        try {
            // ── Stage 1: ZIP validation ────────────────────────────────────────────────────────
            setStage(BuildStage.ZIP_VALIDATION, StageStatus.ACTIVE, "Checking ZIP integrity...")
            val uri = Uri.parse(selectedZip.uriString)
            val validation = zipProcessor.copyAndValidateFromUri(
                contentResolver = context.contentResolver,
                uri = uri,
                destArchiveFile = inputZipFile,
                expectedTotalBytes = selectedZip.sizeBytes.takeIf { it > 0L },
                onBytesRead = { read, total ->
                    val frac = if (total != null && total > 0L) (read.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
                    setStage(BuildStage.ZIP_VALIDATION, StageStatus.ACTIVE, "Reading ZIP (${read / 1024} KB)...", read, total, frac)
                }
            )
            if (!validation.hasZipEntries) {
                failBuild(BuildStage.ZIP_VALIDATION, "Empty ZIP archive", "Selected ZIP contains no files.")
                return@withContext
            }
            log("ZIP validated: ${validation.entryCount} entries, ${validation.sizeBytes} bytes, SHA-256 ${validation.sha256.take(12)}...")
            setStage(
                BuildStage.ZIP_VALIDATION,
                StageStatus.DONE,
                "${validation.entryCount} entries verified",
                validation.sizeBytes,
                validation.sizeBytes,
                1f
            )

            // ── Stage 2: Safe Extraction ───────────────────────────────────────────────────────
            setStage(BuildStage.EXTRACTION, StageStatus.ACTIVE, "Extracting project files safely...")
            val extraction = zipProcessor.extractSafely(
                archiveFile = inputZipFile,
                destinationDir = extractDir,
                totalEntriesHint = validation.entryCount,
                onEntryExtracted = { done, bytes, _ ->
                    val frac = if (validation.entryCount > 0) (done.toFloat() / validation.entryCount.toFloat()).coerceIn(0f, 1f) else null
                    setStage(BuildStage.EXTRACTION, StageStatus.ACTIVE, "Extracted $done/${validation.entryCount} entries", done.toLong(), validation.entryCount.toLong(), frac)
                    if (done % 500 == 0) {
                        log("Extracted $done entries (${bytes / 1024} KB)...")
                    }
                }
            )
            log("Extraction complete: ${extraction.fileCount} files, ${extraction.directoryCount} dirs (${extraction.totalBytesWritten / 1024} KB).")
            setStage(
                BuildStage.EXTRACTION,
                StageStatus.DONE,
                "${extraction.fileCount} files extracted",
                extraction.fileCount.toLong(),
                extraction.fileCount.toLong(),
                1f
            )

            // ── Stage 3: Project Analysis ──────────────────────────────────────────────────────
            setStage(BuildStage.PROJECT_ANALYSIS, StageStatus.ACTIVE, "Inspecting Gradle & Android manifest...")
            val projectInfo = projectAnalyzer.analyze(extraction.extractedRoot)
            _snapshot.update { it.copy(detectedProject = projectInfo) }
            log(
                "Detected ${projectInfo.projectType.title}: appId=${projectInfo.applicationId ?: projectInfo.namespace ?: "unknown"}, " +
                    "kt=${projectInfo.kotlinFileCount}, java=${projectInfo.javaFileCount}, xml=${projectInfo.xmlResourceCount}, " +
                    "compose=${projectInfo.usesCompose}, viewBinding=${projectInfo.usesViewBinding}"
            )
            projectInfo.warnings.forEach { w -> log("[analyze-WARN] $w") }
            if (projectInfo.isBuilderOwnSource) {
                val msg = BuildPreflight.checkBuilderOwnSource(projectInfo).first().message
                log("[BLOCKED] [BUILDER_SELF_SOURCE] $msg")
                setStage(BuildStage.PROJECT_ANALYSIS, StageStatus.BLOCKED, "Builder source blocked")
                failBuild(
                    BuildStage.PROJECT_ANALYSIS,
                    "ZIP2APK Builder own source detected",
                    msg
                )
                return@withContext
            }
            if (!projectInfo.projectType.isSupportedNativeAndroid) {
                failBuild(
                    BuildStage.PROJECT_ANALYSIS,
                    projectInfo.projectType.title,
                    "Zip2Apk builds native Android Gradle projects (Kotlin/Java). Web/HTML archives or unrecognized layouts are not supported."
                )
                return@withContext
            }
            setStage(
                BuildStage.PROJECT_ANALYSIS,
                StageStatus.DONE,
                "${projectInfo.kotlinFileCount} kt, ${projectInfo.javaFileCount} java"
            )

            // ── Stage 4: Toolchain Preparation ─────────────────────────────────────────────────
            setStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.ACTIVE, "Checking on-device compiler toolchain...")
            val assessment = toolchainManager.inspectEnvironment(initializeKeystore = true)
            _snapshot.update { it.copy(toolchainAssessment = assessment) }
            if (!assessment.isReadyForNativeCompilation) {
                val reason = assessment.blockerReason
                    ?: "Required native compiler binaries (aapt2 / android.jar) are missing or incompatible on this device."
                log("[BLOCKED] Toolchain not ready: $reason")
                setStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.BLOCKED, assessment.blockerTitle ?: "Toolchain incomplete")
                persistLogs()
                _snapshot.update {
                    it.copy(
                        statusState = BuildStatusState.Blocked(
                            stage = BuildStage.TOOLCHAIN_PREPARATION,
                            headline = assessment.blockerTitle ?: "On-device toolchain incomplete",
                            explanation = reason,
                            detectedProject = projectInfo,
                            toolchainAssessment = assessment
                        )
                    )
                }
                return@withContext
            }
            val paths = toolchainManager.resolveRunnablePaths()
            val androidJar = paths.androidJar
            val aapt2Exec = paths.aapt2Executable
            if (androidJar == null || aapt2Exec == null) {
                val msg = "Resolved toolchain is missing android.jar or runnable aapt2 binary."
                log("[BLOCKED] $msg")
                setStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.BLOCKED, "Missing android.jar / aapt2")
                persistLogs()
                _snapshot.update {
                    it.copy(
                        statusState = BuildStatusState.Blocked(
                            stage = BuildStage.TOOLCHAIN_PREPARATION,
                            headline = "Missing core SDK binaries",
                            explanation = msg,
                            detectedProject = projectInfo,
                            toolchainAssessment = assessment
                        )
                    )
                }
                return@withContext
            }
            log("Toolchain ready: aapt2=${aapt2Exec.name}, zipalign=${paths.zipalignExecutable?.name ?: "pure-JVM fallback"}, android.jar=${androidJar.parentFile?.name}")
            val selfTest = CompilerSelfTest.verify()
            if (!selfTest.passed) {
                val msg = selfTest.summaryMessage
                log("[BLOCKED] $msg")
                setStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.BLOCKED, "Compiler self-test failed")
                persistLogs()
                _snapshot.update {
                    it.copy(
                        statusState = BuildStatusState.Blocked(
                            stage = BuildStage.TOOLCHAIN_PREPARATION,
                            headline = "Embedded Kotlin compiler incomplete",
                            explanation = msg,
                            detectedProject = projectInfo,
                            toolchainAssessment = assessment
                        )
                    )
                }
                return@withContext
            }
            log(selfTest.summaryMessage)
            setStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.DONE, "On-device toolchain ready")

            // ── Stage 5: Dependency Resolution (Offline + Optional Online Maven Fetch) ─────────
            setStage(BuildStage.DEPENDENCY_RESOLUTION, StageStatus.ACTIVE, "Resolving offline Maven dependencies...")
            val extraM2Dirs = listOfNotNull(onlineM2CacheDir.takeIf { it.isDirectory })
            var depBundle = dependencyResolver.resolveForInProcessBuild(
                projectInfo = projectInfo,
                m2RepositoryDir = paths.m2RepositoryDir,
                projectRootDir = File(projectInfo.projectRootPath),
                aarExtractDir = aarExtractDir,
                extraM2Dirs = extraM2Dirs
            )
            log(depBundle.summary)
            depBundle.versionSubstitutions.forEach { log("[deps] $it") }
            depBundle.substitutionReasons.forEach { log("[deps-reason] $it") }
            depBundle.ignoredDependencies.forEach { log("[deps-skip] $it") }

            val needsOnline = depBundle.missingCoordinates.isNotEmpty() || depBundle.missingKnownUnbundled.isNotEmpty()
            var onlineFetchWarning: String? = null
            if (needsOnline) {
                val missingList = depBundle.missingCoordinates
                val unbundledHints = depBundle.missingKnownUnbundled
                val internetOn = NetworkConnectivityHelper.isInternetAvailable(context)

                if (!allowOnlineDownload) {
                    val hintMsg = if (missingList.isNotEmpty()) {
                        "Missing ${missingList.size} dependency coordinate(s) not found in the offline pack."
                    } else {
                        "Project uses unbundled libraries: ${unbundledHints.joinToString(", ")}."
                    }
                    log("[NeedsInternet] $hintMsg")
                    setStage(BuildStage.DEPENDENCY_RESOLUTION, StageStatus.BLOCKED, "Missing offline dependencies")
                    persistLogs()
                    _snapshot.update {
                        it.copy(
                            statusState = BuildStatusState.NeedsInternet(
                                stage = BuildStage.DEPENDENCY_RESOLUTION,
                                headline = "Additional libraries needed",
                                message = "$hintMsg Connect to the internet to fetch them from Maven Central / Google Maven into local cache.",
                                missingCoordinates = missingList,
                                unbundledHints = unbundledHints,
                                isInternetCurrentlyOn = internetOn,
                                detectedProject = projectInfo
                            )
                        )
                    }
                    return@withContext
                }

                if (!internetOn) {
                    log("[NeedsInternet] Internet download requested, but device appears offline.")
                    setStage(BuildStage.DEPENDENCY_RESOLUTION, StageStatus.BLOCKED, "Device is offline")
                    persistLogs()
                    _snapshot.update {
                        it.copy(
                            statusState = BuildStatusState.NeedsInternet(
                                stage = BuildStage.DEPENDENCY_RESOLUTION,
                                headline = "No internet connection",
                                message = "Turn on Wi-Fi or mobile data to download missing libraries into the local Maven cache.",
                                missingCoordinates = missingList,
                                unbundledHints = unbundledHints,
                                isInternetCurrentlyOn = false,
                                detectedProject = projectInfo
                            )
                        )
                    }
                    return@withContext
                }

                if (missingList.isNotEmpty()) {
                    setStage(
                        BuildStage.DEPENDENCY_RESOLUTION,
                        StageStatus.ACTIVE,
                        "Downloading ${missingList.size} missing library(ies)..."
                    )
                    log("Fetching ${missingList.size} missing coordinate(s) from Maven repositories...")
                    val localRepos = listOfNotNull(paths.m2RepositoryDir)
                    val projectRootDir = File(projectInfo.projectRootPath)
                    val versionCatalogVersions = com.example.engine.gradle.OnlineMavenFetcher.parseVersionCatalogVersions(
                        File(projectRootDir, "gradle/libs.versions.toml")
                    )
                    val gradleProps = com.example.engine.gradle.OnlineMavenFetcher.parseGradleProperties(
                        File(projectRootDir, "gradle.properties")
                    )
                    val fetchResult = onlineMavenFetcher.fetchMissingArtifacts(
                        missingCoordinates = missingList,
                        cacheDir = onlineM2CacheDir,
                        existingLocalM2Dirs = localRepos,
                        minSdk = projectInfo.minSdk ?: 24,
                        versionCatalogVersions = versionCatalogVersions,
                        gradleProperties = gradleProps,
                        onProgress = { downloaded, pending, coord ->
                            setStage(
                                BuildStage.DEPENDENCY_RESOLUTION,
                                StageStatus.ACTIVE,
                                "Fetched $downloaded (left $pending): ${coord.substringAfter(':')}",
                                downloaded.toLong(),
                                (downloaded + pending).toLong().takeIf { it > 0L },
                                null
                            )
                        },
                        onLog = { msg -> log(msg) }
                    )
                    log(
                        "Online Maven fetch done in ${fetchResult.elapsedMs} ms: " +
                            "${fetchResult.downloadedCoordinates.size} downloaded, " +
                            "${fetchResult.skippedAlreadyLocal} local, " +
                            "${fetchResult.failedCoordinates.size} failed."
                    )

                    if (fetchResult.hasFailures && fetchResult.downloadedCoordinates.isEmpty()) {
                        setStage(BuildStage.DEPENDENCY_RESOLUTION, StageStatus.BLOCKED, "Maven download failed")
                        persistLogs()
                        _snapshot.update {
                            it.copy(
                                statusState = BuildStatusState.NeedsInternet(
                                    stage = BuildStage.DEPENDENCY_RESOLUTION,
                                    headline = "Could not download missing dependencies",
                                    message = "Some required Maven coordinates failed to download. Check the error list and retry.",
                                    missingCoordinates = missingList,
                                    unbundledHints = unbundledHints,
                                    isInternetCurrentlyOn = true,
                                    detectedProject = projectInfo,
                                    failedDetails = fetchResult.failedCoordinates
                                )
                            )
                        }
                        return@withContext
                    }

                    if (fetchResult.hasFailures) {
                        val skipped = fetchResult.failedCoordinates.keys.joinToString(", ")
                        onlineFetchWarning = "Some Maven coordinates could not be downloaded and were skipped: $skipped"
                        log("[online-WARN] $onlineFetchWarning")
                    }

                    // Re-resolve including freshly cached artifacts.
                    aarExtractDir.deleteRecursively()
                    depBundle = dependencyResolver.resolveForInProcessBuild(
                        projectInfo = projectInfo,
                        m2RepositoryDir = paths.m2RepositoryDir,
                        projectRootDir = File(projectInfo.projectRootPath),
                        aarExtractDir = aarExtractDir,
                        extraM2Dirs = listOfNotNull(onlineM2CacheDir.takeIf { it.isDirectory })
                    )
                    log("Re-resolved after fetch: ${depBundle.summary}")
                }
            }

            // Compute Inspector status for each detected unbundled library family.
            if (projectInfo.unsupportedLibraries.isNotEmpty()) {
                val missingLower = depBundle.missingKnownUnbundled.map { it.lowercase() }.toSet()
                val onlineCachedJars = onlineM2CacheDir.takeIf { it.isDirectory }
                    ?.walkTopDown()?.filter { it.isFile && (it.extension == "jar" || it.extension == "aar") }
                    ?.map { it.path.lowercase() }?.toList().orEmpty()
                val statuses = linkedMapOf<String, String>()
                projectInfo.unsupportedLibraries.forEach { lib ->
                    val key = lib.substringBefore(" ").lowercase()
                    val isMissing = missingLower.any { it.contains(key) || lib.lowercase().contains(it) }
                    val isOnline = onlineCachedJars.any { it.contains(key.replace('.', '/')) || it.contains(key.replace(':', '/')) }
                    statuses[lib] = when {
                        isMissing -> "missing"
                        isOnline -> "downloaded online"
                        else -> "bundled"
                    }
                }
                val enrichedProject = projectInfo.copy(unbundledLibraryStatuses = statuses)
                _snapshot.update { it.copy(detectedProject = enrichedProject) }
            }

            // ── Preflight Compatibility Checks ─────────────────────────────────────────────────
            val preflightIssues = BuildPreflight.runAll(
                info = projectInfo,
                versionSubstitutions = depBundle.versionSubstitutions,
                missingKnownUnbundled = depBundle.missingKnownUnbundled,
                resolvedCoordinates = depBundle.resolvedCoordinates,
                unsupportedPlugins = depBundle.unsupportedPlugins,
                resolverSummary = depBundle.summary
            )
            val preflightWarnings = preflightIssues
                .filter { it.severity == BuildPreflight.Severity.WARN }
                .map { "[${it.code}] ${it.message}" }
            val versionSubCount = preflightWarnings.count { it.contains("VERSION_MINOR_SUBSTITUTED") }
            if (versionSubCount > 0) {
                log("[preflight-INFO] $versionSubCount version${if (versionSubCount == 1) "" else "s"} substituted (expand log details for list).")
            }
            preflightWarnings.forEach { log("[preflight-WARN] $it") }

            val preflightBlockers = preflightIssues.filter { it.severity == BuildPreflight.Severity.BLOCK }
            if (preflightBlockers.isNotEmpty()) {
                val blockMsg = BuildPreflight.formatBlockMessage(preflightIssues)
                failBuild(BuildStage.DEPENDENCY_RESOLUTION, "Preflight check blocked build", blockMsg)
                return@withContext
            }

            val allDependencyWarnings = buildList {
                addAll(preflightWarnings)
                onlineFetchWarning?.let { add(it) }
                if (depBundle.missingCoordinates.isNotEmpty()) {
                    add("Unresolved Maven coordinates skipped: ${depBundle.missingCoordinates.joinToString(", ")}")
                }
            }

            setStage(
                BuildStage.DEPENDENCY_RESOLUTION,
                StageStatus.DONE,
                "${depBundle.classpathJars.size} JARs, ${depBundle.aarResources.size} AARs"
            )

            // ── Stages 6–9: In-Process Native Compilation ──────────────────────────────────────
            val compileResult = inProcessCompiler.compileProject(
                projectInfo = projectInfo,
                dependencyBundle = depBundle,
                androidJar = androidJar,
                aapt2Executable = aapt2Exec,
                zipalignExecutable = paths.zipalignExecutable,
                workDir = compilerWorkDir,
                options = options,
                onStageStart = { stage, detail ->
                    setStage(stage, StageStatus.ACTIVE, detail)
                },
                onStageDone = { stage, detail ->
                    setStage(stage, StageStatus.DONE, detail)
                },
                onLogLine = { line -> log(line) },
                m2RepositoryDir = paths.m2RepositoryDir,
                persistentLogsDir = logsDir
            )

            if (!compileResult.success) {
                val failedStage = compileResult.failedStage ?: BuildStage.KOTLIN_JAVA_COMPILATION
                failBuild(
                    failedStage,
                    "${failedStage.label} failed",
                    compileResult.errorMessage ?: "Compilation failed without details."
                )
                return@withContext
            }

            // ── Stage 10: Signing (Debug APK, Release APK, Release AAB) ────────────────────────
            setStage(BuildStage.APK_SIGNING, StageStatus.ACTIVE, "Loading signing identity...")
            val customIdentity = if (options.reuseSavedSigningKey) {
                signingKeyManager.loadCustomKeystore(customKeystoreFile)
            } else {
                null
            }
            val signingIdentity = customIdentity ?: signingKeyManager.ensureLocalUploadJks(
                keystoreFile = toolchainManager.keystoreFile,
                forceRegenerate = !options.reuseSavedSigningKey
            )
            log(
                "Signing with ${if (signingIdentity.isCustomKeystore) "custom keystore" else "local upload keystore"} " +
                    "(alias='${signingIdentity.alias}', reused=${signingIdentity.reusedExisting}, " +
                    "sha256=${signingIdentity.sha256Fingerprint.take(12)}...)"
            )

            val baseAppName = buildArtifactBaseName(projectInfo, selectedZip.displayName)
            val outputsFolderName = ResultBundlePackager.buildOutputsFolderName(
                BuildResult(
                    jobId = jobId,
                    sourceZipName = selectedZip.displayName,
                    projectInfo = projectInfo,
                    debugApk = null,
                    releaseApk = null,
                    releaseAab = null,
                    buildDurationMs = 0L,
                    logLines = emptyList()
                )
            )
            val artifactsDir = File(outputRootDir, outputsFolderName).apply { mkdirs() }
            val minSdkForSigning = (projectInfo.minSdk ?: 24).coerceAtLeast(21)

            var debugArtifact: BuildArtifact? = null
            var releaseArtifact: BuildArtifact? = null
            var aabArtifact: BuildArtifact? = null

            compileResult.unsignedDebugApk?.let { unsignedDebug ->
                setStage(BuildStage.APK_SIGNING, StageStatus.ACTIVE, "Signing Debug APK...")
                val signedDebugFile = File(artifactsDir, "$baseAppName-debug-signed.apk")
                val signCheck = apkSigner.signAndVerifyApk(
                    inputApk = unsignedDebug,
                    outputSignedApk = signedDebugFile,
                    identity = signingIdentity,
                    minSdkVersion = minSdkForSigning
                )
                if (!signCheck.verified) {
                    failBuild(
                        BuildStage.APK_SIGNING,
                        "Debug APK signing failed",
                        signCheck.errors.joinToString("; ").ifBlank { "Signature verification returned false." }
                    )
                    return@withContext
                }
                debugArtifact = BuildArtifact(
                    fileName = signedDebugFile.name,
                    filePath = signedDebugFile.absolutePath,
                    sizeBytes = signedDebugFile.length(),
                    sha256 = sha256Of(signedDebugFile),
                    variant = ArtifactVariant.DEBUG_APK,
                    isSigned = true,
                    signatureVerified = true,
                    signatureScheme = signCheck.schemeSummary,
                    signerSha256 = signCheck.signerSha256
                )
                log("Signed & verified Debug APK: ${signedDebugFile.name} (${signedDebugFile.length()} bytes)")
            }

            compileResult.unsignedReleaseApk?.let { unsignedRelease ->
                setStage(BuildStage.APK_SIGNING, StageStatus.ACTIVE, "Signing Release APK...")
                val signedReleaseFile = File(artifactsDir, "$baseAppName-release-signed.apk")
                val signCheck = apkSigner.signAndVerifyApk(
                    inputApk = unsignedRelease,
                    outputSignedApk = signedReleaseFile,
                    identity = signingIdentity,
                    minSdkVersion = minSdkForSigning
                )
                if (!signCheck.verified) {
                    failBuild(
                        BuildStage.APK_SIGNING,
                        "Release APK signing failed",
                        signCheck.errors.joinToString("; ").ifBlank { "Signature verification returned false." }
                    )
                    return@withContext
                }
                releaseArtifact = BuildArtifact(
                    fileName = signedReleaseFile.name,
                    filePath = signedReleaseFile.absolutePath,
                    sizeBytes = signedReleaseFile.length(),
                    sha256 = sha256Of(signedReleaseFile),
                    variant = ArtifactVariant.RELEASE_APK,
                    isSigned = true,
                    signatureVerified = true,
                    signatureScheme = signCheck.schemeSummary,
                    signerSha256 = signCheck.signerSha256
                )
                log("Signed & verified Release APK: ${signedReleaseFile.name} (${signedReleaseFile.length()} bytes)")
            }

            var aabWarning = compileResult.aabWarning
            compileResult.unsignedReleaseAab?.let { unsignedAab ->
                setStage(BuildStage.APK_SIGNING, StageStatus.ACTIVE, "Signing Release AAB...")
                val signedAabFile = File(artifactsDir, "$baseAppName-release-signed.aab")
                runCatching {
                    val aabSign = aabBuilder.signAab(
                        unsignedAab = unsignedAab,
                        outputSignedAab = signedAabFile,
                        identity = signingIdentity
                    )
                    aabArtifact = BuildArtifact(
                        fileName = signedAabFile.name,
                        filePath = signedAabFile.absolutePath,
                        sizeBytes = signedAabFile.length(),
                        sha256 = sha256Of(signedAabFile),
                        variant = ArtifactVariant.RELEASE_AAB,
                        isSigned = aabSign.signed,
                        signatureVerified = false,
                        signatureScheme = aabSign.signatureScheme,
                        signerSha256 = aabSign.signerSha256
                    )
                    log("Signed & verified AAB bundle: ${signedAabFile.name} (${signedAabFile.length()} bytes)")
                }.onFailure { err ->
                    signedAabFile.delete()
                    aabWarning = "Release AAB signing failed: ${err.message ?: err::class.java.simpleName}"
                    log("[AAB-WARN] $aabWarning")
                }
            }

            if (debugArtifact == null && releaseArtifact == null && aabArtifact == null) {
                failBuild(BuildStage.APK_SIGNING, "No artifacts produced", "Compiler completed without producing any APK or AAB.")
                return@withContext
            }
            setStage(BuildStage.APK_SIGNING, StageStatus.DONE, "Signed with v1+v2+v3 / PKCS#7")

            // ── Stage 11: Final Structure & Signature Verification ─────────────────────────────
            setStage(BuildStage.SIGNATURE_VERIFICATION, StageStatus.ACTIVE, "Verifying signed outputs...")
            debugArtifact?.let { art ->
                val check = artifactVerifier.verifyApk(File(art.filePath))
                if (!check.isValid) {
                    failBuild(BuildStage.SIGNATURE_VERIFICATION, "Invalid Debug APK", check.reason)
                    return@withContext
                }
                log("[verify] Debug APK OK: ${check.reason}")
            }
            releaseArtifact?.let { art ->
                val check = artifactVerifier.verifyApk(File(art.filePath))
                if (!check.isValid) {
                    failBuild(BuildStage.SIGNATURE_VERIFICATION, "Invalid Release APK", check.reason)
                    return@withContext
                }
                log("[verify] Release APK OK: ${check.reason}")
            }
            aabArtifact?.let { art ->
                val check = artifactVerifier.verifyAab(File(art.filePath))
                if (!check.isValid) {
                    File(art.filePath).delete()
                    aabArtifact = null
                    aabWarning = "AAB failed verification: ${check.reason}"
                    log("[AAB-WARN] $aabWarning")
                } else {
                    aabArtifact = art.copy(signatureVerified = true)
                    log("[verify] Release AAB OK: ${check.reason}")
                }
            }
            if (debugArtifact == null && releaseArtifact == null && aabArtifact == null) {
                failBuild(BuildStage.SIGNATURE_VERIFICATION, "Verification failed", "All output artifacts failed verification.")
                return@withContext
            }
            setStage(BuildStage.SIGNATURE_VERIFICATION, StageStatus.DONE, "All artifacts verified")

            val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            log("Saved signed APKs inside folder: ${artifactsDir.absolutePath}")
            val finalLogFile = persistLogs()

            val result = BuildResult(
                jobId = jobId,
                sourceZipName = selectedZip.displayName,
                projectInfo = projectInfo,
                debugApk = debugArtifact,
                releaseApk = releaseArtifact,
                releaseAab = aabArtifact,
                buildDurationMs = durationMs,
                logLines = synchronized(collectedLogs) { collectedLogs.toList() },
                outputFolderPath = artifactsDir.absolutePath,
                logFilePath = finalLogFile.absolutePath,
                releaseDexFallbackWarning = compileResult.releaseDexWarning,
                aabWarning = aabWarning,
                versionSubstitutions = depBundle.versionSubstitutions,
                dependencyWarnings = allDependencyWarnings
            )

            runCatching {
                File(artifactsDir, "BUILD_INFO.txt").writeText(ResultBundlePackager.buildBuildInfoText(result))
            }

            _snapshot.update { it.copy(statusState = BuildStatusState.Succeeded(result)) }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            val activeStage = _snapshot.value.stages
                .firstOrNull { it.status == StageStatus.ACTIVE }?.stage
                ?: BuildStage.KOTLIN_JAVA_COMPILATION
            log("[CANCELLED] Build cancelled by user.")
            failBuild(activeStage, "Build cancelled", "Build was cancelled by user.")
            throw ce
        } catch (t: Throwable) {
            val activeStage = _snapshot.value.stages
                .firstOrNull { it.status == StageStatus.ACTIVE }?.stage
                ?: BuildStage.ZIP_VALIDATION
            if (BuildLogDeduper.isOutOfMemory(t)) {
                val oomMsg = BuildLogDeduper.formatOomMessage()
                log("[OOM] $oomMsg")
                failBuild(activeStage, "Out of memory", oomMsg)
            } else {
                val errMsg = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
                failBuild(activeStage, "Unexpected build error", errMsg)
            }
        } finally {
            runCatching { workspaceDir.deleteRecursively() }
        }
    }

    private fun buildArtifactBaseName(info: DetectedProjectInfo, sourceZipName: String): String {
        val idSegment = info.applicationId?.takeIf { it.isNotBlank() }?.substringAfterLast('.')
            ?: info.namespace?.takeIf { it.isNotBlank() }?.substringAfterLast('.')
            ?: sourceZipName.removeSuffix(".zip").removeSuffix(".ZIP")
        return idSegment
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .trim('_')
            .ifBlank { "app" }
    }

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

    suspend fun runToolchainSmokeTest(): ToolchainSmokeTestRunner.SmokeTestReport =
        withContext(Dispatchers.IO) {
            val paths = toolchainManager.resolveRunnablePaths()
            val kotlinStdlibJars = buildList {
                val repoDir = paths.m2RepositoryDir
                if (repoDir != null && repoDir.isDirectory) {
                    val stdlibDir = File(repoDir, "org/jetbrains/kotlin/kotlin-stdlib")
                    if (stdlibDir.isDirectory) {
                        val newest = stdlibDir.walkTopDown()
                            .filter { it.isFile && it.extension == "jar" && !it.name.endsWith("-sources.jar") }
                            .sortedByDescending { it.path }
                            .firstOrNull()
                        if (newest != null) add(newest)
                    }
                }
            }
            val reportFile = File(context.cacheDir, "exports/toolchain_smoke_test_report.txt")
            val deviceInfo = ToolchainSmokeTestRunner.collectDeviceInfo(context)
            ToolchainSmokeTestRunner.run(
                workRoot = context.cacheDir,
                androidJar = paths.androidJar,
                extraKotlinClasspath = kotlinStdlibJars,
                deviceInfo = deviceInfo,
                reportOutputFile = reportFile
            )
        }
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "${bytes.coerceAtLeast(0L)} B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}
