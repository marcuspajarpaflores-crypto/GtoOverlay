package com.example.gtooverlay

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    fun captureAndAnalyze() {
        if (ui is UiState.Busy) return
        viewModelScope.launch {
            try {
                ui = UiState.Busy("Capturing\u2026")
                overlayVisible = false
                delay(250)
                val shot = ScreenCapture.grab()
                overlayVisible = true

                ui = UiState.Busy("Reading cards\u2026")
                val full = withContext(Dispatchers.Default) { shot.toJpegBase64(1280, 72) }
                val hand = LlmClient.parseHand(full)

                ui = UiState.Busy("Simulating\u2026")
                val eq = withContext(Dispatchers.Default) { Poker.equityOf(hand) }

                val advice = Heuristic.advise(hand, eq)
                ui = UiState.Result(hand, eq, advice, shot, explained = false)
                pushToOverlay(hand, eq, advice)
            } catch (t: Throwable) {
                overlayVisible = true
                ui = UiState.Error(humanize(t))
            }
        }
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
        if (ui is UiState.Busy) return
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
                ui = UiState.Error(humanize(t))
            }
        }
    }

    /**
     * Feed the computed numbers into the floating overlay, if it is running.
     * The overlay is data-driven: this is the only place that decides what it shows.
     */
    private fun pushToOverlay(hand: HandState, eq: EquityResult, advice: String) {
        if (!OverlayService.isShowing()) return
        val text = buildString {
            appendLine("${hand.hero_cards.joinToString(" ")}  |  ${hand.board.joinToString(" ").ifBlank { "preflop" }}")
            appendLine("Equity %.1f%%".format(eq.equity * 100))
            eq.potOdds?.let { appendLine("Pot odds %.1f%%".format(it * 100)) }
            append(advice)
        }
        OverlayService.update(text)
    }

    private fun humanize(t: Throwable): String = when (t) {
        is RateLimitedException -> t.message ?: "Rate limited."
        else -> t.message ?: t::class.simpleName ?: "unknown error"
    }
}
