package com.folio.launcher.data

import com.folio.launcher.data.OpenCodeClient.Companion.json
import com.folio.launcher.data.OpenCodeClient.ReadFailure
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** A field carrying any of these is a rule Opagent won't check: read-only, not answered. */
internal val CONSTRAINTS = listOf("format", "pattern", "minLength", "maxLength", "minItems", "maxItems", "minimum", "maximum")

/** The card draws a few fields, whole; a form with more is cut here rather than at the layout. */
internal const val MAX_PEEK_FIELDS = 12

internal fun parseSession(body: String): SessionDto? = try {
    json.decodeFromString<SessionResponse>(body).data
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null
}

/** One bad row (an explicit null, a wrong type) is dropped; the rest of the list is kept. */
internal fun parseSessions(body: String): List<SessionDto> = parseSessionRows(rowsOf(body))

internal fun parseSessionRows(rows: List<JsonElement>): List<SessionDto> =
    rows.mapNotNull { row ->
        runCatching { json.decodeFromString<SessionDto>(row.toString()) }
            .getOrNull()
            ?.takeIf { it.id.isNotEmpty() }
    }

/** As [parseSessions]: a job that doesn't decode is dropped, the others are read. */
internal fun parseJobs(body: String): List<JobDto> =
    rowsOf(body).mapNotNull { row -> runCatching { json.decodeFromString<JobDto>(row.toString()) }.getOrNull() }

/**
 * A peek's three reads, element by element (brief folio-7-fix note 3): a part whose text is an
 * object, options given as plain strings, resources given as objects — none of them drops the
 * row. A value that isn't a string is read by `path`/`label`/`value`/`text` when it has one,
 * else that element is skipped and the rest of the row is kept. Nothing here throws.
 */
internal fun parseMessages(body: String): List<PeekMessage> = parseMessageRows(rowsOf(body))

internal fun parseMessageRows(rows: List<JsonElement>): List<PeekMessage> =
    rows.mapNotNull { row ->
        val message = row as? JsonObject ?: return@mapNotNull null
        val parts = (message["content"] as? JsonArray).orEmpty().mapNotNull { element ->
            val part = element as? JsonObject ?: return@mapNotNull null
            PeekPart(type = part.string("type").orEmpty(), text = part["text"].peekText().orEmpty())
        }
        PeekMessage(message.string("type").orEmpty(), parts)
    }

/**
 * One question form (briefs folio-8, folio-8-fix notes 9/11 and folio-8b notes 6/9): what the
 * card shows, and whether it can be answered. A row is drawn whatever its id, so a form 2.5.6
 * showed is still shown. Hidden fields are removed BEFORE the field cap, so a run of them can't
 * push a visible field off the card. A form with a hidden or over-cap field, a non-object field,
 * or any shape the card can't answer faithfully marks the ask not intact: its text shows, its
 * controls don't.
 */
internal fun parseForms(body: String, sessionId: String): List<PeekAsk> =
    rowsOf(body).mapNotNull { row ->
        val form = row as? JsonObject ?: return@mapNotNull null
        val id = form.string("id").orEmpty()
        val rowsElement = form["fields"]
        var intact = rowsElement == null || rowsElement is JsonNull || rowsElement is JsonArray
        val rows = (rowsElement as? JsonArray).orEmpty()
        val visible = ArrayList<JsonObject>(rows.size)
        for (element in rows) {
            val field = element as? JsonObject
            when {
                field == null -> intact = false
                // Hidden fields are never shown (2.5.6's rule) and don't count against the cap.
                field.bool("hidden") -> intact = false
                else -> visible += field
            }
        }
        if (visible.size > MAX_PEEK_FIELDS) intact = false
        val fields = visible.take(MAX_PEEK_FIELDS).map { it.toPeekField() }
        PeekAsk(
            kind = PeekAskKind.Question,
            title = form.string("title")?.trim().orEmpty().ifEmpty { "Question" },
            fields = fields,
            id = id,
            sessionId = form.string("sessionID").orEmpty().ifEmpty { sessionId },
            intact = intact,
        )
    }

/**
 * One pending permission (briefs folio-8b note 5 and folio-8c note 2): the action, every
 * resource and the message exactly as the card shows them, and whether the request arrived
 * whole. `resources` is required to be an array; missing, JSON null or any other shape is a
 * loss, while an empty array is a request that really has none. A resource that isn't a plain
 * string, a missing action and a non-string message are shown as far as they can be but mark
 * the ask not intact, so it can be denied (its id is there) and never approved blind. The
 * action and message are kept untrimmed, so what is displayed is what is hashed.
 */
internal fun parsePermissions(body: String, sessionId: String): List<PeekAsk> =
    rowsOf(body).mapNotNull { row ->
        val permission = row as? JsonObject ?: return@mapNotNull null
        val id = permission.string("id").orEmpty()
        var intact = true
        // Show the action as far as it can be read, but only a plain string may be approved.
        val actionStrict = permission.strictString("action")
        val action = actionStrict ?: permission.string("action").orEmpty()
        if (actionStrict.isNullOrEmpty()) intact = false
        val resources = ArrayList<String>()
        when (val resourcesElement = permission["resources"]) {
            // The spec requires resources; only an array (empty or not) is whole.
            null, is JsonNull -> intact = false
            is JsonArray -> for (element in resourcesElement) {
                if (element is JsonPrimitive && element.isString) {
                    val text = element.content
                    if (text.isNotBlank()) resources += text else intact = false
                } else {
                    // Anything but a plain string is a loss; show what can still be read.
                    intact = false
                    element.peekText()?.let { resources += it }
                }
            }
            else -> {
                intact = false
                (resourcesElement as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
                    ?.takeIf { it.isNotBlank() }?.let { resources += it }
            }
        }
        val message = when (val messageElement = permission["message"]) {
            null, is JsonNull -> ""
            is JsonPrimitive -> {
                if (!messageElement.isString) intact = false
                messageElement.content
            }
            else -> {
                intact = false
                messageElement.peekText().orEmpty()
            }
        }
        PeekAsk(
            kind = PeekAskKind.Permission,
            title = action.ifEmpty { "Permission" },
            resources = resources,
            message = message,
            id = id,
            sessionId = permission.string("sessionID").orEmpty().ifEmpty { sessionId },
            intact = intact,
        )
    }

/**
 * One question field, shown as 2.5.6 showed it and marked [PeekField.supported] only when it is
 * one of the three shapes the card answers (folio-8-fix note 7, folio-8b note 6, folio-8g): a
 * string (options, `custom` or free text), a multiselect with valid options, or a boolean.
 * `when` or `options` present but not an array, a `type` that isn't a string, a `key` that isn't
 * a non-empty string, a `required` that isn't a JSON boolean, a malformed option,
 * `format`/`pattern`, any min/max constraint, or a numeric or external field makes it
 * unsupported. Absent means the key is missing or JSON null.
 */
internal fun JsonObject.toPeekField(): PeekField {
    val key = strictString("key").orEmpty()
    val title = string("title")?.trim().orEmpty().ifEmpty { key }
    val description = string("description")?.trim().orEmpty()
    // The raw tri-state (folio-8g): JSON true -> true, false -> false, absent/null -> null.
    // Anything present but not a JSON boolean is a malformed shape, so the form is read-only.
    val requiredElement = this["required"]
    val requiredPresent = requiredElement != null && requiredElement !is JsonNull
    val required = (requiredElement as? JsonPrimitive)
        ?.takeIf { it !is JsonNull && !it.isString }
        ?.booleanOrNull
    val requiredMalformed = requiredPresent && required == null
    val custom = bool("custom")
    val whenElement = this["when"]
    val whenPresent = whenElement != null && whenElement !is JsonNull
    val whenMalformed = whenPresent && whenElement !is JsonArray
    val conditional = whenPresent && (whenElement as? JsonArray)?.isNotEmpty() == true
    val constrained = CONSTRAINTS.any { has(it) }
    val (options, optionsValid) = optionRows(this["options"])
    val type = when (val typeElement = this["type"]) {
        null, is JsonNull -> null
        is JsonPrimitive -> if (typeElement.isString) {
            when (typeElement.content) {
                "string" -> PeekFieldType.Text
                "multiselect" -> PeekFieldType.Multiselect
                "boolean" -> PeekFieldType.Boolean
                else -> null
            }
        } else {
            null
        }
        else -> null
    }
    val supported = key.isNotEmpty() && !whenMalformed && !conditional && !constrained && !requiredMalformed &&
        optionsValid &&
        when (type) {
            // A numeric or external field, or any type not understood: shown, not answered.
            null -> false
            PeekFieldType.Text -> true
            PeekFieldType.Multiselect -> options.isNotEmpty()
            PeekFieldType.Boolean -> options.isEmpty()
        }
    return PeekField(
        key = key,
        title = title,
        description = description,
        type = type ?: PeekFieldType.Text,
        required = required,
        options = options,
        custom = custom,
        supported = supported,
    )
}

/**
 * The options as shown (folio-8b notes 6 and 9): an object's `value` byte for byte and its
 * `label`; a value with no label is shown by its value (2.5.6 did) and makes the field
 * unsupported. `options` present but not an array, a non-string value or label, or a bare
 * primitive option is unsupported too. An absent or null `options` is no options.
 */
internal fun optionRows(element: JsonElement?): Pair<List<PeekOption>, Boolean> {
    if (element == null || element is JsonNull) return emptyList<PeekOption>() to true
    val array = element as? JsonArray ?: return emptyList<PeekOption>() to false
    var valid = true
    val options = ArrayList<PeekOption>(array.size)
    for (row in array) {
        when (row) {
            is JsonObject -> {
                val valueStrict = row.strictString("value")
                val labelStrict = row.strictString("label")
                // Lenient reads are for display only: an odd shape still shows what it can.
                val value = valueStrict ?: row.string("value")
                val label = labelStrict ?: row.string("label")
                if (valueStrict.isNullOrEmpty() || labelStrict.isNullOrBlank()) valid = false
                // A value with no label is shown by its value, and the form is read-only.
                val shown = label?.takeIf { it.isNotBlank() } ?: value
                if (!shown.isNullOrBlank()) options += PeekOption(value.orEmpty(), shown)
            }
            is JsonNull -> valid = false
            is JsonPrimitive -> {
                valid = false
                if (row.content.isNotBlank()) options += PeekOption("", row.content)
            }
            else -> valid = false
        }
    }
    return options to valid
}

/** A string where a string is expected; an object by `path`, `label`, `value` or `text`; else none. */
internal fun JsonElement?.peekText(): String? = when (this) {
    is JsonPrimitive -> if (this is JsonNull) null else content.takeIf { it.isNotBlank() }
    is JsonObject -> {
        val obj: JsonObject = this
        listOf("path", "label", "value", "text").firstNotNullOfOrNull { key -> obj.string(key)?.takeIf { it.isNotBlank() } }
    }
    else -> null
}

/** A string field of a JSON object, and nothing for a null or a non-string primitive. */
internal fun JsonObject.string(key: String): String? =
    ((this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull })?.content

/** A field that is only a real JSON string: null for a number, boolean, object or JSON null. */
internal fun JsonObject.strictString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

/** A boolean field; anything else, including a string, is false. */
internal fun JsonObject.bool(key: String): Boolean =
    (this[key] as? JsonPrimitive)?.let { if (it is JsonNull) null else it.booleanOrNull } == true

/** True when the key is there and isn't JSON null. */
internal fun JsonObject.has(key: String): Boolean = this[key].let { it != null && it !is JsonNull }

internal fun rowsOf(body: String): List<JsonElement> = try {
    json.decodeFromString<RowsResponse>(body).data
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    throw ReadFailure()
}
