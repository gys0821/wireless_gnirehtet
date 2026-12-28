package io.github.gys0821.wgni

// One owned IPv4 packet, valid only for its original flow and grant. The
// single writer sets sent only after the authenticated stream accepts it.
internal class RoutedWrite(val bytes: ByteArray, val ref: RouteRef, val current: () -> Boolean) {
    companion object {
        const val MAX_BYTES = 4 * 990 - BluetoothProtocol.RECORD_OVERHEAD
    }

    var included = false
    var sent = false
}
