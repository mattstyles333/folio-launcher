package com.folio.launcher.car

import com.folio.launcher.data.CarCall
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * "Call OpenCode" (brief aa-2), pure: which setup step is still missing, what the two Settings rows
 * and the car row say, and the one line each press leaves behind. Values in, strings out — no
 * Context, no widget, no clock beyond the moment the caller already read.
 *
 * Opagent never sees the call itself start: the OpenCode app's Start-call widget runs it, and all this
 * side can know is that the button's click went out ([CallPress.Pressed]). Android drops a blocked
 * background launch without telling anyone, and RemoteViews swallows a cancelled PendingIntent, so
 * the row says "Asked", never "started" — and carries [HINT].
 */
data class CallSetup(
    /** One of `OpenCodeApp.PACKAGES` has a launcher entry. */
    val installed: Boolean = false,
    /** An installed OpenCode publishes its own Start-call widget. */
    val provider: Boolean = false,
    /** Opagent holds a widget id bound to that provider (the widget id is stored in Prefs). */
    val held: Boolean = false,
    /** Opagent may draw over other apps: the background-start exemption a press from the car needs. */
    val overlay: Boolean = false,
)

/** The one thing left to do before the button can be pressed: one step at a time. */
enum class CallStep {
    /** No OpenCode app at all. */
    Install,

    /** OpenCode is installed but has no Start-call widget: it was renamed, so Opagent needs its own update. */
    Update,

    /** The widget is there; nothing is bound to it yet. */
    Hold,

    /** Held, but a press from the car is a background start Opagent isn't exempt from yet. */
    Overlay,

    /** All three done. */
    Ready,
}

/** What a press did. [Pressed] means the widget's click went out, never that the call started. */
sealed interface CallPress {
    /** `performClick` on the widget's own button ran its click listener: the PendingIntent went out. */
    data object Pressed : CallPress

    /** Nothing is held to press: no OpenCode app, or no bound widget id. */
    data object NotSetUp : CallPress

    /** The widget was held, but its RemoteViews never arrived within the wait. */
    data object DidntLoad : CallPress

    /** The widget's views don't hold one clear call button, so nothing was clicked. */
    data object Ambiguous : CallPress

    /** Another attempt is in flight; this one did nothing. */
    data object Busy : CallPress

    /** Making or pressing the view threw: the row names the exception class. */
    data class Failed(val type: String) : CallPress
}

/** What Opagent asked OpenCode to do instead of pressing its button, and whether that could be blocked. */
enum class CallFallback {
    /** `opencode://last-session` went out while Opagent may draw over other apps. */
    LastSession,

    /** Only the app's own front door resolved, with the same grant. */
    App,

    /** The last-session intent went out with "Appear on top" off: Android may have dropped it. */
    MaybeBlockedLast,

    /** Only the front door resolved, with "Appear on top" off: Android may have dropped it. */
    MaybeBlockedApp,

    /** No intent could be sent at all (nothing resolved, or the start threw). */
    Failed,

    /** Neither OpenCode package is installed. */
    NotInstalled,
}

object CallPlan {
    /** Under the press result, always: Opagent cannot see whether the call really started. */
    const val HINT =
        "If nothing happens within a few seconds, unlock the phone and tap the call button in OpenCode."

    /** The car row while there is nothing to press: the setup happens on the phone. */
    const val SET_UP_ON_PHONE = "Set up the call in Opagent on the phone"

    /** The car row when the widget is held but the background-start grant is missing (note 9). */
    const val OVERLAY_ON_PHONE = "Allow 'Appear on top' in Opagent on the phone"

    /** The step the owner has to do next, in order: app, its widget, the hold, appear on top. */
    fun step(setup: CallSetup): CallStep = when {
        !setup.installed -> CallStep.Install
        !setup.provider -> CallStep.Update
        !setup.held -> CallStep.Hold
        !setup.overlay -> CallStep.Overlay
        else -> CallStep.Ready
    }

    /** The one status line: what is true now. */
    fun status(setup: CallSetup): String = when (step(setup)) {
        CallStep.Install -> "OpenCode app with a Start-call widget not found"
        CallStep.Update -> "OpenCode's call button wasn't found: update Opagent"
        CallStep.Hold -> "OpenCode's call button isn't held yet"
        CallStep.Overlay -> "Appear on top isn't allowed, so Opagent can't press it from the car"
        CallStep.Ready -> "Ready"
    }

    /** The one action on the row: what a tap does. Empty when tapping can't help (Update, Ready). */
    fun action(setup: CallSetup): String = when (step(setup)) {
        CallStep.Install -> "Install or update the OpenCode app"
        CallStep.Update -> ""
        CallStep.Hold -> "Tap to let Opagent hold the call button"
        CallStep.Overlay -> "Tap to allow Opagent to appear on top"
        CallStep.Ready -> ""
    }

    /** A setup step that threw, as the row says it (note 1). */
    fun setupError(type: String): String = "Couldn't ask Android: $type"

    /**
     * Settings › Car's "OpenCode call" row: the status line, then the last setup error if there is
     * one, else the one action — or, when it is all done, how to let the button go.
     */
    fun setupLine(setup: CallSetup, error: String = ""): String = buildString {
        append(status(setup))
        append('\n')
        when {
            error.isNotEmpty() -> append(error)
            step(setup) == CallStep.Ready -> append("Hold to forget the button")
            step(setup) == CallStep.Update -> append("OpenCode renamed its widget; this build can't press it")
            else -> append(action(setup))
        }
    }

    /** Settings › Car's "Try it now" row: the last result (or that there is none), then the hint. */
    fun tryLine(call: CarCall): String =
        result(call).ifEmpty { "Not tried yet" } + "\n" + HINT

    /**
     * The car's one row (notes 6, 9): the same step Settings shows, so a missing "Appear on top" is
     * named on the phone here too; once it is ready, the last result.
     */
    fun carSubtitle(setup: CallSetup, call: CarCall): String = when (step(setup)) {
        CallStep.Install, CallStep.Update, CallStep.Hold -> SET_UP_ON_PHONE
        CallStep.Overlay -> OVERLAY_ON_PHONE
        CallStep.Ready -> result(call).ifEmpty { "Ready" }
    }

    /**
     * The last press as the row shows it: "Asked OpenCode to start the call at 14:02", one of the
     * failures, or "Already trying", plus what the fallback asked for. Empty when nothing was tried.
     */
    fun result(call: CarCall): String {
        if (call.atMs <= 0L || call.press.isEmpty()) return ""
        val base = when (call.press) {
            PRESSED -> "Asked OpenCode to start the call at ${clock(call.atMs)}"
            NOT_SET_UP -> "The call button isn't set up"
            DIDNT_LOAD -> "OpenCode's button didn't load"
            AMBIGUOUS -> "OpenCode's button looks different: not pressed"
            BUSY -> "Already trying"
            FAILED -> "Couldn't press it: ${call.type}"
            else -> return ""
        }
        val instead = when (call.fallback) {
            LAST_SESSION -> " Asked to open OpenCode on its last session."
            APP -> " Asked to open OpenCode."
            MAYBE_BLOCKED_LAST ->
                " Asked to open OpenCode on its last session; with Appear on top off, " +
                    "Android may have blocked it."
            MAYBE_BLOCKED_APP ->
                " Asked to open OpenCode; with Appear on top off, Android may have blocked it."
            FALLBACK_FAILED -> " OpenCode couldn't be opened."
            NOT_INSTALLED -> " OpenCode isn't installed."
            else -> ""
        }
        return base + instead
    }

    /** What the press and its fallback leave in Prefs: the moment, the press, and what was asked. */
    fun record(press: CallPress, fallback: CallFallback?, atMs: Long): CarCall = CarCall(
        atMs = atMs,
        press = when (press) {
            CallPress.Pressed -> PRESSED
            CallPress.NotSetUp -> NOT_SET_UP
            CallPress.DidntLoad -> DIDNT_LOAD
            CallPress.Ambiguous -> AMBIGUOUS
            CallPress.Busy -> BUSY
            is CallPress.Failed -> FAILED
        },
        type = (press as? CallPress.Failed)?.type.orEmpty(),
        fallback = when (fallback) {
            null -> ""
            CallFallback.LastSession -> LAST_SESSION
            CallFallback.App -> APP
            CallFallback.MaybeBlockedLast -> MAYBE_BLOCKED_LAST
            CallFallback.MaybeBlockedApp -> MAYBE_BLOCKED_APP
            CallFallback.Failed -> FALLBACK_FAILED
            CallFallback.NotInstalled -> NOT_INSTALLED
        },
    )

    // The stored words. They are in Prefs, so they never change meaning once written.
    private const val PRESSED = "pressed"
    private const val NOT_SET_UP = "not_set_up"
    private const val DIDNT_LOAD = "didnt_load"
    private const val AMBIGUOUS = "ambiguous"
    private const val BUSY = "busy"
    private const val FAILED = "failed"
    private const val LAST_SESSION = "last_session"
    private const val APP = "app"
    private const val MAYBE_BLOCKED_LAST = "maybe_blocked_last"
    private const val MAYBE_BLOCKED_APP = "maybe_blocked_app"
    private const val FALLBACK_FAILED = "fallback_failed"
    private const val NOT_INSTALLED = "not_installed"

    /** The house's 24-hour clock ("14:02"), as Settings › Car's other results read it. */
    private fun clock(atMs: Long): String =
        DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
            .format(Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault()))
}
