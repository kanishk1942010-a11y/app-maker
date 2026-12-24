package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.ScreenOrientationOption
import com.example.model.UniversalAppConfig
import com.example.model.UniversalDetectedSummary
import com.example.model.UniversalInputKind

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UniversalConfigCard(
    detectedSummary: UniversalDetectedSummary,
    config: UniversalAppConfig,
    enabled: Boolean,
    onUpdateConfig: ((UniversalAppConfig) -> UniversalAppConfig) -> Unit,
    onPickCustomIconClick: () -> Unit,
    onClearCustomIconClick: () -> Unit
) {
    var expanded by remember(detectedSummary.kind) {
        mutableStateOf(detectedSummary.supportsCustomization && detectedSummary.kind != UniversalInputKind.ANDROID_GRADLE_ZIP)
    }

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = detectedSummary.kind.displayTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = detectedSummary.kind.badgeLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    if (detectedSummary.entryDetail.isNotBlank()) {
                        Text(
                            text = detectedSummary.entryDetail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (detectedSummary.supportsCustomization) {
                    TextButton(
                        onClick = { expanded = !expanded },
                        modifier = Modifier.testTag("toggle_universal_config_button")
                    ) {
                        Text(if (expanded) "Hide" else "Customize")
                        Icon(
                            imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            AnimatedVisibility(visible = expanded && detectedSummary.supportsCustomization) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = config.appName,
                        onValueChange = { value -> onUpdateConfig { it.copy(appName = value) } },
                        label = { Text(stringResource(R.string.app_name_field_label)) },
                        placeholder = { Text(detectedSummary.suggestedAppName) },
                        singleLine = true,
                        enabled = enabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("universal_app_name_input")
                    )

                    OutlinedTextField(
                        value = config.packageName,
                        onValueChange = { value -> onUpdateConfig { it.copy(packageName = value) } },
                        label = { Text(stringResource(R.string.package_name_field_label)) },
                        placeholder = { Text(detectedSummary.suggestedPackageName) },
                        singleLine = true,
                        enabled = enabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("universal_package_name_input")
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = config.versionName,
                            onValueChange = { value -> onUpdateConfig { it.copy(versionName = value) } },
                            label = { Text(stringResource(R.string.version_name_label)) },
                            singleLine = true,
                            enabled = enabled,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("universal_version_name_input")
                        )
                        OutlinedTextField(
                            value = config.versionCode.toString(),
                            onValueChange = { value ->
                                val parsed = value.filter { it.isDigit() }.toIntOrNull() ?: 1
                                onUpdateConfig { it.copy(versionCode = parsed.coerceAtLeast(1)) }
                            },
                            label = { Text(stringResource(R.string.version_code_label)) },
                            singleLine = true,
                            enabled = enabled,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("universal_version_code_input")
                        )
                    }

                    // Custom launcher icon picker row.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onPickCustomIconClick,
                            enabled = enabled,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("pick_custom_icon_button")
                        ) {
                            Icon(Icons.Filled.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(config.customIconDisplayName ?: stringResource(R.string.pick_custom_icon))
                        }
                        if (config.customIconUriString != null) {
                            IconButton(
                                onClick = onClearCustomIconClick,
                                enabled = enabled,
                                modifier = Modifier.testTag("clear_custom_icon_button")
                            ) {
                                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.clear_key_button))
                            }
                        }
                    }

                    Text(
                        text = stringResource(R.string.orientation_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        ScreenOrientationOption.entries.forEach { mode ->
                            FilterChip(
                                selected = config.orientation == mode,
                                enabled = enabled,
                                onClick = { onUpdateConfig { it.copy(orientation = mode) } },
                                label = { Text(mode.label) }
                            )
                        }
                    }

                    if (detectedSummary.kind.usesWebViewTemplate) {
                        Text(
                            text = stringResource(R.string.webview_options_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            FilterChip(
                                selected = config.enableJavaScript,
                                enabled = enabled,
                                onClick = { onUpdateConfig { it.copy(enableJavaScript = !it.enableJavaScript) } },
                                label = { Text("JavaScript") }
                            )
                            FilterChip(
                                selected = config.enableZoom,
                                enabled = enabled,
                                onClick = { onUpdateConfig { it.copy(enableZoom = !it.enableZoom) } },
                                label = { Text("Zoom") }
                            )
                            FilterChip(
                                selected = config.enableFullscreen,
                                enabled = enabled,
                                onClick = { onUpdateConfig { it.copy(enableFullscreen = !it.enableFullscreen) } },
                                label = { Text("Fullscreen") }
                            )
                            FilterChip(
                                selected = config.allowExternalLinks,
                                enabled = enabled,
                                onClick = { onUpdateConfig { it.copy(allowExternalLinks = !it.allowExternalLinks) } },
                                label = { Text("External Links") }
                            )
                            FilterChip(
                                selected = config.darkTheme,
                                enabled = enabled,
                                onClick = { onUpdateConfig { it.copy(darkTheme = !it.darkTheme) } },
                                label = { Text("Dark Theme") }
                            )
                        }
                    } else {
                        FilterChip(
                            selected = config.darkTheme,
                            enabled = enabled,
                            onClick = { onUpdateConfig { it.copy(darkTheme = !it.darkTheme) } },
                            label = { Text("Dark Theme") }
                        )
                    }

                    Text(
                        text = stringResource(R.string.permissions_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (detectedSummary.kind.usesWebViewTemplate) {
                            FilterChip(
                                selected = config.requestInternet,
                                enabled = enabled,
                                onClick = { onUpdateConfig { it.copy(requestInternet = !it.requestInternet) } },
                                label = { Text("Internet") }
                            )
                        }
                        FilterChip(
                            selected = config.requestCamera,
                            enabled = enabled,
                            onClick = { onUpdateConfig { it.copy(requestCamera = !it.requestCamera) } },
                            label = { Text("Camera") }
                        )
                        FilterChip(
                            selected = config.requestMicrophone,
                            enabled = enabled,
                            onClick = { onUpdateConfig { it.copy(requestMicrophone = !it.requestMicrophone) } },
                            label = { Text("Mic") }
                        )
                        FilterChip(
                            selected = config.requestLocation,
                            enabled = enabled,
                            onClick = { onUpdateConfig { it.copy(requestLocation = !it.requestLocation) } },
                            label = { Text("Location") }
                        )
                        FilterChip(
                            selected = config.requestVibrate,
                            enabled = enabled,
                            onClick = { onUpdateConfig { it.copy(requestVibrate = !it.requestVibrate) } },
                            label = { Text("Vibrate") }
                        )
                    }
                }
            }
        }
    }
}
