package io.github.gys0821.wgni

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.net.Network
import android.os.Handler
import android.os.SystemClock
import java.io.Closeable

// One receiver-side radio attempt, serialized on the main handler. LinkService
// owns the transfer, its pinned window and the deadline for this attempt.
internal class DirectReceiver(
    private val context: Context,
    private val main: Handler,
    val method: Transport,
    private val code: String,
    private val resume: BluetoothDevice?,
    private val stage: (Stage) -> Unit,
    private val frequencies: (List<Int>) -> Unit,
    private val open: (Network?) -> Transfer,
    private val failed: (Int, Fault?, Exception?) -> Unit
) : Closeable {
    private var link: Closeable? = null
    private var closed = false
    private var delivered = false
    var remembered: BluetoothDevice? = null
    var scanBudget: ScanWindow? = null
    var allowSetup: () -> Boolean = { true }
    var onPhyCheck: () -> Unit = {}
    var previousService: java.util.UUID? = null
    val classicStats: ClassicStats? get() = (link as? ClassicLink)?.stats
    val codedStats: CodedStats? get() = (link as? CodedLink)?.stats
    val confirmingCodedPath get() = (link as? CodedLink)?.confirmingPath == true
    private var awareReplyAt: Long? = null
    val awareGraceMs get() = awareReplyAt?.let {
        (it + 5_000L - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    } ?: 0L
    val provider: BluetoothDevice? get() = (link as? ClassicLink)?.provider

    fun start() {
        if (closed || link != null) return
        try {
            when (method) {
                Transport.AWARE -> {
                    val aware = AwareLink(context, main, false, code,
                        frequencies = { if (!closed) frequencies(it) },
                        progress = ::progress,
                        waitingReply = { if (!closed) stage(Stage.REPLY) },
                        rediscover = { fault(it) },
                        ready = { network, local, peer ->
                            if (!closed && !delivered) {
                                // A legacy peer cannot prove this is the same sharing window.
                                if ((link as AwareLink).enhanced) {
                                    delivered = true
                                    stage(Stage.TRANSFER)
                                    if (!closed) open(network).start(false, network, local, peer)
                                } else fault(Fault.WINDOW_CHANGED)
                            }
                        },
                        fail = { stop(it) }, disconnected = { fault(it) })
                    link = aware
                    aware.allowSetup = allowSetup
                    aware.start()
                }
                Transport.CLASSIC, Transport.CODED -> {
                    val id = BluetoothProtocol.serviceId(method, code)
                    if (method == Transport.CLASSIC) {
                        val classic = ClassicLink(context, main, false, id, ::progress, ::ready, ::fault)
                        classic.previousService = previousService
                        link = classic
                        classic.assist(code, scanBudget)
                        classic.start(resume ?: remembered, fallbackToScan = resume == null && remembered != null)
                    } else {
                        val coded = CodedLink(context, main, false, id, ::progress, ::ready, ::fault)
                        coded.scanBudget = scanBudget
                        coded.allowSetup = allowSetup
                        coded.onPhyCheck = onPhyCheck
                        link = coded
                        coded.start()
                    }
                }
                Transport.AUTO -> stop(R.string.unsupported)
            }
        } catch (e: SecurityException) {
            stop(method.permissionError, if (method.isBluetooth) Fault.BT_PERMISSION else null, e)
        } catch (e: RuntimeException) {
            stop(R.string.failed, error = e)
        }
    }

    private fun progress() {
        if (closed || !allowSetup()) return
        // Aware reports progress only after a matching reply and a successful
        // network request. A legacy reply cannot establish a WG03 candidate.
        if (awareReplyAt == null && (link as? AwareLink)?.enhanced == true) {
            awareReplyAt = SystemClock.elapsedRealtime()
        }
        stage(Stage.PATH)
    }

    private fun ready(socket: BluetoothSocket) {
        if (closed || delivered || !allowSetup()) {
            runCatching { socket.close() }
            return
        }
        delivered = true
        try {
            stage(Stage.TRANSFER)
            if (closed) {
                socket.close()
                return
            }
            val peer = PeerStream(socket, socket.inputStream, socket.outputStream)
            open(null).bluetooth(peer, false, method, code, radio = link as? CodedLink)
        } catch (e: Exception) {
            runCatching { socket.close() }
            fault(if (e is SecurityException) Fault.BT_PERMISSION else Fault.BT_CONNECT, e)
        }
    }

    private fun fault(issue: Fault, error: Exception? = null) = stop(issue.message, issue, error)

    private fun stop(reason: Int, issue: Fault? = null, error: Exception? = null) {
        if (closed) return
        close()
        failed(reason, issue, error)
    }

    override fun close() {
        if (closed) return
        closed = true
        link?.close()
    }
}
