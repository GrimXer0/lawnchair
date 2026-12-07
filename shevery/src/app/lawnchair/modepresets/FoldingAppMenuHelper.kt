package app.lawnchair.modepresets

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
 * folding accordion menu between **Actions** and **Shortcuts**:
 *
 * - Default state: `Actions [⇕]` collapsed pill + `Shortcuts` expanded card.
 * - Tapped state: `Actions` expanded card + `Shortcuts [⇕]` collapsed pill.
 */
object FoldingAppMenuHelper {

    private val PILL_BG_TOKEN = ColorTokens.PopupColorPrimary
    private val BADGE_BG_TOKEN = DayNightColorToken(ColorTokens.Accent1_200, ColorTokens.Accent1_200)
    private val BADGE_ICON_TOKEN = DayNightColorToken(ColorTokens.Accent1_900, ColorTokens.Accent1_900)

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

        val pillWidth = context.resources.getDimensionPixelSize(R.dimen.bg_popup_item_width)
        val gapPx = dp(context, 4f).toInt()

        val actionsPill = createFoldPill(
            context = context,
            label = context.getString(R.string.popup_fold_actions),
            widthPx = pillWidth,
        )
        val shortcutsPill = createFoldPill(
            context = context,
            label = context.getString(R.string.popup_fold_shortcuts),
            widthPx = pillWidth,
        )

        // Insert each pill immediately adjacent to its corresponding container so both
        // above-icon and below-icon popup ordering stay consistent.
        popup.addView(actionsPill, actionsIndex)
        val updatedShortcutsIndex = popup.indexOfChild(shortcutsContainer)
        popup.addView(shortcutsPill, updatedShortcutsIndex + 1)

        // Ensure clean spacing between the collapsed pill and the expanded section.
        (actionsPill.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin = gapPx
        (shortcutsPill.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = gapPx

        // Initial state: Shortcuts expanded, Actions folded into pill.
        var showingShortcuts = true
        actionsContainer.visibility = View.GONE
        actionsPill.visibility = View.VISIBLE
        shortcutsContainer.visibility = View.VISIBLE
        shortcutsPill.visibility = View.GONE

        fun toggleFold() {
            MSDLPlayerWrapper.INSTANCE.get(context).playToken(MSDLToken.TAP_MEDIUM_EMPHASIS)
            showingShortcuts = !showingShortcuts

            val transition = AutoTransition().apply {
                duration = 200L
            }
            TransitionManager.beginDelayedTransition(popup, transition)

            if (showingShortcuts) {
                actionsContainer.visibility = View.GONE
                actionsPill.visibility = View.VISIBLE
                shortcutsContainer.visibility = View.VISIBLE
                shortcutsPill.visibility = View.GONE
            } else {
                actionsContainer.visibility = View.VISIBLE
                actionsPill.visibility = View.GONE
                shortcutsContainer.visibility = View.GONE
                shortcutsPill.visibility = View.VISIBLE
            }
        }

        actionsPill.setOnClickListener { toggleFold() }
        shortcutsPill.setOnClickListener { toggleFold() }
    }

    private fun createFoldPill(
        context: Context,
        label: String,
        widthPx: Int,
    ): View {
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
        }

        val titleView = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            text = label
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

        return row
    }

    private fun dp(context: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)
}
