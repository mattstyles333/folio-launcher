package com.folio.launcher.data

import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The peek card's pure half (briefs folio-7 and folio-8): the types the card draws, the shaping of
 * what the server sent, the building and checking of an answer, and the fingerprint of what is
 * shown — no Android, no network, no clock. [SessionState], [SessionPeek], [PeekAsk],
 * [PeekAnswer], [PeekFingerprint] and the text functions are all plain values, so the shape of a
 * card and the exact reply it would send can be read without a device.
 */

/** What a session is asking: a question form, or a permission. */
enum class PeekAskKind { Question, Permission }

/** What one question field asks for. Only these three are answered on the card (folio-8-fix §7). */
enum class PeekFieldType { Text, Multiselect, Boolean }

/** One option of a question field: what is sent ([value], byte for byte) and what is shown ([label]). */
data class PeekOption(val value: String, val label: String)

/**
 * One question field. [supported] is false for any shape the card can't answer faithfully — an
 * external or numeric field, a condition, a constraint it can't check, a malformed option — and
 * then the whole form is read-only: its text still shows, its controls don't.
 */
data class PeekField(
    val key: String,
    val title: String,
    val description: String = "",
    val type: PeekFieldType = PeekFieldType.Text,
    val required: Boolean = false,
    val options: List<PeekOption> = emptyList(),
    /** Free text is allowed beside the options. */
    val custom: Boolean = false,
    val supported: Boolean = true,
)

/**
 * One ask waiting on a session. A question carries its [fields]; a permission carries its
 * [resources] and [message], which the card shows whole in monospace. [title] is the form's title
 * or the permission's action. [id] is the server's form id (`frm_…`) or permission request id
 * (`per_…`), and [sessionId] the session that owns it: both are what the reply's path needs.
 * An ask with no id, or a form with a field the card can't answer, still shows: it just has no
 * controls ([answerable]).
 */
data class PeekAsk(
    val kind: PeekAskKind,
    val title: String,
    val fields: List<PeekField> = emptyList(),
    val resources: List<String> = emptyList(),
    val message: String = "",
    val id: String = "",
    val sessionId: String = "",
    /** This card can answer it: an id, and a form whose every shown field is supported. */
    val answerable: Boolean = false,
)

/** What the user put in one field of a form, as the card keeps it while it is open. */
data class FieldInput(
    /** Free text, trimmed when it is sent. */
    val text: String = "",
    /** The `value`s of the options chosen. */
    val picked: List<String> = emptyList(),
    /** Yes (true), No (false), or not chosen yet (null). */
    val flag: Boolean? = null,
)

/** A form's answer, or why Send stays off. */
sealed interface PeekAnswerResult {
    /** The body to POST as `answer`: field key to a string, boolean or array of option values. */
    data class Ready(val answer: JsonObject) : PeekAnswerResult
    /** A required field has no value: [fieldIndex] says which. */
    data class Missing(val fieldIndex: Int) : PeekAnswerResult
    /** A value isn't one this field can take: [fieldIndex] says which. */
    data class Invalid(val fieldIndex: Int) : PeekAnswerResult
    /** The form has a field shape this card doesn't answer: no controls at all. */
    data object Unsupported : PeekAnswerResult
}

/**
 * The answer to one question form, built and validated from values alone (brief folio-8,
 * behaviour 3, cut to the shapes folio-8-fix §7 allows). Option chips send the option's `value`
 * byte for byte; typed free text is trimmed and empty is not a value; a multiselect is an array of
 * option values. A required field with no value is [PeekAnswerResult.Missing].
 */
object PeekAnswer {
    fun build(fields: List<PeekField>, inputs: Map<Int, FieldInput>): PeekAnswerResult {
        if (fields.isEmpty() || fields.any { !it.supported }) return PeekAnswerResult.Unsupported
        val answer = LinkedHashMap<String, JsonElement>()
        fields.forEachIndexed { index, field ->
            val input = inputs[index] ?: FieldInput()
            when (field.type) {
                PeekFieldType.Boolean -> {
                    val flag = input.flag
                    if (flag == null) {
                        if (field.required) return PeekAnswerResult.Missing(index)
                    } else {
                        answer[field.key] = JsonPrimitive(flag)
                    }
                }
                PeekFieldType.Multiselect -> {
                    if (input.picked.any { picked -> field.options.none { it.value == picked } }) {
                        return PeekAnswerResult.Invalid(index)
                    }
                    val values = ArrayList<String>(input.picked)
                    val typed = input.text.trim()
                    if (field.custom && typed.isNotEmpty()) values += typed
                    if (values.isEmpty()) {
                        if (field.required) return PeekAnswerResult.Missing(index)
                    } else {
                        answer[field.key] = JsonArray(values.map { JsonPrimitive(it) })
                    }
                }
                PeekFieldType.Text -> {
                    val typed = input.text.trim()
                    val value = when {
                        // What was typed last is what is sent, and a chip is never silently kept.
                        typed.isNotEmpty() -> {
                            if (field.options.isNotEmpty() && !field.custom) return PeekAnswerResult.Invalid(index)
                            typed
                        }
                        input.picked.isNotEmpty() -> {
                            val picked = input.picked.first()
                            if (field.options.none { it.value == picked }) return PeekAnswerResult.Invalid(index)
                            picked
                        }
                        else -> null
                    }
                    if (value == null) {
                        if (field.required) return PeekAnswerResult.Missing(index)
                    } else {
                        answer[field.key] = JsonPrimitive(value)
                    }
                }
            }
        }
        return PeekAnswerResult.Ready(JsonObject(answer))
    }
}

/**
 * A stable hash of exactly what the card shows for one ask (brief folio-8-fix note 1). A press
 * captures it at touch-down; the client recomputes it from the fresh read before its POST and
 * sends only when the id and the fingerprint both still match. For a permission it covers the
 * action, every resource and the message, in full; for a form each shown field's key, type, title,
 * description and option values and labels. Values and labels are hashed as received.
 */
object PeekFingerprint {
    fun of(ask: PeekAsk): String {
        val canonical = StringBuilder()
        fun part(value: String) {
            canonical.append(value.length).append(':').append(value).append(';')
        }
        part(ask.kind.name)
        when (ask.kind) {
            PeekAskKind.Permission -> {
                part(ask.title)
                part(ask.resources.size.toString())
                for (resource in ask.resources) part(resource)
                part(ask.message)
            }
            PeekAskKind.Question -> {
                part(ask.fields.size.toString())
                for (field in ask.fields) {
                    part(field.key)
                    part(field.type.name)
                    part(field.title)
                    part(field.description)
                    part(field.options.size.toString())
                    for (option in field.options) {
                        part(option.value)
                        part(option.label)
                    }
                }
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toString().toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            hex.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return hex.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}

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

/** What the last answer attempt said, for the card to show once (kept across the card's refreshes). */
data class PeekNotice(val askId: String, val text: String)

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
    /** The id of the ask whose answer is on the wire; empty when nothing is sending. */
    val sendingId: String = "",
    /** What the last send said ("Sent." …), shown once under the header and kept across a refresh. */
    val notice: PeekNotice? = null,
    /**
     * Identifies this card instance: a new one each time a card opens, so an answer that was on the
     * wire can only write back to the card it came from (brief folio-8-fix note 3).
     */
    val token: Long = 0L,
    /** An answer's outcome is unknown: no control acts until the card's next good read (note 9). */
    val awaitingRefresh: Boolean = false,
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

    /**
     * True when a permission's action, resources and message are shown whole (brief folio-8-fix
     * note 5): the card caps the joined resources and the message separately, so approving is only
     * offered when neither hits [MAX_ASK_CHARS]. A longer one can be denied, never approved blind.
     */
    fun fitsPermission(resources: List<String>, message: String): Boolean =
        resources.joinToString("\n").length <= MAX_ASK_CHARS && message.length <= MAX_ASK_CHARS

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
