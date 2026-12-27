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
import android.widget.TextView
import java.util.concurrent.Executors

internal fun Context.appRouteSummary(selection: AppRouteSelection?): String {
    if (selection == null) return getString(R.string.app_routes_invalid)
    if (!selection.enabled) return getString(R.string.app_routes_off)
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

    fun search(text: String): List<RouteChoice> {
        val term = text.trim()
        // A search result includes the other packages affected by that tap.
        return groups.values.filter { group ->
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
    private val save by lazy { findViewById<Button>(R.id.app_route_save) }
    private val search by lazy { findViewById<EditText>(R.id.app_route_search) }
    private var draft: AppRouteDraft? = null
    private var saving = false
    private var rows: Rows? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (!BuildConfig.APP_ROUTES || !Link.canEditAppRoutes) return finish()
        showScreen(R.layout.app_routes)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.app_route_cancel).setOnClickListener { finish() }
        save.setOnClickListener { confirm() }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refresh()
        })
        val previous = lastNonConfigurationInstance as? AppRouteSelection
        worker.execute {
            val loaded = try {
                AppRouteDraft(resolver.choices(), previous ?: store.readForDisplay())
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
                rows = Rows(loaded)
                findViewById<ListView>(R.id.app_route_list).adapter = rows
                refresh()
            }
        }
    }

    override fun onRetainNonConfigurationInstance() = draft?.snapshot() ?: lastNonConfigurationInstance

    private fun refresh() {
        val edit = draft ?: return
        val enabled = Link.canEditAppRoutes && !saving
        val shown = edit.search(search.text.toString())
        rows?.apply {
            data = shown
            notifyDataSetChanged()
        }
        save.isEnabled = enabled && edit.count > 0
        message.text = when {
            !Link.canEditAppRoutes -> getString(R.string.app_routes_locked)
            saving -> getString(R.string.app_route_verifying)
            else -> listOfNotNull(
                getString(R.string.app_route_count, edit.count),
                if (edit.review) getString(R.string.app_routes_invalid) else null,
                if (shown.isEmpty()) getString(R.string.app_route_empty) else null
            ).joinToString("\n")
        }
    }

    private fun confirm() {
        if (!Link.canEditAppRoutes || saving) return
        val selection = draft?.snapshot()?.takeIf { it.enabled } ?: return
        val version = Link.sessionVersion
        saving = true
        refresh()
        worker.execute {
            val valid = try {
                resolver.resolve(selection) != null
            } catch (_: IllegalStateException) {
                false
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                saving = false
                if (!valid) {
                    refresh()
                    message.setText(R.string.app_routes_invalid)
                } else if (version == Link.sessionVersion && store.save(selection)) {
                    finish()
                } else refresh()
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
            row.isEnabled = Link.canEditAppRoutes && !saving
            row.text = SpannableStringBuilder(app.label).apply {
                val start = length
                append('\n').append(app.packageName)
                if (edit.shared(app)) append('\n').append(getString(R.string.app_route_shared))
                setSpan(ForegroundColorSpan(getColor(R.color.secondary)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(0.9f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            row.setOnClickListener {
                if (Link.canEditAppRoutes && !saving) edit.select(app, row.isChecked)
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
