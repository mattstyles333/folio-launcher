package com.folio.launcher.data

import android.os.UserHandle
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap

enum class RingerVisual { Sound, Vibrate, Silent }

enum class OnboardingStep { Role, Wallpaper, Access }

/** Jev in search: no key, key being checked, working, refused, saved but unreachable, or out of credit (or over its spending limit). */
enum class BrainStatus { Off, Checking, Ready, Rejected, Unverified, NoCredit }

data class LaunchableApp(
    val packageName: String,
    val activityName: String,
    val user: UserHandle,
    val label: String,
    val icon: ImageBitmap,
    val isHome: Boolean = false,
    /** Paused by an app timer, Focus mode or an admin: opening it only shows the system's "App paused". */
    val paused: Boolean = false,
) {
    val key: String get() = "$packageName/$activityName"
}

data class RailSlot(
    val app: LaunchableApp? = null,
    val pinned: Boolean = false,
)

/**
 * What one Ask-with-OpenCode press did (brief folio-9). Nothing is ever retried by itself: a lost
 * reply is one GET by id, and the rail's next read shows the truth. No case holds the typed text.
 */
sealed interface AskStart {
    /** The session exists and the message went: the overlay says so, then closes. */
    data class Started(val project: String) : AskStart

    /** The session exists but the message didn't go. */
    data class EmptyStarted(val project: String) : AskStart

    /** The server answered with a status that isn't success. */
    data class Refused(val status: Int) : AskStart

    /** No answer at all, and no way to tell whether it landed. */
    data object Unknown : AskStart

    /** 401: the poll stops as it does for any refused password. */
    data object Unauthorized : AskStart

    /** No address, password, project or text: nothing was sent. */
    data object NotSet : AskStart

    /** The one line the overlay shows; empty for the cases that keep the overlay as it is. */
    val line: String
        get() = when (this) {
            is Started -> "Started in ${projectName(project)}."
            is EmptyStarted -> "Started an empty session in ${projectName(project)}; the message didn't go. Check OpenCode."
            is Refused -> "OpenCode refused that ($status)."
            Unknown -> "Couldn't tell if it started. Check the rail."
            Unauthorized, NotSet -> ""
        }
}

/** A project's name as Ask shows it: the directory's last segment ("/home/me/code/folio" → "folio"). */
fun projectName(directory: String): String =
    directory.trim().trimEnd('/').substringAfterLast('/')

data class HomeUiState(
    val apps: List<LaunchableApp> = emptyList(),
    val rail: List<RailSlot> = List(Ranking.RAIL_SLOTS) { RailSlot() },
    val mode: RingerVisual = RingerVisual.Sound,
    val showClock: Boolean = true,
    /** Send crash reports, errors and start-up time (Settings switch; on by default). */
    val diagnostics: Boolean = true,
    /** This build has a diagnostics endpoint (release CI); false in local and debug builds. */
    val diagnosticsBuiltIn: Boolean = false,
    val wallpaper: ImageBitmap? = null,
    val accent: Color = Color(0xFFC4B8A8),
    val onboarding: OnboardingStep? = null,
    val silentHint: Boolean = false,
    val mediaHint: Boolean = false,
    val needsDndAccess: Boolean = false,
    val isDefaultHome: Boolean = false,
    val hasUsageAccess: Boolean = false,
    val hasDndAccess: Boolean = false,
    val systemWallpaperReadable: Boolean = false,
    val versionName: String = "1.0.0",
    val launches: Map<String, List<Long>> = emptyMap(),
    val wallpaperBusy: Boolean = false,
    val wallpaperCaption: String = "",
    val hasPreviousPrint: Boolean = false,
    /** Settings › Your photos: an import under way, or how the last one went. */
    val rollNote: String = "",
    /** How many of your photos the print goes round while it is one of them; 0 otherwise. */
    val rollSize: Int = 0,
    val charging: Boolean = false,
    val charge: Float = 0f,
    val musicPlaying: Boolean = false,
    val hasNowPlayingAccess: Boolean = false,
    val quote: String = "",
    val quoteAuthor: String = "",
    val hiddenPackages: Set<String> = emptySet(),
    val aiPackage: String = "",
    val aiLabel: String = "",
    val aiInstalled: List<AiKind> = emptyList(),
    val brain: BrainStatus = BrainStatus.Off,
    /** The user's own OpenCode server: not set up, being checked, or what the last read found. */
    val openCodeLink: OpenCodeLink = OpenCodeLink.NotSet,
    /** An address is saved (the password may not be, and then nothing is asked). */
    val openCodeAddressSet: Boolean = false,
    /** "1 needs you · 3 working · 1 finished", while [openCodeLink] is Ok. */
    val openCodeSummary: String = "",
    /** The OpenCode rows the home rail draws, board order; empty when there's no board to draw. */
    val openCodeSessions: List<BoardSession> = emptyList(),
    /** When those rows were read: a row's age is this minus its `sinceMs`, never below zero. */
    val openCodeReadAtMs: Long = 0L,
    /** The peek card's session and what was last read of it; null = the card is closed. */
    val peek: SessionPeek? = null,
    /**
     * Ask with OpenCode (brief folio-9): true only while OpenCode is the chosen Ask app, an address
     * and password are saved, and the last board read was Ok. False = the overlay as it was.
     */
    val askOpenCode: Boolean = false,
    /** The projects Ask can start in, newest first (directories); empty = none known. */
    val askProjects: List<String> = emptyList(),
    /** A Send is on its way: the button is disabled and a second press does nothing. */
    val askSending: Boolean = false,
    /** What the last press did, until it is shown (or the overlay closes). */
    val askStart: AskStart? = null,
)
