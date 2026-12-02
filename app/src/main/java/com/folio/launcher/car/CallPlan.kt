package com.folio.launcher.car

import com.folio.launcher.data.CarCall
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * "Call OpenCode" (brief aa-2), pure: which setup step is still missing, what the two Settings rows
 * say, and the one line each press leaves behind. Values in, strings out — no Context, no widget, no
 * clock beyond the moment the caller already read.
 *
 * Folio never sees the call itself start: the OpenCode app's Start-call widget runs it, and the
 * only thing this side can know is that the button was pressed ([CallPress.Pressed]). That is why
 * the row always carries [HINT].
 */
data class CallSetup(
    /** One of `OpenCodeApp.PACKAGES` has a launcher entry. */
    val installed: Boolean = false,
    /** An installed OpenCode publishes its Start-call widget. */
    val provider: Boolean = false,
    /** Folio holds a widget id bound to that provider (the widget id is stored in Prefs). */
    val held: Boolean = false,
    /** Folio may draw over other apps: the background-start exemption a press from the car needs. */
    val overlay: Boolean = false,
)

/** The one thing left to do before the button can be pressed: one action at a time. */
enum class CallStep { Install, Hold, Overlay, Ready }

/** What a press did. [Pressed] is the only success Folio can see; the rest fall back to OpenCode. */
sealed interface CallPress {
    /** The widget's own click went: `performClick` on its clickable view returned. */
    data object Pressed : CallPress

    /** Nothing is held to press: no OpenCode app, or no bound widget id. */
    data object NotSetUp : CallPress

    /** The widget was held, but its RemoteViews never arrived within the wait (or held no button). */
    data object DidntLoad : CallPress

    /** Making or pressing the view threw: the row names the exception class. */
    data class Failed(val type: String) : CallPress
}

/** What Folio did instead of the press. */
enum class CallFallback {
    /** `opencode://last-session` went out while Folio may draw over other apps. */
    Opened,

    /** The same intent, with "Appear on top" off: Android may have blocked it from the background. */
    MaybeBlocked,

    /** No intent could be sent at all (nothing resolved, or the start threw). */
    Failed,

    /** Neither OpenCode package is installed. */
    NotInstalled,
}

object CallPlan {
    /** Under the press result, always: Folio cannot see whether the call really started. */
    const val HINT =
        "If nothing happens within a few seconds, unlock the phone and tap the call button in OpenCode."

    /** The car row's line while nothing is held: there is no press to make yet. */
    const val SET_UP_ON_PHONE = "Set up the call in Folio on the phone"

    /** The step the owner has to do next, in order: app, hold, appear on top. */
    fun step(setup: CallSetup): CallStep = when {
        !setup.installed || !setup.provider -> CallStep.Install
        !setup.held -> CallStep.Hold
        !setup.overlay -> CallStep.Overlay
        else -> CallStep.Ready
    }

    /** The one status line: what is true now. */
    fun status(setup: CallSetup): String = when (step(setup)) {
        CallStep.Install -> "OpenCode app with a Start-call widget not found"
        CallStep.Hold -> "OpenCode's call button isn't held yet"
        CallStep.Overlay -> "Appear on top isn't allowed, so Folio can't press it from the car"
        CallStep.Ready -> "Ready"
    }

    /** The one action on the row: what a tap does. Empty when there is nothing left to do. */
    fun action(setup: CallSetup): String = when (step(setup)) {
        CallStep.Install -> "Install or update the OpenCode app"
        CallStep.Hold -> "Tap to let Folio hold the call button"
        CallStep.Overlay -> "Tap to allow Folio to appear on top"
        CallStep.Ready -> ""
    }

    /**
     * Settings › Car's "OpenCode call" row: the status line, then the one action (or, when it is all
     * done, that it is, and how to let the button go).
     */
    fun setupLine(setup: CallSetup): String = when (step(setup)) {
        CallStep.Ready -> "${status(setup)}\nHold to forget the button"
        else -> "${status(setup)}\n${action(setup)}"
    }

    /** Settings › Car's "Try it now" row: the last result (or that there is none), then the hint. */
    fun tryLine(call: CarCall): String =
        result(call).ifEmpty { "Not tried yet" } + "\n" + HINT

    /** The car's one row's subtitle: the setup line while nothing is held, else the last result. */
    fun carSubtitle(held: Boolean, call: CarCall): String =
        if (!held) SET_UP_ON_PHONE else result(call).ifEmpty { "Ready" }

    /**
     * The last press as the row shows it: "Pressed 14:02: OpenCode should be starting the call", or
     * one of the three failures, plus what the fallback was. Empty when nothing was ever tried.
     */
    fun result(call: CarCall): String {
        if (call.atMs <= 0L || call.press.isEmpty()) return ""
        val base = when (call.press) {
            PRESSED -> "Pressed ${clock(call.atMs)}: OpenCode should be starting the call"
            NOT_SET_UP -> "The call button isn't set up"
            DIDNT_LOAD -> "OpenCode's button didn't load"
            FAILED -> "Couldn't press it: ${call.type}"
            else -> return ""
        }
        val instead = when (call.fallback) {
            OPENED -> " Folio opened OpenCode on the last session."
            MAYBE_BLOCKED ->
                " Folio asked OpenCode to open the last session; with Appear on top off, " +
                    "Android may have blocked it in the background."
            FALLBACK_FAILED -> " OpenCode couldn't be opened."
            NOT_INSTALLED -> " OpenCode isn't installed."
            else -> ""
        }
        return base + instead
    }

    /** What the press and its fallback leave in Prefs: the moment, the press, and what was tried. */
    fun record(press: CallPress, fallback: CallFallback?, atMs: Long): CarCall = CarCall(
        atMs = atMs,
        press = when (press) {
            CallPress.Pressed -> PRESSED
            CallPress.NotSetUp -> NOT_SET_UP
            CallPress.DidntLoad -> DIDNT_LOAD
            is CallPress.Failed -> FAILED
        },
        type = (press as? CallPress.Failed)?.type.orEmpty(),
        fallback = when (fallback) {
            null -> ""
            CallFallback.Opened -> OPENED
            CallFallback.MaybeBlocked -> MAYBE_BLOCKED
            CallFallback.Failed -> FALLBACK_FAILED
            CallFallback.NotInstalled -> NOT_INSTALLED
        },
    )

    // The stored words. They are in Prefs, so they never change meaning once written.
    private const val PRESSED = "pressed"
    private const val NOT_SET_UP = "not_set_up"
    private const val DIDNT_LOAD = "didnt_load"
    private const val FAILED = "failed"
    private const val OPENED = "opened"
    private const val MAYBE_BLOCKED = "maybe_blocked"
    private const val FALLBACK_FAILED = "fallback_failed"
    private const val NOT_INSTALLED = "not_installed"

    /** The house's 24-hour clock ("14:02"), as Settings › Car's other results read it. */
    private fun clock(atMs: Long): String =
        DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
            .format(Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault()))
}
