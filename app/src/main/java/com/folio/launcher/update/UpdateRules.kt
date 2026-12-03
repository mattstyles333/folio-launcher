package com.folio.launcher.update

/**
 * The updater's decisions, as values (contract folio-updater 2026-11-29, rules 1-13): no Android,
 * no network, no clock of its own. The controller turns the stored snapshot and the installed build
 * into an [UpdateState], and this object turns that and `now` into the row's words and the two
 * things a finger on it does. [autoInstall] is the whole Automatic decision (rule 6), one function
 * of the state, `now`, the screen-off trigger and the install permission.
 */
enum class UpdateMode { Off, Ask, Automatic }

/** What the row is doing right now; [UpdatePhase.Failed] is told apart by the failure's kind. */
enum class UpdatePhase { Idle, Checking, Downloading, Ready, PendingUserAction, Installing, Waiting, Stopping, Failed }

/** Why the last attempt stopped: a check, the download's verification, or the install itself. */
enum class FailureKind { Check, Download, Install }

data class UpdateFailure(val kind: FailureKind, val reason: String = "")

/**
 * What the controller knows when it draws the row. [installedVersionName] and
 * [installedVersionCode] are this running build; [canInstall] is the system's
 * `canRequestPackageInstalls()`; [checkedToday] is a check that landed or failed today.
 */
data class UpdateState(
    val mode: UpdateMode = UpdateMode.Off,
    /** The engine's one switch (the panel's Automatic toggle); [mode] is only the old row's. */
    val automatic: Boolean = false,
    val installedVersionName: String = "",
    val installedVersionCode: Int = 0,
    val canInstall: Boolean = false,
    val phase: UpdatePhase = UpdatePhase.Idle,
    /** The newest release tag's version, "" before any check. */
    val latestVersion: String = "",
    /** The downloaded, verified version waiting to install, "" when there is none. */
    val candidateVersion: String = "",
    /** The verified file is still on disk and ready (false clears [candidateVersion]'s claim). */
    val candidateReady: Boolean = false,
    /** The candidate's file is on disk right now: an install reads it, and only it. */
    val candidateOnDisk: Boolean = false,
    /** The candidate's own versionCode, read from the verified archive; 0 when unknown. */
    val candidateCode: Int = 0,
    /** Wall time this device first saw the candidate's tag; 0 when it has not been noted. */
    val firstSeenMs: Long = 0L,
    /** The versionCode an automatic attempt was ever committed for (rule 6); 0 before any. */
    val autoAttemptCode: Int = 0,
    /** A stored install session is alive: filled only for the automatic decision (rule 6). */
    val sessionAlive: Boolean = false,
    val failure: UpdateFailure? = null,
    val checkedToday: Boolean = false,
    /** Wall time of the last check that landed or failed; 0 before any ("not checked yet"). */
    val checkedAtMs: Long = 0L,
)

/** What a tap does (contract: "Tap cycles the mode"; the two exceptions ask the system). */
enum class UpdateTap { CycleMode, OpenInstallPermission, Confirm, None }

/** What a hold does (contract: Update now / try again / check now when up to date). */
enum class UpdateHold { InstallNow, CheckNow, None }

/** The three things the Settings panel's buttons ask for; also the one running, if any. */
enum class UpdateStep { Check, Download, Install }

/**
 * The Settings panel, decided from [UpdateState] alone (one switch, one status line, three
 * buttons). [busy] is the step running now: its button shows the spinner and the others wait.
 * [canDownload] means a newer release is known and not yet downloaded; [canInstall] that a
 * verified file is on disk. [needsPermission] means the last install ask found the one-time
 * "install unknown apps" allow missing; [needsConfirm] that Android's own sheet wants a tap.
 */
data class UpdatePanel(
    val automatic: Boolean = false,
    val status: String = "",
    val canCheck: Boolean = true,
    val canDownload: Boolean = false,
    val canInstall: Boolean = false,
    val busy: UpdateStep? = null,
    val needsPermission: Boolean = false,
    val needsConfirm: Boolean = false,
)

/** Why an install is being asked for (rule 6/7): a finger on the row, an automatic screen-off, or
 * the bare home's explicit Update button (which acts whatever the mode is). The install function is
 * one; this only says which guards apply.
 */
enum class UpdateTrigger { Manual, Auto, Explicit }

/** What a check's answer does to the verified candidate already on disk (rule 6's 6 h). */
sealed interface CandidateVerdict {
    /** The same tag and digest: the file stays, and its 6 h keeps running from first sight. */
    data object Confirmed : CandidateVerdict

    /** A higher release: the old candidate and file go, and this one is fetched (its 6 h starts now). */
    data class Fetch(val version: String, val asset: ReleaseAsset) : CandidateVerdict

    /** The tag is gone, moved, or its asset changed: the candidate and file go, silently. */
    data object Unconfirmed : CandidateVerdict
}

data class UpdateRow(val text: String, val tap: UpdateTap, val hold: UpdateHold?)

/** One asset of a release: its name, size, `browser_download_url` and `sha256:<hex>` digest. */
data class ReleaseAsset(val name: String, val size: Long, val url: String, val digest: String)

/** Rule 4's decision for one release: what the tag is, and whether its APK is the one to take. */
sealed interface ReleaseDecision {
    /** The tag isn't `v<digits>.<digits>.<digits>`: ignored (rule 2). */
    data object Ignored : ReleaseDecision

    /** The tag is at or below the installed build: nothing to download. */
    data class Newest(val version: String) : ReleaseDecision

    /** Newer, but its `folio-<version>.apk` is missing, has no sha256 digest or isn't https. */
    data class Unusable(val version: String) : ReleaseDecision

    /** Newer, with the one asset and digest to download. */
    data class Found(val version: String, val asset: ReleaseAsset) : ReleaseDecision
}

/** The assets and signatures an archive on disk carries, read by the verifier edge. */
data class ArchiveFacts(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val signerHashes: Set<String>,
)

/** The installed Opagent's facts, from PackageManager. */
data class InstalledFacts(
    val packageName: String,
    val versionCode: Int,
    val signerHashes: Set<String>,
)

enum class VerifyProblem { Digest, Package, VersionCode, VersionName, Signer }

/** How the system's install status reads to a person (rule 9), Play Protect and Auto Blocker too. */
enum class InstallFailure { Blocked, Aborted, Invalid, Conflict, Storage, Incompatible, Timeout, Other }

object UpdateRules {

    /** The tag's version, "2.5.5" for "v2.5.5"; null for anything else, which is ignored (rule 2). */
    private val TAG = Regex("""v(\d+)\.(\d+)\.(\d+)""")

    fun versionOfTag(tag: String): String? {
        val match = TAG.matchEntire(tag.trim()) ?: return null
        return "${match.groupValues[1]}.${match.groupValues[2]}.${match.groupValues[3]}"
    }

    /** "2.5.10" is above "2.5.9": each dot-separated part compared as a number. */
    fun isNewer(candidate: String, installed: String): Boolean {
        val a = candidate.split(".")
        val b = installed.split(".")
        for (index in 0 until maxOf(a.size, b.size)) {
            val left = a.getOrNull(index)?.toIntOrNull() ?: 0
            val right = b.getOrNull(index)?.toIntOrNull() ?: 0
            if (left != right) return left > right
        }
        return false
    }

    /** The one asset a release must carry for version: `folio-2.5.5.apk` (contract facts). */
    fun assetName(version: String): String = "folio-$version.apk"

    /**
     * Rules 2 and 4, pure: the release's tag against the installed build, and its one asset. The
     * asset must be named [assetName], carry a `sha256:` digest and be an https URL; anything else
     * is not a candidate to download.
     */
    fun release(tag: String, assets: List<ReleaseAsset>, installedVersion: String): ReleaseDecision {
        val version = versionOfTag(tag) ?: return ReleaseDecision.Ignored
        if (!isNewer(version, installedVersion)) return ReleaseDecision.Newest(version)
        val asset = assets.firstOrNull { it.name == assetName(version) }
        if (asset == null || !asset.digest.startsWith("sha256:", ignoreCase = true) ||
            !asset.url.startsWith("https://", ignoreCase = true)
        ) {
            return ReleaseDecision.Unusable(version)
        }
        return ReleaseDecision.Found(version, asset)
    }

    /** Rule 5: a tag whose download didn't check out is not tried again that day. */
    fun downloadTried(failedTag: String, failedDay: Int, version: String, today: Int): Boolean =
        failedTag == version && failedDay == today

    /** Off -> Ask -> Automatic -> Off (rule 1); a 2.5.4 store's Off or Ask reads unchanged. */
    fun nextMode(mode: UpdateMode): UpdateMode = when (mode) {
        UpdateMode.Off -> UpdateMode.Ask
        UpdateMode.Ask -> UpdateMode.Automatic
        UpdateMode.Automatic -> UpdateMode.Off
    }

    /**
     * Whether the switch still allows this install at the last moment before the session commits
     * (rule 6, note 3): the panel's install button is its own ask whatever the switch says, an
     * automatic install needs Automatic still, and the bare home's explicit tap is its own ask too.
     */
    fun installAllowed(automatic: Boolean, trigger: UpdateTrigger): Boolean = when (trigger) {
        UpdateTrigger.Manual -> true
        UpdateTrigger.Auto -> automatic
        UpdateTrigger.Explicit -> true
    }

    /** Rule 6's 6 h: how long a tag must have been known before an automatic install. */
    const val AUTO_AGE_MS: Long = 6L * 60L * 60L * 1000L

    /** How long a failed pre-install ask waits before another: a dead network must not ask every time. */
    const val AUTO_ASK_BACKOFF_MS: Long = 60L * 60L * 1000L

    /**
     * Rule 6's last check: true when no ask has failed, the clock read backwards, or the last
     * failure is at least [AUTO_ASK_BACKOFF_MS] old.
     */
    fun autoAskAllowed(lastFailedMs: Long, now: Long): Boolean =
        lastFailedMs <= 0L || now < lastFailedMs || now - lastFailedMs >= AUTO_ASK_BACKOFF_MS

    /** Rule 6's first-sight key: one exact file (version and digest), never just its tag. */
    fun seenKey(version: String, digest: String): String = "$version|$digest"

    /** Rule 6's map, kept small: only the current candidate's exact file keeps a sighting. */
    fun seenOnly(seen: Map<String, Long>, version: String, digest: String): Map<String, Long> =
        if (version.isEmpty() || digest.isEmpty()) emptyMap() else seen.filterKeys { it == seenKey(version, digest) }

    /**
     * How long this device has known [firstSeenMs], in wall time. A clock that reads earlier than
     * the first sighting reads as 0 (rule 6): the age never runs backwards into an install.
     */
    fun ageOf(firstSeenMs: Long, now: Long): Long =
        if (firstSeenMs <= 0L || now <= firstSeenMs) 0L else now - firstSeenMs

    /** Rule 6's age condition: the tag has been known for at least [AUTO_AGE_MS]. */
    fun agePassed(firstSeenMs: Long, now: Long): Boolean = ageOf(firstSeenMs, now) >= AUTO_AGE_MS

    /** The wall time the 6 h end at; with no sighting yet, six hours from [now]. */
    fun waitEnd(firstSeenMs: Long, now: Long): Long =
        (if (firstSeenMs <= 0L) now else firstSeenMs) + AUTO_AGE_MS

    /**
     * Rule 6, the whole Automatic decision, pure: an install happens only when every condition
     * holds. Anything missing is a silent no. The caller re-checks the screen right before the
     * commit, and [UpdateState.sessionAlive] is filled by the caller from the stored session.
     */
    fun autoInstall(
        state: UpdateState,
        now: Long,
        screenOff: Boolean,
        canInstall: Boolean,
    ): Boolean {
        if (!screenOff || !canInstall) return false
        if (!state.automatic) return false
        if (!state.candidateReady || state.candidateVersion.isEmpty()) return false
        if (state.candidateCode <= 0 || state.candidateCode <= state.installedVersionCode) return false
        if (state.sessionAlive) return false
        // One automatic attempt per versionCode, ever (rule 6), whatever its outcome.
        if (state.autoAttemptCode == state.candidateCode) return false
        // Never over a check, a download, the system's own tap or a committed session.
        when (state.phase) {
            UpdatePhase.Checking, UpdatePhase.Downloading, UpdatePhase.PendingUserAction,
            UpdatePhase.Installing, UpdatePhase.Waiting, UpdatePhase.Stopping -> return false
            else -> Unit
        }
        return agePassed(state.firstSeenMs, now)
    }

    /**
     * What a check's answer means for the verified candidate already on disk (rule 6's 6 h): the
     * candidate survives only while GitHub still names its tag with the same digest.
     */
    fun candidateVerdict(
        candidateVersion: String,
        candidateDigest: String,
        decision: ReleaseDecision,
    ): CandidateVerdict = when {
        decision !is ReleaseDecision.Found -> CandidateVerdict.Unconfirmed
        decision.version == candidateVersion && decision.asset.digest == candidateDigest ->
            CandidateVerdict.Confirmed
        // A higher version than the candidate (or any release when there is none): fetch it.
        candidateVersion.isEmpty() || isNewer(decision.version, candidateVersion) ->
            CandidateVerdict.Fetch(decision.version, decision.asset)
        // The same tag with another digest, or a tag the newest release has moved below.
        else -> CandidateVerdict.Unconfirmed
    }

    /**
     * The bare home's status line: the Settings row's plain words, without its tap and hold
     * instructions (the button below it is the one thing to press there).
     */
    fun safeModeStatus(state: UpdateState, now: Long): String {
        if (!state.canInstall) return "Allow Opagent to install updates: tap."
        return when {
            state.phase == UpdatePhase.PendingUserAction -> "Tap to finish the update."
            state.phase == UpdatePhase.Installing -> "Installing ${state.candidateVersion}…"
            state.phase == UpdatePhase.Stopping || state.phase == UpdatePhase.Waiting ->
                "The update is waiting. Tap to start it again."
            state.phase == UpdatePhase.Downloading -> "Getting ${state.latestVersion}..."
            state.phase == UpdatePhase.Checking -> "Checking for updates…"
            state.failure?.kind == FailureKind.Check -> "Couldn't check today."
            state.failure?.kind == FailureKind.Download -> "That download didn't check out."
            state.failure?.kind == FailureKind.Install ->
                "The update didn't install: ${state.failure.reason}."
            state.phase == UpdatePhase.Ready -> "${state.candidateVersion} is ready."
            !state.checkedToday -> "Tap to check for updates."
            else -> "Opagent ${state.installedVersionName} is the newest."
        }
    }

    /**
     * The Settings panel: the switch's value, one status line and which of the three buttons can be
     * pressed, from the state alone. [note] is the one transient line the engine keeps (a pulled
     * download). Pure: no store, no system, no clock of its own.
     */
    fun panel(
        state: UpdateState,
        needsPermission: Boolean = false,
        note: String? = null,
        now: Long = 0L,
    ): UpdatePanel {
        val busy = busyStep(state)
        // A session the system holds is not a reason to refuse a check: a panel stuck on a lost
        // confirmation still has its refresh. A download and the install wait for that session.
        val committed = state.phase == UpdatePhase.Waiting || state.phase == UpdatePhase.Stopping
        return UpdatePanel(
            automatic = state.automatic,
            status = statusLine(state, note, now),
            canCheck = busy == null && !committed,
            canDownload = busy == null && !committed && state.phase != UpdatePhase.PendingUserAction &&
                canDownload(state),
            canInstall = busy == null && state.phase != UpdatePhase.PendingUserAction && canInstall(state),
            busy = busy,
            needsPermission = needsPermission,
            needsConfirm = state.phase == UpdatePhase.PendingUserAction,
        )
    }

    /** The step running now, or null: its button shows the spinner and the other two wait. */
    fun busyStep(state: UpdateState): UpdateStep? = when (state.phase) {
        UpdatePhase.Checking -> UpdateStep.Check
        UpdatePhase.Downloading -> UpdateStep.Download
        UpdatePhase.Installing -> UpdateStep.Install
        else -> null
    }

    /**
     * A newer release is known and its file isn't already the verified one on disk. A candidate
     * whose file went missing (a cleanup, a wipe) still wants that version: the button takes it again.
     */
    fun canDownload(state: UpdateState): Boolean =
        state.latestVersion.isNotEmpty() &&
            isNewer(state.latestVersion, state.installedVersionName) &&
            !(state.candidateReady && state.candidateOnDisk && state.candidateVersion == state.latestVersion)

    /** A downloaded, verified, newer file is on disk and ready for the install button. */
    fun canInstall(state: UpdateState): Boolean =
        state.candidateReady && state.candidateOnDisk &&
            state.candidateVersion.isNotEmpty() &&
            isNewer(state.candidateVersion, state.installedVersionName)

    /** How long ago a check landed: "just now", "5min ago", "2h ago", "3d ago". */
    fun ageText(ageMs: Long): String {
        if (ageMs < 60_000L) return "just now"
        val minutes = ageMs / 60_000L
        if (minutes < 60L) return "${minutes}min ago"
        val hours = minutes / 60L
        if (hours < 24L) return "${hours}h ago"
        return "${hours / 24L}d ago"
    }

    /** The line a re-confirm says when the candidate is no longer GitHub's latest release. */
    fun pulledNote(version: String): String = "$version was pulled; download deleted"

    /**
     * The panel's one line: the step under way, a pulled download, a failure, a ready file, a known
     * newer release, else the installed build and how long ago it was checked.
     */
    fun statusLine(state: UpdateState, note: String? = null, now: Long = 0L): String {
        when (busyStep(state)) {
            UpdateStep.Check -> return "Checking for updates…"
            UpdateStep.Download ->
                return "Downloading ${state.latestVersion.ifEmpty { state.candidateVersion }}…"
            UpdateStep.Install -> return "Installing ${state.candidateVersion}…"
            null -> Unit
        }
        if (note != null) return note
        val failure = state.failure
        if (failure != null) {
            return when (failure.kind) {
                FailureKind.Check -> "Couldn't check for updates."
                FailureKind.Download -> "That download didn't check out."
                FailureKind.Install -> "The update didn't install: ${failure.reason}."
            }
        }
        if (state.candidateReady && state.candidateOnDisk && state.candidateVersion.isNotEmpty()) {
            return "${state.candidateVersion} ready to install"
        }
        if (canDownload(state)) return "${state.latestVersion} available"
        val checked = if (state.checkedAtMs <= 0L) {
            "not checked yet"
        } else {
            "checked ${ageText((now - state.checkedAtMs).coerceAtLeast(0L))}"
        }
        return "${state.installedVersionName} · up to date · $checked"
    }

    /**
     * Rule 8's recheck in the row's words: [pulled] when GitHub no longer publishes the candidate
     * (its session is given up), otherwise an ask that failed and whose tap can be tried again.
     */
    fun confirmStatus(version: String, pulled: Boolean): String =
        if (pulled) "$version was pulled; nothing installed."
        else "Couldn't reach GitHub to confirm $version; try again."

    /** The system wouldn't give up the old session, so no tap may launch it until one can cancel it. */
    fun confirmBlockedStatus(): String = "Couldn't cancel the old update; try again."

    /** At most one check per calendar day (rule 3); [checkedDay] and [today] are epoch days. */
    fun checkDue(checkedDay: Int, today: Int): Boolean = checkedDay != today

    /** The installed build is at or above the version the system was asked for: it installed (rule 9). */
    fun didInstall(installedCode: Int, attemptedCode: Int): Boolean = installedCode >= attemptedCode

    /**
     * Rule 5, pure: the file's sha256 matched ([digestMatches]) and the archive is Opagent's own
     * package, with a versionCode above the installed one, the tag's versionName and the installed
     * certificates. Null means verified; anything else is the reason it is deleted, never installed.
     */
    fun verify(
        installed: InstalledFacts,
        archive: ArchiveFacts,
        tagVersion: String,
        digestMatches: Boolean,
    ): VerifyProblem? = when {
        !digestMatches -> VerifyProblem.Digest
        archive.packageName != installed.packageName -> VerifyProblem.Package
        archive.versionCode <= installed.versionCode -> VerifyProblem.VersionCode
        archive.versionName != tagVersion -> VerifyProblem.VersionName
        // An unreadable signingInfo reads as no signers: two empty sets must never compare equal.
        installed.signerHashes.isEmpty() || archive.signerHashes.isEmpty() -> VerifyProblem.Signer
        archive.signerHashes != installed.signerHashes -> VerifyProblem.Signer
        else -> null
    }

    /** Names only for `update.verify_failed {reason}` (rule 13). */
    fun verifyCode(problem: VerifyProblem): String = when (problem) {
        VerifyProblem.Digest -> "digest"
        VerifyProblem.Package -> "package"
        VerifyProblem.VersionCode -> "version_code"
        VerifyProblem.VersionName -> "version_name"
        VerifyProblem.Signer -> "signer"
    }

    /**
     * The phase the row draws, from what the controller remembers about the attempt in flight
     * (a check or download, a request for one tap, a committed session, a stop it refused, the one
     * a start found again, a failure, a verified candidate). Values only: no store, no system.
     * A check that couldn't run says nothing while a verified candidate is waiting (its row wins).
     */
    fun phase(
        transient: UpdatePhase?,
        pendingConfirm: Boolean,
        installing: Boolean,
        stopRefused: Boolean,
        waiting: Boolean,
        failedKind: String,
        candidateReady: Boolean,
        candidateVersion: String,
    ): UpdatePhase = when {
        transient != null -> transient
        pendingConfirm && candidateReady && candidateVersion.isNotEmpty() -> UpdatePhase.PendingUserAction
        installing -> UpdatePhase.Installing
        stopRefused -> UpdatePhase.Stopping
        waiting -> UpdatePhase.Waiting
        failedKind.isNotEmpty() && !(failedKind == "check" && candidateReady && candidateVersion.isNotEmpty()) ->
            UpdatePhase.Failed
        candidateReady && candidateVersion.isNotEmpty() -> UpdatePhase.Ready
        else -> UpdatePhase.Idle
    }

    /**
     * The failure the row shows, or null; the store keeps it as a kind name and plain words. A
     * failed check never hides a ready candidate: "Couldn't check today." is for a row with no
     * verified update waiting.
     */
    fun failure(failedKind: String, failedText: String, candidateReady: Boolean = false): UpdateFailure? = when {
        failedKind.isEmpty() -> null
        failedKind == "check" && candidateReady -> null
        else -> UpdateFailure(
            kind = when (failedKind) {
                "check" -> FailureKind.Check
                "download" -> FailureKind.Download
                else -> FailureKind.Install
            },
            reason = failedText,
        )
    }

    /** The system's failure status in plain words (rule 9), with its own message when there is one. */
    fun failureReason(failure: InstallFailure, message: String?): String {
        val plain = when (failure) {
            InstallFailure.Blocked -> "the phone blocked it"
            InstallFailure.Aborted -> "it was stopped before it finished"
            InstallFailure.Invalid -> "the download was damaged"
            InstallFailure.Conflict -> "another Opagent is already installed"
            InstallFailure.Storage -> "there wasn't enough room"
            InstallFailure.Incompatible -> "it doesn't suit this phone"
            InstallFailure.Timeout -> "it took too long"
            InstallFailure.Other -> "the phone didn't take it"
        }
        // The system's own words (Auto Blocker, Play Protect, unknown sources) are the useful part.
        val detail = message?.trim()?.takeIf { it.isNotEmpty() }?.take(140)
        return if (detail == null) plain else "$plain ($detail)"
    }

    /**
     * The row, decided from [state] and [now] (the Automatic mode's 6 h and idle wording read
     * [now]; the words are the contract's).
     */
    fun row(state: UpdateState, now: Long): UpdateRow {
        if (state.mode == UpdateMode.Off) {
            return UpdateRow(
                "Off. Tap to let Opagent check for updates.",
                UpdateTap.CycleMode,
                null,
            )
        }
        // Rule 12: without the one-time "install unknown apps" allow, nothing else is worth saying.
        if (!state.canInstall) {
            return UpdateRow("Allow Opagent to install updates: tap.", UpdateTap.OpenInstallPermission, null)
        }
        if (state.phase == UpdatePhase.PendingUserAction) {
            return UpdateRow("Tap to finish the update.", UpdateTap.Confirm, null)
        }
        // The system has accepted the session and is replacing the APK; Opagent dies at the end of it.
        if (state.phase == UpdatePhase.Installing) {
            return UpdateRow("Installing ${state.candidateVersion}…", UpdateTap.CycleMode, null)
        }
        // A committed session a later start found again: its confirmation Intent is gone, so a hold
        // gives that session up and starts a fresh one from the verified file.
        if (state.phase == UpdatePhase.Waiting) {
            return UpdateRow(
                "The update is waiting. Hold to start it again.",
                UpdateTap.CycleMode,
                UpdateHold.InstallNow,
            )
        }
        // The one live session could not be given up: this hold, and every one after it, only tries
        // that again; no second session is ever created beside it.
        if (state.phase == UpdatePhase.Stopping) {
            return UpdateRow(
                "The phone is still finishing the update. Restart the phone if this stays.",
                UpdateTap.CycleMode,
                UpdateHold.InstallNow,
            )
        }
        if (state.phase == UpdatePhase.Downloading) {
            return UpdateRow("Getting ${state.latestVersion}...", UpdateTap.CycleMode, null)
        }
        val failure = state.failure
        if (failure != null) {
            return when (failure.kind) {
                FailureKind.Check -> UpdateRow("Couldn't check today.", UpdateTap.CycleMode, null)
                FailureKind.Download -> UpdateRow("That download didn't check out.", UpdateTap.CycleMode, null)
                FailureKind.Install -> UpdateRow(
                    "The update didn't install: ${failure.reason}. Hold to try again.",
                    UpdateTap.CycleMode,
                    UpdateHold.InstallNow,
                )
            }
        }
        if (state.phase == UpdatePhase.Ready) {
            if (state.mode == UpdateMode.Automatic) {
                // A hold is still rule 7's Update now: no age, no screen-off.
                val tail = if (agePassed(state.firstSeenMs, now)) {
                    "It installs when the phone is idle."
                } else {
                    "It installs when the phone is idle, after ${clockText(waitEnd(state.firstSeenMs, now))}."
                }
                return UpdateRow(
                    "${state.candidateVersion} is ready. $tail",
                    UpdateTap.CycleMode,
                    UpdateHold.InstallNow,
                )
            }
            return UpdateRow(
                "${state.candidateVersion} is ready. Hold to install.",
                UpdateTap.CycleMode,
                UpdateHold.InstallNow,
            )
        }
        if (state.phase == UpdatePhase.Checking) {
            return UpdateRow("Checking for updates…", UpdateTap.CycleMode, null)
        }
        if (state.checkedToday) {
            val how = if (state.mode == UpdateMode.Automatic) "Updates itself." else "Ask first."
            return UpdateRow(
                "Opagent ${state.installedVersionName} is the newest. $how",
                UpdateTap.CycleMode,
                UpdateHold.CheckNow,
            )
        }
        return UpdateRow("Tap to check for updates.", UpdateTap.CycleMode, UpdateHold.CheckNow)
    }

    /**
     * The wait's end in the phone's own time, 12-hour like the contract's "after 9pm": "9pm",
     * "9:30pm", "12am". Digits are ASCII whatever the language, since this is a clock, not prose.
     */
    fun clockText(epochMs: Long): String {
        val time = java.time.Instant.ofEpochMilli(epochMs)
            .atZone(java.time.ZoneId.systemDefault())
            .toLocalTime()
        val hour = if (time.hour % 12 == 0) 12 else time.hour % 12
        val suffix = if (time.hour < 12) "am" else "pm"
        return if (time.minute == 0) {
            "$hour$suffix"
        } else {
            String.format(java.util.Locale.US, "%d:%02d%s", hour, time.minute, suffix)
        }
    }
}
