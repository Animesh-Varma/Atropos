package dev.animeshvarma.atropos.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class ExportProgressTrackerTest {

    @Test
    fun `growing output never times out inside the stall window`() {
        val tracker = ExportProgressTracker(stallTimeoutMs = 30_000, absoluteTimeoutMs = 600_000)
        tracker.start(0)
        assertNull(tracker.onSample(2_000, 1_000))
        assertNull(tracker.onSample(10_000, 5_000))
        assertNull(tracker.onSample(25_000, 9_000))
        assertNull(tracker.onSample(35_000, 12_000))
    }

    @Test
    fun `no growth reports a stall, not the ceiling`() {
        val tracker = ExportProgressTracker(stallTimeoutMs = 30_000, absoluteTimeoutMs = 600_000)
        tracker.start(0)
        assertNull(tracker.onSample(1_000, 2_000))
        assertNull(tracker.onSample(30_999, 2_000))
        assertEquals(ExportTimeoutReason.STALL, tracker.onSample(31_000, 2_000))
    }

    @Test
    fun `absolute ceiling is reported separately even while output grows`() {
        val tracker = ExportProgressTracker(stallTimeoutMs = 30_000, absoluteTimeoutMs = 60_000)
        tracker.start(0)
        assertNull(tracker.onSample(10_000, 1_000))
        assertNull(tracker.onSample(20_000, 2_000))
        assertNull(tracker.onSample(50_000, 3_000))
        assertEquals(ExportTimeoutReason.ABSOLUTE_CEILING, tracker.onSample(60_000, 4_000))
    }

    @Test
    fun `zero-size start counts as the first sample`() {
        val tracker = ExportProgressTracker(stallTimeoutMs = 5_000, absoluteTimeoutMs = 60_000)
        tracker.start(0)
        assertNull(tracker.onSample(1_000, 0))
        assertEquals(ExportTimeoutReason.STALL, tracker.onSample(6_000, 0))
    }

    @Test
    fun `stall and ceiling produce different user messages`() {
        val stall = exportTimeoutMessage(ExportTimeoutReason.STALL, 30_000, 1_800_000)
        val ceiling = exportTimeoutMessage(ExportTimeoutReason.ABSOLUTE_CEILING, 0, 1_800_000)
        assertTrue(stall.contains("stalled", ignoreCase = true))
        assertTrue(stall.contains("no output growth", ignoreCase = true))
        assertTrue(ceiling.contains("longer than", ignoreCase = true))
        assertTrue(ceiling.contains("30-minute", ignoreCase = true))
        assertNotEquals(stall, ceiling)
    }
}
