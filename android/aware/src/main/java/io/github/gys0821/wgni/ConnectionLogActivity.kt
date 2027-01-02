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
    private val list by lazy { findViewById<ListView>(R.id.log_entries) }
    private val clear by lazy { findViewById<Button>(R.id.clear_log) }
    private val export by lazy { findViewById<Button>(R.id.export_log) }
    private val rows by lazy { LogAdapter() }
    private var subscription: AutoCloseable? = null
    private var dialog: AlertDialog? = null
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
        list.setOnItemClickListener { _, _, position, _ -> dialog = showLogDetails(format, rows.getItem(position)) }
        export.setOnClickListener { exportLog() }
        clear.setOnClickListener {
            dialog = AlertDialog.Builder(this)
                .setTitle(R.string.log_clear_title)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.log_clear) { _, _ -> history.clear() }
                .show()
        }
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
        dialog?.dismiss()
        dialog = null
        super.onStop()
    }

    private fun refresh() {
        val atTop = !list.canScrollVertically(-1)
        rows.items = history.entries()
        rows.notifyDataSetChanged()
        if (atTop && rows.count > 0) list.setSelection(0)
        findViewById<View>(R.id.log_actions).visibility = if (rows.count == 0) View.GONE else View.VISIBLE
        clear.isEnabled = rows.count > 0
        clear.visibility = if (clear.isEnabled) View.VISIBLE else View.GONE
        export.visibility = clear.visibility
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
            view.findViewById<TextView>(R.id.log_event).apply {
                text = format.title(entry)
                compoundDrawableTintList = getColorStateList(entry.event.color)
            }
            view.findViewById<TextView>(R.id.log_time).text = format.time(entry)
            view.findViewById<TextView>(R.id.log_context).text = format.metadata(entry)
            view.findViewById<TextView>(R.id.log_reason).showText(format.reason(entry))
            view.findViewById<TextView>(R.id.log_fault).showText(format.code(entry))
            return view
        }
    }

    private companion object { const val SAVE = 1 }
}

internal fun Activity.showLogDetails(format: LogText, entry: ConnectionLog.Entry): AlertDialog =
    AlertDialog.Builder(this)
        .setTitle(format.title(entry))
        .setMessage(format.details(entry))
        .setPositiveButton(android.R.string.ok, null)
        .show()

internal fun TextView.showText(value: String?) {
    text = value
    visibility = if (value == null) View.GONE else View.VISIBLE
}
