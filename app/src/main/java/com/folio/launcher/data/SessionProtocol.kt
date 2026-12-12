package com.folio.launcher.data

sealed interface SessionSignal {
    data object None : SessionSignal
    data class Running(val line: String) : SessionSignal
    data class NeedsOwner(val questions: List<String>) : SessionSignal
    data class Final(
        val done: ReportDone,
        val yourStep: String? = null,
        val reachIt: String? = null,
        val deployed: String? = null,
    ) : SessionSignal
}

sealed interface ReportDone {
    data object Yes : ReportDone
    data class No(val reason: String) : ReportDone
    data object Unknown : ReportDone
}

/** Reads protocol lines only; a closing fence ends a report. */
object SessionProtocol {
    private const val MAX_QUESTIONS = 9
    private const val MAX_QUESTION_CHARS = 300
    private val questionPrefix = Regex("""^\d+[.)]\s+""")
    private val doneValue = Regex("""^(yes|no)\b(.*)$""", RegexOption.IGNORE_CASE)
    private val reportKeys = setOf("switches", "deployed", "reach it", "your step", "assumed", "slowest")
    private val reportPrefix = Regex(
        """^(?:[-*+]\s+)?(?:(\*{1,3}|_{1,3})([\w ]+?)(?::\1|\1:)|([\w ]+):)""",
    )

    fun parse(text: String): SessionSignal {
        val lines = text.lineSequence().map(String::trim)
            .filter(String::isNotEmpty)
            .toList()
        val fenceState = fenceMask(lines)
        val lastContent = lines.indexOfLast { !isFence(it) }
        for (index in lines.indices.reversed()) {
            val line = lines[index]
            if (isFence(line)) continue
            val value = line.substringAfter(':', "").trim()
            when (key(line)) {
                "running" -> if (index == lastContent && !fenceState.inside[index] && value.isNotEmpty()) {
                    return SessionSignal.Running(value)
                }
                "needs-owner" -> if (!fenceState.inside[index]) {
                    return SessionSignal.NeedsOwner(questions(value, lines, index + 1))
                }
                "final" -> if (!fenceState.inside[index]) {
                    val field = reportField(value)
                    if (field?.first == "done") {
                        report(field.second, lines, index + 1, fenceState)?.let { return it }
                    }
                    return SessionSignal.Final(ReportDone.Unknown)
                }
            }
            val field = reportField(line)
            if (field?.first == "done") {
                report(field.second, lines, index + 1, fenceState, fromInsideFence = fenceState.inside[index])
                    ?.let { return it }
            }
        }
        return SessionSignal.None
    }

    private fun key(line: String): String = line.substringBefore(':', "").lowercase()

    private fun isFence(line: String): Boolean = line.startsWith("```") || line.startsWith("~~~")

    private class FenceMask(
        val inside: BooleanArray,
        val opening: BooleanArray,
        val closing: BooleanArray,
    )

    private fun fenceMask(lines: List<String>): FenceMask {
        var marker = '\u0000'
        var width = 0
        val inside = BooleanArray(lines.size)
        val opening = BooleanArray(lines.size)
        val closing = BooleanArray(lines.size)
        for (index in lines.indices) {
            val line = lines[index]
            if (!isFence(line)) {
                inside[index] = width > 0
                continue
            }
            val run = line.indexOfFirst { it != line[0] }.let { if (it < 0) line.length else it }
            when {
                width == 0 -> {
                    marker = line[0]
                    width = run
                    opening[index] = true
                }
                line[0] == marker && run == line.length && run >= width -> {
                    width = 0
                    closing[index] = true
                }
                else -> inside[index] = true
            }
        }
        return FenceMask(inside, opening, closing)
    }

    private fun questions(value: String, lines: List<String>, start: Int): List<String> {
        val questions = mutableListOf<StringBuilder>()
        for (index in start - 1 until lines.size) {
            val part = if (index < start) value else lines[index]
            if (part.isEmpty() || isFence(part)) continue
            val number = questionPrefix.find(part)
            if (number != null || questions.isEmpty()) {
                if (questions.size == MAX_QUESTIONS) break
                questions += StringBuilder()
            } else if (questions.last().length < MAX_QUESTION_CHARS) {
                questions.last().append(' ')
            }
            val question = questions.last()
            val from = number?.range?.last?.plus(1) ?: 0
            var end = minOf(part.length, from + MAX_QUESTION_CHARS - question.length)
            if (end > from && end < part.length && Character.isHighSurrogate(part[end - 1])) end--
            question.append(part, from, end)
        }
        return questions.map { it.toString().trimEnd() }
    }

    private fun reportField(line: String): Pair<String, String>? {
        val match = reportPrefix.find(line) ?: return null
        val name = match.groupValues[2].ifEmpty { match.groupValues[3] }.lowercase()
        return name to line.substring(match.range.last + 1).trim()
    }

    private fun report(
        done: String,
        lines: List<String>,
        start: Int,
        fences: FenceMask,
        fromInsideFence: Boolean = false,
    ): SessionSignal.Final? {
        val fields = mutableMapOf<String, String>()
        for (index in start until lines.size) {
            val line = lines[index]
            if (fences.closing[index] || key(line) in setOf("final", "running", "needs-owner")) break
            // A real Report outside a fence stops before a later fenced code example so example
            // keys inside the fence never overwrite the Report's own fields.
            if (!fromInsideFence && (fences.opening[index] || fences.inside[index])) break
            if (isFence(line)) continue
            val (field, value) = reportField(line) ?: continue
            if (field == "done") break
            if (field in reportKeys) fields[field] = value
        }
        if ("deployed" !in fields && "reach it" !in fields && "your step" !in fields) return null
        val match = doneValue.matchEntire(done)
        val outcome = when (match?.groupValues?.get(1)?.lowercase()) {
            "yes" -> ReportDone.Yes
            "no" -> ReportDone.No(match.groupValues[2].trimStart { it.isWhitespace() || it in ",:;-–—" })
            else -> ReportDone.Unknown
        }
        return SessionSignal.Final(
            done = outcome,
            yourStep = fields["your step"],
            reachIt = fields["reach it"],
            deployed = fields["deployed"],
        )
    }
}
