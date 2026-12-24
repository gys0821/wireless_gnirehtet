package io.github.gys0821.wgni

import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Handler
import java.io.Closeable

// One sharing window, with independent discovery and handshake attempts.
// Only admission runs off the main thread. Never close a transfer under the
// gate: its worker may be waiting to enter the same gate.
internal class AutoProvider(
    private val context: Context,
    private val main: Handler,
    private val code: String,
    private val window: Long,
    offers: Set<Transport>,
    private val listening: (Set<Transport>) -> Unit,
    private val progress: (Transport) -> Unit,
    private val selected: (Transport, Transfer, Boolean) -> Unit,
    private val frequencies: (List<Int>) -> Unit,
    private val connected: () -> Unit,
    private val checkQuality: () -> Unit,
    private val requestSwitch: (Transport) -> Unit,
    private val failed: (Transport, Int, Fault?, Exception?) -> Unit,
    private val standby: StandbySession? = null,
    private val direct: Boolean = false,
    private val issueSession: Boolean = false,
    private val boost: () -> Unit = {},
    private val companionRequested: () -> Unit = {},
    private val assisted: (Transport, Transport) -> Unit = { _, _ -> },
    private val allowSetup: () -> Boolean = { true },
    private val recoveryExpired: () -> Boolean = { false },
    private val previous: () -> Transfer? = { null }
) : Closeable {
    init {
        require(direct == (standby != null) && !(direct && issueSession))
    }

    private val offers = offers - Transport.AUTO
    private val candidates = linkedMapOf<Transport, Candidate>()
    private val gate = Any()
    @Volatile private var winner: Candidate? = null
    private var closed = false
    private var fastStandby = false
    private var lastClassic: ClassicStats? = null
    val classicStats: ClassicStats? get() = candidates[Transport.CLASSIC]?.classicStats ?: lastClassic
    private var reported: Set<Transport>? = null
    val listeningMethods: Set<Transport> get() = reported.orEmpty()
    var acceptedSession: StandbySession? = null
        private set
    var chosen: Transport? = null
        private set
    var offered: Set<Transport> = emptySet()
        private set

    // During initial discovery give Coded the first eight seconds with
    // Classic's 1M helper at low power. RFCOMM always listens immediately.
    // This is one window per provider, even if Classic has to reopen.
    private val boostClassic = Runnable {
        if (!closed && winner == null) candidates[Transport.CLASSIC]?.setStandby(true)
    }

    fun start(methods: Set<Transport>) {
        if (!direct && !closed && reported == null && Transport.CLASSIC in methods && Transport.CODED in methods) {
            main.postDelayed(boostClassic, 8_000L)
        }
        refresh(methods)
    }

    fun setStandby(fast: Boolean) {
        if (!direct || closed) return
        fastStandby = fast
        candidates[Transport.CODED]?.setStandby(fast)
        candidates[Transport.CLASSIC]?.setStandby(fast)
    }

    fun refresh(methods: Set<Transport>) {
        val removed: List<Candidate>
        val added: List<Candidate>
        synchronized(gate) {
            if (closed || winner != null) return
            removed = candidates.values.filter { it.method !in methods }
            removed.forEach { candidates.remove(it.method) }
            added = (methods - Transport.AUTO - candidates.keys).map { method ->
                Candidate(method).also { candidates[method] = it }
            }
        }
        removed.forEach { it.close() }
        added.forEach { it.start() }
        if (winner == null) report()
    }

    private fun report(force: Boolean = false) {
        if (closed) return
        val methods = candidates.keys.toSet()
        if (!force && reported == methods) return
        reported = methods
        listening(methods)
    }

    private inner class Candidate(val method: Transport) : Closeable {
        // Direct listeners belong to the authenticated session. Never let a
        // second device with only the original sharing code claim a handover.
        private val credential = if (direct) requireNotNull(standby).secret(method) else code
        private var link: Closeable? = null
        val classicStats get() = (link as? ClassicLink)?.stats
        private var transfer: Transfer? = null
        private var enhanced = false
        private var issued: StandbySession? = null
        private var channels = emptyList<Int>()
        private var methods = emptySet<Transport>()
        private val timeout = Runnable { stop(R.string.fixed_timeout) }

        // Identity, not just method, distinguishes callbacks from a prior retry.
        private fun current() = candidates[method] === this && (winner == null || winner === this)
        private fun pending() = current() && allowSetup()

        fun setStandby(fast: Boolean) {
            (link as? CodedLink)?.setStandby(fast)
            (link as? ClassicLink)?.setStandby(fast)
        }

        fun start() {
            if (!pending()) return
            try {
                if (method == Transport.AWARE) {
                    val aware = AwareLink(context, main, true, credential,
                        frequencies = {
                            channels = it
                            if (current() && chosen == method) frequencies(it)
                        },
                        progress = ::negotiating, waitingReply = {}, rediscover = { fault(it) },
                        ready = { network, local, peer ->
                            if (pending() && transfer == null) {
                                val upgraded = (link as AwareLink).enhanced
                                if (direct && !upgraded) fault(Fault.WINDOW_CHANGED)
                                else newTransfer(upgraded).start(true, network, local, peer)
                            }
                        },
                        fail = { stop(it) }, disconnected = { fault(it) })
                    link = aware
                    aware.allowSetup = ::pending
                    aware.start()
                } else {
                    val id = BluetoothProtocol.serviceId(method, credential)
                    if (method == Transport.CLASSIC) {
                        val classic = ClassicLink(context, main, true, id, ::negotiating, ::ready, ::fault)
                        link = classic
                        classic.assist(credential)
                        classic.setStandby(if (direct) fastStandby else !main.hasCallbacks(boostClassic))
                        classic.start(null)
                    } else {
                        val coded = CodedLink(context, main, true, id, ::negotiating, ::ready, ::fault)
                        link = coded
                        coded.allowSetup = ::pending
                        if (direct) coded.setStandby(fastStandby)
                        coded.start()
                    }
                }
            } catch (e: SecurityException) {
                stop(method.permissionError, if (method.isBluetooth) Fault.BT_PERMISSION else null, e)
            } catch (e: RuntimeException) {
                stop(R.string.failed, error = e)
            }
        }

        private fun negotiating() {
            if (!pending()) return
            if (method == Transport.AWARE) main.postDelayed(timeout, 120_000L)
            progress(method)
        }

        private fun ready(socket: BluetoothSocket) {
            if (!pending() || transfer != null) {
                runCatching { socket.close() }
                return
            }
            try {
                // Bluetooth has no socket read timeout during the mutual proof.
                main.postDelayed(timeout, method.handshakeTimeoutMs)
                val peer = PeerStream(socket, socket.inputStream, socket.outputStream)
                newTransfer(true).bluetooth(peer, true, method, credential, radio = link as? CodedLink)
            } catch (e: Exception) {
                runCatching { socket.close() }
                fault(if (e is SecurityException) Fault.BT_PERMISSION else Fault.BT_CONNECT, e)
            }
        }

        private fun newTransfer(enhanced: Boolean): Transfer {
            this.enhanced = enhanced
            // Several peers may know a fixed code. A losing candidate must
            // never receive the token of the peer that wins admission.
            issued = when {
                !enhanced -> null
                issueSession -> StandbySession.movable()
                else -> standby
            }
            methods = offers + candidates.keys
            return Transfer(
                protect = { false }, establish = { null }, enhanced = enhanced, window = window,
                allowCompanion = method.isBluetooth && context.companionAvailable(host = true),
                onCompanion = { onWinner(companionRequested) },
                offers = methods, admit = ::admit, standby = issued,
                previous = if (direct) previous() else null,
                recoveryExpired = recoveryExpired,
                moveClock = android.os.SystemClock::elapsedRealtime,
                active = { onWinner {
                    main.removeCallbacks(timeout)
                    connected()
                } },
                checkQuality = { onWinner(checkQuality) },
                onBoost = { onWinner(boost) },
                onProbe = if (direct) ::probed else null,
                onSwitch = { target -> onWinner { requestSwitch(target) } },
                failure = { issue, error -> main.post { fault(issue, error) } }
            ).also { transfer = it }
        }

        // A helper authenticated the session but did not request admission.
        // Retire only this socket. The service may immediately rearm the
        // listener while a separate candidate continues the actual move.
        private fun probed(target: Transport) {
            main.post {
                synchronized(gate) {
                    if (closed || winner != null || candidates[method] !== this) return@post
                    candidates.remove(method)
                }
                close()
                if (closed || winner != null) return@post
                assisted(method, target)
                if (winner == null) report()
            }
        }

        // Transfer calls this after authentication and window acknowledgement,
        // before opening the relay. The winner cannot be replaced in this attempt.
        private fun admit(): Boolean = synchronized(gate) {
            if (winner != null || candidates[method] !== this) return false
            winner = this
            main.post { select() }
        }

        private fun select() {
            if (closed || chosen != null || winner !== this) return
            main.removeCallbacks(boostClassic)
            val others = synchronized(gate) {
                candidates.values.filter { it !== this }.also { losing ->
                    losing.forEach { candidates.remove(it.method) }
                }
            }
            others.forEach { it.close() }
            acceptedSession = issued
            chosen = method
            offered = methods
            selected(method, checkNotNull(transfer), enhanced)
            if (current() && channels.isNotEmpty()) frequencies(channels)
        }

        private fun onWinner(action: () -> Unit) {
            main.post { if (current() && chosen == method) action() }
        }

        private fun fault(fault: Fault, error: Exception? = null) = stop(fault.message, fault, error)

        private fun stop(reason: Int, fault: Fault? = null, error: Exception? = null) {
            synchronized(gate) {
                if (!current()) return
                lastClassic = classicStats ?: lastClassic
                candidates.remove(method)
            }
            // A main-thread timeout or radio loss may beat the posted selection.
            if (winner === this) select()
            close()
            if (closed || (winner != null && winner !== this)) return
            failed(method, reason, fault, error)
            report(force = true)
        }

        override fun close() {
            main.removeCallbacks(timeout)
            // A failed or removed Coded listener no longer needs airtime.
            if (method == Transport.CODED && !direct && main.hasCallbacks(boostClassic)) {
                main.removeCallbacks(boostClassic)
                boostClassic.run()
            }
            transfer?.close()
            link?.close()
        }
    }

    override fun close() {
        val remaining = synchronized(gate) {
            if (closed) return
            closed = true
            candidates.values.toList().also { candidates.clear() }
        }
        main.removeCallbacks(boostClassic)
        remaining.forEach { it.close() }
    }
}
