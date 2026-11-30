package dev.animeshvarma.atropos.model

import android.graphics.Bitmap
import dev.animeshvarma.atropos.camera.CameraCapabilities
import dev.animeshvarma.atropos.camera.CameraCombination

/**
 * One-shot, user-visible notice (e.g. an HDR fps downgrade). Separate from
 * `cameraError` so a successful rebind's `onCameraError(null)` cannot clear it;
 * consumed exactly once by the UI.
 */
data class UiNotice(val id: Long, val message: String)

enum class AppMode {
    IDLE, RECORDING_AWAKE, RECORDING_ASLEEP, PAUSED_PROMPT, EDITOR
}

data class AtroposUiState(
    val currentMode: AppMode = AppMode.IDLE,
    val recordingDurationMs: Long = 0L,
    val currentBufferSizeMb: Float = 0f,
    val currentBufferDurationMs: Long = 0L,
    val lastSnapshot: Bitmap? = null,

    // Editor specific
    val editorVideoPath: String? = null,
    val trimmedLengthMs: Long = 0L,
    val trimmedSizeMb: Float = 0f,

    // NEW: Camera & HUD Controls
    val isDrawerOpen: Boolean = false,
    val showGridLines: Boolean = false,
    val isTorchOn: Boolean = false,
    val isMicMuted: Boolean = false,
    val showExposureSlider: Boolean = false,

    // NEW: Hardware Settings. null selection = nothing supported / can't commit; control disabled.
    val videoQuality: String? = "HD", // SD, HD, FHD, UHD, or null when nothing supported
    val fps: Int? = 30,               // supported fps for current quality, or null when nothing supported
    val is10BitHdr: Boolean = false,
    val isOisEnabled: Boolean = true,

    // Camera capability probing + visible error surface
    val cameraCapabilities: CameraCapabilities = CameraCapabilities.UNKNOWN,
    val cameraError: String? = null,
    val notice: UiNotice? = null,

    // Session learning: tuples the hardware rejected at bind time, and the last config that worked
    val rejectedCombinations: Set<CameraCombination> = emptySet(),
    val lastKnownGoodCombination: CameraCombination? = null,

    // Save All result surfaced to the UI (snackbar), separate from other state
    val saveAllError: String? = null
)