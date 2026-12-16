package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.aware.WifiAwareManager
import android.os.Build

internal enum class Transport(val label: Int, val intro: Int) {
    AWARE(R.string.transport_name, R.string.aware_intro),
    CLASSIC(R.string.transport_classic, R.string.classic_intro),
    CODED(R.string.transport_coded, R.string.coded_intro),
    AUTO(R.string.transport_auto, R.string.auto_intro),
    IOS_BLE(R.string.ios_ble, R.string.ios_ble_intro),
    IOS_AWARE(R.string.ios_aware, R.string.ios_aware_intro);

    val isBluetooth get() = this == CLASSIC || this == CODED || this == IOS_BLE
    val isIos get() = this == IOS_BLE || this == IOS_AWARE
    val isAware get() = this == AWARE || this == IOS_AWARE
    fun selectable(host: Boolean) = if (host) !isIos else this != AUTO
    val permissionError get() = when (this) {
        AUTO -> R.string.auto_unavailable
        AWARE, IOS_AWARE -> R.string.permission
        else -> R.string.bt_permission
    }

    fun permissions(host: Boolean): List<String> = when {
        this == AUTO -> if (host) AWARE.permissions(true) + CLASSIC.permissions(true) else emptyList()
        isAware -> listOf(if (Build.VERSION.SDK_INT >= 33) NEARBY_WIFI_DEVICES else ACCESS_FINE_LOCATION)
        Build.VERSION.SDK_INT < 31 -> if (host) emptyList() else listOf(ACCESS_FINE_LOCATION)
        host -> listOf(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE)
        else -> listOf(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
    }
}

internal fun Context.hasTransportPermissions(transport: Transport, host: Boolean): Boolean {
    if (transport == Transport.AUTO) return host && autoMethods().isNotEmpty()
    return transport.permissions(host).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
}

internal fun Context.companionEnabled() =
    packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) &&
        getSharedPreferences("choices", Context.MODE_PRIVATE).getBoolean("bt_app_network", true)

// Extra permissions are requested only at explicit setup. Neither optional
// discovery nor the app compatibility link is required for a Bluetooth session.
internal fun Context.companionAvailable(host: Boolean, requireGrants: Boolean = true): Boolean = try {
    companionEnabled() && (!requireGrants || hasTransportPermissions(Transport.AWARE, host)) &&
        awareLocationEnabled() && awareError() == null
} catch (_: RuntimeException) {
    false
}

internal fun Context.setupPermissions(method: Transport, host: Boolean): Set<String> {
    val methods = if (method == Transport.AUTO && host) autoMethods(requireGrants = false) else setOf(method)
    return buildSet {
        methods.forEach { addAll(it.permissions(host)) }
        if (method.isBluetooth && !method.isIos && companionAvailable(host, requireGrants = false)) {
            addAll(Transport.AWARE.permissions(host))
        }
        if (Transport.CLASSIC in methods && packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            if (Build.VERSION.SDK_INT >= 31) add(if (host) BLUETOOTH_SCAN else BLUETOOTH_ADVERTISE)
            else if (host && awareLocationEnabled()) add(ACCESS_FINE_LOCATION)
        }
    }
}

// Offer only radios that are usable now. Before prompting, check hardware and
// settings independently of runtime permissions so one denial cannot block the others.
internal fun Context.autoMethods(requireGrants: Boolean = true): Set<Transport> =
    Transport.entries.filterTo(linkedSetOf()) { method ->
        !method.isIos && method != Transport.AUTO && (!requireGrants || hasTransportPermissions(method, true)) &&
            transportError(method, true) == null && (method != Transport.AWARE || awareLocationEnabled())
    }

internal fun Context.awareLocationEnabled() = Build.VERSION.SDK_INT >= 33 ||
    getSystemService(LocationManager::class.java)?.isLocationEnabled == true

internal fun Context.awareError(): Int? = when {
    !packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) -> R.string.unsupported
    getSystemService(WifiAwareManager::class.java)?.isAvailable != true -> R.string.unavailable
    else -> null
}

internal fun Context.transportError(transport: Transport, host: Boolean): Int? {
    if (transport == Transport.AUTO) {
        return if (host && autoMethods(requireGrants = false).isNotEmpty()) null else R.string.auto_unavailable
    }
    if (transport.isIos && host) return R.string.ios_receiver
    if (transport == Transport.IOS_AWARE && Build.VERSION.SDK_INT < 34) return R.string.ios_unsupported
    if (transport.isAware) return awareError()
    val coded = transport == Transport.CODED
    val feature = if (coded || transport == Transport.IOS_BLE) PackageManager.FEATURE_BLUETOOTH_LE else PackageManager.FEATURE_BLUETOOTH
    val unsupported = when (transport) {
        Transport.CODED -> R.string.coded_unsupported
        Transport.IOS_BLE -> R.string.ios_ble_unsupported
        else -> R.string.bt_unsupported
    }
    if (!packageManager.hasSystemFeature(feature)) return unsupported
    val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return unsupported
    return when {
        !adapter.isEnabled -> R.string.bt_disabled
        coded && (!adapter.isLeCodedPhySupported || !adapter.isLeExtendedAdvertisingSupported) -> unsupported
        !host && Build.VERSION.SDK_INT < 31 &&
            getSystemService(LocationManager::class.java)?.isLocationEnabled != true -> R.string.bt_permission
        else -> null
    }
}
