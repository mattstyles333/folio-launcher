package com.folio.launcher.update

/**
 * The updater's decisions, as values (contract folio-updater 2026-11-29, rules 1-13): no Android,
 * no network, no clock of its own. The controller turns the stored snapshot and the installed build
 * into an [UpdateState], and this object turns that and `now` into the row's words and the two
 * things a finger on it does. The Automatic mode (rule 6 and its "installs when idle" wording) lands
 * on this same state next; until then the mode cycle is the two values below.
 */
enum class UpdateMode { Off, Ask }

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
    val installedVersionName: String = "",
    val installedVersionCode: Int = 0,
    val canInstall: Boolean = false,
    val phase: UpdatePhase = UpdatePhase.Idle,
    /** The newest release tag's version, "" before any check. */
    val latestVersion: String = "",
    /** The downloaded, verified version waiting to install, "" when there is none. */
    val candidateVersion: String = "",
    val failure: UpdateFailure? = null,
    val checkedToday: Boolean = false,
)

/** What a tap does (contract: "Tap cycles the mode"; the two exceptions ask the system). */
enum class UpdateTap { CycleMode, OpenInstallPermission, Confirm, None }

/** What a hold does (contract: Update now / try again / check now when up to date). */
enum class UpdateHold { InstallNow, CheckNow, None }

data class UpdateRow(val text: String, val tap: UpdateTap, val hold: UpdateHold?)

/** One asset of a release: its name, size, `browser_download_url` and `sha256:<hex>` digest. */
public data class ReleaseAsset(val name: String, val size: Long, val url: String, val digest: String)

/** Rule 4's decision for one release: what the tag is, and whether its APK is the one to take. */
public sealed interface ReleaseDecision {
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

/** The installed Folio's facts, from PackageManager. */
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

    /** Off -> Ask; Ask -> Off. A third mode slots in here (rule 1). */
    fun nextMode(mode: UpdateMode): UpdateMode = when (mode) {
        UpdateMode.Off -> UpdateMode.Ask
        UpdateMode.Ask -> UpdateMode.Off
    }

    /** At most one check per calendar day (rule 3); [checkedDay] and [today] are epoch days. */
    fun checkDue(checkedDay: Int, today: Int): Boolean = checkedDay != today

    /** The installed build is at or above the version the system was asked for: it installed (rule 9). */
    fun didInstall(installedCode: Int, attemptedCode: Int): Boolean = installedCode >= attemptedCode

    /**
     * Rule 5, pure: the file's sha256 matched ([digestMatches]) and the archive is Folio's own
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
        failedKind.isNotEmpty() -> UpdatePhase.Failed
        candidateReady && candidateVersion.isNotEmpty() -> UpdatePhase.Ready
        else -> UpdatePhase.Idle
    }

    /** The failure the row shows, or null; the store keeps it as a kind name and plain words. */
    fun failure(failedKind: String, failedText: String): UpdateFailure? = if (failedKind.isEmpty()) {
        null
    } else {
        UpdateFailure(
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
            InstallFailure.Conflict -> "another Folio is already installed"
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
     * The row, decided from [state] and [now] (the Automatic mode's 6 h and idle wording will read
     * [now]; Off and Ask are the only modes today). Texts are the contract's.
     */
    fun row(state: UpdateState, now: Long): UpdateRow {
        if (state.mode == UpdateMode.Off) {
            return UpdateRow(
                "Off. Tap to let Folio check for updates.",
                UpdateTap.CycleMode,
                null,
            )
        }
        // Rule 12: without the one-time "install unknown apps" allow, nothing else is worth saying.
        if (!state.canInstall) {
            return UpdateRow("Allow Folio to install updates: tap.", UpdateTap.OpenInstallPermission, null)
        }
        if (state.phase == UpdatePhase.PendingUserAction) {
            return UpdateRow("Tap to finish the update.", UpdateTap.Confirm, null)
        }
        // The system has accepted the session and is replacing the APK; Folio dies at the end of it.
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
            return UpdateRow(
                "Folio ${state.installedVersionName} is the newest. Ask first.",
                UpdateTap.CycleMode,
                UpdateHold.CheckNow,
            )
        }
        return UpdateRow("Tap to check for updates.", UpdateTap.CycleMode, UpdateHold.CheckNow)
    }
}
