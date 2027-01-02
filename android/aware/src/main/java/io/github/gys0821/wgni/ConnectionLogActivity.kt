package io.github.gys0821.wgni

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.*
import kotlin.concurrent.thread

class ConnectionLogActivity : WgniActivity() {
    private val history by lazy { ConnectionLog(this) }
    private val format by lazy { LogText(this) }
    private val columns by lazy { findViewById<AdaptiveColumns>(R.id.log_columns) }
    private val details by lazy { findViewById<ScrollView>(R.id.log_detail_scroll) }
    private val list by lazy { findViewById<ListView>(R.id.log_entries) }
    private val clear by lazy { findViewById<Button>(R.id.clear_log) }
    private val export by lazy { findViewById<ImageButton>(R.id.export_log) }
    private val rows by lazy { LogAdapter() }
    private var subscription: AutoCloseable? = null
    private var clearDialog: AlertDialog? = null
    private var entryDialog: AlertDialog? = null
    private var selectedId = 0L
    private var displayed: ConnectionLog.Entry? = null
    private fun text(id: Int) = findViewById<TextView>(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        history.recoverInterrupted()
        showScreen(R.layout.connection_log)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        val config = resources.configuration
        if (config.screenHeightDp < 480 || config.fontScale > 1.35f) {
            text(R.id.log_info).visibility = View.GONE
        } else text(R.id.log_info).text = getString(R.string.log_info, ConnectionLog.LIMIT)
        list.emptyView = findViewById(R.id.log_empty)
        list.adapter = rows
        selectedId = state?.getLong(SELECTED_ID) ?: 0L
        columns.onWideChanged = ::renderSelection
        list.setOnItemClickListener { _, _, position, _ ->
            val entry = rows.getItem(position)
            selectedId = entry.id
            if (columns.isWide) renderSelection(true)
            else entryDialog = showLogDetails(format, entry)
        }
        export.setOnClickListener { exportLog() }
        clear.setOnClickListener {
            clearDialog = AlertDialog.Builder(this)
                .setTitle(R.string.log_clear_title)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.log_clear) { _, _ -> history.clear() }
                .show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong(SELECTED_ID, selectedId)
        super.onSaveInstanceState(outState)
    }

    private fun exportLog() {
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/plain"
                putExtra(Intent.EXTRA_TITLE, "WGNI-${System.currentTimeMillis()}.txt")
            }, SAVE)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.log_save_error, Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SAVE || result != RESULT_OK) return
        val uri = data?.data ?: return
        val entries = history.entries()
        val app = applicationContext
        val labels = LogText(AppLanguage.localized(app))
        thread(name = "WGNI log export") {
            val saved = runCatching {
                val output = requireNotNull(app.contentResolver.openOutputStream(uri, "wt"))
                output.bufferedWriter().use { it.write(labels.export(entries)) }
            }.isSuccess
            runOnUiThread {
                Toast.makeText(app, if (saved) R.string.log_saved else R.string.log_save_error, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        subscription = history.observe(::refresh)
        refresh()
    }

    override fun onStop() {
        subscription?.close()
        subscription = null
        entryDialog?.dismiss()
        entryDialog = null
        clearDialog?.dismiss()
        clearDialog = null
        super.onStop()
    }

    private fun refresh() {
        val atTop = !list.canScrollVertically(-1)
        rows.items = history.entries()
        renderSelection(columns.isWide)
        if (atTop && rows.count > 0) list.setSelection(0)
        findViewById<View>(R.id.log_actions).visibility = if (rows.count == 0) View.GONE else View.VISIBLE
        clear.isEnabled = rows.count > 0
        clear.visibility = if (clear.isEnabled) View.VISIBLE else View.GONE
        export.visibility = clear.visibility
    }

    private fun renderSelection(wide: Boolean) {
        // New events are prepended. Only replace a selection after eviction or a clear.
        if (wide || rows.items.isEmpty()) {
            entryDialog?.dismiss()
            entryDialog = null
        }
        if (rows.items.isEmpty()) selectedId = 0L
        val entry = if (wide) {
            rows.items.firstOrNull { it.id == selectedId } ?: rows.items.firstOrNull()
        } else null
        details.visibility = if (entry == null) View.GONE else View.VISIBLE
        if (entry != displayed) {
            displayed = entry
            if (entry != null) {
                selectedId = entry.id
                text(R.id.log_detail_title).apply {
                    text = format.title(entry)
                    setEventIcon(entry.event)
                }
                text(R.id.log_detail_body).text = format.details(entry)
            } else {
                text(R.id.log_detail_title).text = null
                text(R.id.log_detail_body).text = null
            }
            details.scrollTo(0, 0)
        }
        rows.notifyDataSetChanged()
    }

    private inner class LogAdapter : BaseAdapter() {
        var items: List<ConnectionLog.Entry> = emptyList()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].id
        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.log_entry, parent, false)
            val entry = getItem(position)
            view.isActivated = entry.id == displayed?.id
            view.stateDescription = if (view.isActivated) getString(R.string.log_selected) else null
            view.findViewById<TextView>(R.id.log_event).apply {
                text = format.title(entry)
                setEventIcon(entry.event)
            }
            view.findViewById<TextView>(R.id.log_time).text = format.time(entry)
            view.findViewById<TextView>(R.id.log_context).text = format.metadata(entry)
            view.findViewById<TextView>(R.id.log_reason).showText(format.reason(entry))
            view.findViewById<TextView>(R.id.log_fault).showText(format.code(entry))
            return view
        }
    }

    private companion object {
        const val SAVE = 1
        const val SELECTED_ID = "selectedLogId"
    }
}

private val LogEvent.icon: Int
    get() = when (this) {
        LogEvent.TIMER_SET, LogEvent.TIMER_OFF, LogEvent.EXPIRED -> R.drawable.ic_timer
        LogEvent.STOPPED -> R.drawable.ic_stop
        LogEvent.VPN_REAPPROVED, LogEvent.VPN_AUTO_REAPPROVED -> R.drawable.ic_shield
        LogEvent.PROBE_OK, LogEvent.PROBE_SKIPPED -> R.drawable.ic_globe
        LogEvent.CLASSIC_SEARCH, LogEvent.CLASSIC_VISIBLE, LogEvent.CLASSIC_HIDDEN,
        LogEvent.CODED_TUNING, LogEvent.CODED_FALLBACK -> R.drawable.ic_bluetooth
        LogEvent.DNS_OK -> R.drawable.ic_dns
        LogEvent.STANDBY, LogEvent.STANDBY_LOW, LogEvent.STANDBY_FAST -> R.drawable.ic_clock
        else -> if (issue) R.drawable.ic_log_warning else R.drawable.ic_log_pulse
    }

private fun TextView.setEventIcon(event: LogEvent) {
    setCompoundDrawablesRelativeWithIntrinsicBounds(event.icon, 0, 0, 0)
    compoundDrawableTintList = context.getColorStateList(event.color)
}

internal fun Activity.showLogDetails(format: LogText, entry: ConnectionLog.Entry): AlertDialog =
    AlertDialog.Builder(this)
        .setIcon(getDrawable(entry.event.icon)?.mutate()?.apply { setTint(getColor(entry.event.color)) })
        .setTitle(format.title(entry))
        .setMessage(format.details(entry))
        .setPositiveButton(android.R.string.ok, null)
        .show()

internal fun TextView.showText(value: String?) {
    text = value
    visibility = if (value == null) View.GONE else View.VISIBLE
}
