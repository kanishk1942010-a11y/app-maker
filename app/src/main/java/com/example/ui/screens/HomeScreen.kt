package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Difference
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.engine.build.formatBytes
import com.example.model.BuildOptions
import com.example.model.BuildStatusState
import com.example.model.DetectedProjectInfo
import com.example.model.SelectedZipInfo
import com.example.model.StageProgress
import com.example.model.StageStatus
import com.example.ui.Zip2ApkUiState
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalSemanticColors

@Composable
fun HomeScreen(
    uiState: Zip2ApkUiState,
    onSelectZipClick: () -> Unit,
    onClearZipClick: () -> Unit,
    onStartApkClick: () -> Unit,
    onOpenResultClick: () -> Unit,
    onOpenDiagnosticsClick: () -> Unit,
    onSnackbarDismissed: () -> Unit,
    onUpdateBuildOptions: ((BuildOptions) -> BuildOptions) -> Unit = {},
    onImportCustomKeystoreClick: () -> Unit = {},
    onRemoveCustomKeystoreClick: () -> Unit = {},
    pendingKeystoreUri: android.net.Uri? = null,
    onConfirmCustomKeystore: (android.net.Uri, String, String?, String?) -> Unit = { _, _, _, _ -> },
    onDismissCustomKeystoreDialog: () -> Unit = {},
    onOpenInternetSettingsClick: () -> Unit = {},
    onRetryBuildWithInternetClick: () -> Unit = {},
    onCancelInternetPromptClick: () -> Unit = {},
    onCancelBuildClick: () -> Unit = {},
    onOpenSettingsClick: () -> Unit = {},
    onOpenHistoryClick: () -> Unit = {},
    onOpenStudioClick: () -> Unit = {},
    onOpenInspectorClick: () -> Unit = {},
    onUpdateUniversalConfig: ((com.example.model.UniversalAppConfig) -> com.example.model.UniversalAppConfig) -> Unit = {},
    onPickCustomIconClick: () -> Unit = {},
    onClearCustomIconClick: () -> Unit = {},
    onStartAutoRepair: (Boolean) -> Unit = {},
    onExportFixedZipClick: () -> Unit = {},
    onCopyFullLogClick: (String) -> Unit = {},
    onBuildRecoveryApkClick: () -> Unit = {},
    onQuickDownloadClick: (com.example.model.BuildArtifact) -> Unit = {},
    onStartCloudBuildClick: (com.example.model.CloudBuildConfig) -> Unit = {},
    onExportCloudSourceClick: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val snackbarHostState = remember { SnackbarHostState() }
    var dismissInternetDialog by remember { mutableStateOf(false) }
    var showRepairDialog by remember { mutableStateOf(false) }
    var showDiffDialog by remember { mutableStateOf(false) }

    LaunchedEffect(uiState.pipeline.statusState) {
        if (uiState.pipeline.statusState is BuildStatusState.NeedsInternet) {
            dismissInternetDialog = false
        }
    }

    LaunchedEffect(uiState.snackbarMessage) {
        val msg = uiState.snackbarMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            onSnackbarDismissed()
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                HeaderSection(
                    onOpenDiagnosticsClick = onOpenDiagnosticsClick,
                    onOpenSettingsClick = onOpenSettingsClick,
                    onOpenHistoryClick = onOpenHistoryClick,
                    onOpenStudioClick = onOpenStudioClick,
                    onOpenInspectorClick = onOpenInspectorClick
                )

                ZipSelectionCard(
                    selectedZip = uiState.selectedZip,
                    isBuilding = uiState.isBuilding,
                    onSelectZipClick = onSelectZipClick,
                    onClearZipClick = onClearZipClick
                )

                val detectedSummary = uiState.detectedSummary
                if (detectedSummary != null) {
                    UniversalConfigCard(
                        detectedSummary = detectedSummary,
                        config = uiState.buildOptions.universalAppConfig,
                        enabled = !uiState.isBuilding,
                        onUpdateConfig = onUpdateUniversalConfig,
                        onPickCustomIconClick = onPickCustomIconClick,
                        onClearCustomIconClick = onClearCustomIconClick
                    )
                }

                BuildOptionsCard(
                    options = uiState.buildOptions,
                    customKeystoreSummary = uiState.customKeystoreSummary,
                    enabled = !uiState.isBuilding,
                    onUpdateBuildOptions = onUpdateBuildOptions,
                    onImportCustomKeystoreClick = onImportCustomKeystoreClick,
                    onRemoveCustomKeystoreClick = onRemoveCustomKeystoreClick
                )

                StartApkButton(
                    enabled = uiState.selectedZip != null && !uiState.isBuilding,
                    isBuilding = uiState.isBuilding,
                    onClick = onStartApkClick
                )

                if (uiState.isBuilding) {
                    var elapsedSeconds by remember { mutableStateOf(0L) }
                    LaunchedEffect(uiState.isBuilding) {
                        elapsedSeconds = 0L
                        while (true) {
                            kotlinx.coroutines.delay(1000L)
                            elapsedSeconds++
                        }
                    }
                    val activeStageIndex = uiState.pipeline.stages.indexOfFirst { it.status == StageStatus.ACTIVE }
                    val activeStageNumber = if (activeStageIndex >= 0) activeStageIndex + 1 else 7
                    val sourceCount = (uiState.pipeline.detectedProject?.kotlinFileCount ?: 0) +
                        (uiState.pipeline.detectedProject?.javaFileCount ?: 0)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = com.example.engine.build.BuildLogDeduper.formatStageElapsedLabel(
                                stageNumber = activeStageNumber,
                                sourceCount = sourceCount,
                                elapsedSeconds = elapsedSeconds
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("build_elapsed_label")
                        )
                        OutlinedButton(
                            onClick = onCancelBuildClick,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("cancel_build_button")
                        ) {
                            Text(stringResource(R.string.cancel_action))
                        }
                    }
                }

                BuildProgressSection(
                    stages = uiState.pipeline.stages,
                    isBuilding = uiState.isBuilding
                )

                BuildStatusSection(
                    statusState = uiState.pipeline.statusState,
                    detectedProject = uiState.pipeline.detectedProject,
                    logs = uiState.pipeline.logs,
                    isAutoRepairing = uiState.isAutoRepairing,
                    autoRepairStatus = uiState.autoRepairStatus,
                    lastRepairResult = uiState.lastRepairResult,
                    onOpenDiagnosticsClick = onOpenDiagnosticsClick,
                    onOpenInternetSettingsClick = onOpenInternetSettingsClick,
                    onRetryBuildWithInternetClick = onRetryBuildWithInternetClick,
                    onCancelInternetPromptClick = onCancelInternetPromptClick,
                    onCopyFullLogClick = onCopyFullLogClick,
                    onOpenRepairDialog = { showRepairDialog = true },
                    onOpenDiffDialog = { showDiffDialog = true },
                    onExportFixedZipClick = onExportFixedZipClick,
                    canBuildRecoveryApk = uiState.selectedZip != null && !uiState.isBuilding,
                    onBuildRecoveryApkClick = onBuildRecoveryApkClick,
                    onStartCloudBuildClick = onStartCloudBuildClick,
                    onExportCloudSourceClick = onExportCloudSourceClick
                )

                ResultSummarySection(
                    statusState = uiState.pipeline.statusState,
                    onOpenResultClick = onOpenResultClick,
                    onQuickDownloadClick = onQuickDownloadClick
                )

                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    if (pendingKeystoreUri != null) {
        CustomKeystoreImportDialog(
            onConfirm = { storePw, alias, keyPw ->
                onConfirmCustomKeystore(pendingKeystoreUri, storePw, alias, keyPw)
            },
            onDismiss = onDismissCustomKeystoreDialog
        )
    }

    val netState = uiState.pipeline.statusState as? BuildStatusState.NeedsInternet
    if (netState != null && !dismissInternetDialog) {
        NeedsInternetDialog(
            state = netState,
            onOpenInternetSettings = onOpenInternetSettingsClick,
            onDownloadAndContinue = {
                dismissInternetDialog = true
                onRetryBuildWithInternetClick()
            },
            onDismissToCard = { dismissInternetDialog = true }
        )
    }

    if (showRepairDialog) {
        AutoRepairPermissionDialog(
            hasApiKey = uiState.maskedApiKey != null,
            onRuleBasedOnly = {
                showRepairDialog = false
                onStartAutoRepair(false)
            },
            onAllowGeminiAi = {
                showRepairDialog = false
                onStartAutoRepair(true)
            },
            onOpenSettings = {
                showRepairDialog = false
                onOpenSettingsClick()
            },
            onDismiss = { showRepairDialog = false }
        )
    }

    val diffResult = uiState.lastRepairResult
    if (showDiffDialog && diffResult != null) {
        RepairDiffDialog(
            result = diffResult,
            onExportFixedZip = {
                showDiffDialog = false
                onExportFixedZipClick()
            },
            onDismiss = { showDiffDialog = false }
        )
    }
}

@Composable
private fun HeaderSection(
    onOpenDiagnosticsClick: () -> Unit,
    onOpenSettingsClick: () -> Unit,
    onOpenHistoryClick: () -> Unit,
    onOpenStudioClick: () -> Unit,
    onOpenInspectorClick: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.img_zip2apk_logo_1797221947200),
                    contentDescription = stringResource(R.string.cd_app_logo),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(14.dp))
                )

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.app_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Security,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = stringResource(R.string.offline_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onOpenInspectorClick) {
                    Icon(Icons.Filled.Search, contentDescription = "Inspector", tint = MaterialTheme.colorScheme.primary)
                }
                IconButton(
                    onClick = onOpenStudioClick,
                    modifier = Modifier.testTag("studio_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Code,
                        contentDescription = stringResource(R.string.cd_studio_button),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                IconButton(
                    onClick = onOpenHistoryClick,
                    modifier = Modifier.testTag("history_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.History,
                        contentDescription = stringResource(R.string.cd_history_button),
                        tint = MaterialTheme.colorScheme.secondary
                    )
                }
                IconButton(
                    onClick = onOpenSettingsClick,
                    modifier = Modifier.testTag("settings_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Settings,
                        contentDescription = stringResource(R.string.cd_settings_button),
                        tint = MaterialTheme.colorScheme.secondary
                    )
                }
                IconButton(
                    onClick = onOpenDiagnosticsClick,
                    modifier = Modifier.testTag("diagnostics_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Memory,
                        contentDescription = stringResource(R.string.cd_diagnostics_button),
                        tint = MaterialTheme.colorScheme.secondary
                    )
                }
            }
        }
    }
}

@Composable
private fun ZipSelectionCard(
    selectedZip: SelectedZipInfo?,
    isBuilding: Boolean,
    onSelectZipClick: () -> Unit,
    onClearZipClick: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (selectedZip != null) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (selectedZip != null) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    modifier = Modifier.size(44.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.FolderZip,
                            contentDescription = null,
                            tint = if (selectedZip != null) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (selectedZip != null) "Selected Project ZIP" else "Android Kotlin Project Archive",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = selectedZip?.displayName ?: stringResource(R.string.no_zip_selected),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("selected_zip_filename")
                    )
                    if (selectedZip != null) {
                        Text(
                            text = if (selectedZip.sizeBytes > 0) {
                                "Archive size: ${formatBytes(selectedZip.sizeBytes)} • Kotlin / Java Gradle ZIP"
                            } else {
                                "Ready for local verification"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }

                if (selectedZip != null && !isBuilding) {
                    IconButton(
                        onClick = onClearZipClick,
                        modifier = Modifier.testTag("clear_zip_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.cd_clear_zip),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = onSelectZipClick,
                enabled = !isBuilding,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("select_zip_button"),
                shape = MaterialTheme.shapes.medium
            ) {
                Icon(
                    imageVector = Icons.Filled.FolderZip,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (selectedZip == null) {
                        stringResource(R.string.select_zip_file)
                    } else {
                        stringResource(R.string.change_zip_file)
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BuildOptionsCard(
    options: BuildOptions,
    customKeystoreSummary: com.example.engine.signing.LocalSigningKeyManager.CustomKeystoreSummary? = null,
    enabled: Boolean,
    onUpdateBuildOptions: ((BuildOptions) -> BuildOptions) -> Unit,
    onImportCustomKeystoreClick: () -> Unit = {},
    onRemoveCustomKeystoreClick: () -> Unit = {}
) {
    val selectedOutputCount = listOf(
        options.buildDebugApk,
        options.buildReleaseApk,
        options.buildReleaseAab
    ).count { it }

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.testTag("build_options_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.build_options_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = options.buildDebugApk,
                    onClick = {
                        if (!options.buildDebugApk || selectedOutputCount > 1) {
                            onUpdateBuildOptions { it.copy(buildDebugApk = !it.buildDebugApk) }
                        }
                    },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.option_debug_apk)) },
                    modifier = Modifier.testTag("option_debug_apk")
                )
                FilterChip(
                    selected = options.buildReleaseApk,
                    onClick = {
                        if (!options.buildReleaseApk || selectedOutputCount > 1) {
                            onUpdateBuildOptions { it.copy(buildReleaseApk = !it.buildReleaseApk) }
                        }
                    },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.option_release_apk)) },
                    modifier = Modifier.testTag("option_release_apk")
                )
                FilterChip(
                    selected = options.buildReleaseAab,
                    onClick = {
                        if (!options.buildReleaseAab || selectedOutputCount > 1) {
                            onUpdateBuildOptions { it.copy(buildReleaseAab = !it.buildReleaseAab) }
                        }
                    },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.option_release_aab)) },
                    modifier = Modifier.testTag("option_release_aab")
                )
                FilterChip(
                    selected = options.reuseSavedSigningKey,
                    onClick = {
                        onUpdateBuildOptions { it.copy(reuseSavedSigningKey = !it.reuseSavedSigningKey) }
                    },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.option_reuse_keystore)) },
                    modifier = Modifier.testTag("option_reuse_keystore")
                )
                FilterChip(
                    selected = options.enableR8Shrink,
                    onClick = {
                        onUpdateBuildOptions { it.copy(enableR8Shrink = !it.enableR8Shrink) }
                    },
                    enabled = enabled && (options.buildReleaseApk || options.buildReleaseAab),
                    label = { Text(stringResource(R.string.option_r8_shrink)) },
                    modifier = Modifier.testTag("option_r8_shrink")
                )
                FilterChip(
                    selected = options.shrinkDebugApk,
                    onClick = {
                        onUpdateBuildOptions { it.copy(shrinkDebugApk = !it.shrinkDebugApk) }
                    },
                    enabled = enabled && options.buildDebugApk,
                    label = { Text(stringResource(R.string.option_debug_r8_shrink)) },
                    modifier = Modifier.testTag("option_debug_r8_shrink")
                )
                FilterChip(
                    selected = options.autoFallbackApkOnError,
                    onClick = {
                        onUpdateBuildOptions { it.copy(autoFallbackApkOnError = !it.autoFallbackApkOnError) }
                    },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.option_auto_fallback_apk)) },
                    modifier = Modifier.testTag("option_auto_fallback_apk")
                )
            }
            Text(
                text = stringResource(R.string.build_options_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Text(
                text = stringResource(R.string.abi_filter_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val abiChoices = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = options.abiFilters.isEmpty(),
                    onClick = { onUpdateBuildOptions { it.copy(abiFilters = emptySet()) } },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.abi_universal)) },
                    modifier = Modifier.testTag("option_abi_universal")
                )
                abiChoices.forEach { abi ->
                    val isSelected = abi in options.abiFilters
                    FilterChip(
                        selected = isSelected,
                        onClick = {
                            onUpdateBuildOptions { current ->
                                val next = current.abiFilters.toMutableSet()
                                if (isSelected) next.remove(abi) else next.add(abi)
                                current.copy(abiFilters = next)
                            }
                        },
                        enabled = enabled,
                        label = { Text(abi) },
                        modifier = Modifier.testTag("option_abi_${abi.replace('-', '_')}")
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.custom_keystore_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (customKeystoreSummary != null) {
                            "${customKeystoreSummary.fileName} (${customKeystoreSummary.alias})"
                        } else {
                            "Auto-generated local signing key"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (customKeystoreSummary != null) {
                    TextButton(
                        onClick = onRemoveCustomKeystoreClick,
                        enabled = enabled,
                        modifier = Modifier.testTag("remove_custom_keystore_button")
                    ) {
                        Text(stringResource(R.string.remove_custom_keystore))
                    }
                }
            }
            OutlinedButton(
                onClick = onImportCustomKeystoreClick,
                enabled = enabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("import_custom_keystore_button"),
                shape = MaterialTheme.shapes.small
            ) {
                Icon(
                    imageVector = Icons.Filled.Security,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.import_custom_keystore))
            }
        }
    }
}

@Composable
private fun CustomKeystoreImportDialog(
    onConfirm: (storePassword: String, alias: String?, keyPassword: String?) -> Unit,
    onDismiss: () -> Unit
) {
    var storePassword by remember { mutableStateOf("") }
    var alias by remember { mutableStateOf("") }
    var keyPassword by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.import_custom_keystore)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = storePassword,
                    onValueChange = { storePassword = it },
                    label = { Text(stringResource(R.string.keystore_password_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("keystore_store_password_input")
                )
                OutlinedTextField(
                    value = alias,
                    onValueChange = { alias = it },
                    label = { Text(stringResource(R.string.key_alias_label)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("keystore_alias_input")
                )
                OutlinedTextField(
                    value = keyPassword,
                    onValueChange = { keyPassword = it },
                    label = { Text(stringResource(R.string.key_password_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("keystore_key_password_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(
                        storePassword,
                        alias.trim().takeIf { it.isNotEmpty() },
                        keyPassword.takeIf { it.isNotEmpty() }
                    )
                },
                enabled = storePassword.isNotEmpty(),
                modifier = Modifier.testTag("confirm_import_keystore_button")
            ) {
                Text(stringResource(R.string.import_action))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel_action))
            }
        }
    )
}

@Composable
private fun StartApkButton(
    enabled: Boolean,
    isBuilding: Boolean,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .testTag("start_apk_button"),
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        )
    ) {
        if (isBuilding) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.5.dp,
                color = MaterialTheme.colorScheme.onPrimary
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = stringResource(R.string.building_apk),
                style = MaterialTheme.typography.labelLarge
            )
        } else {
            Icon(
                imageVector = Icons.Filled.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.start_apk),
                style = MaterialTheme.typography.labelLarge
            )
        }
    }
}

@Composable
private fun BuildProgressSection(
    stages: List<StageProgress>,
    isBuilding: Boolean
) {
    val activeStage = stages.firstOrNull { it.status == StageStatus.ACTIVE }

    Card(
        modifier = Modifier.testTag("build_progress_section"),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Build,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.build_progress_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                val doneCount = stages.count { it.status == StageStatus.DONE }
                Text(
                    text = "$doneCount/${stages.size} stages",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (isBuilding && activeStage != null) {
                val fraction = activeStage.progressFraction
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

            stages.forEach { stageProgress ->
                StageRow(stageProgress = stageProgress)
            }
        }
    }
}

@Composable
private fun StageRow(stageProgress: StageProgress) {
    val semantic = LocalSemanticColors.current
    val iconTint by animateColorAsState(
        targetValue = when (stageProgress.status) {
            StageStatus.DONE -> semantic.success
            StageStatus.ACTIVE -> MaterialTheme.colorScheme.secondary
            StageStatus.BLOCKED -> semantic.warning
            StageStatus.FAILED -> MaterialTheme.colorScheme.error
            StageStatus.SKIPPED, StageStatus.PENDING -> MaterialTheme.colorScheme.outline
        },
        label = "stageTint"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp),
            contentAlignment = Alignment.Center
        ) {
            when (stageProgress.status) {
                StageStatus.ACTIVE -> CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = iconTint
                )
                StageStatus.DONE -> Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = "Completed",
                    tint = iconTint,
                    modifier = Modifier.size(18.dp)
                )
                StageStatus.BLOCKED -> Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = "Blocked",
                    tint = iconTint,
                    modifier = Modifier.size(18.dp)
                )
                StageStatus.FAILED -> Icon(
                    imageVector = Icons.Filled.Error,
                    contentDescription = "Failed",
                    tint = iconTint,
                    modifier = Modifier.size(18.dp)
                )
                StageStatus.SKIPPED, StageStatus.PENDING -> Icon(
                    imageVector = Icons.Outlined.RadioButtonUnchecked,
                    contentDescription = "Pending",
                    tint = iconTint,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${stageProgress.stage.order}. ${stageProgress.stage.label}",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (stageProgress.status == StageStatus.PENDING || stageProgress.status == StageStatus.SKIPPED) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
                val statusTag = when (stageProgress.status) {
                    StageStatus.PENDING -> null
                    StageStatus.SKIPPED -> "SKIPPED"
                    StageStatus.ACTIVE -> stageProgress.progressFraction?.let { "${(it * 100).toInt()}%" } ?: "RUNNING"
                    StageStatus.DONE -> "DONE"
                    StageStatus.BLOCKED -> "BLOCKED"
                    StageStatus.FAILED -> "FAILED"
                }
                if (statusTag != null) {
                    Text(
                        text = statusTag,
                        style = MaterialTheme.typography.labelSmall,
                        color = iconTint
                    )
                }
            }
            if (stageProgress.detail.isNotBlank()) {
                Text(
                    text = stageProgress.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BuildStatusSection(
    statusState: BuildStatusState,
    detectedProject: DetectedProjectInfo?,
    logs: List<String>,
    isAutoRepairing: Boolean = false,
    autoRepairStatus: String = "",
    lastRepairResult: com.example.engine.repair.AutoRepairCoordinator.RepairSessionResult? = null,
    onOpenDiagnosticsClick: () -> Unit,
    onOpenInternetSettingsClick: () -> Unit = {},
    onRetryBuildWithInternetClick: () -> Unit = {},
    onCancelInternetPromptClick: () -> Unit = {},
    onCopyFullLogClick: (String) -> Unit = {},
    onOpenRepairDialog: () -> Unit = {},
    onOpenDiffDialog: () -> Unit = {},
    onExportFixedZipClick: () -> Unit = {},
    canBuildRecoveryApk: Boolean = false,
    onBuildRecoveryApkClick: () -> Unit = {},
    onStartCloudBuildClick: (com.example.model.CloudBuildConfig) -> Unit = {},
    onExportCloudSourceClick: (String) -> Unit = {}
) {
    val semantic = LocalSemanticColors.current
    var showLogs by remember { mutableStateOf(false) }

    LaunchedEffect(statusState) {
        if (statusState is BuildStatusState.Failed || statusState is BuildStatusState.NeedsInternet) {
            showLogs = statusState is BuildStatusState.Failed
        }
    }

    val (borderColor, containerColor) = when (statusState) {
        is BuildStatusState.Idle -> MaterialTheme.colorScheme.outlineVariant to MaterialTheme.colorScheme.surface
        is BuildStatusState.Running -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f) to MaterialTheme.colorScheme.surface
        is BuildStatusState.Blocked -> semantic.warning.copy(alpha = 0.7f) to semantic.warningContainer.copy(alpha = 0.35f)
        is BuildStatusState.NeedsInternet -> MaterialTheme.colorScheme.primary.copy(alpha = 0.7f) to MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
        is BuildStatusState.CloudBuildPrepared -> MaterialTheme.colorScheme.primary.copy(alpha = 0.8f) to MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.26f)
        is BuildStatusState.Failed -> MaterialTheme.colorScheme.error.copy(alpha = 0.7f) to MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
        is BuildStatusState.Succeeded -> if (statusState.result.isRecoveryFallbackApk) {
            semantic.warning.copy(alpha = 0.75f) to semantic.warningContainer.copy(alpha = 0.35f)
        } else {
            semantic.success.copy(alpha = 0.7f) to semantic.successContainer.copy(alpha = 0.35f)
        }
    }

    Card(
        modifier = Modifier.testTag("build_status_section"),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = when (statusState) {
                            is BuildStatusState.Blocked -> Icons.Filled.Warning
                            is BuildStatusState.NeedsInternet -> if (statusState.isInternetCurrentlyOn) Icons.Filled.Wifi else Icons.Filled.WifiOff
                            is BuildStatusState.CloudBuildPrepared -> Icons.Filled.CloudDownload
                            is BuildStatusState.Failed -> Icons.Filled.Error
                            is BuildStatusState.Succeeded -> if (statusState.result.isRecoveryFallbackApk) Icons.Filled.Warning else Icons.Filled.CheckCircle
                            else -> Icons.Filled.Info
                        },
                        contentDescription = null,
                        tint = when (statusState) {
                            is BuildStatusState.Blocked -> semantic.warning
                            is BuildStatusState.NeedsInternet -> MaterialTheme.colorScheme.primary
                            is BuildStatusState.CloudBuildPrepared -> MaterialTheme.colorScheme.primary
                            is BuildStatusState.Failed -> MaterialTheme.colorScheme.error
                            is BuildStatusState.Succeeded -> if (statusState.result.isRecoveryFallbackApk) semantic.warning else semantic.success
                            else -> MaterialTheme.colorScheme.secondary
                        },
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.build_status_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                if (logs.isNotEmpty()) {
                    TextButton(
                        onClick = { showLogs = !showLogs },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Terminal,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (showLogs) "Hide Logs" else "Logs (${logs.size})")
                    }
                }
            }

            when (statusState) {
                is BuildStatusState.Idle -> {
                    Text(
                        text = stringResource(R.string.status_idle_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is BuildStatusState.Running -> {
                    Text(
                        text = statusState.statusHeadline,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                is BuildStatusState.Blocked -> {
                    Text(
                        text = statusState.headline,
                        style = MaterialTheme.typography.titleSmall,
                        color = semantic.warning
                    )
                    Text(
                        text = statusState.explanation,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    OutlinedButton(
                        onClick = onOpenDiagnosticsClick,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("open_diagnostics_button"),
                        shape = MaterialTheme.shapes.small
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Memory,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Inspect Local Toolchain & Install Guide")
                    }
                    if (canBuildRecoveryApk) {
                        Button(
                            onClick = onBuildRecoveryApkClick,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("build_recovery_apk_blocked_button"),
                            shape = MaterialTheme.shapes.small
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AutoFixHigh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.build_recovery_apk_button))
                        }
                    }
                }
                is BuildStatusState.NeedsInternet -> {
                    Text(
                        text = statusState.headline,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = statusState.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = semantic.terminalSurface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Missing libraries (${statusState.missingCoordinates.size}):",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            statusState.missingCoordinates.take(8).forEach { coord ->
                                Text(
                                    text = "• $coord",
                                    fontFamily = JetBrainsMonoFamily,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            if (statusState.missingCoordinates.size > 8) {
                                Text(
                                    text = "… and ${statusState.missingCoordinates.size - 8} more",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (statusState.failedDetails.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Download issues (${statusState.failedDetails.size}):",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                statusState.failedDetails.entries.take(4).forEach { (coord, reason) ->
                                    Text(
                                        text = "× $coord: $reason",
                                        fontFamily = JetBrainsMonoFamily,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.internet_cache_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onOpenInternetSettingsClick,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("open_internet_settings_button"),
                            shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(horizontal = 10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Wifi,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.open_internet_settings),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Button(
                            onClick = onRetryBuildWithInternetClick,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("download_continue_button"),
                            shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(horizontal = 10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CloudDownload,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.download_and_continue),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (canBuildRecoveryApk) {
                        OutlinedButton(
                            onClick = onBuildRecoveryApkClick,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("build_recovery_apk_offline_button"),
                            shape = MaterialTheme.shapes.small
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AutoFixHigh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.build_recovery_apk_button))
                        }
                    }
                    TextButton(
                        onClick = onCancelInternetPromptClick,
                        modifier = Modifier
                            .align(Alignment.End)
                            .height(48.dp)
                            .testTag("cancel_internet_button")
                    ) {
                        Text(stringResource(R.string.cancel_action))
                    }
                }
                is BuildStatusState.Failed -> {
                    val hindi = remember(statusState.stage, statusState.headline, statusState.errorMessage) {
                        if (statusState.reasonHindi.isNotBlank() && statusState.nextStepHindi.isNotBlank()) {
                            com.example.engine.build.HindiErrorFormatter.HindiErrorExplanation(
                                statusState.reasonHindi,
                                statusState.nextStepHindi
                            )
                        } else {
                            com.example.engine.build.HindiErrorFormatter.explain(
                                statusState.stage,
                                statusState.headline,
                                statusState.errorMessage
                            )
                        }
                    }
                    Text(
                        text = statusState.headline,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
                        modifier = Modifier.testTag("hindi_error_card")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "${stringResource(R.string.hindi_reason_label)} ${hindi.reasonHindi}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = "${stringResource(R.string.hindi_next_step_label)} ${hindi.nextStepHindi}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = semantic.terminalSurface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f))
                    ) {
                        Text(
                            text = statusState.errorMessage,
                            fontFamily = JetBrainsMonoFamily,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp)
                        )
                    }
                    if (isAutoRepairing) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text(
                                text = autoRepairStatus.ifBlank { "Running auto-repair…" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val combinedLog = statusState.fullLogText.ifBlank {
                                    logs.joinToString("\n").ifBlank { statusState.errorMessage }
                                }
                                onCopyFullLogClick(combinedLog)
                            },
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("copy_full_log_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.copy_full_log))
                        }
                        if (statusState.canAutoRepair && !isAutoRepairing) {
                            Button(
                                onClick = onOpenRepairDialog,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("auto_repair_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.AutoFixHigh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.auto_repair_button))
                            }
                        }
                        if (lastRepairResult != null && lastRepairResult.combinedDiff.isNotBlank()) {
                            OutlinedButton(
                                onClick = onOpenDiffDialog,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("view_diff_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Difference,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.view_diff_button))
                            }
                            if (lastRepairResult.fixedZipFile != null) {
                                OutlinedButton(
                                    onClick = onExportFixedZipClick,
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("export_fixed_zip_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.FolderZip,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.export_fixed_zip_button))
                                }
                            }
                        }
                        if (canBuildRecoveryApk && !isAutoRepairing) {
                            Button(
                                onClick = onBuildRecoveryApkClick,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("build_recovery_apk_failed_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.AutoFixHigh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.build_recovery_apk_button))
                            }
                        }
                    }
                    if (lastRepairResult != null && !lastRepairResult.succeeded) {
                        Text(
                            text = "Auto-Repair (${lastRepairResult.attemptsRun}/5): ${lastRepairResult.stopReason}",
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.warning
                        )
                    }
                    statusState.logFilePath?.let { path ->
                        Text(
                            text = "Full log saved: $path",
                            fontFamily = JetBrainsMonoFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                is BuildStatusState.CloudBuildPrepared -> {
                    var owner by remember(statusState.sessionContext.sessionId, statusState.cloudConfig.owner) {
                        mutableStateOf(statusState.cloudConfig.owner)
                    }
                    var repo by remember(statusState.sessionContext.sessionId, statusState.cloudConfig.repo) {
                        mutableStateOf(statusState.cloudConfig.repo)
                    }
                    var branch by remember(statusState.sessionContext.sessionId, statusState.cloudConfig.branch) {
                        mutableStateOf(statusState.cloudConfig.branch.ifBlank { "main" })
                    }
                    var workflow by remember(statusState.sessionContext.sessionId, statusState.cloudConfig.workflowFile) {
                        mutableStateOf(statusState.cloudConfig.workflowFile.ifBlank { "android-build.yml" })
                    }
                    var variant by remember(statusState.sessionContext.sessionId, statusState.cloudConfig.buildVariant) {
                        mutableStateOf(statusState.cloudConfig.buildVariant.ifBlank { "debug" })
                    }

                    InfoBadge(label = "CLOUD GRADLE BUILD • Session ${statusState.sessionContext.sessionId} (depth ${statusState.sessionContext.depth}/${statusState.sessionContext.maxDepth})")
                    Text(
                        text = statusState.headline,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("cloud_build_prepared_headline")
                    )
                    Text(
                        text = statusState.explanation,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Build Requirements Assessment",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = statusState.requirements.summary,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = "Wrapper: ${if (statusState.requirements.hasGradleWrapper) "Yes" else "No"} • " +
                                    "JDK: ${statusState.requirements.requiredJdkVersion ?: "default"} • " +
                                    "AGP: ${statusState.requirements.agpVersion ?: "n/a"} • " +
                                    "Kotlin: ${statusState.requirements.kotlinVersion ?: "n/a"} • " +
                                    "SDK: ${statusState.requirements.compileSdkRequired ?: "n/a"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (statusState.requirements.artPatchTasks.isNotEmpty()) {
                                Text(
                                    text = "ART patch tasks: ${statusState.requirements.artPatchTasks.joinToString(", ")}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = semantic.warning
                                )
                            }
                            if (statusState.requirements.desktopOnlyReasons.isNotEmpty()) {
                                statusState.requirements.desktopOnlyReasons.take(4).forEach { reason ->
                                    Text(
                                        text = "• $reason",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = owner,
                            onValueChange = { owner = it },
                            label = { Text(stringResource(R.string.cloud_build_owner_label)) },
                            singleLine = true,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("cloud_owner_input")
                        )
                        OutlinedTextField(
                            value = repo,
                            onValueChange = { repo = it },
                            label = { Text(stringResource(R.string.cloud_build_repo_label)) },
                            singleLine = true,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("cloud_repo_input")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = branch,
                            onValueChange = { branch = it },
                            label = { Text(stringResource(R.string.cloud_build_branch_label)) },
                            singleLine = true,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("cloud_branch_input")
                        )
                        OutlinedTextField(
                            value = workflow,
                            onValueChange = { workflow = it },
                            label = { Text(stringResource(R.string.cloud_build_workflow_label)) },
                            singleLine = true,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("cloud_workflow_input")
                        )
                    }

                    OutlinedTextField(
                        value = variant,
                        onValueChange = { variant = it },
                        label = { Text(stringResource(R.string.cloud_build_variant_label)) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("cloud_variant_input")
                    )

                    if (!statusState.hasGitHubToken) {
                        Text(
                            text = stringResource(R.string.cloud_build_token_missing_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.warning
                        )
                    }

                    statusState.cloudSnapshot?.let { snap ->
                        Text(
                            text = buildString {
                                append("Status: ${snap.status.ifBlank { "pending" }}")
                                snap.conclusion?.let { append(" ($it)") }
                                snap.runId?.let { append(" • Run #$it") }
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    statusState.cloudError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("cloud_build_error_text")
                        )
                    }

                    Button(
                        onClick = {
                            onStartCloudBuildClick(
                                com.example.model.CloudBuildConfig(
                                    owner = owner.trim(),
                                    repo = repo.trim(),
                                    branch = branch.trim().ifBlank { "main" },
                                    workflowFile = workflow.trim().ifBlank { "android-build.yml" },
                                    buildVariant = variant.trim().ifBlank { "debug" }
                                )
                            )
                        },
                        enabled = !statusState.isCloudRunning && statusState.hasGitHubToken && owner.isNotBlank() && repo.isNotBlank(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("start_cloud_build_button")
                    ) {
                        if (statusState.isCloudRunning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.cloud_build_running_label))
                        } else {
                            Icon(
                                imageVector = Icons.Filled.CloudDownload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.cloud_build_start_button))
                        }
                    }

                    statusState.exportedSourceZipPath?.let { path ->
                        OutlinedButton(
                            onClick = { onExportCloudSourceClick(path) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("export_cloud_source_zip_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.FolderZip,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "${stringResource(R.string.cloud_build_export_source_button)} (${formatBytes(statusState.exportedSourceZipSize)})",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        statusState.exportedSourceSha256?.let { sha ->
                            Text(
                                text = "Source ZIP SHA-256: ${sha.take(24)}… • Workflow: ${statusState.workflowFilePath}",
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (canBuildRecoveryApk && !statusState.isCloudRunning) {
                        TextButton(
                            onClick = onBuildRecoveryApkClick,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("cloud_fallback_recovery_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = null,
                                tint = semantic.warning,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.cloud_build_recovery_warning_button),
                                color = semantic.warning
                            )
                        }
                    }
                }
                is BuildStatusState.Succeeded -> {
                    val outputLabels = buildList {
                        if (statusState.result.debugApk != null) add("Debug APK")
                        if (statusState.result.releaseApk != null) add("Release APK")
                        if (statusState.result.releaseAab != null) add("Release AAB")
                    }.joinToString(", ")
                    val modeText = "[${statusState.result.buildMode.label}]"
                    Text(
                        text = if (statusState.result.isRecoveryFallbackApk) {
                            "$modeText Diagnostic Recovery APK created (NOT actual app): $outputLabels."
                        } else {
                            "$modeText Built and verified: $outputLabels."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (statusState.result.isRecoveryFallbackApk) semantic.warning else semantic.success
                    )
                    statusState.result.releaseDexFallbackWarning?.let { warn ->
                        Text(
                            text = "Warning: $warn",
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.warning
                        )
                    }
                    statusState.result.aabWarning?.let { warn ->
                        Text(
                            text = "AAB Warning: $warn",
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.warning
                        )
                    }
                    if (statusState.result.versionSubstitutions.isNotEmpty()) {
                        Text(
                            text = "Version substitutions (${statusState.result.versionSubstitutions.size}): " +
                                statusState.result.versionSubstitutions.take(3).joinToString("; ") +
                                if (statusState.result.versionSubstitutions.size > 3) " (+${statusState.result.versionSubstitutions.size - 3} more)" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.warning
                        )
                    }
                    if (statusState.result.dependencyWarnings.isNotEmpty()) {
                        statusState.result.dependencyWarnings.forEach { warn ->
                            Text(
                                text = "Note: $warn",
                                style = MaterialTheme.typography.bodySmall,
                                color = semantic.warning
                            )
                        }
                    }
                }
            }

            if (detectedProject != null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Text(
                    text = "Detected Project Inspector",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    InfoBadge(label = detectedProject.projectType.title)
                    detectedProject.applicationId?.let { InfoBadge(label = "ID: $it") }
                    detectedProject.compileSdk?.let { InfoBadge(label = "compileSdk $it") }
                    detectedProject.minSdk?.let { InfoBadge(label = "minSdk $it") }
                    InfoBadge(label = "${detectedProject.kotlinFileCount} .kt")
                    InfoBadge(label = "${detectedProject.javaFileCount} .java")
                    InfoBadge(label = "${detectedProject.xmlResourceCount} res XML")
                    if (detectedProject.usesCompose) {
                        InfoBadge(label = "Jetpack Compose")
                    }
                    val customBcCount = detectedProject.buildConfigFields.size +
                        detectedProject.debugBuildConfigFields.size +
                        detectedProject.releaseBuildConfigFields.size
                    if (customBcCount > 0) {
                        InfoBadge(label = "$customBcCount BuildConfig field(s)")
                    }
                    if (detectedProject.annotationProcessors.isNotEmpty()) {
                        InfoBadge(label = "KSP/kapt (${detectedProject.annotationProcessors.size})")
                    }
                    if (detectedProject.unsupportedLibraries.isNotEmpty()) {
                        InfoBadge(label = "Unbundled (${detectedProject.unsupportedLibraries.size})")
                    }
                }
                if (detectedProject.unsupportedLibraries.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        detectedProject.unsupportedLibraries.forEach { lib ->
                            val status = detectedProject.unbundledLibraryStatuses[lib] ?: "missing"
                            val tint = when (status) {
                                "bundled" -> semantic.success
                                "downloaded online" -> MaterialTheme.colorScheme.primary
                                else -> semantic.warning
                            }
                            Text(
                                text = "• $lib — $status",
                                style = MaterialTheme.typography.labelSmall,
                                color = tint
                            )
                        }
                    }
                }
            }

            AnimatedVisibility(visible = showLogs && logs.isNotEmpty()) {
                val deduped = remember(logs) { com.example.engine.build.BuildLogDeduper.dedupeLogs(logs) }
                var expandSubstitutions by remember { mutableStateOf(false) }
                val previewLogs = deduped.mainLines.takeLast(120)
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = semantic.terminalSurface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (deduped.substitutedVersionDetails.isNotEmpty()) {
                            OutlinedButton(
                                onClick = { expandSubstitutions = !expandSubstitutions },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("toggle_substituted_versions_button")
                            ) {
                                Text(
                                    text = if (expandSubstitutions) {
                                        "Hide ${deduped.substitutedCount} version substitution detail(s)"
                                    } else {
                                        deduped.summaryLine ?: "${deduped.substitutedCount} versions substituted"
                                    },
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            if (expandSubstitutions) {
                                deduped.substitutedVersionDetails.forEach { detail ->
                                    Text(
                                        text = detail,
                                        fontFamily = JetBrainsMonoFamily,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = semantic.warning
                                    )
                                }
                            }
                        }
                        if (deduped.mainLines.size > previewLogs.size) {
                            Text(
                                text = "Showing last ${previewLogs.size} of ${deduped.mainLines.size} lines (full log saved to file)",
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        previewLogs.forEach { line ->
                            Text(
                                text = line,
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = when {
                                    line.contains("ERROR", ignoreCase = true) || line.contains("[CRASH]") ->
                                        MaterialTheme.colorScheme.error
                                    line.contains("WARN", ignoreCase = true) ->
                                        semantic.warning
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoBadge(label: String) {
    AssistChip(
        onClick = {},
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall
            )
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Filled.Code,
                contentDescription = null,
                modifier = Modifier.size(14.dp)
            )
        }
    )
}

@Composable
private fun ResultSummarySection(
    statusState: BuildStatusState,
    onOpenResultClick: () -> Unit,
    onQuickDownloadClick: (com.example.model.BuildArtifact) -> Unit = {}
) {
    val result = (statusState as? BuildStatusState.Succeeded)?.result
    Card(
        modifier = Modifier.testTag("result_section"),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Description,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.result_section_title),
                    style = MaterialTheme.typography.titleMedium
                )
            }

            if (result != null && result.hasAnyOutput) {
                val primary = result.primaryArtifact!!
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .clickable { onOpenResultClick() }
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = primary.fileName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = buildString {
                                append("[${result.buildMode.badge}] ")
                                append(formatBytes(primary.sizeBytes))
                                append(" • ")
                                append(if (primary.isSigned) "Signed" else "Unsigned")
                                val count = listOfNotNull(result.debugApk, result.releaseApk, result.releaseAab).size
                                if (count > 1) append(" • $count outputs ready")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onQuickDownloadClick(primary) },
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("home_quick_download_button")
                    ) {
                        Text(
                            text = stringResource(R.string.save_to_downloads),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenResultClick,
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("open_result_button")
                    ) {
                        Text(
                            text = stringResource(R.string.view_last_result),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            } else {
                Text(
                    text = "No APK generated yet. Outputs appear here only after a real local compilation and signing run completes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun NeedsInternetDialog(
    state: BuildStatusState.NeedsInternet,
    onOpenInternetSettings: () -> Unit,
    onDownloadAndContinue: () -> Unit,
    onDismissToCard: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismissToCard,
        icon = {
            Icon(
                imageVector = if (state.isInternetCurrentlyOn) Icons.Filled.CloudDownload else Icons.Filled.WifiOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text(text = state.headline)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = state.message,
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = state.missingCoordinates.take(6).joinToString("\n") { "• $it" } +
                        if (state.missingCoordinates.size > 6) "\n… +${state.missingCoordinates.size - 6} more" else "",
                    fontFamily = JetBrainsMonoFamily,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(
                    onClick = onOpenInternetSettings,
                    modifier = Modifier.height(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Wifi,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.open_internet_settings))
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDownloadAndContinue,
                modifier = Modifier.height(48.dp)
            ) {
                Text(stringResource(R.string.download_and_continue))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismissToCard,
                modifier = Modifier.height(48.dp)
            ) {
                Text("Later")
            }
        }
    )
}

@Composable
private fun AutoRepairPermissionDialog(
    hasApiKey: Boolean,
    onRuleBasedOnly: () -> Unit,
    onAllowGeminiAi: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Filled.AutoFixHigh,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = { Text(stringResource(R.string.repair_permission_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Safe rule-based fixes run locally on a COPY of your project first (never deletes files or features). Max 5 attempts; stops immediately if the same error repeats.",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = if (hasApiKey) {
                        "If code errors remain, may we send the full error log and affected source files to the Gemini API using your encrypted key?"
                    } else {
                        "No Gemini API key saved yet. Add your key in Settings to enable AI fixes after rule-based repair."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            if (hasApiKey) {
                Button(
                    onClick = onAllowGeminiAi,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("repair_allow_gemini_button")
                ) {
                    Text(stringResource(R.string.repair_with_gemini_button))
                }
            } else {
                Button(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("repair_open_settings_button")
                ) {
                    Text(stringResource(R.string.settings_title))
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = onRuleBasedOnly,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("repair_rule_only_button")
                ) {
                    Text(stringResource(R.string.repair_rule_only_button))
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.height(48.dp)
                ) {
                    Text(stringResource(R.string.cancel_action))
                }
            }
        }
    )
}

@Composable
private fun RepairDiffDialog(
    result: com.example.engine.repair.AutoRepairCoordinator.RepairSessionResult,
    onExportFixedZip: () -> Unit,
    onDismiss: () -> Unit
) {
    val semantic = LocalSemanticColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.repair_diff_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Attempts: ${result.attemptsRun}/5 • ${result.stopReason}",
                    style = MaterialTheme.typography.bodySmall
                )
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = semantic.terminalSurface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp)
                    ) {
                        result.combinedDiff.lineSequence().take(300).forEach { line ->
                            Text(
                                text = line,
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = when {
                                    line.startsWith("+") && !line.startsWith("+++") -> semantic.success
                                    line.startsWith("-") && !line.startsWith("---") -> MaterialTheme.colorScheme.error
                                    line.startsWith("@@") -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (result.fixedZipFile != null) {
                Button(
                    onClick = onExportFixedZip,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("diff_export_fixed_zip_button")
                ) {
                    Text(stringResource(R.string.export_fixed_zip_button))
                }
            } else {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.height(48.dp)
                ) {
                    Text("Close")
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.height(48.dp)
            ) {
                Text("Close")
            }
        }
    )
}
