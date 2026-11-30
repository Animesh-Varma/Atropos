package dev.animeshvarma.atropos.camera

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.animeshvarma.atropos.util.VideoExporter
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Source chunks and their merge must start video and audio together. */
@RunWith(AndroidJUnit4::class)
class ChunkStartAlignmentTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private class TestOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        fun resume() {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
    }

    private val testAssets = instrumentation.context.assets

    private fun copyAsset(name: String): File {
        val out = File(context.cacheDir, "av_$name")
        testAssets.open("saveall/$name").use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        }
        return out
    }

    private fun containerDurationMs(file: File): Long {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } finally {
            retriever.release()
        }
    }

    private fun startsUs(file: File): Pair<Long, Long>? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var video = -1
            var audio = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") -> video = i
                    mime.startsWith("audio/") -> audio = i
                }
            }
            if (video < 0 || audio < 0) return null
            extractor.selectTrack(video)
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val v = extractor.sampleTime
            extractor.unselectTrack(video)
            extractor.selectTrack(audio)
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val a = extractor.sampleTime
            return if (v >= 0 && a >= 0) v to a else null
        } finally {
            extractor.release()
        }
    }

    /** (video, audio) track span from first to last sample, in microseconds. */
    private fun trackDurationsUs(file: File): Pair<Long, Long>? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var video = -1
            var audio = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") -> video = i
                    mime.startsWith("audio/") -> audio = i
                }
            }
            if (video < 0 || audio < 0) return null
            fun span(track: Int): Long {
                extractor.selectTrack(track)
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                var first = -1L
                var last = -1L
                while (true) {
                    val size = extractor.readSampleData(java.nio.ByteBuffer.allocateDirect(1 shl 20), 0)
                    if (size < 0) break
                    val t = extractor.sampleTime
                    if (first < 0L) first = t
                    last = t
                    extractor.advance()
                }
                extractor.unselectTrack(track)
                return if (first >= 0L) last - first else 0L
            }
            return span(video) to span(audio)
        } finally {
            extractor.release()
        }
    }

    @Test
    fun sourceChunksAndMergedOutputStartTracksTogether() {
        val testPackage = instrumentation.context.packageName
        listOf(testPackage, context.packageName).forEach { pkg ->
            runCatching { instrumentation.uiAutomation.grantRuntimePermission(pkg, android.Manifest.permission.CAMERA) }
            runCatching { instrumentation.uiAutomation.grantRuntimePermission(pkg, android.Manifest.permission.RECORD_AUDIO) }
        }

        val manager = VideoBufferManager(context)
        manager.chunkDurationMs = 1_200L
        val owner = TestOwner()
        var provider: ProcessCameraProvider? = null
        instrumentation.runOnMainSync {
            owner.resume()
            provider = ProcessCameraProvider.getInstance(context).get()
            provider!!.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, manager.videoCapture)
        }

        try {
            manager.startRollingBuffer()
            Thread.sleep(3_500)
            manager.stopRecording()
            Thread.sleep(2_000)

            val sources = manager.getBufferedFiles()
            assertTrue("need chunks, got ${sources.size}", sources.size >= 2)
            sources.forEach { file ->
                val starts = startsUs(file)
                assertNotNull("no tracks in ${file.name}", starts)
                val (v, a) = starts!!
                val durations = trackDurationsUs(file)
                println("CHUNK ${file.name} startsUs v=$v a=$a durationsUs=$durations")
                android.util.Log.i("ChunkAlignment", "CHUNK ${file.name} v=$v a=$a spans=$durations")
                assertTrue("chunk ${file.name} starts: video=$v audio=$a", abs(v - a) <= 10_000L)
                assertNotNull("chunk ${file.name} has no spans", durations)
                assertTrue(
                    "chunk ${file.name} has an empty track: video=${durations!!.first} audio=${durations.second}",
                    durations.first > 0L && durations.second > 0L
                )
            }

            val output = File(context.cacheDir, "av_offset_merged.mp4")
            val latch = CountDownLatch(1)
            var error: Exception? = null
            VideoExporter.exportMergedToFile(
                context = context,
                files = sources,
                outputFile = output,
                startOffsetsMs = manager.chunkStartOffsetsMs(),
                onSuccess = { latch.countDown() },
                onError = { e -> error = e; latch.countDown() }
            )
            assertTrue("merge timed out", latch.await(60, TimeUnit.SECONDS))
            assertTrue("merge failed: ${error?.message}", error == null && output.exists())
            val starts = startsUs(output)
            assertNotNull("merged output has no tracks", starts)
            val (v, a) = starts!!
            val mergedSpans = trackDurationsUs(output)
            println("MERGED ${output.name} startsUs v=$v a=$a spansUs=$mergedSpans")
            android.util.Log.i("ChunkAlignment", "MERGED v=$v a=$a spans=$mergedSpans")

            val sourceSpans = sources.mapNotNull { trackDurationsUs(it) }
            val sumVideo = sourceSpans.sumOf { it.first }
            val sumAudio = sourceSpans.sumOf { it.second }
            val sourceContainerMs = sources.sumOf { containerDurationMs(it) }
            val mergedContainerMs = containerDurationMs(output)
            println("MERGED containerMs=$mergedContainerMs sumChunks=$sourceContainerMs spansUs=$mergedSpans")
            assertTrue("merged starts: video=$v audio=$a", abs(v - a) <= 10_000L)
            assertTrue("merged output has no spans", mergedSpans != null)
            // Every chunk, including the final partial, must be covered on both tracks.
            assertTrue(
                "merged video span ${mergedSpans!!.first} < chunk sum $sumVideo",
                mergedSpans.first >= sumVideo - 50_000L
            )
            assertTrue(
                "merged audio span ${mergedSpans.second} < chunk sum $sumAudio",
                mergedSpans.second >= sumAudio - 50_000L
            )
            // Both tracks must end together: audio longer than video would leave the
            // last frame frozen while the tail plays.
            val mergedVideoEndUs = v + mergedSpans.first
            val mergedAudioEndUs = a + mergedSpans.second
            assertTrue(
                "merged track ends differ: video=$mergedVideoEndUs audio=$mergedAudioEndUs",
                abs(mergedVideoEndUs - mergedAudioEndUs) <= 50_000L
            )
        } finally {
            manager.stopRecording()
            instrumentation.runOnMainSync { provider?.unbindAll() }
        }
    }

    @Test
    fun syntheticOffsetClipShiftsTracksAndTrimsTheAudioTail() {
        val file = copyAsset("offset_clip.mp4")
        val beforeStarts = startsUs(file)
        val beforeDurations = trackDurationsUs(file)
        assertNotNull("offset fixture has no tracks", beforeStarts)
        assertNotNull("offset fixture has no durations", beforeDurations)
        val leadUs = kotlin.math.abs(beforeStarts!!.first - beforeStarts.second)
        assertTrue(
            "fixture should have a deliberate lead, got $beforeStarts",
            leadUs >= 100_000L
        )

        val manager = VideoBufferManager(context)
        assertTrue("normalization failed", manager.normalizeChunkStart(file))

        val afterStarts = startsUs(file)!!
        val afterDurations = trackDurationsUs(file)!!
        assertTrue(
            "starts not aligned: $afterStarts",
            kotlin.math.abs(afterStarts.first - afterStarts.second) <= 10_000L
        )
        // Video is untouched; only the audio tail past the last frame is dropped.
        assertTrue(
            "video duration changed: ${beforeDurations!!.first} -> ${afterDurations.first}",
            kotlin.math.abs(beforeDurations.first - afterDurations.first) <= 50_000L
        )
        assertTrue(
            "tracks do not end together: video=${afterDurations.first} audio=${afterDurations.second}",
            kotlin.math.abs(afterDurations.first - afterDurations.second) <= 50_000L
        )
        // The trimmed amount is the lead: no audio from the middle is lost.
        assertTrue(
            "audio span should shrink by the lead only: ${beforeDurations.second} -> ${afterDurations.second}",
            kotlin.math.abs((beforeDurations.second - leadUs) - afterDurations.second) <= 50_000L
        )
    }

    @Test
    fun videoLeadingChunkShiftsAndTrimsTheVideoTail() {
        // The mirror case: video starts first and runs longer, audio joins late.
        val file = copyAsset("lead_video.mp4")
        val beforeStarts = startsUs(file)!!
        val beforeDurations = trackDurationsUs(file)!!
        val leadUs = kotlin.math.abs(beforeStarts.first - beforeStarts.second)
        assertTrue("fixture should have a deliberate lead, got $beforeStarts", leadUs >= 100_000L)
        assertTrue("fixture video should be longer: $beforeDurations", beforeDurations.first > beforeDurations.second)

        val manager = VideoBufferManager(context)
        assertTrue("normalization failed", manager.normalizeChunkStart(file))

        val afterStarts = startsUs(file)!!
        val afterDurations = trackDurationsUs(file)!!
        assertTrue(
            "starts not aligned: $afterStarts",
            kotlin.math.abs(afterStarts.first - afterStarts.second) <= 10_000L
        )
        assertTrue(
            "audio duration changed: ${beforeDurations.second} -> ${afterDurations.second}",
            kotlin.math.abs(beforeDurations.second - afterDurations.second) <= 50_000L
        )
        assertTrue(
            "video should shrink by the lead only: ${beforeDurations.first} -> ${afterDurations.first}",
            kotlin.math.abs((beforeDurations.first - leadUs) - afterDurations.first) <= 50_000L
        )
        assertTrue(
            "tracks do not end together: video=${afterDurations.first} audio=${afterDurations.second}",
            kotlin.math.abs(afterDurations.first - afterDurations.second) <= 50_000L
        )
    }

    @Test
    fun editorTrimUsesNormalizedChunksAndStartsAligned() {
        val testPackage = instrumentation.context.packageName
        listOf(testPackage, context.packageName).forEach { pkg ->
            runCatching { instrumentation.uiAutomation.grantRuntimePermission(pkg, android.Manifest.permission.CAMERA) }
            runCatching { instrumentation.uiAutomation.grantRuntimePermission(pkg, android.Manifest.permission.RECORD_AUDIO) }
        }

        val manager = VideoBufferManager(context)
        manager.chunkDurationMs = 1_200L
        val owner = TestOwner()
        var provider: ProcessCameraProvider? = null
        instrumentation.runOnMainSync {
            owner.resume()
            provider = ProcessCameraProvider.getInstance(context).get()
            provider!!.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, manager.videoCapture)
        }

        try {
            manager.startRollingBuffer()
            Thread.sleep(3_500)
            manager.stopRecording()
            Thread.sleep(2_000)
            val sources = manager.getBufferedFiles()
            assertTrue("need chunks, got ${sources.size}", sources.size >= 2)

            val latch = CountDownLatch(1)
            var error: Exception? = null
            VideoExporter.exportTrimmedVideo(
                context = context,
                files = sources,
                trimStartMs = 0L,
                trimEndMs = 2_000L,
                onSuccess = { latch.countDown() },
                onError = { e -> error = e; latch.countDown() }
            )
            assertTrue("editor export timed out", latch.await(60, TimeUnit.SECONDS))
            assertTrue("editor export failed: ${error?.message}", error == null)

            val uri = latestSnippetUri()
            assertNotNull("editor output not in MediaStore", uri)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri!!, null)
                var video = -1
                var audio = -1
                for (i in 0 until extractor.trackCount) {
                    val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    when {
                        mime.startsWith("video/") -> video = i
                        mime.startsWith("audio/") -> audio = i
                    }
                }
                assertTrue("editor output missing tracks", video >= 0 && audio >= 0)
                extractor.selectTrack(video)
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val v = extractor.sampleTime
                extractor.unselectTrack(video)
                extractor.selectTrack(audio)
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val a = extractor.sampleTime
                assertTrue("editor starts: video=$v audio=$a", abs(v - a) <= 10_000L)
            } finally {
                extractor.release()
            }
            val duration = containerDurationMs(uri!!)
            assertTrue("editor clip duration: $duration", duration in 1_500L..2_600L)
            context.contentResolver.delete(uri, null, null)
        } finally {
            manager.stopRecording()
            instrumentation.runOnMainSync { provider?.unbindAll() }
        }
    }

    private fun latestSnippetUri(): android.net.Uri? {
        val collection = android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        context.contentResolver.query(
            collection,
            arrayOf(android.provider.MediaStore.Video.Media._ID, android.provider.MediaStore.Video.Media.DISPLAY_NAME),
            "${android.provider.MediaStore.Video.Media.DISPLAY_NAME} LIKE ?",
            arrayOf("Atropos_Snippet_%"),
            "${android.provider.MediaStore.Video.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                return android.content.ContentUris.withAppendedId(collection, id)
            }
        }
        return null
    }

    private fun containerDurationMs(uri: android.net.Uri): Long {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } finally {
            retriever.release()
        }
    }
}
