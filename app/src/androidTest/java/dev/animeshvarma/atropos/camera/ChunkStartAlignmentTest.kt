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

/**
 * The capture path must leave chunks exactly as CameraX wrote them, and the
 * export paths must start both tracks at zero by clipping the audio that leads
 * the first video frame. No remux happens on finalize.
 */
@RunWith(AndroidJUnit4::class)
class ChunkStartAlignmentTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private val testAssets = instrumentation.context.assets

    private fun copyAsset(name: String): File {
        val out = File(context.cacheDir, "av_$name")
        testAssets.open("saveall/$name").use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        }
        return out
    }

    private class TestOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        fun resume() {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
    }

    private fun grantPermissions() {
        val testPackage = instrumentation.context.packageName
        listOf(testPackage, context.packageName).forEach { pkg ->
            runCatching { instrumentation.uiAutomation.grantRuntimePermission(pkg, android.Manifest.permission.CAMERA) }
            runCatching { instrumentation.uiAutomation.grantRuntimePermission(pkg, android.Manifest.permission.RECORD_AUDIO) }
        }
    }

    /** Records three short chunks and stops. */
    private fun recordChunks(chunkDurationMs: Long = 1_200L): Pair<VideoBufferManager, List<File>> {
        grantPermissions()
        val manager = VideoBufferManager(context)
        manager.chunkDurationMs = chunkDurationMs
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
        } catch (e: Exception) {
            instrumentation.runOnMainSync { provider?.unbindAll() }
            throw e
        }
        // The provider stays bound for the caller; each test unbinds in its finally.
        boundProvider = provider
        return manager to manager.getBufferedFiles()
    }

    private var boundProvider: ProcessCameraProvider? = null

    private fun unbind() {
        instrumentation.runOnMainSync { boundProvider?.unbindAll() }
        boundProvider = null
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
            return if (v >= 0 || a >= 0) v to a else null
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

    private fun chunkStartMs(file: File): Long? =
        Regex("chunk_(\\d+)\\.mp4").find(file.name)?.groupValues?.get(1)?.toLongOrNull()

    /** Nominal interval from the container's own frame rate / sample rate. */
    private fun formatInt(file: File, video: Boolean, key: String): Int? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                val matches = if (video) mime.startsWith("video/") else mime.startsWith("audio/")
                if (matches && format.containsKey(key)) return format.getInteger(key)
            }
        } catch (e: Exception) {
            return null
        } finally {
            extractor.release()
        }
        return null
    }

    private fun formatInt(uri: android.net.Uri, video: Boolean, key: String): Int? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                val matches = if (video) mime.startsWith("video/") else mime.startsWith("audio/")
                if (matches && format.containsKey(key)) return format.getInteger(key)
            }
        } catch (e: Exception) {
            return null
        } finally {
            extractor.release()
        }
        return null
    }

    private fun videoFrameUs(file: File): Long = videoFrameUs(formatInt(file, true, MediaFormat.KEY_FRAME_RATE))
    private fun videoFrameUs(uri: android.net.Uri): Long = videoFrameUs(formatInt(uri, true, MediaFormat.KEY_FRAME_RATE))
    private fun videoFrameUs(rate: Int?): Long = rate?.takeIf { it > 0 }?.let { 1_000_000L / it } ?: 33_333L

    private fun audioFrameUs(file: File): Long = audioFrameUs(formatInt(file, false, MediaFormat.KEY_SAMPLE_RATE))
    private fun audioFrameUs(uri: android.net.Uri): Long = audioFrameUs(formatInt(uri, false, MediaFormat.KEY_SAMPLE_RATE))
    private fun audioFrameUs(rate: Int?): Long = rate?.takeIf { it > 0 }?.let { 1_024_000_000L / it } ?: 23_220L

    /**
     * The exported audio may only start where the source audio starts: zero when
     * audio leads (it is clipped), or the source's own offset when video leads.
     */
    private fun expectedAudioStartUs(sourceChunk: File): Long {
        val starts = startsUs(sourceChunk) ?: return 0L
        return maxOf(0L, starts.second - starts.first)
    }

    @Test
    fun capturePathLeavesChunksUntouchedAndMergedOutputStartsTogether() {
        val chunkDurationMs = 1_200L
        val (manager, sources) = recordChunks(chunkDurationMs)
        try {
            assertTrue("need chunks, got ${sources.size}", sources.size >= 2)
            assertTrue(
                "normalization temp left behind: ${sources.map { it.name }}",
                sources.none { it.name.contains("_norm") }
            )

            // Capture gap: consecutive chunk names must be ~chunkDuration apart, not chunkDuration + remux.
            val startsWall = sources.mapNotNull { chunkStartMs(it) }
            assertTrue("chunk names should carry timestamps, got ${sources.map { it.name }}", startsWall.size == sources.size)
            startsWall.zipWithNext().forEach { (a, b) ->
                val delta = b - a
                android.util.Log.i("ChunkAlignment", "GAP ${delta}ms (chunk ${chunkDurationMs}ms)")
                assertTrue(
                    "gap between chunks ${b - a}ms for a ${chunkDurationMs}ms chunk (remux still on the capture path?)",
                    delta in chunkDurationMs..(chunkDurationMs + 1_500L)
                )
            }

            sources.forEach { file ->
                val starts = startsUs(file)
                assertNotNull("no tracks in ${file.name}", starts)
                val durations = trackDurationsUs(file)
                android.util.Log.i(
                    "ChunkAlignment",
                    "CHUNK ${file.name} starts=$starts spans=$durations"
                )
                assertNotNull("chunk ${file.name} has no spans", durations)
                assertTrue(
                    "chunk ${file.name} has an empty track: video=${durations!!.first} audio=${durations.second}",
                    durations.first > 0L && durations.second > 0L
                )
            }

            val output = File(context.cacheDir, "no_remux_merged.mp4")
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
            val (rawV, rawA) = starts!!
            // Negative timestamps are encoder priming trimmed by the edit list; the
            // presented start is zero. One AAC frame of rounding is the floor here.
            val v = maxOf(0L, rawV)
            val a = maxOf(0L, rawA)
            val mergedSpans = trackDurationsUs(output)
            val expectedAudio = expectedAudioStartUs(sources.first())
            val vFrame = videoFrameUs(output)
            val aFrame = audioFrameUs(output)
            android.util.Log.i(
                "ChunkAlignment",
                "MERGED raw=(v=$rawV a=$rawA) presented=(v=$v a=$a) expectedAudio=$expectedAudio " +
                    "frames=(v=$vFrame a=$aFrame) spans=$mergedSpans"
            )
            assertTrue("merged video start $v exceeds one frame $vFrame", v <= vFrame + 2_000L)
            assertTrue(
                "merged audio start $a, expected $expectedAudio (one audio frame $aFrame)",
                abs(a - expectedAudio) <= aFrame + 2_000L
            )

            // Video content is unchanged by the trim; only the audio head is dropped.
            val sourceSpans = sources.mapNotNull { trackDurationsUs(it) }
            val sumVideo = sourceSpans.sumOf { it.first }
            assertTrue("merged output has no spans", mergedSpans != null)
            assertTrue(
                "merged video span ${mergedSpans!!.first} < chunk sum $sumVideo",
                mergedSpans.first >= sumVideo - 50_000L
            )
        } finally {
            manager.stopRecording()
            unbind()
        }
    }

    @Test
    fun singleChunkExportStartsBothTracksAtZero() {
        val (manager, sources) = recordChunks()
        try {
            assertTrue("need a chunk", sources.isNotEmpty())
            val output = File(context.cacheDir, "no_remux_single.mp4")
            val latch = CountDownLatch(1)
            var error: Exception? = null
            VideoExporter.exportMergedToFile(
                context = context,
                files = listOf(sources.first()),
                outputFile = output,
                startOffsetsMs = manager.chunkStartOffsetsMs(),
                onSuccess = { latch.countDown() },
                onError = { e -> error = e; latch.countDown() }
            )
            assertTrue("export timed out", latch.await(60, TimeUnit.SECONDS))
            assertTrue("export failed: ${error?.message}", error == null && output.exists())

            val starts = startsUs(output)
            assertNotNull("single export has no tracks", starts)
            val v = maxOf(0L, starts!!.first)
            val a = maxOf(0L, starts.second)
            val expectedAudio = expectedAudioStartUs(sources.first())
            val vFrame = videoFrameUs(output)
            val aFrame = audioFrameUs(output)
            android.util.Log.i(
                "ChunkAlignment",
                "SINGLE raw=$starts presented=(v=$v a=$a) expectedAudio=$expectedAudio frames=(v=$vFrame a=$aFrame)"
            )
            assertTrue("single video start $v exceeds one frame $vFrame", v <= vFrame + 2_000L)
            assertTrue(
                "single audio start $a, expected $expectedAudio (one audio frame $aFrame)",
                abs(a - expectedAudio) <= aFrame + 2_000L
            )
        } finally {
            manager.stopRecording()
            unbind()
        }
    }

    @Test
    fun editorTrimStartsBothTracksAtZero() {
        val (manager, sources) = recordChunks()
        try {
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
                val pv = maxOf(0L, v)
                val pa = maxOf(0L, a)
                val expectedAudio = expectedAudioStartUs(sources.first())
                val vFrame = videoFrameUs(uri!!)
                val aFrame = audioFrameUs(uri!!)
                android.util.Log.i(
                    "ChunkAlignment",
                    "EDITOR raw=(v=$v a=$a) presented=(v=$pv a=$pa) expectedAudio=$expectedAudio " +
                        "frames=(v=$vFrame a=$aFrame)"
                )
                assertTrue("editor video start $pv exceeds one frame $vFrame", pv <= vFrame + 2_000L)
                assertTrue(
                    "editor audio start $pa, expected $expectedAudio (one audio frame $aFrame)",
                    abs(pa - expectedAudio) <= aFrame + 2_000L
                )
            } finally {
                extractor.release()
            }
            val duration = containerDurationMs(uri!!)
            assertTrue("editor clip duration: $duration", duration in 1_400L..2_600L)
            context.contentResolver.delete(uri, null, null)
        } finally {
            manager.stopRecording()
            unbind()
        }
    }

    @Test
    fun videoLeadingChunkKeepsPictureAndJoinsAudioLate() {
        val file = copyAsset("video_lead.mp4")
        val sourceStarts = startsUs(file)
        assertNotNull("fixture has no tracks", sourceStarts)
        assertTrue(
            "fixture should start video first: $sourceStarts",
            sourceStarts!!.second > sourceStarts.first
        )
        val expectedAudio = sourceStarts.second - sourceStarts.first
        val sourceSpans = trackDurationsUs(file)!!

        val output = File(context.cacheDir, "no_remux_video_lead.mp4")
        val latch = CountDownLatch(1)
        var error: Exception? = null
        VideoExporter.exportMergedToFile(
            context = context,
            files = listOf(file),
            outputFile = output,
            onSuccess = { latch.countDown() },
            onError = { e -> error = e; latch.countDown() }
        )
        assertTrue("export timed out", latch.await(60, TimeUnit.SECONDS))
        assertTrue("export failed: ${error?.message}", error == null && output.exists())

        val starts = startsUs(output)
        assertNotNull("export has no tracks", starts)
        val v = maxOf(0L, starts!!.first)
        val a = maxOf(0L, starts.second)
        val vFrame = videoFrameUs(output)
        val aFrame = audioFrameUs(output)
        val spans = trackDurationsUs(output)!!
        android.util.Log.i(
            "ChunkAlignment",
            "VIDEO_LEAD source=$sourceStarts expectedAudio=$expectedAudio presented=(v=$v a=$a) " +
                "frames=(v=$vFrame a=$aFrame) spans=$spans"
        )
        assertTrue("video start $v exceeds one frame $vFrame", v <= vFrame + 2_000L)
        assertTrue(
            "audio start $a, expected $expectedAudio (one audio frame $aFrame)",
            abs(a - expectedAudio) <= aFrame + 2_000L
        )
        assertTrue(
            "video head was dropped: ${sourceSpans.first} -> ${spans.first}",
            spans.first >= sourceSpans.first - 50_000L
        )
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
