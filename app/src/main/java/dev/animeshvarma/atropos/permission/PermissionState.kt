package dev.animeshvarma.atropos.permission

/**
 * Camera is required; microphone is optional and only decides whether the
 * recording has audio. Pure so the resume/denial logic is unit-testable.
 */
enum class PermissionStatus {
    /** First run: explain both permissions before asking. */
    ONBOARDING,

    /** Camera is blocked; nothing can be recorded until it is granted. */
    CAMERA_DENIED,

    /** Camera and microphone granted. */
    READY,

    /** Camera granted, microphone denied: records video silently. */
    READY_SILENT
}

data class PermissionSnapshot(
    val cameraGranted: Boolean = false,
    val audioGranted: Boolean = false,
    val cameraShowRationale: Boolean = false,
    val audioShowRationale: Boolean = false,
    val hasRequested: Boolean = false
)

fun resolvePermissionStatus(snapshot: PermissionSnapshot): PermissionStatus = when {
    snapshot.cameraGranted && snapshot.audioGranted -> PermissionStatus.READY
    snapshot.cameraGranted -> PermissionStatus.READY_SILENT
    !snapshot.hasRequested -> PermissionStatus.ONBOARDING
    else -> PermissionStatus.CAMERA_DENIED
}

/** Whether asking again can still show the system dialog (not "don't ask again"). */
fun canAskForCameraAgain(snapshot: PermissionSnapshot): Boolean =
    !snapshot.cameraGranted && snapshot.cameraShowRationale

/** Whether audio is available for recording; false means silent video. */
fun isAudioAvailable(snapshot: PermissionSnapshot): Boolean =
    snapshot.cameraGranted && snapshot.audioGranted
