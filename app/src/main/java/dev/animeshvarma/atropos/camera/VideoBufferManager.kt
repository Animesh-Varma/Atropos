package dev.animeshvarma.atropos.camera

import android.annotation.SuppressLint
import android.Manifest
import android.content.pm.PackageManager
import android.content.ContentValues
import android.os.SystemClock
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.util.Log
import androidx.camera.video.*
import androidx.core.content.ContextCompat
import dev.animeshvarma.atropos.util.VideoExporter
import kotlinx.coroutines.*
import java.io.File
import java.nio.ByteBuffer
import java.util.LinkedList

class VideoBufferManager(private val context: Context) {

    private val bufferDirectory = File(context.cacheDir, "atropos_buffer").apply {
        if (!exists()) mkdirs()
    }

    private val maxChunks = 3
    internal var chunkDurationMs = 3 * 60_000L

    private val chunkQueue = LinkedList<File>()
    private val chunkStartWallMs = mutableMapOf<String, Long>()

    @Volatile
    private var exportInProgress = false
    private var activeRecording: Recording? = null
    private var chunkingJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var recorder: Recorder = Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.HD)).build()
    var videoCapture: VideoCapture<Recorder> = VideoCapture.withOutput(recorder)

    var onSizeUpdated: ((sizeMb: Float) -> Unit)? = null
    /** Invoked with a human-readable message when a hardware/configuration step fails. */
    var onCameraError: ((String) -> Unit)? = null
    /** Invoked when a recording stalls (no keyframe); caller should restore the last good config. */
    var onRecordingStalled: ((String) -> Unit)? = null
    private var pendingFinalizeAction: (() -> Unit)? = null
    /** True between asking the encoder to stop and the Finalize event landing. */
    private var awaitingFinalize = false

    /** Test hook: override `pendingRecording.start(...)`. Default uses CameraX. */
    internal var startRecordingHook: ((PendingRecording, (VideoRecordEvent) -> Unit) -> Unit)? = null

    init { clearBuffer() }

    /**
     * Rebuilds `recorder`/`videoCapture` for the requested quality and dynamic
     * range. Builds new instances first, stops any active recording before
     * swapping, and only swaps in on success. Success (`true`) is reported only
     * after [bindCandidate] completes (e.g. `bindToLifecycle`); on any failure
     * the previously working `recorder`/`videoCapture` are restored and no
     * half-swapped state is left. `chunkingJob` is stopped on failure so
     * recovery is possible.
     *
     * @return true if hardware config was applied AND bind succeeded.
     */
    fun updateHardwareConfig(
        qualityStr: String,
        is10BitHdr: Boolean,
        bindCandidate: ((VideoCapture<Recorder>) -> Unit)? = null
    ): Boolean {
        val quality = when (qualityStr) {
            "4K" -> Quality.UHD
            "FHD" -> Quality.FHD
            "SD" -> Quality.SD
            else -> Quality.HD
        }

        val dynamicRange = if (is10BitHdr) {
            androidx.camera.core.DynamicRange.HDR_UNSPECIFIED_10_BIT
        } else {
            androidx.camera.core.DynamicRange.SDR
        }

        val previousRecorder = recorder
        val previousVideoCapture = videoCapture

        val candidate = try {
            val selector = QualitySelector.from(quality)
            val newRecorder = Recorder.Builder()
                .setQualitySelector(selector)
                .build()
            val newVideoCapture = VideoCapture.Builder(newRecorder)
                .setDynamicRange(dynamicRange)
                .build()
            newRecorder to newVideoCapture
        } catch (e: Exception) {
            Log.e(TAG, "Rejected camera config '$qualityStr' hdr=$is10BitHdr", e)
            restoreAndStop(previousRecorder, previousVideoCapture)
            return false
        }

        return try {
            // Don't swap under a live recording; stop first.
            stopActiveRecordingQuietly()

            // May throw -> roll back, no half-swap.
            bindCandidate?.invoke(candidate.second)

            // Success only after bind; then commit.
            recorder = candidate.first
            videoCapture = candidate.second
            true
        } catch (e: Exception) {
            Log.e(TAG, "Bind failed for '$qualityStr' hdr=$is10BitHdr", e)
            restoreAndStop(previousRecorder, previousVideoCapture)
            false
        }
    }

    private fun restoreAndStop(prevRecorder: Recorder, prevCapture: VideoCapture<Recorder>) {
        recorder = prevRecorder
        videoCapture = prevCapture
        stopRollingBuffer()
    }

    @SuppressLint("MissingPermission")
    fun startRollingBuffer() {
        if (chunkingJob?.isActive == true) return
        // A snapshot request from before this run is stale.
        pendingFinalizeAction = null
        chunkingJob = scope.launch(Dispatchers.Main) {
            var currentStart: CompletableDeferred<Unit>? = null
            var currentFinalize: CompletableDeferred<Unit>? = null
            try {
                while (isActive) {
                    val chunkFile = File(bufferDirectory, "chunk_${System.currentTimeMillis()}.mp4")
                    val outputOptions = FileOutputOptions.Builder(chunkFile).build()

                    val startDeferred = CompletableDeferred<Unit>()
                    val finalizeDeferred = CompletableDeferred<Unit>()
                    currentStart = startDeferred
                    currentFinalize = finalizeDeferred

                    // prepareRecording can throw; never escape launch. Audio is optional:
                    // record silently when RECORD_AUDIO is denied.
                    val pendingRecording = try {
                        val prepared = recorder.prepareRecording(context, outputOptions)
                        if (
                            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            prepared.withAudioEnabled()
                        } else {
                            prepared
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to prepare recording", e)
                        if (chunkFile.exists()) chunkFile.delete()
                        startDeferred.complete(Unit)
                        finalizeDeferred.complete(Unit)
                        failRollingBuffer("Couldn't start recording on this camera: ${safeReason(e)}")
                        return@launch
                    }

                    // Completes when the encoder produces its first bytes (muxer starts / keyframe).
                    val firstFrameDeferred = CompletableDeferred<Unit>()

                    // Bounded start retry; never an infinite `while` swallowing everything.
                    val eventHandler: (VideoRecordEvent) -> Unit = { event ->
                        handleVideoEvent(event, startDeferred, finalizeDeferred, firstFrameDeferred, chunkFile)
                    }

                    var isStarted = false
                    var attempts = 0
                    while (isActive && !isStarted && attempts < maxStartAttempts) {
                        attempts++
                        try {
                            val hook = startRecordingHook
                            if (hook != null) {
                                hook.invoke(pendingRecording, eventHandler)
                                activeRecording = null
                            } else {
                                activeRecording = pendingRecording.start(ContextCompat.getMainExecutor(context)) { event -> eventHandler(event) }
                            }
                            isStarted = true
                        } catch (e: Exception) {
                            delay(startRetryDelayMs)
                        }
                    }

                    if (!isStarted) {
                        // Bounded retry exhausted / not active. Complete deferreds; stop; allow recovery.
                        startDeferred.complete(Unit)
                        finalizeDeferred.complete(Unit)
                        if (chunkFile.exists()) chunkFile.delete()
                        stopActiveRecordingQuietly()
                        failRollingBuffer("Couldn't start recording on this camera after $maxStartAttempts attempts")
                        return@launch
                    }

                    // Bounded start wait; if VideoRecordEvent.Start never arrives, don't suspend forever.
                    val started = withTimeoutOrNull(startTimeoutMs) {
                        startDeferred.await()
                        true
                    } ?: false
                    if (!started) {
                        startDeferred.complete(Unit)
                        finalizeDeferred.complete(Unit)
                        if (chunkFile.exists()) chunkFile.delete()
                        stopActiveRecordingQuietly()
                        failRollingBuffer("Recording didn't start in time; stopping buffer to allow recovery")
                        return@launch
                    }

                    // Keyframe watchdog (D3 extended to the encoder). Advertisements lie; if no
                    // first frame arrives within a bounded window, abort instead of freezing.
                    val sawFrame = withTimeoutOrNull(keyframeTimeoutMs) {
                        firstFrameDeferred.await()
                        true
                    } ?: false
                    if (!sawFrame) {
                        startDeferred.complete(Unit)
                        finalizeDeferred.complete(Unit)
                        if (chunkFile.exists()) chunkFile.delete()
                        stopActiveRecordingQuietly()
                        failStalled(
                            "No video keyframe was produced within ${keyframeTimeoutMs}ms; " +
                                "aborting and restoring the last good configuration"
                        )
                        return@launch
                    }

                    try {
                        delay(chunkDurationMs)
                        stopWithTimeout(STOP_TIMEOUT_MS)
                    } catch (e: CancellationException) {
                        stopActiveRecordingQuietly()
                        throw e
                    }

                    // Bounded finalize; no indefinite hang if Finalize isn't emitted / stop throws.
                    val finalized = withTimeoutOrNull(finalizeTimeoutMs) {
                        finalizeDeferred.await()
                        true
                    } ?: false

                    if (!finalized) {
                        finalizeDeferred.complete(Unit)
                        stopActiveRecordingQuietly()
                        failRollingBuffer("Recording didn't finalize in time; stopping buffer to allow recovery")
                        return@launch
                    }

                    currentStart = null
                    currentFinalize = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Rolling buffer stopped", e)
                onCameraError?.invoke("Recording stopped unexpectedly: ${safeReason(e)}")
            } finally {
                // startDeferred/finalizeDeferred always completed; active recording stopped; job cleared.
                // Keep pendingFinalizeAction: a cancelled snapshot still needs the Finalize event to
                // run its export after the last chunk is queued.
                currentStart?.complete(Unit)
                currentFinalize?.complete(Unit)
                stopActiveRecordingQuietly()
            }
        }
    }

    private fun handleVideoEvent(
        event: VideoRecordEvent,
        startDeferred: CompletableDeferred<Unit>,
        finalizeDeferred: CompletableDeferred<Unit>,
        firstFrameDeferred: CompletableDeferred<Unit>,
        chunkFile: File
    ) {
        when (event) {
            is VideoRecordEvent.Start -> {
                // Capture-time offset, written when recording actually starts.
                // Kept across rebind/reconnect; removed only on eviction/clear.
                chunkStartWallMs[chunkFile.name] = SystemClock.elapsedRealtime()
                startDeferred.complete(Unit)
            }
            is VideoRecordEvent.Status -> {
                if (event.recordingStats.numBytesRecorded > 0L) firstFrameDeferred.complete(Unit)
                val pastFilesSize = chunkQueue.sumOf { it.length() }
                val totalSizeMb = (pastFilesSize + event.recordingStats.numBytesRecorded) / (1024f * 1024f)
                onSizeUpdated?.invoke(totalSizeMb)
            }
            is VideoRecordEvent.Finalize -> {
                activeRecording = null
                firstFrameDeferred.complete(Unit) // Failsafe: don't stall on a finalize
                startDeferred.complete(Unit) // Failsafe

                try {
                    if (!event.hasError() || event.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) {
                        if (chunkFile.exists() && chunkFile.length() > 0) {
                            normalizeChunkStart(chunkFile)
                            manageQueue(chunkFile)
                        } else chunkFile.delete()
                    } else {
                        Log.e(TAG, "Chunk Error: ${event.error}")
                        if (chunkFile.exists()) chunkFile.delete()
                    }

                    // Runs after the chunk is queued, so a snapshot sees every finalized chunk.
                    pendingFinalizeAction?.invoke()
                    pendingFinalizeAction = null
                } finally {
                    awaitingFinalize = false
                    finalizeDeferred.complete(Unit)
                }
            }
        }
    }

    /** Stop retrying/active chunking; completes nothing here, but clears state so `startRollingBuffer` can run again. */
    fun stopRollingBuffer() {
        chunkingJob?.cancel()
        chunkingJob = null
        stopActiveRecordingQuietly()
        pendingFinalizeAction = null
    }

    fun stopRecording() {
        stopRollingBuffer()
    }

    fun pauseForSnapshot(onComplete: () -> Unit) {
        pendingFinalizeAction = onComplete
        chunkingJob?.cancel()
        chunkingJob = null
        if (activeRecording != null) {
            // The Finalize event runs the action after the chunk is finalized and queued.
            stopActiveRecordingQuietly()
        } else if (!awaitingFinalize) {
            // Nothing in flight: the buffer is already stable.
            pendingFinalizeAction = null
            onComplete()
        }
        // Otherwise a chunk is finalizing; its Finalize event will run the action.
    }

    /** `stop()` guarded + timeout-bounded; active recording cleared. */
    private fun stopActiveRecordingQuietly() {
        val recording = activeRecording ?: return
        activeRecording = null
        awaitingFinalize = true
        try {
            recording.stop()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to stop recording cleanly", t)
        }
    }

    /** `stop()` with an explicit timeout for callers that can suspend. */
    suspend fun stopWithTimeout(timeoutMs: Long = STOP_TIMEOUT_MS) {
        val recording = activeRecording ?: return
        activeRecording = null
        awaitingFinalize = true
        withTimeoutOrNull(timeoutMs) {
            try {
                recording.stop()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to stop recording cleanly", t)
            }
        }
    }

    private fun failStalled(message: String) {
        Log.e(TAG, message)
        chunkingJob?.cancel()
        chunkingJob = null
        stopActiveRecordingQuietly()
        val stalled = onRecordingStalled
        if (stalled != null) stalled.invoke(message) else onCameraError?.invoke(message)
    }

    private fun failRollingBuffer(message: String) {
        chunkingJob?.cancel()
        chunkingJob = null
        stopActiveRecordingQuietly()
        onCameraError?.invoke(message)
    }

    private fun safeReason(e: Throwable): String =
        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    /**
     * CameraX writes chunks whose tracks do not share a start or an end: video
     * usually starts later than audio (measured 0.2259s and 0.1876s on the Pixel
     * 9, 0.0573s on the emulator), and after the start is aligned the audio can
     * still outlast the video (191ms on a Pixel chunk). Players start at the
     * earliest track, so the file opens on audio and, in a merge, ends on a frozen
     * video frame while the audio finishes.
     *
     * Remux each chunk once: shift the earlier-starting track forward by the lead
     * so both start together, then drop the same lead from that track's tail so
     * the shift does not push it past the other track's end. No sample is removed
     * from the middle of the recording.
     */
    internal fun normalizeChunkStart(file: File): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var temp: File? = null
        return try {
            extractor.setDataSource(file.absolutePath)
            var videoTrack = -1
            var audioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") -> videoTrack = i
                    mime.startsWith("audio/") -> audioTrack = i
                }
            }
            if (videoTrack < 0 || audioTrack < 0) return true

            fun firstSampleUs(track: Int): Long {
                // Measurement is per-track: leave no other track selected, or
                // sampleTime reports the earliest sample across all selected ones.
                for (i in 0 until extractor.trackCount) extractor.unselectTrack(i)
                extractor.selectTrack(track)
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                return extractor.sampleTime
            }

            fun trackDurationUs(track: Int): Long {
                val format = extractor.getTrackFormat(track)
                if (!format.containsKey(MediaFormat.KEY_DURATION)) return 0L
                return format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)
            }

            val videoStart = firstSampleUs(videoTrack)
            val audioStart = firstSampleUs(audioTrack)
            if (videoStart < 0L || audioStart < 0L) return true
            // Shift, do not drop: delay the earlier track by the lead so both start
            // together, then drop the same lead from that track's tail. The tail is
            // the part the shift pushed past the other track's end; removing it
            // leaves the recording's own end relationship intact.
            val videoShiftUs = maxOf(0L, audioStart - videoStart)
            val audioShiftUs = maxOf(0L, videoStart - audioStart)
            val shiftUs = maxOf(videoShiftUs, audioShiftUs)
            if (shiftUs < 10_000L) return true

            val videoDurationUs = trackDurationUs(videoTrack)
            val audioDurationUs = trackDurationUs(audioTrack)
            val videoCutoffUs = if (videoShiftUs > 0L && videoDurationUs > 0L) {
                videoStart + videoDurationUs - videoShiftUs
            } else Long.MAX_VALUE
            val audioCutoffUs = if (audioShiftUs > 0L && audioDurationUs > 0L) {
                audioStart + audioDurationUs - audioShiftUs
            } else Long.MAX_VALUE
            val trimVideoTail = videoCutoffUs != Long.MAX_VALUE
            val trimAudioTail = audioCutoffUs != Long.MAX_VALUE
            val trimmedUs = when {
                trimVideoTail -> videoShiftUs
                trimAudioTail -> audioShiftUs
                else -> 0L
            }

            temp = File(file.parentFile, file.nameWithoutExtension + "_norm.mp4")
            muxer = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideo = muxer.addTrack(extractor.getTrackFormat(videoTrack))
            val outAudio = muxer.addTrack(extractor.getTrackFormat(audioTrack))
            runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    val rotation = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
                    )?.toIntOrNull() ?: 0
                    muxer.setOrientationHint(rotation)
                } finally {
                    retriever.release()
                }
            }
            muxer.start()

            val buffer = ByteBuffer.allocateDirect(8 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            // Interleave both tracks in file order; writing all video then all audio
            // produced a malformed H.264 stream for some encoders.
            extractor.selectTrack(videoTrack)
            extractor.selectTrack(audioTrack)
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val track = extractor.sampleTrackIndex
                val ptsUs = extractor.sampleTime
                if (track == videoTrack || track == audioTrack) {
                    val shiftUsForTrack = if (track == videoTrack) videoShiftUs else audioShiftUs
                    val cutoffUs = if (track == videoTrack) videoCutoffUs else audioCutoffUs
                    // Drop only the tail the shift pushed past the other track's end.
                    if (ptsUs >= cutoffUs) {
                        extractor.advance()
                        continue
                    }
                    buffer.position(0)
                    buffer.limit(size)
                    info.set(0, size, ptsUs + shiftUsForTrack, extractor.sampleFlags)
                    muxer.writeSampleData(if (track == videoTrack) outVideo else outAudio, buffer, info)
                }
                extractor.advance()
            }
            muxer.stop()
            muxer.release()
            muxer = null
            extractor.release()

            if (temp.length() > 0L && file.delete()) {
                if (!temp.renameTo(file)) {
                    temp.copyTo(file, overwrite = true)
                    temp.delete()
                }
            } else {
                temp.delete()
                return false
            }
            Log.i(
                "AtroposBuffer",
                "normalized ${file.name}: shifted audio ${audioShiftUs / 1000}ms " +
                    "video ${videoShiftUs / 1000}ms, trimmed ${trimmedUs / 1000}ms " +
                    "from the ${if (trimVideoTail) "video" else "audio"} tail " +
                    "in ${SystemClock.elapsedRealtime() - startedAt}ms"
            )
            true
        } catch (e: Exception) {
            Log.w("AtroposBuffer", "chunk start normalization failed for ${file.name}: ${e.message}", e)
            runCatching { muxer?.release() }
            temp?.delete()
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    internal fun manageQueue(newChunk: File) {
        chunkQueue.add(newChunk)
        while (chunkQueue.size > maxChunks) {
            val oldest = chunkQueue.removeFirst()
            chunkStartWallMs.remove(oldest.name)
            if (oldest.exists()) oldest.delete()
        }
    }

    /** Capture start offsets (elapsedRealtime ms) for buffered chunks; used by the merger. */
    internal fun chunkStartOffsetsMs(): Map<String, Long> = chunkStartWallMs.toMap()

    fun getBufferedFiles(): List<File> {
        // Only finalized chunks are mergeable. Listing the directory would also
        // pick up the chunk still being written and any remux temp, which lack a
        // moov atom and make the merge reject the whole buffer.
        return chunkQueue.filter { it.exists() && it.length() > 0 }
    }

    fun clearBuffer() {
        // Never consume the source chunks while Save All is still exporting.
        if (exportInProgress) {
            Log.w("AtroposBuffer", "clearBuffer skipped: Save All export in progress")
            return
        }
        bufferDirectory.listFiles()?.forEach { it.delete() }
        chunkQueue.clear()
        chunkStartWallMs.clear()
        onSizeUpdated?.invoke(0f)
    }

    /**
     * "Save All": stitch every buffered chunk into one file through the same
     * Media3 Transformer pipeline as the Editor. Source chunks are never
     * deleted here; on failure the caller keeps them and shows the error.
     */
    fun exportBufferToGallery(onComplete: () -> Unit, onError: (Exception) -> Unit) {
        if (exportInProgress) {
            onError(Exception("Save All is already running."))
            return
        }
        val files = getBufferedFiles()
        if (files.isEmpty()) {
            // Distinguish "nothing recorded" from "the chunk is still finalizing", the
            // state during a snapshot taken while the last chunk is being written.
            val unfinished = bufferDirectory.listFiles()?.any { it.extension == "mp4" } == true
            onError(
                if (unfinished) {
                    Exception("The current chunk is still being finalized. Try Save All again in a moment.")
                } else {
                    Exception("No buffered video to merge.")
                }
            )
            return
        }
        exportInProgress = true
        Log.i("AtroposBuffer", "Save All: files=${files.size} offsets=${chunkStartWallMs.size}")
        VideoExporter.exportMergedVideo(
            context = context,
            files = files,
            startOffsetsMs = chunkStartWallMs.toMap(),
            onSuccess = {
                exportInProgress = false
                onComplete()
            },
            onError = { e ->
                exportInProgress = false
                onError(e)
            }
        )
    }

    fun setMicMuted(isMuted: Boolean) {
        try {
            activeRecording?.mute(isMuted)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to mute audio: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "AtroposBuffer"
        internal var maxStartAttempts = 20
        internal var startRetryDelayMs = 50L
        internal var finalizeTimeoutMs = 10_000L
        internal var startTimeoutMs = 10_000L
        internal var keyframeTimeoutMs = 5_000L
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
