package dev.animeshvarma.atropos.camera

import org.junit.Assert.assertTrue
import org.junit.Test

class SafeUnbindAllTest {

    @Test
    fun `safeUnbindAll swallows provider cleanup failure`() {
        var called = false
        safeUnbindAll {
            called = true
            throw RuntimeException("forced unbind failure")
        }
        assertTrue(called)
        // no exception propagated
    }

    @Test
    fun `safeUnbindAll runs cleanup`() {
        var called = false
        safeUnbindAll { called = true }
        assertTrue(called)
    }
}
