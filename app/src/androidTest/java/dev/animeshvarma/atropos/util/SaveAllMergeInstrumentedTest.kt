package dev.animeshvarma.atropos.util

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Real-media tests for Save All, on device/emulator (`connectedDebugAndroidTest`).
 * Transformer needs the Android media stack, so this is instrumentation rather
 * than Robolectric.
 *
 * Seven bundled clips with deliberate, known capture-start overlaps. The test is
 * plan-sensitive: bypassing `ChunkMerge.planFull` yields the full source sum
 * (~9.3s) and fails the tight duration window (planned ~8.3s).
 */
@RunWith(AndroidJUnit4::class)
class SaveAllMergeInstrumentedTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val testAssets = instrumentation.context.assets

    // Seven clips; capture starts deliberately overlap the previous chunk.
    private val startsMs = longArrayOf(0, 1000, 2400, 3300, 4700, 5900, 7100)
    private val assetNames = (1..7).map { "clip_$it.mp4" }

    private fun copyAsset(name: String): File {
        val out = File(context.cacheDir, "saveall_test_$name")
        testAssets.open("saveall/$name").use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        }
        return out
    }

    private fun durationMs(file: File): Long {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            return retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
        } finally {
            retriever.release()
        }
    }

    private fun decodeToEnd(file: File) {
        val player = MediaPlayer()
        val latch = CountDownLatch(1)
        try {
            player.setDataSource(file.absolutePath)
            player.setVolume(0f, 0f)
            player.setOnCompletionListener { latch.countDown() }
            player.setOnErrorListener { _, _, _ -> latch.countDown(); true }
            player.prepare()
            player.start()
            assertTrue("media did not play to completion", latch.await(45, TimeUnit.SECONDS))
        } finally {
            player.release()
        }
    }

    private fun sampleTimesUs(file: File, mimePrefix: String): LongArray {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true
            } ?: throw AssertionError("no $mimePrefix track in merged output")
            extractor.selectTrack(track)
            val times = ArrayList<Long>()
            val buffer = java.nio.ByteBuffer.allocateDirect(1 shl 20)
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                times.add(extractor.sampleTime)
                extractor.advance()
            }
            assertTrue("no $mimePrefix samples", times.isNotEmpty())
            return times.toLongArray()
        } finally {
            extractor.release()
        }
    }

    /** Planned clipped total from actual durations and known capture starts. */
    private fun expectedTotalMs(durations: List<Long>): Long {
        var total = 0L
        durations.forEachIndexed { i, d ->
            val end = if (i < durations.lastIndex) {
                val overlap = maxOf(0L, startsMs[i] + d - startsMs[i + 1])
                d - overlap
            } else d
            total += end
        }
        return total
    }

    @Test
    fun sevenClipsWithOverlapMergeToPlannedDurationWithPerJoinSync() {
        val files = assetNames.map { copyAsset(it) }
        val durations = files.map { durationMs(it) }
        assertTrue("asset durations unreadable", durations.all { it > 0 })

        val plannedTotal = expectedTotalMs(durations)
        val sourceTotal = durations.sum()
        // Deliberate overlaps: well under the raw sum, and near the nominal 8.3s.
        assertTrue("fixtures do not overlap", sourceTotal - plannedTotal >= 700)
        assertTrue("planned total unexpected: $plannedTotal", plannedTotal in 8_000..8_600)

        val output = File(context.cacheDir, "saveall_merged_overlap_test.mp4")
        if (output.exists()) output.delete()

        val latch = CountDownLatch(1)
        var error: Exception? = null
        VideoExporter.exportMergedToFile(
            context = context,
            files = files,
            outputFile = output,
            startOffsetsMs = files.zip(startsMs.toList()).associate { (file, start) -> file.name to start },
            onSuccess = { latch.countDown() },
            onError = { e -> error = e; latch.countDown() }
        )
        assertTrue("merge timed out", latch.await(60, TimeUnit.SECONDS))
        assertNull("merge failed: ${error?.message}", error)
        assertNotNull(output)
        assertTrue(output.exists() && output.length() > 0)

        val mergedMs = durationMs(output)
        // Tight window: bypassing the plan would produce ~sourceTotal (9.3s).
        assertTrue(
            "merged $mergedMs ms should be within 150ms of planned $plannedTotal ms (source $sourceTotal)",
            abs(mergedMs - plannedTotal) <= 150
        )

        decodeToEnd(output)

        val videoTimes = sampleTimesUs(output, "video/")
        val audioTimes = sampleTimesUs(output, "audio/")

        // Timestamps never regress (monotonic, allowing equal granularity at joins).
        videoTimes.toList().zipWithNext { a, b -> assertTrue("video time regressed $a->$b", b >= a) }
        audioTimes.toList().zipWithNext { a, b -> assertTrue("audio time regressed $a->$b", b >= a) }

        // Per-join A/V drift: six joins, each under 50ms.
        val boundariesMs = ArrayList<Long>()
        var acc = 0L
        durations.forEachIndexed { i, d ->
            acc += if (i < durations.lastIndex) {
                d - maxOf(0L, startsMs[i] + d - startsMs[i + 1])
            } else d
            if (i < durations.lastIndex) boundariesMs.add(acc)
        }
        assertEquals(6, boundariesMs.size)
        boundariesMs.forEachIndexed { i, boundaryMs ->
            val boundaryUs = boundaryMs * 1_000
            val v = videoTimes.lastOrNull { it <= boundaryUs }
            val a = audioTimes.lastOrNull { it <= boundaryUs }
            assertNotNull("no video sample before join $i", v)
            assertNotNull("no audio sample before join $i", a)
            val driftUs = abs(v!! - a!!)
            assertTrue("join $i drift ${driftUs}us >= 50ms", driftUs <= 50_000)
        }

        // Sources survive a successful merge (D3).
        assertEquals(7, files.count { it.exists() })
    }

    @Test
    fun corruptClipFailsLoudlyAndKeepsSources() {
        val good = copyAsset("clip_1.mp4")
        val corrupt = File(context.cacheDir, "saveall_corrupt.mp4").apply {
            writeBytes(ByteArray(2048) { 0x5A })
        }
        val output = File(context.cacheDir, "saveall_failed_test.mp4")
        if (output.exists()) output.delete()

        val latch = CountDownLatch(1)
        var error: Exception? = null
        VideoExporter.exportMergedToFile(
            context = context,
            files = listOf(good, corrupt),
            outputFile = output,
            onSuccess = { latch.countDown() },
            onError = { e -> error = e; latch.countDown() }
        )

        assertTrue("failure not surfaced", latch.await(30, TimeUnit.SECONDS))
        assertNotNull("expected an error for a corrupt clip", error)
        assertFalse("partial output should not exist", output.exists())
        assertTrue("source chunks must survive failure", good.exists() && corrupt.exists())
    }

    @Test
    fun fourWholeChunksMergeToOneFileWithPlannedDuration() {
        val files = (1..4).map { copyAsset("clip_$it.mp4") }
        val durations = files.map { durationMs(it) }
        val planned = durations.sum()
        val output = File(context.cacheDir, "saveall_four_chunk_test.mp4")
        if (output.exists()) output.delete()

        val latch = CountDownLatch(1)
        var error: Exception? = null
        VideoExporter.exportMergedToFile(
            context = context,
            files = files,
            outputFile = output,
            onSuccess = { latch.countDown() },
            onError = { e -> error = e; latch.countDown() }
        )
        assertTrue("merge timed out", latch.await(60, TimeUnit.SECONDS))
        assertNull("4-chunk merge failed: ${error?.message}", error)
        assertTrue(output.exists() && output.length() > 0)
        val merged = durationMs(output)
        assertTrue("merged $merged ms vs planned $planned ms", abs(merged - planned) <= 150)
        decodeToEnd(output)
        val videoTimes = sampleTimesUs(output, "video/")
        val audioTimes = sampleTimesUs(output, "audio/")
        videoTimes.toList().zipWithNext { a, b -> assertTrue("video regressed", b >= a) }
        audioTimes.toList().zipWithNext { a, b -> assertTrue("audio regressed", b >= a) }
    }

    @Test
    fun stalledTransformerCancelsDeletesPartialAndKeepsSources() {
        val files = listOf(copyAsset("clip_1.mp4"), copyAsset("clip_2.mp4"))
        val output = File(context.cacheDir, "saveall_stall_test.mp4")
        if (output.exists()) output.delete()

        val oldStall = VideoExporter.stallExportForTest
        val oldStallMs = VideoExporter.exportStallTimeoutMs
        val oldAbsoluteMs = VideoExporter.exportAbsoluteTimeoutMs
        val oldPollMs = VideoExporter.exportWatchdogPollMs
        VideoExporter.stallExportForTest = true
        VideoExporter.exportStallTimeoutMs = 300L
        VideoExporter.exportAbsoluteTimeoutMs = 2_000L
        VideoExporter.exportWatchdogPollMs = 50L

        val cancelReasons = mutableListOf<ExportTimeoutReason>()
        VideoExporter.transformerCancelHook = { cancelReasons.add(it) }

        try {
            val latch = CountDownLatch(1)
            var error: Exception? = null
            VideoExporter.exportMergedToFile(
                context = context,
                files = files,
                outputFile = output,
                onSuccess = { latch.countDown() },
                onError = { e -> error = e; latch.countDown() }
            )
            assertTrue("stalled export did not report", latch.await(10, TimeUnit.SECONDS))
            assertNotNull("expected a stall error", error)
            assertTrue(
                "unexpected error: ${error?.message}",
                error!!.message?.contains("stall", ignoreCase = true) == true
            )
            assertFalse("partial output should be deleted", output.exists())
            assertTrue("sources must survive", files.all { it.exists() })
            assertTrue("watchdog did not cancel the Transformer", cancelReasons.isNotEmpty())
            assertTrue(
                "unexpected cancel reason: $cancelReasons",
                cancelReasons.contains(ExportTimeoutReason.STALL)
            )
        } finally {
            VideoExporter.transformerCancelHook = null
            VideoExporter.stallExportForTest = oldStall
            VideoExporter.exportStallTimeoutMs = oldStallMs
            VideoExporter.exportAbsoluteTimeoutMs = oldAbsoluteMs
            VideoExporter.exportWatchdogPollMs = oldPollMs
        }
    }
}
