package com.folio.launcher.data

import android.os.SystemClock
import com.folio.hermes.telemetry.Telemetry
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What one read of the OpenCode server found: a board, or why there isn't one. */
data class SessionFetch(val link: OpenCodeLink, val board: SessionBoard?)

/**
 * Read-only GETs against the user's own OpenCode server, over the https address and password
 * pasted in Settings (contract folio-opencode-sessions §1, §3). The password goes only into the
 * Authorization header: never a log, an event attribute, an exception message or [toString].
 */
class OpenCodeClient(baseUrl: String, private val password: String) {
    private val base = baseUrl.trim().trimEnd('/')

    /** Built once; [password] itself is never held in anything that prints. */
    private val auth: String = "Basic " + Base64.getEncoder()
        .encodeToString("$AUTH_USER:$password".toByteArray(Charsets.UTF_8))

    /**
     * One tick: the roots list, the active map and the in-flight jobs, the GETs rule 1 needs, then
     * the forms and permissions for the working sessions. Every outcome is a value; nothing throws
     * out of here but cancellation, and an address or password not set makes no request at all.
     */
    suspend fun fetch(): SessionFetch = withContext(Dispatchers.IO) {
        if (base.isEmpty() || password.isEmpty()) return@withContext SessionFetch(OpenCodeLink.NotSet, null)
        try {
            tick()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AuthFailure) {
            Telemetry.warn("opencode.error", null, mapOf("call" to "auth", "http_status" to 401))
            SessionFetch(OpenCodeLink.Unauthorized, null)
        } catch (e: Exception) {
            Telemetry.warn("opencode.error", null, mapOf("call" to "board", "type" to e.javaClass.simpleName))
            SessionFetch(OpenCodeLink.Unreachable, null)
        }
    }

    private suspend fun tick(): SessionFetch {
        val rows = LinkedHashMap<String, SessionRow>()
        /** Rule 1's child → parent edges: null is a root, absent is unresolved. */
        val parents = HashMap<String, String?>()

        val roots = fetchJson<SessionListResponse>(ROOTS, "roots")
        for (dto in roots.data) {
            dto.toRow()?.let { rows[it.id] = it }
            if (dto.id.isNotEmpty()) parents[dto.id] = dto.parentID
        }

        // Independent, so together.
        val (activeBody, jobBody) = coroutineScope {
            val active = async { fetchJson<ActiveResponse>(ACTIVE, "active") }
            val jobs = async { fetchJson<JobResponse>(JOBS, "jobs") }
            active.await() to jobs.await()
        }
        // Rule 9: only "running" counts; an unknown type is not running.
        val activeIds = activeBody.data.filterValues { it.type == RUNNING }.keys.toSet()
        val jobs = jobBody.data
            .filter { it.status == null || it.status == RUNNING }
            .mapNotNull { job ->
                val parent = job.sessionID ?: return@mapNotNull null
                val child = job.childSessionID ?: return@mapNotNull null
                // The job map gives this edge without a GET.
                parents[child] = parent
                RunningJob(parent, child)
            }

        val seeds = LinkedHashSet<String>()
        seeds += activeIds
        for (job in jobs) {
            seeds += job.parentId
            seeds += job.childId
        }
        resolveParents(seeds.filter { it !in parents }, rows, parents)

        // Contract §3: probe the working ids and the roots they roll up to, at most 8 sessions,
        // at most 4 requests in flight.
        val rootsWithWork = seeds.mapNotNull { SessionRules.rootOf(it, parents) }.distinct()
        val probing = (rootsWithWork + seeds.filter { it in parents }).distinct().take(PROBES_MAX)
        val pending = HashMap<String, Boolean>()
        coroutineScope {
            val gate = Semaphore(4)
            probing.map { id ->
                async {
                    val form = gate.withPermit { get("/api/session/$id/form", "form") }
                    val permission = gate.withPermit { get("/api/session/$id/permission", "permission") }
                    // Contract §3: a 401 anywhere stops the read, so it stops here too.
                    if (form is Reply.Unauthorized || permission is Reply.Unauthorized) throw AuthFailure()
                    if (form.asksForASession() || permission.asksForASession()) pending[id] = true
                }
            }.awaitAll()
        }

        return SessionFetch(
            OpenCodeLink.Ok,
            SessionRules.board(
                rows = rows,
                activeIds = activeIds,
                jobs = jobs,
                parents = parents,
                pending = pending,
                nowMs = System.currentTimeMillis(),
                fetchedAtElapsedMs = SystemClock.elapsedRealtime(),
            ),
        )
    }

    /**
     * Rule 1's fallback: the job map knows some parents, a cached `GET /api/session/<id>` the rest.
     * Unknown, looped or too-deep ids are left out of [parents], so the board drops them.
     */
    private suspend fun resolveParents(
        ids: List<String>,
        rows: MutableMap<String, SessionRow>,
        parents: MutableMap<String, String?>,
    ) {
        var frontier = ids.distinct()
        var hops = 0
        while (frontier.isNotEmpty() && hops < SessionRules.MAX_HOPS) {
            val next = ArrayList<String>()
            for (id in frontier) {
                if (id in parents) continue
                when (val reply = get("/api/session/$id", "session")) {
                    is Reply.Body -> {
                        val dto = parseSession(reply.text) ?: continue
                        if (dto.id.isEmpty()) continue
                        parents[dto.id] = dto.parentID
                        dto.toRow()?.let { rows[it.id] = it }
                        val parent = dto.parentID
                        if (parent != null && parent !in parents) next += parent
                    }
                    Reply.Unauthorized -> throw AuthFailure()
                    // A 404 is an id still in the active map but gone: dropped (contract §1).
                    Reply.Gone, Reply.Failed -> Unit
                }
            }
            frontier = next.distinct()
            hops++
        }
    }

    private suspend fun get(path: String, label: String): Reply = try {
        withContext(Dispatchers.IO) {
            val conn = open(path)
            try {
                when (val status = conn.responseCode) {
                    in 200..299 -> Reply.Body(conn.inputStream.bufferedReader().use { it.readText() })
                    401 -> Reply.Unauthorized
                    404 -> Reply.Gone
                    else -> {
                        Telemetry.warn("opencode.error", null, mapOf("call" to label, "http_status" to status))
                        Reply.Failed
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Telemetry.warn("opencode.error", null, mapOf("call" to label, "type" to e.javaClass.simpleName))
        Reply.Failed
    }

    private fun open(path: String): HttpURLConnection =
        (URL(base + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_MS
            readTimeout = READ_MS
            requestMethod = "GET"
            setRequestProperty("Authorization", auth)
            setRequestProperty("Accept", "application/json")
        }

    private suspend inline fun <reified T> fetchJson(path: String, label: String): T =
        when (val reply = get(path, label)) {
            is Reply.Body -> try {
                json.decodeFromString<T>(reply.text)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                throw ReadFailure()
            }
            Reply.Unauthorized -> throw AuthFailure()
            else -> throw ReadFailure()
        }

    private fun parseSession(body: String): SessionDto? = try {
        json.decodeFromString<SessionResponse>(body).data
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private sealed interface Reply {
        class Body(val text: String) : Reply
        data object Unauthorized : Reply
        /** 404: the id is gone. */
        data object Gone : Reply
        data object Failed : Reply
    }

    /** A wrong or changed password. Never holds one. */
    private class AuthFailure : Exception()

    /** A read or a parse that didn't land. */
    private class ReadFailure : Exception()

    /** Pending forms/permissions are arrays; anything unreadable is no ask, not a crash. */
    private fun Reply.asksForASession(): Boolean = when (this) {
        is Reply.Body -> runCatching { json.decodeFromString<SessionFormResponse>(text).data.isNotEmpty() }
            .getOrDefault(false)
        else -> false
    }

    companion object {
        private const val AUTH_USER = "opencode"
        private const val RUNNING = "running"
        private const val CONNECT_MS = 4_000
        private const val READ_MS = 5_000
        private const val PROBES_MAX = 8

        private const val ROOTS = "/api/session?parentID=null&order=desc&limit=12"
        private const val ACTIVE = "/api/session/active"
        private const val JOBS = "/api/experimental/job"

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * The base URL a pasted address means: https, a host and an optional port, nothing else.
         * Null for any other scheme, or a path, query, fragment or user info. https only.
         */
        fun parseAddress(text: String): String? {
            val raw = text.trim()
            if (raw.isEmpty() || raw.length > 300) return null
            val uri = runCatching { URI(raw) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            val host = uri.host ?: return null
            if (host.isBlank()) return null
            if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
            val path = uri.path.orEmpty()
            if (path.isNotEmpty() && path != "/") return null
            if (uri.port > 65_535) return null
            return if (uri.port > 0) "https://$host:${uri.port}" else "https://$host"
        }
    }
}

@Serializable
internal data class SessionListResponse(val data: List<SessionDto> = emptyList())

/** `GET /api/session/<id>` answers `{"data":Session}` (probed live 2026-11-29). */
@Serializable
internal data class SessionResponse(val data: SessionDto? = null)

@Serializable
internal data class SessionDto(
    val id: String = "",
    val parentID: String? = null,
    val title: String? = null,
    val outcome: String? = null,
    val time: SessionTimeDto? = null,
    val location: SessionLocationDto? = null,
) {
    fun toRow(): SessionRow? {
        if (id.isEmpty()) return null
        return SessionRow(
            id = id,
            parentId = parentID,
            title = title.orEmpty(),
            directory = location?.directory.orEmpty(),
            outcome = outcome,
            createdMs = time?.created ?: 0L,
            updatedMs = time?.updated ?: 0L,
            busyMs = time?.busy,
            idleMs = time?.idle,
            viewedMs = time?.viewed,
            archivedMs = time?.archived,
        )
    }
}

@Serializable
internal data class SessionTimeDto(
    val created: Long = 0L,
    val updated: Long = 0L,
    val busy: Long? = null,
    val idle: Long? = null,
    val viewed: Long? = null,
    val archived: Long? = null,
)

@Serializable
internal data class SessionLocationDto(val directory: String? = null)

@Serializable
internal data class ActiveResponse(val data: Map<String, ActiveDto> = emptyMap())

@Serializable
internal data class ActiveDto(val type: String? = null)

@Serializable
internal data class JobResponse(val data: List<JobDto> = emptyList())

@Serializable
internal data class JobDto(
    val id: String = "",
    val sessionID: String? = null,
    val childSessionID: String? = null,
    val status: String? = null,
)

/** Forms and permissions share the `{"data":[...]}` shape; only "is there one" is read. */
@Serializable
internal data class SessionFormResponse(val data: List<SessionAskDto> = emptyList())

@Serializable
internal data class SessionAskDto(val id: String = "", val sessionID: String? = null)
