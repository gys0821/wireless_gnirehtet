package io.github.gys0821.wgni

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.IOException

// Best effort status on the reliable descriptor's separate channel. No
// arbitrary remote text, addresses or platform exception messages enter logs.
internal enum class RelayFailure {
    DEFAULT_CHANGED, CAPABILITIES, ROUTES, BLOCKED, NETWORK_LOST, BIND_TCP, BIND_UDP,
    ENGINE, CHANNEL, SERVICE, CONTROL;

    val tag get() = "WGNI/$name"

    companion object {
        fun decode(message: String?): RelayFailure? =
            entries.firstOrNull { message?.endsWith(it.tag) == true }

        fun read(fd: ParcelFileDescriptor): RelayFailure? {
            if (!fd.canDetectErrors()) return null
            try {
                fd.checkError()
            } catch (e: IOException) {
                return decode(e.message)
            }
            return null
        }
    }
}

// Deliver the status before waking the peer. Keep a duplicate just long
// enough to interrupt any reader or writer blocked on the data socket.
internal fun ParcelFileDescriptor.endRelay(reason: RelayFailure?) {
    if (reason != null && canDetectErrors()) {
        val wake = runCatching { Os.dup(fileDescriptor) }.getOrNull()
        if (wake != null) {
            try {
                closeWithError(reason.tag)
            } finally {
                runCatching { Os.shutdown(wake, OsConstants.SHUT_RDWR) }
                runCatching { Os.close(wake) }
            }
            return
        }
    }
    runCatching { Os.shutdown(fileDescriptor, OsConstants.SHUT_RDWR) }
    close()
}
