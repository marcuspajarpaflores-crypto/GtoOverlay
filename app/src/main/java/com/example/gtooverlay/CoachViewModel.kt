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

    /**
     * Capture -> read -> simulate. Gemini only reads the table; the numbers always
     * come from [Poker.equityOf]. If the reading fails validation nothing is
     * simulated, and the overlay is replaced with "Couldn't read table - retry"
     * instead of keeping the previous hand's equity on screen.
     */
    fun captureAndAnalyze() {
        if (ui is UiState.Busy) return
        viewModelScope.launch {
            val shot: Bitmap? = try {
                ui = UiState.Busy("Capturing\u2026")
                overlayVisible = false
                delay(250)
                val grabbed = runCatching { ScreenCapture.grab() }.getOrNull()
                overlayVisible = true
                grabbed
            } catch (t: Throwable) {
                overlayVisible = true
                null
            }
            try {
                ui = UiState.Busy("Reading table\u2026")
                val screenText = ScreenReaderService.latestScreenText()
                if (screenText.isBlank())
                    throw IllegalStateException("No screen text \u2014 enable screen reading, then retry")

                // Throws TableReadException unless every field validated: the Monte
                // Carlo call below is only reachable with a trusted state.
                val hand = LlmClient.parseTable(screenText)

                ui = UiState.Busy("Simulating\u2026")
                val eq = withContext(Dispatchers.Default) { Poker.equityOf(hand) }
                val advice = Heuristic.advise(hand, eq)

                ui = UiState.Result(hand, eq, advice, shot, explained = false)
                pushToOverlay(hand, eq, advice)
            } catch (t: Throwable) {
                overlayVisible = true
                val message = humanize(t)
                ui = UiState.Error(message)
                pushErrorToOverlay(message)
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
                val message = humanize(t)
                ui = UiState.Error(message)
                pushErrorToOverlay(message)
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
    }

    /** Replace any on-screen equity with the failure, so nothing stale looks current. */
    private fun pushErrorToOverlay(message: String) {
        if (!OverlayService.isShowing()) return
        OverlayService.update(message)
    }

    private fun humanize(t: Throwable): String = when (t) {
        is TableReadException -> TABLE_UNREADABLE
        is RateLimitedException -> t.message ?: "API error 429 \u2014 rate limited"
        is ApiException -> t.message ?: "API error"
        else -> t.message?.takeIf { it.isNotBlank() } ?: "Something went wrong \u2014 retry"
    }
}
