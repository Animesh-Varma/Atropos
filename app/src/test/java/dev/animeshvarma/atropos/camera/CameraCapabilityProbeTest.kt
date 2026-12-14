package dev.animeshvarma.atropos.camera

import android.util.Range
import android.util.Rational
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ExposureState
import androidx.camera.core.ZoomState
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import org.junit.Assert.assertFalse
import org.junit.Test

class CameraCapabilityProbeTest {

    /** Minimal `CameraInfo` that reports nothing; no `CameraCharacteristics` available. */
    private class FakeCameraInfo : CameraInfo {
        override fun getSensorRotationDegrees(): Int = 0
        override fun getSensorRotationDegrees(surfaceRotation: Int): Int = 0
        override fun hasFlashUnit(): Boolean = false
        override fun getTorchState(): LiveData<Int> = MutableLiveData(0)
        override fun getZoomState(): LiveData<ZoomState> = MutableLiveData()
        override fun getExposureState(): ExposureState = FakeExposureState
        override fun getCameraState(): LiveData<CameraState> = MutableLiveData()
        override fun getImplementationType(): String = CameraInfo.IMPLEMENTATION_TYPE_FAKE
        override fun getCameraSelector(): CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
    }

    private object FakeExposureState : ExposureState {
        override fun getExposureCompensationIndex(): Int = 0
        override fun getExposureCompensationRange(): Range<Int> = Range(0, 0)
        override fun getExposureCompensationStep(): Rational = Rational(0, 1)
        override fun isExposureCompensationSupported(): Boolean = false
    }

    @Test
    fun `unreadable characteristics yield isAvailable=false and nothing supported`() {
        val caps = CameraCapabilityProbe.probe(FakeCameraInfo())
        assertFalse(caps.isAvailable)
        assertFalse(caps.isQualitySupported("HD"))
        assertFalse(caps.isQualitySupported("4K"))
        assertFalse(caps.isFpsSupported(30, "HD"))
        assertFalse(caps.isQualitySupported("HD", hdr10Bit = true))
        assertFalse(caps.supports10BitHdr)
        assertFalse(caps.supportsOis)
        assertFalse(caps.isFpsSupported(24, "HD"))
        assertFalse(caps.supportedQualities.isNotEmpty())
        assertFalse(caps.supportedFpsRanges.isNotEmpty())
    }

    @Test
    fun `probe does not throw on a bare CameraInfo`() {
        // no assertion on contents; must simply not crash
        CameraCapabilityProbe.probe(FakeCameraInfo())
    }
}
