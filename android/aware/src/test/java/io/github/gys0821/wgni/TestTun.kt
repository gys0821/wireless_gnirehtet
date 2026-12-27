package io.github.gys0821.wgni

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

// The baseline transport fixtures supply a synthetic TUN without Android socket
// owners. Exercise the same ordinary application in all build configurations.
class TransportTestApplication : android.app.Application()

// Replace Android’s TUN descriptor without bypassing the real packet pump.
internal class TestTun : TunDevice {
    private val outgoing = LinkedBlockingQueue<ByteArray>()
    private val ready = Semaphore(0)
    val incoming = LinkedBlockingQueue<ByteArray>()
    @Volatile var closed = false
    @Volatile var dropNext = 0

    fun send(packet: ByteArray) {
        outgoing.add(packet)
        ready.release()
    }

    override fun poll() = ready.tryAcquire(20, TimeUnit.MILLISECONDS)
    override fun read(packet: ByteArray): Int {
        val next = outgoing.poll() ?: return 0
        next.copyInto(packet)
        return next.size
    }
    override fun write(packet: ByteArray, size: Int): Boolean {
        if (dropNext == 0) return incoming.add(packet.copyOf(size))
        dropNext--
        return false
    }
    override fun close() { closed = true }
}
