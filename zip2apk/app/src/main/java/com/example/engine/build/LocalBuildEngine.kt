package com.example.engine.build

import android.content.Context
import android.net.Uri
import com.example.engine.aab.LocalAabBuilder
import com.example.engine.analyzer.AndroidProjectAnalyzer
import com.example.engine.compiler.InProcessAndroidCompiler
import com.example.engine.cloud.CloudProjectExporter
import com.example.engine.cloud.GitHubActionsCloudBuilder
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.gradle.NetworkConnectivityHelper
import com.example.engine.gradle.OfflineDependencyResolver
import com.example.engine.gradle.OnlineMavenFetcher
import com.example.engine.signing.LocalApkSigner
import com.example.engine.signing.LocalSigningKeyManager
import com.example.engine.toolchain.LocalToolchainManager
import com.example.engine.toolchain.ToolchainPackManifestParser
import com.example.engine.repair.RuleBasedCodeRepairer
import com.example.engine.universal.AutoFixAndFallbackEngine
import com.example.engine.universal.NativeTemplateGenerator
import com.example.engine.universal.PackageResigner
import com.example.engine.universal.UniversalInputDetector
import com.example.engine.zip.SecureZipProcessor
import com.example.model.ArtifactVariant
import com.example.model.BuildArtifact
import com.example.model.BuildHistoryEntry
import com.example.model.BuildMode
import com.example.model.BuildOptions
import com.example.model.BuildResult
import com.example.model.BuildSessionContext
import com.example.model.BuildStage
import com.example.model.BuildStatusState
import com.example.model.CloudBuildConfig
import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
import com.example.model.SelectedZipInfo
import com.example.model.StageProgress
import com.example.model.StageStatus
import com.example.model.ToolchainAssessment
import com.example.model.UniversalDetectedSummary
import com.example.model.UniversalInputKind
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

    val lastFailedZipCopy: File
        get() = File(context.filesDir, "repair/last_failed_input.zip")

    val lastRepairDir: File
        get() = File(context.filesDir, "repair/working_copy")

    val lastFixedZipFile: File
        get() = File(context.filesDir, "repair/fixed_project.zip")

    private val historyStore: BuildHistoryStore by lazy {
        BuildHistoryStore(File(context.filesDir, "history/build_history.json"))
    }

    private val templateGenerator: NativeTemplateGenerator by lazy {
        NativeTemplateGenerator()
    }

    private val packageResigner: PackageResigner by lazy {
        PackageResigner(
            apkSigner = apkSigner,
            aabBuilder = aabBuilder,
            artifactVerifier = artifactVerifier,
            compiler = inProcessCompiler
        )
    }

    fun getBuildHistory(): List<BuildHistoryEntry> = historyStore.loadAll()

    fun deleteBuildHistoryEntry(jobId: String, deleteFiles: Boolean = true): List<BuildHistoryEntry> =
        historyStore.remove(jobId, deleteOutputFolder = deleteFiles)

    fun clearBuildHistory() {
        historyStore.clearAll()
    }

    suspend fun inspectSelectedInput(selectedZip: SelectedZipInfo): UniversalDetectedSummary =
        withContext(Dispatchers.IO) {
            val uri = Uri.parse(selectedZip.uriString)
            val tempInspect = File(context.cacheDir, "inspect_${System.nanoTime()}_${selectedZip.displayName.replace(Regex("""[^A-Za-z0-9._-]"""), "_")}")
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: return@withContext UniversalInputDetector.quickPreviewFromName(selectedZip.displayName)
                // Copy up to 24 MB for accurate deep inspection of archives, manifests, titles, and icons.
                val maxInspectBytes = 24L * 1024L * 1024L
                if (selectedZip.sizeBytes in 1L..maxInspectBytes || selectedZip.sizeBytes == 0L) {
                    var total = 0L
                    input.use { stream ->
                        tempInspect.outputStream().use { out ->
                            val buf = ByteArray(16 * 1024)
                            while (total < maxInspectBytes) {
                                val r = stream.read(buf)
                                if (r <= 0) break
                                out.write(buf, 0, r)
                                total += r
                            }
                        }
                    }
                    if (total > 0L && (selectedZip.sizeBytes == 0L || total >= selectedZip.sizeBytes)) {
                        return@withContext UniversalInputDetector.detectFromFile(tempInspect, selectedZip.displayName).summary
                    }
                } else {
                    input.close()
                }
                UniversalInputDetector.quickPreviewFromName(selectedZip.displayName)
            } catch (_: Throwable) {
                UniversalInputDetector.quickPreviewFromName(selectedZip.displayName)
            } finally {
                runCatching { tempInspect.delete() }
            }
        }

    fun getLastFailedZipIfPresent(): File? = lastFailedZipCopy.takeIf { it.isFile }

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
        allowOnlineDownload: Boolean = false,
        forceRecoveryApk: Boolean = false,
        forceRecoveryHeadline: String? = null,
        forceRecoveryReason: String? = null,
        parentSessionId: String? = null,
        incomingDepth: Int = 0,
        cloudConfig: CloudBuildConfig = CloudBuildConfig(),
        gitHubToken: String? = null
    ) = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val jobId = BuildRecursionGuard.generateSessionId(startedAt)
        val jobsBaseDir = File(context.cacheDir, "build_jobs")
        SecureZipProcessor.cleanupStaleWorkspaces(jobsBaseDir)
        val workspaceDir = File(jobsBaseDir, jobId)
        val inputZipFile = File(workspaceDir, "input.zip")
        val extractDir = File(workspaceDir, "source")
        val aarExtractDir = File(workspaceDir, "aars")
        val compilerWorkDir = File(workspaceDir, "compiler")
        val baseBuildsDir = File(context.filesDir, "builds")
        val initialMode = if (forceRecoveryApk) BuildMode.DIAGNOSTIC_RECOVERY_APK else BuildMode.LOCAL_NATIVE_BUILD
        val initialOutputRootDir = BuildRecursionGuard.resolveIsolatedOutputDir(baseBuildsDir, jobId, initialMode)
        val initialLogsDir = File(initialOutputRootDir, "logs").apply { mkdirs() }
        val activeSessionRef = java.util.concurrent.atomic.AtomicReference<BuildSessionContext?>(null)
        val activeModeRef = java.util.concurrent.atomic.AtomicReference(initialMode)
        val outputRootDirRef = java.util.concurrent.atomic.AtomicReference(initialOutputRootDir)
        val logsDirRef = java.util.concurrent.atomic.AtomicReference(initialLogsDir)

        val collectedLogs = ThreadSafeLogBuffer()
        val autoFixNotes = mutableListOf<String>()
        fun log(line: String) {
            val formatted = line.trimEnd()
            if (formatted.isEmpty()) return
            collectedLogs.add(formatted)
            _snapshot.update { current ->
                val updated = (current.logs + formatted).takeLast(1500)
                current.copy(logs = updated)
            }
        }

        fun persistLogs(): File {
            val logFile = File(logsDirRef.get(), "build.log")
            runCatching {
                logFile.writeText(collectedLogs.joinToString())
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
            val fullText = collectedLogs.joinToString()
            val hindi = HindiErrorFormatter.explain(stage, headline, message)
            val repairEligible = stage == BuildStage.KOTLIN_JAVA_COMPILATION ||
                stage == BuildStage.RESOURCE_COMPILATION ||
                stage == BuildStage.DEX_GENERATION
            if (repairEligible && inputZipFile.isFile) {
                runCatching {
                    lastFailedZipCopy.parentFile?.mkdirs()
                    inputZipFile.copyTo(lastFailedZipCopy, overwrite = true)
                }
            }
            _snapshot.update {
                it.copy(
                    statusState = BuildStatusState.Failed(
                        stage = stage,
                        headline = headline,
                        errorMessage = message,
                        logFilePath = logFile.absolutePath,
                        reasonHindi = hindi.reasonHindi,
                        nextStepHindi = hindi.nextStepHindi,
                        fullLogText = fullText,
                        canAutoRepair = repairEligible && inputZipFile.isFile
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
            // ── Stage 1: Input Validation (ZIP or any universal file) ──────────────────────────
            setStage(BuildStage.ZIP_VALIDATION, StageStatus.ACTIVE, "Reading ${selectedZip.displayName}...")
            val uri = Uri.parse(selectedZip.uriString)
            val lowerDisplay = selectedZip.displayName.lowercase(Locale.US)
            val isDirectPackageFile = lowerDisplay.endsWith(".aab") ||
                lowerDisplay.endsWith(".apk") ||
                lowerDisplay.endsWith(".apks") ||
                lowerDisplay.endsWith(".xapk") ||
                lowerDisplay.endsWith(".apkm")
            val (inputBytes, inputSha) = zipProcessor.copyRawFromUri(
                contentResolver = context.contentResolver,
                uri = uri,
                destFile = inputZipFile,
                expectedTotalBytes = selectedZip.sizeBytes.takeIf { it > 0L },
                maxBytesOverride = if (isDirectPackageFile) 1536L * 1024L * 1024L else null,
                onBytesRead = { read, total ->
                    val frac = if (total != null && total > 0L) (read.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
                    setStage(BuildStage.ZIP_VALIDATION, StageStatus.ACTIVE, "Reading input (${read / 1024} KB)...", read, total, frac)
                }
            )
            val headerBytes = ByteArray(4)
            runCatching {
                FileInputStream(inputZipFile).use { it.read(headerBytes) }
            }
            val isZipContainer = UniversalInputDetector.isZipMagic(headerBytes)
            var zipEntryCount = 0
            if (isZipContainer) {
                zipEntryCount = zipProcessor.verifyArchiveIntegrity(inputZipFile)
                if (zipEntryCount == 0) {
                    failBuild(BuildStage.ZIP_VALIDATION, "Empty archive", "Selected archive contains no files.")
                    return@withContext
                }
                log("Archive validated: $zipEntryCount entries, $inputBytes bytes, SHA-256 ${inputSha.take(12)}...")
                setStage(BuildStage.ZIP_VALIDATION, StageStatus.DONE, "$zipEntryCount entries verified", inputBytes, inputBytes, 1f)
            } else {
                log("Input file validated: '${selectedZip.displayName}', $inputBytes bytes, SHA-256 ${inputSha.take(12)}...")
                setStage(BuildStage.ZIP_VALIDATION, StageStatus.DONE, "${formatBytes(inputBytes)} ready", inputBytes, inputBytes, 1f)
            }

            // ── Stage 2: Safe Extraction (ZIP archives only) ───────────────────────────────────
            val classificationPreview = UniversalInputDetector.detectFromFile(inputZipFile, selectedZip.displayName)
            var extractedRootDir: File? = null
            if (isZipContainer && !classificationPreview.summary.kind.isResignPipeline) {
                setStage(BuildStage.EXTRACTION, StageStatus.ACTIVE, "Extracting archive safely...")
                val extraction = zipProcessor.extractSafely(
                    archiveFile = inputZipFile,
                    destinationDir = extractDir,
                    totalEntriesHint = zipEntryCount,
                    onEntryExtracted = { done, bytes, _ ->
                        val frac = if (zipEntryCount > 0) (done.toFloat() / zipEntryCount.toFloat()).coerceIn(0f, 1f) else null
                        setStage(BuildStage.EXTRACTION, StageStatus.ACTIVE, "Extracted $done/$zipEntryCount entries", done.toLong(), zipEntryCount.toLong(), frac)
                        if (done % 500 == 0) {
                            log("Extracted $done entries (${bytes / 1024} KB)...")
                        }
                    }
                )
                extractedRootDir = extraction.extractedRoot
                log("Extraction complete: ${extraction.fileCount} files, ${extraction.directoryCount} dirs (${extraction.totalBytesWritten / 1024} KB).")
                setStage(BuildStage.EXTRACTION, StageStatus.DONE, "${extraction.fileCount} files extracted", extraction.fileCount.toLong(), extraction.fileCount.toLong(), 1f)
            } else {
                setStage(BuildStage.EXTRACTION, StageStatus.SKIPPED, if (classificationPreview.summary.kind.isResignPipeline) "Direct package mode" else "Single file mode")
            }

            if (forceRecoveryApk) {
                val recHeadline = forceRecoveryHeadline ?: "Offline Diagnostic & Source Recovery APK"
                val recReason = forceRecoveryReason
                    ?: "User requested a signed Diagnostic & Source Recovery APK preserving the selected input files offline."
                log("[recovery] Manual Recovery APK requested: $recHeadline")
                autoFixNotes.add("Built signed Diagnostic & Source Recovery APK on demand (offline fallback).")
                setStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.ACTIVE, "Preparing local compiler toolchain...")
                val recAssessment = toolchainManager.inspectEnvironment(initializeKeystore = true)
                _snapshot.update { it.copy(toolchainAssessment = recAssessment) }
                setStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.DONE, "Toolchain ready")
                val recResult = buildRecoveryFallbackApk(
                    jobId = jobId,
                    startedAt = startedAt,
                    selectedZip = selectedZip,
                    options = options,
                    extractedRootDir = extractedRootDir,
                    inputZipFile = inputZipFile,
                    workspaceDir = workspaceDir,
                    outputRootDir = outputRootDirRef.get(),
                    logsDir = logsDirRef.get(),
                    failedStage = BuildStage.PROJECT_ANALYSIS,
                    headline = recHeadline,
                    errorMessage = recReason,
                    autoFixNotes = autoFixNotes,
                    collectedLogs = ArrayList(collectedLogs.toList()),
                    log = ::log,
                    setStage = ::setStage,
                    persistLogs = ::persistLogs
                )
                if (recResult != null) {
                    _snapshot.update { it.copy(detectedProject = recResult.projectInfo, statusState = BuildStatusState.Succeeded(recResult)) }
                } else {
                    failBuild(
                        BuildStage.APK_PACKAGING,
                        "Recovery APK generation failed",
                        "Unable to synthesize a Recovery APK because local compiler toolchain binaries (android.jar / aapt2) are unavailable."
                    )
                }
                return@withContext
            }

            // ── Stage 3: Universal Project Analysis / Re-Sign / Native Template Synthesis ─────
            setStage(BuildStage.PROJECT_ANALYSIS, StageStatus.ACTIVE, "Inspecting input type & metadata...")
            val classification = classificationPreview
            log("Universal detector: ${classification.summary.kind.displayTitle} — ${classification.summary.entryDetail}")

            // Fast dedicated re-sign pipeline for .apk, .aab, and .apks/.xapk/.apkm split bundles.
            if (classification.summary.kind.isResignPipeline) {
                setStage(BuildStage.PROJECT_ANALYSIS, StageStatus.DONE, classification.summary.kind.badgeLabel)
                setStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.SKIPPED, "Not required for re-signing")
                setStage(BuildStage.DEPENDENCY_RESOLUTION, StageStatus.SKIPPED, "Not required for re-signing")
                setStage(BuildStage.RESOURCE_COMPILATION, StageStatus.SKIPPED, "Preserving compiled resources")
                setStage(BuildStage.KOTLIN_JAVA_COMPILATION, StageStatus.SKIPPED, "Preserving compiled bytecode")
                setStage(BuildStage.DEX_GENERATION, StageStatus.SKIPPED, "Preserving DEX bytecode")
                setStage(BuildStage.APK_PACKAGING, StageStatus.ACTIVE, "Stripping old signatures & aligning...")

                val customIdentity = if (options.reuseSavedSigningKey) {
                    signingKeyManager.loadCustomKeystore(customKeystoreFile)
                } else null
                val signingIdentity = customIdentity ?: signingKeyManager.ensureLocalUploadJks(
                    keystoreFile = toolchainManager.keystoreFile,
                    forceRegenerate = !options.reuseSavedSigningKey
                )
                val baseName = selectedZip.displayName.substringBeforeLast('.')
                    .replace(Regex("""[^A-Za-z0-9._-]"""), "_").trim('_').ifBlank { "app" }
                val projectType = when (classification.summary.kind) {
                    UniversalInputKind.EXISTING_AAB -> ProjectType.RESIGNED_AAB_BUNDLE
                    UniversalInputKind.SPLIT_APK_BUNDLE -> ProjectType.RESIGNED_SPLIT_BUNDLE
                    else -> ProjectType.RESIGNED_APK_PACKAGE
                }
                val pseudoInfo = DetectedProjectInfo(
                    projectType = projectType,
                    projectRootPath = workspaceDir.absolutePath,
                    appModuleName = null,
                    applicationId = classification.summary.suggestedPackageName,
                    namespace = classification.summary.suggestedPackageName,
                    minSdk = options.universalAppConfig.minSdk,
                    targetSdk = options.universalAppConfig.targetSdk,
                    compileSdk = 36,
                    versionName = "1.0.0",
                    versionCode = 1,
                    kotlinFileCount = 0,
                    javaFileCount = 0,
                    xmlResourceCount = 0,
                    localLibCount = 0,
                    gradleWrapperVersion = null,
                    agpVersion = null,
                    kotlinPluginVersion = null,
                    usesCompose = false,
                    modules = emptyList(),
                    declaredDependencies = emptyList(),
                    manifestPermissions = emptyList(),
                    warnings = emptyList()
                )
                _snapshot.update { it.copy(detectedProject = pseudoInfo) }
                val artifactsDir = File(outputRootDirRef.get(), "Resigned_${baseName}").apply { mkdirs() }
                setStage(BuildStage.APK_PACKAGING, StageStatus.DONE, "Prepared package")
                setStage(BuildStage.APK_SIGNING, StageStatus.ACTIVE, "Signing with ${if (signingIdentity.isCustomKeystore) "custom keystore" else "upload key"}...")

                var debugArt: BuildArtifact? = null
                var releaseArt: BuildArtifact? = null
                var aabArt: BuildArtifact? = null
                var resignPlayConsoleNotes: List<String> = emptyList()
                val resignWork = File(workspaceDir, "resign")

                when (classification.summary.kind) {
                    UniversalInputKind.EXISTING_APK -> {
                        val outApk = File(artifactsDir, "$baseName-resigned-signed.apk")
                        val res = packageResigner.resignApk(inputZipFile, outApk, signingIdentity, resignWork, options.universalAppConfig.minSdk, ::log)
                        if (!res.success) { failBuild(BuildStage.APK_SIGNING, "APK re-signing failed", res.detailMessage); return@withContext }
                        releaseArt = BuildArtifact(outApk.name, outApk.absolutePath, outApk.length(), sha256Of(outApk), ArtifactVariant.RELEASE_APK, true, true, res.schemeSummary, res.signerSha256)
                    }
                    UniversalInputKind.EXISTING_AAB -> {
                        val outAab = File(artifactsDir, "$baseName-resigned-signed.aab")
                        val res = packageResigner.resignAab(inputZipFile, outAab, signingIdentity, resignWork, ::log)
                        if (!res.success) { failBuild(BuildStage.APK_SIGNING, "AAB re-signing failed", res.detailMessage); return@withContext }
                        aabArt = BuildArtifact(outAab.name, outAab.absolutePath, outAab.length(), sha256Of(outAab), ArtifactVariant.RELEASE_AAB, true, true, res.schemeSummary, res.signerSha256)
                        resignPlayConsoleNotes = res.playConsoleWarnings
                    }
                    else -> {
                        val outBundle = File(artifactsDir, "$baseName-resigned-bundle.zip")
                        val res = packageResigner.resignSplitBundle(inputZipFile, artifactsDir, outBundle, signingIdentity, resignWork, options.universalAppConfig.minSdk, ::log)
                        if (!res.success || res.primaryOutput == null) { failBuild(BuildStage.APK_SIGNING, "Split bundle re-signing failed", res.detailMessage); return@withContext }
                        val baseFile = res.primaryOutput
                        releaseArt = BuildArtifact(baseFile.name, baseFile.absolutePath, baseFile.length(), sha256Of(baseFile), ArtifactVariant.RELEASE_APK, true, true, res.schemeSummary, res.signerSha256)
                        log("Saved full signed split bundle: ${outBundle.name} (${res.splitCount} APKs)")
                    }
                }
                setStage(BuildStage.APK_SIGNING, StageStatus.DONE, "Re-signed successfully")
                setStage(BuildStage.SIGNATURE_VERIFICATION, StageStatus.DONE, "Cryptographically verified")

                val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val finalLog = persistLogs()
                val resignResult = BuildResult(
                    jobId = jobId,
                    sourceZipName = selectedZip.displayName,
                    projectInfo = pseudoInfo,
                    debugApk = debugArt,
                    releaseApk = releaseArt,
                    releaseAab = aabArt,
                    buildDurationMs = durationMs,
                    logLines = collectedLogs.toList(),
                    outputFolderPath = artifactsDir.absolutePath,
                    logFilePath = finalLog.absolutePath,
                    playConsoleNotes = resignPlayConsoleNotes
                )
                runCatching { File(artifactsDir, "BUILD_INFO.txt").writeText(ResultBundlePackager.buildBuildInfoText(resignResult)) }
                resignResult.primaryArtifact?.let { art ->
                    historyStore.record(
                        BuildHistoryEntry(
                            jobId = jobId,
                            appName = baseName,
                            packageId = pseudoInfo.applicationId ?: "re-signed",
                            inputKindLabel = classification.summary.kind.badgeLabel,
                            sourceFileName = selectedZip.displayName,
                            primaryArtifactPath = art.filePath,
                            primaryArtifactName = art.fileName,
                            variantLabel = art.variant.label,
                            sizeBytes = art.sizeBytes,
                            sha256 = art.sha256,
                            timestampMs = System.currentTimeMillis(),
                            outputFolderPath = artifactsDir.absolutePath
                        )
                    )
                }
                _snapshot.update { it.copy(statusState = BuildStatusState.Succeeded(resignResult)) }
                return@withContext
            }

            val projectInfo: DetectedProjectInfo = if (
                classification.summary.kind == UniversalInputKind.ANDROID_GRADLE_ZIP ||
                classification.summary.kind == UniversalInputKind.ANDROID_ECLIPSE_ZIP
            ) {
                val projectRoot = extractedRootDir ?: extractDir
                val migration = com.example.engine.universal.ProjectAutoMigrator.migrateProject(
                    projectRoot = projectRoot,
                    appNameHint = selectedZip.displayName.substringBeforeLast('.')
                )
                migration.messages.forEach { msg ->
                    log("[auto-migrate] $msg")
                    autoFixNotes.add(msg)
                }
                var analyzed = projectAnalyzer.analyze(projectRoot)
                if (migration.parcelizedClasses > 0 && migration.allParcelizeResolved && analyzed.usesParcelize) {
                    val updatedReqs = analyzed.buildRequirements?.let { req ->
                        val remainingReasons = req.desktopOnlyReasons.filterNot {
                            it.contains("kotlin-parcelize", ignoreCase = true)
                        }
                        val updatedTier = if (remainingReasons.isEmpty()) {
                            com.example.model.BuildCapabilityTier.LOCAL_COMPATIBLE
                        } else {
                            req.capabilityTier
                        }
                        val updatedMode = if (updatedTier == com.example.model.BuildCapabilityTier.LOCAL_COMPATIBLE) {
                            com.example.model.BuildMode.LOCAL_NATIVE_BUILD
                        } else {
                            req.recommendedMode
                        }
                        req.copy(
                            capabilityTier = updatedTier,
                            recommendedMode = updatedMode,
                            desktopOnlyReasons = remainingReasons,
                            summary = if (updatedTier == com.example.model.BuildCapabilityTier.LOCAL_COMPATIBLE) {
                                "Compatible with on-device native compilation (${updatedMode.label})."
                            } else {
                                "Valid Android project requiring desktop Gradle tooling (${remainingReasons.size} requirement(s)). Route to ${updatedMode.label} via GitHub Actions."
                            }
                        )
                    }
                    analyzed = analyzed.copy(
                        usesParcelize = false,
                        buildRequirements = updatedReqs
                    )
                }
                _snapshot.update { it.copy(detectedProject = analyzed) }
                log(
                    "Detected ${analyzed.projectType.title}: appId=${analyzed.applicationId ?: analyzed.namespace ?: "unknown"}, " +
                        "kt=${analyzed.kotlinFileCount}, java=${analyzed.javaFileCount}, xml=${analyzed.xmlResourceCount}, " +
                        "compose=${analyzed.usesCompose}, viewBinding=${analyzed.usesViewBinding}"
                )
                analyzed.warnings.forEach { w -> log("[analyze-WARN] $w") }

                val guardOutcome = acquireBuildSessionForProject(
                    jobId = jobId,
                    projectRoot = projectRoot,
                    analyzed = analyzed,
                    inputSha = inputSha,
                    parentSessionId = parentSessionId,
                    incomingDepth = incomingDepth,
                    baseBuildsDir = baseBuildsDir,
                    log = ::log
                )
                if (guardOutcome.rejectedMessage != null) {
                    failBuild(BuildStage.PROJECT_ANALYSIS, "Recursion / duplicate build guard", guardOutcome.rejectedMessage)
                    return@withContext
                }
                val acquired = guardOutcome.session!!
                val targetMode = guardOutcome.mode
                activeSessionRef.set(acquired)
                activeModeRef.set(targetMode)
                val isolated = File(acquired.outputIsolationDir)
                outputRootDirRef.set(isolated)
                logsDirRef.set(File(isolated, "logs").apply { mkdirs() })

                if (targetMode == BuildMode.CLOUD_GRADLE_BUILD) {
                    prepareCloudBuildState(
                        selectedZip = selectedZip,
                        options = options,
                        projectRoot = projectRoot,
                        analyzed = analyzed,
                        session = acquired,
                        outputDir = isolated,
                        cloudConfig = cloudConfig,
                        gitHubToken = gitHubToken,
                        log = ::log,
                        setStage = ::setStage,
                        persistLogs = ::persistLogs
                    )
                    return@withContext
                }
                analyzed
            } else {
                // Universal Native Synthesis: Web/HTML/PWA/Dist, single .kt/.java, source-only ZIP, PDF, text, image, audio, video, generic ZIP/file.
                val customIconBytes = options.universalAppConfig.customIconUriString?.let { iconUriStr ->
                    runCatching {
                        context.contentResolver.openInputStream(Uri.parse(iconUriStr))?.use { it.readBytes() }
                    }.getOrNull()
                }
                val synthDir = File(workspaceDir, "synthesized_project")
                val generated = templateGenerator.generateFromInput(
                    inputFile = inputZipFile,
                    originalDisplayName = selectedZip.displayName,
                    extractedZipRoot = extractedRootDir,
                    classification = classification,
                    userConfig = options.universalAppConfig,
                    outputProjectDir = synthDir,
                    customIconBytes = customIconBytes
                )
                log("Synthesized native Android project: app='${generated.effectiveAppName}', pkg='${generated.effectivePackageName}', type='${generated.projectInfo.projectType.title}'")
                generated.autoFixNotes.forEach { note ->
                    log("[auto-fix] $note")
                    autoFixNotes.add(note)
                }
                _snapshot.update { it.copy(detectedProject = generated.projectInfo) }
                generated.projectInfo
            }
            if (!projectInfo.projectType.isSupportedNativeAndroid) {
                if (options.autoFallbackApkOnError) {
                    val unsupportedMsg = "Archive structure (${projectInfo.projectType.title}) cannot be compiled directly as a native Android Gradle app. Source files were preserved inside a signed Diagnostic & Source Recovery APK."
                    log("[recovery] Unsupported project structure — building Recovery APK: ${projectInfo.projectType.title}")
                    autoFixNotes.add("Unsupported structure (${projectInfo.projectType.title}) -> built signed Diagnostic & Source Recovery APK.")
                    setStage(BuildStage.PROJECT_ANALYSIS, StageStatus.DONE, "Fallback -> Recovery APK")
                    setStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.ACTIVE, "Preparing local compiler toolchain...")
                    val recAssessment = toolchainManager.inspectEnvironment(initializeKeystore = true)
                    _snapshot.update { it.copy(toolchainAssessment = recAssessment) }
                    setStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.DONE, "Toolchain ready")
                    val recResult = buildRecoveryFallbackApk(
                        jobId = jobId,
                        startedAt = startedAt,
                        selectedZip = selectedZip,
                        options = options,
                        extractedRootDir = extractedRootDir,
                        inputZipFile = inputZipFile,
                        workspaceDir = workspaceDir,
                        outputRootDir = outputRootDirRef.get(),
                        logsDir = logsDirRef.get(),
                        failedStage = BuildStage.PROJECT_ANALYSIS,
                        headline = projectInfo.projectType.title,
                        errorMessage = unsupportedMsg,
                        autoFixNotes = autoFixNotes,
                        collectedLogs = ArrayList(collectedLogs.toList()),
                        log = ::log,
                        setStage = ::setStage,
                        persistLogs = ::persistLogs
                    )
                    if (recResult != null) {
                        _snapshot.update { it.copy(detectedProject = recResult.projectInfo, statusState = BuildStatusState.Succeeded(recResult)) }
                        return@withContext
                    }
                }
                failBuild(
                    BuildStage.PROJECT_ANALYSIS,
                    projectInfo.projectType.title,
                    "Unable to build this archive structure into a native APK."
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
                if (options.autoFallbackApkOnError) {
                    val recResult = buildRecoveryFallbackApk(
                        jobId = jobId,
                        startedAt = startedAt,
                        selectedZip = selectedZip,
                        options = options,
                        extractedRootDir = extractedRootDir,
                        inputZipFile = inputZipFile,
                        workspaceDir = workspaceDir,
                        outputRootDir = outputRootDirRef.get(),
                        logsDir = logsDirRef.get(),
                        failedStage = BuildStage.DEPENDENCY_RESOLUTION,
                        headline = "Preflight check blocked build",
                        errorMessage = blockMsg,
                        autoFixNotes = autoFixNotes,
                        collectedLogs = ArrayList(collectedLogs.toList()),
                        log = ::log,
                        setStage = ::setStage,
                        persistLogs = ::persistLogs
                    )
                    if (recResult != null) {
                        _snapshot.update { it.copy(detectedProject = recResult.projectInfo, statusState = BuildStatusState.Succeeded(recResult)) }
                        return@withContext
                    }
                }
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
            var compileResult = inProcessCompiler.compileProject(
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
                persistentLogsDir = logsDirRef.get()
            )

            // Automatic single-pass safe rule-based repair & retry on native compile failure.
            if (!compileResult.success) {
                val appliedRetryFixes = applySafeAutoFixesToProject(
                    projectRootFile = File(projectInfo.projectRootPath),
                    errorLog = compileResult.errorMessage ?: "",
                    pkgHint = projectInfo.namespace ?: projectInfo.applicationId ?: "com.example.app"
                )
                if (appliedRetryFixes.isNotEmpty()) {
                    autoFixNotes.addAll(appliedRetryFixes)
                    appliedRetryFixes.forEach { log("[auto-fix-retry] $it") }
                    log("[auto-fix-retry] Retrying compilation automatically after ${appliedRetryFixes.size} safe fix(es)...")
                    val retryWorkDir = File(compilerWorkDir, "retry").apply { mkdirs() }
                    compileResult = inProcessCompiler.compileProject(
                        projectInfo = projectInfo,
                        dependencyBundle = depBundle,
                        androidJar = androidJar,
                        aapt2Executable = aapt2Exec,
                        zipalignExecutable = paths.zipalignExecutable,
                        workDir = retryWorkDir,
                        options = options,
                        onStageStart = { stage, detail ->
                            setStage(stage, StageStatus.ACTIVE, "Retry: $detail")
                        },
                        onStageDone = { stage, detail ->
                            setStage(stage, StageStatus.DONE, detail)
                        },
                        onLogLine = { line -> log("[retry] $line") },
                        m2RepositoryDir = paths.m2RepositoryDir,
                        persistentLogsDir = logsDirRef.get()
                    )
                }
            }

            if (!compileResult.success) {
                val failedStage = compileResult.failedStage ?: BuildStage.KOTLIN_JAVA_COMPILATION
                val errMsg = compileResult.errorMessage ?: "Compilation failed without details."
                if (options.autoFallbackApkOnError) {
                    val recResult = buildRecoveryFallbackApk(
                        jobId = jobId,
                        startedAt = startedAt,
                        selectedZip = selectedZip,
                        options = options,
                        extractedRootDir = extractedRootDir,
                        inputZipFile = inputZipFile,
                        workspaceDir = workspaceDir,
                        outputRootDir = outputRootDirRef.get(),
                        logsDir = logsDirRef.get(),
                        failedStage = failedStage,
                        headline = "${failedStage.label} failed",
                        errorMessage = errMsg,
                        autoFixNotes = autoFixNotes,
                        collectedLogs = ArrayList(collectedLogs.toList()),
                        log = ::log,
                        setStage = ::setStage,
                        persistLogs = ::persistLogs
                    )
                    if (recResult != null) {
                        _snapshot.update { it.copy(detectedProject = recResult.projectInfo, statusState = BuildStatusState.Succeeded(recResult)) }
                        return@withContext
                    }
                }
                failBuild(
                    failedStage,
                    "${failedStage.label} failed",
                    errMsg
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
            val artifactsDir = File(outputRootDirRef.get(), outputsFolderName).apply { mkdirs() }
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
            val aabPlayConsoleNotes = mutableListOf<String>()
            debugArtifact?.let { art ->
                val check = artifactVerifier.verifyApk(File(art.filePath))
                if (!check.isValid) {
                    failBuild(BuildStage.SIGNATURE_VERIFICATION, "Invalid Debug APK", check.reason)
                    return@withContext
                }
                val shaHint = check.sha256?.take(12)?.let { " · sha256:$it…" }.orEmpty()
                log("[verify] Debug APK OK: ${check.reason}$shaHint")
                check.warnings.forEach { warn ->
                    aabPlayConsoleNotes.add("[Debug APK] $warn")
                    log("[verify-WARN] Debug APK: $warn")
                }
            }
            releaseArtifact?.let { art ->
                val check = artifactVerifier.verifyApk(File(art.filePath))
                if (!check.isValid) {
                    failBuild(BuildStage.SIGNATURE_VERIFICATION, "Invalid Release APK", check.reason)
                    return@withContext
                }
                val shaHint = check.sha256?.take(12)?.let { " · sha256:$it…" }.orEmpty()
                log("[verify] Release APK OK: ${check.reason}$shaHint")
                check.warnings.forEach { warn ->
                    aabPlayConsoleNotes.add("[Release APK] $warn")
                    log("[verify-WARN] Release APK: $warn")
                }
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
                    check.warnings.forEach { warn ->
                        aabPlayConsoleNotes.add(warn)
                        log("[play-console-WARN] $warn")
                    }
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
                logLines = collectedLogs.toList(),
                outputFolderPath = artifactsDir.absolutePath,
                logFilePath = finalLogFile.absolutePath,
                releaseDexFallbackWarning = compileResult.releaseDexWarning,
                aabWarning = aabWarning,
                versionSubstitutions = depBundle.versionSubstitutions,
                dependencyWarnings = allDependencyWarnings,
                autoFixNotes = autoFixNotes.toList(),
                playConsoleNotes = aabPlayConsoleNotes,
                buildMode = BuildMode.LOCAL_NATIVE_BUILD,
                sessionId = activeSessionRef.get()?.sessionId ?: jobId,
                parentSessionId = activeSessionRef.get()?.parentSessionId ?: parentSessionId,
                buildDepth = activeSessionRef.get()?.depth ?: incomingDepth
            )

            runCatching {
                File(artifactsDir, "BUILD_INFO.txt").writeText(ResultBundlePackager.buildBuildInfoText(result))
            }

            result.primaryArtifact?.let { art ->
                val historyAppName = options.universalAppConfig.appName.trim()
                    .ifBlank { classification.summary.suggestedAppName }
                runCatching {
                    historyStore.record(
                        BuildHistoryEntry(
                            jobId = jobId,
                            appName = historyAppName,
                            packageId = projectInfo.applicationId ?: projectInfo.namespace ?: "app",
                            inputKindLabel = classification.summary.kind.badgeLabel,
                            sourceFileName = selectedZip.displayName,
                            primaryArtifactPath = art.filePath,
                            primaryArtifactName = art.fileName,
                            variantLabel = art.variant.label,
                            sizeBytes = art.sizeBytes,
                            sha256 = art.sha256,
                            timestampMs = System.currentTimeMillis(),
                            outputFolderPath = artifactsDir.absolutePath
                        )
                    )
                }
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
            BuildRecursionGuard.release(activeSessionRef.get(), activeModeRef.get())
            runCatching { workspaceDir.deleteRecursively() }
        }
    }

    private class ThreadSafeLogBuffer {
        private val items = java.util.concurrent.CopyOnWriteArrayList<String>()
        fun add(line: String) {
            items.add(line)
            while (items.size > 1500) {
                runCatching { items.removeAt(0) }
            }
        }
        fun toList(): List<String> = items.toList()
        fun joinToString(): String = items.joinToString("\n")
    }

    private data class SessionAcquireOutcome(
        val session: BuildSessionContext?,
        val mode: BuildMode,
        val rejectedMessage: String? = null
    )

    private fun acquireBuildSessionForProject(
        jobId: String,
        projectRoot: File,
        analyzed: DetectedProjectInfo,
        inputSha: String,
        parentSessionId: String?,
        incomingDepth: Int,
        baseBuildsDir: File,
        log: (String) -> Unit
    ): SessionAcquireOutcome {
        val incomingMeta = BuildRecursionGuard.readIncomingSessionMetadata(projectRoot)
        val effectiveParentSession = parentSessionId ?: incomingMeta?.sessionId
        val effectiveDepth = maxOf(incomingDepth, incomingMeta?.let { it.depth + 1 } ?: 0)
        val fingerprint = BuildRecursionGuard.computeProjectFingerprint(
            applicationId = analyzed.applicationId,
            namespace = analyzed.namespace,
            sourceSha256 = inputSha
        )
        val needsCloud = BuildPreflight.requiresCloudBuild(analyzed)
        val targetMode = if (needsCloud) BuildMode.CLOUD_GRADLE_BUILD else BuildMode.LOCAL_NATIVE_BUILD
        return when (
            val guardDecision = BuildRecursionGuard.acquire(
                requestedSessionId = jobId,
                parentSessionId = effectiveParentSession,
                incomingDepth = effectiveDepth,
                projectFingerprint = fingerprint,
                mode = targetMode,
                baseBuildsDir = baseBuildsDir,
                isSelfSourceBuild = analyzed.isBuilderOwnSource
            )
        ) {
            is BuildRecursionGuard.GuardDecision.Rejected -> {
                val guardMsg = "[${guardDecision.code}] ${guardDecision.reason}"
                log("[BLOCKED] $guardMsg")
                SessionAcquireOutcome(null, targetMode, guardMsg)
            }
            is BuildRecursionGuard.GuardDecision.Allowed -> {
                log(
                    "Build session acquired: id=${guardDecision.session.sessionId}, " +
                        "parent=${guardDecision.session.parentSessionId ?: "none"}, " +
                        "depth=${guardDecision.session.depth}/${guardDecision.session.maxDepth}, " +
                        "mode=${targetMode.label}, selfSource=${analyzed.isBuilderOwnSource}"
                )
                SessionAcquireOutcome(guardDecision.session, targetMode, null)
            }
        }
    }

    private fun prepareCloudBuildState(
        selectedZip: SelectedZipInfo,
        options: BuildOptions,
        projectRoot: File,
        analyzed: DetectedProjectInfo,
        session: BuildSessionContext,
        outputDir: File,
        cloudConfig: CloudBuildConfig,
        gitHubToken: String?,
        log: (String) -> Unit,
        setStage: (BuildStage, StageStatus, String, Long, Long?, Float?) -> Unit,
        persistLogs: () -> File
    ) {
        val req = analyzed.buildRequirements ?: BuildPreflight.assessBuildCapabilities(analyzed)
        BuildPreflight.checkBuilderOwnSource(analyzed).forEach { issue ->
            log("[${issue.code}] ${issue.message}")
        }
        log("[build-requirements] ${req.summary}")
        req.desktopOnlyReasons.forEach { reason ->
            log("[cloud-required] $reason")
        }
        if (req.artPatchTasks.isNotEmpty()) {
            log("[cloud-required] ART patch tasks detected: ${req.artPatchTasks.joinToString(", ")}")
        }
        if (req.customGradleTasks.isNotEmpty()) {
            log("[cloud-required] Custom Gradle tasks detected: ${req.customGradleTasks.take(12).joinToString(", ")}")
        }
        if (options.autoFallbackApkOnError) {
            log("[policy] Diagnostic Recovery APK is NOT auto-generated for valid desktop/self-source projects; preparing real Cloud Gradle Build instead.")
        }

        val exportDir = File(outputDir, "source_export").apply { mkdirs() }
        val safeName = buildArtifactBaseName(analyzed, selectedZip.displayName)
        val exportZip = File(exportDir, "$safeName-complete-source.zip")
        val exportResult = CloudProjectExporter.exportCompleteProject(
            projectRoot = projectRoot,
            destZip = exportZip,
            session = session,
            requirements = req
        )
        log(
            "[cloud-export] Exported complete original source (${exportResult.fileCount} files, " +
                "${formatBytes(exportResult.sizeBytes)}, SHA-256 ${exportResult.sha256.take(16)}...) " +
                "to ${exportResult.zipFile.absolutePath}"
        )
        log(
            "[cloud-export] Workflow: ${exportResult.workflowFilePath} " +
                "(preservedExisting=${exportResult.preservedExistingWorkflow}, " +
                "generatedFallback=${exportResult.generatedFallbackWorkflow})"
        )
        setStage(BuildStage.PROJECT_ANALYSIS, StageStatus.DONE, "Cloud Gradle build required", 0L, null, null)
        setStage(BuildStage.TOOLCHAIN_PREPARATION, StageStatus.SKIPPED, "Requires desktop/CI Gradle", 0L, null, null)
        setStage(BuildStage.DEPENDENCY_RESOLUTION, StageStatus.SKIPPED, "Handled by cloud Gradle", 0L, null, null)
        setStage(BuildStage.RESOURCE_COMPILATION, StageStatus.SKIPPED, "Handled by cloud Gradle", 0L, null, null)
        setStage(BuildStage.KOTLIN_JAVA_COMPILATION, StageStatus.SKIPPED, "Handled by cloud Gradle", 0L, null, null)
        setStage(BuildStage.DEX_GENERATION, StageStatus.SKIPPED, "Handled by cloud Gradle", 0L, null, null)
        setStage(BuildStage.APK_PACKAGING, StageStatus.SKIPPED, "Handled by cloud Gradle", 0L, null, null)
        setStage(BuildStage.APK_SIGNING, StageStatus.SKIPPED, "Handled by cloud Gradle", 0L, null, null)
        setStage(BuildStage.SIGNATURE_VERIFICATION, StageStatus.SKIPPED, "Pending cloud APK artifact", 0L, null, null)
        persistLogs()

        val headline = if (analyzed.isBuilderOwnSource) {
            "ZIP2APK Builder source ready for real Cloud Gradle Build"
        } else {
            "Project requires real Cloud Gradle Build"
        }
        val explanation = buildString {
            append("This valid Android project was NOT blocked. ")
            append("It requires desktop/CI Gradle execution rather than the on-device compiler. ")
            append("A complete unmodified source archive has been exported (preserving all Gradle configs, wrapper, custom tasks, and applicationId) for genuine GitHub Actions compilation. ")
            append("No Diagnostic Recovery APK was substituted.")
        }
        _snapshot.update {
            it.copy(
                detectedProject = analyzed,
                statusState = BuildStatusState.CloudBuildPrepared(
                    stage = BuildStage.PROJECT_ANALYSIS,
                    headline = headline,
                    explanation = explanation,
                    detectedProject = analyzed,
                    requirements = req,
                    exportedSourceZipPath = exportResult.zipFile.absolutePath,
                    exportedSourceZipSize = exportResult.sizeBytes,
                    exportedSourceSha256 = exportResult.sha256,
                    workflowFilePath = exportResult.workflowFilePath,
                    sessionContext = session,
                    hasGitHubToken = !gitHubToken.isNullOrBlank(),
                    cloudConfig = cloudConfig
                )
            )
        }
    }

    /**
     * Executes a genuine GitHub Actions cloud Gradle build for a prepared project
     * (including ZIP2APK Builder's own complete source). Downloads the real CI logs,
     * retrieves the real APK artifact, verifies its signature and SHA-256, and reads
     * actual package/version metadata. Never fabricates success or falls back to a
     * Diagnostic Recovery APK.
     */
    suspend fun runCloudGradleBuild(
        prepared: BuildStatusState.CloudBuildPrepared,
        config: CloudBuildConfig,
        gitHubToken: String,
        pollIntervalMs: Long = 8_000L,
        maxPollAttempts: Int = 90
    ) = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val cloudSessionId = BuildRecursionGuard.generateSessionId(startedAt)
        val baseBuildsDir = File(context.filesDir, "builds")
        val guardDecision = BuildRecursionGuard.acquire(
            requestedSessionId = cloudSessionId,
            parentSessionId = prepared.sessionContext.sessionId,
            incomingDepth = prepared.sessionContext.depth,
            maxDepth = prepared.sessionContext.maxDepth,
            projectFingerprint = prepared.sessionContext.projectFingerprint,
            mode = BuildMode.CLOUD_GRADLE_BUILD,
            baseBuildsDir = baseBuildsDir,
            isSelfSourceBuild = prepared.sessionContext.isSelfSourceBuild
        )
        if (guardDecision is BuildRecursionGuard.GuardDecision.Rejected) {
            _snapshot.update {
                it.copy(
                    statusState = prepared.copy(
                        isCloudRunning = false,
                        cloudConfig = config,
                        hasGitHubToken = gitHubToken.isNotBlank(),
                        cloudError = "[${guardDecision.code}] ${guardDecision.reason}"
                    )
                )
            }
            return@withContext
        }
        val activeSession = (guardDecision as BuildRecursionGuard.GuardDecision.Allowed).session
        val outputRootDir = File(activeSession.outputIsolationDir).apply { mkdirs() }
        val logsDir = File(outputRootDir, "logs").apply { mkdirs() }
        val artifactsDir = File(outputRootDir, "artifacts").apply { mkdirs() }
        val collectedLogs = ArrayList<String>(_snapshot.value.logs)

        fun log(line: String) {
            val formatted = line.trimEnd()
            if (formatted.isEmpty()) return
            synchronized(collectedLogs) {
                collectedLogs.add(formatted)
                if (collectedLogs.size > 1500) collectedLogs.removeAt(0)
            }
            _snapshot.update { current ->
                current.copy(logs = (current.logs + formatted).takeLast(1500))
            }
        }

        _snapshot.update {
            it.copy(
                statusState = prepared.copy(
                    hasGitHubToken = gitHubToken.isNotBlank(),
                    cloudConfig = config,
                    isCloudRunning = true,
                    cloudError = null
                )
            )
        }
        log("[cloud-build] Launching real GitHub Actions build: session=${activeSession.sessionId}, parent=${activeSession.parentSessionId ?: "none"}, depth=${activeSession.depth}/${activeSession.maxDepth}")

        try {
            val builder = GitHubActionsCloudBuilder(
                artifactVerifier = artifactVerifier,
                apkSigner = apkSigner
            )
            val outcome = builder.runRealCloudBuild(
                context = context,
                token = gitHubToken,
                config = config,
                session = activeSession,
                outputDir = artifactsDir,
                pollIntervalMs = pollIntervalMs,
                maxPollAttempts = maxPollAttempts,
                onStatus = { snap, message ->
                    _snapshot.update { current ->
                        val curState = current.statusState as? BuildStatusState.CloudBuildPrepared ?: prepared
                        current.copy(
                            statusState = curState.copy(
                                isCloudRunning = true,
                                cloudSnapshot = snap,
                                cloudConfig = config,
                                hasGitHubToken = gitHubToken.isNotBlank(),
                                cloudError = null
                            )
                        )
                    }
                    if (message.isNotBlank()) log("[cloud-status] $message")
                },
                onLog = { line -> log(line) }
            )

            when (outcome) {
                is GitHubActionsCloudBuilder.CloudBuildOutcome.Failure -> {
                    log("[cloud-FAILED] ${outcome.errorMessage}")
                    runCatching {
                        File(logsDir, "cloud_build.log").writeText(
                            synchronized(collectedLogs) { collectedLogs.joinToString("\n") }
                        )
                    }
                    _snapshot.update { current ->
                        val curState = current.statusState as? BuildStatusState.CloudBuildPrepared ?: prepared
                        current.copy(
                            statusState = curState.copy(
                                isCloudRunning = false,
                                cloudSnapshot = outcome.snapshot ?: curState.cloudSnapshot,
                                cloudConfig = config,
                                hasGitHubToken = gitHubToken.isNotBlank(),
                                cloudError = outcome.errorMessage
                            )
                        )
                    }
                }
                is GitHubActionsCloudBuilder.CloudBuildOutcome.Success -> {
                    fun toArtifact(meta: GitHubActionsCloudBuilder.VerifiedApkMetadata, variant: ArtifactVariant): BuildArtifact =
                        BuildArtifact(
                            fileName = meta.apkFile.name,
                            filePath = meta.apkFile.absolutePath,
                            sizeBytes = meta.sizeBytes,
                            sha256 = meta.sha256,
                            variant = variant,
                            isSigned = meta.signatureScheme.isNotBlank(),
                            signatureVerified = meta.signatureVerified,
                            signatureScheme = meta.signatureScheme,
                            signerSha256 = meta.signerSha256
                        )

                    val debugArt = outcome.debugApk?.let { toArtifact(it, ArtifactVariant.DEBUG_APK) }
                    val releaseArt = outcome.releaseApk?.let { toArtifact(it, ArtifactVariant.RELEASE_APK) }
                    val primaryMeta = outcome.releaseApk ?: outcome.debugApk
                    val primaryArt = releaseArt ?: debugArt

                    if (primaryArt == null || primaryMeta == null) {
                        val msg = "Cloud workflow succeeded but no verified APK artifact was retrieved."
                        log("[cloud-FAILED] $msg")
                        _snapshot.update { current ->
                            val curState = current.statusState as? BuildStatusState.CloudBuildPrepared ?: prepared
                            current.copy(
                                statusState = curState.copy(
                                    isCloudRunning = false,
                                    cloudSnapshot = outcome.snapshot,
                                    cloudConfig = config,
                                    cloudError = msg
                                )
                            )
                        }
                        return@withContext
                    }

                    val finalLogFile = File(logsDir, "cloud_build.log")
                    runCatching {
                        finalLogFile.writeText(synchronized(collectedLogs) { collectedLogs.joinToString("\n") })
                    }
                    val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    val result = BuildResult(
                        jobId = activeSession.sessionId,
                        sourceZipName = File(prepared.detectedProject.projectRootPath).name,
                        projectInfo = prepared.detectedProject,
                        debugApk = debugArt,
                        releaseApk = releaseArt,
                        releaseAab = null,
                        buildDurationMs = durationMs,
                        logLines = synchronized(collectedLogs) { collectedLogs.toList() },
                        outputFolderPath = artifactsDir.absolutePath,
                        logFilePath = outcome.logFile?.absolutePath ?: finalLogFile.absolutePath,
                        isRecoveryFallbackApk = false,
                        buildMode = BuildMode.CLOUD_GRADLE_BUILD,
                        sessionId = activeSession.sessionId,
                        parentSessionId = activeSession.parentSessionId,
                        buildDepth = activeSession.depth,
                        cloudRunId = outcome.snapshot.runId,
                        cloudRunUrl = outcome.snapshot.htmlUrl,
                        cloudArtifactName = outcome.snapshot.artifactName,
                        verifiedPackageName = primaryMeta.packageName,
                        verifiedVersionName = primaryMeta.versionName,
                        verifiedVersionCode = primaryMeta.versionCode,
                        exportedSourceZipPath = prepared.exportedSourceZipPath
                    )
                    runCatching {
                        File(artifactsDir, "BUILD_INFO.txt").writeText(ResultBundlePackager.buildBuildInfoText(result))
                        historyStore.record(
                            BuildHistoryEntry(
                                jobId = activeSession.sessionId,
                                appName = prepared.detectedProject.applicationId ?: "Cloud APK",
                                packageId = primaryMeta.packageName ?: prepared.detectedProject.applicationId ?: "unknown",
                                inputKindLabel = BuildMode.CLOUD_GRADLE_BUILD.label,
                                sourceFileName = "${config.owner}/${config.repo}@${config.branch}",
                                primaryArtifactPath = primaryArt.filePath,
                                primaryArtifactName = primaryArt.fileName,
                                variantLabel = "Cloud ${primaryArt.variant.label}",
                                sizeBytes = primaryArt.sizeBytes,
                                sha256 = primaryArt.sha256,
                                timestampMs = System.currentTimeMillis(),
                                outputFolderPath = artifactsDir.absolutePath
                            )
                        )
                    }
                    _snapshot.update { it.copy(statusState = BuildStatusState.Succeeded(result)) }
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            _snapshot.update { current ->
                val curState = current.statusState as? BuildStatusState.CloudBuildPrepared ?: prepared
                current.copy(
                    statusState = curState.copy(
                        isCloudRunning = false,
                        cloudError = "Cloud build monitoring cancelled by user."
                    )
                )
            }
            throw ce
        } catch (t: Throwable) {
            val err = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
            log("[cloud-ERROR] $err")
            _snapshot.update { current ->
                val curState = current.statusState as? BuildStatusState.CloudBuildPrepared ?: prepared
                current.copy(
                    statusState = curState.copy(
                        isCloudRunning = false,
                        cloudError = err
                    )
                )
            }
        } finally {
            BuildRecursionGuard.release(activeSession, BuildMode.CLOUD_GRADLE_BUILD)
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

    private fun applySafeAutoFixesToProject(
        projectRootFile: File,
        errorLog: String,
        pkgHint: String
    ): List<String> {
        val applied = mutableListOf<String>()
        if (!projectRootFile.isDirectory) return applied
        runCatching {
            val ruleResult = RuleBasedCodeRepairer().applySafeRepairs(
                projectCopyRoot = projectRootFile,
                errorLog = errorLog
            )
            ruleResult.edits.forEach { edit ->
                applied.add("[${edit.ruleId}] ${edit.relativePath}: ${edit.description}")
            }
        }
        runCatching {
            projectRootFile.walkTopDown()
                .filter { f ->
                    f.isFile && f.length() < 262_144L &&
                        f.extension.lowercase() in setOf("kt", "java", "xml", "json") &&
                        !f.invariantSeparatorsPath.contains("/build/") &&
                        !f.invariantSeparatorsPath.contains("/.gradle/")
                }
                .take(300)
                .forEach { f ->
                    val raw = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
                    val fx = AutoFixAndFallbackEngine.autoFixText(f.name, raw, pkgHint)
                    if (fx.fixedText != raw && fx.fixesApplied.isNotEmpty()) {
                        f.writeText(fx.fixedText, Charsets.UTF_8)
                        fx.fixesApplied.forEach { desc ->
                            applied.add("${f.name}: $desc")
                        }
                    }
                }
        }
        return applied
    }

    private suspend fun buildRecoveryFallbackApk(
        jobId: String,
        startedAt: Long,
        selectedZip: SelectedZipInfo,
        options: BuildOptions,
        extractedRootDir: File?,
        inputZipFile: File,
        workspaceDir: File,
        outputRootDir: File,
        logsDir: File,
        failedStage: BuildStage,
        headline: String,
        errorMessage: String,
        autoFixNotes: List<String>,
        collectedLogs: ArrayList<String>,
        log: (String) -> Unit,
        setStage: (BuildStage, StageStatus, String, Long, Long?, Float?) -> Unit,
        persistLogs: () -> File
    ): BuildResult? = try {
        val hindi = HindiErrorFormatter.explain(failedStage, headline, errorMessage)
        val recPaths = toolchainManager.resolveRunnablePaths()
        val recAndroidJar = recPaths.androidJar ?: return null
        val recAapt2 = recPaths.aapt2Executable ?: return null
        log("[recovery] Auto-Fix & Guarantee APK enabled — generating Diagnostic & Source Recovery APK...")
        setStage(BuildStage.APK_PACKAGING, StageStatus.ACTIVE, "Building Diagnostic Recovery APK...", 0L, null, null)
        val recoveryDir = File(workspaceDir, "recovery_project")
        val recoveryProj = templateGenerator.generateRecoveryProject(
            originalDisplayName = selectedZip.displayName,
            sourceRoot = extractedRootDir,
            singleInputFile = inputZipFile.takeIf { it.isFile },
            errorHeadline = headline,
            hindiReason = hindi.reasonHindi,
            hindiNextStep = hindi.nextStepHindi,
            errorDetails = errorMessage.take(6000),
            autoFixNotes = autoFixNotes.toList(),
            userConfig = options.universalAppConfig,
            outputProjectDir = recoveryDir
        )
        val recDepBundle = dependencyResolver.resolveForInProcessBuild(
            projectInfo = recoveryProj.projectInfo,
            m2RepositoryDir = recPaths.m2RepositoryDir,
            projectRootDir = recoveryProj.projectRoot,
            aarExtractDir = File(workspaceDir, "recovery_aars"),
            extraM2Dirs = emptyList()
        )
        val recOptions = options.copy(
            buildDebugApk = true,
            buildReleaseApk = false,
            buildReleaseAab = false,
            shrinkDebugApk = false,
            enableR8Shrink = false
        )
        val recCompile = inProcessCompiler.compileProject(
            projectInfo = recoveryProj.projectInfo,
            dependencyBundle = recDepBundle,
            androidJar = recAndroidJar,
            aapt2Executable = recAapt2,
            zipalignExecutable = recPaths.zipalignExecutable,
            workDir = File(workspaceDir, "recovery_compiler"),
            options = recOptions,
            onStageStart = { s, d -> setStage(s, StageStatus.ACTIVE, d, 0L, null, null) },
            onStageDone = { s, d -> setStage(s, StageStatus.DONE, d, 0L, null, null) },
            onLogLine = { line -> log("[recovery] $line") },
            m2RepositoryDir = recPaths.m2RepositoryDir,
            persistentLogsDir = logsDir
        )
        val unsigned = recCompile.unsignedDebugApk ?: return null
        val recIdentity = signingKeyManager.ensureLocalUploadJks(
            keystoreFile = toolchainManager.keystoreFile,
            forceRegenerate = false
        )
        val recBaseName = buildArtifactBaseName(recoveryProj.projectInfo, selectedZip.displayName)
        val recArtifactsDir = File(outputRootDir, "Recovery_$recBaseName").apply { mkdirs() }
        val signedRecFile = File(recArtifactsDir, "$recBaseName-diagnostic-signed.apk")
        val signCheck = apkSigner.signAndVerifyApk(
            inputApk = unsigned,
            outputSignedApk = signedRecFile,
            identity = recIdentity,
            minSdkVersion = (recoveryProj.projectInfo.minSdk ?: 24).coerceAtLeast(21)
        )
        if (!signCheck.verified) return null
        val verifyCheck = artifactVerifier.verifyApk(signedRecFile)
        if (!verifyCheck.isValid) return null
        val recArt = BuildArtifact(
            fileName = signedRecFile.name,
            filePath = signedRecFile.absolutePath,
            sizeBytes = signedRecFile.length(),
            sha256 = sha256Of(signedRecFile),
            variant = ArtifactVariant.DEBUG_APK,
            isSigned = true,
            signatureVerified = true,
            signatureScheme = signCheck.schemeSummary,
            signerSha256 = signCheck.signerSha256
        )
        setStage(BuildStage.APK_SIGNING, StageStatus.DONE, "Diagnostic APK signed", 0L, null, null)
        setStage(BuildStage.SIGNATURE_VERIFICATION, StageStatus.DONE, "Diagnostic APK verified", 0L, null, null)
        val summaryText = "$headline — ${hindi.reasonHindi}"
        val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        val finalLog = persistLogs()
        val recResult = BuildResult(
            jobId = jobId,
            sourceZipName = selectedZip.displayName,
            projectInfo = recoveryProj.projectInfo,
            debugApk = recArt,
            releaseApk = null,
            releaseAab = null,
            buildDurationMs = durationMs,
            logLines = synchronized(collectedLogs) { collectedLogs.toList() },
            outputFolderPath = recArtifactsDir.absolutePath,
            logFilePath = finalLog.absolutePath,
            autoFixNotes = autoFixNotes.toList() + listOf("Diagnostic Recovery APK built because native build failed: $headline"),
            isRecoveryFallbackApk = true,
            recoveryErrorSummary = summaryText,
            buildMode = BuildMode.DIAGNOSTIC_RECOVERY_APK,
            sessionId = jobId,
            buildDepth = 0
        )
        runCatching {
            File(recArtifactsDir, "BUILD_INFO.txt").writeText(ResultBundlePackager.buildBuildInfoText(recResult))
            historyStore.record(
                BuildHistoryEntry(
                    jobId = jobId,
                    appName = recoveryProj.effectiveAppName,
                    packageId = recoveryProj.effectivePackageName,
                    inputKindLabel = "Recovery APK",
                    sourceFileName = selectedZip.displayName,
                    primaryArtifactPath = recArt.filePath,
                    primaryArtifactName = recArt.fileName,
                    variantLabel = "Diagnostic APK",
                    sizeBytes = recArt.sizeBytes,
                    sha256 = recArt.sha256,
                    timestampMs = System.currentTimeMillis(),
                    outputFolderPath = recArtifactsDir.absolutePath
                )
            )
        }
        recResult
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (err: Throwable) {
        log("[recovery-WARN] Failed to synthesize recovery APK: ${err.message ?: err::class.java.simpleName}")
        null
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

    suspend fun runAutoRepair(
        options: BuildOptions,
        allowGeminiApi: Boolean,
        geminiApiKey: String?,
        onStatus: (String) -> Unit = {}
    ): Result<com.example.engine.repair.AutoRepairCoordinator.RepairSessionResult> =
        withContext(Dispatchers.IO) {
            val sourceZip = lastFailedZipCopy
            if (!sourceZip.isFile) {
                return@withContext Result.failure(
                    IllegalStateException("No failed project archive saved for auto-repair. Run a build first.")
                )
            }
            val failedState = _snapshot.value.statusState as? BuildStatusState.Failed
            val initialError = buildString {
                failedState?.errorMessage?.let { appendLine(it) }
                failedState?.fullLogText?.let { appendLine(it) }
            }.trim()

            // Always unpack into a fresh COPY directory; never touch the original ZIP.
            val copyDir = lastRepairDir.apply {
                deleteRecursively()
                mkdirs()
            }
            val extraction = runCatching {
                zipProcessor.extractSafely(archiveFile = sourceZip, destinationDir = copyDir)
            }.getOrElse { err ->
                return@withContext Result.failure(err)
            }

            val coordinator = com.example.engine.repair.AutoRepairCoordinator()
            val tempRebuildZip = File(context.cacheDir, "repair_rebuild_${System.currentTimeMillis()}.zip")
            try {
                val session = coordinator.runRepairLoop(
                    projectCopyDir = extraction.extractedRoot,
                    initialErrorLog = initialError,
                    fixedZipOutput = lastFixedZipFile,
                    allowGeminiApi = allowGeminiApi,
                    geminiApiKey = geminiApiKey,
                    rebuildOnCopy = { repairedRoot ->
                        onStatus("Rebuilding repaired project copy…")
                        val zipOk = runCatching {
                            coordinator.zipDirectory(repairedRoot, tempRebuildZip)
                        }.isSuccess
                        if (!zipOk) {
                            return@runRepairLoop com.example.engine.repair.AutoRepairCoordinator.RebuildOutcome(
                                succeeded = false,
                                errorLog = "Failed to package repaired project copy for rebuild."
                            )
                        }
                        val zipInfo = SelectedZipInfo(
                            uriString = Uri.fromFile(tempRebuildZip).toString(),
                            displayName = "repaired_${sourceZip.name}",
                            sizeBytes = tempRebuildZip.length()
                        )
                        kotlinx.coroutines.runBlocking {
                            runBuild(zipInfo, options, allowOnlineDownload = false)
                        }
                        val postState = _snapshot.value.statusState
                        when (postState) {
                            is BuildStatusState.Succeeded ->
                                com.example.engine.repair.AutoRepairCoordinator.RebuildOutcome(true, "")
                            is BuildStatusState.Failed ->
                                com.example.engine.repair.AutoRepairCoordinator.RebuildOutcome(
                                    false,
                                    listOf(postState.errorMessage, postState.fullLogText).joinToString("\n")
                                )
                            else ->
                                com.example.engine.repair.AutoRepairCoordinator.RebuildOutcome(
                                    false,
                                    "Rebuild stopped with status: ${postState::class.java.simpleName}"
                                )
                        }
                    },
                    onStatus = onStatus
                )
                Result.success(session)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                runCatching { tempRebuildZip.delete() }
            }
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

    fun getUploadKeyBackupInfo(): LocalSigningKeyManager.UploadKeyBackupInfo? =
        runCatching {
            signingKeyManager.getUploadKeyBackupInfo(toolchainManager.keystoreFile)
        }.getOrNull()

    suspend fun exportUploadKeystoreToUri(targetUri: Uri): Boolean = withContext(Dispatchers.IO) {
        val identityFile = toolchainManager.keystoreFile
        if (!identityFile.isFile) {
            runCatching { signingKeyManager.ensureLocalUploadJks(identityFile) }
        }
        val os = runCatching { context.contentResolver.openOutputStream(targetUri) }.getOrNull()
            ?: return@withContext false
        os.use { signingKeyManager.exportUploadKeystore(identityFile, it) }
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
