package com.folio.launcher.routine

import com.folio.launcher.hub.HubConfig
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

internal val HubConfig.zone: ZoneId
    get() = runCatching { ZoneId.of(tz) }.getOrElse { ZoneId.of("Europe/London") }

internal data class Nudge(val item: HubConfig.Item, val time: Instant, val date: LocalDate) {
    val key get() = "$date:${item.id}"
}

internal object RoutinePlanner {
    fun morning(config: HubConfig, date: LocalDate): ClosedRange<Instant>? = runCatching {
        val window = requireNotNull(config.routine).wakeWindow
        val start = date.atTime(LocalTime.parse(window.first())).minusMinutes(90)
        val end = date.atTime(LocalTime.parse(window.last())).plusHours(3)
        start.atZone(config.zone).toInstant()..end.atZone(config.zone).toInstant()
    }.getOrNull()

    fun body(id: String, routine: HubConfig.Routine): String? = when (id) {
        "prep" -> "Food and gym bag ready for the morning."
        "phone_away" -> "Phone on charge, out of the bedroom. Bed at ${routine.bedBy}."
        "bed" -> runCatching {
            val start = LocalTime.parse(routine.wakeWindow.first())
            val end = LocalTime.parse(routine.wakeWindow.last())
            val middle = start.plusMinutes(java.time.Duration.between(start, end).toMinutes() / 2)
            "Lights out. Up around $middle."
        }.getOrNull()
        "sunlight" -> "Ten minutes of daylight: outside, or the brightest window before sunrise."
        "supplements" -> "Supplements with breakfast."
        else -> null
    }

    fun plan(config: HubConfig, date: LocalDate, wake: Instant?, ticks: Set<String>) =
        today(config, date, wake).mapNotNull { (item, time) ->
            if (item.notify && item.id !in ticks && time != null) Nudge(item, time, date) else null
        }

    fun today(config: HubConfig, date: LocalDate, wake: Instant?): List<Pair<HubConfig.Item, Instant?>> {
        val zone = config.zone
        return config.routine?.items.orEmpty().mapNotNull { item ->
            if (date.dayOfWeek.value !in item.days) return@mapNotNull null
            // Civil times move through the spring gap and use the first autumn occurrence.
            // A wake offset is elapsed time, even across an offset change.
            val time = when {
                item.at != null -> runCatching {
                    date.atTime(LocalTime.parse(item.at)).atZone(zone).toInstant()
                }.getOrNull()
                item.afterWakeMin != null -> wake?.plusSeconds(item.afterWakeMin * 60L)
                else -> null
            }
            item to time?.takeIf { it.atZone(zone).toLocalDate() == date }
        }.distinctBy { it.first.id }.sortedBy { it.second }
    }
}
