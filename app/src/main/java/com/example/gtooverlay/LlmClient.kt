package com.example.gtooverlay

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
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
 * Transport for the Gemini calls the app makes.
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
 * Logging: every failure is logged with the layer that produced it, and the full
 * raw response body is logged once under [TAG_RAW] so a bad reading can be
 * diagnosed from logcat:
 *
 *   adb logcat -s GTO_RAW GTO_HTTP GTO_ENVELOPE GTO_HAND GTO_ENGINE
 */
object LlmClient {
    /** Shown whenever no usable key is available. */
    const val NO_KEY_MESSAGE = "API error 401 \u2014 no API key configured. Enter one in Settings."

    const val TAG_RAW = "GTO_RAW"
    const val TAG_HTTP = "GTO_HTTP"
    const val TAG_ENVELOPE = "GTO_ENVELOPE"
    const val TAG_HAND = "GTO_HAND"
    const val TAG_ENGINE = "GTO_ENGINE"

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
     * Reads the table from a screenshot.
     *
     * This is the primary path: a poker table is usually drawn on a canvas, so it
     * has no accessibility text at all. The image is what the model can actually
     * read. [screenText] is passed along as a hint when the accessibility service
     * happens to have something, and is allowed to be empty.
     */
    suspend fun parseTableFromImage(bitmap: Bitmap, screenText: String = ""): HandState =
        withContext(Dispatchers.IO) {
            if (mock) return@withContext MockLlmClient.cannedHand()

            val base64 = try {
                bitmap.toJpegBase64()
            } catch (t: Throwable) {
                Log.e(TAG_ENGINE, "encode failed: ${t.javaClass.simpleName}: ${t.message}", t)
                throw TableReadException(
                    stage = ParseStage.ENGINE,
                    detail = "bitmap encode failed: ${t.message}"
                )
            }
            Log.d(TAG_HTTP, "vision request: ${bitmap.width}x${bitmap.height}, ${base64.length} b64 chars")

            val body = GeminiProtocol.readTableBodyWithImage(base64, screenText)
            val raw = post(BuildConfig.LLM_VISION_MODEL, body)
            parseResponse(raw, "vision")
        }

    /**
     * Reads the table from the accessibility service's screen text.
     *
     * Kept as a fallback for tables that DO expose text. Gemini only transcribes;
     * [GeminiProtocol.parseTable] validates the answer.
     */
    suspend fun parseTable(screenText: String): HandState = withContext(Dispatchers.IO) {
        if (mock) return@withContext MockLlmClient.cannedHand()
        val text = screenText.trim()
        if (text.isEmpty()) {
            Log.w(TAG_HAND, "no screen text supplied")
            throw TableReadException(stage = ParseStage.HAND, detail = "empty screen text")
        }
        parseCache[text]?.let {
            Log.d(TAG_HAND, "cache hit")
            return@withContext it
        }

        val raw = post(BuildConfig.LLM_VISION_MODEL, GeminiProtocol.readTableBody(text))
        val parsed = parseResponse(raw, "text")
        parseCache[text] = parsed
        parsed
    }

    /**
     * Envelope -> hand data, with the failing layer logged.
     *
     * The raw body is logged once here, before any parsing, so a failure is always
     * debuggable even when the answer is malformed.
     */
    private fun parseResponse(raw: String, source: String): HandState {
        Log.d(TAG_RAW, "=== $source response (${raw.length} chars) ===")
        Log.d(TAG_RAW, raw)

        val text = try {
            GeminiProtocol.extractText(raw)
        } catch (t: TableReadException) {
            Log.e(TAG_ENVELOPE, "envelope parse failed: ${t.detail}")
            throw t
        }
        Log.d(TAG_ENVELOPE, "extracted ${text.length} chars of text")

        return try {
            GeminiProtocol.parseTable(text)
        } catch (t: TableReadException) {
            Log.e(TAG_HAND, "hand parse failed: ${t.detail}")
            throw t
        }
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
            eq.potOdds?.let { appendLine("Pot odds: %.1f%% (call needs %.1f%%).".format(it * 100, it * 100)) }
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
        Log.d(TAG_RAW, "=== prose response (${raw.length} chars) ===")
        Log.d(TAG_RAW, raw)
        GeminiProtocol.extractTextOrNull(raw)?.trim()
            ?: throw ApiException(0, "Empty answer from Gemini \u2014 retry")
    }

    /** One generateContent round trip; throws only exceptions whose message is user-facing. */
    private fun post(model: String, bodyJson: String): String {
        // Read on every request: a key saved in Settings is used immediately, and
        // SharedPreferences is the single source of truth (no in-memory copy).
        val ctx = appContext
        val key = if (ctx == null) "" else ApiKeyStore.read(ctx).trim()
        if (key.isEmpty()) {
            Log.e(TAG_HTTP, "no API key configured (appContext=${ctx != null})")
            throw ApiException(401, NO_KEY_MESSAGE)
        }

        val url = GeminiProtocol.endpointWithKey(BuildConfig.LLM_BASE_URL, model, key)
        Log.d(TAG_HTTP, "POST $model (${bodyJson.length} byte body)")

        val req = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .post(bodyJson.toRequestBody(JSON))
            .build()

        val resp = try {
            http.newCall(req).execute()
        } catch (io: IOException) {
            Log.e(TAG_HTTP, "network failure: ${io.javaClass.simpleName}: ${io.message}", io)
            throw ApiException(0, "Network error \u2014 check the connection and retry")
        }

        return resp.use { r ->
            val text = r.body?.string().orEmpty()
            Log.d(TAG_HTTP, "HTTP ${r.code}, ${text.length} byte body")

            when {
                r.code == 429 -> {
                    val retry = r.header("retry-after")?.takeIf { it.isNotBlank() }
                    Log.e(TAG_HTTP, "429 rate limited, retry-after=$retry")
                    throw RateLimitedException(
                        if (retry != null) "API error 429 \u2014 rate limited, retry in ${retry}s"
                        else "API error 429 \u2014 rate limited"
                    )
                }
                r.code == 401 || r.code == 403 -> {
                    Log.e(TAG_HTTP, "${r.code} key rejected: ${text.take(300)}")
                    throw ApiException(r.code, "API error ${r.code} \u2014 key rejected")
                }
                r.code == 400 -> {
                    Log.e(TAG_HTTP, "400 bad request: ${text.take(500)}")
                    throw ApiException(r.code, "API error 400 \u2014 bad request")
                }
                r.code in 500..599 -> {
                    Log.e(TAG_HTTP, "${r.code} server error: ${text.take(300)}")
                    throw ApiException(r.code, "API error ${r.code} \u2014 Gemini is down, retry")
                }
                r.code !in 200..299 -> {
                    Log.e(TAG_HTTP, "${r.code} unexpected: ${text.take(300)}")
                    throw ApiException(r.code, "API error ${r.code}")
                }
            }
            text
        }
    }
}
