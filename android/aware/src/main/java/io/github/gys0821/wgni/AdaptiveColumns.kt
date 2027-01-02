package io.github.gys0821.wgni

import android.content.Context
import android.content.res.Resources
import android.graphics.Insets
import android.graphics.drawable.ShapeDrawable
import android.util.AttributeSet
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.roundToInt

// A 720 dp window leaves 330 dp per column after the screen margins and gutter.
// Keep room for translated controls when the user increases the system text size.
private fun Resources.readableWidth(dp: Int) =
    (dp * displayMetrics.density * configuration.fontScale.coerceIn(1f, 1.5f)).roundToInt()

internal fun Resources.useColumns(availablePx: Int) = availablePx >= readableWidth(720)

/** Apply the width cap after cutouts and system UI, before measuring any screen content. */
internal class ScreenFrame(context: Context, private val singleColumn: Boolean) : FrameLayout(context) {
    private var edges = Insets.NONE

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val next = insets.getInsets(WindowInsets.Type.systemBars() or
            WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
        if (edges != next) {
            edges = next
            requestLayout()
        }
        return insets
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(widthMeasureSpec) - edges.left - edges.right
        val limit = if (!singleColumn && resources.useColumns(available))
            resources.getDimensionPixelSize(R.dimen.wide_content_max)
        else resources.readableWidth(640)
        val margin = ((available - limit) / 2).coerceAtLeast(0)
        setPadding(edges.left + margin, edges.top, edges.right + margin, edges.bottom)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** A stack on phones and two aligned panes on wider windows. Child views keep their state. */
internal class AdaptiveColumns(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    private val fraction: Float
    private var stackedMargin = 0
    private val outerMargins = 2 * resources.getDimensionPixelSize(R.dimen.screen_margin)
    private var initialized = false
    var isWide = false
        private set
    var onWideChanged: ((Boolean) -> Unit)? = null

    init {
        val a = context.obtainStyledAttributes(attrs, R.styleable.AdaptiveColumns)
        fraction = a.getFloat(R.styleable.AdaptiveColumns_firstPaneFraction, 0.5f)
        a.recycle()
        orientation = VERTICAL
        isBaselineAligned = false
        dividerDrawable = ShapeDrawable().apply {
            intrinsicWidth = resources.getDimensionPixelSize(R.dimen.column_gap)
            paint.alpha = 0
        }
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        require(childCount == 2)
        stackedMargin = (getChildAt(1).layoutParams as LayoutParams).topMargin
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val inside = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val wide = resources.useColumns(inside + outerMargins)
        if (!initialized || isWide != wide) {
            initialized = true
            isWide = wide
            orientation = if (wide) HORIZONTAL else VERTICAL
            showDividers = if (wide) SHOW_DIVIDER_MIDDLE else SHOW_DIVIDER_NONE
            onWideChanged?.invoke(wide)
        }
        val split = wide && getChildAt(0).visibility != View.GONE && getChildAt(1).visibility != View.GONE
        for (index in 0..1) {
            val params = getChildAt(index).layoutParams as LayoutParams
            params.width = if (split) 0 else LayoutParams.MATCH_PARENT
            params.weight = if (!split) 0f else if (index == 0) fraction else 1f - fraction
            if (index == 1) params.topMargin = if (wide) 0 else stackedMargin
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
