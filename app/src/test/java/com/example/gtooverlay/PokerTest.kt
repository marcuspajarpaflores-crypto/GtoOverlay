package com.example.gtooverlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PokerTest {

    @Test
    fun potOddsAreToCallOverPotPlusToCall() {
        val hand = HandState(
            hero_cards = listOf("Ah", "Kh"),
            board = listOf("Qh", "Jh", "2c"),
            num_opponents = 1,
            pot_bb = 8.5,
            to_call_bb = 3.0
        )
        val eq = Poker.equityOf(hand, iterations = 2_000)
        assertEquals(3.0 / (8.5 + 3.0), eq.potOdds!!, 1e-9)
    }

    @Test
    fun freeCheckHasNoPotOddsButStillHasEquity() {
        val hand = HandState(
            hero_cards = listOf("Ah", "Kh"),
            board = emptyList(),
            num_opponents = 2,
            pot_bb = 4.0,
            to_call_bb = 0.0
        )
        val eq = Poker.equityOf(hand, iterations = 2_000)
        assertNull(eq.potOdds)
        assertEquals(1.0, eq.winPct + eq.tiePct + eq.losePct, 1e-9)
    }
}
