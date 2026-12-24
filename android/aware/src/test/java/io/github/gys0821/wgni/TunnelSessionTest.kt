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

    // Freeze the sole reader inside the old callback until the fresh attempt
    // is waiting for its drain. Disconnected reads must not hide any backlog.
    private fun withBacklog(count: Int, checkResult: (TunnelSession, FutureTask<Unit>) -> Unit) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        TunnelSession { fault, _ -> faults.add(fault) }.use { vpn ->
            val tun = Device()
            vpn.attempt().attach({ tun }) { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            tun.enqueue(1)
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                vpn.disconnect()
                repeat(count) { tun.enqueue(2) }
                val fresh = vpn.attempt()
                val attach = FutureTask { fresh.attach({ error("duplicate VPN") }, send) }
                val worker = thread { attach.run() }
                val timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (worker.state != Thread.State.WAITING && System.nanoTime() < timeout) Thread.sleep(1)
                assertEquals(Thread.State.WAITING, worker.state)
                release.countDown()
                checkResult(vpn, attach)
                // A real packet after the drain proves no stale tail crossed
                // into the active callback, including after an aborted attach.
                tun.enqueue(3)
                assertEquals(3, sent.poll(3, TimeUnit.SECONDS))
                assertEquals(1, tun.readers.size)
                assertEquals(0, tun.closes)
                assertTrue(faults.isEmpty())
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun freshRelayRequiresAnEmptyReadEvenAtEitherDrainLimit() {
        for (count in listOf(0, 1023, 1024, 1025, 1100, 2048)) withBacklog(count) { vpn, attach ->
            attach.get(3, TimeUnit.SECONDS)
            assertEquals(TunDrainStats(count.toLong(), if (count >= 1024) 1L else 0L, 1, 0), vpn.drainStats())
        }
    }

    @Test fun stillBusyAfterExtraDrainRejectsOnlyThatAttemptAndAllowsRecovery() {
        withBacklog(2049) { vpn, attach ->
            val error = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                attach.get(3, TimeUnit.SECONDS)
            }
            assertTrue(error.cause is IOException)
            assertEquals(TunDrainStats(2049, 1, 0, 1), vpn.drainStats())
            vpn.attempt().attach({ error("duplicate VPN") }, send)
            assertEquals(TunDrainStats(2049, 1, 1, 1), vpn.drainStats())
        }
    }

    @Test fun sameRelayContinuationPreservesAQueueLargerThanTheFreshDrainLimit() {
        session.use { vpn ->
            val old = vpn.attempt()
            old.attach({ device }, send)
            val token = Any()
            assertTrue(vpn.pause(old, token))
            assertTrue(vpn.paused(token))
            repeat(2050) { device.enqueue(it % 100) }
            old.close()
            vpn.attempt(token).attach({ error("duplicate VPN") }, send)
            repeat(2050) { assertEquals(it % 100, sent.poll(3, TimeUnit.SECONDS)) }
            assertEquals(TunDrainStats(), vpn.drainStats())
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
