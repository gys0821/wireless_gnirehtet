package io.github.gys0821.wgni

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import java.util.concurrent.Executors

internal fun Context.appRouteSummary(selection: AppRouteSelection?): String {
    if (selection == null) return getString(R.string.app_routes_invalid)
    if (!selection.enabled) return if (selection.rules.isEmpty()) getString(R.string.app_routes_off)
        else getString(R.string.app_routes_off_saved, selection.rules.size)
    val status = when {
        Link.provider != false -> R.string.app_routes_enabled
        Link.appVpnReady == true -> R.string.app_routes_ready
        Link.appVpnReady == false -> R.string.app_routes_blocked
        else -> R.string.app_routes_waiting
    }
    return getString(R.string.app_routes_summary, selection.rules.size, getString(status))
}

// Editing a row affects all visible packages sharing that UID. Retain only
// signed package identities across rotation, never a stale UID selection.
internal class AppRouteDraft(private val apps: List<RouteChoice>, saved: AppRouteSelection?) {
    private val groups = apps.sortedWith(compareBy<RouteChoice> { it.label.lowercase() }.thenBy { it.packageName })
        .groupBy { it.identity.uid }
    private val checked = mutableSetOf<Int>()
    var review = saved == null
        private set

    init {
        val byName = apps.associateBy { it.packageName }
        for (rule in saved?.rules.orEmpty()) {
            val app = byName[rule.packageName]
            if (app == null || !app.identity.matches(rule.signers)) review = true
            else checked.add(app.identity.uid)
        }
    }

    val count get() = checked.sumOf { groups.getValue(it).size }
    fun shared(app: RouteChoice) = groups.getValue(app.identity.uid).size > 1
    fun selected(app: RouteChoice) = app.identity.uid in checked
    fun select(app: RouteChoice, enabled: Boolean) {
        if (enabled) checked.add(app.identity.uid) else checked.remove(app.identity.uid)
    }

    fun search(text: String, selectedOnly: Boolean = false): List<RouteChoice> {
        val term = text.trim()
        // A search result includes the other packages affected by that tap.
        return groups.values.filter { group ->
            (!selectedOnly || selected(group.first())) &&
                group.any { it.label.contains(term, true) || it.packageName.contains(term, true) }
        }.sortedByDescending { selected(it.first()) }.flatten()
    }

    fun snapshot() = AppRouteSelection(checked.isNotEmpty(), apps.filter(::selected).map { it.rule() })
}

class AppRouteActivity : WgniActivity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val resolver by lazy { AppRouteResolver(applicationContext) }
    private val store by lazy { AppRouteStore(applicationContext) }
    private val message by lazy { findViewById<TextView>(R.id.app_route_message) }
    private val enable by lazy { findViewById<CheckBox>(R.id.app_route_enable_after_save) }
    private val save by lazy { findViewById<Button>(R.id.app_route_save) }
    private val search by lazy { findViewById<EditText>(R.id.app_route_search) }
    private val selected by lazy { findViewById<RadioButton>(R.id.app_route_selected) }
    private val clear by lazy { findViewById<View>(R.id.app_route_clear) }
    private val list by lazy { findViewById<ListView>(R.id.app_route_list) }
    private var draft: AppRouteDraft? = null
    private var review = false
    private lateinit var original: ReceiverEdit
    private var saving = false
    private var submission = 0
    private var rows: Rows? = null

    // Keep the query in memory across rotation, never in saved instance state.
    private data class Retained(
        val selection: AppRouteSelection?, val query: String, val selectedOnly: Boolean, val review: Boolean,
        val original: ReceiverEdit, val enableAfterSave: Boolean
    )

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (!BuildConfig.APP_ROUTES || !Link.canEditReceiverRoutes) return finish()
        showScreen(R.layout.app_routes)
        val previous = lastNonConfigurationInstance as? Retained
        original = previous?.original ?: ReceiverEdit(store.readForDisplay())
        enable.isChecked = previous?.enableAfterSave ?: (original.saved?.enabled != false ||
            original.saved?.rules.isNullOrEmpty())
        enable.setOnCheckedChangeListener { _, _ -> refresh() }
        val heading = findViewById<View>(R.id.app_route_heading)
        findViewById<View>(R.id.root).addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            // Make room for the list in landscape and above the keyboard.
            val height = view.height - view.paddingTop - view.paddingBottom
            val dp = height / resources.displayMetrics.density
            heading.visibility = if (dp < 380) View.GONE else View.VISIBLE
            enable.visibility = if (dp >= 320 && original.saved?.enabled == false) View.VISIBLE else View.GONE
        }
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.app_route_cancel).setOnClickListener { finish() }
        save.setOnClickListener { confirm() }
        review = previous?.review == true
        selected.text = getString(R.string.app_route_count, 0)
        if (previous?.selectedOnly == true) selected.isChecked = true
        findViewById<RadioGroup>(R.id.app_route_filter).setOnCheckedChangeListener { _, _ ->
            refresh()
            list.setSelection(0)
        }
        clear.setOnClickListener { search.text.clear() }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                clear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                refresh()
                list.setSelection(0)
            }
        })
        if (previous != null) search.setText(previous.query)
        worker.execute {
            val loaded = try {
                AppRouteDraft(resolver.choices(), previous?.selection ?: original.saved)
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (loaded == null) {
                    message.setText(R.string.app_route_failed)
                    return@runOnUiThread
                }
                draft = loaded
                review = review || loaded.review
                rows = Rows(loaded)
                list.adapter = rows
                refresh()
            }
        }
    }

    override fun onRetainNonConfigurationInstance(): Any? {
        if (isFinishing) return null
        val selection = draft?.snapshot() ?: (lastNonConfigurationInstance as? Retained)?.selection
        return Retained(selection, search.text.toString(), selected.isChecked, review, original, enable.isChecked)
    }

    private fun refresh() {
        val edit = draft ?: return
        val enabled = original.current && !saving
        val shown = edit.search(search.text.toString(), selected.isChecked)
        val count = edit.count
        selected.text = getString(R.string.app_route_count, count)
        rows?.apply {
            data = shown
            notifyDataSetChanged()
        }
        save.isEnabled = enabled && count > 0
        enable.isEnabled = enabled
        save.setText(when {
            !enable.isChecked -> R.string.app_route_save_only
            original.saved?.enabled == true -> R.string.app_route_update
            Link.provider == false -> R.string.app_route_save_live
            else -> R.string.app_route_save
        })
        message.text = when {
            !original.current -> getString(R.string.app_route_session_changed)
            saving -> getString(R.string.app_route_verifying)
            review -> getString(R.string.app_routes_invalid)
            selected.isChecked && count == 0 -> getString(R.string.vpn_picker_no_selection)
            shown.isEmpty() -> getString(R.string.app_route_empty)
            else -> ""
        }
        message.setTextColor(getColor(if (review || !original.current) R.color.status_warn else R.color.secondary))
        message.visibility = if (message.text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun confirm() {
        if (!original.current || saving) return
        val selection = draft?.snapshot()?.takeIf { it.enabled } ?: return
        val applyVpn = enable.isChecked
        val request = ++submission
        saving = true
        refresh()
        val serviceValidates = applyVpn && Link.receiverRoutes != null
        worker.execute {
            val valid = serviceValidates || try {
                resolver.resolve(selection) != null
            } catch (_: IllegalStateException) {
                false
            }
            runOnUiThread {
                if (isDestroyed || isFinishing || request != submission) return@runOnUiThread
                saving = false
                if (valid && original.save(store, selection.copy(enabled = applyVpn))) {
                    finish()
                } else {
                    review = true
                    refresh()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        Link.listener = ::refresh
        refresh()
    }

    override fun onPause() {
        submission++
        saving = false
        if (Link.listener == ::refresh) Link.listener = null
        super.onPause()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private inner class Rows(private val edit: AppRouteDraft) : BaseAdapter() {
        var data = emptyList<RouteChoice>()
        private val iconSize = (36 * resources.displayMetrics.density).toInt()
        private val icons = LruCache<String, Drawable.ConstantState>(32)

        override fun getCount() = data.size
        override fun getItem(position: Int) = data[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val row = recycled as? CheckBox ?:
                layoutInflater.inflate(R.layout.app_route_row, parent, false) as CheckBox
            val app = getItem(position)
            row.isChecked = edit.selected(app)
            row.isEnabled = original.current && !saving
            row.text = SpannableStringBuilder(app.label).apply {
                val start = length
                append('\n').append(app.packageName)
                if (edit.shared(app)) append('\n').append(getString(R.string.app_route_shared))
                setSpan(ForegroundColorSpan(getColor(R.color.secondary)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(0.9f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            row.setOnClickListener {
                if (original.current && !saving) edit.select(app, row.isChecked)
                refresh()
            }
            val name = app.packageName
            row.tag = name
            val icon = icons.get(name)?.newDrawable(resources)
            showIcon(row, icon)
            if (icon == null && !worker.isShutdown) {
                worker.execute {
                    val image = try {
                        packageManager.getApplicationIcon(name)
                    } catch (_: PackageManager.NameNotFoundException) {
                        return@execute
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        image.constantState?.let { icons.put(name, it) }
                        if (row.tag == name) showIcon(row, image)
                    }
                }
            }
            return row
        }

        private fun showIcon(row: CheckBox, icon: Drawable?) {
            icon?.setBounds(0, 0, iconSize, iconSize)
            row.setCompoundDrawablesRelative(icon, null, row.compoundDrawablesRelative[2], null)
        }
    }
}
