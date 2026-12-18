package com.folio.launcher.phone

import android.content.Context
import com.folio.launcher.FolioApp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Sets the short personal lines drawn on the owner's home: replaces the whole set (at most six
 * kept, three lines and one quote drawn). Stores data only; it opens nothing and performs no
 * action. No line text, detail or action is logged, telemetered or echoed in a reason.
 */
internal class HomeShowTool(private val app: Context) : PhoneTool {
    override val name: String = "home_show"
    override val title: String = "Home lines: set"
    override val description: String =
        "Sets the short personal lines on the owner's home screen, replacing the previous set. At most three are drawn, a quote in the quote's place; keep each line true, specific and at most 80 characters; give each an expiry."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("lines") {
                put("type", "array")
                put("description", "The complete new set of lines (at most six kept, highest priority first). An empty array clears the home lines.")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("id") {
                            put("type", "string")
                            put("description", "Optional stable id; reusing a dismissed id keeps it dismissed for 24 hours.")
                        }
                        putJsonObject("kind") {
                            put("type", "string")
                            put("enum", buildJsonArray { TidbitKind.entries.forEach { add(JsonPrimitive(it.wire)) } })
                        }
                        putJsonObject("text") {
                            put("type", "string")
                            put("maxLength", TidbitRules.MAX_TEXT)
                            put("description", "One line of at most 80 characters.")
                        }
                        putJsonObject("detail") {
                            put("type", "string")
                            put("maxLength", TidbitRules.MAX_DETAIL)
                            put("description", "Optional second line of at most 120 characters (a quote's author goes here).")
                        }
                        putJsonObject("action") {
                            put("type", "string")
                            put("description", "Optional: open_app:<package>, open_session:<session id>, open_url:<https url>, open_page:<home|sessions|day|gym|notebook>, or check:<routine item id>.")
                        }
                        putJsonObject("starts_at") {
                            put("type", "string")
                            put("description", "Optional ISO-8601 time with offset or Z; not drawn before it.")
                        }
                        putJsonObject("place") {
                            put("type", "string")
                            put("description", "Optional place id (e.g. home, work, gym); drawn only while the phone is there.")
                        }
                        putJsonObject("priority") {
                            put("type", "integer")
                            put("minimum", 0)
                            put("maximum", 100)
                            put("default", 50)
                            put("description", "0–100, higher drawn first.")
                        }
                        putJsonObject("expires_at") {
                            put("type", "string")
                            put("description", "ISO-8601 time with offset or Z; clamped to between 1 minute and 24 hours from now.")
                        }
                        putJsonObject("ttl_min") {
                            put("type", "integer")
                            put("description", "Minutes from now until the line expires (default 120, clamped to 1–1440).")
                        }
                    }
                    putJsonArray("required") { add(JsonPrimitive("kind")); add(JsonPrimitive("text")) }
                    put("additionalProperties", false)
                }
            }
        }
        putJsonArray("required") { add(JsonPrimitive("lines")) }
        put("additionalProperties", false)
    }
    override val needs: List<String> = emptyList()

    override suspend fun call(args: JsonObject): PhoneToolResult = runCatching { handle(args) }.getOrElse {
        PhoneToolResult("The home lines couldn't be set right now.", isError = true)
    }

    private fun handle(args: JsonObject): PhoneToolResult {
        val rawLines = args["lines"] as? JsonArray
            ?: return PhoneToolResult("Send \"lines\" as a JSON array of lines.", isError = true)
        val store = homeStore()
            ?: return PhoneToolResult("Home lines aren't available right now.", isError = true)

        val now = System.currentTimeMillis()
        val accepted = ArrayList<Pair<Int, Tidbit>>()
        val dropped = ArrayList<Pair<Int, String>>()
        val notes = ArrayList<String>()

        rawLines.forEachIndexed { index, element ->
            val obj = element as? JsonObject
            if (obj == null) {
                dropped += index to "not an object"
                return@forEachIndexed
            }
            val result = TidbitRules.accept(obj, now)
            result.notes.forEach { notes += "line ${index + 1}: $it" }
            val tidbit = result.tidbit
            if (tidbit == null) {
                dropped += index to (result.reason ?: "invalid line")
            } else {
                accepted += index to tidbit
            }
        }

        val ordered = accepted.sortedWith(
            compareByDescending<Pair<Int, Tidbit>> { it.second.priority }.thenBy { it.first },
        )
        val kept = ArrayList<Tidbit>()
        val seen = HashSet<String>()
        for ((index, tidbit) in ordered) {
            if (kept.size >= TidbitRules.MAX_LINES) {
                dropped += index to "over the six-line limit"
                continue
            }
            if (!seen.add(tidbit.id)) {
                dropped += index to "duplicate id"
                continue
            }
            kept += tidbit
        }
        dropped.sortBy { it.first }

        store.replace(kept, now)
        val live = TidbitRules.live(store.state.value.current, now)
        val shownNow = (TidbitRules.lines(live) + listOfNotNull(TidbitRules.quote(live))).map { it.id }

        val body = buildJsonObject {
            put("accepted", kept.size)
            putJsonArray("shown_now") { shownNow.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("dropped") {
                for ((index, reason) in dropped) {
                    add(buildJsonObject {
                        put("index", index)
                        put("reason", reason)
                    })
                }
            }
            putJsonArray("notes") { notes.forEach { add(JsonPrimitive(it)) } }
        }
        return PhoneToolResult(body.toString())
    }

    private fun homeStore(): TidbitsStore? {
        val owner = app.applicationContext as? FolioApp ?: return null
        return runCatching { owner.tidbitsStore }.getOrNull()
    }
}
