package io.github.gys0821.wgni.helper

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.TextView
import io.github.gys0821.wgni.RelayFailure
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal class RelayEntries(private val screen: Activity) : BaseAdapter() {
    private var entries: List<RelayEntry> = emptyList()
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", screen.resources.configuration.locales[0])

    fun replace(items: List<RelayEntry>) {
        entries = items
        notifyDataSetChanged()
    }

    override fun getCount() = entries.size
    override fun getItem(position: Int) = entries[position]
    override fun getItemId(position: Int) = position.toLong()
    override fun areAllItemsEnabled() = false
    override fun isEnabled(position: Int) = false

    private fun title(entry: RelayEntry) = screen.getString(when (entry.event) {
        RelayEvent.STARTING -> R.string.entry_start
        RelayEvent.READY -> R.string.entry_ready
        RelayEvent.CLOSED -> R.string.entry_closed
        RelayEvent.FAILED -> R.string.entry_failed
        RelayEvent.INTERRUPTED -> R.string.entry_interrupted
    })

    private fun timestamp(entry: RelayEntry) =
        screen.getString(R.string.entry_time, Instant.ofEpochMilli(entry.time).atZone(ZoneId.systemDefault()).format(date), entry.session)

    private fun reason(entry: RelayEntry): String? {
        if (entry.event != RelayEvent.FAILED) return null
        val label = when (entry.failure) {
            RelayFailure.DEFAULT_CHANGED -> R.string.reason_default
            RelayFailure.CAPABILITIES -> R.string.reason_caps
            RelayFailure.ROUTES -> R.string.reason_routes
            RelayFailure.BLOCKED -> R.string.blocked
            RelayFailure.NETWORK_LOST -> R.string.reason_network
            RelayFailure.BIND_TCP -> R.string.reason_tcp
            RelayFailure.BIND_UDP -> R.string.reason_udp
            RelayFailure.ENGINE -> R.string.reason_engine
            RelayFailure.CHANNEL -> R.string.reason_channel
            RelayFailure.SERVICE -> R.string.reason_service
            RelayFailure.CONTROL -> R.string.reason_control
            null -> return screen.getString(R.string.reason_open)
        }
        return screen.getString(label) + "\nHELPER_" + entry.failure.name
    }

    // Use the same allow-listed labels for the UI and the user-selected text file.
    fun export() = buildString {
        appendLine("WGNI Relay " + screen.getString(R.string.version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE))
        for (entry in entries) {
            append(timestamp(entry)).append(" · ").appendLine(title(entry))
            reason(entry)?.let { appendLine(it) }
        }
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = convertView ?: screen.layoutInflater.inflate(R.layout.relay_entry, parent, false)
        val entry = getItem(position)
        row.setBackgroundResource(when {
            count == 1 -> R.drawable.panel
            position == 0 -> R.drawable.group_top
            position == count - 1 -> R.drawable.group_bottom
            else -> R.color.surface
        })
        row.findViewById<View>(R.id.event_divider).visibility = if (position == 0) View.GONE else View.VISIBLE
        row.findViewById<ImageView>(R.id.event_icon).apply {
            val (icon, tint) = when (entry.event) {
                RelayEvent.READY -> R.drawable.ic_check to R.color.status_ok
                RelayEvent.STARTING -> R.drawable.ic_start to R.color.focus
                RelayEvent.CLOSED -> R.drawable.ic_end to R.color.muted
                RelayEvent.FAILED, RelayEvent.INTERRUPTED -> R.drawable.ic_warn to R.color.status_warn
            }
            setImageResource(icon)
            imageTintList = screen.getColorStateList(tint)
            backgroundTintList = screen.getColorStateList(tint).withAlpha(26)
        }
        row.findViewById<TextView>(R.id.event).text = title(entry)
        row.findViewById<TextView>(R.id.when_recorded).text = timestamp(entry)
        row.findViewById<TextView>(R.id.reason).apply {
            val detail = reason(entry)
            text = detail
            visibility = if (detail == null) View.GONE else View.VISIBLE
        }
        return row
    }
}
