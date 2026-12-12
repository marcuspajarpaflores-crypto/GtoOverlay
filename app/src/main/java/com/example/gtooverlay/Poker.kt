package com.example.gtooverlay

import kotlin.random.Random

object Poker {
    private const val RANKS = "23456789TJQKA"
    private const val SUITS = "shdc"

    fun parseCard(s: String): Int {
        val t = s.trim().uppercase().replace("10", "T")
        require(t.length == 2) { "Bad card: '$s'" }
        val r = RANKS.indexOf(t[0])
        val su = SUITS.indexOf(t[1].lowercaseChar())
        require(r >= 0 && su >= 0) { "Bad card: '$s'" }
        return r * 4 + su
    }

    fun cardName(id: Int) = "${RANKS[id / 4]}${SUITS[id % 4]}"

    private fun encode(cat: Int, k: IntArray): Int {
        var v = cat
        for (i in 0 until 5) v = v * 13 + if (i < k.size) k[i] else 0
        return v
    }

    private fun score5(h: IntArray): Int {
        val r = IntArray(5) { h[it] shr 2 }
        val s = IntArray(5) { h[it] and 3 }
        val flush = s[0] == s[1] && s[1] == s[2] && s[2] == s[3] && s[3] == s[4]

        val cnt = IntArray(13)
        for (x in r) cnt[x]++

        var straightHigh = -1
        for (hi in 12 downTo 4) {
            if (cnt[hi] > 0 && cnt[hi - 1] > 0 && cnt[hi - 2] > 0 &&
                cnt[hi - 3] > 0 && cnt[hi - 4] > 0) { straightHigh = hi; break }
        }
        if (straightHigh < 0 && cnt[12] > 0 && cnt[3] > 0 && cnt[2] > 0 &&
            cnt[1] > 0 && cnt[0] > 0) straightHigh = 3

        val groups = ArrayList<Int>(5)
        for (i in 12 downTo 0) if (cnt[i] > 0) groups.add(cnt[i] * 16 + i)
        groups.sortWith(compareByDescending<Int> { it / 16 }.thenByDescending { it % 16 })

        val kickers = IntArray(groups.size) { groups[it] % 16 }

        return when {
            flush && straightHigh >= 0 -> encode(8, intArrayOf(straightHigh))
            groups[0] / 16 == 4 -> {
                val quad = groups[0] % 16
                val kick = groups.drop(1).first { it / 16 == 1 } % 16
                encode(7, intArrayOf(quad, kick))
            }
            groups[0] / 16 == 3 && groups[1] / 16 == 2 ->
                encode(6, intArrayOf(groups[0] % 16, groups[1] % 16))
            flush -> encode(5, kickers)
            straightHigh >= 0 -> encode(4, intArrayOf(straightHigh))
            groups[0] / 16 == 3 ->
                encode(3, intArrayOf(groups[0] % 16, kickers[1], kickers[2]))
            groups[0] / 16 == 2 && groups[1] / 16 == 2 ->
                encode(2, intArrayOf(
                    maxOf(groups[0] % 16, groups[1] % 16),
                    minOf(groups[0] % 16, groups[1] % 16),
                    kickers[2]))
            groups[0] / 16 == 2 ->
                encode(1, intArrayOf(groups[0] % 16, kickers[1], kickers[2], kickers[3]))
            else -> encode(0, kickers)
        }
    }

    fun best7(h: IntArray): Int {
        var best = -1
        for (a in 0..2) for (b in a + 1..3) for (c in b + 1..4)
            for (d in c + 1..5) for (e in d + 1..6) {
                val v = score5(intArrayOf(h[a], h[b], h[c], h[d], h[e]))
                if (v > best) best = v
            }
        return best
    }

    fun equity(
        hero: List<Int>,
        board: List<Int>,
        opponents: Int,
        iterations: Int = 12_000,
        rng: Random = Random.Default
    ): EquityResult {
        require(hero.size == 2) { "hero needs 2 cards" }
        require(board.size <= 5) { "board too long" }
        val opps = opponents.coerceIn(1, 8)

        val dead = HashSet<Int>(8)
        dead.addAll(hero); dead.addAll(board)
        val deck = IntArray(52 - dead.size)
        var n = 0
        for (c in 0 until 52) if (c !in dead) deck[n++] = c

        val t0 = System.nanoTime()
        var wins = 0; var ties = 0

        repeat(iterations) {
            val pool = deck.copyOf()
            var top = 0

            fun draw(): Int {
                val i = top + rng.nextInt(pool.size - top)
                val tmp = pool[top]; pool[top] = pool[i]; pool[i] = tmp
                return pool[top++]
            }

            val b0 = if (board.isNotEmpty()) board[0] else draw()
            val b1 = if (board.size > 1) board[1] else draw()
            val b2 = if (board.size > 2) board[2] else draw()
            val b3 = if (board.size > 3) board[3] else draw()
            val b4 = if (board.size > 4) board[4] else draw()

            val heroScore = best7(intArrayOf(hero[0], hero[1], b0, b1, b2, b3, b4))

            var bestOpp = -1
            for (o in 0 until opps) {
                val o1 = draw(); val o2 = draw()
                val s = best7(intArrayOf(o1, o2, b0, b1, b2, b3, b4))
                if (s > bestOpp) bestOpp = s
            }

            if (heroScore > bestOpp) wins++ else if (heroScore == bestOpp) ties++
        }

        val ms = (System.nanoTime() - t0) / 1_000_000
        val it = iterations.toDouble()
        return EquityResult(
            winPct = wins / it,
            tiePct = ties / it,
            losePct = (iterations - wins - ties) / it,
            equity = (wins + ties / 2.0) / it,
            potOdds = null,
            iterations = iterations,
            elapsedMs = ms
        )
    }

    fun equityOf(hand: HandState, iterations: Int = 12_000): EquityResult {
        val hero = hand.hero_cards.map(::parseCard)
        val board = hand.board.map(::parseCard)
        val base = equity(hero, board, hand.num_opponents, iterations)
        // Pot odds = toCall / (pot + toCall) whenever a call costs chips; a free check has none.
        val odds = if (hand.to_call_bb > 0)
            hand.to_call_bb / (hand.pot_bb + hand.to_call_bb) else null
        return base.copy(potOdds = odds)
    }
}
