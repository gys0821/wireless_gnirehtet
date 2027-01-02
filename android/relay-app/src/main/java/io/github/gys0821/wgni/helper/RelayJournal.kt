package io.github.gys0821.wgni.helper

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.gys0821.wgni.RelayFailure
import java.io.Closeable
import org.json.JSONObject

class RelayApplication : Application() {
    internal val journal by lazy { RelayJournal(this) }
}

internal enum class RelayEvent { STARTING, READY, CLOSED, FAILED, INTERRUPTED }

internal data class RelayEntry(
    val time: Long, val session: Long, val event: RelayEvent, val failure: RelayFailure? = null
)

internal data class RelaySnapshot(
    val preparing: Int, val active: Int, val since: Long?, val entries: List<RelayEntry>
)

// The activity and the bound service share one process. Only the main thread
// owns the live set, preferences and observers. A log entry has no network
// handle, address, packet, application identity or platform exception text.
internal class RelayJournal(context: Context) {
    companion object {
        const val LIMIT = 100
        private const val HEAD = "head"
    }

    private class Attempt(val number: Long, var since: Long? = null)
    private val main = Handler(Looper.getMainLooper())
    private val live = mutableMapOf<Session, Attempt>()
    private val listeners = mutableSetOf<(RelaySnapshot) -> Unit>()
    private val entries = ArrayDeque<RelayEntry>()
    private val prefs = context.getSharedPreferences("relay_log", Context.MODE_PRIVATE)
    private var head = 0L
    private var lastSession = 0L

    init {
        val stored = prefs.all
        head = stored[HEAD] as? Long ?: 0L
        for (offset in 0 until LIMIT) {
            val index = head - offset
            if (index <= 0) break
            val raw = stored[(index % LIMIT).toString()] as? String ?: continue
            // Ignore a damaged row or a reason introduced by a newer version.
            val entry = runCatching {
                val row = JSONObject(raw)
                RelayEntry(row.getLong("time"), row.getLong("session"),
                    RelayEvent.valueOf(row.getString("event")),
                    if (row.has("reason")) RelayFailure.valueOf(row.getString("reason")) else null)
            }.getOrNull() ?: continue
            entries.addLast(entry)
            lastSession = maxOf(lastSession, entry.session)
        }
        // An unclean process exit leaves no callback. Record when the missing
        // end was noticed and never present a restored session as live.
        for (entry in entries.distinctBy { it.session }) {
            if (entry.event == RelayEvent.STARTING || entry.event == RelayEvent.READY) {
                append(RelayEntry(System.currentTimeMillis(), entry.session, RelayEvent.INTERRUPTED))
            }
        }
    }

    // These calls can originate on Binder, network, worker and relay threads.
    // A late ready() after shutdown cannot revive a retired attempt.
    inner class Session : Closeable {
        init { enqueue(RelayEvent.STARTING) }
        fun ready() = enqueue(RelayEvent.READY)
        fun fail(reason: RelayFailure? = null) = enqueue(RelayEvent.FAILED, reason)
        override fun close() = enqueue(RelayEvent.CLOSED)

        private fun enqueue(event: RelayEvent, failure: RelayFailure? = null) {
            val time = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            main.post {
                if (event == RelayEvent.STARTING) live[this] = Attempt(++lastSession)
                val attempt = live[this] ?: return@post
                when (event) {
                    RelayEvent.READY -> {
                        if (attempt.since != null) return@post
                        attempt.since = elapsed
                    }
                    RelayEvent.CLOSED, RelayEvent.FAILED -> live.remove(this)
                    else -> Unit
                }
                append(RelayEntry(time, attempt.number, event, failure))
                publish()
            }
        }
    }

    fun start() = Session()

    private fun append(entry: RelayEntry) {
        entries.addFirst(entry)
        if (entries.size > LIMIT) entries.removeLast()
        val row = JSONObject().put("time", entry.time).put("session", entry.session)
            .put("event", entry.event.name).put("reason", entry.failure?.name)
        head++
        prefs.edit().putLong(HEAD, head).putString((head % LIMIT).toString(), row.toString()).apply()
    }

    private fun snapshot(): RelaySnapshot {
        val connected = live.values.mapNotNull { it.since }
        return RelaySnapshot(live.size - connected.size, connected.size, connected.minOrNull(), entries.toList())
    }

    private fun publish() {
        if (listeners.isEmpty()) return
        val state = snapshot()
        listeners.toList().forEach { it(state) }
    }

    fun observe(listener: (RelaySnapshot) -> Unit): Closeable {
        listeners.add(listener)
        listener(snapshot())
        return Closeable { listeners.remove(listener) }
    }

    fun clear() {
        head = 0L
        entries.clear()
        prefs.edit().clear().apply()
        publish()
    }
}
