package io.github.gys0821.wgni

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import java.io.IOException

// One Binder transaction per VPN route generation. Each generation has its
// own private socket pair. No listening port, VPN credential or peer identity.
internal object RelayContract {
    // The service class and Binder descriptor stay fixed across preview IDs.
    const val SERVICE = "io.github.gys0821.wgni.helper.RelayService"
    const val STATUS_ACTIVITY = "io.github.gys0821.wgni.helper.StatusActivity"

    // Display recommendations only. A pair using the same wire version can still connect.
    const val RECOMMENDED_RELAY_BUILD = 8
    const val RECOMMENDED_CLIENT_BUILD = 41
    const val CLIENT_KEY = "io.github.gys0821.wgni.RELAY_CLIENT"
    const val VERSION_KEY = "io.github.gys0821.wgni.RELAY_PROTOCOL"
    const val VERSION = 1
    private const val OPEN = IBinder.FIRST_CALL_TRANSACTION

    abstract class Endpoint : Binder() {
        abstract fun open(handle: Long, coverage: ByteArray, classic: Boolean, pipe: ParcelFileDescriptor)

        final override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != OPEN) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(SERVICE)
            check(data.readInt() == VERSION)
            val handle = data.readLong()
            val coverage = ByteArray(32)
            data.readByteArray(coverage)
            val classic = data.readBoolean()
            val pipe = ParcelFileDescriptor.CREATOR.createFromParcel(data)
            try {
                check(handle != 0L && data.dataAvail() == 0)
                open(handle, coverage, classic, pipe)
            } catch (e: Exception) {
                pipe.close()
                throw e
            }
            return true
        }
    }

    fun connect(service: IBinder, handle: Long, coverage: ByteArray, classic: Boolean, pipe: ParcelFileDescriptor) {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE)
            data.writeInt(VERSION)
            data.writeLong(handle)
            data.writeByteArray(coverage)
            data.writeBoolean(classic)
            // Transfer the remote end silently. A regular close of this copy
            // would post an early OK and mask the helper's eventual status.
            val flags = if (pipe.canDetectErrors()) Parcelable.PARCELABLE_WRITE_RETURN_VALUE else 0
            pipe.writeToParcel(data, flags)
            // A positive response comes on the new channel only after both
            // real socket types have been checked in the other UID.
            if (!service.transact(OPEN, data, null, IBinder.FLAG_ONEWAY)) throw IOException("Unsupported relay")
        } finally {
            data.recycle()
        }
    }
}
