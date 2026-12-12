package com.example.gtooverlay

import android.app.Activity
import android.content.Intent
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

    /**
     * Set when the overlay's GO button had to relaunch the activity.
     *
     * Compose state, not a plain Boolean, so a relaunch that arrives through
     * [onNewIntent] while the screen is already composed is still observed.
     */
    private val pendingAnalyze = mutableStateOf(false)

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        // LlmClient is an object and needs a Context to reach SharedPreferences.
        LlmClient.init(this)
        pendingAnalyze.value = intent?.getBooleanExtra(EXTRA_ANALYZE, false) == true
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                App()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingAnalyze.value = intent.getBooleanExtra(EXTRA_ANALYZE, false)
    }

    /**
     * The pending-analyze flag, for the composable that reacts to it.
     *
     * This is a method rather than a public field because the reader is [App], a
     * top-level function in this file — and in Kotlin a `private` member of a class
     * is class-private, NOT file-private, so a top-level function cannot touch it.
     * Exposing this one accessor keeps the flag itself private.
     */
    fun pendingAnalyzeState(): State<Boolean> = pendingAnalyze

    /** Reads and clears the flag in one step, so a relaunch is handled exactly once. */
    fun consumePendingAnalyze(): Boolean {
        val pending = pendingAnalyze.value
        pendingAnalyze.value = false
        return pending
    }

    companion object {
        const val EXTRA_ANALYZE = "analyze"
    }
}

@Composable
private fun App(vm: CoachViewModel = viewModel()) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val mpm = ctx.getSystemService(MediaProjectionManager::class.java)!!

    // Simple two-screen switch: the main screen and the API-key settings screen.
    // Settings is drawn on top rather than replacing the tree, so the main screen's
    // state (permission flags, coach result) survives a trip into Settings and back.
    var showSettings by remember { mutableStateOf(false) }

    // Re-read permission state whenever we come back from a system settings screen.
    var accessibilityOn by remember { mutableStateOf(ScreenReaderService.isEnabled()) }
    var overlayOn by remember { mutableStateOf(OverlayService.canDrawOverlays(ctx)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accessibilityOn = ScreenReaderService.isEnabled()
                overlayOn = OverlayService.canDrawOverlays(ctx)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // The overlay's GO button calls straight into the ViewModel. Registered for as
    // long as this screen is composed; cleared on dispose so a dead ViewModel is
    // never invoked.
    DisposableEffect(vm) {
        OverlayService.onAnalyze = { vm.captureAndAnalyze() }
        onDispose { OverlayService.onAnalyze = null }
    }

    // MediaProjection consent. On grant we start the foreground service that owns
    // the projection, then run the capture the user asked for. Nothing is captured
    // unless a tap got us here.
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            val i = Intent(ctx, CaptureService::class.java)
                .putExtra(CaptureService.EXTRA_CODE, res.resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data)
            ContextCompat.startForegroundService(ctx, i)
            scope.launch {
                // The service needs a moment to create the projection before grab().
                delay(500)
                vm.captureAndAnalyze()
            }
        } else {
            // Declined: say so on the overlay rather than failing silently.
            OverlayService.setStatus("Screen capture permission denied")
        }
    }

    /**
     * The one entry point for a capture from the in-app panel. If the projection
     * session is not active yet, ask for it once and continue after the grant.
     */
    val requestCapture: () -> Unit = {
        if (ScreenCapture.isReady()) vm.captureAndAnalyze()
        else launcher.launch(mpm.createScreenCaptureIntent())
    }

    // A GO tap that had to relaunch the activity lands here. Keyed on the flag so a
    // relaunch delivered through onNewIntent is picked up too, not only the first one.
    val activity = ctx as? MainActivity
    // Reading .value here subscribes this composable to the flag, so a relaunch that
    // arrives through onNewIntent re-runs the effect below.
    val pendingAnalyze = activity?.pendingAnalyzeState()?.value == true
    LaunchedEffect(pendingAnalyze) {
        if (pendingAnalyze && activity?.consumePendingAnalyze() == true) {
            requestCapture()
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
            Text("API key", color = Color(0xFFDDE7E1), fontSize = 13.sp)
        }

        Box(Modifier.align(Alignment.BottomCenter)) {
            CoachOverlay(vm, onCaptureClick = requestCapture)
        }

        if (showSettings) {
            SettingsScreen(onBack = { showSettings = false })
        }
    }
}
