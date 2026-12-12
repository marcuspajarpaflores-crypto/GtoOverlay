package com.example.gtooverlay

object Heuristic {
    fun advise(hand: HandState, eq: EquityResult): String {
        val e = eq.equity * 100
        val odds = eq.potOdds?.let { it * 100 }
        return when {
            odds == null && e >= 65 -> "Bet for value. Equity %.0f%%.".format(e)
            odds == null && e >= 48 -> "Check or small bet. Marginal (%.0f%%).".format(e)
            odds == null            -> "Check. %.0f%% equity is too thin to bet.".format(e)
            e >= odds!! + 12        -> "Call. Clear +EV: %.0f%% equity vs %.0f%% needed.".format(e, odds)
            e >= odds               -> "Call, thin. %.0f%% vs %.0f%% needed \u2014 implied odds decide.".format(e, odds)
            else                    -> "Fold. %.0f%% equity < %.0f%% needed.".format(e, odds)
        }
    }
}
