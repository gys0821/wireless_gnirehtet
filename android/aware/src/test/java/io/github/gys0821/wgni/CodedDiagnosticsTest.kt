package io.github.gys0821.wgni

import android.content.res.Configuration
import android.text.format.Formatter
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CodedDiagnosticsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val stats = CodedStats(coding = 2, rssi = -66, mtu = 247, tx = 512, rx = 1024,
        high = true, coordinated = true, changes = 3, reason = CodingReason.STRONG)
    private val active = Snapshot(stage = Stage.ACTIVE, transport = Transport.CODED,
        coded = stats, rate = TransferRate(12_500, 31_250))

    @Test fun handshakeTimingIsLocalRoleSpecificAndOptionalInHistory() {
        val delay = AckDelay(310, 45, 210, 371, 944)
        val row = active.copy(coded = stats.copy(handshakeDelay = delay))
        val raw = JSONObject(row.json().toString())
        assertEquals(row, Snapshot.read(raw))
        assertFalse(stats.json().has("handshakeDelay"))
        for (lang in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(lang))
            })
            val format = LogText(context)
            for (host in listOf(true, false)) {
                val kind = if (host) "SYN-ACK" else "SYN"
                val total = context.getString(R.string.diag_coded_handshake, kind, 310L, 45L, 944L)
                val recent = context.getString(R.string.diag_coded_handshake_delay, kind, 256L, 210L, 371L)
                val lines = format.readings(row, host)
                assertTrue(lines.contains(total) && lines.contains(recent))
                assertFalse(format.readings(row, !host).contains(total))
                assertFalse(format.readings(active, host).contains(recent))
            }
        }
        raw.getJSONObject("coded").getJSONObject("handshakeDelay").put("prioritized", 311)
        assertEquals(active, Snapshot.read(raw))
    }

    @Test fun optionalReadingsSurviveHistoryAndUnknownFieldsAreDiscarded() {
        val legacy = active.copy(coded = null)
        assertFalse(legacy.json().has("coded"))
        assertEquals(legacy, Snapshot.read(legacy.json()))
        val samples = CodingReason.entries.map { stats.copy(reason = it) } + listOf(
            CodedStats(), CodedStats(high = false, coding = 8, rssi = 0, failed = true, split = 5_000_000_000))
        for (sample in samples) {
            val row = active.copy(coded = sample)
            assertEquals(row, Snapshot.read(JSONObject(row.json().toString())))
        }
        val raw = active.json()
        raw.getJSONObject("coded").put("coding", 42).put("reason", "UNKNOWN").put("device", "private name")
        val safe = Snapshot.read(raw)
        assertEquals(stats.copy(coding = null, reason = null), safe.coded)
        assertFalse(safe.json().toString().contains("private name"))
    }

    @Test fun advertisingPowerAndDiscoveryAreSeparateFromTheConnectedSignal() {
        val row = active.copy(coded = stats.copy(advertisingDbm = 6, scanRssi = -94, discoveryMs = 314L))
        assertEquals(row, Snapshot.read(JSONObject(row.json().toString())))
        val bad = stats.json().put("advertisingDbm", 127).put("scanRssi", 127).put("discoveryMs", -1)
        assertEquals(stats, CodedStats.read(bad))
        val format = LogText(app)
        val ad = app.getString(R.string.diag_coded_ad_power, 6)
        val discovery = app.getString(R.string.diag_coded_discovery, 314L)
        val host = format.readings(row, true)
        val guest = format.readings(row, false)
        assertTrue(host.contains(ad) && !host.contains(discovery))
        assertTrue(guest.contains(discovery) && !guest.contains(ad))
        assertTrue(guest.contains(app.getString(R.string.diag_coded_scan_signal, -94)))
        assertTrue(guest.contains(app.getString(R.string.diag_coded_rssi, -66)))
    }

    @Test fun onlyReceiverReportsTunPressureAndOldEntriesStayQuiet() {
        val old = stats.json()
        assertFalse(old.has("tcpRecovered") || old.has("tcpDropped") || old.has("udpDropped"))
        assertEquals(stats, CodedStats.read(old))
        val row = active.copy(coded = stats.copy(tcpRecovered = 4, tcpDropped = 2, udpDropped = 3))
        assertEquals(row, Snapshot.read(JSONObject(row.json().toString())))
        for (lang in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(lang))
            })
            val label = context.getString(R.string.diag_coded_tun, 4L, 2L, 3L)
            val format = LogText(context)
            assertTrue(format.readings(row, false).contains(label))
            assertFalse(format.readings(row, true).contains(label))
            assertFalse(format.readings(active, false).contains(context.getString(R.string.diag_coded_tun, 0L, 0L, 0L)))
        }
    }

    @Test fun dnsLatencyBreakdownAndVpnDeliverySurviveHistoryForLongRangeReceivers() {
        val dns = DnsSample(slow = 1, lastMs = 8300, p50Ms = 300, p95Ms = 8300, maxMs = 9700,
            queueMs = 0, replyMs = 8300, tunDrops = 2)
        val row = active.copy(coded = stats.copy(dnsRecovered = 3), dns = dns)
        val log = ConnectionLog(app)
        log.record(false, LogEvent.DNS_SLOW, snapshot = row)
        val entry = ConnectionLog(app).entries().first()
        assertEquals(row, entry.snapshot)
        for (lang in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(lang))
            })
            val format = LogText(context)
            val labels = listOf(
                context.getString(R.string.diag_coded_dns_parts, 0L, 8300L),
                context.getString(R.string.diag_coded_dns_times, DnsSample.WINDOW, 300L, 8300L, 9700L),
                context.getString(R.string.diag_coded_dns_tun, 3L, 2L)
            )
            val live = format.readings(row, false, live = true)
            val exported = format.export(listOf(entry))
            assertEquals(context.getString(R.string.hint_coded_dns), format.hint(entry))
            assertEquals(context.getString(R.string.hint_dns), format.hint(entry.copy(transport = Transport.AWARE)))
            val host = format.readings(row, true)
            val classic = format.readings(row.copy(transport = Transport.CLASSIC), false)
            for (label in labels) {
                assertTrue(live.contains(label))
                assertTrue(exported.contains(label))
                assertFalse(host.contains(label))
                assertFalse(classic.contains(label))
            }
        }
    }

    @Test fun pendingDnsAndSenderCountersSurviveHistoryWithoutLeakingToOtherTransports() {
        val dns = DnsSample(pending = 3, unsent = 2, oldestUnsentMs = 8900L, oldestSentMs = 750L,
            smallReplies = 30, ednsReplies = 4, largerReplies = 1, expired = 2)
        val row = active.copy(coded = stats.copy(dnsCoalesced = 12, dnsRetried = 2, dnsHits = 6,
            negativeHits = 2, bufferedDns = 3, largeDns = 2, bonusDns = 7), dns = dns)
        assertEquals(row, Snapshot.read(row.json()))
        for (lang in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(lang))
            })
            val format = LogText(context)
            val host = format.readings(row, true)
            val receiver = format.readings(row, false)
            assertTrue(host.contains(context.getString(R.string.diag_coded_dns_host, 3, 2)))
            for (label in listOf(
                context.getString(R.string.diag_coded_dns_unsent, 2, 8900),
                context.getString(R.string.diag_coded_dns_sent, 1, 750),
                context.getString(R.string.diag_coded_dns_sizes, 30, 4, 1),
                context.getString(R.string.diag_coded_dns_cache, 6, 2, 12, 2, 7),
                context.getString(R.string.diag_coded_dns_expired, 2))) {
                assertTrue(receiver.contains(label))
                assertFalse(host.contains(label))
                assertFalse(format.readings(row.copy(transport = Transport.CLASSIC), false).contains(label))
            }
        }
        val expired = active.copy(dns = DnsSample(expired = 1, unconfirmed = true))
        assertEquals(expired, Snapshot.read(expired.json()))
        assertTrue(LogText(app).readings(expired, false).contains(app.getString(R.string.dns_unconfirmed)))
    }

    @Test fun olderOrMalformedDnsEntriesKeepTheirOriginalCountersAndNoInventedTimings() {
        val legacy = active.copy(dns = DnsSample(pending = 2, errors = 1, lastMs = 203, lastError = 5))
        val raw = legacy.json()
        val dns = raw.getJSONObject("dns")
        val coded = raw.getJSONObject("coded")
        assertFalse(coded.has("dnsRecovered"))
        for (key in listOf("p50Ms", "p95Ms", "maxMs", "queueMs", "replyMs", "tunDrops")) {
            assertFalse(dns.has(key))
        }
        assertEquals(legacy, Snapshot.read(raw))
        dns.put("p50Ms", -1).put("p95Ms", 1.5).put("maxMs", "500").put("queueMs", "private.example")
            .put("replyMs", -2).put("tunDrops", -1)
        coded.put("dnsRecovered", -1)
        assertEquals(legacy, Snapshot.read(raw))
        val partial = legacy.copy(dns = legacy.dns!!.copy(queueMs = 0, p50Ms = 500, p95Ms = 105, maxMs = 700))
        val format = LogText(app)
        assertEquals(format.readings(legacy, false), format.readings(partial, false))
    }

    @Test fun setupErrorsAreLocalizedInLiveDiagnosticsAndHistoryAfterRecovery() {
        val log = ConnectionLog(app)
        val scan = Snapshot(stage = Stage.DISCOVERY, transport = Transport.CODED,
            coded = CodedStats(scanError = 6))
        val path = scan.copy(stage = Stage.PATH, coded = CodedStats(rssi = -99, gattStatus = 147))
        val recovered = active.copy(coded = CodedStats(coding = 8, gattStatus = 147, phyStatus = 257))
        log.record(false, LogEvent.RETRY, fault = Fault.BT_SCAN, snapshot = scan)
        log.record(false, LogEvent.RETRY, fault = Fault.BT_CONNECT, snapshot = path)
        log.record(false, LogEvent.RECOVERED, snapshot = recovered)
        val entries = ConnectionLog(app).entries()
        assertEquals(listOf(recovered, path, scan), entries.map { it.snapshot })
        for (lang in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(lang))
            })
            val format = LogText(context)
            val scanLabel = context.getString(R.string.diag_coded_scan_error, 6)
            val gattLabel = context.getString(R.string.diag_coded_gatt_error, 147)
            val phyLabel = context.getString(R.string.diag_coded_phy_error, 257)
            assertTrue(format.readings(scan, false, live = true).contains(scanLabel))
            val setup = format.readings(path, false, live = true)
            assertTrue(setup.contains(gattLabel))
            assertFalse(setup.contains(context.getString(R.string.diag_coded_phy)))
            val live = format.readings(recovered, false, live = true)
            assertTrue(live.contains(phyLabel))
            assertTrue(live.contains(gattLabel))
            assertFalse(live.contains(scanLabel))
            assertFalse(format.isIssue(entries.first()))
            val export = format.export(entries)
            for (label in listOf(scanLabel, gattLabel, phyLabel)) assertTrue(export.contains(label))
        }
    }

    @Test fun absentOrInvalidStatusesDoNotInventErrorsOrExposeText() {
        val data = stats.json()
        for (key in listOf("scanError", "gattStatus", "phyStatus")) assertFalse(data.has(key))
        for (invalid in listOf(0, -1, "private name", 1.5, 4_294_967_297L)) {
            data.put("scanError", invalid).put("gattStatus", invalid).put("phyStatus", invalid)
            assertEquals(stats, CodedStats.read(data))
        }
    }

    @Test fun signalAgeAndDownloadLimitRemainOptionalAndRoundTripThroughHistory() {
        val legacy = stats.json()
        for (key in listOf("lastRssi", "rssiAgeMs", "tcpLimit")) assertFalse(legacy.has(key))
        assertEquals(stats, CodedStats.read(legacy))
        val bad = legacy.put("lastRssi", 127).put("rssiAgeMs", -1).put("tcpLimit", 0)
        assertEquals(stats, CodedStats.read(bad))
        val stale = active.copy(coded = CodedStats(lastRssi = -99, rssiAgeMs = 27_123))
        val fresh = active.copy(coded = CodedStats(rssi = -72, lastRssi = -72, rssiAgeMs = 0))
        val provider = active.copy(coded = CodedStats(tcpLimit = 768))
        val log = ConnectionLog(app)
        log.record(false, LogEvent.PEER_SLOW, snapshot = stale)
        log.record(false, LogEvent.FLOW_RESUMED, snapshot = fresh)
        log.record(true, LogEvent.WRITE_STALL, snapshot = provider)
        val entries = ConnectionLog(app).entries()
        assertEquals(listOf(provider, fresh, stale), entries.map { it.snapshot })
        for (lang in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(lang))
            })
            val format = LogText(context)
            val pastSignal = context.getString(R.string.diag_coded_last_rssi, -99)
            val age = context.getString(R.string.diag_coded_rssi_age, 27L)
            val limit = context.getString(R.string.diag_coded_tcp_limit, 768)
            val old = format.readings(stale, false, live = true)
            assertTrue(old.contains(pastSignal) && old.contains(age))
            val current = format.readings(fresh, false, live = true)
            assertTrue(current.contains(context.getString(R.string.diag_coded_rssi, -72)))
            assertEquals(1, Regex("RSSI").findAll(current).count())
            assertTrue(format.readings(provider, true, live = true).contains(limit))
            assertFalse(format.readings(provider, false, live = true).contains(limit))
            val export = format.export(entries)
            for (label in listOf(pastSignal, age, limit)) assertTrue(export.contains(label))
        }
    }

    @Test fun ackSavingsAreOptionalAndShownOnlyForBluetoothProviders() {
        val text = LogText(app)
        val legacy = active.copy(traffic = TrafficSample())
        assertFalse(legacy.json().getJSONObject("traffic").has("ackSavedBytes"))
        assertNull(Snapshot.read(legacy.json()).traffic?.ackSavedBytes)
        for (method in listOf(Transport.CLASSIC, Transport.CODED, Transport.AWARE)) {
            for (saved in listOf(0L, 5_000_000_004L)) {
                val row = legacy.copy(transport = method, traffic = TrafficSample(ackSavedBytes = saved))
                val label = app.getString(R.string.diag_ack_savings, saved)
                assertEquals(row, Snapshot.read(JSONObject(row.json().toString())))
                assertEquals(method.isBluetooth, text.readings(row, host = true, live = true).contains(label))
                assertEquals(method.isBluetooth, text.readings(row, host = true).contains(label))
                assertFalse(text.readings(row, host = false).contains(label))
            }
        }
    }

    @Test fun localAckDelayAppearsOnBothCodedPeersAndSurvivesHistoryAndExport() {
        val log = ConnectionLog(app)
        val a = active.copy(traffic = TrafficSample(ackDelay = AckDelay(5_000_000_000, 12, 25, 43, 510)))
        val b = active.copy(traffic = TrafficSample(ackDelay = AckDelay(1, 0, 0, 0, 0)))
        log.record(true, LogEvent.STOPPED, snapshot = a)
        log.record(false, LogEvent.STOPPED, snapshot = b)
        val entries = ConnectionLog(app).entries()
        assertEquals(listOf(b, a), entries.map { it.snapshot })
        for (lang in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(lang))
            })
            val format = LogText(context)
            for (entry in entries) {
                val row = requireNotNull(entry.snapshot)
                val counts = if (entry.host) context.getString(R.string.diag_coded_acks, 5_000_000_000, 12, 510)
                    else context.getString(R.string.diag_coded_acks, 1, 0, 0)
                val delay = if (entry.host) context.getString(R.string.diag_coded_ack_delay, 256, 25, 43)
                    else context.getString(R.string.diag_coded_ack_delay, 1, 0, 0)
                for (label in listOf(counts, delay)) {
                    assertTrue(format.readings(row, entry.host, live = true).contains(label))
                    assertTrue(format.export(listOf(entry)).contains(label))
                    for (method in listOf(Transport.CLASSIC, Transport.AWARE)) {
                        assertFalse(format.readings(row.copy(transport = method), entry.host).contains(label))
                    }
                }
            }
        }
    }

    @Test fun missingAndInvalidAckDelaysLeaveOtherReadingsIntact() {
        val legacy = active.copy(traffic = TrafficSample(sent = 80, ackSavedBytes = 18))
        val row = legacy.json()
        val traffic = row.getJSONObject("traffic")
        assertFalse(traffic.has("ackDelay"))
        assertEquals(legacy, Snapshot.read(row))
        val delay = JSONObject().put("count", 2).put("prioritized", 1).put("p95Ms", 5).put("p99Ms", 8)
        traffic.put("ackDelay", delay)
        assertEquals(legacy, Snapshot.read(row))
        delay.put("maxMs", 10)
        for ((key, value) in listOf("count" to 0, "prioritized" to 3, "p95Ms" to -1, "p99Ms" to 4,
            "maxMs" to 7, "count" to "private name", "p95Ms" to 1.5)) {
            traffic.put("ackDelay", JSONObject(delay.toString()).put(key, value))
            assertEquals(legacy, Snapshot.read(row))
        }
    }

    @Test fun tuningAndFallbackAreAdvisoryAndExportInTheSelectedLanguage() {
        val log = ConnectionLog(app)
        log.record(false, LogEvent.CODED_TUNING, snapshot = active)
        val limited = active.copy(coded = stats.copy(coding = 8, reason = CodingReason.PEER,
            high = null, failed = true, split = 17))
        log.record(true, LogEvent.CODED_FALLBACK, snapshot = limited)
        val entries = ConnectionLog(app).entries()
        assertEquals(listOf(limited, active), entries.map { it.snapshot })
        assertTrue(entries.all { it.event.advisory && !it.event.terminal && !LogText(app).isIssue(it) })
        for (lang in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(lang))
            })
            val export = LogText(context).export(entries)
            with(context) {
                assertTrue(export.contains(getString(R.string.log_coded_request, 2)))
                assertTrue(export.contains(getString(R.string.log_coded_fallback)))
                assertTrue(export.contains(getString(R.string.diag_coded_request, 8)))
                assertTrue(export.contains(getString(R.string.diag_coded_reason, getString(R.string.coding_peer))))
                assertTrue(export.contains(getString(R.string.diag_coded_hints, getString(R.string.diag_on), 3)))
                assertTrue(export.contains(getString(R.string.diag_coded_limited)))
                assertTrue(export.contains(getString(R.string.diag_coded_rssi, -66)))
                assertTrue(export.contains(getString(R.string.diag_coded_mtu, 247)))
                assertTrue(export.contains(getString(R.string.diag_coded_tx, 512)))
                assertTrue(export.contains(getString(R.string.diag_coded_rx, 1024)))
                assertTrue(export.contains(getString(R.string.diag_coded_split, 17L)))
                assertTrue(export.contains(getString(R.string.diag_coded_rate, 100.0, 250.0)))
            }
        }
    }

    @Test fun liveReadingsDistinguishProviderSplitsAndReceiverPriorityFromPhyChecks() {
        val format = LogText(app)
        val row = active.copy(coded = stats.copy(split = 7))
        val host = format.readings(row, host = true, live = true)
        val guest = format.readings(row, host = false, live = true)
        assertTrue(host.contains(app.getString(R.string.diag_coded_split, 7L)))
        assertFalse(guest.contains(app.getString(R.string.diag_coded_split, 7L)))
        for (label in listOf(R.string.diag_coded_high, R.string.diag_coded_phy)) {
            assertFalse(host.contains(app.getString(label)))
            assertTrue(guest.contains(app.getString(label)))
        }
        val balanced = format.readings(active.copy(coded = stats.copy(high = false)), false)
        assertTrue(balanced.contains(app.getString(R.string.diag_coded_balanced)))
        val unknown = format.readings(active.copy(coded = CodedStats()), false)
        assertFalse(unknown.contains(app.getString(R.string.diag_coded_balanced)))
        assertFalse(unknown.contains("S="))
        assertFalse(unknown.contains("RSSI"))
        assertFalse(unknown.contains("MTU"))
    }

    @Test fun writeHintsFollowTheTransportSpecificStallLimit() {
        val format = LogText(app)
        fun hint(method: Transport, writeMs: Long): String? {
            val row = Snapshot(transport = method, traffic = TrafficSample(writeMs = writeMs))
            return format.hint(ConnectionLog.Entry(1, 1, false, LogEvent.STOPPED, null, null, 0,
                snapshot = row))
        }
        assertNull(hint(Transport.CODED, 9_999))
        assertEquals(app.getString(R.string.hint_bt_write), hint(Transport.CODED, 10_000))
        assertEquals(app.getString(R.string.hint_bt_write), hint(Transport.CLASSIC, 5_000))
        assertEquals(app.getString(R.string.hint_write), hint(Transport.AWARE, 5_000))
    }

    @Test fun leOverviewKeepsBytesAndAlsoConvertsTheSampleToDecimalKilobits() {
        val format = LogText(app)
        val bytes = app.getString(R.string.diag_rate, Formatter.formatShortFileSize(app, 12_500),
            Formatter.formatShortFileSize(app, 31_250))
        val bits = app.getString(R.string.diag_coded_rate, 100.0, 250.0)
        val le = format.overview(active)
        assertTrue(le.contains(bytes))
        assertTrue(le.contains(bits))
        assertFalse(format.overview(active.copy(rate = null)).contains(bits))
        val classic = format.overview(active.copy(transport = Transport.CLASSIC, coded = null))
        assertTrue(classic.contains(bytes))
        assertFalse(classic.contains(bits))
    }
}
