package io.github.gys0821.wgni

import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.aware.WifiAwareManager
import android.os.Binder
import android.os.Looper
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ConnectException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowWifiAwareManager
import org.robolectric.util.ReflectionHelpers.getField
import org.robolectric.util.ReflectionHelpers.setField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = RoutingApplication::class)
class ReceiverRefreshProviderTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())
    private val local = InetAddress.getByName("::1") as Inet6Address

    private fun await(state: Int) {
        repeat(300) {
            main.idle()
            if (Link.message == state) return
            Thread.sleep(10)
        }
        fail("Expected ${app.getString(state)}, got ${app.getString(Link.message)} ${Link.diagnostic}")
    }

    private fun dial(): Socket {
        repeat(200) {
            try {
                return Socket(local, DATA_PORT).apply { soTimeout = 3000 }
            } catch (_: ConnectException) {
                Thread.sleep(10)
            }
        }
        error("No listener on the existing Aware path")
    }

    @Test fun sameProviderAndWindowNegotiateAgainWithoutActivatingAnUnapprovedVpn() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        val manager = checkNotNull(app.getSystemService(WifiAwareManager::class.java))
        val wifi = shadowOf(manager)
        wifi.setAvailable(true)
        wifi.setSessionDetached(true)
        val session = ShadowWifiAwareManager.newWifiAwareSession(manager, Binder(), 1)
        val publish = ShadowWifiAwareManager.newPublishDiscoverySession(manager, 1, 2)
        wifi.setWifiAwareSession(session)
        wifi.setDiscoverySessionToPublish(publish)
        val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        val network = checkNotNull(cm.activeNetwork)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        shadowOf(cm).setNetworkCapabilities(network, caps)
        val key = KeyGenerator.getInstance("AES").generateKey()
        val codes = FixedCodes(app) { key }
        codes.save(true, PairCode.generate())
        AppRouteStore(app).setProviderAllowed(true)
        // A authorizes requests for this session but has no external VPN.
        val start = Intent(app, LinkService::class.java).putExtra("host", true)
            .putExtra("appRouteVpnHandle", 0L)
        val controller = Robolectric.buildService(LinkService::class.java, start).create()
        val service = controller.get()
        setField(service, "codes", codes)
        try {
            ServerSocket().use { relay ->
                relay.reuseAddress = true
                relay.bind(InetSocketAddress("127.0.0.1", 31416))
                relay.soTimeout = 3000
                controller.startCommand(0, 1)
                await(R.string.fixed_waiting)
                val path = getField<AwareLink>(service, "link")
                val window = getField<Long>(service, "window")
                val consent = checkNotNull(Link.vpnReapproval)
                setField(path, "enhanced", true)
                getField<() -> Unit>(path, "progress")()
                getField<(Network, Inet6Address, Inet6Address) -> Unit>(path, "ready")(network, local, local)
                repeat(3) { step ->
                    dial().use { peer ->
                        val input = DataInputStream(peer.getInputStream())
                        val output = DataOutputStream(peer.getOutputStream())
                        assertEquals(0x57473031, input.readInt())
                        assertEquals(window, input.readLong())
                        val routed = step == 1
                        if (routed) RouteHandshake.request(input, output, setOf(APP_DIRECT_KEY, APP_VPN_KEY))
                        else output.writeByte(1)
                        relay.accept().use { client ->
                            DataOutputStream(client.getOutputStream()).writeInt(41 + step)
                            assertEquals(41 + step, input.readInt())
                            if (routed) {
                                repeat(2) { route ->
                                    assertEquals(RouteFrameCodec.STATE, input.readUnsignedByte())
                                    assertEquals(route, input.readUnsignedShort())
                                    assertEquals(1, input.readInt())
                                    assertEquals(route == 0, input.readBoolean())
                                }
                            }
                            await(R.string.active)
                            assertTrue(Link.provider == true)
                            assertFalse(Link.canEditReceiverRoutes)
                            assertSame(path, getField<AwareLink>(service, "link"))
                            assertSame(consent, Link.vpnReapproval)
                            if (step < 2) {
                                output.writeByte(0x0d)
                                await(R.string.receiver_route_changing)
                                assertEquals(-1, input.read())
                            }
                        }
                    }
                }
            }
        } finally {
            controller.destroy()
            publish.close()
            session.close()
            Link.show(R.string.idle)
        }
    }
}
