package com.folio.launcher.hub

/** What the last hub sync ended as, for the Settings › Hub status line (codes and counts only). */
enum class HubResult(val wire: String) {
    None(""),
    Ok("ok"),
    Refused("refused"),
    NoNetwork("no_network"),
    Unreachable("unreachable"),
    Http("http");

    companion object {
        fun fromWire(value: String): HubResult = entries.firstOrNull { it.wire == value && it != None } ?: None
    }
}

/**
 * The hub link as Settings shows it: whether both address and token are saved, whether a sync is
 * running, and the last outcome — never the address, the token or any content.
 */
data class HubStatus(
    val configured: Boolean = false,
    val syncing: Boolean = false,
    val lastSyncAtMs: Long? = null,
    val linesCount: Int? = null,
    val result: HubResult = HubResult.None,
    val httpCode: Int? = null,
)

/** What Settings › Hub opens with: the saved address, and whether a token is saved. */
data class HubSaved(val address: String, val tokenSet: Boolean)

/** What Settings › Hub shows after one Connect: always something, never the token or server text. */
sealed interface HubConnectResult {
    /** Health answered and the first sync succeeded: saved, scheduled and synced. */
    data class Connected(val summary: String) : HubConnectResult

    /** Not an https address, host and optional port: nothing was sent. */
    data object BadAddress : HubConnectResult

    /** The token field was empty and none was saved for this address: nothing was sent. */
    data object MissingToken : HubConnectResult

    /** 401 from /v1/sync: nothing was saved, so the saved pair (if any) is untouched. */
    data object RefusedToken : HubConnectResult

    /** /health answered 200 but not as Opagent's hub. */
    data object NotHub : HubConnectResult

    /** No answer at all: [host] is the one to check, never the whole address or the token. */
    data class Unreachable(val host: String) : HubConnectResult

    /** The hub answered with another status. */
    data class Status(val code: Int) : HubConnectResult

    /** No network on the phone. */
    data object NoNetwork : HubConnectResult

    /** The new pair couldn't be written to the phone. */
    data object SaveFailed : HubConnectResult

    /** A newer attempt (Disconnect, another Connect) made this one dead: nothing to show. */
    data object Cancelled : HubConnectResult
}

/** One sync call's outcome. */
sealed interface HubSyncOutcome {
    data class Ok(val linesCount: Int, val eventsSent: Int, val eventsAccepted: Int) : HubSyncOutcome
    data object NotConfigured : HubSyncOutcome
    data object NoNetwork : HubSyncOutcome
    data object Refused : HubSyncOutcome
    data object Unreachable : HubSyncOutcome
    data class Http(val code: Int) : HubSyncOutcome
    data object Failed : HubSyncOutcome

    /** Whether the worker should ask WorkManager to back off and retry. */
    val retryable: Boolean
        get() = when (this) {
            NoNetwork, Unreachable -> true
            is Http -> code >= 500
            else -> false
        }
}

/** Status line wording for Settings › Hub and the Hub row; pure. */
object HubText {
    fun statusLine(status: HubStatus, nowMs: Long): String = when {
        !status.configured -> "Not set up. Tap to connect."
        status.syncing -> "Syncing..."
        status.result == HubResult.Ok -> {
            val ago = status.lastSyncAtMs?.let { ago(nowMs - it) }
            val lines = status.linesCount?.let { count ->
                "$count ${if (count == 1) "line" else "lines"}"
            }
            when {
                ago != null && lines != null -> "Synced $ago · $lines"
                ago != null -> "Synced $ago"
                lines != null -> "Synced · $lines"
                else -> "Synced"
            }
        }
        status.result == HubResult.Refused -> "Hub refused the token"
        status.result == HubResult.NoNetwork -> "No network"
        status.result == HubResult.Unreachable -> "Couldn't reach the hub"
        status.result == HubResult.Http -> "Hub answered ${status.httpCode ?: "an error"}"
        status.lastSyncAtMs != null -> "Synced ${ago(nowMs - status.lastSyncAtMs)}"
        else -> "Not synced yet"
    }

    private fun ago(deltaMs: Long): String {
        val ms = deltaMs.coerceAtLeast(0L)
        val min = ms / 60_000L
        return when {
            min < 1 -> "just now"
            min < 60 -> "$min min ago"
            min < 24 * 60 -> "${min / 60} h ago"
            else -> "${min / (24 * 60)} d ago"
        }
    }
}
