package com.folio.launcher.data

import android.os.UserHandle
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import com.folio.launcher.home.HomeOnlyLayout
import com.folio.launcher.home.PageLayout

enum class RingerVisual { Sound, Vibrate, Silent }

enum class OnboardingStep { Role, Wallpaper, Access }

/** Jev in search: no key, key being checked, working, refused, saved but unreachable, or out of credit (or over its spending limit). */
enum class BrainStatus { Off, Checking, Ready, Rejected, Unverified, NoCredit }

/** How home looks (brief sh-1): the sessions board, or the print. Nothing reads it yet. */
enum class HomeStyle { Sessions, Print }

/** Motion pacing for the pass (still bypassed under system Remove Animations / Power Save). */
enum class MotionSpeed(val label: String, val scale: Float) {
    Calm("Calm", 1.4f),
    Normal("Normal", 1f),
    Lively("Lively", 0.65f),
}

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
 * What one Ask-with-OpenCode press did (brief folio-9b). Nothing is ever retried by itself: a lost
 * reply is one GET by id, and the rail's next read shows the truth. No case holds the typed text.
 */
sealed interface AskStart {
    /** The session exists and the message went: the overlay says so, then closes. */
    data class Started(val project: String) : AskStart

    /** The session exists, and the server refused the message with [status]. */
    data class EmptyRefused(val project: String, val status: Int) : AskStart

    /** The session exists, and the message was never written (the connection didn't take it). */
    data class EmptyNotSent(val project: String) : AskStart

    /** The session exists, and the message's reply was lost: it may or may not have arrived. */
    data class EmptyLost(val project: String) : AskStart

    /** Creating the session was refused with [status]: nothing was created. */
    data class Refused(val status: Int) : AskStart

    /** The create's reply was lost, and the id check couldn't confirm it. */
    data object Unknown : AskStart

    /** Nothing was written: DNS, refused, TLS. Nothing was created. */
    data object Unreachable : AskStart

    /** 401 anywhere: the password is wrong or changed. */
    data object Unauthorized : AskStart

    /** The saved server, the chosen app or the offered projects changed since the chips were drawn. */
    data object Changed : AskStart

    /** No address, password, project or text: nothing was sent. */
    data object NotSet : AskStart

    /** The one line the overlay shows; empty for the cases that keep the overlay as it is. */
    val line: String
        get() = when (this) {
            is Started -> "Started in ${projectName(project)}."
            is EmptyRefused -> "Started an empty session in ${projectName(project)}; OpenCode refused the message ($status)."
            is EmptyNotSent -> "Started an empty session in ${projectName(project)}; the message didn't go."
            is EmptyLost -> "Started in ${projectName(project)}, but couldn't tell if the message arrived. Check the rail."
            is Refused -> "OpenCode refused that ($status)."
            Unknown -> "Couldn't tell if it started. Check the rail."
            Unreachable -> "Couldn't reach OpenCode."
            Unauthorized -> "OpenCode refused the password. Fix it in Settings."
            Changed -> "OpenCode's address changed. Open Ask again."
            NotSet -> ""
        }
}

/**
 * One press's outcome, tied to the overlay instance that sent it (brief folio-9b): an overlay that
 * has since closed and reopened ([token] differs) drops it, while telemetry still records it.
 */
data class AskOutcome(val token: Long, val start: AskStart)

/** A project's name as Ask shows it: the directory's last segment ("/home/me/code/folio" → "folio"). */
fun projectName(directory: String): String =
    directory.trim().trimEnd('/').substringAfterLast('/')

/** One phone tool as Settings shows it: its copy, its switch, permissions and last read time. */
data class PhoneToolRow(
    val name: String,
    val title: String,
    val description: String,
    val on: Boolean,
    val needs: List<String>,
    val granted: Boolean,
    val lastReadAtMs: Long? = null,
)

/** Settings › OpenCode › Phone tools: the master switch, every tool, and the live sockets. */
data class PhoneToolsState(
    val on: Boolean = true,
    val tools: List<PhoneToolRow> = emptyList(),
    val connectedLinks: Int = 0,
    /** "refused" (401/403), "unsupported" (404), or null. */
    val linkStatus: String? = null,
)

/** Settings › OpenCode › Phone tools: the agent-dressed home switch, folder check and sends today. */
data class HomeRefreshState(
    val on: Boolean = true,
    /** null = not checked yet or couldn't read; true/false once the folder was checked. */
    val folderPresent: Boolean? = null,
    val sentToday: Int = 0,
    val lastSentAtMs: Long? = null,
)

/** One setting or layout change an agent made, as Settings › Phone tools shows it. */
data class AgentChange(
    val id: String,
    val atMs: Long,
    val line: String,
    val undone: Boolean = false,
)

/** What kind of agent-set line a [HomeLine] is, for the home's own styling. */
enum class HomeLineKind { Nudge, Quote, Session, Weather, Info, Routine, Gym, Health }

/** One agent-set line on the home print, with its optional action string as data only. */
data class HomeLine(
    val id: String,
    val kind: HomeLineKind,
    val text: String,
    val detail: String? = null,
    val action: String? = null,
)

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
    /**
     * The link as [LinkPolicy] reads it (brief folio-off-1): what the phone's network allows, and
     * whether a failure is a handover, a server that should answer, or being offline. Nothing in
     * home reads it yet; [openCodeLink] stays the one the docket gates on.
     */
    val homeLink: HomeLink = HomeLink.NotSet,
    /** An address is saved (the password may not be, and then nothing is asked). */
    val openCodeAddressSet: Boolean = false,
    /** "1 needs you · 3 working · 1 finished", while [openCodeLink] is Ok. */
    val openCodeSummary: String = "",
    /** The OpenCode rows the home rail draws, board order; empty when there's no board to draw. */
    val openCodeSessions: List<BoardSession> = emptyList(),
    /** The same board grouped for the sessions home (brief sh-1); empty when there's no board. */
    val sessionGroups: SessionGroups = SessionGroups(),
    /** The stored home style, else Sessions when OpenCode is configured, else Print (brief sh-1). */
    val homeStyle: HomeStyle = HomeStyle.Print,
    /**
     * The home pager's pages, left to right, and where home sits in them. Resolved in
     * `HomeViewModel` from the default order and today's available pages (Home always, Sessions
     * in Sessions style with OpenCode configured); hub config and place profiles feed it later.
     */
    val pageLayout: PageLayout = HomeOnlyLayout,
    val pageLayoutReady: Boolean = false,
    /** Pass animation pacing chosen in Settings › Home. */
    val motionSpeed: MotionSpeed = MotionSpeed.Normal,
    /** Focus clip: while true, non-rush buzzing pauses and waiting tickets tuck under a clip. */
    val passHeld: Boolean = false,
    /** Epoch day on which the once-a-day "Service." clear moment last played. */
    val serviceDay: Int = -1,
    /**
     * Home starts on the pass page (page 1) instead of the photograph (page 0): true only in
     * Sessions style with an OpenCode password refused, so the pass's "refused the password" line is
     * seen (brief b5). Every other start opens on the photograph; the pass is a page to the right
     * now, never an automatic takeover. [PassPresence] decides it in `HomeViewModel.buildState`.
     */
    val startOnPass: Boolean = false,
    /**
     * The board is the last one this process holds and older than two minutes, with this start's
     * first read not landed yet (brief fl-1b): its timers stand at [openCodeReadAtMs] and nothing
     * moves until a read updates the rows in place. Never dims and never shows a cue — those are
     * [homeLink]'s for Offline and NotAnswering.
     */
    val boardPreRead: Boolean = false,
    /** When those rows were read: a row's age is this minus its `sinceMs`, never below zero. */
    val openCodeReadAtMs: Long = 0L,
    /** The peek card's session and what was last read of it; null = the card is closed. */
    val peek: SessionPeek? = null,
    /**
     * Ask with OpenCode (brief folio-9): true only while OpenCode is the chosen Ask app, an address
     * and password are saved, and the last board read was Ok. False = the overlay as it was.
     */
    val askOpenCode: Boolean = false,
    /** The projects Ask can start in, newest first; empty = none known. */
    val askProjects: List<AskProject> = emptyList(),
    /** The board's server identity these chips belong to (an opaque number, never the pair). */
    val askTicket: Long = 0L,
    /** A Send is on its way: the button is disabled and a second press does nothing. */
    val askSending: Boolean = false,
    /** What the last press did, with the overlay instance that sent it; null = nothing to show. */
    val askOutcome: AskOutcome? = null,
    /** Up to three short follow-up lines for the docket's reply chips (learned lines, then seeds). */
    val replyChips: List<String> = emptyList(),
    /** How many learned follow-up lines the phone keeps (Settings › Advanced). */
    val replyChipsKept: Int = 0,
    /** Phone tools state: on by default, nothing attached until a link is live. */
    val phoneTools: PhoneToolsState = PhoneToolsState(),
    /** Up to three live non-quote agent-set lines for the home print; empty when none. */
    val homeLines: List<HomeLine> = emptyList(),
    /** The first live agent-set quote, drawn in the quote's place; null when none. */
    val agentQuote: HomeLine? = null,
    /** Settings › OpenCode › Phone tools: the agent-dressed home switch and today's sends. */
    val homeRefresh: HomeRefreshState = HomeRefreshState(),
    /** Settings › OpenCode › Phone tools: changes an agent made, newest first (at most 20). */
    val agentChanges: List<AgentChange> = emptyList(),
)
