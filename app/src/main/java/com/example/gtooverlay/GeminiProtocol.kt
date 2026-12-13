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
 * Which layer of the pipeline failed. Logged by [LlmClient] so a failure can be
 * located from logcat without guessing.
 *
 *  - [HTTP]     the network call itself (no response, non-2xx, empty body)
 *  - [ENVELOPE] the Gemini JSON envelope (candidates / content / parts / text)
 *  - [HAND]     the hand-data JSON the model returned (fields, cards, numbers)
 *  - [ENGINE]   mapping the validated hand into the Monte Carlo engine
 */
enum class ParseStage { HTTP, ENVELOPE, HAND, ENGINE }

/**
 * Gemini answered, but not with a complete, well-formed table state. Nothing may
 * reach the Monte Carlo engine when this is thrown: equity is only ever computed
 * from a state that passed every check below.
 *
 * [stage] and [detail] exist purely for diagnostics; [message] stays the short
 * user-facing copy so the overlay never shows a stack trace.
 */
class TableReadException(
    message: String = TABLE_UNREADABLE,
    val stage: ParseStage = ParseStage.HAND,
    val detail: String = ""
) : Exception(message)

/**
 * Gemini wire protocol: request building, response extraction, and normalisation
 * of the JSON the model returns.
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

    /**
     * Suit identification is by COLOR ONLY.
     *
     * This game does NOT use standard deck coloring. Its four suits are drawn in
     * four distinct colors, and the mapping below is specific to this game's color
     * scheme — it is not the usual "red = hearts/diamonds, black = spades/clubs".
     * Any change to the game's palette must be mirrored here.
     *
     *   RED   -> hearts  (h)
     *   BLACK -> spades  (s)
     *   GREEN -> clubs   (c)
     *   BLUE  -> diamonds (d)
     *
     * Shape/silhouette recognition is deliberately NOT used: it failed repeatedly
     * on small, anti-aliased glyphs. Color is the only signal.
     */
    private val SUIT_COLOR_RULES = """
        SUIT IDENTIFICATION — BY COLOR ONLY.

        This game draws each suit in a distinct color. The mapping is NOT the
        standard deck coloring, so do not assume red = hearts/diamonds and
        black = spades/clubs. The exact mapping is:

          RED   suit symbol -> hearts   -> output suit letter "h"
          BLACK suit symbol -> spades   -> output suit letter "s"
          GREEN suit symbol -> clubs    -> output suit letter "c"
          BLUE  suit symbol -> diamonds -> output suit letter "d"

        Identify every suit symbol by its COLOR ALONE. IGNORE the symbol's shape,
        silhouette and outline completely — do not try to recognise a heart, spade,
        club or diamond by its form. If a symbol is red it is hearts, if it is black
        it is spades, if it is green it is clubs, if it is blue it is diamonds.

        Restate the mapping in your answer by using the suit letter that matches the
        color you saw: a red symbol must be reported as "h" (hearts), a black symbol
        as "s" (spades), a green symbol as "c" (clubs), a blue symbol as "d"
        (diamonds). Never report a suit whose color does not match the symbol you saw.
    """.trimIndent()

    private val READ_PROMPT = """
        You read a poker table and report what is visible.

        Respond with STRICT JSON ONLY \u2014 no markdown fences, no commentary, no extra text \u2014 in exactly this shape:
        $TABLE_SHAPE

        $SUIT_COLOR_RULES

        Rules:
        - Card format: rank (2-9,T,J,Q,K,A) + suit (s,h,d,c). Example: "As", "Td", "2c".
        - The suit letter MUST come from the color mapping above, never from the symbol's shape.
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

    /**
     * The body for one generateContent call with a text part AND an inline image.
     *
     * This is the documented multimodal shape: `parts` carries the instruction and
     * an `inline_data` part with the base64 JPEG. The image is what actually lets
     * the model read a canvas-rendered table, which has no accessibility text.
     */
    fun generateContentBodyWithImage(
        prompt: String,
        base64Jpeg: String,
        temperature: Double,
        maxOutputTokens: Int,
        jsonMimeType: Boolean
    ): String = buildJsonObject {
        putJsonArray("contents") {
            addJsonObject {
                put("role", "user")
                putJsonArray("parts") {
                    addJsonObject { put("text", prompt) }
                    addJsonObject {
                        putJsonObject("inline_data") {
                            put("mime_type", "image/jpeg")
                            put("data", base64Jpeg)
                        }
                    }
                }
            }
        }
        putJsonObject("generationConfig") {
            put("temperature", temperature)
            put("maxOutputTokens", maxOutputTokens)
            if (jsonMimeType) put("responseMimeType", "application/json")
        }
    }.toString()

    /** Reading request from screen text only (accessibility path). */
    fun readTableBody(screenText: String): String = generateContentBody(
        prompt = READ_PROMPT + "\n\nSCREEN TEXT:\n" + screenText.trim(),
        temperature = 0.0,
        maxOutputTokens = 600,
        jsonMimeType = true
    )

    /** Reading request from a screenshot (vision path). */
    fun readTableBodyWithImage(base64Jpeg: String, screenText: String = ""): String {
        val extra = if (screenText.isBlank()) "" else "\n\nSCREEN TEXT (may be empty):\n" + screenText.trim()
        return generateContentBodyWithImage(
            prompt = READ_PROMPT + extra,
            base64Jpeg = base64Jpeg,
            temperature = 0.0,
            maxOutputTokens = 600,
            jsonMimeType = true
        )
    }

    // --------------------------------------------------------------- responses

    /**
     * Concatenates the text of EVERY part in `candidates[0].content.parts`.
     *
     * The model may split its answer across several parts, and may attach
     * non-text parts (a `thoughtSignature`, for example). Only string `text`
     * fields are read; everything else is ignored rather than treated as an error.
     */
    fun extractTextOrNull(responseBody: String): String? {
        val root = runCatching { json.parseToJsonElement(responseBody) as? JsonObject }.getOrNull()
            ?: return null
        val candidate = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: return null
        val parts = (candidate["content"] as? JsonObject)?.get("parts") as? JsonArray
            ?: return null

        val joined = parts.asSequence()
            .mapNotNull { (it as? JsonObject)?.get("text") }
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            .filter { it.isNotBlank() }
            .joinToString("")

        return joined.takeIf { it.isNotBlank() }
    }

    fun extractText(responseBody: String): String =
        extractTextOrNull(responseBody)
            ?: throw TableReadException(
                stage = ParseStage.ENVELOPE,
                detail = "no text part in candidates[0].content.parts"
            )

    /**
     * Strips markdown code fences and any prose before the first `{` / after the
     * last `}`. Handles ```json fences, bare ``` fences, and a fence that is
     * never closed.
     */
    fun stripFences(raw: String): String {
        var t = raw.trim()

        // Remove every fence marker; the JSON between them is what matters.
        if (t.contains("```")) {
            t = t.replace("```json", "```").replace("```JSON", "```")
            val first = t.indexOf("```")
            val last = t.lastIndexOf("```")
            if (first >= 0 && last > first) {
                t = t.substring(first + 3, last)
            } else if (first >= 0) {
                t = t.substring(first + 3)
            }
            t = t.trim()
        }

        val start = t.indexOf('{')
        val end = t.lastIndexOf('}')
        if (start >= 0 && end > start) t = t.substring(start, end + 1)
        return t.trim()
    }

    // -------------------------------------------------------------- validation

    /**
     * Parses Gemini's answer into a [HandState].
     *
     * Lenient on shape, strict on meaning: missing optional fields are defaulted,
     * numbers arriving as strings are coerced, `null` board is an empty board, and
     * cards are normalised from several notations. What is NOT relaxed is the hand
     * itself — the hero must have exactly two real, distinct cards, the board must
     * be 0 or 3-5 real cards, and no card may repeat. A state that fails those
     * checks never reaches the engine.
     */
    fun parseTable(raw: String): HandState = try {
        parseValidated(raw)
    } catch (t: TableReadException) {
        throw t
    } catch (t: Throwable) {
        throw TableReadException(
            stage = ParseStage.HAND,
            detail = "${t.javaClass.simpleName}: ${t.message}"
        )
    }

    private fun parseValidated(raw: String): HandState {
        val cleaned = stripFences(raw)
        if (cleaned.isBlank()) {
            throw TableReadException(stage = ParseStage.HAND, detail = "empty answer after fence stripping")
        }

        val obj = runCatching { json.parseToJsonElement(cleaned) as? JsonObject }.getOrNull()
            ?: throw TableReadException(
                stage = ParseStage.HAND,
                detail = "not a JSON object: ${cleaned.take(200)}"
            )

        // Case-insensitive field lookup: models occasionally change capitalisation.
        val fields = HashMap<String, JsonElement>(obj.size)
        for ((k, v) in obj) fields[k.lowercase()] = v
        fun field(name: String): JsonElement? = fields[name.lowercase()]

        val heroRaw = field("heroCards")
            ?: field("hero_cards")
            ?: field("hero")
            ?: throw TableReadException(stage = ParseStage.HAND, detail = "heroCards missing")

        val hero = cardsOf(heroRaw, allowNull = false)
        if (hero.size != 2) {
            throw TableReadException(
                stage = ParseStage.HAND,
                detail = "heroCards parsed to ${hero.size} cards: $hero"
            )
        }

        val board = cardsOf(field("board"), allowNull = true)
        if (board.isNotEmpty() && board.size !in 3..5) {
            throw TableReadException(
                stage = ParseStage.HAND,
                detail = "board parsed to ${board.size} cards: $board"
            )
        }

        // Real, unique cards: no duplicate hole cards and no board/hero overlap.
        val dead = HashSet<Int>(8)
        for (c in hero) {
            if (!dead.add(Poker.parseCard(c))) {
                throw TableReadException(stage = ParseStage.HAND, detail = "duplicate hero card $c")
            }
        }
        for (c in board) {
            if (!dead.add(Poker.parseCard(c))) {
                throw TableReadException(stage = ParseStage.HAND, detail = "duplicate board card $c")
            }
        }

        val pot = amountOf(field("pot")) ?: 0.0
        val toCall = amountOf(field("toCall") ?: field("to_call")) ?: 0.0

        // A missing player count is defaulted to heads-up and flagged in `notes`,
        // so the UI can say the number was assumed rather than read.
        val playersRaw = countOf(field("numPlayers") ?: field("num_players") ?: field("players"))
        val players = playersRaw ?: 2
        val assumedPlayers = playersRaw == null

        val position = textOf(field("position")).orEmpty().uppercase().take(8)

        val notes = if (assumedPlayers) "Players not visible \u2014 assumed heads-up" else ""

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
            notes = notes
        )
    }

    /** Card string -> normalised card list. Null is only accepted where the spec allows it. */
    private fun cardsOf(value: JsonElement?, allowNull: Boolean): List<String> {
        if (value == null || value is JsonNull) {
            if (allowNull) return emptyList()
            throw TableReadException(stage = ParseStage.HAND, detail = "required card field was null")
        }
        // A JSON array of cards is also accepted: ["As", "Kd"].
        if (value is JsonArray) {
            val out = ArrayList<String>(6)
            for (el in value) {
                val s = (el as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw TableReadException(stage = ParseStage.HAND, detail = "non-string card in array")
                out.addAll(scanCards(s))
            }
            return out
        }
        val s = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw TableReadException(stage = ParseStage.HAND, detail = "card field was not a string")
        return scanCards(s)
    }

    /**
     * Normalises every card notation the model might use into `["As", "Kd"]`:
     *
     *   "AsKd"  "As Kd"  "As,Kd"  "AS"  "A♠"  "Ace of spades"  "10s"  "Ts"
     *
     * Word ranks and suits are folded to their single-letter form first, then the
     * string is scanned as rank+suit pairs. Anything unresolvable is malformed.
     */
    private fun scanCards(raw: String): List<String> {
        var s = raw.lowercase()

        // Unicode suit glyphs -> letters.
        s = s.replace("\u2660", "s").replace("\u2665", "h")
            .replace("\u2666", "d").replace("\u2663", "c")

        // Word suits (longest first so "diamonds" wins over "diamond").
        s = s.replace("spades", "s").replace("spade", "s")
            .replace("hearts", "h").replace("heart", "h")
            .replace("diamonds", "d").replace("diamond", "d")
            .replace("clubs", "c").replace("club", "c")

        // Color words, in case the model answers with the color it saw instead of
        // the suit name. This mapping is specific to THIS game's palette:
        // red = hearts, black = spades, green = clubs, blue = diamonds.
        // It is deliberately not the standard deck coloring.
        s = s.replace("red", "h")
            .replace("black", "s")
            .replace("green", "c")
            .replace("blue", "d")

        // Word ranks (longest first: "three" before "two", "ten" before "two").
        s = s.replace("ace", "a").replace("king", "k").replace("queen", "q")
            .replace("jack", "j").replace("ten", "t")
            .replace("nine", "9").replace("eight", "8").replace("seven", "7")
            .replace("six", "6").replace("five", "5").replace("four", "4")
            .replace("three", "3").replace("two", "2")

        // Drop separators and filler words.
        s = s.replace("of", "")
            .filterNot { it.isWhitespace() || it == ',' || it == '-' || it == '|' ||
                it == '[' || it == ']' || it == '"' || it == '\'' || it == ':' || it == ';' }

        val out = ArrayList<String>(6)
        var i = 0
        while (i < s.length) {
            val rank: Char
            if (s[i] == '1' && i + 1 < s.length && s[i + 1] == '0') {
                rank = 'T'; i += 2
            } else {
                rank = s[i].uppercaseChar(); i += 1
            }
            if (RANKS.indexOf(rank) < 0 || i >= s.length) {
                throw TableReadException(
                    stage = ParseStage.HAND,
                    detail = "unparseable card near '${s.substring(maxOf(0, i - 2))}'"
                )
            }
            val suit = s[i].lowercaseChar(); i += 1
            if (SUITS.indexOf(suit) < 0) {
                throw TableReadException(
                    stage = ParseStage.HAND,
                    detail = "bad suit '$suit' in '$raw'"
                )
            }
            out.add("$rank$suit")
        }
        return out
    }

    /**
     * JSON number OR numeric string -> non-negative big-blind amount.
     * Accepts `4.5`, `"4.5"`, `"4.5 bb"`, `"$4.50"`, `"1,200"`.
     */
    private fun amountOf(value: JsonElement?): Double? {
        if (value == null || value is JsonNull) return null
        val p = value as? JsonPrimitive
            ?: throw TableReadException(stage = ParseStage.HAND, detail = "amount was not a primitive")

        val d = if (p.isString) {
            val cleaned = p.content
                .replace("$", "").replace(",", "")
                .replace("bb", "", ignoreCase = true)
                .replace("chips", "", ignoreCase = true)
                .trim()
            cleaned.toDoubleOrNull()
                ?: throw TableReadException(
                    stage = ParseStage.HAND,
                    detail = "amount string not numeric: '${p.content}'"
                )
        } else {
            p.doubleOrNull
                ?: throw TableReadException(stage = ParseStage.HAND, detail = "amount not numeric: ${p.content}")
        }

        if (!d.isFinite() || d < 0.0 || d > MAX_AMOUNT) {
            throw TableReadException(stage = ParseStage.HAND, detail = "amount out of range: $d")
        }
        return d
    }

    /**
     * JSON number OR numeric string -> whole player count in [MIN_PLAYERS, MAX_PLAYERS].
     * Accepts `6`, `"6"`, `"6 players"`, `6.0`.
     */
    private fun countOf(value: JsonElement?): Int? {
        if (value == null || value is JsonNull) return null
        val p = value as? JsonPrimitive
            ?: throw TableReadException(stage = ParseStage.HAND, detail = "player count was not a primitive")

        val d = if (p.isString) {
            val digits = p.content.filter { it.isDigit() || it == '.' }
            digits.toDoubleOrNull()
                ?: throw TableReadException(
                    stage = ParseStage.HAND,
                    detail = "player count string not numeric: '${p.content}'"
                )
        } else {
            p.doubleOrNull
                ?: throw TableReadException(stage = ParseStage.HAND, detail = "player count not numeric")
        }

        if (!d.isFinite() || abs(d - d.roundToInt()) > 1e-9) {
            throw TableReadException(stage = ParseStage.HAND, detail = "player count not whole: $d")
        }
        val n: Int = d.roundToInt()
        if (n < MIN_PLAYERS || n > MAX_PLAYERS) {
            throw TableReadException(stage = ParseStage.HAND, detail = "player count out of range: $n")
        }
        return n
    }

    private fun textOf(value: JsonElement?): String? = when {
        value == null || value is JsonNull -> null
        value is JsonPrimitive && value.isString -> value.content.trim()
        else -> throw TableReadException(stage = ParseStage.HAND, detail = "position was not a string")
    }
}
