package dev.animeshvarma.atropos.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionStateTest {

    @Test
    fun `first run shows onboarding before the system dialog`() {
        val s = PermissionSnapshot()
        assertEquals(PermissionStatus.ONBOARDING, resolvePermissionStatus(s))
    }

    @Test
    fun `camera denied after asking is the denied state`() {
        val s = PermissionSnapshot(hasRequested = true, cameraShowRationale = true)
        assertEquals(PermissionStatus.CAMERA_DENIED, resolvePermissionStatus(s))
        assertTrue("rationale present, so asking again is allowed", canAskForCameraAgain(s))
    }

    @Test
    fun `permanently denied camera still offers settings, no ask-again`() {
        val s = PermissionSnapshot(hasRequested = true, cameraShowRationale = false)
        assertEquals(PermissionStatus.CAMERA_DENIED, resolvePermissionStatus(s))
        assertFalse(canAskForCameraAgain(s))
    }

    @Test
    fun `audio denied does not block recording`() {
        val s = PermissionSnapshot(cameraGranted = true, audioGranted = false)
        assertEquals(PermissionStatus.READY_SILENT, resolvePermissionStatus(s))
        assertFalse(isAudioAvailable(s))
    }

    @Test
    fun `both granted is fully ready`() {
        val s = PermissionSnapshot(cameraGranted = true, audioGranted = true)
        assertEquals(PermissionStatus.READY, resolvePermissionStatus(s))
        assertTrue(isAudioAvailable(s))
    }

    @Test
    fun `audio granted alone cannot record`() {
        val s = PermissionSnapshot(cameraGranted = false, audioGranted = true, hasRequested = true)
        assertEquals(PermissionStatus.CAMERA_DENIED, resolvePermissionStatus(s))
        assertFalse(isAudioAvailable(s))
    }

    // ---- resume re-check sequences (same snapshot resolver used by onResume) ----

    @Test
    fun `resume recheck after granting both becomes ready`() {
        val before = PermissionSnapshot(hasRequested = true)
        assertEquals(PermissionStatus.CAMERA_DENIED, resolvePermissionStatus(before))

        val after = before.copy(cameraGranted = true, audioGranted = true)
        assertEquals(PermissionStatus.READY, resolvePermissionStatus(after))
    }

    @Test
    fun `resume recheck after granting only camera records silently`() {
        val before = PermissionSnapshot(hasRequested = true)
        assertEquals(PermissionStatus.CAMERA_DENIED, resolvePermissionStatus(before))

        val after = before.copy(cameraGranted = true)
        assertEquals(PermissionStatus.READY_SILENT, resolvePermissionStatus(after))
        assertFalse(isAudioAvailable(after))
    }

    @Test
    fun `resume recheck from onboarding can go straight to silent ready`() {
        val onboarding = PermissionSnapshot()
        assertEquals(PermissionStatus.ONBOARDING, resolvePermissionStatus(onboarding))

        val grantedCameraOnly = onboarding.copy(cameraGranted = true, hasRequested = true)
        assertEquals(PermissionStatus.READY_SILENT, resolvePermissionStatus(grantedCameraOnly))
    }

    @Test
    fun `resume recheck keeps denying when still blocked`() {
        val s = PermissionSnapshot(hasRequested = true, cameraShowRationale = false)
        val afterResume = s.copy(hasRequested = true)
        assertEquals(PermissionStatus.CAMERA_DENIED, resolvePermissionStatus(afterResume))
    }
}
