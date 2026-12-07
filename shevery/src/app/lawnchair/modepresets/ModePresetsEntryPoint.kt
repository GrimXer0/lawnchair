package app.lawnchair.modepresets

import android.content.Context
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.lawnchair.ui.preferences.components.controls.PreferenceCategory
import app.lawnchair.ui.preferences.navigation.ModePresets
import app.lawnchair.ui.preferences.navigation.PreferenceRootRoute
import com.android.launcher3.R
import dev.kdrag0n.monet.theme.ColorScheme

object ModePresetsEntryPoint {

    const val SHOW_UPSTREAM_BANNERS: Boolean = false

    fun startMonitoring(context: Context) {
        ModePresetManager.INSTANCE.get(context).startMonitoring()
    }

    @Composable
    fun DashboardCategory(
        currentRoute: PreferenceRootRoute,
        onNavigate: (PreferenceRootRoute) -> Unit,
    ) {
        PreferenceCategory(
            label = stringResource(R.string.mode_presets_label),
            description = stringResource(R.string.mode_presets_description),
            iconResource = R.drawable.ic_mode_presets,
            onNavigate = { onNavigate(ModePresets) },
            isSelected = currentRoute is ModePresets,
        )
    }

    @JvmStatic
    fun attachWidgetsBlur(sheet: ViewGroup, content: ViewGroup) {
        SurfaceBlurHelper.attachWidgetsBlur(sheet, content)
    }

    @JvmStatic
    fun attachHoldMenuBlur(popup: ViewGroup) {
        SurfaceBlurHelper.attachHoldMenuBlur(popup)
    }

    @JvmStatic
    fun shouldUseFoldingAppMenu(): Boolean = true

    @JvmStatic
    fun attachFoldingAppMenu(
        popup: ViewGroup,
        actionsContainer: ViewGroup?,
        shortcutsContainer: ViewGroup?,
    ) {
        FoldingAppMenuHelper.attach(popup, actionsContainer, shortcutsContainer)
    }

    @JvmStatic
    fun transformColorScheme(scheme: ColorScheme): ColorScheme = PixelRichColorScheme(scheme)

    @Composable
    fun Screen(modifier: Modifier = Modifier) {
        ModePresetsScreen(modifier = modifier)
    }
}
