package app.lawnchair.modepresets

import kotlinx.serialization.Serializable

const val DEFAULT_PRESET_ID = "default"
const val MANUAL_DND_MODE_ID = "manual_dnd"

enum class SheveryStatus {
    NOT_RUNNING,
    PERMISSION_DENIED,
    READY,
}

@Serializable
data class DetectedMode(
    val id: String,
    val name: String,
    val type: String = "",
    val modeTypeInt: Int = -1,
    val iconPackage: String? = null,
    val iconName: String? = null,
    val isActive: Boolean = false,
    val isEnabled: Boolean = true,
    val isManualDnd: Boolean = false,
)

@Serializable
data class ModePreset(
    val id: String,
    val name: String,
    val includeWallpaper: Boolean = false,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val isDefault: Boolean = false,
)

@Serializable
data class ModePresetsConfig(
    val enabled: Boolean = false,
    val autoSaveOnSwitch: Boolean = true,
    val activePresetId: String = DEFAULT_PRESET_ID,
    val lastDetectedTargetPresetId: String = DEFAULT_PRESET_ID,
    val presets: List<ModePreset> = listOf(
        ModePreset(
            id = DEFAULT_PRESET_ID,
            name = "Default",
            includeWallpaper = false,
            isDefault = true,
        ),
    ),
    val modeMappings: Map<String, String> = emptyMap(),
    val knownModes: List<DetectedMode> = emptyList(),
)

data class ModeDetectionSnapshot(
    val activeModeIds: List<String>,
    val allModes: List<DetectedMode>,
    val zenMode: Int,
    val source: String = "",
)

data class ModePresetsUiState(
    val sheveryStatus: SheveryStatus = SheveryStatus.NOT_RUNNING,
    val config: ModePresetsConfig = ModePresetsConfig(),
    val detectedModes: List<DetectedMode> = emptyList(),
    val activeModeIds: List<String> = emptyList(),
    val detectionSource: String = "",
    val isSwitching: Boolean = false,
    val switchingPresetName: String? = null,
)
