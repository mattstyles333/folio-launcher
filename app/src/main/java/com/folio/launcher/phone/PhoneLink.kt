package com.folio.launcher.phone

import android.os.SystemClock
import com.folio.launcher.data.OpenCodeClient
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Why a link stopped for good: the server refused the upgrade, or has no client-MCP endpoint. */
internal enum class PhoneLinkStopReason(val word: String) {
    Unsupported("unsupported"),
    Refused("refused"),
}

/**
 * One client-MCP WebSocket for one project directory on the saved server. Each text frame goes to
 * [PhoneMcp.handle] off the socket thread (so a slow tool never blocks `ping`), and its reply goes
 * out on the same socket; no frames, arguments or results are logged or stored here. Failures and
 * server closes retry on the poll's back-off ladder (5 → 10 → 20 → 40 → 60 s); HTTP 401/403/404 on
 * the upgrade stops for good and reports its reason once. [close] ends the socket with 1000 and
 * stops every reconnect; nothing is sent after it.
 */
internal class PhoneLink(
    val directory: String,
    private val client: OpenCodeClient,
    private val mcp: PhoneMcp,
    scope: CoroutineScope,
    private val onChanged: () -> Unit = {},
    private val onStopped: (PhoneLinkStopReason) -> Unit = {},
) {
    private val linkJob: Job = SupervisorJob(scope.coroutineContext[Job])
    private val linkScope = CoroutineScope(scope.coroutineContext + linkJob)

    /** Guards [closed], [socket] and every send/close on it, against OkHttp's listener threads. */
    private val lock = Any()
    private var closed = false
    private var socket: WebSocket? = null

    /** True between `onOpen` and the end of the socket: the server can receive frames now. */
    private val isOpen = AtomicBoolean(false)
    private val connectedState = AtomicBoolean(false)

    /** The permanent stop reason, if the server refused (401/403) or has no endpoint (404). */
    @Volatile
    var stopReason: PhoneLinkStopReason? = null
        private set

    /** Whether the socket is open right now. */
    val connected: Boolean get() = connectedState.get()

    init {
        linkScope.launch {
            try {
                connectLoop()
            } finally {
                shutdown()
            }
        }
    }

    private sealed interface Attempt {
        data class OpenedAndEnded(val stable: Boolean) : Attempt
        data object Failed : Attempt
        data object Cancelled : Attempt
        data class Permanent(val reason: PhoneLinkStopReason) : Attempt
    }

    private suspend fun connectLoop() {
        var backoff = 0
        while (currentCoroutineContext().isActive) {
            if (isClosed()) return
            val stable = when (val outcome = connectOnce()) {
                is Attempt.OpenedAndEnded -> outcome.stable
                Attempt.Failed -> false
                Attempt.Cancelled -> return
                is Attempt.Permanent -> {
                    stopReason = outcome.reason
                    onStopped(outcome.reason)
                    return
                }
            }
            if (isClosed()) return
            // Only a socket that stayed up resets the ladder; a flapping server backs off too.
            if (stable) backoff = 0
            val delayMs = BACKOFF_MS[backoff.coerceAtMost(BACKOFF_MS.lastIndex)]
            backoff = (backoff + 1).coerceAtMost(BACKOFF_MS.lastIndex)
            delay(delayMs)
        }
    }

    private suspend fun connectOnce(): Attempt {
        val done = CompletableDeferred<Attempt>()
        val opened = AtomicBoolean(false)
        val openedAt = AtomicLong(0L)
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val rejected = synchronized(lock) {
                    if (closed) {
                        true
                    } else {
                        socket = webSocket
                        isOpen.set(true)
                        opened.set(true)
                        openedAt.set(SystemClock.elapsedRealtime())
                        connectedState.set(true)
                        false
                    }
                }
                if (rejected) {
                    webSocket.close(1000, null)
                    done.complete(Attempt.Cancelled)
                    return
                }
                onChanged()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (isClosed()) return
                // One coroutine per frame: a slow tool never blocks another frame (or `ping`).
                linkScope.launch(Dispatchers.Default) {
                    val reply = mcp.handle(text)
                    if (reply != null) sendText(webSocket, reply)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                val ack = synchronized(lock) { !closed && socket === webSocket }
                if (ack) webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish(webSocket)
                done.complete(ended())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finish(webSocket)
                val reason = when (response?.code) {
                    401, 403 -> PhoneLinkStopReason.Refused
                    404 -> PhoneLinkStopReason.Unsupported
                    else -> null
                }
                when {
                    isClosed() -> done.complete(Attempt.Cancelled)
                    reason != null -> done.complete(Attempt.Permanent(reason))
                    else -> done.complete(ended())
                }
            }

            private fun ended(): Attempt = if (!opened.get()) {
                Attempt.Failed
            } else {
                Attempt.OpenedAndEnded(SystemClock.elapsedRealtime() - openedAt.get() >= STABLE_MS)
            }
        }
        val webSocket = try {
            client.openClientMcp(directory, listener)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never echo the exception's message: the URL carries the directory.
            return Attempt.Failed
        }
        val cancelled = synchronized(lock) {
            if (closed) {
                true
            } else {
                if (socket == null && !done.isCompleted) socket = webSocket
                false
            }
        }
        if (cancelled) {
            webSocket.cancel()
            done.complete(Attempt.Cancelled)
        }
        return done.await()
    }

    private fun finish(webSocket: WebSocket) {
        synchronized(lock) {
            isOpen.set(false)
            connectedState.set(false)
            if (socket === webSocket) socket = null
        }
        onChanged()
    }

    private fun sendText(webSocket: WebSocket, text: String) {
        synchronized(lock) {
            if (closed || socket !== webSocket) return
            webSocket.send(text)
        }
    }

    /** Tells the server the offered tool list changed; a no-op until the socket is open. */
    fun notifyListChanged() {
        val frame = mcp.listChanged()
        synchronized(lock) {
            if (closed || !isOpen.get()) return
            socket?.send(frame)
        }
    }

    /** Closes with 1000 and stops reconnecting; safe to call more than once. */
    fun close() {
        val alreadyClosed = synchronized(lock) {
            if (closed) true else { closed = true; false }
        }
        if (alreadyClosed) return
        linkJob.cancel()
        shutdown()
        onChanged()
    }

    /** Stops any socket and reconnect; the final stop of the link job runs this too on cancel. */
    private fun shutdown() {
        val webSocket: WebSocket?
        val wasOpen: Boolean
        synchronized(lock) {
            closed = true
            webSocket = socket
            socket = null
            wasOpen = isOpen.get()
            isOpen.set(false)
            connectedState.set(false)
        }
        if (webSocket != null) {
            if (wasOpen) webSocket.close(1000, null) else webSocket.cancel()
        }
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    private companion object {
        /** The poll's own back-off ladder (LinkPolicy): 5 → 10 → 20 → 40 → 60 s. */
        val BACKOFF_MS = longArrayOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)

        /** A socket up at least this long resets the ladder; a flapping server keeps backing off. */
        const val STABLE_MS = 30_000L
    }
}
