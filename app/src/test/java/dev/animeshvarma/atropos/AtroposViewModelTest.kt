package dev.animeshvarma.atropos

import dev.animeshvarma.atropos.camera.CameraCapabilities
import dev.animeshvarma.atropos.camera.FpsRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AtroposViewModelTest {

    private fun caps(
        available: Boolean = true,
        qualities: List<String> = listOf("HD", "FHD", "4K"),
        hdrQualities: List<String> = emptyList(),
        supports10BitHdr: Boolean = false,
        supportsOis: Boolean = false,
        fpsRanges: List<FpsRange> = listOf(FpsRange(24, 24), FpsRange(30, 30), FpsRange(60, 60)),
        maxFps: Map<String, Float> = emptyMap()
    ) = CameraCapabilities(
        isAvailable = available,
        supportedQualities = if (available) qualities else emptyList(),
        supportedQualities10BitHdr = if (available) hdrQualities else emptyList(),
        supportedFpsRanges = if (available) fpsRanges else emptyList(),
        maxFpsByQuality = if (available) maxFps else emptyMap(),
        supports10BitHdr = available && supports10BitHdr,
        supportsOis = available && supportsOis
    )

    // ---- applyCapabilities clamping ----

    @Test
    fun `applyCapabilities clamps to supported quality and fps`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps())
        val s = vm.uiState.value
        assertEquals("HD", s.videoQuality)
        assertTrue(s.fps != null)
        assertTrue(s.cameraCapabilities.isFpsSupported(s.fps!!, s.videoQuality!!, s.is10BitHdr))
        assertTrue(s.cameraCapabilities.isQualitySupported(s.videoQuality!!, s.is10BitHdr))
    }

    @Test
    fun `applyCapabilities prefers kept supported quality`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(qualities = listOf("HD", "FHD")))
        vm.setVideoQuality("FHD")
        assertEquals("FHD", vm.uiState.value.videoQuality)
    }

    @Test
    fun `applyCapabilities drops unsupported quality to supported or null`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(qualities = listOf("HD")))
        // request unsupported 4K; must not commit 4K
        vm.setVideoQuality("4K")
        assertTrue(vm.uiState.value.videoQuality != "4K")
        assertTrue(vm.uiState.value.videoQuality == null ||
            vm.uiState.value.cameraCapabilities.isQualitySupported(vm.uiState.value.videoQuality!!, vm.uiState.value.is10BitHdr))
    }

    // ---- caps.isAvailable == false ----

    @Test
    fun `isAvailable=false commits nothing supported and null selection`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(qualities = listOf("HD", "FHD", "4K")))
        assertEquals("HD", vm.uiState.value.videoQuality)
        // now probed-empty / unreadable
        vm.setCameraCapabilities(CameraCapabilities(isAvailable = false))
        val s = vm.uiState.value
        assertFalse(s.cameraCapabilities.isAvailable)
        assertNull(s.videoQuality)          // not silently keep old value
        assertNull(s.fps)
        assertFalse(s.is10BitHdr)
        assertFalse(s.isOisEnabled)
    }

    @Test
    fun `isAvailable=false disables all controls`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(CameraCapabilities(isAvailable = false))
        val caps = vm.uiState.value.cameraCapabilities
        assertFalse(caps.isQualitySupported("HD"))
        assertFalse(caps.isFpsSupported(30, "HD"))
        assertFalse(caps.supports10BitHdr)
        assertFalse(caps.supportsOis)
    }

    @Test
    fun `setVideoQuality cannot commit when nothing supported`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(CameraCapabilities(isAvailable = true, supportedQualities = emptyList()))
        vm.setVideoQuality("HD")
        assertNull(vm.uiState.value.videoQuality)
    }

    // ---- no setter commits unsupported ----

    @Test
    fun `setFps cannot commit unsupported fps`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(fpsRanges = listOf(FpsRange(30, 30)))) // only 30
        vm.setVideoQuality("HD")
        vm.setFps(60) // unsupported
        val s = vm.uiState.value
        assertTrue(s.fps != 60)
        assertTrue(s.fps == null || s.cameraCapabilities.isFpsSupported(s.fps!!, s.videoQuality ?: "", s.is10BitHdr))
    }

    @Test
    fun `setFps clamps unsupported request to supported`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(fpsRanges = listOf(FpsRange(24, 24), FpsRange(30, 30))))
        vm.setVideoQuality("HD")
        vm.setFps(60)
        assertEquals(30, vm.uiState.value.fps)
    }

    @Test
    fun `set10BitHdr cannot enable without genuine 10-bit profile`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(supports10BitHdr = false))
        vm.set10BitHdr(true)
        assertFalse(vm.uiState.value.is10BitHdr)
    }

    @Test
    fun `set10BitHdr enables only when supported quality under hdr`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(
            qualities = listOf("HD", "FHD"),
            hdrQualities = listOf("HD"),
            supports10BitHdr = true,
            fpsRanges = listOf(FpsRange(30, 30))
        ))
        vm.set10BitHdr(true)
        val s = vm.uiState.value
        assertTrue(s.is10BitHdr)
        assertTrue(s.cameraCapabilities.isQualitySupported(s.videoQuality ?: "", hdr10Bit = true))
        assertTrue(s.fps == null || s.cameraCapabilities.isFpsSupported(s.fps!!, s.videoQuality ?: "", s.is10BitHdr))
    }

    @Test
    fun `setOisEnabled cannot commit without advertised OIS`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(supportsOis = false))
        vm.setOisEnabled(true)
        assertFalse(vm.uiState.value.isOisEnabled)
    }

    @Test
    fun `setOisEnabled commits only when supportsOis`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(supportsOis = true))
        vm.setOisEnabled(true)
        assertTrue(vm.uiState.value.isOisEnabled)
    }

    @Test
    fun `setVideoQuality cannot commit unsupported`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(qualities = listOf("HD")))
        vm.setVideoQuality("4K")
        val s = vm.uiState.value
        assertTrue(s.videoQuality != "4K")
        assertTrue(s.videoQuality == null || s.cameraCapabilities.isQualitySupported(s.videoQuality!!, s.is10BitHdr))
    }

    // ---- narrow fps policy ----

    @Test
    fun `24fps accepted when an advertised range contains it (D8)`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(fpsRanges = listOf(FpsRange(15, 30)), maxFps = mapOf("HD" to 30f)))
        vm.setVideoQuality("HD")
        vm.setFps(24)
        assertEquals(24, vm.uiState.value.fps) // (15,30) contains 24 and cap permits
    }

    // ---- runtime rejection learning / last-good fallback ----

    @Test
    fun `markCombinationRejected moves selection off rejected tuple`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(fpsRanges = listOf(FpsRange(24, 24), FpsRange(30, 30), FpsRange(60, 60)), maxFps = mapOf("HD" to 60f)))
        vm.setVideoQuality("HD")
        vm.setFps(60)
        assertEquals(60, vm.uiState.value.fps)
        vm.markCombinationRejected(dev.animeshvarma.atropos.camera.CameraCombination("HD", 60, false))
        val s = vm.uiState.value
        assertTrue(dev.animeshvarma.atropos.camera.CameraCombination("HD", 60, false) in s.rejectedCombinations)
        assertTrue(s.fps != 60 || s.videoQuality != "HD") // clamped off the rejected tuple
        assertFalse(s.cameraCapabilities.isCombinationSupported(s.videoQuality, s.fps, s.is10BitHdr) && s.fps == 60 && s.videoQuality == "HD")
    }

    @Test
    fun `last known good used as fallback when preferred is rejected`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(fpsRanges = listOf(FpsRange(30, 30)), qualities = listOf("HD", "FHD")))
        vm.setVideoQuality("FHD")
        val good = dev.animeshvarma.atropos.camera.CameraCombination("HD", 30, false)
        vm.setLastKnownGoodCombination(good)
        vm.markCombinationRejected(dev.animeshvarma.atropos.camera.CameraCombination("FHD", 30, false))
        val s = vm.uiState.value
        assertEquals("HD", s.videoQuality)
        assertEquals(30, s.fps)
    }

    @Test
    fun `unsupported combination never committed after rejection`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(fpsRanges = listOf(FpsRange(30, 30)), qualities = listOf("HD")))
        vm.markCombinationRejected(dev.animeshvarma.atropos.camera.CameraCombination("HD", 30, false))
        val s = vm.uiState.value
        // nothing else supported -> null selection, not the rejected value
        assertTrue(s.videoQuality == null || s.videoQuality != "HD" || s.fps != 30)
        if (s.videoQuality == null) assertNull(s.fps)
    }

    // ---- clamp, don't revert (D4) ----

    @Test
    fun `unsupported preferred plus last good clamps instead of reverting`() {
        val vm = AtroposViewModel()
        val c = caps(
            qualities = listOf("HD", "FHD", "4K"),
            fpsRanges = listOf(FpsRange(24, 24), FpsRange(30, 30), FpsRange(60, 60)),
            maxFps = mapOf("HD" to 60f, "FHD" to 30f, "4K" to 30f)
        )
        vm.setCameraCapabilities(c)
        vm.setVideoQuality("HD")
        vm.setFps(60)                         // HD 60fps, supported
        assertEquals(60, vm.uiState.value.fps)
        vm.setLastKnownGoodCombination(dev.animeshvarma.atropos.camera.CameraCombination("HD", 60, false))
        vm.setVideoQuality("FHD")             // unsupported fps for FHD -> clamp to FHD 30, keep change
        val s = vm.uiState.value
        assertEquals("FHD", s.videoQuality)   // not reverted to HD
        assertEquals(30, s.fps)               // clamped
    }

    // ---- HDR fps ceiling ----

    @Test
    fun `enabling hdr clamps fps above the ceiling`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(
            qualities = listOf("HD"), hdrQualities = listOf("HD"), supports10BitHdr = true,
            fpsRanges = listOf(FpsRange(30, 30), FpsRange(60, 60)), maxFps = mapOf("HD" to 60f)
        ))
        vm.setVideoQuality("HD")
        vm.setFps(60)
        assertEquals(60, vm.uiState.value.fps)
        vm.set10BitHdr(true)
        val s = vm.uiState.value
        assertTrue(s.is10BitHdr)
        // Selected value equals the ceiling, not merely "60 is disabled".
        assertEquals(30, s.fps)

        // One-shot notice survives the rebind path (which clears cameraError) and is consumed once.
        val notice = s.notice
        assertTrue(notice != null && notice!!.message.contains("HDR", ignoreCase = true))
        vm.setCameraError(null) // successful bind/preference callbacks clear cameraError, not notice
        assertEquals(notice, vm.uiState.value.notice)
        vm.consumeNotice(notice!!.id)
        assertNull(vm.uiState.value.notice)
        // Recomposition / re-applying capabilities must not duplicate it.
        vm.setCameraCapabilities(s.cameraCapabilities)
        assertNull(vm.uiState.value.notice)
    }

    @Test
    fun `choosing fps above the hdr ceiling clears hdr`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(
            qualities = listOf("HD"), hdrQualities = listOf("HD"), supports10BitHdr = true,
            fpsRanges = listOf(FpsRange(30, 30), FpsRange(60, 60)), maxFps = mapOf("HD" to 60f)
        ))
        vm.setVideoQuality("HD")
        vm.set10BitHdr(true)
        assertEquals(30, vm.uiState.value.fps)
        vm.setFps(60) // above HDR ceiling -> clear HDR, keep 60
        val s = vm.uiState.value
        assertFalse(s.is10BitHdr)
        assertEquals(60, s.fps)
    }

    @Test
    fun `selected 60fps is clamped when HDR turns on`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(
            qualities = listOf("HD"), hdrQualities = listOf("HD"), supports10BitHdr = true,
            fpsRanges = listOf(FpsRange(24, 24), FpsRange(30, 30), FpsRange(60, 60)),
            maxFps = mapOf("HD" to 60f)
        ))
        vm.setVideoQuality("HD")
        vm.setFps(60)
        assertEquals(60, vm.uiState.value.fps)
        vm.set10BitHdr(true)                 // HDR on while 60 selected
        val s = vm.uiState.value
        assertTrue(s.is10BitHdr)
        assertEquals(s.cameraCapabilities.hdrFpsCeilingFor("HD"), s.fps) // equals ceiling
    }

    @Test
    fun `hdr off after clamp leaves 60fps option available`() {
        val vm = AtroposViewModel()
        vm.setCameraCapabilities(caps(
            qualities = listOf("HD"), hdrQualities = listOf("HD"), supports10BitHdr = true,
            fpsRanges = listOf(FpsRange(24, 24), FpsRange(30, 30), FpsRange(60, 60)),
            maxFps = mapOf("HD" to 60f)
        ))
        vm.setVideoQuality("HD")
        vm.set10BitHdr(true)
        vm.set10BitHdr(false)
        val s = vm.uiState.value
        assertFalse(s.is10BitHdr)
        assertTrue(s.cameraCapabilities.isFpsSupported(60, s.videoQuality ?: "HD", false))
    }
}
