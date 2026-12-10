package dev.animeshvarma.atropos.camera

import androidx.camera.video.Quality

/**
 * User-facing resolution labels. These are app-level labels; the actual
 * `androidx.camera.video.Quality` mapping and per-device support are resolved
 * against `CameraCharacteristics` at runtime.
 */
object VideoQualityLabel {
    const val SD = "SD"
    const val HD = "HD"
    const val FHD = "FHD"
    const val UHD_4K = "4K"

    /** Resolution labels, lowest to highest. */
    val ORDERED: List<String> = listOf(SD, HD, FHD, UHD_4K)

    /** Maps an app label to a CameraX `Quality`. Unknown labels fall back to HD. */
    fun toCameraXQuality(label: String): Quality = when (label) {
        UHD_4K -> Quality.UHD
        FHD -> Quality.FHD
        SD -> Quality.SD
        else -> Quality.HD
    }

    /** Maps a CameraX `Quality` back to an app label, or null if not representable. */
    fun fromCameraXQuality(quality: Quality): String? = when (quality) {
        Quality.SD -> SD
        Quality.HD -> HD
        Quality.FHD -> FHD
        Quality.UHD -> UHD_4K
        else -> null
    }

    fun rankOf(label: String): Int =
        ORDERED.indexOf(label).let { if (it < 0) 0 else it }
}

/** FPS values offered by the UI. Support is decided per resolution/fps combination. */
val OFFERED_FPS: List<Int> = listOf(24, 30, 60)

/** Android-free integer range, e.g. a `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` entry. */
data class FpsRange(val lower: Int, val upper: Int) {
    fun covers(value: Int): Boolean = lower <= value && value <= upper
    fun isExact(): Boolean = lower == upper
}

/** Android-free pixel size. */
data class ImageSize(val width: Int, val height: Int)

/**
 * A quality + fps + HDR selection. `fps == null` means "no fps preference;
 * omit `CONTROL_AE_TARGET_FPS_RANGE` and let the camera choose". Binding is
 * decided on [quality] alone; fps/HDR/OIS are preferences.
 */
data class CameraCombination(val quality: String?, val fps: Int?, val hdr: Boolean) {
    companion object {
        val DEFAULT = CameraCombination(VideoQualityLabel.HD, 30, false)
    }
}

/**
 * Snapshot of what the selected camera can actually do, probed from
 * `android.hardware.camera2.CameraCharacteristics`. All fields are best-effort;
 * anything that cannot be read is left empty/false. A probed-but-empty value
 * means "not supported", not "supported". [isAvailable] is false when the
 * characteristics could not be read at all, in which case nothing is supported.
 */
data class CameraCapabilities(
    val isAvailable: Boolean = false,
    val cameraId: String? = null,
    val lensFacing: Int? = null,
    /** App resolution labels supported for SDR video, lowest to highest. */
    val supportedQualities: List<String> = emptyList(),
    /** App resolution labels supported for 10-bit HDR video, lowest to highest. */
    val supportedQualities10BitHdr: List<String> = emptyList(),
    /** Video output sizes advertised for `MediaRecorder`, unfiltered. */
    val supportedVideoSizes: List<ImageSize> = emptyList(),
    /** Raw `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES`. */
    val supportedFpsRanges: List<FpsRange> = emptyList(),
    /** Best-effort maximum fps per app resolution label from `getOutputMinFrameDuration`. */
    val maxFpsByQuality: Map<String, Float> = emptyMap(),
    /** CameraX-resolved concrete size per app resolution label. */
    val qualityResolutions: Map<String, ImageSize> = emptyMap(),
    /** True only if a genuine 10-bit HDR profile/range is advertised. */
    val supports10BitHdr: Boolean = false,
    /** Per-quality max fps for 10-bit HDR, from encoder profiles when exposed (D: HDR fps ceiling). */
    val hdrMaxFpsByQuality: Map<String, Int> = emptyMap(),
    /** Conservative HDR fps ceiling when the device does not expose a per-dynamic-range rate. */
    val hdrFpsCeiling: Int = DEFAULT_HDR_FPS_CEILING,
    /** `LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION` contains ON. */
    val supportsOis: Boolean = false,
    /** `CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES` contains ON. */
    val supportsVideoStabilization: Boolean = false
) {

    fun supportedQualities(hdr10Bit: Boolean = false): List<String> =
        if (hdr10Bit) supportedQualities10BitHdr else supportedQualities

    /**
     * Whether the given app resolution label can be bound on this camera.
     * Not available -> false. Probed-but-empty -> false. Nothing is permissively
     * allowed; only a label explicitly in the supported list passes.
     */
    fun isQualitySupported(label: String, hdr10Bit: Boolean = false): Boolean {
        if (!isAvailable) return false
        if (hdr10Bit && !supports10BitHdr) return false
        val list = supportedQualities(hdr10Bit)
        if (list.isEmpty()) return false
        return label in list
    }

    /**
     * The advertised fps range to request for [fps] at [qualityLabel], or null
     * if [fps] is not supported (DECISIONS.md D8: an fps option means "at least
     * this rate"). Prefer an exact `(fps,fps)`; otherwise accept any advertised
     * `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` entry that contains [fps], when
     * the per-size max-fps cap from `getOutputMinFrameDuration` permits it, and
     * return that containing range so it is requested (e.g. `(15,30)` for a 24
     * fps chip). Not available / probed-empty -> null.
     */
    fun advertisedFpsRangeFor(fps: Int, qualityLabel: String, hdr10Bit: Boolean = false): FpsRange? {
        if (fps <= 0) return null
        if (!isAvailable) return null
        if (!isQualitySupported(qualityLabel, hdr10Bit)) return null
        // per-size cap must permit fps
        val cap = maxFpsByQuality[qualityLabel]
        if (cap != null && cap + FPS_EPSILON < fps.toFloat()) return null

        val ceiling = if (hdr10Bit) {
            val hdrCeiling = hdrFpsCeilingFor(qualityLabel)
            if (fps > hdrCeiling) return null
            hdrCeiling
        } else null
        // Filter ranges by the HDR ceiling before ranking, so a wider rejected
        // range cannot beat a narrower valid one.
        val ranges = if (ceiling != null) {
            supportedFpsRanges.filter { it.upper <= ceiling }
        } else {
            supportedFpsRanges
        }

        val chosen = ranges.firstOrNull { it.lower == fps && it.upper == fps }
            ?: ranges
                .filter { it.lower <= fps && fps <= it.upper }
                .minWithOrNull(compareBy({ it.upper - it.lower }, { -it.lower }))
            ?: return null

        return chosen
    }

    /**
     * Max fps 10-bit HDR supports for [qualityLabel]. Encoder profiles can
     * over-report (Pixel 9 reports 60 while the vendor HAL rejects
     * `FPS RANGE: LargerThan 30, Hlg10`), so the conservative [hdrFpsCeiling]
     * is a hard cap; a per-quality profile may only lower it.
     */
    fun hdrFpsCeilingFor(qualityLabel: String): Int {
        val derived = hdrMaxFpsByQuality[qualityLabel] ?: hdrFpsCeiling
        return minOf(derived, hdrFpsCeiling)
    }

    /** Whether [fps] can be combined with [qualityLabel]. Implies a supported advertised range exists. */
    fun isFpsSupported(fps: Int, qualityLabel: String, hdr10Bit: Boolean = false): Boolean =
        advertisedFpsRangeFor(fps, qualityLabel, hdr10Bit) != null

    /** Offered fps values that are supported for the given resolution. */
    fun supportedFpsFor(
        qualityLabel: String,
        hdr10Bit: Boolean = false,
        candidates: List<Int> = OFFERED_FPS
    ): List<Int> = candidates.filter { isFpsSupported(it, qualityLabel, hdr10Bit) }

    /**
     * Best supported app resolution label. Returns null if [preferred] is not
     * supported and no supported alternative exists; never returns an
     * unsupported value.
     */
    fun coerceQuality(preferred: String, hdr10Bit: Boolean = false): String? {
        if (!isAvailable) return null
        val supported = supportedQualities(hdr10Bit)
        if (supported.isEmpty()) return null
        if (preferred in supported) return preferred
        // Prefer keeping a lower/equal quality the user already has...
        VideoQualityLabel.ORDERED
            .filter { it in supported }
            .lastOrNull { VideoQualityLabel.rankOf(it) <= VideoQualityLabel.rankOf(preferred) }
            ?.let { return it }
        // ...then HD, then anything reported.
        supported.firstOrNull { it == VideoQualityLabel.HD }?.let { return it }
        return supported.first()
    }

    /**
     * Best supported fps for [qualityLabel] given a requested [preferred].
     * Returns null if nothing is supported; otherwise a value
     * `isFpsSupported(...)` says is true. Never returns an unsupported value.
     */
    fun coerceFps(preferred: Int, qualityLabel: String, hdr10Bit: Boolean = false): Int? {
        if (!isAvailable) return null
        if (isFpsSupported(preferred, qualityLabel, hdr10Bit)) return preferred

        val supported = supportedFpsFor(qualityLabel, hdr10Bit)
        if (supported.isEmpty()) return null
        // Highest supported not exceeding the request...
        supported.filter { it <= preferred }.maxOrNull()?.let { return it }
        // ...otherwise the lowest supported above it.
        return supported.minOrNull()
    }

    /**
     * Whether the *tuple* quality x fps x HDR is supported. Quality must be
     * supported under [hdr]; when [fps] is non-null the exact fps must be
     * supported for that quality+hdr. `fps == null` is always allowed (no AE
     * request; camera chooses).
     */
    fun isCombinationSupported(quality: String?, fps: Int?, hdr: Boolean): Boolean {
        if (quality == null) return false
        if (!isQualitySupported(quality, hdr)) return false
        if (fps != null && !isFpsSupported(fps, quality, hdr)) return false
        return true
    }

    /**
     * Closest supported, non-[rejected] combination to [preferred]. Quality
     * preference is nearest to the requested label (higher on tie); HDR
     * preferred then SDR; fps preference is requested fps, then 30, then any
     * supported fps, then `null` (omit AE). Returns null only if nothing is
     * supported. Never returns an unsupported or rejected combination.
     */
    fun coerceCombination(
        preferred: CameraCombination,
        rejected: Set<CameraCombination> = emptySet()
    ): CameraCombination? {
        if (!isAvailable) return null
        val requestedRank = VideoQualityLabel.rankOf(preferred.quality ?: "")
        val hdrOrder = if (preferred.hdr) listOf(true, false) else listOf(false)
        for (hdr in hdrOrder) {
            val qualities = supportedQualities(hdr).sortedWith(
                compareBy(
                    { kotlin.math.abs(VideoQualityLabel.rankOf(it) - requestedRank) },
                    { -VideoQualityLabel.rankOf(it) }
                )
            )
            for (quality in qualities) {
                val fpsCandidates = buildList<Int?> {
                    preferred.fps?.let { add(it) }
                    if (VideoQualityLabel.rankOf(quality) >= 0) add(30)
                    addAll(supportedFpsFor(quality, hdr).sortedDescending())
                    add(null)
                }.distinct()
                for (fps in fpsCandidates) {
                    if (fps != null && !isFpsSupported(fps, quality, hdr)) continue
                    val combo = CameraCombination(quality, fps, hdr)
                    if (combo !in rejected) return combo
                }
            }
        }
        return null
    }

    companion object {
        /** Tolerance for fractional hardware rates (e.g. 29.97) when checking fps. */
        const val FPS_EPSILON: Float = 0.5f

        /** Conservative 10-bit HDR fps ceiling until the device proves otherwise. */
        const val DEFAULT_HDR_FPS_CEILING: Int = 30

        /** Capabilities before the camera has been probed. Nothing is supported. */
        val UNKNOWN: CameraCapabilities = CameraCapabilities()
    }
}
