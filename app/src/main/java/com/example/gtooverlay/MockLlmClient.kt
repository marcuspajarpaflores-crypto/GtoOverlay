package com.example.gtooverlay

object MockLlmClient {
    fun cannedHand() = HandState(
        hero_cards = listOf("Ah", "Kh"),
        board = listOf("Qh", "Jh", "2c"),
        num_opponents = 1,
        pot_bb = 8.5,
        to_call_bb = 3.0,
        effective_stack_bb = 92.0,
        position = "BTN",
        action_history = "BTN raise 3bb, BB call",
        confidence = 0.9,
        notes = "mock"
    )

    fun cannedProse() =
        "Call. ~54% equity vs 26% needed, a clear +EV call. " +
        "The flush draw and two overs give enough outs even when behind."
}
