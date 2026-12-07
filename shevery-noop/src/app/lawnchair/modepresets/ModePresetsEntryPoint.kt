package app.lawnchair.modepresets

import android.content.Context
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.lawnchair.ui.preferences.navigation.PreferenceRootRoute
import dev.kdrag0n.monet.theme.ColorScheme

object ModePresetsEntryPoint {

    const val SHOW_UPSTREAM_BANNERS: Boolean = true

    fun startMonitoring(context: Context) = Unit

    @Composable
    fun DashboardCategory(
        currentRoute: PreferenceRootRoute,
        onNavigate: (PreferenceRootRoute) -> Unit,
    ) = Unit

    @JvmStatic
    fun attachWidgetsBlur(sheet: ViewGroup, content: ViewGroup) = Unit

    @JvmStatic
    fun attachHoldMenuBlur(popup: ViewGroup) = Unit

    @JvmStatic
    fun shouldUseFoldingAppMenu(): Boolean = false

    @JvmStatic
    fun attachFoldingAppMenu(
        popup: ViewGroup,
        actionsContainer: ViewGroup?,
        shortcutsContainer: ViewGroup?,
    ) = Unit

    @JvmStatic
    fun transformColorScheme(scheme: ColorScheme): ColorScheme = scheme

    @Composable
    fun Screen(modifier: Modifier = Modifier) = Unit
}
