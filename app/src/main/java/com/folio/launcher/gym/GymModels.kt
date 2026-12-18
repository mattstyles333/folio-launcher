package com.folio.launcher.gym

import kotlinx.serialization.Serializable

// Wire names also used by the offline cache.
@Serializable
internal data class GymBlock(
    val version: String, val next: SessionPlan, val open_workout: Workout?,
    val exercises: List<CatalogueEntry>, val templates: List<Template>, val plan: Rotation,
)

@Serializable internal data class Rotation(val rotation: List<String>)
@Serializable internal data class Template(val id: String, val name: String, val exercises: List<Lift>)
@Serializable internal data class SessionPlan(val template_id: String, val name: String, val exercises: List<Lift>)
@Serializable internal data class CatalogueEntry(val id: String, val name: String, val increment_kg: Double, val kind: String) {
    fun lift() = Lift(id, name, increment_kg)
}
@Serializable
internal data class Lift(
    val exercise_id: String, val name: String = "", val increment_kg: Double = 0.0,
    val sets: Int = 0, val rep_range: List<Int> = emptyList(), val rest_s: Int = 90,
    val last: History? = null, val target: GymSet? = null,
)
@Serializable internal data class History(val date: String, val sets: List<GymSet>)
@Serializable
internal data class Workout(
    val id: String, val started_at: String, val template_id: String?, val sets: List<GymSet> = emptyList(),
)
@Serializable
internal data class GymSet(
    val weight_kg: Double, val reps: Int, val exercise_id: String = "", val set_index: Int = 0,
    val rpe: Double? = null,
)
