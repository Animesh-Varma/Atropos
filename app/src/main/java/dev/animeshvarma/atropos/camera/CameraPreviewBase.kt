package dev.animeshvarma.atropos.camera

import android.hardware.camera2.CaptureRequest
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.animeshvarma.atropos.model.AppMode
import dev.animeshvarma.atropos.model.AtroposUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch

/** Which camera to probe and bind. Kept in one place so probing matches binding. */
private val SELECTED_CAMERA_SELECTOR: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

@OptIn(ExperimentalCamera2Interop::class)
@Composable
fun CameraPreviewBase(
    uiState: AtroposUiState,
    bufferManager: VideoBufferManager,
    isTorchOn: Boolean = false,
    showGridLines: Boolean = false,
    showExposureSlider: Boolean = false,
    onCameraCapabilitiesChanged: (CameraCapabilities) -> Unit = {},
    onCameraError: (String?) -> Unit = {},
    onCombinationBound: (CameraCombination) -> Unit = {},
    onCombinationRejected: (CameraCombination) -> Unit = {},
    onRecordingAborted: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var isCameraReady by remember { mutableStateOf(false) }
    var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var cameraControlRef by remember { mutableStateOf<CameraControl?>(null) }
    var cameraInfoRef by remember { mutableStateOf<CameraInfo?>(null) }
    var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }
    var boundCombination by remember { mutableStateOf<CameraCombination?>(null) }
    var rebindTrigger by remember { mutableStateOf(0) }

    // Gesture States
    var zoomRatio by remember { mutableFloatStateOf(1f) }
    var showZoomPill by remember { mutableStateOf(false) }
    var focusOffset by remember { mutableStateOf<Offset?>(null) }
    var exposureValue by remember { mutableFloatStateOf(0.5f) } // Default middle

    val capabilities = uiState.cameraCapabilities

    fun resetCameraOnFailure(message: String? = null) {
        isCameraReady = false
        cameraControlRef = null
        cameraProviderRef?.let { safeUnbindAll { it.unbindAll() } }
        bufferManager.stopRollingBuffer()
        if (message != null) onCameraError(message)
    }

    // VideoBufferManager failures reset readiness + control and surface a message; nothing escapes.
    LaunchedEffect(bufferManager) {
        bufferManager.onCameraError = { message -> resetCameraOnFailure(message) }
        bufferManager.onRecordingStalled = { message ->
            // No keyframe: abort, reject the tuple, and restore the last good config.
            isCameraReady = false
            cameraControlRef = null
            boundCombination?.let { onCombinationRejected(it) }
            rebindTrigger++
            onRecordingAborted()
            onCameraError(message)
        }
    }

    // 1. GAPLESS LOOP & MODE MANAGER
    LaunchedEffect(uiState.currentMode, isCameraReady) {
        if (isCameraReady && cameraProviderRef != null) {
            when (uiState.currentMode) {
                AppMode.RECORDING_AWAKE -> bufferManager.startRollingBuffer()
                AppMode.RECORDING_ASLEEP -> { /* Keep active */ }
                AppMode.PAUSED_PROMPT -> bufferManager.pauseForSnapshot {}
                AppMode.IDLE -> {
                    bufferManager.stopRecording()
                    bufferManager.clearBuffer()
                }
                AppMode.EDITOR -> { }
            }
        }
    }

    // 2. HARDWARE REBINDER. Binds on supported QUALITY alone. fps/HDR/OIS are
    //    preferences handled in effect 3 — they never stop a bind or readiness.
    //    quality x fps x HDR is validated as a tuple; if the advertisement was
    //    permissive and bind is rejected, mark that tuple rejected for the
    //    session and fall back to the last known-good config (bounded).
    LaunchedEffect(uiState.videoQuality, uiState.is10BitHdr, uiState.fps, uiState.currentMode, capabilities, cameraProviderRef, previewViewRef, rebindTrigger) {
        val provider = cameraProviderRef
        val previewView = previewViewRef
        if (uiState.currentMode != AppMode.IDLE || provider == null || previewView == null) return@LaunchedEffect

        if (!capabilities.isAvailable) {
            resetCameraOnFailure()
            onCameraError("Camera capabilities couldn't be read; not applying ${uiState.videoQuality}")
            return@LaunchedEffect
        }

        val requested = CameraCombination(uiState.videoQuality, uiState.fps, uiState.is10BitHdr)
        var lastCamera: Camera? = null

        val outcome = CameraBinding.bindWithFallback(
            requested = requested,
            capabilities = capabilities,
            rejected = uiState.rejectedCombinations,
            lastKnownGood = uiState.lastKnownGoodCombination
        ) { binding ->
            val camera = bindCamera(
                provider = provider,
                lifecycleOwner = lifecycleOwner,
                previewView = previewView,
                bufferManager = bufferManager,
                qualityLabel = binding.quality!!,
                is10BitHdr = binding.hdr
            )
            if (camera != null) lastCamera = camera
            camera != null
        }

        // Persist every tuple attempted and rejected this pass BEFORE any failure return,
        // so D3's "remember the result" holds even when nothing binds.
        newlyRejected(uiState.rejectedCombinations, outcome).forEach(onCombinationRejected)

        val camera = lastCamera
        val bound = outcome.boundCombination
        if (camera == null || bound == null) {
            resetCameraOnFailure("No camera configuration could be bound on this device")
            return@LaunchedEffect
        }

        cameraControlRef = camera.cameraControl
        cameraInfoRef = camera.cameraInfo
        boundCombination = bound
        onCombinationBound(bound)
        // Bind success is readiness (D1: independent of fps/preferences).
        isCameraReady = true
        onCameraError(
            if (bound != requested) {
                "Using ${describeCombo(bound.quality ?: "", bound.hdr)}: requested config unsupported"
            } else null
        )
    }

    // 3. PREFERENCES (FPS + OIS via Camera2Interop). Apply when available, omit
    //    when not. Never returns early, never resets/unbinds, never gates
    //    readiness on a preference.
    LaunchedEffect(boundCombination, uiState.isOisEnabled, capabilities, cameraControlRef) {
        val control = cameraControlRef ?: return@LaunchedEffect
        val combo = boundCombination ?: return@LaunchedEffect
        val qualityLabel = combo.quality ?: return@LaunchedEffect
        try {
            val camera2Control = Camera2CameraControl.from(control)
            val optionsBuilder = CaptureRequestOptions.Builder()

            // Exact advertised fps -> request (fps,fps); otherwise omit and let the camera choose.
            val fpsRange = combo.fps?.let { capabilities.advertisedFpsRangeFor(it, qualityLabel, combo.hdr) }
            if (fpsRange != null) {
                optionsBuilder.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    android.util.Range(fpsRange.lower, fpsRange.upper)
                )
            }

            // OIS / video stabilization only when the lens advertises them.
            val oisOn = uiState.isOisEnabled && capabilities.supportsOis
            val videoStabOn = uiState.isOisEnabled && capabilities.supportsVideoStabilization
            val oisMode = if (oisOn) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            val videoStabMode = if (videoStabOn) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF

            optionsBuilder.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, oisMode)
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, videoStabMode)

            camera2Control.setCaptureRequestOptions(optionsBuilder.build()).await()
            onCameraError(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Recover instead of stranding: reject the tuple, clear readiness, re-bind
            // last good (bounded). Preview is not unbound to a blank screen.
            val action = preferenceFailure(combo)
            isCameraReady = action.ready
            onCombinationRejected(action.rejectedCombination)
            if (action.shouldRebind) rebindTrigger++
            val rebindPhrase = if (shouldRebindNow(uiState.currentMode, true)) {
                "re-binding last good config"
            } else {
                "will re-bind last good config when idle"
            }
            onCameraError(
                "Couldn't apply camera preferences (fps=${combo.fps}, OIS=${uiState.isOisEnabled}); " +
                    "$rebindPhrase: " +
                    (e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
            )
        }
    }

    LaunchedEffect(isTorchOn, cameraControlRef) { cameraControlRef?.enableTorch(isTorchOn) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTransformGestures { _, _, zoomMultiplier, _ ->
                    val currentZoom = cameraInfoRef?.zoomState?.value?.zoomRatio ?: 1f
                    val minZoom = cameraInfoRef?.zoomState?.value?.minZoomRatio ?: 1f
                    val maxZoom = cameraInfoRef?.zoomState?.value?.maxZoomRatio ?: 5f
                    zoomRatio = (currentZoom * zoomMultiplier).coerceIn(minZoom, maxZoom)
                    cameraControlRef?.setZoomRatio(zoomRatio)
                    showZoomPill = true
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onTap = { offset ->
                    focusOffset = offset

                    // NEW: Reset Exposure UI and Hardware
                    exposureValue = 0.5f
                    cameraControlRef?.setExposureCompensationIndex(0)

                    val factory = SurfaceOrientedMeteringPointFactory(size.width.toFloat(), size.height.toFloat())
                    val point = factory.createPoint(offset.x, offset.y)
                    val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE).build()
                    cameraControlRef?.startFocusAndMetering(action)

                    scope.launch { delay(2000); focusOffset = null }
                })
            }
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val previewView = PreviewView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                }
                previewViewRef = previewView

                // Everything provider-related is guarded; nothing escapes. A provider-future
                // failure resets readiness, stops rolling buffer, unbinds, and reports.
                try {
                    val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                    try {
                        cameraProviderFuture.addListener({
                            try {
                                val cameraProvider = cameraProviderFuture.get()   // get() inside guarded block
                                cameraProviderRef = cameraProvider

                                // Probe CameraCharacteristics for the SELECTED camera before binding anything.
                                val probed = try {
                                    CameraCapabilityProbe.probe(cameraProvider.getCameraInfo(SELECTED_CAMERA_SELECTOR))
                                } catch (e: Exception) {
                                    CameraCapabilities.UNKNOWN
                                }
                                onCameraCapabilitiesChanged(probed)
                            } catch (e: Exception) {
                                // provider future failure can't escape; reset + cleanup + message
                                resetCameraOnFailure(
                                    "Camera provider failed: ${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}"
                                )
                            }
                        }, ContextCompat.getMainExecutor(ctx))
                    } catch (e: Exception) {
                        resetCameraOnFailure(
                            "Camera provider listener failed: ${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}"
                        )
                    }
                } catch (e: Exception) {
                    resetCameraOnFailure(
                        "Camera unavailable: ${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}"
                    )
                }
                previewView
            }
        )

        // Grid Lines...
        if (showGridLines) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val pC = Color.White.copy(alpha = 0.3f)
                drawLine(pC, Offset(size.width/3, 0f), Offset(size.width/3, size.height), 2f)
                drawLine(pC, Offset(size.width*2/3, 0f), Offset(size.width*2/3, size.height), 2f)
                drawLine(pC, Offset(0f, size.height/3), Offset(size.width, size.height/3), 2f)
                drawLine(pC, Offset(0f, size.height*2/3), Offset(size.width, size.height*2/3), 2f)
            }
        }

        // Tap to Focus Ring...
        focusOffset?.let { offset ->
            val ringAlpha = remember { Animatable(1f) }
            LaunchedEffect(offset) { delay(1200); ringAlpha.animateTo(0f, tween(500)) }
            Box(modifier = Modifier.offset(x = (offset.x - 30).dp, y = (offset.y - 30).dp).size(60.dp).border(2.dp, Color.Yellow.copy(alpha = ringAlpha.value), CircleShape))
        }

        AnimatedVisibility(
            visible = showZoomPill,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 200.dp)
        ) {
            LaunchedEffect(zoomRatio) { delay(1500); showZoomPill = false }
            Surface(color = Color.Black.copy(alpha = 0.6f), shape = RoundedCornerShape(16.dp)) {
                Text(
                    text = String.format("%.1fx", zoomRatio),
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }

        if (showExposureSlider) {
            Slider(
                value = exposureValue,
                onValueChange = {
                    exposureValue = it
                    val range = cameraInfoRef?.exposureState?.exposureCompensationRange
                    if (range != null && range.lower != range.upper) {
                        val index = (range.lower + (it * (range.upper - range.lower))).toInt()
                        cameraControlRef?.setExposureCompensationIndex(index)
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 140.dp)
                    .fillMaxWidth(0.6f),
                colors = SliderDefaults.colors(
                    thumbColor = Color.Yellow,
                    activeTrackColor = Color.Yellow,
                    inactiveTrackColor = Color.White.copy(alpha = 0.3f)
                )
            )
        }
    }
}

/**
 * Rebuilds hardware config and (re)binds `preview` + `VideoCapture`. Any
 * `IllegalArgumentException`/`IllegalStateException`/`CameraException`/
 * `SecurityException`, or a rejected hardware config, is caught and reported
 * via [onError]; nothing escapes to crash the app.
 *
 * `updateHardwareConfig` only reports success after `bindToLifecycle` succeeds,
 * and never half-swaps `recorder`/`videoCapture`.
 */
@OptIn(ExperimentalCamera2Interop::class)
private fun bindCamera(
    provider: ProcessCameraProvider,
    lifecycleOwner: LifecycleOwner,
    previewView: PreviewView,
    bufferManager: VideoBufferManager,
    qualityLabel: String,
    is10BitHdr: Boolean
): Camera? {
    var boundCamera: Camera? = null
    try {
        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }
        val applied = bufferManager.updateHardwareConfig(qualityLabel, is10BitHdr) { candidateCapture ->
            provider.unbindAll()
            boundCamera = provider.bindToLifecycle(
                lifecycleOwner,
                SELECTED_CAMERA_SELECTOR,
                preview,
                candidateCapture
            )
        }
        if (!applied) {
            safeUnbindAll { provider.unbindAll() }
            return null
        }
        return boundCamera
    } catch (e: Exception) {
        safeUnbindAll { provider.unbindAll() }
        return null
    }
}

internal fun safeUnbindAll(unbindAll: () -> Unit) {
    try {
        unbindAll()
    } catch (t: Throwable) {
        // Best-effort cleanup; never mask the original error.
    }
}

private fun describeCombo(qualityLabel: String, is10BitHdr: Boolean): String =
    if (is10BitHdr) "$qualityLabel + 10-bit HDR" else qualityLabel
