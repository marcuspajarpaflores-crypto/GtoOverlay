package com.example.gtooverlay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.math.abs
import kotlin.math.roundToInt

/** Shown verbatim in the overlay whenever the reading cannot be trusted. */
const val TABLE_UNREADABLE = "Couldn't read table \u2014 retry"

/**
 * Gemini answered, but not with a complete, well-formed table state. Nothing may
 * reach the Monte Carlo engine when this is thrown: equity is only ever computed
 * from a state that passed every check below.
 */
class TableReadException(message: String = TABLE_UNREADABLE) : Exception(message)

/**
 * Gemini wire protocol: request building, `candidates[0].content.parts[0].text`
 * extraction, and strict validation of the JSON the model returns.
 *
 * Pure Kotlin with no Android dependencies, so it is unit-testable on the JVM and
 * so the parsing rules stay identical wherever they are exercised.
 */
object GeminiProtocol {
    private val json = Json { ignoreUnknownKeys = true }

    private const val RANKS = "23456789TJQKA"
    private const val SUITS = "shdc"
    private const val MIN_PLAYERS = 2
    private const val MAX_PLAYERS = 10
    private const val MAX_AMOUNT = 10_000_000.0

    /** The exact JSON shape the model must answer with (see the spec). */
    const val TABLE_SHAPE = """{"heroCards": "AsKd", "board": "7h8c2s", "pot": 4.5, "toCall": 1.5, "numPlayers": 6, "position": "BTN"}"""

    private val READ_PROMPT = """
        You read the text of a poker table screen and report what is visible.

        Respond with STRICT JSON ONLY — no markdown fences, no commentary, no extra text — in exactly this shape:
        $TABLE_SHAPE

        Rules:
        - Card format: rank (2-9,T,J,Q,K,A) + suit (s,h,d,c). Example: "As", "Td", "2c".
        - "heroCards" is the hero's two hole cards, no separator.
        - "board" is the community cards, no separator. Empty string if pre-flop.
        - "pot" and "toCall" are amounts in big blinds; convert chip amounts to bb when a bb value is visible.
        - "numPlayers" is how many players are dealt in, including the hero.
        - "position" is the hero's seat name (UTG, MP, HJ, CO, BTN, SB, BB, ...) when visible.
        - Use null for any value that is not visible on screen. Never guess a number or a card.
    """.trimIndent()

    // ---------------------------------------------------------------- requests

    /** POST target for a model, e.g. .../v1beta/models/gemini-3.5-flash-lite:generateContent */
    fun endpoint(baseUrl: String, model: String): String =
        "${baseUrl.trimEnd('/')}/models/$model:generateContent"

    /**
     * The same target with the API key appended as the `key` query parameter.
     *
     * This is the auth method this key type requires: the key is a static query-param
     * key, so it is passed as `?key=...` rather than in an Authorization header.
     * The key is percent-encoded so a key containing reserved characters still forms
     * a valid URL.
     */
    fun endpointWithKey(baseUrl: String, model: String, apiKey: String): String =
        endpoint(baseUrl, model) + "?key=" + urlEncode(apiKey.trim())

    /** RFC 3986 percent-encoding for a query-parameter value. */
    private fun urlEncode(value: String): String = buildString {
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (ch.isLetterOrDigit() && c < 0x80 || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
                append(ch)
            } else {
                append('%')
                append("0123456789ABCDEF"[c shr 4])
                append("0123456789ABCDEF"[c and 0x0F])
            }
        }
    }

    /** The body for one generateContent call with a single text part. */
    fun generateContentBody(
        prompt: String,
        temperature: Double,
        maxOutputTokens: Int,
        jsonMimeType: Boolean
    ): String = buildJsonObject {
        putJsonArray("contents") {
            addJsonObject {
                put("role", "user")
                putJsonArray("parts") { addJsonObject { put("text", prompt) } }
            }
        }
        putJsonObject("generationConfig") {
            put("temperature", temperature)
            put("maxOutputTokens", maxOutputTokens)
            if (jsonMimeType) put("responseMimeType", "application/json")
        }
    }.toString()

    /** Reading request: the accessibility service's screen text plus the strict-JSON instruction. */
    fun readTableBody(screenText: String): String = generateContentBody(
        prompt = READ_PROMPT + "\n\nSCREEN TEXT:\n" + screenText.trim(),
        temperature = 0.0,
        maxOutputTokens = 600,
        jsonMimeType = true
    )

    // --------------------------------------------------------------- responses

    /** candidates[0].content.parts[0].text, or null when the answer carries no text. */
    fun extractTextOrNull(responseBody: String): String? {
        val root = runCatching { json.parseToJsonElement(responseBody) as? JsonObject }.getOrNull()
            ?: return null
        val candidate = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: return null
        val parts = (candidate["content"] as? JsonObject)?.get("parts") as? JsonArray
            ?: return null
        val text = parts.asSequence()
            .mapNotNull { (it as? JsonObject)?.get("text") }
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            .firstOrNull()
        return text?.takeIf { it.isNotBlank() }
    }

    fun extractText(responseBody: String): String =
        extractTextOrNull(responseBody) ?: throw TableReadException()

    /** Strips markdown code fences (and stray prose) around the JSON object. */
    fun stripFences(raw: String): String {
        var t = raw.trim()
        if (t.startsWith("```")) {
            t = t.removePrefix("```")
            val nl = t.indexOf('\n')
            // Drop the fence line, including an optional language tag such as "json".
            if (nl >= 0 && !t.substring(0, nl).contains('{')) t = t.substring(nl + 1)
            val close = t.lastIndexOf("```")
            if (close >= 0) t = t.substring(0, close)
            t = t.trim()
        }
        val start = t.indexOf('{')
        val end = t.lastIndexOf('}')
        if (start >= 0 && end > start) t = t.substring(start, end + 1)
        return t.trim()
    }

    // -------------------------------------------------------------- validation

    /**
     * Parses Gemini's answer into a [HandState]. Every field of the documented shape
     * must be present and type-correct; cards must be real and non-overlapping;
     * amounts must be numbers in a sane range and "numPlayers" a sane count.
     * Throws [TableReadException] on anything else.
     */
    fun parseTable(raw: String): HandState = try {
        parseValidated(raw)
    } catch (t: TableReadException) {
        throw t
    } catch (t: Throwable) {
        throw TableReadException()
    }

    private fun parseValidated(raw: String): HandState {
        val cleaned = stripFences(raw)
        val obj = runCatching { json.parseToJsonElement(cleaned) as? JsonObject }.getOrNull()
            ?: throw TableReadException()

        // Every documented field must be present; missing fields are not "not visible".
        for (key in FIELD_NAMES) if (!obj.containsKey(key)) throw TableReadException()

        val hero = cardsOf(obj.getValue("heroCards"), allowNull = false)
        if (hero.size != 2) throw TableReadException()

        val board = cardsOf(obj.getValue("board"), allowNull = true)
        if (board.isNotEmpty() && board.size !in 3..5) throw TableReadException()

        // Real, unique cards: no duplicate hole cards and no board/hero overlap.
        val dead = HashSet<Int>(8)
        for (c in hero) if (!dead.add(Poker.parseCard(c))) throw TableReadException()
        for (c in board) if (!dead.add(Poker.parseCard(c))) throw TableReadException()

        val pot = amountOf(obj.getValue("pot")) ?: 0.0
        val toCall = amountOf(obj.getValue("toCall")) ?: 0.0

        // The opponent count is what the simulation is run against, so a missing
        // value is unreadable rather than silently defaulted.
        val players = countOf(obj.getValue("numPlayers")) ?: throw TableReadException()

        val position = textOf(obj.getValue("position")).orEmpty().uppercase().take(8)

        return HandState(
            hero_cards = hero,
            board = board,
            num_opponents = (players - 1).coerceIn(1, 8),
            pot_bb = pot,
            to_call_bb = toCall,
            effective_stack_bb = 0.0,
            position = position,
            action_history = "",
            confidence = 1.0,
            notes = ""
        )
    }

    private val FIELD_NAMES = listOf("heroCards", "board", "pot", "toCall", "numPlayers", "position")

    /** Card string -> normalised card list. Null is only accepted where the spec allows it. */
    private fun cardsOf(value: JsonElement, allowNull: Boolean): List<String> {
        if (value is JsonNull) {
            if (allowNull) return emptyList()
            throw TableReadException()
        }
        val s = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw TableReadException()
        return scanCards(s)
    }

    /**
     * "AsKd", "As Kd", "As,Kd" -> ["As", "Kd"]. "10" is accepted for the ten so a
     * sloppy transcription still validates; anything unresolvable is malformed.
     */
    private fun scanCards(raw: String): List<String> {
        val s = raw.filterNot { it.isWhitespace() || it == ',' || it == '-' || it == '|' || it == '[' || it == ']' }
        val out = ArrayList<String>(6)
        var i = 0
        while (i < s.length) {
            val rank: Char
            if (s[i] == '1' && i + 1 < s.length && s[i + 1] == '0') {
                rank = 'T'; i += 2
            } else {
                rank = s[i].uppercaseChar(); i += 1
            }
            if (RANKS.indexOf(rank) < 0 || i >= s.length) throw TableReadException()
            val suit = s[i].lowercaseChar(); i += 1
            if (SUITS.indexOf(suit) < 0) throw TableReadException()
            out.add("$rank$suit")
        }
        return out
    }

    /** JSON number -> non-negative big-blind amount. Strings are malformed by contract. */
    private fun amountOf(value: JsonElement): Double? {
        if (value is JsonNull) return null
        val p = value as? JsonPrimitive ?: throw TableReadException()
        if (p.isString) throw TableReadException()
        val d = p.doubleOrNull ?: throw TableReadException()
        if (!d.isFinite() || d < 0.0 || d > MAX_AMOUNT) throw TableReadException()
        return d
    }

    /** JSON number -> whole player count in [MIN_PLAYERS, MAX_PLAYERS]. */
    private fun countOf(value: JsonElement): Int? {
        if (value is JsonNull) return null
        val p = value as? JsonPrimitive ?: throw TableReadException()
        if (p.isString) throw TableReadException()
        val d = p.doubleOrNull ?: throw TableReadException()
        if (!d.isFinite() || abs(d - d.roundToInt()) > 1e-9) throw TableReadException()
        val n: Int = d.roundToInt()
        if (n < MIN_PLAYERS || n > MAX_PLAYERS) throw TableReadException()
        return n
    }

    private fun textOf(value: JsonElement): String? = when {
        value is JsonNull -> null
        value is JsonPrimitive && value.isString -> value.content.trim()
        else -> throw TableReadException()
    }
}
