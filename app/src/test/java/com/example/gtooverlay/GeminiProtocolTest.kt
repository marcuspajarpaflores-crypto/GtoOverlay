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

    // ---------------------------------------------------------- text extraction

    @Test
    fun extractsFirstTextPart() {
        assertEquals("{\"a\":1}", GeminiProtocol.extractText(reply("{\"a\":1}")))
    }

    @Test
    fun missingCandidatesIsUnreadable() {
        assertThrows(TableReadException::class.java) { GeminiProtocol.extractText("{\"error\":{}}") }
        assertThrows(TableReadException::class.java) { GeminiProtocol.extractText("not json") }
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

    // ------------------------------------------------------- validation gates

    @Test
    fun rejectsMissingField() {
        val bad = """{"heroCards":"AsKd","board":"","pot":4.5,"toCall":1.5,"position":"BTN"}"""
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable(bad) }
    }

    @Test
    fun rejectsMalformedJson() {
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable("{\"heroCards\": ") }
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable("") }
    }

    @Test
    fun rejectsBadCards() {
        assertThrows(TableReadException::class.java) {
            GeminiProtocol.parseTable(good.replace("\"AsKd\"", "\"As\"X"))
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
    fun rejectsStringNumbers() {
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable(good.replace("4.5", "\"4.5\"")) }
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable(good.replace("6", "\"6\"")) }
    }

    @Test
    fun rejectsOutOfRangeNumbers() {
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable(good.replace("4.5", "-1")) }
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable(good.replace("1.5", "1e12")) }
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable(good.replace("\"numPlayers\": 6", "\"numPlayers\": 1")) }
        assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable(good.replace("\"numPlayers\": 6", "\"numPlayers\": 6.5")) }
    }

    @Test
    fun rejectsNullOpponentCount() {
        assertThrows(TableReadException::class.java) {
            GeminiProtocol.parseTable(good.replace("\"numPlayers\": 6", "\"numPlayers\": null"))
        }
    }

    @Test
    fun unreadableMessageIsTheSpecifiedCopy() {
        val e = assertThrows(TableReadException::class.java) { GeminiProtocol.parseTable("{}") }
        assertEquals("Couldn't read table \u2014 retry", e.message)
        assertNotNull(TABLE_UNREADABLE)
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
