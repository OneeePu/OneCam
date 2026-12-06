package com.onecam.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.onecam.app.ui.OneCamScreen
import com.onecam.app.ui.theme.OneCamTheme

class MainActivity : ComponentActivity() {

    private var cameraGranted by mutableStateOf(false)
    private var audioGranted by mutableStateOf(false)
    private var storageGranted by mutableStateOf(false)

    private val requiredPermissions: Array<String>
        get() = buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }.toTypedArray()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionState()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        refreshPermissionState()
        if (!cameraGranted) {
            permissionLauncher.launch(requiredPermissions)
        }

        setContent {
            OneCamTheme {
                OneCamScreen(
                    hasCameraPermission = cameraGranted,
                    hasAudioPermission = audioGranted,
                    hasStoragePermission = storageGranted,
                    storageRequired = Build.VERSION.SDK_INT <= Build.VERSION_CODES.P,
                    canAskAgain = canAskAgain(),
                    onRequestPermissions = { permissionLauncher.launch(requiredPermissions) },
                    onOpenSettings = { openAppSettings() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionState()
    }

    private fun refreshPermissionState() {
        cameraGranted = isGranted(Manifest.permission.CAMERA)
        audioGranted = isGranted(Manifest.permission.RECORD_AUDIO)
        storageGranted = Build.VERSION.SDK_INT > Build.VERSION_CODES.P ||
            isGranted(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /**
     * true bila sistem masih boleh menampilkan dialog izin (belum
     * "jangan tanya lagi") untuk izin yang saat ini kurang.
     */
    private fun canAskAgain(): Boolean = when {
        !cameraGranted -> shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        Build.VERSION.SDK_INT <= Build.VERSION_CODES.P && !storageGranted ->
            shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        else -> true
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }
}
