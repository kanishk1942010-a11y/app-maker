package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.engine.build.ResultBundlePackager
import com.example.model.BuildArtifact
import com.example.ui.Zip2ApkViewModel
import com.example.ui.navigation.Routes
import com.example.ui.screens.CodeStudioScreen
import com.example.ui.screens.DiagnosticsScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.ResultScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.StudioFile
import com.example.ui.theme.Zip2ApkTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            Zip2ApkTheme {
                Zip2ApkApp()
            }
        }
    }
}

@Composable
fun Zip2ApkApp(
    viewModel: Zip2ApkViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val context = LocalContext.current

    var pendingExportArtifact by remember { mutableStateOf<BuildArtifact?>(null) }
    var pendingExportBundle by remember { mutableStateOf<com.example.model.BuildResult?>(null) }

    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.onZipSelected(uri)
        }
    }

    val iconPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.onCustomIconSelected(uri)
        }
    }

    var pendingKeystoreUri by remember { mutableStateOf<android.net.Uri?>(null) }

    val toolchainPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importToolchainPack(uri)
        }
    }

    val keystorePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            pendingKeystoreUri = uri
        }
    }

    val createArtifactLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")
    ) { destUri ->
        val artifact = pendingExportArtifact
        pendingExportArtifact = null
        if (destUri != null && artifact != null) {
            viewModel.exportArtifactToUri(artifact, destUri)
        }
    }

    val createAabLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { destUri ->
        val artifact = pendingExportArtifact
        pendingExportArtifact = null
        if (destUri != null && artifact != null) {
            viewModel.exportArtifactToUri(artifact, destUri)
        }
    }

    val createBundleZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { destUri ->
        val bundle = pendingExportBundle
        pendingExportBundle = null
        if (destUri != null && bundle != null) {
            viewModel.exportOutputsZipToUri(bundle, destUri)
        }
    }

    val createFixedZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { destUri ->
        if (destUri != null) {
            viewModel.exportFixedZipToUri(destUri)
        }
    }

    var pendingStudioSave by remember { mutableStateOf<Pair<String, List<StudioFile>>?>(null) }
    val createStudioZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { destUri ->
        val payload = pendingStudioSave
        pendingStudioSave = null
        if (destUri != null && payload != null) {
            viewModel.writeStudioProjectZip(payload.first, payload.second, destUri)
        }
    }

    val createUploadKeyLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { destUri ->
        if (destUri != null) {
            viewModel.exportUploadKeystore(destUri)
        }
    }

    var pendingCloudSourceZipPath by remember { mutableStateOf<String?>(null) }
    val createCloudSourceZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { destUri ->
        val srcPath = pendingCloudSourceZipPath
        pendingCloudSourceZipPath = null
        if (destUri != null && srcPath != null) {
            viewModel.exportCloudSourceZipToUri(srcPath, destUri)
        }
    }

    LaunchedEffect(uiState.pendingNavigateToResult) {
        if (uiState.pendingNavigateToResult) {
            viewModel.consumeResultNavigation()
            navController.navigate(Routes.ROUTE_RESULT) {
                launchSingleTop = true
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = Routes.ROUTE_HOME
    ) {
        composable(Routes.ROUTE_HOME) {
            HomeScreen(
                uiState = uiState,
                onSelectZipClick = {
                    zipPickerLauncher.launch(
                        arrayOf(
                            "application/zip",
                            "application/x-zip-compressed",
                            "application/octet-stream",
                            "*/*"
                        )
                    )
                },
                onClearZipClick = viewModel::clearSelectedZip,
                onStartApkClick = { viewModel.startApkBuild(allowOnlineDownload = false) },
                onCancelBuildClick = viewModel::cancelBuild,
                onOpenResultClick = {
                    navController.navigate(Routes.ROUTE_RESULT) {
                        launchSingleTop = true
                    }
                },
                onOpenDiagnosticsClick = {
                    viewModel.refreshDiagnostics()
                    navController.navigate(Routes.ROUTE_DIAGNOSTICS) {
                        launchSingleTop = true
                    }
                },
                onOpenSettingsClick = {
                    navController.navigate(Routes.ROUTE_SETTINGS) {
                        launchSingleTop = true
                    }
                },
                onOpenHistoryClick = {
                    viewModel.refreshHistory()
                    navController.navigate(Routes.ROUTE_HISTORY) {
                        launchSingleTop = true
                    }
                },
                onOpenStudioClick = {
                    navController.navigate(Routes.ROUTE_STUDIO) {
                        launchSingleTop = true
                    }
                },
                onOpenInspectorClick = {
                    navController.navigate(Routes.ROUTE_INSPECTOR) { launchSingleTop = true }
                },
                onUpdateUniversalConfig = viewModel::updateUniversalConfig,
                onPickCustomIconClick = {
                    iconPickerLauncher.launch(
                        androidx.activity.result.PickVisualMediaRequest(
                            ActivityResultContracts.PickVisualMedia.ImageOnly
                        )
                    )
                },
                onClearCustomIconClick = viewModel::clearCustomIcon,
                onUpdateBuildOptions = viewModel::updateBuildOptions,
                onImportCustomKeystoreClick = {
                    keystorePickerLauncher.launch(arrayOf("*/*"))
                },
                onRemoveCustomKeystoreClick = viewModel::clearCustomKeystore,
                pendingKeystoreUri = pendingKeystoreUri,
                onConfirmCustomKeystore = { uri, storePw, alias, keyPw ->
                    pendingKeystoreUri = null
                    viewModel.importCustomKeystore(uri, storePw, alias, keyPw)
                },
                onDismissCustomKeystoreDialog = { pendingKeystoreUri = null },
                onOpenInternetSettingsClick = {
                    runCatching {
                        context.startActivity(viewModel.createInternetSettingsIntent())
                    }.onFailure {
                        runCatching { context.startActivity(viewModel.createFallbackInternetSettingsIntent()) }
                    }
                },
                onRetryBuildWithInternetClick = viewModel::retryBuildWithInternet,
                onCancelInternetPromptClick = viewModel::dismissNeedsInternetPrompt,
                onStartAutoRepair = viewModel::startAutoRepair,
                onExportFixedZipClick = {
                    createFixedZipLauncher.launch("repaired-project-fixed.zip")
                },
                onCopyFullLogClick = { text ->
                    runCatching {
                        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("ZIP2APK Build Log", text))
                    }
                },
                onBuildRecoveryApkClick = {
                    viewModel.buildRecoveryApkOffline()
                },
                onQuickDownloadClick = { artifact ->
                    viewModel.saveArtifactToDownloads(
                        artifact = artifact,
                        onFallbackToPicker = {
                            pendingExportArtifact = artifact
                            if (artifact.variant == com.example.model.ArtifactVariant.RELEASE_AAB) {
                                createAabLauncher.launch(artifact.fileName)
                            } else {
                                createArtifactLauncher.launch(artifact.fileName)
                            }
                        }
                    )
                },
                onStartCloudBuildClick = { config ->
                    viewModel.startCloudGradleBuild(config)
                },
                onExportCloudSourceClick = { srcPath ->
                    pendingCloudSourceZipPath = srcPath
                    val name = java.io.File(srcPath).name.ifBlank { "complete-source.zip" }
                    createCloudSourceZipLauncher.launch(name)
                },
                onSnackbarDismissed = viewModel::clearSnackbar
            )
        }

        composable(Routes.ROUTE_RESULT) {
            ResultScreen(
                buildResult = viewModel.currentBuildResult(),
                installStatus = uiState.installStatus,
                onBackClick = { navController.popBackStack() },
                onInstallApk = { artifact ->
                    viewModel.installApk(artifact) { confirmIntent ->
                        runCatching { context.startActivity(confirmIntent) }
                    }
                },
                onOpenInstallSettings = {
                    runCatching { context.startActivity(viewModel.createUnknownAppSourcesIntent()) }
                },
                onLaunchInstalledApp = { packageName ->
                    viewModel.launchInstalledApp(packageName)
                },
                onSaveToDownloads = { artifact ->
                    viewModel.saveArtifactToDownloads(
                        artifact = artifact,
                        onFallbackToPicker = {
                            pendingExportArtifact = artifact
                            if (artifact.variant == com.example.model.ArtifactVariant.RELEASE_AAB) {
                                createAabLauncher.launch(artifact.fileName)
                            } else {
                                createArtifactLauncher.launch(artifact.fileName)
                            }
                        }
                    )
                },
                onDownloadArtifact = { artifact ->
                    pendingExportArtifact = artifact
                    if (artifact.variant == com.example.model.ArtifactVariant.RELEASE_AAB) {
                        createAabLauncher.launch(artifact.fileName)
                    } else {
                        createArtifactLauncher.launch(artifact.fileName)
                    }
                },
                onDownloadOutputsZip = { result ->
                    pendingExportBundle = result
                    createBundleZipLauncher.launch("${ResultBundlePackager.buildOutputsFolderName(result)}.zip")
                },
                onShareArtifact = { artifact ->
                    viewModel.buildShareIntent(artifact)?.let { shareIntent ->
                        runCatching {
                            context.startActivity(Intent.createChooser(shareIntent, "Share ${artifact.fileName}"))
                        }
                    }
                },
                onShareOutputsZip = { result ->
                    viewModel.buildShareOutputsZipIntent(result)?.let { shareIntent ->
                        runCatching {
                            context.startActivity(Intent.createChooser(shareIntent, "Share APK Outputs Folder ZIP"))
                        }
                    }
                },
                onBuildAgainClick = {
                    viewModel.resetForNewBuild()
                    navController.popBackStack(Routes.ROUTE_HOME, inclusive = false)
                },
                snackbarMessage = uiState.snackbarMessage,
                onSnackbarDismissed = viewModel::clearSnackbar
            )
        }

        composable(Routes.ROUTE_DIAGNOSTICS) {
            DiagnosticsScreen(
                assessment = uiState.pipeline.toolchainAssessment,
                isImporting = uiState.isImportingToolchain,
                onlineCacheStats = uiState.onlineCacheStats,
                onClearOnlineCacheClick = viewModel::clearOnlineCache,
                smokeTestReport = uiState.smokeTestReport,
                isRunningSmokeTest = uiState.isRunningSmokeTest,
                onRunSmokeTestClick = viewModel::runToolchainSmokeTest,
                onShareSmokeReportClick = {
                    viewModel.buildShareSmokeReportIntent()?.let { intent ->
                        runCatching {
                            context.startActivity(Intent.createChooser(intent, "Share smoke test report"))
                        }
                    }
                },
                onBackClick = { navController.popBackStack() },
                onImportToolchainClick = {
                    toolchainPickerLauncher.launch(
                        arrayOf(
                            "application/zip",
                            "application/x-zip-compressed",
                            "application/octet-stream",
                            "*/*"
                        )
                    )
                }
            )
        }

        composable(Routes.ROUTE_SETTINGS) {
            val backupInfo = remember(uiState.buildHistory.size, uiState.isBuilding) { viewModel.getUploadKeyBackupInfo() }
            SettingsScreen(
                maskedApiKey = uiState.maskedApiKey,
                onBackClick = { navController.popBackStack() },
                onSaveApiKey = viewModel::saveGeminiApiKey,
                onClearApiKey = viewModel::clearGeminiApiKey,
                maskedGitHubToken = uiState.maskedGitHubToken,
                onSaveGitHubToken = viewModel::saveGitHubToken,
                onClearGitHubToken = viewModel::clearGitHubToken,
                uploadKeyBackup = backupInfo,
                onExportUploadKey = {
                    createUploadKeyLauncher.launch("zip2apk-upload-key.jks")
                },
                onCopyUploadPassword = { pw ->
                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    val clip = android.content.ClipData.newPlainText("Upload Key Password", pw)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                        clip.description.extras = android.os.PersistableBundle().apply {
                            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                        }
                    }
                    cm.setPrimaryClip(clip)
                    android.widget.Toast.makeText(context, "Upload key password copied", android.widget.Toast.LENGTH_SHORT).show()
                }
            )
        }

        composable(Routes.ROUTE_HISTORY) {
            HistoryScreen(
                entries = uiState.buildHistory,
                onBackClick = { navController.popBackStack() },
                onInstallEntry = { entry ->
                    viewModel.installHistoryEntry(entry) { confirmIntent ->
                        runCatching { context.startActivity(confirmIntent) }
                    }
                },
                onDownloadEntry = { entry ->
                    viewModel.saveHistoryEntryToDownloads(
                        entry = entry,
                        onFallbackToPicker = {
                            val variant = if (entry.primaryArtifactName.endsWith(".aab", true)) {
                                com.example.model.ArtifactVariant.RELEASE_AAB
                            } else if (entry.variantLabel.contains("Debug", true)) {
                                com.example.model.ArtifactVariant.DEBUG_APK
                            } else {
                                com.example.model.ArtifactVariant.RELEASE_APK
                            }
                            pendingExportArtifact = BuildArtifact(
                                fileName = entry.primaryArtifactName,
                                filePath = entry.primaryArtifactPath,
                                sizeBytes = entry.sizeBytes,
                                sha256 = entry.sha256,
                                variant = variant,
                                isSigned = true,
                                signatureVerified = true,
                                signatureScheme = null
                            )
                            if (variant == com.example.model.ArtifactVariant.RELEASE_AAB) {
                                createAabLauncher.launch(entry.primaryArtifactName)
                            } else {
                                createArtifactLauncher.launch(entry.primaryArtifactName)
                            }
                        }
                    )
                },
                onShareEntry = { entry ->
                    viewModel.buildShareHistoryIntent(entry)?.let { shareIntent ->
                        runCatching {
                            context.startActivity(Intent.createChooser(shareIntent, "Share ${entry.primaryArtifactName}"))
                        }
                    }
                },
                onDeleteEntry = viewModel::deleteHistoryEntry,
                onClearAll = viewModel::clearBuildHistory,
                snackbarMessage = uiState.snackbarMessage,
                onSnackbarDismissed = viewModel::clearSnackbar
            )
        }

        composable(Routes.ROUTE_INSPECTOR) {
            com.example.ui.screens.InspectorScreen(onBackClick = { navController.popBackStack() })
        }
        composable(Routes.ROUTE_STUDIO) {
            CodeStudioScreen(
                isBuilding = uiState.isBuilding,
                onBackClick = { navController.popBackStack() },
                onBuildApk = { appName, pkgName, files ->
                    viewModel.buildFromStudioFiles(appName, pkgName, files) {
                        navController.popBackStack(Routes.ROUTE_HOME, inclusive = false)
                    }
                },
                onSaveZip = { appName, files ->
                    pendingStudioSave = appName to files
                    val safeName = appName.replace(Regex("""[^A-Za-z0-9._-]"""), "_").ifBlank { "studio_project" }
                    createStudioZipLauncher.launch("$safeName.zip")
                }
            )
        }
    }
}
