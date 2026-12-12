package com.example.gtooverlay

/**
 * One validated table reading. Filled only by [GeminiProtocol.parseTable], so every
 * instance handed to [Poker.equityOf] has already passed the strict field checks.
 */
data class HandState(
    val hero_cards: List<String> = emptyList(),
    val board: List<String> = emptyList(),
    val num_opponents: Int = 1,
    val pot_bb: Double = 0.0,
    val to_call_bb: Double = 0.0,
    val effective_stack_bb: Double = 0.0,
    val position: String = "",
    val action_history: String = "",
    val confidence: Double = 0.0,
    val notes: String = ""
)

data class EquityResult(
    val winPct: Double,
    val tiePct: Double,
    val losePct: Double,
    val equity: Double,
    val potOdds: Double?,
    val iterations: Int,
    val elapsedMs: Long
)
