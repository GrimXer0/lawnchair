package app.lawnchair.modepresets

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import app.lawnchair.preferences2.PreferenceManager2
import app.lawnchair.util.MainThreadInitializedObject
import app.lawnchair.util.killLauncher
import app.lawnchair.util.restartLauncher
import com.android.launcher3.LauncherFiles
import com.hamondev.shevery.api.SheveryPrivilege
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Coordinates Android Mode detection via Shevery-API and full Lawnchair preset switching
 * (all settings + entire layout + optional per-preset wallpaper) with automatic save-on-switch.
 */
class ModePresetManager(private val context: Context) {

    private val appContext = context.applicationContext
    private val storage = ModePresetStorage(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val switchMutex = Mutex()
    private val monitoringStarted = AtomicBoolean(false)
    private val isRestoring = AtomicBoolean(false)
    @Volatile
    private var pendingAutoSaveJob: Job? = null

    private val _uiState = MutableStateFlow(
        storage.loadConfig().let { initialConfig ->
            ModePresetsUiState(
                sheveryStatus = SheveryStatus.NOT_RUNNING,
                config = initialConfig,
                detectedModes = initialConfig.knownModes,
            )
        },
    )
    val uiState: StateFlow<ModePresetsUiState> = _uiState.asStateFlow()

    private val binderReceivedListener = SheveryPrivilege.OnBinderReceivedListener {
        refreshModes(allowAutoSwitch = true)
    }

    private val binderDeadListener = SheveryPrivilege.OnBinderDeadListener {
        _uiState.update { it.copy(sheveryStatus = SheveryStatus.NOT_RUNNING) }
    }

    private val permissionResultListener =
        SheveryPrivilege.OnPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SheveryModeDetector.SHEVERY_PERMISSION_REQUEST_CODE) {
                val status = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    SheveryStatus.READY
                } else {
                    SheveryStatus.PERMISSION_DENIED
                }
                _uiState.update { it.copy(sheveryStatus = status) }
                if (status == SheveryStatus.READY) {
                    refreshModes(allowAutoSwitch = true)
                }
            }
        }

    private val zenContentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            refreshModes(allowAutoSwitch = true)
        }
    }

    private val zenBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            refreshModes(allowAutoSwitch = true)
        }
    }

    private val sharedPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        scheduleAutoSave()
    }

    private val activityLifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) {
            // Whenever the user leaves the launcher or closes Settings, ensure the active
            // preset snapshot is up to date on disk.
            scheduleAutoSave(delayMs = ACTIVITY_STOP_SAVE_DELAY_MS)
        }
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    fun startMonitoring() {
        if (!isMainProcess()) return
        if (!monitoringStarted.compareAndSet(false, true)) return

        try {
            SheveryPrivilege.addBinderReceivedListenerSticky(binderReceivedListener)
            SheveryPrivilege.addBinderDeadListener(binderDeadListener)
            SheveryPrivilege.addPermissionResultListener(permissionResultListener)
            SheveryModeDetector.connectFast(appContext)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to initialize Shevery listeners", t)
        }

        try {
            val cr = appContext.contentResolver
            cr.registerContentObserver(
                Settings.Global.getUriFor("zen_mode"),
                false,
                zenContentObserver,
            )
            cr.registerContentObserver(
                Settings.Global.getUriFor("zen_mode_config_etag"),
                false,
                zenContentObserver,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register zen ContentObserver", t)
        }

        try {
            val filter = IntentFilter().apply {
                addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
                addAction(NotificationManager.ACTION_CONSOLIDATED_NOTIFICATION_POLICY_CHANGED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    addAction(NotificationManager.ACTION_AUTOMATIC_ZEN_RULE_STATUS_CHANGED)
                }
            }
            ContextCompat.registerReceiver(
                appContext,
                zenBroadcastReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register zen BroadcastReceiver", t)
        }

        registerAutoSaveObservers()
        refreshModes(allowAutoSwitch = true)
    }

    private fun registerAutoSaveObservers() {
        try {
            val sp = appContext.getSharedPreferences(
                LauncherFiles.SHARED_PREFERENCES_KEY,
                Context.MODE_PRIVATE,
            )
            sp.registerOnSharedPreferenceChangeListener(sharedPrefsListener)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register SharedPreferences auto-save listener", t)
        }

        try {
            (appContext as? Application)?.registerActivityLifecycleCallbacks(activityLifecycleCallbacks)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register activity lifecycle auto-save callbacks", t)
        }

        scope.launch {
            try {
                PreferenceManager2.getInstance(appContext).preferencesDataStore.data
                    .drop(1)
                    .collect {
                        scheduleAutoSave()
                    }
            } catch (t: Throwable) {
                Log.w(TAG, "DataStore auto-save collector stopped", t)
            }
        }
    }

    /**
     * Schedules a debounced background snapshot of the currently active preset whenever
     * settings or layout change, skipped while a preset restore is in progress.
     */
    private fun scheduleAutoSave(delayMs: Long = AUTO_SAVE_DEBOUNCE_MS) {
        if (isRestoring.get()) return
        if (!_uiState.value.config.enabled) return
        pendingAutoSaveJob?.cancel()
        pendingAutoSaveJob = scope.launch {
            delay(delayMs)
            if (isRestoring.get()) return@launch
            switchMutex.withLock {
                if (isRestoring.get()) return@withLock
                val config = storage.loadConfig()
                if (!config.enabled) return@withLock
                val activePreset = config.presets.find { it.id == config.activePresetId } ?: return@withLock
                try {
                    storage.snapshotCurrentState(activePreset)
                    val updatedPresets = config.presets.map {
                        if (it.id == activePreset.id) {
                            it.copy(updatedAtMillis = System.currentTimeMillis())
                        } else {
                            it
                        }
                    }
                    val updated = config.copy(presets = updatedPresets)
                    storage.saveConfig(updated)
                    _uiState.update { it.copy(config = updated) }
                } catch (t: Throwable) {
                    Log.w(TAG, "Background auto-save failed for preset ${activePreset.id}", t)
                }
            }
        }
    }

    fun requestSheveryPermission(): Boolean {
        val requested = SheveryModeDetector.requestPermission(appContext)
        _uiState.update { it.copy(sheveryStatus = SheveryModeDetector.getStatus(appContext)) }
        if (requested && _uiState.value.sheveryStatus == SheveryStatus.READY) {
            refreshModes(allowAutoSwitch = true)
        }
        return requested
    }

    fun refreshModes(allowAutoSwitch: Boolean = false) {
        scope.launch {
            switchMutex.withLock {
                try {
                    val status = SheveryModeDetector.getStatus(appContext)
                    val snapshot = SheveryModeDetector.detectModes(appContext)

                    var config = storage.loadConfig()
                    val mergedModes = mergeKnownModes(config.knownModes, snapshot.allModes)
                    if (mergedModes != config.knownModes) {
                        config = config.copy(knownModes = mergedModes)
                        storage.saveConfig(config)
                    }

                    _uiState.update {
                        it.copy(
                            sheveryStatus = status,
                            config = config,
                            detectedModes = mergedModes,
                            activeModeIds = snapshot.activeModeIds,
                            detectionSource = snapshot.source,
                        )
                    }

                    if (allowAutoSwitch && config.enabled) {
                        val targetPresetId = resolveTargetPresetId(config, snapshot.activeModeIds)
                        val targetChanged = targetPresetId != config.lastDetectedTargetPresetId
                        if (targetChanged) {
                            config = config.copy(lastDetectedTargetPresetId = targetPresetId)
                            storage.saveConfig(config)
                            _uiState.update { it.copy(config = config) }

                            if (targetPresetId != config.activePresetId && storage.hasSnapshot(targetPresetId)) {
                                val triggeredMode = resolveActiveMappedMode(config, snapshot.activeModeIds, mergedModes)
                                performSwitchLocked(
                                    config = config,
                                    targetPresetId = targetPresetId,
                                    triggeredMode = triggeredMode,
                                    isManualSwitch = false,
                                )
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to refresh modes", t)
                }
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        scope.launch {
            switchMutex.withLock {
                var config = storage.loadConfig()
                if (enabled) {
                    val activePreset = config.presets.find { it.id == config.activePresetId }
                        ?: config.presets.first()
                    if (!storage.hasSnapshot(activePreset.id)) {
                        storage.snapshotCurrentState(activePreset)
                    }
                }
                config = config.copy(enabled = enabled)
                storage.saveConfig(config)
                _uiState.update { it.copy(config = config) }
            }
            if (enabled) {
                refreshModes(allowAutoSwitch = true)
            }
        }
    }

    fun setAutoSaveOnSwitch(autoSave: Boolean) {
        scope.launch {
            switchMutex.withLock {
                val config = storage.loadConfig().copy(autoSaveOnSwitch = autoSave)
                storage.saveConfig(config)
                _uiState.update { it.copy(config = config) }
            }
        }
    }

    fun createPresetForMode(mode: DetectedMode, includeWallpaper: Boolean) {
        scope.launch {
            switchMutex.withLock {
                var config = storage.loadConfig()
                // If this mode already has a preset, do nothing.
                if (config.modeMappings.containsKey(mode.id)) return@withLock

                val now = System.currentTimeMillis()
                val newPreset = ModePreset(
                    id = UUID.randomUUID().toString(),
                    name = mode.name,
                    includeWallpaper = includeWallpaper,
                    createdAtMillis = now,
                    updatedAtMillis = now,
                    isDefault = false,
                )
                val activePreset = config.presets.find { it.id == config.activePresetId }
                if (activePreset != null && !storage.hasSnapshot(activePreset.id)) {
                    storage.snapshotCurrentState(activePreset)
                }
                storage.snapshotCurrentState(newPreset)

                val updatedMappings = config.modeMappings.toMutableMap().apply {
                    put(mode.id, newPreset.id)
                }
                config = config.copy(
                    presets = config.presets + newPreset,
                    modeMappings = updatedMappings,
                )
                storage.saveConfig(config)
                _uiState.update { it.copy(config = config) }
            }
        }
    }

    fun createPreset(name: String, includeWallpaper: Boolean) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            switchMutex.withLock {
                var config = storage.loadConfig()
                val now = System.currentTimeMillis()
                val newPreset = ModePreset(
                    id = UUID.randomUUID().toString(),
                    name = trimmed,
                    includeWallpaper = includeWallpaper,
                    createdAtMillis = now,
                    updatedAtMillis = now,
                    isDefault = false,
                )
                // Ensure the active preset also has a snapshot before cloning current state.
                val activePreset = config.presets.find { it.id == config.activePresetId }
                if (activePreset != null && !storage.hasSnapshot(activePreset.id)) {
                    storage.snapshotCurrentState(activePreset)
                }
                storage.snapshotCurrentState(newPreset)

                config = config.copy(presets = config.presets + newPreset)
                storage.saveConfig(config)
                _uiState.update { it.copy(config = config) }
            }
        }
    }

    fun renamePreset(presetId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            switchMutex.withLock {
                val config = storage.loadConfig()
                val updatedPresets = config.presets.map { preset ->
                    if (preset.id == presetId) {
                        preset.copy(name = trimmed, updatedAtMillis = System.currentTimeMillis())
                    } else {
                        preset
                    }
                }
                val updated = config.copy(presets = updatedPresets)
                storage.saveConfig(updated)
                _uiState.update { it.copy(config = updated) }
            }
        }
    }

    fun setPresetIncludeWallpaper(presetId: String, includeWallpaper: Boolean) {
        scope.launch {
            switchMutex.withLock {
                val config = storage.loadConfig()
                val updatedPresets = config.presets.map { preset ->
                    if (preset.id == presetId) {
                        preset.copy(
                            includeWallpaper = includeWallpaper,
                            updatedAtMillis = System.currentTimeMillis(),
                        )
                    } else {
                        preset
                    }
                }
                val updated = config.copy(presets = updatedPresets)
                storage.saveConfig(updated)
                _uiState.update { it.copy(config = updated) }

                // If toggling wallpaper ON for the active preset, capture it immediately.
                if (includeWallpaper && presetId == updated.activePresetId) {
                    val activePreset = updatedPresets.find { it.id == presetId }
                    if (activePreset != null) {
                        storage.snapshotCurrentState(activePreset)
                    }
                }
            }
        }
    }

    fun saveCurrentToPreset(presetId: String, onDone: ((String) -> Unit)? = null) {
        scope.launch {
            var savedName: String? = null
            switchMutex.withLock {
                val config = storage.loadConfig()
                val preset = config.presets.find { it.id == presetId } ?: return@withLock
                storage.snapshotCurrentState(preset)
                val updatedPresets = config.presets.map {
                    if (it.id == presetId) it.copy(updatedAtMillis = System.currentTimeMillis()) else it
                }
                val updated = config.copy(presets = updatedPresets)
                storage.saveConfig(updated)
                _uiState.update { it.copy(config = updated) }
                savedName = preset.name
            }
            val name = savedName
            if (name != null && onDone != null) {
                withContext(Dispatchers.Main) {
                    onDone(name)
                }
            }
        }
    }

    fun assignModeToPreset(modeId: String, presetId: String?) {
        scope.launch {
            switchMutex.withLock {
                val config = storage.loadConfig()
                val updatedMappings = config.modeMappings.toMutableMap()
                if (presetId == null || presetId == DEFAULT_PRESET_ID) {
                    updatedMappings.remove(modeId)
                } else {
                    updatedMappings[modeId] = presetId
                }
                val updated = config.copy(modeMappings = updatedMappings)
                storage.saveConfig(updated)
                _uiState.update { it.copy(config = updated) }
            }
        }
    }

    fun deletePreset(presetId: String) {
        if (presetId == DEFAULT_PRESET_ID) return
        scope.launch {
            switchMutex.withLock {
                val config = storage.loadConfig()
                if (config.activePresetId == presetId) return@withLock
                val updatedPresets = config.presets.filterNot { it.id == presetId }
                val updatedMappings = config.modeMappings.filterValues { it != presetId }
                val updated = config.copy(
                    presets = updatedPresets,
                    modeMappings = updatedMappings,
                )
                storage.saveConfig(updated)
                storage.deletePresetFiles(presetId)
                _uiState.update { it.copy(config = updated) }
            }
        }
    }

    fun switchToPreset(presetId: String, onError: (() -> Unit)? = null) {
        scope.launch {
            val success = switchMutex.withLock {
                val config = storage.loadConfig()
                if (presetId == config.activePresetId) return@withLock true
                performSwitchLocked(
                    config = config,
                    targetPresetId = presetId,
                    isManualSwitch = true,
                )
            }
            if (!success && onError != null) {
                withContext(Dispatchers.Main) {
                    onError()
                }
            }
        }
    }

    private suspend fun performSwitchLocked(
        config: ModePresetsConfig,
        targetPresetId: String,
        triggeredMode: DetectedMode? = null,
        isManualSwitch: Boolean,
    ): Boolean {
        val targetPreset = config.presets.find { it.id == targetPresetId } ?: return false
        val currentPreset = config.presets.find { it.id == config.activePresetId }

        _uiState.update {
            it.copy(isSwitching = true, switchingPresetName = targetPreset.name)
        }

        // If the user is currently on the home screen, pop the fullscreen blur + mode icon
        // animation so the layout & settings swap seamlessly behind it.
        val overlayHandle = if (!isManualSwitch) {
            ModeSwitchOverlay.showIfInLauncher(
                mode = triggeredMode,
                label = triggeredMode?.name ?: targetPreset.name,
            )
        } else {
            null
        }

        // Cancel any pending debounced auto-save so we perform one authoritative save right now.
        pendingAutoSaveJob?.cancel()
        pendingAutoSaveJob = null
        isRestoring.set(true)

        return try {
            // 1. Always auto-save current layout & settings into the outgoing preset before switching.
            // If saving the outgoing preset fails, abort the switch so edits are never lost.
            if (currentPreset != null) {
                storage.snapshotCurrentState(currentPreset)
            }

            // 2. Restore the target preset's layout, settings, and optional wallpaper.
            // Returns false when hot in-process switch succeeded (no process restart needed),
            // true when a legacy cold restore requires a process restart, or null on failure.
            val needsRestart = storage.restorePresetState(
                preset = targetPreset,
                deferActivityRecreate = overlayHandle != null,
            )
            if (needsRestart == null) {
                overlayHandle?.dismiss()
                _uiState.update { it.copy(isSwitching = false, switchingPresetName = null) }
                return false
            }

            // 3. Persist the new activePresetId.
            val updatedConfig = config.copy(
                activePresetId = targetPreset.id,
                presets = config.presets.map {
                    if (it.id == currentPreset?.id) {
                        it.copy(updatedAtMillis = System.currentTimeMillis())
                    } else {
                        it
                    }
                },
            )
            storage.saveConfig(updatedConfig)
            _uiState.update {
                it.copy(
                    config = updatedConfig,
                    isSwitching = false,
                    switchingPresetName = null,
                )
            }

            // 4. Dismiss the fullscreen blur + mode icon animation smoothly once loaded.
            overlayHandle?.dismiss()

            // 5. Only restart the process if a legacy cold restore was needed; hot switches
            // already updated SharedPreferences, DataStore, Room, and LauncherModel in-process!
            if (needsRestart) {
                withContext(Dispatchers.Main) {
                    if (isManualSwitch || isAppInForeground()) {
                        restartLauncher(appContext)
                    } else {
                        killLauncher()
                    }
                }
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to switch to preset ${targetPreset.id}", t)
            overlayHandle?.dismiss()
            _uiState.update { it.copy(isSwitching = false, switchingPresetName = null) }
            false
        } finally {
            isRestoring.set(false)
        }
    }

    private fun resolveActiveMappedMode(
        config: ModePresetsConfig,
        activeModeIds: List<String>,
        modes: List<DetectedMode>,
    ): DetectedMode? {
        for (modeId in activeModeIds) {
            val mappedPresetId = config.modeMappings[modeId]
            if (mappedPresetId != null && config.presets.any { it.id == mappedPresetId }) {
                return modes.firstOrNull { it.id == modeId }
            }
        }
        return null
    }

    private fun resolveTargetPresetId(
        config: ModePresetsConfig,
        activeModeIds: List<String>,
    ): String {
        for (modeId in activeModeIds) {
            val mappedPresetId = config.modeMappings[modeId]
            if (mappedPresetId != null && config.presets.any { it.id == mappedPresetId }) {
                return mappedPresetId
            }
        }
        return DEFAULT_PRESET_ID
    }

    private fun mergeKnownModes(
        existing: List<DetectedMode>,
        latest: List<DetectedMode>,
    ): List<DetectedMode> {
        val latestById = latest.associateBy { it.id }
        val result = mutableListOf<DetectedMode>()
        result.addAll(latest)
        for (old in existing) {
            if (old.id !in latestById) {
                result.add(old.copy(isActive = false))
            }
        }
        return result
    }

    private fun isMainProcess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName() == appContext.packageName
        } else {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.runningAppProcesses?.any {
                it.pid == Process.myPid() && it.processName == appContext.packageName
            } == true
        }
    }

    private fun isAppInForeground(): Boolean {
        return try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return false
            val myPid = Process.myPid()
            am.runningAppProcesses?.any { proc ->
                proc.pid == myPid &&
                    proc.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            } == true
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        private const val TAG = "ModePresetManager"
        private const val AUTO_SAVE_DEBOUNCE_MS = 1_500L
        private const val ACTIVITY_STOP_SAVE_DELAY_MS = 350L

        @JvmField
        val INSTANCE = MainThreadInitializedObject(::ModePresetManager)
    }
}
