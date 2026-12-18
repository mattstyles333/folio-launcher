package com.folio.launcher.phone

import android.content.Context
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** The current agent-set lines plus the last tapped or dismissed ones, as one snapshot. */
internal data class TidbitsSnapshot(
    val current: List<Tidbit> = emptyList(),
    val history: List<Tidbit> = emptyList(),
)

/**
 * The agent-set home lines, kept in `filesDir` (`tidbits.json`, its own schema): at most six
 * current lines and a history of the last twenty tapped or dismissed, kept 48 hours. The file is
 * pure data and never logged. One synchronous [load] runs at construction so the first frame can
 * draw the saved lines; every write or delete is atomic and queued on one serial writer off the
 * main thread. A damaged file is removed rather than half-read.
 */
internal class TidbitsStore(context: Context) {
    private val dir: File = context.applicationContext.filesDir
    private val file = File(dir, FILE_NAME)
    private val temp = File(dir, "$FILE_NAME.tmp")

    /** The one writer: writes and deletes apply in the order they were asked for, never on main. */
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tidbits-store").apply { isDaemon = true }
    }

    private val lock = Any()

    /** Bumped by every invalidation; a queued write from before it is dropped, not applied. */
    @Volatile
    private var epoch = 0L

    private val _state = MutableStateFlow(load())

    val state: StateFlow<TidbitsSnapshot> = _state.asStateFlow()

    /**
     * The new set replaces the current one (at most [limit] kept, priority first; six for
     * `home_show`, up to sixteen from the hub). A new line whose id matches a current or
     * historical line Dismissed within the last 24 hours stays dismissed.
     */
    fun replace(accepted: List<Tidbit>, nowMs: Long, limit: Int = TidbitRules.MAX_LINES) {
        update { old ->
            val dismissedAt = HashMap<String, Long>()
            fun noteDismissed(list: List<Tidbit>) {
                for (t in list) {
                    if (t.state != TidbitState.Dismissed) continue
                    val at = t.stateAtMs ?: t.receivedAtMs
                    val existing = dismissedAt[t.id]
                    if (existing == null || at > existing) dismissedAt[t.id] = at
                }
            }
            noteDismissed(old.current)
            noteDismissed(old.history)

            val selected = ArrayList<Tidbit>()
            val seen = HashSet<String>()
            val ordered = accepted.filter { TidbitRules.storable(it) }
                .sortedWith(
                    compareByDescending<Tidbit> { it.priority }
                        .thenByDescending { it.receivedAtMs },
                )
            for (t in ordered) {
                if (selected.size >= limit) break
                if (!seen.add(t.id)) continue
                val dAt = dismissedAt[t.id]
                val next = if (dAt != null && nowMs - dAt < TidbitRules.DISMISS_BLOCK_MS) {
                    t.copy(state = TidbitState.Dismissed, stateAtMs = dAt)
                } else {
                    t
                }
                selected += next
            }

            val historyBase = old.history + old.current.filter { t ->
                (t.state == TidbitState.Tapped || t.state == TidbitState.Dismissed) &&
                    old.history.none { it.id == t.id }
            }
            TidbitsSnapshot(current = selected, history = pruneHistory(historyBase, nowMs))
        }
    }

    /** Marks one current line tapped or dismissed (or shown again) and records history. */
    fun mark(id: String, state: TidbitState, nowMs: Long) {
        update { old ->
            val index = old.current.indexOfFirst { it.id == id }
            if (index < 0) return@update old
            val updated = old.current[index].copy(state = state, stateAtMs = nowMs)
            val current = old.current.mapIndexed { i, t -> if (i == index) updated else t }
                .filterIndexed { i, t -> i == index || t.expiresAtMs > nowMs }
            val historyBase = old.history
            val history = if (state == TidbitState.Tapped || state == TidbitState.Dismissed) {
                listOf(updated) + historyBase.filter { it.id != id }
            } else {
                historyBase
            }
            TidbitsSnapshot(current = current, history = pruneHistory(history, nowMs))
        }
    }

    /** Drops expired current lines and history older than 48 hours (or beyond twenty). */
    fun prune(nowMs: Long) {
        update { old ->
            val current = old.current.filter { it.expiresAtMs > nowMs }
            val history = pruneHistory(old.history, nowMs)
            TidbitsSnapshot(current = current, history = history)
        }
    }

    /** Forgets everything and removes the file, off main, ahead of any later write. */
    fun clear() {
        synchronized(lock) {
            epoch += 1
            _state.value = TidbitsSnapshot()
        }
        writer.execute { deleteFiles() }
    }

    private fun update(transform: (TidbitsSnapshot) -> TidbitsSnapshot) {
        val (next, gen) = synchronized(lock) {
            val old = _state.value
            val candidate = transform(old)
            if (candidate == old) return
            _state.value = candidate
            candidate to epoch
        }
        queueWrite(next, gen)
    }

    private fun pruneHistory(history: List<Tidbit>, nowMs: Long): List<Tidbit> =
        history.filter { t ->
            (t.state == TidbitState.Tapped || t.state == TidbitState.Dismissed) &&
                t.stateAtMs != null && nowMs - t.stateAtMs <= TidbitRules.HISTORY_KEEP_MS
        }
            .sortedByDescending { it.stateAtMs ?: 0L }
            .take(TidbitRules.MAX_HISTORY)

    private fun queueWrite(snapshot: TidbitsSnapshot, gen: Long) {
        writer.execute {
            if (gen != epoch) return@execute
            val raw = runCatching { toJson(snapshot).toString() }.getOrNull() ?: return@execute
            write(raw)
        }
    }

    private fun write(raw: String): Boolean {
        val moved = runCatching {
            temp.writeText(raw)
            replaceFile()
        }.getOrDefault(false)
        if (!moved) runCatching { temp.delete() }
        return moved
    }

    /** One replace, atomically where the filesystem allows it: the old file survives a failure. */
    private fun replaceFile(): Boolean = try {
        Files.move(
            temp.toPath(),
            file.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
        true
    } catch (e: AtomicMoveNotSupportedException) {
        runCatching {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.isSuccess
    }

    /**
     * The lines last written, or an empty snapshot when there is none, it can't be read, its schema
     * isn't this build's, or it is damaged. A file claiming this schema and failing any check is
     * removed, never half-read.
     */
    private fun load(): TidbitsSnapshot {
        val exists = runCatching { file.exists() }.getOrDefault(false)
        if (!exists) return TidbitsSnapshot()
        val size = runCatching { file.length() }.getOrDefault(0L)
        if (size > MAX_FILE_BYTES) {
            dropCorrupt()
            return TidbitsSnapshot()
        }
        val raw = runCatching { file.readText() }.getOrNull() ?: return TidbitsSnapshot()
        val root = runCatching { JSONObject(raw) }.getOrElse {
            dropCorrupt()
            return TidbitsSnapshot()
        }
        if (root.optInt("schema", 0) != SCHEMA) return TidbitsSnapshot()
        val nowMs = System.currentTimeMillis()
        return runCatching { parse(root, nowMs) }.getOrElse {
            dropCorrupt()
            TidbitsSnapshot()
        }
    }

    /** A damaged file, off main like every other removal. */
    private fun dropCorrupt() {
        synchronized(lock) { epoch += 1 }
        writer.execute { deleteFiles() }
    }

    private fun deleteFiles() {
        runCatching { file.delete() }
        runCatching { temp.delete() }
    }

    private fun parse(root: JSONObject, nowMs: Long): TidbitsSnapshot {
        val currentArray = root.getJSONArray("current")
        val historyArray = root.getJSONArray("history")
        if (currentArray.length() > MAX_STORED_LINES) error("too many lines")
        if (historyArray.length() > TidbitRules.MAX_HISTORY) error("too much history")
        val current = List(currentArray.length()) { currentArray.getJSONObject(it).toTidbit() }
        val history = List(historyArray.length()) { historyArray.getJSONObject(it).toTidbit() }
        for (t in current) {
            if (!TidbitRules.storable(t)) error("bad line")
        }
        for (t in history) {
            if (!TidbitRules.storable(t)) error("bad history line")
            if (t.state != TidbitState.Tapped && t.state != TidbitState.Dismissed) error("bad history state")
            if (t.stateAtMs == null) error("bad history time")
        }
        return TidbitsSnapshot(
            current = current.filter { it.expiresAtMs > nowMs },
            history = pruneHistory(history, nowMs),
        )
    }

    private fun toJson(snapshot: TidbitsSnapshot): JSONObject = JSONObject().apply {
        put("schema", SCHEMA)
        put("current", JSONArray().also { array -> snapshot.current.forEach { array.put(it.toJson()) } })
        put("history", JSONArray().also { array -> snapshot.history.forEach { array.put(it.toJson()) } })
    }

    private fun Tidbit.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("kind", kind.wire)
        put("text", text)
        put("detail", detail ?: JSONObject.NULL)
        put("action", action ?: JSONObject.NULL)
        put("priority", priority)
        put("expiresAtMs", expiresAtMs)
        put("receivedAtMs", receivedAtMs)
        put("state", state.name)
        put("stateAtMs", stateAtMs ?: JSONObject.NULL)
        put("startsAtMs", startsAtMs ?: JSONObject.NULL)
        put("place", place ?: JSONObject.NULL)
    }

    private fun JSONObject.toTidbit(): Tidbit {
        val id = getString("id")
        val kind = TidbitKind.fromWire(getString("kind")) ?: error("bad kind")
        val text = getString("text")
        val detail = if (isNull("detail")) null else getString("detail")
        val action = if (isNull("action")) null else getString("action")
        val priority = getInt("priority")
        val expiresAtMs = getLong("expiresAtMs")
        val receivedAtMs = getLong("receivedAtMs")
        val state = TidbitState.valueOf(getString("state"))
        val stateAtMs = if (isNull("stateAtMs")) null else getLong("stateAtMs")
        val startsAtMs = if (!has("startsAtMs") || isNull("startsAtMs")) null else getLong("startsAtMs")
        val place = if (!has("place") || isNull("place")) null else getString("place")
        return Tidbit(
            id = id,
            kind = kind,
            text = text,
            detail = detail,
            action = action,
            priority = priority,
            expiresAtMs = expiresAtMs,
            receivedAtMs = receivedAtMs,
            state = state,
            stateAtMs = stateAtMs,
            startsAtMs = startsAtMs,
            place = place,
        )
    }

    internal companion object {
        const val SCHEMA = 1
        const val FILE_NAME = "tidbits.json"
        const val MAX_FILE_BYTES = 64L * 1024

        /** The hub keeps up to sixteen current lines (some for later in the day). */
        const val MAX_STORED_LINES = 16
    }
}
