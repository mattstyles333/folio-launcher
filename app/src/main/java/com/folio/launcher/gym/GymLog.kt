package com.folio.launcher.gym

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.*

internal object GymLog {
    fun nextIndex(sets: List<GymSet>): Int {
        val used = sets.mapTo(mutableSetOf()) { it.set_index }
        return (1..used.size + 1).first { it !in used }
    }

    fun workoutId(at: LocalDateTime) = at.format(DateTimeFormatter.ofPattern("'w_'yyyyMMdd_HHmm", Locale.ROOT))

    fun merge(block: GymBlock, pending: List<JsonObject>): GymBlock =
        pending.fold(block) { current, event ->
            val data = event["data"] as? JsonObject ?: return@fold current
            val id = data["workout_id"]?.jsonPrimitive?.content ?: return@fold current
            val open = current.open_workout
            when (event["type"]?.jsonPrimitive?.content) {
                "gym_start" -> if (open?.id == id) current else current.copy(
                    open_workout = Workout(id, event.getValue("at").jsonPrimitive.content,
                        data["template_id"]?.jsonPrimitive?.contentOrNull),
                )
                "gym_finish" -> if (open?.id != id) current else {
                    val rotation = current.plan.rotation
                    current.copy(open_workout = null).forTemplate(
                        rotation[(rotation.indexOf(open.template_id) + 1) % rotation.size],
                    )
                }
                "gym_set", "gym_set_delete" -> if (open?.id != id) current else {
                    val exercise = data.getValue("exercise_id").jsonPrimitive.content
                    val index = data.getValue("set_index").jsonPrimitive.int
                    val sets = open.sets.filterNot { it.exercise_id == exercise && it.set_index == index }
                    val replacement = data["reps"]?.let {
                        GymSet(data.getValue("weight_kg").jsonPrimitive.double, it.jsonPrimitive.int,
                            exercise, index, data["rpe"]?.jsonPrimitive?.doubleOrNull)
                    }
                    current.copy(open_workout = open.copy(sets = sets + listOfNotNull(replacement)))
                }
                else -> current
            }
        }.let { it.forTemplate(it.open_workout?.template_id) }

    // Between offline sessions use the rotation, never invent last numbers or progression.
    private fun GymBlock.forTemplate(id: String?): GymBlock {
        if (id == next.template_id) return this
        val template = templates.find { it.id == id } ?: return this
        return copy(next = SessionPlan(template.id, template.name, template.exercises.map { lift ->
            val entry = exercises.find { it.id == lift.exercise_id }
            lift.copy(name = entry?.name ?: lift.exercise_id, increment_kg = entry?.increment_kg ?: 0.0)
        }))
    }
}
