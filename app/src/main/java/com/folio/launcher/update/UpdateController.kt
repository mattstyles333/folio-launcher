package com.folio.launcher.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.PowerManager
import com.folio.launcher.telemetry.Telemetry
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
import kotlinx.coroutines.withContext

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

    /** The tap's recheck in the row's words, until the next tap or resume; null when none. */
    @Volatile
    private var confirmNotice: String? = null

    /** The exact release a session was built from, in this process: an Intent belongs to this file. */
    private data class SessionOrigin(val version: String, val digest: String)

    /** The release the tracked session was built from; null when no session was created here. */
    @Volatile
    private var sessionOrigin: SessionOrigin? = null

    /** The one check, download or install under way (contract: one at a time). */
    @Volatile
    private var job: Job? = null

    /** Rule 9's judgement and rule 11's cleanup; every other job waits for it before the gate. */
    @Volatile
    private var startup: Job? = null

    private val _row = MutableStateFlow(UpdateRules.row(currentState(), System.currentTimeMillis()))

    /** The Updates row: its words, and what its tap and hold do (contract's "Settings row" list). */
    val row: StateFlow<UpdateRow> = _row

    /** The bare home's status line (rule 10): the same plain words, without tap/hold instructions. */
    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status

    /**
     * Rule 6's screen-off trigger: runtime-registered for as long as the process lives, since a
     * manifest receiver never sees `ACTION_SCREEN_OFF`. Registered off the main thread, in [start].
     */
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            runCatching { if (intent.action == Intent.ACTION_SCREEN_OFF) autoAttempt() }
        }
    }

    /**
     * Rule 9 at the first moment of the process: a stored attempt is judged by the installed
     * versionCode, then rule 11 clears what is stale. Nothing else may touch a session or the
     * update folder until this is done (the [gate]).
     */
    fun start() {
        startup = scope.launch {
            // Rule 6's trigger, for as long as this process lives (a manifest receiver never sees
            // ACTION_SCREEN_OFF). Off the main thread, so start() adds nothing new to it.
            runCatching { registerScreenOff() }
            gate.withLock {
                runCatching { reconcile() }
                runCatching { housekeeping() }
            }
            publish()
        }
        publish()
    }

    /**
     * Rule 6: the system broadcast only, never another app's; on Android 13+ the flag is explicit
     * (NOT_EXPORTED, since a system broadcast still arrives and nothing else can spoof it).
     */
    private fun registerScreenOff() {
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(screenOffReceiver, filter)
        }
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
        // Rule 8: the confirmation Intent is only good for the session the system holds. A resume
        // that finds it gone drops the Intent with it; a read that fails is not an answer, so it stays.
        if (pendingConfirm != null && (snapshot.sessionId == -1 || sessionHeld(snapshot.sessionId) == false)) {
            pendingConfirm = null
        }
        // A recheck's words were for the moment of the tap; the store's own row is current again.
        confirmNotice = null
        publish()
        if (snapshot.mode == UpdateMode.Off) return
        if (!UpdateRules.checkDue(snapshot.checkedDay, today())) return
        // An install in flight needs no check. A verified candidate is checked again (rule 6's
        // 6 h only helps if a pulled release is noticed): today's answer keeps, replaces or drops it.
        if (snapshot.attemptedCode != 0) return
        check()
    }

    /** The row's tap (contract: cycles the mode, or asks the system for the one-time allow). */
    fun onTap(): UpdateTap {
        val tap = _row.value.tap
        // A recheck's words are for that one tap; the row now reads as its store says.
        confirmNotice = null
        if (tap == UpdateTap.CycleMode) runCatching { cycleMode() } else publish()
        return tap
    }

    /** The row's hold: Update now (or try again), else Check now. */
    fun onHold() {
        when (_row.value.hold) {
            UpdateHold.InstallNow -> runCatching { installRequested(UpdateTrigger.Manual) }
            UpdateHold.CheckNow -> runCatching { check() }
            UpdateHold.None, null -> Unit
        }
    }

    /** Rule 12: whether the one-time "install unknown apps" allow is in place (the bare home's tap). */
    fun installAllowed(): Boolean = canInstall()

    /**
     * Rule 8's tap: the system left a confirmation Intent, and only a finger starts it. Before it
     * does, GitHub is asked once more, off the main thread, that the release is still
     * `releases/latest` with the session's own tag and digest; [onReady] runs on the main thread and
     * only while [canLaunch] says the caller can still start an activity, and the Intent is spent
     * only when it returns true (it actually launched). A pulled or replaced release gives up the
     * session and the candidate; an ask that fails launches and abandons nothing, and the row offers
     * the tap again. False means no confirmation was waiting (the bare home checks instead).
     */
    fun confirm(canLaunch: () -> Boolean, onReady: (Intent) -> Boolean): Boolean {
        val confirm = pendingConfirm
        // A new tap starts a new story: the last recheck's words are done either way.
        confirmNotice = null
        if (confirm == null) {
            publish()
            return false
        }
        // One check, download, install or recheck at a time: a tap during one leaves the row as is.
        if (job?.isActive == true) {
            publish()
            return true
        }
        job = scope.launch {
            var ready: Intent? = null
            try {
                startup?.join()
                gate.withLock { ready = recheckConfirm() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // An unexpected failure is a failed ask: nothing launched, nothing abandoned.
                val version = runCatching { store.read().candidateVersion }.getOrDefault("")
                if (version.isNotEmpty()) confirmNotice = UpdateRules.confirmStatus(version, pulled = false)
                Telemetry.warn("update.confirm_failed", null, mapOf("result" to e.javaClass.simpleName))
            } finally {
                publish()
            }
            val intent = ready ?: return@launch
            // A dead activity or a refused launch keeps the tap for later instead of losing it.
            val launched = withContext(Dispatchers.Main) { canLaunch() && onReady(intent) }
            if (launched && pendingConfirm === intent) {
                pendingConfirm = null
                publish()
            }
        }
        return true
    }

    /**
     * Rule 8's recheck, under the gate: the Intent is handed back only while GitHub still names the
     * exact file the session was built from (not whatever candidate is current now), so a release
     * pulled or replaced since the system asked can never be installed by the tap.
     */
    private suspend fun recheckConfirm(): Intent? {
        val confirm = pendingConfirm ?: return null
        val origin = sessionOrigin
        if (origin == null) {
            // No session of this process owns the Intent: there is nothing safe to launch.
            pendingConfirm = null
            return null
        }
        val version = origin.version
        if (!store.read().candidateReady) {
            // Nothing verified is behind the Intent: there is nothing its session could install.
            pendingConfirm = null
            return null
        }
        return when (val latest = client.latest()) {
            is Latest.Failed -> {
                if (latest.httpStatus == 404) {
                    // GitHub publishes no latest release at all: the one the system holds was pulled.
                    abandonPulled(version)
                } else {
                    // Offline, 403 or a body that wouldn't parse: the tap can try again.
                    confirmNotice = UpdateRules.confirmStatus(version, pulled = false)
                    Telemetry.warn("update.confirm_failed", null, checkAttrs(latest))
                }
                null
            }
            is Latest.Found -> {
                val decision = UpdateRules.release(latest.tag, latest.assets, BuildConfig.VERSION_NAME)
                if (UpdateRules.candidateVerdict(version, origin.digest, decision) !=
                    CandidateVerdict.Confirmed
                ) {
                    // Another tag or digest, or a newer release: the sheet is for a file no longer newest.
                    abandonPulled(version)
                    return null
                }
                Telemetry.event("update.confirm", mapOf("result" to "confirmed"))
                confirm
            }
        }
    }

    /**
     * Rule 8: the session and the candidate behind a confirmation that can't go ahead are given up
     * together, so no tap can launch it and no file stays behind; the row says what happened. A
     * session the system won't abandon stays tracked, so no new one is ever made beside it.
     */
    private fun abandonPulled(version: String) {
        if (!abandonSession()) {
            // The old session is still the system's: the tap stays blocked and says why.
            confirmNotice = UpdateRules.confirmBlockedStatus()
            publish()
            Telemetry.warn("update.confirm_failed", null, mapOf("result" to "cancel_refused"))
            return
        }
        pendingConfirm = null
        confirmNotice = UpdateRules.confirmStatus(version, pulled = true)
        write {
            it.copy(
                candidateVersion = "",
                candidateReady = false,
                candidateDigest = "",
                candidateCode = 0,
                firstSeen = emptyMap(),
                failedKind = "",
                failedText = "",
            )
        }
        deleteStray(null)
        Telemetry.event("update.confirm_failed", mapOf("result" to "pulled"))
    }

    /**
     * Rule 8: a pending confirmation belongs to one session and one candidate. A check that drops
     * or replaces the candidate gives up that session and the Intent before it touches the file.
     */
    private fun abandonPendingConfirm() {
        if (pendingConfirm == null) return
        pendingConfirm = null
        if (!abandonSession()) {
            // Still live: the next hold stops it (the Stopping row) and no Intent may launch it.
            confirmNotice = UpdateRules.confirmBlockedStatus()
            publish()
        }
    }

    /**
     * Abandons the stored session, forgetting it only once the system has let it go: an abandon
     * that throws or leaves the session in place keeps it tracked. False means it is still there.
     */
    private fun abandonSession(): Boolean {
        val snapshot = store.read()
        val id = snapshot.sessionId
        if (id != -1) {
            if (!runCatching { app.packageManager.packageInstaller.abandonSession(id) }.isSuccess) return false
            if (sessionHeld(id) != false) return false
        }
        sessionOrigin = null
        write { it.copy(attemptedCode = 0, attemptedFromCode = 0, sessionId = -1) }
        return true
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
        // Rule 6: was this attempt the one automatic one for its versionCode?
        val automatic = snapshot.autoAttemptCode != 0 && snapshot.autoAttemptCode == snapshot.attemptedCode
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // The Intent belongs to the release the session was built from. A check that replaced
                // the candidate while this broadcast waited on the gate must not turn the tap into an
                // install of the old file: the session is given up and no Intent is kept.
                val origin = sessionOrigin
                val sameFile = origin != null &&
                    origin.version == snapshot.candidateVersion &&
                    origin.digest == snapshot.candidateDigest
                if (!sameFile) {
                    if (!abandonSession()) {
                        // It can't be given up: no Intent may launch it, and the row says why.
                        confirmNotice = UpdateRules.confirmBlockedStatus()
                    }
                    return
                }
                if (confirm == null) return
                pendingConfirm = confirm
                transient = null
                installing = false
                waiting = false
                stopRefused = false
                // The system wants one tap on its own sheet; the row offers it, never unprompted.
                Telemetry.event("update.install", mapOf("result" to "pending"))
                if (automatic) autoEvent("pending")
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // The process is about to be replaced: the next start judges it (rule 9).
                Telemetry.event("update.install", mapOf("result" to "success"))
                if (automatic) autoEvent("success")
            }
            else -> {
                val failure = installFailureOf(status)
                pendingConfirm = null
                sessionOrigin = null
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
                if (automatic) autoEvent(failure.name.lowercase(), warn = true)
            }
        }
    }

    /** Rule 13 plus the automatic attempt's own code: never a version, a URL or a message. */
    private fun autoEvent(result: String, warn: Boolean = false) {
        val attrs = mapOf("result" to result)
        if (warn) Telemetry.warn("update.auto", null, attrs) else Telemetry.event("update.auto", attrs)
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
                        candidateCode = 0,
                        firstSeen = emptyMap(),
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
        noteCandidateSeen()
    }

    /**
     * Rule 6: a candidate this build already has (a 2.5.4 store, say) has its first sighting
     * recorded at the first start that sees it, so its 6 h starts now rather than never, and its
     * archive's versionCode noted so the one-attempt marker has a key. A version-only key from an
     * older build never matches: the wait restarts, the safe direction.
     */
    private fun noteCandidateSeen() {
        val snapshot = store.read()
        val version = snapshot.candidateVersion
        val digest = snapshot.candidateDigest
        if (!snapshot.candidateReady || version.isEmpty() || digest.isEmpty()) return
        val key = UpdateRules.seenKey(version, digest)
        val code = if (snapshot.candidateCode == 0) {
            verifier.archiveFacts(File(updatesDir(), UpdateRules.assetName(version)))?.versionCode ?: 0
        } else {
            snapshot.candidateCode
        }
        val seen = if (snapshot.firstSeen.containsKey(key)) {
            snapshot.firstSeen
        } else {
            snapshot.firstSeen + (key to System.currentTimeMillis())
        }
        if (seen == snapshot.firstSeen && code == snapshot.candidateCode) return
        write {
            it.copy(
                firstSeen = UpdateRules.seenOnly(seen, version, digest),
                candidateCode = if (code > 0) code else it.candidateCode,
            )
        }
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
                candidateCode = 0,
                firstSeen = emptyMap(),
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

    /** Whether the system still holds the session: null when the read itself failed (not an answer). */
    private fun sessionHeld(sessionId: Int): Boolean? = try {
        app.packageManager.packageInstaller.getSessionInfo(sessionId) != null
    } catch (e: Exception) {
        null
    }

    private fun sessions(): List<PackageInstaller.SessionInfo> = try {
        app.packageManager.packageInstaller.mySessions.orEmpty()
    } catch (e: Exception) {
        emptyList()
    }

    /** Rule 3: one read of `releases/latest`, then rule 4's candidate, download and verify (rule 5). */
    private fun check() {
        if (job?.isActive == true) return
        val snapshot = try {
            store.read()
        } catch (e: Exception) {
            return
        }
        if (snapshot.mode == UpdateMode.Off) return
        job = scope.launch {
            try {
                startup?.join()
                gate.withLock { checkLocked(explicit = false) }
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

    private suspend fun checkLocked(explicit: Boolean) {
        // Off may have been chosen while this waited for the gate: then it makes no request. The
        // bare home's tap is an explicit ask and checks whatever the mode is (rule 10).
        if (!explicit && store.read().mode == UpdateMode.Off) return
        currentCoroutineContext().ensureActive()
        // A new check is newer news than any recheck's words.
        confirmNotice = null
        transient = UpdatePhase.Checking
        // A failed install's row stays (rule 6's one attempt is spent); a check's own failure is fresh.
        write { snapshot ->
            if (snapshot.keepInstallFailure()) snapshot else snapshot.copy(failedKind = "", failedText = "")
        }
        val today = today()
        when (val latest = client.latest()) {
            is Latest.Failed -> {
                // 403/429 and every other failure: tomorrow at the soonest (rule 3). A ready
                // candidate's row (or a failed install's) outlives a check that couldn't run.
                Telemetry.warn("update.check_failed", null, checkAttrs(latest))
                write { snapshot ->
                    if (snapshot.candidateReady) {
                        snapshot.copy(checkedDay = today)
                    } else {
                        snapshot.copy(checkedDay = today, failedKind = "check", failedText = "")
                    }
                }
            }
            is Latest.Found -> handleRelease(latest, today)
        }
    }

    /** A failed install's row outlives a check: its one attempt is spent, and a hold is the way back. */
    private fun UpdateSnapshot.keepInstallFailure(): Boolean = failedKind == "install" && candidateReady

    private suspend fun handleRelease(latest: Latest.Found, today: Int) {
        // Rules 2 and 4 in one pure decision: the tag's version, whether it is newer, its asset.
        val decision = UpdateRules.release(latest.tag, latest.assets, BuildConfig.VERSION_NAME)
        val snapshot = store.read()
        // Rule 6's 6 h: a candidate is only kept while GitHub still names its tag with the same
        // digest; a pulled or changed release is dropped here, before any screen-off can install it.
        when (val verdict = UpdateRules.candidateVerdict(snapshot.candidateVersion, snapshot.candidateDigest, decision)) {
            CandidateVerdict.Confirmed -> {
                transient = null
                write {
                    it.copy(
                        checkedDay = today,
                        latestVersion = UpdateRules.versionOfTag(latest.tag) ?: it.latestVersion,
                    )
                }
            }
            is CandidateVerdict.Fetch -> {
                // Rule 8: dropCandidate gives up the pending confirmation's session with the file.
                dropCandidate()
                noteSeen(verdict.version, verdict.asset.digest)
                write { it.copy(checkedDay = today, latestVersion = verdict.version) }
                downloadCandidate(verdict.version, verdict.asset, today)
            }
            CandidateVerdict.Unconfirmed -> when (decision) {
                // A tag that isn't v<digits>.<digits>.<digits> is ignored (contract 2).
                ReleaseDecision.Ignored -> finishCheck(today, latest = null)
                is ReleaseDecision.Newest -> finishCheck(today, latest = decision.version)
                is ReleaseDecision.Unusable -> {
                    // Rule 4 needs the named asset with a digest; without one there is nothing to
                    // download, and any candidate the newest release no longer confirms is dropped.
                    Telemetry.warn("update.check_failed", null, mapOf("type" to "no_asset"))
                    abandonPendingConfirm()
                    write {
                        it.copy(
                            checkedDay = today,
                            latestVersion = decision.version,
                            failedKind = "check",
                            failedText = "",
                            candidateVersion = "",
                            candidateReady = false,
                            candidateDigest = "",
                            candidateCode = 0,
                            firstSeen = emptyMap(),
                        )
                    }
                    deleteStray(null)
                }
                // The candidate's tag is no longer the latest: another digest, or a tag below it.
                is ReleaseDecision.Found -> finishCheck(today, latest = decision.version)
            }
        }
    }

    /**
     * Rule 6's pull: a candidate the newest release no longer confirms is dropped without a word,
     * file and all, and no automatic attempt is spent on it. Its pending confirmation goes too.
     */
    private fun dropCandidate() {
        abandonPendingConfirm()
        val snapshot = store.read()
        if (snapshot.candidateVersion.isEmpty() && !snapshot.candidateReady) return
        write {
            it.copy(
                candidateVersion = "",
                candidateReady = false,
                candidateDigest = "",
                candidateCode = 0,
                firstSeen = emptyMap(),
            )
        }
        deleteStray(null)
    }

    /** Rule 6: the first wall time this device saw that exact file; later sightings keep it. */
    private fun noteSeen(version: String, digest: String) {
        if (version.isEmpty() || digest.isEmpty()) return
        val key = UpdateRules.seenKey(version, digest)
        val snapshot = store.read()
        if (snapshot.firstSeen.containsKey(key)) return
        write { it.copy(firstSeen = it.firstSeen + (key to System.currentTimeMillis())) }
    }

    private suspend fun downloadCandidate(version: String, asset: ReleaseAsset, today: Int) {
        if (UpdateRules.downloadTried(store.read().failedTag, store.read().failedDay, version, today)) {
            // Rule 5: a download that didn't check out isn't tried again that day.
            transient = null
            write { it.copy(failedKind = "download", failedText = "") }
            return
        }
        // A download is newer news than any recheck's words.
        confirmNotice = null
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
                                    candidateCode = verdict.archive.versionCode,
                                    firstSeen = UpdateRules.seenOnly(it.firstSeen, version, asset.digest),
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
                candidateCode = 0,
                firstSeen = emptyMap(),
            )
        }
        deleteStray(null)
    }

    private fun finishCheck(today: Int, latest: String?) {
        // Rule 8: the candidate goes, so its session and pending confirmation go with it.
        abandonPendingConfirm()
        transient = null
        write {
            it.copy(
                checkedDay = today,
                latestVersion = latest ?: it.latestVersion,
                candidateVersion = "",
                candidateReady = false,
                candidateDigest = "",
                candidateCode = 0,
                firstSeen = emptyMap(),
                failedKind = "",
                failedText = "",
            )
        }
        deleteStray(null)
    }

    /** A verified candidate on disk: the one file an install ever reads. */
    private data class ReadyCandidate(val version: String, val apk: File, val digest: String)

    private fun readyCandidate(snapshot: UpdateSnapshot): ReadyCandidate? {
        val version = snapshot.candidateVersion
        if (!snapshot.candidateReady || version.isEmpty()) return null
        val apk = File(updatesDir(), UpdateRules.assetName(version))
        if (!apk.isFile) return null
        return ReadyCandidate(version, apk, snapshot.candidateDigest)
    }

    /** Rule 7: the same verify as the download (rules 4-5), then the session; repeatable. */
    private fun installRequested(trigger: UpdateTrigger) {
        if (job?.isActive == true) return
        val snapshot = try {
            store.read()
        } catch (e: Exception) {
            return
        }
        if (!UpdateRules.modeAllows(snapshot.mode, trigger)) return
        val ready = readyCandidate(snapshot)
        if (ready == null) {
            // A hold with nothing verified asks for a check (rule 7).
            check()
            return
        }
        if (!canInstall()) {
            publish()
            return
        }
        job = scope.launch {
            try {
                startup?.join()
                gate.withLock { installLocked(ready.apk, ready.version, ready.digest, trigger) }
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

    /**
     * Rule 6's trigger, straight from the screen-off broadcast: decided again under the gate, with
     * the stored session's state, and silence is the answer whenever any condition is missing.
     */
    private fun autoAttempt() {
        if (job?.isActive == true) return
        job = scope.launch {
            try {
                startup?.join()
                gate.withLock { installIfAutomatic() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                autoEvent(e.javaClass.simpleName, warn = true)
            } finally {
                publish()
            }
        }
    }

    private suspend fun installIfAutomatic() {
        val snapshot = store.read()
        if (!UpdateRules.modeAllows(snapshot.mode, UpdateTrigger.Auto)) return
        val ready = readyCandidate(snapshot) ?: return
        if (!canInstall()) return
        val alive = snapshot.sessionId != -1 && sessionInfo(snapshot.sessionId) != null
        val now = System.currentTimeMillis()
        val allowed = UpdateRules.autoInstall(
            state = currentState(sessionAlive = alive),
            now = now,
            screenOff = true,
            canInstall = canInstall(),
        )
        if (!allowed) return
        // Rule 6's last ask, only for the automatic trigger: the candidate must still be GitHub's
        // newest release with the same digest. A failure waits an hour, so a dead network cannot
        // ask at every screen-off; nothing is burned and nothing installs either way.
        if (!UpdateRules.autoAskAllowed(snapshot.autoAskFailedMs, now)) return
        when (val latest = client.latest()) {
            is Latest.Failed -> {
                write { it.copy(autoAskFailedMs = System.currentTimeMillis()) }
                return
            }
            is Latest.Found -> {
                val decision = UpdateRules.release(latest.tag, latest.assets, BuildConfig.VERSION_NAME)
                val confirmed =
                    UpdateRules.candidateVerdict(ready.version, ready.digest, decision) == CandidateVerdict.Confirmed
                write { it.copy(autoAskFailedMs = 0L) }
                if (!confirmed) {
                    // The answer is applied exactly as a daily check's would be (keep, replace or
                    // drop the candidate); the automatic install does not happen.
                    handleRelease(latest, today())
                    return
                }
            }
        }
        // The defensive twin of the check inside the commit: never even create a session for it.
        if (screenInteractive()) return
        installLocked(ready.apk, ready.version, ready.digest, UpdateTrigger.Auto)
    }

    /**
     * Rule 10: the bare home's explicit tap, whatever the mode is. Nothing verified is checked for
     * and downloaded now, then the same install function runs; one ask, one check, one install.
     */
    fun updateNow() {
        // The bare home's own press is newer news than any recheck's words.
        confirmNotice = null
        publish()
        if (job?.isActive == true) return
        if (!canInstall()) {
            publish()
            return
        }
        job = scope.launch {
            try {
                startup?.join()
                gate.withLock {
                    if (readyCandidate(store.read()) == null) checkLocked(explicit = true)
                    val ready = readyCandidate(store.read())
                    if (ready != null) {
                        installLocked(ready.apk, ready.version, ready.digest, UpdateTrigger.Explicit)
                    }
                }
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
                if (transient == UpdatePhase.Checking || transient == UpdatePhase.Downloading) {
                    transient = null
                }
                publish()
            }
        }
    }

    private suspend fun installLocked(apk: File, version: String, digest: String, trigger: UpdateTrigger) {
        transient = null
        // A new install is newer news than any recheck's words.
        confirmNotice = null
        // A. The guards first: a hold cancelled by Off changes nothing at all, not even a session.
        currentCoroutineContext().ensureActive()
        if (!UpdateRules.modeAllows(store.read().mode, trigger)) return
        stopRefused = false
        // B. At most one live session of ours, ever: a stored one that is alive is only *stopped*
        // by this hold; it is never abandoned and replaced in the same step. The automatic trigger
        // never stops anything: a live session is rule 6's "do nothing, silently".
        val stored = store.read()
        if (stored.sessionId != -1 && sessionInfo(stored.sessionId) != null) {
            if (trigger == UpdateTrigger.Auto) return
            // Off or a cancel between the guards and the abandon: still nothing changes.
            currentCoroutineContext().ensureActive()
            if (!UpdateRules.modeAllows(store.read().mode, trigger)) return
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
            sessionOrigin = null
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
        if (stored.sessionId != -1) {
            sessionOrigin = null
            write { it.copy(sessionId = -1) }
        }
        // C. No stored session is alive: verify, then create and commit this hold's own session.
        when (val verdict = verify(apk, version, digest)) {
            is Verdict.Bad -> {
                // No facts, no install (rule 5): the file is dropped and the tag waits for tomorrow.
                apk.delete()
                Telemetry.warn("update.verify_failed", null, mapOf("reason" to UpdateRules.verifyCode(verdict.problem)))
                if (trigger == UpdateTrigger.Auto) autoEvent("verify", warn = true)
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
                    // Note 3, and rule 6's last look at the screen: nothing may have changed since
                    // the ask began — Off, a cancelled job, Automatic gone, or the screen back on.
                    val stillAllowed = context.isActive &&
                        UpdateRules.modeAllows(store.read().mode, trigger) &&
                        (trigger != UpdateTrigger.Auto || !screenInteractive())
                    if (!stillAllowed) {
                        stopped = true
                        false
                    } else {
                        // This session is the origin of any confirmation Intent the system returns for it.
                        sessionOrigin = SessionOrigin(version, digest)
                        // The automatic install ends with the system killing this process: the
                        // sleep flag must be on disk before that, not left to the activity's stop
                        // (which may not have been delivered yet). Only when Opagent's home was the
                        // started screen; another app in front writes nothing.
                        if (trigger == UpdateTrigger.Auto && HomeInFront.homeStarted) {
                            HomeInFront.markSleepingInFront(app)
                        }
                        // Rule 6/9: the attempted versionCode is on disk before the session commits;
                        // for an automatic attempt that marker is the one attempt this code gets.
                        val marked = write {
                            it.copy(
                                attemptedCode = archive.versionCode,
                                attemptedFromCode = BuildConfig.VERSION_CODE,
                                sessionId = sessionId,
                                autoAttemptCode = if (trigger == UpdateTrigger.Auto) {
                                    archive.versionCode
                                } else {
                                    it.autoAttemptCode
                                },
                                failedKind = "",
                                failedText = "",
                            )
                        }
                        if (!marked) storageRefused = true
                        marked
                    }
                }
                if (!committed) sessionOrigin = null
                if (committed) {
                    installing = true
                    Telemetry.event("update.install", mapOf("result" to "committed"))
                    if (trigger == UpdateTrigger.Auto) autoEvent("committed")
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
                    if (trigger == UpdateTrigger.Auto) {
                        autoEvent(if (storageRefused) "storage" else "refused", warn = true)
                    }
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
            check()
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

    /** Rule 6's last look: true means the screen is on (or unreadable), so nothing installs. */
    private fun screenInteractive(): Boolean = try {
        app.getSystemService(PowerManager::class.java)?.isInteractive ?: true
    } catch (e: Exception) {
        true
    }

    private fun currentState(sessionAlive: Boolean = false): UpdateState {
        val snapshot = try {
            store.read()
        } catch (e: Exception) {
            UpdateSnapshot()
        }
        return UpdateState(
            mode = snapshot.mode,
            installedVersionName = BuildConfig.VERSION_NAME,
            installedVersionCode = BuildConfig.VERSION_CODE,
            canInstall = canInstall(),
            phase = UpdateRules.phase(
                transient = transient,
                pendingConfirm = pendingConfirm != null,
                installing = installing,
                stopRefused = stopRefused,
                waiting = waiting,
                failedKind = snapshot.failedKind,
                candidateReady = snapshot.candidateReady,
                candidateVersion = snapshot.candidateVersion,
            ),
            latestVersion = snapshot.latestVersion,
            candidateVersion = snapshot.candidateVersion,
            candidateReady = snapshot.candidateReady,
            candidateCode = snapshot.candidateCode,
            firstSeenMs = snapshot.firstSeen[UpdateRules.seenKey(snapshot.candidateVersion, snapshot.candidateDigest)] ?: 0L,
            autoAttemptCode = snapshot.autoAttemptCode,
            sessionAlive = sessionAlive,
            failure = UpdateRules.failure(snapshot.failedKind, snapshot.failedText, snapshot.candidateReady),
            checkedToday = snapshot.checkedDay == today(),
        )
    }

    private fun publish() {
        val state = currentState()
        val now = System.currentTimeMillis()
        val notice = confirmNotice
        _row.value = try {
            if (notice != null) {
                // A recheck's whole story is its one line; the tap is offered only when it can retry.
                UpdateRow(notice, if (pendingConfirm != null) UpdateTap.Confirm else UpdateTap.CycleMode, null)
            } else {
                UpdateRules.row(state, now)
            }
        } catch (e: Exception) {
            _row.value
        }
        _status.value = try {
            notice ?: UpdateRules.safeModeStatus(state, now)
        } catch (e: Exception) {
            _status.value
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
