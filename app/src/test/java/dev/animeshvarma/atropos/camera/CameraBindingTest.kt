package dev.animeshvarma.atropos.camera

import dev.animeshvarma.atropos.AtroposViewModel
import dev.animeshvarma.atropos.model.AppMode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraBindingTest {

    private fun caps() = CameraCapabilities(
        isAvailable = true,
        supportedQualities = listOf("HD", "FHD"),
        supportedFpsRanges = listOf(FpsRange(24, 24), FpsRange(30, 30), FpsRange(60, 60)),
        maxFpsByQuality = mapOf("HD" to 60f, "FHD" to 30f)
    )

    @Test
    fun `bind loop exhausts MAX_BIND_ATTEMPTS and returns no bound combo`() {
        val c = caps()
        val requested = CameraCombination("HD", 30, false)
        val outcome = CameraBinding.bindWithFallback(
            requested = requested,
            capabilities = c,
            rejected = emptySet(),
            lastKnownGood = null,
            attempt = { false }
        )
        assertNull(outcome.boundCombination)
        assertEquals(CameraBinding.MAX_BIND_ATTEMPTS, outcome.attempts)
        assertTrue(outcome.rejected.isNotEmpty())
        assertFalse(requested !in outcome.rejected) // it was attempted and recorded
    }

    @Test
    fun `bind loop falls back to last known good and succeeds`() {
        val c = caps()
        val lastGood = CameraCombination("HD", 30, false)
        val requested = CameraCombination("FHD", 30, false)
        val outcome = CameraBinding.bindWithFallback(
            requested = requested,
            capabilities = c,
            rejected = emptySet(),
            lastKnownGood = lastGood,
            attempt = { it == lastGood }
        )
        assertEquals(lastGood, outcome.boundCombination)
        assertTrue(requested in outcome.rejected)
        assertTrue(outcome.attempts <= CameraBinding.MAX_BIND_ATTEMPTS)
    }

    @Test
    fun `bind loop stops on first success`() {
        val c = caps()
        val outcome = CameraBinding.bindWithFallback(
            requested = CameraCombination("HD", 30, false),
            capabilities = c,
            rejected = emptySet(),
            lastKnownGood = null,
            attempt = { true }
        )
        assertEquals(CameraCombination("HD", 30, false), outcome.boundCombination)
        assertEquals(1, outcome.attempts)
    }

    @Test
    fun `preference failure clears readiness and requests rebind`() {
        val combo = CameraCombination("FHD", 60, false)
        val action = preferenceFailure(combo)
        assertFalse(action.ready)          // cannot leave a stale ready state
        assertTrue(action.shouldRebind)    // recovers to last good
        assertEquals(combo, action.rejectedCombination)
    }

    @Test
    fun `all bind attempts failing persists rejected tuples`() {
        val c = caps()
        val outcome = CameraBinding.bindWithFallback(
            requested = CameraCombination("HD", 30, false),
            capabilities = c,
            rejected = emptySet(),
            lastKnownGood = null,
            attempt = { false }
        )
        assertNull(outcome.boundCombination)
        val newly = newlyRejected(emptySet(), outcome)
        assertTrue(newly.isNotEmpty())

        val vm = AtroposViewModel()
        vm.setCameraCapabilities(c)
        newly.forEach { vm.markCombinationRejected(it) }
        assertTrue(vm.uiState.value.rejectedCombinations.containsAll(newly))
    }

    @Test
    fun `preference failure while recording rebinds only on idle`() {
        // trigger survives the mode change instead of being dropped while recording
        assertFalse(shouldRebindNow(AppMode.RECORDING_AWAKE, true))
        assertFalse(shouldRebindNow(AppMode.IDLE, false))
        assertTrue(shouldRebindNow(AppMode.IDLE, true))

        // on IDLE the rejected tuple is excluded and a non-rejected combo binds
        val c = caps()
        val rejected = setOf(CameraCombination("HD", 60, false))
        val outcome = CameraBinding.bindWithFallback(
            requested = CameraCombination("HD", 30, false),
            capabilities = c,
            rejected = rejected,
            lastKnownGood = CameraCombination("HD", 60, false),
            attempt = { it !in rejected }
        )
        assertTrue(outcome.boundCombination != null)
        assertFalse(outcome.boundCombination!! in rejected)
    }
}
