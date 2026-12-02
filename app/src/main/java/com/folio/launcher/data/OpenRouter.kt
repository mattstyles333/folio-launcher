package com.folio.launcher.data

import com.folio.launcher.telemetry.Telemetry
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** One Jev answer. Choice fills [choice]/[probabilities]/[confidence]; Noul fills [noul]. */
@Serializable
data class JevAnswer(
    val type: String = "",
    val choice: String? = null,
    val probabilities: Map<String, Double> = emptyMap(),
    val confidence: Double = 0.0,
    val noul: Double? = null,
)

@Serializable
internal data class SystemOneResponse(val answers: Map<String, JevAnswer> = emptyMap())

@Serializable
internal data class ChatResponse(val choices: List<ChatChoice> = emptyList())

@Serializable
internal data class ChatChoice(val message: ChatMessage? = null)

@Serializable
internal data class ChatMessage(val content: String? = null)

/**
 * OpenRouter with the key pasted in Settings. Jev makes the decisions on the System One
 * endpoint; DeepSeek writes the odd line on chat completions. Any failure is null, and the
 * caller carries on without it. Only tests point [base] anywhere else (a local server).
 */
class OpenRouter internal constructor(private val key: String, private val base: String) {
    constructor(key: String) : this(key, BASE)

    /** HTTP status of the last call's answer; 0 when none came (offline, timed out). See [keyStatus]. */
    @Volatile
    var lastStatus: Int = 0
        private set

    /** The last call's 403 named a spent spending limit (see [namesALimit]); any other 403 blocked that one request. */
    @Volatile
    var lastOverLimit: Boolean = false
        private set

    suspend fun decide(state: JsonElement, questions: JsonObject): Map<String, JevAnswer>? {
        val body = buildJsonObject {
            put("model", JEV)
            put("state", state)
            put("questions", questions)
        }
        return post("$base/systemone", body.toString(), JEV_READ_MS, "jev")?.let(::parseAnswers)
    }

    suspend fun write(system: String, prompt: String, maxTokens: Int = 120): String? {
        val body = buildJsonObject {
            put("model", WRITER)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", system)
                }
                addJsonObject {
                    put("role", "user")
                    put("content", prompt)
                }
            }
            put("max_tokens", maxTokens)
            put("temperature", 0.3)
            // V4.1 Flash reasons at "high" by default; a one-liner doesn't need it.
            putJsonObject("reasoning") { put("enabled", false) }
        }
        return post("$base/chat/completions", body.toString(), WRITER_READ_MS, "writer")?.let(::parseChat)
    }

    /** True if OpenRouter accepts the key, false if it refuses it, null if it couldn't be reached. */
    suspend fun check(): Boolean? {
        val status = getKey() ?: return null
        return when (status) {
            in 200..299 -> true
            401, 403 -> false
            else -> null
        }
    }

    /**
     * Opens the connection to OpenRouter ahead of a call, so Jev's first answer doesn't wait on
     * DNS, TCP and TLS: one small `GET /key` (no tokens, nothing billed), its answer ignored.
     * True if OpenRouter answered at all.
     */
    suspend fun warm(): Boolean = getKey() != null

    /** `GET /key`: its status, or null with no answer. Read to its end, so the connection stays open for the next call. */
    private suspend fun getKey(): Int? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = open("$base/key", JEV_READ_MS)
            var drained = false
            try {
                val status = conn.responseCode
                drained = drain(conn, status)
                status
            } finally {
                if (!drained) conn.disconnect()
            }
        }.getOrNull()
    }

    /** [label] ("jev" / "writer") names the call in diagnostics; only the status or error type is reported. */
    private suspend fun post(url: String, body: String, readMs: Int, label: String): String? = withContext(Dispatchers.IO) {
        lastStatus = 0
        lastOverLimit = false
        runCatching {
            val conn = open(url, readMs).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val abort = disconnectOnCancel(conn)
            var drained = false
            try {
                conn.outputStream.use { it.write(body.toByteArray()) }
                val status = conn.responseCode
                lastStatus = status
                if (status !in 200..299) {
                    if (status == FORBIDDEN) {
                        lastOverLimit = runCatching {
                            conn.errorStream?.bufferedReader()?.use { namesALimit(it.readText()) }
                        }.getOrNull() == true
                    }
                    Telemetry.warn("jev.error", null, mapOf("call" to label, "http_status" to status))
                    return@runCatching null
                }
                conn.inputStream.bufferedReader().use { it.readText() }.also { drained = true }
            } finally {
                abort.cancel()
                // An answer read to its end has already given its connection back to the pool, open
                // for the next call; disconnect() is for one that wasn't, and closes its socket.
                if (!drained) conn.disconnect()
            }
        }.onFailure { e ->
            // Closed because the caller moved on (a newer keystroke): not an error.
            if (e !is kotlinx.coroutines.CancellationException && isActive) Telemetry.warn("jev.error", null, mapOf("call" to label, "type" to e.javaClass.simpleName))
        }.getOrNull()
    }

    /**
     * Reads a successful answer to its end. Its connection then goes back to the pool by itself,
     * open for the next call; any other is disconnected, which closes its socket.
     */
    private fun drain(conn: HttpURLConnection, status: Int): Boolean =
        status in 200..299 && runCatching { conn.inputStream.use { it.readBytes() } }.isSuccess

    /**
     * Cancelling doesn't stop blocking socket I/O, so a cancelled call (one search let go of, the
     * key removed) would sit out its timeouts, holding a thread and a socket. This closes [conn]
     * the moment the call is cancelled. Undispatched, so it is watching before the request goes out.
     */
    private fun CoroutineScope.disconnectOnCancel(conn: HttpURLConnection): Job {
        val call = coroutineContext.job
        return launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (call.isCancelled) runCatching { conn.disconnect() }
            }
        }
    }

    private fun open(url: String, readMs: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_MS
            readTimeout = readMs
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("HTTP-Referer", REFERER)
            setRequestProperty("X-Title", "Opagent")
        }

    companion object {
        private const val BASE = "https://openrouter.ai/api/v1"
        private const val REFERER = "https://github.com/mattstyles333/folio-launcher"
        const val JEV = "typesafe/jev-1.13"
        const val WRITER = "deepseek/deepseek-v4.1-flash"
        private const val CONNECT_MS = 4_000
        private const val JEV_READ_MS = 5_000
        private const val WRITER_READ_MS = 12_000

        private val json = Json { ignoreUnknownKeys = true }

        /** Too many calls: wait a while instead of sending more. */
        const val RATE_LIMITED = 429

        /** Forbidden: a spending limit spent, or one request blocked (moderation, a guardrail). */
        const val FORBIDDEN = 403

        /**
         * What a call's HTTP status says about the key itself: refused (401), or out of credit (402)
         * or over a spending limit (a 403 that names it, [overLimit]). Null for anything else: a 403
         * for one blocked request (moderation, a guardrail) says nothing about the key, and a rate
         * limit ([RATE_LIMITED]) passes.
         */
        fun keyStatus(httpStatus: Int, overLimit: Boolean = false): BrainStatus? = when (httpStatus) {
            401 -> BrainStatus.Rejected
            402 -> BrainStatus.NoCredit
            FORBIDDEN -> if (overLimit) BrainStatus.NoCredit else null
            else -> null
        }

        /**
         * A 403's body names a spent spending limit (the key's own, a workspace's or a guardrail's
         * budget): OpenRouter puts which in `error.metadata.limit_source`.
         */
        internal fun namesALimit(body: String): Boolean = runCatching {
            json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.get("metadata")?.jsonObject
                ?.get("limit_source")?.jsonPrimitive?.contentOrNull?.isNotEmpty() == true
        }.getOrDefault(false)

        /** OpenRouter keys are `sk-or-…` with no whitespace. */
        fun looksLikeKey(text: String): Boolean =
            text.startsWith("sk-or-") && text.length >= 24 && text.none { it.isWhitespace() }

        internal fun parseAnswers(body: String): Map<String, JevAnswer>? =
            runCatching { json.decodeFromString<SystemOneResponse>(body).answers }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }

        internal fun parseChat(body: String): String? =
            runCatching { json.decodeFromString<ChatResponse>(body) }
                .getOrNull()
                ?.choices
                ?.firstOrNull()
                ?.message
                ?.content
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
    }
}
