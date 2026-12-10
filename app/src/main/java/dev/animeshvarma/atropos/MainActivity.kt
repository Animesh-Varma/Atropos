package dev.animeshvarma.atropos

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.ViewModelProvider
import dev.animeshvarma.atropos.permission.PermissionSnapshot
import dev.animeshvarma.atropos.permission.PermissionStatus
import dev.animeshvarma.atropos.permission.canAskForCameraAgain
import dev.animeshvarma.atropos.permission.resolvePermissionStatus
import dev.animeshvarma.atropos.ui.screens.AtroposAppOrchestrator
import dev.animeshvarma.atropos.ui.screens.PermissionDeniedScreen
import dev.animeshvarma.atropos.ui.screens.PermissionOnboardingScreen
import dev.animeshvarma.atropos.ui.theme.AtroposTheme

class MainActivity : ComponentActivity() {

    private lateinit var viewModel: AtroposViewModel

    /** True once the system permission dialog has been shown at least once. */
    private var hasRequestedPermissions by mutableStateOf(false)

    /** Re-read on every resume so returning from system settings recovers without a relaunch. */
    private var permissionSnapshot by mutableStateOf(PermissionSnapshot())

    private val permissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasRequestedPermissions = true
        permissionSnapshot = readPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        viewModel = ViewModelProvider(this)[AtroposViewModel::class.java]
        // Persisted, not just saved-instance-state: the denied screen (and its
        // Open settings route) must survive a cold start, not only a rotation.
        hasRequestedPermissions = getSharedPreferences(PERMISSION_PREFS, MODE_PRIVATE)
            .getBoolean(KEY_REQUESTED, false)
        permissionSnapshot = readPermissions()

        setContent {
            AtroposTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val status = resolvePermissionStatus(permissionSnapshot)
                    when (status) {
                        PermissionStatus.ONBOARDING -> PermissionOnboardingScreen(
                            onContinue = { requestPermissions() }
                        )

                        PermissionStatus.CAMERA_DENIED -> PermissionDeniedScreen(
                            snapshot = permissionSnapshot,
                            canAskAgain = canAskForCameraAgain(permissionSnapshot),
                            onTryAgain = { requestPermissions() },
                            onOpenSettings = { openAppSettings() }
                        )

                        PermissionStatus.READY, PermissionStatus.READY_SILENT ->
                            AtroposAppOrchestrator(
                                viewModel = viewModel,
                                isAudioAvailable = status == PermissionStatus.READY
                            )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Re-check on every resume: recovery from system settings needs no relaunch.
        permissionSnapshot = readPermissions()
    }

    private fun requestPermissions() {
        hasRequestedPermissions = true
        getSharedPreferences(PERMISSION_PREFS, MODE_PRIVATE).edit {
            putBoolean(KEY_REQUESTED, true)
        }
        permissionLauncher.launch(permissions)
    }

    private fun readPermissions(): PermissionSnapshot {
        val camera = granted(Manifest.permission.CAMERA)
        val audio = granted(Manifest.permission.RECORD_AUDIO)
        return PermissionSnapshot(
            cameraGranted = camera,
            audioGranted = audio,
            cameraShowRationale = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA),
            audioShowRationale = shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO),
            hasRequested = hasRequestedPermissions
        )
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun openAppSettings() {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)
            )
        )
    }

    private companion object {
        const val PERMISSION_PREFS = "permission_state"
        const val KEY_REQUESTED = "has_requested_permissions"
    }
}
