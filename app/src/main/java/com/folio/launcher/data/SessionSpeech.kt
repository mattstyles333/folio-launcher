package com.folio.launcher.data

/**
 * What a session is called and what it says on the car screen (brief aa-1): the one line under its
 * title in Android Auto's lists, and the words read aloud when it is played. Pure, like the rest of
 * this package — a session and the peek's values in, strings out, no Android, no clock, no network.
 *
 * The subtitle is worded at read time (`waiting 7m`, `finished 12m ago`), because the car's list
 * does not tick; the next read words it again. The spoken text is the title, what the session is
 * asking, and what it last said, cleaned: fenced code is dropped as [CODE], links and file paths
 * become [LINK] and [FILE], markdown goes, and it stops at a sentence end around [MAX_SPOKEN]
 * characters. Secrets handed in are never spoken.
 */
object SessionSpeech {
    /** The root's one line when there is no OpenCode to read (brief aa-1, behaviour 3). */
    const val OFFLINE = "Open Folio on the phone: OpenCode is not connected"

    /** The now-playing card's album, so every session sits under one collection. */
    const val ALBUM = "OpenCode"

    /** A fenced code block, said rather than read. */
    const val CODE = "code omitted"

    /** A URL, said rather than spelled out. */
    const val LINK = "a link"

    /** A path or a file name, said rather than spelled out. */
    const val FILE = "a file"

    /** Roughly how much of a last message is spoken: it ends at a sentence, not the middle. */
    const val MAX_SPOKEN = 900

    /** A secret shorter than this is still redacted, but the redaction word is what is said. */
    private const val REDACTED = "hidden"

    /**
     * The line under a session's title in a tab: "project · asks: Add a test · waiting 7m",
     * "project · 2 questions · waiting 3m", "project · permission: bash · waiting 1m",
     * "project · running 12m · 4 agents", "project · finished 12m ago", "project · failed 3h ago".
     * A missing project or time simply leaves its part out. [nowMs] is the wall clock of the read.
     */
    fun subtitle(session: BoardSession, nowMs: Long): String {
        val parts = ArrayList<String>(3)
        session.project?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
        when (session.state) {
            SessionState.NeedsYou -> {
                parts += askWords(session)
                waitingAge(session, nowMs)?.let { parts += "waiting $it" }
            }
            SessionState.Working -> {
                parts += "running ${span(SessionRules.ageMs(nowMs, session.startedMs ?: session.sinceMs))}"
                val children = session.runningChildren
                if (children > 0) parts += if (children == 1) "1 agent" else "$children agents"
            }
            SessionState.Done ->
                parts += "finished ${ago(SessionRules.ageMs(nowMs, session.finishedMs ?: session.sinceMs))}"
            SessionState.Failed ->
                parts += "failed ${ago(SessionRules.ageMs(nowMs, session.finishedMs ?: session.sinceMs))}"
        }
        return parts.joinToString(" · ")
    }

    /**
     * What is read aloud for one session: its title; for one that needs you, what it asks (a
     * question's header and its options as "one, <label>; two, <label>", or a permission's action);
     * then "It last said:" and the cleaned message. [asks] is the peek's own list (empty when the
     * peek failed), [saidMarkdown] the newest assistant text before it was flattened, so a fenced
     * block can be dropped whole. [redact] holds the server's address, its host and the password:
     * none of them is ever spoken.
     */
    fun spoken(
        session: BoardSession,
        asks: List<PeekAsk> = emptyList(),
        saidMarkdown: String = "",
        saidFailed: Boolean = false,
        redact: List<String> = emptyList(),
    ): String {
        val text = StringBuilder()
        text.append(session.title.trim().ifEmpty { "Untitled" })
        if (session.state == SessionState.NeedsYou) {
            text.append(' ').append(askSpeech(asks))
        }
        text.append(" It last said: ").append(said(saidMarkdown, saidFailed))
        // One utterance for the car: it ends at a sentence, so a long message never stops mid-word.
        return clipToSentence(scrub(text.toString(), redact))
    }

    /** The title alone, for a session whose peek couldn't be read. */
    fun spokenTitle(session: BoardSession, redact: List<String> = emptyList()): String =
        scrub(session.title.trim().ifEmpty { "Untitled" }, redact)

    /** An age as a subtitle writes it: "7m", "1h 05m", "2d". */
    fun span(ageMs: Long): String {
        val minutes = ageMs.coerceAtLeast(0L) / 60_000L
        return when {
            minutes < 1L -> "under a minute"
            minutes < 60L -> "${minutes}m"
            minutes < 24L * 60L -> {
                val hours = minutes / 60L
                val rest = minutes % 60L
                if (rest == 0L) "${hours}h" else "${hours}h ${rest.toString().padStart(2, '0')}m"
            }
            else -> "${minutes / (24L * 60L)}d"
        }
    }

    /** A finished age as the car writes it: "just now", "12m ago", "3h ago", "2d ago". */
    fun ago(ageMs: Long): String {
        val ms = ageMs.coerceAtLeast(0L)
        return when {
            ms < 60_000L -> "just now"
            ms < 3_600_000L -> "${ms / 60_000L}m ago"
            ms < 86_400_000L -> "${ms / 3_600_000L}h ago"
            else -> "${ms / 86_400_000L}d ago"
        }
    }

    /** The waiting part of a needs-you line, from the ask's own time; null when it isn't known. */
    private fun waitingAge(session: BoardSession, nowMs: Long): String? {
        val since = session.waitingSinceMs ?: return null
        return span(SessionRules.ageMs(nowMs, since))
    }

    /** "asks: <headline>", "2 questions", "permission: <action>", or a plain "asking". */
    private fun askWords(session: BoardSession): String {
        val headline = session.askHeadline?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            session.askKind == AskKind.Permission ->
                if (headline != null) "permission: $headline" else "permission"
            session.askCount > 1 -> "${session.askCount} questions"
            headline != null -> "asks: $headline"
            else -> "asking"
        }
    }

    /** The ask, as it is read aloud: a permission's action, or a form's header and its options. */
    private fun askSpeech(asks: List<PeekAsk>): String {
        val first = asks.firstOrNull() ?: return "It is waiting for you."
        val head = if (first.kind == PeekAskKind.Permission) {
            val action = first.title.trim()
            if (action.isEmpty()) "It wants permission." else "It wants permission for $action."
        } else {
            val options = first.fields.flatMap { field ->
                if (field.options.isNotEmpty()) {
                    field.options.map { it.label.ifBlank { it.value } }
                } else {
                    listOfNotNull(field.title.takeIf { it.isNotBlank() })
                }
            }.map { it.trim() }.filter { it.isNotEmpty() }
            val header = first.title.trim()
            buildString {
                append(if (header.isEmpty()) "It asks a question." else sentence("It asks: $header"))
                if (options.isNotEmpty()) {
                    append(" Options: ")
                    append(options.mapIndexed { index, label -> "${ordinal(index)}, $label" }.joinToString("; "))
                    append('.')
                }
            }
        }
        val more = asks.size - 1
        return if (more > 0) "$head $more more ${if (more == 1) "is" else "are"} waiting." else head
    }

    /** The last message, cleaned to what can be read aloud in a car. */
    private fun said(markdown: String, failed: Boolean): String {
        if (failed) return "it couldn't be read."
        if (markdown.isBlank()) return "nothing yet."
        val body = if (markdown.contains("```") || markdown.contains("~~~")) dropFences(markdown) else markdown
        var text = PeekText.plain(body)
        if (text.contains("://")) text = URL.replace(text, LINK)
        text = PATH.replace(text, FILE)
        text = FILE_NAME.replace(text, FILE)
        text = SPACES.replace(text, " ").trim()
        if (text.isEmpty()) return "nothing that can be read aloud."
        return text
    }

    /**
     * [markdown] with each fenced block replaced by one [CODE] word. A block opens on a line whose
     * first non-space run is three or more of ` or ~ (an info string may follow) and closes on a
     * line of the same character at least as long as the opening run; an unterminated block runs to
     * the end.
     */
    internal fun dropFences(markdown: String): String {
        val lines = markdown.split('\n')
        val out = ArrayList<String>(lines.size)
        var at = 0
        while (at < lines.size) {
            val fence = fenceRun(lines[at])
            if (fence == null) {
                out += lines[at]
                at++
                continue
            }
            out += CODE
            at++
            while (at < lines.size && !closesFence(lines[at], fence)) at++
            if (at < lines.size) at++
        }
        return out.joinToString("\n")
    }

    /**
     * At most [max] characters, ending at a sentence where one is early enough; otherwise at a word
     * boundary with an ellipsis. Never splits a surrogate pair.
     */
    fun clipToSentence(text: String, max: Int = MAX_SPOKEN): String {
        if (text.length <= max || max <= 1) return text
        var end = max
        if (Character.isHighSurrogate(text[end - 1])) end -= 1
        val window = text.substring(0, end)
        val sentence = maxOf(
            window.lastIndexOf(". "),
            window.lastIndexOf("! "),
            window.lastIndexOf("? "),
        )
        if (sentence >= end / 3) return window.substring(0, sentence + 1).trimEnd()
        val space = window.lastIndexOf(' ')
        val cut = if (space > 0) window.substring(0, space) else window
        return cut.trimEnd() + "…"
    }

    /** [text] with a full stop of its own, unless it already ends in one (or a question or a bang). */
    private fun sentence(text: String): String = when (text.lastOrNull()) {
        null, '.', '?', '!' -> text
        else -> "$text."
    }

    /** The text with every secret it was handed taken out, never spoken. */
    private fun scrub(text: String, redact: List<String>): String {
        var out = text
        for (secret in redact) {
            if (secret.isBlank()) continue
            out = out.replace(secret, REDACTED)
        }
        return SPACES.replace(out, " ").trim()
    }

    private fun ordinal(index: Int): String = when (index) {
        0 -> "one"
        1 -> "two"
        2 -> "three"
        3 -> "four"
        4 -> "five"
        5 -> "six"
        6 -> "seven"
        7 -> "eight"
        8 -> "nine"
        9 -> "ten"
        else -> (index + 1).toString()
    }

    private fun fenceRun(line: String): Pair<Char, Int>? {
        val trimmed = line.trimStart()
        val char = trimmed.firstOrNull() ?: return null
        if (char != '`' && char != '~') return null
        val end = trimmed.indexOfFirst { it != char }
        val run = if (end < 0) trimmed.length else end
        return if (run >= 3) char to run else null
    }

    private fun closesFence(line: String, fence: Pair<Char, Int>): Boolean {
        val trimmed = line.trim()
        return trimmed.length >= fence.second && trimmed.all { it == fence.first }
    }

    // Bounded runs only: no pattern here walks an unbounded line more than once.
    private val URL = Regex("(?:https?|ftp)://[^\\s<>()\\[\\]]{1,500}")
    private val PATH = Regex("(?<![\\w./-])(?:~|/)[\\w.@%+-]{0,120}(?:/[\\w.@%+-]{1,120})+/?")

    private val FILE_NAME = Regex(
        "(?<![\\w.])[\\w-]{1,80}(?:\\.[\\w-]{1,40})*\\." +
            "(?:kt|kts|java|xml|json|md|txt|gradle|toml|ya?ml|sh|py|js|ts|tsx|rs|go|c|h|cpp|sql|" +
            "apk|png|jpe?g|webp|svg|pdf|log|properties)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val SPACES = Regex("[\\s\\u00A0]+")
}
