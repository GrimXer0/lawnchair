package app.lawnchair.modepresets

import android.app.AutomaticZenRule
import android.content.Context
import android.os.IBinder
import android.provider.Settings
import android.service.notification.Condition
import android.util.Log
import com.android.launcher3.R
import com.hamondev.shevery.api.SheveryPrivilege
import java.lang.reflect.InvocationTargetException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Detects Android Modes (Settings -> Modes: Do Not Disturb, Bedtime, Driving, custom Modes)
 * through the system modes service (`contextual_mode` / `notification`) over Shevery-API.
 */
object SheveryModeDetector {

    private const val TAG = "SheveryModeDetector"
    private const val MODES_SERVICE = "contextual_mode"
    private const val MODES_MANAGER = "android.app.modes.IContextualModeManager"
    private const val NOTIFICATION_SERVICE = "notification"
    private const val NOTIFICATION_MANAGER = "android.app.INotificationManager"
    private const val IMPLICIT_RULE_PREFIX = "implicit_"
    const val SHEVERY_PERMISSION_REQUEST_CODE = 42071

    fun connectFast(context: Context): Boolean {
        return try {
            SheveryPrivilege.connectFast(context)
        } catch (t: Throwable) {
            Log.w(TAG, "SheveryPrivilege.connectFast failed", t)
            false
        }
    }

    fun getStatus(context: Context): SheveryStatus {
        return try {
            if (!SheveryPrivilege.pingBinder()) {
                connectFast(context)
            }
            if (!SheveryPrivilege.pingBinder()) {
                SheveryStatus.NOT_RUNNING
            } else if (!SheveryPrivilege.isGranted()) {
                SheveryStatus.PERMISSION_DENIED
            } else {
                SheveryStatus.READY
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to query Shevery status", t)
            SheveryStatus.NOT_RUNNING
        }
    }

    fun requestPermission(context: Context): Boolean {
        return try {
            if (!SheveryPrivilege.pingBinder()) {
                connectFast(context)
            }
            if (!SheveryPrivilege.pingBinder()) {
                false
            } else if (SheveryPrivilege.isGranted()) {
                true
            } else {
                SheveryPrivilege.requestPermission(SHEVERY_PERMISSION_REQUEST_CODE)
                true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to request Shevery permission", t)
            false
        }
    }

    suspend fun detectModes(context: Context): ModeDetectionSnapshot = withContext(Dispatchers.IO) {
        val zenModeSetting = readZenModeGlobal(context)
        val dndDisplayName = context.getString(R.string.mode_presets_mode_dnd_name)
        val status = getStatus(context)

        if (status != SheveryStatus.READY) {
            return@withContext fallbackSnapshot(zenModeSetting, dndDisplayName, "not_ready")
        }

        // Query system modes via IContextualModeManager (Android 16+) or INotificationManager (Android 15/fallback).
        try {
            val (rawRules, source) = invokeModesService("getAutomaticZenRules", emptyArray())
            val rules = parseZenRules<AutomaticZenRule>(rawRules)
                .filterKeys { !it.startsWith(IMPLICIT_RULE_PREFIX) }

            val automaticModes = rules.map { (id, rule) ->
                val name = rule.name?.toString()?.takeIf { it.isNotBlank() } ?: id
                val state = runCatching {
                    invokeModesService(
                        "getAutomaticZenRuleState",
                        arrayOf(String::class.java),
                        id,
                    ).first as? Int
                }.getOrNull()
                val isActive = rule.isEnabled && state == Condition.STATE_TRUE
                val modeTypeInt = runCatching {
                    AutomaticZenRule::class.java.getMethod("getType").invoke(rule) as? Int
                }.getOrNull() ?: -1
                val iconResId = runCatching {
                    AutomaticZenRule::class.java.getMethod("getIconResId").invoke(rule) as? Int
                }.getOrNull() ?: 0
                val iconPackage = packageOf(rule)
                val iconName = ModeIconResolver.iconName(context, iconPackage, iconResId)

                DetectedMode(
                    id = id,
                    name = name,
                    type = modeTypeInt.toString(),
                    modeTypeInt = modeTypeInt,
                    iconPackage = iconPackage,
                    iconName = iconName,
                    isActive = isActive,
                    isEnabled = rule.isEnabled,
                    isManualDnd = false,
                )
            }

            val manualDndActive = zenModeSetting != 0 && automaticModes.none { it.isActive }
            return@withContext buildSnapshot(
                automaticModes = automaticModes,
                manualRuleActive = manualDndActive,
                zenMode = zenModeSetting,
                dndDisplayName = dndDisplayName,
                source = source,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to query automatic zen rules via Shevery", t)
            return@withContext fallbackSnapshot(
                zenModeSetting,
                dndDisplayName,
                "error:${t.javaClass.simpleName}",
            )
        }
    }

    /**
     * Invokes a method on `contextual_mode` (`IContextualModeManager`) if available,
     * falling back to `notification` (`INotificationManager`), wrapped with Shevery's Binder proxy.
     */
    private fun invokeModesService(
        methodName: String,
        paramTypes: Array<Class<*>>,
        vararg args: Any?,
    ): Pair<Any?, String> {
        SheveryPrivilege.getSystemService(MODES_SERVICE)?.let { binder ->
            try {
                val res = invokeOnBinder(binder, MODES_MANAGER, methodName, paramTypes, *args)
                return res to MODES_SERVICE
            } catch (t: Throwable) {
                Log.d(TAG, "$MODES_SERVICE.$methodName failed (${t.javaClass.simpleName}), falling back to $NOTIFICATION_SERVICE")
            }
        }
        val notifBinder = requireNotNull(SheveryPrivilege.getSystemService(NOTIFICATION_SERVICE)) {
            "$NOTIFICATION_SERVICE service unavailable"
        }
        val res = invokeOnBinder(notifBinder, NOTIFICATION_MANAGER, methodName, paramTypes, *args)
        return res to NOTIFICATION_SERVICE
    }

    private fun invokeOnBinder(
        wrappedBinder: IBinder,
        managerClassName: String,
        methodName: String,
        paramTypes: Array<Class<*>>,
        vararg args: Any?,
    ): Any? {
        val manager = Class.forName("$managerClassName\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, wrappedBinder)!!
        val managerClass = Class.forName(managerClassName)
        val method = managerClass.methods.firstOrNull {
            it.name == methodName && it.parameterTypes.contentEquals(paramTypes)
        } ?: throw NoSuchMethodException(
            "$managerClassName.$methodName(${paramTypes.joinToString { it.simpleName }}) not found",
        )
        return try {
            method.invoke(manager, *args)
        } catch (e: InvocationTargetException) {
            throw (e.cause ?: e)
        }
    }

    /**
     * Parses `getAutomaticZenRules()` which returns a `Map<String, AutomaticZenRule>` on Android 15
     * and a `ParceledListSlice<AzrWithId>` on Android 16+.
     */
    @Suppress("UNCHECKED_CAST")
    internal fun <T> parseZenRules(result: Any?): Map<String, T> = when (result) {
        null -> emptyMap()
        is Map<*, *> -> result as Map<String, T>
        else -> {
            val list = result.javaClass.getMethod("getList").invoke(result) as List<Any>
            list.associate { item ->
                val cls = item.javaClass
                val id = cls.getDeclaredField("mId").apply { isAccessible = true }.get(item) as String
                val rule = cls.getDeclaredField("mRule").apply { isAccessible = true }.get(item) as T
                id to rule
            }
        }
    }

    private fun packageOf(rule: AutomaticZenRule): String? =
        runCatching {
            AutomaticZenRule::class.java.getMethod("getPackageName").invoke(rule) as? String
        }.getOrNull()
            ?: rule.owner?.packageName
            ?: rule.configurationActivity?.packageName

    private fun readZenModeGlobal(context: Context): Int {
        return try {
            Settings.Global.getInt(context.contentResolver, "zen_mode", 0)
        } catch (_: Throwable) {
            0
        }
    }

    private fun fallbackSnapshot(zenMode: Int, dndName: String, source: String): ModeDetectionSnapshot {
        return buildSnapshot(
            automaticModes = emptyList(),
            manualRuleActive = zenMode != 0,
            zenMode = zenMode,
            dndDisplayName = dndName,
            source = source,
        )
    }

    private fun buildSnapshot(
        automaticModes: List<DetectedMode>,
        manualRuleActive: Boolean,
        zenMode: Int,
        dndDisplayName: String,
        source: String,
    ): ModeDetectionSnapshot {
        val manualDndMode = DetectedMode(
            id = MANUAL_DND_MODE_ID,
            name = dndDisplayName,
            type = "MANUAL_DND",
            isActive = manualRuleActive,
            isEnabled = true,
            isManualDnd = true,
        )
        val sortedAuto = automaticModes.sortedWith(
            compareByDescending<DetectedMode> { it.isActive }.thenBy { it.name.lowercase() },
        )
        val allModes = sortedAuto + manualDndMode
        val activeIds = buildList {
            sortedAuto.filter { it.isActive }.forEach { add(it.id) }
            if (manualRuleActive) add(MANUAL_DND_MODE_ID)
        }
        return ModeDetectionSnapshot(
            activeModeIds = activeIds,
            allModes = allModes,
            zenMode = zenMode,
            source = source,
        )
    }
}
