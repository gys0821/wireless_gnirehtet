package io.github.gys0821.wgni

import java.io.Closeable

// One provider session. A change of authenticated transport invalidates all
// previous inner flows, even if Android kept the same VPN network handle.
internal interface OuterTunnel : Closeable {
    fun observe(changed: (String?) -> Unit)
    fun matchesOwner(uid: Int): Boolean
    fun fresh(): Boolean
}
