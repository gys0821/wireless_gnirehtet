package io.github.gys0821.wgni

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * The form and all its editors stay in one ScrollView, even while resizing with
 * the keyboard open. Only the toolbar, connection card and action change parents.
 */
internal class HomeLayout(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    private val toolbar by lazy { findViewById<View>(R.id.home_toolbar) }
    private val status by lazy { findViewById<View>(R.id.status_card) }
    private val action by lazy { findViewById<View>(R.id.toggle) }
    private val statusColumn by lazy { findViewById<LinearLayout>(R.id.status_column) }
    private val statusScroll by lazy { findViewById<ScrollView>(R.id.status_scroll) }
    private val form by lazy { findViewById<LinearLayout>(R.id.home_options) }
    private val options by lazy { findViewById<ScrollView>(R.id.options_scroll) }
    private val selectors by lazy { findViewById<View>(R.id.selectors) }
    private val code by lazy { findViewById<View>(R.id.fixed_controls) }
    private val art by lazy { findViewById<View>(R.id.status_art) }
    private val inlineArt by lazy { findViewById<View>(R.id.devices) }
    private val gap = (14 * resources.displayMetrics.density).roundToInt()
    private val compactStatusParams by lazy { status.layoutParams as LayoutParams }
    var isWide = false
        private set
    var briefStatus = false
    var onWideChanged: (() -> Unit)? = null

    private fun movePanels(wide: Boolean) {
        isWide = wide
        val original = compactStatusParams
        for (view in listOf(toolbar, status, action)) (view.parent as ViewGroup).removeView(view)
        statusColumn.visibility = if (wide) VISIBLE else GONE
        if (wide) {
            addView(toolbar, 0)
            statusScroll.addView(status, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            statusColumn.addView(action)
        } else {
            form.addView(toolbar, 0)
            form.addView(status, 1, original)
            addView(action)
        }
        (selectors.layoutParams as LayoutParams).topMargin = if (wide) 0 else gap
        toolbar.setPadding(0, gap, 0, if (wide) gap else 0)
        // A compact scroll offset includes the heading and status card.
        if (!form.hasFocus()) options.scrollTo(0, 0)
        onWideChanged?.invoke()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val wide = resources.useColumns(width)
        if (wide != isWide) movePanels(wide)
        val space = width / resources.displayMetrics.density
        val tall = MeasureSpec.getSize(heightMeasureSpec) >= 500 * resources.displayMetrics.density
        art.visibility = if (wide && tall) VISIBLE else GONE
        // Reserve the full line for errors, long translations and larger type.
        val inline = briefStatus && !wide && tall && space >= 350 * resources.configuration.fontScale.coerceAtLeast(1f)
        inlineArt.visibility = if (inline) VISIBLE else GONE
        if (inline) inlineArt.layoutParams.width = (width * 0.32f).roundToInt()
        if (wide && tall) {
            val dp = (space * 0.17f).coerceIn(128f, 192f)
            art.layoutParams.height = (dp * resources.displayMetrics.density).roundToInt()
        }
        val first = selectors.visibility == GONE && findViewById<View>(R.id.home_traffic).visibility == GONE
        (code.layoutParams as LayoutParams).topMargin = if (wide && first) 0 else gap
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Measure the localized labels against this window, including split-screen and text scaling. */
internal class HomeToolbar(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    private val title by lazy { findViewById<TextView>(R.id.home_title) }
    private val buttons by lazy { getChildAt(1) as LinearLayout }
    private val icons = intArrayOf(R.drawable.ic_log, R.drawable.ic_log_pulse, R.drawable.ic_settings)
    private var measuredFor = -1

    private fun arrangeActions(compact: Boolean) {
        val px = resources.displayMetrics.density
        title.textSize = if (compact) 19f else 24f
        for (i in icons.indices) {
            val action = buttons.getChildAt(i) as TextView
            val icon = icons[i]
            val glyph = context.getDrawable(icon)?.mutate()?.apply { setTint(context.getColor(R.color.secondary)) }
            action.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (compact) null else glyph, if (compact) glyph else null, null, null)
            action.setBackgroundResource(if (compact) R.drawable.nav_touch else R.drawable.tool_button)
            val x = ((if (compact) 3 else 14) * px).roundToInt()
            val y = ((if (compact) 3 else 10) * px).roundToInt()
            action.setPadding(x, y, x, y)
            action.compoundDrawablePadding = ((if (compact) 2 else 8) * px).roundToInt()
            action.textSize = if (compact) 12f else 14f
        }
    }

    private fun fits(width: Int): Boolean {
        title.measure(0, 0)
        buttons.measure(0, 0)
        return title.measuredWidth + (title.layoutParams as LayoutParams).marginEnd +
            buttons.measuredWidth <= width
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (width != measuredFor) {
            measuredFor = width
            val density = resources.displayMetrics.density
            title.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_link, 0, 0, 0)
            arrangeActions(compact = false)
            if (!fits(width)) arrangeActions(compact = true)
            if (!fits(width) && width >= 280 * density) {
                title.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
            }
            val row = fits(width)
            if (!row) {
                title.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_link, 0, 0, 0)
                arrangeActions(compact = false)
                buttons.measure(0, 0)
                if (buttons.measuredWidth > width) arrangeActions(compact = true)
            }
            orientation = if (row) HORIZONTAL else VERTICAL
            (title.layoutParams as LayoutParams).apply {
                this.width = if (row) 0 else LayoutParams.WRAP_CONTENT
                weight = if (row) 1f else 0f
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
