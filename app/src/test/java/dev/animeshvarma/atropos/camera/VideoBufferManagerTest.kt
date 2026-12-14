package dev.animeshvarma.atropos.camera

import android.content.Context
import android.content.ContextWrapper
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33])
class VideoBufferManagerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class FakeContext(private val cache: File) :
        ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getCacheDir(): File = cache
    }

    private fun newManager(): VideoBufferManager {
        // Recording with audio needs RECORD_AUDIO in the unit-test environment.
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val cacheDir = File(temp.root, "cache").apply { mkdirs() }
        return VideoBufferManager(FakeContext(cacheDir))
    }

    companion object {
        @JvmStatic
        @org.junit.BeforeClass
        fun initCameraXQuirks() {
            // CameraX isn't initialized on a bare JVM; give DeviceQuirks an empty Quirks.
            val field = Class.forName("androidx.camera.video.internal.compat.quirk.DeviceQuirks")
                .getDeclaredField("sQuirks")
            field.isAccessible = true
            field.set(null, androidx.camera.core.impl.Quirks(emptyList()))
        }
    }

    @Test
    fun `unknown quality maps to HD and does not crash`() {
        val mgr = newManager()
        // no bindCandidate -> builds only; returns true
        val ok = mgr.updateHardwareConfig("nonsense-quality", is10BitHdr = false)
        assertTrue(ok)
    }

    @Test
    fun `forced bind failure returns false and does not half-swap recorder or videoCapture`() {
        val mgr = newManager()
        val prevRecorder = mgr.recorder
        val prevCapture = mgr.videoCapture

        val applied = mgr.updateHardwareConfig("FHD", is10BitHdr = false) {
            throw RuntimeException("forced bind failure")
        }

        assertFalse(applied)
        assertSame(prevRecorder, mgr.recorder)       // rolled back
        assertSame(prevCapture, mgr.videoCapture)    // rolled back, no half-swap
    }

    @Test
    fun `success only after bindCandidate completes`() {
        val mgr = newManager()
        var bound = false
        val applied = mgr.updateHardwareConfig("HD", is10BitHdr = false) {
            bound = true
        }
        assertTrue(applied)
        assertTrue(bound)
    }

    @Test
    fun `successful build-then-swap replaces recorder and videoCapture`() {
        val mgr = newManager()
        val prevRecorder = mgr.recorder
        val prevCapture = mgr.videoCapture
        val applied = mgr.updateHardwareConfig("4K", is10BitHdr = false)
        assertTrue(applied)
        assertTrue(prevRecorder !== mgr.recorder && prevCapture !== mgr.videoCapture)
    }

    @Test
    fun `failed attempt leaves state recoverable on next attempt`() {
        val mgr = newManager()
        // forced failure...
        val failed = mgr.updateHardwareConfig("4K", is10BitHdr = false) { throw RuntimeException("boom") }
        assertFalse(failed)
        // ...then a subsequent valid attempt succeeds (recovery possible)
        val recovered = mgr.updateHardwareConfig("HD", is10BitHdr = false)
        assertTrue(recovered)
    }

    @Test
    fun `stopRollingBuffer is safe when nothing is active and restartable`() {
        val mgr = newManager()
        mgr.stopRollingBuffer()   // no active recording / no chunking job
        mgr.stopRollingBuffer()   // idempotent
        mgr.stopRecording()
    }

    @Test
    fun `quality labels map correctly`() {
        assertEquals(androidx.camera.video.Quality.UHD, VideoQualityLabel.toCameraXQuality("4K"))
        assertEquals(androidx.camera.video.Quality.FHD, VideoQualityLabel.toCameraXQuality("FHD"))
        assertEquals(androidx.camera.video.Quality.HD, VideoQualityLabel.toCameraXQuality("HD"))
        assertEquals(androidx.camera.video.Quality.SD, VideoQualityLabel.toCameraXQuality("SD"))
    }
}
