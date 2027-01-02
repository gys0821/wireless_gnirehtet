package io.github.gys0821.wgni.helper

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import io.github.gys0821.wgni.RelayFailure
import java.time.Duration
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RelayJournalTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())
    private val prefs = app.getSharedPreferences("relay_log", Context.MODE_PRIVATE)
    private val journal = RelayJournal(app)

    private fun read(source: RelayJournal = journal): RelaySnapshot {
        main.idle()
        lateinit var sample: RelaySnapshot
        source.observe { sample = it }.close()
        return sample
    }

    @Test fun overlappingSessionsKeepTheirOwnTimersAndTerminalEvents() {
        val updates = mutableListOf<RelaySnapshot>()
        val observer = journal.observe {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            updates.add(it)
        }
        val first = journal.start()
        val time = SystemClock.elapsedRealtime()
        thread { first.ready() }.join()
        val other = journal.start()
        main.idle()
        assertEquals(1, updates.last().preparing)
        assertEquals(1, updates.last().active)
        assertEquals(time, updates.last().since)
        main.idleFor(Duration.ofSeconds(2))
        val later = SystemClock.elapsedRealtime()
        other.ready()
        other.ready()
        main.idle()
        assertEquals(time, updates.last().since)
        assertEquals(2, updates.last().active)
        first.fail(RelayFailure.NETWORK_LOST)
        first.ready()
        first.close()
        main.idle()
        val state = updates.last()
        assertEquals(1, state.active)
        assertEquals(0, state.preparing)
        assertEquals(later, state.since)
        assertEquals(5, state.entries.size)
        assertEquals(RelayEvent.FAILED, state.entries.first().event)
        assertEquals(RelayFailure.NETWORK_LOST, state.entries.first().failure)
        assertEquals(state.entries.last().session, state.entries.first().session)
        observer.close()
        other.close()
        val ended = read()
        assertEquals(0, ended.active)
        assertNull(ended.since)
        assertEquals(RelayEvent.CLOSED, ended.entries.first().event)
        assertNull(ended.entries.first().failure)
        assertSame(state, updates.last())
    }

    @Test fun restartingRecoversOnlyUnfinishedAttemptsAndNeverRestoresLiveState() {
        journal.start().ready()
        journal.start().fail(RelayFailure.BIND_TCP)
        journal.start()
        val prior = read()
        val recovered = read(RelayJournal(app))
        assertEquals(0, recovered.active)
        assertEquals(0, recovered.preparing)
        assertNull(recovered.since)
        val interrupted = recovered.entries.filter { it.event == RelayEvent.INTERRUPTED }
        assertEquals(2, interrupted.size)
        assertEquals(setOf(1L, 3L), interrupted.map { it.session }.toSet())
        assertEquals(prior.entries, recovered.entries.drop(2))
        val next = RelayJournal(app)
        assertEquals(recovered, read(next))
        next.start().fail()
        val latest = read(next).entries.first()
        assertEquals(4L, latest.session)
        assertEquals(RelayEvent.FAILED, latest.event)
        assertNull(latest.failure)
    }

    @Test @Config(sdk = [30, 35])
    fun clearingDuringTransferRemovesHistoryAndLetsTheSameSessionFinish() {
        val active = journal.start()
        active.ready()
        val before = read()
        journal.clear()
        assertEquals(before.copy(entries = emptyList()), read())
        assertTrue(prefs.all.isEmpty())
        active.close()
        val last = read().entries.single()
        assertEquals(before.entries.first().session, last.session)
        assertEquals(RelayEvent.CLOSED, last.event)
        assertEquals(listOf(last), read(RelayJournal(app)).entries)
        journal.clear()
        assertTrue(read(RelayJournal(app)).entries.isEmpty())
    }

    @Test fun historyIsBoundedAndMalformedEntriesAreSkipped() {
        repeat(55) { journal.start().fail(RelayFailure.BLOCKED) }
        val sample = read()
        assertEquals(RelayJournal.LIMIT, sample.entries.size)
        assertEquals(55L, sample.entries.first().session)
        assertEquals(6L, sample.entries.last().session)
        assertEquals(sample, read(RelayJournal(app)))
        val rows = prefs.all.values.filterIsInstance<String>()
        assertEquals(RelayJournal.LIMIT, rows.size)
        for (raw in rows) {
            val row = JSONObject(raw)
            assertTrue(row.keys().asSequence().all { it in setOf("time", "session", "event", "reason") })
        }
        // Slot 9 contains the beginning of the most recent attempt.
        prefs.edit().putString("9", "invalid").apply()
        val recovered = read(RelayJournal(app))
        assertEquals(RelayJournal.LIMIT - 1, recovered.entries.size)
        assertEquals(sample.entries.first(), recovered.entries.first())
    }
}
