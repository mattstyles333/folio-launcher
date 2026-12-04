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

/** Reads protocol lines only; report fields cannot cross a fence. */
object SessionProtocol {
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
        val lastContent = lines.indexOfLast { !isFence(it) }
        for (index in lines.indices.reversed()) {
            val line = lines[index]
            val value = line.substringAfter(':', "").trim()
            when (key(line)) {
                "running" -> if (index == lastContent && value.isNotEmpty()) {
                    return SessionSignal.Running(value)
                }
                "needs-owner" -> {
                    val questions = mutableListOf<String>()
                    for (part in (listOf(value) + lines.drop(index + 1)).filter { it.isNotEmpty() && !isFence(it) }) {
                        val number = questionPrefix.find(part)
                        if (number != null || questions.isEmpty()) {
                            questions += part.substring(number?.value?.length ?: 0)
                        } else {
                            questions[questions.lastIndex] += " $part"
                        }
                    }
                    return SessionSignal.NeedsOwner(questions)
                }
                "final" -> {
                    val field = reportField(value)
                    if (field?.first == "done") {
                        report(field.second, lines, index + 1)?.let { return it }
                    }
                    return SessionSignal.Final(ReportDone.Unknown)
                }
            }
            val field = reportField(line)
            if (field?.first == "done") report(field.second, lines, index + 1)?.let { return it }
        }
        return SessionSignal.None
    }

    private fun key(line: String): String = line.substringBefore(':', "").lowercase()

    private fun isFence(line: String): Boolean = line.startsWith("```") || line.startsWith("~~~")

    private fun reportField(line: String): Pair<String, String>? {
        val match = reportPrefix.find(line) ?: return null
        val name = match.groupValues[2].ifEmpty { match.groupValues[3] }.lowercase()
        return name to line.substring(match.range.last + 1).trim()
    }

    private fun report(done: String, lines: List<String>, start: Int): SessionSignal.Final? {
        val fields = mutableMapOf<String, String>()
        for (index in start until lines.size) {
            val line = lines[index]
            if (isFence(line) || key(line) in setOf("final", "running", "needs-owner")) break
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
