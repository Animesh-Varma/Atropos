package dev.animeshvarma.atropos.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraCapabilitiesTest {

    // ---- capability folding ----

    @Test
    fun `unknown capabilities support nothing`() {
        val caps = CameraCapabilities.UNKNOWN
        assertFalse(caps.isAvailable)
        assertFalse(caps.isQualitySupported("HD"))
        assertFalse(caps.isQualitySupported("4K"))
        assertFalse(caps.isFpsSupported(30, "HD"))
        assertNull(caps.coerceQuality("HD"))
        assertNull(caps.coerceFps(30, "HD"))
    }

    @Test
    fun `probed-empty supportedQualities means not supported`() {
        val caps = CameraCapabilities(isAvailable = true, supportedQualities = emptyList())
        assertFalse(caps.isQualitySupported("HD"))
        assertNull(caps.coerceQuality("HD"))
    }

    @Test
    fun `isAvailable=false when characteristics cannot be read means not supported`() {
        val caps = CameraCapabilities(isAvailable = false, supportedQualities = listOf("HD"))
        assertFalse(caps.isQualitySupported("HD"))
        assertFalse(caps.isFpsSupported(30, "HD"))
        assertNull(caps.coerceQuality("HD"))
    }

    @Test
    fun `only listed qualities are supported`() {
        val caps = CameraCapabilities(isAvailable = true, supportedQualities = listOf("HD", "FHD"))
        assertTrue(caps.isQualitySupported("HD"))
        assertTrue(caps.isQualitySupported("FHD"))
        assertFalse(caps.isQualitySupported("4K"))
        assertFalse(caps.isQualitySupported("SD"))
    }

    @Test
    fun `hdr quality requires genuine 10-bit list`() {
        val caps = CameraCapabilities(
            isAvailable = true,
            supportedQualities = listOf("HD", "FHD", "4K"),
            supportedQualities10BitHdr = listOf("HD"),
            supports10BitHdr = true
        )
        assertTrue(caps.isQualitySupported("HD", hdr10Bit = true))
        assertFalse(caps.isQualitySupported("FHD", hdr10Bit = true)) // not in 10-bit list
        assertFalse(caps.isQualitySupported("4K", hdr10Bit = true))
    }

    @Test
    fun `hdr not supported when no 10-bit profile`() {
        val caps = CameraCapabilities(
            isAvailable = true,
            supportedQualities = listOf("HD"),
            supportedQualities10BitHdr = emptyList(),
            supports10BitHdr = false
        )
        assertFalse(caps.isQualitySupported("HD", hdr10Bit = true))
    }

    // ---- fps policy ----

    private fun fpsCaps(
        ranges: List<FpsRange>,
        maxFps: Map<String, Float> = emptyMap(),
        quality: String = "HD"
    ) = CameraCapabilities(
        isAvailable = true,
        supportedQualities = listOf(quality),
        supportedFpsRanges = ranges,
        maxFpsByQuality = maxFps
    )

    @Test
    fun `probed-empty fps ranges means no fps supported`() {
        val caps = fpsCaps(ranges = emptyList())
        assertFalse(caps.isFpsSupported(24, "HD"))
        assertFalse(caps.isFpsSupported(30, "HD"))
        assertFalse(caps.isFpsSupported(60, "HD"))
        assertNull(caps.coerceFps(30, "HD"))
    }

    @Test
    fun `exact (fps,fps) advertised preferred`() {
        val caps = fpsCaps(ranges = listOf(FpsRange(15, 30), FpsRange(30, 30)), maxFps = mapOf("HD" to 60f))
        assertEquals(FpsRange(30, 30), caps.advertisedFpsRangeFor(30, "HD"))
    }

    @Test
    fun `containing advertised range enables fps and is requested`() {
        // D8: (15,30) contains 24 and cap permits -> 24 enabled, request the containing (15,30)
        val caps = fpsCaps(ranges = listOf(FpsRange(15, 30)), maxFps = mapOf("HD" to 30f))
        assertTrue(caps.isFpsSupported(24, "HD"))
        assertEquals(FpsRange(15, 30), caps.advertisedFpsRangeFor(24, "HD"))
        assertTrue(caps.isFpsSupported(30, "HD")) // 30 is within (15,30)
        assertEquals(FpsRange(15, 30), caps.advertisedFpsRangeFor(30, "HD"))
        assertFalse(caps.isFpsSupported(60, "HD")) // no advertised range contains 60
    }

    @Test
    fun `exact (fps,fps) advertised AND per-size cap permits required`() {
        val exact = fpsCaps(ranges = listOf(FpsRange(24, 24)), maxFps = mapOf("HD" to 24f))
        assertTrue(exact.isFpsSupported(24, "HD"))
        assertEquals(FpsRange(24, 24), exact.advertisedFpsRangeFor(24, "HD"))
        // exact (24,24) but per-size cap below 24 -> not allowed
        val capped = fpsCaps(ranges = listOf(FpsRange(24, 24)), maxFps = mapOf("HD" to 20f))
        assertFalse(capped.isFpsSupported(24, "HD"))
    }

    @Test
    fun `fps not covered by exact advertised range is unsupported`() {
        val caps = fpsCaps(ranges = listOf(FpsRange(15, 15), FpsRange(30, 30)), maxFps = mapOf("HD" to 60f))
        assertFalse(caps.isFpsSupported(24, "HD")) // no (24,24)
        assertTrue(caps.isFpsSupported(30, "HD"))  // (30,30)
    }

    @Test
    fun `60fps requires an advertised range containing 60 and per-size cap`() {
        assertTrue(fpsCaps(ranges = listOf(FpsRange(60, 60)), maxFps = mapOf("HD" to 60f)).isFpsSupported(60, "HD"))
        assertFalse(fpsCaps(ranges = listOf(FpsRange(60, 60)), maxFps = mapOf("HD" to 30f)).isFpsSupported(60, "HD"))
        // D8: a containing (30,60) enables 60 when cap permits, and is requested
        assertTrue(fpsCaps(ranges = listOf(FpsRange(30, 60)), maxFps = mapOf("HD" to 60f)).isFpsSupported(60, "HD"))
        assertEquals(
            FpsRange(30, 60),
            fpsCaps(ranges = listOf(FpsRange(30, 60)), maxFps = mapOf("HD" to 60f)).advertisedFpsRangeFor(60, "HD")
        )
        assertFalse(fpsCaps(ranges = listOf(FpsRange(15, 30)), maxFps = mapOf("HD" to 60f)).isFpsSupported(60, "HD"))
    }

    @Test
    fun `unsupported quality means no fps for it`() {
        val caps = fpsCaps(ranges = listOf(FpsRange(15, 30), FpsRange(30, 30)))
        assertFalse(caps.isFpsSupported(30, "4K"))
    }

    // ---- coercion never returns unsupported ----

    @Test
    fun `coerceQuality returns supported or null`() {
        val caps = CameraCapabilities(isAvailable = true, supportedQualities = listOf("HD", "FHD"))
        assertEquals("FHD", caps.coerceQuality("FHD"))
        assertEquals("FHD", caps.coerceQuality("4K")) // no 4K; fall back to highest supported <= requested
        val resolved = caps.coerceQuality("4K")
        assertTrue(resolved == null || caps.isQualitySupported(resolved))
        assertNull(CameraCapabilities(isAvailable = true, supportedQualities = emptyList()).coerceQuality("HD"))
    }

    @Test
    fun `coerceQuality prefers lower-or-equal supported`() {
        val caps = CameraCapabilities(isAvailable = true, supportedQualities = listOf("HD", "FHD"))
        assertEquals("FHD", caps.coerceQuality("4K"))   // highest supported <= requested
        assertEquals("HD", caps.coerceQuality("SD"))    // nothing <= SD; fall back to HD/first
        assertEquals("HD", caps.coerceQuality("HD"))
    }

    @Test
    fun `coerceFps never returns value isFpsSupported says is false`() {
        val caps = fpsCaps(
            ranges = listOf(FpsRange(15, 30), FpsRange(30, 30)),
            maxFps = mapOf("HD" to 30f)
        )
        // request unsupported 60
        val clamped = caps.coerceFps(60, "HD")
        assertTrue(clamped != null)
        assertTrue(caps.isFpsSupported(clamped!!, "HD"))
        assertEquals(30, clamped)
        // nothing supported -> null, not an unsupported number
        val empty = fpsCaps(ranges = emptyList())
        assertNull(empty.coerceFps(60, "HD"))
    }

    @Test
    fun `coerceFps supported preferred returned`() {
        val caps = fpsCaps(ranges = listOf(FpsRange(24, 24), FpsRange(30, 30), FpsRange(60, 60)), maxFps = mapOf("HD" to 60f))
        assertEquals(24, caps.coerceFps(24, "HD"))
        assertEquals(60, caps.coerceFps(60, "HD"))
        assertEquals(30, caps.coerceFps(30, "HD"))
    }

    @Test
    fun `supportedFpsFor filters offered list`() {
        val caps = fpsCaps(ranges = listOf(FpsRange(24, 24), FpsRange(30, 30)), maxFps = mapOf("HD" to 30f))
        val supported = caps.supportedFpsFor("HD", candidates = OFFERED_FPS)
        assertTrue(24 in supported)
        assertTrue(30 in supported)
        assertFalse(60 in supported)
    }

    @Test
    fun `supportedFpsFor on (15,30)-only device includes 24 via containing range`() {
        val caps = fpsCaps(ranges = listOf(FpsRange(15, 30), FpsRange(30, 30)), maxFps = mapOf("HD" to 30f))
        val supported = caps.supportedFpsFor("HD", candidates = OFFERED_FPS)
        assertTrue(24 in supported)    // (15,30) contains 24
        assertTrue(30 in supported)    // (30,30)
        assertFalse(60 in supported)   // nothing contains 60
    }

    // ---- label mapping ----

    @Test
    fun `quality label mapping round trip`() {
        assertEquals(androidx.camera.video.Quality.UHD, VideoQualityLabel.toCameraXQuality("4K"))
        assertEquals(androidx.camera.video.Quality.FHD, VideoQualityLabel.toCameraXQuality("FHD"))
        assertEquals("4K", VideoQualityLabel.fromCameraXQuality(androidx.camera.video.Quality.UHD))
        assertEquals("HD", VideoQualityLabel.fromCameraXQuality(androidx.camera.video.Quality.HD))
        assertEquals(androidx.camera.video.Quality.HD, VideoQualityLabel.toCameraXQuality("nonsense"))
    }

    @Test
    fun `fpsRange covers`() {
        val r = FpsRange(15, 30)
        assertTrue(r.covers(24)); assertTrue(r.covers(15)); assertTrue(r.covers(30))
        assertFalse(r.covers(60)); assertFalse(r.covers(14))
        assertTrue(FpsRange(24, 24).isExact())
    }

    // ---- tuple validation + coercion ----

    private fun tupleCaps() = CameraCapabilities(
        isAvailable = true,
        supportedQualities = listOf("HD", "FHD", "4K"),
        supportedQualities10BitHdr = listOf("HD"),
        supports10BitHdr = true,
        supportedFpsRanges = listOf(FpsRange(24, 24), FpsRange(30, 30), FpsRange(60, 60)),
        maxFpsByQuality = mapOf("HD" to 60f, "FHD" to 30f, "4K" to 30f)
    )

    @Test
    fun `isCombinationSupported validates quality x fps x hdr tuple`() {
        val c = tupleCaps()
        assertTrue(c.isCombinationSupported("HD", 60, false))
        assertFalse(c.isCombinationSupported("4K", 60, false))   // 4K cap 30
        assertFalse(c.isCombinationSupported("4K", 30, true))    // 4K not in 10-bit list
        assertTrue(c.isCombinationSupported("HD", null, false))  // fps omitted is allowed
        assertFalse(c.isCombinationSupported(null, 30, false))
        assertFalse(c.isCombinationSupported("SD", 30, false))
    }

    @Test
    fun `coerceCombination returns requested when supported`() {
        val c = tupleCaps()
        assertEquals(CameraCombination("HD", 60, false), c.coerceCombination(CameraCombination("HD", 60, false)))
    }

    @Test
    fun `coerceCombination skips rejected tuple`() {
        val c = tupleCaps()
        val rejected = setOf(CameraCombination("HD", 60, false))
        val chosen = c.coerceCombination(CameraCombination("HD", 60, false), rejected)
        assertTrue(chosen != null)
        assertFalse(chosen!! in rejected)
        assertTrue(c.isCombinationSupported(chosen.quality, chosen.fps, chosen.hdr))
    }

    @Test
    fun `coerceCombination drops unsupported fps to supported or null`() {
        val c = tupleCaps()
        val chosen = c.coerceCombination(CameraCombination("4K", 60, false))
        assertTrue(chosen != null)
        assertTrue(c.isCombinationSupported(chosen!!.quality, chosen.fps, chosen.hdr))
        assertTrue(chosen.fps != 60) // 4K cap rejects 60, coerced away
    }

    @Test
    fun `coerceCombination never returns invalid HDR tuple for quality`() {
        val c = tupleCaps()
        val chosen = c.coerceCombination(CameraCombination("4K", 30, true))
        assertTrue(chosen != null)
        assertTrue(c.isCombinationSupported(chosen!!.quality, chosen.fps, chosen.hdr))
        assertFalse(chosen.quality == "4K" && chosen.hdr) // 4K is not in the 10-bit list
    }

    @Test
    fun `coerceCombination null when nothing supported`() {
        assertNull(CameraCapabilities(isAvailable = false).coerceCombination(CameraCombination("HD", 30, false)))
        assertNull(
            CameraCapabilities(isAvailable = true, supportedQualities = emptyList())
                .coerceCombination(CameraCombination("HD", 30, false))
        )
    }

    // ---- HDR fps ceiling (Pixel 9 / tokay freeze) ----

    private fun hdrCaps(hdrCeilingMap: Map<String, Int> = emptyMap(), ceiling: Int = 30) = CameraCapabilities(
        isAvailable = true,
        supportedQualities = listOf("HD"),
        supportedQualities10BitHdr = listOf("HD"),
        supports10BitHdr = true,
        supportedFpsRanges = listOf(FpsRange(24, 24), FpsRange(30, 30), FpsRange(60, 60)),
        maxFpsByQuality = mapOf("HD" to 60f),
        hdrMaxFpsByQuality = hdrCeilingMap,
        hdrFpsCeiling = ceiling
    )

    @Test
    fun `hdr ceiling excludes fps above it but SDR still allows`() {
        val c = hdrCaps()
        assertFalse(c.isFpsSupported(60, "HD", hdr10Bit = true))
        assertNull(c.advertisedFpsRangeFor(60, "HD", hdr10Bit = true))
        assertTrue(c.isFpsSupported(30, "HD", hdr10Bit = true))
        assertTrue(c.isFpsSupported(60, "HD", hdr10Bit = false)) // SDR unaffected
    }

    @Test
    fun `per-quality hdr ceiling from profiles overrides conservative default`() {
        val c = hdrCaps(hdrCeilingMap = mapOf("HD" to 24))
        assertEquals(24, c.hdrFpsCeilingFor("HD"))
        assertTrue(c.isFpsSupported(24, "HD", hdr10Bit = true))
        assertFalse(c.isFpsSupported(30, "HD", hdr10Bit = true))
    }

    @Test
    fun `hdr does not request range whose upper exceeds ceiling`() {
        val c = CameraCapabilities(
            isAvailable = true,
            supportedQualities = listOf("HD"),
            supportedQualities10BitHdr = listOf("HD"),
            supports10BitHdr = true,
            supportedFpsRanges = listOf(FpsRange(30, 60)),
            maxFpsByQuality = mapOf("HD" to 60f)
        )
        assertNull(c.advertisedFpsRangeFor(30, "HD", hdr10Bit = true))
        assertNull(c.advertisedFpsRangeFor(60, "HD", hdr10Bit = true))
    }

    @Test
    fun `coerceCombination clamps fps under hdr ceiling`() {
        val c = hdrCaps()
        val chosen = c.coerceCombination(CameraCombination("HD", 60, true))
        assertTrue(chosen != null)
        assertTrue(c.isCombinationSupported(chosen!!.quality, chosen.fps, chosen.hdr))
        if (chosen.hdr) assertTrue((chosen.fps ?: 0) <= 30)
    }

    @Test
    fun `over-reporting encoder profile cannot raise the conservative hdr ceiling`() {
        // Pixel 9: encoder profile says 60 but HAL rejects FPS>30 under Hlg10.
        val c = hdrCaps(hdrCeilingMap = mapOf("HD" to 60), ceiling = 30)
        assertEquals(30, c.hdrFpsCeilingFor("HD"))
        assertFalse(c.isFpsSupported(60, "HD", hdr10Bit = true))
        assertTrue(c.isFpsSupported(30, "HD", hdr10Bit = true))
    }
}
