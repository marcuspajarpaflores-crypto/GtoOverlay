package com.example.gtooverlay

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

sealed interface UiState {
    data object Idle : UiState
    data class Busy(val step: String) : UiState
    data class Result(
        val hand: HandState,
        val equity: EquityResult,
        val analysis: String,
        val screenshot: android.graphics.Bitmap?,
        val explained: Boolean = false,
        val explaining: Boolean = false
    ) : UiState
    data class Error(val message: String) : UiState
}

/**
 * View over [CoachEngine] for the in-app panel.
 *
 * The pipeline itself lives in [CoachEngine] so it keeps working when this
 * ViewModel (and the activity) is gone — which is the normal case, since GO is
 * tapped from inside the poker game. This class only mirrors the engine's state
 * into Compose and forwards user actions.
 */
class CoachViewModel : ViewModel() {

    var ui by mutableStateOf<UiState>(CoachEngine.state.value); private set
    var overlayVisible by mutableStateOf(true); private set

    /** True while a capture is in flight; drives the panel's "Working…" state. */
    val isBusy: Boolean get() = CoachEngine.isBusy

    init {
        viewModelScope.launch {
            CoachEngine.state.collectLatest { ui = it }
        }
    }

    /**
     * Capture ONE frame -> read -> simulate.
     *
     * @param context used to read the capture-source setting and to start the
     *   consent flow when screen capture has no live session.
     * @param onNeedsConsent shown when the system consent dialog must be raised.
     */
    fun captureAndAnalyze(context: Context, onNeedsConsent: (() -> Unit)? = null) {
        CoachEngine.requestCapture(context, onNeedsConsent)
    }

    fun explain() = CoachEngine.explain()

    fun recompute(hand: HandState) = CoachEngine.recompute(hand)
}
