package app.lawnchair.modepresets

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.Log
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

    private const val TAG = "SurfaceBlurHelper"
    private const val WIDGETS_MAX_BLUR_PX = 52f
    private const val POPUP_CORNER_RADIUS_DP = 28f
    private const val WIDGETS_TOP_CORNER_RADIUS_DP = 28f
    private const val WIDGETS_SHEET_ALPHA = 142 // ~56% translucent Material You glass
    private const val WIDGETS_CARD_ALPHA = 98 // ~38% translucent card over blurred sheet
    private const val HOLD_MENU_GLASS_TINT_ALPHA = 166 // ~65% Material You tint over blurred backdrop
    private const val HOLD_MENU_FALLBACK_ALPHA = 235 // Fallback when live wallpaper cannot be sampled
    private const val BLUR_DOWNSCALE = 8
    private const val BLUR_RADIUS = 10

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
     * Renders a true frosted-glass backdrop clipped strictly to the Home Screen hold menu's
     * rounded card (sampling and blurring both the exact wallpaper slice and any workspace icons
     * behind the card, leaving the rest of the home screen sharp).
     */
    fun attachHoldMenuBlur(popup: ViewGroup) {
        val context = popup.context
        val cornerRadiusPx = dp(context, POPUP_CORNER_RADIUS_DP)

        // Start with a clean Material You card background so there is zero flash before layout.
        popup.background = createTranslucentSurfaceDrawable(
            context = context,
            alpha = HOLD_MENU_FALLBACK_ALPHA,
            topCornerDp = POPUP_CORNER_RADIUS_DP,
            bottomCornerDp = POPUP_CORNER_RADIUS_DP,
        )
        popup.clipToOutline = true
        popup.elevation = dp(context, 10f)
        clearChildItemBackgrounds(popup)

        var capturedBitmap: Bitmap? = null

        val preDrawListener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (popup.width <= 0 || popup.height <= 0) return true
                popup.viewTreeObserver.removeOnPreDrawListener(this)

                val blurred = captureAndBlurHoldMenuBackdrop(popup)
                if (blurred != null) {
                    capturedBitmap = blurred
                    val tintColor = resolveMaterialYouTint(context, HOLD_MENU_GLASS_TINT_ALPHA)
                    popup.background = FrostedBackdropDrawable(
                        bitmap = blurred,
                        tintColor = tintColor,
                        cornerRadiusPx = cornerRadiusPx,
                    )
                }
                return true
            }
        }

        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.viewTreeObserver.addOnPreDrawListener(preDrawListener)
            }

            override fun onViewDetachedFromWindow(v: View) {
                v.viewTreeObserver.removeOnPreDrawListener(preDrawListener)
                v.removeOnAttachStateChangeListener(this)
                popup.background = null
                capturedBitmap?.recycle()
                capturedBitmap = null
            }
        }

        if (popup.isAttachedToWindow) {
            popup.viewTreeObserver.addOnPreDrawListener(preDrawListener)
        }
        popup.addOnAttachStateChangeListener(attachListener)
    }

    @SuppressLint("MissingPermission")
    private fun captureAndBlurHoldMenuBackdrop(popup: ViewGroup): Bitmap? {
        val context = popup.context
        val launcher = LawnchairLauncher.instance ?: return null
        val popupW = popup.width
        val popupH = popup.height
        if (popupW <= 0 || popupH <= 0) return null

        val wm = WallpaperManager.getInstance(context)
        val wallpaperDrawable = try {
            wm.fastDrawable ?: wm.drawable
        } catch (t: Throwable) {
            Log.d(TAG, "Cannot sample wallpaper drawable for hold menu blur", t)
            null
        } ?: return null

        val smallW = (popupW / BLUR_DOWNSCALE).coerceAtLeast(16)
        val smallH = (popupH / BLUR_DOWNSCALE).coerceAtLeast(16)
        val scaleX = smallW.toFloat() / popupW.toFloat()
        val scaleY = smallH.toFloat() / popupH.toFloat()

        val popupLoc = IntArray(2)
        popup.getLocationOnScreen(popupLoc)
        val dm = context.resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels

        val bitmap = Bitmap.createBitmap(smallW, smallH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // 1. Draw the exact center-cropped screen wallpaper slice behind the popup.
        canvas.save()
        canvas.scale(scaleX, scaleY)
        canvas.translate(-popupLoc[0].toFloat(), -popupLoc[1].toFloat())
        val wpW = wallpaperDrawable.intrinsicWidth.takeIf { it > 0 } ?: screenW
        val wpH = wallpaperDrawable.intrinsicHeight.takeIf { it > 0 } ?: screenH
        val wpScale = max(screenW.toFloat() / wpW.toFloat(), screenH.toFloat() / wpH.toFloat())
        val drawW = (wpW * wpScale).toInt()
        val drawH = (wpH * wpScale).toInt()
        val drawLeft = (screenW - drawW) / 2
        val drawTop = (screenH - drawH) / 2
        wallpaperDrawable.setBounds(drawLeft, drawTop, drawLeft + drawW, drawTop + drawH)
        wallpaperDrawable.draw(canvas)
        canvas.restore()

        // 2. Composite any workspace & hotseat icons sitting behind the popup.
        drawViewSlice(canvas, launcher.workspace, popupLoc[0], popupLoc[1], scaleX, scaleY)
        drawViewSlice(canvas, launcher.hotseat, popupLoc[0], popupLoc[1], scaleX, scaleY)

        // 3. Apply a fast 3-pass separable box blur (smooth Gaussian approximation) on the tiny crop.
        boxBlurInPlace(bitmap, BLUR_RADIUS)
        return bitmap
    }

    private fun drawViewSlice(
        canvas: Canvas,
        view: View?,
        popupScreenX: Int,
        popupScreenY: Int,
        scaleX: Float,
        scaleY: Float,
    ) {
        if (view == null || view.visibility != View.VISIBLE) return
        val viewLoc = IntArray(2)
        view.getLocationOnScreen(viewLoc)
        canvas.save()
        canvas.scale(scaleX, scaleY)
        canvas.translate(
            (viewLoc[0] - popupScreenX).toFloat(),
            (viewLoc[1] - popupScreenY).toFloat(),
        )
        view.draw(canvas)
        canvas.restore()
    }

    private fun boxBlurInPlace(bitmap: Bitmap, radius: Int) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 2 || h < 2 || radius < 1) return
        val src = IntArray(w * h)
        val tmp = IntArray(w * h)
        bitmap.getPixels(src, 0, w, 0, 0, w, h)
        repeat(3) {
            boxBlurHorizontal(src, tmp, w, h, radius)
            boxBlurVertical(tmp, src, w, h, radius)
        }
        bitmap.setPixels(src, 0, w, 0, 0, w, h)
    }

    private fun boxBlurHorizontal(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val window = r * 2 + 1
        for (y in 0 until h) {
            val row = y * w
            var sr = 0
            var sg = 0
            var sb = 0
            for (i in -r..r) {
                val p = src[row + i.coerceIn(0, w - 1)]
                sr += (p ushr 16) and 0xFF
                sg += (p ushr 8) and 0xFF
                sb += p and 0xFF
            }
            for (x in 0 until w) {
                dst[row + x] = (0xFF shl 24) or ((sr / window) shl 16) or ((sg / window) shl 8) or (sb / window)
                val outP = src[row + (x - r).coerceIn(0, w - 1)]
                val inP = src[row + (x + r + 1).coerceIn(0, w - 1)]
                sr += ((inP ushr 16) and 0xFF) - ((outP ushr 16) and 0xFF)
                sg += ((inP ushr 8) and 0xFF) - ((outP ushr 8) and 0xFF)
                sb += (inP and 0xFF) - (outP and 0xFF)
            }
        }
    }

    private fun boxBlurVertical(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val window = r * 2 + 1
        for (x in 0 until w) {
            var sr = 0
            var sg = 0
            var sb = 0
            for (i in -r..r) {
                val p = src[i.coerceIn(0, h - 1) * w + x]
                sr += (p ushr 16) and 0xFF
                sg += (p ushr 8) and 0xFF
                sb += p and 0xFF
            }
            for (y in 0 until h) {
                dst[y * w + x] = (0xFF shl 24) or ((sr / window) shl 16) or ((sg / window) shl 8) or (sb / window)
                val outP = src[(y - r).coerceIn(0, h - 1) * w + x]
                val inP = src[(y + r + 1).coerceIn(0, h - 1) * w + x]
                sr += ((inP ushr 16) and 0xFF) - ((outP ushr 16) and 0xFF)
                sg += ((inP ushr 8) and 0xFF) - ((outP ushr 8) and 0xFF)
                sb += (inP and 0xFF) - (outP and 0xFF)
            }
        }
    }

    private class FrostedBackdropDrawable(
        private val bitmap: Bitmap,
        tintColor: Int,
        private val cornerRadiusPx: Float,
    ) : Drawable() {
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tintColor
            style = Paint.Style.FILL
        }
        private val clipPath = Path()
        private val rectF = RectF()

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            rectF.set(bounds)
            clipPath.reset()
            clipPath.addRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
        }

        override fun draw(canvas: Canvas) {
            if (bitmap.isRecycled) return
            val saveCount = canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawBitmap(bitmap, null, bounds, bitmapPaint)
            canvas.drawRect(bounds, tintPaint)
            canvas.restoreToCount(saveCount)
        }

        override fun setAlpha(alpha: Int) {
            bitmapPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            bitmapPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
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
