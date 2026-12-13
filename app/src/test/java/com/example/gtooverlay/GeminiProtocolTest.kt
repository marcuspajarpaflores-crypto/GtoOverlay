package com.example.gtooverlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiProtocolTest {

    private fun reply(text: String) = """
        {"candidates":[{"content":{"role":"model","parts":[{"text":${jsonEscape(text)}}]},"index":0}]}
    """.trimIndent()

    private val good = """{"heroCards": "AsKd", "board": "7h8c2s", "pot": 4.5, "toCall": 1.5, "numPlayers": 6, "position": "BTN"}"""

    // ------------------------------------------------------------- endpoint/body

    @Test
    fun endpointMatchesTheDocumentedGenerativeLanguageUrl() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent",
            GeminiProtocol.endpoint("https://generativelanguage.googleapis.com/v1beta", "gemini-3.5-flash-lite")
        )
    }

    @Test
    fun endpointWithKeyAppendsTheKeyAsAQueryParameter() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent" +
                "?key=test-key-123",
            GeminiProtocol.endpointWithKey(
                "https://generativelanguage.googleapis.com/v1beta",
                "gemini-3.5-flash-lite",
                "test-key-123"
            )
        )
    }

    @Test
    fun endpointWithKeyTrimsAndEncodesTheKey() {
        val url = GeminiProtocol.endpointWithKey("https://x/v1beta/", "m", "  a b&c/d  ")
        assertEquals("https://x/v1beta/models/m:generateContent?key=a%20b%26c%2Fd", url)
    }

    @Test
    fun endpointWithKeyNeverUsesAnAuthorizationHeader() {
        val url = GeminiProtocol.endpointWithKey("https://x/v1beta", "m", "k")
        assertTrue(url.contains("?key=k"))
        assertTrue(!url.contains("Authorization"))
    }

    @Test
    fun readBodyCarriesScreenTextAndAsksForStrictJson() {
        val body = GeminiProtocol.readTableBody("Pot: 4.5 BB\nBoard: 7h 8c 2s")
        assertTrue(body.contains("\"responseMimeType\":\"application/json\""))
        assertTrue(body.contains("STRICT JSON ONLY"))
        assertTrue(body.contains("SCREEN TEXT:"))
        assertTrue(body.contains("Pot: 4.5 BB"))
        assertTrue(body.contains("heroCards"))
    }

    // ------------------------------------------------------- multimodal request

    @Test
    fun imageBodyCarriesAnInlineDataPart() {
        val body = GeminiProtocol.readTableBodyWithImage("BASE64DATA", "")
        assertTrue(body.contains("\"inline_data\""))
        assertTrue(body.contains("\"mime_type\":\"image/jpeg\""))
        assertTrue(body.contains("\"data\":\"BASE64DATA\""))
        assertTrue(body.contains("\"responseMimeType\":\"application/json\""))
        // The instruction and the image are two parts of the same content.
        assertTrue(body.contains("\"parts\":[{\"text\":"))
    }

    @Test
    fun imageBodyOmitsTheScreenTextSectionWhenThereIsNone() {
        val body = GeminiProtocol.readTableBodyWithImage("B64", "   ")
        assertTrue(!body.contains("SCREEN TEXT"))
    }

    // ---------------------------------------------------------- text extraction

    @Test
    fun extractsFirstTextPart() {
        assertEquals("{\"a\":1}", GeminiProtocol.extractText(reply("{\"a\":1}")))
    }

    @Test
    fun concatenatesEveryTextPart() {
        // The model may split its answer across parts; all of them must be read.
        val body = """
            {"candidates":[{"content":{"parts":[
              {"text":"{\"heroCards\":"},
              {"text":"\"AsKd\","},
              {"text":"\"board\":\"7h8c2s\",\"pot\":4.5,\"toCall\":1.5,\"numPlayers\":6,\"position\":\"BTN\"}"}
            ]}}]}
        """.trimIndent()
        val text = GeminiProtocol.extractText(body)
        // Every part is joined in order, with nothing dropped.
        assertEquals(
            """{"heroCards":"AsKd","board":"7h8c2s","pot":4.5,"toCall":1.5,"numPlayers":6,"position":"BTN"}""",
            text
        )
        assertEquals(listOf("As", "Kd"), GeminiProtocol.parseTable(text).hero_cards)
    }

    @Test
    fun ignoresNonTextPartsSuchAsThoughtSignature() {
        val body = """
            {"candidates":[{"content":{"parts":[
              {"thoughtSignature":"abc123"},
              {"text":"{\"heroCards\":\"AsKd\",\"board\":\"\",\"pot\":1,\"toCall\":0,\"numPlayers\":2,\"position\":\"BTN\"}"},
              {"inlineData":{"mimeType":"image/png","data":"zzz"}}
            ]}}]}
        """.trimIndent()
        val hand = GeminiProtocol.parseTable(GeminiProtocol.extractText(body))
        assertEquals(listOf("As", "Kd"), hand.hero_cards)
    }

    @Test
    fun missingCandidatesIsUnreadable() {
        assertThrows(TableReadException::class.java) { GeminiProtocol.extractText("{\"error\":{}}") }
        assertThrows(TableReadException::class.java) { GeminiProtocol.extractText("not json") }
    }

    @Test
    fun envelopeFailureIsTaggedAsEnvelopeStage() {
        val e = assertThrows(TableReadException::class.java) {
            GeminiProtocol.extractText("{\"candidates\":[{\"content\":{\"parts\":[]}}]}")
        }
        assertEquals(ParseStage.ENVELOPE, e.stage)
    }

    @Test
    fun nullAnswerIsReturnedAsNullForTheProseCall() {
        assertNull(GeminiProtocol.extractTextOrNull("{\"candidates\":[]}"))
    }

    // -------------------------------------------------------------- fences

    @Test
    fun stripsJsonCodeFence() {
        assertEquals(good, GeminiProtocol.stripFences("```json\n$good\n```"))
        assertEquals(good, GeminiProtocol.stripFences("```\n$good\n```"))
    }

    @Test
    fun stripsUnclosedFence() {
        assertEquals(good, GeminiProtocol.stripFences("```json\n$good"))
    }

    @Test
    fun stripsSurroundingProse() {
        assertEquals(good, GeminiProtocol.stripFences("Here you go: $good\ntell me if you need more"))
    }

    // ---------------------------------------------------------- happy path

    @Test
    fun parsesAValidatedHand() {
        val hand = GeminiProtocol.parseTable(good)
        assertEquals(listOf("As", "Kd"), hand.hero_cards)
        assertEquals(listOf("7h", "8c", "2s"), hand.board)
        assertEquals(4.5, hand.pot_bb, 1e-9)
        assertEquals(1.5, hand.to_call_bb, 1e-9)
        assertEquals(5, hand.num_opponents)
        assertEquals("BTN", hand.position)
    }

    @Test
    fun acceptsFencedAndNullFieldsPerSpec() {
        val hand = GeminiProtocol.parseTable(
            "```json\n{\"heroCards\":\"AhKh\",\"board\":null,\"pot\":null,\"toCall\":0,\"numPlayers\":6,\"position\":null}\n```"
        )
        assertTrue(hand.board.isEmpty())
        assertEquals(0.0, hand.to_call_bb, 1e-9)
        assertEquals("", hand.position)
    }

    @Test
    fun normalisesSpacedAndTenCards() {
        val hand = GeminiProtocol.parseTable(
            """{"heroCards":"10s Kd","board":"2c 3d 4h","pot":1,"toCall":0,"numPlayers":2,"position":"BB"}"""
        )
        assertEquals(listOf("Ts", "Kd"), hand.hero_cards)
        assertEquals(listOf("2c", "3d", "4h"), hand.board)
        assertEquals(1, hand.num_opponents)
    }

    // ------------------------------------------------- card notation normalising

    @Test
    fun acceptsUppercaseCards() {
        val hand = GeminiProtocol.parseTable(
            """{"heroCards":"AS KD","board":"","pot":1,"toCall":0,"numPlayers":2,"position":"BTN"}"""
        )
        assertEquals(listOf("As", "Kd"), hand.hero_cards)
    }

    @Test
    fun acceptsUnicodeSuitGlyphs() {
        val hand = GeminiProtocol.parseTable(
            """{"heroCards":"A\u2660K\u2666","board":"7\u2665 8\u2663 2\u2660","pot":1,"toCall":0,"numPlayers":2,"position":"BTN"}"""
        )
        assertEquals(listOf("As", "Kd"), hand.hero_cards)
        assertEquals(listOf("7h", "8c", "2s"), hand.board)
    }

    @Test
    fun acceptsWordCards() {
        val hand = GeminiProtocol.parseTable(
            """{"heroCards":"Ace of spades, King of diamonds","board":"","pot":1,"toCall":0,"numPlayers":2,"position":"BTN"}"""
        )
        assertEquals(listOf("As", "Kd"), hand.hero_cards)
    }

    @Test
    fun acceptsCardArrays() {
        val hand = GeminiProtocol.parseTable(
            """{"heroCards":["As","Kd"],"board":["7h","8c","2s"],"pot":1,"toCall":0,"numPlayers":2,"position":"BTN"}"""
        )
        assertEquals(listOf("As", "Kd"), hand.hero_cards)
        assertEquals(listOf("7h", "8c", "2s"), hand.board)
    }

    // ------------------------------------------------------ number coercion

    @Test
    fun coercesNumbersThatArriveAsStrings() {
        val hand = GeminiProtocol.parseTable(
            """{"heroCards":"AsKd","board":"","pot":"4.5","toCall":"1.5","numPlayers":"6","position":"BTN"}"""
        )
        assertEquals(4.5, hand.pot_bb, 1e-9)
        assertEquals(1.5, hand.to_call_bb, 1e-9)
        assertEquals(5, hand.num_opponents)
    }

    @Test
    fun coercesAmountsWithUnitsAndCurrency() {
        val hand = GeminiProtocol.parseTable(
            """{"heroCards":"AsKd","board":"","pot":"$1,200","toCall":"4.5 bb","numPlayers":"6 players","position":"BTN"}"""
        )
        assertEquals(1200.0, hand.pot_bb, 1e-9)
        assertEquals(4.5, hand.to_call_bb, 1e-9)
        assertEquals(5, hand.num_opponents)
    }

    // ------------------------------------------------------ missing-field defaults

    @Test
    fun defaultsMissingOptionalFields() {
        // Only the hero is required; everything else has a sensible default.
        val hand = GeminiProtocol.parseTable("""{"heroCards":"AsKd"}""")
        assertEquals(listOf("As", "Kd"), hand.hero_cards)
        assertTrue(hand.board.isEmpty())
        assertEquals(0.0, hand.pot_bb, 1e-9)
        assertEquals(0.0, hand.to_call_bb, 1e-9)
        assertEquals(1, hand.num_opponents)
        assertEquals("", hand.position)
    }

    @Test
    fun missingPlayerCountIsFlaggedInNotes() {
        val hand = GeminiProtocol.parseTable("""{"heroCards":"AsKd","board":"","pot":1,"toCall":0}""")
        assertEquals(1, hand.num_opponents)
        assertTrue(hand.notes.contains("assumed heads-up"))
    }

    @Test
    fun acceptsSnakeCaseFieldNames() {
        val hand = GeminiProtocol.parseTable(
            """{"hero_cards":"AsKd","board":"","pot":1,"to_call":0.5,"num_players":3,"position":"CO"}"""
        )
        assertEquals(listOf("As", "Kd"), hand.hero_cards)
        assertEquals(0.5, hand.to_call_bb, 1e-9)
        assertEquals(2, hand.num_opponents)
    }

    // ------------------------------------------------------- validation gates

    @Test
    fun rejectsMissingHero() {
        assertThrows(TableReadException::class.java) {
            GeminiProtocol.parseTable("""{"board":"","pot":4.5,"toCall":1.5,"numPlayers":6}""")
        }
    }

    @Test
    fun rejectsMalformedJson() {
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable("{\"heroCards\": ") }
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable("") }
    }

    @Test
    fun rejectsBadCards() {
        assertThrows(TableReadException::class.java) {
            GeminiProtocol.parseTable(good.replace("\"AsKd\"", "\"As\""))
        }
        assertThrows(TableReadException::class.java) {
            GeminiProtocol.parseTable(good.replace("\"AsKd\"", "\"AsKx\""))
        }
        assertThrows(TableReadException::class.java) {
            GeminiProtocol.parseTable(good.replace("\"7h8c2s\"", "\"7h8c\""))
        }
        assertThrows(TableReadException::class.java) {
            GeminiProtocol.parseTable(good.replace("\"AsKd\"", "\"AsAs\""))
        }
        assertThrows(TableReadException::class.java) {
            GeminiProtocol.parseTable(good.replace("\"7h8c2s\"", "\"As8c2s\""))
        }
    }

    @Test
    fun rejectsOutOfRangeNumbers() {
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable(good.replace("4.5", "-1")) }
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable(good.replace("1.5", "1e12")) }
        assertThrows(TableReadException::class.java) {
            GeminiProtocol.parseTable(good.replace("\"numPlayers\": 6", "\"numPlayers\": 1"))
        }
        assertThrows(TableReadException::class.java) {
            GeminiProtocol.parseTable(good.replace("\"numPlayers\": 6", "\"numPlayers\": 6.5"))
        }
    }

    @Test
    fun handFailureIsTaggedAsHandStage() {
        val e = assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable("{}") }
        assertEquals(ParseStage.HAND, e.stage)
        assertTrue(e.detail.isNotBlank())
    }

    @Test
    fun unreadableMessageIsTheSpecifiedCopy() {
        val e = assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable("{}") }
        assertEquals("Couldn't read table \u2014 retry", e.message)
        assertNotNull(TABLE_UNREADABLE)
    }

    // ------------------------------------------------- end-to-end through the engine

    @Test
    fun aParsedHandRunsThroughTheEngine() {
        val hand = GeminiProtocol.parseTable(good)
        val eq = Poker.equityOf(hand, iterations = 2_000)
        assertTrue(eq.equity in 0.0..1.0)
        assertEquals(2_000, eq.iterations)
        // 4.5 pot, 1.5 to call -> 1.5 / 6.0 = 25%
        assertEquals(0.25, eq.potOdds!!, 1e-9)
    }

    // ------------------------------------------- suit-by-color mapping (this game)

    /**
     * This game's palette is NOT the standard deck coloring:
     *   RED = hearts, BLACK = spades, GREEN = clubs, BLUE = diamonds.
     * These tests pin that mapping so a future "fix" cannot quietly revert it to
     * the usual red/black assumption.
     */
    @Test
    fun colorWordsMapToThisGamesSuits() {
        val hand = GeminiProtocol.parseTable(
            """{"heroCards":"Ace red, King black","board":"Queen green, Jack blue, 2 red","pot":1,"toCall":0,"numPlayers":2,"position":"BTN"}"""
        )
        // red -> hearts, black -> spades, green -> clubs, blue -> diamonds
        assertEquals(listOf("Ah", "Ks"), hand.hero_cards)
        assertEquals(listOf("Qc", "Jd", "2h"), hand.board)
    }

    @Test
    fun allFourColorsClassifyDistinctly() {
        val hand = GeminiProtocol.parseTable(
            """{"heroCards":"2 red, 3 black","board":"4 green, 5 blue, 6 red","pot":1,"toCall":0,"numPlayers":2,"position":"BTN"}"""
        )
        assertEquals(listOf("2h", "3s"), hand.hero_cards)
        assertEquals(listOf("4c", "5d", "6h"), hand.board)
    }

    @Test
    fun suitNamesStillMapToTheSameLetters() {
        // The color mapping must agree with the suit-name mapping, not fight it.
        val hand = GeminiProtocol.parseTable(
            """{"heroCards":"Ace of hearts, King of spades","board":"Queen of clubs, Jack of diamonds, 2 of hearts","pot":1,"toCall":0,"numPlayers":2,"position":"BTN"}"""
        )
        assertEquals(listOf("Ah", "Ks"), hand.hero_cards)
        assertEquals(listOf("Qc", "Jd", "2h"), hand.board)
    }

    @Test
    fun promptStatesTheColorMappingAndForbidsShapeMatching() {
        val body = GeminiProtocol.readTableBodyWithImage("B64", "")
        // The exact mapping must be present, in both directions.
        assertTrue(body.contains("RED"))
        assertTrue(body.contains("BLACK"))
        assertTrue(body.contains("GREEN"))
        assertTrue(body.contains("BLUE"))
        assertTrue(body.contains("hearts"))
        assertTrue(body.contains("spades"))
        assertTrue(body.contains("clubs"))
        assertTrue(body.contains("diamonds"))
        // Shape recognition must be explicitly ruled out.
        assertTrue(body.contains("IGNORE the symbol's shape"))
        // And the JSON schema must be unchanged.
        assertTrue(body.contains("heroCards"))
        assertTrue(body.contains("responseMimeType"))
    }
}

/** Minimal JSON string quoting so the test fixtures stay readable. */
private fun jsonEscape(s: String): String = buildString {
    append('"')
    for (c in s) when (c) {
        '"' -> append("\\\"")
        '\\' -> append("\\\\")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        else -> append(c)
    }
    append('"')
}
