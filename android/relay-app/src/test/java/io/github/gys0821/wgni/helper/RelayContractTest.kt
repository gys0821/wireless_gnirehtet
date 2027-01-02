package io.github.gys0821.wgni.helper

import android.content.Intent
import android.os.Binder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.Process
import io.github.gys0821.wgni.RelayContract
import io.github.gys0821.wgni.RelayFailure
import java.io.IOException
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35])
class RelayContractTest {
    private val client = Process.myUid() + 9
    private val network = 0x101_0000_deadL
    private val fingerprint = ByteArray(32) { (it * 17).toByte() }

    @After fun resetCallingUid() = ShadowBinder.reset()

    @Test fun oneWayRequestDeliversTheHandleScopeModeAndAUsableDescriptor() {
        ShadowBinder.setCallingUid(client)
        for (bluetooth in listOf(false, true)) {
            var received: ParcelFileDescriptor? = null
            val endpoint = object : RelayContract.Endpoint() {
                override fun open(handle: Long, coverage: ByteArray, classic: Boolean, pipe: ParcelFileDescriptor) {
                    assertEquals(client, Binder.getCallingUid())
                    assertEquals(network, handle)
                    assertArrayEquals(fingerprint, coverage)
                    assertEquals(bluetooth, classic)
                    received = pipe
                }
            }
            // Robolectric emulates descriptor transfer by handing over a
            // pipe-backed file when the sender closes its own descriptor.
            val pair = ParcelFileDescriptor.createPipe()
            ParcelFileDescriptor.AutoCloseOutputStream(pair[1]).use { it.write(fingerprint) }
            pair[0].use { local ->
                RelayContract.connect(endpoint, network, fingerprint, bluetooth, local)
                assertNotSame(local, received)
                assertTrue(local.fileDescriptor.valid())
            }
            val copy = requireNotNull(received)
            val contents = ParcelFileDescriptor.AutoCloseInputStream(copy).use { it.readBytes() }
            assertArrayEquals(fingerprint, contents)
            assertThrows(IllegalStateException::class.java) { copy.fd }
        }
    }

    // Robolectric has ordinary pipes only. Model the two public reliable
    // descriptor hooks separately from the real Parcel transfer above.
    @Test fun reliableEndTransfersSilentlyAndOnlyNamedErrorsEnterDiagnostics() {
        val pair = ParcelFileDescriptor.createPipe()
        pair[1].close()
        pair[0].use { data ->
            var message = "Remote error: WGNI/BLOCKED"
            var flagsWritten: Int? = null
            val reliable = object : ParcelFileDescriptor(data) {
                override fun canDetectErrors() = true
                override fun checkError(): Unit = throw IOException(message)
                override fun writeToParcel(parcel: Parcel, flags: Int) {
                    flagsWritten = flags
                    data.writeToParcel(parcel, 0)
                }
            }
            assertEquals(RelayFailure.BLOCKED, RelayFailure.read(reliable))
            message = "Remote error: unknown connection"
            assertNull(RelayFailure.read(reliable))
            val endpoint = object : RelayContract.Endpoint() {
                override fun open(handle: Long, coverage: ByteArray, classic: Boolean, pipe: ParcelFileDescriptor) {
                    pipe.close()
                }
            }
            RelayContract.connect(endpoint, network, fingerprint, false, reliable)
            assertEquals(Parcelable.PARCELABLE_WRITE_RETURN_VALUE, flagsWritten)
            reliable.close()
        }
    }

    @Test fun aForwardedBinderDoesNotKeepTheDescriptorForAnUnknownCaller() {
        ShadowBinder.setCallingUid(client)
        val control = Robolectric.buildService(RelayService::class.java).create()
        try {
            val service = control.get().onBind(Intent()) as RelayContract.Endpoint
            var received: ParcelFileDescriptor? = null
            var denied = false
            val endpoint = object : RelayContract.Endpoint() {
                override fun open(handle: Long, coverage: ByteArray, classic: Boolean, pipe: ParcelFileDescriptor) {
                    received = pipe
                    try {
                        service.open(handle, coverage, classic, pipe)
                    } catch (error: SecurityException) {
                        denied = true
                        throw error
                    }
                }
            }
            val pair = ParcelFileDescriptor.createPipe()
            pair[1].close()
            pair[0].use { local ->
                // A one-way Binder call has no reply exception. Its receiver
                // closes the rejected copy, leaving sender ownership intact.
                RelayContract.connect(endpoint, network, fingerprint, false, local)
                assertTrue(denied)
                assertTrue(local.fileDescriptor.valid())
                val rejected = requireNotNull(received)
                assertThrows(IllegalStateException::class.java) { rejected.fd }
            }
        } finally {
            control.destroy()
        }
    }
}
