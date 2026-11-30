package com.folio.launcher.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.folio.hermes.telemetry.Telemetry
import com.folio.launcher.BuildConfig
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Wires the updater's edges to its values (contract 3-13). Owned by [FolioApp] in normal and bare
 * mode alike, it exposes the row as one [StateFlow] and runs at most one check, download or install
 * at a time on its own scope. Nothing here may take Home down: every entry point is wrapped, the
 * network and the system are only reached from that scope, and a mode of Off makes no request.
 *
 * One [gate] covers startup (rule 9's judgement and rule 11's cleanup), a check, an install and a
 * status broadcast, so a hold can never land between housekeeping's session list and its abandon.
 */
class UpdateController(context: Context) {
    private val app = context.applicationContext ?: context
    private val store = UpdateStore(app)
    private val client = ReleasesClient()
    private val verifier = ApkVerifier(app)
    private val installer = ApkInstaller(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Session and update-folder work, one at a time: startup, check, install, status. */
    private val gate = Mutex()

    /** Checking or downloading, while it lasts; the store holds everything else. */
    @Volatile
    private var transient: UpdatePhase? = null

    /** A committed session this process handed to the system and is waiting to be replaced for. */
    @Volatile
    private var installing = false

    /** A committed session a start found again: the system holds it, the confirmation Intent is gone. */
    @Volatile
    private var waiting = false

    /** A hold tried to give up the one live session and the system kept it (the Stopping row). */
    @Volatile
    private var stopRefused = false

    /** The system's pending confirmation intent, kept only in memory: an Intent can't be stored. */
    @Volatile
    private var pendingConfirm: Intent? = null

    /** The one check, download or install under way (contract: one at a time). */
    @Volatile
    private var job: Job? = null

    /** Rule 9's judgement and rule 11's cleanup; every other job waits for it before the gate. */
    @Volatile
    private var startup: Job? = null

    private val _row = MutableStateFlow(UpdateRules.row(currentState(), System.currentTimeMillis()))

    /** The Updates row: its words, and what its tap and hold do (contract's "Settings row" list). */
    val row: StateFlow<UpdateRow> = _row

    /**
     * Rule 9 at the first moment of the process: a stored attempt is judged by the installed
     * versionCode, then rule 11 clears what is stale. Nothing else may touch a session or the
     * update folder until this is done (the [gate]).
     */
    fun start() {
        startup = scope.launch {
            gate.withLock {
                runCatching { reconcile() }
                runCatching { housekeeping() }
            }
            publish()
        }
        publish()
    }

    /** Every resume, in the normal home, Settings or the bare home: today's check, if due (rule 3). */
    fun onResume() {
        val snapshot = try {
            store.read()
        } catch (e: Exception) {
            return
        }
        // A stop the system refused may have finished since: say so rather than keep the warning.
        if (stopRefused && (snapshot.sessionId == -1 || sessionInfo(snapshot.sessionId) == null)) {
            stopRefused = false
        }
        publish()
        if (snapshot.mode == UpdateMode.Off) return
        if (!UpdateRules.checkDue(snapshot.checkedDay, today())) return
        // A verification already in hand needs no check; an install in flight needs no check.
        if (snapshot.candidateReady) return
        if (snapshot.attemptedCode != 0) return
        check(force = false)
    }

    /** The row's tap (contract: cycles the mode, or asks the system for the one-time allow). */
    fun onTap(): UpdateTap {
        val tap = _row.value.tap
        if (tap == UpdateTap.CycleMode) runCatching { cycleMode() }
        return tap
    }

    /** The row's hold: Update now (or try again), else Check now. */
    fun onHold() {
        when (_row.value.hold) {
            UpdateHold.InstallNow -> runCatching { installNow() }
            UpdateHold.CheckNow -> runCatching { check(force = true) }
            UpdateHold.None, null -> Unit
        }
    }

    /** The confirmation to start from the activity, if the system left one (rule 8). */
    fun takeConfirm(): Intent? {
        val confirm = pendingConfirm ?: return null
        pendingConfirm = null
        publish()
        return confirm
    }

    /**
     * Called by [UpdateInstallReceiver] on whatever thread the broadcast lands. A status is only
     * for the session this process asked for (rule 8, 9); anything else is a stale session's and is
     * ignored. Runs after startup, under the gate, so it and [reconcile] end in the same state
     * whichever arrives first.
     */
    fun onInstallResult(status: Int, sessionId: Int, message: String?, confirm: Intent?) {
        scope.launch {
            runCatching {
                startup?.join()
                gate.withLock { handleStatus(status, sessionId, message, confirm) }
            }
            publish()
        }
    }

    private fun handleStatus(status: Int, sessionId: Int, message: String?, confirm: Intent?) {
        val snapshot = store.read()
        // A missing id, or one that isn't the attempt in flight: a stale session's status.
        if (sessionId == -1 || snapshot.sessionId == -1 || snapshot.sessionId != sessionId) return
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (confirm != null) {
                    pendingConfirm = confirm
                    transient = null
                    installing = false
                    waiting = false
                    stopRefused = false
                    // The system wants one tap on its own sheet; the row offers it, never unprompted.
                    Telemetry.event("update.install", mapOf("result" to "pending"))
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // The process is about to be replaced: the next start judges it (rule 9).
                Telemetry.event("update.install", mapOf("result" to "success"))
            }
            else -> {
                val failure = installFailureOf(status)
                pendingConfirm = null
                installing = false
                waiting = false
                stopRefused = false
                write {
                    it.copy(
                        attemptedCode = 0,
                        attemptedFromCode = 0,
                        sessionId = -1,
                        failedKind = "install",
                        failedText = UpdateRules.failureReason(failure, message),
                    )
                }
                Telemetry.warn("update.install", null, mapOf("result" to failure.name.lowercase()))
            }
        }
    }

    /**
     * Rule 9: ">=" attempted means it installed. A committed session belongs to the system — it is
     * installing or waiting on its confirmation — so it and its attempt marker are left alone; a
     * session that never committed is given up and the verified file waits for a fresh hold.
     * Anything else is a failure, and the row says so. A candidate for the version already installed
     * is cleared at the end of every path (note 2).
     */
    private fun reconcile() {
        val snapshot = store.read()
        val installedCode = BuildConfig.VERSION_CODE
        if (snapshot.attemptedCode != 0) {
            if (UpdateRules.didInstall(installedCode, snapshot.attemptedCode)) {
                // The marker is cleared first: the event is sent only when that write is on disk,
                // so a storage that refuses it can't replay update.installed every start.
                val cleared = write {
                    it.copy(
                        attemptedCode = 0,
                        attemptedFromCode = 0,
                        sessionId = -1,
                        latestVersion = BuildConfig.VERSION_NAME,
                        candidateVersion = "",
                        candidateReady = false,
                        candidateDigest = "",
                        failedKind = "",
                        failedText = "",
                        failedTag = "",
                        failedDay = UpdateSnapshot.NO_DAY,
                    )
                }
                if (cleared) {
                    Telemetry.event(
                        "update.installed",
                        mapOf("from" to snapshot.attemptedFromCode, "to" to installedCode),
                    )
                }
            } else {
                val session = if (snapshot.sessionId != -1) sessionInfo(snapshot.sessionId) else null
                when {
                    // Committed: the system accepted the install. Cancelling it would either lose
                    // the update or, if the refuse sticks, complete it with no marker at all.
                    session != null && session.isCommitted -> {
                        waiting = true
                        installing = false
                    }
                    // Created but never committed (a crash while streaming): abandoned, marker
                    // cleared, the verified file stays ready for a fresh hold.
                    session != null -> {
                        runCatching { app.packageManager.packageInstaller.abandonSession(snapshot.sessionId) }
                        write {
                            it.copy(
                                attemptedCode = 0,
                                attemptedFromCode = 0,
                                sessionId = -1,
                                failedKind = "",
                                failedText = "",
                            )
                        }
                    }
                    else -> {
                        write {
                            it.copy(
                                attemptedCode = 0,
                                attemptedFromCode = 0,
                                // The session id stays so a status broadcast for this attempt (and
                                // its system message) is still recognised if it starts a process.
                                failedKind = "install",
                                failedText = "the phone didn't install it",
                            )
                        }
                    }
                }
            }
        }
        clearInstalledCandidate()
    }

    /**
     * Note 2: a stored candidate for the version already installed is not an update. It is cleared
     * (and its file with it) without a word, so the row can never offer "ready" or "didn't check
     * out" for a version this build already is. The event for it went out with the attempt marker.
     */
    private fun clearInstalledCandidate() {
        val snapshot = store.read()
        val candidate = snapshot.candidateVersion
        if (candidate.isEmpty() || UpdateRules.isNewer(candidate, BuildConfig.VERSION_NAME)) return
        val cleared = write {
            it.copy(
                candidateVersion = "",
                candidateReady = false,
                candidateDigest = "",
                failedKind = "",
                failedText = "",
                failedTag = "",
                failedDay = UpdateSnapshot.NO_DAY,
            )
        }
        if (cleared) deleteStray(null)
    }

    /** Rule 11: abandon this app's uncommitted stale sessions, delete files not the candidate. */
    private fun housekeeping() {
        val snapshot = store.read()
        // A committed session is the system's: abandoning it cancels or confuses a real install.
        // The stored one is left to reconcile's judgement, whatever state it is in.
        for (session in sessions()) {
            if (session.sessionId == snapshot.sessionId) continue
            if (session.isCommitted) continue
            runCatching { app.packageManager.packageInstaller.abandonSession(session.sessionId) }
        }
        val keep = if (snapshot.candidateReady && snapshot.candidateVersion.isNotEmpty()) {
            UpdateRules.assetName(snapshot.candidateVersion)
        } else {
            null
        }
        deleteStray(keep)
    }

    private fun sessionInfo(sessionId: Int): PackageInstaller.SessionInfo? = try {
        app.packageManager.packageInstaller.getSessionInfo(sessionId)
    } catch (e: Exception) {
        null
    }

    private fun sessions(): List<PackageInstaller.SessionInfo> = try {
        app.packageManager.packageInstaller.mySessions.orEmpty()
    } catch (e: Exception) {
        emptyList()
    }

    /** Rule 3: one read of `releases/latest`, then rule 4's candidate, download and verify (rule 5). */
    private fun check(force: Boolean) {
        if (job?.isActive == true) return
        val snapshot = try {
            store.read()
        } catch (e: Exception) {
            return
        }
        if (snapshot.mode == UpdateMode.Off) return
        if (!force && snapshot.candidateReady) return
        job = scope.launch {
            try {
                startup?.join()
                gate.withLock { checkLocked() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Telemetry.warn("update.check_failed", null, mapOf("type" to e.javaClass.simpleName))
                write { it.copy(checkedDay = today(), failedKind = "check", failedText = "") }
            } finally {
                if (transient == UpdatePhase.Checking || transient == UpdatePhase.Downloading) {
                    transient = null
                }
                publish()
            }
        }
    }

    private suspend fun checkLocked() {
        // Off may have been chosen while this waited for the gate: then it makes no request.
        if (store.read().mode == UpdateMode.Off) return
        currentCoroutineContext().ensureActive()
        transient = UpdatePhase.Checking
        write { it.copy(failedKind = "", failedText = "") }
        val today = today()
        when (val latest = client.latest()) {
            is Latest.Failed -> {
                // 403/429 and every other failure: tomorrow at the soonest (rule 3).
                Telemetry.warn("update.check_failed", null, checkAttrs(latest))
                write { it.copy(checkedDay = today, failedKind = "check", failedText = "") }
            }
            is Latest.Found -> handleRelease(latest, today)
        }
    }

    private suspend fun handleRelease(latest: Latest.Found, today: Int) {
        val version = UpdateRules.versionOfTag(latest.tag)
        if (version == null) {
            // A tag that isn't v<digits>.<digits>.<digits> is ignored (contract 2).
            finishCheck(today, latest = null)
            return
        }
        if (!UpdateRules.isNewer(version, BuildConfig.VERSION_NAME)) {
            finishCheck(today, latest = version)
            return
        }
        val asset = latest.assets.firstOrNull { it.name == UpdateRules.assetName(version) }
        if (asset == null || !asset.digest.startsWith("sha256:", ignoreCase = true) ||
            !asset.url.startsWith("https://", ignoreCase = true)
        ) {
            // Rule 4 needs the named asset with a digest; without one there is nothing to download.
            Telemetry.warn("update.check_failed", null, mapOf("type" to "no_asset"))
            write { it.copy(checkedDay = today, latestVersion = version, failedKind = "check", failedText = "") }
            return
        }
        write { it.copy(checkedDay = today, latestVersion = version) }
        if (store.read().failedTag == version && store.read().failedDay == today) {
            // Rule 5: a download that didn't check out isn't tried again that day.
            transient = null
            write { it.copy(failedKind = "download", failedText = "") }
            return
        }
        transient = UpdatePhase.Downloading
        publish()
        val part = File(updatesDir(), UpdateRules.assetName(version) + ".part")
        runCatching {
            part.parentFile?.mkdirs()
            part.delete()
        }
        when (val download = client.download(asset.url, asset.size, part)) {
            is Download.Failed -> {
                part.delete()
                transient = null
                Telemetry.warn("update.check_failed", null, mapOf("type" to "download_${download.type}"))
                failedDownload(version, today)
            }
            Download.Ok -> {
                when (val verdict = verify(part, version, asset.digest)) {
                    is Verdict.Bad -> {
                        part.delete()
                        transient = null
                        Telemetry.warn("update.verify_failed", null, mapOf("reason" to UpdateRules.verifyCode(verdict.problem)))
                        failedDownload(version, today)
                    }
                    is Verdict.Ok -> {
                        val kept = File(updatesDir(), UpdateRules.assetName(version))
                        val renamed = part.renameTo(kept)
                        transient = null
                        if (!renamed) {
                            part.delete()
                            Telemetry.warn("update.verify_failed", null, mapOf("reason" to "storage"))
                            failedDownload(version, today)
                        } else {
                            deleteStray(keep = kept.name)
                            write {
                                it.copy(
                                    failedKind = "",
                                    failedText = "",
                                    failedTag = "",
                                    failedDay = UpdateSnapshot.NO_DAY,
                                    candidateVersion = version,
                                    candidateReady = true,
                                    candidateDigest = asset.digest,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun failedDownload(version: String, today: Int) {
        write {
            it.copy(
                failedKind = "download",
                failedText = "",
                failedTag = version,
                failedDay = today,
                candidateVersion = "",
                candidateReady = false,
                candidateDigest = "",
            )
        }
        deleteStray(null)
    }

    private fun finishCheck(today: Int, latest: String?) {
        transient = null
        write {
            it.copy(
                checkedDay = today,
                latestVersion = latest ?: it.latestVersion,
                candidateVersion = "",
                candidateReady = false,
                candidateDigest = "",
                failedKind = "",
                failedText = "",
            )
        }
        deleteStray(null)
    }

    /** Rule 7: the same verify as the download (rules 4-5), then the session; repeatable. */
    private fun installNow() {
        if (job?.isActive == true) return
        val snapshot = try {
            store.read()
        } catch (e: Exception) {
            return
        }
        val version = snapshot.candidateVersion
        val apk = File(updatesDir(), UpdateRules.assetName(version))
        if (!snapshot.candidateReady || version.isEmpty() || !apk.isFile) {
            check(force = true)
            return
        }
        if (!canInstall()) {
            publish()
            return
        }
        job = scope.launch {
            try {
                startup?.join()
                gate.withLock { installLocked(apk, version, snapshot.candidateDigest) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Telemetry.warn("update.install", null, mapOf("result" to e.javaClass.simpleName))
                write {
                    it.copy(
                        attemptedCode = 0,
                        attemptedFromCode = 0,
                        sessionId = -1,
                        failedKind = "install",
                        failedText = "the phone wouldn't start the install",
                    )
                }
            } finally {
                publish()
            }
        }
    }

    private suspend fun installLocked(apk: File, version: String, digest: String) {
        transient = null
        // A. The guards first: a hold cancelled by Off changes nothing at all, not even a session.
        currentCoroutineContext().ensureActive()
        if (store.read().mode == UpdateMode.Off) return
        stopRefused = false
        // B. At most one live session of ours, ever: a stored one that is alive is only *stopped*
        // by this hold; it is never abandoned and replaced in the same step.
        val stored = store.read()
        if (stored.sessionId != -1 && sessionInfo(stored.sessionId) != null) {
            // Off or a cancel between the guards and the abandon: still nothing changes.
            currentCoroutineContext().ensureActive()
            if (store.read().mode == UpdateMode.Off) return
            runCatching { app.packageManager.packageInstaller.abandonSession(stored.sessionId) }
            waiting = false
            installing = false
            if (sessionInfo(stored.sessionId) != null) {
                // Still alive: keep the marker and the id, create nothing; every later hold tries
                // this same stop again (the Stopping row).
                stopRefused = true
                publish()
                return
            }
            // Gone: the marker goes, the verified file stays, and the *next* hold installs.
            write {
                it.copy(
                    attemptedCode = 0,
                    attemptedFromCode = 0,
                    sessionId = -1,
                    failedKind = "",
                    failedText = "",
                )
            }
            return
        }
        waiting = false
        installing = false
        // Any id left here is a dead session's, kept only for a late status; this hold's session is
        // new, so the stale id goes before it (rule D compares the id it created).
        if (stored.sessionId != -1) write { it.copy(sessionId = -1) }
        // C. No stored session is alive: verify, then create and commit this hold's own session.
        when (val verdict = verify(apk, version, digest)) {
            is Verdict.Bad -> {
                // No facts, no install (rule 5): the file is dropped and the tag waits for tomorrow.
                apk.delete()
                Telemetry.warn("update.verify_failed", null, mapOf("reason" to UpdateRules.verifyCode(verdict.problem)))
                failedDownload(version, today())
                return
            }
            is Verdict.Ok -> {
                val archive = verdict.archive
                var storageRefused = false
                var stopped = false
                var createdSessionId = -1
                val context = currentCoroutineContext()
                context.ensureActive()
                val committed = installer.commit(apk) { sessionId ->
                    createdSessionId = sessionId
                    // Note 3: Off, or a cancelled job, since the hold began: abandon, commit nothing.
                    if (!context.isActive || store.read().mode == UpdateMode.Off) {
                        stopped = true
                        false
                    } else {
                        // Rule 6/9: the attempted versionCode is on disk before the session commits.
                        val marked = write {
                            it.copy(
                                attemptedCode = archive.versionCode,
                                attemptedFromCode = BuildConfig.VERSION_CODE,
                                sessionId = sessionId,
                                failedKind = "",
                                failedText = "",
                            )
                        }
                        if (!marked) storageRefused = true
                        marked
                    }
                }
                if (committed) {
                    installing = true
                    Telemetry.event("update.install", mapOf("result" to "committed"))
                } else if (!stopped) {
                    val reason = if (storageRefused) {
                        "the phone's storage did not take the change"
                    } else {
                        "the phone wouldn't start the install"
                    }
                    Telemetry.warn(
                        "update.install",
                        null,
                        mapOf("result" to if (storageRefused) "storage" else "refused"),
                    )
                    // D. Clear the marker only if it is this hold's own (or absent): with B/C no
                    // other session is live, and a marker for someone else is never cleared.
                    val now = store.read()
                    if (now.sessionId == createdSessionId || now.sessionId == -1) {
                        write {
                            it.copy(
                                attemptedCode = 0,
                                attemptedFromCode = 0,
                                sessionId = -1,
                                failedKind = "install",
                                failedText = reason,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun cycleMode() {
        val next = UpdateRules.nextMode(store.read().mode)
        write { it.copy(mode = next) }
        if (next == UpdateMode.Off) {
            // Zero requests in Off (contract 1): a check already under way stops here.
            job?.cancel()
            job = null
            transient = null
            pendingConfirm = null
            publish()
        } else {
            check(force = false)
        }
    }

    private sealed interface Verdict {
        /** The facts the one archive read gave: an install uses these, never a second read. */
        class Ok(val archive: ArchiveFacts) : Verdict
        class Bad(val problem: VerifyProblem) : Verdict
    }

    /** Rule 5's comparison for a file on disk: digest, then the archive's facts, in one read. */
    private fun verify(file: File, version: String, digest: String): Verdict {
        val expected = digest.removePrefix("sha256:").trim()
        if (expected.isEmpty()) return Verdict.Bad(VerifyProblem.Digest)
        val actual = verifier.sha256(file) ?: return Verdict.Bad(VerifyProblem.Digest)
        if (!actual.equals(expected, ignoreCase = true)) return Verdict.Bad(VerifyProblem.Digest)
        val installed = verifier.installedFacts() ?: return Verdict.Bad(VerifyProblem.Package)
        val archive = verifier.archiveFacts(file) ?: return Verdict.Bad(VerifyProblem.Package)
        val problem = UpdateRules.verify(installed, archive, version, digestMatches = true)
            ?: return Verdict.Ok(archive)
        return Verdict.Bad(problem)
    }

    private fun canInstall(): Boolean = try {
        app.packageManager.canRequestPackageInstalls()
    } catch (e: Exception) {
        false
    }

    private fun currentState(): UpdateState {
        val snapshot = try {
            store.read()
        } catch (e: Exception) {
            UpdateSnapshot()
        }
        val phase = when {
            transient != null -> transient!!
            pendingConfirm != null && snapshot.candidateReady && snapshot.candidateVersion.isNotEmpty() ->
                UpdatePhase.PendingUserAction
            installing -> UpdatePhase.Installing
            stopRefused -> UpdatePhase.Stopping
            waiting -> UpdatePhase.Waiting
            snapshot.failedKind.isNotEmpty() -> UpdatePhase.Failed
            snapshot.candidateReady && snapshot.candidateVersion.isNotEmpty() -> UpdatePhase.Ready
            else -> UpdatePhase.Idle
        }
        return UpdateState(
            mode = snapshot.mode,
            installedVersionName = BuildConfig.VERSION_NAME,
            installedVersionCode = BuildConfig.VERSION_CODE,
            canInstall = canInstall(),
            phase = phase,
            latestVersion = snapshot.latestVersion,
            candidateVersion = snapshot.candidateVersion,
            failure = if (snapshot.failedKind.isEmpty()) {
                null
            } else {
                UpdateFailure(
                    kind = when (snapshot.failedKind) {
                        "check" -> FailureKind.Check
                        "download" -> FailureKind.Download
                        else -> FailureKind.Install
                    },
                    reason = snapshot.failedText,
                )
            },
            checkedToday = snapshot.checkedDay == today(),
        )
    }

    private fun publish() {
        _row.value = try {
            UpdateRules.row(currentState(), System.currentTimeMillis())
        } catch (e: Exception) {
            _row.value
        }
    }

    /** The store's answer says whether the snapshot is on disk; callers that must know check it. */
    private fun write(transform: (UpdateSnapshot) -> UpdateSnapshot): Boolean {
        val written = try {
            store.write(transform(store.read()))
        } catch (e: Exception) {
            false
        }
        publish()
        return written
    }

    private fun checkAttrs(failed: Latest.Failed): Map<String, Any?> =
        if (failed.httpStatus != 0) {
            mapOf("http_status" to failed.httpStatus.toString())
        } else {
            mapOf("type" to failed.type)
        }

    private fun updatesDir(): File = File(app.filesDir, "updates")

    private fun deleteStray(keep: String?) {
        runCatching {
            updatesDir().listFiles()?.forEach { file ->
                if (file.name != keep) file.delete()
            }
        }
    }

    private fun today(): Int = try {
        LocalDate.now().toEpochDay().toInt()
    } catch (e: Exception) {
        UpdateSnapshot.NO_DAY
    }
}
