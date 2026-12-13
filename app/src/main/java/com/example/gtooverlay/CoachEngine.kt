package com.example.gtooverlay

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The capture -> read -> simulate pipeline, owned by the process rather than by
 * an activity or a ViewModel.
 *
 * ## Why this exists
 *
 * The GO button lives in [OverlayService], which runs while the user is inside
 * the poker game — the activity is usually destroyed at that moment. The old
 * design wired GO to `CoachViewModel.captureAndAnalyze()` through a callback that
 * [MainActivity] registered and cleared on dispose, so once the user left the app
 * the callback was null and GO fell back to relaunching the activity. That is the
 * "GO dies after leaving the app" bug.
 *
 * Moving the pipeline here means GO works with no activity at all. The ViewModel
 * is now only a view over [state], so the in-app panel and the overlay show the
 * same result.
 */
object CoachEngine {

    private const val TAG = LlmClient.TAG_ENGINE

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _state = MutableStateFlow<UiState>(UiState.Idle)

    /** The current pipeline state. Collected by [CoachViewModel]. */
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** Debounce: one capture at a time, whichever button fired. */
    private val running = AtomicBoolean(false)

    val isBusy: Boolean get() = running.get()

    /**
     * Runs one capture and analysis.
     *
     * @param context any context; the application context is used internally.
     * @param onNeedsConsent invoked when screen capture has no live session, so the
     *   caller can show the system consent dialog. This is the exception path.
     */
    fun requestCapture(context: Context, onNeedsConsent: (() -> Unit)? = null) {
        val app = context.applicationContext

        if (!running.compareAndSet(false, true)) {
            Log.d(TAG, "tap ignored \u2014 analysis already running")
            return
        }

        scope.launch {
            try {
                val source = CaptureSettings.source(app)

                // Screen capture with no live session: ask for consent once, then
                // resume this capture when the service reports the session ready.
                if (source == CaptureSource.SCREEN && !ScreenCapture.isReady()) {
                    OverlayService.setStatus("Allow screen capture to continue")
                    if (onNeedsConsent != null) {
                        // CaptureService invokes this once the projection is live, so
                        // the tap the user already made is not lost.
                        OverlayService.onCaptureReady = {
                            OverlayService.onCaptureReady = null
                            requestCapture(app)
                        }
                        onNeedsConsent()
                    } else {
                        OverlayService.setStatus(
                            "Screen capture not set up \u2014 open GTO Coach and allow capture once"
                        )
                    }
                    return@launch
                }

                runOnce(app, source)
            } finally {
                running.set(false)
                OverlayService.setBusy(false)
            }
        }
    }

    /** Runs the pipeline against whichever source is selected. */
    private suspend fun runOnce(app: Context, source: CaptureSource) {
        _state.value = UiState.Busy("Capturing\u2026")
        OverlayService.setBusy(true)
        OverlayService.setStatus("Capturing\u2026")

        val shot: Bitmap? = try {
            when (source) {
                CaptureSource.SCREEN -> {
                    // The overlay is a system window and would appear in its own
                    // screenshot, covering part of the table. Hide it for the grab.
                    OverlayService.setPanelVisible(false)
                    try {
                        kotlinx.coroutines.delay(120)
                        ScreenCapture.grab()
                    } finally {
                        OverlayService.setPanelVisible(true)
                    }
                }
                CaptureSource.BACK_CAMERA -> CameraCapture.grab()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "capture failed: ${t.javaClass.simpleName}: ${t.message}", t)
            null
        }

        if (shot == null) {
            // Distinguish the two failures: a dead session needs a re-grant, a
            // missing frame just needs another tap.
            val message = when {
                source == CaptureSource.BACK_CAMERA ->
                    "Camera capture failed \u2014 check camera permission, then tap GO again"
                ScreenCapture.state == ScreenCapture.State.ENDED ->
                    "Screen capture session ended \u2014 tap GO to re-allow it"
                ScreenCapture.state == ScreenCapture.State.NEVER_GRANTED ->
                    "Screen capture not set up \u2014 open GTO Coach and allow capture once"
                else -> "No frame captured \u2014 tap GO again"
            }
            fail(message)
            return
        }

        _state.value = UiState.Busy("Reading table\u2026")
        OverlayService.setStatus("Reading table\u2026")

        val hand: HandState = try {
            val hint = ScreenReaderService.latestScreenText()
            LlmClient.parseTableFromImage(shot, hint)
        } catch (t: Throwable) {
            shot.recycle()
            fail(humanize(t))
            return
        }

        _state.value = UiState.Busy("Simulating\u2026")
        OverlayService.setStatus("Simulating\u2026")

        val eq: EquityResult
        val advice: String
        try {
            eq = withContext(Dispatchers.Default) { Poker.equityOf(hand) }
            advice = Heuristic.advise(hand, eq)
        } catch (t: Throwable) {
            Log.e(TAG, "engine failed: ${t.javaClass.simpleName}: ${t.message}", t)
            shot.recycle()
            fail("Engine error \u2014 ${t.message ?: "unknown"}")
            return
        }

        _state.value = UiState.Result(hand, eq, advice, shot, explained = false)
        pushToOverlay(hand, eq, advice)
    }

    /** Re-runs the simulation for an edited hand, keeping the screenshot. */
    fun recompute(hand: HandState) {
        if (running.get()) return
        val previous = _state.value as? UiState.Result
        val shot = previous?.screenshot
        scope.launch {
            try {
                _state.value = UiState.Busy("Simulating\u2026")
                val eq = withContext(Dispatchers.Default) { Poker.equityOf(hand) }
                val advice = Heuristic.advise(hand, eq)
                _state.value = UiState.Result(hand, eq, advice, shot, explained = false)
                pushToOverlay(hand, eq, advice)
            } catch (t: Throwable) {
                Log.e(TAG, "recompute failed: ${t.message}", t)
                fail(humanize(t))
            }
        }
    }

    /** Asks Gemini for a plain-language explanation of the current result. */
    fun explain() {
        val r = _state.value as? UiState.Result ?: return
        if (r.explaining) return
        scope.launch {
            try {
                _state.value = r.copy(explaining = true)
                val prose = LlmClient.analyze(r.hand, r.equity)
                _state.value = r.copy(analysis = prose, explained = true, explaining = false)
            } catch (t: Throwable) {
                _state.value = r.copy(analysis = humanize(t), explaining = false)
            }
        }
    }

    private fun fail(message: String) {
        _state.value = UiState.Error(message)
        OverlayService.setStatus(message)
        if (OverlayService.isShowing()) OverlayService.update(message)
    }

    private fun pushToOverlay(hand: HandState, eq: EquityResult, advice: String) {
        if (!OverlayService.isShowing()) return
        val text = buildString {
            appendLine("${hand.hero_cards.joinToString(" ")}  |  ${hand.board.joinToString(" ").ifBlank { "preflop" }}")
            appendLine("Equity %.1f%%".format(eq.equity * 100))
            if (hand.to_call_bb > 0 && eq.potOdds != null)
                appendLine("Pot odds %.1f%%".format(eq.potOdds * 100))
            append(advice)
        }
        OverlayService.update(text)
        OverlayService.setStatus("")
    }

    private fun humanize(t: Throwable): String = when (t) {
        is TableReadException -> {
            Log.e(LlmClient.TAG_HAND, "stage=${t.stage} detail=${t.detail}")
            TABLE_UNREADABLE
        }
        is RateLimitedException -> t.message ?: "API error 429 \u2014 rate limited"
        is ApiException -> t.message ?: "API error"
        is ScreenCapture.CaptureUnavailableException -> t.message ?: "Capture unavailable"
        is CameraCapture.CameraUnavailableException -> t.message ?: "Camera unavailable"
        else -> t.message?.takeIf { it.isNotBlank() } ?: "Something went wrong \u2014 retry"
    }
}
