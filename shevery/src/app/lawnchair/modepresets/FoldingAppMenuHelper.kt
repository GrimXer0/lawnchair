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
 * Uses a single shared toggle pill that glides straight from its exact previous window Y to its
 * new window Y while the newly selected options card stays anchored to the moving pill's edge
 * and expands cleanly via `clipBounds`.
 */
object FoldingAppMenuHelper {

    private const val ANIM_DURATION_MS = 280L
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

        // Clear LayoutTransition both now and after loadAppShortcuts() posts its own LayoutTransition.
        popup.layoutTransition = null
        popup.post { popup.layoutTransition = null }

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
        val loc = IntArray(2)

        popup.addView(pill.root, actionsIndex)
        applyPillMargins(pill.root, topMargin = 0, bottomMargin = gapPx)
        actionsContainer.visibility = View.GONE
        shortcutsContainer.visibility = View.VISIBLE

        fun toggleFold() {
            MSDLPlayerWrapper.INSTANCE.get(context).playToken(MSDLToken.TAP_MEDIUM_EMPHASIS)
            activeAnimator?.cancel()
            // Guarantee Android's default LayoutTransition never runs concurrently with our glide.
            popup.layoutTransition = null

            // Capture the pill's exact current Y on screen BEFORE re-ordering or resizing the popup.
            pill.root.getLocationInWindow(loc)
            val oldPillScreenY = loc[1]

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

            // Reset any leftover transform/clip on the hidden container.
            val hiddenView = if (showingShortcuts) actionsContainer else shortcutsContainer
            hiddenView.translationY = 0f
            hiddenView.alpha = 1f
            hiddenView.clipBounds = null

            // Rotate the expand icon smoothly as the pill moves.
            val targetRotation = if (showingShortcuts) 0f else 180f
            pill.iconView.animate()
                .rotation(targetRotation)
                .setDuration(ANIM_DURATION_MS)
                .setInterpolator(EMPHASIZED_INTERPOLATOR)
                .start()

            val expandingView = if (showingShortcuts) shortcutsContainer else actionsContainer
            val clipRect = Rect()

            popup.viewTreeObserver.addOnPreDrawListener(
                object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        popup.viewTreeObserver.removeOnPreDrawListener(this)

                        val expandW = expandingView.width
                        val expandH = expandingView.height
                        if (expandW <= 0 || expandH <= 0) return true

                        // Measure the pill's new on-screen Y after layout (accounting for any popup
                        // anchor shift when the popup grows/shrinks above the icon).
                        pill.root.translationY = 0f
                        pill.root.getLocationInWindow(loc)
                        val newPillScreenY = loc[1]
                        val deltaY = (oldPillScreenY - newPillScreenY).toFloat()

                        // Start the pill at the exact screen pixel it occupied when tapped,
                        // and glue the expanding card's emerging edge directly to the pill.
                        pill.root.translationY = deltaY
                        expandingView.translationY = deltaY
                        expandingView.alpha = 0f
                        updateClipFromPillEdge(
                            expandingView = expandingView,
                            clipRect = clipRect,
                            expandDownwardFromPill = showingShortcuts,
                            fraction = 0f,
                            width = expandW,
                            height = expandH,
                        )

                        activeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                            duration = ANIM_DURATION_MS
                            interpolator = EMPHASIZED_INTERPOLATOR
                            addUpdateListener { anim ->
                                val t = anim.animatedValue as Float
                                val currentTransY = deltaY * (1f - t)
                                pill.root.translationY = currentTransY
                                expandingView.translationY = currentTransY
                                expandingView.alpha = (t * 1.6f).coerceAtMost(1f)
                                updateClipFromPillEdge(
                                    expandingView = expandingView,
                                    clipRect = clipRect,
                                    expandDownwardFromPill = showingShortcuts,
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

    private fun updateClipFromPillEdge(
        expandingView: View,
        clipRect: Rect,
        expandDownwardFromPill: Boolean,
        fraction: Float,
        width: Int,
        height: Int,
    ) {
        val revealed = (height * fraction).toInt().coerceIn(0, height)
        if (expandDownwardFromPill) {
            // Pill sits at the top of Shortcuts; Shortcuts emerges downward from the pill's bottom edge.
            clipRect.set(0, 0, width, revealed)
        } else {
            // Pill sits at the bottom of Actions; Actions emerges upward from the pill's top edge.
            clipRect.set(0, height - revealed, width, height)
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
