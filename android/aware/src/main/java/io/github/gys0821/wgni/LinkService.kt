package io.github.gys0821.wgni

import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.*
import android.net.wifi.aware.WifiAwareManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class LinkService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private val cm by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private lateinit var codes: FixedCodes
    private var host = false
    // A's allowance id lasts until "stop allowing". B pins it only after a
    // successful enhanced handshake AND VPN start. Never persist or advertise it.
    private var window: Long? = null
    private val resumable get() = !host && window != null
    private var secret: String? = null
    private var running = false
    private var stopping = false
    private var monitoring = false
    private var providerRoutes: RouteRegistry? = null
    private var receiverPolicy: RoutePolicy? = null
    private var watchingPackages = false
    private var changingRoutes = false
    private var awareStream: (() -> Unit)? = null
    private var initialSelection: AppRouteSelection? = null
    private var checks: ReceiverPolicyChecks? = null
    private var awaitingReplacement = false
    private var routeFailures = 0
    private var pausedMessage = R.string.receiver_route_denied

    private fun verify(selection: AppRouteSelection, done: (RoutePolicy?) -> Unit) {
        val context = applicationContext
        val verifier = checks ?: ReceiverPolicyChecks(main) {
            AppRouteResolver(context).resolve(it)
        }.also { checks = it }
        verifier.start(selection) { result ->
            if (running && !stopping) done(result)
        }
    }

    private val packagesChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running || stopping) return
            val name = intent.data?.schemeSpecificPart ?: return
            val policy = receiverPolicy
            if (policy == null || name !in policy.packages) {
                // A pending edit may include apps absent from the active list.
                if (checks?.concerns(name) == true) {
                    checks?.cancel()
                    if (initialSelection != null) finish(Fault.ROUTE_POLICY.message, Fault.ROUTE_POLICY)
                    else editFailed()
                }
                return
            }
            policy.invalidate()
            checks?.cancel()
            val parked = Link.retryReceiverRoutes != null
            val component = intent.action == Intent.ACTION_PACKAGE_CHANGED &&
                !intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            val removed = intent.action == Intent.ACTION_PACKAGE_REMOVED
            val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            // Never let a broadcast undo an unrelated denial or an actual uninstall.
            if (parked && !awaitingReplacement) {
                Link.listener?.invoke()
                return
            }
            if (!component || parked) {
                if (!resumable) return finish(Fault.ROUTE_POLICY.message, Fault.ROUTE_POLICY)
                awaitReceiverDecision(Fault.ROUTE_POLICY, null, R.string.receiver_route_policy)
                awaitingReplacement = replacing || intent.action == Intent.ACTION_PACKAGE_REPLACED
                if (removed || !awaitingReplacement) return
            }
            val selection = AppRouteStore(context).readForDisplay()
            if (selection?.enabled != true) return policyFailed()
            verify(selection) { fresh ->
                if (receiverPolicy !== policy) return@verify
                if (selection != AppRouteStore(context).readForDisplay() || !policy.sameIdentity(fresh)) {
                    policyFailed()
                } else if (awaitingReplacement) {
                    // The old sender, grants, bindings and queues were retired.
                    // Even a matching reinstall must negotiate a fresh stream.
                    resumeReceiver(checkNotNull(fresh))
                } else if (Link.retryReceiverRoutes == null) {
                    policy.resumeVerified(fresh)
                }
            }
        }
    }

    private fun policyFailed() {
        if (resumable) awaitReceiverDecision(Fault.ROUTE_POLICY, null, R.string.receiver_route_policy)
        else finish(Fault.ROUTE_POLICY.message, Fault.ROUTE_POLICY)
    }

    private fun editFailed() {
        android.widget.Toast.makeText(labels, R.string.app_routes_apply_failed,
            android.widget.Toast.LENGTH_LONG).show()
        Link.listener?.invoke()
    }

    private var watchingRadio = false
    // AUTO is a provider policy. The active transport always names one radio.
    private var auto = false
    private var autoEnhanced = false
    private var skipClassic = false
    private var visibility: ClassicVisibility? = null
    private var assistance: AssistSearch? = null
    private val assistedMethods = mutableSetOf<Transport>()
    private val leScans = ScanWindow()
    private var bluetoothAssistAt = 0L
    private val startBluetoothAssist = Runnable { startAssistance() }
    private var cancelledLegacy = false
    private var receivedOffers = emptySet<Transport>()
    private var pendingSwitch: Transport? = null
    private var switching: TransportSwitch? = null
    // The direct handover identity lives only for this authenticated receiver.
    private var direct: StandbySession? = null
    private var standbyProvider: AutoProvider? = null
    private var earlyCoded = false
    private var earlyCodedFailed = false
    private var standbyPolicy = StandbyPolicy()
    private var boostedUntil = 0L
    private var nextBoost = 0L
    private var receiverMove: ReceiverMove? = null
    private var lastMoveClassic: ClassicStats? = null
    private var requested: Transport? = null
    private var transport = Transport.AWARE
    // A saved address is a speculative hint with a separate, bounded fallback.
    private var rememberedClassic: BluetoothDevice? = null
    // Only an authenticated Classic link or probe can set the in-session peer.
    private var classicProvider: BluetoothDevice? = null
    private val bluetooth get() = transport.isBluetooth
    private val unavailable get() = when {
        transport == Transport.AUTO -> R.string.auto_unavailable
        bluetooth -> R.string.bt_disabled
        else -> R.string.unavailable
    }
    private var link: Closeable? = null
    private val enhanced get() = if (auto) autoEnhanced else direct != null || bluetooth || (link as? AwareLink)?.enhanced == true
    private var transfer: Transfer? = null
    private var controlLink: BluetoothCompanion? = null
    private var controlState = CompanionState.OFF
    private var retriedControl = false
    // Android applies setUnderlyingNetworks asynchronously. Sample the legacy
    // result after the update, provided this is still the same live transfer.
    private val reportControl = Runnable {
        if (!host && active && !stopping) record(LogEvent.APP_NETWORK, snapshot = snapshot())
    }
    @Volatile private var tunnel: TunnelSession? = null
    private var dnsServers: List<InetAddress> = emptyList()
    private var generation = 0L
    private var active = false
    private var retries = 0
    private var recoveries = 0
    private var waitingFor = 0
    private var lastIssue: String? = null
    private var recoveryReason: String? = null
    private val retry = Runnable { if (running && !stopping && link == null) startAttempt() }
    private var timer: ShareTimer? = null
    private val history by lazy { ConnectionLog(this) }
    private var logSession = 0L
    private var stage = Stage.PREPARE
    private var replyTimeouts = 0
    private var dnsMonitor: DnsMonitor? = null
    private var quality = QualityWatch()
    private val poll = object : Runnable {
        override fun run() {
            if (!active || stopping) return
            checkQuality()
            main.postDelayed(this, 5_000)
        }
    }

    private fun checkQuality() {
        val traffic = transfer?.sample() ?: return
        val dns = dnsMonitor?.sample()
        val now = SystemClock.elapsedRealtime()
        if (transport == Transport.CODED) transfer?.tuneCoded(now, traffic)
        val events = quality.update(now, !host, traffic, dns)
        for (event in events) record(event, snapshot = snapshot().copy(traffic = traffic, dns = dns))
        if (direct == null) return
        val wasFast = standbyPolicy.fast
        val fast = standbyPolicy.update(now, traffic, events, coded = transport == Transport.CODED)
        if (host) {
            // A Coded warning leaves the beacon mode unchanged. Still wake
            // a failed listener once instead of waiting out a slow retry.
            updateStandby(refresh = !wasFast && fast && main.hasCallbacks(standbyRetry))
        } else if (standbyPolicy.fastDiscovery(transport, requested != null) && now >= nextBoost) {
            // Advisory only. Discovery never waits for this byte or its acknowledgement.
            transfer?.boost()
            nextBoost = now + 15_000L
        }
    }

    private var stopMessage = R.string.idle
    private val stop = Runnable { finish(stopMessage) }
    private val timeout = Runnable { endAttempt(R.string.fixed_timeout) }
    private fun current(attempt: Long) = running && !stopping && generation == attempt

    private fun snapshot(error: Exception? = null): Snapshot {
        val power = getSystemService(PowerManager::class.java)!!
        return Snapshot(
            transport = transport, standbyFast = Link.standbyFast, stage = stage,
            perAppVpn = providerRoutes?.vpnReapproval != null,
            route = if (host) runCatching { providerRoute().route }.getOrNull() else null,
            interactive = power.isInteractive, saving = power.isPowerSaveMode, idle = power.isDeviceIdleMode,
            elapsedMs = Link.activeSince?.takeIf { active }?.let { SystemClock.elapsedRealtime() - it },
            channels = Link.frequencies, traffic = transfer?.sample(), dns = dnsMonitor?.sample(),
            replyTimeouts = replyTimeouts, error = ErrorInfo.from(error) ?: timer?.failureInfo,
            classic = classicStats(), classicVisible = if (host) Link.classicVisible else null,
            coded = transfer?.codedStats ?: (link as? CodedLink)?.stats ?: receiverMove?.codedStats,
            apps = if (!host && active) AppConnectivity.read(cm, controlState,
                if (bluetooth) appNetworkMode() else AppNetworkMode.OFF) else null,
            switchTarget = requested ?: pendingSwitch ?: switching?.to,
            assisting = assistance?.methods.orEmpty() +
                (if (active && requested != null) setOf(transport) else emptySet()),
            rate = if (active) quality.recentRate(SystemClock.elapsedRealtime()) else null
        )
    }

    private fun record(event: LogEvent, reason: Int? = null, fault: Fault? = null, value: Long = 0,
                       snapshot: Snapshot? = null, method: Transport = transport) {
        history.record(host, event, reason, fault, value, logSession, snapshot, transport = method)
    }

    private fun classicStats(): ClassicStats? {
        if (host) {
            val current = when (val radio = link) {
                is ClassicLink -> radio.stats
                is AutoProvider -> radio.classicStats
                else -> null
            }
            val evidence = standbyProvider?.classicStats ?: current
                ?: if (Link.classicVisible != null) ClassicStats(host = true) else return null
            return evidence.copy(estimated = Link.classicVisibilityEstimated)
        }
        receiverMove?.classicStats?.let { return it }
        if (requested == Transport.CLASSIC && lastMoveClassic != null) return lastMoveClassic
        assistance?.classicStats?.let { return it }
        return when (val radio = link) {
            is ClassicLink -> radio.stats
            is DirectReceiver -> radio.classicStats
            else -> null
        }
    }

    private val labels get() = AppLanguage.localized(this)
    private val languageChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppLanguage.KEY && running) updateNotification(resumable && !active)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (running) updateNotification(resumable && !active)
    }

    override fun onCreate() {
        super.onCreate()
        codes = FixedCodes(this)
        if (Build.VERSION.SDK_INT < 33) {
            getSharedPreferences("choices", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(languageChanged)
        }
    }

    private fun providerRoute() = ProviderRoute(cm.getNetworkCapabilities(cm.activeNetwork))

    private val monitor = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) = checkRoute(ProviderRoute(null))
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = checkRoute(ProviderRoute(caps))
        private fun checkRoute(reported: ProviderRoute) {
            main.post {
                if (!running || stopping || !monitoring) return@post
                val current = providerRoute()
                // Preserve brief changes even when the default route has already recovered.
                // Only the current route can interrupt the session.
                if (!reported.usable && (reported.route != current.route || current.usable)) {
                    record(LogEvent.ROUTE_CHANGED, snapshot = snapshot().copy(route = reported.route))
                }
                if (current.usable) {
                    if (waitingFor == R.string.mobile_wait) startAttempt()
                } else if ((active && transfer?.hasRoutes == true) ||
                    (auto && direct != null && providerRoutes != null && !active)) {
                    // The default callback describes WGNI's VPN. A transient
                    // loss says nothing about Termux's independent sockets.
                    if (lastRoute != current.route) record(LogEvent.ROUTE_CHANGED, snapshot = snapshot())
                } else {
                    if (waitingFor == R.string.mobile_wait && lastRoute != current.route) {
                        record(LogEvent.ROUTE_CHANGED, snapshot = snapshot())
                    }
                    pauseUntil(R.string.mobile_wait)
                }
                lastRoute = current.route
            }
        }
    }
    private var lastRoute: Route? = null

    private fun availableMethods(): Set<Transport> {
        val all = autoMethods()
        return if (skipClassic) all - Transport.CLASSIC else all
    }

    // Negotiate permitted hardware, including radios temporarily disabled
    // when the session starts. Only currently usable methods open listeners.
    private fun eligibleMethods() = Transport.entries.filterTo(linkedSetOf()) { method ->
        method != Transport.AUTO && !(skipClassic && method == Transport.CLASSIC) &&
            hasTransportPermissions(method, true) && transportError(method, true) !in
            setOf(R.string.unsupported, R.string.bt_unsupported, R.string.coded_unsupported)
    }

    private fun radioError(): Int? {
        if (transport == Transport.AUTO) return if (host && availableMethods().isNotEmpty()) null else R.string.auto_unavailable
        if (bluetooth && !hasTransportPermissions(transport, host)) return R.string.bt_permission
        return transportError(transport, host)
    }

    private val availability = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running || stopping || !watchingRadio) return
            // Radio recovery must not bypass a pending decision on B.
            if (!host && Link.retryReceiverRoutes != null) return
            if (intent.action == BluetoothAdapter.ACTION_SCAN_MODE_CHANGED) {
                // Never trust scan mode values from an exported receiver.
                visibility?.refresh()
                return
            }
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) visibility?.refresh()
            if (direct != null) {
                if (host) updateStandby(refresh = true)
                val error = radioError()
                if (active && error != null) {
                    directLoss(error, if (bluetooth) Fault.BT_LOST else Fault.AWARE_SESSION)
                } else if (!host && !active && receiverMove == null) {
                    scheduleDirectRetry(0)
                }
                if (!host) startAssistance()
                return
            }
            // Losing an unused radio must not end a different active link.
            val provider = link as? AutoProvider
            if (provider != null && provider.chosen == null) {
                refreshProvider()
                return
            }
            if (provider != null && active) {
                Link.offered = provider.offered.intersect(availableMethods())
                Link.listener?.invoke()
            }
            // Read the adapter state directly, ignoring the broadcast payload.
            val error = radioError()
            if (error != null) {
                if (switching != null && !host && !active) {
                    if (transport == switching?.to) rollback.run() else endAttempt(error)
                    return
                }
                when {
                    auto && host && active && error == unavailable ->
                        disconnected(if (bluetooth) Fault.BT_LOST else Fault.AWARE_SESSION)
                    error == unavailable && (host || resumable) -> pauseUntil(error)
                    else -> finish(error)
                }
            } else if (waitingFor == unavailable) startAttempt()
        }
    }

    private fun watchPackages() {
        if (watchingPackages) return
        // Subscribe before resolving the snapshot so no package change
        // between UID resolution and the first attempt is missed.
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(packagesChanged, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(packagesChanged, filter)
        watchingPackages = true
    }

    // A live editor is scoped to one authenticated stream. Retrying a denied
    // request requires the pinned TUN but has no active stream to refresh.
    private fun offerReceiverControl(parked: Boolean = false) {
        if (!BuildConfig.APP_ROUTES || !resumable || !transport.supportsFixedAppRoutes ||
            switching != null || requested != null || receiverMove != null || pendingSwitch != null ||
            (receivedOffers.isNotEmpty() && direct?.supportsRoutes != true)) return
        if (!parked && ((direct == null && transport == Transport.AWARE && awareStream == null) ||
                transfer?.canRefreshRoutes != true)) return
        val attempt = generation
        lateinit var change: (AppRouteSelection) -> Boolean
        change = { selection ->
            Looper.myLooper() == Looper.getMainLooper() && current(attempt) &&
                Link.receiverRoutes === change && Link.provider == false && !Link.receiverChecking &&
                requested == null && receiverMove == null &&
                (if (parked) !active && link == null else active && transfer?.canRefreshRoutes == true) &&
                changeReceiverRoutes(selection, parked)
        }
        Link.receiverRoutes = change
        Link.retryReceiverRoutes = if (parked) ({
            if (Link.receiverRoutes === change) {
                AppRouteStore(this).readForDisplay()?.takeIf { it.enabled }?.let(change)
            }
            Unit
        }) else null
    }

    private fun changeReceiverRoutes(request: AppRouteSelection, parked: Boolean): Boolean {
        val selection = request.copy(rules = request.rules.map { it.copy(signers = it.signers.toSet()) })
        val store = AppRouteStore(this)
        val previous = store.readForDisplay() ?: return false
        val commit = try { store.prepareUpdate(selection) } catch (_: IllegalStateException) { return false }
        // The store sorts by package name, while the picker sees launcher
        // order. Saving the same rules must not interrupt established flows.
        if (!parked && previous == selection.copy(rules = selection.rules.sortedBy { it.packageName })) return true
        // Editing a saved list while disabled has no effect on the data path.
        if (!parked && !previous.enabled && !selection.enabled) {
            commit()
            return true
        }
        if (!selection.enabled) return applyRoutes(null, parked, commit)
        watchPackages()
        val editor = Link.receiverRoutes
        val attempt = generation
        verify(selection) { next ->
            if (!current(attempt) || editor !== Link.receiverRoutes) return@verify
            if (next == null || store.readForDisplay() != previous ||
                !applyRoutes(next, parked, commit)) editFailed()
        }
        return true
    }

    private fun resumeReceiver(next: RoutePolicy?) {
        val explicitRetry = !awaitingReplacement
        Link.clearReceiverRoutes()
        awaitingReplacement = false
        receiverPolicy = next
        changingRoutes = true
        routeFailures = 0
        retries = 0
        lastIssue = null
        Link.updateAppVpn(null)
        updateNotification(recovering = true)
        // A stops listening with this token after its recovery window.
        // Only an explicit retry may rediscover A using the original code.
        // The existing TUN and window ID remain pinned through admission.
        if (explicitRetry && direct != null && recoveryEndsAt > 0L && SystemClock.uptimeMillis() >= recoveryEndsAt) {
            clearDirect()
            receivedOffers = emptySet()
        }
        if (direct == null) startAttempt() else {
            armRecoveryDeadline()
            scheduleAlternates()
            Link.show(R.string.receiver_route_changing, false)
            tryDirect()
        }
    }

    private fun applyRoutes(next: RoutePolicy?, parked: Boolean, commit: () -> Unit): Boolean {
        if (!parked && receiverPolicy != null && next != null) {
            // Same negotiated route set. The classifier fences changed UIDs
            // before publication and keeps unrelated established connections.
            if (transfer?.updateReceiverPolicy(next) != true) return false
            receiverPolicy = next
            commit()
            return true
        }
        if (!parked && (receiverMove != null || requested != null || transfer?.requestRouteRefresh() != true)) return false
        Link.switchTransport = null
        // The old sender is detached before any new choice is visible. No
        // transfer may reuse an owner, grant, delayed reply or queued packet.
        Link.clearReceiverRoutes()
        receiverPolicy?.invalidate()
        receiverPolicy = next
        changingRoutes = true
        routeFailures = 0
        commit()
        Link.updateAppVpn(null)
        if (parked) {
            resumeReceiver(next)
        } else {
            // Let the terminal control leave the old socket. Nothing on that
            // stream may change status or send more packets in the meantime.
            val fence = ++generation
            main.removeCallbacks(poll)
            Link.show(R.string.receiver_route_changing, false)
            main.postDelayed({ if (current(fence)) reopenRouteStream() }, 350L)
        }
        return true
    }

    // Preserve the sharing window, session approval, timer and B's TUN. On
    // Classic, a new RFCOMM socket must authenticate before the WG01 exchange.
    // Keep the same authenticated device hint even if discoverability expired.
    private fun reopenRouteStream() {
        if (direct != null) {
            // Reopen with the pinned session credential rather than the public
            // discovery code. The TUN drains until the replacement is committed.
            closeAttempt(keepDirect = true)
            armRecoveryDeadline()
            scheduleAlternates()
            Link.show(R.string.receiver_route_changing, false)
            tryDirect()
            return
        }
        if (bluetooth) {
            closeAttempt()
            startAttempt()
            return
        }
        val open = awareStream ?: return
        closeAttempt(keepRoute = true, keepAware = true)
        Link.show(R.string.receiver_route_changing, host)
        main.postDelayed(timeout, SETUP_TIMEOUT)
        try {
            open()
        } catch (e: RuntimeException) {
            endAttempt(R.string.failed, error = e)
        }
    }

    // Keep the VPN draining without a sender. Only an explicit B decision
    // can switch to ordinary traffic while approval or identity is uncertain.
    private fun awaitReceiverDecision(
        fault: Fault, error: Exception?, message: Int = R.string.receiver_route_denied
    ) {
        checks?.cancel()
        awaitingReplacement = false
        pausedMessage = message
        record(LogEvent.PAUSED, fault.message, fault, snapshot = snapshot(error))
        // A denied WG03 attempt must retain both the authenticated token
        // and B's TUN. Neither the retry timer nor an old candidate may send.
        if (direct != null) {
            stopAutoSwitch()
            stopAssistance()
            discardMove()
            requested = null
            Link.cancelSwitch = null
            main.removeCallbacks(directDeadline)
            main.removeCallbacks(directRollback)
        }
        closeAttempt(keepDirect = direct != null)
        runCatching { setUnderlyingNetworks(emptyArray()) }
        offerReceiverControl(parked = true)
        updateNotification(recovering = true)
        Link.updateAppVpn(false)
        Link.show(message, false, diagnostic = fault.diagnostic(false, error))
    }

    private fun prepareAppRoutes(intent: Intent?): Boolean {
        val store = AppRouteStore(this)
        try {
            if (host) {
                if ((auto || transport.supportsFixedAppRoutes) && store.providerAllowed() &&
                    intent?.hasExtra("appRouteVpnHandle") == true) {
                    val platform = checkNotNull(application as? AppRoutePlatform)
                    val session = logSession
                    val handle = intent.getLongExtra("appRouteVpnHandle", 0L)
                    val automatic = handle != 0L && intent.getBooleanExtra("appRouteAutoReapprove", false)
                    val registry = platform.registry(handle, automatic) { event ->
                        main.post {
                            if (running && host && logSession == session && providerRoutes != null) {
                                when (event) {
                                    is VpnRouteEvent.Blocked -> record(LogEvent.VPN_BLOCKED,
                                        snapshot = snapshot().copy(vpnBlock = event.reason, vpnBefore = event.before))
                                    VpnRouteEvent.Reapproved -> record(LogEvent.VPN_REAPPROVED, snapshot = snapshot())
                                    VpnRouteEvent.AutoReapproved ->
                                        record(LogEvent.VPN_AUTO_REAPPROVED, snapshot = snapshot())
                                }
                            }
                        }
                    }
                    providerRoutes = registry
                    Link.inspectRoutes = registry.diagnostics
                    Link.vpnReapproval = registry.vpnReapproval
                }
                return true
            }
            val selection = store.read()
            if (!selection.enabled) return true
            if (!transport.supportsFixedAppRoutes) {
                finish(Fault.ROUTE_TRANSPORT.message, Fault.ROUTE_TRANSPORT)
                return false
            }
            watchPackages()
            initialSelection = selection
            return true
        } catch (e: Exception) {
            finish(Fault.ROUTE_POLICY.message, Fault.ROUTE_POLICY, e)
            return false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP || intent?.action == ShareTimer.EXPIRE) {
            if (!running) stopSelf()
            else if (intent.action == STOP) requestStop(R.string.idle)
            else if (timer?.matches(intent) == true) requestStop(R.string.timer_expired)
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        host = intent?.getBooleanExtra("host", false) == true
        running = true
        try {
            transport = intent?.getStringExtra("transport")?.let(Transport::valueOf) ?: Transport.AWARE
            auto = host && transport == Transport.AUTO
            skipClassic = auto && intent?.getBooleanExtra("skipClassic", false) == true
            Link.transport = transport
            // On Android 11 Bluetooth scans count as location access, including
            // when reconnecting after the user has left the activity.
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            val hostScan = host && !skipClassic && (auto || transport == Transport.CLASSIC) &&
                checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (Build.VERSION.SDK_INT == 30 && ((bluetooth && !host) || hostScan)) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            startForeground(1, notification(), types)
            stage = Stage.PREPARE
            replyTimeouts = 0
            logSession = history.begin(host, transport)
            Link.inspect = { snapshot() }
            secret = try {
                codes.read(host)
            } catch (_: Exception) {
                finish(R.string.storage_error)
                return START_NOT_STICKY
            }
            radioError()?.let { finish(it); return START_NOT_STICKY }
            if (BuildConfig.APP_ROUTES && !prepareAppRoutes(intent)) return START_NOT_STICKY
            if (host) {
                if (!providerRoute().usable) {
                    finish(R.string.mobile)
                    return START_NOT_STICKY
                }
                if (!skipClassic && (auto || transport == Transport.CLASSIC) &&
                    hasTransportPermissions(Transport.CLASSIC, true) &&
                    packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)) {
                    val tracker = ClassicVisibility(this, main) { visible ->
                        val previous = Link.classicVisible
                        Link.classicVisibilityEstimated = visibility?.estimated == true
                        Link.classicVisible = visible
                        if (!Link.classicVisibilityEstimated && (visible || previous != null)) {
                            record(if (visible) LogEvent.CLASSIC_VISIBLE else LogEvent.CLASSIC_HIDDEN,
                                snapshot = snapshot(), method = Transport.CLASSIC)
                        }
                        Link.listener?.invoke()
                    }
                    visibility = tracker
                    Link.visibilityResult = tracker::approval
                    Link.refreshVisibility = tracker::refresh
                    tracker.approval(intent?.getIntExtra("visibleSeconds", 0) ?: 0)
                }
                val launchRelay = intent?.getBooleanExtra(TermuxRelay.AUTO, false) == true
                if (launchRelay != RelaySettings(this).autoStart ||
                    (launchRelay && intent?.hasExtra(ShareTimer.MINUTES) != true)) {
                    finish(R.string.timer_invalid)
                    return START_NOT_STICKY
                }
                if (intent?.hasExtra(ShareTimer.MINUTES) == true) {
                    startManagedRelay(intent)
                    return START_NOT_STICKY
                }
            } else {
                // Freeze the selection across discovery retries for this B session.
                val addresses = DnsSettings.load(getSharedPreferences("choices", MODE_PRIVATE)).servers()
                if (addresses == null) {
                    finish(Fault.DNS_CONFIG.message, Fault.DNS_CONFIG)
                    return START_NOT_STICKY
                }
                dnsServers = addresses.map { InetAddresses.parseNumericAddress(it) }
                lateinit var session: TunnelSession
                session = TunnelSession { fault, error ->
                    main.post {
                        if (running && !host && tunnel === session) finish(fault.message, fault, error)
                    }
                }
                // Publish the receiver identity before checking consent. A
                // concurrent onRevoke must see it even while prepare returns.
                // No TUN is opened until the authenticated connection attaches.
                tunnel = session
                if (prepare(this) != null) {
                    finish(R.string.vpn_permission)
                    return START_NOT_STICKY
                }
                // Forward only the choice, never an address. Re-read the encrypted
                // selection under this receiver's code before the first dial.
                if (transport != Transport.CLASSIC || intent?.getBooleanExtra("savedClassic", true) != false) {
                    rememberedClassic = ClassicMemory(this, codes).load(requireNotNull(secret))
                }
            }
            val initial = initialSelection
            if (initial == null) beginSession() else {
                Link.show(R.string.app_route_verifying, false)
                verify(initial) { result ->
                    initialSelection = null
                    if (result == null || AppRouteStore(this).readForDisplay() != initial) {
                        policyFailed()
                    } else {
                        receiverPolicy = result
                        beginSession()
                    }
                }
            }
        } catch (e: SecurityException) {
            finish(transport.permissionError, error = e)
        } catch (e: RuntimeException) {
            finish(R.string.failed, error = e)
        }
        return START_NOT_STICKY
    }

    private fun startManagedRelay(intent: Intent) {
        val minutes = intent.getIntExtra(ShareTimer.MINUTES, -1)
        if (minutes !in 0..ShareTimer.MAX_MINUTES || !codes.hasPin()) {
            finish(R.string.timer_invalid)
            return
        }
        val pin = try {
            codes.readPin()
        } catch (_: Exception) {
            finish(R.string.timer_pin_error)
            return
        }
        val session = ShareTimer(this, main, minutes, ::timerChanged, ::requestStop)
        timer = session
        if (!session.schedule()) {
            finish(R.string.timer_alarm_error)
            return
        }
        Link.deadlineMs = session.deadlineMs
        Link.show(R.string.timer_starting, true)
        updateNotification(recovering = false)
        // Advertise and enable changes only after the relay confirms ownership.
        session.connect(pin, intent.getBooleanExtra(TermuxRelay.AUTO, false),
            managedVpn = providerRoutes?.vpnReapproval != null) {
            Link.changeTimer = session::change
            recordTimer(session)
            beginSession()
        }
    }

    private fun recordTimer(session: ShareTimer) {
        RelaySettings(this).confirmed(session.durationMinutes)
        val deadline = session.deadlineMs
        if (deadline == null) record(LogEvent.TIMER_OFF)
        else record(LogEvent.TIMER_SET, value = System.currentTimeMillis() + deadline - SystemClock.elapsedRealtime())
    }

    private fun timerChanged() {
        val session = timer ?: return
        if (!running || stopping) return
        Link.timerPending = session.updating
        Link.deadlineMs = session.deadlineMs
        if (!session.updating) {
            recordTimer(session)
            updateNotification(recovering = false)
        }
        Link.listener?.invoke()
    }

    private fun beginSession() {
        try {
            if (host) {
                cm.registerDefaultNetworkCallback(monitor, main)
                monitoring = true
                window = SecureRandom().nextLong()
            }
            val filter = IntentFilter().apply {
                if (visibility != null) addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED)
                if (auto || !host || bluetooth) addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                if (auto || !host || !bluetooth) addAction(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                // The Bluetooth state broadcast comes from a separate privileged UID.
                registerReceiver(availability, filter, if (bluetooth || auto || !host) RECEIVER_EXPORTED else RECEIVER_NOT_EXPORTED)
            } else registerReceiver(availability, filter)
            watchingRadio = true
            if (!host) main.postDelayed(timeout, SETUP_TIMEOUT)
            startAttempt()
        } catch (e: SecurityException) {
            finish(transport.permissionError, error = e)
        } catch (e: RuntimeException) {
            finish(R.string.failed, error = e)
        }
    }

    private fun requestStop(message: Int) {
        if (!running || stopping) return
        if ((host || direct != null) && active && enhanced) {
            // Allow the peer to receive STOP before closing the relay and the link.
            stopping = true
            providerRoutes?.vpnReapproval?.stopAutomatic()
            Link.vpnReapproval = null
            Link.changeTimer = null
            clearDirect()
            Link.listener?.invoke()
            stopMessage = message
            transfer?.requestStop()
            main.postDelayed(stop, 300)
        } else finish(message)
    }

    internal fun vpnBuilder(network: Network?, servers: List<InetAddress>): Builder {
        require(servers.isNotEmpty())
        val builder = Builder().setSession(labels.getString(R.string.app_name))
            .addAddress(InetAddresses.parseNumericAddress("10.0.0.2"), 32)
            .addRoute(InetAddresses.parseNumericAddress("0.0.0.0"), 0)
            .setMtu(1500).setBlocking(false)
        // Only Aware has an IP socket and a corresponding Android Network.
        if (network != null) builder.setUnderlyingNetworks(arrayOf(network))
        servers.forEach { builder.addDnsServer(it) }
        return builder
    }

    private fun startAttempt(rediscovery: Boolean = false) {
        if (timer?.expired == true) {
            requestStop(R.string.timer_expired)
            return
        }
        val move = switching
        val code = move?.secret ?: secret ?: return
        if (auto) {
            transport = Transport.AUTO
            Link.transport = transport
            updateNotification(recovering = false)
        }
        main.removeCallbacks(retry)
        val previousWait = waitingFor
        if (host && previousWait != 0) lastIssue = null
        waitingFor = 0
        val attempt = generation
        try {
            if (!host && move != null && Build.VERSION.SDK_INT == 30) {
                val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    (if (bluetooth) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
                startForeground(1, notification(), types)
            }
            radioError()?.let {
                if (move != null && !host) {
                    if (transport == move.to) rollback.run() else endAttempt(it)
                    return
                }
                if (it == unavailable && (host || resumable)) pauseUntil(it, previousWait) else finish(it)
                return
            }
            if (host && !providerRoute().usable) {
                pauseUntil(R.string.mobile_wait, previousWait)
                return
            }
            // A deferred registration still consumes this retry's setup budget.
            if (move == null && resumable && !main.hasCallbacks(timeout)) main.postDelayed(timeout, SETUP_TIMEOUT)
            if (!host && transport == Transport.CODED) {
                val wait = leScans.delay(SystemClock.elapsedRealtime(), helper = false)
                if (wait > 0) {
                    if (!resumable) Link.show(R.string.waiting, false)
                    main.postDelayed(retry, wait)
                    return
                }
            }
            stage = Stage.DISCOVERY
            if (!rediscovery) replyTimeouts = 0
            if (move != null) {
                if (!host && transport == move.to && !cancelledLegacy) allowCancel { cancelLegacy(move.to) }
                Link.show(R.string.switching, host)
            } else if (resumable) {
                record(LogEvent.RECONNECTING, value = retries.coerceAtLeast(1).toLong())
                Link.show(R.string.recovering, false, diagnostic = labels.getString(
                    R.string.recovery_attempt, retries.coerceAtLeast(1), lastIssue.orEmpty()))
            } else {
                if (host) record(LogEvent.STANDBY)
                else if (!rediscovery) record(LogEvent.SEARCH)
                Link.show(if (host) R.string.fixed_waiting else R.string.waiting, host,
                    diagnostic = lastIssue)
            }
            if (auto) {
                startProvider(attempt, code)
                return
            }
            val progress = {
                if (current(attempt)) {
                    // The peer setup timeout is independent of A’s sharing timer.
                    if (host) main.postDelayed(timeout, SETUP_TIMEOUT)
                    stage = Stage.PATH
                    record(LogEvent.CONNECTING)
                    if (!resumable) Link.show(R.string.connecting, host)
                }
            }
            if (bluetooth) {
                startBluetooth(attempt, code, progress)
                return
            }
            // Transport callbacks outlive an individual TCP stream when B
            // edits its routes. They must still belong to this exact link.
            lateinit var next: AwareLink
            fun ownsLink() = running && !stopping && link === next
            next = AwareLink(this, main, host, code,
                frequencies = { if (ownsLink()) Link.updateFrequencies(it) },
                waitingReply = { if (current(attempt)) stage = Stage.REPLY },
                progress = progress,
                rediscover = { fault ->
                    if (current(attempt) && !host) {
                        stage = Stage.REPLY
                        replyTimeouts++
                        if (resumable) disconnected(fault)
                        else {
                            // Keep the first timeout and a count without filling the log on every scan.
                            if (replyTimeouts == 1) record(LogEvent.REPLY_DELAY, fault = fault, snapshot = snapshot())
                            // Before first connection, keep the original deadline.
                            generation++
                            link?.close()
                            link = null
                            startAttempt(rediscovery = true)
                        }
                    }
                },
                ready = { network, local, peer ->
                    if (current(attempt)) {
                        if (resumable && !enhanced) {
                            // Never silently drop the pinned allowance on a retry.
                            disconnected(Fault.WINDOW_CHANGED)
                        } else {
                            val open = {
                                stage = Stage.TRANSFER
                                val task = newTransfer(generation, network, enhanced)
                                transfer = task
                                task.start(host, network, local, peer)
                            }
                            if (BuildConfig.APP_ROUTES && enhanced) awareStream = open
                            open()
                        }
                    }
                },
                fail = { if (ownsLink()) endAttempt(it) },
                disconnected = { if (ownsLink()) disconnected(it) }
            )
            link = next
            next.start()
        } catch (e: SecurityException) {
            finish(transport.permissionError, error = e)
        } catch (e: RuntimeException) {
            endAttempt(R.string.failed, error = e)
        }
    }

    // One failed listener must not tear down another radio's discovery or
    // authenticated session. Retry missing listeners without resetting B's
    // setup deadline, the code, the sharing window or the timer.
    private val reopenMethods = Runnable { refreshProvider() }

    private fun refreshProvider() {
        val provider = link as? AutoProvider ?: return
        if (!running || stopping || provider.chosen != null) return
        val methods = availableMethods()
        provider.refresh(methods)
        if (methods.isEmpty() && currentProvider(provider) && !main.hasCallbacks(reopenMethods)) {
            main.postDelayed(reopenMethods, 15_000)
        }
    }

    private fun currentProvider(provider: AutoProvider) =
        running && !stopping && link === provider && provider.chosen == null

    private fun startProvider(attempt: Long, code: String) {
        val all = availableMethods()
        lateinit var provider: AutoProvider
        provider = AutoProvider(this, main, code, requireNotNull(window), eligibleMethods(),
            providerRoutes = providerRoutes,
            routeRefresh = { if (current(attempt) && active) directLoss(R.string.receiver_route_changing, null) },
            issueSession = true, boost = { if (current(attempt) && active) boostStandby() },
            companionRequested = { if (current(attempt)) startControlLink() },
            listening = { methods ->
                if (currentProvider(provider)) {
                    Link.offered = methods
                    when {
                        methods.isEmpty() -> Link.show(R.string.auto_unavailable, true)
                        Link.message == R.string.auto_unavailable -> Link.show(R.string.fixed_waiting, true)
                        else -> Link.listener?.invoke()
                    }
                }
            },
            progress = { method ->
                if (currentProvider(provider)) record(LogEvent.CONNECTING, method = method)
            },
            selected = { method, task, upgraded ->
                if (current(attempt)) {
                    main.removeCallbacks(reopenMethods)
                    transport = method
                    Link.transport = method
                    Link.offered = provider.offered.intersect(availableMethods())
                    autoEnhanced = upgraded
                    transfer = task
                    stage = Stage.TRANSFER
                    Link.show(R.string.connecting, true)
                }
            },
            frequencies = { if (current(attempt)) Link.updateFrequencies(it) },
            connected = {
                if (current(attempt)) {
                    if (autoEnhanced) direct = provider.acceptedSession
                    connected(null, autoEnhanced, null)
                }
            },
            checkQuality = { if (current(attempt) && active) checkQuality() },
            requestSwitch = { if (current(attempt) && active) transfer?.rejectSwitch(it) },
            failed = { method, reason, fault, error ->
                if (current(attempt)) {
                    if (provider.chosen != null) {
                        when {
                            fault != null -> disconnected(fault, error)
                            active && direct != null -> directLoss(reason, null, error)
                            else -> endAttempt(reason, error = error)
                        }
                    } else {
                        record(LogEvent.METHOD_FAILED, reason, fault, snapshot = snapshot(error).copy(transport = method),
                            method = method)
                        if (!main.hasCallbacks(reopenMethods)) main.postDelayed(reopenMethods, 5_000)
                    }
                }
            })
        link = provider
        provider.start(all)
    }

    // WG03. A keeps one independent admission gate for standby paths. It is
    // promoted only after READY, never on discovery, a hint or a window ACK.
    private val standbyRetry = Runnable { updateStandby(refresh = true) }

    private fun boostStandby() {
        if (!host || !active || direct == null || stopping) return
        boostedUntil = SystemClock.elapsedRealtime() + 30_000L
        updateStandby(refresh = true)
    }

    private fun updateStandby(refresh: Boolean = false) {
        val session = direct ?: return
        if (!host || !running || stopping) return
        val fast = standbyPolicy.fastDiscovery(transport, !active || SystemClock.elapsedRealtime() < boostedUntil)
        // Only a WG03 host has this listener and its session-specific secret.
        // Start at the normal standby interval without boosting Classic.
        val silent = active && transport == Transport.CODED && transfer?.needsCodedStandby() == true
        if (!silent) earlyCodedFailed = false
        val listenEarly = silent && !earlyCodedFailed
        val changed = Link.standbyFast != fast
        if (!changed && !refresh && earlyCoded == listenEarly) return
        earlyCoded = listenEarly
        if (changed) {
            val first = Link.standbyFast == null
            Link.standbyFast = fast
            if (!first || fast) record(if (fast) LogEvent.STANDBY_FAST else LogEvent.STANDBY_LOW)
        }
        main.removeCallbacks(standbyRetry)
        val all = availableMethods()
        val methods = if (active && !earlyCoded) all - transport else all
        if (methods.isEmpty() && !active) main.postDelayed(standbyRetry, 5_000)
        val provider = standbyProvider ?: standbyListeners(session, eligibleMethods()).also { standbyProvider = it }
        provider.setStandby(fast)
        provider.refresh(methods)
        if (standbyProvider === provider && provider.chosen == null) {
            Link.offered = if (active) provider.listeningMethods + transport else provider.listeningMethods
        }
        Link.listener?.invoke()
    }

    private fun standbyListeners(session: StandbySession, all: Set<Transport>): AutoProvider {
        lateinit var provider: AutoProvider
        var task: Transfer? = null
        var channels = emptyList<Int>()
        fun live() = running && !stopping && link === provider
        fun pending() = running && !stopping && standbyProvider === provider
        provider = AutoProvider(this, main, requireNotNull(secret), requireNotNull(window), all,
            standby = session, direct = true, providerRoutes = providerRoutes,
            routeRefresh = { if (live() && active) directLoss(R.string.receiver_route_changing, null) },
            retireActive = {
                // A candidate may reach this point only after B has parked its
                // TUN on that candidate. Serialize retirement with stop, radio
                // loss and selection. The candidate cannot write data yet.
                val retire = FutureTask<Boolean> {
                    if (!pending() || direct !== session || provider.chosen == null || task == null)
                        return@FutureTask false
                    if (active) {
                        closeAttempt(keepDirect = true)
                        armRecoveryDeadline()
                    }
                    pending()
                }
                if (!main.post(retire)) false
                else try { retire.get(8, TimeUnit.SECONDS) } finally { retire.cancel(false) }
            },
            assisted = { helper, target ->
                if (pending()) {
                    record(LogEvent.ASSIST_FOUND, method = helper, snapshot = snapshot().copy(
                        switchTarget = target, assisting = setOf(helper)))
                    // A probe has no authority to move the active stream. Refresh
                    // failed listeners and replace the consumed helper only.
                    boostedUntil = SystemClock.elapsedRealtime() + 30_000
                    if (target == Transport.CLASSIC) visibility?.refresh()
                    updateStandby(refresh = true)
                }
            },
            listening = { listening ->
                if (pending() && provider.chosen == null) {
                    Link.offered = if (active) listening + transport else listening
                    Link.listener?.invoke()
                }
            },
            progress = {},
            selected = { method, transfer, _ ->
                if (pending()) {
                    task = transfer
                    record(LogEvent.DIRECT_REQUEST, method = method)
                }
            },
            frequencies = {
                channels = it
                if (live()) Link.updateFrequencies(it)
            },
            connected = {
                if (pending()) {
                    val from = transport
                    standbyProvider = null
                    main.removeCallbacks(standbyRetry)
                    if (active) closeAttempt(keepDirect = true)
                    link = provider
                    transfer = requireNotNull(task)
                    transport = requireNotNull(provider.chosen)
                    Link.transport = transport
                    Link.updateFrequencies(channels)
                    autoEnhanced = true
                    connected(null, true, null, from)
                }
            },
            checkQuality = { if (live()) checkQuality() },
            boost = { if (live()) boostStandby() },
            companionRequested = { if (live()) startControlLink() },
            requestSwitch = { if (live()) task?.rejectSwitch(it) },
            failed = { method, reason, fault, error ->
                if (live()) {
                    if (fault != null) disconnected(fault, error) else directLoss(reason, null, error)
                } else if (pending()) {
                    // A failed alternate must not take down the current relay.
                    // Some controllers cannot advertise alongside a live CoC.
                    // Don't repeatedly restart one until recovery or real loss.
                    if (earlyCoded && method == Transport.CODED &&
                        (fault == Fault.BT_ADVERTISE || fault == Fault.BT_LISTEN || fault == Fault.BT_PERMISSION)) {
                        earlyCodedFailed = true
                    }
                    if (provider.chosen != null) {
                        // B may have cancelled between ACK and READY. Do not
                        // leave every alternate closed for the slow interval.
                        standbyProvider = null
                        provider.close()
                        boostedUntil = SystemClock.elapsedRealtime() + 30_000
                        main.removeCallbacks(standbyRetry)
                    }
                    if (!main.hasCallbacks(standbyRetry)) {
                        record(LogEvent.METHOD_FAILED, reason, fault, method = method, snapshot = snapshot(error))
                        val fast = Link.standbyFast == true || SystemClock.elapsedRealtime() < boostedUntil
                        main.postDelayed(standbyRetry, if (fast) 2_000L else standbyPolicy.retryMs)
                    }
                }
            })
        return provider
    }

    private fun directLoss(reason: Int, fault: Fault?, error: Exception? = null) {
        if (!running || stopping || direct == null || !active) return
        record(LogEvent.PAUSED, reason, fault, snapshot = snapshot(error))
        recoveryReason = fault?.diagnostic(host, error) ?: labels.getString(reason)
        closeAttempt(keepDirect = true)
        armRecoveryDeadline()
        if (host) updateStandby(refresh = true) else {
            enableDirect()
            startAssistance()
            if (receiverMove == null) scheduleDirectRetry(1_000)
            scheduleAlternates()
        }
        Link.show(if (requested == null) R.string.direct_recovery else R.string.direct_switching,
            host)
    }

    private fun scheduleAlternates() {
        // A pending manual switch always owns the search, even across loss.
        if (requested != null || !receiverAutoSwitch()) return
        stopAutoSwitch()
        Transport.autoOrder.filterTo(alternates) { it != transport && it in receivedOffers }
        if (alternates.isNotEmpty()) main.postDelayed(autoSwitch, if (usable(transport)) 8_000L else 0L)
    }

    private var recoveryEndsAt = 0L

    private fun armRecoveryDeadline() {
        main.removeCallbacks(directDeadline)
        recoveryEndsAt = SystemClock.uptimeMillis() + 90_000L
        main.postAtTime(directDeadline, recoveryEndsAt)
    }

    private val directDeadline = Runnable {
        if (running && !stopping && direct != null && !active) {
            record(LogEvent.SWITCH_FAILED, R.string.switch_failed, method = requested ?: transport)
            if (!host && receiverPolicy != null && resumable) {
                awaitReceiverDecision(Fault.ROUTE_HANDSHAKE, null, R.string.receiver_route_timeout)
            } else {
                clearDirect()
                endAttempt(R.string.switch_failed)
            }
        }
    }

    private fun clearDirect() {
        stopAutoSwitch()
        stopAssistance()
        Link.cancelSwitch = null
        main.removeCallbacks(directDeadline)
        main.removeCallbacks(directRollback)
        main.removeCallbacks(directRetry)
        main.removeCallbacks(standbyRetry)
        standbyProvider?.close()
        standbyProvider = null
        Link.standbyFast = null
        if (!host && !bluetooth && direct != null && running && !stopping) receiverForeground(false)
        discardMove()
        requested = null
        direct = null
    }

    private fun usable(target: Transport) = runCatching {
        hasTransportPermissions(target, false) && transportError(target, false) == null &&
            (target != Transport.AWARE || awareLocationEnabled())
    }.getOrDefault(false)

    private fun stopAssistance() {
        main.removeCallbacks(startBluetoothAssist)
        assistance?.close()
        assistance = null
        assistedMethods.clear()
    }

    // Use the existing encrypted stream as one helper and explicitly search on
    // every other permitted radio. No helper can acquire the VPN or become the
    // destination. If the primary drops mid-search, it too may be probed once.
    private fun startAssistance() {
        val target = requested ?: return
        val session = direct ?: return
        if (host || !running || stopping || receiverMove?.claiming == true) return
        if (!session.supportsProbe) return // Older WG03 peers only understand BOOST.
        val helpers = receivedOffers.filter { method ->
            method != target && method != Transport.AUTO && !(active && method == transport) &&
                method !in assistedMethods && usable(method)
        }
        if (helpers.isEmpty()) return
        val search = assistance ?: run {
            lateinit var job: AssistSearch
            job = AssistSearch(this, main, session, requireNotNull(window), classicProvider,
                target, { protect(it) }) { method, found ->
                if (assistance === job && requested == target && direct === session && running && !stopping) {
                    if (found && method == Transport.CLASSIC) job.knownClassic?.let { classicProvider = it }
                    record(if (found) LogEvent.ASSIST_FOUND else LogEvent.ASSIST_FAILED,
                        method = method, snapshot = snapshot())
                    // A re-opens failed listeners after a confirmed probe. Let
                    // an already running target negotiation finish undisturbed.
                    if (found && receiverMove == null && target != Transport.CODED) scheduleDirectRetry(0)
                }
            }
            job.scanBudget = leScans
            job.previousService = secret?.let { BluetoothProtocol.serviceId(Transport.CLASSIC, it) }
            assistance = job
            job
        }
        for (method in helpers) {
            // Give the selected radio a head start on the shared controller.
            // Stop competing discovery as soon as it reaches socket setup.
            if (target.isBluetooth && method.isBluetooth) {
                if (receiverMove?.negotiating == true) continue
                val delay = bluetoothAssistAt - SystemClock.uptimeMillis()
                if (delay > 0) {
                    main.removeCallbacks(startBluetoothAssist)
                    main.postDelayed(startBluetoothAssist, delay)
                    continue
                }
            }
            val now = SystemClock.elapsedRealtime()
            if (method == Transport.CODED) {
                val wait = leScans.delay(now, helper = true)
                if (wait > 0) {
                    main.removeCallbacks(startBluetoothAssist)
                    main.postDelayed(startBluetoothAssist, wait)
                    continue
                }
            }
            if (assistance !== search || !assistedMethods.add(method)) continue
            if (method.isBluetooth && !receiverForeground(true)) {
                record(LogEvent.ASSIST_FAILED, method = method, fault = Fault.BT_PERMISSION)
                continue
            }
            val details = snapshot()
            record(LogEvent.ASSIST_START, method = method,
                snapshot = details.copy(assisting = details.assisting + method))
            if (method == Transport.CODED) leScans.started(now)
            search.start(method)
        }
    }

    // Identity checks reject clicks queued by a previous attempt, even when
    // the user immediately chooses the same destination a second time.
    private fun allowCancel(cancel: () -> Unit) {
        lateinit var action: () -> Unit
        action = {
            if (Link.cancelSwitch === action && running && !stopping && !host) cancel()
        }
        Link.cancelSwitch = action
    }

    private fun enableDirect() {
        val session = direct ?: return
        val attempt = generation
        Link.switchOptions = receivedOffers
        if (requested != null) return
        lateinit var action: (Transport) -> Unit
        action = choose@{ target ->
            if (Link.switchTransport !== action || !current(attempt) || direct !== session || target == transport ||
                target !in receivedOffers || requested != null || changingRoutes || Link.receiverChecking ||
                Link.retryReceiverRoutes != null || !usable(target)) return@choose
            stopAutoSwitch()
            switchDirect(target, automatic = false)
        }
        Link.switchTransport = action
    }

    // Scoped to a single WG03 outage. Each offered alternative gets one
    // bounded search within the same 90-second recovery window.
    private val alternates = linkedSetOf<Transport>()
    private val autoSwitch = object : Runnable {
        override fun run() {
            if (!running || stopping || active || host || direct == null ||
                requested != null || alternates.isEmpty()) return
            val target = alternates.firstOrNull { it in receivedOffers && usable(it) }
            // Allow a Coded peer found just before the cutoff to confirm its
            // PHY and open CoC. A silent scan gets no extra time.
            val move = receiverMove
            val busy = move != null && (move.claiming || stage == Stage.TRANSFER ||
                (move.awaitingCodedPath && usable(Transport.CODED)))
            if (target == null || busy) {
                main.postDelayed(this, if (target == null) 5_000L else 1_000L)
                return
            }
            alternates.remove(target)
            switchDirect(target, automatic = true)
        }
    }

    private fun stopAutoSwitch() {
        main.removeCallbacks(autoSwitch)
        alternates.clear()
    }

    private fun switchDirect(target: Transport, automatic: Boolean) {
        Link.clearReceiverRoutes()
        lastMoveClassic = null
        requested = target
        // Give a real handover (including its Aware discovery helper)
        // priority on devices with only one available Aware data path.
        stopControlLink(clearUnderlying = true)
        bluetoothAssistAt = SystemClock.uptimeMillis() + 3_000L
        record(if (automatic) LogEvent.AUTO_SWITCH else LogEvent.DIRECT_REQUEST, method = target)
        record(LogEvent.SWITCHING, method = target)
        if (active && transfer?.boost() == true) {
            record(LogEvent.ASSIST_START, method = transport, snapshot = snapshot())
        }
        nextBoost = SystemClock.elapsedRealtime() + 15_000L
        Link.switchTransport = null
        allowCancel { rollbackDirect(cancelled = true) }
        val notice = if (automatic) labels.getString(R.string.auto_switch_to, labels.getString(target.label)) else null
        Link.show(R.string.direct_switching, false, diagnostic = notice)
        discardMove()
        main.removeCallbacks(directRollback)
        // Leave time for all eligible alternatives to discover and authenticate.
        val budget = if (automatic) {
            val others = alternates.count(::usable)
            val remaining = (recoveryEndsAt - SystemClock.uptimeMillis()).coerceAtLeast(0L)
            minOf(if (others > 0) 35_000L else 45_000L, remaining / (others + 1))
        } else 45_000L
        main.postDelayed(directRollback, budget)
        tryDirect()
    }

    private val directRollback = Runnable { rollbackDirect() }

    private fun rollbackDirect(cancelled: Boolean = false) {
        val target = requested ?: return
        if (!running || stopping || direct == null) return
        val details = snapshot()
        if (cancelled) stopAutoSwitch()
        Link.cancelSwitch = null
        main.removeCallbacks(directRollback)
        stopAssistance()
        discardMove()
        requested = null
        if (!bluetooth) receiverForeground(false)
        if (cancelled) record(LogEvent.SWITCH_CANCELLED, method = target, snapshot = details)
        else record(LogEvent.SWITCH_FAILED, R.string.switch_failed, method = target, snapshot = details)
        enableDirect()
        if (active) offerReceiverControl()
        // If the original path has dropped, retain the existing recovery
        // deadline. Cancelling a search must never restart the sharing timer.
        Link.show(if (active) R.string.active else R.string.direct_recovery, false,
            diagnostic = if (cancelled) null else labels.getString(R.string.switch_failed))
        if (active) scheduleControlLink() else {
            autoSwitch.run()
            if (requested == null) tryDirect()
        }
    }

    private val directRetry = Runnable { tryDirect() }

    private fun scheduleDirectRetry(delay: Long) {
        main.removeCallbacks(directRetry)
        main.postDelayed(directRetry, delay)
    }

    private fun discardMove() {
        main.removeCallbacks(directRetry)
        val old = receiverMove
        receiverMove = null
        old?.close()
    }

    private fun receiverForeground(location: Boolean): Boolean {
        if (Build.VERSION.SDK_INT != 30) return true
        return try {
            val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                (if (location) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
            if (foregroundServiceType != types) startForeground(1, notification(), types)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun tryDirect() {
        val session = direct ?: return
        if (!running || stopping || host || receiverMove != null || Link.retryReceiverRoutes != null ||
            (active && requested == null)) return
        val target = requested ?: transport
        if (!usable(target)) {
            if (requested != null) directRollback.run() else scheduleDirectRetry(5_000)
            return
        }
        if (target.isBluetooth && !receiverForeground(true)) {
            if (requested != null) directRollback.run() else scheduleDirectRetry(5_000)
            return
        }
        if (target == Transport.CODED) {
            val now = SystemClock.elapsedRealtime()
            val wait = leScans.delay(now, helper = false)
            if (wait > 0) {
                scheduleDirectRetry(wait)
                startAssistance()
                return
            }
            leScans.started(now)
        }
        val move = ReceiverMove(target, session)
        receiverMove = move
        move.start()
        startAssistance()
    }

    // One candidate at a time on B. The selected radio authenticates directly
    // with A. The old data path stays live throughout discovery and negotiation.
    private inner class ReceiverMove(val method: Transport, val session: StandbySession) : Closeable {
        private var channels = emptyList<Int>()
        private var offers = emptySet<Transport>()
        private val policy = receiverPolicy
        private val approval = policy?.approval
        private var task: Transfer? = null
        var claiming = false
            private set
        private var negotiationStarted: Long? = null
        val negotiating get() = negotiationStarted != null
        // Ten seconds for PHY readback plus a small allowance for socket setup.
        val awaitingCodedPath get() = method == Transport.CODED &&
            negotiationStarted?.let { SystemClock.uptimeMillis() - it < 12_000L } == true
        val classicStats: ClassicStats? get() = radio.classicStats
        val codedStats: CodedStats? get() = radio.codedStats
        private val usingKnown = method == Transport.CLASSIC && classicProvider != null
        private var monitor: DnsMonitor? = null
        private val deadline = Runnable { fail(R.string.timeout, null, null) }
        private fun pending() = receiverMove === this && running && !stopping
        private fun live() = link === radio && running && !stopping
        private val radio: DirectReceiver = DirectReceiver(this@LinkService, main, method,
            session.secret(method), classicProvider,
            stage = {
                if (pending()) {
                    if (!active) stage = it
                    if (method.isBluetooth && (it == Stage.PATH || it == Stage.TRANSFER)) {
                        if (!negotiating) negotiationStarted = SystemClock.uptimeMillis()
                        main.removeCallbacks(startBluetoothAssist)
                        assistance?.stopBluetooth()
                    }
                    if (it == Stage.TRANSFER) {
                        main.removeCallbacks(deadline)
                        main.postDelayed(deadline, method.handshakeTimeoutMs)
                    }
                }
            },
            frequencies = {
                channels = it
                if (live()) Link.updateFrequencies(it)
            },
            open = ::open, failed = ::fail)

        fun start() {
            if (!active) stage = Stage.DISCOVERY
            radio.scanBudget = leScans
            if (method == Transport.CLASSIC) {
                // An old SDP response can identify a likely peer, but the socket
                // and all verification still use the new session's credential.
                if (!usingKnown) {
                    radio.remembered = rememberedClassic
                    rememberedClassic = null
                }
                radio.previousService = secret?.let { BluetoothProtocol.serviceId(method, it) }
            }
            main.postDelayed(deadline, when {
                usingKnown -> 12_000L
                method == Transport.CLASSIC -> 42_000L
                method == Transport.CODED -> 45_000L
                else -> 35_000L
            })
            radio.start()
        }

        private fun fail(reason: Int, issue: Fault?, error: Exception?) {
            if (live()) {
                if (issue != null) disconnected(issue, error) else directLoss(reason, null, error)
            } else if (pending()) {
                val stats = classicStats
                if (stats != null) {
                    lastMoveClassic = stats
                    record(LogEvent.CLASSIC_SEARCH, method = method, snapshot = snapshot(error))
                }
                if (usingKnown && (issue == Fault.BT_CONNECT || reason == R.string.timeout)) {
                    // A cached device can become unreachable. Re-run inquiry
                    // instead of repeatedly dialing it for the whole timeout.
                    classicProvider = null
                }
                val details = codedStats?.let {
                    // This can be a candidate alongside a different live data path.
                    Snapshot(transport = method, coded = it, error = ErrorInfo.from(error),
                        stage = if (task != null) Stage.TRANSFER else if (negotiating) Stage.PATH else Stage.DISCOVERY)
                }
                discardMove()
                record(LogEvent.METHOD_FAILED, reason, issue, method = method, snapshot = details)
                if (policy != null && (issue == Fault.ROUTE_DENIED || issue == Fault.ROUTE_TRANSPORT ||
                        issue == Fault.WINDOW_CHANGED || issue == Fault.ROUTE_POLICY)) {
                    if (active && requested != null) return rollbackDirect()
                    if (changingRoutes || issue == Fault.ROUTE_POLICY) {
                        awaitReceiverDecision(issue, error)
                        return
                    }
                }
                if (changingRoutes && policy != null && ++routeFailures >= 3) {
                    awaitReceiverDecision(issue ?: Fault.ROUTE_HANDSHAKE, error, R.string.receiver_route_timeout)
                    return
                }
                if (claiming) {
                    runCatching { setUnderlyingNetworks(emptyArray()) }
                    if (requested != null) {
                        directRollback.run()
                        return
                    }
                    enableDirect()
                    Link.show(R.string.direct_recovery, false)
                }
                // Android throttles repeated LE scan registrations.
                val delay = if (method == Transport.CODED) 6_500L
                    else if (active && !standbyPolicy.fast) 5_000L else 2_000L
                scheduleDirectRetry(delay)
            }
        }

        // Called by the candidate's I/O worker only after window, token and
        // relay ID verification. Closing a stale candidate cannot free a newer VPN.
        private fun takeTunnel(network: Network?): Boolean {
            val claim = FutureTask<Boolean> {
                if (!pending() || direct !== session) return@FutureTask false
                if (policy !== receiverPolicy || (policy != null && (approval == null || approval !== policy.approval))) {
                    fail(Fault.ROUTE_POLICY.message, Fault.ROUTE_POLICY, null)
                    return@FutureTask false
                }
                if (!setUnderlyingNetworks(network?.let { arrayOf(it) })) {
                    fail(Fault.VPN_ROUTE.message, Fault.VPN_ROUTE, null)
                    return@FutureTask false
                }
                // The route change is the commit point. Dispatching cancel and
                // committing on the same handler prevents a stale click from
                // tearing down a new link after READY reaches A.
                Link.cancelSwitch = null
                if (active) {
                    closeAttempt(keepDirect = true, keepRoute = true)
                    armRecoveryDeadline()
                }
                // No new selection may race VPN attachment or the READY frame.
                Link.switchTransport = null
                claiming = true
                stopAssistance()
                main.removeCallbacks(directRollback)
                stage = Stage.TRANSFER
                Link.listener?.invoke()
                true
            }
            if (!main.post(claim)) return false
            return try { claim.get(8, TimeUnit.SECONDS) } finally { claim.cancel(false) }
        }

        private fun open(network: Network?): Transfer {
            val servers = dnsServers
            monitor = DnsMonitor(servers, main, coded = method == Transport.CODED) { delayed ->
                if (live()) reportDns(delayed)
            }
            return Transfer(
                protect = { protect(it) }, establish = { vpnBuilder(network, servers).establish() },
                tunnel = requireNotNull(tunnel), enhanced = true, window = requireNotNull(window),
                standby = session, beforeAttach = { takeTunnel(network) },
                receiverRoutes = policy?.let {
                    val lookup = checkNotNull(application as? AppRoutePlatform).ownerLookup()
                    ReceiverRoutes(it, lookup) { ready ->
                        main.post { if (live() && transfer === task) Link.updateAppVpn(ready) }
                    }
                },
                receiverGate = (application as? BuildVariant)?.receiverGate(),
                allowCompanion = method.isBluetooth && companionAvailable(host = false),
                onOffers = { offers = it }, dnsMonitor = monitor,
                dnsCache = if (method == Transport.CODED) DnsCache(servers) else null,
                checkQuality = { main.post { if (live()) checkQuality() } },
                failure = { issue, error -> main.post { fail(issue.message, issue, error) } },
                active = { main.post {
                    if (pending()) {
                        main.removeCallbacks(deadline)
                        val from = transport
                        receiverMove = null
                        link = radio
                        transfer = task
                        dnsMonitor = monitor
                        receivedOffers = offers
                        transport = method
                        Link.transport = method
                        Link.updateFrequencies(channels)
                        connected(network, true, window, from)
                    }
                } }
            ).also { task = it }
        }

        override fun close() {
            main.removeCallbacks(deadline)
            task?.close()
            radio.close()
        }
    }

    private val replyDeadline = Runnable {
        val target = pendingSwitch
        if (target != null && transfer?.cancelSwitch(target) == true) declined(target)
    }

    private fun enableSwitch(attempt: Long) {
        if (transport !in receivedOffers || receivedOffers.size < 2 || window == null) return
        Link.switchOptions = receivedOffers
        Link.switchTransport = choose@{ target ->
            if (!current(attempt) || !active || pendingSwitch != null || target == transport ||
                target !in receivedOffers || target == Transport.AUTO) return@choose
            val usable = hasTransportPermissions(target, false) && transportError(target, false) == null &&
                (target != Transport.AWARE || awareLocationEnabled())
            if (!usable || transfer?.requestSwitch(target) != true) {
                declined(target)
                return@choose
            }
            pendingSwitch = target
            cancelledLegacy = false
            Link.switchTransport = null
            allowCancel { cancelLegacy(target) }
            Link.listener?.invoke()
            main.postDelayed(replyDeadline, 10_000)
        }
    }

    // WG02 has no cancel frame. A request already on the wire must still
    // consume its reply. On ACK reconnect using the original method and the
    // negotiated rollback credentials, without ever dialing the unwanted one.
    private fun cancelLegacy(target: Transport) {
        val move = switching
        if (cancelledLegacy || (pendingSwitch != target && move?.to != target)) return
        cancelledLegacy = true
        Link.cancelSwitch = null
        record(LogEvent.SWITCH_CANCELLED, method = target, snapshot = snapshot())
        if (move == null) {
            if (transfer?.withdrawQueued(target) == true) declined(target)
            else Link.listener?.invoke()
        } else {
            main.removeCallbacks(rollback)
            closeAttempt()
            transport = move.from
            Link.transport = transport
            startAttempt()
        }
    }

    private fun declined(target: Transport) {
        val cancelled = cancelledLegacy
        cancelledLegacy = false
        Link.cancelSwitch = null
        pendingSwitch = null
        main.removeCallbacks(replyDeadline)
        if (!cancelled) record(LogEvent.SWITCH_FAILED, R.string.switch_failed, method = target)
        enableSwitch(generation)
        Link.show(R.string.active, false,
            diagnostic = if (cancelled) null else labels.getString(R.string.switch_failed))
    }

    // Compatibility with an older WG02 provider. A WG03 session takes the
    // independent path below and does not depend on this request/ACK pair.
    private fun beginSwitch(target: Transport) {
        val move = TransportSwitch(transport, target, requireNotNull(secret), requireNotNull(window))
        switching = move
        if (!cancelledLegacy) record(LogEvent.SWITCHING, method = target)
        // Detach only the old stream. The TUN discards traffic until the new
        // authenticated channel has proved that it belongs to this window.
        closeAttempt()
        transport = if (cancelledLegacy) move.from else target
        Link.transport = transport
        if (!cancelledLegacy) {
            allowCancel { cancelLegacy(target) }
            main.postDelayed(rollback, 45_000)
        }
        Link.show(R.string.switching, host)
        main.postDelayed(switchDeadline, 90_000)
        main.postDelayed(retry, 600)
    }

    private val rollback = Runnable {
        val move = switching
        if (move != null && !host && !active && !stopping && transport != move.from) {
            record(LogEvent.SWITCH_FAILED, R.string.switch_failed, snapshot = snapshot())
            closeAttempt()
            Link.cancelSwitch = null
            transport = move.from
            Link.transport = transport
            startAttempt()
        }
    }

    private val switchDeadline = Runnable {
        val move = switching
        if (move != null && !active && !stopping) {
            record(LogEvent.SWITCH_FAILED, R.string.switch_failed, snapshot = snapshot().copy(transport = move.to),
                method = move.to)
            clearSwitch()
            endAttempt(R.string.switch_failed)
        }
    }

    private fun clearSwitch() {
        Link.cancelSwitch = null
        cancelledLegacy = false
        main.removeCallbacks(rollback)
        main.removeCallbacks(switchDeadline)
        main.removeCallbacks(replyDeadline)
        pendingSwitch = null
        switching = null
    }

    private fun startBluetooth(attempt: Long, code: String, progress: () -> Unit) {
        val serviceId = BluetoothProtocol.serviceId(transport, code)
        fun failed(fault: Fault, error: Exception?) {
            if (!current(attempt)) return
            val coded = link as? CodedLink
            if (!host && window == null && transfer == null && coded?.canRediscover == true) {
                // This is still B's first setup, before any proof or VPN. Retire the
                // old callbacks and PSM, keeping the original timeout and scan budget.
                val details = snapshot(error)
                generation++
                link = null
                coded.close()
                stage = Stage.WAITING
                val delay = nextRetrySeconds()
                record(LogEvent.RETRY, fault = fault, value = delay.toLong(), snapshot = details)
                main.postDelayed(retry, delay * 1000L)
                Link.show(R.string.waiting, false)
            } else disconnected(fault, error)
        }

        fun ready(socket: BluetoothSocket) {
            if (!current(attempt)) {
                runCatching { socket.close() }
                return
            }
            stage = Stage.TRANSFER
            // BluetoothSocket lacks SO_TIMEOUT. Bound the mutual proof and
            // relay handshake without extending the original discovery deadline.
            main.postDelayed(timeout, transport.handshakeTimeoutMs)
            try {
                val peer = PeerStream(socket, socket.inputStream, socket.outputStream)
                val task = newTransfer(attempt, null, enhanced = true)
                transfer = task
                task.bluetooth(peer, host, transport, code, radio = link as? CodedLink)
            } catch (e: SecurityException) {
                runCatching { socket.close() }
                failed(Fault.BT_PERMISSION, e)
            } catch (e: IOException) {
                runCatching { socket.close() }
                failed(Fault.BT_CONNECT, e)
            }
        }

        if (transport == Transport.CLASSIC) {
            val classic = ClassicLink(this, main, host, serviceId, progress, ::ready, ::failed)
            link = classic
            classic.assist(code, if (host) null else leScans)
            classic.setStandby(true)
            val target = if (resumable) classicProvider else rememberedClassic
            rememberedClassic = null
            classic.start(target, fallbackToScan = !resumable && target != null, retryResume = resumable)
        } else {
            val coded = CodedLink(this, main, host, serviceId, progress, ::ready, ::failed)
            link = coded
            if (!host) {
                coded.scanBudget = leScans
                leScans.started(SystemClock.elapsedRealtime())
            }
            coded.start()
        }
    }

    private fun reportDns(delayed: Boolean) {
        record(if (delayed) LogEvent.DNS_SLOW else LogEvent.DNS_OK, snapshot = snapshot())
        if (requested == null) Link.show(if (delayed) R.string.dns_delay else R.string.active, false,
            diagnostic = Link.diagnostic)
    }

    private fun newTransfer(attempt: Long, network: Network?, enhanced: Boolean): Transfer {
        val servers = dnsServers
        var acceptedWindow: Long? = null
        var acceptedStandby: StandbySession? = null
        dnsMonitor = if (host) null else DnsMonitor(servers, main, coded = transport == Transport.CODED) { delayed ->
            if (current(attempt) && active) reportDns(delayed)
        }
        return Transfer(
            protect = { protect(it) },
            establish = { vpnBuilder(network, servers).establish() },
            tunnel = tunnel,
            receiverGate = if (host) null else (application as? BuildVariant)?.receiverGate(),
            providerRoutes = providerRoutes,
            onRouteRefresh = if (host && enhanced && !auto && switching == null &&
                (bluetooth || (network != null && awareStream != null))) ({
                main.post { if (current(attempt) && active) reopenRouteStream() }
                Unit
            }) else null,
            receiverRoutes = receiverPolicy?.let { policy ->
                val owner = checkNotNull(application as? AppRoutePlatform).ownerLookup()
                ReceiverRoutes(policy, owner) { ready ->
                    main.post { if (current(attempt)) Link.updateAppVpn(ready) }
                }
            },
            enhanced = enhanced,
            window = window,
            accepted = { acceptedWindow = it },
            onStandby = { acceptedStandby = it },
            allowCompanion = bluetooth && companionAvailable(host),
            onCompanion = { main.post { if (current(attempt)) startControlLink() } },
            onOffers = { methods -> main.post { if (current(attempt)) receivedOffers = methods } },
            onSwitch = { target -> main.post {
                if (current(attempt) && active && !host && pendingSwitch == target) beginSwitch(target)
            } },
            onRejected = { target -> main.post {
                if (current(attempt) && active && pendingSwitch == target) declined(target)
            } },
            dnsMonitor = dnsMonitor,
            dnsCache = if (!host && transport == Transport.CODED) DnsCache(servers) else null,
            checkQuality = { main.post { if (current(attempt) && active) checkQuality() } },
            active = { main.post {
                if (current(attempt)) {
                    direct = acceptedStandby
                    connected(network, enhanced, acceptedWindow)
                }
            } },
            failure = { fault, error -> main.post {
                // Both IO workers may fail when one peer disconnects.
                if (current(attempt)) disconnected(fault, error)
            } }
        )
    }

    private fun connected(network: Network?, enhanced: Boolean, acceptedWindow: Long?) =
        connected(network, enhanced, acceptedWindow, null)

    private fun connected(network: Network?, enhanced: Boolean, acceptedWindow: Long?,
                          directFrom: Transport?) {
        main.removeCallbacks(timeout)
        val restored = resumable
        if (resumable && directFrom == null) {
            // Restore the Aware network or clear the disconnected override for
            // Bluetooth. Only report recovery once Android accepts the route.
            try {
                if (!setUnderlyingNetworks(network?.let { arrayOf(it) })) {
                    // B was already approved. Android may reject the restore
                    // before we process the posted revocation callback.
                    if (prepare(this) != null) finishRevokedVpn()
                    else disconnected(Fault.VPN_ROUTE)
                    return
                }
            } catch (_: SecurityException) {
                finish(R.string.vpn_permission)
                return
            } catch (e: RuntimeException) {
                disconnected(Fault.VPN_ROUTE, e)
                return
            }
            if (switching == null && !changingRoutes) recoveries++
            updateNotification(recovering = false)
        }
        val move = switching
        val cancelled = move != null && cancelledLegacy
        val switched = directFrom != null && directFrom != transport
        if (directFrom != null && !switched && !host) recoveries++
        recoveryEndsAt = 0L
        main.removeCallbacks(directDeadline)
        main.removeCallbacks(directRollback)
        main.removeCallbacks(directRetry)
        stopAutoSwitch()
        Link.cancelSwitch = null
        stopAssistance()
        requested = null
        clearSwitch()
        if (!host && enhanced) window = acceptedWindow
        if (!host && transport == Transport.CLASSIC) {
            classicProvider = (link as? ClassicLink)?.provider ?: (link as? DirectReceiver)?.provider
            val peer = classicProvider
            val key = secret
            if (peer != null && key != null) {
                // Only after proof, sharing window, relay and VPN admission.
                val memory = ClassicMemory(applicationContext, codes)
                kotlin.concurrent.thread(name = "WGNI Classic memory") { memory.save(key, peer) }
            }
        }
        if (!host && directFrom != null && !bluetooth) receiverForeground(false)
        active = true
        stage = Stage.ACTIVE
        retriedControl = false
        quality = QualityWatch(coded = transport == Transport.CODED)
        standbyPolicy = StandbyPolicy()
        nextBoost = 0L
        boostedUntil = 0L
        retries = 0
        lastIssue = null
        val attempt = generation
        if (transport == Transport.CODED) {
            val task = transfer
            task?.activateCoded { event ->
                if (current(attempt) && active && transfer === task) record(event, snapshot = snapshot())
            }
        }
        Link.reportProbe = { result, ms ->
            if (current(attempt) && active) {
                val event = when (result) {
                    ProbeResult.OK -> LogEvent.PROBE_OK
                    ProbeResult.UNAVAILABLE -> LogEvent.PROBE_SKIPPED
                    else -> LogEvent.PROBE_FAILED
                }
                record(event, snapshot = snapshot().copy(probe = result, probeMs = ms))
                if (result == ProbeResult.OK && controlState == CompanionState.UNAVAILABLE) scheduleControlLink()
            }
        }
        if (direct != null) {
            if (host) updateStandby(refresh = true) else enableDirect()
        } else if (!host) enableSwitch(attempt)
        val returned = move != null && transport == move.from
        val notice = when {
            returned && !cancelled -> labels.getString(R.string.switch_failed)
            !enhanced -> labels.getString(R.string.legacy_peer)
            else -> null
        }
        if (!host) offerReceiverControl()
        val rerouted = changingRoutes
        changingRoutes = false
        routeFailures = 0
        Link.show(R.string.active, host, diagnostic = notice)
        if (resumable) Link.updateRecovery(recoveries, recoveryReason)
        val event = when {
            returned && cancelled -> LogEvent.RECOVERED
            returned -> LogEvent.SWITCH_FAILED
            switched || move != null -> LogEvent.SWITCHED
            rerouted -> LogEvent.CONNECTED
            restored || directFrom != null -> LogEvent.RECOVERED
            else -> LogEvent.CONNECTED
        }
        record(event, reason = if (enhanced) null else R.string.legacy_peer, snapshot = snapshot())
        scheduleControlLink()
        if (auto || move != null || directFrom != null) updateNotification(recovering = false)
        if (transfer != null) poll.run()
    }

    // Bluetooth sockets have no Android Network. Apps that ask for the VPN's
    // first underlying NetworkInfo can therefore see "offline" with a working
    // tunnel. The optional Aware companion carries no tunnel packets.
    private fun scheduleControlLink(delayMs: Long = 1_500) {
        if (host || !bluetooth || transfer == null || requested != null ||
            controlLink != null || !running || stopping || !active) return
        if (appNetworkMode() != AppNetworkMode.AWARE || transfer?.companionCode == null) return
        main.removeCallbacks(checkAppNetwork)
        // Allow Android to apply a new VPN/route and release any previous NDP.
        main.postDelayed(checkAppNetwork, delayMs)
    }

    private val checkAppNetwork = object : Runnable {
        override fun run() {
            if (!active || host || !bluetooth || stopping || requested != null || controlLink != null) return
            if (AppConnectivity.legacyConnected(cm) != false) {
                // No Aware scan while another path suffices. Check locally
                // in case B later disables its mobile data.
                main.postDelayed(this, 20_000)
                return
            }
            startControlLink()
        }
    }

    private fun startControlLink() {
        val task = transfer ?: return
        if (!running || stopping || !bluetooth || !active || requested != null) return
        val key = task.companionCode ?: return
        if (!companionAvailable(host)) return
        // B requests this only after admission. A new request after a cancelled
        // handover may reach A before Android reports the old path lost.
        if (host) stopControlLink(clearUnderlying = false)
        else if (controlLink != null || !task.requestCompanion()) return
        lateinit var channel: BluetoothCompanion
        fun live() = controlLink === channel && transfer === task && active && !stopping
        fun lost() {
            if (!live()) return
            val established = controlState == CompanionState.ACTIVE
            stopControlLink(clearUnderlying = true)
            controlState = CompanionState.UNAVAILABLE
            if (!host) {
                main.postDelayed(reportControl, 750)
                if (established && !retriedControl) {
                    retriedControl = true
                    scheduleControlLink(delayMs = 10_000)
                }
            }
        }
        fun ready(network: Network) {
            if (!live() || controlState != CompanionState.STARTING) return
            if (host || runCatching { setUnderlyingNetworks(arrayOf(network)) }.getOrDefault(false)) {
                controlState = CompanionState.ACTIVE
                if (!host) main.postDelayed(reportControl, 750)
            } else lost()
        }
        channel = BluetoothCompanion(this, main, host, key, { protect(it) }, ::ready, ::lost)
        controlState = CompanionState.STARTING
        controlLink = channel
        channel.start()
    }

    private fun stopControlLink(clearUnderlying: Boolean) {
        main.removeCallbacks(checkAppNetwork)
        main.removeCallbacks(reportControl)
        val previous = controlLink
        controlLink = null
        if (!host && clearUnderlying && controlState == CompanionState.ACTIVE) {
            // null restores the normal Bluetooth default. An empty array would
            // explicitly tell Android that the VPN is disconnected.
            runCatching { setUnderlyingNetworks(null) }
        }
        controlState = CompanionState.OFF
        previous?.close()
    }

    private fun disconnected(fault: Fault, error: Exception? = null) {
        // The same pinned session may retry a broken stream without ever
        // dropping its TUN. Explicit denials and malformed grants stay terminal.
        if (resumable && receiverPolicy != null && fault == Fault.ROUTE_HANDSHAKE &&
            (error is java.io.EOFException || error is java.net.SocketException ||
                error is java.net.SocketTimeoutException)) {
            endAttempt(Fault.PEER_READ.message, Fault.PEER_READ, error)
            return
        }
        if (resumable && receiverPolicy != null && (bluetooth || direct != null || changingRoutes) &&
            fault == Fault.WINDOW_CHANGED) {
            // A different sharing session has no authority over the old TUN.
            // Keep draining it until B explicitly reconnects or the old A returns.
            awaitReceiverDecision(fault, error, R.string.receiver_route_window_changed)
            return
        }
        if (resumable && receiverPolicy != null && fault == Fault.ROUTE_POLICY) {
            awaitReceiverDecision(fault, error, R.string.receiver_route_owner)
            return
        }
        if (!host && fault in setOf(Fault.ROUTE_DENIED, Fault.ROUTE_HANDSHAKE,
                Fault.ROUTE_POLICY, Fault.ROUTE_TRANSPORT)) {
            // A replacement RFCOMM socket must negotiate the same policy even
            // after an unplanned radio loss. Never detach the TUN on denial.
            if ((changingRoutes || bluetooth || direct != null) && resumable && receiverPolicy != null) {
                awaitReceiverDecision(fault, error)
                return
            }
            finish(fault.message, fault, error)
            return
        }
        if (direct != null && active && fault != Fault.REMOTE_STOP &&
            fault !in setOf(Fault.VPN_READ, Fault.VPN_WRITE, Fault.VPN_START, Fault.VPN_PROTECT,
                Fault.DNS_CONFIG, Fault.WINDOW_CHANGED)) {
            directLoss(fault.message, fault, error)
            return
        }
        when (fault) {
            Fault.BT_PERMISSION -> {
                finish(fault.message, fault, error)
                return
            }
            Fault.REMOTE_STOP, Fault.WINDOW_CHANGED, Fault.VPN_PROTECT, Fault.VPN_START,
            Fault.VPN_READ, Fault.VPN_WRITE, Fault.DNS_CONFIG -> if (!host) {
                finish(fault.message, fault, error)
                return
            }
            else -> Unit
        }
        val left = active && (fault == Fault.PEER_READ || fault == Fault.PEER_WRITE ||
            fault == Fault.DATA_LOST || fault == Fault.REMOTE_STOP)
        val relay = fault == Fault.RELAY_CONNECT || fault == Fault.RELAY_ID ||
            fault == Fault.RELAY_READ || fault == Fault.RELAY_WRITE
        endAttempt(if (relay && host) R.string.relay_wait else fault.message, fault, error, left)
    }

    // Keep the foreground allowance or the receiver VPN alive. A network
    // callback normally wakes us, with a slow fallback for missed broadcasts.
    private fun pauseUntil(reason: Int, previousWait: Int = 0) {
        if (waitingFor == reason) return
        // Periodic availability checks are not new transitions.
        val loss = if (reason == R.string.bt_disabled && active) Fault.BT_LOST else null
        if (previousWait != reason) record(LogEvent.PAUSED, reason, loss, snapshot = snapshot())
        if (active && resumable) {
            recoveryReason = (loss ?: Fault.AWARE_SESSION).diagnostic(false)
            retries = 1
        }
        closeAttempt()
        waitingFor = reason
        lastIssue = labels.getString(reason)
        Link.show(if (host) reason else R.string.recovering, host,
            diagnostic = if (host) null else lastIssue)
        main.postDelayed(retry, 30_000L)
    }

    private fun nextRetrySeconds(): Int {
        val delay = RETRY_SECONDS[retries.coerceAtMost(RETRY_SECONDS.lastIndex)]
        retries++
        return if (transport == Transport.CODED) delay.coerceAtMost(10) else delay
    }

    private fun endAttempt(message: Int, fault: Fault? = null, error: Exception? = null, left: Boolean = false) {
        if (!running || stopping) return
        if (switching != null && !active) {
            record(LogEvent.METHOD_FAILED, message, fault, snapshot = snapshot(error))
            closeAttempt()
            main.postDelayed(retry, 1500)
            return
        }
        if ((!host && !resumable) || message == transport.permissionError || message == R.string.unsupported) {
            finish(message, fault, error)
            return
        }
        // Older peers can drop the stream without an explicit refusal.
        // Limit only a live VPN transition, never ordinary radio recovery.
        if (changingRoutes && resumable && receiverPolicy != null && ++routeFailures >= 3) {
            awaitReceiverDecision(fault ?: Fault.ROUTE_HANDSHAKE, error, R.string.receiver_route_timeout)
            return
        }
        val diagnostic = fault?.diagnostic(host, error)
        if (active && resumable) recoveryReason = diagnostic ?: labels.getString(message)
        val details = snapshot(error)
        closeAttempt()
        lastIssue = if (left && host) null else listOfNotNull(labels.getString(message), diagnostic).joinToString("\n")
        val delay = nextRetrySeconds()
        record(if (host) LogEvent.RETURN else LogEvent.RETRY, message, fault, delay.toLong(), details)
        if (host) {
            Link.show(R.string.fixed_restarting, true, diagnostic = lastIssue)
        } else {
            Link.show(R.string.recovering, false, diagnostic =
                labels.getString(R.string.retrying, retries, delay, lastIssue.orEmpty()))
        }
        main.postDelayed(retry, delay * 1000L)
    }

    private fun updateNotification(recovering: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return
        runCatching { getSystemService(NotificationManager::class.java)?.notify(1, notification(recovering)) }
    }

    private fun notification(recovering: Boolean = false): Notification {
        val channel = "aware"
        val labels = this.labels
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
            NotificationChannel(channel, labels.getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val close = PendingIntent.getService(this, 1,
            Intent(this, LinkService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(labels.getString(R.string.app_name))
            .apply { if (bluetooth || auto || switching != null) setSubText(labels.getString(transport.label)) }
            .setContentText(labels.getString(when {
                !host && Link.retryReceiverRoutes != null -> pausedMessage
                recovering -> R.string.recovery_notification
                timer?.deadlineMs != null -> R.string.timer_notification
                host -> R.string.fixed_notification
                else -> R.string.notification
            }))
            .apply {
                timer?.deadlineMs?.let { end ->
                    setWhen(System.currentTimeMillis() + end - SystemClock.elapsedRealtime())
                    setShowWhen(true)
                    setUsesChronometer(true)
                    setChronometerCountDown(true)
                }
            }
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null,
                labels.getString(if (host) R.string.stop_allowing else R.string.stop), close).build())
            .setOngoing(true).setOnlyAlertOnce(true)
            .build()
    }

    override fun onRevoke() {
        // Android may call from a Binder thread. A reconnect can start a
        // new session before the main thread handles this revocation.
        val revoked = tunnel ?: return
        main.post {
            if (!host && tunnel === revoked) finishRevokedVpn()
        }
    }

    private fun finishRevokedVpn() = finish(Fault.VPN_REVOKED.message, Fault.VPN_REVOKED)

    private fun finish(message: Int, fault: Fault? = null, error: Exception? = null) {
        if (!running) return
        release(message, fault, error)
        stopSelf()
    }

    private fun closeAttempt(
        keepDirect: Boolean = false, keepRoute: Boolean = false, keepAware: Boolean = false
    ) {
        generation++
        if (!host) Link.clearReceiverRoutes()
        if (receiverPolicy != null) Link.updateAppVpn(null)
        earlyCoded = false
        earlyCodedFailed = false
        // A handover may already have applied the next VPN route.
        stopControlLink(clearUnderlying = false)
        main.removeCallbacks(poll)
        main.removeCallbacks(reopenMethods)
        main.removeCallbacks(replyDeadline)
        pendingSwitch = null
        if (switching == null) cancelledLegacy = false
        Link.switchTransport = null
        Link.switchOptions = emptySet()
        Link.offered = emptySet()
        if (!keepDirect) receivedOffers = emptySet()
        autoEnhanced = false
        Link.reportProbe = null
        dnsMonitor = null
        stage = Stage.WAITING
        main.removeCallbacks(timeout)
        main.removeCallbacks(retry)
        transfer?.close()
        transfer = null
        if (running && resumable && active && !keepRoute) {
            // Keep the TUN default route, discarding packets while offline.
            // An empty array explicitly reports no current underlying network.
            runCatching { setUnderlyingNetworks(emptyArray()) }
            updateNotification(recovering = true)
        }
        active = false
        if (keepDirect) Link.detachPath()
        if (!keepAware) {
            awareStream = null
            val previous = link
            link = null
            previous?.close()
        }
        if (!keepDirect) {
            clearDirect()
            val move = switching
            if (running && !host && !stopping && !cancelledLegacy && move != null && transport == move.to) {
                allowCancel { cancelLegacy(move.to) }
            }
        }
    }

    private fun release(message: Int, fault: Fault? = null, error: Exception? = null, destroyed: Boolean = false) {
        val event = when {
            destroyed -> LogEvent.SERVICE_ENDED
            message == R.string.timer_expired -> LogEvent.EXPIRED
            message == R.string.idle || fault == Fault.REMOTE_STOP -> LogEvent.STOPPED
            active || resumable || direct != null -> LogEvent.LOST
            else -> LogEvent.FAILED
        }
        record(event, message, fault, snapshot = snapshot(error))
        visibility?.close()
        visibility = null
        Link.visibilityResult = null
        Link.refreshVisibility = null
        Link.classicVisible = null
        Link.classicVisibilityEstimated = false
        Link.inspect = null
        Link.inspectRoutes = null
        Link.vpnReapproval = null
        logSession = 0
        lastRoute = null
        running = false
        stopping = false
        main.removeCallbacks(stop)
        timer?.close()
        timer = null
        closeAttempt()
        if (watchingPackages) unregisterReceiver(packagesChanged)
        watchingPackages = false
        checks?.close()
        checks = null
        initialSelection = null
        awaitingReplacement = false
        routeFailures = 0
        changingRoutes = false
        receiverPolicy = null
        providerRoutes?.close()
        providerRoutes = null
        clearSwitch()
        tunnel?.close()
        tunnel = null
        window = null
        secret = null
        rememberedClassic = null
        classicProvider = null
        dnsServers = emptyList()
        retries = 0
        recoveries = 0
        waitingFor = 0
        recoveryReason = null
        lastIssue = null
        if (monitoring) cm.unregisterNetworkCallback(monitor)
        monitoring = false
        if (watchingRadio) unregisterReceiver(availability)
        watchingRadio = false
        Link.show(message, diagnostic = fault?.diagnostic(host, error))
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        if (running) release(R.string.idle, destroyed = true)
        if (Build.VERSION.SDK_INT < 33) {
            getSharedPreferences("choices", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(languageChanged)
        }
        super.onDestroy()
    }

    companion object {
        internal const val STOP = "io.github.gys0821.wgni.STOP"
        private val RETRY_SECONDS = intArrayOf(1, 2, 4, 8, 15, 30)
        private const val SETUP_TIMEOUT = 120000L
    }
}
