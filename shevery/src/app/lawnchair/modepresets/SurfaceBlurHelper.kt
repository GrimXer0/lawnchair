package app.lawnchair.modepresets

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.Log
import android.util.TypedValue
import android.view.SurfaceControl
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.graphics.ColorUtils
import app.lawnchair.LawnchairLauncher
import app.lawnchair.theme.color.tokens.ColorTokens
import com.android.launcher3.R
import com.android.launcher3.views.AbstractSlideInView
import com.android.systemui.shared.system.BlurUtils

/**
 * Adds Material You frosted-glass blur to the Widgets bottom sheet and the Home Screen
 * long-press hold menu (`OptionsPopupView`) when window blurs are supported.
 */
object SurfaceBlurHelper {

    private const val TAG = "SurfaceBlurHelper"
    private const val WIDGETS_MAX_BLUR_PX = 42f
    private const val POPUP_BLUR_RADIUS_PX = 84
    private const val POPUP_CORNER_RADIUS_DP = 28f
    private const val WIDGETS_TOP_CORNER_RADIUS_DP = 28f

    fun attachWidgetsBlur(sheet: ViewGroup, content: ViewGroup) {
        if (!BlurUtils.supportsBlursOnWindows()) return
        val context = sheet.context
        val launcher = LawnchairLauncher.instance ?: return

        // Translucent Material You frosted-glass background for the Widgets sheet.
        val sheetBg = createTranslucentSurfaceDrawable(
            context = context,
            alpha = 166, // ~65% translucent so blurred wallpaper tones bleed through smoothly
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

        // Soften inner search bar and tab/card surfaces to match the frosted glass aesthetic.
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
            if (kotlin.math.abs(progress - lastProgress) > 0.005f) {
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

    fun attachHoldMenuBlur(popup: ViewGroup) {
        if (!BlurUtils.supportsBlursOnWindows()) return
        val context = popup.context
        val cornerRadiusPx = dp(context, POPUP_CORNER_RADIUS_DP)

        // Apply a single seamless translucent Material You glass card to the popup container
        // so there are no opaque seams between the wallpaper carousel and menu items.
        val glassBg = createTranslucentSurfaceDrawable(
            context = context,
            alpha = 176, // ~69% translucent frosted Material You glass
            topCornerDp = POPUP_CORNER_RADIUS_DP,
            bottomCornerDp = POPUP_CORNER_RADIUS_DP,
        )
        popup.background = glassBg
        popup.clipToOutline = true
        popup.elevation = dp(context, 10f)

        // Strip opaque child item backgrounds while keeping touch feedback ripple.
        clearChildItemBackgrounds(popup)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return

        var blurLayer: SurfaceControl? = null
        val location = IntArray(2)
        val cropRect = Rect()

        fun ensureBlurLayer(): SurfaceControl? {
            if (blurLayer != null && blurLayer!!.isValid) return blurLayer
            val parentSurface = popup.viewRootImpl?.surfaceControl ?: return null
            if (!parentSurface.isValid) return null
            return try {
                SurfaceControl.Builder()
                    .setName("HoldMenuBlurLayer")
                    .setParent(parentSurface)
                    .setOpaque(false)
                    .setEffectLayer()
                    .build()
                    .also { blurLayer = it }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to create hold menu blur SurfaceControl", t)
                null
            }
        }

        val preDrawListener = ViewTreeObserver.OnPreDrawListener {
            val layer = ensureBlurLayer() ?: return@OnPreDrawListener true
            val parentSurface = popup.viewRootImpl?.surfaceControl ?: return@OnPreDrawListener true
            if (!layer.isValid || !parentSurface.isValid) return@OnPreDrawListener true

            val w = (popup.width * popup.scaleX).toInt()
            val h = (popup.height * popup.scaleY).toInt()
            if (w <= 0 || h <= 0) return@OnPreDrawListener true

            popup.getLocationInWindow(location)
            val radius = (POPUP_BLUR_RADIUS_PX * popup.alpha).toInt().coerceAtLeast(0)
            cropRect.set(0, 0, w, h)

            try {
                SurfaceControl.Transaction()
                    .setRelativeLayer(layer, parentSurface, -1)
                    .setPosition(layer, location[0].toFloat(), location[1].toFloat())
                    .setCrop(layer, cropRect)
                    .setCornerRadius(layer, cornerRadiusPx * popup.scaleX)
                    .setBackgroundBlurRadius(layer, radius)
                    .setAlpha(layer, popup.alpha)
                    .show(layer)
                    .apply()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to update hold menu blur SurfaceControl", t)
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
                blurLayer?.let { sc ->
                    try {
                        if (sc.isValid) {
                            SurfaceControl.Transaction().remove(sc).apply()
                        }
                        sc.release()
                    } catch (_: Throwable) {
                    }
                }
                blurLayer = null
            }
        }

        if (popup.isAttachedToWindow) {
            popup.viewTreeObserver.addOnPreDrawListener(preDrawListener)
        }
        popup.addOnAttachStateChangeListener(attachListener)
    }

    private fun styleWidgetsInnerSurfaces(sheet: ViewGroup) {
        val context = sheet.context
        val searchBg = ColorTokens.SearchboxHighlightBlur.resolveColor(context)
        sheet.findViewById<View>(R.id.widgets_search_bar)?.let { searchBar ->
            searchBar.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 28f)
                setColor(searchBg)
            }
        }
        sheet.findViewById<View>(R.id.widget_recommendations_container)?.let { recContainer ->
            recContainer.background = createTranslucentSurfaceDrawable(
                context = context,
                alpha = 96,
                topCornerDp = 24f,
                bottomCornerDp = 24f,
            )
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
            val targetDepth = initialDepth + (1f - initialDepth) * progress
            launcher.depthController.stateDepth.value = targetDepth

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val radius = WIDGETS_MAX_BLUR_PX * progress
                val effect = if (radius >= 1f) {
                    RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
                } else {
                    null
                }
                launcher.workspace?.setRenderEffect(effect)
                launcher.hotseat?.setRenderEffect(effect)
            }
        } catch (_: Throwable) {
        }
    }

    private fun clearWidgetsBackdropBlur(launcher: LawnchairLauncher, initialDepth: Float) {
        try {
            launcher.depthController.stateDepth.value = initialDepth
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                launcher.workspace?.setRenderEffect(null)
                launcher.hotseat?.setRenderEffect(null)
            }
        } catch (_: Throwable) {
        }
    }

    private fun createTranslucentSurfaceDrawable(
        context: Context,
        alpha: Int,
        topCornerDp: Float,
        bottomCornerDp: Float,
    ): GradientDrawable {
        val baseColor = try {
            ColorTokens.Surface.resolveColor(context)
        } catch (_: Throwable) {
            0xFF1C1B1F.toInt()
        }
        val topR = dp(context, topCornerDp)
        val botR = dp(context, bottomCornerDp)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(topR, topR, topR, topR, botR, botR, botR, botR)
            setColor(ColorUtils.setAlphaComponent(baseColor, alpha))
        }
    }

    private fun dp(context: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)
}
