package io.github.gys0821.wgni

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** Keep the virtualized list separate from the form, including above the keyboard. */
internal class AppRouteLayout(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private val controls by lazy { findViewById<View>(R.id.app_route_controls) }
    private val heading by lazy { findViewById<View>(R.id.app_route_heading) }
    private val actions by lazy { findViewById<View>(R.id.app_route_actions) }
    private val list by lazy { findViewById<View>(R.id.app_route_list) }

    private fun exact(px: Int) = MeasureSpec.makeMeasureSpec(px, MeasureSpec.EXACTLY)
    private fun atMost(px: Int) = MeasureSpec.makeMeasureSpec(px, MeasureSpec.AT_MOST)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val wide = resources.useColumns(width)
        val available = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val gap = if (wide) resources.getDimensionPixelSize(R.dimen.column_gap) else 0
        val formWidth = if (wide) ((available - gap) * 0.42f).roundToInt() else available
        val density = resources.displayMetrics.density

        // In a short window either group can scroll. Always leave room for results
        // and never detach the search field or replace the list while resizing.
        val reserve = if (wide) 0 else minOf(height / 3, (96 * density).roundToInt())
        val budget = height - reserve
        actions.measure(exact(formWidth), atMost(budget / 2))
        val controlsHeight = budget - actions.measuredHeight
        // Allow for the title bar, search field and padded filter tabs.
        heading.visibility = if (controlsHeight < 196 * density) GONE else VISIBLE
        controls.measure(exact(formWidth), atMost(controlsHeight))

        val inset = minOf(height / 8, (8 * density).roundToInt())
        val top = if (wide) inset else controls.measuredHeight
        val bottom = if (wide) inset else actions.measuredHeight
        (list.layoutParams as LayoutParams).topMargin = top
        list.measure(exact(if (wide) available - gap - formWidth else available), exact(height - top - bottom))
        setMeasuredDimension(width, height)
    }
}
