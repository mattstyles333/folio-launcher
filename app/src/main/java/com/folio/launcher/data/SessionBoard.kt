package com.folio.launcher.data

/**
 * The user's own OpenCode server as Folio last saw it: not set up, being checked, a board, or why
 * there isn't one. Pure, like the rest of this file.
 */
enum class OpenCodeLink { NotSet, Checking, Ok, Unreachable, Unauthorized }

/** Why a root session is on the board. */
enum class SessionState { NeedsYou, Working, Failed, Done }

/** One row: the root, the session a tap opens, and why it's there. */
data class BoardSession(
    val rootId: String,
    val openId: String,
    val title: String,
    val state: SessionState,
    /** When the row's state began: run start for NeedsYou/Working, run end for Failed/Done. */
    val sinceMs: Long,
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
)

/** A running subagent job: [childId] runs under [parentId]. */
data class RunningJob(val parentId: String, val childId: String)

/**
 * The board from values alone: no Android, no network, no clock. Rules 1–9 are
 * `~/reports/folio-opencode-sessions-contract-2026-11-29.md` §2.
 */
object SessionRules {
    const val MAX_ROWS = 8
    const val MAX_HOPS = 6
    const val MAX_PROJECTS = 4
    const val FAILED_WINDOW_MS = 24L * 60 * 60 * 1000
    const val DONE_WINDOW_MS = 30L * 60 * 1000
    const val NOTHING_RUNNING = "Nothing running"

    private const val OUTCOME_FAILED = "failed"
    private const val OUTCOME_SUCCEEDED = "succeeded"
    private const val OUTCOME_INTERRUPTED = "interrupted"
    private const val UNTITLED = "Untitled"

    /**
     * [rows] is every session read this tick, [parents] the resolved child → parent edge (null =
     * that id is a root; an id missing from it is unresolved), [activeIds] the ids the server calls
     * running, [jobs] the in-flight subagent jobs, [pending] the sessions with a form or permission
     * waiting, and [nowMs] the wall clock for the failed/done windows.
     */
    fun board(
        rows: Map<String, SessionRow>,
        activeIds: Set<String>,
        jobs: List<RunningJob>,
        parents: Map<String, String?>,
        pending: Map<String, Boolean>,
        nowMs: Long,
        fetchedAtElapsedMs: Long = 0L,
    ): SessionBoard {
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

        val out = ArrayList<BoardSession>()
        for (row in rows.values) {
            if (row.parentId != null) continue // The rows are roots.
            if ((row.archivedMs ?: 0L) > 0L) continue // Rule 6: archived roots are never on the board.
            val asked = working[row.id]
            var state = SessionState.Working
            var openId = row.id
            var sinceMs = row.updatedMs
            if (asked != null) {
                // Rules 2 and 3. Rule 6: the outcome isn't read at all while the root is working.
                val asker = asker(row.id, asked, pending)
                if (asker != null) {
                    state = SessionState.NeedsYou
                    openId = asker
                } else {
                    state = SessionState.Working
                }
                sinceMs = row.busyMs ?: row.updatedMs
            } else {
                // Rules 4, 5 and 9: an unknown outcome is no outcome.
                val idle = row.idleMs ?: continue
                val elapsed = nowMs - idle
                state = when (row.outcome) {
                    OUTCOME_FAILED -> {
                        if (elapsed > FAILED_WINDOW_MS) continue
                        if (row.viewedMs != null && row.viewedMs >= idle) continue
                        SessionState.Failed
                    }
                    OUTCOME_SUCCEEDED, OUTCOME_INTERRUPTED -> {
                        if (elapsed > DONE_WINDOW_MS) continue
                        SessionState.Done
                    }
                    else -> continue
                }
                sinceMs = idle
            }
            out += BoardSession(row.id, openId, titleOf(row), state, sinceMs)
        }

        // Rule 7: board order, newest first inside a state, the first MAX_ROWS.
        val ordered = out
            .sortedWith(compareBy<BoardSession> { it.state.ordinal }.thenByDescending { it.sinceMs })
            .take(MAX_ROWS)
        return SessionBoard(ordered, fetchedAtElapsedMs, projectsOf(rows))
    }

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
    private fun asker(rootId: String, seeds: List<String>, pending: Map<String, Boolean>): String? {
        if (pending[rootId] == true) return rootId
        return seeds.filter { pending[it] == true }.minOrNull()
    }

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
