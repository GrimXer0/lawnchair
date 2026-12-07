package app.lawnchair.modepresets

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.lawnchair.ui.preferences.LocalIsExpandedScreen
import app.lawnchair.ui.preferences.components.controls.MainSwitchPreference
import app.lawnchair.ui.preferences.components.layout.ClickableIcon
import app.lawnchair.ui.preferences.components.layout.PreferenceGroup
import app.lawnchair.ui.preferences.components.layout.PreferenceLayout
import app.lawnchair.ui.preferences.components.layout.PreferenceTemplate
import com.android.launcher3.R
import com.google.accompanist.drawablepainter.rememberDrawablePainter

@Composable
fun ModePresetsScreen(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val manager = remember(context) { ModePresetManager.INSTANCE.get(context) }
    val uiState by manager.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(manager) {
        manager.startMonitoring()
        manager.refreshModes(allowAutoSwitch = false)
    }

    var showPickModeDialog by remember { mutableStateOf(false) }
    var selectedPresetForActions by remember { mutableStateOf<ModePreset?>(null) }
    var deletingPreset by remember { mutableStateOf<ModePreset?>(null) }

    val config = uiState.config
    val presetsById = remember(config.presets) { config.presets.associateBy { it.id } }
    val modesById = remember(uiState.detectedModes) { uiState.detectedModes.associateBy { it.id } }
    val modeForPresetId = remember(config.modeMappings, modesById) {
        config.modeMappings.entries.associate { (modeId, presetId) -> presetId to modesById[modeId] }
    }
    val availableModesToAdd = remember(uiState.detectedModes, config.modeMappings) {
        uiState.detectedModes.filter { it.id !in config.modeMappings }
    }

    PreferenceLayout(
        label = stringResource(R.string.mode_presets_label),
        backArrowVisible = !LocalIsExpandedScreen.current,
        modifier = modifier,
        actions = {
            if (config.enabled) {
                ClickableIcon(
                    imageVector = Icons.Rounded.Add,
                    onClick = { showPickModeDialog = true },
                )
            }
            ClickableIcon(
                imageVector = Icons.Rounded.Refresh,
                onClick = { manager.refreshModes(allowAutoSwitch = false) },
            )
        },
    ) {
        // Shevery connection status
        PreferenceGroup(heading = stringResource(R.string.mode_presets_shevery_heading)) {
            SheveryStatusRow(
                status = uiState.sheveryStatus,
                detectedCount = uiState.detectedModes.size,
                detectionSource = uiState.detectionSource,
                onGrantClick = { manager.requestSheveryPermission() },
                onRefreshClick = { manager.refreshModes(allowAutoSwitch = false) },
            )
        }

        // Master enable switch
        MainSwitchPreference(
            checked = config.enabled,
            onCheckedChange = { manager.setEnabled(it) },
            label = stringResource(R.string.mode_presets_enable_label),
            description = stringResource(R.string.mode_presets_enable_description),
        ) {
            // Unified Mode Presets list (Default + one-tap added modes)
            PreferenceGroup(heading = stringResource(R.string.mode_presets_presets_heading)) {
                config.presets.forEach { preset ->
                    val isActive = preset.id == config.activePresetId
                    val linkedMode = modeForPresetId[preset.id]
                    val subtitle = when {
                        preset.isDefault -> stringResource(R.string.mode_presets_preset_default_summary)
                        linkedMode?.isActive == true -> stringResource(R.string.mode_presets_mode_active_now)
                        else -> stringResource(R.string.mode_presets_mode_auto_switch)
                    }

                    PreferenceTemplate(
                        title = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = preset.name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (isActive) {
                                    StatusBadge(text = stringResource(R.string.mode_presets_badge_active))
                                }
                                if (preset.includeWallpaper) {
                                    StatusBadge(
                                        text = stringResource(R.string.mode_presets_badge_wallpaper),
                                        isSecondary = true,
                                    )
                                }
                            }
                        },
                        description = { Text(text = subtitle) },
                        startWidget = {
                            ModeIconView(
                                mode = linkedMode,
                                isDefault = preset.isDefault,
                                tint = if (isActive) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        },
                        onClick = { selectedPresetForActions = preset },
                    )
                }

                PreferenceTemplate(
                    title = { Text(text = stringResource(R.string.mode_presets_add_mode_preset)) },
                    description = { Text(text = stringResource(R.string.mode_presets_add_mode_preset_description)) },
                    startWidget = {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = { showPickModeDialog = true },
                )
            }
        }
    }

    if (showPickModeDialog) {
        PickModeForPresetDialog(
            availableModes = availableModesToAdd,
            hasAnyDetectedModes = uiState.detectedModes.isNotEmpty(),
            onDismiss = { showPickModeDialog = false },
            onSelectMode = { mode, includeWallpaper ->
                manager.createPresetForMode(mode, includeWallpaper)
                showPickModeDialog = false
            },
        )
    }

    selectedPresetForActions?.let { preset ->
        val latestPreset = presetsById[preset.id] ?: preset
        val isActive = latestPreset.id == config.activePresetId
        PresetActionsDialog(
            preset = latestPreset,
            isActive = isActive,
            onDismiss = { selectedPresetForActions = null },
            onSwitch = {
                selectedPresetForActions = null
                manager.switchToPreset(latestPreset.id) {
                    Toast.makeText(context, R.string.mode_presets_switch_error, Toast.LENGTH_SHORT).show()
                }
            },
            onToggleWallpaper = { enabled ->
                manager.setPresetIncludeWallpaper(latestPreset.id, enabled)
            },
            onDelete = {
                selectedPresetForActions = null
                deletingPreset = latestPreset
            },
        )
    }

    deletingPreset?.let { preset ->
        AlertDialog(
            onDismissRequest = { deletingPreset = null },
            title = { Text(text = stringResource(R.string.mode_presets_delete_confirm_title, preset.name)) },
            text = { Text(text = stringResource(R.string.mode_presets_delete_confirm_text)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        manager.deletePreset(preset.id)
                        deletingPreset = null
                    },
                ) {
                    Text(
                        text = stringResource(R.string.mode_presets_delete_button),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingPreset = null }) {
                    Text(text = stringResource(android.R.string.cancel))
                }
            },
        )
    }

    if (uiState.isSwitching) {
        AlertDialog(
            onDismissRequest = {},
            text = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    Text(
                        text = stringResource(
                            R.string.mode_presets_switching,
                            uiState.switchingPresetName.orEmpty(),
                        ),
                    )
                }
            },
            confirmButton = {},
        )
    }
}

@Composable
private fun ModeIconView(
    mode: DetectedMode?,
    isDefault: Boolean,
    tint: androidx.compose.ui.graphics.Color,
) {
    val context = LocalContext.current
    if (isDefault || mode == null) {
        Icon(
            imageVector = Icons.Rounded.Layers,
            contentDescription = null,
            tint = tint,
        )
        return
    }
    val drawable = remember(mode.id, mode.iconPackage, mode.iconName, mode.modeTypeInt) {
        ModeIconResolver.resolveIcon(context, mode)
    }
    if (drawable != null) {
        Image(
            painter = rememberDrawablePainter(drawable = drawable),
            contentDescription = null,
            colorFilter = ColorFilter.tint(tint),
            modifier = Modifier.size(24.dp),
        )
    } else {
        Icon(
            imageVector = Icons.Rounded.Layers,
            contentDescription = null,
            tint = tint,
        )
    }
}

@Composable
private fun SheveryStatusRow(
    status: SheveryStatus,
    detectedCount: Int,
    detectionSource: String,
    onGrantClick: () -> Unit,
    onRefreshClick: () -> Unit,
) {
    when (status) {
        SheveryStatus.READY -> {
            val desc = buildString {
                append(stringResource(R.string.mode_presets_shevery_ready_desc))
                if (detectionSource.isNotBlank()) {
                    append(" ($detectedCount modes via $detectionSource)")
                }
            }
            PreferenceTemplate(
                title = { Text(text = stringResource(R.string.mode_presets_shevery_ready)) },
                description = { Text(text = desc) },
                startWidget = {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                },
                onClick = onRefreshClick,
            )
        }
        SheveryStatus.PERMISSION_DENIED -> {
            PreferenceTemplate(
                title = { Text(text = stringResource(R.string.mode_presets_shevery_permission_needed)) },
                description = { Text(text = stringResource(R.string.mode_presets_shevery_permission_needed_desc)) },
                startWidget = {
                    Icon(
                        imageVector = Icons.Rounded.LockOpen,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                    )
                },
                onClick = onGrantClick,
            )
        }
        SheveryStatus.NOT_RUNNING -> {
            PreferenceTemplate(
                title = { Text(text = stringResource(R.string.mode_presets_shevery_not_running)) },
                description = { Text(text = stringResource(R.string.mode_presets_shevery_not_running_desc)) },
                startWidget = {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                },
                onClick = onRefreshClick,
            )
        }
    }
}

@Composable
private fun StatusBadge(
    text: String,
    isSecondary: Boolean = false,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (isSecondary) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (isSecondary) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.onPrimaryContainer
            },
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun PickModeForPresetDialog(
    availableModes: List<DetectedMode>,
    hasAnyDetectedModes: Boolean,
    onDismiss: () -> Unit,
    onSelectMode: (mode: DetectedMode, includeWallpaper: Boolean) -> Unit,
) {
    var includeWallpaper by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.mode_presets_pick_mode_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (availableModes.isEmpty()) {
                    Text(
                        text = stringResource(
                            if (hasAnyDetectedModes) {
                                R.string.mode_presets_all_modes_added
                            } else {
                                R.string.mode_presets_modes_empty
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    availableModes.forEach { mode ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectMode(mode, includeWallpaper) }
                                .padding(vertical = 10.dp),
                        ) {
                            ModeIconView(
                                mode = mode,
                                isDefault = false,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = mode.name,
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (mode.isActive) {
                                StatusBadge(text = stringResource(R.string.mode_presets_mode_active_badge))
                            }
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { includeWallpaper = !includeWallpaper }
                            .padding(vertical = 4.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.mode_presets_include_wallpaper_label),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                text = stringResource(R.string.mode_presets_include_wallpaper_description),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = includeWallpaper,
                            onCheckedChange = { includeWallpaper = it },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.cancel))
            }
        },
    )
}

@Composable
private fun PresetActionsDialog(
    preset: ModePreset,
    isActive: Boolean,
    onDismiss: () -> Unit,
    onSwitch: () -> Unit,
    onToggleWallpaper: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = preset.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!isActive) {
                    Text(
                        text = stringResource(R.string.mode_presets_action_switch),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onSwitch)
                            .padding(vertical = 12.dp),
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleWallpaper(!preset.includeWallpaper) }
                        .padding(vertical = 8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.mode_presets_action_wallpaper),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = preset.includeWallpaper,
                        onCheckedChange = onToggleWallpaper,
                    )
                }
                if (!preset.isDefault && !isActive) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.mode_presets_action_delete),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onDelete)
                            .padding(vertical = 12.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.ok))
            }
        },
    )
}
