package com.folio.launcher.data

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/**
 * Offline, zero-latency local answers for Search: arithmetic (including percentages), common unit
 * conversions, and timezone lookups/conversions. Evaluated on-device before any OpenRouter call.
 */
object LocalAnswer {
    private val percentOf = Regex(
        """^(-?\d+(?:\.\d+)?)\s*%\s*of\s*(-?\d+(?:\.\d+)?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val plusMinusPercent = Regex(
        """^(-?\d+(?:\.\d+)?)\s*([+-])\s*(\d+(?:\.\d+)?)\s*%$""",
    )
    private val unitConv = Regex(
        """^(-?\d+(?:\.\d+)?)\s*([a-z°]+)\s+(?:to|in)\s+([a-z°]+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val timeIn = Regex(
        """^(?:what\s+time\s+is\s+it\s+in|time\s+in)\s+(.+?)\??$""",
        RegexOption.IGNORE_CASE,
    )
    private val timeConvert = Regex(
        """^(\d{1,2})(?::(\d{2}))?\s*(am|pm)?\s+([a-z/ _-]+?)\s+(?:to|in)\s+([a-z/ _-]+?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val mathChars = Regex("""^[\d\s.+\-*/×÷()]+$""")
    private val hasOperator = Regex("""[+\-*/×÷]""")

    fun evaluate(raw: String, now: ZonedDateTime = ZonedDateTime.now()): String? {
        val query = raw.trim().replace(Regex("\\s+"), " ")
        if (query.length < 2 || query.length > 80) return null
        percent(query)?.let { return it }
        unit(query)?.let { return it }
        timezone(query, now)?.let { return it }
        arithmetic(query)?.let { return it }
        return null
    }

    private fun percent(q: String): String? {
        percentOf.matchEntire(q)?.let { m ->
            val pct = m.groupValues[1].toDoubleOrNull() ?: return null
            val base = m.groupValues[2].toDoubleOrNull() ?: return null
            return formatNumber(base * pct / 100.0)
        }
        plusMinusPercent.matchEntire(q)?.let { m ->
            val base = m.groupValues[1].toDoubleOrNull() ?: return null
            val sign = if (m.groupValues[2] == "-") -1.0 else 1.0
            val pct = m.groupValues[3].toDoubleOrNull() ?: return null
            return formatNumber(base * (1.0 + sign * pct / 100.0))
        }
        return null
    }

    private fun unit(q: String): String? {
        val m = unitConv.matchEntire(q) ?: return null
        val value = m.groupValues[1].toDoubleOrNull() ?: return null
        val from = normalizeUnit(m.groupValues[2]) ?: return null
        val to = normalizeUnit(m.groupValues[3]) ?: return null
        if (from == to) return "${formatNumber(value)} ${unitLabel(to)}"
        // Temperature
        if (from == "c" && to == "f") return "${formatNumber(value * 9.0 / 5.0 + 32.0)} °F"
        if (from == "f" && to == "c") return "${formatNumber((value - 32.0) * 5.0 / 9.0)} °C"
        // Length (base: metres)
        val lengthFrom = lengthToMetres(from)
        val lengthTo = lengthToMetres(to)
        if (lengthFrom != null && lengthTo != null) {
            return "${formatNumber(value * lengthFrom / lengthTo)} ${unitLabel(to)}"
        }
        // Mass (base: grams)
        val massFrom = massToGrams(from)
        val massTo = massToGrams(to)
        if (massFrom != null && massTo != null) {
            return "${formatNumber(value * massFrom / massTo)} ${unitLabel(to)}"
        }
        // Volume (base: millilitres)
        val volFrom = volumeToMl(from)
        val volTo = volumeToMl(to)
        if (volFrom != null && volTo != null) {
            return "${formatNumber(value * volFrom / volTo)} ${unitLabel(to)}"
        }
        return null
    }

    private fun normalizeUnit(raw: String): String? = when (raw.lowercase(Locale.ROOT).trimStart('°')) {
        "c", "celsius" -> "c"
        "f", "fahrenheit" -> "f"
        "mm", "millimeter", "millimeters", "millimetre", "millimetres" -> "mm"
        "cm", "centimeter", "centimeters", "centimetre", "centimetres" -> "cm"
        "m", "meter", "meters", "metre", "metres" -> "m"
        "km", "kilometer", "kilometers", "kilometre", "kilometres" -> "km"
        "in", "inch", "inches" -> "in"
        "ft", "foot", "feet" -> "ft"
        "yd", "yard", "yards" -> "yd"
        "mi", "mile", "miles" -> "mi"
        "g", "gram", "grams" -> "g"
        "kg", "kilogram", "kilograms", "kilo", "kilos" -> "kg"
        "oz", "ounce", "ounces" -> "oz"
        "lb", "lbs", "pound", "pounds" -> "lb"
        "st", "stone", "stones" -> "st"
        "ml", "milliliter", "milliliters", "millilitre", "millilitres" -> "ml"
        "l", "liter", "liters", "litre", "litres" -> "l"
        "pt", "pint", "pints" -> "pt"
        "gal", "gallon", "gallons" -> "gal"
        else -> null
    }

    private fun unitLabel(u: String): String = when (u) {
        "c" -> "°C"
        "f" -> "°F"
        else -> u
    }

    private fun lengthToMetres(u: String): Double? = when (u) {
        "mm" -> 0.001
        "cm" -> 0.01
        "m" -> 1.0
        "km" -> 1000.0
        "in" -> 0.0254
        "ft" -> 0.3048
        "yd" -> 0.9144
        "mi" -> 1609.344
        else -> null
    }

    private fun massToGrams(u: String): Double? = when (u) {
        "g" -> 1.0
        "kg" -> 1000.0
        "oz" -> 28.349523125
        "lb" -> 453.59237
        "st" -> 6350.29318
        else -> null
    }

    private fun volumeToMl(u: String): Double? = when (u) {
        "ml" -> 1.0
        "l" -> 1000.0
        "pt" -> 568.26125 // UK imperial pint
        "gal" -> 3785.411784 // US gallon
        else -> null
    }

    private fun timezone(q: String, now: ZonedDateTime): String? {
        timeIn.matchEntire(q)?.let { m ->
            val (label, zone) = resolveZone(m.groupValues[1]) ?: return null
            val target = now.withZoneSameInstant(zone)
            val fmt = DateTimeFormatter.ofPattern("HH:mm, EEE", Locale.getDefault())
            return "${target.format(fmt)} · $label"
        }
        timeConvert.matchEntire(q)?.let { m ->
            var hour = m.groupValues[1].toIntOrNull() ?: return null
            val minute = m.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: return null
            val ampm = m.groupValues[3].lowercase(Locale.ROOT)
            if (minute !in 0..59) return null
            when (ampm) {
                "am" -> {
                    if (hour !in 1..12) return null
                    if (hour == 12) hour = 0
                }
                "pm" -> {
                    if (hour !in 1..12) return null
                    if (hour != 12) hour += 12
                }
                else -> if (hour !in 0..23) return null
            }
            val (_, fromZone) = resolveZone(m.groupValues[4]) ?: return null
            val (toLabel, toZone) = resolveZone(m.groupValues[5]) ?: return null
            val source = now.withZoneSameInstant(fromZone)
                .with(LocalTime.of(hour, minute))
            val target = source.withZoneSameInstant(toZone)
            val fmt = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
            val dayShift = target.toLocalDate().toEpochDay() - source.toLocalDate().toEpochDay()
            val suffix = when {
                dayShift > 0L -> " (+1d)"
                dayShift < 0L -> " (-1d)"
                else -> ""
            }
            return "${target.format(fmt)}$suffix · $toLabel"
        }
        return null
    }

    private fun resolveZone(raw: String): Pair<String, ZoneId>? {
        val key = raw.trim().lowercase(Locale.ROOT)
        val hit = ZONES[key] ?: return null
        return runCatching { hit.first to ZoneId.of(hit.second) }.getOrNull()
    }

    private val ZONES: Map<String, Pair<String, String>> = mapOf(
        "uk" to ("London" to "Europe/London"),
        "london" to ("London" to "Europe/London"),
        "gmt" to ("GMT" to "UTC"),
        "utc" to ("UTC" to "UTC"),
        "bst" to ("London" to "Europe/London"),
        "est" to ("New York" to "America/New_York"),
        "edt" to ("New York" to "America/New_York"),
        "et" to ("New York" to "America/New_York"),
        "ny" to ("New York" to "America/New_York"),
        "nyc" to ("New York" to "America/New_York"),
        "new york" to ("New York" to "America/New_York"),
        "cst" to ("Chicago" to "America/Chicago"),
        "cdt" to ("Chicago" to "America/Chicago"),
        "chicago" to ("Chicago" to "America/Chicago"),
        "mst" to ("Denver" to "America/Denver"),
        "pst" to ("Los Angeles" to "America/Los_Angeles"),
        "pdt" to ("Los Angeles" to "America/Los_Angeles"),
        "pt" to ("Los Angeles" to "America/Los_Angeles"),
        "la" to ("Los Angeles" to "America/Los_Angeles"),
        "sf" to ("San Francisco" to "America/Los_Angeles"),
        "los angeles" to ("Los Angeles" to "America/Los_Angeles"),
        "cet" to ("Paris" to "Europe/Paris"),
        "cest" to ("Paris" to "Europe/Paris"),
        "paris" to ("Paris" to "Europe/Paris"),
        "berlin" to ("Berlin" to "Europe/Berlin"),
        "amsterdam" to ("Amsterdam" to "Europe/Amsterdam"),
        "dubai" to ("Dubai" to "Asia/Dubai"),
        "ist" to ("India" to "Asia/Kolkata"),
        "india" to ("India" to "Asia/Kolkata"),
        "singapore" to ("Singapore" to "Asia/Singapore"),
        "sgt" to ("Singapore" to "Asia/Singapore"),
        "hong kong" to ("Hong Kong" to "Asia/Hong_Kong"),
        "tokyo" to ("Tokyo" to "Asia/Tokyo"),
        "jst" to ("Tokyo" to "Asia/Tokyo"),
        "japan" to ("Tokyo" to "Asia/Tokyo"),
        "sydney" to ("Sydney" to "Australia/Sydney"),
        "aest" to ("Sydney" to "Australia/Sydney"),
        "auckland" to ("Auckland" to "Pacific/Auckland"),
    )

    private fun arithmetic(q: String): String? {
        if (!mathChars.matches(q)) return null
        if (!hasOperator.containsMatchIn(q)) return null
        // Reject a single signed number like "-5" so typing a number isn't echoed back as an answer.
        val normalized = q.replace('×', '*').replace('÷', '/').replace(" ", "")
        if (Regex("^[+-]?\\d+(?:\\.\\d+)?$").matches(normalized)) return null
        val parser = MathParser(normalized)
        val result = parser.parseExpression() ?: return null
        if (!parser.atEnd() || !result.isFinite()) return null
        return formatNumber(result)
    }

    private fun formatNumber(value: Double): String {
        if (abs(value) < 1e-12) return "0"
        val bd = runCatching {
            BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP).stripTrailingZeros()
        }.getOrNull() ?: return value.toString()
        return bd.toPlainString()
    }

    private class MathParser(private val s: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos == s.length

        fun parseExpression(): Double? {
            var left = parseTerm() ?: return null
            while (pos < s.length && (s[pos] == '+' || s[pos] == '-')) {
                val op = s[pos++]
                val right = parseTerm() ?: return null
                left = if (op == '+') left + right else left - right
            }
            return left
        }

        private fun parseTerm(): Double? {
            var left = parseFactor() ?: return null
            while (pos < s.length && (s[pos] == '*' || s[pos] == '/')) {
                val op = s[pos++]
                val right = parseFactor() ?: return null
                if (op == '/' && right == 0.0) return null
                left = if (op == '*') left * right else left / right
            }
            return left
        }

        private fun parseFactor(): Double? {
            if (pos >= s.length) return null
            return when (s[pos]) {
                '+' -> {
                    pos++
                    parseFactor()
                }
                '-' -> {
                    pos++
                    parseFactor()?.let { -it }
                }
                '(' -> {
                    pos++
                    val value = parseExpression() ?: return null
                    if (pos >= s.length || s[pos] != ')') return null
                    pos++
                    value
                }
                else -> parseNumber()
            }
        }

        private fun parseNumber(): Double? {
            val start = pos
            var dot = false
            while (pos < s.length) {
                val c = s[pos]
                when {
                    c.isDigit() -> pos++
                    c == '.' && !dot -> {
                        dot = true
                        pos++
                    }
                    else -> break
                }
            }
            if (pos == start) return null
            return s.substring(start, pos).toDoubleOrNull()
        }
    }
}
