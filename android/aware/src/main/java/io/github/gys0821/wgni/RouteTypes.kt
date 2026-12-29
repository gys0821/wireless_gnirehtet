package io.github.gys0821.wgni

import java.io.Closeable
import java.net.InetSocketAddress

internal data class RouteRef(val id: Int, val epoch: Long)
internal data class RouteGrant(val key: String, val id: Int, val caps: Int)

internal typealias SocketOwner = (Int, InetSocketAddress, InetSocketAddress) -> Int

// A successful enqueue transfers the exact-length IP buffer to the connector.
// Outgoing data and responses never include the route header.
internal class OwnedPacket(val bytes: ByteArray)

internal interface RouteConnector : Closeable {
    val ref: RouteRef
    fun trySend(packet: OwnedPacket): Boolean
}

// Applies only to TCP data reads. Closing a route must always bypass flow control.
internal interface FlowControlledRoute {
    fun setReadPaused(paused: Boolean)
    fun relayStats(): RelayStats? = null
}

// Never put a network handle, authorization or app identity in an intent,
// saved view state or history for reapproval. Tokens are compared by identity.
internal class VpnCandidate
internal data class VpnRecoveryState(
    val candidate: VpnCandidate?, val sameNetwork: Boolean, val autoPending: Boolean = false
)

internal interface VpnReapproval {
    val automatic: Boolean get() = false
    fun stopAutomatic() = Unit
    fun status(): VpnRecoveryState?
    fun approve(candidate: VpnCandidate): Boolean
}

internal sealed interface VpnRouteEvent {
    data class Blocked(val reason: VpnBlockReason, val before: VpnStage) : VpnRouteEvent
    data object Reapproved : VpnRouteEvent
    data object AutoReapproved : VpnRouteEvent
}

// Local setup only. A concrete backend owns its pairing storage, status
// protocol and tunnel lifetime. No credential goes into an intent or grant.
internal interface SharedVpnProvider {
    fun pairingCode(): String
    fun installed(): Boolean
    // Live reads must never need disk or package-manager I/O.
    fun liveStatus(): String?
    fun status(): String
}

// The ordinary app supplies this adapter. P0 has its own Application and probes.
internal interface AppRoutePlatform {
    val vpnProvider: SharedVpnProvider? get() = null
    fun ownerLookup(): SocketOwner
    fun registry(confirmedNetwork: Long, autoReapprove: Boolean = false,
                 event: (VpnRouteEvent) -> Unit = {}): RouteRegistry
}

internal class ReceiverRoutes(
    val policy: RoutePolicy,
    val owner: SocketOwner,
    val nanoTime: () -> Long = System::nanoTime,
    val status: (Boolean) -> Unit = {}
)
