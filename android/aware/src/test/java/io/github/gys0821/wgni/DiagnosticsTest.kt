package io.github.gys0821.wgni

import android.content.res.Configuration
import android.net.NetworkCapabilities
import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiagnosticsTest {
    @Test fun awareStartupAndCompletedMoveKeepOptionalMeasurementsAcrossVersions() {
        val move = RelayMove(2, 0, 350)
        val data = TrafficSample(relayReused = true, relayMove = move, awareDownload = AwareDownload(12, 0, 5, 42))
        val row = Snapshot(traffic = data)
        assertEquals(row, Snapshot.read(JSONObject(row.json().toString())))
        for (requested in listOf(true, false)) {
            val host = Snapshot(traffic = TrafficSample(awareHintSent = requested))
            assertEquals(host, Snapshot.read(JSONObject(host.json().toString())))
        }
        val json = row.json()
        val traffic = json.getJSONObject("traffic")
        traffic.put("awareHintSent", "true")
        traffic.getJSONObject("relayMove").put("hop", 0)
        traffic.getJSONObject("awareDownload").put("at16Ms", 7)
        assertEquals(row.copy(traffic = data.copy(relayMove = null, awareDownload = AwareDownload(12, 7))),
            Snapshot.read(json))
        traffic.getJSONObject("awareDownload").put("firstMs", "secret")
        assertNull(Snapshot.read(json).traffic?.awareDownload)
        val coded = row.copy(transport = Transport.CODED, traffic = data.copy(awareDownload = null))
        assertEquals(coded, Snapshot.read(row.json().put("transport", Transport.CODED.name)))
        assertEquals(coded, Snapshot.read(row.copy(transport = Transport.CODED).json()))
    }

    @Test fun onlyCompleteAwareSetupTimesAreRestored() {
        val row = Snapshot(traffic = TrafficSample(awareSetup = AwareSetup(22, 52, 307, 0, 6)))
        val json = JSONObject(row.json().toString())
        assertEquals(row, Snapshot.read(json))
        val setup = json.getJSONObject("traffic").getJSONObject("awareSetup")
        setup.put("idMs", -1)
        assertNull(Snapshot.read(json).traffic?.awareSetup)
        setup.remove("idMs")
        assertNull(Snapshot.read(json).traffic?.awareSetup)
        assertNull(Snapshot.read(row.json().put("transport", Transport.CODED.name)).traffic?.awareSetup)
    }

    @Test fun startupReadingsAreLocalizedAndSeparatedByPeer() {
        val app = RuntimeEnvironment.getApplication()
        val data = TrafficSample(awareDownload = AwareDownload(12, 0), awareHintSent = true,
            awareSetup = AwareSetup(22, 52, 307, 0, 6))
        val row = Snapshot(stage = Stage.ACTIVE, traffic = data)
        ConnectionLog(app).record(false, LogEvent.VPN_DROP, snapshot = row)
        val entry = ConnectionLog(app).entries().single()
        for (tag in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val format = LogText(context)
            val setup = context.getString(R.string.diag_aware_setup, 22L, 52L, 307L, 0L, 6L)
            val first = context.getString(R.string.diag_aware_first, 12L)
            val marks = context.getString(R.string.diag_aware_milestones, "0", "—", "—")
            val hint = context.getString(R.string.diag_aware_hint)
            val host = format.readings(row, true, live = true)
            val receiver = format.readings(row, false, live = true)
            val exported = format.export(listOf(entry))
            assertTrue(host.contains(hint))
            assertFalse(receiver.contains(hint) || exported.contains(hint))
            val fallback = format.readings(row.copy(traffic = data.copy(awareHintSent = false)), true)
            assertTrue(fallback.contains(context.getString(R.string.diag_aware_default)))
            for (line in listOf(setup, first, marks)) {
                assertTrue(receiver.contains(line) && exported.contains(line))
                assertFalse(host.contains(line))
            }
            for (method in listOf(Transport.CLASSIC, Transport.CODED)) {
                val bt = row.copy(transport = method)
                assertFalse(format.readings(bt, true).contains(hint))
                assertFalse(format.readings(bt, false).contains(first))
                assertFalse(format.readings(bt, false).contains(setup))
            }
            val moved = row.copy(traffic = TrafficSample(relayReused = true, relayMove = RelayMove(2, 32, 0)))
            val text = format.readings(moved, false)
            assertTrue(text.contains(context.getString(R.string.diag_relay_move, 2L, 32L)))
            assertTrue(text.contains(context.getString(R.string.diag_move_pending, 0)))
        }
    }

    @Test fun awareMeasurementsAreOptionalAndDoNotLeakIntoBluetoothHistory() {
        val old = Snapshot(traffic = TrafficSample(sent = 333, tunTcpRefused = 5))
        val plain = old.json().getJSONObject("traffic")
        for (key in listOf("awareWrites", "awarePackets", "awareTunTcp")) assertFalse(plain.has(key))
        val zero = Snapshot(traffic = TrafficSample(awareWrites = 0, awarePackets = 0, awareTunTcp = 0))
        assertEquals(zero, Snapshot.read(JSONObject(zero.json().toString())))
        val sample = old.copy(traffic = old.traffic!!.copy(
            awareWrites = 3_000_000_000L, awarePackets = 6_000_000_000L, awareTunTcp = 4_000_000_000L))
        assertEquals(sample, Snapshot.read(JSONObject(sample.json().toString())))
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            val json = sample.copy(transport = transport).json()
            for (key in listOf("awareWrites", "awarePackets", "awareTunTcp")) {
                assertFalse(json.getJSONObject("traffic").has(key))
            }
            assertEquals(old.copy(transport = transport), Snapshot.read(sample.json().put("transport", transport.name)))
        }
        val json = sample.json()
        val data = json.getJSONObject("traffic")
        data.put("awareTunTcp", 4) // Smaller than the number refused.
        for ((writes, packets) in listOf(1 to null, null to 7, 1 to -1, 4 to 2, 0 to 1, "private" to 7)) {
            data.put("awareWrites", writes).put("awarePackets", packets)
            assertEquals(old, Snapshot.read(json))
        }
    }

    @Test fun awareRatiosSkipEmptyAndInconsistentSnapshots() {
        val app = RuntimeEnvironment.getApplication()
        val format = LogText(app)
        val clean = TrafficSample(awareTunTcp = 12)
        fun readings(t: TrafficSample) = format.readings(Snapshot(traffic = t), false)
        assertTrue(readings(clean).contains(app.getString(R.string.diag_aware_tun, 12, 0.0)))
        assertEquals(readings(TrafficSample()),
            readings(TrafficSample(awareWrites = 0, awarePackets = 0, awareTunTcp = 0)))
        val invalid = clean.copy(tunTcpRefused = 2, tunTcpRecovered = 2, tunTcpDropped = 1)
        assertFalse(readings(invalid).contains(app.getString(R.string.diag_aware_tun_results, 100.0, 50.0)))
        assertEquals(readings(invalid.copy(awareTunTcp = null)), readings(invalid.copy(awareTunTcp = 1)))
    }

    @Test fun awareRatesAndWriteRatiosUseSeparateDirectionsAndTunDenominators() {
        val app = RuntimeEnvironment.getApplication()
        val sample = TrafficSample(awareWrites = 20, awarePackets = 50, awareTunTcp = 1_000,
            tunTcpRefused = 8, tunTcpRecovered = 6, tunTcpDropped = 1)
        val row = Snapshot(stage = Stage.ACTIVE, traffic = sample, rate = TransferRate(125_000, 1_562_500))
        ConnectionLog(app).record(false, LogEvent.VPN_DROP, snapshot = row)
        val entry = ConnectionLog(app).entries().single()
        assertEquals(row, entry.snapshot)
        for (tag in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val format = LogText(context)
            val rate = context.getString(R.string.diag_aware_rate, 1.0, 12.5)
            val writes = context.getString(R.string.diag_aware_writes, 50, 20, 2.5)
            val refused = context.getString(R.string.diag_aware_tun, 1_000, 0.8)
            // One refusal still pending. It must not count as a final drop.
            val results = context.getString(R.string.diag_aware_tun_results, 75.0, 12.5)
            val exported = format.export(listOf(entry))
            assertTrue(format.overview(row).contains(rate) && exported.contains(rate))
            assertFalse(format.overview(row.copy(rate = null)).contains(rate))
            val host = format.readings(row, true, live = true)
            val receiver = format.readings(row, false, live = true)
            assertTrue(host.contains(writes))
            assertFalse(host.contains(refused) || host.contains(results))
            for (line in listOf(writes, refused, results)) {
                assertTrue(receiver.contains(line) && exported.contains(line))
            }
            for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
                val bluetooth = format.readings(row.copy(transport = transport), false)
                for (line in listOf(writes, refused, results, rate)) assertFalse(bluetooth.contains(line))
            }
            val legacy = format.readings(row.copy(traffic = sample.copy(awareTunTcp = null)), false)
            assertFalse(legacy.contains(refused) || legacy.contains(results))
            assertTrue(legacy.contains(context.getString(R.string.diag_tun_tcp_refused, 8)))
        }
    }

    @Test fun recoveryCountersAndAdvertisingStatusAreOptionalAndBounded() {
        val snapshot = Snapshot(
            error = ErrorInfo.from(CodedAdvertisingFailure(4)),
            traffic = TrafficSample(tunDrain = TunDrainStats(3100, 2, 1, 1),
                queue = QueueStats(bufferedAcks = 3_000_000_000L)))
        assertEquals(snapshot, Snapshot.read(JSONObject(snapshot.json().toString())))
        assertTrue(snapshot.error!!.label().contains("LE ADV 4"))
        val json = snapshot.json()
        json.getJSONObject("error").put("advertisingStatus", "private")
        val traffic = json.getJSONObject("traffic")
        traffic.getJSONObject("queue").put("bufferedAcks", -1)
        traffic.getJSONObject("tunDrain").put("aborted", 3)
        val read = Snapshot.read(json)
        assertNull(read.error?.advertisingStatus)
        assertNull(read.traffic?.tunDrain)
        assertEquals(0L, read.traffic?.queue?.bufferedAcks)
    }

    @Test fun routeDistinguishesVpnAndValidationFromPhysicalTransport() {
        assertEquals(Route.NONE, Route.from(null))
        val caps = ShadowNetworkCapabilities.newInstance()
        val info = shadowOf(caps)
        assertEquals(Route.OTHER, Route.from(caps))
        info.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        assertEquals(Route.WIFI, Route.from(caps))
        info.removeTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        info.addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        info.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        assertEquals(Route.CELLULAR_UNVALIDATED, Route.from(caps))
        info.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        assertEquals(Route.CELLULAR, Route.from(caps))
        info.removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        assertEquals(Route.OTHER, Route.from(caps))
        info.addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        assertEquals(Route.VPN, Route.from(caps))
    }

    @Test fun snapshotRoundTripKeepsLargeCountersAndSeparatesZeroFromMissingValues() {
        val full = Snapshot(
            stage = Stage.ACTIVE, route = Route.CELLULAR_UNVALIDATED,
            interactive = false, saving = true, idle = true,
            elapsedMs = 32801, channels = listOf(2412, 5180),
            traffic = TrafficSample(5_000_000_000L, 7_000_000_000L, 4, 2, 0, 30001, 5, 2, 3, 2700),
            dns = DnsSample(2, 1, 3, 42, 5), replyTimeouts = 2,
            error = ErrorInfo.from(IOException("private", ErrnoException("secret", OsConstants.ECONNRESET))),
            probe = ProbeResult.TIMEOUT, probeMs = 6001, rate = TransferRate(100, 201)
        )
        assertEquals("IOException · ECONNRESET", full.error?.label())
        val empty = Snapshot(traffic = TrafficSample(), dns = DnsSample())
        for (snapshot in listOf(full, Snapshot()) + Transport.entries.map { empty.copy(transport = it) }) {
            val encoded = snapshot.json().toString()
            assertFalse(encoded.contains("private"))
            assertFalse(encoded.contains("secret"))
            assertEquals(snapshot, Snapshot.read(JSONObject(encoded)))
        }
        val legacy = full.json().apply { remove("transport") }
        assertEquals(full, Snapshot.read(legacy))
    }

    @Test fun failureClassificationRetainsOnlyKnownNames() {
        class PrivateName : IOException("192.0.2.137 private.example 98761234")
        assertNull(ErrorInfo.from(null))
        val privateFailure = requireNotNull(ErrorInfo.from(PrivateName()))
        assertEquals("IOException", privateFailure.label())
        val json = privateFailure.json()
        assertEquals(1, json.length())
        assertEquals("IOException", json.getString("type"))
        json.put("errno", "private.example")
        assertEquals(privateFailure, ErrorInfo.read(json))
        json.put("type", "private.example")
        assertThrows(NoSuchElementException::class.java) { ErrorInfo.read(json) }

        val refused = ConnectException().apply { initCause(ErrnoException("connect", OsConstants.ECONNREFUSED)) }
        assertEquals("ConnectException · ECONNREFUSED", ErrorInfo.from(refused)?.label())
        assertEquals("SocketTimeoutException", ErrorInfo.from(SocketTimeoutException())?.label())
        assertEquals("ErrnoException", ErrorInfo.from(ErrnoException("secret", Int.MAX_VALUE))?.label())
    }

    @Test fun malformedQueueAndProgressReadingsKeepTheLegacyTrafficCounters() {
        val previous = Snapshot(traffic = TrafficSample(sent = 1_000, dropped = 4))
        val data = previous.json()
        val traffic = data.getJSONObject("traffic")
        assertFalse(traffic.has("queue") || traffic.has("tunAgeMs") || traffic.has("relayReused"))
        assertFalse(traffic.has("tcpAckStalls") || traffic.has("classicSplits") || traffic.has("tunDelivered"))
        val sample = previous.copy(traffic = previous.traffic!!.copy(
            queue = QueueStats(4096, 16384, 16384, 200, 4, 3, 5, 9)))
        val queue = sample.json().getJSONObject("traffic").getJSONObject("queue")
        // Accept a large packet even if it exceeds the current queue target.
        assertEquals(sample, Snapshot.read(JSONObject(sample.json().toString())))
        traffic.put("relayReused", "true").put("relayWritten", -1).put("relayWriteMs", "6000")
            .put("queueWaitMs", -1).put("tunAgeMs", "private.example").put("tunTcpRefused", 1.5)
            .put("tunTcpRecovered", "3").put("tunTcpDropped", -1)
            .put("tcpAckStalls", "private.example").put("classicSplits", -3).put("tunDelivered", -2)
        for ((key, bad) in listOf("queuedBytes" to -1, "inFlightBytes" to 4_294_967_297L,
            "limit" to "private.example", "maxQueuedBytes" to 0, "waits" to -2,
            "p95Ms" to 6, "p99Ms" to 10, "maxMs" to 1.5)) {
            traffic.put("queue", JSONObject(queue.toString()).put(key, bad))
            assertEquals(previous, Snapshot.read(data))
        }
        traffic.put("queue", JSONObject().put("limit", 4096))
        assertEquals(previous, Snapshot.read(data))
    }

    @Test fun tcpDropHistoryPreservesLegacyTotalsWithoutGuessingMissingOrInvalidTypes() {
        val drops = TcpDropStats(synAck = 1, ack = 2, data = 5_000_000_000, finRst = 3)
        val traffic = TrafficSample(dropped = drops.total + 1, tunTcpDropped = drops.total)
        val legacy = Snapshot(traffic = traffic)
        val json = legacy.json()
        val old = json.getJSONObject("traffic")
        assertFalse(old.has("tcpDrops"))
        assertEquals(legacy, Snapshot.read(json))
        val row = Snapshot(traffic = traffic.copy(tcpDrops = drops))
        assertEquals(row, Snapshot.read(JSONObject(row.json().toString())))
        val fields = row.json().getJSONObject("traffic").getJSONObject("tcpDrops")
        assertEquals(setOf("synAck", "ack", "data", "finRst", "other"), fields.keys().asSequence().toSet())
        old.put("tcpDrops", fields)
        fields.put("address", "private.example")
        assertEquals(row, Snapshot.read(json))
        assertFalse(Snapshot.read(json).json().toString().contains("private.example"))
        for (bad in listOf(-1, "2", 2.0, 1, 3, Long.MAX_VALUE, JSONObject.NULL)) {
            fields.put("ack", bad)
            assertEquals(legacy, Snapshot.read(json))
        }
        fields.remove("ack")
        assertEquals(legacy, Snapshot.read(json))
    }

    @Test fun queueTimingsCanArriveSeparatelyAndDistinguishMissingFromZero() {
        val base = QueueStats(limit = 8192, maxQueuedBytes = 1500)
        fun row(queue: QueueStats) = Snapshot(transport = Transport.CLASSIC, traffic = TrafficSample(queue = queue))
        val old = row(base)
        val data = old.json()
        val queue = data.getJSONObject("traffic").getJSONObject("queue")
        assertFalse(queue.has("packets") || queue.has("residenceP95Ms") || queue.has("residenceP99Ms"))
        assertFalse(queue.has("lastWriteBytes") || queue.has("lastWriteMs"))
        queue.put("packets", 1).put("residenceP95Ms", 0).put("lastWriteBytes", 40)
        assertEquals(old, Snapshot.read(data))
        queue.put("residenceP99Ms", 0)
        val pending = row(base.copy(packets = 1))
        assertEquals(pending, Snapshot.read(data))
        assertEquals(pending, Snapshot.read(pending.json()))
        queue.put("lastWriteMs", 0).put("residenceP95Ms", 1)
        assertEquals(row(base.copy(lastWriteBytes = 40)), Snapshot.read(data))
        queue.put("lastWriteMs", -1).put("residenceP95Ms", "private.example")
        assertEquals(old, Snapshot.read(data))
        val app = RuntimeEnvironment.getApplication()
        val format = LogText(app)
        val timing = app.getString(R.string.diag_queue_residence, 1, 1, 0, 0)
        assertTrue(format.readings(pending, false).contains(timing))
        assertFalse(format.readings(old, false).contains(app.getString(R.string.diag_queue_residence, 0, 0, 0, 0)))
        assertFalse(format.readings(old, false).contains(app.getString(R.string.diag_last_write, 0, 0)))
    }

    @Test fun localizedProgressCoversBothRolesInLiveReadingsHistoryAndExport() {
        val app = RuntimeEnvironment.getApplication()
        val log = ConnectionLog(app)
        val queue = QueueStats(8192, 6000, 17000, 400, 5_000_000_000, 5, 8, 90,
            packets = 8_000_000_000, residenceP95Ms = 9, residenceP99Ms = 26, lastWriteBytes = 320, lastWriteMs = 0)
        val sample = TrafficSample(queue = queue, queueWaitMs = 5100, ackDelay = AckDelay(10, 0, 25, 30, 50),
            relayWritten = 6_000_000_000, relayWriteMs = 5600, relayReused = true, tunAgeMs = 0,
            tunTcpRefused = 7, tunTcpRecovered = 4, tunTcpDropped = 3, tcpAckStalls = 2,
            classicSplits = 6_000_000_001, dropped = 3, tcpDrops = TcpDropStats(ack = 1, data = 2),
            tunDelivered = 5_000_000_001)
        val row = Snapshot(stage = Stage.ACTIVE, transport = Transport.CLASSIC, traffic = sample)
        log.record(false, LogEvent.QUEUE_STALL, snapshot = row)
        log.record(true, LogEvent.RELAY_WRITE_STALL, snapshot = row)
        val entries = ConnectionLog(app).entries()
        assertEquals(listOf(row, row), entries.map { it.snapshot })
        for (tag in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val format = LogText(context)
            with(context) {
                val classic = listOf(getString(R.string.diag_classic_acks, 10, 50),
                    getString(R.string.diag_classic_ack_delay, 10, 25, 30))
                val bluetooth = listOf(getString(R.string.diag_queue_bytes, 6000, 8192),
                    getString(R.string.diag_queue_peak, 17000, 400), getString(R.string.diag_queue_wait, 5100),
                    getString(R.string.diag_queue_waits, 5_000_000_000, 90),
                    getString(R.string.diag_queue_delay, 256, 5, 8),
                    getString(R.string.diag_queue_residence, 256, 8_000_000_000, 9, 26),
                    getString(R.string.diag_last_write, 320, 0))
                val splits = getString(R.string.diag_classic_split, 6_000_000_001)
                val provider = listOf(getString(R.string.diag_relay_written, 6_000_000_000),
                    getString(R.string.diag_relay_write, 5600), splits)
                val types = getString(R.string.diag_tun_tcp_drops, 0, 1, 2, 0, 0)
                val receiver = listOf(getString(R.string.diag_tun_age, 0), types,
                    getString(R.string.diag_tun_delivered, 5_000_000_001),
                    getString(R.string.diag_tun_tcp_refused, 7), getString(R.string.diag_tun_tcp_results, 4, 3),
                    getString(R.string.diag_tcp_ack_stalls, 2))
                for (entry in entries) {
                    assertTrue(format.isIssue(entry) && !entry.event.terminal)
                    val hint = if (entry.host) R.string.hint_relay_write_stall else R.string.hint_queue_stall
                    assertEquals(getString(hint), format.hint(entry))
                    val live = format.readings(row, entry.host, live = true)
                    val exported = format.export(listOf(entry))
                    val own = if (entry.host) provider else receiver
                    for (label in classic + bluetooth + own + getString(R.string.diag_relay_reused)) {
                        assertTrue(live.contains(label))
                        assertTrue(exported.contains(label))
                    }
                    for (label in if (entry.host) receiver else provider) assertFalse(live.contains(label))
                }
                val aware = format.readings(row.copy(transport = Transport.AWARE), false)
                val dnsDrops = getString(R.string.diag_dns_tun_drops, 2)
                for (method in listOf(Transport.AWARE, Transport.CLASSIC)) {
                    val dns = row.copy(transport = method, dns = DnsSample(tunDrops = 2))
                    assertTrue(format.readings(dns, false).contains(dnsDrops))
                    assertFalse(format.readings(dns, true).contains(dnsDrops))
                }
                val legacy = row.copy(traffic = TrafficSample())
                assertFalse(format.readings(row.copy(traffic = sample.copy(tcpDrops = null)), false).contains(types))
                assertFalse(format.readings(legacy, false).contains(getString(R.string.diag_tcp_ack_stalls, 0)))
                assertFalse(format.readings(legacy, true).contains(getString(R.string.diag_classic_split, 0)))
                for (method in listOf(Transport.AWARE, Transport.CODED)) {
                    assertFalse(format.readings(row.copy(transport = method), true).contains(splits))
                }
                val coded = format.readings(row.copy(transport = Transport.CODED,
                    coded = CodedStats(tcpRecovered = 4, tcpDropped = 3)), false)
                for (label in classic + bluetooth) assertFalse(aware.contains(label))
                for (label in receiver) assertTrue(aware.contains(label))
                for (label in bluetooth) assertTrue(coded.contains(label))
                for (label in classic) assertFalse(coded.contains(label))
                assertTrue(coded.contains(getString(R.string.diag_coded_tun, 4, 3, 0)))
                assertTrue(coded.contains(types))
                assertFalse(coded.contains(getString(R.string.diag_tun_tcp_results, 4, 3)))
            }
        }
    }
}
