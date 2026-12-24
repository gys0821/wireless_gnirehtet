package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.content.Context
import android.net.*
import android.net.wifi.aware.*
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import java.io.Closeable
import java.net.Inet6Address

internal const val DATA_PORT = 31417
private const val REPLY_WAIT_MS = 5_000L
private const val NETWORK_WAIT_MS = 30_000
private const val MAX_MESSAGES = 3

// Discovery is public. Advertise only a protocol version, never the allowance
// identifier. Older peers use the original one-byte request and response.
internal object PeerProtocol {
    val capability get() = byteArrayOf(1)
    fun request(enhanced: Boolean) = if (enhanced) byteArrayOf(1, 1) else byteArrayOf(1)
    fun reply(enhanced: Boolean) = if (enhanced) byteArrayOf(2, 1) else byteArrayOf(2)
}

// All discovery callbacks and cleanup are serialized on the main handler.
internal class AwareLink(
    context: Context,
    private val main: Handler,
    private val host: Boolean,
    private val code: String,
    private val frequencies: (List<Int>) -> Unit,
    private val progress: () -> Unit,
    private val waitingReply: () -> Unit,
    private val rediscover: (Fault) -> Unit,
    private val ready: (Network, Inet6Address, Inet6Address) -> Unit,
    private val fail: (Int) -> Unit,
    private val disconnected: (Fault) -> Unit,
    private val port: Int = DATA_PORT
) : Closeable {
    private val cm = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val aware = requireNotNull(context.getSystemService(WifiAwareManager::class.java))
    private var session: WifiAwareSession? = null
    private var discovery: DiscoverySession? = null
    private var selected: PeerHandle? = null
    private var requested = false
    private var delivered = false
    var allowSetup: () -> Boolean = { true }
    var enhanced = false
        private set
    private var closed = false
    private var local: Inet6Address? = null
    private var remote: Inet6Address? = null

    // Android message IDs are local to the discovery session. Never reuse
    // one on a second exchange, even if the old network request has failed.
    private var exchangeStart: Long? = null
    private var lastMessageId = 0
    private var messagesSent = 0
    private var sendFailed = false
    private var sendSucceeded = false
    private fun exchanging(): Boolean {
        val start = exchangeStart ?: return false
        if (SystemClock.elapsedRealtime() - start < REPLY_WAIT_MS) return !delivered
        replyTimeout.run()
        return false
    }

    private val retryRequest = object : Runnable {
        override fun run() = guarded {
            if (!exchanging() || requested) return@guarded
            // Skip a missed slot instead of sending both retries in a burst.
            val last = requireNotNull(exchangeStart) + 3_000L
            val delay = last - SystemClock.elapsedRealtime()
            if (delay > 0) main.postDelayed(this, delay)
            sendMessage()
        }
    }

    private val replyTimeout = Runnable {
        if (!closed && !delivered && exchangeStart != null && allowSetup()) {
            cancelMessages()
            if (host) {
                // A failed reply may have been superseded by another request.
                // Otherwise leave the original 30-second network request alone.
                if (sendFailed) disconnected(Fault.DISCOVERY_SEND)
            } else if (!requested) {
                rediscover(if (sendFailed) Fault.DISCOVERY_SEND else Fault.DISCOVERY_REPLY)
            }
        }
    }

    private fun beginMessages() {
        if (closed) return
        exchangeStart = SystemClock.elapsedRealtime()
        messagesSent = 0
        sendSucceeded = false
        main.postDelayed(replyTimeout, REPLY_WAIT_MS)
        if (!host) main.postDelayed(retryRequest, 1_000L)
        sendMessage()
    }

    private fun sendMessage() {
        val payload = if (host) PeerProtocol.reply(enhanced) else PeerProtocol.request(enhanced)
        sendFailed = false
        messagesSent++
        discovery!!.sendMessage(requireNotNull(selected), ++lastMessageId, payload)
    }

    private fun cancelMessages() {
        exchangeStart = null
        main.removeCallbacks(retryRequest)
        main.removeCallbacks(replyTimeout)
    }

    private fun guarded(action: () -> Unit) {
        if (closed || (!delivered && !allowSetup())) return
        try {
            action()
        } catch (_: SecurityException) {
            fail(R.string.permission)
        } catch (_: RuntimeException) {
            fail(R.string.failed)
        }
    }

    @SuppressLint("MissingPermission")
    fun start() = guarded {
        aware.attach(object : AttachCallback() {
            override fun onAttachFailed() = guarded { fail(R.string.unavailable) }
            override fun onAwareSessionTerminated() = guarded { disconnected(Fault.AWARE_SESSION) }
            override fun onAttached(value: WifiAwareSession) {
                if (closed || !allowSetup()) {
                    value.close()
                    return
                }
                session = value
                guarded {
                    val name = PairCode.serviceName(code)
                    if (host) {
                        val config = PublishConfig.Builder().setServiceName(name)
                            .setServiceSpecificInfo(PeerProtocol.capability)
                            .setPublishType(PublishConfig.PUBLISH_TYPE_SOLICITED).build()
                        value.publish(config, events, main)
                    } else {
                        val config = SubscribeConfig.Builder().setServiceName(name)
                            .setSubscribeType(SubscribeConfig.SUBSCRIBE_TYPE_ACTIVE).build()
                        value.subscribe(config, events, main)
                    }
                }
            }
        }, main)
    }

    private val events = object : DiscoverySessionCallback() {
        private fun opened(value: DiscoverySession) {
            if (closed || !allowSetup()) value.close() else discovery = value
        }
        override fun onPublishStarted(value: PublishDiscoverySession) = opened(value)
        override fun onSubscribeStarted(value: SubscribeDiscoverySession) = opened(value)
        override fun onSessionConfigFailed() = guarded { fail(R.string.failed) }
        override fun onSessionTerminated() = guarded {
            // Discovery may end while the established data path still works.
            // Once delivered, monitor the data path and the peer socket directly.
            if (!delivered) disconnected(Fault.DISCOVERY_ENDED)
        }
        override fun onMessageSendFailed(messageId: Int) = guarded {
            if (exchanging() && !sendSucceeded && messageId == lastMessageId) sendFailed = true
        }
        override fun onMessageSendSucceeded(messageId: Int) = guarded {
            if (exchanging() && messageId in (lastMessageId - messagesSent + 1)..lastMessageId) {
                sendSucceeded = true
                sendFailed = false
                // B still needs the actual reply. A can still answer duplicates
                // even after Android reported a successful send.
                if (host) main.removeCallbacks(replyTimeout)
            }
        }

        override fun onServiceDiscovered(peer: PeerHandle, info: ByteArray?, filters: List<ByteArray>?) = guarded {
            if (!host && selected == null) {
                selected = peer
                waitingReply()
                enhanced = PeerProtocol.capability.contentEquals(info)
                beginMessages()
            }
        }

        override fun onMessageReceived(peer: PeerHandle, message: ByteArray) = guarded {
            if (pendingUntil != 0L && SystemClock.elapsedRealtime() >= pendingUntil) {
                pathTimeout.run()
                if (closed || requested) return@guarded
            }
            if (searchUntil != 0L && SystemClock.elapsedRealtime() >= searchUntil) {
                searchTimeout.run()
                return@guarded
            }
            if (delivered || (selected != null && selected != peer)) return@guarded
            if (requested) {
                if (host && messagesSent < MAX_MESSAGES && exchanging() &&
                    message.contentEquals(PeerProtocol.request(enhanced))) sendMessage()
                return@guarded
            }
            if (host) {
                enhanced = when {
                    message.contentEquals(PeerProtocol.request(true)) -> true
                    !retriedPath && message.contentEquals(PeerProtocol.request(false)) -> false
                    else -> return@guarded
                }
                selected = peer
                // Install the responder's network request before allowing B to initiate.
                request(peer)
                beginMessages()
            } else if (selected == peer && exchanging() && message.contentEquals(PeerProtocol.reply(enhanced))) {
                request(peer)
            }
        }
    }

    private fun request(peer: PeerHandle) {
        cancelMessages()
        main.removeCallbacks(searchTimeout)
        searchUntil = 0
        val specifier = WifiAwareNetworkSpecifier.Builder(requireNotNull(discovery), peer)
            .setPskPassphrase(code)
        if (host) specifier.setPort(port).setTransportProtocol(6)
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier.build()).build()
        cm.requestNetwork(req, callback, main, NETWORK_WAIT_MS)
        requested = true
        if (host && enhanced) {
            pendingUntil = SystemClock.elapsedRealtime() + NETWORK_WAIT_MS
            main.postDelayed(pathTimeout, NETWORK_WAIT_MS.toLong())
        }
        // The service's setup watchdog belongs to the original attempt.
        if (!retriedPath) progress()
    }

    // A public discovery message can never displace a pending or established
    // path. Only Android's definitive failure, or its original 30 s deadline
    // without any path callback, allows one short search for a fresh request.
    private var retriedPath = false
    private var pendingUntil = 0L
    private var searchUntil = 0L
    private var callback = NetworkEvents()
    private val pathTimeout = Runnable { guarded { if (pendingUntil != 0L) unavailable() } }
    private val searchTimeout = Runnable {
        guarded {
            if (searchUntil != 0L) {
                searchUntil = 0
                close()
                disconnected(Fault.DATA_UNAVAILABLE)
            }
        }
    }

    private fun unavailable() {
        if (pendingUntil == 0L || retriedPath) {
            main.removeCallbacks(pathTimeout)
            pendingUntil = 0
            disconnected(Fault.DATA_UNAVAILABLE)
            return
        }
        val now = SystemClock.elapsedRealtime()
        // A delayed timeout after sleep cannot open a fresh five seconds.
        searchUntil = minOf(now, pendingUntil) + REPLY_WAIT_MS
        pathSeen()
        val stale = callback
        callback = NetworkEvents()
        runCatching { cm.unregisterNetworkCallback(stale) }
        retriedPath = true
        requested = false
        selected = null
        if (searchUntil <= now) searchTimeout.run()
        else main.postDelayed(searchTimeout, searchUntil - now)
    }

    private fun pathSeen() {
        pendingUntil = 0
        main.removeCallbacks(pathTimeout)
        cancelMessages()
    }

    private inner class NetworkEvents : ConnectivityManager.NetworkCallback() {
        private fun current(action: () -> Unit) {
            if (callback === this) guarded(action)
        }
        override fun onAvailable(network: Network) = current { pathSeen() }
        override fun onUnavailable() = current { unavailable() }
        override fun onLost(network: Network) = current { disconnected(Fault.DATA_LOST) }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = current {
            pathSeen()
            val info = caps.transportInfo as? WifiAwareNetworkInfo ?: return@current
            if (Build.VERSION.SDK_INT >= 33) {
                frequencies(info.channelInfoList.orEmpty().map { it.channelFrequencyMhz }
                    .filter { it > 0 }.distinct())
            }
            remote = info.peerIpv6Addr?.takeIf { it.isLinkLocalAddress }
            dispatch(network)
        }

        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = current {
            pathSeen()
            local = props.linkAddresses.map { it.address }.filterIsInstance<Inet6Address>()
                .firstOrNull { it.isLinkLocalAddress }
            dispatch(network)
        }

        private fun dispatch(network: Network) {
            val peer = remote ?: return
            val self = local ?: return
            if (delivered) return
            // LinkAddresses can lose their zone when parcelled. Use the scope of the
            // Aware peer, supplied by Android for this exact data path.
            val scope = peer.scopeId.takeIf { it > 0 } ?: self.scopeId
            if (scope <= 0) return
            delivered = true
            cancelMessages()
            ready(network, Inet6Address.getByAddress(null, self.address, scope),
                Inet6Address.getByAddress(null, peer.address, scope))
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        cancelMessages()
        main.removeCallbacks(pathTimeout)
        main.removeCallbacks(searchTimeout)
        if (requested) runCatching { cm.unregisterNetworkCallback(callback) }
        runCatching { discovery?.close() }
        runCatching { session?.close() }
    }
}
