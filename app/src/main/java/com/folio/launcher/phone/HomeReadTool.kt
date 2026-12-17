package com.folio.launcher.phone

import android.content.Context
import com.folio.launcher.FolioApp
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Reads the agent-set home lines and what became of them: the current set with each line's state,
 * and the lines the owner tapped or swiped away so the agent can learn. Returns the line text to
 * the calling agent only; nothing is logged, telemetered or stored by this call.
 */
internal class HomeReadTool(private val app: Context) : PhoneTool {
    override val name: String = "home_read"
    override val title: String = "Home lines: read"
    override val description: String =
        "Reads the short personal lines set on the owner's home screen, their expiry and whether each was shown, tapped or dismissed, plus the recent tapped and dismissed lines."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("additionalProperties", false)
    }
    override val needs: List<String> = emptyList()

    override suspend fun call(args: JsonObject): PhoneToolResult = runCatching { handle() }.getOrElse {
        PhoneToolResult("The home lines couldn't be read right now.", isError = true)
    }

    private fun handle(): PhoneToolResult {
        val store = homeStore()
            ?: return PhoneToolResult("Home lines aren't available right now.", isError = true)
        val now = System.currentTimeMillis()
        store.prune(now)
        val snapshot = store.state.value
        val current = snapshot.current.filter { it.expiresAtMs > now }

        val body = buildJsonObject {
            put("now", iso(now))
            putJsonArray("current") {
                for (t in current) {
                    add(buildJsonObject {
                        put("id", t.id)
                        put("kind", t.kind.wire)
                        put("text", t.text)
                        t.detail?.let { put("detail", it) }
                        t.action?.let { put("action", it) }
                        put("priority", t.priority)
                        put("expires_at", iso(t.expiresAtMs))
                        put("state", t.state.wire)
                    })
                }
            }
            putJsonArray("recent") {
                for (t in snapshot.history) {
                    val at = t.stateAtMs ?: continue
                    if (t.state != TidbitState.Tapped && t.state != TidbitState.Dismissed) continue
                    add(buildJsonObject {
                        put("id", t.id)
                        put("kind", t.kind.wire)
                        put("text", t.text)
                        put("state", t.state.wire)
                        put("at", iso(at))
                    })
                }
            }
        }
        return PhoneToolResult(body.toString())
    }

    private fun homeStore(): TidbitsStore? {
        val owner = app.applicationContext as? FolioApp ?: return null
        return runCatching { owner.tidbitsStore }.getOrNull()
    }

    private fun iso(millis: Long): String =
        runCatching {
            OffsetDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault())
                .truncatedTo(ChronoUnit.SECONDS)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        }.getOrDefault("")
}
