package com.folio.launcher.update

import android.content.Context
import android.content.IntentSender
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
import kotlinx.coroutines.launch

/**
 * Wires the updater's edges to its values (contract 3-13). Owned by [FolioApp] in normal and bare
 * mode alike, it exposes the row as one [StateFlow] and runs at most one check, download or install
 * at a time on its own scope. Nothing here may take Home down: every entry point is wrapped, the
 * network and the system are only reached from that scope, and a mode of Off makes no request.
 */
class UpdateController(context: Context) {
    private val app = context.applicationContext ?: context
    private val store = UpdateStore(app)
    private val client = ReleasesClient()
    private val verifier = ApkVerifier(app)
    private val installer = ApkInstaller(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Checking or downloading, while it lasts; the store holds everything else. */
    @Volatile
    private var transient: UpdatePhase? = null

    /** The system's pending confirmation sheet, kept only in memory: after a death the row falls back. */
    @Volatile
    private var pendingConfirm: IntentSender? = null

    /** The one check, download or install under way (contract: one at a time). */
    @Volatile
    private var job: Job? = null

    /** Rule 11's file and session cleanup, started once; a check waits for it. */
    @Volatile
    private var tidy: Job? = null

    private val _row = MutableStateFlow(UpdateRules.row(currentState(), System.currentTimeMillis()))

    /** The Updates row: its words, and what its tap and hold do (contract's "Settings row" list). */
    val row: StateFlow<UpdateRow> = _row

    /**
     * Rule 9 at the first moment of the process: a stored attempt is judged by the installed
     * versionCode. Rule 11's stale sessions and files follow on the IO scope.
     */
    fun start() {
        runCatching { reconcile() }
        tidy = scope.launch { runCatching { housekeeping() } }
        publish()
    }

    /** Every resume, in the normal home, Settings or the bare home: today's check, if due (rule 3). */
    fun onResume() {
        val snapshot = try {
            store.read()
        } catch (e: Exception) {
            return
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

    /** The confirm sheet to launch, if the system left one; the row falls back once it is taken. */
    fun takeConfirm(): IntentSender? {
        val sender = pendingConfirm ?: return null
        pendingConfirm = null
        publish()
        return sender
    }

    /** Back from the system's confirm sheet: its result broadcast is on its way. */
    fun onConfirmReturned() {
        publish()
    }

    /** Called by [UpdateInstallReceiver] on whatever thread the broadcast lands (rule 8, 9). */
    fun onInstallResult(status: Int, message: String?, confirm: IntentSender?) {
        runCatching {
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    pendingConfirm = confirm
                    transient = null
                    // The system wants one tap on its own sheet; the row offers it, never unprompted.
                    Telemetry.event("update.install", mapOf("result" to "pending"))
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    // The process is about to be replaced: the next start judges it (rule 9).
                    Telemetry.event("update.install", mapOf("result" to "success"))
                }
                else -> {
                    val failure = installFailureOf(status)
                    pendingConfirm = null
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
            publish()
        }
    }

    /** Rule 9: ">=" attempted means it installed; otherwise it didn't, and the row says so. */
    private fun reconcile() {
        val snapshot = store.read()
        if (snapshot.attemptedCode == 0) return
        val installed = BuildConfig.VERSION_CODE
        if (UpdateRules.didInstall(installed, snapshot.attemptedCode)) {
            Telemetry.event(
                "update.installed",
                mapOf("from" to snapshot.attemptedFromCode, "to" to installed),
            )
            write {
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
        } else {
            // A session the system still holds may yet answer (its pending broadcast arrives after
            // this start); only a session that is gone is judged a failure here.
            val alive = snapshot.sessionId != -1 && sessions().any { it.sessionId == snapshot.sessionId }
            if (!alive) {
                write {
                    it.copy(
                        attemptedCode = 0,
                        attemptedFromCode = 0,
                        sessionId = -1,
                        failedKind = "install",
                        failedText = "the phone didn't install it",
                    )
                }
            }
        }
    }

    /** Rule 11: abandon this app's stale sessions, delete files that aren't the current candidate. */
    private fun housekeeping() {
        val snapshot = store.read()
        for (session in sessions()) {
            if (session.sessionId != snapshot.sessionId) {
                runCatching { app.packageManager.packageInstaller.abandonSession(session.sessionId) }
            }
        }
        val keep = if (snapshot.candidateReady && snapshot.candidateVersion.isNotEmpty()) {
            UpdateRules.assetName(snapshot.candidateVersion)
        } else {
            null
        }
        deleteStray(keep)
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
                tidy?.join()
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
            }
            Download.Ok -> {
                val problem = verify(part, version, asset.digest)
                if (problem != null) {
                    part.delete()
                    transient = null
                    Telemetry.warn("update.verify_failed", null, mapOf("reason" to UpdateRules.verifyCode(problem)))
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
                } else {
                    val kept = File(updatesDir(), UpdateRules.assetName(version))
                    val renamed = part.renameTo(kept)
                    transient = null
                    if (!renamed) {
                        part.delete()
                        Telemetry.warn("update.verify_failed", null, mapOf("reason" to "storage"))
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
                transient = null
                val problem = verify(apk, version, snapshot.candidateDigest)
                if (problem != null) {
                    apk.delete()
                    Telemetry.warn("update.verify_failed", null, mapOf("reason" to UpdateRules.verifyCode(problem)))
                    write {
                        it.copy(
                            candidateVersion = "",
                            candidateReady = false,
                            candidateDigest = "",
                            failedKind = "download",
                            failedText = "",
                            failedTag = version,
                            failedDay = today(),
                        )
                    }
                    return@launch
                }
                val code = verifier.archiveFacts(apk)?.versionCode ?: BuildConfig.VERSION_CODE
                val committed = installer.commit(apk) { sessionId ->
                    // Rule 6/9: the attempted versionCode is on disk before the session commits.
                    write {
                        it.copy(
                            attemptedCode = code,
                            attemptedFromCode = BuildConfig.VERSION_CODE,
                            sessionId = sessionId,
                            failedKind = "",
                            failedText = "",
                        )
                    }
                }
                if (committed) {
                    Telemetry.event("update.install", mapOf("result" to "committed"))
                } else {
                    Telemetry.warn("update.install", null, mapOf("result" to "refused"))
                    write {
                        it.copy(
                            attemptedCode = 0,
                            attemptedFromCode = 0,
                            sessionId = -1,
                            failedKind = "install",
                            failedText = "the phone wouldn't start the install",
                        )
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
                publish()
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

    /** Rule 5's comparison for a file on disk: digest, then the archive's facts. */
    private fun verify(file: File, version: String, digest: String): VerifyProblem? {
        val expected = digest.removePrefix("sha256:").trim()
        if (expected.isEmpty()) return VerifyProblem.Digest
        val actual = verifier.sha256(file) ?: return VerifyProblem.Digest
        if (!actual.equals(expected, ignoreCase = true)) return VerifyProblem.Digest
        val installed = verifier.installedFacts() ?: return VerifyProblem.Package
        val archive = verifier.archiveFacts(file) ?: return VerifyProblem.Package
        return UpdateRules.verify(installed, archive, version, digestMatches = true)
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
            snapshot.failedKind.isNotEmpty() -> UpdatePhase.Failed
            snapshot.candidateReady && snapshot.candidateVersion.isNotEmpty() ->
                if (pendingConfirm != null) UpdatePhase.PendingUserAction else UpdatePhase.Ready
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

    private fun write(transform: (UpdateSnapshot) -> UpdateSnapshot) {
        try {
            store.write(transform(store.read()))
        } catch (e: Exception) {
            // The old snapshot stays; the next publish shows what is on disk.
        }
        publish()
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
