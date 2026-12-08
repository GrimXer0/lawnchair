package app.lawnchair.modepresets

import android.content.Context
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import app.lawnchair.LawnchairLauncher
import app.lawnchair.theme.color.tokens.ColorTokens
import com.android.launcher3.R
import com.android.launcher3.views.AbstractSlideInView
import com.android.systemui.shared.system.BlurUtils
import kotlin.math.abs
import kotlin.math.max

/**
 * Adds Material You frosted-glass blur to the Widgets bottom sheet and the Home Screen
 * long-press hold menu (`OptionsPopupView`).
 */
object SurfaceBlurHelper {

    private const val POPUP_CORNER_RADIUS_DP = 28f
    private const val WIDGETS_TOP_CORNER_RADIUS_DP = 28f
    private const val WIDGETS_SHEET_ALPHA = 142 // ~56% translucent Material You glass
    private const val WIDGETS_CARD_ALPHA = 98 // ~38% translucent card over blurred sheet
    private const val HOLD_MENU_GLASS_ALPHA = 160 // ~63% bright frosted Material You glass
    private const val HOLD_MENU_STROKE_ALPHA = 42
    private const val HOLD_MENU_TARGET_DEPTH = 0.72f
    private const val HOLD_MENU_ICON_BLUR_MAX_PX = 28f

    fun attachWidgetsBlur(sheet: ViewGroup, content: ViewGroup) {
        if (!BlurUtils.supportsBlursOnWindows()) return
        val context = sheet.context
        val launcher = LawnchairLauncher.instance ?: return

        // Translucent Material You frosted-glass background for the Widgets sheet.
        val sheetBg = createTranslucentSurfaceDrawable(
            context = context,
            alpha = WIDGETS_SHEET_ALPHA,
            topCornerDp = WIDGETS_TOP_CORNER_RADIUS_DP,
            bottomCornerDp = 0f,
        )
        content.background = sheetBg
        if (sheet is AbstractSlideInView<*>) {
            runCatching {
                val field = AbstractSlideInView::class.java.getDeclaredField("mContentBackground")
                field.isAccessible = true
                field.set(sheet, sheetBg.constantState?.newDrawable()?.mutate() ?: sheetBg)
            }
        }

        // Soften inner search bar, sticky containers, and list cards to frosted glass.
        sheet.post {
            styleWidgetsInnerSurfaces(sheet)
        }

        val initialDepth = runCatching { launcher.depthController.stateDepth.value }.getOrDefault(0f)
        var lastProgress = -1f

        val preDrawListener = ViewTreeObserver.OnPreDrawListener {
            val height = content.height
            val progress = if (height > 0) {
                (1f - (content.translationY / height.toFloat())).coerceIn(0f, 1f) * content.alpha
            } else {
                0f
            }
            if (abs(progress - lastProgress) > 0.005f) {
                lastProgress = progress
                applyWidgetsBackdropBlur(launcher, progress, initialDepth)
            }
            true
        }

        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.viewTreeObserver.addOnPreDrawListener(preDrawListener)
            }

            override fun onViewDetachedFromWindow(v: View) {
                v.viewTreeObserver.removeOnPreDrawListener(preDrawListener)
                v.removeOnAttachStateChangeListener(this)
                clearWidgetsBackdropBlur(launcher, initialDepth)
            }
        }

        if (sheet.isAttachedToWindow) {
            sheet.viewTreeObserver.addOnPreDrawListener(preDrawListener)
        }
        sheet.addOnAttachStateChangeListener(attachListener)
    }

    /**
     * Applies a bright, translucent Material You frosted-glass card to the Home Screen hold menu
     * (`OptionsPopupView`) and drives Launcher's native [DepthController] compositor blur so the
     * wallpaper and workspace behind it blur smoothly in real time without storage permissions.
     */
    fun attachHoldMenuBlur(popup: ViewGroup) {
        val context = popup.context
        val launcher = LawnchairLauncher.instance ?: return

        popup.background = createHoldMenuGlassDrawable(context)
        popup.clipToOutline = true
        popup.elevation = dp(context, 10f)
        clearChildItemBackgrounds(popup)

        if (!BlurUtils.supportsBlursOnWindows()) return

        val initialDepth = runCatching { launcher.depthController.stateDepth.value }.getOrDefault(0f)
        val peakDepth = max(initialDepth, HOLD_MENU_TARGET_DEPTH)
        var lastProgress = -1f

        val preDrawListener = ViewTreeObserver.OnPreDrawListener {
            val progress = popup.alpha.coerceIn(0f, 1f)
            if (abs(progress - lastProgress) > 0.005f) {
                lastProgress = progress
                try {
                    launcher.depthController.stateDepth.value =
                        initialDepth + (peakDepth - initialDepth) * progress
                } catch (_: Throwable) {
                }
            }
            // BaseDepthControllerImpl clears workspace/hotseat RenderEffect while on NORMAL state,
            // so re-apply the icon blur on depthBlurTargets after DepthController runs.
            applyWorkspaceIconBlur(launcher, HOLD_MENU_ICON_BLUR_MAX_PX * progress)
            true
        }

        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.viewTreeObserver.addOnPreDrawListener(preDrawListener)
            }

            override fun onViewDetachedFromWindow(v: View) {
                v.viewTreeObserver.removeOnPreDrawListener(preDrawListener)
                v.removeOnAttachStateChangeListener(this)
                clearWorkspaceIconBlur(launcher)
                try {
                    launcher.depthController.stateDepth.value = initialDepth
                } catch (_: Throwable) {
                }
            }
        }

        if (popup.isAttachedToWindow) {
            popup.viewTreeObserver.addOnPreDrawListener(preDrawListener)
        }
        popup.addOnAttachStateChangeListener(attachListener)
    }

    private fun applyWorkspaceIconBlur(launcher: LawnchairLauncher, blurPx: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            val effect = if (blurPx > 0.5f) {
                RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.DECAL)
            } else {
                null
            }
            launcher.depthBlurTargets.forEach { target ->
                target.setRenderEffect(effect)
            }
        } catch (_: Throwable) {
        }
    }

    private fun clearWorkspaceIconBlur(launcher: LawnchairLauncher) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            launcher.depthBlurTargets.forEach { target ->
                target.setRenderEffect(null)
                target.invalidate()
            }
        } catch (_: Throwable) {
        }
    }

    private fun createHoldMenuGlassDrawable(context: Context): GradientDrawable {
        val baseColor = try {
            ColorTokens.SurfaceContainerHighest.resolveColor(context)
        } catch (_: Throwable) {
            ColorTokens.Surface.resolveColor(context)
        }
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, POPUP_CORNER_RADIUS_DP)
            setColor(ColorUtils.setAlphaComponent(baseColor, HOLD_MENU_GLASS_ALPHA))
            setStroke(
                dp(context, 1f).toInt().coerceAtLeast(1),
                ColorUtils.setAlphaComponent(Color.WHITE, HOLD_MENU_STROKE_ALPHA),
            )
        }
    }

    private fun styleWidgetsInnerSurfaces(sheet: ViewGroup) {
        val context = sheet.context

        // Remove opaque solid backgrounds on sticky header / search container / tab bar
        // so the blurred wallpaper glows smoothly behind every chrome element.
        sheet.findViewById<View>(R.id.search_bar_container)?.apply {
            setBackgroundColor(Color.TRANSPARENT)
            elevation = 0f
        }
        sheet.findViewById<View>(R.id.search_and_recommendations_container)?.setBackgroundColor(Color.TRANSPARENT)
        sheet.findViewById<View>(R.id.tabs)?.setBackgroundColor(Color.TRANSPARENT)

        // Translucent frosted Material You search bar pill.
        val searchBg = ColorTokens.SearchboxHighlightBlur.resolveColor(context)
        sheet.findViewById<View>(R.id.widgets_search_bar)?.let { searchBar ->
            searchBar.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 28f)
                setColor(searchBg)
            }
        }

        // Translucent frosted card for recommendations (widgets inside stay 100% sharp).
        sheet.findViewById<View>(R.id.widget_recommendations_container)?.let { recContainer ->
            recContainer.background = createTranslucentCardDrawable(
                context = context,
                alpha = WIDGETS_CARD_ALPHA,
                cornerDp = 28f,
            )
        }

        // Make every app header row and widget table container in all RecyclerViews translucent
        // frosted glass while leaving the actual WidgetCell previews crisp and untouched.
        attachRecyclerViewGlassStyling(sheet)
    }

    private fun attachRecyclerViewGlassStyling(root: ViewGroup) {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i) ?: continue
            if (child is RecyclerView) {
                child.setBackgroundColor(Color.TRANSPARENT)
                for (j in 0 until child.childCount) {
                    applyFrostedBackgroundToWidgetListItem(child.getChildAt(j))
                }
                child.addOnChildAttachStateChangeListener(
                    object : RecyclerView.OnChildAttachStateChangeListener {
                        override fun onChildViewAttachedToWindow(view: View) {
                            applyFrostedBackgroundToWidgetListItem(view)
                            view.post { applyFrostedBackgroundToWidgetListItem(view) }
                        }

                        override fun onChildViewDetachedFromWindow(view: View) = Unit
                    },
                )
            } else if (child is ViewGroup) {
                attachRecyclerViewGlassStyling(child)
            }
        }
    }

    private fun applyFrostedBackgroundToWidgetListItem(view: View) {
        if (view.id == R.id.widgets_list_header || view.id == R.id.widgets_table) {
            val bg = view.background?.mutate()
            if (bg != null) {
                bg.alpha = WIDGETS_CARD_ALPHA
                view.background = bg
            } else {
                view.background = createTranslucentCardDrawable(
                    context = view.context,
                    alpha = WIDGETS_CARD_ALPHA,
                    cornerDp = 24f,
                )
            }
            view.elevation = 0f
        }
    }

    private fun clearChildItemBackgrounds(container: ViewGroup) {
        val rippleAttr = TypedValue()
        val hasRipple = container.context.theme.resolveAttribute(
            android.R.attr.selectableItemBackground,
            rippleAttr,
            true,
        )
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i) ?: continue
            if (child.id == R.id.wallpaper_container) {
                child.setBackgroundColor(Color.TRANSPARENT)
                child.elevation = 0f
            } else {
                if (hasRipple) {
                    child.setBackgroundResource(rippleAttr.resourceId)
                } else {
                    child.setBackgroundColor(Color.TRANSPARENT)
                }
                child.elevation = 0f
            }
        }
    }

    private fun applyWidgetsBackdropBlur(
        launcher: LawnchairLauncher,
        progress: Float,
        initialDepth: Float,
    ) {
        try {
            // Drive DepthController cleanly (which blurs both the live wallpaper and workspace
            // targets natively without fighting BaseDepthControllerImpl's own RenderEffect).
            val targetDepth = initialDepth + (1f - initialDepth) * progress
            launcher.depthController.stateDepth.value = targetDepth
        } catch (_: Throwable) {
        }
    }

    private fun clearWidgetsBackdropBlur(launcher: LawnchairLauncher, initialDepth: Float) {
        try {
            launcher.depthController.stateDepth.value = initialDepth
        } catch (_: Throwable) {
        }
    }

    private fun resolveMaterialYouTint(context: Context, alpha: Int): Int {
        val baseColor = try {
            ColorTokens.Surface.resolveColor(context)
        } catch (_: Throwable) {
            0xFF1C1B1F.toInt()
        }
        return ColorUtils.setAlphaComponent(baseColor, alpha)
    }

    private fun createTranslucentCardDrawable(
        context: Context,
        alpha: Int,
        cornerDp: Float,
    ): GradientDrawable {
        val baseColor = try {
            ColorTokens.SurfaceContainerHighest.resolveColor(context)
        } catch (_: Throwable) {
            ColorTokens.Surface.resolveColor(context)
        }
        val r = dp(context, cornerDp)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(ColorUtils.setAlphaComponent(baseColor, alpha))
        }
    }

    private fun createTranslucentSurfaceDrawable(
        context: Context,
        alpha: Int,
        topCornerDp: Float,
        bottomCornerDp: Float,
    ): GradientDrawable {
        val topR = dp(context, topCornerDp)
        val botR = dp(context, bottomCornerDp)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(topR, topR, topR, topR, botR, botR, botR, botR)
            setColor(resolveMaterialYouTint(context, alpha))
        }
    }

    private fun dp(context: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)
}
