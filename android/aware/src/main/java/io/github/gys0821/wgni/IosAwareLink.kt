package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.net.*
import android.net.wifi.aware.*
import android.net.wifi.aware.AwarePairingConfig.PAIRING_BOOTSTRAPPING_PIN_CODE_DISPLAY
import android.net.wifi.aware.AwarePairingConfig.PAIRING_BOOTSTRAPPING_PIN_CODE_KEYPAD
import android.net.wifi.aware.Characteristics.WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_128
import android.net.wifi.aware.Characteristics.WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_256
import android.os.Build
import android.os.Handler
import java.io.Closeable
import java.net.Inet6Address
import java.util.UUID

// Apple's pairing sheet and its NetworkListener publish separate instances of
// the same declared service. No WGNI secret is used during NAN discovery.
internal class IosAwareLink(
    context: Context,
    private val main: Handler,
    private val requestPin: ((String?) -> Unit) -> Unit,
    private val progress: (String) -> Unit,
    private val ready: (Network, Inet6Address, Int) -> Unit,
    private val fail: (Fault, Exception?) -> Unit
) : Closeable {
    private val cm = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val aware = context.getSystemService(WifiAwareManager::class.java)
    private var session: WifiAwareSession? = null
    private var discovery: SubscribeDiscoverySession? = null
    private var events: DiscoverySessionCallback? = null
    private var cipher = 0
    private var requested = false
    private var delivered = false
    private var closed = false
    private var restart: Runnable? = null

    private fun stop(fault: Fault, error: Exception? = null) {
        if (closed) return
        close()
        fail(fault, error)
    }

    private inline fun guarded(fault: Fault, action: () -> Unit) {
        if (closed) return
        try {
            action()
        } catch (e: RuntimeException) {
            stop(fault, e)
        }
    }

    @SuppressLint("MissingPermission")
    fun start() = guarded(Fault.AWARE_SESSION) {
        if (Build.VERSION.SDK_INT < 34 || aware == null) return stop(Fault.IOS_UNSUPPORTED)
        if (!aware.isAvailable) return stop(Fault.AWARE_SESSION)
        val caps = aware.characteristics
        if (caps?.isAwarePairingSupported != true) return stop(Fault.IOS_UNSUPPORTED)
        val suites = caps.supportedPairingCipherSuites
        cipher = when {
            suites and WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_128 != 0 -> WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_128
            suites and WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_256 != 0 -> WIFI_AWARE_CIPHER_SUITE_NCS_PK_PASN_256
            else -> return stop(Fault.IOS_UNSUPPORTED)
        }
        progress("discover")
        aware.attach(object : AttachCallback() {
            override fun onAttachFailed() = stop(Fault.AWARE_SESSION)
            override fun onAwareSessionTerminated() = stop(Fault.AWARE_SESSION)
            override fun onAttached(value: WifiAwareSession) {
                if (closed) return value.close()
                session = value
                guarded(Fault.IOS_PAIRING) { subscribe(null) }
            }
        }, main)
    }

    @TargetApi(34)
    @SuppressLint("MissingPermission")
    private fun subscribe(expectedAlias: String?) {
        val pairing = AwarePairingConfig.Builder()
            .setPairingSetupEnabled(expectedAlias == null)
            .setPairingCacheEnabled(true)
            .setPairingVerificationEnabled(true)
            .setBootstrappingMethods(PAIRING_BOOTSTRAPPING_PIN_CODE_KEYPAD)
            .build()
        val config = SubscribeConfig.Builder().setServiceName("_wgni._tcp")
            .setSubscribeType(SubscribeConfig.SUBSCRIBE_TYPE_ACTIVE)
            .setPairingConfig(pairing).build()
        val callbacks = Subscriber(expectedAlias)
        events = callbacks
        session!!.subscribe(config, callbacks, main)
    }

    private enum class Stage { SEARCH, BOOTSTRAP, PIN, PAIR, VERIFY, PATH }

    @TargetApi(34)
    private inner class Subscriber(private val expectedAlias: String?) : DiscoverySessionCallback() {
        private var stage = Stage.SEARCH
        private var selected: PeerHandle? = null
        private var alias: String? = null

        private fun matches(peer: PeerHandle, at: Stage) =
            this === events && peer == selected && stage == at

        override fun onSubscribeStarted(value: SubscribeDiscoverySession) {
            if (this !== events) value.close() else discovery = value
        }

        override fun onSessionConfigFailed() {
            if (this === events) stop(Fault.IOS_PAIRING)
        }

        override fun onSessionTerminated() {
            if (this === events && !delivered) stop(Fault.DISCOVERY_ENDED)
        }

        override fun onServiceDiscovered(info: ServiceDiscoveryInfo) = guarded(Fault.IOS_PAIRING) {
            if (this !== events || stage != Stage.SEARCH) return
            val peer = info.peerHandle
            val cached = info.pairedAlias
            if (expectedAlias != null && cached != expectedAlias) return
            if (!cached.isNullOrBlank()) {
                // Android starts verification automatically for a recognized identity.
                selected = peer
                alias = cached
                stage = Stage.VERIFY
                progress("verify")
                return
            }
            val config = info.pairingConfig ?: return
            if (!config.isPairingSetupEnabled ||
                config.bootstrappingMethods and PAIRING_BOOTSTRAPPING_PIN_CODE_DISPLAY == 0) return
            selected = peer
            stage = Stage.BOOTSTRAP
            progress("bootstrap")
            // The publisher advertises PIN display; the initiator has the keypad.
            discovery!!.initiateBootstrappingRequest(peer, PAIRING_BOOTSTRAPPING_PIN_CODE_KEYPAD)
        }

        override fun onBootstrappingSucceeded(peer: PeerHandle, method: Int) = guarded(Fault.IOS_PAIRING) {
            if (!matches(peer, Stage.BOOTSTRAP)) return
            if (method != PAIRING_BOOTSTRAPPING_PIN_CODE_KEYPAD &&
                method != PAIRING_BOOTSTRAPPING_PIN_CODE_DISPLAY) return stop(Fault.IOS_PAIRING)
            stage = Stage.PIN
            progress("pin")
            requestPin { value ->
                main.post { submit(peer, value) }
            }
        }

        private fun submit(peer: PeerHandle, pin: String?) = guarded(Fault.IOS_PAIRING) {
            if (!matches(peer, Stage.PIN)) return
            if (pin == null || pin.length != 6 || pin.any { it !in '0'..'9' }) return stop(Fault.IOS_PAIRING)
            val name = "WGNI-" + UUID.randomUUID().toString().take(12)
            alias = name
            stage = Stage.PAIR
            progress("pair")
            discovery!!.initiatePairingRequest(peer, name, cipher, pin)
        }

        override fun onPairingSetupSucceeded(peer: PeerHandle, pairedAlias: String) {
            if (!matches(peer, Stage.PAIR)) return
            if (pairedAlias != alias) return stop(Fault.IOS_PAIRING)
            // Pairing completion can precede the follow-up identity key exchange.
            // Keep the radio session alive for it, then look only for the newly
            // paired iPhone's listener. The pairing sheet is not a TCP server.
            events = null
            progress("verify")
            val next = Runnable {
                guarded(Fault.IOS_PAIRING) {
                    restart = null
                    discovery?.close()
                    discovery = null
                    subscribe(pairedAlias)
                }
            }
            restart = next
            main.postDelayed(next, 5000)
        }

        override fun onPairingVerificationSucceed(peer: PeerHandle, pairedAlias: String) {
            if (!matches(peer, Stage.VERIFY)) return
            if (pairedAlias != alias) return stop(Fault.IOS_PAIRING)
            stage = Stage.PATH
            guarded(Fault.DATA_UNAVAILABLE) { requestPath(peer) }
        }

        override fun onBootstrappingFailed(peer: PeerHandle) {
            if (matches(peer, Stage.BOOTSTRAP)) stop(Fault.IOS_PAIRING)
        }

        override fun onPairingSetupFailed(peer: PeerHandle) {
            if (matches(peer, Stage.PAIR)) stop(Fault.IOS_PAIRING)
        }

        override fun onPairingVerificationFailed(peer: PeerHandle) {
            if (matches(peer, Stage.VERIFY)) stop(Fault.IOS_PAIRING)
        }
    }

    private fun requestPath(peer: PeerHandle) {
        // Aware derives the pairing keys itself. Setting a separate Android
        // passphrase here would require a matching PSK API on iOS. The caller
        // must also complete WGNI mutual authentication before opening TUN.
        val spec = WifiAwareNetworkSpecifier.Builder(requireNotNull(discovery), peer).build()
        val network = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec).build()
        cm.requestNetwork(network, path, main, 30000)
        requested = true
        progress("path")
    }

    private val path = object : ConnectivityManager.NetworkCallback() {
        private var peer: Inet6Address? = null
        private var scope = 0
        private var port = DATA_PORT

        override fun onUnavailable() = stop(Fault.DATA_UNAVAILABLE)
        override fun onLost(network: Network) = stop(Fault.DATA_LOST)

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (closed || delivered) return
            val info = caps.transportInfo as? WifiAwareNetworkInfo ?: return
            if (info.transportProtocol != -1 && info.transportProtocol != 6) return stop(Fault.PEER_CHECK)
            if (info.port !in 0..65535) return stop(Fault.PEER_CHECK)
            port = info.port.takeIf { it > 0 } ?: DATA_PORT
            peer = info.peerIpv6Addr?.takeIf { it.isLinkLocalAddress }
            dispatch(network)
        }

        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) {
            if (closed || delivered) return
            scope = props.linkAddresses.map { it.address }.filterIsInstance<Inet6Address>()
                .firstOrNull { it.isLinkLocalAddress }?.scopeId ?: 0
            dispatch(network)
        }

        private fun dispatch(network: Network) {
            val address = peer ?: return
            val zone = address.scopeId.takeIf { it > 0 } ?: scope
            if (zone <= 0) return
            delivered = true
            ready(network, Inet6Address.getByAddress(null, address.address, zone), port)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        events = null
        restart?.let(main::removeCallbacks)
        if (requested) runCatching { cm.unregisterNetworkCallback(path) }
        runCatching { discovery?.close() }
        runCatching { session?.close() }
    }
}
