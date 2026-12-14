package dev.animeshvarma.atropos.camera

import android.annotation.SuppressLint
import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import android.content.Context
import android.util.Log
import androidx.camera.video.*
import androidx.core.content.ContextCompat
import dev.animeshvarma.atropos.util.VideoExporter
import kotlinx.coroutines.*
import java.io.File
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
            try {
                while (isActive && recordNextChunk()) {
                    // Chunk completed; immediately start the next one.
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Rolling buffer stopped", e)
                onCameraError?.invoke("Recording stopped unexpectedly: ${safeReason(e)}")
            } finally {
                // Keep pendingFinalizeAction: a cancelled snapshot still needs the Finalize
                // event to run its export after the last chunk is queued.
                stopActiveRecordingQuietly()
            }
        }
    }

    /**
     * Records and finalizes one chunk. Returns true when the chunk was queued and the
     * rolling loop should continue; false when the buffer has been stopped for recovery.
     */
    private suspend fun recordNextChunk(): Boolean {
        val chunkFile = File(bufferDirectory, "chunk_${System.currentTimeMillis()}.mp4")
        val outputOptions = FileOutputOptions.Builder(chunkFile).build()
        val startDeferred = CompletableDeferred<Unit>()
        val finalizeDeferred = CompletableDeferred<Unit>()
        val firstFrameDeferred = CompletableDeferred<Unit>()
        try {
            val recording = prepareChunkRecording(chunkFile, outputOptions, startDeferred, finalizeDeferred)
                ?: return false
            val eventHandler: (VideoRecordEvent) -> Unit = { event ->
                handleVideoEvent(event, startDeferred, finalizeDeferred, firstFrameDeferred, chunkFile)
            }
            if (!startRecordingWithRetry(recording, eventHandler, chunkFile, startDeferred, finalizeDeferred)) {
                return false
            }
            if (!awaitStart(startDeferred)) {
                return failChunk(
                    chunkFile, startDeferred, finalizeDeferred,
                    "Recording didn't start in time; stopping buffer to allow recovery"
                )
            }
            if (!awaitFirstFrame(firstFrameDeferred)) {
                return failChunk(
                    chunkFile, startDeferred, finalizeDeferred,
                    "No video keyframe was produced within ${keyframeTimeoutMs}ms; " +
                        "aborting and restoring the last good configuration",
                    stalled = true
                )
            }
            if (!recordAndFinalize(finalizeDeferred)) {
                return failChunk(
                    chunkFile, startDeferred, finalizeDeferred,
                    "Recording didn't finalize in time; stopping buffer to allow recovery"
                )
            }
            return true
        } finally {
            // Never leave the event handler or a cancelled snapshot waiting on a dead chunk.
            startDeferred.complete(Unit)
            finalizeDeferred.complete(Unit)
            firstFrameDeferred.complete(Unit)
        }
    }

    private fun prepareChunkRecording(
        chunkFile: File,
        outputOptions: FileOutputOptions,
        startDeferred: CompletableDeferred<Unit>,
        finalizeDeferred: CompletableDeferred<Unit>
    ): PendingRecording? {
        return try {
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
            failChunk(
                chunkFile, startDeferred, finalizeDeferred,
                "Couldn't start recording on this camera: ${safeReason(e)}"
            )
            null
        }
    }

    private suspend fun startRecordingWithRetry(
        recording: PendingRecording,
        eventHandler: (VideoRecordEvent) -> Unit,
        chunkFile: File,
        startDeferred: CompletableDeferred<Unit>,
        finalizeDeferred: CompletableDeferred<Unit>
    ): Boolean {
        var isStarted = false
        var attempts = 0
        while (currentCoroutineContext().isActive && !isStarted && attempts < maxStartAttempts) {
            attempts++
            try {
                val hook = startRecordingHook
                if (hook != null) {
                    hook.invoke(recording, eventHandler)
                    activeRecording = null
                } else {
                    activeRecording = recording.start(ContextCompat.getMainExecutor(context)) { event ->
                        eventHandler(event)
                    }
                }
                isStarted = true
            } catch (e: Exception) {
                delay(startRetryDelayMs)
            }
        }
        if (!isStarted) {
            failChunk(
                chunkFile, startDeferred, finalizeDeferred,
                "Couldn't start recording on this camera after $maxStartAttempts attempts"
            )
        }
        return isStarted
    }

    private suspend fun awaitStart(startDeferred: CompletableDeferred<Unit>): Boolean =
        withTimeoutOrNull(startTimeoutMs) {
            startDeferred.await()
            true
        } ?: false

    private suspend fun awaitFirstFrame(firstFrameDeferred: CompletableDeferred<Unit>): Boolean =
        withTimeoutOrNull(keyframeTimeoutMs) {
            firstFrameDeferred.await()
            true
        } ?: false

    private suspend fun recordAndFinalize(finalizeDeferred: CompletableDeferred<Unit>): Boolean {
        try {
            delay(chunkDurationMs)
            stopWithTimeout(STOP_TIMEOUT_MS)
        } catch (e: CancellationException) {
            stopActiveRecordingQuietly()
            throw e
        }
        return withTimeoutOrNull(finalizeTimeoutMs) {
            finalizeDeferred.await()
            true
        } ?: false
    }

    private fun failChunk(
        chunkFile: File,
        startDeferred: CompletableDeferred<Unit>,
        finalizeDeferred: CompletableDeferred<Unit>,
        message: String,
        stalled: Boolean = false
    ): Boolean {
        startDeferred.complete(Unit)
        finalizeDeferred.complete(Unit)
        if (chunkFile.exists()) chunkFile.delete()
        stopActiveRecordingQuietly()
        if (stalled) failStalled(message) else failRollingBuffer(message)
        return false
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
                            manageQueue(chunkFile)
                        } else {
                            chunkFile.delete()
                            chunkStartWallMs.remove(chunkFile.name)
                        }
                    } else {
                        Log.e(TAG, "Chunk Error: ${event.error}")
                        if (chunkFile.exists()) chunkFile.delete()
                        chunkStartWallMs.remove(chunkFile.name)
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
