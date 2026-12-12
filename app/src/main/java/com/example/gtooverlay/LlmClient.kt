package com.example.gtooverlay

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 429 from Gemini: back off before calling again. */
class RateLimitedException(message: String) : Exception(message)

/** Any other non-2xx (or unusable) API answer. [code] is the HTTP status, 0 when there was none. */
class ApiException(val code: Int, message: String) : Exception(message)

/**
 * The user's Gemini API key, persisted in SharedPreferences.
 *
 * File `gemini_prefs`, key `api_key`. Plain text on purpose: this is a
 * user-supplied, revocable key, not a secret the app is responsible for
 * protecting. Persistence across restarts is SharedPreferences' own behaviour.
 */
object ApiKeyStore {
    private const val PREFS = "gemini_prefs"
    private const val KEY = "api_key"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The stored key, or "" when none has been entered. */
    fun read(ctx: Context): String = prefs(ctx).getString(KEY, "").orEmpty()

    /** Stores [value] trimmed; an empty value means "no key". */
    fun save(ctx: Context, value: String) {
        prefs(ctx).edit().putString(KEY, value.trim()).apply()
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().remove(KEY).apply()
    }
}

/**
 * Transport for the two Gemini calls the app makes.
 *
 * Auth: the API key travels as the `key` URL query parameter, built by
 * [GeminiProtocol.endpointWithKey]. It must NOT be sent as "Authorization: Bearer ..."
 * — that is a Google OAuth header, and this key type is rejected with 401
 * "API key not valid / ACCESS_TOKEN_TYPE_UNSUPPORTED".
 *
 * The key is NOT compiled into the app. It is read from [ApiKeyStore] on every
 * request, so a key entered in Settings takes effect immediately and survives
 * restarts. [init] must be called once (MainActivity.onCreate) before any call.
 *
 * Endpoint: POST https://generativelanguage.googleapis.com/v1beta/models/<model>:generateContent?key=<key>
 * with Content-Type: application/json (built by [GeminiProtocol]).
 */
object LlmClient {
    /** Shown whenever no usable key is available. */
    const val NO_KEY_MESSAGE = "API error 401 \u2014 no API key configured. Enter one in Settings."

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
    private val JSON = "application/json".toMediaType()

    /** Application context, captured by [init]. Null until then. */
    @Volatile
    private var appContext: Context? = null

    /** Set true to develop offline with zero API calls. */
    var mock: Boolean = false

    /** Call once from the app's entry point. Safe to call more than once. */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private val parseCache = object : LinkedHashMap<String, HandState>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, HandState>) = size > 8
    }

    /**
     * Reads the table from the accessibility service's screen text.
     *
     * Gemini only transcribes; [GeminiProtocol.parseTable] validates the answer.
     * Nothing is returned (and so nothing reaches Monte Carlo) unless the whole
     * documented shape parsed cleanly.
     */
    suspend fun parseTable(screenText: String): HandState = withContext(Dispatchers.IO) {
        if (mock) return@withContext MockLlmClient.cannedHand()
        val text = screenText.trim()
        if (text.isEmpty()) throw TableReadException()
        parseCache[text]?.let { return@withContext it }

        val raw = post(BuildConfig.LLM_VISION_MODEL, GeminiProtocol.readTableBody(text))
        val parsed = GeminiProtocol.parseTable(GeminiProtocol.extractText(raw))
        parseCache[text] = parsed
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

        val body = GeminiProtocol.generateContentBody(
            prompt = prompt,
            temperature = 0.2,
            maxOutputTokens = 350,
            jsonMimeType = false
        )
        val raw = post(BuildConfig.LLM_TEXT_MODEL, body)
        GeminiProtocol.extractTextOrNull(raw)?.trim()
            ?: throw ApiException(0, "Empty answer from Gemini \u2014 retry")
    }

    /** One generateContent round trip; throws only exceptions whose message is user-facing. */
    private fun post(model: String, bodyJson: String): String {
        // Read on every request: a key saved in Settings is used immediately, and
        // SharedPreferences is the single source of truth (no in-memory copy).
        val ctx = appContext
        val key = if (ctx == null) "" else ApiKeyStore.read(ctx).trim()
        if (key.isEmpty()) throw ApiException(401, NO_KEY_MESSAGE)

        val req = Request.Builder()
            .url(GeminiProtocol.endpointWithKey(BuildConfig.LLM_BASE_URL, model, key))
            .addHeader("Content-Type", "application/json")
            .post(bodyJson.toRequestBody(JSON))
            .build()

        val resp = try {
            http.newCall(req).execute()
        } catch (io: IOException) {
            throw ApiException(0, "Network error \u2014 check the connection and retry")
        }

        return resp.use { r ->
            val text = r.body?.string().orEmpty()
            when {
                r.code == 429 -> {
                    val retry = r.header("retry-after")?.takeIf { it.isNotBlank() }
                    throw RateLimitedException(
                        if (retry != null) "API error 429 \u2014 rate limited, retry in ${retry}s"
                        else "API error 429 \u2014 rate limited"
                    )
                }
                r.code == 401 || r.code == 403 ->
                    throw ApiException(r.code, "API error ${r.code} \u2014 key rejected")
                r.code == 400 ->
                    throw ApiException(r.code, "API error 400 \u2014 bad request")
                r.code in 500..599 ->
                    throw ApiException(r.code, "API error ${r.code} \u2014 Gemini is down, retry")
                r.code !in 200..299 ->
                    throw ApiException(r.code, "API error ${r.code}")
            }
            text
        }
    }
}
