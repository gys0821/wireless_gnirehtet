package io.github.gys0821.wgni.helper

import android.content.Context
import android.graphics.Insets
import android.os.Bundle
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import kotlin.math.roundToInt

// Keep the same history adapter and header position across window resizes.
// Only the overview moves between the list header and its own scroll view.
internal class StatusLayout(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    val list by lazy { findViewById<ListView>(R.id.root) }
    val header by lazy { LayoutInflater.from(context).inflate(R.layout.status_header, list, false) as LinearLayout }
    val overview by lazy { header.findViewById<View>(R.id.overview) }
    private val signalArt by lazy { overview.findViewById<View>(R.id.signal_art) }
    private val scroll by lazy { findViewById<ScrollView>(R.id.overview_scroll) }
    private var edges = Insets.NONE
    private var split = false

    override fun onFinishInflate() {
        super.onFinishInflate()
        list.itemsCanFocus = true
        list.addHeaderView(header, null, false)
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        if (edges != safe) {
            edges = safe
            requestLayout()
        }
        return insets
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val scale = resources.configuration.fontScale.coerceIn(1f, 1.5f)
        val width = MeasureSpec.getSize(widthMeasureSpec) - edges.left - edges.right
        val wide = width >= (720 * scale * density).roundToInt()
        val limit = (if (wide) 1200f else 640 * scale) * density
        val margins = maxOf(2 * (20 * density).roundToInt(), width - limit.roundToInt())
        setPadding(edges.left + margins / 2, edges.top, edges.right + (margins + 1) / 2, edges.bottom)
        // Give the status label priority over decorative artwork on small panes.
        val pane = if (wide) (width - margins - (20 * density).roundToInt()) / 2 else width - margins
        signalArt.visibility = if (pane >= (310 * scale * density).roundToInt()) VISIBLE else GONE
        if (wide != split) {
            if (pending == null) pending = headerScroll()
            if (wide) {
                header.removeView(overview)
                scroll.addView(overview)
                scroll.visibility = VISIBLE
            } else {
                scroll.removeView(overview)
                scroll.visibility = GONE
                header.addView(overview, 0)
            }
            split = wide
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    // ListView restores history rows itself, but drops the offset of row zero.
    private data class HeaderScroll(val status: Int, val log: Int)
    private var pending: HeaderScroll? = null

    private fun headerScroll(): HeaderScroll? {
        if (list.getChildAt(0) !== header) return null
        val offset = (-header.top).coerceAtLeast(0)
        return if (split) HeaderScroll(scroll.scrollY, offset)
        else HeaderScroll(minOf(offset, overview.height), (offset - overview.height).coerceAtLeast(0))
    }

    fun saveScroll(state: Bundle) {
        val position = pending ?: headerScroll() ?: return
        state.putInt("relay.status", position.status)
        state.putInt("relay.log", position.log)
    }

    fun restoreScroll(state: Bundle) {
        if (state.containsKey("relay.status")) {
            pending = HeaderScroll(state.getInt("relay.status"), state.getInt("relay.log"))
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val position = pending ?: return
        pending = null
        if (split) scroll.scrollTo(0, position.status)
        val offset = when {
            split -> position.log
            position.log > 0 -> overview.height + position.log
            else -> position.status
        }
        // A header can be taller than the window. ListView advances at most
        // one viewport per call and stops when it reaches the end of the list.
        while (list.getChildAt(0) === header && header.top != -offset) {
            val before = header.top
            list.scrollListBy(offset + before)
            if (header.top == before) break
        }
    }
}
