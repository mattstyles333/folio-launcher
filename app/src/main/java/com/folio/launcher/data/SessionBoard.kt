package com.folio.launcher.data

/**
 * The user's own OpenCode server as Opagent last saw it: not set up, being checked, a board, or why
 * there isn't one. Pure, like the rest of this file.
 */
enum class OpenCodeLink { NotSet, Checking, Ok, Unreachable, Unauthorized }

/** Why a root session is on the board. */
enum class SessionState { NeedsYou, Working, Failed, Done }

/** What a session is asking, as the board needs it: a question form, or a permission. */
enum class AskKind { Question, Permission }

/**
 * One ask the probe found waiting, kept between passes (brief sh-1, behaviour 5): what kind it is,
 * its one-line headline, when it was raised and the server's id for it. [sinceMs] is settled once,
 * at first sight, and kept while that same [askId] stays pending; it is never "now".
 */
/**
 * A safe one-gesture swipe answer for a simple single-field question form (Yes/No or first single
 * choice without free text). Permissions never carry a [QuickAnswer]: they stay hold-to-approve.
 */
data class QuickAnswer(
    val askId: String,
    val fingerprint: String,
    val fieldKey: String,
    val primaryLabel: String,
    val primaryText: String? = null,
    val primaryBool: Boolean? = null,
    val declineLabel: String? = null,
    val declineBool: Boolean? = null,
)

data class PendingAsk(
    val kind: AskKind,
    val headline: String?,
    val sinceMs: Long,
    val askId: String,
    /** The questions the form shows; 0 when unknown or when this is a permission. */
    val count: Int = 0,
    /** Live-only swipe answer for a simple single-field question; always null for permissions. */
    val quickAnswer: QuickAnswer? = null,
)

/**
 * One row: the root, the session a tap opens, and why it's there. The first five are the rail's
 * (unchanged); the rest are the sessions home's data (brief sh-1).
 */
data class BoardSession(
    val rootId: String,
    val openId: String,
    val title: String,
    val state: SessionState,
    /** When the row's state began: run start for NeedsYou/Working, run end for Failed/Done. */
    val sinceMs: Long,
    /** The project label (the directory's last segment, never a path); null when unknown. */
    val project: String? = null,
    /** Running subagents under this root. */
    val runningChildren: Int = 0,
    /** NeedsYou only: what is being asked, null when it isn't a question or permission. */
    val askKind: AskKind? = null,
    /** NeedsYou only: the question's header or the permission's action, at most 60 characters. */
    val askHeadline: String? = null,
    /** NeedsYou only, a question: how many questions the form shows; 0 when unknown. */
    val askCount: Int = 0,
    /** NeedsYou only: when the ask was raised; null until known. */
    val waitingSinceMs: Long? = null,
    /** Working: when the current run started. */
    val startedMs: Long? = null,
    /** Failed/Done: when the run finished. */
    val finishedMs: Long? = null,
    /** Finished, and neither seen on this phone nor opened elsewhere since it finished. */
    val unread: Boolean = false,
    /**
     * The server's `time.viewed`, kept for the unread rule only (brief sh-1 amendment 3): an open
     * somewhere else marks a finished session read. Not a rail or card field.
     */
    val viewedMs: Long? = null,
    /**
     * The root's own tokens (brief ind-1): input + output + reasoning + cache read + cache write,
     * children not included; null when the read didn't carry them.
     */
    val tokensTotal: Long? = null,
    /** The root's own cost in USD, children not included; null when unknown. */
    val costUsd: Double? = null,
    /** Its newest completed `todowrite`'s done count (completed statuses); null when none was read. */
    val todoDone: Int? = null,
    /** That call's total, cancelled excluded; null when none was read. */
    val todoTotal: Int? = null,
    /** Live activity label (e.g. "editing files", "running command") or short status shown on running rows. */
    val nowLine: String? = null,
    val stepLine: String? = null,
    /** Finished: one line of the newest assistant message, read once per finished run; null when none. */
    val saidLine: String? = null,
    /** Live-only quick swipe answer for a simple Yes/No or single-choice question; never persisted. */
    val quickAnswer: QuickAnswer? = null,
)

/** One finished root run: its root id and finish time, the cache key for its said line. */
data class SaidKey(val rootId: String, val finishedMs: Long)

/** One `todowrite` call's progress: [done] counts completed, [total] excludes cancelled (brief ind-1). */
data class TodoProgress(val done: Int, val total: Int)

/** A whole session tree's tokens and cost, root and children, for the detail sheet (brief ind-1). */
data class Totals(val tokensTotal: Long?, val costUsd: Double?)

/** The sessions home's three lists, complete and sorted, and their counts (brief sh-1). */
data class SessionGroups(
    val waiting: List<BoardSession> = emptyList(),
    val running: List<BoardSession> = emptyList(),
    val finished: List<BoardSession> = emptyList(),
    /** How many of [finished] are unread. */
    val unreadCount: Int = 0,
    /** The roots read came back full: there may be sessions older than this board. */
    val more: Boolean = false,
)

/** Rows in board order, and when they were read (elapsedRealtime). */
data class SessionBoard(
    val sessions: List<BoardSession>,
    val fetchedAtElapsedMs: Long,
    /**
     * Up to [SessionRules.MAX_PROJECTS] projects Ask can start a session in (brief folio-9b): the
     * roots this read landed, unarchived, newest update first, one per directory.
     */
    val projects: List<AskProject> = emptyList(),
    /** Every row of this read, before the rail's cap: what [SessionRules.groups] takes. */
    val all: List<BoardSession> = emptyList(),
    /** The roots read came back full: there may be older sessions (brief sh-1). */
    val more: Boolean = false,
) {
    /** "1 needs you · 3 working · 1 finished", or "Nothing running". */
    val summary: String get() = summaryOf(sessions)
}

/**
 * One project Ask offers: the full [directory] the create POST carries, and the chip's [label]
 * (the last segment, or "<parent>/<last>" when two projects share it).
 */
data class AskProject(val directory: String, val label: String)

/** One session as the server sent it; only the fields the board reads. Absent values are null. */
data class SessionRow(
    val id: String,
    val parentId: String? = null,
    val title: String = "",
    val directory: String = "",
    val outcome: String? = null,
    val createdMs: Long = 0L,
    val updatedMs: Long = 0L,
    val busyMs: Long? = null,
    val idleMs: Long? = null,
    val viewedMs: Long? = null,
    val archivedMs: Long? = null,
    /** Input + output + reasoning + cache read + cache write; null when the read didn't carry tokens. */
    val tokensTotal: Long? = null,
    /** The session's own cost in USD; null when the read didn't carry one. */
    val costUsd: Double? = null,
    val agent: String? = null,
)

/** A running subagent job: [childId] runs under [parentId], since [startedMs] when the server said. */
data class RunningJob(val parentId: String, val childId: String, val startedMs: Long? = null)

/** One probe pass's picks, and the two cursors to carry into the next one (brief sh-1, behaviour 6). */
data class ProbePlan(
    val ids: List<String>,
    val pendingCursor: Int,
    val candidateCursor: Int,
)

/**
 * The board from values alone: no Android, no network, no clock. Rules 1–9 are
 * `~/reports/folio-opencode-sessions-contract-2026-11-29.md` §2; the sessions home's groups,
 * probe fairness and windows are brief sh-1 and its amendment.
 */
object SessionRules {
    const val MAX_ROWS = 8
    const val MAX_HOPS = 6
    const val MAX_PROJECTS = 4

    /** The rail's own Done window: a finished row fades off the rail after this (rule 5). */
    const val DONE_WINDOW_MS = 30L * 60 * 1000

    /** A failed row stays on the rail this long, unless it was read elsewhere (rule 5). */
    const val FAILED_WINDOW_MS = 24L * 60 * 60 * 1000

    /** The sessions home: a read finished row stays this long (brief sh-1 amendment 4). */
    const val READ_WINDOW_MS = 2L * 60 * 60 * 1000

    /** The sessions home: an unread finished row stays this long (brief sh-1 amendment 4). */
    const val UNREAD_WINDOW_MS = 6L * 60 * 60 * 1000

    /** A seen entry is kept this long; a re-run that finishes again has a new finishedMs anyway. */
    const val SEEN_KEEP_MS = 24L * 60 * 60 * 1000

    /** A headline is a line, not a paragraph: the contract's cap (brief sh-1, behaviour 5). */
    const val ASK_HEADLINE_MAX = 60

    const val NOTHING_RUNNING = "Nothing running"

    /** One pass asks at most this many sessions, two GETs each, as the schedule always has. */
    const val PROBES_MAX = 8

    /** Of those, at least this many go to working sessions not known pending (behaviour 6). */
    const val PROBES_RESERVE = 3

    private const val OUTCOME_FAILED = "failed"
    private const val OUTCOME_SUCCEEDED = "succeeded"
    private const val OUTCOME_INTERRUPTED = "interrupted"
    private const val UNTITLED = "Untitled"
    private const val RUNNING_SIGNAL_MS = 60L * 60 * 1000

    /** The rail's and the board's shared order: state first, then the newest. */
    private val BOARD_ORDER = compareBy<BoardSession> { it.state.ordinal }.thenByDescending { it.sinceMs }

    /**
     * [rows] is every session read this tick, [parents] the resolved child → parent edge (null =
     * that id is a root; an id missing from it is unresolved), [activeIds] the ids the server calls
     * running, [jobs] the in-flight subagent jobs, [pending] the asks the probe has found, and
     * [nowMs] the wall clock for the windows. [rootsFull] is true when the roots list was read at
     * its limit. [todos] is the newest `todowrite` progress read for a running root this pass
     * (brief ind-1), keyed by root id; a root missing from it has no todo counts. [SessionBoard
     * .sessions] keeps the rail's own rules; [SessionBoard.all] is the complete list the sessions
     * home groups.
     */
    fun board(
        rows: Map<String, SessionRow>,
        activeIds: Set<String>,
        jobs: List<RunningJob>,
        parents: Map<String, String?>,
        pending: Map<String, PendingAsk>,
        nowMs: Long,
        fetchedAtElapsedMs: Long = 0L,
        rootsFull: Boolean = false,
        todos: Map<String, TodoProgress> = emptyMap(),
        activities: Map<String, String> = emptyMap(),
        /** The phone's own seen notes (rootId → finishedMs): a failed row read here leaves the rail. */
        seen: Map<String, Long> = emptyMap(),
        /** Finished rows' one-line said cache, by root id and finish time. */
        saidLines: Map<SaidKey, String?> = emptyMap(),
        /**
         * The home agent's folder (`<server default directory>/opagent-home`): rows whose
         * directory is it or inside it are dropped here, at the one place rows enter the board,
         * so they reach neither the rail, the pass, the groups, the buzz, the saved board nor Ask's
         * project chips.
         */
        excludeDirectory: String? = null,
    ): SessionBoard {
        val rows = if (excludeDirectory == null) {
            rows
        } else {
            rows.filterValues { !inDirectory(it.directory, excludeDirectory) }
        }
        // Rule 1: every active id and every running job walks up to its root. A chain with a hop
        // nobody knows, a loop, or more than MAX_HOPS is dropped, never guessed.
        val seeds = LinkedHashSet<String>()
        seeds += activeIds
        for (job in jobs) {
            seeds += job.parentId
            seeds += job.childId
        }
        val working = LinkedHashMap<String, MutableList<String>>()
        for (seed in seeds) {
            val root = rootOf(seed, parents) ?: continue
            if (root !in rows) continue
            working.getOrPut(root) { ArrayList() }.add(seed)
        }
        // The oldest running job under each root: an idle root with running children started then.
        val oldestJob = HashMap<String, Long>()
        for (job in jobs) {
            val started = job.startedMs ?: continue
            val root = rootOf(job.parentId, parents) ?: continue
            val known = oldestJob[root]
            if (known == null || started < known) oldestJob[root] = started
        }
        // Brief sh-1f note 6: the sessions under each root that are actually running — the active
        // map and the running jobs' children, never a job's parent (an idle subagent that has a
        // running grandchild is not itself running).
        val actuallyRunning = LinkedHashSet<String>()
        actuallyRunning += activeIds
        for (job in jobs) actuallyRunning += job.childId
        val runningUnder = HashMap<String, Int>()
        for (id in actuallyRunning) {
            val root = rootOf(id, parents) ?: continue
            if (root == id || root !in rows) continue
            runningUnder[root] = (runningUnder[root] ?: 0) + 1
        }

        val all = ArrayList<BoardSession>()
        val railRows = ArrayList<BoardSession>()
        for (row in rows.values) {
            if (row.parentId != null) continue
            if ((row.archivedMs ?: 0L) > 0L) continue // Rule 6: archived roots are never on the board.
            val asked = working[row.id]
            val base: BoardSession
            if (asked != null) {
                // Rules 2 and 3. Rule 6: the outcome isn't read at all while the root is working.
                val asker = asker(row.id, asked, pending)
                val state = if (asker != null) SessionState.NeedsYou else SessionState.Working
                val sinceMs = row.busyMs ?: row.updatedMs
                val selfActive = row.id in activeIds ||
                    (row.busyMs != null && (row.idleMs == null || row.busyMs > row.idleMs))
                val startedMs = if (selfActive) {
                    row.busyMs ?: row.updatedMs
                } else {
                    oldestJob[row.id] ?: row.busyMs ?: row.updatedMs
                }
                base = BoardSession(
                    rootId = row.id,
                    openId = asker?.first ?: row.id,
                    title = titleOf(row),
                    state = state,
                    sinceMs = sinceMs,
                    project = projectOf(row),
                    runningChildren = runningUnder[row.id] ?: 0,
                    askKind = asker?.second?.kind,
                    askHeadline = asker?.second?.headline,
                    askCount = asker?.second?.count ?: 0,
                    waitingSinceMs = asker?.second?.sinceMs?.takeIf { it > 0L },
                    startedMs = startedMs,
                    tokensTotal = row.tokensTotal,
                    costUsd = row.costUsd,
                    todoDone = todos[row.id]?.done,
                    todoTotal = todos[row.id]?.total,
                    nowLine = activities[row.id]?.takeIf { state == SessionState.Working },
                    quickAnswer = asker?.second?.quickAnswer,
                )
                all += base
                railRows += base
            } else {
                // Rules 4, 5 and 9: an unknown outcome is no outcome.
                val idle = row.idleMs ?: continue
                val elapsed = ageMs(nowMs, idle)
                val state = when (row.outcome) {
                    OUTCOME_FAILED -> {
                        if (elapsed > FAILED_WINDOW_MS) continue
                        SessionState.Failed
                    }
                    OUTCOME_SUCCEEDED, OUTCOME_INTERRUPTED -> {
                        // The complete list keeps a done row for the wider unread window; the rail
                        // keeps its own 30 minutes (brief sh-1 amendment 4).
                        if (elapsed > FAILED_WINDOW_MS) continue
                        SessionState.Done
                    }
                    else -> continue
                }
                base = BoardSession(
                    rootId = row.id,
                    openId = row.id,
                    title = titleOf(row),
                    state = state,
                    sinceMs = idle,
                    project = projectOf(row),
                    finishedMs = idle,
                    viewedMs = row.viewedMs,
                    tokensTotal = row.tokensTotal,
                    costUsd = row.costUsd,
                    saidLine = saidLines[SaidKey(row.id, idle)],
                )
                all += base
                val railKeeps = when (state) {
                    // Brief fp-2: read in OpenCode (viewed) or here (its docket opened) is read;
                    // filtered before the cap, so a read failure frees its place for the next row.
                    SessionState.Failed -> (row.viewedMs == null || row.viewedMs < idle) && seen[row.id] != idle
                    SessionState.Done -> elapsed <= DONE_WINDOW_MS
                    else -> true
                }
                if (railKeeps) railRows += base
            }
        }

        // Rule 7: board order, newest first inside a state, the first MAX_ROWS on the rail.
        return SessionBoard(
            sessions = railRows.sortedWith(BOARD_ORDER).take(MAX_ROWS),
            fetchedAtElapsedMs = fetchedAtElapsedMs,
            projects = projectsOf(rows),
            all = all.sortedWith(BOARD_ORDER),
            more = rootsFull,
        )
    }

    /**
     * The rail as the photo shows it (brief fp-2): [rail] less every failed row already read here,
     * with the kept line cleared from every remaining row read here or on the server.
     */
    fun railShown(rail: List<BoardSession>, seen: Map<String, Long>): List<BoardSession> {
        val shown = if (seen.isEmpty()) rail else rail.filterNot { it.state == SessionState.Failed && wasSeen(it, seen) }
        return shown.map { row ->
            if (row.saidLine != null && wasSeen(row, seen)) row.copy(saidLine = null) else row
        }
    }

    private fun wasSeen(row: BoardSession, seen: Map<String, Long>): Boolean {
        val finished = row.finishedMs ?: return false
        return seen[row.rootId] == finished || row.viewedMs?.let { it >= finished } == true
    }

    private fun visibleRow(
        row: BoardSession,
        nowMs: Long,
        seen: Map<String, Long>,
        baselineMs: Long,
    ): BoardSession? {
        if (row.state == SessionState.Working || (row.state == SessionState.NeedsYou && row.stepLine == null)) {
            return row
        }
        val finished = row.finishedMs ?: return null
        val age = ageMs(nowMs, finished)
        val read = wasSeen(row, seen)
        if (row.stepLine != null && !read && age <= FAILED_WINDOW_MS) return row
        val state = if (row.stepLine != null) SessionState.Done else row.state
        val unread = baselineMs > 0L && finished >= baselineMs && !read
        val window = when {
            state == SessionState.Failed && !read -> FAILED_WINDOW_MS
            unread -> UNREAD_WINDOW_MS
            else -> READ_WINDOW_MS
        }
        return if (age > window) null else row.copy(
            state = state, unread = unread, stepLine = null, waitingSinceMs = null,
        )
    }

    /**
     * The sessions home's three lists from one read (brief sh-1, behaviour 2 and amendment 4):
     * waiting oldest first, running longest first, finished failed then unread then read, newest
     * first in each. Windows: a read row 2 h, an unread one 6 h, a failed one 24 h until seen. The
     * lists are complete — the UI caps, not the data. A session deleted between reads is simply
     * absent from [sessions]; nothing here joins to an older read, so it cannot come back.
     */
    fun groups(
        sessions: List<BoardSession>,
        nowMs: Long,
        seen: Map<String, Long> = emptyMap(),
        baselineMs: Long = 0L,
        more: Boolean = false,
    ): SessionGroups {
        val waiting = ArrayList<BoardSession>()
        val running = ArrayList<BoardSession>()
        val finished = ArrayList<BoardSession>()
        for (entry in sessions) {
            val session = visibleRow(entry, nowMs, seen, baselineMs) ?: continue
            when (session.state) {
                SessionState.NeedsYou -> waiting += session
                SessionState.Working -> running += session
                SessionState.Done, SessionState.Failed -> finished += session
            }
        }
        // Brief sh-1g note A: a waiting row with no known time sorts after the ones with one
        // (oldest first among those that have one); the rest keep the board's order.
        waiting.sortWith(compareBy<BoardSession> { it.waitingSinceMs == null }.thenBy { it.waitingSinceMs ?: 0L })
        running.sortBy { it.startedMs ?: it.sinceMs }
        finished.sortWith(compareBy<BoardSession> { finishedRank(it) }.thenByDescending { it.finishedMs ?: 0L })
        return SessionGroups(
            waiting = waiting,
            running = running,
            finished = finished,
            unreadCount = finished.count { it.unread },
            more = more,
        )
    }

    /** Failed first, then unread, then read (brief sh-1, contract sorting). */
    private fun finishedRank(session: BoardSession): Int = when {
        session.state == SessionState.Failed -> 0
        session.unread -> 1
        else -> 2
    }

    /**
     * One probe pass's picks (brief sh-1, behaviour 6): [PROBES_MAX] sessions at most, two GETs
     * each as before; at least [PROBES_RESERVE] of the slots go to [candidates] — working sessions
     * not known pending — rotating from [candidateCursor], so 8 or more known-pending asks can't
     * starve a new one. The known [pending] ids rotate through the rest from [pendingCursor]. The
     * client keeps both cursors. Pure.
     */
    fun probePlan(
        pending: List<String>,
        candidates: List<String>,
        pendingCursor: Int = 0,
        candidateCursor: Int = 0,
        max: Int = PROBES_MAX,
        reserve: Int = PROBES_RESERVE,
    ): ProbePlan {
        val cap = max.coerceAtLeast(0)
        val kept = minOf(reserve.coerceAtLeast(0), cap)
        val pendingSlots = minOf(cap - kept, pending.size)
        val candidateSlots = minOf(cap - pendingSlots, candidates.size)
        // Fewer candidates than were reserved: the spare slots go back to the known-pending ones.
        val spare = cap - pendingSlots - candidateSlots
        val extraPending = minOf(spare, pending.size - pendingSlots)
        val picks = ArrayList<String>(cap)
        val fromPending = pendingSlots + extraPending
        var pendingAt = wrap(pendingCursor, pending.size)
        repeat(fromPending) {
            picks += pending[pendingAt]
            pendingAt = (pendingAt + 1) % pending.size
        }
        var candidateAt = wrap(candidateCursor, candidates.size)
        repeat(candidateSlots) {
            picks += candidates[candidateAt]
            candidateAt = (candidateAt + 1) % candidates.size
        }
        return ProbePlan(picks, pendingAt, candidateAt)
    }

    private fun wrap(cursor: Int, size: Int): Int = if (size <= 0) 0 else ((cursor % size) + size) % size

    /**
     * The projects Ask can start in (brief folio-9b): the unarchived roots this read landed, by
     * their last update, newest first; one per directory; at most [MAX_PROJECTS]. Agents' scratch
     * places are not projects: a directory inside `/.claude/worktrees/` or under `/tmp/` is skipped.
     * Pure.
     */
    private fun projectsOf(rows: Map<String, SessionRow>): List<AskProject> {
        val dirs = ArrayList<String>(MAX_PROJECTS)
        val roots = rows.values
            .filter { it.parentId == null && (it.archivedMs ?: 0L) <= 0L }
            .sortedByDescending { it.updatedMs }
        for (row in roots) {
            if (dirs.size >= MAX_PROJECTS) break
            val path = row.directory.trim().trimEnd('/')
            if (path.isEmpty() || scratch(path) || path in dirs) continue
            dirs += path
        }
        val labels = labelsFor(dirs)
        return dirs.mapIndexed { index, directory -> AskProject(directory, labels[index]) }
    }

    /** A worktree or a temp directory is an agent's scratch place, not a project to start work in. */
    private fun scratch(directory: String): Boolean =
        directory.contains("/.claude/worktrees/") || directory == "/tmp" || directory.startsWith("/tmp/")

    /** True when [path] is [folder] itself or inside it, on normalised absolute paths. */
    private fun inDirectory(path: String, folder: String): Boolean {
        val p = OpenCodeClient.normalizeDirectory(path)
        val f = OpenCodeClient.normalizeDirectory(folder)
        if (p.isEmpty() || f.isEmpty()) return false
        return p == f || p.startsWith("$f/")
    }

    /**
     * One label per directory, all distinct: the last segment, and for any that still match, one
     * more segment from the right until they differ ("ops/repo", then "a/ops/repo") — brief
     * folio-9c note 3.
     */
    private fun labelsFor(dirs: List<String>): List<String> {
        if (dirs.isEmpty()) return emptyList()
        val segments = dirs.map { it.split('/') }
        val deepest = segments.maxOf { it.size }
        var depth = 1
        var labels = dirs.map { tail(it, 1) }
        while (labels.toSet().size != labels.size && depth < deepest) {
            depth++
            labels = dirs.map { tail(it, depth) }
        }
        return labels
    }

    /** The last [depth] segments of [directory]: "/a/ops/repo", 2 → "ops/repo". */
    private fun tail(directory: String, depth: Int): String =
        directory.trim('/').split('/').takeLast(depth).joinToString("/")

    /** Rule 8: an age never runs negative (the server's clock can be ahead of the phone's). */
    fun ageMs(nowMs: Long, sinceMs: Long): Long = (nowMs - sinceMs).coerceAtLeast(0L)

    /** The root [id] rolls up to, or null when a hop is unknown, loops, or goes past [MAX_HOPS]. */
    fun rootOf(id: String, parents: Map<String, String?>): String? {
        var at = id
        val seen = HashSet<String>()
        var hops = 0
        while (true) {
            if (!seen.add(at)) return null
            if (!parents.containsKey(at)) return null
            val parent = parents[at]
            if (parent == null) return at
            at = parent
            if (++hops > MAX_HOPS) return null
        }
    }

    /** The session owning the ask: the root's own, else the lowest id among the working ones. */
    private fun asker(rootId: String, seeds: List<String>, pending: Map<String, PendingAsk>): Pair<String, PendingAsk>? {
        pending[rootId]?.let { return rootId to it }
        val id = seeds.filter { pending[it] != null }.minOrNull() ?: return null
        return id to pending.getValue(id)
    }

    /** The project label: the directory's last segment, never a path. Null when unknown. */
    private fun projectOf(row: SessionRow): String? =
        projectName(row.directory).ifEmpty { null }

    private fun titleOf(row: SessionRow): String {
        val title = row.title.trim()
        if (title.isNotEmpty()) return title
        val directory = row.directory.trim().trimEnd('/')
        return directory.substringAfterLast('/').ifEmpty { UNTITLED }
    }
}

/** The Settings status and the rail's fallback: zero counts omitted, in board order. */
fun summaryOf(sessions: List<BoardSession>): String {
    if (sessions.isEmpty()) return SessionRules.NOTHING_RUNNING
    return SessionState.entries
        .mapNotNull { state ->
            val count = sessions.count { it.state == state }
            if (count == 0) null else "$count ${summaryWord(state)}"
        }
        .joinToString(" · ")
}

private fun summaryWord(state: SessionState): String = when (state) {
    SessionState.NeedsYou -> "needs you"
    SessionState.Working -> "working"
    SessionState.Failed -> "failed"
    SessionState.Done -> "finished"
}
