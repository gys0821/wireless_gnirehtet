package io.github.gys0821.wgni

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class TunnelSessionTest {
    private class Device : TunDevice {
        val inbound = mutableListOf<Int>()
        val consumed = LinkedBlockingQueue<Int>()
        val readers = mutableSetOf<Thread>()
        var closes = 0
        var polls = 0
        val polledAgain = CountDownLatch(1)
        private val outgoing = LinkedBlockingQueue<Int>()
        private val wake = Semaphore(0)

        fun enqueue(value: Int) {
            outgoing.add(value)
            wake.release()
        }

        override fun poll(): Boolean {
            if (++polls == 2) polledAgain.countDown()
            wake.tryAcquire(50, TimeUnit.MILLISECONDS)
            return outgoing.isNotEmpty()
        }

        override fun read(packet: ByteArray): Int {
            readers.add(Thread.currentThread())
            val value = outgoing.poll() ?: return 0
            if (value < 0) throw IOException("TUN read error")
            consumed.add(value)
            packet[0] = value.toByte()
            return 1
        }

        override fun write(packet: ByteArray, size: Int) = inbound.add(packet[0].toInt())

        override fun close() {
            closes++
            wake.release()
        }
    }

    private val faults = LinkedBlockingQueue<Fault>()
    private val sent = LinkedBlockingQueue<Int>()
    private val send: (ByteArray, Int) -> Unit = { packet, _ -> sent.add(packet[0].toInt()) }
    private val session = TunnelSession { fault, _ -> faults.add(fault) }
    private val device = Device()

    @Test fun drainsQueuedPacketsWithOnePollThenReturnsToPolling() {
        val polls = LinkedBlockingQueue<Int>()
        repeat(3) { device.enqueue(it) }
        session.use {
            it.attempt().attach({ device }) { _, _ -> polls.add(device.polls) }
            repeat(3) { assertEquals(1, polls.poll(3, TimeUnit.SECONDS)) }
            assertTrue(device.polledAgain.await(3, TimeUnit.SECONDS))
        }
        assertTrue(faults.isEmpty())
    }

    @Test fun emptyIdleTunReattachesWithoutWaitingForTheReaderPoll() {
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val idle = object : TunDevice by device {
            override fun poll(): Boolean {
                waiting.countDown()
                release.await()
                return device.poll()
            }
            override fun emptyForAttach() = true
        }
        session.use {
            it.attempt().use { first -> first.attach({ idle }, send) }
            assertTrue(waiting.await(3, TimeUnit.SECONDS))
            val next = it.attempt()
            val attaching = FutureTask { next.attach({ error("duplicate VPN") }, send) }
            thread { attaching.run() }
            try {
                attaching.get(3, TimeUnit.SECONDS)
                next.write(byteArrayOf(5), 1)
                device.enqueue(6)
            } finally {
                release.countDown()
            }
            assertEquals(6, sent.poll(3, TimeUnit.SECONDS))
            assertEquals(listOf(5), device.inbound)
            assertTrue(faults.isEmpty())
        }
    }

    @Test fun readableTunRetainsTheDrainBarrierEvenWithAnIdleReader() {
        val waiting = CountDownLatch(1)
        val checked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val busy = object : TunDevice by device {
            override fun poll(): Boolean {
                waiting.countDown()
                release.await()
                return device.poll()
            }
            override fun emptyForAttach(): Boolean {
                checked.countDown()
                return false
            }
        }
        session.use {
            it.attempt().use { first -> first.attach({ busy }, send) }
            assertTrue(waiting.await(3, TimeUnit.SECONDS))
            device.enqueue(1)
            val next = it.attempt()
            val attaching = FutureTask { next.attach({ error("duplicate VPN") }, send) }
            thread { attaching.run() }
            try {
                assertTrue(checked.await(3, TimeUnit.SECONDS))
                assertFalse(attaching.isDone)
            } finally {
                release.countDown()
            }
            attaching.get(3, TimeUnit.SECONDS)
            device.enqueue(2)
            assertEquals(2, sent.poll(3, TimeUnit.SECONDS))
            assertTrue(faults.isEmpty())
        }
    }

    @Test fun reusesOneVpnAndReaderWhileDroppingOfflineTraffic() {
        session.use {
            val first = it.attempt()
            first.attach({ device }, send)
            device.enqueue(1)
            assertEquals(1, sent.poll(3, TimeUnit.SECONDS))
            assertEquals(1, device.consumed.poll(3, TimeUnit.SECONDS))
            first.write(byteArrayOf(2), 1)
            it.disconnect()
            device.enqueue(3)
            assertEquals(3, device.consumed.poll(3, TimeUnit.SECONDS))
            assertEquals(0, device.closes)

            val next = it.attempt()
            next.attach({ error("VPN opened twice") }, send)
            first.close()
            assertThrows(IOException::class.java) { first.write(byteArrayOf(4), 1) }
            next.write(byteArrayOf(5), 1)
            device.enqueue(6)
            assertEquals(6, sent.poll(3, TimeUnit.SECONDS))
            assertEquals(listOf(2, 5), device.inbound)
            assertEquals(1, device.readers.size)
        }
        session.close()
        assertEquals(1, device.closes)
        assertTrue(faults.isEmpty())
    }

    @Test fun slowOldSocketCannotBlockDisconnectOrReplayQueuedTrafficToNewPeer() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        session.use {
            it.attempt().attach({ device }) { _, _ ->
                writing.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
            device.enqueue(1)
            assertTrue(writing.await(3, TimeUnit.SECONDS))
            it.disconnect()
            val next = it.attempt()
            device.enqueue(2)
            val attaching = FutureTask { next.attach({ error("duplicate VPN") }, send) }
            thread { attaching.run() }
            release.countDown()
            attaching.get(3, TimeUnit.SECONDS)
            device.enqueue(3)
            assertEquals(3, sent.poll(3, TimeUnit.SECONDS))
            assertEquals(1, device.readers.size)
            assertTrue(faults.isEmpty())
        }
    }

    @Test fun userStopDuringEstablishClosesLateDescriptorWithoutActivation() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempt = session.attempt()
        val task = FutureTask {
            assertThrows(IOException::class.java) {
                attempt.attach({
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    device
                }, send)
            }
        }
        thread { task.run() }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        session.close()
        release.countDown()
        task.get(3, TimeUnit.SECONDS)
        assertEquals(1, device.closes)
        assertTrue(device.readers.isEmpty())
        assertThrows(IOException::class.java) { attempt.attach({ error("late open") }, send) }
    }

    @Test fun vpnReadFailureIsFatalEvenBetweenPeers() {
        session.use {
            it.attempt().use { attempt -> attempt.attach({ device }, send) }
            device.enqueue(-1)
            assertEquals(Fault.VPN_READ, faults.poll(3, TimeUnit.SECONDS))
        }
        assertEquals(1, device.closes)
        assertTrue(faults.isEmpty())
    }
}
