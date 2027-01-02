package io.github.gys0821.wgni

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject

// B's view of its default network. Keep only flags, never Network objects,
// identifiers, addresses or details about other apps.
internal data class AppConnectivity(
    val vpn: Boolean? = null,
    val internet: Boolean? = null,
    val validated: Boolean? = null,
    val legacyConnected: Boolean? = null
) {
    fun json(): JSONObject = JSONObject()
        .put("vpn", vpn).put("internet", internet)
        .put("validated", validated).put("legacyConnected", legacyConnected)

    companion object {
        // This legacy call reports an underlying network even when the modern
        // default is a VPN. No NetworkInfo means offline to apps using that API.
        @Suppress("DEPRECATION")
        private fun legacyConnected(cm: ConnectivityManager): Boolean? = try {
            cm.activeNetworkInfo?.isConnected == true
        } catch (_: RuntimeException) {
            null
        }

        fun read(cm: ConnectivityManager): AppConnectivity {
            val sample = AppConnectivity(legacyConnected = legacyConnected(cm))
            return try {
                val network = cm.activeNetwork ?: return sample.copy(vpn = false)
                val caps = cm.getNetworkCapabilities(network) ?: return sample
                if (!caps.canProbe(host = false)) return sample.copy(vpn = false)
                sample.copy(vpn = true,
                    internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            } catch (_: RuntimeException) {
                sample
            }
        }

        fun fromJson(data: JSONObject): AppConnectivity = with(data) {
            AppConnectivity(
                vpn = opt("vpn") as? Boolean,
                internet = opt("internet") as? Boolean,
                validated = opt("validated") as? Boolean,
                legacyConnected = opt("legacyConnected") as? Boolean
            )
        }
    }
}
