package dev.animeshvarma.atropos.util

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal fun exportTimeoutMessage(
    reason: ExportTimeoutReason,
    stalledMs: Long,
    absoluteMs: Long,
    operation: String = "Export"
): String = when (reason) {
    ExportTimeoutReason.STALL ->
        "$operation stalled: no output growth for ${stalledMs}ms. Raw chunks kept."
    ExportTimeoutReason.ABSOLUTE_CEILING ->
        "$operation took longer than the ${absoluteMs / 60_000}-minute limit. Raw chunks kept."
}

object VideoExporter {

    private const val TAG = "AtroposExporter"
    private const val MERGE_DURATION_TOLERANCE_MS = 150L
    /** Cancel only after this long with no output-file growth. */
    internal var exportStallTimeoutMs: Long = 30_000L
    /** Absolute ceiling, far above any observed full-buffer export. */
    internal var exportAbsoluteTimeoutMs: Long = 30 * 60_000L
    internal var exportWatchdogPollMs: Long = 2_000L
    /** Test seam: skip starting the Transformer so the watchdog path can be exercised. */
    internal var stallExportForTest: Boolean = false
    /** Test seam: observe that the watchdog actually cancelled the Transformer. */
    internal var transformerCancelHook: ((ExportTimeoutReason) -> Unit)? = null

    /**
     * Editor/Cut path: trim and stitch the chunks that overlap
     * [trimStartMs]..[trimEndMs] into one file.
     */
    @OptIn(UnstableApi::class)
    fun exportTrimmedVideo(
        context: Context,
        files: List<File>,
        trimStartMs: Long,
        trimEndMs: Long,
        onSuccess: () -> Unit,
        onError: (Exception) -> Unit
    ) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val mediaItemsToExport = mutableListOf<EditedMediaItem>()
                var currentGlobalTimeMs = 0L

                // 1. Math Phase: Figure out which chunks need trimming based on the global slider
                for (file in files) {
                    val probe = probeChunk(file)
                    val durationMs = probe?.durationMs ?: 0L
                    // Trim only audio that precedes the first frame; when video
                    // starts first there is nothing to drop and the audio joins late.
                    val audioLeadMs = maxOf(0L, probe?.audioLeadMs ?: 0L)

                    val fileGlobalStart = currentGlobalTimeMs
                    val fileGlobalEnd = currentGlobalTimeMs + durationMs

                    // Check if this chunk overlaps with our requested cut range. The
                    // start also skips the audio CameraX anchored before the first frame.
                    val selectedStartMs = maxOf(0L, trimStartMs - fileGlobalStart)
                    // Only drop the audio-only head; a selection that already
                    // starts on picture keeps its own start.
                    val localStartMs = maxOf(selectedStartMs, audioLeadMs)
                    val localEndMs = minOf(durationMs, trimEndMs - fileGlobalStart)
                    if (trimEndMs > fileGlobalStart && trimStartMs < fileGlobalEnd && localEndMs > localStartMs) {
                        val clippingConfig = MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(localStartMs)
                            .setEndPositionMs(localEndMs)
                            .build()

                        val mediaItem = MediaItem.Builder()
                            .setUri(Uri.fromFile(file))
                            .setClippingConfiguration(clippingConfig)
                            .build()

                        mediaItemsToExport.add(EditedMediaItem.Builder(mediaItem).build())
                    }

                    currentGlobalTimeMs += durationMs
                    if (currentGlobalTimeMs >= trimEndMs) break // Stop processing chunks if we passed the cut
                }

                if (mediaItemsToExport.isEmpty()) {
                    withContext(Dispatchers.Main) { onError(Exception("No valid video data in the selected range.")) }
                    return@launch
                }

                val outputFile = newOutputFile(context, "Atropos_Final")
                withContext(Dispatchers.Main) {
                    startExport(
                        context = context,
                        items = mediaItemsToExport,
                        outputFile = outputFile,
                        displayName = "Atropos_Snippet_${System.currentTimeMillis()}.mp4",
                        sourceFiles = files,
                        onSuccess = onSuccess,
                        onError = onError
                    )
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onError(e) }
            }
        }
    }

    /**
     * "Save All" path: merge every buffered chunk into one continuous file via
     * the same Media3 Transformer composition the Editor uses. Uses
     * `ChunkMerge.planFull` to clip each chunk to its planned range, forces an
     * audio track so joins stay aligned, and validates the produced duration
     * against the plan before saving.
     */
    @OptIn(UnstableApi::class)
    fun exportMergedVideo(
        context: Context,
        files: List<File>,
        startOffsetsMs: Map<String, Long> = emptyMap(),
        onSuccess: () -> Unit,
        onError: (Exception) -> Unit
    ) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val export = buildMerge(context, files, startOffsetsMs)
                if (export == null) {
                    Log.w(TAG, "Save All: no valid chunks to merge (files=${files.size})")
                    withContext(Dispatchers.Main) { onError(Exception("No valid buffered chunks to merge.")) }
                    return@launch
                }
                Log.i(
                    TAG,
                    "Save All: merging ${export.plan.clips.size} chunks, planned ${export.plan.totalDurationMs}ms, " +
                        "removed ${export.plan.overlapRemovedMs}ms (overlap + start trim)"
                )
                withContext(Dispatchers.Main) {
                    startExport(
                        context = context,
                        items = export.items,
                        outputFile = export.outputFile,
                        displayName = "Atropos_Recording_${System.currentTimeMillis()}.mp4",
                        sourceFiles = files,
                        plan = export.plan,
                        transmux = true,
                        saveToGallery = true,
                        onSuccess = onSuccess,
                        onError = onError
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Save All failed: ${e.javaClass.simpleName}: ${e.message}", e)
                withContext(Dispatchers.Main) { onError(e) }
            }
        }
    }

    /** Test/instrumentation seam: merge to a caller-provided file, no gallery write. */
    @OptIn(UnstableApi::class)
    internal fun exportMergedToFile(
        context: Context,
        files: List<File>,
        outputFile: File,
        startOffsetsMs: Map<String, Long> = emptyMap(),
        onSuccess: (File) -> Unit,
        onError: (Exception) -> Unit
    ) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val export = buildMerge(context, files, startOffsetsMs, outputFile)
                if (export == null) {
                    withContext(Dispatchers.Main) { onError(Exception("No valid buffered chunks to merge.")) }
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    startExport(
                        context = context,
                        items = export.items,
                        outputFile = export.outputFile,
                        displayName = null,
                        sourceFiles = files,
                        plan = export.plan,
                        transmux = true,
                        saveToGallery = false,
                        onSuccess = { onSuccess(export.outputFile) },
                        onError = onError
                    )
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onError(e) }
            }
        }
    }

    private data class MergeExport(
        val items: List<EditedMediaItem>,
        val plan: ChunkMerge.Plan,
        val outputFile: File
    )

    @OptIn(UnstableApi::class)
    private fun buildMerge(
        context: Context,
        files: List<File>,
        startOffsetsMs: Map<String, Long> = emptyMap(),
        outputFile: File = newOutputFile(context, "Atropos_Merged")
    ): MergeExport? {
        // Fail loudly if any chunk cannot be read, rather than silently dropping it.
        val probes = files.map { file ->
            val probe = probeChunk(file)
            if (probe == null || probe.durationMs <= 0L) {
                Log.w(TAG, "Save All: unreadable duration for ${file.name}")
                return null
            }
            file to probe
        }
        val chunks = probes.map { (file, probe) ->
            ChunkMerge.Chunk(file, probe.durationMs, startOffsetsMs[file.name])
        }
        val plan = ChunkMerge.planFull(chunks) ?: run {
            Log.w(TAG, "Save All: plan rejected ${chunks.size} chunks (durations=${chunks.map { it.durationMs }})")
            return null
        }
        // Start each clip where the later track starts, so the exported file opens
        // on picture instead of the audio CameraX anchored ahead of it. A negative
        // lead (video first) trims nothing: there is no audio head to drop.
        val aligned = ChunkMerge.applyStartTrims(
            plan,
            probes.associate { (file, probe) -> file to maxOf(0L, probe.audioLeadMs) }
        )
        val durationByFile = probes.associate { (file, probe) -> file to probe.durationMs }
        val items = aligned.clips.map { clip ->
            val sourceDuration = durationByFile[clip.file] ?: clip.endMs
            val builder = MediaItem.Builder().setUri(Uri.fromFile(clip.file))
            // Only clip when the plan actually removes something. Whole chunks stay
            // whole so the transmux path is used (clipping forces a re-encode).
            if (clip.startMs > 0L || clip.endMs < sourceDuration - 1L) {
                builder.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(clip.startMs)
                        .setEndPositionMs(clip.endMs)
                        .build()
                )
            }
            EditedMediaItem.Builder(builder.build()).build()
        }
        return MergeExport(items, aligned, outputFile)
    }

    private fun durationMsOf(file: File): Long? = try {
        // MediaMetadataRetriever can report a container duration shorter than the
        // longest track (observed on a final partial chunk, audio 180ms longer).
        // Take the maximum per-track duration so the plan covers every sample.
        val extractor = MediaExtractor()
        var maxDurationUs = 0L
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    maxDurationUs = maxOf(maxDurationUs, format.getLong(MediaFormat.KEY_DURATION))
                }
            }
        } finally {
            extractor.release()
        }
        if (maxDurationUs > 0L) {
            maxDurationUs / 1000L
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            } finally {
                retriever.release()
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun newOutputFile(context: Context, prefix: String): File {
        val outputDir = File(context.cacheDir, "exports").apply { mkdirs() }
        return File(outputDir, "${prefix}_${System.currentTimeMillis()}.mp4")
    }

    /**
     * Shared Transformer phase for both paths. Runs on the main thread
     * (Transformer requires it). On failure only the partial output is removed;
     * source chunks are never deleted (D3). When [plan] is supplied the output
     * duration must match it within [MERGE_DURATION_TOLERANCE_MS].
     */
    @OptIn(UnstableApi::class)
    private fun startExport(
        context: Context,
        items: List<EditedMediaItem>,
        outputFile: File,
        displayName: String?,
        sourceFiles: List<File>,
        plan: ChunkMerge.Plan? = null,
        transmux: Boolean = false,
        saveToGallery: Boolean = true,
        onSuccess: () -> Unit,
        onError: (Exception) -> Unit
    ) {
        runExport(
            context, items, outputFile, displayName, sourceFiles, plan,
            transmux, forceAudioTrack = false, saveToGallery,
            onSuccess = onSuccess,
            onError = { error ->
                if (transmux) {
                    // Heterogeneous clips can fail muxing; fall back to a re-encode once,
                    // forcing an audio track so joins stay aligned.
                    Log.w(TAG, "Transmux failed; retrying with re-encode: ${error.javaClass.simpleName}: ${error.message}", error)
                    runExport(
                        context, items, outputFile, displayName, sourceFiles, plan,
                        transmux = false, forceAudioTrack = true, saveToGallery,
                        onSuccess = onSuccess, onError = onError
                    )
                } else {
                    onError(error)
                }
            }
        )
    }

    @OptIn(UnstableApi::class)
    private fun runExport(
        context: Context,
        items: List<EditedMediaItem>,
        outputFile: File,
        displayName: String?,
        sourceFiles: List<File>,
        plan: ChunkMerge.Plan?,
        transmux: Boolean,
        forceAudioTrack: Boolean,
        saveToGallery: Boolean,
        onSuccess: () -> Unit,
        onError: (Exception) -> Unit
    ) {
        if (outputFile.exists()) outputFile.delete()
        val composition = buildComposition(items, transmux, forceAudioTrack)
        val transformer = Transformer.Builder(context).build()
        val settled = AtomicBoolean(false)
        val operation = exportOperation(plan, displayName)
        val tracker = ExportProgressTracker(exportStallTimeoutMs, exportAbsoluteTimeoutMs)
        val watchdog = launchExportWatchdog(
            transformer, outputFile, sourceFiles, items.size, transmux,
            settled, tracker, operation, onError
        )
        transformer.addListener(
            exportListener(
                context, outputFile, displayName, sourceFiles, plan, saveToGallery,
                transmux, settled, watchdog, onSuccess, onError
            )
        )
        startTransformer(transformer, composition, outputFile)
    }

    @OptIn(UnstableApi::class)
    private fun buildComposition(
        items: List<EditedMediaItem>,
        transmux: Boolean,
        forceAudioTrack: Boolean
    ): Composition {
        val builder = Composition.Builder(listOf(EditedMediaItemSequence(items)))
        if (transmux) {
            // Same-codec chunks: preserve audio/video timestamps instead of re-encoding,
            // which was dropping ~40-90ms of audio at each join.
            builder.setTransmuxAudio(true)
            builder.setTransmuxVideo(true)
        }
        if (forceAudioTrack) builder.experimentalSetForceAudioTrack(true)
        return builder.build()
    }

    private fun exportOperation(plan: ChunkMerge.Plan?, displayName: String?): String = when {
        plan != null -> "Save All"
        displayName?.startsWith("Atropos_Snippet") == true -> "Save Snippet"
        else -> "Export"
    }

    @OptIn(UnstableApi::class)
    private fun launchExportWatchdog(
        transformer: Transformer,
        outputFile: File,
        sourceFiles: List<File>,
        itemCount: Int,
        transmux: Boolean,
        settled: AtomicBoolean,
        tracker: ExportProgressTracker,
        operation: String,
        onError: (Exception) -> Unit
    ) = CoroutineScope(Dispatchers.Main).launch {
        tracker.start(SystemClock.elapsedRealtime())
        while (!settled.get()) {
            delay(exportWatchdogPollMs)
            if (settled.get()) break
            val size = if (outputFile.exists()) outputFile.length() else 0L
            val now = SystemClock.elapsedRealtime()
            val reason = tracker.onSample(now, size) ?: continue
            if (settled.compareAndSet(false, true)) {
                val message = exportTimeoutMessage(
                    reason,
                    tracker.stalledForMs(now),
                    exportAbsoluteTimeoutMs,
                    operation
                )
                Log.w(
                    TAG,
                    "Save All export timeout ($reason): $message " +
                        "(items=$itemCount, transmux=$transmux, elapsed=${now}ms)"
                )
                cancelExport(transformer, reason)
                ChunkMerge.handleExportFailure(outputFile, sourceFiles, TimeoutException(message))
                onError(TimeoutException(message))
            }
            break
        }
    }

    @OptIn(UnstableApi::class)
    private fun exportListener(
        context: Context,
        outputFile: File,
        displayName: String?,
        sourceFiles: List<File>,
        plan: ChunkMerge.Plan?,
        saveToGallery: Boolean,
        transmux: Boolean,
        settled: AtomicBoolean,
        watchdog: Job,
        onSuccess: () -> Unit,
        onError: (Exception) -> Unit
    ): Transformer.Listener = object : Transformer.Listener {
        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
            if (!settled.compareAndSet(false, true)) return
            watchdog.cancel()
            CoroutineScope(Dispatchers.IO).launch {
                finalizeExport(
                    context, outputFile, displayName, sourceFiles, plan,
                    saveToGallery, onSuccess, onError
                )
            }
        }

        override fun onError(
            composition: Composition,
            exportResult: ExportResult,
            exportException: ExportException
        ) {
            if (!settled.compareAndSet(false, true)) return
            watchdog.cancel()
            Log.w(
                TAG,
                "Save All export failed (transmux=$transmux): " +
                    "${exportException.javaClass.simpleName}: ${exportException.message}",
                exportException
            )
            ChunkMerge.handleExportFailure(outputFile, sourceFiles, exportException)
            onError(exportException)
        }
    }

    private suspend fun finalizeExport(
        context: Context,
        outputFile: File,
        displayName: String?,
        sourceFiles: List<File>,
        plan: ChunkMerge.Plan?,
        saveToGallery: Boolean,
        onSuccess: () -> Unit,
        onError: (Exception) -> Unit
    ) {
        try {
            if (plan != null) validateDuration(plan, outputFile)
            if (saveToGallery) saveToGallery(context, outputFile, displayName ?: "Atropos_Recording.mp4")
            withContext(Dispatchers.Main) { onSuccess() }
        } catch (e: Exception) {
            Log.w(TAG, "Save All finalize failed: ${e.javaClass.simpleName}: ${e.message}", e)
            ChunkMerge.handleExportFailure(outputFile, sourceFiles, e)
            withContext(Dispatchers.Main) { onError(e) }
        }
    }

    private fun validateDuration(plan: ChunkMerge.Plan, outputFile: File) {
        val actual = durationMsOf(outputFile)
        if (actual == null || !ChunkMerge.durationMatches(plan, actual, MERGE_DURATION_TOLERANCE_MS)) {
            Log.w(
                TAG,
                "Save All duration mismatch: planned ${plan.totalDurationMs}ms, " +
                    "actual ${actual ?: "unknown"}ms, chunks ${plan.clips.size}"
            )
            throw Exception(
                "Merged duration ${actual ?: "unknown"}ms does not match planned ${plan.totalDurationMs}ms"
            )
        }
    }

    private fun startTransformer(
        transformer: Transformer,
        composition: Composition,
        outputFile: File
    ) {
        if (stallExportForTest) {
            Log.w(TAG, "Save All: stallExportForTest is set; Transformer not started")
        } else {
            transformer.start(composition, outputFile.absolutePath)
        }
    }

    /**
     * Single cancellation path for both stall and ceiling outcomes. The test hook
     * lives here, next to the framework call, so a skipped cancel also skips the
     * evidence the test asserts (D12).
     */
    private fun cancelExport(transformer: Transformer, reason: ExportTimeoutReason) {
        transformerCancelHook?.invoke(reason)
        runCatching { transformer.cancel() }
    }

    private fun saveToGallery(context: Context, file: File, displayName: String) {
        val resolver = context.contentResolver
        val contentValues = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Atropos")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val uri = resolver.insert(collection, contentValues) ?: throw Exception("Failed to create MediaStore record")
        try {
            val output = resolver.openOutputStream(uri) ?: throw Exception("Failed to open MediaStore output")
            output.use { outStream ->
                FileInputStream(file).use { inStream -> inStream.copyTo(outStream) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                contentValues.clear()
                contentValues.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, contentValues, null, null)
            }
        } catch (e: Exception) {
            // Do not leave a half-written pending row behind.
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }

        // Cleanup temporary export file to save cache space (never the source chunks).
        if (file.exists()) file.delete()
    }
}
