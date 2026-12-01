package local.codex.remote.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryCheckpointScheduleTest {
    @Test fun `a stream keeps a bounded deadline across frequent additions`() {
        val schedule = HistoryCheckpointSchedule()
        for (elapsed in 0L..2_960L step 40L) schedule.changed(HistoryChange.STREAM, elapsed)

        assertEquals(3_000L, schedule.nextDeadline)
        assertNull(schedule.beginWrite(2_999))
        val first = checkNotNull(schedule.beginWrite(3_000))
        schedule.changed(HistoryChange.STREAM, 3_040)
        schedule.changed(HistoryChange.STREAM, 3_080)
        assertNull(schedule.nextDeadline)
        assertTrue(schedule.complete(first, saved = true, now = 3_120))
        assertEquals(6_040L, schedule.nextDeadline)

        schedule.changed(HistoryChange.TURN_END, 3_200)
        assertEquals(3_450L, schedule.nextDeadline)
    }

    @Test fun `closing while a write is queued captures the newest revision in order`() {
        val schedule = HistoryCheckpointSchedule()
        schedule.changed(HistoryChange.CONTENT, 0)
        val older = checkNotNull(schedule.beginWrite(950))
        assertNull(schedule.beginWrite(980, force = true))

        schedule.changed(HistoryChange.STREAM, 1_000)
        val final = checkNotNull(schedule.beginWrite(1_005, force = true))
        assertNotEquals(older, final)
        assertNull(schedule.beginWrite(1_010, force = true))
        assertFalse(schedule.complete(older, saved = true, now = 1_020))
        assertTrue(schedule.complete(final, saved = true, now = 1_030))
        assertNull(schedule.nextDeadline)
    }

    @Test fun `retry backs off even when more output arrives and reset discards stale receipts`() {
        val schedule = HistoryCheckpointSchedule()
        schedule.changed(HistoryChange.CONTENT, 0)
        val first = checkNotNull(schedule.beginWrite(950))
        assertTrue(schedule.complete(first, saved = false, now = 1_000))
        schedule.changed(HistoryChange.TURN_END, 1_050)
        assertEquals(2_500L, schedule.nextDeadline)
        assertNull(schedule.beginWrite(2_499))

        val retry = checkNotNull(schedule.beginWrite(2_500))
        schedule.reset()
        schedule.changed(HistoryChange.CONTENT, 3_000)
        assertFalse(schedule.complete(retry, saved = false, now = 3_100))
        assertEquals(3_950L, schedule.nextDeadline)
    }

    @Test fun `automatic retries stop after repeated faults and lifecycle can still flush`() {
        val schedule = HistoryCheckpointSchedule()
        schedule.changed(HistoryChange.CONTENT, 0)
        var lastFailure = 0L
        repeat(3) {
            val due = checkNotNull(schedule.nextDeadline)
            val revision = checkNotNull(schedule.beginWrite(due))
            lastFailure = due + 10
            assertTrue(schedule.complete(revision, saved = false, now = lastFailure))
        }
        assertNull(schedule.nextDeadline)
        val forced = checkNotNull(schedule.beginWrite(lastFailure + 1, force = true))
        assertTrue(schedule.complete(forced, saved = true, now = lastFailure + 2))
        assertNull(schedule.nextDeadline)
    }
}
