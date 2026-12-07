package app.lawnchair.modepresets

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.graphics.shapes.CornerRounding
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.pill
import androidx.graphics.shapes.star
import androidx.graphics.shapes.toPath
import app.lawnchair.LawnchairLauncher
import app.lawnchair.theme.color.tokens.ColorTokens
import app.lawnchair.theme.color.tokens.DayNightColorToken
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Fullscreen transition overlay shown inside [LawnchairLauncher] when switching modes:
 * covers the entire screen with Lawnchair's app-drawer blur + scrim and pops the selected
 * mode's icon in the center of the screen while the preset swaps underneath.
 */
object ModeSwitchOverlay {

    private const val ENTER_DURATION_MS = 240L
    private const val MIN_HOLD_DURATION_MS = 480L
    private const val EXIT_DURATION_MS = 280L
    private const val MAX_BLUR_RADIUS_PX = 42f

    class Handle(
        private val launcher: LawnchairLauncher,
        private val overlayView: FrameLayout,
        private val centerContainer: View,
        private val initialDepth: Float,
        private val shownAtUptimeMs: Long,
    ) {
        private var dismissed = false

        suspend fun dismiss() {
            if (dismissed) return
            dismissed = true

            val elapsed = SystemClock.uptimeMillis() - shownAtUptimeMs
            val remainingHold = MIN_HOLD_DURATION_MS - elapsed
            if (remainingHold > 0) {
                delay(remainingHold)
            }

            withContext(Dispatchers.Main) {
                if (launcher.isFinishing || launcher.isDestroyed) {
                    cleanupImmediate()
                    return@withContext
                }
                animateOut()
            }
        }

        private fun animateOut() {
            val animator = ValueAnimator.ofFloat(1f, 0f).apply {
                duration = EXIT_DURATION_MS
                interpolator = DecelerateInterpolator(1.5f)
                addUpdateListener { anim ->
                    val progress = anim.animatedValue as Float
                    overlayView.alpha = progress
                    val exitScale = 1f + (1f - progress) * 0.12f
                    centerContainer.scaleX = exitScale
                    centerContainer.scaleY = exitScale
                    applyBlur(launcher, progress, initialDepth)
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            cleanupImmediate()
                        }

                        override fun onAnimationCancel(animation: Animator) {
                            cleanupImmediate()
                        }
                    },
                )
            }
            animator.start()
        }

        private fun cleanupImmediate() {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    launcher.dragLayer.setRenderEffect(null)
                }
                launcher.depthController.stateDepth.value = initialDepth
                (overlayView.parent as? ViewGroup)?.removeView(overlayView)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Shows the fullscreen blur + popped mode icon animation if [LawnchairLauncher] is currently
     * visible on screen. Returns a [Handle] to dismiss it once the preset finishes switching,
     * or `null` if the launcher isn't in the foreground.
     */
    suspend fun showIfInLauncher(
        mode: DetectedMode?,
        label: String,
    ): Handle? = withContext(Dispatchers.Main) {
        val launcher = LawnchairLauncher.instance ?: return@withContext null
        val decorView = launcher.window?.decorView as? ViewGroup ?: return@withContext null
        if (launcher.isFinishing || launcher.isDestroyed || decorView.windowVisibility != View.VISIBLE) {
            return@withContext null
        }
        val icon = ModeIconResolver.resolveIcon(launcher, mode)

        // Resolve Material You / Monet dynamic colors via Lawnchair's ColorTokens so the
        // blur scrim, badge, icon, and label match the rest of the launcher.
        val scrimColor = resolveMaterialYouScrimColor(launcher)
        val badgeBgColor = BADGE_CONTAINER_TOKEN.resolveColor(launcher)
        val badgeIconTint = BADGE_ON_CONTAINER_TOKEN.resolveColor(launcher)
        val labelTextColor = ColorTokens.TextColorPrimary.resolveColor(launcher)

        val overlay = FrameLayout(launcher).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(scrimColor)
            alpha = 0f
            isClickable = false
            isFocusable = false
            elevation = dp(launcher, 24f)
        }

        val centerColumn = LinearLayout(launcher).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
            scaleX = 0.55f
            scaleY = 0.55f
            alpha = 0f
        }

        val badgeSize = dp(launcher, 104f).toInt()
        val iconSize = dp(launcher, 46f).toInt()
        val badgeContainer = FrameLayout(launcher).apply {
            layoutParams = LinearLayout.LayoutParams(badgeSize, badgeSize)
            background = RoundedPolygonDrawable(
                polygon = pickRandomMaterialShape(),
                color = badgeBgColor,
            )
            rotation = -14f
        }

        val iconView = ImageView(launcher).apply {
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
            scaleType = ImageView.ScaleType.FIT_CENTER
            icon?.mutate()?.let { drawable ->
                drawable.setTint(badgeIconTint)
                setImageDrawable(drawable)
            }
        }
        badgeContainer.addView(iconView)
        centerColumn.addView(badgeContainer)

        if (label.isNotBlank()) {
            val labelView = TextView(launcher).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(launcher, 16f).toInt()
                }
                text = label
                setTextColor(labelTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                letterSpacing = 0.01f
            }
            centerColumn.addView(labelView)
        }

        overlay.addView(centerColumn)
        decorView.addView(overlay)

        val initialDepth = runCatching { launcher.depthController.stateDepth.value }.getOrDefault(0f)

        // Ramp fullscreen app-drawer blur + scrim in smoothly.
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ENTER_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val progress = anim.animatedValue as Float
                overlay.alpha = progress
                applyBlur(launcher, progress, initialDepth)
            }
            start()
        }

        // Pop the mode icon badge in the center of the screen with a gentle expressive spin.
        centerColumn.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(ENTER_DURATION_MS + 60L)
            .setInterpolator(OvershootInterpolator(1.5f))
            .start()
        badgeContainer.animate()
            .rotation(0f)
            .setDuration(ENTER_DURATION_MS + 120L)
            .setInterpolator(OvershootInterpolator(1.2f))
            .start()

        Handle(
            launcher = launcher,
            overlayView = overlay,
            centerContainer = centerColumn,
            initialDepth = initialDepth,
            shownAtUptimeMs = SystemClock.uptimeMillis(),
        )
    }

    private fun applyBlur(launcher: LawnchairLauncher, progress: Float, initialDepth: Float) {
        try {
            val targetDepth = initialDepth + (1f - initialDepth) * progress
            launcher.depthController.stateDepth.value = targetDepth

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val radius = MAX_BLUR_RADIUS_PX * progress
                if (radius >= 1f) {
                    launcher.dragLayer.setRenderEffect(
                        RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP),
                    )
                } else {
                    launcher.dragLayer.setRenderEffect(null)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private val BADGE_CONTAINER_TOKEN = DayNightColorToken(ColorTokens.Accent1_100, ColorTokens.Accent1_700)
    private val BADGE_ON_CONTAINER_TOKEN = DayNightColorToken(ColorTokens.Accent1_900, ColorTokens.Accent1_100)

    private var lastShapeIndex = -1

    /**
     * Picks a random Material 3 Expressive shape (4-leaf clover, cookies, soft burst, squircle,
     * scalloped flower, pentagon gem, pill), avoiding repeating the previous shape back-to-back.
     */
    private fun pickRandomMaterialShape(): RoundedPolygon {
        val shapes = listOf(
            // 4-sided cookie / clover
            { RoundedPolygon.star(numVerticesPerRadius = 4, innerRadius = 0.72f, rounding = CornerRounding(0.32f), innerRounding = CornerRounding(0.32f)) },
            // 6-sided cookie
            { RoundedPolygon.star(numVerticesPerRadius = 6, innerRadius = 0.78f, rounding = CornerRounding(0.28f), innerRounding = CornerRounding(0.28f)) },
            // 9-sided cookie / scallop
            { RoundedPolygon.star(numVerticesPerRadius = 9, innerRadius = 0.84f, rounding = CornerRounding(0.22f), innerRounding = CornerRounding(0.22f)) },
            // 12-sided sunny / soft burst
            { RoundedPolygon.star(numVerticesPerRadius = 12, innerRadius = 0.82f, rounding = CornerRounding(0.18f), innerRounding = CornerRounding(0.18f)) },
            // Soft squircle
            { RoundedPolygon(numVertices = 4, rounding = CornerRounding(0.45f, smoothing = 0.6f)) },
            // Rounded pentagon gem
            { RoundedPolygon(numVertices = 5, rounding = CornerRounding(0.35f, smoothing = 0.5f)) },
            // Rounded hexagon
            { RoundedPolygon(numVertices = 6, rounding = CornerRounding(0.32f, smoothing = 0.5f)) },
            // 8-sided flower
            { RoundedPolygon.star(numVerticesPerRadius = 8, innerRadius = 0.75f, rounding = CornerRounding(0.30f), innerRounding = CornerRounding(0.20f)) },
            // Expressive pill
            { RoundedPolygon.pill(width = 1.25f, height = 1.0f, smoothing = 0.2f) },
        )
        var idx = Random.nextInt(shapes.size)
        if (idx == lastShapeIndex && shapes.size > 1) {
            idx = (idx + 1) % shapes.size
        }
        lastShapeIndex = idx
        return shapes[idx]().normalized()
    }

    private class RoundedPolygonDrawable(
        private val polygon: RoundedPolygon,
        color: Int,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = color
        }
        private val basePath = polygon.toPath()
        private val drawPath = Path()
        private val matrix = Matrix()

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            matrix.reset()
            matrix.setScale(bounds.width().toFloat(), bounds.height().toFloat())
            matrix.postTranslate(bounds.left.toFloat(), bounds.top.toFloat())
            basePath.transform(matrix, drawPath)
        }

        override fun draw(canvas: Canvas) {
            canvas.drawPath(drawPath, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun resolveMaterialYouScrimColor(context: Context): Int {
        return try {
            val surface = ColorTokens.Surface.resolveColor(context)
            ColorUtils.setAlphaComponent(surface, 148)
        } catch (_: Throwable) {
            0x8A1C1B1F.toInt()
        }
    }

    private fun dp(context: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)
}
