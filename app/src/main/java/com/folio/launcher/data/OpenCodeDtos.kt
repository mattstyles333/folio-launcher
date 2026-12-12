package com.folio.launcher.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
internal data class SessionResponse(val data: SessionDto? = null)

/** `{"data":[...]}` with the rows left whole: one row that doesn't fit is dropped later, not here. */
@Serializable
internal data class RowsResponse(val data: List<JsonElement> = emptyList())

/** A sessions page with its pagination cursor (brief ind-1b note 1): `cursor.next` is the next page. */
@Serializable
internal data class SessionsPageDto(
    val data: List<JsonElement> = emptyList(),
    val cursor: SessionsCursorDto? = null,
)

@Serializable
internal data class SessionsCursorDto(val next: String? = null)

@Serializable
internal data class SessionDto(
    val id: String = "",
    val parentID: String? = null,
    val title: String? = null,
    val outcome: String? = null,
    val time: SessionTimeDto? = null,
    val location: SessionLocationDto? = null,
    /** The session's own cost in USD (brief ind-1); null when the read didn't carry it. */
    val cost: Double? = null,
    /** The session's own token counts (brief ind-1); null when the read didn't carry it. */
    val tokens: SessionTokensDto? = null,
    val agent: String? = null,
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
            tokensTotal = tokens?.total(),
            costUsd = cost,
            agent = agent,
        )
    }
}

/**
 * `Session.Info.tokens` (live OpenAPI): input, output, reasoning and cache read/write. Numbers are
 * read as doubles so an integer or a decimal both decode; the board sums them to a Long.
 */
@Serializable
internal data class SessionTokensDto(
    val input: Double? = null,
    val output: Double? = null,
    val reasoning: Double? = null,
    val cache: SessionCacheDto? = null,
) {
    /** Input + output + reasoning + cache read + cache write, or null when none of them is known. */
    fun total(): Long? {
        val parts = listOfNotNull(input, output, reasoning, cache?.read, cache?.write)
        if (parts.isEmpty()) return null
        return parts.sum().toLong()
    }
}

@Serializable
internal data class SessionCacheDto(val read: Double? = null, val write: Double? = null)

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
internal data class JobDto(
    val id: String = "",
    val sessionID: String? = null,
    val childSessionID: String? = null,
    val status: String? = null,
    val time: JobTimeDto? = null,
)

/** When a running job started (brief sh-1, behaviour 7): an idle root's children began then. */
@Serializable
internal data class JobTimeDto(val started: Long? = null)
