package dev.animeshvarma.atropos.util

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File

/**
 * What the export paths need from one buffered chunk.
 *
 * [audioLeadMs] is `videoStart - audioStart` as the container presents them, so
 * it is positive when audio starts first. CameraX anchors both tracks to the
 * earliest sample, so the later track's start is stored as an edit-list offset.
 * Usually audio leads video (positive): the first ~190-225ms is audio-only, and
 * clipping there drops the audio recorded before the first frame. Some software
 * encoders start video first (negative, seen on the x86_64 CI emulator, up to
 * ~110ms): there is no audio before the first frame, so nothing must be trimmed
 * - clipping at the audio start there would discard picture and leave a hole.
 */
internal data class ChunkProbe(
    val durationMs: Long,
    val audioLeadMs: Long
)

/** Reads both tracks' first sample times with per-track selection and returns the gap. */
internal fun probeChunk(file: File): ChunkProbe? {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(file.absolutePath)
        var videoTrack = -1
        var audioTrack = -1
        var maxDurationUs = 0L
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME)
            when {
                mime?.startsWith("video/") == true -> videoTrack = i
                mime?.startsWith("audio/") == true -> audioTrack = i
            }
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                maxDurationUs = maxOf(maxDurationUs, format.getLong(MediaFormat.KEY_DURATION))
            }
        }
        val audioLeadUs = if (videoTrack >= 0 && audioTrack >= 0) {
            val videoStart = firstSampleUs(extractor, videoTrack)
            val audioStart = firstSampleUs(extractor, audioTrack)
            if (videoStart >= 0L && audioStart >= 0L) videoStart - audioStart else 0L
        } else 0L
        val durationMs = maxDurationUs / 1000L
        if (durationMs <= 0L) return null
        return ChunkProbe(durationMs, audioLeadUs / 1000L)
    } catch (e: Exception) {
        return null
    } finally {
        runCatching { extractor.release() }
    }
}

/**
 * Measurement is per track: leave no other track selected, or `sampleTime`
 * reports the earliest sample across all selected ones and a late audio start
 * reads as zero.
 */
private fun firstSampleUs(extractor: MediaExtractor, track: Int): Long {
    for (i in 0 until extractor.trackCount) extractor.unselectTrack(i)
    extractor.selectTrack(track)
    extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
    return extractor.sampleTime
}
