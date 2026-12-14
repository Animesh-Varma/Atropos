package dev.animeshvarma.atropos.ui.screens

import dev.animeshvarma.atropos.camera.CameraCapabilities
import dev.animeshvarma.atropos.camera.CameraCombination
import dev.animeshvarma.atropos.camera.FpsRange
import dev.animeshvarma.atropos.camera.OFFERED_FPS
import dev.animeshvarma.atropos.model.AtroposUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Asserts the fps/resolution options the Camera Settings dialog *renders* and
 * which of them are enabled. Unsupported options must be present but disabled
 * (never absent), per the client's reversed hide-policy.
 */
class AtroposAppOrchestratorTest {

    private fun state(
        caps: CameraCapabilities,
        quality: String? = "HD",
        fps: Int? = 30,
        hdr: Boolean = false,
        rejected: Set<CameraCombination> = emptySet()
    ) = AtroposUiState(
        videoQuality = quality,
        fps = fps,
        is10BitHdr = hdr,
        cameraCapabilities = caps,
        rejectedCombinations = rejected
    )

    private fun caps(
        ranges: List<FpsRange>,
        maxFps: Map<String, Float> = mapOf("HD" to 30f),
        qualities: List<String> = listOf("HD", "FHD", "4K"),
        available: Boolean = true
    ) = CameraCapabilities(
        isAvailable = available,
        supportedQualities = if (available) qualities else emptyList(),
        supportedFpsRanges = if (available) ranges else emptyList(),
        maxFpsByQuality = if (available) maxFps else emptyMap()
    )

    @Test
    fun `all offered fps chips render on emulator profile, enabled when a range contains them`() {
        val ui = state(caps(listOf(FpsRange(15, 30), FpsRange(30, 30))))
        // visible-and-disabled, not absent (D2)
        assertEquals(OFFERED_FPS.map { "${it}fps" }, visibleFpsLabels(ui))
        // D8: (15,30) contains 24 and 30; nothing contains 60
        assertTrue(fpsOptionEnabled(ui, 24))
        assertTrue(fpsOptionEnabled(ui, 30))
        assertFalse(fpsOptionEnabled(ui, 60))
    }

    @Test
    fun `60fps enabled when an advertised range contains 60 and cap permits`() {
        assertTrue(fpsOptionEnabled(state(caps(listOf(FpsRange(60, 60)), maxFps = mapOf("HD" to 60f))), 60))
        assertFalse(fpsOptionEnabled(state(caps(listOf(FpsRange(60, 60)), maxFps = mapOf("HD" to 30f))), 60))
        // D8: (30,60) contains 60 and cap permits -> enabled
        assertTrue(fpsOptionEnabled(state(caps(listOf(FpsRange(30, 60)), maxFps = mapOf("HD" to 60f))), 60))
        assertFalse(fpsOptionEnabled(state(caps(listOf(FpsRange(15, 30)), maxFps = mapOf("HD" to 60f))), 60))
    }

    @Test
    fun `rejected tuple renders disabled`() {
        val ui = state(
            caps(listOf(FpsRange(24, 24), FpsRange(30, 30), FpsRange(60, 60)), maxFps = mapOf("HD" to 60f)),
            rejected = setOf(CameraCombination("HD", 60, false))
        )
        assertFalse(fpsOptionEnabled(ui, 60))
        assertTrue(fpsOptionEnabled(ui, 30))
    }

    @Test
    fun `nothing enabled when capabilities unavailable`() {
        val ui = state(CameraCapabilities(isAvailable = false))
        assertTrue(OFFERED_FPS.isEmpty().not())
        assertTrue(OFFERED_FPS.all { !fpsOptionEnabled(ui, it) })
        assertFalse(resolutionOptionEnabled(ui, "HD"))
    }

    @Test
    fun `nothing enabled when no quality selected`() {
        val ui = AtroposUiState(videoQuality = null, fps = null, cameraCapabilities = caps(listOf(FpsRange(30, 30))))
        assertTrue(OFFERED_FPS.all { !fpsOptionEnabled(ui, it) })
    }

    @Test
    fun `resolution chip disabled for unsupported quality`() {
        val ui = state(caps(listOf(FpsRange(30, 30)), qualities = listOf("HD")))
        assertTrue(resolutionOptionEnabled(ui, "HD"))
        assertFalse(resolutionOptionEnabled(ui, "FHD"))
        assertFalse(resolutionOptionEnabled(ui, "4K"))
    }

    @Test
    fun `rendered labels are always the full offered set`() {
        listOf(
            caps(listOf(FpsRange(15, 30), FpsRange(30, 30))),
            caps(emptyList()),
            CameraCapabilities(isAvailable = false)
        ).forEach { c ->
            assertEquals(OFFERED_FPS.map { "${it}fps" }, visibleFpsLabels(state(c)))
        }
    }

    private fun hdrCaps() = CameraCapabilities(
        isAvailable = true,
        supportedQualities = listOf("HD"),
        supportedQualities10BitHdr = listOf("HD"),
        supports10BitHdr = true,
        supportedFpsRanges = listOf(FpsRange(24, 24), FpsRange(30, 30), FpsRange(60, 60)),
        maxFpsByQuality = mapOf("HD" to 60f),
        hdrMaxFpsByQuality = mapOf("HD" to 60), // over-reports vs HAL
        hdrFpsCeiling = 30
    )

    @Test
    fun `HDR on disables fps above the ceiling in the dialog`() {
        val on = state(hdrCaps(), quality = "HD", fps = 30, hdr = true)
        assertTrue(fpsOptionEnabled(on, 24))
        assertTrue(fpsOptionEnabled(on, 30))
        assertFalse(fpsOptionEnabled(on, 60)) // ceiling 30
    }

    @Test
    fun `HDR off restores 60fps option`() {
        val off = state(hdrCaps(), quality = "HD", fps = 30, hdr = false)
        assertTrue(fpsOptionEnabled(off, 60))
    }

    @Test
    fun `stale 60fps selection under HDR is disabled not selectable`() {
        // the old bug shape: selected 60 while HDR on; must not be enabled
        val stale = state(hdrCaps(), quality = "HD", fps = 60, hdr = true)
        assertFalse(fpsOptionEnabled(stale, 60))
    }
}
