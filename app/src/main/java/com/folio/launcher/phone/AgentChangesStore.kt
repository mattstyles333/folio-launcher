package com.folio.launcher.phone

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.folio.launcher.data.AgentChange
import com.folio.launcher.data.SlotPref
import com.folio.launcher.data.startOver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.folioAgentChanges by preferencesDataStore(
    name = "folio_agent_changes",
    corruptionHandler = startOver("agent_changes.corrupt"),
)

/**
 * One logged agent change and what undo needs: for a setting its previous value, for a layout
 * change the previous slots and hidden packages. [line] holds setting names and app labels only.
 */
@Serializable
internal data class AgentChangeEntry(
    val id: String,
    val atMs: Long,
    val tool: String,
    val line: String,
    val undone: Boolean = false,
    val settingKey: String? = null,
    val previousString: String? = null,
    val previousBool: Boolean? = null,
    val previousSlots: List<SlotPref>? = null,
    val previousHidden: List<String>? = null,
)

/**
 * The last twenty changes an agent made to Opagent's own settings and layout, kept on the phone
 * in its own DataStore (pattern: `data/ReplyChipsStore.kt`; lighter than the file-based
 * [TidbitsStore] and already suspend). Settings shows them newest first and can undo each once.
 * Human lines carry app labels and setting names only; never session content, and nothing here
 * reaches telemetry or logs.
 */
internal class AgentChangesStore(context: Context) {
    private val ds = context.applicationContext.folioAgentChanges
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Newest first, at most [MAX_ENTRIES]. */
    val changes: Flow<List<AgentChange>> = ds.data.map { prefs ->
        decode(prefs[KEY]).map { entry ->
            AgentChange(
                id = entry.id,
                atMs = entry.atMs,
                line = entry.line,
                undone = entry.undone,
            )
        }
    }.distinctUntilChanged()

    /** Appends one entry at the front, keeping the last [MAX_ENTRIES]. */
    suspend fun append(entry: AgentChangeEntry) {
        ds.edit { prefs ->
            val current = decode(prefs[KEY])
            prefs[KEY] = json.encodeToString((listOf(entry) + current).take(MAX_ENTRIES))
        }
    }

    /** The entries as stored right now, newest first (for undo). */
    suspend fun entries(): List<AgentChangeEntry> = decode(ds.data.first()[KEY])

    /** Marks one entry undone in place; no new entry is added. */
    suspend fun markUndone(id: String) {
        ds.edit { prefs ->
            val current = decode(prefs[KEY])
            val next = current.map { if (it.id == id && !it.undone) it.copy(undone = true) else it }
            if (next != current) prefs[KEY] = json.encodeToString(next)
        }
    }

    private fun decode(raw: String?): List<AgentChangeEntry> {
        if (raw == null) return emptyList()
        return runCatching { json.decodeFromString<List<AgentChangeEntry>>(raw) }
            .getOrDefault(emptyList())
            .take(MAX_ENTRIES)
    }

    private companion object {
        val KEY = stringPreferencesKey("agent_changes_json")
        const val MAX_ENTRIES = 20
    }
}
