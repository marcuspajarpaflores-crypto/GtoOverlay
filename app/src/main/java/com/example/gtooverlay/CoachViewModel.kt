package com.example.gtooverlay

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

sealed interface UiState {
    data object Idle : UiState
    data class Busy(val step: String) : UiState
    data class Result(
        val hand: HandState,
        val equity: EquityResult,
        val analysis: String,
        val screenshot: Bitmap?,
        val explained: Boolean = false,
        val explaining: Boolean = false
    ) : UiState
    data class Error(val message: String) : UiState
}

class CoachViewModel : ViewModel() {
    var ui by mutableStateOf<UiState>(UiState.Idle); private set
    var overlayVisible by mutableStateOf(true); private set

    /**
     * Debounce guard. A tap that arrives while a capture/analysis is already in
     * flight is ignored. This is an AtomicBoolean rather than a check on [ui]
     * because the overlay button and the in-app button can both fire, and the
     * state write is not atomic with the read.
     */
    private val running = AtomicBoolean(false)

    /** True while a capture is in flight; drives the overlay button's "Working…" state. */
    val isBusy: Boolean get() = running.get()

    /**
     * Capture ONE frame -> read -> simulate. Called only from an explicit tap.
     *
     * There is no timer, no repeating loop and no automatic trigger anywhere in
     * this class: every call to this function is one user tap, and it produces
     * exactly one screenshot.
     */
    fun captureAndAnalyze() {
        // Debounce: drop the tap if a run is already in progress.
        if (!running.compareAndSet(false, true)) {
            Log.d(LlmClient.TAG_ENGINE, "tap ignored \u2014 analysis already running")
            return
        }
        viewModelScope.launch {
            try {
                runOnce()
            } finally {
                running.set(false)
                OverlayService.setBusy(false)
            }
        }
    }

    private suspend fun runOnce() {
        // ---- capture exactly one frame -------------------------------------
        ui = UiState.Busy("Capturing\u2026")
        OverlayService.setBusy(true)
        OverlayService.setStatus("Capturing\u2026")

        // Hide the overlay for the grab so the panel is not in its own screenshot.
        overlayVisible = false
        delay(120)
        val shot: Bitmap? = try {
            ScreenCapture.grab()
        } catch (t: Throwable) {
            Log.e(LlmClient.TAG_ENGINE, "capture failed: ${t.javaClass.simpleName}: ${t.message}", t)
            null
        } finally {
            overlayVisible = true
        }

        if (shot == null) {
            fail("Screen capture failed \u2014 grant capture permission, then tap GO again")
            return
        }

        // ---- read the table from that one frame ----------------------------
        ui = UiState.Busy("Reading table\u2026")
        OverlayService.setStatus("Reading table\u2026")

        val hand: HandState = try {
            // The screenshot is the primary input: a canvas-rendered table has no
            // accessibility text. Screen text is only a hint, and may be empty.
            val hint = ScreenReaderService.latestScreenText()
            LlmClient.parseTableFromImage(shot, hint)
        } catch (t: Throwable) {
            fail(humanize(t))
            return
        }

        // ---- simulate ------------------------------------------------------
        ui = UiState.Busy("Simulating\u2026")
        OverlayService.setStatus("Simulating\u2026")

        val eq: EquityResult
        val advice: String
        try {
            eq = withContext(Dispatchers.Default) { Poker.equityOf(hand) }
            advice = Heuristic.advise(hand, eq)
        } catch (t: Throwable) {
            Log.e(LlmClient.TAG_ENGINE, "engine failed: ${t.javaClass.simpleName}: ${t.message}", t)
            fail("Engine error \u2014 ${t.message ?: "unknown"}")
            return
        }

        ui = UiState.Result(hand, eq, advice, shot, explained = false)
        pushToOverlay(hand, eq, advice)
    }

    /** Show the failure on the overlay and in the panel, and clear the busy state. */
    private fun fail(message: String) {
        ui = UiState.Error(message)
        OverlayService.setStatus(message)
        pushErrorToOverlay(message)
    }

    fun explain() {
        val r = ui as? UiState.Result ?: return
        if (r.explaining) return
        viewModelScope.launch {
            try {
                ui = r.copy(explaining = true)
                val prose = LlmClient.analyze(r.hand, r.equity)
                ui = r.copy(analysis = prose, explained = true, explaining = false)
            } catch (t: Throwable) {
                ui = r.copy(analysis = humanize(t), explaining = false)
            }
        }
    }

    fun recompute(hand: HandState) {
        if (running.get()) return
        // Capture the previous state BEFORE overwriting ui with Busy, otherwise the
        // screenshot is always null by the time we read it back.
        val previous = ui as? UiState.Result
        val shot = previous?.screenshot
        viewModelScope.launch {
            try {
                ui = UiState.Busy("Simulating\u2026")
                val eq = withContext(Dispatchers.Default) { Poker.equityOf(hand) }
                val advice = Heuristic.advise(hand, eq)
                ui = UiState.Result(hand, eq, advice, shot, explained = false)
                pushToOverlay(hand, eq, advice)
            } catch (t: Throwable) {
                Log.e(LlmClient.TAG_ENGINE, "recompute failed: ${t.message}", t)
                fail(humanize(t))
            }
        }
    }

    /**
     * Feed the computed numbers into the floating overlay, if it is running.
     * Equity is always shown; pot odds only when there is something to call,
     * computed as toCall / (pot + toCall).
     */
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

    /** Replace any on-screen equity with the failure, so nothing stale looks current. */
    private fun pushErrorToOverlay(message: String) {
        if (!OverlayService.isShowing()) return
        OverlayService.update(message)
    }

    private fun humanize(t: Throwable): String = when (t) {
        is TableReadException -> {
            // Log the layer so the failure is locatable; show the short copy.
            Log.e(LlmClient.TAG_HAND, "stage=${t.stage} detail=${t.detail}")
            TABLE_UNREADABLE
        }
        is RateLimitedException -> t.message ?: "API error 429 \u2014 rate limited"
        is ApiException -> t.message ?: "API error"
        else -> t.message?.takeIf { it.isNotBlank() } ?: "Something went wrong \u2014 retry"
    }
}
