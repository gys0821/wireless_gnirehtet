package io.github.gys0821.wgni

import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class ConnectionOwnerProbeTest {
    private val target = InetSocketAddress("192.0.2.42", 24000)
    private val x = 10121
    private val y = 10122
    private val sent = LinkedBlockingQueue<ByteArray>()
    private val failed = CountDownLatch(1)

    private fun packet(port: Int, udp: String? = null, length: Int = 40): ByteArray {
        val data = ByteArray(if (udp == null) length else 28 + udp.length)
        fun word(offset: Int, value: Int) {
            data[offset] = (value shr 8).toByte()
            data[offset + 1] = value.toByte()
        }
        data[0] = 0x45
        word(2, data.size)
        data[9] = if (udp == null) 6 else 17
        data[12] = 10
        data[15] = 2
        target.address.address.copyInto(data, 16)
        word(20, port)
        word(22, target.port)
        if (udp == null) {
            data[32] = 0x50
            data[33] = 2
        } else {
            word(24, data.size - 20)
            udp.toByteArray().copyInto(data, 28)
        }
        return data
    }

    private fun ConnectionOwnerProbe.send(data: ByteArray, size: Int = data.size) {
        submit(data, size, { bytes, n -> sent.add(bytes.copyOf(n)) }, failed::countDown)
    }

    private fun ConnectionOwnerProbe.drain(): String {
        val deadline = System.nanoTime() + SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            val result = summary()
            if ("pending=0 " in result) return result
            Thread.sleep(1)
        }
        error("UID worker stalled")
    }

    @Test fun rejectsAnythingOutsideTheTestEnvelopeBeforeLookup() {
        val calls = AtomicInteger()
        ConnectionOwnerProbe(target, x, y) { _, _, _ -> calls.incrementAndGet() }.use { probe ->
            val invalid = listOf(
                packet(31999), packet(34000), packet(32000).apply { this[15] = 1 },
                packet(32000).apply { this[19] = 43 }, packet(32000).apply { this[23] = 0 },
                packet(32000).apply { this[6] = 32 }, ByteArray(0),
                packet(0, "WGNI-P0 X c\n"), packet(5000, "WGNI-P0 Z c\n"),
                packet(5000, "WGNI-P0 X \n"), packet(5000, "WGNI-P0 X c\nmore\n"),
                packet(5000, "WGNI-P0 X u?\n"), packet(5000, "WGNI-P0 Y u"),
                packet(5000, "OTHER-P0 Y c\n"), packet(5000, "WGNI-P0 Y ${"c".repeat(49)}\n")
            )
            for (data in invalid) probe.send(data)
            assertTrue("excluded=${invalid.size} " in probe.drain())
            assertEquals(0, calls.get())
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun copiesOnlyValidBytesAndUsesOriginalEndpointsForEveryTcpPacket() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val requests = LinkedBlockingQueue<Triple<Int, InetSocketAddress, InetSocketAddress>>()
        ConnectionOwnerProbe(target, x, y, { protocol, local, remote ->
            requests.add(Triple(protocol, local, remote))
            entered.countDown()
            check(resume.await(3, SECONDS))
            if (local.port == 32999) x else y
        }, { 0L }).use { probe ->
            val input = packet(32999).copyOf(1500)
            probe.send(input, 40)
            assertTrue(entered.await(3, SECONDS))
            input.fill(0)
            probe.send(packet(32999))
            resume.countDown()
            repeat(2) {
                assertArrayEquals(packet(32999), sent.poll(3, SECONDS))
                assertEquals(Triple(6, InetSocketAddress("10.0.0.2", 32999), target), requests.poll())
            }
            probe.send(packet(33000))
            assertArrayEquals(packet(33000), sent.poll(3, SECONDS))
            assertTrue("TCP packets=3 flows=2" in probe.drain())
        }
    }

    @Test fun retryKeepsOrderAndRechecksRapidUdpPortReuse() {
        val calls = AtomicInteger()
        val time = AtomicLong()
        val first = packet(4242, "WGNI-P0 X c_a-A0\n")
        val second = packet(4242, "WGNI-P0 Y u${"a".repeat(47)}\n")
        ConnectionOwnerProbe(target, x, y, { protocol, local, remote ->
            check(protocol == 17 && local == InetSocketAddress("10.0.0.2", 4242) && remote == target)
            when (calls.incrementAndGet()) {
                1 -> -1
                2 -> {
                    time.set(21_000_000L)
                    x
                }
                else -> y
            }
        }, time::get).use { probe ->
            probe.send(first)
            probe.send(second)
            assertArrayEquals(first, sent.poll(3, SECONDS))
            assertArrayEquals(second, sent.poll(3, SECONDS))
            val report = probe.drain()
            assertTrue("UDP packets=2 flows=1" in report && "firstUnknown=1 retryOK=1" in report)
            assertTrue("UDP-c packets=1" in report && "UDP-u packets=1" in report)
            assertTrue("p50/p95=0.0/21.0ms" in report)
            assertEquals(3, calls.get())
        }
    }

    @Test fun countsCrossedAndUnrelatedOwnersAndFinalUnknownWithoutForwarding() {
        val calls = AtomicInteger()
        val probe = ConnectionOwnerProbe(target, x, y, { _, local, _ ->
            calls.incrementAndGet()
            when (local.port) {
                32000 -> y
                33000 -> x
                32001 -> 10500
                else -> -1
            }
        }, { 0L })
        probe.use {
            for (port in listOf(32000, 33000, 32001, 32002)) probe.send(packet(port))
            val report = probe.drain()
            assertTrue("X→Y=1 Y→X=1 other=1" in report)
            assertTrue("unknown=1/40B" in report && "drop=4" in report)
            assertEquals(5, calls.get())
        }
        assertTrue("drop=4" in probe.summary())
        assertTrue(sent.isEmpty())
        for (value in listOf("192.0.2.42", "32001", "10121", "10500")) assertFalse(value in probe.summary())
    }

    @Test fun deadlineIncludesBothQueueWaitAndLookup() {
        val time = AtomicLong()
        val calls = AtomicInteger()
        val resume = CountDownLatch(1)
        ConnectionOwnerProbe(target, x, y, { _, _, _ ->
            calls.incrementAndGet()
            check(resume.await(3, SECONDS))
            time.set(100_000_000L)
            x
        }, time::get).use { probe ->
            probe.send(packet(32000))
            probe.send(packet(32000))
            resume.countDown()
            val report = probe.drain()
            assertTrue("expired=2" in report && "unknown=2/80B" in report)
            assertEquals(1, calls.get())
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun limitsIncludeInFlightLookupAndCloseDiscardsLateOwner() {
        fun checkLimit(n: Int, input: (Int) -> ByteArray) {
            val entered = CountDownLatch(1)
            val returned = CountDownLatch(1)
            val probe = ConnectionOwnerProbe(target, x, y, { _, _, _ ->
                entered.countDown()
                try {
                    CountDownLatch(1).await(3, SECONDS)
                } catch (_: InterruptedException) {
                    // Simulate a Binder reply that can arrive after close.
                }
                returned.countDown()
                x
            }, { 0L })
            probe.use {
                probe.send(input(0))
                assertTrue(entered.await(3, SECONDS))
                for (i in 1..n) probe.send(input(i))
                assertTrue("pending=$n " in probe.summary() && "overflow=1" in probe.summary())
            }
            assertTrue(returned.await(3, SECONDS))
            probe.close()
            probe.send(input(0))
            assertTrue("drop=${n + 1}" in probe.summary())
            assertTrue(sent.isEmpty())
            assertEquals(1L, failed.count)
        }
        checkLimit(8) { packet(32000) }
        checkLimit(256) { packet(32000 + it) }
        checkLimit(8) { packet(32000 + it, length = 65535) }
    }

    @Test fun permissionLossAndLookupFailureStopTheAttempt() {
        for (failure in listOf(SecurityException(), IllegalStateException())) {
            val fatal = CountDownLatch(1)
            val calls = AtomicInteger()
            ConnectionOwnerProbe(target, x, y, { _, _, _ ->
                calls.incrementAndGet()
                throw failure
            }, { 0L }).use { probe ->
                probe.submit(packet(32000), 40, { _, _ -> fail() }, fatal::countDown)
                assertTrue(fatal.await(3, SECONDS))
                probe.send(packet(32000))
                assertEquals(1, calls.get())
                assertTrue("fatal=1" in probe.summary() && "drop=1" in probe.summary())
            }
        }
    }
}
