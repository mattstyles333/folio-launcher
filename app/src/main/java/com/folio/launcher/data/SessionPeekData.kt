package com.folio.launcher.data

import java.security.MessageDigest
import java.util.Locale
import kotlin.math.roundToLong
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
    /**
     * The server's raw tri-state (folio-8f): true, explicit false, or null when it didn't say.
     * A field needs a value unless this is explicitly `false`; null and absent both need one.
     */
    val required: Boolean? = null,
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
 * [intact] is false when the read dropped or reduced something it meant to show (a hidden or
 * over-cap field, a resource that isn't a plain string, a missing action): the card still shows
 * what it can, but [PeekDisplay.answerable] and [PeekDisplay.approvable] say whether a press may
 * act on it at all.
 */
data class PeekAsk(
    val kind: PeekAskKind,
    val title: String,
    val fields: List<PeekField> = emptyList(),
    val resources: List<String> = emptyList(),
    val message: String = "",
    val id: String = "",
    val sessionId: String = "",
    /** The parse kept every element the card means to show; false when something was lost or capped. */
    val intact: Boolean = true,
) {
    /**
     * The one model of what the card draws (brief folio-8b note 1c): every string after parsing,
     * trimming and capping, and whether the card may answer or approve it. The card draws from it
     * and [PeekFingerprint] hashes it, so what is shown and what is hashed are the same by
     * construction.
     */
    fun display(): PeekDisplay {
        val views = fields.map { PeekFieldView(it, PeekText.capAsk(it.description)) }
        val resourcesChunk = PeekText.capAsk(resources.joinToString("\n"))
        val messageChunk = PeekText.capAsk(message)
        // A resource that carries a line/paragraph separator or a control/format character could
        // render as more lines than it has; an action or message with a format or stray control
        // could read deceptively. Shown as received, never approvable (briefs folio-8d/8h).
        val textSafe = resources.none { deceptiveResource(it) } &&
            !deceptiveLine(title) && !deceptiveLine(message)
        // Nothing lost by parsing and nothing capped on screen: only then is a press faithful.
        val whole = intact && views.none { it.description.more } &&
            !resourcesChunk.more && !messageChunk.more && textSafe
        val answerable = id.isNotEmpty() && when (kind) {
            // Deny is available whenever the request has an id, however much of it was lost.
            PeekAskKind.Permission -> true
            PeekAskKind.Question -> whole && views.isNotEmpty() &&
                views.all { it.field.supported } &&
                views.map { it.field.key }.toSet().size == views.size
        }
        return PeekDisplay(
            kind = kind,
            title = title,
            id = id,
            sessionId = sessionId,
            fields = views,
            resources = resourcesChunk,
            resourceParts = resources,
            message = messageChunk,
            answerable = answerable,
            approvable = kind == PeekAskKind.Permission && id.isNotEmpty() && whole,
        )
    }
}

/** One field as the card draws it: the field itself, and its description already capped. */
data class PeekFieldView(val field: PeekField, val description: PeekTextChunk)

/**
 * One ask exactly as the card draws it, and the only thing [PeekFingerprint] hashes (note 1c).
 * [answerable] is a question the card may send (an id, every field supported, nothing lost or
 * capped) or a permission it may deny (the request id is there). [approvable] is a permission
 * whose action, resources and message are all shown whole: the hold may approve it once.
 */
data class PeekDisplay(
    val kind: PeekAskKind,
    val title: String,
    val id: String,
    val sessionId: String,
    val fields: List<PeekFieldView> = emptyList(),
    val resources: PeekTextChunk = PeekTextChunk("", more = false),
    /** The resources one by one as received: the fingerprint tells two from one with a line break. */
    val resourceParts: List<String> = emptyList(),
    val message: PeekTextChunk = PeekTextChunk("", more = false),
    val answerable: Boolean = false,
    val approvable: Boolean = false,
)

/**
 * True when a resource holds a character that can render as a line of its own or as an invisible
 * control (brief folio-8h): CONTROL, LINE_SEPARATOR, PARAGRAPH_SEPARATOR or FORMAT. That covers
 * `\n`, `\r`, tab, U+2028, U+2029 and the bidi overrides/isolates; the card still shows it as
 * received, but never offers the approve hold.
 */
private fun deceptiveResource(text: String): Boolean = text.any { ch ->
    when (Character.getType(ch)) {
        Character.CONTROL.toInt(),
        Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt(),
        Character.FORMAT.toInt(),
        -> true
        else -> false
    }
}

/**
 * True when an action or message holds a FORMAT character or a CONTROL other than `\n` and `\t`
 * (brief folio-8h): a plain newline or tab in the message is harmless, a bidi override is not.
 */
private fun deceptiveLine(text: String): Boolean = text.any { ch ->
    when (Character.getType(ch)) {
        Character.FORMAT.toInt() -> true
        Character.CONTROL.toInt() -> ch != '\n' && ch != '\t'
        else -> false
    }
}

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
    /** A field that needs a value has none: [fieldIndex] says which. */
    data class Missing(val fieldIndex: Int) : PeekAnswerResult
    /** A value isn't one this field can take: [fieldIndex] says which. */
    data class Invalid(val fieldIndex: Int) : PeekAnswerResult
    /** Every field is optional and none has a value: an empty answer is never sent. */
    data object Empty : PeekAnswerResult
    /** The form has a field shape this card doesn't answer: no controls at all. */
    data object Unsupported : PeekAnswerResult
}

/**
 * The answer to one question form, built and validated from values alone (briefs folio-8,
 * behaviour 3, folio-8f). Option chips send the option's `value` byte for byte; typed free text is
 * trimmed and empty is not a value; a multiselect is an array of option values. A field needs a
 * value unless the server said explicitly `required: false`; true, absent and JSON null all need
 * one ([PeekAnswerResult.Missing]). A form where every field is explicitly optional still needs at
 * least one value: with none it is [PeekAnswerResult.Empty], never an empty POST.
 */
object PeekAnswer {
    fun build(fields: List<PeekField>, inputs: Map<Int, FieldInput>): PeekAnswerResult {
        if (fields.isEmpty() || fields.any { !it.supported }) return PeekAnswerResult.Unsupported
        val answer = LinkedHashMap<String, JsonElement>()
        fields.forEachIndexed { index, field ->
            val input = inputs[index] ?: FieldInput()
            when (val value = fieldAnswer(field, input)) {
                is FieldAnswer.Value -> answer[field.key] = value.element
                // Only an explicit required:false lets a field go unanswered (true and null need one).
                FieldAnswer.Absent -> if (field.required != false) return PeekAnswerResult.Missing(index)
                FieldAnswer.Bad -> return PeekAnswerResult.Invalid(index)
            }
        }
        if (answer.isEmpty()) return PeekAnswerResult.Empty
        return PeekAnswerResult.Ready(JsonObject(answer))
    }
}

/** One field's answer from values alone: the value itself, none, or one this field can't take. */
private sealed interface FieldAnswer {
    data class Value(val element: JsonElement) : FieldAnswer

    data object Absent : FieldAnswer

    data object Bad : FieldAnswer
}

/**
 * What one field would send (brief folio-16): the field's own rules, in one place, read by both
 * [PeekAnswer.build] and [PeekNeeds] so the card's marks and Send can never disagree with what a
 * press would actually send. Option chips send the option's `value` byte for byte, typed free text
 * is trimmed and empty is no value, a multiselect is an array of option values.
 */
private fun fieldAnswer(field: PeekField, input: FieldInput): FieldAnswer = when (field.type) {
    PeekFieldType.Boolean -> input.flag?.let { FieldAnswer.Value(JsonPrimitive(it)) } ?: FieldAnswer.Absent
    PeekFieldType.Multiselect -> {
        if (input.picked.any { picked -> field.options.none { it.value == picked } }) {
            FieldAnswer.Bad
        } else {
            val values = ArrayList<String>(input.picked)
            val typed = input.text.trim()
            if (field.custom && typed.isNotEmpty()) values += typed
            if (values.isEmpty()) FieldAnswer.Absent else FieldAnswer.Value(JsonArray(values.map { JsonPrimitive(it) }))
        }
    }
    PeekFieldType.Text -> {
        val typed = input.text.trim()
        when {
            // What was typed last is what is sent, and a chip is never silently kept.
            typed.isNotEmpty() -> {
                if (field.options.isNotEmpty() && !field.custom) FieldAnswer.Bad else FieldAnswer.Value(JsonPrimitive(typed))
            }
            input.picked.isNotEmpty() -> {
                val picked = input.picked.first()
                if (field.options.none { it.value == picked }) FieldAnswer.Bad else FieldAnswer.Value(JsonPrimitive(picked))
            }
            else -> FieldAnswer.Absent
        }
    }
}

/** One question's mark on the card (brief folio-16): answered with a value, and skippable. */
data class PeekFieldMark(val answered: Boolean, val optional: Boolean)

/**
 * What makes one shown question the same question across the card's refreshes (brief folio-16f §2):
 * its key, its type, its title and the values its options send. A pick is kept under this identity,
 * so a question whose words or options changed starts unanswered instead of inheriting an answer
 * that was given to a different question.
 */
fun peekFieldIdentity(field: PeekField): String =
    field.key + SEP + field.type.name + SEP + field.title + SEP +
        field.options.joinToString(SEP.toString()) { it.value }

private const val SEP = '\u0001'

/**
 * How a question form stands before Send (briefs folio-16 and folio-16f), worked out from values
 * alone so the card's words and its scroll target can't disagree: each question's mark, how many
 * required answers Send is still waiting for, the question to show, and Send's own words. [ready] is
 * exactly what [PeekAnswer.build] says, so the gate on Send is unchanged.
 */
data class PeekNeed(
    /** One per shown question, in order. */
    val marks: List<PeekFieldMark>,
    /**
     * Required questions still without a valid value (none, or a value the field can't take).
     * Optional questions never count here, though one holding an invalid value still blocks Send.
     */
    val missing: Int,
    /** The first required question still without a valid value; -1 when there is none. */
    val firstIndex: Int,
    /**
     * The question to bring into view while Send isn't ready: the first one holding it up (an
     * invalid value before an unanswered required question included), else where a value starts.
     * -1 when Send is ready.
     */
    val targetIndex: Int,
    /**
     * Send's own words: "Send", "Fix answer N", "Answer N more", "Pick an answer" or
     * "Type an answer".
     */
    val label: String,
    /** The builder would send this form as it stands. */
    val ready: Boolean,
) {
    /**
     * The small line above question [index]: "2 of 3 · ✓" once it has a value, "2 of 3 · optional"
     * when the server let it be skipped (with the tick too, once it has one), and null when there
     * is nothing to say (one required question, unanswered). A form with one question shows no
     * number.
     */
    fun mark(index: Int): String? {
        val parts = ArrayList<String>(3)
        if (marks.size > 1) parts += "${index + 1} of ${marks.size}"
        val mark = marks.getOrNull(index)
        if (mark != null) {
            if (mark.optional) parts += OPTIONAL
            if (mark.answered) parts += TICK
        }
        return if (parts.isEmpty()) null else parts.joinToString(" · ")
    }

    companion object {
        const val TICK = "✓"
        const val OPTIONAL = "optional"
    }
}

/**
 * Send's state from values alone (briefs folio-16, corrected by folio-16f). The card keeps a
 * form's inputs by [peekFieldIdentity], so [of] takes them that way; [byIndex] gives the
 * index-keyed map [PeekAnswer.build] and a send take.
 */
object PeekNeeds {
    const val SEND = "Send"
    const val PICK = "Pick an answer"
    const val TYPE = "Type an answer"

    fun of(fields: List<PeekField>, inputs: Map<String, FieldInput>): PeekNeed {
        val answers = fields.map { fieldAnswer(it, inputs[peekFieldIdentity(it)] ?: FieldInput()) }
        val marks = fields.mapIndexed { index, field ->
            PeekFieldMark(answered = answers[index] is FieldAnswer.Value, optional = field.required == false)
        }
        // Required questions with no valid value; an optional one never counts (folio-16f §3).
        val needed = fields.indices.filter { index ->
            fields[index].required != false && answers[index] !is FieldAnswer.Value
        }
        // A value the field can't take blocks Send whoever typed it, optional or not.
        val bad = fields.indices.firstOrNull { answers[it] is FieldAnswer.Bad } ?: -1
        val ready = PeekAnswer.build(fields, byIndex(fields, inputs)) is PeekAnswerResult.Ready
        if (ready) {
            return PeekNeed(marks = marks, missing = 0, firstIndex = -1, targetIndex = -1, label = SEND, ready = true)
        }
        val first = needed.firstOrNull() ?: -1
        val (label, target) = when {
            bad >= 0 -> "Fix answer ${bad + 1}" to bad
            needed.isNotEmpty() -> {
                val words = when {
                    fields.size > 1 -> "Answer ${needed.size} more"
                    fields.singleOrNull()?.let(::textOnly) == true -> TYPE
                    else -> PICK
                }
                words to first
            }
            // Nothing missing and nothing wrong, yet nothing to send either: an all-optional form
            // with no value at all. Send stays off (no empty send) and the first question is where
            // a value starts.
            else -> PICK to (fields.indices.firstOrNull() ?: -1)
        }
        return PeekNeed(
            marks = marks,
            missing = needed.size,
            firstIndex = first,
            targetIndex = if (target >= 0) target else first,
            label = label,
            ready = false,
        )
    }

    /** The same inputs keyed by field index, which is what [PeekAnswer.build] and a send take. */
    fun byIndex(fields: List<PeekField>, inputs: Map<String, FieldInput>): Map<Int, FieldInput> =
        fields.mapIndexedNotNull { index, field ->
            inputs[peekFieldIdentity(field)]?.let { index to it }
        }.toMap()

    /** No options and no chips: the box is the only control, so its words say to type. */
    private fun textOnly(field: PeekField): Boolean =
        field.type == PeekFieldType.Text && field.options.isEmpty()
}

/**
 * A stable hash of exactly what the card shows for one ask (briefs folio-8-fix note 1, folio-8b
 * note 1 and folio-8d): the [PeekAsk.display] model, after parsing, trimming and capping, and
 * nothing else. A press captures it at touch-down; the client recomputes it from the fresh read
 * before its POST and sends only when the id and the fingerprint both still match. The form's title
 * is part of it, so two forms that differ only by title hash differently; a permission hashes its
 * action, the resource count, each resource separately and the message.
 */
object PeekFingerprint {
    fun of(ask: PeekAsk): String = of(ask.display())

    fun of(display: PeekDisplay): String {
        val canonical = StringBuilder()
        fun part(value: String) {
            canonical.append(value.length).append(':').append(value).append(';')
        }
        part(display.kind.name)
        part(display.title)
        when (display.kind) {
            PeekAskKind.Permission -> {
                // Each resource as its own part, with the count: ["alpha","beta"] and one
                // "alpha\nbeta" must not collide (brief folio-8d). Title (action) is above.
                part(display.resourceParts.size.toString())
                for (resource in display.resourceParts) part(resource)
                part(display.message.text)
            }
            PeekAskKind.Question -> {
                part(display.fields.size.toString())
                for (view in display.fields) {
                    val field = view.field
                    // Every input the card's rendering of an answerable form reads (folio-8c note 1):
                    // key/title/description as drawn, the type that picks the control, `custom` that
                    // adds the free-text box, `required` (its raw tri-state) that gates Send,
                    // `supported`/type that made the form answerable at all, and the option values
                    // and labels as chips.
                    part(field.key)
                    part(field.type.name)
                    part(field.title)
                    part(view.description.text)
                    part(if (view.description.more) "1" else "0")
                    part(if (field.custom) "1" else "0")
                    part(field.required?.let { if (it) "1" else "0" } ?: "n")
                    part(if (field.supported) "1" else "0")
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
    /** Protocol from the newest assistant text, before display truncation. */
    val saidSignal: SessionSignal = SessionSignal.None,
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
 * The server a peek card's data was read from (brief folio-8b note 3). The answer ticket is built
 * from this, never from a fresh preferences read, so a press can't be sent to a server the card
 * wasn't showing. The password is held only for that press and never printed.
 */
class PeekServer(val url: String, private val secret: String) {
    val password: String get() = secret

    override fun toString(): String = "PeekServer(url=$url)"
}

/**
 * What the docket's totals line is built from (brief ind-2b, spec 5): one read of the whole session
 * tree when the card opened, or the row's own pair when that read came back null. [subagents] is
 * how many subagents were running under the root at the open; the tree read counts tokens, never
 * children, so it is the row's own count (0 for a run that has finished, and then the line leaves
 * the part out).
 */
data class PeekTotals(
    val rootId: String,
    val tokensTotal: Long?,
    val costUsd: Double?,
    val subagents: Int = 0,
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
    val saidSignal: SessionSignal = SessionSignal.None,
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
    /** The address and password the last data in this card was read from (note 3); null before it. */
    val server: PeekServer? = null,
    /**
     * The tree's tokens and cost, read once when the card opened (brief ind-2b, spec 5); null until
     * that read lands, and when it leaves nothing to say.
     */
    val totals: PeekTotals? = null,
)

/** One message reduced to what a peek reads: its type and its parts. */
data class PeekMessage(val type: String = "", val parts: List<PeekPart> = emptyList())

/** One part of a message. Only `text` parts are shown; every other type is skipped. */
data class PeekPart(val type: String = "", val text: String = "")

/**
 * The docket's one totals line (brief ind-2b, spec 5), shaped from values alone:
 * `<tokens> tokens · <cost> · with <n> subagents` (one `subagent` at one). Each part stands only
 * when it is known — no
 * tokens, no tokens part; a cost of zero or unknown, no cost; fewer than one subagent, no
 * subagents — and nothing known at all is no line (the empty string).
 */
object PeekTotalsText {
    fun line(totals: PeekTotals?): String {
        if (totals == null) return ""
        val parts = ArrayList<String>(3)
        tokens(totals.tokensTotal)?.let { parts += "$it tokens" }
        cost(totals.costUsd)?.let { parts += it }
        if (totals.subagents >= 1) {
            val one = totals.subagents == 1
            parts += "with ${totals.subagents} ${if (one) "subagent" else "subagents"}"
        }
        return parts.joinToString(" · ")
    }

    /**
     * `850` under a thousand, one decimal in the thousands (`4.2k`), whole thousands under a
     * million (`412k`), then one decimal in millions (`1.3M`). The value is rounded to its band's
     * precision before the band is chosen (brief ind-2c note 6), so 9 950 is `10k` and never
     * `10.0k`, and 999 950 is `1.0M` and never `1000k`. Null for an unknown or absurd count.
     */
    fun tokens(count: Long?): String? {
        if (count == null || count < 0L) return null
        if (count < 1_000L) return count.toString()
        if (count < 1_000_000L) {
            val thousands = count / 1_000.0
            // Under 9.95 a tenth still tells the truth; from there the count is whole thousands.
            if (thousands < 9.95) return decimal(thousands, 1) + "k"
            val whole = thousands.roundToLong()
            // 999 500 and up round to 1 000k, which is the millions band, not a four-digit "k".
            if (whole < 1_000L) return "${whole}k"
            return decimal(count / 1_000_000.0, 1) + "M"
        }
        return decimal(count / 1_000_000.0, 1) + "M"
    }

    /** `$3.20`, or `<$0.01` for a cost too small for two decimals. Null at zero or unknown. */
    fun cost(usd: Double?): String? = when {
        usd == null || !usd.isFinite() || usd <= 0.0 -> null
        usd < 0.01 -> "<$0.01"
        else -> "$" + decimal(usd, 2)
    }

    /** A plain decimal point, whatever the phone's locale: a price reads the same everywhere. */
    private fun decimal(value: Double, places: Int): String =
        String.format(Locale.US, "%.${places}f", value)
}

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

    /** A long report value is capped here, with the same ellipsis. */
    const val MAX_SAID_MARKDOWN_CHARS = 4000

    /** A finished row's one-line said text is capped here, ellipsis included (brief f2a). */
    const val MAX_SAID_LINE_CHARS = 140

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

    fun lastSaidSignal(messages: List<PeekMessage>): SessionSignal {
        val assistants = messages.filter { it.type.equals("assistant", ignoreCase = true) }
        if (assistants.isEmpty()) return SessionSignal.None
        val newest = assistants.first().parts.asSequence()
            .filter { it.type.equals("text", ignoreCase = true) }
            .joinToString("\n") { it.text }
        val firstSignal = SessionProtocol.parse(newest)
        if (firstSignal != SessionSignal.None) return firstSignal
        // If the newest assistant turn is a short closing note, still surface an earlier Report.
        for (earlier in assistants.drop(1)) {
            val text = earlier.parts.asSequence()
                .filter { it.type.equals("text", ignoreCase = true) }
                .joinToString("\n") { it.text }
            val signal = SessionProtocol.parse(text)
            if (signal is SessionSignal.Final) return signal
        }
        return SessionSignal.None
    }

    /**
     * One clean line from a finished assistant message's joined text (brief f2a): fenced code blocks
     * are dropped whole (fences and their bodies), [plain] cleans the rest, list markers are
     * stripped, blank and heading and marker/punctuation-only lines are skipped, and the first
     * sentence containing a letter is whitespace-collapsed and capped at [MAX_SAID_LINE_CHARS] with
     * an ellipsis. Null when nothing is left. Pure; never throws.
     */
    fun oneLine(text: String): String? {
        if (text.isBlank()) return null
        val kept = ArrayList<String>()
        var fenceMarker = '\u0000'
        var fenceWidth = 0
        for (raw in text.lineSequence()) {
            val trimmed = raw.trim()
            val run = fenceRun(raw)
            if (run != null) {
                if (fenceMarker == '\u0000') {
                    fenceMarker = run.marker
                    fenceWidth = run.width
                    continue
                }
                if (run.marker == fenceMarker && run.width >= fenceWidth && run.bare) {
                    fenceMarker = '\u0000'
                    fenceWidth = 0
                    continue
                }
            }
            if (fenceMarker != '\u0000') continue
            if (trimmed.isEmpty()) continue
            if (HEADING_LINE.matches(trimmed)) continue
            if (trimmed.none { it.isLetter() }) continue
            kept += raw
        }
        if (kept.isEmpty()) return null
        val cleaned = plain(kept.joinToString("\n"))
        for (line in cleaned.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (HEADING_LINE.matches(trimmed)) continue
            val body = trimmed.replaceFirst(LIST_MARKER, "").trim()
            if (body.isEmpty() || body.none { it.isLetter() }) continue
            val sentence = firstSentence(body) ?: continue
            val collapsed = sentence.replace(WHITESPACE, " ").trim()
            if (collapsed.isEmpty()) continue
            return clip(collapsed, MAX_SAID_LINE_CHARS)
        }
        return null
    }

    /** One fenced-code marker line: its character, run width, and whether nothing follows the run. */
    private data class FenceRun(val marker: Char, val width: Int, val bare: Boolean)

    /**
     * The fence run a line opens with, after blockquote and list prefixes (`> `, `- `, `1. `) and
     * indentation, for ``` or ~~~ runs of three or more.
     */
    private fun fenceRun(line: String): FenceRun? {
        var rest = line.trimStart()
        while (true) {
            if (rest.startsWith(">")) {
                rest = rest.substring(1).trimStart()
                continue
            }
            val list = LIST_MARKER.find(rest)
            if (list != null) {
                rest = rest.substring(list.range.last + 1).trimStart()
                continue
            }
            break
        }
        val marker = rest.firstOrNull() ?: return null
        if (marker != '`' && marker != '~') return null
        var width = 0
        while (width < rest.length && rest[width] == marker) width++
        if (width < 3) return null
        return FenceRun(marker, width, rest.substring(width).trim().isEmpty())
    }

    /** The first sentence in [line] (ends at .!? followed by space or end, or the line end) with a letter. */
    private fun firstSentence(line: String): String? {
        var start = 0
        var at = 0
        while (at < line.length) {
            val ch = line[at]
            val ends = ch == '.' || ch == '!' || ch == '?'
            if (ends && (at + 1 == line.length || line[at + 1].isWhitespace())) {
                val candidate = line.substring(start, at + 1).trim()
                if (candidate.any { it.isLetter() }) return candidate
                start = at + 1
            }
            at++
        }
        if (start < line.length) {
            val rest = line.substring(start).trim()
            if (rest.any { it.isLetter() }) return rest
        }
        return null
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
    private val HEADING_LINE = Regex("^#{1,6}(?:[ \\t].*)?$")
    private val LIST_MARKER = Regex("^(?:[-*+•·]|\\d+[.)])\\s+")
    private val WHITESPACE = Regex("\\s+")
}

/** An ask's capped text: what the card draws, and whether a "… more in OpenCode" line follows. */
data class PeekTextChunk(val text: String, val more: Boolean)
