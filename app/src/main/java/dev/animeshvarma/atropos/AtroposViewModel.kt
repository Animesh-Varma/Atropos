package dev.animeshvarma.atropos

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.animeshvarma.atropos.camera.CameraCapabilities
import dev.animeshvarma.atropos.camera.CameraCombination
import dev.animeshvarma.atropos.model.AppMode
import dev.animeshvarma.atropos.model.AtroposUiState
import dev.animeshvarma.atropos.model.UiNotice
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AtroposViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(AtroposUiState())
    val uiState: StateFlow<AtroposUiState> = _uiState.asStateFlow()

    private var sleepTimerJob: Job? = null
    private var recordingTimerJob: Job? = null

    private val maxBufferDurationMs = 6 * 60 * 1000L
    private var noticeCounter = 0L

    fun startRecording() {
        _uiState.update {
            it.copy(
                currentMode = AppMode.RECORDING_AWAKE,
                recordingDurationMs = 0L,
                currentBufferSizeMb = 0f,
                currentBufferDurationMs = 0L
            )
        }
        startSleepTimer()
        startRecordingTimer()
    }

    private fun startRecordingTimer() {
        recordingTimerJob?.cancel()
        recordingTimerJob = viewModelScope.launch {
            while (true) {
                delay(1000)
                _uiState.update {
                    val newSessionDuration = it.recordingDurationMs + 1000
                    val currentBuffer = minOf(newSessionDuration, maxBufferDurationMs)

                    it.copy(
                        recordingDurationMs = newSessionDuration,
                        currentBufferDurationMs = currentBuffer
                    )
                }
            }
        }
    }

    fun startSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = viewModelScope.launch {
            delay(60000)
            if (_uiState.value.currentMode == AppMode.RECORDING_AWAKE) {
                _uiState.update { it.copy(currentMode = AppMode.RECORDING_ASLEEP) }
            }
        }
    }

    fun wakeUp() {
        if (_uiState.value.currentMode == AppMode.RECORDING_ASLEEP) {
            _uiState.update { it.copy(currentMode = AppMode.RECORDING_AWAKE) }
            startSleepTimer()
        }
    }

    fun stopRecording() {
        sleepTimerJob?.cancel()
        recordingTimerJob?.cancel()
        _uiState.update { it.copy(currentMode = AppMode.IDLE) }
    }

    fun proceedToEditor() {
        sleepTimerJob?.cancel()
        recordingTimerJob?.cancel()
        _uiState.update { it.copy(currentMode = AppMode.EDITOR) }
    }

    /** Save All result surfaced to the UI; cleared after the snackbar consumes it. */
    fun saveAllFailed(error: Exception) {
        val reason = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        val message = if (reason.contains("Raw chunks kept", ignoreCase = true)) {
            if (reason.startsWith("Save All", ignoreCase = true)) reason else "Save All failed: $reason"
        } else {
            "Save All failed: $reason. Raw chunks kept."
        }
        _uiState.update { it.copy(saveAllError = message) }
    }

    fun clearSaveAllError() {
        _uiState.update { it.copy(saveAllError = null) }
    }

    fun updateRealSize(sizeMb: Float) {
        _uiState.update { it.copy(currentBufferSizeMb = sizeMb) }
    }

    /**
     * Store freshly probed `CameraCharacteristics` and re-clamp the current
     * selections (resolution, fps, 10-bit HDR, OIS) against what the selected
     * camera can actually do, so an unsupported combination can never reach
     * the bind path.
     */
    fun setCameraCapabilities(capabilities: CameraCapabilities) {
        _uiState.update { state -> applyCapabilities(state.copy(cameraCapabilities = capabilities), capabilities) }
    }

    /** Visible camera error surface; null clears it. */
    fun setCameraError(message: String?) {
        _uiState.update { it.copy(cameraError = message) }
    }

    /** Consume a one-shot notice exactly once (idempotent). */
    fun consumeNotice(id: Long) {
        _uiState.update { state ->
            if (state.notice?.id == id) state.copy(notice = null) else state
        }
    }

    fun setVideoQuality(quality: String) {
        _uiState.update { state ->
            val caps = state.cameraCapabilities
            // Only commit a supported quality; applyCapabilities re-derives a supported state, never keeps unsupported.
            applyCapabilities(state.copy(videoQuality = quality), caps)
        }
    }

    fun set10BitHdr(isEnabled: Boolean) {
        _uiState.update { state ->
            val caps = state.cameraCapabilities
            // 10-bit HDR only when a genuine 10-bit profile is advertised.
            val hdr = isEnabled && caps.supports10BitHdr
            applyCapabilities(state.copy(is10BitHdr = hdr), caps)
        }
    }

    fun setOisEnabled(isEnabled: Boolean) {
        _uiState.update { state ->
            val caps = state.cameraCapabilities
            // Only commit when the lens advertises OIS; otherwise disable.
            val ois = isEnabled && caps.supportsOis
            state.copy(isOisEnabled = ois)
        }
    }

    fun setFps(fps: Int) {
        _uiState.update { state ->
            val caps = state.cameraCapabilities
            // Choosing an fps above the HDR ceiling clears HDR rather than silently rejecting the fps.
            val ceiling = caps.hdrFpsCeilingFor(state.videoQuality ?: "")
            val clearHdr = state.is10BitHdr && fps > ceiling
            // Only commit a supported fps; applyCapabilities re-derives a supported state, never keeps unsupported.
            applyCapabilities(state.copy(fps = fps, is10BitHdr = state.is10BitHdr && !clearHdr), caps)
        }
    }

    /**
     * Re-derive a fully supported selection. Only a combination for which
     * `isCombinationSupported` (quality x fps x HDR tuple) is true AND that has
     * not been rejected by the hardware this session is committed. If nothing
     * is supported the selection becomes null (control disabled). Last-known-good
     * is used only when the requested tuple was actually rejected; an
     * unsupported-but-coercible change keeps the user's intent and clamps the
     * rest (D4).
     */
    private fun applyCapabilities(state: AtroposUiState, caps: CameraCapabilities): AtroposUiState {
        val preferred = CameraCombination(state.videoQuality, state.fps, state.is10BitHdr)
        val rejected = state.rejectedCombinations
        val chosen: CameraCombination? = when {
            // Requested tuple was actually attempted and rejected: fall back to last good (D4).
            preferred in rejected -> state.lastKnownGoodCombination
                ?.takeIf { caps.isCombinationSupported(it.quality, it.fps, it.hdr) && it !in rejected }
                ?: caps.coerceCombination(preferred, rejected)
            // Supported as-is: keep it.
            caps.isCombinationSupported(preferred.quality, preferred.fps, preferred.hdr) -> preferred
            // Unsupported but coercible: keep the user's change and clamp the rest (D4).
            else -> caps.coerceCombination(preferred, rejected)
        }

        // Model-layer HDR ceiling (not only where the capture request is built): a stale
        // fps above the ceiling must become the ceiling, and the downgrade is surfaced once.
        var resolved = chosen
        var clampMessage: String? = null
        if (resolved?.hdr == true) {
            val quality = resolved.quality ?: ""
            val ceiling = caps.hdrFpsCeilingFor(quality)
            // Emit the notice whenever the user asked above the ceiling, but only
            // overwrite the resolved fps if it is still above the ceiling. A
            // rejected HDR30 combination has already been coerced to HDR24;
            // re-deriving from the raw request would overwrite that choice.
            val requestedFps = state.fps
            if (requestedFps != null && requestedFps > ceiling) {
                val currentFps = resolved.fps
                if (currentFps == null || currentFps > ceiling) {
                    val clamped = caps.coerceFps(currentFps ?: requestedFps, quality, hdr10Bit = true)
                        ?: if (caps.isFpsSupported(ceiling, quality, hdr10Bit = true)) ceiling else null
                    resolved = resolved.copy(fps = clamped)
                }
                clampMessage =
                    "10-bit HDR is capped at ${ceiling}fps on this camera; frame rate clamped."
            }
        }

        val ois = state.isOisEnabled && caps.supportsOis
        // Distinct one-shot event; never cleared by onCameraError(null) on rebind.
        val notice = if (clampMessage != null) UiNotice(++noticeCounter, clampMessage!!) else state.notice
        return state.copy(
            cameraCapabilities = caps,
            videoQuality = resolved?.quality,
            fps = resolved?.fps,
            is10BitHdr = resolved?.hdr ?: false,
            isOisEnabled = ois,
            notice = notice
        )
    }

    /** Cache a tuple the hardware rejected at bind time; re-clamp to a supported, non-rejected config. */
    fun markCombinationRejected(combination: CameraCombination) {
        _uiState.update { state ->
            val rejected = state.rejectedCombinations + combination
            applyCapabilities(state.copy(rejectedCombinations = rejected), state.cameraCapabilities)
        }
    }

    /** Record the last config that actually bound, used as the fallback on rejection. */
    fun setLastKnownGoodCombination(combination: CameraCombination) {
        _uiState.update { it.copy(lastKnownGoodCombination = combination) }
    }
}
