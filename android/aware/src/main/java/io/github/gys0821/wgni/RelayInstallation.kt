package io.github.gys0821.wgni

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

// This checks installation, not whether the external VPN applies to the
// helper. The service must check its own active VPN before accepting traffic.
internal object RelayInstallation {
    const val PACKAGE = "${BuildConfig.APPLICATION_ID}.helper"
    const val PERMISSION = "$PACKAGE.BIND_RELAY"

    val component get() = ComponentName(PACKAGE, RelayContract.SERVICE)

    class Details(val version: String, val build: Long, val launcher: Intent?)

    // The optional screen and build recommendation never gate service binding.
    // Only return a launcher for the exact companion that passed the service checks.
    fun details(context: Context): Details? {
        if (!available(context)) return null
        return try {
            val info = context.packageManager.getPackageInfo(PACKAGE, PackageManager.GET_ACTIVITIES)
            val launcher = info.activities?.firstOrNull {
                it.name == RelayContract.STATUS_ACTIVITY && it.enabled && it.exported
            }?.let {
                Intent.makeMainActivity(ComponentName(PACKAGE, it.name)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            Details(info.versionName.orEmpty(), info.longVersionCode, launcher)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun available(context: Context): Boolean {
        if (!BuildConfig.APP_ROUTES) return false
        val pm = context.packageManager
        return try {
            val info = pm.getServiceInfo(component, PackageManager.GET_META_DATA)
            val app = info.applicationInfo ?: return false
            val metadata = info.metaData ?: return false
            info.exported && info.enabled && app.enabled &&
                app.uid > 0 && app.uid != context.applicationInfo.uid &&
                info.permission == PERMISSION &&
                metadata.getInt(RelayContract.VERSION_KEY) == RelayContract.VERSION &&
                metadata.getString(RelayContract.CLIENT_KEY) == context.packageName &&
                pm.checkSignatures(context.packageName, PACKAGE) == PackageManager.SIGNATURE_MATCH
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
