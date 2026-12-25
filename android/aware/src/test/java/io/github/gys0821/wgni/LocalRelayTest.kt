package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.BindException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LocalRelayTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private fun listener() = ServerSocket(0, 2, local).apply { soTimeout = 3000 }

    @Test fun failedSourceBindOrConnectUsesOneFreshOrdinarySocket() {
        for (step in listOf("bind", "permission", "connect")) {
            val first = object : Socket() {
                override fun bind(bindpoint: SocketAddress) {
                    assertEquals(InetSocketAddress("127.0.0.2", 0), bindpoint)
                    when (step) {
                        "bind" -> throw BindException()
                        "permission" -> throw SecurityException()
                    }
                }
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    assertEquals("connect", step)
                    throw ConnectException()
                }
            }
            listener().use { relay ->
                var attempts = 0
                LocalRelay.connect(relay.localPort, true) {
                    if (++attempts == 1) first else Socket()
                }.use { socket ->
                    assertEquals(2, attempts)
                    assertTrue(first.isClosed)
                    assertTrue(socket.isConnected)
                    relay.accept().use { assertEquals(local, it.inetAddress) }
                }
            }
        }
    }

    @Test fun cancellationDuringOptionalBindCannotReconnect() {
        var attempts = 0
        val first = object : Socket() {
            override fun bind(bindpoint: SocketAddress) { throw BindException() }
        }
        val cancelled = IOException("Closed")
        assertSame(cancelled, assertThrows(IOException::class.java) {
            LocalRelay.connect(31416, true) {
                if (++attempts == 1) first else throw cancelled
            }
        })
        assertTrue(first.isClosed)
        assertEquals(2, attempts)
    }

    @Test fun fixedAwareUsesTheSameIdHandshakeAndDoesNotRetryAnIncompleteId() {
        for (complete in listOf(true, false)) {
            val events = LinkedBlockingQueue<String>()
            Transfer({ false }, { null }, { events.add("active") }, { f, _ -> events.add(f.name) },
                fixedAware = true, enhanced = true, window = 123L).use { host ->
                listener().use { server ->
                    Socket(local, server.localPort).use { peer ->
                        peer.soTimeout = 3000
                        host.bridge(server.accept(), server.localPort)
                        val input = DataInputStream(peer.getInputStream())
                        assertEquals(0x57473031, input.readInt())
                        assertEquals(123L, input.readLong())
                        assertFalse(host.awareHintSent)
                        peer.getOutputStream().write(1)
                        server.accept().use { relay ->
                            assertEquals("127.0.0.2", relay.inetAddress.hostAddress)
                            val out = DataOutputStream(relay.getOutputStream())
                            if (complete) {
                                out.writeInt(42)
                                assertEquals(42, input.readInt())
                                assertEquals("active", events.poll(3, TimeUnit.SECONDS))
                            } else {
                                out.writeShort(42)
                                relay.shutdownOutput()
                                assertEquals("RELAY_ID", events.poll(3, TimeUnit.SECONDS))
                                server.soTimeout = 100
                                assertThrows(SocketTimeoutException::class.java) { server.accept().close() }
                            }
                            assertTrue(host.awareHintSent)
                        }
                    }
                }
            }
        }
    }
}
