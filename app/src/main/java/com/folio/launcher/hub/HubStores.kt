package com.folio.launcher.hub

import android.content.Context
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject

/**
 * The hub's outgoing event queue, file-backed in `filesDir/hub_events.json`: at most 500 events
 * (oldest non-workout dropped), removed only after the hub answers a sync with 200, plus the line ids whose
 * `shown` event was already queued so each line id reports shown once. In memory and synchronous
 * to callers; disk writes are atomic and serial on one background thread. A damaged file is
 * removed rather than half-read.
 */
internal class HubEventsStore(context: Context) {
    private val dir: File = context.applicationContext.filesDir
    private val file = File(dir, FILE_NAME)
    private val temp = File(dir, "$FILE_NAME.tmp")
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hub-events").apply { isDaemon = true }
    }
    private val lock = Any()
    private var epoch = 0L
    private val events = ArrayList<JsonObject>()
    private val shown = LinkedHashSet<String>()

    init {
        load()
    }

    fun enqueue(event: JsonObject) = synchronized(lock) {
        addEvent(event)
        persistLocked()
    }

    /** Called off main. Don't expose a workout change to sync or the UI before its atomic write. */
    fun saveWorkout(event: JsonObject): Boolean {
        val gen = synchronized(lock) { epoch }
        return writer.submit<Boolean> {
            synchronized(lock) {
                if (gen != epoch) return@synchronized false
                val before = events.toList()
                if (!addEvent(event)) return@synchronized false
                val saved = runCatching {
                    val raw = toJson().toString()
                    raw.toByteArray().size <= MAX_FILE_BYTES && writeAtomic(file, temp, raw)
                }.getOrDefault(false)
                if (!saved) {
                    events.clear()
                    events.addAll(before)
                }
                saved
            }
        }.get()
    }

    /** Queues a `line_state: shown` for [lineId] unless one was already queued for that id. */
    fun shownOnce(lineId: String, nowMs: Long): Boolean = synchronized(lock) {
        if (lineId in shown) return false
        shown.add(lineId)
        while (shown.size > MAX_SHOWN) {
            val oldest = shown.firstOrNull() ?: break
            shown.remove(oldest)
        }
        addEvent(HubProtocol.lineStateEvent(UUID.randomUUID().toString(), nowMs, lineId, "shown"))
        persistLocked()
        true
    }

    fun pending(limit: Int): List<JsonObject> = synchronized(lock) {
        events.take(limit)
    }

    fun count(): Int = synchronized(lock) { events.size }

    /** Removes the events the hub accepted (a 200 reply); anything queued meanwhile stays. */
    fun acknowledge(sentIds: Set<String>) {
        if (sentIds.isEmpty()) return
        synchronized(lock) {
            val before = events.size
            events.removeAll { idOf(it) in sentIds }
            if (events.size != before) persistLocked()
        }
    }

    fun clear() {
        synchronized(lock) {
            epoch++
            events.clear()
            shown.clear()
        }
        writer.execute { deleteFiles() }
    }

    private fun addEvent(event: JsonObject): Boolean {
        if (events.size >= MAX_EVENTS) {
            val disposable = events.indexOfFirst { (it["type"] as? JsonPrimitive)?.content?.startsWith("gym_") != true }
            if (disposable < 0) return false
            events.removeAt(disposable)
        }
        events.add(event)
        return true
    }

    private fun idOf(event: JsonObject): String? =
        (event["id"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content

    private fun persistLocked() {
        val gen = epoch
        writer.execute {
            val raw = synchronized(lock) {
                if (gen != epoch) return@execute
                toJson().toString()
            }
            writeAtomic(file, temp, raw)
        }
    }

    private fun toJson(): JSONObject = JSONObject().apply {
        put("schema", SCHEMA)
        put("events", JSONArray().also { array ->
            for (event in events) {
                array.put(JsonObjectCodec.fromJsonObject(event))
            }
        })
        put("shown", JSONArray().also { array -> shown.forEach { array.put(it) } })
    }

    private fun load() {
        val exists = runCatching { file.exists() }.getOrDefault(false)
        if (!exists) return
        val size = runCatching { file.length() }.getOrDefault(0L)
        if (size > MAX_FILE_BYTES) {
            dropCorrupt()
            return
        }
        val raw = runCatching { file.readText() }.getOrNull() ?: return
        val root = runCatching { JSONObject(raw) }.getOrElse {
            dropCorrupt()
            return
        }
        if (root.optInt("schema", 0) != SCHEMA) return
        runCatching {
            val eventsArray = root.getJSONArray("events")
            val shownArray = root.getJSONArray("shown")
            if (eventsArray.length() > MAX_EVENTS) error("too many events")
            if (shownArray.length() > MAX_SHOWN) error("too many shown ids")
            val loadedEvents = (0 until eventsArray.length()).map { i ->
                JsonObjectCodec.toJsonObject(eventsArray.getJSONObject(i))
            }
            val loadedShown = (0 until shownArray.length()).map { shownArray.getString(it) }
            synchronized(lock) {
                events.clear()
                events.addAll(loadedEvents.takeLast(MAX_EVENTS))
                shown.clear()
                shown.addAll(loadedShown.takeLast(MAX_SHOWN))
            }
        }.getOrElse {
            synchronized(lock) {
                events.clear()
                shown.clear()
            }
            dropCorrupt()
        }
    }

    private fun dropCorrupt() {
        synchronized(lock) { epoch++ }
        writer.execute { deleteFiles() }
    }

    private fun deleteFiles() {
        runCatching { file.delete() }
        runCatching { temp.delete() }
    }

    private companion object {
        const val SCHEMA = 1
        const val FILE_NAME = "hub_events.json"
        const val MAX_FILE_BYTES = 512L * 1024
        const val MAX_EVENTS = 500
        const val MAX_SHOWN = 500
    }
}

/** The hub's sync state as kept across restarts (versions, last outcome; never credentials). */
internal data class HubState(
    val linesVersion: String = "",
    val lastSyncAtMs: Long? = null,
    val linesCount: Int? = null,
    val lastResult: String = "",
    val lastHttpCode: Int? = null,
)

/** File-backed `hub_state.json`, written atomically off the calling thread. */
internal class HubStateStore(context: Context) {
    private val dir: File = context.applicationContext.filesDir
    private val file = File(dir, FILE_NAME)
    private val temp = File(dir, "$FILE_NAME.tmp")
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hub-state").apply { isDaemon = true }
    }
    private val lock = Any()
    private var epoch = 0L
    private var state: HubState = load()

    fun read(): HubState = synchronized(lock) { state }

    fun update(transform: (HubState) -> HubState) {
        val raw = synchronized(lock) {
            val next = transform(state)
            if (next == state) return
            state = next
            val gen = epoch
            toJson(next).toString() to gen
        }
        writer.execute {
            val stale = synchronized(lock) { raw.second != epoch }
            if (stale) return@execute
            writeAtomic(file, temp, raw.first)
        }
    }

    fun clear() {
        synchronized(lock) {
            epoch++
            state = HubState()
        }
        writer.execute {
            runCatching { file.delete() }
            runCatching { temp.delete() }
        }
    }

    private fun load(): HubState {
        val exists = runCatching { file.exists() }.getOrDefault(false)
        if (!exists) return HubState()
        val raw = runCatching { file.readText() }.getOrNull() ?: return HubState()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return HubState()
        if (root.optInt("schema", 0) != SCHEMA) return HubState()
        return runCatching {
            HubState(
                linesVersion = root.optString("linesVersion", ""),
                lastSyncAtMs = if (root.isNull("lastSyncAtMs")) null else root.optLong("lastSyncAtMs"),
                linesCount = if (root.isNull("linesCount")) null else root.optInt("linesCount"),
                lastResult = root.optString("lastResult", ""),
                lastHttpCode = if (root.isNull("lastHttpCode")) null else root.optInt("lastHttpCode"),
            )
        }.getOrDefault(HubState())
    }

    private fun toJson(value: HubState): JSONObject = JSONObject().apply {
        put("schema", SCHEMA)
        put("linesVersion", value.linesVersion)
        put("lastSyncAtMs", value.lastSyncAtMs ?: JSONObject.NULL)
        put("linesCount", value.linesCount ?: JSONObject.NULL)
        put("lastResult", value.lastResult)
        put("lastHttpCode", value.lastHttpCode ?: JSONObject.NULL)
    }

    private companion object {
        const val SCHEMA = 1
        const val FILE_NAME = "hub_state.json"
    }
}

/** Bridges kotlinx JsonObject and org.json.JSONObject for the file stores. */
internal object JsonObjectCodec {
    fun fromJsonObject(obj: JsonObject): JSONObject = JSONObject(obj.toString())

    fun toJsonObject(obj: JSONObject): JsonObject =
        runCatching { kotlinx.serialization.json.Json.parseToJsonElement(obj.toString()) as JsonObject }
            .getOrElse { JsonObject(emptyMap()) }
}

private fun writeAtomic(file: File, temp: File, raw: String): Boolean {
    val moved = runCatching {
        temp.writeText(raw)
        try {
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }.isSuccess
    if (!moved) runCatching { temp.delete() }
    return moved
}
