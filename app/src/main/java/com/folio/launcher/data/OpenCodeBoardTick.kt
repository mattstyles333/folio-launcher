package com.folio.launcher.data

import android.os.SystemClock
import com.folio.launcher.data.OpenCodeClient.AuthFailure
import com.folio.launcher.data.OpenCodeClient.Companion.ACTIVE
import com.folio.launcher.data.OpenCodeClient.Companion.HOME_IDS_MAX
import com.folio.launcher.data.OpenCodeClient.Companion.JOBS
import com.folio.launcher.data.OpenCodeClient.Companion.inDirectory
import com.folio.launcher.data.OpenCodeClient.Companion.PARENT_CACHE_MAX
import com.folio.launcher.data.OpenCodeClient.Companion.PARENT_GETS_MAX
import com.folio.launcher.data.OpenCodeClient.Companion.PROBES_EVERY
import com.folio.launcher.data.OpenCodeClient.Companion.ROOTS
import com.folio.launcher.data.OpenCodeClient.Companion.ROOTS_EVERY
import com.folio.launcher.data.OpenCodeClient.Companion.ROOTS_LIMIT
import com.folio.launcher.data.OpenCodeClient.Companion.RUNNING
import com.folio.launcher.data.OpenCodeClient.Companion.SAID_CACHE_MAX
import com.folio.launcher.data.OpenCodeClient.Companion.TODO_CACHE_MAX
import com.folio.launcher.data.OpenCodeClient.Companion.json
import com.folio.launcher.data.OpenCodeClient.ReadFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal suspend fun OpenCodeClient.tick(knownAskTimes: Map<String, Long>, seen: Map<String, Long>, baselineMs: Long): SessionFetch {
    val index = reads
    reads++
    lastFail = null
    /** The settled ask timestamps (ask id → ms): the store's, plus this tick's settlements. */
    val askTimes = HashMap(knownAskTimes)
    /** Rule 1's child → parent edges this tick: null is a root, absent is unresolved. */
    val parents = HashMap<String, String?>()
    /** Ids seen in this tick's inputs and as parents, used to bound [homeSessionIds]. */
    val seenInputIds = HashSet<String>()
    val parentIdsSeen = HashSet<String>()
    val gate = readGate

    // Find and check the home agent's folder in the background, never awaited before the board
    // returns: the tick filters with the last known folder and drops its sessions at intake.
    // Quiet: a failed or refused read never changes this tick's link outcome.
    requestHomeFolderCheck()

    // Contract §3: the active map and the jobs on every tick. They come first because their ids
    // say whether this tick also needs the roots list.
    val (activeBody, jobDtos) = coroutineScope {
        val activeReply = async { fetchJson(ACTIVE, "active") }
        val jobReply = async { fetchJobs() }
        activeReply.await() to jobReply.await()
    }
    seenInputIds += activeBody.data.keys
    for (job in jobDtos) {
        job.sessionID?.let { seenInputIds += it }
        job.childSessionID?.let { seenInputIds += it }
    }
    // Rule 9: only "running" counts; an unknown type is not running.
    var activeIds = activeBody.data.filterValues { it.type == RUNNING }.keys.toSet()
    var jobs = jobDtos
        .filter { it.status == null || it.status == RUNNING }
        .mapNotNull { job ->
            val parent = job.sessionID ?: return@mapNotNull null
            val child = job.childSessionID ?: return@mapNotNull null
            // The job map gives this edge without a GET.
            parents[child] = parent
            RunningJob(parent, child, job.time?.started)
        }

    val ids = LinkedHashSet<String>()
    ids += activeIds
    for (job in jobs) {
        ids += job.parentId
        ids += job.childId
    }
    // A known home session must not make the ids differ on every tick: drop it before comparing.
    ids.removeAll(homeSessionIds)
    if (lastIds != null && lastIds != ids) {
        // Another set of running sessions can bring new roots and new asks: read both again.
        rootsDue = true
        probesDue = true
    }

    // Contract §3: the roots list on the first tick, when the ids changed and every 6th tick —
    // and again on the tick after one that didn't land, so a failed first read costs one GET
    // rather than a 30 s blind spell. The other ticks use the roots read before this one.
    val rows = LinkedHashMap<String, SessionRow>()
    /** Ids of the home agent's sessions: kept on the client across ticks, dropped at intake. */
    val homeIds = homeSessionIds

    /** Bounds the remembered home ids: seen in this tick's inputs or parent edges, capped oldest first. */
    fun trimHomeIds() {
        for (parent in parents.values) if (parent != null) parentIdsSeen += parent
        homeIds.retainAll { it in seenInputIds || it in parentIdsSeen }
        while (homeIds.size > HOME_IDS_MAX) homeIds.remove(homeIds.first())
    }

    // Drops rows, active ids and jobs inside the home agent's folder before any probe, to-do or
    // said-line read is chosen. Rows are dropped once, at intake; the board never sees them.
    fun dropHomeRows() {
        val folder = homeFolder ?: return
        rows.values.filter { inDirectory(it.directory, folder) }.map { it.id }.forEach { homeIds += it }
        // Any known child of a home session belongs to the home agent too.
        var changed = true
        while (changed) {
            changed = false
            for ((id, parent) in parents) {
                if (parent != null && parent in homeIds && id !in homeIds) {
                    homeIds += id
                    changed = true
                }
            }
        }
        if (homeIds.isEmpty()) return
        for (parent in parents.values) if (parent != null) parentIdsSeen += parent
        for (id in homeIds) {
            rows.remove(id)
            rootRows.remove(id)
            todoCache.remove(id)
            saidCache.keys.removeAll { it.rootId == id }
        }
        parents.entries.removeAll { (id, parent) -> id in homeIds || (parent != null && parent in homeIds) }
        activeIds = activeIds.filterTo(LinkedHashSet()) { it !in homeIds }
        jobs = jobs.filter { it.parentId !in homeIds && it.childId !in homeIds }
        ids.retainAll { it !in homeIds }
    }

    val refreshRoots = rootsDue || index % ROOTS_EVERY == 0
    if (refreshRoots) {
        val fresh = LinkedHashMap<String, SessionRow>()
        val landed = fetchRoots()
        // A list that came back at the limit may have older sessions behind it (brief sh-1).
        rootsFull = landed.size >= ROOTS_LIMIT
        for (dto in landed) {
            seenInputIds += dto.id
            val directory = dto.location?.directory
            if (inDirectory(directory.orEmpty(), homeFolder)) {
                homeIds += dto.id
                continue
            }
            dto.toRow()?.let { fresh[it.id] = it }
            parents[dto.id] = dto.parentID
            rememberDirectory(dto.id, directory)
        }
        // A failed read leaves the last list in place: nothing is swapped in half-read.
        rootRows.clear()
        rootRows.putAll(fresh)
        rows.putAll(fresh)
        rootsDue = false
        rootsReady = true
        // Brief ind-1b note 5: a todo entry only outlives its session until the next roots
        // refresh, and the cache stays small.
        todoCache.keys.retainAll(rootRows.keys)
        while (todoCache.size > TODO_CACHE_MAX) todoCache.remove(todoCache.keys.first())
        saidCache.keys.retainAll { it.rootId in rootRows.keys }
        while (saidCache.size > SAID_CACHE_MAX) saidCache.remove(saidCache.keys.first())
    } else {
        if (!rootsReady) {
            // Contract §3: never a board off a roots list that hasn't been read since the start.
            trimHomeIds()
            lastIds = LinkedHashSet(ids)
            lastFail = mapOf("call" to "roots", "type" to "no_roots")
            return SessionFetch(OpenCodeLink.Unreachable, null)
        }
        rows.putAll(rootRows)
        // Everything the roots list holds is a root.
        for (id in rootRows.keys) parents.putIfAbsent(id, null)
    }
    dropHomeRows()

    val seeds = LinkedHashSet<String>()
    seeds += activeIds
    for (job in jobs) {
        seeds += job.parentId
        seeds += job.childId
    }
    resolveParents(seeds.toList(), rows, parents, gate, homeFolder, homeIds)
    dropHomeRows()
    seeds.removeAll(homeIds)

    // Brief ind-1: a running root's todo progress, read only on the probes' cadence and only
    // when its own `time.updated` moved since the last todo read, at most TODO_READS_MAX a pass,
    // under the same gate. The probes consume the reprobe flag below; the shared pass flag is
    // taken first so the two can't disagree.
    val probePass = probesDue || reprobe.get() || index % PROBES_EVERY == 0
    val runningRoots = seeds.mapNotNull { SessionRules.rootOf(it, parents) }.distinct().sorted()
    if (probePass) readTodos(runningRoots, rows, gate).forEach { (id, read) -> todoCache[id] = read }
    val todos = HashMap<String, TodoProgress>()
    val activities = HashMap<String, String>()
    for (id in runningRoots) {
        val insight = todoCache[id] ?: continue
        insight.progress?.let { todos[id] = it }
        insight.activity?.let { activities[id] = it }
    }

    // Brief folio-7c: a known-pending id that is no longer running is gone — answered and
    // stopped, deleted, or its job ended — so it is forgotten before the probe list is built.
    // Every other known-pending id stays pending until a probe OF THAT ID finds no ask.
    pendingAsks.keys.retainAll(ids)
    // An ask nobody is waiting on any more has no timestamp to look up (brief sh-1f note 1).
    pendingLookups.keys.retainAll(pendingAsks.keys)

    // Contract §3: probe the working sessions and the roots they roll up to, at most 8 sessions,
    // at most 4 requests in flight, on the first and every 3rd tick — and again after a pass
    // that didn't land. Known-pending ids and the candidates (active ids, job children and
    // their roots, de-duplicated, ids with no resolved root skipped, sorted by id) each rotate
    // through their share of the slots (SessionRules.probePlan): 3 slots are always kept for
    // working sessions not known pending, so 8 or more pending asks can't hide a new one
    // (brief sh-1, behaviour 6). The request budget is the same: two GETs per asked session.
    val pendingFirst = pendingAsks.keys.sorted()
    val candidateSet = LinkedHashSet<String>()
    for (id in activeIds) if (SessionRules.rootOf(id, parents) != null) candidateSet += id
    for (job in jobs) if (SessionRules.rootOf(job.childId, parents) != null) candidateSet += job.childId
    for (id in seeds) {
        val root = SessionRules.rootOf(id, parents) ?: continue
        candidateSet += root
    }
    candidateSet.removeAll(pendingAsks.keys)
    val candidates = candidateSet.sorted()

    if (probePass) {
        // Consumed here, at the start of the pass: any request made during the probe stays
        // set for the next tick, so an answer's re-probe can't be lost by this one.
        reprobe.set(false)
        val plan = SessionRules.probePlan(
            pending = pendingFirst,
            candidates = candidates,
            pendingCursor = pendingProbeCursor,
            candidateCursor = probeCursor,
        )
        pendingProbeCursor = plan.pendingCursor
        probeCursor = plan.candidateCursor
        // One value per id, collected by awaitAll: the probes run in parallel, so nothing is
        // written into a shared map from inside them (a lost concurrent write here used to drop
        // a waiting session from the board). A timestamp owed from an earlier tick is looked up
        // here too, beside the probes and under the same gate (brief sh-1f note 1) — never on
        // the tick that first saw the ask, whose board goes out without it.
        val (answers, lookedUp) = coroutineScope {
            val probes = plan.ids.map { id ->
                async {
                    val form = gate.withPermit { get("/api/session/$id/form", "form") }
                    val permission = gate.withPermit { get("/api/session/$id/permission", "permission") }
                    // Contract §3: a 401 anywhere stops the read, so it stops here too.
                    if (form is WireReply.Unauthorized || permission is WireReply.Unauthorized) throw AuthFailure()
                    id to askOf(id, form, permission)
                }
            }
            val times = pendingLookups.map { (id, lookup) ->
                async { id to toolCreated(id, lookup.tool, gate) }
            }
            probes.awaitAll() to times.awaitAll()
        }
        // A landed lookup replaces the provisional row time and settles the ask; one that found
        // nothing settles it on the row time it already shows (brief sh-1f notes 1 and 3).
        for ((id, created) in lookedUp) {
            val lookup = pendingLookups.remove(id) ?: continue
            if (attemptedLookups.size >= PARENT_CACHE_MAX) attemptedLookups.clear()
            attemptedLookups += lookup.askId
            val current = pendingAsks[id] ?: continue
            if (current.askId != lookup.askId) continue
            val settled = created?.takeIf { it > 0L } ?: current.sinceMs
            if (settled > 0L) askTimes[lookup.askId] = settled
            if (settled != current.sinceMs) pendingAsks[id] = current.copy(sinceMs = settled)
        }
        // Brief sh-1g note A: an asking session a job map named has no row in a roots read, and
        // its ticket would carry no time. Read that one session once, on this pass, beside the
        // probes and under the gate — only for a first sight whose time isn't already stored.
        val firstSight = answers.filter { (id, ask) ->
            ask != null && ask.askId.isNotEmpty() &&
                (askTimes[ask.askId] ?: 0L) <= 0L &&
                pendingAsks[id]?.askId != ask.askId &&
                rows[id] == null
        }.map { it.first }
        val rowTimes = if (firstSight.isEmpty()) {
            emptyMap()
        } else {
            coroutineScope {
                firstSight.map { id -> async { id to sessionUpdated(id, gate) } }.awaitAll().toMap()
            }
        }
        // Only the ids asked this tick are judged: one that had no ask is answered and
        // forgotten, and a known-pending id that didn't fit the pass was not asked, so it
        // keeps its pending state (a clear of the whole map here is what used to flicker).
        for ((id, ask) in answers) {
            val previous = pendingAsks[id]
            if (ask == null) {
                pendingAsks.remove(id)
                pendingLookups.remove(id)
                continue
            }
            val sameAsk = previous != null && previous.askId == ask.askId
            // Brief sh-1f note 3: a time the store already settled is never looked up again.
            val known = askTimes[ask.askId]?.takeIf { it > 0L }
            val sinceMs = when {
                known != null -> known
                sameAsk -> previous.sinceMs
                // Brief sh-1f note 2 and sh-1g note A: the asking session's own time, from its
                // row in this read or the one read just for it — never its root's.
                else -> rowTimes[id] ?: rowUpdated(id, rows)
            }
            if (ask.askId.isNotEmpty() && sinceMs > 0L && askTimes[ask.askId] != sinceMs) {
                // Brief sh-1g note B: the first time resolved for an ask, the fallback included,
                // is stored on the pass that first sees it; a deferred tool time may replace it
                // once, in this process, and only then is it written again.
                askTimes[ask.askId] = sinceMs
            }
            // Brief sh-1f note 1 and sh-1g note B: a question's own tool time is still owed on
            // a later pass, unless this ask id already has a time from the store.
            if (ask.kind == AskKind.Question && ask.tool != null && ask.askId.isNotEmpty() &&
                ask.askId !in attemptedLookups && ask.askId !in knownAskTimes
            ) {
                pendingLookups[id] = AskLookup(ask.askId, ask.tool)
            }
            pendingAsks[id] = PendingAsk(
                kind = ask.kind,
                headline = if (sameAsk && previous.kind == ask.kind) {
                    ask.headline ?: previous.headline
                } else {
                    // Brief sh-1f note 5b: a headline never carries to another ask or kind.
                    ask.headline
                },
                sinceMs = sinceMs,
                askId = ask.askId,
                count = ask.count,
                quickAnswer = ask.quickAnswer,
            )
        }
        // Brief f2a: the finished unread roots' one-line said read, at most two GETs on a probe
        // pass, under the same gate, quiet (a failure never touches the link or its back-off).
        val notFinished = (runningRoots + pendingAsks.keys.mapNotNull { SessionRules.rootOf(it, parents) }).toSet()
        readSaidLines(rows, notFinished, seen, baselineMs, System.currentTimeMillis(), gate)
            .forEach { (key, entry) -> saidCache[key] = entry }
        probesDue = false
    }
    // Every known-pending id, probed this tick or not: skipping a probe keeps a waiting
    // question on the board rather than dropping it for a tick.
    val pending = HashMap(pendingAsks)
    val nowMs = System.currentTimeMillis()
    val saidLines = HashMap<SaidKey, String?>()
    for ((key, entry) in saidCache) if (entry.settled) saidLines[key] = entry.line
    // Brief sh-1f note 3: the settled times are kept by the store, pruned to asks still pending
    // or younger than a day, and handed back only when they differ from what it already has.
    val pendingAskIds = pendingAsks.values.mapTo(HashSet()) { it.askId }
    val stored = askTimes.filter { (askId, ms) ->
        askId.isNotEmpty() && ms > 0L &&
            (askId in pendingAskIds || SessionRules.ageMs(nowMs, ms) < SessionRules.SEEN_KEEP_MS)
    }
    dropHomeRows()
    trimHomeIds()
    lastIds = LinkedHashSet(ids)
    val board = SessionRules.board(
        rows = rows,
        activeIds = activeIds,
        jobs = jobs,
        parents = parents,
        pending = pending,
        nowMs = nowMs,
        fetchedAtElapsedMs = SystemClock.elapsedRealtime(),
        rootsFull = rootsFull,
        todos = todos,
        activities = activities,
        seen = seen,
        saidLines = saidLines,
    )
    return SessionFetch(
        OpenCodeLink.Ok,
        board,
        askTimes = if (stored == knownAskTimes) null else stored,
    )
}

/**
 * Rule 1's fallback: the job map knows some parents, this client's cache the ones it looked up
 * before, a `GET /api/session/<id>` the rest — at most [PARENT_GETS_MAX] this tick, under the
 * read gate. A refused read stops the tick; unknown, gone, looped or too-deep ids stay out of
 * [parents], so the board drops them rather than guessing.
 */
internal suspend fun OpenCodeClient.resolveParents(
    ids: List<String>,
    rows: MutableMap<String, SessionRow>,
    parents: MutableMap<String, String?>,
    gate: Semaphore,
    homeFolder: String? = null,
    homeIds: MutableSet<String> = HashSet(),
) {
    for (id in ids) recall(id, parents)
    var frontier = ids.distinct().filter { it !in parents }
    var issued = 0
    var hops = 0
    while (frontier.isNotEmpty() && hops < SessionRules.MAX_HOPS && issued < PARENT_GETS_MAX) {
        currentCoroutineContext().ensureActive()
        val batch = frontier.take(PARENT_GETS_MAX - issued)
        issued += batch.size
        val replies = coroutineScope {
            batch.map { id -> async { gate.withPermit { get("/api/session/$id", "session") } } }.awaitAll()
        }
        val next = LinkedHashSet<String>()
        for (index in batch.indices) {
            when (val reply = replies[index]) {
                is WireReply.Body -> {
                    val dto = parseSession(reply.text) ?: continue
                    if (dto.id.isEmpty()) continue
                    // A home agent session found here is dropped at intake too: no row, parent
                    // edge, cache entry or later read.
                    if (inDirectory(dto.location?.directory.orEmpty(), homeFolder)) {
                        homeIds += dto.id
                        continue
                    }
                    parents[dto.id] = dto.parentID
                    remember(dto.id, dto.parentID)
                    rememberDirectory(dto.id, dto.location?.directory)
                    dto.toRow()?.let { rows[it.id] = it }
                    val parent = dto.parentID
                    if (parent != null) {
                        // A parent looked up before needs no second GET.
                        recall(parent, parents)
                        if (parent !in parents) next += parent
                    }
                }
                WireReply.Unauthorized -> throw AuthFailure()
                // A 404 is an id still in the active map but gone: dropped, and never cached (contract §1).
                WireReply.Gone, WireReply.Failed, WireReply.TooLarge -> Unit
            }
        }
        frontier = next.toList()
        hops++
    }
}

/** Copies whatever this client already knows about [id] into this tick's [parents]. */
internal fun OpenCodeClient.recall(id: String, parents: MutableMap<String, String?>) {
    if (id !in parents && parentCache.containsKey(id)) parents[id] = parentCache[id]
}

/** Successful lookups only, bounded; past the bound it starts over. */
internal fun OpenCodeClient.remember(id: String, parent: String?) {
    if (parentCache.size >= PARENT_CACHE_MAX) parentCache.clear()
    parentCache[id] = parent
}

/** Where a row said the session lives, kept for the peek's project line. Empty is not kept. */
internal fun OpenCodeClient.rememberDirectory(id: String, directory: String?) {
    val path = directory?.trim().orEmpty()
    if (path.isEmpty()) return
    if (directoryCache.size >= PARENT_CACHE_MAX) directoryCache.clear()
    directoryCache[id] = path
}

internal suspend fun OpenCodeClient.fetchJson(path: String, label: String): ActiveResponse =
    when (val reply = get(path, label)) {
        is WireReply.Body -> try {
            json.decodeFromString<ActiveResponse>(reply.text)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            throw ReadFailure()
        }
        WireReply.Unauthorized -> throw AuthFailure()
        else -> throw ReadFailure()
    }

internal suspend fun OpenCodeClient.fetchRoots(): List<SessionDto> =
    when (val reply = get(ROOTS, "roots")) {
        is WireReply.Body -> parseSessions(reply.text)
        WireReply.Unauthorized -> throw AuthFailure()
        else -> throw ReadFailure()
    }

internal suspend fun OpenCodeClient.fetchJobs(): List<JobDto> =
    when (val reply = get(JOBS, "jobs")) {
        is WireReply.Body -> parseJobs(reply.text)
        WireReply.Unauthorized -> throw AuthFailure()
        else -> throw ReadFailure()
    }

/** An ask whose better timestamp a later tick still owes (brief sh-1f note 1). */
internal data class AskLookup(val askId: String, val tool: ToolRef)

/** A running root's cached todo progress + live activity at [updatedMs]. */
internal data class RunningInsight(
    val updatedMs: Long,
    val progress: TodoProgress?,
    val activity: String?,
)
