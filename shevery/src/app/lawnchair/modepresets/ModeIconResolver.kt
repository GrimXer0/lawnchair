package app.lawnchair.modepresets

import android.annotation.SuppressLint
import android.app.AutomaticZenRule
import android.content.Context
import android.graphics.drawable.Drawable
import androidx.core.content.res.ResourcesCompat
import com.android.launcher3.R

/**
 * Resolves the icon drawable for an Android Mode (either from its owner package's `iconResId`
 * or from Android's platform `ic_zen_mode_type_*` drawables, falling back to `ic_mode_presets`).
 */
object ModeIconResolver {

    private const val FRAMEWORK = "android"
    private const val DEFAULT_TYPE_ICON = "ic_zen_mode_type_other"
    private const val DND_ICON = "ic_zen_mode_type_other"

    @SuppressLint("InlinedApi")
    private val typeIcons = mapOf(
        AutomaticZenRule.TYPE_SCHEDULE_TIME to "ic_zen_mode_type_schedule_time",
        AutomaticZenRule.TYPE_SCHEDULE_CALENDAR to "ic_zen_mode_type_schedule_calendar",
        AutomaticZenRule.TYPE_BEDTIME to "ic_zen_mode_type_bedtime",
        AutomaticZenRule.TYPE_DRIVING to "ic_zen_mode_type_driving",
        AutomaticZenRule.TYPE_IMMERSIVE to "ic_zen_mode_type_immersive",
        AutomaticZenRule.TYPE_THEATER to "ic_zen_mode_type_theater",
        AutomaticZenRule.TYPE_MANAGED to "ic_zen_mode_type_managed",
    )

    fun iconName(
        context: Context,
        packageName: String?,
        iconResId: Int,
    ): String? {
        if (packageName == null || iconResId == 0) return null
        return runCatching {
            resourcesContext(context, packageName).resources.getResourceEntryName(iconResId)
        }.getOrNull()
    }

    fun resolveIcon(context: Context, mode: DetectedMode?): Drawable? {
        if (mode == null) {
            return ResourcesCompat.getDrawable(context.resources, R.drawable.ic_mode_presets, context.theme)
        }
        if (mode.iconPackage != null && mode.iconName != null) {
            loadDrawable(context, mode.iconPackage, mode.iconName)?.let { return it }
        }
        if (mode.isManualDnd) {
            loadDrawable(context, FRAMEWORK, "ic_zen_mode_on")?.let { return it }
            loadDrawable(context, FRAMEWORK, DND_ICON)?.let { return it }
        }
        val platformName = typeIcons[mode.modeTypeInt] ?: DEFAULT_TYPE_ICON
        loadDrawable(context, FRAMEWORK, platformName)?.let { return it }
        return ResourcesCompat.getDrawable(context.resources, R.drawable.ic_mode_presets, context.theme)
    }

    @SuppressLint("DiscouragedApi")
    private fun loadDrawable(
        context: Context,
        packageName: String,
        name: String,
    ): Drawable? = runCatching {
        val owner = resourcesContext(context, packageName)
        val id = owner.resources.getIdentifier(name, "drawable", packageName)
        if (id == 0) null else ResourcesCompat.getDrawable(owner.resources, id, owner.theme)
    }.getOrNull()

    private fun resourcesContext(context: Context, packageName: String): Context =
        if (packageName == FRAMEWORK) context else context.createPackageContext(packageName, 0)
}
