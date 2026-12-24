package io.github.gys0821.wgni

import android.bluetooth.BluetoothDevice.PHY_LE_CODED
import android.bluetooth.le.*
import android.bluetooth.le.AdvertisingSetParameters.*
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.time.Duration
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [CodedStandbyTest.Radio::class, CodedStandbyTest.Commands::class])
class CodedStandbyTest {
    @Implements(BluetoothLeAdvertiser::class)
    class Radio {
        val starts = mutableListOf<AdvertisingSetParameters>()
        var stops = 0
        lateinit var advertised: AdvertiseData
        lateinit var events: AdvertisingSetCallback

        @Implementation fun startAdvertisingSet(parameters: AdvertisingSetParameters, data: AdvertiseData,
            response: AdvertiseData?, periodic: PeriodicAdvertisingParameters?, payload: AdvertiseData?,
            callback: AdvertisingSetCallback, handler: Handler) {
            starts.add(parameters)
            advertised = data
            events = callback
        }

        @Implementation fun stopAdvertisingSet(callback: AdvertisingSetCallback) {
            assertSame(events, callback)
            stops++
        }
    }

    @Implements(AdvertisingSet::class)
    class Commands {
        val enables = mutableListOf<Boolean>()
        val changes = mutableListOf<AdvertisingSetParameters>()

        @Implementation fun enableAdvertising(enable: Boolean, duration: Int, maxEvents: Int) {
            assertEquals(0, duration)
            assertEquals(0, maxEvents)
            enables.add(enable)
        }

        @Implementation fun setAdvertisingParameters(parameters: AdvertisingSetParameters) {
            changes.add(parameters)
        }
    }

    private val radio = Shadow.newInstanceOf(BluetoothLeAdvertiser::class.java)
    private val requests = Shadow.extract<Radio>(radio)
    private val set = Shadow.newInstanceOf(AdvertisingSet::class.java)
    private val commands = Shadow.extract<Commands>(set)
    private val id = UUID.randomUUID()
    private val main = Handler(Looper.getMainLooper())
    private val failures = mutableListOf<Fault>()
    private val errors = mutableListOf<Exception?>()
    private val link = CodedLink(RuntimeEnvironment.getApplication(), main, true, id,
        {}, {}, { fault, error -> failures.add(fault); errors.add(error) })

    // Substitute the controller's listener with a known dynamic PSM.
    private fun start(): AdvertisingSetCallback {
        val publisher = getField<CodedAdvertiser>(link, "advertising")
        publisher.start(radio, CodedDiscovery.data(ParcelUuid(id), 0x81))
        return requests.events
    }

    @After fun close() = link.close()

    @Test fun explicitAdvertisingErrorsPreserveControllerStatusAndClassifyOnlyTransientCodes() {
        val events = start()
        val status = AdvertisingSetCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS
        events.onAdvertisingSetStarted(null, 0, status)
        events.onAdvertisingSetStarted(set, 0, 0)
        assertEquals(listOf(Fault.BT_ADVERTISE), failures)
        val failure = errors.single() as CodedAdvertisingFailure
        assertEquals(status, failure.status)
        assertTrue(failure.transient)
        assertTrue(CodedAdvertisingFailure(AdvertisingSetCallback.ADVERTISE_FAILED_INTERNAL_ERROR).transient)
        assertFalse(CodedAdvertisingFailure(AdvertisingSetCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED).transient)
        assertFalse(CodedAdvertisingFailure(AdvertisingSetCallback.ADVERTISE_FAILED_DATA_TOO_LARGE).transient)
        assertFalse(CodedAdvertisingFailure(AdvertisingSetCallback.ADVERTISE_FAILED_ALREADY_STARTED).transient)
        assertFalse(CodedAdvertisingFailure(99).transient)
        assertEquals(1, requests.stops)
    }

    @Test fun advertisingPowerTracksOnlyValidCallbacksForTheCurrentSet() {
        val events = start()
        assertNull(link.stats.advertisingDbm)
        events.onAdvertisingSetStarted(set, -4, 0)
        assertEquals(-4, link.stats.advertisingDbm)
        link.setStandby(false)
        events.onAdvertisingEnabled(set, false, 0)
        events.onAdvertisingParametersUpdated(Shadow.newInstanceOf(AdvertisingSet::class.java), 12, 0)
        assertEquals(-4, link.stats.advertisingDbm)
        events.onAdvertisingParametersUpdated(set, 0, 0)
        assertEquals(0, link.stats.advertisingDbm)
        events.onAdvertisingEnabled(set, true, 0)
        link.setStandby(true)
        events.onAdvertisingEnabled(set, false, 0)
        events.onAdvertisingParametersUpdated(set, 127, 0)
        link.close()
        events.onAdvertisingParametersUpdated(set, -15, 0)
        assertEquals(0, link.stats.advertisingDbm)
    }

    @Test fun intervalChangesWaitForDisableAndReuseTheCodedSet() {
        link.setStandby(false)
        val events = start()
        assertEquals(INTERVAL_HIGH, requests.starts.single().interval)
        assertEquals(listOf(ParcelUuid(id)), requests.advertised.serviceUuids)
        assertArrayEquals(byteArrayOf(0x81.toByte()), requests.advertised.serviceData[ParcelUuid(id)])
        link.setStandby(true)
        assertTrue(commands.enables.isEmpty())
        events.onAdvertisingSetStarted(set, 0, 0)
        assertEquals(listOf(false), commands.enables)
        events.onAdvertisingEnabled(Shadow.newInstanceOf(AdvertisingSet::class.java), false, 0)
        assertTrue(commands.changes.isEmpty())
        events.onAdvertisingEnabled(set, false, 0)
        assertEquals(INTERVAL_LOW, commands.changes.single().interval)
        // A stale disable callback must not interrupt the parameter update.
        events.onAdvertisingEnabled(set, false, 1)
        // The latest request can arrive while the controller is still disabled.
        link.setStandby(false)
        link.setStandby(false)
        events.onAdvertisingParametersUpdated(set, 0, 0)
        assertEquals(listOf(INTERVAL_LOW, INTERVAL_HIGH), commands.changes.map { it.interval })
        assertEquals(listOf(false), commands.enables)
        events.onAdvertisingParametersUpdated(set, 0, 0)
        events.onAdvertisingEnabled(set, true, 0)
        link.setStandby(false)
        assertEquals(listOf(false, true), commands.enables)
        for (params in requests.starts + commands.changes) {
            assertEquals(PHY_LE_CODED, params.primaryPhy)
            assertEquals(PHY_LE_CODED, params.secondaryPhy)
            assertEquals(TX_POWER_HIGH, params.txPowerLevel)
            assertTrue(params.isConnectable && !params.isLegacy && !params.isScannable)
        }
        shadowOf(main.looper).idleFor(Duration.ofSeconds(11))
        assertTrue(failures.isEmpty())
        assertEquals(1, requests.starts.size)
        assertEquals(0, requests.stops)
    }

    @Test fun initialSearchAdvertisesFrequentlyAndCloseIgnoresLateControllerEvents() {
        val events = start()
        assertEquals(INTERVAL_LOW, requests.starts.single().interval)
        events.onAdvertisingSetStarted(set, 0, 0)
        events.onAdvertisingEnabled(set, false, 0)
        assertEquals(listOf(true), commands.enables)
        events.onAdvertisingEnabled(set, true, 0)
        link.setStandby(false)
        link.close()
        events.onAdvertisingEnabled(set, false, 0)
        events.onAdvertisingParametersUpdated(set, 0, 1)
        events.onAdvertisingSetStopped(set)
        shadowOf(main.looper).idleFor(Duration.ofSeconds(11))
        assertTrue(commands.changes.isEmpty())
        assertTrue(failures.isEmpty())
        assertEquals(1, requests.stops)
    }

    @Test fun missingParameterConfirmationFailsOnceWithoutRestarting() {
        val events = start()
        events.onAdvertisingSetStarted(set, 0, 0)
        link.setStandby(false)
        events.onAdvertisingEnabled(set, false, 0)
        shadowOf(main.looper).idleFor(Duration.ofSeconds(11))
        events.onAdvertisingParametersUpdated(set, 0, 0)
        assertEquals(listOf(Fault.BT_ADVERTISE), failures)
        assertEquals(listOf(false), commands.enables)
        assertEquals(1, requests.starts.size)
        assertEquals(1, requests.stops)
    }
}
