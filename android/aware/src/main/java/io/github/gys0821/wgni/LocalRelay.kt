package io.github.gys0821.wgni

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

// Only the source address changes. All relays still send their ID first.
// This optional hint carries no authentication or access privileges.
internal object LocalRelay {
    const val AWARE_SOURCE = "127.0.0.2"

    fun connect(port: Int, fixedAware: Boolean, open: () -> Socket): Socket {
        val endpoint = InetSocketAddress("127.0.0.1", port)
        if (fixedAware) {
            val hinted = open()
            try {
                hinted.bind(InetSocketAddress(AWARE_SOURCE, 0))
                hinted.connect(endpoint, 3000)
                return hinted
            } catch (e: Exception) {
                // Some devices only support the default loopback address.
                // Never reconnect after the relay has accepted a connection.
                runCatching { hinted.close() }
                if (hinted.isConnected || (e !is IOException && e !is SecurityException)) throw e
            }
        }
        // A fresh tracked socket also rechecks cancellation before fallback.
        return open().apply { connect(endpoint, 3000) }
    }
}
