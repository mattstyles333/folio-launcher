package com.folio.launcher.phone

import java.net.URI
import java.security.MessageDigest
import java.time.OffsetDateTime
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

internal enum class TidbitKind(val wire: String) {
    Nudge("nudge"),
    Quote("quote"),
    Session("session"),
    Weather("weather"),
    Info("info"),
    Routine("routine"),
    Gym("gym"),
    Health("health");

    companion object {
        fun fromWire(value: String): TidbitKind? = entries.firstOrNull { it.wire == value }
    }
}

internal enum class TidbitState { Shown, Tapped, Dismissed }

internal val TidbitState.wire: String
    get() = when (this) {
        TidbitState.Shown -> "shown"
        TidbitState.Tapped -> "tapped"
        TidbitState.Dismissed -> "dismissed"
    }

internal data class Tidbit(
    val id: String,
    val kind: TidbitKind,
    val text: String,
    val detail: String? = null,
    val action: String? = null,
    val priority: Int = 50,
    val expiresAtMs: Long,
    val receivedAtMs: Long,
    val state: TidbitState = TidbitState.Shown,
    val stateAtMs: Long? = null,
    /** Not drawn before this time (null = now); hub lines carry their own start. */
    val startsAtMs: Long? = null,
    /** Drawn only while the current place equals this id (null = anywhere). */
    val place: String? = null,
)

/**
 * Pure rules for one agent-set home line: what is accepted, normalised, ordered and drawn.
 * Nothing here touches Android or storage, and no reason or note ever echoes the line's text,
 * detail or action.
 */
internal object TidbitRules {
    const val MAX_TEXT = 80
    const val MAX_DETAIL = 120
    const val MAX_LINES = 6
    const val MAX_DRAWN = 3
    const val DEFAULT_TTL_MIN = 120
    const val MIN_TTL_MS = 60_000L
    const val MAX_TTL_MS = 24L * 60 * 60 * 1000
    /** Hub lines may be written up to 36 hours ahead (contract v1). */
    const val MAX_HUB_TTL_MS = 36L * 60 * 60 * 1000
    const val DISMISS_BLOCK_MS = 24L * 60 * 60 * 1000
    const val HISTORY_KEEP_MS = 48L * 60 * 60 * 1000
    const val MAX_HISTORY = 20
    const val MAX_TIME_MS = 10_000_000_000_000L

    /** Pages `open_page:` may name; p2's pager decides what exists. */
    val OPEN_PAGES = setOf("home", "sessions", "day", "gym", "notebook")

    private const val RAW_CAP = 4096
    private const val MAX_ID_CHARS = 64
    private const val MAX_URL_CHARS = 2048
    private const val MAX_PACKAGE_CHARS = 255
    private const val MAX_SESSION_CHARS = 200
    private const val MAX_PLACE_CHARS = 64
    private const val MAX_CHECK_ID_CHARS = 64

    private val PACKAGE = Regex("[A-Za-z0-9_.]+")
    private val SESSION = Regex("[A-Za-z0-9_-]+")
    private val ITEM = Regex("[A-Za-z0-9_.:-]{1,64}")
    private val PLACE = Regex("[A-Za-z0-9_-]{1,64}")

    internal data class Result(
        val tidbit: Tidbit? = null,
        val reason: String? = null,
        val notes: List<String> = emptyList(),
    )

    /**
     * One line from `home_show` or, with [hubLine], from the hub: hub lines may be up to 36 hours
     * ahead and an already-expired one is dropped, never resurrected.
     */
    fun accept(raw: JsonObject, nowMs: Long, hubLine: Boolean = false): Result {
        val notes = ArrayList<String>()

        val kindWire = raw.string("kind") ?: return Result(reason = "missing or unknown kind")
        val kind = TidbitKind.fromWire(kindWire) ?: return Result(reason = "unknown kind")

        val rawText = raw.string("text") ?: return Result(reason = "missing text")
        val text = fit(rawText, MAX_TEXT, "text", notes)
        if (text.isEmpty()) return Result(reason = "empty text")

        val rawDetail = raw.string("detail")
        val detail = when {
            raw["detail"] == null || raw["detail"] is JsonNull -> null
            rawDetail != null -> fit(rawDetail, MAX_DETAIL, "detail", notes).ifEmpty { null }
            else -> {
                notes += "detail dropped (not a string)"
                null
            }
        }

        var action: String? = null
        val actionElement = raw["action"]
        if (actionElement != null && actionElement !is JsonNull) {
            val rawAction = raw.string("action")
            if (rawAction == null) {
                notes += "action dropped (not a string)"
            } else {
                val checked = checkAction(rawAction.trim())
                if (checked.action != null) {
                    action = checked.action
                } else {
                    notes += "action dropped (${checked.reason ?: "unsupported"})"
                }
            }
        }

        val priority = (raw["priority"] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.intOrNull
            ?.coerceIn(0, 100)
            ?: 50

        var startsAtMs: Long? = null
        val startsElement = raw["starts_at"]
        if (startsElement != null && startsElement !is JsonNull) {
            val rawStarts = raw.string("starts_at")
            val parsedStarts = rawStarts?.let {
                runCatching { OffsetDateTime.parse(it.trim()).toInstant().toEpochMilli() }.getOrNull()
            }
            if (parsedStarts == null || parsedStarts !in 1..MAX_TIME_MS) {
                notes += "starts_at ignored (bad format)"
            } else {
                startsAtMs = parsedStarts
            }
        }

        var place: String? = null
        val placeElement = raw["place"]
        if (placeElement != null && placeElement !is JsonNull) {
            val rawPlace = raw.string("place")?.trim()
            if (rawPlace == null || rawPlace.length > MAX_PLACE_CHARS || !PLACE.matches(rawPlace)) {
                notes += "place dropped (bad place)"
            } else {
                place = rawPlace
            }
        }

        var requestedExpiry: Long? = null
        val expiresElement = raw["expires_at"]
        if (expiresElement != null && expiresElement !is JsonNull) {
            val rawExpires = raw.string("expires_at")
            val parsed = rawExpires?.let {
                runCatching { OffsetDateTime.parse(it.trim()).toInstant().toEpochMilli() }.getOrNull()
            }
            if (parsed == null) {
                notes += "expires_at ignored (bad format)"
            } else {
                requestedExpiry = parsed
            }
        }
        if (requestedExpiry == null) {
            val ttlMin = (raw["ttl_min"] as? JsonPrimitive)
                ?.takeIf { !it.isString }
                ?.intOrNull
            if (ttlMin != null) requestedExpiry = nowMs + ttlMin.toLong() * 60_000L
        }
        val rawExpiry = requestedExpiry ?: (nowMs + DEFAULT_TTL_MIN * 60_000L)
        if (hubLine && rawExpiry <= nowMs) return Result(reason = "already expired")
        val expiresAtMs = if (hubLine) {
            rawExpiry.coerceAtMost(nowMs + MAX_HUB_TTL_MS)
        } else {
            rawExpiry.coerceIn(nowMs + MIN_TTL_MS, nowMs + MAX_TTL_MS)
        }
        if (expiresAtMs != rawExpiry) notes += "expiry clamped"

        val id = raw.string("id")?.let { cleanId(it) } ?: generatedId(kind, text)

        val tidbit = Tidbit(
            id = id,
            kind = kind,
            text = text,
            detail = detail,
            action = action,
            priority = priority,
            expiresAtMs = expiresAtMs,
            receivedAtMs = nowMs,
            state = TidbitState.Shown,
            stateAtMs = null,
            startsAtMs = startsAtMs,
            place = place,
        )
        return Result(tidbit = tidbit, notes = notes)
    }

    /**
     * Started, not expired, still shown and in place ([place] is the phone's current place id, null
     * when unknown; a place-bound line is not drawn until the place matches), highest priority
     * first, then newest.
     */
    fun live(all: List<Tidbit>, nowMs: Long, place: String? = null): List<Tidbit> =
        all.filter {
            it.state == TidbitState.Shown && it.expiresAtMs > nowMs &&
                (it.startsAtMs == null || it.startsAtMs <= nowMs) &&
                (it.place == null || it.place == place)
        }
            .sortedWith(
                compareByDescending<Tidbit> { it.priority }
                    .thenByDescending { it.receivedAtMs }
                    .thenBy { it.id },
            )

    /**
     * The non-quote lines drawn on the home: at most [MAX_DRAWN] in all, with a live quote
     * taking its own place among the three (so two rows and the quote when there is one).
     */
    fun lines(live: List<Tidbit>): List<Tidbit> {
        val hasQuote = live.any { it.kind == TidbitKind.Quote }
        val room = if (hasQuote) (MAX_DRAWN - 1).coerceAtLeast(0) else MAX_DRAWN
        return live.filter { it.kind != TidbitKind.Quote }.take(room)
    }

    /** The first live quote, or null. */
    fun quote(live: List<Tidbit>): Tidbit? =
        live.firstOrNull { it.kind == TidbitKind.Quote }

    /** Whether an action is one of the three stored forms; used when reading a stored file. */
    fun actionOk(action: String): Boolean = checkAction(action).action != null

    /** Whether a stored tidbit still satisfies the bounds this build writes. */
    fun storable(tidbit: Tidbit): Boolean =
        tidbit.id.isNotEmpty() && tidbit.id.length <= MAX_ID_CHARS && oneLine(tidbit.id) &&
            oneLine(tidbit.text) && tidbit.text.isNotEmpty() && tidbit.text.length <= MAX_TEXT &&
            (tidbit.detail == null || (
                oneLine(tidbit.detail) && tidbit.detail.isNotEmpty() && tidbit.detail.length <= MAX_DETAIL
                )) &&
            (tidbit.action == null || actionOk(tidbit.action)) &&
            tidbit.priority in 0..100 &&
            tidbit.expiresAtMs in 1..MAX_TIME_MS &&
            tidbit.receivedAtMs in 1..MAX_TIME_MS &&
            (tidbit.startsAtMs == null || tidbit.startsAtMs in 1..MAX_TIME_MS) &&
            (tidbit.place == null || (
                tidbit.place.length <= MAX_PLACE_CHARS && PLACE.matches(tidbit.place)
                )) &&
            (tidbit.state == TidbitState.Shown || (tidbit.stateAtMs != null && tidbit.stateAtMs in 1..MAX_TIME_MS))

    private data class ActionCheck(val action: String?, val reason: String?)

    private fun checkAction(action: String): ActionCheck = when {
        action.startsWith("open_app:") -> {
            val pkg = action.removePrefix("open_app:")
            if (pkg.length <= MAX_PACKAGE_CHARS && PACKAGE.matches(pkg)) {
                ActionCheck(action, null)
            } else {
                ActionCheck(null, "bad package")
            }
        }
        action.startsWith("open_session:") -> {
            val id = action.removePrefix("open_session:")
            if (id.length <= MAX_SESSION_CHARS && SESSION.matches(id)) {
                ActionCheck(action, null)
            } else {
                ActionCheck(null, "bad session id")
            }
        }
        action.startsWith("open_page:") -> {
            val page = action.removePrefix("open_page:")
            if (page in OPEN_PAGES) ActionCheck(action, null) else ActionCheck(null, "unknown page")
        }
        action.startsWith("check:") -> {
            val id = action.removePrefix("check:")
            if (id.length <= MAX_CHECK_ID_CHARS && ITEM.matches(id)) {
                ActionCheck(action, null)
            } else {
                ActionCheck(null, "bad routine item id")
            }
        }
        action == "talk" -> ActionCheck(null, "talk not supported yet")
        action.startsWith("open_url:") -> {
            val url = action.removePrefix("open_url:").trim()
            val uri = runCatching { URI(url) }.getOrNull()
            when {
                uri == null || url.length > MAX_URL_CHARS -> ActionCheck(null, "bad url")
                !uri.scheme.equals("https", ignoreCase = true) -> ActionCheck(null, "not https")
                uri.host.isNullOrBlank() -> ActionCheck(null, "bad url")
                else -> ActionCheck("open_url:$url", null)
            }
        }
        else -> ActionCheck(null, "unsupported")
    }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun cleanId(raw: String): String? {
        val clean = buildString {
            for (ch in raw) {
                if (length >= MAX_ID_CHARS) break
                if (ch.isWhitespace() || ch == '\u0085' || ch == '\u2028' || ch == '\u2029') continue
                if (ch.code < 0x20 || ch.code in 0x7F..0x9F) continue
                append(ch)
            }
        }
        return clean.ifEmpty { null }
    }

    private fun generatedId(kind: TidbitKind, text: String): String {
        val digest = runCatching {
            MessageDigest.getInstance("SHA-256").digest("${kind.wire}:$text".toByteArray(Charsets.UTF_8))
        }.getOrNull()
        val hex = digest?.take(6)?.joinToString("") { "%02x".format(it) }
            ?: Integer.toHexString(text.hashCode())
        return "${kind.wire}-$hex"
    }

    /** Collapse whitespace, line breaks and control characters to single spaces, and trim. */
    private fun normalize(input: String, cap: Int): String {
        val bounded = if (input.length > cap) input.substring(0, cap) else input
        val out = StringBuilder(bounded.length)
        var pendingSpace = false
        for (ch in bounded) {
            val breakable = ch.isWhitespace() || ch == '\u0085' || ch == '\u2028' || ch == '\u2029' ||
                ch.code < 0x20 || ch.code in 0x7F..0x9F
            if (breakable) {
                pendingSpace = out.isNotEmpty()
            } else {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.append(ch)
            }
        }
        return out.toString().trim()
    }

    /** Normalise [raw], then cut it to [max] characters with an ellipsis when longer. */
    private fun fit(raw: String, max: Int, what: String, notes: MutableList<String>): String {
        val normalized = normalize(raw, RAW_CAP)
        if (normalized.length <= max) return normalized
        notes += "$what truncated to $max characters"
        var end = max - 1
        if (end > 0 && normalized[end - 1].isHighSurrogate()) end -= 1
        return normalized.substring(0, end).trimEnd() + "…"
    }

    /** No line breaks or control characters; ordinary spaces are fine. */
    private fun oneLine(value: String): Boolean =
        value.none {
            it == '\u0085' || it == '\u2028' || it == '\u2029' ||
                it.code < 0x20 || it.code in 0x7F..0x9F
        }
}
