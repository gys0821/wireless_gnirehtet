package io.github.gys0821.wgni

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal const val APP_DIRECT_KEY = "direct"
internal const val APP_VPN_KEY = "android-vpn"

internal data class AppRouteRule(
    val packageName: String, val signers: Set<String>, val key: String = APP_VPN_KEY
)

internal data class AppRouteSelection(
    val enabled: Boolean = false, val rules: List<AppRouteRule> = emptyList()
)

// The UID and wire identifiers are deliberately absent from the persisted format.
internal class AppRouteStore(context: Context) {
    private val prefs = context.getSharedPreferences("choices", Context.MODE_PRIVATE)

    private companion object {
        const val RECEIVER = "receiver_app_routes_v2"
        const val PROVIDER = "provider_app_routes_allowed"
        const val AUTO_DEFAULT = "provider_vpn_reapproval_default"
        val digest = Regex("[a-f0-9]{64}")
    }

    // Do not clone the entire preferences map on each status refresh.
    private fun flag(key: String, default: Boolean) = try {
        prefs.getBoolean(key, default)
    } catch (_: ClassCastException) {
        false
    }

    fun providerAllowed() = flag(PROVIDER, false)

    // A session still requires explicit approval of the current network.
    // A stored preference cannot grant access. Malformed settings opt out.
    fun automaticDefault() = flag(AUTO_DEFAULT, true)

    fun setAutomaticDefault(enabled: Boolean) {
        if (Link.canEditAppRoutes && providerAllowed()) {
            prefs.edit().putBoolean(AUTO_DEFAULT, enabled).apply()
        }
    }

    fun setProviderAllowed(allowed: Boolean) {
        if (Link.canEditAppRoutes) prefs.edit().putBoolean(PROVIDER, allowed).apply()
    }

    private fun encode(selection: AppRouteSelection): String {
        check(!selection.enabled || selection.rules.isNotEmpty())
        val names = mutableSetOf<String>()
        val rules = JSONArray()
        for (rule in selection.rules.sortedBy { it.packageName }) {
            check(rule.packageName.isNotBlank() && names.add(rule.packageName))
            check(rule.key == APP_VPN_KEY)
            check(rule.signers.isNotEmpty() && rule.signers.all(digest::matches))
            rules.put(JSONObject().put("package", rule.packageName)
                .put("signers", JSONArray(rule.signers.sorted())).put("key", rule.key))
        }
        return JSONObject().put("version", 2).put("enabled", selection.enabled)
            .put("defaultKey", APP_DIRECT_KEY).put("rules", rules).toString()
    }

    // Only an absent setting means a new installation. Do not interpret a
    // corrupt or unsupported policy as consent to send everything directly.
    fun read(): AppRouteSelection {
        try {
            val raw = prefs.getString(RECEIVER, null) ?: return AppRouteSelection()
            val data = JSONObject(raw)
            val array = data.getJSONArray("rules")
            val rules = List(array.length()) { index ->
                val row = array.getJSONObject(index)
                val signers = row.getJSONArray("signers")
                AppRouteRule(row.getString("package"),
                    List(signers.length()) { signers.getString(it) }.toSet(), row.getString("key"))
            }
            val selection = AppRouteSelection(data.get("enabled") as Boolean, rules)
            // Also reject duplicate fields, trailing junk and JSON type coercion.
            check(encode(selection) == raw)
            return selection
        } catch (_: Exception) {
            error("Invalid app routing settings")
        }
    }

    fun readForDisplay(): AppRouteSelection? = try {
        read()
    } catch (_: IllegalStateException) {
        null
    }

    fun save(selection: AppRouteSelection): Boolean {
        if (!Link.canEditAppRoutes) {
            if (!Link.canEditReceiverRoutes) return false
            return Link.receiverRoutes?.invoke(selection) == true
        }
        prepareUpdate(selection).invoke()
        return true
    }

    // Validate and capture the exact bytes before detaching any sender.
    // LinkService publishes the new setting only once the old attempt is fenced.
    fun prepareUpdate(selection: AppRouteSelection): () -> Unit {
        val value = encode(selection)
        return { prefs.edit().putString(RECEIVER, value).apply() }
    }
}
