package com.example.gtooverlay

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        // LlmClient is an object and needs a Context to reach SharedPreferences.
        LlmClient.init(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                App()
            }
        }
    }
}

@Composable
private fun App(vm: CoachViewModel = viewModel()) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val mpm = ctx.getSystemService(MediaProjectionManager::class.java)!!

    // Simple two-screen switch: the main screen and the settings screen.
    // Settings is drawn on top rather than replacing the tree, so the main screen's
    // state (permission flags, coach result) survives a trip into Settings and back.
    var showSettings by remember { mutableStateOf(false) }

    // Re-read permission state whenever we come back from a system settings screen.
    var accessibilityOn by remember { mutableStateOf(ScreenReaderService.isEnabled()) }
    var overlayOn by remember { mutableStateOf(OverlayService.canDrawOverlays(ctx)) }
    var captureSource by remember { mutableStateOf(CaptureSettings.source(ctx)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accessibilityOn = ScreenReaderService.isEnabled()
                overlayOn = OverlayService.canDrawOverlays(ctx)
                captureSource = CaptureSettings.source(ctx)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // MediaProjection consent. On grant we start the foreground service that owns
    // the projection; the service then runs the capture that was waiting on it.
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            val i = Intent(ctx, CaptureService::class.java)
                .putExtra(CaptureService.EXTRA_CODE, res.resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data)
            ContextCompat.startForegroundService(ctx, i)
        } else {
            // Declined: say so on the overlay rather than failing silently.
            OverlayService.setStatus("Screen capture permission denied")
        }
    }

    // Camera permission for the back-camera source. On grant the camera service
    // starts; on refusal the user is told and the toggle is turned back off.
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            CameraService.start(ctx, CameraService.LENS_BACK)
        } else {
            CaptureSettings.setSource(ctx, CaptureSource.SCREEN)
            captureSource = CaptureSource.SCREEN
            OverlayService.setStatus("Camera permission denied \u2014 using screen capture")
        }
    }

    /**
     * The one entry point for a capture from the in-app panel.
     *
     * Screen capture with no live session asks for consent once; the camera source
     * asks for CAMERA permission if it is missing. Everything else runs directly.
     */
    val requestCapture: () -> Unit = {
        when (captureSource) {
            CaptureSource.BACK_CAMERA -> {
                val granted = ContextCompat.checkSelfPermission(
                    ctx, Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    cameraLauncher.launch(Manifest.permission.CAMERA)
                } else {
                    if (!CameraCapture.isRunning) CameraService.start(ctx, CameraService.LENS_BACK)
                    CoachEngine.requestCapture(ctx)
                }
            }
            CaptureSource.SCREEN -> {
                if (ScreenCapture.isReady()) {
                    CoachEngine.requestCapture(ctx)
                } else {
                    launcher.launch(mpm.createScreenCaptureIntent())
                }
            }
        }
    }

    // Keep the camera service in step with the setting while this screen is open.
    LaunchedEffect(captureSource) {
        if (captureSource == CaptureSource.BACK_CAMERA) {
            val granted = ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) CameraService.start(ctx, CameraService.LENS_BACK)
        } else {
            CameraService.stop(ctx)
        }
    }

    Box(
        Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(Color(0xFF0B3B2E), Color(0xFF06110D)))
        )
    ) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("YOUR TABLE", color = Color(0x33FFFFFF), fontSize = 28.sp)
            Text("(your poker app renders here)", color = Color(0x22FFFFFF), fontSize = 12.sp)

            Spacer(Modifier.height(28.dp))

            // Standard, Google-documented deep links into the two system settings screens.
            OutlinedButton(
                onClick = {
                    runCatching {
                        ctx.startActivity(
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            ) {
                Text(
                    if (accessibilityOn) "Screen reading: ON" else "Enable screen reading",
                    fontSize = 12.sp
                )
            }

            Spacer(Modifier.height(8.dp))

            OutlinedButton(
                onClick = {
                    if (OverlayService.canDrawOverlays(ctx)) {
                        OverlayService.show(ctx, "Tap GO to read the table")
                        overlayOn = true
                    } else {
                        runCatching {
                            ctx.startActivity(
                                OverlayService.requestIntent(ctx)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                }
            ) {
                Text(
                    if (overlayOn) "Overlay: ON \u00b7 tap to show" else "Enable overlay",
                    fontSize = 12.sp
                )
            }

            Spacer(Modifier.height(8.dp))

            // One-time setup for screen capture. After this the session lives in
            // CaptureService and GO keeps working across app switches.
            OutlinedButton(
                onClick = {
                    if (ScreenCapture.isReady()) {
                        OverlayService.setStatus("Screen capture ready")
                    } else {
                        launcher.launch(mpm.createScreenCaptureIntent())
                    }
                }
            ) {
                Text(
                    if (ScreenCapture.isReady()) "Screen capture: READY"
                    else "Allow screen capture (once)",
                    fontSize = 12.sp
                )
            }
        }

        // Settings entry, top-right so it never collides with the coach card.
        OutlinedButton(
            onClick = { showSettings = true },
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(16.dp)
                .heightIn(min = 48.dp),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text("Settings", color = Color(0xFFDDE7E1), fontSize = 13.sp)
        }

        Box(Modifier.align(Alignment.BottomCenter)) {
            CoachOverlay(vm, onCaptureClick = requestCapture)
        }

        if (showSettings) {
            SettingsScreen(
                onBack = { showSettings = false },
                onSourceChanged = { captureSource = it }
            )
        }
    }
}
