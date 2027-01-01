package com.example.ui

import android.app.Application
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.model.ArtifactVariant
import com.example.engine.build.BuildPipelineSnapshot
import com.example.engine.build.LocalBuildEngine
import com.example.engine.build.ResultBundlePackager
import com.example.engine.install.ApkInstallerManager
import com.example.engine.zip.SecureZipProcessor
import com.example.model.BuildArtifact
import com.example.model.BuildHistoryEntry
import com.example.model.BuildOptions
import com.example.model.BuildResult
import com.example.model.BuildStatusState
import com.example.model.CloudBuildConfig
import com.example.model.ComponentStatus
import com.example.model.InstallStatus
import com.example.model.SelectedZipInfo
import com.example.model.UniversalAppConfig
import com.example.model.UniversalDetectedSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream

data class Zip2ApkUiState(
    val selectedZip: SelectedZipInfo? = null,
    val buildOptions: BuildOptions = BuildOptions(),
    val pipeline: BuildPipelineSnapshot = BuildPipelineSnapshot(),
    val installStatus: InstallStatus = InstallStatus.Idle,
    val isBuilding: Boolean = false,
    val isImportingToolchain: Boolean = false,
    val pendingNavigateToResult: Boolean = false,
    val snackbarMessage: String? = null,
    val customKeystoreSummary: com.example.engine.signing.LocalSigningKeyManager.CustomKeystoreSummary? = null,
    val onlineCacheStats: com.example.engine.gradle.OnlineMavenFetcher.CacheStats =
        com.example.engine.gradle.OnlineMavenFetcher.CacheStats(0, 0L),
    val smokeTestReport: com.example.engine.build.ToolchainSmokeTestRunner.SmokeTestReport? = null,
    val isRunningSmokeTest: Boolean = false,
    val maskedApiKey: String? = null,
    val isAutoRepairing: Boolean = false,
    val autoRepairStatus: String = "",
    val lastRepairResult: com.example.engine.repair.AutoRepairCoordinator.RepairSessionResult? = null,
    val detectedSummary: UniversalDetectedSummary? = null,
    val buildHistory: List<BuildHistoryEntry> = emptyList(),
    val maskedGitHubToken: String? = null,
    val cloudConfig: CloudBuildConfig = CloudBuildConfig()
)

class Zip2ApkViewModel(application: Application) : AndroidViewModel(application) {

    private val zipProcessor = SecureZipProcessor()
    private val buildEngine = LocalBuildEngine(application.applicationContext, zipProcessor)
    private val apkInstaller = ApkInstallerManager(application.applicationContext)
    private val apiKeyStore = com.example.engine.security.EncryptedApiKeyStore(application.applicationContext)
    private val githubTokenStore = com.example.engine.security.EncryptedApiKeyStore.forGitHubToken(application.applicationContext)
    private val cloudConfigFile = File(application.applicationContext.filesDir, "cloud_build_config.json")

    private val _selectedZip = MutableStateFlow<SelectedZipInfo?>(null)
    private val _buildOptions = MutableStateFlow(BuildOptions(autoFallbackApkOnError = false))
    private val _isBuilding = MutableStateFlow(false)
    private val _isImportingToolchain = MutableStateFlow(false)
    private val _pendingNavigateToResult = MutableStateFlow(false)
    private val _snackbarMessage = MutableStateFlow<String?>(null)
    private val _customKeystoreSummary = MutableStateFlow(runCatching { buildEngine.getCustomKeystoreSummary() }.getOrNull())
    private val _onlineCacheStats = MutableStateFlow(
        runCatching { buildEngine.getOnlineCacheStats() }
            .getOrElse { com.example.engine.gradle.OnlineMavenFetcher.CacheStats(0, 0L) }
    )
    private val _smokeTestReport = MutableStateFlow<com.example.engine.build.ToolchainSmokeTestRunner.SmokeTestReport?>(null)
    private val _isRunningSmokeTest = MutableStateFlow(false)
    private val _maskedApiKey = MutableStateFlow(runCatching { apiKeyStore.getMaskedPreview() }.getOrNull())
    private val _maskedGitHubToken = MutableStateFlow(runCatching { githubTokenStore.getMaskedPreview() }.getOrNull())
    private val _cloudConfig = MutableStateFlow(loadCloudConfig())
    private val _isAutoRepairing = MutableStateFlow(false)
    private val _autoRepairStatus = MutableStateFlow("")
    private val _lastRepairResult = MutableStateFlow<com.example.engine.repair.AutoRepairCoordinator.RepairSessionResult?>(null)
    private val _detectedSummary = MutableStateFlow<UniversalDetectedSummary?>(null)
    private val _buildHistory = MutableStateFlow(runCatching { buildEngine.getBuildHistory() }.getOrDefault(emptyList()))

    private data class Flags(
        val selectedZip: SelectedZipInfo?,
        val buildOptions: BuildOptions,
        val isBuilding: Boolean,
        val isImportingToolchain: Boolean,
        val pendingNavigateToResult: Boolean,
        val snackbarMessage: String?,
        val customKeystoreSummary: com.example.engine.signing.LocalSigningKeyManager.CustomKeystoreSummary?
    )

    private val flagsFlow = combine(
        _selectedZip,
        _buildOptions,
        _isBuilding,
        _isImportingToolchain,
        _pendingNavigateToResult,
        _snackbarMessage,
        _customKeystoreSummary
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        Flags(
            selectedZip = values[0] as SelectedZipInfo?,
            buildOptions = values[1] as BuildOptions,
            isBuilding = values[2] as Boolean,
            isImportingToolchain = values[3] as Boolean,
            pendingNavigateToResult = values[4] as Boolean,
            snackbarMessage = values[5] as String?,
            customKeystoreSummary = values[6] as com.example.engine.signing.LocalSigningKeyManager.CustomKeystoreSummary?
        )
    }

    private data class RepairUiFlags(
        val maskedApiKey: String?,
        val isAutoRepairing: Boolean,
        val autoRepairStatus: String,
        val lastRepairResult: com.example.engine.repair.AutoRepairCoordinator.RepairSessionResult?
    )

    private val repairFlow = combine(
        _maskedApiKey,
        _isAutoRepairing,
        _autoRepairStatus,
        _lastRepairResult
    ) { key, repairing, status, result ->
        RepairUiFlags(key, repairing, status, result)
    }

    private val universalFlow = combine(
        _detectedSummary,
        _buildHistory,
        _maskedGitHubToken,
        _cloudConfig
    ) { summary, history, ghToken, cloudCfg ->
        arrayOf<Any?>(summary, history, ghToken, cloudCfg)
    }

    private val smokeFlow = combine(_smokeTestReport, _isRunningSmokeTest, repairFlow, universalFlow) { report, running, repair, univ ->
        listOf(report, running, repair, univ)
    }

    val uiState: StateFlow<Zip2ApkUiState> = combine(
        flagsFlow,
        buildEngine.snapshot,
        apkInstaller.installStatus,
        _onlineCacheStats,
        smokeFlow
    ) { flags, pipeline, install, cacheStats, extra ->
        @Suppress("UNCHECKED_CAST")
        val report = extra[0] as com.example.engine.build.ToolchainSmokeTestRunner.SmokeTestReport?
        val running = extra[1] as Boolean
        val repair = extra[2] as RepairUiFlags
        @Suppress("UNCHECKED_CAST")
        val univ = extra[3] as Array<Any?>
        @Suppress("UNCHECKED_CAST")
        val summary = univ[0] as UniversalDetectedSummary?
        @Suppress("UNCHECKED_CAST")
        val history = univ[1] as List<BuildHistoryEntry>
        val ghToken = univ[2] as String?
        val cloudCfg = univ[3] as CloudBuildConfig
        Zip2ApkUiState(
            selectedZip = flags.selectedZip,
            buildOptions = flags.buildOptions,
            pipeline = pipeline,
            installStatus = install,
            isBuilding = flags.isBuilding,
            isImportingToolchain = flags.isImportingToolchain,
            pendingNavigateToResult = flags.pendingNavigateToResult,
            snackbarMessage = flags.snackbarMessage,
            customKeystoreSummary = flags.customKeystoreSummary,
            onlineCacheStats = cacheStats,
            smokeTestReport = report,
            isRunningSmokeTest = running,
            maskedApiKey = repair.maskedApiKey,
            isAutoRepairing = repair.isAutoRepairing,
            autoRepairStatus = repair.autoRepairStatus,
            lastRepairResult = repair.lastRepairResult,
            detectedSummary = summary,
            buildHistory = history,
            maskedGitHubToken = ghToken,
            cloudConfig = cloudCfg
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = Zip2ApkUiState()
    )

    init {
        refreshDiagnostics()
    }

    fun onZipSelected(uri: Uri) {
        if (_isBuilding.value) return
        val context = getApplication<Application>()
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                zipProcessor.queryUriMetadata(context.contentResolver, uri)
            }.onSuccess { info ->
                _selectedZip.value = info
                apkInstaller.resetStatus()
                buildEngine.resetPipeline(reInspectToolchain = false)
                val summary = runCatching { buildEngine.inspectSelectedInput(info) }
                    .getOrElse { com.example.engine.universal.UniversalInputDetector.quickPreviewFromName(info.displayName) }
                _detectedSummary.value = summary
                _buildOptions.value = _buildOptions.value.copy(
                    universalAppConfig = UniversalAppConfig(
                        appName = summary.suggestedAppName,
                        packageName = summary.suggestedPackageName,
                        versionName = summary.suggestedVersionName,
                        versionCode = summary.suggestedVersionCode
                    )
                )
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Unable to read selected file metadata."
            }
        }
    }

    fun updateUniversalConfig(transform: (UniversalAppConfig) -> UniversalAppConfig) {
        if (_isBuilding.value) return
        _buildOptions.value = _buildOptions.value.copy(
            universalAppConfig = transform(_buildOptions.value.universalAppConfig)
        )
    }

    fun onCustomIconSelected(uri: Uri) {
        if (_isBuilding.value) return
        val context = getApplication<Application>()
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        viewModelScope.launch(Dispatchers.IO) {
            val info = runCatching { zipProcessor.queryUriMetadata(context.contentResolver, uri) }.getOrNull()
            updateUniversalConfig {
                it.copy(
                    customIconUriString = uri.toString(),
                    customIconDisplayName = info?.displayName ?: "custom_icon.png"
                )
            }
        }
    }

    fun clearCustomIcon() {
        updateUniversalConfig { it.copy(customIconUriString = null, customIconDisplayName = null) }
    }

    fun refreshHistory() {
        _buildHistory.value = runCatching { buildEngine.getBuildHistory() }.getOrDefault(emptyList())
    }

    fun deleteHistoryEntry(entry: BuildHistoryEntry) {
        viewModelScope.launch(Dispatchers.IO) {
            _buildHistory.value = buildEngine.deleteBuildHistoryEntry(entry.jobId, deleteFiles = true)
            _snackbarMessage.value = "Removed ${entry.appName} from history."
        }
    }

    fun clearBuildHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            buildEngine.clearBuildHistory()
            _buildHistory.value = emptyList()
            _snackbarMessage.value = "Build history cleared."
        }
    }

    fun installHistoryEntry(entry: BuildHistoryEntry, onLaunchConfirmation: (Intent) -> Unit) {
        val file = File(entry.primaryArtifactPath)
        if (!file.isFile) {
            _snackbarMessage.value = "File no longer exists on device."
            return
        }
        val artifact = BuildArtifact(
            fileName = entry.primaryArtifactName,
            filePath = entry.primaryArtifactPath,
            sizeBytes = file.length(),
            sha256 = entry.sha256,
            variant = com.example.model.ArtifactVariant.RELEASE_APK,
            isSigned = true,
            signatureVerified = true,
            signatureScheme = null
        )
        installApk(artifact, onLaunchConfirmation)
    }

    fun buildShareHistoryIntent(entry: BuildHistoryEntry): Intent? {
        val file = File(entry.primaryArtifactPath)
        if (!file.isFile) {
            _snackbarMessage.value = "File no longer exists on device."
            return null
        }
        val context = getApplication<Application>()
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val mime = if (entry.primaryArtifactName.endsWith(".apk", true)) {
            "application/vnd.android.package-archive"
        } else "application/octet-stream"
        return Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun updateBuildOptions(transform: (BuildOptions) -> BuildOptions) {
        if (_isBuilding.value) return
        _buildOptions.value = transform(_buildOptions.value)
    }

    fun clearSelectedZip() {
        if (_isBuilding.value) return
        _selectedZip.value = null
        _detectedSummary.value = null
        apkInstaller.resetStatus()
        viewModelScope.launch {
            buildEngine.resetPipeline(reInspectToolchain = false)
        }
    }

    private var activeBuildJob: kotlinx.coroutines.Job? = null

    fun startApkBuild(allowOnlineDownload: Boolean = false) {
        val target = _selectedZip.value ?: return
        if (_isBuilding.value) return
        apkInstaller.resetStatus()
        activeBuildJob = viewModelScope.launch {
            _isBuilding.value = true
            try {
                val ghToken = runCatching { githubTokenStore.loadApiKey() }.getOrNull()
                buildEngine.runBuild(
                    selectedZip = target,
                    options = _buildOptions.value,
                    allowOnlineDownload = allowOnlineDownload,
                    cloudConfig = _cloudConfig.value,
                    gitHubToken = ghToken
                )
                _onlineCacheStats.value = buildEngine.getOnlineCacheStats()
                _buildHistory.value = buildEngine.getBuildHistory()
                if (buildEngine.snapshot.value.statusState is BuildStatusState.Succeeded) {
                    _pendingNavigateToResult.value = true
                }
            } finally {
                _isBuilding.value = false
                activeBuildJob = null
            }
        }
    }

    fun buildFromStudioFiles(
        appName: String,
        packageName: String,
        files: List<com.example.ui.screens.StudioFile>,
        onReadyToBuild: () -> Unit
    ) {
        if (_isBuilding.value || files.isEmpty()) return
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val outFile = packageStudioFilesToCache(context, appName, files)
            val info = SelectedZipInfo(
                uriString = Uri.fromFile(outFile).toString(),
                displayName = outFile.name,
                sizeBytes = outFile.length()
            )
            val summary = runCatching { buildEngine.inspectSelectedInput(info) }
                .getOrElse { com.example.engine.universal.UniversalInputDetector.quickPreviewFromName(info.displayName) }
            _selectedZip.value = info
            _detectedSummary.value = summary
            _buildOptions.value = _buildOptions.value.copy(
                universalAppConfig = _buildOptions.value.universalAppConfig.copy(
                    appName = appName.trim().ifBlank { summary.suggestedAppName },
                    packageName = packageName.trim()
                        .takeIf { com.example.engine.universal.UniversalInputDetector.isValidPackageName(it) }
                        ?: summary.suggestedPackageName
                )
            )
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                onReadyToBuild()
                startApkBuild(allowOnlineDownload = false)
            }
        }
    }

    fun writeStudioProjectZip(
        appName: String,
        files: List<com.example.ui.screens.StudioFile>,
        destUri: Uri
    ) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val safeName = appName.replace(Regex("""[^A-Za-z0-9._-]"""), "_").ifBlank { "studio_project" }
                val tmp = File(context.cacheDir, "studio_export/$safeName.zip").apply {
                    parentFile?.mkdirs()
                }
                writeFilesToZip(files, tmp)
                context.contentResolver.openOutputStream(destUri)?.use { out ->
                    FileInputStream(tmp).use { input -> input.copyTo(out) }
                } ?: error("Cannot open output stream for destination.")
            }.onSuccess {
                _snackbarMessage.value = "Saved Code Studio project ZIP."
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Failed to save Studio project."
            }
        }
    }

    private fun packageStudioFilesToCache(
        context: android.content.Context,
        appName: String,
        files: List<com.example.ui.screens.StudioFile>
    ): File {
        val dir = File(context.cacheDir, "studio_builds").apply { mkdirs() }
        return if (files.size == 1) {
            val single = files.first()
            val safe = single.name.substringAfterLast('/').replace(Regex("""[^A-Za-z0-9._-]"""), "_").ifBlank { "main.txt" }
            File(dir, safe).apply { writeText(single.content, Charsets.UTF_8) }
        } else {
            val safeName = appName.replace(Regex("""[^A-Za-z0-9._-]"""), "_").ifBlank { "studio_project" }
            File(dir, "$safeName.zip").also { writeFilesToZip(files, it) }
        }
    }

    private fun writeFilesToZip(files: List<com.example.ui.screens.StudioFile>, zipFile: File) {
        java.util.zip.ZipOutputStream(zipFile.outputStream().buffered()).use { zos ->
            files.forEach { sf ->
                val cleanEntry = sf.name.trim().replace('\\', '/').trimStart('/')
                    .replace("..", "_")
                if (cleanEntry.isBlank()) return@forEach
                zos.putNextEntry(java.util.zip.ZipEntry(cleanEntry))
                zos.write(sf.content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }

    fun cancelBuild() {
        val job = activeBuildJob ?: return
        job.cancel()
        _snackbarMessage.value = "Cancelling build…"
    }

    fun retryBuildWithInternet() {
        startApkBuild(allowOnlineDownload = true)
    }

    fun buildRecoveryApkOffline(headline: String? = null, reason: String? = null) {
        val target = _selectedZip.value ?: run {
            _snackbarMessage.value = "Select a file or project ZIP first."
            return
        }
        if (_isBuilding.value) return
        apkInstaller.resetStatus()
        activeBuildJob = viewModelScope.launch {
            _isBuilding.value = true
            try {
                buildEngine.runBuild(
                    selectedZip = target,
                    options = _buildOptions.value,
                    allowOnlineDownload = false,
                    forceRecoveryApk = true,
                    forceRecoveryHeadline = headline,
                    forceRecoveryReason = reason
                )
                _buildHistory.value = buildEngine.getBuildHistory()
                if (buildEngine.snapshot.value.statusState is BuildStatusState.Succeeded) {
                    _pendingNavigateToResult.value = true
                }
            } finally {
                _isBuilding.value = false
                activeBuildJob = null
            }
        }
    }

    fun dismissNeedsInternetPrompt() {
        if (_isBuilding.value) return
        viewModelScope.launch {
            buildEngine.resetPipeline(reInspectToolchain = false)
        }
    }

    fun createInternetSettingsIntent(): Intent {
        return com.example.engine.gradle.NetworkConnectivityHelper.createInternetSettingsIntent()
    }

    fun createFallbackInternetSettingsIntent(): Intent {
        return com.example.engine.gradle.NetworkConnectivityHelper.createFallbackSettingsIntent()
    }

    fun clearOnlineCache() {
        if (_isBuilding.value) return
        viewModelScope.launch(Dispatchers.IO) {
            buildEngine.clearOnlineCache()
            _onlineCacheStats.value = buildEngine.getOnlineCacheStats()
            _snackbarMessage.value = "Cleared downloaded Maven dependency cache."
        }
    }

    fun consumeResultNavigation() {
        _pendingNavigateToResult.value = false
    }

    fun refreshDiagnostics() {
        viewModelScope.launch {
            try {
                buildEngine.refreshDiagnostics()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // Never let a start-up diagnostics failure kill the app.
                _snackbarMessage.value = "Diagnostics failed: ${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    fun importToolchainPack(uri: Uri) {
        if (_isImportingToolchain.value || _isBuilding.value) return
        viewModelScope.launch {
            _isImportingToolchain.value = true
            val result = buildEngine.importToolchainPack(uri)
            _isImportingToolchain.value = false
            result.onSuccess { assessment ->
                val readyCount = assessment.components.count { it.status == ComponentStatus.READY }
                _snackbarMessage.value =
                    "Toolchain pack imported ($readyCount/${assessment.components.size} components ready)."
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Failed to import toolchain pack."
            }
        }
    }

    fun importCustomKeystore(
        uri: Uri,
        storePassword: String,
        alias: String?,
        keyPassword: String?
    ) {
        if (_isBuilding.value) return
        val context = getApplication<Application>()
        viewModelScope.launch {
            val displayName = runCatching {
                zipProcessor.queryUriMetadata(context.contentResolver, uri).displayName
            }.getOrDefault("custom.keystore")
            val result = buildEngine.importCustomKeystore(uri, storePassword, alias, keyPassword, displayName)
            result.onSuccess { summary ->
                _customKeystoreSummary.value = summary
                _snackbarMessage.value = "Imported custom keystore '${summary.fileName}' (alias: ${summary.alias})."
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Failed to import custom keystore."
            }
        }
    }

    fun clearCustomKeystore() {
        if (_isBuilding.value) return
        buildEngine.clearCustomKeystore()
        _customKeystoreSummary.value = null
        _snackbarMessage.value = "Removed custom keystore. Using automatic local signing key."
    }

    fun installApk(artifact: BuildArtifact, onLaunchPrompt: (Intent) -> Unit) {
        apkInstaller.installApk(artifact, onLaunchPrompt)
    }

    fun createUnknownAppSourcesIntent(): Intent {
        return apkInstaller.createUnknownAppSourcesSettingsIntent()
    }

    fun launchInstalledApp(packageName: String): Boolean {
        val launched = apkInstaller.launchInstalledApp(packageName)
        if (!launched) {
            _snackbarMessage.value = "Installed $packageName has no launchable main activity."
        }
        return launched
    }

    fun exportArtifactToUri(artifact: BuildArtifact, destUri: Uri) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val sourceFile = File(artifact.filePath)
                require(sourceFile.isFile) { "Artifact file no longer exists on disk." }
                context.contentResolver.openOutputStream(destUri)?.use { output ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                    }
                } ?: error("Unable to open destination output stream.")
            }.onSuccess {
                _snackbarMessage.value = "Saved ${artifact.fileName} successfully."
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Failed to save ${artifact.fileName}."
            }
        }
    }

    fun saveArtifactToDownloads(
        artifact: BuildArtifact,
        onFallbackToPicker: (() -> Unit)? = null
    ) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val sourceFile = File(artifact.filePath)
            if (!sourceFile.isFile) {
                _snackbarMessage.value = "File no longer exists on device: ${artifact.fileName}"
                return@launch
            }
            val mime = if (
                artifact.variant == ArtifactVariant.RELEASE_AAB ||
                artifact.fileName.endsWith(".aab", ignoreCase = true)
            ) {
                "application/octet-stream"
            } else {
                "application/vnd.android.package-archive"
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, artifact.fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ZIP2APK")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                var insertedUri: Uri? = null
                runCatching {
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: error("MediaStore could not create file in Downloads.")
                    insertedUri = uri
                    resolver.openOutputStream(uri)?.use { output ->
                        FileInputStream(sourceFile).use { input ->
                            input.copyTo(output, bufferSize = 16 * 1024)
                        }
                    } ?: error("Unable to write to Downloads stream.")
                    val complete = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    resolver.update(uri, complete, null, null)
                }.onSuccess {
                    _snackbarMessage.value = "Saved to Downloads/ZIP2APK/${artifact.fileName}"
                }.onFailure { err ->
                    insertedUri?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
                    if (onFallbackToPicker != null) {
                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                            _snackbarMessage.value = "Opening Save As picker (${err.message ?: "Downloads unavailable"})."
                            onFallbackToPicker()
                        }
                    } else {
                        _snackbarMessage.value = "Download failed: ${err.message ?: "Use Save As…"}"
                    }
                }
            } else {
                if (onFallbackToPicker != null) {
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        onFallbackToPicker()
                    }
                } else {
                    val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "ZIP2APK").apply { mkdirs() }
                    runCatching {
                        val dest = File(dir, artifact.fileName)
                        sourceFile.copyTo(dest, overwrite = true)
                        dest
                    }.onSuccess { dest ->
                        _snackbarMessage.value = "Saved to ${dest.absolutePath}"
                    }.onFailure { err ->
                        _snackbarMessage.value = "Download failed: ${err.message ?: "Use Save As…"}"
                    }
                }
            }
        }
    }

    fun saveHistoryEntryToDownloads(
        entry: BuildHistoryEntry,
        onFallbackToPicker: (() -> Unit)? = null
    ) {
        val variant = if (entry.primaryArtifactName.endsWith(".aab", ignoreCase = true)) {
            ArtifactVariant.RELEASE_AAB
        } else if (entry.variantLabel.contains("Debug", ignoreCase = true)) {
            ArtifactVariant.DEBUG_APK
        } else {
            ArtifactVariant.RELEASE_APK
        }
        val artifact = BuildArtifact(
            fileName = entry.primaryArtifactName,
            filePath = entry.primaryArtifactPath,
            sizeBytes = entry.sizeBytes,
            sha256 = entry.sha256,
            variant = variant,
            isSigned = true,
            signatureVerified = true,
            signatureScheme = null
        )
        saveArtifactToDownloads(artifact, onFallbackToPicker = onFallbackToPicker)
    }

    fun exportOutputsZipToUri(buildResult: BuildResult, destUri: Uri) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val tempZip = File(context.cacheDir, "exports/bundle_${buildResult.jobId}.zip")
            runCatching {
                ResultBundlePackager().createOutputsFolderZip(buildResult, tempZip)
                context.contentResolver.openOutputStream(destUri)?.use { output ->
                    FileInputStream(tempZip).use { input ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                    }
                } ?: error("Unable to open destination ZIP stream.")
            }.onSuccess {
                _snackbarMessage.value = "Saved APK outputs folder (.zip) successfully."
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Failed to create outputs ZIP."
            }
        }
    }

    fun buildShareOutputsZipIntent(buildResult: BuildResult): Intent? {
        val context = getApplication<Application>()
        val exportFile = File(context.cacheDir, "exports/${buildResult.jobId}_outputs.zip")
        return runCatching {
            ResultBundlePackager().createOutputsFolderZip(buildResult, exportFile)
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                exportFile
            )
            Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "${buildResult.sourceZipName.removeSuffix(".zip")}_outputs.zip")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }.onFailure { err ->
            _snackbarMessage.value = err.message ?: "Unable to prepare outputs ZIP for sharing."
        }.getOrNull()
    }

    fun buildShareIntent(artifact: BuildArtifact): Intent? {
        val context = getApplication<Application>()
        val file = File(artifact.filePath)
        if (!file.isFile) {
            _snackbarMessage.value = "Artifact file not found for sharing."
            return null
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val mime = if (artifact.variant == com.example.model.ArtifactVariant.RELEASE_AAB) {
            "application/octet-stream"
        } else {
            "application/vnd.android.package-archive"
        }
        return Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, artifact.fileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun runToolchainSmokeTest() {
        if (_isRunningSmokeTest.value) return
        viewModelScope.launch {
            _isRunningSmokeTest.value = true
            runCatching {
                buildEngine.runToolchainSmokeTest()
            }.onSuccess { report ->
                _smokeTestReport.value = report
                _snackbarMessage.value = if (report.allPassed) {
                    "Smoke test PASSED (${report.totalElapsedMs} ms)."
                } else {
                    "Smoke test FAILED — tap Share Smoke Report for details."
                }
            }.onFailure { err ->
                _snackbarMessage.value = "Smoke test crashed: ${err.message ?: err.javaClass.simpleName}"
            }
            _isRunningSmokeTest.value = false
        }
    }

    fun buildShareSmokeReportIntent(): Intent? {
        val context = getApplication<Application>()
        val report = _smokeTestReport.value ?: run {
            _snackbarMessage.value = "Run the smoke test first."
            return null
        }
        val reportFile = report.reportFile ?: File(context.cacheDir, "exports/toolchain_smoke_test_report.txt").also {
            it.parentFile?.mkdirs()
            it.writeText(report.formatTextReport())
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            reportFile
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "ZIP2APK Builder Smoke Test Report")
            putExtra(Intent.EXTRA_TEXT, report.formatTextReport())
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun resetForNewBuild() {
        if (_isBuilding.value) return
        _selectedZip.value = null
        apkInstaller.resetStatus()
        viewModelScope.launch {
            buildEngine.resetPipeline(reInspectToolchain = false)
        }
    }

    fun saveGeminiApiKey(rawKey: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                apiKeyStore.saveApiKey(rawKey)
                _maskedApiKey.value = apiKeyStore.getMaskedPreview()
            }.onSuccess {
                _snackbarMessage.value = "Gemini API key saved encrypted."
            }.onFailure { err ->
                _snackbarMessage.value = "Could not encrypt key: ${err.message ?: err.javaClass.simpleName}"
            }
        }
    }

    fun clearGeminiApiKey() {
        viewModelScope.launch(Dispatchers.IO) {
            apiKeyStore.clearApiKey()
            _maskedApiKey.value = null
            _snackbarMessage.value = "Gemini API key removed."
        }
    }

    fun saveGitHubToken(rawToken: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                githubTokenStore.saveApiKey(rawToken)
                _maskedGitHubToken.value = githubTokenStore.getMaskedPreview()
            }.onSuccess {
                _snackbarMessage.value = "GitHub token saved encrypted."
            }.onFailure { err ->
                _snackbarMessage.value = "Could not encrypt GitHub token: ${err.message ?: err.javaClass.simpleName}"
            }
        }
    }

    fun clearGitHubToken() {
        viewModelScope.launch(Dispatchers.IO) {
            githubTokenStore.clearApiKey()
            _maskedGitHubToken.value = null
            _snackbarMessage.value = "GitHub token removed."
        }
    }

    fun updateCloudBuildConfig(config: CloudBuildConfig) {
        _cloudConfig.value = config
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val json = org.json.JSONObject().apply {
                    put("owner", config.owner.trim())
                    put("repo", config.repo.trim())
                    put("branch", config.branch.trim().ifBlank { "main" })
                    put("workflowFile", config.workflowFile.trim().ifBlank { "android-build.yml" })
                    put("artifactName", config.artifactName.trim())
                    put("buildVariant", config.buildVariant.trim().ifBlank { "debug" })
                }
                cloudConfigFile.writeText(json.toString(2), Charsets.UTF_8)
            }
        }
    }

    private fun loadCloudConfig(): CloudBuildConfig {
        if (!cloudConfigFile.isFile) return CloudBuildConfig()
        return runCatching {
            val json = org.json.JSONObject(cloudConfigFile.readText(Charsets.UTF_8))
            CloudBuildConfig(
                owner = json.optString("owner", ""),
                repo = json.optString("repo", ""),
                branch = json.optString("branch", "main").ifBlank { "main" },
                workflowFile = json.optString("workflowFile", "android-build.yml").ifBlank { "android-build.yml" },
                artifactName = json.optString("artifactName", ""),
                buildVariant = json.optString("buildVariant", "debug").ifBlank { "debug" }
            )
        }.getOrDefault(CloudBuildConfig())
    }

    fun startCloudGradleBuild(config: CloudBuildConfig) {
        val prepared = buildEngine.snapshot.value.statusState as? BuildStatusState.CloudBuildPrepared ?: run {
            _snackbarMessage.value = "Prepare a project for Cloud Gradle Build first."
            return
        }
        if (_isBuilding.value) return
        updateCloudBuildConfig(config)
        apkInstaller.resetStatus()
        activeBuildJob = viewModelScope.launch {
            _isBuilding.value = true
            try {
                val token = runCatching { githubTokenStore.loadApiKey() }.getOrNull().orEmpty()
                buildEngine.runCloudGradleBuild(
                    prepared = prepared,
                    config = config,
                    gitHubToken = token
                )
                _buildHistory.value = buildEngine.getBuildHistory()
                if (buildEngine.snapshot.value.statusState is BuildStatusState.Succeeded) {
                    _pendingNavigateToResult.value = true
                }
            } finally {
                _isBuilding.value = false
                activeBuildJob = null
            }
        }
    }

    fun exportCloudSourceZipToUri(sourceZipPath: String, destUri: Uri) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val sourceFile = File(sourceZipPath)
                require(sourceFile.isFile) { "Exported source ZIP no longer exists on device." }
                context.contentResolver.openOutputStream(destUri)?.use { output ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                    }
                } ?: error("Unable to open destination ZIP stream.")
            }.onSuccess {
                _snackbarMessage.value = "Saved complete source ZIP successfully."
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Failed to export source ZIP."
            }
        }
    }

    fun getUploadKeyBackupInfo(): com.example.engine.signing.LocalSigningKeyManager.UploadKeyBackupInfo? =
        buildEngine.getUploadKeyBackupInfo()

    fun exportUploadKeystore(targetUri: Uri) {
        viewModelScope.launch {
            val ok = buildEngine.exportUploadKeystoreToUri(targetUri)
            _snackbarMessage.value = if (ok) {
                "Upload keystore (.jks) exported. Back up its password & alias securely!"
            } else {
                "Could not export upload keystore."
            }
        }
    }

    fun startAutoRepair(allowGeminiApi: Boolean) {
        if (_isBuilding.value || _isAutoRepairing.value) return
        viewModelScope.launch {
            _isAutoRepairing.value = true
            _autoRepairStatus.value = "Preparing safe project copy…"
            val apiKey = if (allowGeminiApi) {
                runCatching { apiKeyStore.loadApiKey() }.getOrNull()
            } else null
            if (allowGeminiApi && apiKey.isNullOrBlank()) {
                _isAutoRepairing.value = false
                _autoRepairStatus.value = ""
                _snackbarMessage.value = "Add your Gemini API key in Settings first."
                return@launch
            }
            val result = buildEngine.runAutoRepair(
                options = _buildOptions.value,
                allowGeminiApi = allowGeminiApi,
                geminiApiKey = apiKey,
                onStatus = { status -> _autoRepairStatus.value = status }
            )
            _isAutoRepairing.value = false
            _autoRepairStatus.value = ""
            result.onSuccess { session ->
                _lastRepairResult.value = session
                _snackbarMessage.value = session.stopReason
                if (session.succeeded) {
                    _pendingNavigateToResult.value = true
                }
            }.onFailure { err ->
                _snackbarMessage.value = "Auto-repair failed: ${err.message ?: err.javaClass.simpleName}"
            }
        }
    }

    fun exportFixedZipToUri(destUri: Uri) {
        val context = getApplication<Application>()
        val sourceFile = _lastRepairResult.value?.fixedZipFile ?: buildEngine.lastFixedZipFile
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                require(sourceFile.isFile) { "No repaired project ZIP available yet." }
                context.contentResolver.openOutputStream(destUri)?.use { output ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                    }
                } ?: error("Unable to open destination ZIP stream.")
            }.onSuccess {
                _snackbarMessage.value = "Saved fixed project ZIP successfully."
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Failed to export fixed ZIP."
            }
        }
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun currentBuildResult(): BuildResult? {
        return (uiState.value.pipeline.statusState as? BuildStatusState.Succeeded)?.result
    }

    override fun onCleared() {
        super.onCleared()
        apkInstaller.dispose()
    }
}
