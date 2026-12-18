package com.folio.launcher.hub

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** What GET /health found: only whether the address is the hub and its version; no body kept. */
internal sealed interface HubHealth {
    data object Ok : HubHealth
    data object NotHub : HubHealth
    data class Status(val code: Int) : HubHealth
    data object Unreachable : HubHealth
}

/** One POST /v1/sync's raw outcome; the reply body is parsed by [HubProtocol]. */
internal sealed interface HubPost {
    data class Ok(val body: String) : HubPost
    data object Unauthorized : HubPost
    data class Status(val code: Int) : HubPost
    data object Unreachable : HubPost
}

/**
 * The only edge that talks to the owner's hub. Strict https, no redirects (a token never follows
 * one), no automatic retries; the device token rides only in the Authorization header of requests
 * to the saved base address. Nothing is logged and no exception carries the token or a body.
 */
internal class HubClient(
    private val connectMs: Long = CONNECT_MS,
    private val readMs: Long = READ_MS,
) {
    internal val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
        .readTimeout(readMs, TimeUnit.MILLISECONDS)
        .writeTimeout(readMs, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    suspend fun health(base: String): HubHealth {
        val request = try {
            Request.Builder()
                .url(base + "/health")
                .get()
                .header("Accept", "application/json")
                .build()
        } catch (e: Exception) {
            return HubHealth.Unreachable
        }
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(HubHealth.Unreachable)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!continuation.isActive) return
                        val result = when (res.code) {
                            200 -> {
                                val body = runCatching { readLimited(res) }.getOrNull()
                                if (body != null && HubProtocol.isHubHealth(body)) HubHealth.Ok else HubHealth.NotHub
                            }
                            in 500..599 -> HubHealth.Status(res.code)
                            else -> HubHealth.NotHub
                        }
                        continuation.resume(result)
                    }
                }
            })
        }
    }

    suspend fun sync(base: String, token: String, requestBody: String): HubPost {
        val request = try {
            Request.Builder()
                .url(base + "/v1/sync")
                .post(requestBody.toRequestBody(JSON_MEDIA))
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .build()
        } catch (e: Exception) {
            return HubPost.Unreachable
        }
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(HubPost.Unreachable)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!continuation.isActive) return
                        val result = when (res.code) {
                            200 -> {
                                val body = runCatching { readLimited(res) }.getOrNull()
                                if (body != null) HubPost.Ok(body) else HubPost.Unreachable
                            }
                            401 -> HubPost.Unauthorized
                            else -> HubPost.Status(res.code)
                        }
                        continuation.resume(result)
                    }
                }
            })
        }
    }

    private fun readLimited(res: Response): String {
        val out = ByteArrayOutputStream()
        res.body.byteStream().use { stream ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MAX_BODY_BYTES) error("reply too large")
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private companion object {
        const val CONNECT_MS = 5_000L
        const val READ_MS = 15_000L
        const val MAX_BODY_BYTES = 1024 * 1024
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
