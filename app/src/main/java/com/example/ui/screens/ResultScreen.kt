package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.PaddingValues
import com.example.R
import com.example.engine.build.formatBytes
import com.example.model.BuildArtifact
import com.example.model.BuildResult
import com.example.ui.theme.LocalSemanticColors

import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import com.example.model.InstallStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResultScreen(
    buildResult: BuildResult?,
    installStatus: InstallStatus = InstallStatus.Idle,
    onBackClick: () -> Unit,
    onInstallApk: (BuildArtifact) -> Unit = {},
    onOpenInstallSettings: () -> Unit = {},
    onLaunchInstalledApp: (String) -> Unit = {},
    onSaveToDownloads: (BuildArtifact) -> Unit = {},
    onDownloadArtifact: (BuildArtifact) -> Unit,
    onDownloadOutputsZip: (BuildResult) -> Unit,
    onShareArtifact: (BuildArtifact) -> Unit,
    onShareOutputsZip: (BuildResult) -> Unit,
    onBuildAgainClick: () -> Unit,
    snackbarMessage: String? = null,
    onSnackbarDismissed: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val semantic = LocalSemanticColors.current
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(snackbarMessage) {
        if (!snackbarMessage.isNullOrBlank()) {
            snackbarHostState.showSnackbar(snackbarMessage)
            onSnackbarDismissed()
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.result_screen_title)) },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back_button)
                        )
                    }
                }
            )
        }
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
                if (buildResult == null || !buildResult.hasAnyOutput) {
                    Card(
                        shape = MaterialTheme.shapes.large,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "No Build Output Available",
                                style = MaterialTheme.typography.titleLarge
                            )
                            Text(
                                text = "Return to the Home screen and run a complete build first.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = onBuildAgainClick,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("build_again_button")
                            ) {
                                Text(stringResource(R.string.build_again))
                            }
                        }
                    }
                    return@Column
                }

                val primaryArtifact = buildResult.primaryArtifact!!
                val primaryApk = buildResult.primaryApk

                val isRecovery = buildResult.isRecoveryFallbackApk || buildResult.buildMode == com.example.model.BuildMode.DIAGNOSTIC_RECOVERY_APK
                val isCloud = buildResult.buildMode == com.example.model.BuildMode.CLOUD_GRADLE_BUILD
                val bannerBg = when {
                    isRecovery -> semantic.warningContainer.copy(alpha = 0.5f)
                    buildResult.buildMode == com.example.model.BuildMode.SOURCE_EXPORT_ONLY -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                    else -> semantic.successContainer.copy(alpha = 0.45f)
                }
                val bannerBorder = when {
                    isRecovery -> semantic.warning.copy(alpha = 0.75f)
                    buildResult.buildMode == com.example.model.BuildMode.SOURCE_EXPORT_ONLY -> MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                    else -> semantic.success.copy(alpha = 0.6f)
                }
                val bannerTint = when {
                    isRecovery -> semantic.warning
                    buildResult.buildMode == com.example.model.BuildMode.SOURCE_EXPORT_ONLY -> MaterialTheme.colorScheme.primary
                    else -> semantic.success
                }
                val bannerTitle = when {
                    isRecovery -> stringResource(R.string.build_mode_recovery_title)
                    isCloud -> stringResource(R.string.build_mode_cloud_title)
                    buildResult.buildMode == com.example.model.BuildMode.SOURCE_EXPORT_ONLY -> buildResult.buildMode.label
                    else -> stringResource(R.string.build_mode_local_title)
                }

                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = bannerBg,
                    border = BorderStroke(1.dp, bannerBorder),
                    modifier = Modifier.testTag("result_mode_banner")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Icon(
                            imageVector = if (isRecovery) Icons.Filled.WarningAmber else Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = bannerTint,
                            modifier = Modifier.size(36.dp)
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "[${buildResult.buildMode.label}]",
                                style = MaterialTheme.typography.labelSmall,
                                color = bannerTint,
                                modifier = Modifier.testTag("result_build_mode_badge")
                            )
                            Text(
                                text = bannerTitle,
                                style = MaterialTheme.typography.titleMedium,
                                color = bannerTint
                            )
                            Text(
                                text = "From ${buildResult.sourceZipName} in ${buildResult.buildDurationMs / 1000.0}s",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            buildResult.sessionId?.let { sid ->
                                Text(
                                    text = "Session: $sid (depth ${buildResult.buildDepth})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isCloud) {
                                buildResult.cloudRunId?.let { rid ->
                                    Text(
                                        text = "GitHub Actions Run #$rid" + (buildResult.cloudArtifactName?.let { " • $it" } ?: ""),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                buildResult.verifiedPackageName?.let { pkg ->
                                    Text(
                                        text = "Verified APK: $pkg v${buildResult.verifiedVersionName ?: "?"} (${buildResult.verifiedVersionCode ?: "?"})",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = bannerTint
                                    )
                                }
                            }
                        }
                    }
                }

                // Primary action buttons pinned directly under the status banner so users never have to scroll to find Install or Download.
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                    modifier = Modifier.testTag("result_quick_actions_card")
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Android,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(28.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = primaryArtifact.fileName,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.testTag("result_apk_filename")
                                )
                                Text(
                                    text = "Size: ${formatBytes(primaryArtifact.sizeBytes)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.testTag("result_apk_size")
                                )
                            }
                        }

                        Button(
                            onClick = { if (primaryApk != null) onInstallApk(primaryApk) },
                            enabled = primaryApk != null && primaryApk.isSigned && primaryApk.signatureVerified,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                                .testTag("install_apk_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.InstallMobile,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.install_apk))
                        }

                        if (primaryApk == null) {
                            Text(
                                text = stringResource(R.string.aab_cannot_install_directly),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Button(
                            onClick = { onSaveToDownloads(primaryArtifact) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                                .testTag("save_to_downloads_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Download,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "${stringResource(R.string.save_to_downloads)} (${formatBytes(primaryArtifact.sizeBytes)})",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = { onDownloadArtifact(primaryArtifact) },
                                contentPadding = PaddingValues(horizontal = 10.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("download_apk_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.save_as_file),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (primaryApk != null) {
                                OutlinedButton(
                                    onClick = { onShareArtifact(primaryApk) },
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("share_apk_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Share,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.share_apk),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        if (installStatus !is InstallStatus.Idle) {
                            InstallStatusCard(
                                installStatus = installStatus,
                                applicationId = buildResult.projectInfo.applicationId,
                                onOpenInstallSettings = onOpenInstallSettings,
                                onLaunchInstalledApp = onLaunchInstalledApp
                            )
                        }
                    }
                }

                if (buildResult.isRecoveryFallbackApk) {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = semantic.warningContainer.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, semantic.warning.copy(alpha = 0.7f)),
                        modifier = Modifier.testTag("recovery_apk_banner")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.WarningAmber,
                                contentDescription = null,
                                tint = semantic.warning,
                                modifier = Modifier.size(24.dp)
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.recovery_apk_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = semantic.warning
                                )
                                Text(
                                    text = stringResource(R.string.recovery_apk_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                buildResult.recoveryErrorSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                                    Text(
                                        text = summary,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                if (buildResult.autoFixNotes.isNotEmpty()) {
                    Card(
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.testTag("auto_fixes_card")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.AutoFixHigh,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = "${stringResource(R.string.auto_fixes_title)} (${buildResult.autoFixNotes.size})",
                                    style = MaterialTheme.typography.titleSmall
                                )
                            }
                            buildResult.autoFixNotes.take(12).forEach { note ->
                                Text(
                                    text = "• $note",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (buildResult.autoFixNotes.size > 12) {
                                Text(
                                    text = "• +${buildResult.autoFixNotes.size - 12} more fix(es) recorded in build log",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                Card(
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
                        Text(
                            text = "Signature & Artifact Details",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary
                        )

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.VerifiedUser,
                                contentDescription = null,
                                tint = semantic.success,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = primaryArtifact.signatureScheme ?: if (primaryArtifact.isSigned) {
                                    "Signed ${primaryArtifact.variant.label}"
                                } else {
                                    "Unsigned ${primaryArtifact.variant.label}"
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Text(
                            text = "Artifact SHA-256: ${primaryArtifact.sha256}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        primaryArtifact.signerSha256?.let { certSha ->
                            Text(
                                text = "Signer Cert SHA-256: $certSha",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        buildResult.outputFolderPath?.let { folderPath ->
                            Text(
                                text = "Output Folder: $folderPath",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        buildResult.logFilePath?.let { logPath ->
                            Text(
                                text = "Build Log: $logPath",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        buildResult.releaseDexFallbackWarning?.let { warn ->
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = semantic.warningContainer.copy(alpha = 0.45f),
                                border = BorderStroke(1.dp, semantic.warning.copy(alpha = 0.65f))
                            ) {
                                Text(
                                    text = warn,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = semantic.warning,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp)
                                )
                            }
                        }
                        buildResult.aabWarning?.let { warn ->
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = semantic.warningContainer.copy(alpha = 0.45f),
                                border = BorderStroke(1.dp, semantic.warning.copy(alpha = 0.65f))
                            ) {
                                Text(
                                    text = warn,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = semantic.warning,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp)
                                )
                            }
                        }
                        if (buildResult.playConsoleNotes.isNotEmpty()) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = semantic.warningContainer.copy(alpha = 0.35f),
                                border = BorderStroke(1.dp, semantic.warning.copy(alpha = 0.55f))
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = "Play Console Checks (${buildResult.playConsoleNotes.size})",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = semantic.warning
                                    )
                                    buildResult.playConsoleNotes.forEach { note ->
                                        Text(
                                            text = "• $note",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = semantic.warning
                                        )
                                    }
                                }
                            }
                        }
                        if (buildResult.versionSubstitutions.isNotEmpty() || buildResult.dependencyWarnings.isNotEmpty()) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = semantic.warningContainer.copy(alpha = 0.45f),
                                border = BorderStroke(1.dp, semantic.warning.copy(alpha = 0.65f))
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    if (buildResult.versionSubstitutions.isNotEmpty()) {
                                        Text(
                                            text = "Version Substitutions (${buildResult.versionSubstitutions.size}): " +
                                                buildResult.versionSubstitutions.take(4).joinToString("; "),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = semantic.warning
                                        )
                                    }
                                    buildResult.dependencyWarnings.forEach { warn ->
                                        Text(
                                            text = warn,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = semantic.warning
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                buildResult.debugApk?.let { debug ->
                    OutlinedButton(
                        onClick = { onDownloadArtifact(debug) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("download_debug_apk_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("${stringResource(R.string.download_debug_apk)} (${formatBytes(debug.sizeBytes)})")
                    }
                }

                buildResult.releaseApk?.let { release ->
                    OutlinedButton(
                        onClick = { onDownloadArtifact(release) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("download_release_apk_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("${stringResource(R.string.download_release_apk)} (${formatBytes(release.sizeBytes)})")
                    }
                }

                buildResult.releaseAab?.let { aab ->
                    OutlinedButton(
                        onClick = { onDownloadArtifact(aab) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("download_release_aab_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("${stringResource(R.string.download_release_aab)} (${formatBytes(aab.sizeBytes)})")
                    }
                    OutlinedButton(
                        onClick = { onShareArtifact(aab) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("share_release_aab_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Share,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("${stringResource(R.string.share_release_aab)} (${aab.fileName})")
                    }
                }

                Button(
                    onClick = { onDownloadOutputsZip(buildResult) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("download_bundle_zip_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Download,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.download_outputs_zip))
                }

                OutlinedButton(
                    onClick = { onShareOutputsZip(buildResult) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("share_outputs_zip_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Share,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.share_outputs_zip))
                }

                Button(
                    onClick = onBuildAgainClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("build_again_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.build_again))
                }
            }
        }
    }
}

@Composable
private fun InstallStatusCard(
    installStatus: InstallStatus,
    applicationId: String?,
    onOpenInstallSettings: () -> Unit,
    onLaunchInstalledApp: (String) -> Unit
) {
    val semantic = LocalSemanticColors.current
    val (title, body, tint) = when (installStatus) {
        is InstallStatus.Idle -> return
        is InstallStatus.PermissionRequired -> Triple(
            "Install Permission Required",
            installStatus.message,
            semantic.warning
        )
        is InstallStatus.Preparing -> Triple(
            "Preparing Installer Session",
            "Streaming ${installStatus.fileName} to Android PackageInstaller…",
            MaterialTheme.colorScheme.secondary
        )
        is InstallStatus.PendingUserConfirmation -> Triple(
            "Awaiting User Confirmation",
            "Confirm installation in the Android system dialog for ${installStatus.fileName}.",
            MaterialTheme.colorScheme.secondary
        )
        is InstallStatus.Succeeded -> Triple(
            "APK Installed",
            "Android confirmed installation of ${installStatus.fileName}.",
            semantic.success
        )
        is InstallStatus.Cancelled -> Triple(
            "Installation Cancelled",
            "Installation of ${installStatus.fileName} was cancelled.",
            semantic.warning
        )
        is InstallStatus.Failed -> Triple(
            "Installation Failed",
            installStatus.reason,
            MaterialTheme.colorScheme.error
        )
    }

    Card(
        modifier = Modifier.testTag("install_status_card"),
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, tint.copy(alpha = 0.6f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = title, style = MaterialTheme.typography.titleSmall, color = tint)
            Text(text = body, style = MaterialTheme.typography.bodySmall)
            if (installStatus is InstallStatus.PermissionRequired) {
                OutlinedButton(
                    onClick = onOpenInstallSettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("open_install_settings_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Settings,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.open_install_settings))
                }
            }
            if (installStatus is InstallStatus.Succeeded && !applicationId.isNullOrBlank()) {
                Button(
                    onClick = { onLaunchInstalledApp(applicationId) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("launch_installed_app_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.launch_installed_app))
                }
            }
        }
    }
}
