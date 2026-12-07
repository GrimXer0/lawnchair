package app.lawnchair.modepresets

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import app.lawnchair.theme.color.tokens.ColorTokens
import app.lawnchair.theme.color.tokens.DayNightColorToken
import com.android.launcher3.R
import com.android.launcher3.util.MSDLPlayerWrapper
import com.google.android.msdl.data.model.MSDLToken

/**
 * Turns the app long-press popup (`PopupContainerWithArrow`) into an Android 16-style
 * folding accordion menu between **Actions** and **Shortcuts**.
 *
 * Uses a single shared toggle pill that physically glides between the top and bottom of the
 * popup while the newly selected section expands directly out from the moving pill's edge.
 */
object FoldingAppMenuHelper {

    private const val ANIM_DURATION_MS = 320L
    private val EMPHASIZED_INTERPOLATOR = PathInterpolator(0.2f, 0f, 0f, 1f)

    private val PILL_BG_TOKEN = ColorTokens.PopupColorPrimary
    private val BADGE_BG_TOKEN = DayNightColorToken(ColorTokens.Accent1_200, ColorTokens.Accent1_200)
    private val BADGE_ICON_TOKEN = DayNightColorToken(ColorTokens.Accent1_900, ColorTokens.Accent1_900)

    private class FoldPill(
        val root: View,
        val titleView: TextView,
        val iconView: ImageView,
    )

    fun attach(
        popup: ViewGroup,
        actionsContainer: ViewGroup?,
        shortcutsContainer: ViewGroup?,
    ) {
        if (actionsContainer == null || shortcutsContainer == null) return
        if (actionsContainer.childCount == 0 || shortcutsContainer.childCount == 0) return

        val context = popup.context
        val actionsIndex = popup.indexOfChild(actionsContainer)
        val shortcutsIndex = popup.indexOfChild(shortcutsContainer)
        if (actionsIndex < 0 || shortcutsIndex < 0) return

        // Disable default LayoutTransition so our custom pill-glide + clip-expand animation
        // has complete control without fighting Android's default fade/change animators.
        popup.layoutTransition = null

        val pillWidth = context.resources.getDimensionPixelSize(R.dimen.bg_popup_item_width)
        val gapPx = dp(context, 4f).toInt()
        val actionsLabel = context.getString(R.string.popup_fold_actions)
        val shortcutsLabel = context.getString(R.string.popup_fold_shortcuts)

        val pill = createFoldPill(
            context = context,
            initialLabel = actionsLabel,
            widthPx = pillWidth,
        )

        // Initial state: Shortcuts expanded, Actions folded into the single shared pill at the top.
        var showingShortcuts = true
        var activeAnimator: ValueAnimator? = null

        popup.addView(pill.root, actionsIndex)
        applyPillMargins(pill.root, topMargin = 0, bottomMargin = gapPx)
        actionsContainer.visibility = View.GONE
        shortcutsContainer.visibility = View.VISIBLE

        fun toggleFold() {
            MSDLPlayerWrapper.INSTANCE.get(context).playToken(MSDLToken.TAP_MEDIUM_EMPHASIS)
            activeAnimator?.cancel()

            // Snapshot the pill's current Y position in the popup before re-ordering.
            val oldPillY = pill.root.y
            showingShortcuts = !showingShortcuts

            // Move the shared pill to the opposite side and swap visible containers.
            popup.removeView(pill.root)
            if (showingShortcuts) {
                val idx = popup.indexOfChild(actionsContainer).coerceAtLeast(0)
                popup.addView(pill.root, idx)
                applyPillMargins(pill.root, topMargin = 0, bottomMargin = gapPx)
                actionsContainer.visibility = View.GONE
                shortcutsContainer.visibility = View.VISIBLE
                pill.titleView.text = actionsLabel
            } else {
                val idx = popup.indexOfChild(shortcutsContainer).let {
                    if (it >= 0) it + 1 else popup.childCount
                }
                popup.addView(pill.root, idx)
                applyPillMargins(pill.root, topMargin = gapPx, bottomMargin = 0)
                actionsContainer.visibility = View.VISIBLE
                shortcutsContainer.visibility = View.GONE
                pill.titleView.text = shortcutsLabel
            }

            // Spin the expand icon inside the pill as it glides across.
            val targetRotation = if (showingShortcuts) 0f else 180f
            pill.iconView.animate()
                .rotation(targetRotation)
                .setDuration(ANIM_DURATION_MS)
                .setInterpolator(EMPHASIZED_INTERPOLATOR)
                .start()

            val expandingView = if (showingShortcuts) shortcutsContainer else actionsContainer
            val clipRect = Rect()

            // Wait for the new layout pass, then glide the pill from its old position to its new
            // position while revealing the expanding section directly from the moving pill's edge.
            popup.viewTreeObserver.addOnPreDrawListener(
                object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        popup.viewTreeObserver.removeOnPreDrawListener(this)

                        val newPillTop = pill.root.top.toFloat()
                        val deltaY = oldPillY - newPillTop
                        val expandW = expandingView.width
                        val expandH = expandingView.height
                        if (expandW <= 0 || expandH <= 0) return true

                        val startPillTranslationY = if (kotlin.math.abs(deltaY) > 1f) {
                            deltaY
                        } else {
                            if (showingShortcuts) expandH.toFloat() else -expandH.toFloat()
                        }

                        // Set initial frame state so there is zero flash before the animator ticks.
                        pill.root.translationY = startPillTranslationY
                        expandingView.alpha = 0f
                        updateRevealClip(
                            expandingView = expandingView,
                            clipRect = clipRect,
                            expandFromTop = showingShortcuts,
                            fraction = 0f,
                            width = expandW,
                            height = expandH,
                        )

                        activeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                            duration = ANIM_DURATION_MS
                            interpolator = EMPHASIZED_INTERPOLATOR
                            addUpdateListener { anim ->
                                val t = anim.animatedValue as Float
                                pill.root.translationY = startPillTranslationY * (1f - t)
                                expandingView.alpha = (t * 1.4f).coerceAtMost(1f)
                                // Slide the revealed content slightly along with the pill edge.
                                val contentSlide = if (showingShortcuts) {
                                    -dp(context, 12f) * (1f - t)
                                } else {
                                    dp(context, 12f) * (1f - t)
                                }
                                expandingView.translationY = contentSlide
                                updateRevealClip(
                                    expandingView = expandingView,
                                    clipRect = clipRect,
                                    expandFromTop = showingShortcuts,
                                    fraction = t,
                                    width = expandW,
                                    height = expandH,
                                )
                            }
                            addListener(
                                object : AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: Animator) {
                                        pill.root.translationY = 0f
                                        expandingView.translationY = 0f
                                        expandingView.alpha = 1f
                                        expandingView.clipBounds = null
                                        activeAnimator = null
                                    }

                                    override fun onAnimationCancel(animation: Animator) {
                                        pill.root.translationY = 0f
                                        expandingView.translationY = 0f
                                        expandingView.alpha = 1f
                                        expandingView.clipBounds = null
                                        activeAnimator = null
                                    }
                                },
                            )
                            start()
                        }
                        return true
                    }
                },
            )
        }

        pill.root.setOnClickListener { toggleFold() }
    }

    private fun updateRevealClip(
        expandingView: View,
        clipRect: Rect,
        expandFromTop: Boolean,
        fraction: Float,
        width: Int,
        height: Int,
    ) {
        val revealedHeight = (height * fraction).toInt().coerceIn(0, height)
        if (expandFromTop) {
            // Pill is gliding UP from bottom to top; reveal Shortcuts upward right behind the pill.
            clipRect.set(0, height - revealedHeight, width, height)
        } else {
            // Pill is gliding DOWN from top to bottom; reveal Actions downward right behind the pill.
            clipRect.set(0, 0, width, revealedHeight)
        }
        expandingView.clipBounds = clipRect
    }

    private fun applyPillMargins(view: View, topMargin: Int, bottomMargin: Int) {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        lp.topMargin = topMargin
        lp.bottomMargin = bottomMargin
        view.layoutParams = lp
    }

    private fun createFoldPill(
        context: Context,
        initialLabel: String,
        widthPx: Int,
    ): FoldPill {
        val pillHeight = dp(context, 52f).toInt()
        val pillBgColor = PILL_BG_TOKEN.resolveColor(context)
        val textColor = ColorTokens.TextColorPrimary.resolveColor(context)
        val badgeBgColor = BADGE_BG_TOKEN.resolveColor(context)
        val badgeIconColor = BADGE_ICON_TOKEN.resolveColor(context)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(widthPx, pillHeight)
            setPadding(
                dp(context, 18f).toInt(),
                dp(context, 8f).toInt(),
                dp(context, 10f).toInt(),
                dp(context, 8f).toInt(),
            )
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 26f)
                setColor(pillBgColor)
            }
            isClickable = true
            isFocusable = true
            elevation = dp(context, 2f)
        }

        val titleView = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            text = initialLabel
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            letterSpacing = 0.01f
        }
        row.addView(titleView)

        val badgeWidth = dp(context, 42f).toInt()
        val badgeHeight = dp(context, 32f).toInt()
        val badge = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(badgeWidth, badgeHeight)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 16f)
                setColor(badgeBgColor)
            }
        }

        val iconSize = dp(context, 18f).toInt()
        val iconView = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
            scaleType = ImageView.ScaleType.FIT_CENTER
            ResourcesCompat.getDrawable(context.resources, R.drawable.ic_unfold_more, context.theme)
                ?.mutate()
                ?.let { drawable ->
                    drawable.setTint(badgeIconColor)
                    setImageDrawable(drawable)
                }
        }
        badge.addView(iconView)
        row.addView(badge)

        return FoldPill(root = row, titleView = titleView, iconView = iconView)
    }

    private fun dp(context: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)
}
