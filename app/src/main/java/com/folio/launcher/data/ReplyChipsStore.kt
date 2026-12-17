package com.folio.launcher.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.folioReplies by preferencesDataStore(
    name = "folio_replies",
    corruptionHandler = startOver("replies.corrupt"),
)

@Serializable
internal data class ReplyChipsData(
    val sends: Map<String, List<Long>> = emptyMap(),
)

/**
 * Short follow-up lines the owner has actually had sent (lines sent as replies, never answers to
 * forms or permissions), counted on the phone only. Each line keeps its send times for 30 days so
 * the docket can offer the most-used ones as reply chips; cleared from Settings › Advanced.
 */
internal class ReplyChipsStore(context: Context) {
    private val ds = context.applicationContext.folioReplies
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val sends: Flow<Map<String, List<Long>>> = ds.data.map { prefs ->
        val raw = prefs[KEY] ?: return@map emptyMap()
        runCatching { json.decodeFromString<ReplyChipsData>(raw).sends }.getOrDefault(emptyMap())
    }.distinctUntilChanged()

    /** Up to three chips: learned lines first, then seeds until the row is full. */
    val chips: Flow<List<String>> = sends
        .map { rankReplies(it, System.currentTimeMillis()) }
        .map { learned ->
            val out = learned.toMutableList()
            for (seed in SEEDS) {
                if (out.size >= MAX_CHIPS) break
                if (out.none { it.equals(seed, ignoreCase = true) }) out += seed
            }
            out.take(MAX_CHIPS)
        }
        .distinctUntilChanged()

    /** How many learned lines are kept. */
    val count: Flow<Int> = sends.map { it.size }.distinctUntilChanged()

    suspend fun record(line: String, nowMs: Long) {
        val cleaned = line.trim()
        if (!storable(cleaned)) return
        ds.edit { prefs ->
            val current = prefs[KEY]?.let {
                runCatching { json.decodeFromString<ReplyChipsData>(it) }.getOrNull()
            } ?: ReplyChipsData()
            val existing = current.sends.keys.firstOrNull { it.equals(cleaned, ignoreCase = true) }
            val key = existing ?: cleaned
            val merged = current.sends.toMutableMap()
            merged[key] = (merged[key].orEmpty() + nowMs)
            val cutoff = nowMs - Ranking.USAGE_WINDOW_MS
            val pruned = merged
                .mapValues { (_, times) -> times.filter { it >= cutoff } }
                .filterValues { it.isNotEmpty() }
                .toMutableMap()
            while (pruned.size > MAX_LINES) {
                val oldest = pruned.minByOrNull { (_, times) -> times.maxOrNull() ?: Long.MIN_VALUE }?.key ?: break
                pruned.remove(oldest)
            }
            prefs[KEY] = json.encodeToString(ReplyChipsData(pruned))
        }
    }

    suspend fun clear() {
        ds.edit { prefs -> prefs.remove(KEY) }
    }

    companion object {
        private val KEY = stringPreferencesKey("replies_json")
        private const val MAX_LINE_CHARS = 60
        private const val MAX_LINES = 24
        private const val MAX_CHIPS = 3
        private val SEEDS = listOf("Continue", "Yes, go ahead")

        private fun storable(line: String): Boolean =
            line.length in 1..MAX_LINE_CHARS &&
                line.none { it == '\n' || it == '\r' || it == '\u0085' || it == '\u2028' || it == '\u2029' }
    }
}

/**
 * Best first: lines sent at least twice in the last 30 days, scored 7-day sends ×4 plus 30-day
 * sends, ties to the most recent send; top three. Pure, so the window can be reasoned about.
 */
internal fun rankReplies(sends: Map<String, List<Long>>, nowMs: Long): List<String> {
    val d7 = nowMs - 7 * Ranking.DAY_MS
    val d30 = nowMs - Ranking.USAGE_WINDOW_MS
    class Ranked(val line: String, val score: Int, val last: Long)
    val ranked = sends.mapNotNull { (line, times) ->
        var in7 = 0
        var in30 = 0
        var last = Long.MIN_VALUE
        for (t in times) {
            if (t >= d30) {
                in30++
                if (t > last) last = t
                if (t >= d7) in7++
            }
        }
        if (in30 < 2) return@mapNotNull null
        Ranked(line, in7 * 4 + in30, last)
    }
    return ranked
        .sortedWith(compareByDescending<Ranked> { it.score }.thenByDescending { it.last })
        .take(3)
        .map { it.line }
}
