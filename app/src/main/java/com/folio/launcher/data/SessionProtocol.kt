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

/** Reads protocol lines only; fences are transparent, and ordinary Markdown is not interpreted. */
object SessionProtocol {
    private val questionPrefix = Regex("""^\d+[.)]\s+""")
    private val doneValue = Regex("""^(yes|no)\b(.*)$""", RegexOption.IGNORE_CASE)
    private val reportKeys = setOf("switches", "deployed", "reach it", "your step", "assumed", "slowest")

    fun parse(text: String): SessionSignal {
        val lines = text.lineSequence().map(String::trim)
            .filterNot { it.isEmpty() || it.startsWith("```") || it.startsWith("~~~") }
            .toList()
        for (index in lines.indices.reversed()) {
            val line = lines[index]
            val value = line.substringAfter(':', "").trim()
            when (key(line)) {
                "running" -> if (index == lines.lastIndex && value.isNotEmpty()) {
                    return SessionSignal.Running(value)
                }
                "needs-owner" -> {
                    val questions = mutableListOf<String>()
                    for (part in (listOf(value) + lines.drop(index + 1)).filter(String::isNotEmpty)) {
                        val number = questionPrefix.find(part)
                        if (number != null || questions.isEmpty()) {
                            questions += part.substring(number?.value?.length ?: 0)
                        } else {
                            questions[questions.lastIndex] += " $part"
                        }
                    }
                    return SessionSignal.NeedsOwner(questions)
                }
                "done" -> report(value, lines, index + 1)?.let { return it }
                "final" -> {
                    if (key(value) == "done") {
                        report(value.substringAfter(':').trim(), lines, index + 1)?.let { return it }
                    }
                    return SessionSignal.Final(ReportDone.Unknown)
                }
            }
        }
        return SessionSignal.None
    }

    private fun key(line: String): String = line.substringBefore(':', "").lowercase()

    private fun report(done: String, lines: List<String>, start: Int): SessionSignal.Final? {
        val fields = mutableMapOf<String, String>()
        for (index in start until lines.size) {
            val line = lines[index]
            val field = key(line)
            if (field !in reportKeys) break
            fields[field] = line.substringAfter(':').trim()
        }
        if ("deployed" !in fields && "reach it" !in fields) return null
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
