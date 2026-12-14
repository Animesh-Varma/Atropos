package dev.animeshvarma.atropos.util

import java.io.File
import kotlin.math.abs

/**
 * Plan for turning the rolling buffer's 3-minute chunks into one continuous
 * file: chunks are included in order, overlap at the tail and any audio-only
 * lead at the head are trimmed, and the expected duration is the sum of the
 * planned spans. Trimming stays on keyframes, so no frames are dropped at
 * chunk boundaries.
 */
internal object ChunkMerge {

    /**
     * A chunk with its capture start (elapsed-realtime ms). Offsets are recorded
     * by `VideoBufferManager` when each recording starts, so overlap between
     * chunks is computed from real start times and durations, not assumed.
     */
    data class Chunk(val file: File, val durationMs: Long, val startWallMs: Long? = null)

    /** A whole chunk included in the merge. */
    data class Clip(val file: File, val startMs: Long, val endMs: Long) {
        val durationMs: Long get() = endMs - startMs
    }

    data class Plan(
        val clips: List<Clip>,
        val totalDurationMs: Long,
        val sourceTotalDurationMs: Long = totalDurationMs
    ) {
        val overlapRemovedMs: Long get() = sourceTotalDurationMs - totalDurationMs
    }

    data class ExportFailure(val error: Throwable, val sourcesRetained: Boolean)

    /**
     * Full merge plan, or null when there is nothing valid to merge.
     *
     * Chunks are ordered by capture start when offsets are known. Each chunk
     * except the last is clipped at its end by the overlap with the next chunk's
     * capture start: `overlap = start_i + duration_i - start_{i+1}` (>=0). This
     * removes duplicate boundary media if the recorder restarts and re-delivers
     * frames, instead of assuming the chunks are contiguous.
     */
    fun planFull(chunks: List<Chunk>): Plan? {
        if (chunks.isEmpty()) return null
        if (chunks.any { it.durationMs <= 0L }) return null

        val ordered = if (chunks.all { it.startWallMs != null }) {
            chunks.sortedBy { it.startWallMs }
        } else {
            chunks
        }

        val clips = mutableListOf<Clip>()
        var total = 0L
        val sourceTotal = ordered.sumOf { it.durationMs }

        ordered.forEachIndexed { index, chunk ->
            var end = chunk.durationMs
            val start = chunk.startWallMs
            val nextStart = ordered.getOrNull(index + 1)?.startWallMs
            if (index < ordered.lastIndex && start != null && nextStart != null) {
                val overlap = maxOf(0L, start + chunk.durationMs - nextStart)
                end = maxOf(0L, chunk.durationMs - overlap)
            }
            if (end <= 0L) return null
            clips += Clip(chunk.file, 0L, end)
            total += end
        }

        return Plan(clips = clips, totalDurationMs = total, sourceTotalDurationMs = sourceTotal)
    }

    /** Cumulative end offsets; `boundaries.last() == totalDurationMs`, each clip contiguous. */
    fun cumulativeBoundariesMs(plan: Plan): List<Long> {
        var acc = 0L
        return plan.clips.map { clip ->
            acc += clip.durationMs
            acc
        }
    }

    /**
     * Move each clip's start to its track-alignment offset, dropping the media
     * presented before the later track starts (the audio head CameraX anchors to
     * the earliest sample). The clips' ends and the source durations are unchanged;
     * the plan's total shrinks by the applied trims so the export duration check
     * still holds.
     */
    fun applyStartTrims(plan: Plan, startTrimMsByFile: Map<File, Long>): Plan {
        if (startTrimMsByFile.values.all { it <= 0L }) return plan
        val clips = plan.clips.map { clip ->
            val trim = (startTrimMsByFile[clip.file] ?: 0L)
                .coerceIn(0L, maxOf(0L, clip.endMs - 1L))
            clip.copy(startMs = trim)
        }
        return plan.copy(clips = clips, totalDurationMs = clips.sumOf { it.durationMs })
    }

    /** True when the merged file's duration matches the plan within [toleranceMs]. */
    fun durationMatches(plan: Plan, actualDurationMs: Long, toleranceMs: Long = 1_000L): Boolean =
        abs(actualDurationMs - plan.totalDurationMs) <= toleranceMs

    /**
     * Failure path (D3): delete only the partial output, never the source
     * chunks. Returns whether the sources are still intact.
     */
    fun handleExportFailure(partialOutput: File?, sources: List<File>, error: Throwable): ExportFailure {
        if (partialOutput != null && partialOutput.exists()) {
            partialOutput.delete()
        }
        return ExportFailure(error, sourcesRetained = sources.all { it.exists() })
    }
}
