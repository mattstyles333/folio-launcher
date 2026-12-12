package com.folio.launcher.data

import android.os.UserHandle
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import com.folio.launcher.car.CallSetup
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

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
     * home reads it yet; [openCodeLink] stays the one the docket and the car gate on.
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
    /** Pass animation pacing chosen in Settings › Home. */
    val motionSpeed: MotionSpeed = MotionSpeed.Normal,
    /** Focus clip: while true, non-rush buzzing pauses and waiting tickets tuck under a clip. */
    val passHeld: Boolean = false,
    /** Epoch day on which the once-a-day "Service." clear moment last played. */
    val serviceDay: Int = -1,
    /**
     * Home is the pass, not the print (brief ip-1): true in Sessions style while a session needs you
     * or is running, and for 30 s after the last one finishes; always false in Print style. The one
     * derived flag — [PassPresence] decides it in `HomeViewModel.buildState`, home only reads it.
     */
    val showPass: Boolean = false,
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
    /** Settings › Car: the last test message's result, kept across restarts (brief car-0). */
    val carTest: CarTest = CarTest(),
    /** The test's 10 s wait is running (CarProbe owns it): the row says to look at the car screen. */
    val carTestPending: Boolean = false,
    /** Android 13+'s notification permission (or the channel's) is off: a test can't be posted. */
    val canPostNotifications: Boolean = true,
    /** Settings › Car › "Android Auto app": Opagent's media service is switched on for the car. */
    val androidAutoApp: Boolean = false,
    /** Settings › Car › "OpenCode call" (brief aa-2): what is there, held and allowed right now. */
    val carCallSetup: CallSetup = CallSetup(),
    /** The widget id Opagent holds of OpenCode's Start-call widget; 0 = nothing held. */
    val carCallWidget: Int = 0,
    /** The last press, as Settings › Car and the car's Call row say it. */
    val carCall: CarCall = CarCall(),
    /** The widget id waiting for Android's bind consent; 0 = none (brief aa-2f). */
    val carCallPending: Int = 0,
    /** A setup step that threw, for the row; empty = none. */
    val carCallError: String = "",
)

/**
 * Settings › Car's one line (brief car-0f): the wait, a wait a dead process left behind, what stopped
 * a post, or the latest of the test's three moments — sent, heard, marked read. The last result is
 * always shown; the app's notifications being off is a second line, never a replacement.
 */
fun carTestLine(test: CarTest, waiting: Boolean, canPostNotifications: Boolean): String {
    val line = when {
        waiting -> "Sending in 10 s: look at the car screen"
        test.pendingAtMs > 0L -> "The test didn't run: tap again"
        test.failure.isNotEmpty() -> carTestFailureLine(test.failure)
        test.readAtMs > 0L && test.readAtMs >= maxOf(test.sentAtMs, test.replyAtMs) ->
            "Marked read at ${carClock(test.readAtMs)}"
        test.replyAtMs > 0L -> "Heard \"${test.reply}\" at ${carClock(test.replyAtMs)}"
        test.sentAtMs > 0L && test.lateMs > CAR_LATE_MS ->
            "Sent ${carClock(test.sentAtMs)}, ${(test.lateMs + 500) / 1000} s late"
        test.sentAtMs > 0L ->
            "Sent ${carClock(test.sentAtMs)}. It is in the phone's notifications; the car should show and read it."
        else -> "Not run yet"
    }
    val warning = "Notifications are off for Opagent"
    return if (!canPostNotifications && !line.startsWith(warning)) "$line\n$warning" else line
}

/** A post that happens later than this says so: a suspended phone isn't a refusal (brief car-0f). */
const val CAR_LATE_MS = 5_000L

/** Why the last attempt posted nothing, in the row's own words. */
private fun carTestFailureLine(failure: String): String = when (failure) {
    CarTestFailure.PERMISSION -> "Notifications are off for Opagent"
    CarTestFailure.CHANNEL -> "The Car notification channel is off for Opagent"
    CarTestFailure.MISSING -> "Couldn't post: the notification didn't appear"
    else -> "Couldn't post: $failure"
}

/** The house's 24-hour clock for one moment ("14:02"). */
private fun carClock(atMs: Long): String =
    DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
        .format(Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault()))
