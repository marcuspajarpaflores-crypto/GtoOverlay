package com.example.gtooverlay

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class RateLimitedException(message: String) : Exception(message)

object LlmClient {
    // Model IDs come from BuildConfig (app/build.gradle.kts). Verified against
    // https://ai.google.dev/gemini-api/docs/models: the current id is
    // "gemini-3.5-flash-lite" (no version suffix).
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Set true to develop offline with zero API calls. */
    var mock: Boolean = false

    private val parseCache = object : LinkedHashMap<String, HandState>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, HandState>) = size > 8
    }

    private val PARSE_PROMPT = """
        You read a poker table screenshot and return ONLY JSON matching the given schema.

        Card format: rank (2-9,T,J,Q,K,A) + suit (s,h,d,c). Example: "As", "Td", "2c".
        Empty board => [].
        Convert chip amounts to big blinds when a bb value is visible; otherwise use raw
        numbers and explain in "notes".
        All numeric fields MUST be JSON numbers, never strings.
        If you cannot read something confidently, set confidence below 0.5 and explain in notes.
    """.trimIndent()

    private val HAND_SCHEMA = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("hero_cards") {
                put("type", "array"); putJsonObject("items") { put("type", "string") }
            }
            putJsonObject("board") {
                put("type", "array"); putJsonObject("items") { put("type", "string") }
            }
            putJsonObject("num_opponents") { put("type", "integer") }
            putJsonObject("pot_bb") { put("type", "number") }
            putJsonObject("to_call_bb") { put("type", "number") }
            putJsonObject("effective_stack_bb") { put("type", "number") }
            putJsonObject("position") { put("type", "string") }
            putJsonObject("action_history") { put("type", "string") }
            putJsonObject("confidence") { put("type", "number") }
            putJsonObject("notes") { put("type", "string") }
        }
        putJsonArray("required") {
            add("hero_cards"); add("board"); add("num_opponents")
            add("pot_bb"); add("to_call_bb"); add("effective_stack_bb")
            add("position"); add("action_history"); add("confidence"); add("notes")
        }
    }

    suspend fun parseHand(fullJpeg: String): HandState = withContext(Dispatchers.IO) {
        if (mock) return@withContext MockLlmClient.cannedHand()
        parseCache[fullJpeg]?.let { return@withContext it }

        val body = buildJsonObject {
            put("model", BuildConfig.LLM_VISION_MODEL)
            put("temperature", 0.0)
            put("max_tokens", 400)
            putJsonObject("response_format") {
                put("type", "json_schema")
                putJsonObject("json_schema") {
                    put("name", "HandState")
                    put("strict", true)
                    put("schema", HAND_SCHEMA)
                }
            }
            putJsonArray("messages") {
                addJsonObject { put("role", "system"); put("content", PARSE_PROMPT) }
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject { put("type", "text"); put("text", "Read this table.") }
                        addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put("url", "data:image/jpeg;base64,$fullJpeg")
                                put("detail", "high")
                            }
                        }
                    }
                }
            }
        }

        val raw = post(body)
        val parsed = json.decodeFromString<HandState>(stripFences(raw))
        parseCache[fullJpeg] = parsed
        parsed
    }

    suspend fun analyze(hand: HandState, eq: EquityResult): String = withContext(Dispatchers.IO) {
        if (mock) return@withContext MockLlmClient.cannedProse()

        val prompt = buildString {
            appendLine("You are a poker coach explaining the math. All numbers below are from a")
            appendLine("Monte Carlo simulation \u2014 trust them. Do NOT invent GTO ranges, bet-size")
            appendLine("frequencies, or solver output; you have none. Explain ONLY the equity and")
            appendLine("pot-odds math and what it implies.")
            appendLine()
            appendLine("Hand: hero ${hand.hero_cards} | board ${hand.board.ifEmpty { listOf("(preflop)") }}")
            appendLine("Opponents: ${hand.num_opponents} | Position: ${hand.position}")
            appendLine("Pot: ${hand.pot_bb} bb | To call: ${hand.to_call_bb} bb | Stack: ${hand.effective_stack_bb} bb")
            if (hand.action_history.isNotBlank()) appendLine("Action: ${hand.action_history}")
            appendLine("Equity: %.1f%% (win %.1f, tie %.1f, lose %.1f) over ${eq.iterations} sims".format(
                eq.equity * 100, eq.winPct * 100, eq.tiePct * 100, eq.losePct * 100))
            eq.potOdds?.let { appendLine("Pot odds: %.1f%% (call needs %.1f%% equity)".format(it * 100, it * 100)) }
            appendLine()
            appendLine("Reply in <=80 words, plain text, no markdown: (1) action, (2) the math in one line,")
            appendLine("(3) one sentence on why the math says that.")
        }
        val body = buildJsonObject {
            put("model", BuildConfig.LLM_TEXT_MODEL)
            put("temperature", 0.2)
            put("max_tokens", 250)
            putJsonArray("messages") { addJsonObject { put("role", "user"); put("content", prompt) } }
        }
        post(body).trim()
    }

    private fun post(body: JsonObject): String {
        if (BuildConfig.LLM_API_KEY.isBlank())
            throw IllegalStateException("No LLM_API_KEY configured")

        val req = Request.Builder()
            .url("${BuildConfig.LLM_BASE_URL.trimEnd('/')}/chat/completions")
            .addHeader("Authorization", "Bearer ${BuildConfig.LLM_API_KEY}")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            when {
                resp.code == 429 -> {
                    val retry = resp.header("retry-after") ?: "30"
                    throw RateLimitedException("Rate limited. Try again in ${retry}s.")
                }
                !resp.isSuccessful -> throw IllegalStateException("LLM ${resp.code}: ${text.take(300)}")
            }
            val root = json.parseToJsonElement(text).jsonObject
            return root["choices"]!!.jsonArray[0].jsonObject["message"]!!
                .jsonObject["content"]!!.jsonPrimitive.content
        }
    }

    private fun stripFences(s: String): String {
        val t = s.trim()
        if (!t.startsWith("```")) return t
        return t.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    }
}
