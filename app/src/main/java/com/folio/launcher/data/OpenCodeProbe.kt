package com.folio.launcher.data

import com.folio.launcher.data.OpenCodeClient.AuthFailure
import com.folio.launcher.data.OpenCodeClient.Companion.LAST_ASSISTANT
import com.folio.launcher.data.OpenCodeClient.Companion.MAX_BODY_BYTES
import com.folio.launcher.data.OpenCodeClient.Companion.SAID_CANDIDATES_MAX
import com.folio.launcher.data.OpenCodeClient.Companion.SAID_READS_MAX
import com.folio.launcher.data.OpenCodeClient.Companion.SAID_RETRY_MAX
import com.folio.launcher.data.OpenCodeClient.Companion.TODO_BODY_BYTES
import com.folio.launcher.data.OpenCodeClient.Companion.TODO_FIRST_LIMIT
import com.folio.launcher.data.OpenCodeClient.Companion.TODO_LARGE_LIMIT
import com.folio.launcher.data.OpenCodeClient.Companion.TODO_MESSAGES
import com.folio.launcher.data.OpenCodeClient.Companion.TODO_READS_MAX
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * What one session is asking, as the probe needs it (brief sh-1, behaviour 5): the form first
 * (a question), else the permission. Unreadable JSON is no ask, exactly as the old
 * is-there-one read was. Nothing here keeps a resource, a command or a message.
 */
internal fun askOf(sessionId: String, form: WireReply, permission: WireReply): AskSummary? =
    form.formAsk(sessionId) ?: permission.permissionAsk()

internal fun WireReply.formAsk(sessionId: String): AskSummary? = when (this) {
    is WireReply.Body -> runCatching { parseFormAsk(text, sessionId) }.getOrNull()
    else -> null
}

internal fun WireReply.permissionAsk(): AskSummary? = when (this) {
    is WireReply.Body -> runCatching { parsePermissionAsk(text) }.getOrNull()
    else -> null
}

/**
 * One question form's headline and count: the first shown question's header, else the form's
 * own title; the number of shown (not hidden) questions. Its metadata names the tool part that
 * raised it, whose `time.created` is the ask's own timestamp (amendment 1).
 */
internal fun parseFormAsk(body: String, sessionId: String): AskSummary? {
    val form = rowsOf(body).firstOrNull() as? JsonObject ?: return null
    val fields = (form["fields"] as? JsonArray).orEmpty()
        .mapNotNull { it as? JsonObject }
        .filterNot { it.bool("hidden") }
    // Brief sh-1f note 5a: the first question's own header, else the form's title. A field with
    // only a key (`q0`) is not a headline.
    val header = fields.firstOrNull()?.string("title")?.trim()?.takeIf { it.isNotEmpty() }
    val headline = header ?: form.string("title")
    val toolPart = (form["metadata"] as? JsonObject)
        ?.get("tool")
        ?.let { it as? JsonObject }
    val tool = toolPart?.strictString("id")?.takeIf { it.isNotEmpty() }?.let { partId ->
        ToolRef(messageId = toolPart.strictString("messageID").orEmpty(), partId = partId)
    }
    val quick = runCatching { quickAnswerOf(parseForms(body, sessionId).firstOrNull()) }.getOrNull()
    return AskSummary(
        kind = AskKind.Question,
        headline = capHeadline(headline),
        askId = form.strictString("id").orEmpty(),
        count = fields.size,
        tool = tool,
        quickAnswer = quick,
    )
}

/**
 * Derives a safe one-swipe answer only for a single-field, fully-answerable Boolean or
 * closed-choice Text question. Multi-question forms, free-text fields and permissions return null.
 */
internal fun quickAnswerOf(ask: PeekAsk?): QuickAnswer? {
    if (ask == null || ask.kind != PeekAskKind.Question) return null
    val display = ask.display()
    if (!display.answerable || display.fields.size != 1) return null
    val field = display.fields.first().field
    val fingerprint = PeekFingerprint.of(display)
    return when {
        field.type == PeekFieldType.Boolean -> QuickAnswer(
            askId = display.id,
            fingerprint = fingerprint,
            fieldKey = field.key,
            primaryLabel = "Yes",
            primaryBool = true,
            declineLabel = "No",
            declineBool = false,
        )
        field.type == PeekFieldType.Text && field.options.isNotEmpty() && !field.custom -> {
            val first = field.options.first()
            QuickAnswer(
                askId = display.id,
                fingerprint = fingerprint,
                fieldKey = field.key,
                primaryLabel = first.label.take(28),
                primaryText = first.value,
            )
        }
        else -> null
    }
}

/** The permission's action alone: never its resources or message (brief sh-1, behaviour 5). */
internal fun parsePermissionAsk(body: String): AskSummary? {
    val request = rowsOf(body).firstOrNull() as? JsonObject ?: return null
    return AskSummary(
        kind = AskKind.Permission,
        headline = capHeadline(request.string("action")),
        askId = request.strictString("id").orEmpty(),
        count = 0,
    )
}

/**
 * The tool part's `time.created` from the session's newest assistant message, or null (brief
 * sh-1 amendment 1, sh-1f notes 1 and 4): one GET, never a page, beside the probes and under
 * the same gate. A 401 here is a 401 like any other, so the read stops as it does elsewhere.
 */
internal suspend fun OpenCodeClient.toolCreated(sessionId: String, tool: ToolRef, gate: Semaphore): Long? {
    val reply = gate.withPermit { get("/api/session/$sessionId/message?$LAST_ASSISTANT", "message") }
    return when (reply) {
        is WireReply.Body -> runCatching { toolPartCreated(reply.text, tool) }.getOrNull()
        WireReply.Unauthorized -> throw AuthFailure()
        else -> null
    }
}

/**
 * The said-line reads one probe pass owes (brief f2a): the newest [SAID_CANDIDATES_MAX] finished,
 * unread roots (never one still working or waiting, [workingRoots]) whose finish time is inside
 * [SessionRules.UNREAD_WINDOW_MS], each with no settled
 * cache entry yet, at most [SAID_READS_MAX] GETs this pass, under the same [gate] and the normal
 * body cap. A failed GET is tried on at most [SAID_RETRY_MAX] later passes, then settles as
 * "nothing"; a landed read settles at once, a line or nothing (so an empty message never loops).
 * These reads are quiet: a failure never marks the link failed or changes the back-off.
 */
internal suspend fun OpenCodeClient.readSaidLines(
    rows: Map<String, SessionRow>,
    workingRoots: Set<String>,
    seen: Map<String, Long>,
    baselineMs: Long,
    nowMs: Long,
    gate: Semaphore,
): Map<SaidKey, SaidEntry> {
    val newest = finishedUnread(rows, workingRoots, seen, baselineMs, nowMs).take(SAID_CANDIDATES_MAX)
    val due = newest.filter { saidCache[it]?.settled != true }.take(SAID_READS_MAX)
    if (due.isEmpty()) return emptyMap()
    val results = coroutineScope {
        due.map { key -> async { key to saidLineRead(key.rootId, gate) } }.awaitAll()
    }
    val out = HashMap<SaidKey, SaidEntry>()
    for ((key, outcome) in results) {
        val previous = saidCache[key]
        out[key] = when (outcome) {
            is SaidOutcome.Found -> SaidEntry(line = outcome.line, settled = true)
            SaidOutcome.Failed -> {
                val failures = (previous?.failures ?: 0) + 1
                SaidEntry(line = null, failures = failures, settled = failures > SAID_RETRY_MAX)
            }
        }
    }
    return out
}

/**
 * Finished, unread root runs in this read, newest finished first: the same unread test as
 * [SessionRules.visibleRow] (baseline known, finished at/after it, not seen here and not viewed
 * on the server since it finished), and only inside the unread window.
 */
private fun finishedUnread(
    rows: Map<String, SessionRow>,
    workingRoots: Set<String>,
    seen: Map<String, Long>,
    baselineMs: Long,
    nowMs: Long,
): List<SaidKey> {
    if (baselineMs <= 0L) return emptyList()
    return rows.values
        .asSequence()
        .mapNotNull { row ->
            if (row.parentId != null || row.id in workingRoots) return@mapNotNull null
            if ((row.archivedMs ?: 0L) > 0L) return@mapNotNull null
            val finished = row.idleMs ?: return@mapNotNull null
            if (row.outcome !in FINISHED_OUTCOMES) return@mapNotNull null
            if (SessionRules.ageMs(nowMs, finished) > SessionRules.UNREAD_WINDOW_MS) return@mapNotNull null
            if (finished < baselineMs) return@mapNotNull null
            if (seen[row.id] == finished) return@mapNotNull null
            if (row.viewedMs?.let { it >= finished } == true) return@mapNotNull null
            SaidKey(row.id, finished)
        }
        .sortedWith(compareByDescending<SaidKey> { it.finishedMs }.thenBy { it.rootId })
        .toList()
}

private suspend fun OpenCodeClient.saidLineRead(rootId: String, gate: Semaphore): SaidOutcome {
    val reply = gate.withPermit { getQuiet("/api/session/$rootId/message?$LAST_ASSISTANT", "message") }
    return when (reply) {
        is WireReply.Body -> {
            val messages = runCatching { parseMessages(reply.text) }.getOrNull()
                ?: return SaidOutcome.Failed
            SaidOutcome.Found(saidLineOf(messages))
        }
        // Any non-answer, 401 included, is just a failed GET here: quiet, no link change.
        else -> SaidOutcome.Failed
    }
}

/** The newest assistant message's text parts joined, shaped to one clean line (null when nothing). */
internal fun saidLineOf(messages: List<PeekMessage>): String? {
    val newest = messages.firstOrNull { it.type.equals("assistant", ignoreCase = true) } ?: return null
    val joined = newest.parts
        .asSequence()
        .filter { it.type.equals("text", ignoreCase = true) }
        .joinToString("\n\n") { it.text.take(PeekText.MAX_PART_CHARS) }
    return PeekText.oneLine(joined)
}

private val FINISHED_OUTCOMES = setOf("failed", "succeeded", "interrupted")

/** A finished run's cached said-line state: the line (null = nothing), failures so far, and settled. */
internal data class SaidEntry(
    val line: String?,
    val failures: Int = 0,
    val settled: Boolean = false,
)

internal sealed interface SaidOutcome {
    data class Found(val line: String?) : SaidOutcome
    data object Failed : SaidOutcome
}

internal fun toolPartCreated(body: String, tool: ToolRef): Long? {
    for (element in rowsOf(body)) {
        val message = element as? JsonObject ?: continue
        if (message.string("type") != "assistant") continue
        if (tool.messageId.isNotEmpty() && message.strictString("id") != tool.messageId) continue
        for (part in (message["content"] as? JsonArray).orEmpty()) {
            val toolPart = part as? JsonObject ?: continue
            if (toolPart.string("type") != "tool") continue
            if (toolPart.strictString("id") != tool.partId) continue
            val created = ((toolPart["time"] as? JsonObject)?.get("created") as? JsonPrimitive)
                ?.longOrNull
            if (created != null && created > 0L) return created
        }
    }
    return null
}

/**
 * The todo reads one pass owes (brief ind-1): the running [roots] whose `time.updated` moved
 * since their last todo read, from [rows] this tick, at most [TODO_READS_MAX], starting where
 * the last pass stopped so a busy tree can't starve a quiet one. Runs beside the probes, under
 * the same [gate]. Each id maps to what to keep for it; a root with no row or no time is left
 * for a later pass.
 */
internal suspend fun OpenCodeClient.readTodos(
    roots: List<String>,
    rows: Map<String, SessionRow>,
    gate: Semaphore,
): Map<String, RunningInsight> {
    val stale = roots.filter { id ->
        val updated = rows[id]?.updatedMs ?: return@filter false
        updated > 0L && todoCache[id]?.updatedMs != updated
    }
    if (stale.isEmpty()) return emptyMap()
    val size = stale.size
    val from = ((todoCursor % size) + size) % size
    val picks = (0 until minOf(TODO_READS_MAX, size)).map { stale[(from + it) % size] }
    todoCursor = (from + picks.size) % size
    val results = coroutineScope {
        picks.map { id -> async { id to readTodoProgress(id, gate) } }.awaitAll()
    }
    // Only a landed answer is cached; a cap hit or a read failure stays cold so the next due
    // probe tick tries again (brief ind-1b note 4).
    val out = HashMap<String, RunningInsight>()
    for ((id, outcome) in results) {
        if (outcome is TodoOutcome.Found) {
            out[id] = RunningInsight(rows.getValue(id).updatedMs, outcome.progress, outcome.activity)
        }
    }
    return out
}

internal suspend fun OpenCodeClient.readTodoProgress(sessionId: String, gate: Semaphore): TodoOutcome {
    var activity: String? = null
    val first = todoPage(sessionId, TODO_FIRST_LIMIT, MAX_BODY_BYTES, gate)
    when (first) {
        is WireReply.Unauthorized -> throw AuthFailure()
        is WireReply.Body -> {
            activity = runCatching { newestActivity(first.text) }.getOrNull()
            val part = runCatching { newestTodowrite(first.text) }.getOrNull()
            if (part != null) {
                return TodoOutcome.Found(runCatching { todoProgressOf(part) }.getOrNull(), activity)
            }
        }
        // A 5-message page exceeding 1 MiB falls through to the 4 MiB page instead of failing.
        WireReply.TooLarge -> Unit
        else -> return TodoOutcome.Retry
    }
    val second = todoPage(sessionId, TODO_LARGE_LIMIT, TODO_BODY_BYTES, gate)
    return when (second) {
        is WireReply.Unauthorized -> throw AuthFailure()
        is WireReply.Body -> {
            if (activity == null) activity = runCatching { newestActivity(second.text) }.getOrNull()
            val parsed = runCatching { newestTodowrite(second.text) }
            if (parsed.isFailure) return TodoOutcome.Retry
            val part = parsed.getOrNull() ?: return TodoOutcome.Found(null, activity)
            TodoOutcome.Found(runCatching { todoProgressOf(part) }.getOrNull(), activity)
        }
        else -> TodoOutcome.Retry
    }
}

/**
 * Derives a short human-readable live activity label ("running command", "editing files",
 * "thinking", …) from the newest assistant message in a newest-first page. Zero extra GETs.
 */
internal fun newestActivity(body: String): String? {
    val newest = rowsOf(body)
        .asSequence()
        .mapNotNull { it as? JsonObject }
        .firstOrNull { it.string("type") == "assistant" }
        ?: return null
    val parts = (newest["content"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    // Parts inside one message run oldest to newest: inspect from the tail backwards.
    for (part in parts.asReversed()) {
        when (part.string("type")) {
            "tool" -> {
                val name = part.string("name")?.lowercase().orEmpty()
                if (name.isEmpty() || name == "todowrite") continue
                return activityLabel(name)
            }
            "reasoning" -> return "thinking"
            "text" -> if (part.string("text")?.isNotBlank() == true) return "writing"
        }
    }
    return null
}

internal fun activityLabel(toolName: String): String = when {
    toolName in setOf("bash", "shell", "run_command", "terminal") -> "running command"
    toolName in setOf("edit", "write", "patch", "multiedit", "apply_patch", "edit_file", "write_file") -> "editing files"
    toolName in setOf("read", "view", "read_file", "list", "ls", "list_dir") -> "reading code"
    toolName in setOf("grep", "glob", "search", "find", "find_by_name", "grep_search") -> "searching code"
    toolName in setOf("task", "subagent", "agent", "invoke_subagent") -> "running subagent"
    toolName in setOf("webfetch", "websearch", "search_web", "web_search") -> "searching web"
    else -> {
        val clean = toolName.substringAfterLast('_').substringAfterLast('.').replace('-', ' ').trim()
        if (clean.isEmpty()) "working" else "using ${clean.take(14)}"
    }
}

internal suspend fun OpenCodeClient.todoPage(sessionId: String, limit: Int, maxBytes: Int, gate: Semaphore): WireReply =
    gate.withPermit { get("/api/session/$sessionId/message?$TODO_MESSAGES&limit=$limit", "message", maxBytes) }

/**
 * The newest completed `todowrite` tool part in a newest-first message page (brief ind-1b note
 * 2): ordering applies between messages, not inside one, where parts run oldest to newest — so
 * the part is chosen by its own time (`time.completed`, then `ran`, then `created`; the state's
 * time is the fallback), with its position in the page as the tie-break. Null when the page has
 * none.
 */
internal fun newestTodowrite(body: String): JsonObject? {
    var best: JsonObject? = null
    var bestTime = Long.MIN_VALUE
    var bestMessage = Long.MAX_VALUE
    var bestOrder = -1L
    var messageAt = 0L
    for (element in rowsOf(body)) {
        val messageIndex = messageAt++
        val message = element as? JsonObject ?: continue
        if (message.string("type") != "assistant") continue
        var partAt = 0L
        for (part in (message["content"] as? JsonArray).orEmpty()) {
            val order = partAt++
            val tool = part as? JsonObject ?: continue
            if (tool.string("type") != "tool") continue
            if (tool.string("name") != "todowrite") continue
            val state = tool["state"] as? JsonObject ?: continue
            if (state.string("status") != "completed") continue
            val time = toolTimeMs(tool, state) ?: Long.MIN_VALUE
            // Time decides across messages; without one, the newest message (lowest index)
            // wins, then the later part inside it — parts run oldest to newest (note 2).
            val better = best == null || time > bestTime ||
                (time == bestTime && (messageIndex < bestMessage ||
                    (messageIndex == bestMessage && order > bestOrder)))
            if (better) {
                best = tool
                bestTime = time
                bestMessage = messageIndex
                bestOrder = order
            }
        }
    }
    return best
}

/** A tool part's own time: its `time.completed`/`ran`/`created`, else its state's time. */
internal fun toolTimeMs(tool: JsonObject, state: JsonObject): Long? {
    val partTime = tool["time"] as? JsonObject
    val fromPart = listOf("completed", "ran", "created").firstNotNullOfOrNull { key ->
        (partTime?.get(key) as? JsonPrimitive)?.longOrNull
    }
    if (fromPart != null) return fromPart
    val stateTime = state["time"] as? JsonObject
    return listOf("end", "completed", "created").firstNotNullOfOrNull { key ->
        (stateTime?.get(key) as? JsonPrimitive)?.longOrNull
    }
}

/**
 * One completed `todowrite`'s progress (brief ind-1, ind-1b note 3): [TodoProgress.done] counts
 * `completed`, [TodoProgress.total] counts every status but `cancelled`. A malformed newest call
 * — a `todos` that isn't an array, an element that isn't an object or has no known status — is
 * null for the session, never an older list; an empty or all-cancelled list (total 0) is null
 * too. Nothing here throws.
 */
internal fun todoProgressOf(tool: JsonObject): TodoProgress? {
    val state = tool["state"] as? JsonObject ?: return null
    val input = state["input"] as? JsonObject ?: return null
    val list = input["todos"] as? JsonArray ?: return null
    var done = 0
    var total = 0
    for (row in list) {
        val todo = row as? JsonObject ?: return null
        val status = todo.string("status") ?: return null
        when (status) {
            "pending", "in_progress", "completed" -> {
                total++
                if (status == "completed") done++
            }
            "cancelled" -> Unit
            else -> return null
        }
    }
    if (total == 0) return null
    return TodoProgress(done, total)
}

/** What a running-insight read settled: todo progress + live activity, or retry. */
internal sealed interface TodoOutcome {
    data class Found(val progress: TodoProgress?, val activity: String?) : TodoOutcome
    data object Retry : TodoOutcome
}

/**
 * The asking session's own updatedMs as this read saw it (brief sh-1f note 2): the id the ask
 * sits on, never the root's — the root's is only the ask's when the ask is on the root. 0 when
 * that row isn't in this read, and then [sessionUpdated] may still find it.
 */
internal fun rowUpdated(id: String, rows: Map<String, SessionRow>): Long =
    rows[id]?.updatedMs?.takeIf { it > 0L } ?: 0L

/**
 * One `GET /api/session/<id>` for an asking session with no row in this read (brief sh-1g note
 * A): its own updated time, under the gate, once per ask. A 401 stops the read as any other
 * does; a failure or a row with no time leaves it unknown, and then the ticket shows no timer.
 */
internal suspend fun OpenCodeClient.sessionUpdated(id: String, gate: Semaphore): Long? {
    val reply = gate.withPermit { get("/api/session/$id", "session") }
    return when (reply) {
        is WireReply.Body -> runCatching { parseSession(reply.text)?.toRow() }.getOrNull()
            ?.updatedMs?.takeIf { it > 0L }
        WireReply.Unauthorized -> throw AuthFailure()
        else -> null
    }
}

/** A headline is one line of at most [SessionRules.ASK_HEADLINE_MAX] characters. */
internal fun capHeadline(text: String?): String? {
    val trimmed = text?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    if (trimmed.length <= SessionRules.ASK_HEADLINE_MAX) return trimmed
    return trimmed.take(SessionRules.ASK_HEADLINE_MAX).trimEnd()
}

/** One ask as the probe read it: its kind, one-line headline, id and shown-question count. */
internal data class AskSummary(
    val kind: AskKind,
    val headline: String?,
    val askId: String,
    val count: Int,
    val tool: ToolRef? = null,
    val quickAnswer: QuickAnswer? = null,
)

/** The tool part a question form's metadata names: its message, and the part itself. */
internal data class ToolRef(val messageId: String, val partId: String)
