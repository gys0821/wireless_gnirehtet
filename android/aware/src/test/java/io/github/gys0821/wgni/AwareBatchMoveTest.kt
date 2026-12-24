package io.github.gys0821.wgni

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class AwareBatchMoveTest {
    @Test fun moveWaitsForBlockedAwareBatchAndPreservesPartialNextFrame() {
        val burst = relayTcpPacket(1500) + relayTcpPacket(40, flags = 0x10) + relayTcpPacket(4096)
        val tail = relayTcpPacket(321)
        val last = relayTcpPacket(789)
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val refill = CountDownLatch(1)
        // Force a single read containing a complete burst and seven bytes
        // of the next header. The second read proves forwarding has ended.
        val input = object : ByteArrayInputStream(burst + tail + last) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos == 0) return super.read(b, off, minOf(len, burst.size + 7))
                refill.countDown()
                return super.read(b, off, len)
            }
        }
        val relay = RelaySession(object : Socket() {
            override fun getInputStream() = input
            override fun getOutputStream() = ByteArrayOutputStream()
        }, 99)
        val completed = LinkedBlockingQueue<Int>()
        val moved = LinkedBlockingQueue<ByteArray>()
        val errors = LinkedBlockingQueue<Exception>()
        val out = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                blocked.countDown()
                check(release.await(5, SECONDS))
                super.write(b, off, len)
            }
        }
        val peer = PeerStream(Closeable {}, byteArrayOf().inputStream(), out)
        PeerWire(peer, {}, { errors.add(it) }, host = true).use { wire ->
            val old = relay.Path(Transport.AWARE, { packet, n, cache ->
                completed.add(wire.write(packet, n, cache))
            }, { _, e -> errors.add(e) })
            val next = relay.Path(Transport.CLASSIC, { packet, n, cache ->
                moved.add(packet.copyOf(cache.appendFrames(packet, n)))
            }, { _, e -> errors.add(e) })
            try {
                old.start(false)
                assertTrue(blocked.await(3, SECONDS))
                assertTrue(next.reserve(old))
                assertFalse(next.paused())
                assertThrows(IOException::class.java) { next.seal() }
                assertTrue(completed.isEmpty())
                release.countDown()
                assertTrue(refill.await(3, SECONDS))
                assertTrue(next.paused())
                assertEquals(listOf(burst.size), completed.toList())
                assertArrayEquals(burst, out.toByteArray())
                next.seal()
                old.close()
                next.start(true)
                // EOF follows every forwarded byte. No duplicate or stale
                // Aware grouping may reach the new path.
                assertTrue(errors.poll(3, SECONDS) is EOFException)
                assertArrayEquals(tail, moved.poll())
                assertArrayEquals(last, moved.poll())
                assertTrue(moved.isEmpty())
                assertEquals(listOf(burst.size), completed.toList())
            } finally {
                release.countDown()
                next.close()
                old.close()
            }
        }
    }
}
