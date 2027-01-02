package io.github.gys0821.wgni

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast

// The default in VPN settings is a suggestion. Each new share must be
// authorized for the exact network present when the prompt was shown.
internal fun Activity.vpnSessionConsent(
    routes: AppRouteStore,
    intent: Intent,
    current: (DialogInterface) -> Boolean,
    start: (Intent) -> Unit
): AlertDialog {
    val cm = getSystemService(ConnectivityManager::class.java)
    fun currentVpn() = cm?.activeNetwork?.takeIf {
        cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }?.networkHandle ?: 0L
    val handle = currentVpn()
    val session = Link.sessionVersion
    val prompt = AlertDialog.Builder(this).setTitle(R.string.app_routes_title)
    val auto = if (handle == 0L) {
        prompt.setMessage(R.string.app_routes_no_vpn)
        null
    } else {
        val view = layoutInflater.inflate(R.layout.app_route_approval, null, false)
        prompt.setView(view)
        val hint = view.findViewById<TextView>(R.id.app_route_approval_hint)
        view.findViewById<CheckBox>(R.id.app_route_auto_reapprove).apply {
            setOnCheckedChangeListener { _, checked ->
                hint.setText(if (checked) R.string.vpn_default_detail else R.string.vpn_manual_detail)
                view.findViewById<View>(R.id.app_route_approval_warning).visibility =
                    if (checked) View.VISIBLE else View.GONE
            }
            isChecked = routes.automaticDefault()
        }
    }
    return prompt.setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.allow) { source, _ ->
            if (!current(source) || session != Link.sessionVersion || !routes.providerAllowed()) {
                return@setPositiveButton
            }
            if (handle != 0L && currentVpn() != handle) {
                Toast.makeText(this, R.string.app_routes_reapprove_failed, Toast.LENGTH_LONG).show()
                return@setPositiveButton
            }
            if (auto?.isChecked == true) intent.putExtra("appRouteAutoReapprove", true)
            start(intent.putExtra("appRouteVpnHandle", handle))
        }.create()
}
