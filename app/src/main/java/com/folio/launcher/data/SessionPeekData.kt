package com.folio.launcher.data

/**
 * The peek card's pure half (brief folio-7): the types the card draws and the shaping of what the
 * server sent — no Android, no network, no clock. [SessionState], [SessionPeek], [PeekAsk] and the
 * text functions are all plain values, so the shape of a card can be read without a device.
 */

/** What a session is asking: a question form, or a permission. The card shows both read-only. */
enum class PeekAskKind { Question, Permission }

/** One question field: its title, its description, and its options' labels (empty when it has none). */
data class PeekField(
    val title: String,
    val description: String,
    val options: List<String> = emptyList(),
)

/**
 * One ask waiting on a session. A question carries its [fields]; a permission carries its
 * [resources] and [message], which the card shows whole in monospace. [title] is the form's title
 * or the permission's action.
 */
data class PeekAsk(
    val kind: PeekAskKind,
    val title: String,
    val fields: List<PeekField> = emptyList(),
    val resources: List<String> = emptyList(),
    val message: String = "",
)

/**
 * What one read of a session found for its peek. The three GETs are judged on their own: a message
 * that couldn't be read leaves [said] empty with [saidFailed] set, and the asks are still drawn
 * (and the other way round). Only when all three failed does the card say it couldn't read at all.
 */
data class PeekData(
    /** The last path segment of the session's directory; empty while it isn't known. */
    val project: String,
    /** The newest assistant message's text, shaped for the card. */
    val said: String = "",
    /** The message GET didn't land, so the card says so instead of "Nothing said yet." */
    val saidFailed: Boolean = false,
    /** Pending questions and permissions, in the order the card shows them. */
    val asks: List<PeekAsk> = emptyList(),
    /** The form or permission GET didn't land: a needs-you row's asks can't be shown. */
    val asksFailed: Boolean = false,
)

/**
 * The peek card's state: the board row it is showing, and what was last read of that session.
 * [loading] is true until the first read lands; a later read leaves the last text in place while
 * it runs. [failed] says the last read didn't land, so the card says so instead of guessing.
 */
data class SessionPeek(
    /** The session the row would have opened: what the card is about, and what its button opens. */
    val openId: String,
    /** The root the row belongs to, for the project lookup when the asker is a child. */
    val rootId: String,
    val title: String,
    val project: String = "",
    val state: SessionState,
    val sinceMs: Long,
    /** The OpenCode app is installed, so the card can offer to open the session. */
    val openInstalled: Boolean = false,
    val loading: Boolean = true,
    val failed: Boolean = false,
    val said: String = "",
    val saidFailed: Boolean = false,
    val asks: List<PeekAsk> = emptyList(),
    val asksFailed: Boolean = false,
    /** Wall-clock ms of the card's last good read (or when it opened): its age counts from here. */
    val readAtMs: Long = 0L,
)

/** One message reduced to what a peek reads: its type and its parts. */
data class PeekMessage(val type: String = "", val parts: List<PeekPart> = emptyList())

/** One part of a message. Only `text` parts are shown; every other type is skipped. */
data class PeekPart(val type: String = "", val text: String = "")

/** A session's project, as the card's second line names it. Empty when no directory is known. */
fun projectOf(directory: String): String =
    directory.trim().trimEnd('/').substringAfterLast('/')

/**
 * The text a peek shows, shaped from values alone. Markdown becomes plain text, the newest
 * assistant message's text parts are joined, and a long answer is cut to about [MAX_CHARS]
 * characters with an ellipsis — never in the middle of a surrogate pair.
 */
object PeekText {
    const val NOTHING_SAID = "Nothing said yet."
    const val MAX_CHARS = 1200

    /** A part is shaped from this much of it at most: enough for a card, and no regex sees more. */
    const val MAX_PART_CHARS = 8000

    /** One ask's block of text is capped here, with [MORE_IN_OPENCODE] saying the rest is in the app. */
    const val MAX_ASK_CHARS = 4000
    const val MORE_IN_OPENCODE = "… more in OpenCode"

    /**
     * The newest assistant message's text parts, joined and shaped; [NOTHING_SAID] when there is
     * no message or the newest has no text part (a reasoning or tool part is not something it said).
     * [messages] is newest first, as `order=desc` returns them.
     */
    fun lastSaid(messages: List<PeekMessage>): String {
        val newest = messages.firstOrNull { it.type.equals("assistant", ignoreCase = true) }
            ?: return NOTHING_SAID
        val said = newest.parts
            .asSequence()
            .filter { it.type.equals("text", ignoreCase = true) }
            // Bounded before shaping: the link pattern below is linear only on a bounded run.
            .map { plain(prefix(it.text, MAX_PART_CHARS)) }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
            .trim()
        return if (said.isEmpty()) NOTHING_SAID else clip(said)
    }

    /** Markdown as plain text: fences lose their marker lines, links keep their words. */
    fun plain(markdown: String): String {
        if (markdown.isEmpty()) return ""
        var text = markdown
        // Each rule runs only when its marker is in the text: a run of plain characters costs one
        // scan each, and the link pattern never sees text it cannot match.
        if (text.contains("```")) text = text.replace(FENCE_LINE, "")
        if (text.contains("](")) text = text.replace(LINK, "$1")
        if (text.contains("#")) text = text.replace(HEADING, "")
        if (text.contains("**")) text = text.replace(BOLD, "$1")
        if (text.contains("__")) text = text.replace(BOLD_UNDER, "$1")
        if (text.contains('*')) text = text.replace(ITALIC, "$1")
        if (text.contains('`')) text = text.replace("`", "")
        text = text.replace(THREE_BLANKS, "\n\n")
        return text.trim()
    }

    /** At most [max] characters, ellipsis included: cut at a character boundary, trailing spaces dropped. */
    fun clip(text: String, max: Int = MAX_CHARS): String {
        if (text.length <= max || max <= 1) return text
        var end = max - 1
        if (Character.isHighSurrogate(text[end - 1])) end -= 1
        return text.substring(0, end).trimEnd() + "…"
    }

    /**
     * One ask's block of text, capped for the card in the pure half: 4,000 characters by default,
     * never cutting a surrogate pair. [PeekTextChunk.more] means the card adds a "… more in
     * OpenCode" line, so a whole diff in a permission message can't fill the screen.
     */
    fun capAsk(text: String, max: Int = MAX_ASK_CHARS): PeekTextChunk {
        if (text.length <= max || max <= 1) return PeekTextChunk(text, more = false)
        var end = max
        if (Character.isHighSurrogate(text[end - 1])) end -= 1
        return PeekTextChunk(text.substring(0, end).trimEnd(), more = true)
    }

    /** A bounded prefix, never splitting a surrogate pair; no ellipsis, since shaping follows. */
    private fun prefix(text: String, max: Int): String {
        if (text.length <= max) return text
        var end = max
        if (Character.isHighSurrogate(text[end - 1])) end -= 1
        return text.substring(0, end)
    }

    // A fence's own line (``` or ```kotlin) leaves; the code under it stays as text.
    private val FENCE_LINE = Regex("(?m)^[ \t]*```[^\\n]*$")
    // Bounded runs: 100,000 "[" used to cost quadratic time; 300 characters and no newline per side don't.
    private val LINK = Regex("\\[([^\\]\\n]{1,300})]\\([^)\\n]{0,300}\\)")
    private val HEADING = Regex("(?m)^[ \t]*#{1,6}[ \t]+")
    private val BOLD = Regex("\\*\\*([^*\\n]+)\\*\\*")
    private val BOLD_UNDER = Regex("__([^_\\n]+)__")
    private val ITALIC = Regex("\\*([^*\\n]+)\\*")
    private val THREE_BLANKS = Regex("\\n{3,}")
}

/** An ask's capped text: what the card draws, and whether a "… more in OpenCode" line follows. */
data class PeekTextChunk(val text: String, val more: Boolean)
