package dev.animeshvarma.atropos.camera

import android.annotation.SuppressLint
import android.Manifest
import android.content.pm.PackageManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.camera.video.*
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.io.File
import java.io.FileInputStream
import java.util.LinkedList

class VideoBufferManager(private val context: Context) {

    private val bufferDirectory = File(context.cacheDir, "atropos_buffer").apply {
        if (!exists()) mkdirs()
    }

    private val maxChunks = 3
    internal var chunkDurationMs = 3 * 60_000L

    private val chunkQueue = LinkedList<File>()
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
                currentStart?.complete(Unit)
                currentFinalize?.complete(Unit)
                stopActiveRecordingQuietly()
                pendingFinalizeAction = null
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
            is VideoRecordEvent.Start -> startDeferred.complete(Unit)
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

                if (!event.hasError() || event.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) {
                    if (chunkFile.exists() && chunkFile.length() > 0) manageQueue(chunkFile)
                    else chunkFile.delete()
                } else {
                    Log.e(TAG, "Chunk Error: ${event.error}")
                    if (chunkFile.exists()) chunkFile.delete()
                }

                pendingFinalizeAction?.invoke()
                pendingFinalizeAction = null
                finalizeDeferred.complete(Unit)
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
        chunkingJob?.cancel()
        chunkingJob = null
        if (activeRecording != null) {
            pendingFinalizeAction = onComplete
            stopActiveRecordingQuietly()
        } else {
            onComplete()
        }
    }

    /** `stop()` guarded + timeout-bounded; active recording cleared. */
    private fun stopActiveRecordingQuietly() {
        val recording = activeRecording ?: return
        activeRecording = null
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

    private fun manageQueue(newChunk: File) {
        chunkQueue.add(newChunk)
        while (chunkQueue.size > maxChunks) {
            val oldest = chunkQueue.removeFirst()
            if (oldest.exists()) oldest.delete()
        }
    }

    fun getBufferedFiles(): List<File> {
        return bufferDirectory.listFiles()
            ?.filter { it.extension == "mp4" && it.length() > 0 }
            ?.sortedBy { it.name } ?: emptyList()
    }

    fun clearBuffer() {
        bufferDirectory.listFiles()?.forEach { it.delete() }
        chunkQueue.clear()
        onSizeUpdated?.invoke(0f)
    }

    fun exportBufferToGallery(onComplete: () -> Unit) {
        scope.launch(Dispatchers.IO) {
            val filesToSave = getBufferedFiles()
            filesToSave.forEachIndexed { index, file ->
                saveVideoToMediaStore(file, "Atropos_Buffer_${System.currentTimeMillis()}_Part${index + 1}")
            }
            withContext(Dispatchers.Main) { onComplete() }
        }
    }

    private fun saveVideoToMediaStore(file: File, title: String) {
        val resolver = context.contentResolver
        val contentValues = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$title.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Atropos")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val uri: Uri? = resolver.insert(collection, contentValues)
        uri?.let {
            resolver.openOutputStream(it)?.use { outStream ->
                FileInputStream(file).use { inStream -> inStream.copyTo(outStream) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                contentValues.clear()
                contentValues.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(it, contentValues, null, null)
            }
        }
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
