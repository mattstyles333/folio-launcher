package com.folio.launcher.gym

import android.content.Context
import android.util.AtomicFile
import androidx.core.util.writeBytes
import androidx.core.content.edit
import com.folio.launcher.hub.*
import java.io.File
import java.time.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

internal class GymStore(private val app: Context, private val queue: HubEventsStore) {
    private val file = AtomicFile(File(app.filesDir, "hub_gym.json"))
    private val json = Json { ignoreUnknownKeys = true }
    private val current = MutableStateFlow<GymBlock?>(null)
    val state = current.asStateFlow()
    val waiting = MutableStateFlow(false)
    val failed = MutableStateFlow(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = app.getSharedPreferences("gym", Context.MODE_PRIVATE)

    init {
        runCatching { overlay(json.decodeFromString(file.readFully().decodeToString())) }
    }

    @Synchronized fun clear() {
        current.value = null
        cached = null
        waiting.value = false
        failed.value = false
        file.delete()
    }

    fun hasPending() = queue.pending(Int.MAX_VALUE).any { it["type"]?.jsonPrimitive?.content?.startsWith("gym_") == true }

    private var cached: GymBlock? = null

    @Synchronized fun cache(raw: JsonObject): GymBlock {
        val block = json.decodeFromJsonElement<GymBlock>(raw)
        if (cached != block) file.writeBytes(raw.toString().encodeToByteArray())
        cached = block
        return block
    }

    @Synchronized fun replace(raw: JsonObject) = overlay(cache(raw))

    private fun overlay(block: GymBlock) {
        val pending = queue.pending(Int.MAX_VALUE)
        waiting.value = pending.any { it["type"]?.jsonPrimitive?.content == "gym_set" }
        current.value = GymLog.merge(block, pending)
    }

    fun start() {
        scope.launch(Dispatchers.IO) { begin() }
    }

    @Synchronized private fun begin() {
        val block = current.value ?: return
        if (block.open_workout != null) return
        val now = LocalDateTime.now()
        val last = prefs.getString("lastId", null).orEmpty()
        val id = generateSequence(now) { it.plusMinutes(1) }.map(GymLog::workoutId)
            .first { it > last || it.take(10) != last.take(10) }
        if (record(block, "gym_start", id)) prefs.edit { putString("lastId", id) }
    }

    fun change(workout: Workout, set: GymSet? = null, delete: Boolean = false, saved: () -> Unit) {
        scope.launch {
            if (withContext(Dispatchers.IO) { commit(workout, set, delete) }) saved()
        }
    }

    @Synchronized private fun commit(workout: Workout, set: GymSet?, delete: Boolean): Boolean {
        val block = current.value ?: return false
        val latest = block.open_workout ?: return false
        if (latest.id != workout.id || latest.sets.toSet() != workout.sets.toSet()) return false
        val type = if (set == null) "gym_finish" else if (delete) "gym_set_delete" else "gym_set"
        return record(block, type, workout.id, set)
    }

    private fun record(block: GymBlock, type: String, id: String, set: GymSet? = null): Boolean {
        val event = buildJsonObject {
            put("id", UUID.randomUUID().toString())
            put("at", Instant.ofEpochMilli(System.currentTimeMillis()).toString())
            put("type", type)
            putJsonObject("data") {
                put("workout_id", id)
                if (type == "gym_start") put("template_id", block.next.template_id)
                if (set != null) {
                    put("exercise_id", set.exercise_id)
                    put("set_index", set.set_index)
                    if (type == "gym_set") {
                        put("reps", set.reps)
                        put("weight_kg", set.weight_kg)
                        put("rpe", JsonPrimitive(set.rpe))
                    }
                }
            }
        }
        failed.value = !queue.saveWorkout(event)
        if (failed.value) return false
        if (type == "gym_set") waiting.value = true
        current.value = GymLog.merge(block, listOf(event))
        HubScheduler.enqueueNow(app, if (type == "gym_finish") 0L else 10_000L, "unlock")
        return true
    }
}
