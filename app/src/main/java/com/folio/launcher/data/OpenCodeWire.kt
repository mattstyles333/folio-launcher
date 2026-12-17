package com.folio.launcher.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * What one read of the OpenCode server found: a board, or why there isn't one — and, when an ask's
 * timestamp was settled this tick, the map the store should now keep (brief sh-1f note 3).
 */
data class SessionFetch(
    val link: OpenCodeLink,
    val board: SessionBoard?,
    /**
     * The settled times the store should keep now, or null when they are exactly what it already
     * has (brief sh-3f note 4). A changed map is handed back even when it empties out — the last
     * settled time expired — so "unchanged" and "changed to empty" can't be mistaken for each other.
     */
    val askTimes: Map<String, Long>? = null,
)

/**
 * What one peek read found: the text and asks it shows, why there aren't any, or that the session
 * itself is gone (a 404: the card closes rather than retrying).
 */
data class PeekFetch(val link: OpenCodeLink, val data: PeekData?, val gone: Boolean = false)

/**
 * One connect check's outcome (brief folio-13), with the detail Settings' form shows. The status is
 * the server's; nothing here holds an address, a password or a body.
 */
sealed interface ConnectCheck {
    /** 200 and a JSON object carrying a `data` object: the address answered as OpenCode. */
    data object Ok : ConnectCheck

    /** 401: the password is wrong or changed. */
    data object Unauthorized : ConnectCheck

    /** 200, but the body isn't an OpenCode active map (a proxy's login page, say). */
    data object NotOpenCode : ConnectCheck

    /** Any other status the server answered with. */
    data class Status(val code: Int) : ConnectCheck

    /** No answer at all (timeout, DNS, TLS). */
    data object Unreachable : ConnectCheck
}

/** What Settings' connect form opens with (brief folio-13): the saved address, and a saved password. */
data class OpenCodeSaved(val address: String, val passwordSet: Boolean)

/**
 * The newest Settings connect attempt (brief folio-13c). Connect starts one and keeps its id;
 * Cancel, Disconnect and closing the form bump the newest synchronously, and
 * `HomeViewModel.connectOpenCode` checks its own id immediately before it writes anything — so a
 * slow check that answers after the form moved on saves and restarts nothing.
 */
object OpenCodeAttempt {
    private val newest = java.util.concurrent.atomic.AtomicLong(0)

    /** Starts an attempt and returns its id: only the newest may save. */
    fun begin(): Long = newest.incrementAndGet()

    /** Makes every attempt begun so far dead (Cancel, Disconnect, dismissal). */
    fun abort() {
        newest.incrementAndGet()
    }

    /** True while [attempt] is still the newest; asked right before the save and the restart. */
    fun isCurrent(attempt: Long): Boolean = newest.get() == attempt
}

/**
 * What Settings' connect form shows after one Connect (brief folio-13): always something. Nothing
 * is saved on any outcome but [Connected], and no case carries the password or the server's text.
 */
sealed interface OpenCodeConnectResult {
    /** Saved, and the poll restarted: [summary] is the board's own line ("3 working"). */
    data class Connected(val summary: String) : OpenCodeConnectResult

    /** Not an https address, host and optional port: nothing was sent. */
    data object BadAddress : OpenCodeConnectResult

    /** The password field was empty and none was saved: nothing was sent. */
    data object MissingPassword : OpenCodeConnectResult

    /** 401: nothing was saved, so the saved pair (if any) is untouched. */
    data object RefusedPassword : OpenCodeConnectResult

    /** 200 but not an OpenCode active map (a proxy's page, say): nothing was saved. */
    data object NotOpenCode : OpenCodeConnectResult

    /** No answer at all: [host] is the one to check, never the whole address or the password. */
    data class Unreachable(val host: String) : OpenCodeConnectResult

    /** The server answered with another status: nothing was saved. */
    data class Status(val code: Int) : OpenCodeConnectResult

    /** The new pair couldn't be written to the phone: nothing changed and the old poll still runs. */
    data object SaveFailed : OpenCodeConnectResult

    /** A newer attempt (Cancel, Disconnect, another Connect) made this one dead: nothing to show. */
    data object Cancelled : OpenCodeConnectResult
}

/**
 * What one answer attempt did (brief folio-8). Nothing is ever retried by itself: the card says
 * what happened and the board's next read shows the truth.
 */
sealed interface AnswerOutcome {
    /** The server took it (a 2xx). */
    data class Sent(val status: Int) : AnswerOutcome

    /** It wasn't pending any more before the POST (the re-read found no such id). */
    data class Gone(val status: Int? = null) : AnswerOutcome

    /** The re-read found the ask, but what the card showed has changed: nothing was sent. */
    data object Changed : AnswerOutcome

    /** A 404: the server no longer has the session, form or request. Nothing to send to. */
    data class NotFound(val status: Int? = null) : AnswerOutcome

    /** A status that is neither success nor "gone" (400 for a refused answer, 5xx, …). */
    data class Refused(val status: Int) : AnswerOutcome

    /** A refused password: stop the reads as the poll does. */
    data object Unauthorized : AnswerOutcome

    /** The re-read itself failed, so nothing was sent. */
    data object Unreachable : AnswerOutcome

    /** No response: it may or may not have reached the server. Never resend by itself. */
    data object Unknown : AnswerOutcome

    /** No address or password saved: nothing to send to. */
    data object NotSet : AnswerOutcome

    /** The saved address or password changed after the card was read: nothing was sent. */
    data object ServerChanged : AnswerOutcome
}

internal sealed interface WireReply {
    class Body(val text: String) : WireReply
    data object Unauthorized : WireReply
    /** 404: the id is gone. */
    data object Gone : WireReply
    /** Response exceeded the read's byte cap. */
    data object TooLarge : WireReply
    data object Failed : WireReply
}

/**
 * One POST's outcome: a status; no reply (the request was written and it may have arrived); or
 * not sent at all (it never left the phone, so nothing was created).
 */
internal sealed interface WirePost {
    data class Status(val code: Int) : WirePost
    data object NoReply : WirePost
    data object NotSent : WirePost
}

/**
 * Single OkHttp transport for [OpenCodeClient]: shared connection pool, strict no-redirect /
 * no-retry posture, streaming byte caps, and clean coroutine cancellation.
 */
internal class OpenCodeTransport(
    val base: String,
    password: String,
    connectMs: Long = CONNECT_MS,
    readMs: Long = READ_MS,
) {
    private val auth: String = "Basic " + Base64.getEncoder()
        .encodeToString("$AUTH_USER:$password".toByteArray(Charsets.UTF_8))

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
        .readTimeout(readMs, TimeUnit.MILLISECONDS)
        .writeTimeout(readMs, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    /** Client for long-lived SSE event streams (no read timeout; server sends heartbeats). */
    private val streamHttp: OkHttpClient by lazy {
        http.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    /** Client for the long-lived client-MCP WebSocket (no read timeout; pings every 20 s). */
    private val socketHttp: OkHttpClient by lazy {
        http.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    suspend fun get(
        path: String,
        label: String,
        maxBytes: Int = MAX_BODY_BYTES,
        onFail: ((Map<String, String>) -> Unit)? = null,
    ): WireReply {
        currentCoroutineContext().ensureActive()
        val request = try {
            Request.Builder()
                .url(base + path)
                .get()
                .header("Authorization", auth)
                .header("Accept", "application/json")
                .build()
        } catch (e: Exception) {
            onFail?.invoke(mapOf("call" to label, "type" to e.javaClass.simpleName))
            return WireReply.Failed
        }
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    onFail?.invoke(mapOf("call" to label, "type" to e.javaClass.simpleName))
                    continuation.resume(WireReply.Failed)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!continuation.isActive) return
                        val reply = when (val status = res.code) {
                            in 200..299 -> readBody(res, label, maxBytes, onFail)
                            401 -> WireReply.Unauthorized
                            404 -> WireReply.Gone
                            else -> {
                                onFail?.invoke(mapOf("call" to label, "http_status" to status.toString()))
                                WireReply.Failed
                            }
                        }
                        if (continuation.isActive) continuation.resume(reply)
                    }
                }
            })
        }
    }

    /** One raw connect check returning HTTP status + capped body text, or null on transport failure. */
    suspend fun rawGet(path: String, maxBytes: Int = MAX_BODY_BYTES): Pair<Int, String?>? {
        currentCoroutineContext().ensureActive()
        val request = try {
            Request.Builder()
                .url(base + path)
                .get()
                .header("Authorization", auth)
                .header("Accept", "application/json")
                .build()
        } catch (e: Exception) {
            return null
        }
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!continuation.isActive) return
                        val code = res.code
                        val text = if (code in 200..299) {
                            (readBody(res, "check", maxBytes, null) as? WireReply.Body)?.text
                        } else {
                            null
                        }
                        if (continuation.isActive) continuation.resume(code to text)
                    }
                }
            })
        }
    }

    /**
     * One POST, once: https to the saved address, no redirects, no retries, fixed-length JSON body.
     * DNS/connect/TLS failures before the request hits the wire return [WirePost.NotSent]; any
     * failure after connecting returns [WirePost.NoReply] so callers never duplicate a write.
     */
    suspend fun post(path: String, body: String): WirePost = withContext(Dispatchers.IO) {
        val request = try {
            Request.Builder()
                .url(base + path)
                .post(body.toRequestBody(JSON_MEDIA))
                .header("Authorization", auth)
                .header("Accept", "application/json")
                .build()
        } catch (e: Exception) {
            return@withContext WirePost.NotSent
        }
        val call = http.newCall(request)
        try {
            call.execute().use { res ->
                val code = res.code
                // Drain capped body so the pooled connection stays reusable; status is already kept.
                runCatching {
                    res.body.byteStream().use { input ->
                        val buffer = ByteArray(8 * 1024)
                        var total = 0
                        while (total < MAX_BODY_BYTES) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                        }
                    }
                }
                WirePost.Status(code)
            }
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: Exception) {
            if (isNotSent(e)) WirePost.NotSent else WirePost.NoReply
        }
    }

    /**
     * Opens an SSE stream on [path] (e.g. `/api/event`), invoking [onEvent] for each event type/data
     * pair until cancelled, 401 (returns `false`), or stream EOF/error (returns `true`).
     */
    suspend fun streamEvents(
        path: String,
        onEvent: (event: String, data: String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val request = try {
            Request.Builder()
                .url(base + path)
                .get()
                .header("Authorization", auth)
                .header("Accept", "text/event-stream")
                .header("Cache-Control", "no-cache")
                .build()
        } catch (e: Exception) {
            return@withContext true
        }
        val call = streamHttp.newCall(request)
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val handle = job?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { res ->
                if (res.code == 401) return@withContext false
                if (res.code !in 200..299) return@withContext true
                val reader = res.body.charStream().buffered()
                var eventName = ""
                val data = StringBuilder()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    when {
                        line.isEmpty() -> {
                            if (data.isNotEmpty() || eventName.isNotEmpty()) {
                                onEvent(eventName, data.toString())
                                eventName = ""
                                data.setLength(0)
                            }
                        }
                        line.startsWith(":") -> Unit // SSE comment / keepalive
                        line.startsWith("event:") -> eventName = line.substring(6).trim()
                        line.startsWith("data:") -> {
                            if (data.length < MAX_SSE_EVENT_CHARS) {
                                if (data.isNotEmpty()) data.append('\n')
                                data.append(line.substring(5).trimStart())
                            }
                        }
                    }
                }
                true
            }
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: Exception) {
            true
        } finally {
            handle?.dispose()
        }
    }

    /**
     * Opens the client-MCP WebSocket for [directory] on the saved server: https only (OkHttp's wss
     * upgrade), the same Basic header as every other call. [listener] receives the frames on
     * OkHttp's own threads; the caller owns close and reconnect.
     */
    fun openClientMcp(directory: String, listener: WebSocketListener): WebSocket {
        val https = base.toHttpUrl()
        require(https.scheme == "https") { "OpenCode sockets are wss only" }
        val url = https.newBuilder()
            .addPathSegments("api/experimental/client-mcp")
            .addQueryParameter("name", "phone")
            .addQueryParameter("location[directory]", directory)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", auth)
            .build()
        return socketHttp.newWebSocket(request, listener)
    }

    private fun readBody(
        res: Response,
        label: String,
        maxBytes: Int,
        onFail: ((Map<String, String>) -> Unit)?,
    ): WireReply {
        return try {
            val out = ByteArrayOutputStream()
            res.body.byteStream().use { stream ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > maxBytes) {
                        onFail?.invoke(mapOf("call" to label, "type" to "body_too_large"))
                        return WireReply.TooLarge
                    }
                }
            }
            WireReply.Body(out.toString(Charsets.UTF_8.name()))
        } catch (e: Exception) {
            onFail?.invoke(mapOf("call" to label, "type" to e.javaClass.simpleName))
            WireReply.Failed
        }
    }

    private fun isNotSent(e: Throwable): Boolean {
        var current: Throwable? = e
        while (current != null) {
            if (current is UnknownHostException ||
                current is ConnectException ||
                current is NoRouteToHostException ||
                current is SSLException
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    companion object {
        private const val AUTH_USER = "opencode"
        private const val CONNECT_MS = 4_000L
        private const val READ_MS = 5_000L
        const val MAX_BODY_BYTES = 1024 * 1024
        private const val MAX_SSE_EVENT_CHARS = 16 * 1024
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
