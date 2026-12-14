package dev.animeshvarma.atropos.ui.screens

import android.util.Log
import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.animeshvarma.atropos.AtroposViewModel
import dev.animeshvarma.atropos.camera.CameraPreviewBase
import dev.animeshvarma.atropos.camera.VideoBufferManager
import dev.animeshvarma.atropos.model.AppMode
import dev.animeshvarma.atropos.model.AtroposUiState
import dev.animeshvarma.atropos.camera.CameraCombination
import dev.animeshvarma.atropos.camera.OFFERED_FPS
import dev.animeshvarma.atropos.ui.components.LiquidRecordButtons
import dev.animeshvarma.atropos.ui.components.SnapshotPromptDialog
import dev.animeshvarma.atropos.ui.components.StopWarningDialog
import dev.animeshvarma.atropos.ui.components.formatTime

/**
 * Height-constrained, scrollable Material 3 settings dialog. Fixes landscape
 * clipping (Realme 7 2400x1080) where fps/OIS rows fell outside a fixed-height
 * dialog. Every row is reachable at small heights.
 */
@Composable
private fun ScrollableSettingsDialog(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        val configuration = LocalConfiguration.current
        val maxHeight = (configuration.screenHeightDp * 0.85f).dp
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth().heightIn(max = maxHeight)
        ) {
            // Whole dialog body scrolls; every row and Done are reachable even at 1080px
            // landscape heights. D2: options stay visible, enabled state changes.
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(icon, contentDescription = null)
                    Text(title, style = MaterialTheme.typography.headlineSmall)
                }
                Spacer(modifier = Modifier.height(16.dp))
                content()
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("Done") }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AtroposAppOrchestrator(viewModel: AtroposViewModel, isAudioAvailable: Boolean = true) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val bufferManager = remember { VideoBufferManager(context) }
    val snackbarHostState = remember { SnackbarHostState() }

    // UI surface for Save All failures: state is shown once, then cleared.
    LaunchedEffect(uiState.saveAllError) {
        val message = uiState.saveAllError ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.clearSaveAllError()
    }

    // UI Flags for floating dialogs over the active background recording
    var showSnapshotDialog by remember { mutableStateOf(false) }
    var showStopDialog by remember { mutableStateOf(false) }

    // Floating Camera Controls State
    var isDrawerOpen by remember { mutableStateOf(false) }
    var isTorchOn by remember { mutableStateOf(false) }
    var showGrid by remember { mutableStateOf(false) }
    var isMicMuted by remember { mutableStateOf(false) }
    var showExposureSlider by remember { mutableStateOf(false) }

    var showCameraSettings by remember { mutableStateOf(false) }
    var showImageSettings by remember { mutableStateOf(false) }

    LaunchedEffect(bufferManager) {
        bufferManager.onSizeUpdated = { sizeMb -> viewModel.updateRealSize(sizeMb) }
    }

    // Visible surface for camera errors instead of a crash
    LaunchedEffect(uiState.cameraError) {
        val message = uiState.cameraError
        if (message != null) {
            snackbarHostState.showSnackbar(message)
            viewModel.setCameraError(null)
        }
    }
    // One-shot notices (e.g. HDR fps downgrade) survive rebind and are consumed once.
    LaunchedEffect(uiState.notice?.id) {
        val notice = uiState.notice ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(notice.message)
        viewModel.consumeNotice(notice.id)
    }

    Box(modifier = Modifier.fillMaxSize()) {

        // LAYER 1: The Camera Engine
        if (uiState.currentMode != AppMode.EDITOR) {
            CameraPreviewBase(
                uiState = uiState,
                bufferManager = bufferManager,
                isTorchOn = isTorchOn,
                showGridLines = showGrid,
                showExposureSlider = showExposureSlider,
                onCameraCapabilitiesChanged = { viewModel.setCameraCapabilities(it) },
                onCameraError = { viewModel.setCameraError(it) },
                onCombinationBound = { viewModel.setLastKnownGoodCombination(it) },
                onCombinationRejected = { viewModel.markCombinationRejected(it) },
                onRecordingAborted = { viewModel.stopRecording() }
            )
        }

        // LAYER 2: The Pitch Black OLED Battery Saver
        AnimatedVisibility(
            visible = uiState.currentMode == AppMode.RECORDING_ASLEEP,
            enter = fadeIn(), exit = fadeOut()
        ) {
            val interactionSource = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null
                    ) { viewModel.wakeUp() },
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(32.dp),
                    modifier = Modifier.padding(bottom = 64.dp)
                ) {
                    LoadingIndicator(
                        modifier = Modifier.scale(1.4f).alpha(0.3f),
                        color = MaterialTheme.colorScheme.primary
                    )

                    Text(
                        text = "Recording...\nTap anywhere to wake screen",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                        color = Color.White.copy(alpha = 0.4f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
            }
        }

        // LAYER 3: The Controls (HUD, Record Buttons, Side Panel)
        if (uiState.currentMode in listOf(AppMode.RECORDING_AWAKE, AppMode.RECORDING_ASLEEP, AppMode.IDLE)) {
            val isRecordingOrAsleep = uiState.currentMode != AppMode.IDLE

            Box(modifier = Modifier.fillMaxSize().padding(24.dp)) {

                // --- TOP: HUD CHIP ---
                AnimatedVisibility(
                    visible = isRecordingOrAsleep, enter = fadeIn(), exit = fadeOut(),
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 32.dp)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text(
                            text = "${formatTime(uiState.recordingDurationMs)} | ${formatTime(uiState.currentBufferDurationMs)}",
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                // --- RIGHT SIDE: PREMIUM M3 DRAWER ---
                // Only show side controls if awake or idle
                if (uiState.currentMode != AppMode.RECORDING_ASLEEP) {
                    Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {

                            // The Trigger Button (Sleek M3 FilledIconButton)
                            FilledIconButton(
                                onClick = { isDrawerOpen = !isDrawerOpen },
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f),
                                    contentColor = MaterialTheme.colorScheme.onSurface
                                )
                            ) {
                                Icon(
                                    imageVector = if (isDrawerOpen) Icons.AutoMirrored.Filled.KeyboardArrowRight else Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                                    contentDescription = "Toggle Camera Controls"
                                )
                            }

                            // The Expanding Control Pill
                            AnimatedVisibility(
                                visible = isDrawerOpen,
                                enter = expandHorizontally(expandFrom = Alignment.End) + fadeIn(),
                                exit = shrinkHorizontally(shrinkTowards = Alignment.End) + fadeOut()
                            ) {
                                Surface(
                                    modifier = Modifier.padding(start = 8.dp),
                                    shape = RoundedCornerShape(24.dp), // Premium pill shape
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f),
                                    tonalElevation = 6.dp
                                ) {
                                    Column(
                                        modifier = Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        IconButton(onClick = { isTorchOn = !isTorchOn }) {
                                            Icon(if (isTorchOn) Icons.Default.FlashlightOn else Icons.Default.FlashlightOff, "Flash")
                                        }
                                        // D2: the control stays visible; when the mic is denied it is
                                        // disabled and explained rather than hidden.
                                        IconButton(
                                            onClick = {
                                                isMicMuted = !isMicMuted
                                                bufferManager.setMicMuted(isMicMuted)
                                            },
                                            enabled = isAudioAvailable
                                        ) {
                                            Icon(
                                                if (isMicMuted) Icons.Default.MicOff else Icons.Default.Mic,
                                                if (isAudioAvailable) "Microphone" else "Microphone (permission denied)"
                                            )
                                        }
                                        IconButton(onClick = { showGrid = !showGrid }) {
                                            Icon(
                                                Icons.Default.Grid4x4,
                                                "Grid",
                                                tint = if (showGrid) MaterialTheme.colorScheme.primary else LocalContentColor.current
                                            )
                                        }

                                        HorizontalDivider(modifier = Modifier.width(32.dp).padding(vertical = 8.dp))

                                        IconButton(onClick = { showCameraSettings = true; isDrawerOpen = false }) {
                                            Icon(Icons.Default.Settings, "Camera Settings")
                                        }
                                        IconButton(onClick = { showImageSettings = true; isDrawerOpen = false }) {
                                            Icon(Icons.Default.Tune, "Image Settings")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (!isAudioAvailable) {
                    Surface(
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 112.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text(
                            "Microphone permission denied — recording silently",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }

                // --- BOTTOM: LIQUID RECORD BUTTONS ---
                Box(modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 32.dp)) {
                    LiquidRecordButtons(
                        isRecording = isRecordingOrAsleep,
                        onStart = { viewModel.startRecording() },
                        onStop = {
                            viewModel.wakeUp()
                            showStopDialog = true
                        },
                        onSnapshot = {
                            viewModel.wakeUp()
                            showSnapshotDialog = true
                        }
                    )
                }
            }
        }

        // LAYER 4: M3 Settings Dialogs
        // LAYER 4: M3 Settings Dialogs
        if (showCameraSettings) {
            CameraSettingsDialog(
                uiState = uiState,
                onDismiss = { showCameraSettings = false },
                onQuality = { viewModel.setVideoQuality(it) },
                onFps = { viewModel.setFps(it) },
                onOis = { viewModel.setOisEnabled(it) }
            )
        }

        if (showImageSettings) {
            AlertDialog(
                onDismissRequest = { showImageSettings = false },
                icon = { Icon(Icons.Default.Tune, contentDescription = null) },
                title = { Text("Image Settings") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("10-Bit HDR Video", style = MaterialTheme.typography.bodyLarge)
                            Switch(
                                checked = uiState.is10BitHdr,
                                // Disable when the camera advertises no 10-bit HDR dynamic range
                                enabled = uiState.cameraCapabilities.supports10BitHdr,
                                onCheckedChange = { viewModel.set10BitHdr(it) } // Linked
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Exposure Slider Overlay", style = MaterialTheme.typography.bodyLarge)
                            Switch(checked = showExposureSlider, onCheckedChange = { showExposureSlider = it })
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showImageSettings = false }) { Text("Done") }
                }
            )
        }


        // LAYER 5: Action Dialogs & Editor
        if (showSnapshotDialog) {
            SnapshotPromptDialog(
                onEditSnippet = {
                    showSnapshotDialog = false
                    Toast.makeText(context, "Finalizing files, please wait...", Toast.LENGTH_SHORT).show()
                    bufferManager.pauseForSnapshot { viewModel.proceedToEditor() }
                },
                onSaveFullBuffer = {
                    showSnapshotDialog = false
                    Toast.makeText(context, "Saving Full Buffer to Gallery...", Toast.LENGTH_SHORT).show()
                    bufferManager.pauseForSnapshot {
                        bufferManager.exportBufferToGallery(
                            onComplete = {
                                viewModel.stopRecording()
                                Toast.makeText(context, "Saved Successfully!", Toast.LENGTH_LONG).show()
                            },
                            onError = { e ->
                                // Keep the raw chunks and resume recording; surface the failure visibly.
                                Log.w("AtroposSaveAll", "Save All failed: ${e.javaClass.simpleName}: ${e.message}", e)
                                viewModel.saveAllFailed(e)
                                // Do not restart a session the user stopped during the export.
                                val mode = viewModel.uiState.value.currentMode
                                if (mode == AppMode.RECORDING_AWAKE || mode == AppMode.RECORDING_ASLEEP) {
                                    bufferManager.startRollingBuffer()
                                }
                            }
                        )
                    }
                },
                onCancel = {
                    showSnapshotDialog = false
                    viewModel.startSleepTimer()
                }
            )
        }

        if (showStopDialog) {
            StopWarningDialog(
                onStopConfirm = {
                    showStopDialog = false
                    viewModel.stopRecording()
                },
                onCancel = {
                    showStopDialog = false
                    viewModel.startSleepTimer()
                }
            )
        }

        if (uiState.currentMode == AppMode.EDITOR) {
            EditorScreen(
                uiState = uiState,
                bufferFiles = bufferManager.getBufferedFiles(),
                onProceed = { viewModel.stopRecording() },
                onCutFurther = { }
            )
        }

        // Visible camera error/notice and Save All failure surface (Material 3 snackbar)
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp)
        )
    }
}

/** Camera settings dialog, extracted so its enabled/selected states are testable. */
@Composable
internal fun CameraSettingsDialog(
    uiState: AtroposUiState,
    onDismiss: () -> Unit,
    onQuality: (String) -> Unit,
    onFps: (Int) -> Unit,
    onOis: (Boolean) -> Unit
) {
    ScrollableSettingsDialog(
        title = "Camera Settings",
        icon = Icons.Default.Settings,
        onDismiss = onDismiss
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(
                "Changes apply when not actively recording.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Resolution", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("HD", "FHD", "4K").forEach { res ->
                        FilterChip(
                            selected = uiState.videoQuality == res,
                            enabled = uiState.currentMode == AppMode.IDLE && resolutionOptionEnabled(uiState, res),
                            onClick = { onQuality(res) },
                            label = { Text(res) }
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Frame Rate", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    visibleFpsOptions(uiState).forEach { fps ->
                        FilterChip(
                            selected = uiState.fps == fps,
                            enabled = uiState.currentMode == AppMode.IDLE && fpsOptionEnabled(uiState, fps),
                            onClick = { onFps(fps) },
                            label = { Text("${fps}fps") }
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "Optical Stabilization",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = uiState.isOisEnabled,
                        enabled = uiState.currentMode == AppMode.IDLE && uiState.cameraCapabilities.supportsOis,
                        onCheckedChange = onOis
                    )
                }
                if (!uiState.cameraCapabilities.supportsOis) {
                    Text(
                        "Not supported by this camera",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** All offered fps options are rendered (visible-and-disabled, never hidden). */
internal fun visibleFpsOptions(@Suppress("UNUSED_PARAMETER") uiState: AtroposUiState): List<Int> = OFFERED_FPS

/** Labels rendered for the fps row, e.g. `["24fps","30fps","60fps"]`. */
internal fun visibleFpsLabels(uiState: AtroposUiState): List<String> = visibleFpsOptions(uiState).map { "${it}fps" }

/** Whether the fps chip is enabled: supported quality x fps x HDR tuple and not rejected this session. */
internal fun fpsOptionEnabled(uiState: AtroposUiState, fps: Int): Boolean {
    val caps = uiState.cameraCapabilities
    val quality = uiState.videoQuality ?: return false
    // 10-bit HDR is capped per quality (Pixel 9 HAL rejects fps > 30 under Hlg10).
    if (uiState.is10BitHdr && fps > caps.hdrFpsCeilingFor(quality)) return false
    return caps.isCombinationSupported(quality, fps, uiState.is10BitHdr) &&
        CameraCombination(quality, fps, uiState.is10BitHdr) !in uiState.rejectedCombinations
}

/**
 * Whether a resolution chip is enabled: supported under the current HDR mode and
 * its current tuple not rejected this session. Disabled chips stay visible.
 */
internal fun resolutionOptionEnabled(uiState: AtroposUiState, quality: String): Boolean {
    val caps = uiState.cameraCapabilities
    val hdr = uiState.is10BitHdr
    if (!caps.isQualitySupported(quality, hdr)) return false
    return CameraCombination(quality, uiState.fps, hdr) !in uiState.rejectedCombinations
}
