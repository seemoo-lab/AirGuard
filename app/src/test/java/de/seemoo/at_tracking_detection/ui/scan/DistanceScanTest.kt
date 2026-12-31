package de.seemoo.at_tracking_detection.ui.scan

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DistanceScanTest {
    private val now = 3_600_000_000_000L

    @Test
    fun expiredAndOutOfOrderReplaysLeaveTimeoutArmed() = runTest {
        var timeouts = 0
        val scan = DistanceScan(this) { timeouts++ }
        assertFalse(scan.accept(1L, now, null))
        assertFalse(scan.accept(1L, now, 1L))
        assertFalse(scan.accept(now - 30_000_000_000L, now, null))
        assertFalse(scan.accept(now - 1, now, now))
        assertFalse(scan.accept(now + 1, now, null))
        testScheduler.advanceTimeBy(30_000)
        assertEquals(0, timeouts)
        testScheduler.runCurrent()
        assertEquals(1, timeouts)
    }

    @Test
    fun recentReplayCancelsTimeoutBeforeSlowLookupFinishes() = runTest {
        val scan = DistanceScan(this) { error("Unexpected timeout") }
        testScheduler.advanceTimeBy(29_999)
        assertTrue(scan.accept(now - 1, now, now - 1))
        var completed = false
        scan.lookupIfIdle {
            delay(2_500)
            completed = true
        }
        scan.lookupIfIdle { error("Duplicate lookup") }
        testScheduler.advanceUntilIdle()
        assertTrue(completed)
    }

    @Test
    fun stoppingWhileSearchingCancelsTimeout() = runTest {
        val scan = DistanceScan(this) { error("Timeout after stop") }
        testScheduler.runCurrent()
        scan.cancel()
        testScheduler.advanceUntilIdle()
    }

    @Test
    fun stoppingDuringLookupPreventsLateUpdate() = runTest {
        val scan = DistanceScan(this) { error("Unexpected timeout") }
        assertTrue(scan.accept(now, now, null))
        var started = false
        scan.lookupIfIdle {
            started = true
            delay(500)
            error("Update after stop")
        }
        testScheduler.runCurrent()
        assertTrue(started)
        scan.cancel()
        testScheduler.advanceUntilIdle()
    }
}
