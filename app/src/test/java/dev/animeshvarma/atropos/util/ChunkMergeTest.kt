package dev.animeshvarma.atropos.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChunkMergeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun file(name: String): File = File(temp.root, name).apply { writeText("x") }

    @Test
    fun `single chunk merges whole with its duration`() {
        val f = file("a.mp4")
        val plan = ChunkMerge.planFull(listOf(ChunkMerge.Chunk(f, 180_000L)))!!
        assertEquals(1, plan.clips.size)
        assertEquals(0L, plan.clips[0].startMs)
        assertEquals(180_000L, plan.clips[0].endMs)
        assertEquals(180_000L, plan.totalDurationMs)
        assertEquals(listOf(180_000L), ChunkMerge.cumulativeBoundariesMs(plan))
    }

    @Test
    fun `multiple chunks keep order and sum durations`() {
        val a = file("a.mp4"); val b = file("b.mp4"); val c = file("c.mp4")
        val plan = ChunkMerge.planFull(
            listOf(
                ChunkMerge.Chunk(a, 180_000L),
                ChunkMerge.Chunk(b, 180_000L),
                ChunkMerge.Chunk(c, 40_000L)
            )
        )!!
        assertEquals(listOf(a, b, c), plan.clips.map { it.file })
        assertEquals(400_000L, plan.totalDurationMs)
        assertTrue(plan.clips.all { it.startMs == 0L }) // whole chunks, no clipping
    }

    @Test
    fun `boundaries are contiguous with no gaps or overlaps`() {
        val durations = listOf(180_000L, 180_000L, 40_000L)
        val chunks = durations.mapIndexed { i, d -> ChunkMerge.Chunk(file("$i.mp4"), d) }
        val plan = ChunkMerge.planFull(chunks)!!
        val boundaries = ChunkMerge.cumulativeBoundariesMs(plan)

        // each boundary advances exactly by that clip's duration (continuity)
        var previous = 0L
        plan.clips.forEachIndexed { i, clip ->
            assertTrue(clip.durationMs > 0L)
            assertEquals(previous + clip.durationMs, boundaries[i]) // advances by exactly this chunk
            previous = boundaries[i]
        }
        assertEquals(plan.totalDurationMs, boundaries.last())
    }

    @Test
    fun `failure path deletes only partial output and retains sources`() {
        val a = file("a.mp4"); val b = file("b.mp4")
        val partial = File(temp.root, "partial.mp4").apply { writeText("partial") }
        val result = ChunkMerge.handleExportFailure(partial, listOf(a, b), RuntimeException("stitch failed"))
        assertFalse(partial.exists())
        assertTrue(a.exists())
        assertTrue(b.exists())
        assertTrue(result.sourcesRetained)
        assertEquals("stitch failed", result.error.message)
    }

    @Test
    fun `duration check rejects a truncated merge`() {
        val plan = ChunkMerge.planFull(listOf(ChunkMerge.Chunk(file("a.mp4"), 180_000L)))!!
        assertTrue(ChunkMerge.durationMatches(plan, 180_400L))
        assertFalse(ChunkMerge.durationMatches(plan, 120_000L))
    }

    @Test
    fun `nothing to merge yields null`() {
        assertNull(ChunkMerge.planFull(emptyList()))
        assertNull(ChunkMerge.planFull(listOf(ChunkMerge.Chunk(file("a.mp4"), 0L))))
    }

    @Test
    fun `capture offsets remove real overlap`() {
        val a = file("a.mp4"); val b = file("b.mp4"); val c = file("c.mp4")
        val plan = ChunkMerge.planFull(
            listOf(
                ChunkMerge.Chunk(a, 1200L, startWallMs = 0L),
                ChunkMerge.Chunk(b, 1500L, startWallMs = 1000L),
                ChunkMerge.Chunk(c, 1200L, startWallMs = 2400L)
            )
        )!!
        // overlaps: (0+1200-1000)=200, (1000+1500-2400)=100, last none
        assertEquals(1000L, plan.clips[0].endMs)
        assertEquals(1400L, plan.clips[1].endMs)
        assertEquals(1200L, plan.clips[2].endMs)
        assertEquals(3600L, plan.totalDurationMs)
        assertEquals(3900L, plan.sourceTotalDurationMs)
        assertEquals(300L, plan.overlapRemovedMs)
    }

    @Test
    fun `chunks are ordered by capture start when offsets are present`() {
        val a = file("a.mp4"); val b = file("b.mp4")
        val plan = ChunkMerge.planFull(
            listOf(
                ChunkMerge.Chunk(b, 1000L, startWallMs = 1000L),
                ChunkMerge.Chunk(a, 1000L, startWallMs = 0L)
            )
        )!!
        assertEquals(listOf(a, b), plan.clips.map { it.file })
        assertEquals(2000L, plan.totalDurationMs)
    }

    @Test
    fun `start trims shift each clip and shrink the planned total`() {
        val a = file("a.mp4"); val b = file("b.mp4")
        val plan = ChunkMerge.planFull(
            listOf(
                ChunkMerge.Chunk(a, 180_000L),
                ChunkMerge.Chunk(b, 180_000L)
            )
        )!!
        val trimmed = ChunkMerge.applyStartTrims(plan, mapOf(a to 190L, b to 225L))

        assertEquals(190L, trimmed.clips[0].startMs)
        assertEquals(180_000L, trimmed.clips[0].endMs)
        assertEquals(225L, trimmed.clips[1].startMs)
        assertEquals(180_000L, trimmed.clips[1].endMs)
        assertEquals(180_000L - 190L, trimmed.clips[0].durationMs)
        assertEquals(180_000L - 225L, trimmed.clips[1].durationMs)
        assertEquals(359_585L, trimmed.totalDurationMs)
        assertEquals(360_000L, trimmed.sourceTotalDurationMs)
    }

    @Test
    fun `zero start trims leave the plan untouched`() {
        val f = file("a.mp4")
        val plan = ChunkMerge.planFull(listOf(ChunkMerge.Chunk(f, 1200L)))!!
        val trimmed = ChunkMerge.applyStartTrims(plan, mapOf(f to 0L))
        assertEquals(0L, trimmed.clips[0].startMs)
        assertEquals(1200L, trimmed.totalDurationMs)
    }

    @Test
    fun `a trim larger than the clip clamps to leave one millisecond`() {
        val f = file("a.mp4")
        val plan = ChunkMerge.planFull(listOf(ChunkMerge.Chunk(f, 1200L)))!!
        val trimmed = ChunkMerge.applyStartTrims(plan, mapOf(f to 5_000L))
        assertEquals(1199L, trimmed.clips[0].startMs)
        assertEquals(1L, trimmed.totalDurationMs)
    }

    @Test
    fun `start trims compose with capture-offset overlap removal`() {
        val a = file("a.mp4"); val b = file("b.mp4")
        val plan = ChunkMerge.planFull(
            listOf(
                ChunkMerge.Chunk(a, 1200L, startWallMs = 0L),
                ChunkMerge.Chunk(b, 1200L, startWallMs = 1100L)
            )
        )!!
        assertEquals(1100L, plan.clips[0].endMs) // 100ms overlap removed
        val trimmed = ChunkMerge.applyStartTrims(plan, mapOf(a to 90L, b to 60L))
        assertEquals(90L, trimmed.clips[0].startMs)
        assertEquals(1100L, trimmed.clips[0].endMs)
        assertEquals(60L, trimmed.clips[1].startMs)
        assertEquals(1200L, trimmed.clips[1].endMs)
        assertEquals(2_150L, trimmed.totalDurationMs)
    }
}
