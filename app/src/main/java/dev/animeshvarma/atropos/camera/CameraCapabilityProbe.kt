package dev.animeshvarma.atropos.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaRecorder
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.DynamicRange
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapabilities

/**
 * Reads `android.hardware.camera2.CameraCharacteristics` for the selected
 * camera and folds it into a [CameraCapabilities] snapshot.
 *
 * Every read is defensive: a missing key, a null stream map, or a throwing
 * CameraX query degrades to "unknown / not supported" rather than propagating.
 * [CameraCapabilities.isAvailable] is false when the `CameraCharacteristics`
 * could not be read at all. This runs before binding and must never itself
 * crash the camera pipeline.
 */
@OptIn(ExperimentalCamera2Interop::class)
object CameraCapabilityProbe {

    fun probe(cameraInfo: CameraInfo): CameraCapabilities {
        val characteristics: CameraCharacteristics? = runCatching {
            Camera2CameraInfo.extractCameraCharacteristics(cameraInfo)
        }.getOrNull()

        val cameraId: String? = runCatching {
            Camera2CameraInfo.from(cameraInfo).cameraId
        }.getOrNull()

        val lensFacing: Int? = readCharacteristic(characteristics, CameraCharacteristics.LENS_FACING)

        val streamMap: StreamConfigurationMap? =
            readCharacteristic(characteristics, CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

        // --- Frame-rate ranges (CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ---
        val aeRangesFromCamera2: List<FpsRange> =
            readCharacteristic(characteristics, CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.map { FpsRange(it.lower, it.upper) }.orEmpty()
        val aeRanges: List<FpsRange> = aeRangesFromCamera2.ifEmpty {
            runCatching { cameraInfo.supportedFrameRateRanges.map { FpsRange(it.lower, it.upper) } }
                .getOrDefault(emptyList())
        }

        // --- Video output sizes (SCALER_STREAM_CONFIGURATION_MAP) ---
        val sizesForRecorder: List<Size> = runCatching {
            streamMap?.getOutputSizes(MediaRecorder::class.java)?.toList()
        }.getOrNull().orEmpty()
        val sizesPrivate: List<Size> = runCatching {
            streamMap?.getOutputSizes(ImageFormat.PRIVATE)?.toList()
        }.getOrNull().orEmpty()
        val videoSizes: List<ImageSize> = (sizesForRecorder + sizesPrivate).distinct()
            .map { ImageSize(it.width, it.height) }

        // --- CameraX video capabilities for this camera ---
        val videoCapabilities: VideoCapabilities? = runCatching {
            Recorder.getVideoCapabilities(cameraInfo)
        }.getOrNull()

        val sdrQualities: List<Quality> = runCatching {
            videoCapabilities?.getSupportedQualities(DynamicRange.SDR)
        }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: runCatching { QualitySelector.getSupportedQualities(cameraInfo) }.getOrDefault(emptyList())

        val supportedLabels: List<String> = sdrQualities
            .mapNotNull { VideoQualityLabel.fromCameraXQuality(it) }
            .distinct()
            .sortedBy { VideoQualityLabel.rankOf(it) }

        // --- 10-bit HDR dynamic range support (genuine 10-bit profiles only) ---
        val cameraXHdrRanges: Set<DynamicRange> = runCatching {
            videoCapabilities?.supportedDynamicRanges
        }.getOrNull().orEmpty()
        val tenBitRanges: List<DynamicRange> = cameraXHdrRanges.filter { it.is10BitHdr }

        // Only qualities CameraX reports for a real 10-bit range; NO SDR fallback.
        val supportedLabels10Bit: List<String> = tenBitRanges
            .flatMap { range -> runCatching { videoCapabilities?.getSupportedQualities(range) }.getOrNull().orEmpty() }
            .mapNotNull { VideoQualityLabel.fromCameraXQuality(it) }
            .distinct()
            .sortedBy { VideoQualityLabel.rankOf(it) }

        // Only claim 10-bit HDR if CameraX exposes a real 10-bit range with at least one supported quality.
        val supports10BitHdr: Boolean = supportedLabels10Bit.isNotEmpty()

        // Per-quality 10-bit HDR fps ceiling from encoder profiles where exposed (D: HDR fps cap).
        val hdrMaxFpsByQuality: Map<String, Int> = buildMap {
            for (label in supportedLabels10Bit) {
                val quality = VideoQualityLabel.toCameraXQuality(label)
                var best: Int? = null
                for (range in tenBitRanges) {
                    val fps = runCatching {
                        videoCapabilities?.getProfiles(quality, range)?.defaultVideoProfile?.frameRate
                    }.getOrNull()
                    if (fps != null && fps > 0) best = best?.let { maxOf(it, fps) } ?: fps
                }
                if (best != null) put(label, best!!)
            }
        }

        // --- Concrete resolution CameraX resolves per quality ---
        val qualityResolutions: Map<String, ImageSize> = buildMap {
            for (quality in Quality.getSortedQualities()) {
                val label = VideoQualityLabel.fromCameraXQuality(quality) ?: continue
                val size = runCatching { QualitySelector.getResolution(cameraInfo, quality) }.getOrNull()
                    ?: runCatching {
                        videoCapabilities?.let { QualitySelector.getQualityToResolutionMap(it, DynamicRange.SDR)?.get(quality) }
                    }.getOrNull()
                if (size != null) put(label, ImageSize(size.width, size.height))
            }
        }

        // --- Per-size max fps (getOutputMinFrameDuration) for each resolved quality ---
        val maxFpsByQuality: Map<String, Float> = buildMap {
            for ((label, size) in qualityResolutions) {
                maxFpsForSize(streamMap, Size(size.width, size.height))?.let { put(label, it) }
            }
        }

        // --- Stabilization ---
        val oisModes: IntArray =
            readCharacteristic(characteristics, CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                .orEmptyIntArray()
        val supportsOis = oisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)

        val videoStabModes: IntArray =
            readCharacteristic(characteristics, CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                .orEmptyIntArray()
        val supportsVideoStabilization = videoStabModes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)

        // Characteristics must be readable at all for anything to be considered available.
        val isAvailable = characteristics != null && streamMap != null

        return CameraCapabilities(
            isAvailable = isAvailable,
            cameraId = cameraId,
            lensFacing = lensFacing,
            supportedQualities = supportedLabels,
            supportedQualities10BitHdr = supportedLabels10Bit,
            supportedVideoSizes = videoSizes,
            supportedFpsRanges = aeRanges,
            maxFpsByQuality = maxFpsByQuality,
            qualityResolutions = qualityResolutions,
            supports10BitHdr = supports10BitHdr && isAvailable,
            hdrMaxFpsByQuality = if (isAvailable) hdrMaxFpsByQuality else emptyMap(),
            supportsOis = supportsOis && isAvailable,
            supportsVideoStabilization = supportsVideoStabilization && isAvailable
        )
    }

    /** Every `CameraCharacteristics.get(...)` goes through here, inside `runCatching`. */
    private fun <T> readCharacteristic(
        characteristics: CameraCharacteristics?,
        key: CameraCharacteristics.Key<T>?
    ): T? = try {
        if (characteristics == null || key == null) null else characteristics.get(key)
    } catch (t: Throwable) {
        null
    }

    /**
     * Maximum fps for a given output size, from `getOutputMinFrameDuration`.
     * `minFrameDuration` is in nanoseconds; fps = 1e9 / ns. A reported duration
     * of 0 (unknown) yields null so callers can fall back to the AE ranges.
     */
    private fun maxFpsForSize(streamMap: StreamConfigurationMap?, size: Size): Float? {
        if (streamMap == null) return null
        var bestMinNs: Long? = null
        for (format in FORMATS_TO_PROBE) {
            val minNs = runCatching { streamMap.getOutputMinFrameDuration(format, size) }.getOrDefault(0L)
            if (minNs > 0L) {
                bestMinNs = bestMinNs?.let { minOf(it, minNs) } ?: minNs
            }
        }
        val minNs = bestMinNs ?: return null
        return (NS_PER_SECOND.toDouble() / minNs.toDouble()).toFloat()
    }

    private fun IntArray?.orEmptyIntArray(): IntArray = this ?: IntArray(0)

    private const val NS_PER_SECOND: Long = 1_000_000_000L

    private val FORMATS_TO_PROBE = intArrayOf(
        ImageFormat.PRIVATE,
        ImageFormat.YUV_420_888,
        ImageFormat.JPEG
    )
}
