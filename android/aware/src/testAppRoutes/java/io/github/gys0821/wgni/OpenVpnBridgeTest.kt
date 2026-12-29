package io.github.gys0821.wgni

import android.content.ContextWrapper
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OpenVpnBridgeTest {
    @get:Rule val storage = TemporaryFolder()

    private fun context() = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getNoBackupFilesDir(): File = storage.root
    }

    @Test @Config(sdk = [30, 35])
    fun onlyExplicitPairingCreatesAStablePrivateKey() {
        val provider = OpenVpnProvider(context())
        val key = File(storage.root, "openvpn.key")
        assertFalse(provider.installed())
        assertEquals("NOT_PAIRED", provider.status())
        provider.openTunnel().use {
            it.observe { fail("Missing pairing started a worker") }
            assertFalse(it.fresh())
        }
        assertFalse(key.exists())
        val code = provider.pairingCode()
        assertTrue(code.matches(Regex("[a-f0-9]{64}")))
        assertEquals(32L, key.length())
        assertEquals(code, OpenVpnProvider(context()).pairingCode())
        assertEquals("PAIRED", provider.status())
        provider.openTunnel().use {
            assertEquals("OPENVPN_NOT_FOUND", provider.status())
            assertFalse(it.matchesOwner(-1))
            assertFalse(it.fresh())
        }
        installRouteApp("de.blinkt.openvpn", 10100)
        assertTrue(provider.installed())
        val previous = provider.openTunnel()
        provider.openTunnel().use {
            previous.close()
            assertEquals("WAIT_TERMUX", provider.status())
            assertFalse(it.matchesOwner(10101))
            assertEquals("OTHER_VPN", provider.status())
            assertTrue(it.matchesOwner(10100))
            assertFalse(it.fresh())
        }
        assertEquals("PAIRED", provider.status())
        assertEquals(code, provider.pairingCode())
    }

    @Test fun malformedPairingBlocksWithoutSilentlyReplacingTheFile() {
        val provider = OpenVpnProvider(context())
        installRouteApp("de.blinkt.openvpn", 10100)
        val key = File(storage.root, "openvpn.key")
        for (length in listOf(0, 31, 33)) {
            key.writeBytes(ByteArray(length))
            assertEquals("PAIR_INVALID", provider.status())
            assertThrows(Exception::class.java) { provider.pairingCode() }
            provider.openTunnel().use {
                it.observe { fail("Invalid pairing started a worker") }
                assertFalse(it.fresh())
                assertEquals("PAIR_INVALID", provider.status())
            }
            assertEquals(length.toLong(), key.length())
        }
    }

    @Test fun closingTheProbeCancelsTheCurrentReadAndPreventsAnotherConnection() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            val probe = BridgeProbe(ByteArray(32), server.localPort)
            val read = FutureTask { runCatching { probe.read() }.isFailure }
            Thread(read).start()
            server.accept().use { connection ->
                connection.soTimeout = 3000
                assertNotNull(connection.getInputStream().bufferedReader().readLine())
                probe.close()
                assertTrue(read.get(3, TimeUnit.SECONDS))
            }
            assertThrows(IOException::class.java) { probe.read() }
        }
    }

    @Test fun fragmentedRepliesAndRejectedFramesCannotContaminateTheNextPoll() {
        // A single probe is reused by the observer. Alternate valid, invalid
        // and oversized replies, including a valid MAC for an old challenge.
        val key = ByteArray(32) { it.toByte() }
        fun sign(text: String): String {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(text.toByteArray(Charsets.US_ASCII))
                .joinToString("") { "%02x".format(it) }
        }
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            BridgeProbe(key, server.localPort).use { probe ->
                fun exchange(reply: (String) -> String): Result<BridgeProbe.Sample> {
                    val read = FutureTask { runCatching { probe.read() } }
                    Thread(read).start()
                    server.accept().use { peer ->
                        peer.soTimeout = 3000
                        val challenge = peer.getInputStream().bufferedReader().readLine().substringBeforeLast(' ')
                        val bytes = reply(challenge).toByteArray(Charsets.US_ASCII)
                        val out = peer.getOutputStream()
                        out.write(bytes, 0, 3)
                        out.flush()
                        Thread.sleep(10)
                        out.write(bytes, 3, bytes.size - 3)
                    }
                    return read.get(3, TimeUnit.SECONDS)
                }
                var previous = ""
                fun valid(challenge: String): String {
                    val body = "$challenge UP ${"a".repeat(32)} 101 99"
                    return "$body ${sign(body)}\n"
                }
                assertEquals(101L, exchange { valid(it).also { value -> previous = value } }.getOrThrow().sent)
                assertTrue(exchange { previous }.exceptionOrNull() is SecurityException)
                assertTrue(exchange { "x".repeat(221) + "\n" }.exceptionOrNull() is SecurityException)
                assertTrue(exchange { "abc\u0000\n" }.exceptionOrNull() is SecurityException)
                assertTrue(exchange { valid(it).trimEnd() }.exceptionOrNull() is SecurityException)
                assertEquals(99L, exchange(::valid).getOrThrow().received)
            }
        }
    }

    @Test fun theDeadlineIncludesTimeSpentWaitingForTheReply() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            BridgeProbe(ByteArray(32), server.localPort).use { probe ->
                val read = FutureTask { runCatching { probe.read() }.exceptionOrNull() }
                Thread(read).start()
                server.accept().use { peer ->
                    peer.soTimeout = 3000
                    peer.getInputStream().bufferedReader().readLine()
                    org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1500))
                    peer.getOutputStream().write("late\n".toByteArray())
                    assertTrue(read.get(3, TimeUnit.SECONDS) is java.net.SocketTimeoutException)
                }
            }
        }
    }

    @Test fun authenticatedLoopbackProtocolInteroperatesWithShippedPython() {
        val dir = listOf(File("../../termux"), File("termux")).first { File(it,"nord_bridge.py").exists() }
        val code = """
import asyncio, sys
sys.path.insert(0,sys.argv[1])
from nord_bridge import Bridge
async def test():
    bridge=Bridge("127.0.0.1", 0, bytes(range(32)))
    bridge.state="UP"
    bridge.epoch="1"*32
    bridge.sent=3050000000
    bridge.received=92
    async with await asyncio.start_server(bridge.control,"127.0.0.1",0) as server:
        print(server.sockets[0].getsockname()[1],flush=True)
        await asyncio.sleep(12)
asyncio.run(test())
"""
        val worker = ProcessBuilder("python3","-IB","-c",code,dir.canonicalPath).start()
        try {
            val port = worker.inputStream.bufferedReader().readLine().toInt()
            val key = ByteArray(32) { it.toByte() }
            val sample = BridgeProbe(key, port).read()
            assertEquals("UP", sample.state)
            assertEquals("1".repeat(32), sample.epoch)
            assertEquals(3050000000L, sample.sent)
            assertEquals(92L, sample.received)
            assertThrows(SecurityException::class.java) { BridgeProbe(ByteArray(32), port).read() }
        } finally {
            worker.destroyForcibly()
            worker.waitFor(3, TimeUnit.SECONDS)
        }
    }

    @Test fun identityAndAbsenceFailClosed() {
        val missing = OpenVpnTunnel(null, 10100)
        assertFalse(missing.fresh())
        assertEquals("NOT_PAIRED", missing.status)
        val tunnel = OpenVpnTunnel(ByteArray(32), 10100)
        assertFalse(tunnel.matchesOwner(10101))
        assertEquals("OTHER_VPN", tunnel.status)
        assertTrue(tunnel.matchesOwner(10100))
        assertTrue(tunnel.matchesOwner(-1))
        assertFalse(tunnel.fresh())
        tunnel.close()
        assertFalse(tunnel.fresh())
        assertFalse(OpenVpnTunnel(ByteArray(32), null).matchesOwner(-1))
    }

    @Test fun expiryRequiresTwoNewSamplesEvenWhenAndroidKeepsTheTun() {
        val stream = BridgeContinuity()
        val up = BridgeProbe.Sample("UP", "1".repeat(32), 12, 34)
        assertFalse(stream.fresh(0))
        assertNull(stream.update(up, 0))
        assertFalse(stream.fresh(1_600))
        assertEquals(up.epoch, stream.update(up, 1_600))
        assertTrue(stream.fresh(6_399))
        assertFalse(stream.fresh(6_400))
        assertNull(stream.update(up, 6_400))
        assertFalse(stream.fresh(6_400))
        assertEquals(up.epoch, stream.update(up, 8_000))
        assertTrue(stream.fresh(8_000))
    }

    @Test fun failedProbeOrTransportLossRevokesAnUnexpiredGrantImmediately() {
        val up = BridgeProbe.Sample("UP", "1".repeat(32), 12, 34)
        for (loss in listOf(null, up.copy(state = "WAIT"), up.copy(state = "DIAL"))) {
            val stream = BridgeContinuity()
            assertNull(stream.update(up, 0))
            assertEquals(up.epoch, stream.update(up, 1_600))
            assertTrue(stream.fresh(3_200))
            assertNull(stream.update(loss, 3_200))
            assertFalse(stream.fresh(3_200))
            assertNull(stream.update(up, 4_800))
            assertFalse(stream.fresh(4_800))
            assertEquals(up.epoch, stream.update(up, 6_400))
        }
    }

    @Test fun replacementStreamCannotInheritTheOldGrant() {
        val stream = BridgeContinuity()
        val first = BridgeProbe.Sample("UP", "1".repeat(32), 12, 34)
        val second = first.copy(epoch = "2".repeat(32))
        assertNull(stream.update(first, 0))
        assertEquals(first.epoch, stream.update(first, 1_600))
        assertNull(stream.update(second, 3_200))
        assertFalse(stream.fresh(3_200))
        assertEquals(second.epoch, stream.update(second, 4_800))
        assertTrue(stream.fresh(4_800))
    }
}
