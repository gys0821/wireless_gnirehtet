package io.github.gys0821.wgni

import android.net.NetworkCapabilities
import android.system.ErrnoException
import android.system.OsConstants
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.BindException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.json.JSONArray
import org.json.JSONObject

internal enum class Route {
    NONE, WIFI, VPN, OTHER, CELLULAR_UNVALIDATED, CELLULAR;

    companion object {
        fun from(caps: NetworkCapabilities?): Route = when {
            caps == null -> NONE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> VPN
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ->
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) CELLULAR
                else CELLULAR_UNVALIDATED
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> WIFI
            else -> OTHER
        }
    }
}

internal enum class Stage { PREPARE, DISCOVERY, REPLY, PATH, TRANSFER, ACTIVE, WAITING }

// Only these categories can enter the history, even for custom exception subclasses.
internal data class ErrorInfo(val type: Type, val errno: Errno?, val advertisingStatus: Int? = null) {
    enum class Type(val standard: Class<out Exception>) {
        TIMEOUT(SocketTimeoutException::class.java), CONNECT(ConnectException::class.java),
        BIND(BindException::class.java), ROUTE(NoRouteToHostException::class.java),
        HOST(UnknownHostException::class.java), SOCKET(SocketException::class.java),
        EOF(EOFException::class.java), INTERRUPTED(InterruptedIOException::class.java),
        IO(IOException::class.java), SYSTEM(ErrnoException::class.java),
        SECURITY(SecurityException::class.java), STATE(IllegalStateException::class.java),
        ARGUMENT(IllegalArgumentException::class.java), OTHER(Exception::class.java)
    }

    enum class Errno {
        EACCES, EADDRINUSE, EADDRNOTAVAIL, EAFNOSUPPORT, EAGAIN, EBADF, ECONNABORTED,
        ECONNREFUSED, ECONNRESET, EHOSTUNREACH, EINTR, EINVAL, EIO, EMFILE, EMSGSIZE,
        ENETDOWN, ENETRESET, ENETUNREACH, ENFILE, ENOBUFS, ENODEV, ENOMEM, ENOTCONN,
        ENOTSOCK, EPERM, EPIPE, EPROTO, ETIMEDOUT
    }

    fun label(): String = listOfNotNull(type.standard.simpleName, errno?.name,
        advertisingStatus?.let { "LE ADV $it" }).joinToString(" · ")

    fun json(): JSONObject = JSONObject().put("type", type.standard.simpleName).put("errno", errno?.name)
        .put("advertisingStatus", advertisingStatus)

    companion object {
        fun from(error: Exception?): ErrorInfo? {
            if (error == null) return null
            val number = generateSequence<Throwable>(error) { it.cause }
                .take(5).filterIsInstance<ErrnoException>().firstOrNull()?.errno
            val name = number?.let(OsConstants::errnoName)
            return ErrorInfo(Type.entries.first { it.standard.isInstance(error) },
                Errno.entries.firstOrNull { it.name == name },
                (error as? CodedAdvertisingFailure)?.status?.takeIf { it in 1..255 })
        }

        fun read(json: JSONObject): ErrorInfo {
            val type = json.getString("type")
            val errno = json.optString("errno")
            return ErrorInfo(Type.entries.first { it.standard.simpleName == type },
                Errno.entries.firstOrNull { it.name == errno },
                (json.opt("advertisingStatus") as? Int)?.takeIf { it in 1..255 })
        }
    }
}

internal data class TransferRate(val sent: Long, val received: Long)

internal enum class CodingReason { START, STRONG, WEAK, STALL, RECOVERY, PEER, RANGE }

// Accept only nonnegative integer readings. Missing or malformed optional
// fields must not discard old log entries or introduce bogus zero timings.
private fun JSONObject.measurement(key: String): Long? = when (val number = opt(key)) {
    is Int -> number.toLong()
    is Long -> number
    else -> null
}?.takeIf { it >= 0 }

// Android accepts a local TX preference but does not report the actual S value.
internal data class CodedStats(
    val coding: Int? = null,
    val rssi: Int? = null,
    val mtu: Int? = null,
    val tx: Int? = null,
    val rx: Int? = null,
    val high: Boolean? = null,
    val coordinated: Boolean = false,
    val changes: Int = 0,
    val failed: Boolean = false,
    val split: Long = 0,
    val reason: CodingReason? = null,
    // Last nonzero callback codes in this attempt, including recovered failures.
    val scanError: Int? = null,
    val gattStatus: Int? = null,
    val phyStatus: Int? = null,
    // Keep the last observation for outages even when rssi is no longer fresh.
    val lastRssi: Int? = null,
    val rssiAgeMs: Long? = null,
    val tcpLimit: Int? = null,
    val tcpRecovered: Long = 0,
    val tcpDropped: Long = 0,
    val udpDropped: Long = 0,
    val advertisingDbm: Int? = null,
    val scanRssi: Int? = null,
    val discoveryMs: Long? = null,
    val dnsRecovered: Long = 0,
    val dnsCoalesced: Long = 0, val dnsRetried: Long = 0,
    val dnsHits: Long = 0, val negativeHits: Long = 0,
    val bufferedDns: Long = 0, val largeDns: Long = 0, val bonusDns: Long = 0,
    val handshakeDelay: AckDelay? = null
) {
    fun json(): JSONObject = JSONObject()
        .put("coding", coding).put("rssi", rssi).put("mtu", mtu)
        .put("tx", tx).put("rx", rx).put("high", high)
        .put("coordinated", coordinated).put("changes", changes)
        .put("failed", failed).put("split", split).put("reason", reason?.name)
        .put("scanError", scanError).put("gattStatus", gattStatus).put("phyStatus", phyStatus)
        .put("lastRssi", lastRssi).put("rssiAgeMs", rssiAgeMs).put("tcpLimit", tcpLimit)
        .put("tcpRecovered", tcpRecovered.takeIf { it > 0 })
        .put("tcpDropped", tcpDropped.takeIf { it > 0 })
        .put("udpDropped", udpDropped.takeIf { it > 0 })
        .put("dnsRecovered", dnsRecovered.takeIf { it > 0 })
        .put("dnsCoalesced", dnsCoalesced.takeIf { it > 0 })
        .put("dnsRetried", dnsRetried.takeIf { it > 0 })
        .put("dnsHits", dnsHits.takeIf { it > 0 })
        .put("negativeHits", negativeHits.takeIf { it > 0 })
        .put("bufferedDns", bufferedDns.takeIf { it > 0 })
        .put("largeDns", largeDns.takeIf { it > 0 })
        .put("bonusDns", bonusDns.takeIf { it > 0 })
        .put("handshakeDelay", handshakeDelay?.json())
        .put("advertisingDbm", advertisingDbm).put("scanRssi", scanRssi).put("discoveryMs", discoveryMs)

    companion object {
        fun read(data: JSONObject): CodedStats = with(data) {
            fun reading(key: String) = (opt(key) as? Number)?.toInt()
            fun errorCode(key: String) = (opt(key) as? Int)?.takeIf { it > 0 }
            CodedStats(
                coding = reading("coding")?.takeIf { it == 2 || it == 8 },
                rssi = reading("rssi"), mtu = reading("mtu"), tx = reading("tx"), rx = reading("rx"),
                high = opt("high") as? Boolean, coordinated = optBoolean("coordinated"),
                changes = optInt("changes"), failed = optBoolean("failed"), split = optLong("split"),
                reason = CodingReason.entries.firstOrNull { it.name == optString("reason") },
                scanError = errorCode("scanError"), gattStatus = errorCode("gattStatus"),
                phyStatus = errorCode("phyStatus"),
                lastRssi = (opt("lastRssi") as? Int)?.takeIf { it in -127..-1 },
                rssiAgeMs = (opt("rssiAgeMs") as? Number)?.toLong()?.takeIf { it >= 0 },
                tcpLimit = (opt("tcpLimit") as? Int)?.takeIf { it in 41..65535 },
                tcpRecovered = optLong("tcpRecovered").coerceAtLeast(0),
                tcpDropped = optLong("tcpDropped").coerceAtLeast(0),
                udpDropped = optLong("udpDropped").coerceAtLeast(0),
                advertisingDbm = (opt("advertisingDbm") as? Int)?.takeIf { it in -127..20 },
                scanRssi = (opt("scanRssi") as? Int)?.takeIf { it in -127..-1 },
                discoveryMs = (opt("discoveryMs") as? Number)?.toLong()?.takeIf { it >= 0 },
                dnsCoalesced = measurement("dnsCoalesced") ?: 0L,
                dnsRetried = measurement("dnsRetried") ?: 0L,
                dnsHits = measurement("dnsHits") ?: 0L,
                negativeHits = measurement("negativeHits") ?: 0L,
                bufferedDns = measurement("bufferedDns") ?: 0L,
                largeDns = measurement("largeDns") ?: 0L,
                bonusDns = measurement("bonusDns") ?: 0L,
                handshakeDelay = optJSONObject("handshakeDelay")?.let(::readAckDelay),
                dnsRecovered = measurement("dnsRecovered") ?: 0L
            )
        }
    }
}

// Keep discovery evidence independent of device names, addresses and service IDs.
internal data class ClassicStats(
    val found: Int = 0,
    val queried: Int = 0,
    val missed: Int = 0,
    val timedOut: Int = 0,
    val matched: Boolean = false,
    val reused: Boolean = false,
    val late: Boolean = false,
    val requests: Int = 0,
    val started: Int = 0,
    val finished: Int = 0,
    val raw: Int = 0,
    val leOnly: Int = 0,
    val filtered: Int = 0,
    val busy: Int = 0,
    val bonded: Int = 0,
    val dials: Int = 0,
    val reverseScans: Int = 0,
    val listening: Boolean = false,
    val bleScanning: Boolean = false,
    val bleAdvertising: Boolean = false,
    val bleFound: Boolean = false,
    val bleFailed: Boolean = false,
    val reverseReady: Boolean = false,
    val reverse: Boolean = false,
    val remembered: Boolean = false,
    val estimated: Boolean = false,
    val host: Boolean = false
) {
    fun json(): JSONObject = JSONObject()
        .put("found", found).put("queried", queried).put("missed", missed).put("timedOut", timedOut)
        .put("matched", matched).put("reused", reused).put("late", late)
        .put("requests", requests).put("started", started).put("finished", finished)
        .put("raw", raw).put("leOnly", leOnly).put("filtered", filtered).put("busy", busy)
        .put("bonded", bonded).put("dials", dials).put("reverseScans", reverseScans)
        .put("listening", listening).put("bleScanning", bleScanning).put("bleAdvertising", bleAdvertising)
        .put("bleFound", bleFound).put("bleFailed", bleFailed).put("reverseReady", reverseReady)
        .put("reverse", reverse).put("remembered", remembered).put("estimated", estimated).put("host", host)

    companion object {
        // Earlier builds only recorded the SDP summary and the three result flags.
        fun read(data: JSONObject): ClassicStats = with(data) {
            ClassicStats(
                found = getInt("found"), queried = getInt("queried"), missed = getInt("missed"),
                timedOut = getInt("timedOut"), matched = getBoolean("matched"),
                reused = getBoolean("reused"), late = getBoolean("late"),
                requests = optInt("requests"), started = optInt("started"), finished = optInt("finished"),
                raw = optInt("raw"), leOnly = optInt("leOnly"), filtered = optInt("filtered"),
                busy = optInt("busy"), bonded = optInt("bonded"), dials = optInt("dials"),
                reverseScans = optInt("reverseScans"), listening = optBoolean("listening"),
                bleScanning = optBoolean("bleScanning"), bleAdvertising = optBoolean("bleAdvertising"),
                bleFound = optBoolean("bleFound"), bleFailed = optBoolean("bleFailed"),
                reverseReady = optBoolean("reverseReady"), reverse = optBoolean("reverse"),
                remembered = optBoolean("remembered"), estimated = optBoolean("estimated"),
                host = optBoolean("host")
            )
        }
    }
}

private fun AckDelay.json() = JSONObject()
    .put("count", count).put("prioritized", prioritized)
    .put("p95Ms", p95Ms).put("p99Ms", p99Ms).put("maxMs", maxMs)

// A partial or malformed reading must not discard the rest of a history entry.
private fun readAckDelay(data: JSONObject): AckDelay? {
    fun value(key: String) = when (val number = data.opt(key)) {
        is Int -> number.toLong()
        is Long -> number
        else -> -1L
    }
    val delay = AckDelay(value("count"), value("prioritized"), value("p95Ms"), value("p99Ms"), value("maxMs"))
    return delay.takeIf {
        it.count > 0 && it.prioritized in 0..it.count && it.p95Ms in 0..it.p99Ms && it.p99Ms <= it.maxMs
    }
}

private fun TcpDropStats.json() = JSONObject()
    .put("synAck", synAck).put("ack", ack).put("data", data).put("finRst", finRst).put("other", other)

// Old entries may have only the aggregate. Preserve it even when the detail
// is incomplete or inconsistent. Subtract each part to avoid a sum overflow.
private fun readTcpDrops(data: JSONObject, total: Long): TcpDropStats? {
    if (total == 0L) return null
    var left = total
    fun count(key: String) = data.measurement(key)?.takeIf { it <= left }?.also { left -= it }
    return TcpDropStats(
        synAck = count("synAck") ?: return null,
        ack = count("ack") ?: return null,
        data = count("data") ?: return null,
        finRst = count("finRst") ?: return null,
        other = count("other") ?: return null
    ).takeIf { left == 0L }
}

private fun AwareSetup.json() = JSONObject()
    .put("discoveryMs", discoveryMs).put("pathMs", pathMs).put("connectMs", connectMs)
    .put("idMs", idMs).put("vpnMs", vpnMs)

private fun readAwareSetup(data: JSONObject): AwareSetup? {
    return AwareSetup(
        discoveryMs = data.measurement("discoveryMs") ?: return null,
        pathMs = data.measurement("pathMs") ?: return null,
        connectMs = data.measurement("connectMs") ?: return null,
        idMs = data.measurement("idMs") ?: return null,
        vpnMs = data.measurement("vpnMs") ?: return null
    )
}

private fun AwareDownload.json() = JSONObject()
    .put("firstMs", firstMs).put("at16Ms", at16Ms).put("at128Ms", at128Ms).put("at256Ms", at256Ms)

private fun readAwareDownload(data: JSONObject): AwareDownload? {
    // A live session may have reached only the first few marks. Stop at
    // the first missing or out-of-order measurement and keep the rest of the log.
    val first = data.measurement("firstMs") ?: return null
    val at16 = data.measurement("at16Ms")
    val at128 = data.measurement("at128Ms")?.takeIf { at16 != null && it >= at16 }
    val at256 = data.measurement("at256Ms")?.takeIf { at128 != null && it >= at128 }
    return AwareDownload(first, at16, at128, at256)
}

private fun readRelayMove(data: JSONObject): RelayMove? {
    return RelayMove(
        hop = data.measurement("hop")?.takeIf { it > 0 } ?: return null,
        drainMs = data.measurement("drainMs") ?: return null,
        pendingBluetooth = data.measurement("pendingBluetooth")?.takeIf { it <= Int.MAX_VALUE }?.toInt()
    )
}

private fun readTunDrain(data: JSONObject): TunDrainStats? {
    val stats = TunDrainStats(
        discarded = data.measurement("discarded") ?: return null,
        reachedLimit = data.measurement("reachedLimit") ?: return null,
        emptied = data.measurement("emptied") ?: return null,
        aborted = data.measurement("aborted") ?: return null
    )
    return stats.takeIf { it.aborted <= it.reachedLimit && it.reachedLimit <= it.discarded / 1024 }
}

private fun QueueStats.json() = JSONObject()
    .put("limit", limit).put("queuedBytes", queuedBytes).put("maxQueuedBytes", maxQueuedBytes)
    .put("inFlightBytes", inFlightBytes).put("waits", waits)
    .put("bufferedAcks", bufferedAcks.takeIf { it > 0 })
    .put("p95Ms", p95Ms).put("p99Ms", p99Ms).put("maxMs", maxMs)
    .apply {
        if (packets > 0) {
            put("packets", packets)
            put("residenceP95Ms", residenceP95Ms)
            put("residenceP99Ms", residenceP99Ms)
        }
        if (lastWriteBytes > 0) {
            put("lastWriteBytes", lastWriteBytes)
            put("lastWriteMs", lastWriteMs)
        }
    }

private fun readQueueStats(data: JSONObject): QueueStats? {
    fun bytes(key: String) = (data.opt(key) as? Int)?.takeIf { it >= 0 }
    var queue = QueueStats(
        limit = bytes("limit") ?: return null,
        queuedBytes = bytes("queuedBytes") ?: return null,
        maxQueuedBytes = bytes("maxQueuedBytes") ?: return null,
        inFlightBytes = bytes("inFlightBytes") ?: return null,
        waits = data.measurement("waits") ?: return null,
        bufferedAcks = data.measurement("bufferedAcks") ?: 0L,
        p95Ms = data.measurement("p95Ms") ?: return null,
        p99Ms = data.measurement("p99Ms") ?: return null,
        maxMs = data.measurement("maxMs") ?: return null
    )
    // The first write can still be in progress. Preserve each complete
    // measurement independently, including real sub-millisecond timings.
    val packets = data.measurement("packets")
    val p95 = data.measurement("residenceP95Ms")
    val p99 = data.measurement("residenceP99Ms")
    if (packets != null && packets > 0 && p95 != null && p99 != null && p95 <= p99) {
        queue = queue.copy(packets = packets, residenceP95Ms = p95, residenceP99Ms = p99)
    }
    val written = bytes("lastWriteBytes")
    val elapsed = data.measurement("lastWriteMs")
    if (written != null && written > 0 && elapsed != null) {
        queue = queue.copy(lastWriteBytes = written, lastWriteMs = elapsed)
    }
    // An oversized packet in an empty queue can exceed the soft limit.
    return queue.takeIf {
        it.queuedBytes <= it.maxQueuedBytes && it.p95Ms <= it.p99Ms && it.p99Ms <= it.maxMs
    }
}

internal data class Snapshot(
    val stage: Stage = Stage.PREPARE,
    val route: Route? = null,
    val interactive: Boolean = true,
    val saving: Boolean = false,
    val idle: Boolean = false,
    val elapsedMs: Long? = null,
    val channels: List<Int> = emptyList(),
    val traffic: TrafficSample? = null,
    val dns: DnsSample? = null,
    val replyTimeouts: Int = 0,
    val error: ErrorInfo? = null,
    val probe: ProbeResult? = null,
    val probeMs: Long? = null,
    val rate: TransferRate? = null,
    val transport: Transport = Transport.AWARE,
    val standbyFast: Boolean? = null,
    val classic: ClassicStats? = null,
    val classicVisible: Boolean? = null,
    val assisting: Set<Transport> = emptySet(),
    val switchTarget: Transport? = null,
    val coded: CodedStats? = null,
    val apps: AppConnectivity? = null
) {
    fun json(): JSONObject = JSONObject().apply {
        put("transport", transport.name)
        put("standbyFast", standbyFast)
        classic?.let { put("classic", it.json()) }
        coded?.let { put("coded", it.json()) }
        apps?.let { put("apps", it.json()) }
        put("classicVisible", classicVisible)
        if (assisting.isNotEmpty()) put("assisting", JSONArray(assisting.map { it.name }))
        put("switchTarget", switchTarget?.name)
        put("stage", stage.name)
        put("route", route?.name)
        put("interactive", interactive)
        put("saving", saving)
        put("idle", idle)
        put("elapsedMs", elapsedMs)
        if (channels.isNotEmpty()) put("channels", JSONArray(channels))
        traffic?.let {
            put("traffic", JSONObject()
                .put("sent", it.sent).put("received", it.received)
                .put("filtered", it.filtered).put("dropped", it.dropped)
                .put("peerAgeMs", it.peerAgeMs).put("dataAgeMs", it.dataAgeMs)
                .put("pings", it.pings).put("pongs", it.pongs)
                .put("tcpAttempts", it.tcpAttempts).put("writeMs", it.writeMs)
                .put("ackSavedBytes", it.ackSavedBytes)
                .put("ackDelay", it.ackDelay?.json())
                .put("queue", it.queue?.json())
                .put("queueWaitMs", it.queueWaitMs.takeIf { ms -> ms > 0 })
                .put("relayWriteMs", it.relayWriteMs.takeIf { ms -> ms > 0 })
                .put("relayWritten", it.relayWritten.takeIf { bytes -> bytes > 0 })
                .put("relayReused", it.relayReused.takeIf { reused -> reused })
                .put("relayMove", it.relayMove?.let { move ->
                    JSONObject().put("hop", move.hop).put("drainMs", move.drainMs)
                        .put("pendingBluetooth", move.pendingBluetooth)
                })
                .put("tunAgeMs", it.tunAgeMs)
                .put("tunDelivered", it.tunDelivered)
                .put("tunDrain", it.tunDrain?.let { drain ->
                    JSONObject().put("discarded", drain.discarded).put("reachedLimit", drain.reachedLimit)
                        .put("emptied", drain.emptied).put("aborted", drain.aborted)
                })
                .put("tunTcpRefused", it.tunTcpRefused.takeIf { count -> count > 0 })
                .put("tunTcpRecovered", it.tunTcpRecovered.takeIf { count -> count > 0 })
                .put("tunTcpDropped", it.tunTcpDropped.takeIf { count -> count > 0 })
                .put("tcpDrops", it.tcpDrops?.json())
                .put("tcpAckStalls", it.tcpAckStalls.takeIf { count -> count > 0 })
                .put("awareHintSent", it.awareHintSent.takeIf { transport == Transport.AWARE })
                .put("awareSetup", it.awareSetup?.takeIf { transport == Transport.AWARE }?.json())
                .put("awareDownload", it.awareDownload?.takeIf { transport == Transport.AWARE }?.json())
                .put("awareWrites", it.awareWrites.takeIf { transport == Transport.AWARE })
                .put("awarePackets", it.awarePackets.takeIf { transport == Transport.AWARE })
                .put("awareTunTcp", it.awareTunTcp.takeIf { transport == Transport.AWARE })
                .put("classicSplits", it.classicSplits.takeIf { count -> count > 0 }))
        }
        dns?.let {
            put("dns", JSONObject().put("pending", it.pending).put("slow", it.slow)
                .put("errors", it.errors).put("lastMs", it.lastMs).put("lastError", it.lastError)
                .put("p50Ms", it.p50Ms).put("p95Ms", it.p95Ms).put("maxMs", it.maxMs)
                .put("queueMs", it.queueMs).put("replyMs", it.replyMs)
                .put("unsent", it.unsent.takeIf { count -> count > 0 })
                .put("oldestUnsentMs", it.oldestUnsentMs).put("oldestSentMs", it.oldestSentMs)
                .put("expired", it.expired.takeIf { count -> count > 0 })
                .put("unconfirmed", it.unconfirmed.takeIf { waiting -> waiting })
                .put("smallReplies", it.smallReplies.takeIf { count -> count > 0 })
                .put("ednsReplies", it.ednsReplies.takeIf { count -> count > 0 })
                .put("largerReplies", it.largerReplies.takeIf { count -> count > 0 })
                .put("tunDrops", it.tunDrops.takeIf { count -> count > 0 }))
        }
        if (replyTimeouts != 0) put("replyTimeouts", replyTimeouts)
        put("error", error?.json())
        put("probe", probe?.name)
        put("probeMs", probeMs)
        rate?.let { put("rate", JSONObject().put("sent", it.sent).put("received", it.received)) }
    }

    companion object {
        // Absent readings must stay distinct from a measurement of zero.
        private fun JSONObject.millis(key: String) = if (isNull(key)) null else getLong(key)
        private fun method(name: String) = Transport.entries.firstOrNull { it.name == name }

        fun read(json: JSONObject): Snapshot = with(json) {
            val transport = Transport.valueOf(optString("transport", Transport.AWARE.name))
            Snapshot(
                stage = Stage.valueOf(getString("stage")),
                route = if (isNull("route")) null else Route.valueOf(getString("route")),
                interactive = getBoolean("interactive"),
                saving = getBoolean("saving"),
                idle = getBoolean("idle"),
                elapsedMs = millis("elapsedMs"),
                channels = optJSONArray("channels")?.let { List(it.length(), it::getInt) }.orEmpty(),
                traffic = optJSONObject("traffic")?.let {
                    val tcpDropped = it.measurement("tunTcpDropped") ?: 0L
                    val tcpRefused = it.measurement("tunTcpRefused") ?: 0L
                    val aware = it.takeIf { transport == Transport.AWARE }
                    val writes = aware?.measurement("awareWrites")
                    val packets = aware?.measurement("awarePackets")
                    // Count only complete data writes. A write carries at least one packet.
                    val validWrites = writes != null && packets != null &&
                        packets >= writes && (writes == 0L) == (packets == 0L)
                    TrafficSample(
                        sent = it.getLong("sent"), received = it.getLong("received"),
                        filtered = it.getLong("filtered"), dropped = it.getLong("dropped"),
                        peerAgeMs = it.millis("peerAgeMs"), dataAgeMs = it.millis("dataAgeMs"),
                        pings = it.getInt("pings"), pongs = it.getInt("pongs"),
                        tcpAttempts = it.getInt("tcpAttempts"), writeMs = it.getLong("writeMs"),
                        ackSavedBytes = it.optLong("ackSavedBytes", -1L).takeIf { bytes -> bytes >= 0 },
                        ackDelay = it.optJSONObject("ackDelay")?.let(::readAckDelay),
                        queue = it.optJSONObject("queue")?.let(::readQueueStats),
                        queueWaitMs = it.measurement("queueWaitMs") ?: 0L,
                        relayWriteMs = it.measurement("relayWriteMs") ?: 0L,
                        relayWritten = it.measurement("relayWritten") ?: 0L,
                        relayReused = it.opt("relayReused") == true,
                        relayMove = if (it.opt("relayReused") == true)
                            it.optJSONObject("relayMove")?.let(::readRelayMove) else null,
                        tunAgeMs = it.measurement("tunAgeMs"),
                        tunDelivered = it.measurement("tunDelivered"),
                        tunDrain = it.optJSONObject("tunDrain")?.let(::readTunDrain),
                        tunTcpRefused = tcpRefused,
                        tunTcpRecovered = it.measurement("tunTcpRecovered") ?: 0L,
                        tunTcpDropped = tcpDropped,
                        tcpDrops = it.optJSONObject("tcpDrops")?.let { fields -> readTcpDrops(fields, tcpDropped) },
                        tcpAckStalls = it.measurement("tcpAckStalls") ?: 0L,
                        classicSplits = it.measurement("classicSplits") ?: 0L,
                        awareHintSent = aware?.opt("awareHintSent") as? Boolean,
                        awareSetup = aware?.optJSONObject("awareSetup")?.let(::readAwareSetup),
                        awareDownload = aware?.optJSONObject("awareDownload")?.let(::readAwareDownload),
                        awareWrites = writes.takeIf { validWrites },
                        awarePackets = packets.takeIf { validWrites },
                        awareTunTcp = aware?.measurement("awareTunTcp")?.takeIf { count -> count >= tcpRefused }
                    )
                },
                dns = optJSONObject("dns")?.let {
                    DnsSample(it.getInt("pending"), it.getInt("slow"), it.getInt("errors"),
                        it.millis("lastMs"), if (it.isNull("lastError")) null else it.getInt("lastError"),
                        p50Ms = it.measurement("p50Ms"), p95Ms = it.measurement("p95Ms"),
                        maxMs = it.measurement("maxMs"), queueMs = it.measurement("queueMs"),
                        replyMs = it.measurement("replyMs"), tunDrops = it.measurement("tunDrops") ?: 0L,
                        unsent = (it.opt("unsent") as? Int)?.takeIf { count -> count in 1..it.getInt("pending") } ?: 0,
                        oldestUnsentMs = it.measurement("oldestUnsentMs"), oldestSentMs = it.measurement("oldestSentMs"),
                        expired = it.measurement("expired") ?: 0L, unconfirmed = it.opt("unconfirmed") == true,
                        smallReplies = it.measurement("smallReplies") ?: 0L,
                        ednsReplies = it.measurement("ednsReplies") ?: 0L, largerReplies = it.measurement("largerReplies") ?: 0L)
                },
                replyTimeouts = optInt("replyTimeouts"),
                error = optJSONObject("error")?.let(ErrorInfo::read),
                probe = if (isNull("probe")) null else ProbeResult.valueOf(getString("probe")),
                probeMs = millis("probeMs"),
                rate = optJSONObject("rate")?.let { TransferRate(it.getLong("sent"), it.getLong("received")) },
                transport = transport,
                standbyFast = if (isNull("standbyFast")) null else getBoolean("standbyFast"),
                classic = optJSONObject("classic")?.let(ClassicStats::read),
                classicVisible = if (isNull("classicVisible")) null else getBoolean("classicVisible"),
                assisting = optJSONArray("assisting")?.let { methods ->
                    (0 until methods.length()).mapNotNull { method(methods.optString(it)) }.toSet()
                }.orEmpty(),
                switchTarget = method(optString("switchTarget")),
                coded = optJSONObject("coded")?.let(CodedStats::read),
                apps = optJSONObject("apps")?.let(AppConnectivity::fromJson)
            )
        }
    }
}
